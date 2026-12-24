#!/bin/sh
# evdevid.so, the touch preload of an Ubuntu Touch guest (see evdevid.c): zig cc, armhf glibc (xenial has 2.23).
#   sh build-evdevid.sh [output]     (default: ../../app/src/main/assets/engines/ubuntutouch/evdevid.so)
set -eu
ZIG=${ZIG:-python3 -m ziglang}
HERE=$(dirname "$0")
OUT=${1:-$HERE/../../app/src/main/assets/engines/ubuntutouch/evdevid.so}
$ZIG cc -target arm-linux-gnueabihf.2.19 -shared -fPIC -O2 -s -fvisibility=hidden -o "$OUT" "$HERE/evdevid.c" -ldl
ls -l "$OUT"
