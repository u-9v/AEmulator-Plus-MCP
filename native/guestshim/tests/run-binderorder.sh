#!/bin/sh
# Host test of the reply / work ordering in aemushim.c (bt_read, bwr_ordered), cut out of the source and run against a
# scripted binder daemon. From any directory.
set -e
cd "$(dirname "$0")"
W=$(mktemp -d); trap 'rm -rf "$W"' EXIT
sed -n '/^#define BINDER_WRITE_READ_/,/^static int wait_slot/p' ../aemushim.c | sed '$d' > "$W/defs.h"
sed -n '/^ \* Replies of nested calls/,/^EXPORT int ioctl/p' ../aemushim.c | sed '$d' | sed '1i/*' | sed 's/"binderpool.h"/"binderpool.h"/' > "$W/order.h"
cp ../binderpool.h "$W/"
cc -w -I"$W" -o "$W/t" binderorder-test.c
"$W/t"
