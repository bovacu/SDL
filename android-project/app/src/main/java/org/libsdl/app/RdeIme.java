package org.libsdl.app;

import android.content.Context;
import android.text.InputType;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;

/**
 * RDE's half of the on-screen keyboard.
 *
 * It lives in org.libsdl.app rather than com.rde.app because everything it needs
 * to touch — SDLActivity.mTextEdit, SDLDummyEdit.setInputType — is
 * package-private. A NEW FILE in SDL's package rather than edits spread through
 * SDL's own, so upgrading SDL has nothing to merge here.
 *
 * Two jobs, both things SDL leaves undone:
 *
 *   1. RECONFIGURE A LIVE SESSION. SDL only pushes the input type at the IME
 *      through showTextInput, and SDL_StartTextInputWithProperties skips that
 *      call whenever the keyboard is already up. So a field type set while the
 *      user is typing is stored by SDL and never delivered — moving from a
 *      description field to an amount field kept the full QWERTY until the
 *      keyboard was dismissed. restartInput re-runs the input connection against
 *      the live session, which swaps the layout in place with no hide/show
 *      flicker.
 *
 *   2. TELL THE IME WHAT THE FIELD SAYS. SDL hands the IME a detached, permanently
 *      empty EditText as the editable. Every keyboard builds its suggestion strip
 *      from getTextBeforeCursor()/getExtractedText(), which read exactly that —
 *      so there was nothing to suggest from and no strip appeared. RDE pushes a
 *      window of the focused editor's text here and SDLDummyEdit seeds the
 *      connection with it.
 */
public class RdeIme {

    // Mirrors RDE_KEYBOARD_TYPE_ in rde.h. Kept in the same order.
    private static final int TYPE_TEXT     = 0;
    private static final int TYPE_NAME     = 1;
    private static final int TYPE_EMAIL    = 2;
    private static final int TYPE_USERNAME = 3;
    private static final int TYPE_PASSWORD = 4;
    private static final int TYPE_NUMBER   = 5;

    // What was last delivered to the IME, and to WHICH view. reconfigure()
    // compares against these so a per-frame call from the engine costs nothing
    // and, more importantly, does not restart the input session for no reason — a
    // restart while the user has the emoji pane open drops them back to letters.
    //
    // The view is part of the key because SDL creates its dummy edit lazily: the
    // first reconfigure for a session usually arrives before the view exists, and
    // must not be remembered as delivered.
    private static SDLDummyEdit sAppliedEdit        = null;
    private static int          sAppliedInputType   = -1;
    private static boolean      sAppliedSuggestions = true;
    private static boolean      sAppliedMultiline   = false;

    // Whether the CURRENT field wants suggestions. Read by
    // SDLDummyEdit.onCreateInputConnection when it builds the EditorInfo.
    private static volatile boolean sSuggestions = true;

    // What KIND of field is focused, one of the TYPE_* above. Kept separately from
    // the input type because the EditorInfo flags need to tell a SENSITIVE field
    // from one that merely turned the suggestion strip off — see applyImeOptions.
    private static volatile int sKeyboardType = TYPE_TEXT;

    // Whether the CURRENT field accepts more than one line. Read in the same
    // place, and for the same reason: the EditorInfo built for a NEW input
    // connection has to describe the field that is actually focused, or the enter
    // key behaves as whatever the previous field wanted.
    private static volatile boolean sMultiline = false;

    // A window of the focused field's text, split at the cursor. Two strings
    // rather than a string plus an index so no UTF-16 offset has to be computed
    // on the native side, where the document is UTF-8 and the cursor is a byte
    // offset — the cursor is simply before.length().
    //
    // One immutable holder, published as a single volatile write, so the reader
    // can never see a `before` from one field paired with an `after` from the
    // next.
    private static final class Surrounding {
        final String before;
        final String after;
        Surrounding(String b, String a) { before = b; after = a; }
    }

    private static volatile Surrounding sSurrounding = new Surrounding("", "");

    /**
     * Called by SDLDummyEdit. Whether the current field opted into suggestions.
     */
    static boolean suggestionsEnabled() {
        return sSuggestions;
    }

    // Set once the engine has configured a field (reconfigure).
    private static volatile boolean sConfigured = false;

    /**
     * The input type for a NEW input connection: RDE's, once the engine has
     * configured a field, else what SDL asked for.
     *
     * reconfigure() returns early when SDLDummyEdit does not exist yet — the
     * first field after the app starts — assuming SDL's showTextInput would carry
     * the type. It does not: SDL builds its own (0x4001, sentences + suggestions),
     * so that whole first session ignored the field's settings. Measured on a
     * Galaxy S23: the session typed into had inputType=0x4001 with no restart
     * after it, while a later field got 0x84001 six milliseconds after the same
     * 0x4001. Taken from here, every connection carries the field's own type.
     */
    static int connectionInputType(SDLDummyEdit edit, int sdlInputType) {
        if (!sConfigured) {
            return sdlInputType;
        }

        final int type = androidInputType(sKeyboardType, sSuggestions, sMultiline);

        // What reconfigure compares against, so it does not restart a session
        // that already has this type.
        sAppliedEdit        = edit;
        sAppliedInputType   = type;
        sAppliedSuggestions = sSuggestions;
        sAppliedMultiline   = sMultiline;

        return type;
    }

    /**
     * Called by SDLDummyEdit and SDLInputConnection. Whether the current field
     * takes more than one line, which decides what RETURN means: a line break, or
     * an action key that dismisses the keyboard.
     */
    static boolean isMultiline() {
        return sMultiline;
    }

    /**
     * Called by SDLDummyEdit. Text immediately before the cursor in the focused
     * field, possibly truncated at the far end.
     */
    static String textBeforeCursor() {
        return sSurrounding.before;
    }

    /**
     * Called by SDLDummyEdit. Text immediately after the cursor.
     */
    static String textAfterCursor() {
        return sSurrounding.after;
    }

    /**
     * Called from native (rde_android_ime_set_surrounding_text) whenever the
     * focused field or its contents change. A WINDOW, not the whole document: an
     * IME only ever suggests from the word around the cursor, and a code editor's
     * document is not something to copy across the JNI boundary on every
     * keystroke.
     */
    public static void setSurroundingText(String before, String after) {
        final String b = before != null ? before : "";
        final String a = after  != null ? after  : "";

        sSurrounding = new Surrounding(b, a);

        // AND CORRECT THE LIVE SESSION, not just the next one.
        //
        // Staging this for the next onCreateInputConnection is not enough. The
        // keyboard is holding an editable RIGHT NOW and suggesting from it, and it
        // only learns about edits it made itself — BaseInputConnection.sendKeyEvent
        // does not touch the editable, so every backspace an IME delivers as
        // KEYCODE_DEL (SwiftKey does) leaves that copy holding text the document no
        // longer has. Compose against it and deleted words come back: clear a field
        // to its placeholder, type one letter, and the old word reappears because
        // the IME "corrected" the letter into what it still thought was there.
        final SDLDummyEdit edit = SDLActivity.mTextEdit;

        if (edit == null) {
            return;
        }

        edit.post(new Runnable() {
            @Override
            public void run() {
                if (SDLActivity.mTextEdit != edit || !(edit.ic instanceof SDLInputConnection)) {
                    return;
                }

                SDLInputConnection sdlIc = (SDLInputConnection)edit.ic;

                // ONLY WHEN IT ACTUALLY DIFFERS. When the IME itself made the edit,
                // its editable already matches and re-seeding would clear the
                // composing region it is mid-way through — turning a fix for stale
                // text into a keyboard that forgets the word being typed on every
                // keystroke.
                final boolean matched = sdlIc.rdeMatches(b, a);

                // RDE: DIAGNOSTIC ONLY — see RDE_IME_TRACE in SDLInputConnection.
                //
                // This runs on the UI thread through edit.post, while the engine
                // edits the document on the game thread and the IME's own edits
                // reach the engine as queued events. The two directions are
                // therefore async against each other, and the ORDER of these lines
                // against the connection's own trace is the thing worth reading:
                // a re-seed landing between a keyboard edit and the engine applying
                // it moves the mirror out from under the diff.
                //
                // Behind RDE_IME_TRACE like the rest: it was unconditional, which
                // wrote everything typed into any field to logcat in shipped builds.
                if (SDLInputConnection.RDE_IME_TRACE) {
                    android.util.Log.i("RdeIme", "setSurroundingText"
                        + " | before='" + b + "'"
                        + " after='"    + a + "'"
                        + " matched="   + matched);
                }

                if (matched) {
                    sdlIc.rdeCaughtUp();
                    return;
                }

                // Written by the engine before it reached what this connection has
                // since sent it: re-seeding from it would undo that under the
                // keyboard. The engine reports again once it catches up.
                if (sdlIc.rdeIsStaleReport(b, a)) {
                    if (SDLInputConnection.RDE_IME_TRACE) {
                        android.util.Log.i("RdeIme", "setSurroundingText STALE, ignored");
                    }

                    return;
                }

                // ONLY THE CARET MOVED: move it, and do NOT re-seed.
                //
                // This is the common case — every tap into existing text — and
                // routing it through rdeSeed was corrupting the document. setText()
                // on an identical string still reads to Android as the field having
                // been replaced, so it answers with invalidateInput; the keyboard
                // reloads, claims the word under the caret as a composing region and
                // moves its own cursor to the END of that word. mCommittedText still
                // describes the caret the engine asked for, so the next composing
                // edit is diffed against the wrong split and the characters the
                // cursor skipped over come back as "newly typed".
                //
                // Measured on a mid-word backspace in "…50kg + 0kg": the caret went
                // to 34 behind the engine's back, and deleting the '0' committed a
                // 'k' instead, giving "0kkg". See RDE_IME_TRACE.
                if (sdlIc.rdeTextMatches(b, a)) {
                    sdlIc.rdeMoveCursor(b.length());
                    return;
                }

                sdlIc.rdeSeed(b, a);

                Context context = SDL.getContext();

                if (context == null) {
                    return;
                }

                InputMethodManager imm =
                    (InputMethodManager)context.getSystemService(Context.INPUT_METHOD_SERVICE);

                if (imm != null) {
                    // Composing region reported as absent (-1, -1): whatever the IME
                    // was building no longer relates to the text underneath it.
                    imm.updateSelection(edit, b.length(), b.length(), -1, -1);
                }
            }
        });
    }

    /**
     * Called from native (rde_android_ime_reconfigure). Re-applies the field's
     * input type and suggestion policy to a keyboard that is already on screen.
     */
    public static void reconfigure(final int rdeKeyboardType, final boolean suggestions,
                                   final boolean multiline) {
        final int inputType = androidInputType(rdeKeyboardType, suggestions, multiline);

        sSuggestions  = suggestions;
        sMultiline    = multiline;
        sKeyboardType = rdeKeyboardType;
        sConfigured   = true;

        final SDLDummyEdit edit = SDLActivity.mTextEdit;

        // No view yet. Nothing to restart, and nothing to record: the type reaches
        // the IME the normal way, through SDL's showTextInput, when the keyboard
        // is first raised — and the next call, once the view exists, must still
        // apply.
        if (edit == null) {
            return;
        }

        // Nothing to do — and importantly, no restart. See sAppliedEdit.
        if (edit == sAppliedEdit && inputType == sAppliedInputType && suggestions == sAppliedSuggestions
            && multiline == sAppliedMultiline) {
            return;
        }

        sAppliedEdit        = edit;
        sAppliedInputType   = inputType;
        sAppliedSuggestions = suggestions;
        sAppliedMultiline   = multiline;

        // The IME lives on the UI thread; this arrives on SDL's.
        edit.post(new Runnable() {
            @Override
            public void run() {
                if (SDLActivity.mTextEdit != edit) {
                    return;   // torn down between the post and here
                }

                edit.setInputType(inputType);

                Context context = SDL.getContext();

                if (context == null) {
                    return;
                }

                InputMethodManager imm =
                    (InputMethodManager)context.getSystemService(Context.INPUT_METHOD_SERVICE);

                if (imm != null) {
                    // Re-runs onCreateInputConnection, so the IME re-reads the
                    // EditorInfo — the new input type AND the freshly seeded
                    // text. Does not hide or re-show the keyboard.
                    imm.restartInput(edit);
                }
            }
        });
    }

    /**
     * RDE_KEYBOARD_TYPE_ to android.text.InputType flags.
     *
     * Deliberately a re-implementation of the switch in SDL's
     * Android_ShowScreenKeyboard rather than a call into it: that one is C, and
     * the flags it builds are only reachable through the code path we are here to
     * work around. Keep the two in agreement.
     */
    private static int androidInputType(int rdeKeyboardType, boolean suggestions, boolean multiline) {
        int type;

        switch (rdeKeyboardType) {
            case TYPE_NAME:
                type = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PERSON_NAME
                     | InputType.TYPE_TEXT_FLAG_CAP_WORDS;
                break;

            case TYPE_EMAIL:
                type = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS;
                break;

            case TYPE_USERNAME:
                type = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_NORMAL;
                break;

            case TYPE_PASSWORD:
                type = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;
                break;

            case TYPE_NUMBER:
                // DECIMAL and SIGNED so an amount field can hold "-12.50". The
                // keypad shows the separator the locale uses.
                type = InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL
                     | InputType.TYPE_NUMBER_FLAG_SIGNED;
                break;

            case TYPE_TEXT:
            default:
                type = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_NORMAL
                     | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES;
                break;
        }

        // Only meaningful on TYPE_CLASS_TEXT — a number pad has nothing to
        // complete — and never on a password, whatever the field asked for.
        final boolean isText = (type & InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_TEXT;

        if (suggestions && isText && rdeKeyboardType != TYPE_PASSWORD) {
            // NOTE FOR ANYONE CHASING A MID-WORD EDITING BUG HERE. Clearing this
            // flag was tried as a fix and MEASURED NOT TO WORK, so do not try it
            // again without new evidence.
            //
            // With suggestions on, the keyboard claims the word under the caret as
            // a composing region and moves its own cursor to that word's END on
            // every tap into existing text — so a backspace deletes the last letter
            // of the word rather than the character the user pointed at. Dropping
            // AUTO_CORRECT does NOT stop that; only TYPE_TEXT_FLAG_NO_SUGGESTIONS
            // does, and that removes the strip too. A field that wants the caret
            // obeyed should therefore turn suggestions OFF
            // (rde_ui_text_editor_show_suggestions), which is a per-field choice
            // rather than something to decide for every app from in here.
            //
            // The text is no longer CORRUPTED either way: SDLInputConnection
            // applies a composing region that spans the caret properly instead of
            // running it through a diff that cannot describe it.
            type |= InputType.TYPE_TEXT_FLAG_AUTO_CORRECT;
        } else if (isText) {
            // NO_SUGGESTIONS is the flag that actually removes the strip; leaving
            // AUTO_CORRECT off only stops the correction.
            type |= InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        }

        // MULTI_LINE is what makes Return insert a break rather than fire the
        // action key. Text fields only: a number pad has no line breaks to insert
        // and a password must stay on one line.
        if (isText && rdeKeyboardType != TYPE_PASSWORD && multiline) {
            type |= InputType.TYPE_TEXT_FLAG_MULTI_LINE;
        }

        return type;
    }

    /**
     * Called by SDLDummyEdit while it fills in the EditorInfo for a new input
     * connection. Suppresses the keyboard's personalised learning when the field
     * opted out — the part that would otherwise put a licence key in the user's
     * dictionary and offer it back in another app.
     *
     * API 26+; older devices simply do not have the flag.
     */
    static int applyImeOptions(int imeOptions) {
        // A PASSWORD, not merely a field that turned the strip off.
        //
        // This used to key off sSuggestions, and it made every opted-out field look
        // sensitive: Gboard shows its INCOGNITO indicator for exactly this flag, so
        // turning suggestions off to stop the keyboard hijacking the caret also put
        // the whole app into a visible private mode. That is alarming and untrue —
        // a shopping list is not a password box.
        //
        // The protection stays where it was written for. The comment above is about
        // a licence key reaching the user's dictionary, and that is a property of
        // the FIELD'S KIND, not of whether someone wanted a suggestion strip.
        if (sKeyboardType == TYPE_PASSWORD && android.os.Build.VERSION.SDK_INT >= 26) {
            imeOptions |= EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING;
        }

        // A MULTI-LINE field has no action to offer, so the enter key has to stay
        // an enter key.
        //
        // Android turns Return into whatever imeOptions asks for — Done, Go, Send
        // — and the default action DISMISSES the keyboard. On a field that accepts
        // paragraphs that is the one thing Return must not do: there is then no
        // way left to type a second line. NO_ENTER_ACTION tells the IME to leave
        // the key alone.
        if (sMultiline) {
            imeOptions &= ~EditorInfo.IME_MASK_ACTION;
            imeOptions |= EditorInfo.IME_ACTION_NONE | EditorInfo.IME_FLAG_NO_ENTER_ACTION;
        }

        return imeOptions;
    }

    /**
     * Called from native (rde_android_ime_reset) when RDE stops text input.
     *
     * The next focus raises the keyboard through SDL's own showTextInput, which
     * applies SDL's idea of the input type — so anything remembered here is stale
     * from that moment. Without this, re-focusing a field of the SAME kind after a
     * dismiss would match the remembered state, skip the restart, and leave the
     * IME running on SDL's flags.
     */
    public static void reset() {
        sAppliedEdit      = null;
        sAppliedInputType = -1;
        sAppliedMultiline = false;
        sMultiline        = false;
        sSurrounding      = new Surrounding("", "");
    }

    private RdeIme() { }
}
