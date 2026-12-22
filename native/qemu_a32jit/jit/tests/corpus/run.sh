#!/bin/bash
# build every corpus program in several flavours and compare qemu-arm (oracle) with the JIT runner
CC=arm-linux-gnueabihf-gcc
pass=0; fail=0; mkdir -p out
for src in ${@:-sha sortx mathx vmx strx}; do
  for fl in "-mthumb -O0" "-mthumb -O2" "-mthumb -Os" "-marm -O0" "-marm -O2" "-mthumb -O3"; do
    tag=$(echo "$fl" | tr -d ' -')
    exe=out/$src.$tag
    $CC -static -nostdlib -nostartfiles -ffreestanding -fno-stack-protector -fno-pic -no-pie -march=armv7-a -mfpu=vfpv3-d16 -mfloat-abi=hard $fl -o $exe $src.c -lgcc 2>out/$src.$tag.cc.log || { echo "BUILD FAIL $src $fl"; fail=$((fail+1)); continue; }
    timeout 20 qemu-arm $exe > $exe.ref 2>&1; rr=$?
    timeout 30 qemu-aarch64 ../../jrun $exe > $exe.jit 2>$exe.err; rj=$?
    if [ $rr -eq $rj ] && cmp -s $exe.ref $exe.jit; then pass=$((pass+1)); else fail=$((fail+1)); echo "MISMATCH $src [$fl] ref_rc=$rr jit_rc=$rj"; head -c 300 $exe.err; fi
  done
done
echo "corpus pass=$pass fail=$fail"
