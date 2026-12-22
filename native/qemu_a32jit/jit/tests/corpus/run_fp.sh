#!/bin/bash
CC=arm-linux-gnueabihf-gcc; pass=0; fail=0; mkdir -p out
for src in ${@:-fpx neonx vecx}; do
  for fl in "-mthumb -O2" "-marm -O2" "-mthumb -O3" "-marm -O3" "-mthumb -O0"; do
    tag=$(echo "$fl" | tr -d ' -'); exe=out/$src.fp.$tag
    $CC -static -nostdlib -nostartfiles -ffreestanding -fno-stack-protector -fno-pic -no-pie -march=armv7-a -mfpu=neon-vfpv4 -mfloat-abi=hard $fl -o $exe $src.c -lgcc 2>out/$src.fp.$tag.cc.log || { echo "BUILD FAIL $src $fl"; head -3 out/$src.fp.$tag.cc.log; fail=$((fail+1)); continue; }
    timeout 20 qemu-arm $exe > $exe.ref 2>&1; rr=$?
    timeout 60 qemu-aarch64 ../../jrun $exe > $exe.jit 2>$exe.err; rj=$?
    if [ $rr -eq $rj ] && cmp -s $exe.ref $exe.jit; then pass=$((pass+1)); else fail=$((fail+1)); echo "MISMATCH $src [$fl] ref_rc=$rr jit_rc=$rj"; head -c 200 $exe.err; echo; fi
  done
done
echo "fp corpus pass=$pass fail=$fail"
