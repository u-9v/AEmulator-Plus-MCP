#!/bin/sh
# The GLES bridge for CastOS (glibc 2.19 armhf), installed in the guest as libEGL.so and libGLESv2.so.
# Ubuntu Touch ships its own build of the same source:  sh build-castos-zig.sh ../../app/src/main/assets/engines/ubuntutouch/libaemu_castgl.so
# Needs: pip install ziglang; the Khronos EGL / GLES headers (apt: libegl-dev libgles-dev, or KHR_INC=dir).
set -eu
cd "$(dirname "$0")"
OUT=${1:-../../app/src/main/assets/engines/castos/libaemu_castgl.so}
KHR=${KHR_INC:-/usr/include}
W=$(mktemp -d); trap 'rm -rf "$W"' EXIT
for d in EGL GLES GLES2 GLES3 KHR; do [ -d "$KHR/$d" ] && ln -s "$KHR/$d" "$W/$d"; done
# -z lazy: see ../castos/build-zig.sh (glibc 2.19 and lld's relocation layout)
python3 -m ziglang cc -target arm-linux-gnueabihf.2.19 -shared -fPIC -O2 -s -fvisibility=hidden -fno-stack-protector \
  -D_GNU_SOURCE -U_FORTIFY_SOURCE -Wno-unused-function -I "$W" -I . \
  -Wl,-z,lazy -Wl,-soname,libEGL.so -o "$OUT" castgl.c -lpthread -ldl
ls -l "$OUT"
