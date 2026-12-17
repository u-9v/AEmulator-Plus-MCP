#!/bin/sh
# Builds the OMX service for Android 11 and later (arm64 and x86_64), no NDK: sh build-service-zig.sh
# The libraries the program needs are stubs that only carry names and sonames; the guest's own libc, libdl and liblog resolve them at run time.
set -e
ZIG=${ZIG:-zig}
command -v "$ZIG" >/dev/null 2>&1 || ZIG="python3 -m ziglang"
cd "$(dirname "$0")"
A=../../app/src/main/assets/engines
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
stub() {   # target name soname-less symbols...
  tgt=$1; n=$2; shift 2
  for f in "$@"; do echo "void $f(void) { for (;;) {} }"; done > "$T/${n}_stub.c"
  $ZIG cc -target "$tgt" -w -fno-builtin -fno-sanitize=undefined -nostdlib -shared -fPIC -Wl,-soname,lib$n.so -Wl,--build-id=none -o "$T/$tgt-lib$n.so" "$T/${n}_stub.c"
}
for t in aarch64-linux-android:codec-omx x86_64-linux-android:codec-omx-x86_64; do
  tgt=${t%%:*}; dir=${t##*:}
  stub $tgt c calloc memcpy memset strlen _exit __libc_init
  stub $tgt dl dlopen dlsym dlerror
  stub $tgt log __android_log_print
  mkdir -p "$A/$dir"
  out="$A/$dir/vendor#bin#hw#android.hardware.media.omx@1.0-service.aemu"
  $ZIG cc -target "$tgt" -O2 -fPIE -fno-sanitize=undefined -ffreestanding -nostdlib -fno-stack-protector -fno-unwind-tables \
    -fno-asynchronous-unwind-tables -Wall -Wextra -Wno-unused-parameter -pie \
    -Wl,--dynamic-linker=/system/bin/linker64 -Wl,--build-id=none -Wl,--hash-style=both -Wl,-z,now -Wl,-z,relro \
    -Wl,-z,max-page-size=16384 -Wl,--gc-sections -Wl,-e,_start -Wl,-s -o "$out" omx_service.c \
    "$T/$tgt-libdl.so" "$T/$tgt-liblog.so" "$T/$tgt-libc.so"
  echo "built $out ($(wc -c < "$out") bytes)"
done
