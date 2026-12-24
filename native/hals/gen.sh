#!/bin/bash
api=$1; A=${AOSP:?}/$api; cd $A; rm -rf gen; mkdir gen
R="-r android.hardware:hardware_interfaces -r android.hidl:system_libhidl/transport"
pk() { # root prefix
  (cd $1 && find . -name '*.hal' | xargs -n1 dirname | sort -u | sed 's#^\./##') | while read d; do v=${d##*/}; p=${d%/*}; echo "$2.$(echo $p | tr / .)@$v"; done; }
L="$(pk system_libhidl/transport android.hidl; cd hardware_interfaces; find audio graphics sensors power keymaster health soundtrigger broadcastradio media -name '*.hal' 2>/dev/null | xargs -n1 dirname | sort -u | grep -E '/[0-9]+\.[0-9]+$' | while read d; do echo "android.hardware.$(echo ${d%/*} | tr / .)@${d##*/}"; done)"
ok=0; bad=0
for p in $L; do if hb/hidl-gen -o gen -L c++-headers $R $p >/dev/null 2>>hb/gen.log; then ok=$((ok+1)); else bad=$((bad+1)); echo "  fail $p"; fi; done
echo "api $api: $ok packages, $bad failed"
