#!/usr/bin/env python3
"""Build libqemu_kaios.so: libqemu_arm.so made to accept setsockopt(SOL_SOCKET, SO_MARK) instead of ENOPROTOOPT.

Usage (from the checkout root):
    python3 tools/patch_qemu_arm_so_mark.py app/src/main/jniLibs/arm64-v8a/libqemu_arm.so app/src/main/jniLibs/arm64-v8a/libqemu_kaios.so

qemu's do_setsockopt has no case for SO_MARK (36) and returns -TARGET_ENOPROTOOPT without calling the host, so the runner's
own forgiveness of SO_MARK never sees it. netd's fwmarkd sets the mark on every socket a program connects or accepts and
passes the error back: under a 32-bit netd no TCP connection was ever made (KaiOS 3: Gecko could not load its own apps
from api-daemon on 127.0.0.1:80, log 48hh3v).
Patch (file offset == vaddr 0x145f48, 20 bytes): the unimplemented branch of do_setsockopt returns 0 for SOL_SOCKET /
SO_MARK, -92 for the rest (w19 = level, w20 = optname). Its "Unimplemented setsockopt" log line is dropped.
"""
import sys
OFF = 0x145f48
ORIG = bytes.fromhex("201800f0750b8012003c41f9000040b980245037")
NEW = bytes.fromhex(
    "80048052"   # mov  w0, #36              (SO_MARK)
    "7f060071"   # cmp  w19, #1              (SOL_SOCKET)
    "8002407a"   # ccmp w20, w0, #0, eq
    "750b8012"   # mov  w21, #-92
    "f503951a"   # csel w21, wzr, w21, eq    (w21 = result)
)
d = bytearray(open(sys.argv[1], "rb").read())
here = bytes(d[OFF:OFF + len(ORIG)])
if here not in (ORIG, NEW):
    sys.exit("this is not the libqemu_arm.so this patch was made for")
d[OFF:OFF + len(NEW)] = NEW
open(sys.argv[2], "wb").write(d)
print("patched" if here == ORIG else "already patched")
