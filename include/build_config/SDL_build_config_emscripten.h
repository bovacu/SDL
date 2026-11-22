/*
  Simple DirectMedia Layer
  Copyright (C) 1997-2025 Sam Lantinga <slouken@libsdl.org>

  This software is provided 'as-is', without any express or implied
  warranty.  In no event will the authors be held liable for any damages
  arising from the use of this software.

  Permission is granted to anyone to use this software for any purpose,
  including commercial applications, and to alter it and redistribute it
  freely, subject to the following restrictions:

  1. The origin of this software must not be misrepresented; you must not
     claim that you wrote the original software. If you use this software
     in a product, an acknowledgment in the product documentation would be
     appreciated but is not required.
  2. Altered source versions must be plainly marked as such, and must not be
     misrepresented as being the original software.
  3. This notice may not be removed or altered from any source distribution.
*/

/**
 *  \file SDL_build_config_emscripten.h
 *
 *  RDE: the Emscripten configuration RDE's builder compiles SDL with (SDL_RDE_BUILD; docs/web_port_design.md in RDE).
 *  SDL's own Emscripten builds generate theirs with CMake (CMakeLists.txt's EMSCRIPTEN branch), which RDE's builder
 *  does not run, so this is written by hand from that branch: the Emscripten drivers CMake picks, Emscripten's libc
 *  (musl) for the rest. RDE's choices, as in its other configs: no SDL audio (miniaudio plays, through Web Audio), no
 *  HIDAPI, no OpenGL ES. The GPU is the WebGPU backend of libsdl-org/SDL#16020 (this fork's web-port branch carries
 *  it): SDL_GPU_WEBGPU and SDL_VIDEO_WEBGPU, the surface made on the canvas by SDL_emscriptenwgpu_dawn.cpp, the WebGPU
 *  functions from Emscripten's emdawnwebgpu port, which the program's link takes (--use-port=emdawnwebgpu).
 *  Threads are pthreads either way: a threaded build (-pthread, __EMSCRIPTEN_PTHREADS__) has Emscripten's threads,
 *  Web Workers over shared memory; a single-threaded one compiles the same files over Emscripten's pthread stubs, where
 *  a mutex costs nothing and a thread cannot start (SDL_CreateThread fails, which RDE's single-threaded build never
 *  asks for).
 */

#ifndef SDL_build_config_emscripten_h_
#define SDL_build_config_emscripten_h_
#define SDL_build_config_h_

/* General platform specific identifiers */
#include <SDL3/SDL_platform_defines.h>

#define HAVE_GCC_ATOMICS 1

#define HAVE_FLOAT_H 1
#define HAVE_STDARG_H 1
#define HAVE_STDDEF_H 1
#define HAVE_STDINT_H 1

/* Emscripten's C library (musl) */
#define HAVE_LIBC 1
#ifdef HAVE_LIBC

#define HAVE_ALLOCA_H 1
#define HAVE_ICONV_H 1
#define HAVE_INTTYPES_H 1
#define HAVE_LIMITS_H 1
#define HAVE_MALLOC_H 1
#define HAVE_MATH_H 1
#define HAVE_MEMORY_H 1
#define HAVE_SIGNAL_H 1
#define HAVE_STDIO_H 1
#define HAVE_STDLIB_H 1
#define HAVE_STRINGS_H 1
#define HAVE_STRING_H 1
#define HAVE_SYS_TYPES_H 1
#define HAVE_WCHAR_H 1

#define HAVE_MALLOC 1
#define HAVE_GETENV 1
#define HAVE_SETENV 1
#define HAVE_PUTENV 1
#define HAVE_UNSETENV 1
#define HAVE_ABS 1
#define HAVE_BCOPY 1
#define HAVE_MEMSET 1
#define HAVE_MEMCPY 1
#define HAVE_MEMMOVE 1
#define HAVE_MEMCMP 1
#define HAVE_WCSLEN 1
#define HAVE_WCSNLEN 1
#define HAVE_WCSSTR 1
#define HAVE_WCSCMP 1
#define HAVE_WCSNCMP 1
#define HAVE_WCSTOL 1
#define HAVE_STRLEN 1
#define HAVE_STRNLEN 1
/* RDE: SDL's own strlcpy and strlcat in an AddressSanitizer build. musl's strlcpy copies a word at a time,
   reading up to three bytes past its source's end (never past its page: harmless), and Emscripten's
   AddressSanitizer C library, which keeps word-at-a-time reads out of strlen, stpcpy, memchr and memcmp, keeps
   strlcpy's: the first SDL_strlcat of a short literal stopped the page as an overflow (strlcat copies with
   strlcpy). SDL's are a byte at a time. */
#if !defined(__SANITIZE_ADDRESS__)
#define HAVE_STRLCPY 1
#define HAVE_STRLCAT 1
#endif
#define HAVE_STRPBRK 1
#define HAVE_INDEX 1
#define HAVE_RINDEX 1
#define HAVE_STRCHR 1
#define HAVE_STRRCHR 1
#define HAVE_STRSTR 1
#define HAVE_STRTOK_R 1
#define HAVE_STRTOL 1
#define HAVE_STRTOUL 1
#define HAVE_STRTOLL 1
#define HAVE_STRTOULL 1
#define HAVE_STRTOD 1
#define HAVE_ATOI 1
#define HAVE_ATOF 1
#define HAVE_STRCMP 1
#define HAVE_STRNCMP 1
#define HAVE_VSSCANF 1
#define HAVE_VSNPRINTF 1
#define HAVE_ACOS 1
#define HAVE_ACOSF 1
#define HAVE_ASIN 1
#define HAVE_ASINF 1
#define HAVE_ATAN 1
#define HAVE_ATANF 1
#define HAVE_ATAN2 1
#define HAVE_ATAN2F 1
#define HAVE_CEIL 1
#define HAVE_CEILF 1
#define HAVE_COPYSIGN 1
#define HAVE_COPYSIGNF 1
#define HAVE_COS 1
#define HAVE_COSF 1
#define HAVE_EXP 1
#define HAVE_EXPF 1
#define HAVE_FABS 1
#define HAVE_FABSF 1
#define HAVE_FLOOR 1
#define HAVE_FLOORF 1
#define HAVE_FMOD 1
#define HAVE_FMODF 1
#define HAVE_ISINF 1
#define HAVE_ISINFF 1
#define HAVE_ISINF_FLOAT_MACRO 1
#define HAVE_ISNAN 1
#define HAVE_ISNANF 1
#define HAVE_ISNAN_FLOAT_MACRO 1
#define HAVE_LOG 1
#define HAVE_LOGF 1
#define HAVE_LOG10 1
#define HAVE_LOG10F 1
#define HAVE_LROUND 1
#define HAVE_LROUNDF 1
#define HAVE_MODF 1
#define HAVE_MODFF 1
#define HAVE_POW 1
#define HAVE_POWF 1
#define HAVE_ROUND 1
#define HAVE_ROUNDF 1
#define HAVE_SCALBN 1
#define HAVE_SCALBNF 1
#define HAVE_SIN 1
#define HAVE_SINF 1
#define HAVE_SQRT 1
#define HAVE_SQRTF 1
#define HAVE_TAN 1
#define HAVE_TANF 1
#define HAVE_TRUNC 1
#define HAVE_TRUNCF 1
#define HAVE_FSEEKO 1
#define HAVE_SIGACTION 1
#define HAVE_SA_SIGACTION 1
#define HAVE_ST_MTIM 1
#define HAVE_SETJMP 1
#define HAVE_NANOSLEEP 1
#define HAVE_GMTIME_R 1
#define HAVE_LOCALTIME_R 1
#define HAVE_NL_LANGINFO 1
#define HAVE_SYSCONF 1
#define HAVE_CLOCK_GETTIME 1
#define HAVE_GETPAGESIZE 1
#define HAVE_POLL 1
#define HAVE__EXIT 1

#endif /* HAVE_LIBC */

/* Allow disabling of major subsystems: RDE's (miniaudio plays; no HIDAPI, which the browser has no device access for) */
#define SDL_AUDIO_DISABLED 1
#define SDL_AUDIO_DRIVER_DUMMY 1
#define SDL_HIDAPI_DISABLED 1
#define SDL_HAPTIC_DUMMY 1

/* CMake's Emscripten drivers */
#define SDL_JOYSTICK_EMSCRIPTEN 1
#define SDL_JOYSTICK_VIRTUAL 1
#define SDL_SENSOR_DUMMY 1
#define SDL_LOADSO_DUMMY 1
#define SDL_THREAD_PTHREAD 1
#define SDL_THREAD_PTHREAD_RECURSIVE_MUTEX 1
#define SDL_TIME_UNIX 1
#define SDL_TIMER_UNIX 1
#define SDL_VIDEO_DRIVER_EMSCRIPTEN 1
#define SDL_VIDEO_DRIVER_DUMMY 1
#define SDL_VIDEO_DRIVER_OFFSCREEN 1
#define SDL_VIDEO_RENDER_GPU 1
#define SDL_VIDEO_WEBGPU 1
#define SDL_GPU_WEBGPU 1
#define SDL_POWER_EMSCRIPTEN 1
#define SDL_FILESYSTEM_EMSCRIPTEN 1
#define SDL_FSOPS_POSIX 1
#define SDL_CAMERA_DRIVER_EMSCRIPTEN 1
#define SDL_CAMERA_DRIVER_DUMMY 1
#define SDL_PROCESS_DUMMY 1
#define SDL_DIALOG_DUMMY 1
#define SDL_TRAY_DUMMY 1

/* No x86 or ARM intrinsics of SDL's own: wasm SIMD reaches SSE2's headers through -msse2, which SDL's blitters do not need */
#define SDL_DISABLE_SSE3 1
#define SDL_DISABLE_SSE4_1 1
#define SDL_DISABLE_SSE4_2 1
#define SDL_DISABLE_AVX 1
#define SDL_DISABLE_AVX2 1
#define SDL_DISABLE_AVX512F 1
#define SDL_DISABLE_MMX 1
#define SDL_DISABLE_LSX 1
#define SDL_DISABLE_LASX 1
#define SDL_DISABLE_NEON 1

#endif /* SDL_build_config_emscripten_h_ */
