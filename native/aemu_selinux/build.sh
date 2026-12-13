#!/bin/sh
# host build of libaemusel.a (libsepol subset + core) and the tests
set -e
cd "$(dirname "$0")"
CC=${CC:-gcc}
OUT=${OUT:-build}
mkdir -p $OUT/obj
SEP=third_party/libsepol
for f in $SEP/cil/src/*.c; do
  $CC -O2 -w -DHAVE_REALLOCARRAY -D_GNU_SOURCE -I $SEP/include -I $SEP/src -I $SEP/cil/include -c $f -o $OUT/obj/cil_$(basename $f .c).o
done
for f in $SEP/src/*.c; do
  $CC -O2 -w -DHAVE_REALLOCARRAY -D_GNU_SOURCE -I $SEP/include -I $SEP/src -c $f -o $OUT/obj/sepol_$(basename $f .c).o
done
for f in src/*.c; do case $f in src/aemusel_client.c|src/aemuseld.c) continue;; esac
  $CC -O2 -Wall -I $SEP/include -I $SEP/cil/include -c $f -o $OUT/obj/ase_$(basename $f .c).o
done
ar rcs $OUT/libaemusel.a $OUT/obj/*.o
# the client library: no libsepol, only the wire protocol
$CC -O2 -Wall -c src/aemusel_client.c -o $OUT/client.o -I $SEP/include
$CC -O2 -Wall -c src/aemusel_sockclass.c -o $OUT/client_sock.o
ar rcs $OUT/libaemusel_client.a $OUT/client.o $OUT/client_sock.o
$CC -O2 -Wall src/aemuseld.c $OUT/libaemusel.a -o $OUT/aemuseld -lpthread
