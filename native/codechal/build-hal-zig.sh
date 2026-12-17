#!/bin/sh
# Builds the codec passthrough plugin (libstagefrighthw.so, host codecs for the guest's media codec service) for the four guest ABIs, no NDK:
#   sh build-hal-zig.sh
# The libraries the plugin needs are stubs that only carry names and sonames; the guest's own libc, liblog, libdl and libutils resolve them
# at load time. libutils is there for three C++ symbols (android::String8 and VectorImpl::add: the plugin's role list is a Vector<String8>).
set -e
ZIG=${ZIG:-zig}
command -v "$ZIG" >/dev/null 2>&1 || ZIG="python3 -m ziglang"
cd "$(dirname "$0")"
A=../../app/src/main/assets/engines
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
LIBC_FUNCS="memcpy memset memcmp strlen strcmp strncmp snprintf malloc calloc free socket connect close read write send poll fcntl pipe2 clock_gettime pthread_create pthread_join pthread_mutex_init pthread_mutex_lock pthread_mutex_unlock pthread_cond_init pthread_cond_wait pthread_cond_broadcast"
stub() {   # target soname file-with-symbols
  $ZIG cc -target "$1" -w -fno-builtin -fno-sanitize=undefined -nostdlib -shared -fPIC -Wl,-soname,"$2" -Wl,--build-id=none -o "$T/$2" "$3"
}
build() {   # target output
  tgt=$1; out=$2
  for f in $LIBC_FUNCS; do echo "void $f(void) { for (;;) {} }"; done > "$T/libc_stub.c"
  stub "$tgt" libc.so "$T/libc_stub.c"
  echo "void __android_log_print(void) {} void __system_property_get(void) {}" > "$T/liblog_stub.c"
  stub "$tgt" liblog.so "$T/liblog_stub.c"
  echo "void dlopen(void) {} void dlsym(void) {}" > "$T/libdl_stub.c"
  stub "$tgt" libdl.so "$T/libdl_stub.c"
  cat > "$T/libutils_stub.c" <<'STUB'
void s8_ctor(void) __asm__("_ZN7android7String8C1EPKc");
void s8_dtor(void) __asm__("_ZN7android7String8D1Ev");
void vec_add(void) __asm__("_ZN7android10VectorImpl3addEPKv");
void s8_ctor(void) {}
void s8_dtor(void) {}
void vec_add(void) {}
STUB
  stub "$tgt" libutils.so "$T/libutils_stub.c"
  mkdir -p "$(dirname "$out")"
  # zig build-lib (not cc): only it links its compiler-rt into a -nostdlib library, and the 32-bit targets need it
  # (64-bit division, soft float). The stubs are inputs so the library records them as dependencies.
  $ZIG build-lib -target "$tgt" -dynamic -fcompiler-rt -OReleaseSmall -fno-stack-protector -fno-unwind-tables -fstrip \
    -fsoname=libstagefrighthw.so -femit-bin="$out" -cflags -ffreestanding -fvisibility=hidden -Wall -Wextra -Wno-unused-parameter -Wno-unused-function -- \
    omx_plugin.c "$T/liblog.so" "$T/libdl.so" "$T/libutils.so" "$T/libc.so"
  echo "built $out ($(wc -c < "$out") bytes)"
}
build arm-linux-androideabi "$A/common/libstagefrighthw.aemu_host.so"
build aarch64-linux-android "$A/common/libstagefrighthw.aemu_host64.so"
build x86-linux-android "$A/common-x86/libstagefrighthw.aemu_host.so"
build x86_64-linux-android "$A/common-x86_64/libstagefrighthw.aemu_host.so"
