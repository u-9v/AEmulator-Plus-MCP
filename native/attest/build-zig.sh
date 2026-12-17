#!/bin/sh
# libaemu_attest.so for arm32 and arm64 guests, without the NDK: zig cc against code-less libc/libdl stubs
# (the guest's bionic provides the real ones), like native/guestshim/build-guard.sh.
set -eu
ZIG=${ZIG:-python3 -m ziglang}
HERE=$(cd "$(dirname "$0")" && pwd)
OUT=${1:-$HERE/../../app/src/main/assets/attest}
STUB=$(mktemp -d); trap 'rm -rf "$STUB"' EXIT
printf 'char *getenv(const char *n){return 0;} void *malloc(unsigned long n){return 0;} void free(void *p){} long write(int f,const void *b,unsigned long n){return 0;}\n' > "$STUB/c.c"
printf 'void *dlopen(const char *p,int f){return 0;} void *dlsym(void *h,const char *n){return 0;}\n' > "$STUB/d.c"
for abi in arm32 arm64; do
  if [ $abi = arm32 ]; then T="--target=thumb-linux-musleabi -mcpu=cortex_a8 -mfloat-abi=softfp"; else T="--target=aarch64-linux-musl"; fi
  $ZIG cc $T -fPIC -shared -nostdlib -ffreestanding -fno-builtin -w -Wl,-soname,libc.so -o "$STUB/libc.so" "$STUB/c.c"
  $ZIG cc $T -fPIC -shared -nostdlib -ffreestanding -fno-builtin -w -Wl,-soname,libdl.so -o "$STUB/libdl.so" "$STUB/d.c"
  $ZIG cc $T -D__ANDROID_STUB__ -Os -fPIC -shared -nostdlib -ffreestanding -fno-builtin -fvisibility=hidden -fno-stack-protector \
    -fno-unwind-tables -fno-asynchronous-unwind-tables -Wl,--hash-style=both -Wl,--build-id=none -Wl,--no-undefined \
    -Wl,-z,max-page-size=16384 -Wl,-s -Wl,-soname,libaemu_attest.so -L"$STUB" -o "$OUT/libaemu_attest.$abi.so" \
    "$HERE/attest_rot.c" -l:libc.so -l:libdl.so
done
