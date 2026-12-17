#!/bin/sh
# omx_abi.h against the real OpenMAX headers for the four guest ABIs (arm, i386, arm64, x86_64), without running anything:
# both listings are compiled to arrays of constants and the bytes compared.
#   OMX_HEADERS=<dir with OMX_Core.h ...> sh native/codechal/tests/abi_cross.sh     (needs zig: pip install ziglang)
set -e
: "${OMX_HEADERS:?set OMX_HEADERS to the OpenMAX headers (frameworks/native headers/media_plugin/media/openmax)}"
ZIG=${ZIG:-zig}
command -v "$ZIG" >/dev/null 2>&1 || ZIG="python3 -m ziglang"
cd "$(dirname "$0")"
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
sed 's/;//g' abi_list.h > "$T/abi_list.h"
for who in real mine; do
  python3 - "$who" "$T" <<'PY'
import re, sys
who, t = sys.argv[1], sys.argv[2]
src = open('abi_%s.c' % who).read()
src = re.sub(r'#define V\(x\).*\n', '#define V(x) (unsigned long)(unsigned)(x),\n', src)
src = re.sub(r'#define S\(t\).*\n', '#define S(t) (unsigned long)sizeof(t),\n', src)
src = re.sub(r'#define FV\(m\).*\n', '#define FV(m) (unsigned long)offsetof(OMX_PARAM_PORTDEFINITIONTYPE, %s),\n' % ('format.video.m' if who == 'real' else 'video.m'), src)
src = re.sub(r'#define AV\(m\).*\n', '#define AV(m) (unsigned long)offsetof(OMX_PARAM_PORTDEFINITIONTYPE, %s),\n' % ('format.audio.m' if who == 'real' else 'AUDMAP_##m'), src)
src = re.sub(r'#define O\(t, m\).*\n', '#define O(t, m) (unsigned long)offsetof(t, m),\n', src)
src = src.replace('#include <stdio.h>\n', '').replace('"../omx_abi.h"', '"%s/../omx_abi.h"' % __import__('os').getcwd())
src = re.sub(r'int main\(void\) \{', 'const unsigned long abi_vals[] = {', src).replace('    return 0;\n}', '};')
src = src.replace('#include "abi_list.h"', '#include "%s/abi_list.h"' % t)
open('%s/abi_arr_%s.c' % (t, who), 'w').write(src)
PY
done
for tgt in arm-linux-musleabihf x86-linux-musl aarch64-linux-musl x86_64-linux-musl; do
  $ZIG cc -target $tgt -w -I"$OMX_HEADERS" -c "$T/abi_arr_real.c" -o "$T/r.o"
  $ZIG cc -target $tgt -w -c "$T/abi_arr_mine.c" -o "$T/m.o"
  a=$(readelf -x .rodata "$T/r.o"); b=$(readelf -x .rodata "$T/m.o")
  [ -n "$a" ] && [ "$a" = "$b" ] || { echo "$tgt: LAYOUT MISMATCH"; exit 1; }
  echo "$tgt: layouts identical"
done
