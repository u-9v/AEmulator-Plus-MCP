#!/bin/sh
# Host test of omx_service.c: sh tests/service_test.sh. The launcher runs against fake libraries that export the mangled names it uses and print
# what they are given: the call order, the string / vector layouts, that the IOmx the store gets is the one that was registered.
set -e
ZIG=${ZIG:-zig}
command -v "$ZIG" >/dev/null 2>&1 || ZIG="python3 -m ziglang"
cd "$(dirname "$0")"
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
for n in libhidlbase.so libstagefright_omx.so android.hardware.media.omx@1.0.so; do
  $ZIG cc -target x86_64-linux-gnu -shared -fPIC -w -o "$T/$n" service_fake.c
done
$ZIG cc -target x86_64-linux-gnu -DHOST_TEST -Wall -Wextra -Wno-unused-parameter -fsanitize=undefined -o "$T/svc" ../omx_service.c -ldl
LD_LIBRARY_PATH="$T" "$T/svc" > "$T/out" 2> "$T/err"
cat "$T/out"
fail=0
check() { grep -qF -- "$1" "$T/out" || { echo "FAIL: missing: $1"; fail=1; }; }
check "configureRpcThreadpool 64 0"
check "Omx()"
check "IOmx::registerAsService default self_is_omx=1"
check "OmxStore(omx_ok=1 (ab), owner=default, dirs=/odm/etc,/vendor/etc,/etc, files=media_codecs.xml, profiling=/data/misc/media/media_codecs_profiling_results.xml, cap_ok=1)"
check "IOmxStore::registerAsService default"
check "joinRpcThreadpool"
# order: configure, Omx, register IOmx, store, register store, join
[ "$(awk '{print $1}' "$T/out" | tr '\n' ' ')" = "configureRpcThreadpool Omx() IOmx::registerAsService OmxStore(omx_ok=1 IOmxStore::registerAsService joinRpcThreadpool " ] || { echo "FAIL: call order"; fail=1; }
# a library without an entry point must stop it with a message, not a crash
for n in libstagefright_omx.so; do $ZIG cc -target x86_64-linux-gnu -shared -fPIC -w -o "$T/missing.so" -x c - <<'C'
int unrelated;
C
done
mkdir "$T/bad"; cp "$T/libhidlbase.so" "$T/android.hardware.media.omx@1.0.so" "$T/bad/"; cp "$T/missing.so" "$T/bad/libstagefright_omx.so"
if LD_LIBRARY_PATH="$T/bad" "$T/svc" >/dev/null 2> "$T/err2"; then echo "FAIL: ran with a missing entry point"; fail=1; fi
grep -q "missing entry point" "$T/err2" || { echo "FAIL: no message for the missing entry point"; fail=1; }
[ $fail = 0 ] && echo "service test: all checks passed"
exit $fail
