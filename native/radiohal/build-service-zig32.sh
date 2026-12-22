#!/bin/sh
# Builds the HIDL radio HAL for a 32-bit-only firmware (armv7, no NDK needed): sh build-service-zig32.sh [output]
# Speaks binder protocol 8 (64-bit structs), which is what a 32-bit program gets on the native engine unless the firmware's libbinder
# was built with BINDER_IPC_32BIT (the service logs "binder protocol 7" and does not register in that case).
set -e
ZIG=${ZIG:-zig}
command -v "$ZIG" >/dev/null 2>&1 || ZIG="python3 -m ziglang"
cd "$(dirname "$0")"
OUT=${1:-../../app/src/main/assets/engines/radio-hal/arm32/vendor#bin#hw#android.hardware.radio@1.0-service.aemu}
mkdir -p "$(dirname "$OUT")"
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
TARGET="-target arm-linux-androideabi -mcpu=cortex_a7 -mfloat-abi=soft"

LIBC_FUNCS="memcpy memset strlen strncmp open close read ioctl mmap usleep poll socket connect _exit __libc_init"
for f in $LIBC_FUNCS; do echo "void $f(void) { for (;;) {} }"; done > "$T/libc_stub.c"
echo "void __android_log_print(void) {}" > "$T/liblog_stub.c"
for n in c log; do
  $ZIG cc $TARGET -w -fno-builtin -fno-sanitize=undefined -nostdlib -shared -fPIC -Wl,-soname,lib$n.so -Wl,--build-id=none \
      -o "$T/lib$n.so" "$T/lib${n}_stub.c"
done

$ZIG cc $TARGET -O2 -fPIE -fno-sanitize=undefined -ffreestanding -nostdlib -fno-stack-protector -fno-unwind-tables -fno-asynchronous-unwind-tables \
  -Wall -Wextra -Wno-unused-parameter -Wno-unused-function -pie -Wl,--dynamic-linker=/system/bin/linker -Wl,--build-id=none \
  -Wl,--hash-style=both -Wl,-z,now -Wl,-z,relro -Wl,-z,max-page-size=4096 -Wl,--gc-sections -Wl,-e,_start -Wl,-s \
  -o "$OUT" radio_service.c "$T/liblog.so" "$T/libc.so"
echo "built $OUT ($(wc -c < "$OUT") bytes)"
