#!/bin/sh
# aemuseld for the phone: an arm64 executable the app starts from its native library directory (so it is named lib*.so).
#   NDK=/path/to/android-ndk ./build-android.sh [out.so]
set -eu
cd "$(dirname "$0")"
NDK=${NDK:-$ANDROID_NDK_HOME}
CC="$NDK/toolchains/llvm/prebuilt/windows-x86_64/bin/clang"
[ -x "$CC" ] || CC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/clang"
OUT=${1:-../../app/src/main/jniLibs/arm64-v8a/libaemuseld.so}
SEP=third_party/libsepol
T=aarch64-linux-android21
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
for f in $SEP/src/*.c $SEP/cil/src/*.c; do
  "$CC" --target=$T -Os -w -D_GNU_SOURCE -I $SEP/include -I $SEP/src -I $SEP/cil/include -c "$f" -o "$TMP/sepol_$(basename "$f" .c).o"
done
for f in src/aemusel.c src/aemusel_fs.c src/aemusel_label.c src/aemusel_task.c src/aemusel_server.c src/aemusel_sockclass.c src/aemusel_cil.c src/aemuseld.c; do
  "$CC" --target=$T -Os -Wall -D_GNU_SOURCE -I $SEP/include -I $SEP/cil/include -c "$f" -o "$TMP/ase_$(basename "$f" .c).o"
done
mkdir -p "$(dirname "$OUT")"
"$CC" --target=$T -pie -Wl,--gc-sections -o "$OUT" "$TMP"/*.o
"$(dirname "$CC")/llvm-strip" "$OUT"
echo "built $OUT"
