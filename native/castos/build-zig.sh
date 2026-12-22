#!/bin/sh
# CastOS vendor stand-ins (glibc armhf; the guest has glibc 2.19). Needs: pip install ziglang
set -e
cd "$(dirname "$0")"
OUT=../../app/src/main/assets/engines/castos
mkdir -p "$OUT"
# -z lazy: glibc 2.19 takes .rel.plt to follow .rel.dyn directly when binding at once; lld puts unwind tables between them
build() { python3 -m ziglang cc -target arm-linux-gnueabihf.2.19 -shared -fPIC -O2 -s -fvisibility=hidden -Wl,-z,lazy -Wl,-soname,$1 -o "$OUT/$1" $2 -ldl; }
build libaemu_castfb.so castfb.c
build libaemu_caststubs.so "caststubs.c castshm.c castnet.c castamp.c"
# the animation player: static (musl), so the guest's libc does not matter
python3 -m ziglang cc -target arm-linux-musleabihf -static -Os -s -o "$OUT/aemu_bootanim" bootanim.c -lm
