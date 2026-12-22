#!/bin/sh
# usage: all.sh <harness> <count> <seed>...   -- runs every differential suite, prints one line each
H=$1; N=$2; shift 2
run() { python3 "$@" >/dev/null || { echo "GEN-ERROR $*"; return; }; printf '%-34s ' "$*"; qemu-aarch64 "$H" vec.bin 0 2>&1 | tail -1; }
for s in "$@"; do
  run gen.py $N $s; run gen.py $N $s flags; run gen.py $N $s media
  run gen_t.py $N $s; run gen_t.py $N $s flags; run gen_t.py $N $s media
  for i in arm thumb; do run gen_fp.py $N $s $i; run gen_neon.py $N $s $i; done
done
