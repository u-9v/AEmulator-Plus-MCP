#!/usr/bin/env python3
"""Patches libqemu_x86_64.so and libqemu_i386.so (stock QEMU 8.2.7, see tools/qemu-zig) so that the /proc/self/stat they make up
carries the real number of guest threads in field 20 (num_threads).

Why: QEMU's open_self_stat() fills in only pid, comm, state, ppid, starttime and the stack bottom; every other field is "0". ART of
Android 15 waits before the zygote's fork until that field reads 1, so an x86 / x86-64 firmware never got there:
    E zygote64: Not single threaded: ... stat contents = "13091 (app_process64) R 12711 0 0 0 ... 0 21531855 ..."
    F zygote64: Failed to reach single-threaded state: wait_time = 6809        (zygote exits 134)
The launcher's own fix (selfstat_open in native/guest64/<api>/run64.c) never sees this read: QEMU answers it without opening the
phone's file. (Upstream QEMU added num_threads after 8.2.)

What: the first instruction of the "print 0" case of open_self_stat becomes a branch to a stub. For field index 19 the stub takes
qemu_cpu_list_lock, counts cpus_queue (one entry per live guest thread; the translator's RCU thread is not in it), unlocks and prints
the count. Every other field goes back to the original code. The stub goes behind the text segment, in the zero padding, after the
stubs of the other scripts. Every site is checked against the expected original words first. Idempotent.

Usage (from the checkout root):  python3 tools/patch_x86_translator_stat_threads.py [file ...]
Check with:  sh tools/test_x86_translator_stat_threads.sh
"""
import os, struct, sys

D = "app/src/main/jniLibs/arm64-v8a/"
NODE_NEXT = 0x2a8                   # offsetof(CPUState, node.tqe_next)

SITES = {
    # hook = `cmp w<i>, #43` of the default case; i = loop counter; fmt = the register holding "%lu "; emit = `bl g_string_printf`
    "libqemu_x86_64.so": dict(hook=0x11e56c0, hook_word=0x7100aedf, i=22, fmt=26, emit=0x11e5728, printf=0x12b76c4,
                              lock_fn=0x1376168, lock=0x1377da0, file=0x1009e3b, unlock=0x1246650, head=0x134cb50),
    "libqemu_i386.so":   dict(hook=0x11e6794, hook_word=0x7100af9f, i=28, fmt=21, emit=0x11e67a8, printf=0x12bc1b8,
                              lock_fn=0x137a980, lock=0x137c5a0, file=0x1009f18, unlock=0x124b144, head=0x13516d0),
}

def B(pc, t):    return 0x14000000 | (((t - pc) // 4) & 0x3ffffff)
def BL(pc, t):   return 0x94000000 | (((t - pc) // 4) & 0x3ffffff)
def ADRP(pc, rd, t):
    imm = ((t >> 12) - (pc >> 12)) & 0x1fffff
    return 0x90000000 | ((imm & 3) << 29) | ((imm >> 2) << 5) | rd
def ADD(rd, rn, imm):  return 0x91000000 | (imm << 10) | (rn << 5) | rd
def LDR(rt, rn, off):  return 0xf9400000 | ((off // 8) << 10) | (rn << 5) | rt

def stub(va, s):
    out = []
    pc = lambda: va + 4 * len(out)
    def addr(rd, t):
        out.append(ADRP(pc(), rd, t)); out.append(ADD(rd, rd, t & 0xfff))
    out.append(0x71004c1f | (s["i"] << 5))                  # cmp w<i>, #19
    skip = len(out); out.append(0)                          # b.ne other
    out.append(0xd10043ff)                                  # sub sp, sp, #16
    addr(0, s["lock"]); addr(1, s["file"])
    out.append(0x52800002 | (1 << 5))                       # mov w2, #1          (line, for QEMU's lock trace)
    out.append(ADRP(pc(), 8, s["lock_fn"])); out.append(LDR(8, 8, s["lock_fn"] & 0xfff))
    out.append(0xd63f0100)                                  # blr x8              qemu_mutex_lock_func
    out.append(ADRP(pc(), 8, s["head"])); out.append(LDR(8, 8, s["head"] & 0xfff))
    out.append(0x52800009)                                  # mov w9, #0
    loop = len(out)
    out.append(0xb4000000 | (4 << 5) | 8)                   # cbz x8, done
    out.append(0x11000529)                                  # add w9, w9, #1
    out.append(LDR(8, 8, NODE_NEXT))
    out.append(B(pc(), va + 4 * loop))
    out.append(0xf90003e9)                                  # done: str x9, [sp]
    addr(0, s["lock"]); addr(1, s["file"])
    out.append(0x52800002 | (1 << 5))                       # mov w2, #1
    out.append(BL(pc(), s["unlock"]))                       # qemu_mutex_unlock_impl
    out.append(0xf94003e2)                                  # ldr x2, [sp]
    out.append(0x910043ff)                                  # add sp, sp, #16
    out.append(0xaa1303e0)                                  # mov x0, x19         (the GString)
    out.append(0xaa0003e1 | (s["fmt"] << 16))               # mov x1, x<fmt>
    out.append(B(pc(), s["emit"]))
    other = len(out)
    out[skip] = 0x54000001 | ((other - skip) << 5)          # b.ne other
    out.append(s["hook_word"])                              # other: cmp w<i>, #43
    out.append(B(pc(), s["hook"] + 4))
    return struct.pack("<%dI" % len(out), *out)

def patch(path):
    name = os.path.basename(path)
    s = SITES.get(name) or sys.exit("%s: not libqemu_x86_64.so or libqemu_i386.so" % path)
    d = bytearray(open(path, "rb").read())
    phoff = struct.unpack_from("<Q", d, 32)[0]; phn = struct.unpack_from("<H", d, 56)[0]
    loads = [(phoff + 56 * k,) + struct.unpack_from("<IIQQQQQQ", d, phoff + 56 * k) for k in range(phn)]
    loads = [p for p in loads if p[1] == 1]
    pos, _, _, off, va, _, size, msize, _ = next(p for p in loads if p[2] & 1)
    assert size == msize
    o = lambda v: off + v - va
    word = lambda v: struct.unpack_from("<I", d, o(v))[0]

    assert word(s["emit"]) == BL(s["emit"], s["printf"]), "%s: not the build this patch was made for (printf call)" % name
    w = word(s["hook"])
    if (w & 0xfc000000) == 0x14000000:
        at = s["hook"] + 4 * (w & 0x3ffffff)
        want = stub(at, s)
        assert bytes(d[o(at):o(at) + len(want)]) == want, "%s: the hook branches somewhere else" % name
        print("%s: already patched (stub at %#x)" % (name, at)); return
    assert w == s["hook_word"], "%s: unexpected instruction %#010x at %#x" % (name, w, s["hook"])

    at = va + size
    code = stub(at, s)
    limit = min(p[3] for p in loads if p[3] > off)          # file offset of the next segment
    assert off + size + len(code) <= limit and not any(d[off + size:off + size + len(code)]), "%s: no room behind the text" % name
    d[off + size:off + size + len(code)] = code
    struct.pack_into("<I", d, o(s["hook"]), B(s["hook"], at))
    struct.pack_into("<QQ", d, pos + 32, size + len(code), size + len(code))
    shoff = struct.unpack_from("<Q", d, 40)[0]; shsz, shn = struct.unpack_from("<HH", d, 58)
    for k in range(shn if shoff else 0):                    # grow .text with it
        h = shoff + k * shsz
        sva, soff, ssz = struct.unpack_from("<QQQ", d, h + 16)
        if struct.unpack_from("<Q", d, h + 8)[0] & 4 and sva + ssz == at:
            struct.pack_into("<Q", d, h + 32, ssz + len(code))
    open(path, "wb").write(d)
    print("%s: patched, stub at %#x (%d bytes)" % (name, at, len(code)))

for p in sys.argv[1:] or [D + n for n in SITES]:
    patch(p)
