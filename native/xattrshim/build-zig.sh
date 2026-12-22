#!/bin/sh
# Fallback build of libaemuxattr.so without the NDK: zig cc (LLVM), the same recipe as native/guestshim/build-zig.sh.
# The shim is freestanding (raw syscalls); its only libc import is __errno, which comes from a stub libc.so with a
# LIBC-versioned symbol (the guest's real libc.so is used at run time; the stub is never shipped). Main build path: build.sh.
set -eu
ZIG=${ZIG:-python3 -m ziglang}
SRC=${2:-xattr_shim.c}
OUT=${1:-../../app/src/main/assets/engines/common/libaemuxattr.so}
mkdir -p "$(dirname "$OUT")"
STUB=$(mktemp -d)
trap 'rm -rf "$STUB"' EXIT
cat > "$STUB/libc.c" <<'C'
int *__errno(void) { static int e; return &e; }
char **environ;
C
echo 'LIBC { global: __errno; environ; };' > "$STUB/libc.map"
T="--target=thumb-linux-musleabi -mcpu=cortex_a8 -mfloat-abi=softfp"
$ZIG cc $T -fPIC -shared -nostdlib -ffreestanding -fno-builtin -Os \
    -Wl,--version-script,"$STUB/libc.map" -Wl,-soname,libc.so -o "$STUB/libc_stub.so" "$STUB/libc.c"
$ZIG cc $T -Os -fPIC -shared -nostdlib -ffreestanding -fno-builtin -fvisibility=hidden -fno-stack-protector \
    -fno-exceptions -fno-unwind-tables -fno-asynchronous-unwind-tables \
    -Wl,--hash-style=sysv -Wl,-z,norelro -Wl,--build-id=none -Wl,--no-undefined -Wl,-z,max-page-size=4096 -Wl,-s -L"$STUB" \
    -Wl,-soname,libaemuxattr.so -o "$OUT" "$SRC" -lc_stub
if grep -q __aeabi_ "$OUT"; then echo "error: $OUT imports __aeabi_* (libgcc helper)" >&2; exit 1; fi
ls -l "$OUT"
