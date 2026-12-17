#!/bin/sh
# Builds the IMtkPower stand-in service for arm64 and x86_64, no NDK: sh build-service-zig.sh
# (includes ../radiohal/radio_binder.h). The libraries the program needs are stubs that only carry names and sonames;
# the guest's own libc and liblog resolve them at run time. Same method as ../gnsshal/build-services-zig.sh.
set -e
ZIG=${ZIG:-zig}
command -v "$ZIG" >/dev/null 2>&1 || ZIG="python3 -m ziglang"
cd "$(dirname "$0")"
A=../../app/src/main/assets/engines
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
LIBC_FUNCS="memcpy memset strlen strncmp open close read ioctl mmap usleep poll socket connect _exit __libc_init"
for t in aarch64-linux-android:mtkpower-hal x86_64-linux-android:mtkpower-hal-x86_64; do
  tgt=${t%%:*}; dir=${t##*:}
  for f in $LIBC_FUNCS; do echo "void $f(void) { for (;;) {} }"; done > "$T/c_stub.c"
  $ZIG cc -target "$tgt" -w -fno-builtin -fno-sanitize=undefined -nostdlib -shared -fPIC -Wl,-soname,libc.so -Wl,--build-id=none -o "$T/$tgt-libc.so" "$T/c_stub.c"
  echo "void __android_log_print(void) {}" > "$T/log_stub.c"
  $ZIG cc -target "$tgt" -w -fno-builtin -fno-sanitize=undefined -nostdlib -shared -fPIC -Wl,-soname,liblog.so -Wl,--build-id=none -o "$T/$tgt-liblog.so" "$T/log_stub.c"
  mkdir -p "$A/$dir"
  out="$A/$dir/vendor#bin#hw#aemu-mtkpower"
  $ZIG cc -target "$tgt" -O2 -fPIE -fno-sanitize=undefined -ffreestanding -nostdlib -fno-stack-protector -fno-unwind-tables \
    -fno-asynchronous-unwind-tables -Wall -Wextra -Wno-unused-parameter -Wno-unused-function -pie \
    -Wl,--dynamic-linker=/system/bin/linker64 -Wl,--build-id=none -Wl,--hash-style=both -Wl,-z,now -Wl,-z,relro \
    -Wl,-z,max-page-size=16384 -Wl,--gc-sections -Wl,-e,_start -Wl,-s -o "$out" mtkpower_hidl_service.c "$T/$tgt-liblog.so" "$T/$tgt-libc.so"
  echo "built $out ($(wc -c < "$out") bytes)"
done
