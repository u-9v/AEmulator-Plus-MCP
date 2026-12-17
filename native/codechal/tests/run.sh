#!/bin/sh
# Host tests of the codec passthrough plugin: sh native/codechal/tests/run.sh
#   plugin_test: the plugin against a fake host bridge and an OMX client (AddressSanitizer + UBSan)
#   abi_*:       omx_abi.h against the real Android OMX headers; only with OMX_HEADERS=<dir with OMX_Core.h ...> (frameworks/native
#                headers/media_plugin/media/openmax of Android 8.1 or 16, the layouts are the same), 64-bit and, with zig, the 32-bit targets
set -e
cd "$(dirname "$0")"
gcc -g -O1 -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=0 -Wall -Wno-unused-function -Wno-unused-variable -fsanitize=address,undefined -pthread plugin_test.c -o /tmp/aemu_codec_plugin_test
/tmp/aemu_codec_plugin_test
if [ -n "$OMX_HEADERS" ]; then
  gcc -w -I"$OMX_HEADERS" abi_real.c -o /tmp/aemu_abi_real && gcc -Wall abi_mine.c -o /tmp/aemu_abi_mine
  /tmp/aemu_abi_real > /tmp/aemu_abi_real.txt && /tmp/aemu_abi_mine > /tmp/aemu_abi_mine.txt
  diff /tmp/aemu_abi_real.txt /tmp/aemu_abi_mine.txt && echo "abi: $(wc -l < /tmp/aemu_abi_real.txt) values, sizes and offsets identical (64-bit)"
fi
[ -n "$OMX_HEADERS" ] && (command -v zig >/dev/null 2>&1 || python3 -m ziglang version >/dev/null 2>&1) && sh ./abi_cross.sh
