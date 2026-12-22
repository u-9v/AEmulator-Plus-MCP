#!/bin/sh
# Host test of the Unisoc IImsRadio stand-in: needs only gcc.  (The generated tables radio_aidl_gen.h are in the tree.)
set -e
cd "$(dirname "$0")"
gcc -O1 -g -Wall -Wno-unused-function -Wno-unused-variable -fsanitize=address,undefined -fno-sanitize-recover=undefined -o /tmp/aemu_uims_test uims_test.c
ASAN_OPTIONS=detect_leaks=0 /tmp/aemu_uims_test
