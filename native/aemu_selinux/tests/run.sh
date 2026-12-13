#!/bin/sh
# Builds the policy fixture and the library (host gcc) and runs both test programs.
# Needs: checkpolicy, gcc, libselinux1-dev (only for the libselinux test).
set -e
cd "$(dirname "$0")/.."
(cd tests/policy && checkpolicy -M -c 30 -o mini.bin mini.conf >/dev/null && checkpolicy -M -c 30 -o mini_aosp_init.bin mini_aosp_init.conf >/dev/null)
./build.sh
CC="gcc -fPIC" OUT=build_pic ./build.sh
SEP=third_party/libsepol/include
gcc -g -w -I $SEP tests/test_core.c build/libaemusel.a -o build/test_core -lpthread
./build/test_core
gcc -g -w -I $SEP tests/test_boot.c build/libaemusel.a -o build/test_boot -lpthread
./build/test_boot
gcc -g -w -I $SEP tests/test_txn.c build/libaemusel.a -o build/test_txn -lpthread
./build/test_txn | tail -1
gcc -O1 -g -w -fPIC -shared -I $SEP tests/preload.c build_pic/libaemusel.a -o build/preload.so -ldl -lpthread -Wl,--exclude-libs,ALL
gcc -g -w tests/test_libselinux.c -o build/test_ls -lselinux
LD_PRELOAD=$PWD/build/preload.so ./build/test_ls 2>&1 | grep -v deprecated

# the same libselinux test through the daemon: another process owns the policy, tasks and status page
gcc -O1 -g -w -fPIC -shared -DRPC -I $SEP tests/preload.c build_pic/libaemusel_client.a -o build/preload_rpc.so -ldl -lpthread
rm -f /tmp/aemusel_test.sock
./build/aemuseld --sock /tmp/aemusel_test.sock --mode enforcing >/dev/null 2>&1 &
DPID=$!
trap 'kill $DPID 2>/dev/null; pkill -f "aemuseld --sock /tmp/aemusel_rpc" 2>/dev/null' EXIT
sleep 0.4
AEMUSEL_SOCK=/tmp/aemusel_test.sock LD_PRELOAD=$PWD/build/preload_rpc.so timeout 60 ./build/test_ls 2>&1 | grep -v deprecated | sed 's/^libselinux/libselinux (via daemon)/'
kill $DPID
gcc -g -w -I $SEP tests/test_rpc.c build_pic/libaemusel_client.a -o build/test_rpc -lpthread 2>/dev/null
timeout 120 ./build/test_rpc 2>/dev/null | tail -1
