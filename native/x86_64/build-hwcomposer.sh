#!/bin/sh
# hwcomposer.default.so (HWC2 framebuffer composer, native/hwcomposer/hwcomposer.c) for an x86-64 guest:
#   sh build-hwcomposer.sh [out]    (default: engines/common-x86_64/vendor#lib64#hw#hwcomposer.default.so)
set -eu
H=$(cd "$(dirname "$0")" && pwd)
export ABI=${ABI:-x86_64}
LIB=lib64; [ "$ABI" = x86 ] && LIB=lib
OUT=${1:-$H/../../app/src/main/assets/engines/common-$ABI/vendor#$LIB#hw#hwcomposer.default.so}
ZB_BY_PATH=1 sh "$H/zig-bionic.sh" "$OUT" hwcomposer.default.so "$H/../hwcomposer/hwcomposer.c"
