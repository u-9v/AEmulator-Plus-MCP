#!/bin/sh
# hwservicemanager.c for a 32-bit-only firmware (Android 16, kernel 36), with zig; see build-hwsm.sh.
set -e
ZIG=${ZIG:-python3 -m ziglang}
cd "$(dirname "$0")"
OUT=${1:-../../../app/src/main/assets/engines/n64-36/arm32/system#bin#aemu-hwservicemanager}
mkdir -p "$(dirname "$OUT")"
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
TARGET="-target arm-linux-androideabi -mcpu=cortex_a9 -marm -mfloat-abi=softfp"
FUNCS="malloc realloc free memcpy memset memcmp strlen strcmp strncmp strchr open close read ioctl mmap usleep opendir readdir closedir __system_property_set _exit __libc_init __aeabi_memcpy __aeabi_memcpy4 __aeabi_memcpy8 __aeabi_memset __aeabi_memset4 __aeabi_memset8 __aeabi_memclr __aeabi_memclr4 __aeabi_memclr8"
for f in $FUNCS; do echo "void $f(void) { for (;;) {} }"; done > "$T/libc_stub.c"
echo "void __android_log_print(void) {}" > "$T/liblog_stub.c"
for n in c log; do
  $ZIG cc $TARGET -w -fno-builtin -fno-sanitize=undefined -nostdlib -shared -fPIC -Wl,-soname,lib$n.so -Wl,--build-id=none -o "$T/lib$n.so" "$T/lib${n}_stub.c"
done
$ZIG cc $TARGET -O2 -fPIE -fno-sanitize=undefined -ffreestanding -nostdlib -fno-stack-protector -fno-unwind-tables -fno-asynchronous-unwind-tables \
  -Wall -Wextra -Wno-unused-parameter -pie -Wl,--dynamic-linker=/system/bin/linker -Wl,--build-id=none \
  -Wl,--hash-style=both -Wl,-z,now -Wl,-z,relro -Wl,--gc-sections -Wl,-e,_start -Wl,-s \
  -o "$OUT" hwservicemanager.c "$T/liblog.so" "$T/libc.so"
echo "built $OUT"
