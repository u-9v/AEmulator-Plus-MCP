#!/bin/sh
# Builds sound_trigger.primary.aemu.so (guest64/<api>/hal/sound_trigger_stub.c) for Android 14-17 with zig
# (pip install ziglang). The stub libc only gives the linker the names; the guest's bionic provides them.
set -e
cd "$(dirname "$0")"
ZIG=${ZIG:-zig}
command -v "$ZIG" >/dev/null 2>&1 || ZIG="python3 -m ziglang"
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
TARGET="-target aarch64-linux-android"
for f in memcpy memset strcpy; do echo "void $f(void) {}"; done > "$T/c.c"
printf '#include <stddef.h>\nvoid *memcpy(void *, const void *, size_t);\nvoid *memset(void *, int, size_t);\nchar *strcpy(char *, const char *);\n' > "$T/string.h"
$ZIG cc $TARGET -w -fno-builtin -nostdlib -shared -fPIC -Wl,-soname,libc.so -Wl,--build-id=none -o "$T/libc.so" "$T/c.c"
for v in 34 35 36 37; do
  OUT="../../app/src/main/assets/engines/n64-$v-own/vendor#lib64#hw#sound_trigger.primary.aemu.so"
  $ZIG cc $TARGET -Os -fPIC -shared -nostdlib -ffreestanding -fno-builtin -fno-sanitize=undefined -fno-stack-protector -I"$T" \
    -Wl,-soname,sound_trigger.primary.aemu.so -Wl,--build-id=none -Wl,-z,max-page-size=16384 -Wl,-s -o "$OUT" $v/hal/sound_trigger_stub.c "$T/libc.so"
  echo "built $OUT"
done
