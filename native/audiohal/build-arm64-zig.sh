#!/bin/sh
# audio_hal_v2.c for arm64 bionic guests, without the NDK (zig cc). Output: the module TreeFixer installs for a firmware
# that runs its own HIDL audio 7.x HAL, which calls stream slots the older engine module keeps private state in.
set -eu
ZIG=${ZIG:-python3 -m ziglang}
H=$(cd "$(dirname "$0")" && pwd)
OUT=${1:-$H/../../app/src/main/assets/engines/common/audio.primary.hidl7.so}
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
# libc stub: bionic expects these names with the version LIBC
SYMS="open close read write ioctl calloc free clock_gettime clock_nanosleep memcpy memset __errno"
for s in $SYMS; do echo "void $s(void) {}"; done > "$T/libc.c"
echo "LIBC { global: $(echo $SYMS | tr ' ' ';'); };" > "$T/libc.map"
F="--target=aarch64-linux-musl -fPIC -shared -nostdlib -ffreestanding -fno-builtin"
$ZIG cc $F -Wl,--version-script,"$T/libc.map" -Wl,-soname,libc.so -o "$T/libc.so" "$T/libc.c"
$ZIG cc $F -Os -s -fvisibility=hidden -fno-stack-protector -DAEMU_BIONIC -I"$H" \
    -Wl,--build-id=none -Wl,--hash-style=both -Wl,-z,max-page-size=16384 -Wl,-soname,audio.primary.default.so \
    -o "$OUT" "$H/audio_hal_v2.c" "$T/libc.so"
