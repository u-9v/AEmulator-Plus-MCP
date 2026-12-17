#!/bin/sh
# Host test of attest_rot.c against the system OpenSSL.
set -eu
HERE=$(cd "$(dirname "$0")" && pwd); T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
CRYPTO=$(ldconfig -p | awk '/libcrypto.so.3 /{print $NF; exit}')
gcc -w -shared -fPIC -fvisibility=hidden -o "$T/hook.so" "$HERE/../attest_rot.c" -ldl
gcc -w -o "$T/t" "$HERE/host_test.c" "$CRYPTO"
for s in 1:0 1:1 0:2 1:3; do
  LD_PRELOAD="$T/hook.so" AEMU_ROT="$s:$(printf 'ab%.0s' $(seq 32)):$(printf 'cd%.0s' $(seq 32))" "$T/t" > "$T/c.der"
  python3 "$HERE/check.py" "$T/c.der" "$s"
done
"$T/t" > "$T/c.der"; python3 "$HERE/check.py" "$T/c.der" stock
