#!/bin/bash
# run.sh : build the whole matrix, resumable (log of finished groups in $LOG); stops itself before the 300 s tool limit
export ZIG="python3 -m ziglang"; cd "$(dirname "$0")"; LOG=${LOG:-/tmp/aemu-hals.log}; touch $LOG; end=$((SECONDS+${BUDGET:-240}))
for abi in x86 x86_64 arm32; do for api in 30 26 27 28 29 31 33 34 35 36 37; do for hal in sensors power keymaster gralloc composer audio; do
  [ $hal = power ] && [ $api -ge 35 ] && continue
  if [ $abi != arm32 ]; then
    case $hal in composer|audio) [ $api = 29 -o $api = 30 ] && continue;; gralloc) [ $api -ge 30 ] && continue;; esac
  fi
  grep -q "^$api $abi $hal " $LOG && continue
  [ $SECONDS -ge $end ] && { echo "... more to do"; exit 0; }
  timeout $((end - SECONDS + 45)) python3 build.py $api $abi $hal > /tmp/aemu-hals.one 2>&1; rc=$?
  [ $rc = 124 ] && { echo "... more to do (cut in $api $abi $hal)"; exit 0; }
  head -1 /tmp/aemu-hals.one | grep -q . && { grep -A5 "^$api $abi $hal" /tmp/aemu-hals.one >> $LOG || { echo "$api $abi $hal FAILED: crash" >> $LOG; tail -5 /tmp/aemu-hals.one; }; }
  grep -A5 FAILED /tmp/aemu-hals.one | head -6
done; done; done
echo ALLDONE
