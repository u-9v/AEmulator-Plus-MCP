#!/bin/sh
# Copies the client side (GPL-2.0-or-later, it is linked into qemu-user) into the qemu fork's src/, flattening the include path.
set -eu
cd "$(dirname "$0")"
Q=${1:-../qemu_kk_new_aemuplus/src}
cp include/aemusel.h src/aemusel_wire.h src/aemusel_sockclass.c "$Q/"
sed 's#"../include/aemusel.h"#"aemusel.h"#' src/aemusel_client.c > "$Q/aemusel_client.c"
sed -i 's#"../include/aemusel.h"#"aemusel.h"#' "$Q/aemusel_sockclass.c"
echo "synced to $Q"
