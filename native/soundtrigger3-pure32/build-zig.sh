#!/bin/sh
# Builds the 32-bit sound trigger stand-in with zig, without the NDK: sh build-zig.sh [output]
# The libraries are empty stand-ins that only give the DT_NEEDED entries; the guest's own are used at run time.
set -e
ZIG=${ZIG:-zig}
command -v "$ZIG" >/dev/null 2>&1 || ZIG="python3 -m ziglang"
cd "$(dirname "$0")"
OUT=${1:-../../app/src/main/assets/engines/soundtrigger3/arm32/aemu-soundtrigger3}
mkdir -p "$(dirname "$OUT")"
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
TARGET="-target arm-linux-androideabi -mcpu=cortex_a9 -marm -mfloat-abi=softfp"
stub() {
  n=$1; shift
  for f in "$@"; do echo "void $f(void) {}"; done > "$T/$n.c"
  $ZIG cc $TARGET -w -fno-builtin -nostdlib -shared -fPIC -Wl,-soname,lib$n.so -Wl,--build-id=none -o "$T/lib$n.so" "$T/$n.c"
}
stub c __libc_init usleep
stub log __android_log_print
stub binder_ndk AIBinder_Class_define AIBinder_new AIBinder_markVintfStability AServiceManager_addService ABinderProcess_joinThreadPool \
  AParcel_writeInt32 AParcel_writeBool AParcel_writeString AParcel_getDataPosition AParcel_setDataPosition AParcel_writeStatusHeader \
  AStatus_newOk AStatus_fromServiceSpecificError AStatus_delete
$ZIG cc $TARGET -Os -fPIE -ffreestanding -nostdlib -fno-stack-protector -fno-unwind-tables -fno-asynchronous-unwind-tables \
  -fno-sanitize=undefined -Wall -Wextra -pie -Wl,--dynamic-linker=/system/bin/linker -Wl,--build-id=none -Wl,--hash-style=both \
  -Wl,-z,now -Wl,-z,relro -Wl,--gc-sections -Wl,-e,_start -Wl,-s \
  -o "$OUT" soundtrigger3_stub.c "$T/libbinder_ndk.so" "$T/liblog.so" "$T/libc.so"
echo "built $OUT"
