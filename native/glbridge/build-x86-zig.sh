#!/bin/sh
# The GLES bridge for x86 / x86-64 firmware without the NDK: zig cc (LLVM), x86_64-linux-musl or x86-linux-musl (i386), the
# same idea as build64-zig.sh / build32-zig.sh: the imports resolve against stand-in libc/libdl/liblog that carry the LIBC
# version tag the guest's bionic expects (they are not shipped), errno is bionic's __errno(), and thread-locals are
# emulated on pthread keys (the engines go down to API 21, bionic has no ELF TLS before API 29).
#   sh build-x86-zig.sh x86_64|i386 [output]
# Defaults (assets/engines/common-x86_64, installed by TreeFixer next to the other x86-64 engine files; the "system#lib#egl"
# and "system#lib64#egl" names are moved to the kernel's eglDir32 / eglDir, vendor/lib/egl and vendor/lib64/egl from API 26):
#   x86_64  system#lib64#egl#libGLES_aemu.so   (64-bit programs: SurfaceFlinger, system_server, zygote64 apps)
#   i386    system#lib#egl#libGLES_aemu.so     (32-bit programs of the same firmware: zygote_secondary apps, 32-bit services)
# (emutls.c, next to this script: thread-locals on pthread keys, a lookup without a lock)
# Neither has a SwiftShader behind it: guest.c runs in its "solo" mode there (own EGL display and configs, every context on the
# phone's GPU). (g_api.h / h_api.h are the generated ones that sit next to guest.c: gen.py is only needed to change them)
set -eu
ARCH=${1:?x86_64 or i386}
ALIGN=
ZIG=${ZIG:-python3 -m ziglang}
cd "$(dirname "$0")"
case "$ARCH" in
  x86_64) TARGET=x86_64-linux-musl; OUTNAME='system#lib64#egl#libGLES_aemu.so'; PAGE=4096 ;;
  # -mstackrealign: 32-bit x86 firmware up to 4.x calls in with a stack aligned to 4 bytes (Android 2.3.5: system_server died of
  # SIGSEGV on a movdqa), and the compiler otherwise assumes 16. The NDK's x86 builds realign the same way.
  i386)   TARGET=x86-linux-musl;    OUTNAME='system#lib#egl#libGLES_aemu.so';   PAGE=4096; ALIGN=-mstackrealign ;;
  *) echo "unknown architecture $ARCH (x86_64 or i386)" >&2; exit 1 ;;
esac
OUT=${2:-../../app/src/main/assets/engines/common-x86_64/$OUTNAME}
STUB=$(mktemp -d); trap 'rm -rf "$STUB"' EXIT
cat > "$STUB/libc.c" <<'EOT'
#define S(n) void n(void) {}
S(__cxa_finalize) S(__cxa_atexit) S(strlen) S(malloc) S(calloc) S(realloc) S(free) S(strstr)
S(strcmp) S(strncmp) S(memcmp) S(memset) S(memcpy) S(memmove) S(send) S(__system_property_get) S(getprogname) S(open) S(read)
S(close) S(prctl) S(socket) S(connect) S(setsockopt) S(poll) S(abort) S(pthread_once) S(pthread_setspecific)
S(pthread_getspecific) S(pthread_key_create) S(pthread_key_delete) S(pthread_mutex_lock) S(pthread_mutex_unlock)
S(getpid) S(getauxval) S(dladdr) S(memfd_create) S(ioctl)
int *__errno(void) { return 0; }
EOT
echo 'LIBC { global: __cxa_finalize; __cxa_atexit; strlen; malloc; calloc; realloc; free; strstr; strcmp; strncmp; memcmp; memset; memcpy; memmove; send; __system_property_get; getprogname; open; read; close; prctl; socket; connect; setsockopt; poll; abort; pthread_once; pthread_setspecific; pthread_getspecific; pthread_key_create; pthread_key_delete; pthread_mutex_lock; pthread_mutex_unlock; getpid; getauxval; dladdr; memfd_create; ioctl; __errno; };' > "$STUB/libc.map"
echo 'void dlopen(void) {} void dlsym(void) {} void dlerror(void) {}' > "$STUB/dl.c"
echo 'LIBC { global: dlopen; dlsym; dlerror; };' > "$STUB/dl.map"
echo 'int __android_log_print(int p, const char *t, const char *f, ...) { return 0; }' > "$STUB/log.c"
echo 'extern int *__errno(void); int *__errno_location(void) { return __errno(); }' > "$STUB/errno.c"
T="--target=$TARGET -fPIC -shared -nostdlib"
$ZIG cc $T -Os -fno-builtin -Wl,--version-script,"$STUB/libc.map" -Wl,-soname,libc.so -o "$STUB/libc_stub.so" "$STUB/libc.c"
$ZIG cc $T -Os -fno-builtin -Wl,--version-script,"$STUB/dl.map" -Wl,-soname,libdl.so -o "$STUB/libdl_stub.so" "$STUB/dl.c"
$ZIG cc $T -Os -fno-builtin -Wl,-soname,liblog.so -o "$STUB/liblog_stub.so" "$STUB/log.c"
mkdir -p "$(dirname "$OUT")"
$ZIG cc --target=$TARGET $ALIGN -fPIC -shared -O2 -fvisibility=hidden \
  -Wall -Wno-unused-function -fno-stack-protector -femulated-tls -fno-exceptions -fno-unwind-tables -fno-asynchronous-unwind-tables \
  -Wl,-z,lazy -Wl,-z,norelro -Wl,-z,max-page-size=$PAGE -Wl,--build-id=none -Wl,--hash-style=both -Wl,--no-undefined -Wl,-s -Wl,-soname,libGLES_aemu.so \
  -L"$STUB" -o "$OUT" guest.c emutls.c "$STUB/errno.c" -lc_stub -ldl_stub -llog_stub
# the library must carry nothing but bionic's imports: refuse a musl-only one
if readelf --dyn-syms -W "$OUT" | awk '$7=="UND"{print $8}' | grep -E '^(__stack_chk_fail|__errno_location|__memcpy_chk|__sprintf_chk|__snprintf_chk|__fprintf_chk|__clock_gettime64|__emutls_get_address)(@|$)' >&2; then
  echo "error: $OUT imports a musl-only symbol (above)" >&2; exit 1
fi
ls -l "$OUT"
