#!/bin/sh
# aemuseld as a static executable with zig cc (musl), the way the other natives of the project are built; needs no libc on the phone.
#   pip install ziglang ; sh build-zig.sh [target] [out]      (default: aarch64-linux-musl -> app/.../arm64-v8a/libaemuseld.so)
set -eu
cd "$(dirname "$0")"
TARGET=${1:-aarch64-linux-musl}
OUT=${2:-../../app/src/main/jniLibs/arm64-v8a/libaemuseld.so}
ZIG=${ZIG:-python3 -m ziglang}
SEP=third_party/libsepol
mkdir -p "$(dirname "$OUT")"
# shellcheck disable=SC2046
$ZIG cc --target=$TARGET -Os -static -w -DHAVE_REALLOCARRAY -D_GNU_SOURCE -I $SEP/include -I $SEP/src -I $SEP/cil/include \
  $(ls $SEP/src/*.c $SEP/cil/src/*.c) src/aemusel_cil.c src/aemusel.c src/aemusel_fs.c src/aemusel_label.c src/aemusel_task.c src/aemusel_server.c \
  src/aemusel_sockclass.c src/aemuseld.c -Wl,--build-id=none -s -o "$OUT" -lpthread
ls -l "$OUT"
