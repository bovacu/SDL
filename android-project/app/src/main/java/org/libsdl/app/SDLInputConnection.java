package org.libsdl.app;

import android.content.*;
import android.os.Build;
import android.os.SystemClock;
import android.text.Editable;
import android.text.Selection;
import android.view.*;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;

class SDLInputConnection extends BaseInputConnection
{
    // RDE: DIAGNOSTIC ONLY — logs every IME call and the edit it produces.
    //
    // MUST BE false IN ANY SHIPPED BUILD. It writes the user's text to logcat
    // verbatim, which for a keyboard connection means everything they type,
    // passwords and messages included. It exists because this class is a diff
    // between two buffers that are edited from two threads, and no amount of
    // reading settles what a given keyboard actually sends — only the trace does.
    static final boolean RDE_IME_TRACE = false;
    private static final String  RDE_IME_TAG   = "RdeIme";

    // The state the diff in updateText() depends on, in one line. Quoted, because
    // a trailing space is invisible otherwise and is exactly the kind of thing
    // that moves a cursor by one.
    private void rdeTrace(String what) {
        if (!RDE_IME_TRACE) {
            return;
        }

        final Editable content = getEditable();
        final String   text    = content != null ? content.toString() : "<null>";
        final int      selS    = content != null ? Selection.getSelectionStart(content) : -2;
        final int      selE    = content != null ? Selection.getSelectionEnd(content)   : -2;
        final int      compS   = content != null ? getComposingSpanStart(content)       : -2;
        final int      compE   = content != null ? getComposingSpanEnd(content)         : -2;

        android.util.Log.i(RDE_IME_TAG, what
            + " | editable='" + text + "'"
            + " sel=[" + selS + "," + selE + "]"
            + " composing=[" + compS + "," + compE + "]"
            + " mCommittedText='" + mCommittedText + "'"
            + " mCommittedAfter='" + mCommittedAfter + "'");
    }

    protected EditText mEditText;

    // What the document holds BEFORE the cursor, as far as this connection knows.
    // updateText() diffs the editable against it to work out what the user changed.
    //
    // RDE: before the cursor, not the whole field, and that distinction is the
    // whole point. The only channel back to the document is "send N backspaces,
    // then send text" — which can describe an edit BEFORE the cursor and nothing
    // else. SDL could diff the entire buffer because its editable never held
    // anything but text typed this session, always with the cursor at the end. RDE
    // seeds the real field, text after the cursor included, so a whole-buffer diff
    // reports a mid-text insert as "the tail changed" and the backspaces meant for
    // the tail are applied backwards from the cursor instead — eating the text in
    // FRONT of it. Typing a space into "ramen| 10/10" produced "10/10 10/10".
    protected String mCommittedText = "";

    // And what it holds AFTER the cursor. Never diffed — it is context for the
    // keyboard to suggest from, not something this connection can write through.
    // Kept so an IME edit that lands there can be recognised and undone.
    protected String mCommittedAfter = "";

    // RDE: the view this connection belongs to, kept because BaseInputConnection
    // does not expose it and updateSelection/updateExtractedText both need it.
    private final View mTargetView;

    // RDE: set when the IME asks to be kept up to date with the field's contents
    // (GET_EXTRACTED_TEXT_MONITOR). Token -1 means it is not monitoring.
    private int mExtractedTextToken = -1;

    // RDE: states this connection has just moved the document AWAY from, newest
    // last, with when. The two directions are asynchronous: what this connection
    // sends is queued for the game thread, while the engine's own reports
    // (RdeIme.setSurroundingText) are posted to this thread. A report written
    // before the engine reached this connection's latest edit describes a state
    // the keyboard has already moved past, and re-seeding from it would undo that
    // edit under the keyboard. See rdeIsStaleReport.
    private static final int  RDE_RECENT_MAX = 16;
    private static final long RDE_RECENT_MS  = 1000;

    private final java.util.ArrayDeque<String[]> mRecentStates = new java.util.ArrayDeque<String[]>();
    private long mLastSentUptime = 0;

    // RDE: where the ENGINE just put the caret (a tap), until the keyboard's first
    // edit after it. See rdeIsWordPickupJump.
    private static final long RDE_TAP_MS = 1000;

    private boolean mTapPending = false;
    private int     mTapCaret   = -1;
    private long    mTapUptime  = 0;

    SDLInputConnection(View targetView, boolean fullEditor) {
        super(targetView, fullEditor);
        mEditText = new EditText(SDL.getContext());
        mTargetView = targetView;
    }

    /**
     * RDE: the field's contents, on demand.
     *
     * BaseInputConnection does not implement this — it returns null, and says so
     * in its own documentation. Keyboards call it at onStartInput (usually with
     * GET_EXTRACTED_TEXT_MONITOR) to load the field they are about to edit, and a
     * null answer reads as "this is not a real text field": no strip, no
     * autocorrect, no next-word prediction. That, and the (-1, -1) selection SDL
     * used to report, is why suggestions never appeared in an RDE app.
     */
    @Override
    public ExtractedText getExtractedText(ExtractedTextRequest request, int flags) {
        final Editable content = getEditable();

        if (content == null) {
            return null;
        }

        if ((flags & GET_EXTRACTED_TEXT_MONITOR) != 0 && request != null) {
            mExtractedTextToken = request.token;
        }

        return buildExtractedText(content);
    }

    private ExtractedText buildExtractedText(Editable content) {
        ExtractedText et = new ExtractedText();

        et.text        = content.toString();
        et.startOffset = 0;

        int start = Selection.getSelectionStart(content);
        int end   = Selection.getSelectionEnd(content);

        // An unset selection is reported as -1, which the IME reads as "cursor
        // unknown" and treats the same as no field at all. Fall back to the end of
        // the text, which is where a freshly focused field's cursor sits.
        if (start < 0) { start = et.text.length(); }
        if (end   < 0) { end   = start; }

        et.selectionStart     = start;
        et.selectionEnd       = end;
        et.partialStartOffset = -1;   // the whole text, not a partial update
        et.partialEndOffset   = -1;
        et.flags              = 0;

        return et;
    }

    /**
     * RDE: tell the IME where the cursor is now.
     *
     * A real editor view does this after every edit; SDLDummyEdit is a bare View,
     * so nothing did. Without it the keyboard's model of the field drifts out of
     * step after the first word and it stops offering completions even when it
     * started out willing to.
     */
    private void notifyImeOfChange() {
        if (mTargetView == null) {
            return;
        }

        Context context = SDL.getContext();

        if (context == null) {
            return;
        }

        InputMethodManager imm =
            (InputMethodManager)context.getSystemService(Context.INPUT_METHOD_SERVICE);

        if (imm == null) {
            return;
        }

        final Editable content = getEditable();

        if (content == null) {
            return;
        }

        int start = Selection.getSelectionStart(content);
        int end   = Selection.getSelectionEnd(content);

        if (start < 0) { start = content.length(); }
        if (end   < 0) { end   = start; }

        imm.updateSelection(mTargetView, start, end,
                            getComposingSpanStart(content), getComposingSpanEnd(content));

        if (mExtractedTextToken != -1) {
            imm.updateExtractedText(mTargetView, mExtractedTextToken, buildExtractedText(content));
        }
    }

    @Override
    public Editable getEditable() {
        return mEditText.getEditableText();
    }

    /**
     * RDE: seed the editable with the focused field's actual text.
     *
     * This editable is what the IME reads through getTextBeforeCursor() and
     * getExtractedText(), and it starts life empty — RDE's text lives in a piece
     * tree on the native side, and nothing ever copied it here. An IME with an
     * empty buffer and an unknown cursor has nothing to build a suggestion strip
     * from, which is exactly what users saw.
     *
     * mCommittedText is set to the same string, and that is the load-bearing part:
     * updateText() below diffs the editable against it to decide what the user
     * changed. Seeding one without the other would make the whole seeded prefix
     * read as freshly typed and replay it into the document.
     */
    /**
     * RDE: does the editable already hold exactly this text, with the cursor in
     * the same place?
     *
     * Asked before re-seeding from an engine-side sync. When the keyboard made the
     * edit itself its copy is already correct, and re-seeding would drop the
     * composing region it is part-way through building — so the sync has to be
     * able to tell "the document moved behind the IME's back" from "the IME just
     * typed that".
     */
    boolean rdeMatches(String before, String after) {
        final Editable content = getEditable();

        if (content == null) {
            return false;
        }

        if (!content.toString().equals(before + after)) {
            return false;
        }

        return Selection.getSelectionStart(content) == before.length()
            && Selection.getSelectionEnd(content)   == before.length();
    }

    /**
     * RDE: does the editable hold this text, IGNORING where the cursor is?
     *
     * The weaker half of rdeMatches, and the distinction earns its keep. A tap
     * that only moves the caret leaves the text identical, and re-seeding for that
     * means setText() on an unchanged string — which Android treats as the field
     * having been replaced and answers with invalidateInput. The keyboard then
     * reloads from scratch, and a reloading Gboard does not politely restore the
     * caret: it takes the word under it as a composing region and puts the cursor
     * at the END of that word. From there every edit it sends is measured from a
     * position the document never agreed to.
     *
     * Measured, not guessed: the logcat trace of a mid-word tap shows
     * setSurroundingText -> invalidateInput -> setSelection(34,34) from 32 ->
     * setComposingRegion(31,34), in that order, every time.
     */
    boolean rdeTextMatches(String before, String after) {
        final Editable content = getEditable();

        return content != null && content.toString().equals(before + after);
    }

    /**
     * RDE: move the mirror's cursor WITHOUT touching its text.
     *
     * The cheap half of a re-seed, for when only the caret moved. Re-splits the
     * committed halves at the new position — they are the two sides of the cursor
     * and mean nothing if they are split somewhere the cursor is not.
     */
    void rdeMoveCursor(int cursor) {
        final Editable content = getEditable();

        if (content == null) {
            return;
        }

        if (cursor < 0)                { cursor = 0; }
        if (cursor > content.length()) { cursor = content.length(); }

        // DO WHAT A REAL TEXT FIELD DOES ON A TAP, and nothing more.
        //
        // This used to finish the keyboard's composing word first. A TextView never
        // does that: the word belongs to the keyboard, which finishes it itself
        // when it sees the caret leave it. Finishing it on its behalf told every
        // keyboard that the APP had rewritten the text — its word vanished and the
        // cursor jumped at once — and keyboards answer an outside rewrite by
        // re-adopting the word under the caret and moving their cursor to its END.
        // Measured on SwiftKey 2026-10-14 (setSelection to the word's end 3 ms after
        // the tap) and on Gboard before it: a backspace then removed the last
        // letter of the word instead of the one in front of the caret.
        Selection.setSelection(content, cursor);

        final String text = content.toString();

        mCommittedText  = text.substring(0, cursor);
        mCommittedAfter = text.substring(cursor);

        // And say it was the USER: a TextView reports every tap with viewClicked,
        // which is how a keyboard tells a person moving the caret from a program
        // doing it. Without it, a tap is indistinguishable from an outside change.
        rdeViewClicked();

        rdeArmTap(cursor);

        notifyImeOfChange();
    }

    private void rdeArmTap(int cursor) {
        mTapPending = true;
        mTapCaret   = cursor;
        mTapUptime  = SystemClock.uptimeMillis();
    }

    /**
     * RDE: is this the keyboard dragging a freshly tapped caret to the edge of the
     * word, rather than the user moving it?
     *
     * SwiftKey, on a tap into a word it is not composing, claims the word and moves
     * its own cursor to the word's END (setSelection, a few ms after the tap). Once
     * the caret sits INSIDE the word it has claimed, it leaves it alone — measured:
     * the first tap jumped to the end, a second tap on the same spot stayed. So the
     * jump is refused, ONCE per tap: the keyboard's next call sets its composing
     * word around the caret where the user put it, which is exactly the state a
     * second tap reaches. Refused only when nothing has been edited since the tap
     * and the move stays within the word (no whitespace crossed), so a deliberate
     * cursor move — a space-bar swipe, an arrow key — still goes through; and a
     * keyboard that insists is followed rather than fought.
     */
    private boolean rdeIsWordPickupJump(int start, int end) {
        if (!mTapPending || start != end) {
            return false;
        }

        if (SystemClock.uptimeMillis() - mTapUptime > RDE_TAP_MS) {
            mTapPending = false;
            return false;
        }

        final Editable content = getEditable();

        if (content == null || start < 0 || start > content.length() || mTapCaret < 0 || mTapCaret > content.length()) {
            return false;
        }

        if (start == mTapCaret) {
            return false;
        }

        final int lo = Math.min(start, mTapCaret);
        final int hi = Math.max(start, mTapCaret);

        for (int i = lo; i < hi; i++) {
            if (Character.isWhitespace(content.charAt(i))) {
                return false;
            }
        }

        mTapPending = false;
        return true;
    }

    private void rdeViewClicked() {
        if (mTargetView == null) {
            return;
        }

        try {
            final Context context = SDL.getContext();
            final InputMethodManager imm = context != null
                ? (InputMethodManager)context.getSystemService(Context.INPUT_METHOD_SERVICE) : null;

            if (imm != null) {
                imm.viewClicked(mTargetView);
            }
        } catch (Throwable t) {
            // a hint, not a requirement
        }
    }

    /**
     * RDE: is this engine report one this connection has already moved past?
     *
     * The engine reports a WINDOW around its caret. A report is stale when it fits
     * a state recorded in the last second just before this connection sent the
     * document somewhere else — the engine wrote it before reaching that edit, and
     * will report again once it has (its text or caret changes then). One that fits
     * nothing recent is a change of the engine's own — a tap, a hardware key — and
     * is applied.
     */
    boolean rdeIsStaleReport(String before, String after) {
        if (SystemClock.uptimeMillis() - mLastSentUptime > RDE_RECENT_MS) {
            return false;
        }

        if (mCommittedText.endsWith(before) && mCommittedAfter.startsWith(after)) {
            return false;   // describes where the document is now: not stale, just current
        }

        for (String[] state : mRecentStates) {
            if (state[0].endsWith(before) && state[1].startsWith(after)) {
                return true;
            }
        }

        return false;
    }

    // The engine has reported exactly this connection's state, or replaced it with
    // its own (a re-seed): nothing this connection sent is in flight any more, so
    // no report can be stale until it sends again. Without this, a state the
    // engine returns to legitimately — a letter typed, then deleted — could be
    // mistaken for an old report for up to a second.
    void rdeCaughtUp() {
        mRecentStates.clear();
        mLastSentUptime = 0;
    }

    private void rdeRememberSent(String before, String after) {
        mRecentStates.addLast(new String[] { before, after });

        while (mRecentStates.size() > RDE_RECENT_MAX) {
            mRecentStates.removeFirst();
        }

        mLastSentUptime = SystemClock.uptimeMillis();
    }

    void rdeSeed(String before, String after) {
        String text = before + after;

        rdeCaughtUp();

        mEditText.setText(text);
        Selection.setSelection(mEditText.getEditableText(), before.length());

        mCommittedText      = before;
        mCommittedAfter     = after;

        rdeArmTap(before.length());

        // NOT cleared. This used to reset to -1 on the reasoning that a re-seed
        // means a fresh connection, which was true when only onCreateInputConnection
        // called it — it is now called on every engine-side correction, and dropping
        // the token there silently stops answering a keyboard that is still
        // monitoring. Its model of the field then goes stale, which is one of the
        // things that makes it start second-guessing the caret. A genuinely fresh
        // connection is a new object, and starts at -1 on its own.
    }

    /**
     * RDE: where the editable says the cursor is, clamped to something usable.
     */
    private int rdeCursor(Editable content) {
        int cursor = Selection.getSelectionEnd(content);

        if (cursor < 0 || cursor > content.length()) {
            cursor = content.length();
        }

        return cursor;
    }

    @Override
    public boolean sendKeyEvent(KeyEvent event) {
        /*
         * This used to handle the keycodes from soft keyboard (and IME-translated input from hardkeyboard)
         * However, as of Ice Cream Sandwich and later, almost all soft keyboard doesn't generate key presses
         * and so we need to generate them ourselves in commitText.  To avoid duplicates on the handful of keys
         * that still do, we empty this out.
         */

        /*
         * Return DOES still generate a key event, however.  So rather than using it as the 'click a button' key
         * as we do with physical keyboards, let's just use it to hide the keyboard.
         */

        if (event.getKeyCode() == KeyEvent.KEYCODE_ENTER) {
            if (SDLActivity.onNativeSoftReturnKey()) {
                return true;
            }
        }

        // RDE: a delete that arrives as a KEY (SwiftKey sends some of its
        // backspaces this way) reaches the document through the view, and
        // BaseInputConnection does not touch the editable for it. Make the same
        // deletion here, WITHOUT sending anything — the key itself is the edit — or
        // this connection would go on describing a character the document no longer
        // has, and reconcile its next edit against it.
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            if (event.getKeyCode() == KeyEvent.KEYCODE_DEL) {
                rdeMirrorKeyDelete(true);
            } else if (event.getKeyCode() == KeyEvent.KEYCODE_FORWARD_DEL) {
                rdeMirrorKeyDelete(false);
            }
        }

        return super.sendKeyEvent(event);
    }

    private void rdeMirrorKeyDelete(boolean backwards) {
        final Editable content = getEditable();

        if (content == null) {
            return;
        }

        int a = Selection.getSelectionStart(content);
        int b = Selection.getSelectionEnd(content);

        if (a < 0) { a = content.length(); }
        if (b < 0) { b = a; }

        final int lo = Math.min(a, b);
        final int hi = Math.max(a, b);

        if (lo != hi) {
            content.delete(lo, hi);
        } else if (backwards && lo > 0) {
            content.delete(lo - Character.charCount(Character.codePointBefore(content, lo)), lo);
        } else if (!backwards && hi < content.length()) {
            content.delete(hi, hi + Character.charCount(Character.codePointAt(content, hi)));
        } else {
            return;
        }

        final String text  = content.toString();
        final int    caret = rdeCursor(content);

        mCommittedText  = text.substring(0, caret);
        mCommittedAfter = text.substring(caret);

        rdeTrace("sendKeyEvent " + (backwards ? "DEL" : "FORWARD_DEL") + " mirrored");
        notifyImeOfChange();
    }

    @Override
    public boolean commitText(CharSequence text, int newCursorPosition) {
        rdeTrace("commitText('" + text + "', " + newCursorPosition + ") BEFORE");
        if (!super.commitText(text, newCursorPosition)) {
            return false;
        }
        rdeTrace("commitText AFTER");
        updateText();
        return true;
    }

    /**
     * RDE: Android 14's replaceText, the call Gboard makes to put a picked
     * suggestion (or its autocorrection) in place of the word it replaces.
     *
     * BaseInputConnection does this edit itself, on the editable, through its own
     * replaceTextInternal: not through commitText, so the overrides here never saw
     * it and the document never heard of it. The suggestion strip showed, and
     * picking from it changed nothing in the field (the engine's next report then
     * re-seeded the mirror from the document, undoing the pick in the keyboard's
     * copy too). SwiftKey and Samsung Keyboard pick with commitText, which is why
     * only Gboard failed. Reconciled as every other edit is. Compiled against API
     * 34+; a device older than that never calls it.
     */
    @Override
    public boolean replaceText(int start, int end, CharSequence text, int newCursorPosition,
                               android.view.inputmethod.TextAttribute textAttribute) {
        rdeTrace("replaceText(" + start + ", " + end + ", '" + text + "', " + newCursorPosition + ") BEFORE");
        final boolean ok = super.replaceText(start, end, text, newCursorPosition, textAttribute);
        rdeTrace("replaceText AFTER ok=" + ok);

        if (ok) {
            updateText();
        }

        return ok;
    }

    /**
     * RDE: one forward delete, as a key the editor already understands. For what
     * a keyboard deletes past the edge of the window this connection holds.
     */
    private void rdeForwardDelete() {
        SDLActivity.onNativeKeyDown(KeyEvent.KEYCODE_FORWARD_DEL);
        SDLActivity.onNativeKeyUp(KeyEvent.KEYCODE_FORWARD_DEL);
    }

    @Override
    public boolean setComposingText(CharSequence text, int newCursorPosition) {
        rdeTrace("setComposingText('" + text + "', " + newCursorPosition + ") BEFORE");

        if (!super.setComposingText(text, newCursorPosition)) {
            return false;
        }

        rdeTrace("setComposingText AFTER");
        updateText();
        return true;
    }

    // RDE: the calls that move the SELECTION or the composing span. Each is
    // reconciled like an edit: a caret the keyboard moved is a caret the document
    // must follow, or the keyboard's next edit lands somewhere it did not mean.
    @Override
    public boolean setComposingRegion(int start, int end) {
        rdeTrace("setComposingRegion(" + start + ", " + end + ") BEFORE");
        final boolean ok = super.setComposingRegion(start, end);
        rdeTrace("setComposingRegion AFTER ok=" + ok);

        if (ok) {
            updateText();
        }

        return ok;
    }

    @Override
    public boolean finishComposingText() {
        rdeTrace("finishComposingText BEFORE");
        final boolean ok = super.finishComposingText();
        rdeTrace("finishComposingText AFTER ok=" + ok);

        if (ok) {
            updateText();
        }

        return ok;
    }

    @Override
    public boolean setSelection(int start, int end) {
        rdeTrace("setSelection(" + start + ", " + end + ") BEFORE");

        // Acknowledged, not applied: the caret stays where the user tapped. NOT
        // re-announced here either — the keyboard's very next call sets its word
        // around the caret, and the update that call produces is the one that
        // tells it where the caret really is (inside that word, which it accepts).
        if (rdeIsWordPickupJump(start, end)) {
            rdeTrace("setSelection REFUSED (word pickup after a tap, caret stays at " + mTapCaret + ")");

            // ...and announced once the keyboard's own follow-up calls have run
            // (posted behind them), so it knows the real caret even if it does not
            // claim the word straight away.
            if (mTargetView != null) {
                mTargetView.post(new Runnable() {
                    @Override
                    public void run() {
                        notifyImeOfChange();
                    }
                });
            }

            return true;
        }

        final boolean ok = super.setSelection(start, end);
        rdeTrace("setSelection AFTER ok=" + ok);

        if (ok) {
            updateText();
        }

        return ok;
    }

    @Override
    public boolean deleteSurroundingText(int beforeLength, int afterLength) {
        rdeTrace("deleteSurroundingText(" + beforeLength + ", " + afterLength + ") BEFORE");

        // What lies past the window this connection holds still belongs to the
        // DOCUMENT: a long field's mirror is only a window around the caret, and a
        // password's is empty on purpose. That part goes to the document directly,
        // after the part the editable can describe.
        final Editable content = getEditable();
        int extraBefore = beforeLength;
        int extraAfter  = afterLength;

        if (content != null) {
            int a = Selection.getSelectionStart(content);
            int b = Selection.getSelectionEnd(content);

            if (a < 0) { a = content.length(); }
            if (b < 0) { b = a; }

            final int lo = Math.min(a, b);
            final int hi = Math.max(a, b);

            extraBefore = Math.max(0, beforeLength - lo);
            extraAfter  = Math.max(0, afterLength - (content.length() - hi));
        }

        final boolean ok = super.deleteSurroundingText(beforeLength, afterLength);
        updateText();

        for (int i = 0; i < extraBefore; i++) {
            nativeGenerateScancodeForUnichar('\b');
        }

        for (int i = 0; i < extraAfter; i++) {
            rdeForwardDelete();
        }

        if (extraBefore > 0 || extraAfter > 0) {
            mLastSentUptime = SystemClock.uptimeMillis();
        }

        rdeTrace("deleteSurroundingText AFTER extraBefore=" + extraBefore + " extraAfter=" + extraAfter);
        return ok || extraBefore > 0 || extraAfter > 0;
    }

    @Override
    public boolean deleteSurroundingTextInCodePoints(int beforeLength, int afterLength) {
        rdeTrace("deleteSurroundingTextInCodePoints(" + beforeLength + ", " + afterLength + ") BEFORE");
        final boolean ok = super.deleteSurroundingTextInCodePoints(beforeLength, afterLength);
        updateText();
        return ok;
    }

    /**
     * RDE: MAKE THE DOCUMENT MATCH THE EDITABLE — all of it, wherever it changed,
     * and the caret too.
     *
     * The editable is the field as the keyboard sees and edits it, exactly as a
     * real text field's buffer is. mCommittedText + mCommittedAfter is what the
     * DOCUMENT holds, split at the document's caret. After any keyboard call the
     * two are compared and the document is brought level, in this order:
     *
     *   1. the smallest changed region, found from both ends;
     *   2. the document's caret moved to the END of that region (a caret move,
     *      queued through SDL like the text — see nativeRdeMoveCaret);
     *   3. one backspace per UTF-16 unit of the old region (the unit an Android
     *      backspace event removes — see _rde_ui_text_editor_backspace_bytes);
     *   4. the new region committed;
     *   5. the caret moved to where the keyboard left the editable's.
     *
     * This replaces a diff that could only express an edit BEHIND the caret: N
     * backspaces, then text. Every keyboard behaviour that touches anything else —
     * adopting the word under the caret, moving its own cursor, replacing a word
     * that straddles the caret, a correction after it — had to be special-cased
     * or corrupted the text ("0kg" -> "0kkg", and a mid-word backspace deleting
     * the wrong letter, measured on Gboard and on SwiftKey). Here the keyboard can
     * do anything a real text field allows and the document follows.
     */
    protected void updateText() {
        final Editable content = getEditable();

        if (content == null) {
            return;
        }

        final String text     = content.toString();
        final int    caret    = rdeCursor(content);
        final String old      = mCommittedText + mCommittedAfter;
        final String before0  = mCommittedText;
        final String after0   = mCommittedAfter;
        int          docCaret = mCommittedText.length();
        boolean      sent     = false;

        if (!text.equals(old)) {
            final int oldLen = old.length();
            final int newLen = text.length();
            final int max    = Math.min(oldLen, newLen);

            int p = 0;

            while (p < max && old.charAt(p) == text.charAt(p)) {
                p++;
            }

            // Never split a surrogate pair: the region starts at a whole codepoint.
            if (p > 0 && Character.isHighSurrogate(old.charAt(p - 1))) {
                p--;
            }

            int s = 0;

            while (s < max - p && old.charAt(oldLen - 1 - s) == text.charAt(newLen - 1 - s)) {
                s++;
            }

            // ...and ends at one.
            if (s > 0 && Character.isLowSurrogate(old.charAt(oldLen - s))) {
                s--;
            }

            final int    oldEnd   = oldLen - s;
            final int    newEnd   = newLen - s;
            final String inserted = text.substring(p, newEnd);

            if (RDE_IME_TRACE) {
                android.util.Log.i(RDE_IME_TAG, "updateText reconcile"
                    + " | old='" + old + "' docCaret=" + docCaret
                    + " new='" + text + "' caret=" + caret
                    + " region=[" + p + "," + oldEnd + ") -> '" + inserted + "'");
            }

            // An edit: whatever the keyboard does with the caret from here on is
            // its own business, not a pickup.
            mTapPending = false;

            rdeMoveDocCaret(old, docCaret, oldEnd);

            for (int i = oldEnd - p; i > 0; i--) {
                nativeGenerateScancodeForUnichar('\b');
            }

            docCaret = p;
            sent     = true;

            if (!inserted.isEmpty()) {
                final int took = rdeSendText(inserted);

                // A single-line field took a RETURN as "done": the keyboard is going
                // away and the break was never inserted. The mirror becomes what the
                // document actually holds — everything up to the break.
                if (took < inserted.length()) {
                    final String kept = old.substring(0, p) + inserted.substring(0, took) + old.substring(oldEnd);
                    final int    at   = p + took;

                    rdeRememberSent(before0, after0);
                    mCommittedText  = kept.substring(0, at);
                    mCommittedAfter = kept.substring(at);
                    notifyImeOfChange();
                    return;
                }

                docCaret = newEnd;
            }
        }

        if (caret != docCaret) {
            rdeMoveDocCaret(text, docCaret, caret);
            sent = true;
        }

        if (sent) {
            rdeRememberSent(before0, after0);
        }

        mCommittedText  = text.substring(0, caret);
        mCommittedAfter = text.substring(caret);

        // RDE: the IME's model of this field has to be told the cursor moved, or it
        // stops suggesting after the first word.
        notifyImeOfChange();
    }

    // RDE: move the document's caret from _from to _to, both UTF-16 offsets into
    // _text, as a codepoint count — the unit both sides agree on exactly.
    private void rdeMoveDocCaret(String text, int from, int to) {
        if (from == to) {
            return;
        }

        final int delta = to > from ? text.codePointCount(from, to) : -text.codePointCount(to, from);

        if (delta != 0) {
            nativeRdeMoveCaret(delta);
        }
    }

    /**
     * RDE: send text to the document at its caret. Returns how many UTF-16 units it
     * took: all of them, unless a single-line field took a RETURN as "done".
     *
     * Emitted in runs separated by line breaks rather than as one string, because a
     * line break cannot travel through the text channel at all — SDL drops a text
     * event that begins with a control character, so an IME that commits "word\n"
     * in a single call would lose the break. It goes as a RETURN key instead, which
     * is the only thing the editor turns into a newline.
     */
    private int rdeSendText(String pendingText) {
        final boolean dispatching = SDLActivity.dispatchingKeyEvent();
        final boolean multiline   = RdeIme.isMultiline();

        int segmentStart = 0;

        for (int offset = 0; offset < pendingText.length(); ) {
            final int codePoint = pendingText.codePointAt(offset);
            final int units     = Character.charCount(codePoint);

            if (codePoint == '\n') {
                // The run in front of the break goes FIRST, and unconditionally: the
                // letters typed before it are not the break and the user did type them.
                if (offset > segmentStart) {
                    nativeCommitText(pendingText.substring(segmentStart, offset), 0);
                }

                segmentStart = offset + units;

                // A single-line field keeps SDL's behaviour: RETURN dismisses the
                // keyboard and the break itself is discarded.
                if (!multiline && SDLActivity.onNativeSoftReturnKey()) {
                    return offset;
                }

                if (!dispatching) {
                    nativeGenerateScancodeForUnichar('\n');
                }
            } else if (!dispatching && codePoint > 0 && codePoint < 128) {
                /* Higher code points don't generate simulated scancodes */
                nativeGenerateScancodeForUnichar((char)codePoint);
            }

            offset += units;
        }

        if (segmentStart < pendingText.length()) {
            nativeCommitText(pendingText.substring(segmentStart), 0);
        }

        return pendingText.length();
    }

    // RDE: move the document's caret by a number of CODEPOINTS (negative: back).
    // Queued as an SDL event behind the text already sent, so it lands in order.
    // Implemented in rde_mobile.c.
    static native void nativeRdeMoveCaret(int codePoints);

    public static native void nativeCommitText(String text, int newCursorPosition);

    public static native void nativeGenerateScancodeForUnichar(char c);
}

