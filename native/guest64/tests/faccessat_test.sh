#!/bin/sh
# Host test of the image-root faccessat fallback (x86-64 host, real files).
#   sh tests/faccessat_test.sh [api]     (default 36, the Android 16 release of upstream issue #250)
#
# The syscall numbers, the helpers (access_by_open, maps_root_at) and the decision come out of run64.c itself, so
# the test follows the source: a change of the runner's answer shows up here.
set -eu
cd "$(dirname "$0")"
API=${1:-36}
SRC=../$API/run64.c
[ -f "$SRC" ] || { echo "no $SRC"; exit 1; }
T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT

# the syscall numbers (the first enum of run64.c)
sed -n '/^enum {$/,/^};$/p' $SRC | sed -n '1,/^};$/p' > $T/enums.inc

# the two helpers the decision uses (17 has a third one, for the execute probe)
{ sed -n '/^static int maps_root_at(/,/^}/p' $SRC
  sed -n '/^static int access_by_open(/,/^}/p' $SRC
  sed -n '/^static int xok_by_mode(/,/^}/p' $SRC; } > $T/helpers.inc

# the decision itself: the probe, the fallback and the kernel's own answer, out of the NR_faccessat case
awk '/case NR_faccessat: \{/{f=1} f && /long r = S4\(nr, a\[0\], h1, a\[2\], a\[3\]\);/{p=1} p{print} p && /^ *return r;$/{exit}' \
  $SRC > $T/decision.inc

if ! grep -q 'access_by_open' $T/decision.inc; then
  echo "the NR_faccessat case of $SRC has no access_by_open fallback"; exit 1
fi
if ! grep -q 'r == -2 /\*ENOENT\*/' $T/decision.inc; then
  echo "the fallback of $SRC does not answer a failed ENOENT probe (issue #250)"; exit 1
fi

cp faccessat_test.c $T/
cc -O1 -g -fsanitize=address -Wall -Wno-unused-function -Wno-unused-variable -I$T -I. -o $T/t $T/faccessat_test.c
"$T/t"
