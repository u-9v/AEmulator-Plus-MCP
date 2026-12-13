#!/bin/sh
# The patched qemu-arm (tests/qemu/README) against the daemon: a 32-bit ARM guest program does what libselinux does.
# Usage: QEMU=/path/to/qemu-arm tests/qemu/run.sh
set -e
cd "$(dirname "$0")/../.."
QEMU=${QEMU:?set QEMU to the patched qemu-arm}
ROOT=$(mktemp -d /tmp/aemu_guest.XXXXXX)
SOCK=$ROOT.sock
mkdir -p $ROOT/system/bin $ROOT/dev $ROOT/proc $ROOT/sys
arm-linux-gnueabihf-gcc -static -O1 -w tests/qemu/guest_test.c -o $ROOT/system/bin/zygote
cp $ROOT/system/bin/zygote $ROOT/system/bin/shell
cp $ROOT/system/bin/zygote $ROOT/system/bin/denied
cp $ROOT/system/bin/zygote $ROOT/system/bin/plain
cp tests/policy/mini.bin $ROOT/sepolicy
cat > $ROOT/file_contexts <<'FC'
/system/bin/zygote	--	u:object_r:zygote_exec:s0
/system/bin/shell	--	u:object_r:shell_exec:s0
/system/bin/denied	--	u:object_r:secret_prop:s0
/system(/.*)?	u:object_r:system_file:s0
FC
${DAEMON:-./build/aemuseld} --sock $SOCK --mode ${MODE:-enforcing} --initial-enforce 1 --policy $ROOT/sepolicy --init-pid 1 \
  --file-contexts $ROOT/file_contexts --label-store $ROOT.labels --log $ROOT.avc >/dev/null 2>&1 &
DPID=$!
trap 'kill $DPID 2>/dev/null; rm -rf $ROOT $ROOT.sock $ROOT.labels' EXIT
sleep 0.5
run() { prog=$1; shift; GUEST_SELINUX_SOCK=$SOCK GUEST_SELINUX_MODE=${MODE:-enforcing} timeout 60 $QEMU -L $ROOT $ROOT$prog "$@"; }
echo "--- zygote (init -> zygote by type_transition on the file's label)"
run /system/bin/zygote full ${MODE:-enforcing}
echo "--- shell"
printf 'context: '; run /system/bin/shell ctx
echo "--- plain system_file runs as init? (no transition)"
cp $ROOT/system/bin/plain $ROOT/system/bin/plain2
printf 'context: '; run /system/bin/plain ctx
echo "--- denied: init may not execute secret_prop (exit 126 when enforcing, 0 when permissive)"
set +e; run /system/bin/denied ctx; echo "exit status $?"
echo "--- avc log"; cat $ROOT.avc | head -5
