#!/bin/bash
# usage: prof.sh [fp]  -> host/guest instruction expansion per corpus program (profile mode)
mode=${1:-int}; tot_g=0; tot_h=0
if [ $mode = fp ]; then progs="fpx neonx vecx"; pat="out/%s.fp.%s"; flavs="mthumbO2 marmO2 mthumbO3"; else progs="sha sortx mathx vmx strx"; pat="out/%s.%s"; flavs="mthumbO2 marmO2 mthumbOs"; fi
for p in $progs; do for f in $flavs; do
  exe=$(printf $pat $p $f); [ -f $exe ] || continue
  out=$(JRUN_PROF=1 timeout 120 qemu-aarch64 ../../jrun $exe 2>&1 >/dev/null | grep PROF)
  g=$(echo "$out" | sed -E 's/.* guest=([0-9]+).*/\1/'); h=$(echo "$out" | sed -E 's/.* host=([0-9]+).*/\1/')
  printf "%-8s %-9s %s\n" $p $f "$out"
  tot_g=$((tot_g+g)); tot_h=$((tot_h+h))
done; done
python3 -c "print('TOTAL guest=%d host=%d ratio=%.3f' % ($tot_g, $tot_h, $tot_h/max(1,$tot_g)))"
