#!/bin/sh
# selinux64.h against a running aemuseld, on the host.
set -e
cd "$(dirname "$0")/../.."
[ -x build/aemuseld ] || ./build.sh
ROOT=$(mktemp -d /tmp/aemu_n64.XXXXXX)
mkdir -p $ROOT/system/bin; : > $ROOT/system/bin/zygote
printf '/system/bin/zygote\t--\tu:object_r:zygote_exec:s0\n/system(/.*)?\tu:object_r:system_file:s0\n' > $ROOT/fc
gcc -g -w tests/native64/test_se64.c -o build/test_se64
for MODE in enforcing permissive; do
  SOCK=$ROOT/s_$MODE
  ${DAEMON:-./build/aemuseld} --sock $SOCK --mode $MODE --initial-enforce 1 --policy tests/policy/mini.bin --init-pid 1 --file-contexts $ROOT/fc >/dev/null 2>&1 &
  DPID=$!
  sleep 0.5
  echo "== $MODE"
  timeout 60 ./build/test_se64 $SOCK $ROOT $MODE | grep -v "^ok" || true
  kill $DPID 2>/dev/null
done
rm -rf $ROOT
