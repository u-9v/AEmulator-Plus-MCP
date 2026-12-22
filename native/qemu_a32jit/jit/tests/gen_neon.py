#!/usr/bin/env python3
"""NEON differential vectors. usage: gen_neon.py N seed [arm|thumb] [groups,comma]"""
import random, struct, sys, vecfmt
from unicorn import *
from unicorn.arm_const import *
CODE, DATA, WIN_OFF, WIN = 0x10000000, 0x20000000, 0x800, 256
N = int(sys.argv[1]); random.seed(int(sys.argv[2])); MODE = sys.argv[3] if len(sys.argv) > 3 else 'arm'; THUMB = MODE == 'thumb'
ONLY = sys.argv[4].split(',') if len(sys.argv) > 4 and sys.argv[4] else None
SF = [0, 0x80000000, 0x3f800000, 0xbf800000, 0x40490fdb, 0x7f7fffff, 0xff7fffff, 0x7f800000, 0xff800000, 0x7fc00000, 0x7f800001, 0x00000001, 0x007fffff,
      0x00800000, 0x80000001, 0x4f000000, 0xcf000000, 0x4effffff, 0x42c80000, 0x41200000, 0x3f7fffff, 0x33800000, 0x3effffff, 0x40000000, 0xc0000000]
INTS = [0, 1, 0xff, 0x80, 0x7f, 0x7fff, 0x8000, 0xffff, 0x7fffffff, 0x80000000, 0xffffffff, 0x01010101, 0x80808080, 0x7f7f7f7f, 0xfefefefe, 0x00ff00ff, 0x12345678]
def lane32():
    k = random.random()
    return random.choice(SF) if k < 0.35 else random.choice(INTS) if k < 0.7 else random.getrandbits(32)
def rdreg(): return lane32() | (lane32() << 32)
def R4(): return random.getrandbits(4)
def B1(): return random.getrandbits(1)
def qpair(q):
    d, n, m = R4(), R4(), R4()
    if q: d &= ~1; n &= ~1; m &= ~1
    return d, n, m
def g_3same():
    q = B1(); d, n, m = qpair(q)
    U = B1(); size = random.randint(0, 3); opc = random.randint(0, 15); b4 = B1()
    if opc >= 12 and (size & 1): size &= ~1
    if opc == 13 and b4 and U and size == 2: size = 0
    return 0xF2000000 | (U << 24) | (B1() << 22) | (size << 20) | (n << 16) | (d << 12) | (opc << 8) | (B1() << 7) | (q << 6) | (B1() << 5) | (b4 << 4) | m
def g_shift():
    q = B1(); d, n, m = qpair(q); imm6 = random.randint(1, 63)
    if random.random() < 0.5: imm6 |= random.choice([0x08, 0x10, 0x20])
    return 0xF2800010 | (B1() << 24) | (B1() << 22) | (imm6 << 16) | (d << 12) | (random.choice([0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 14, 15]) << 8) | (B1() << 7) | (q << 6) | (B1() << 5) | m
def g_modimm():
    q = B1(); d = R4() & (~1 if q else 15)
    cmode = random.randint(0, 15); op = B1()
    return 0xF2800010 | (B1() << 24) | (B1() << 22) | (random.randint(0, 7) << 16) | (d << 12) | (cmode << 8) | (q << 6) | (op << 5) | R4()
def g_3diff():
    d, n, m = qpair(0); size = random.randint(0, 2)
    if random.random() < 0.5: d &= ~1
    opc = random.randint(0, 14); U = B1()
    if opc in (9, 11, 13, 14): U = 0
    return 0xF2800000 | (U << 24) | (B1() << 22) | (size << 20) | (n << 16) | (d << 12) | (opc << 8) | (B1() << 7) | (B1() << 5) | m
def g_2misc():
    while True:
        q = B1(); d, n, m = qpair(q); D = B1(); M = B1(); A = random.randint(0, 3); Bf = random.randint(0, 31)
        if A == 2 and 1 <= (Bf >> 1) <= 3 and D == M and d == m: continue
        return 0xF3B00000 | (D << 22) | (random.randint(0, 3) << 18) | (A << 16) | (d << 12) | (Bf << 6) | (M << 5) | m
def g_vext():
    q = B1(); d, n, m = qpair(q)
    return 0xF2B00000 | (B1() << 22) | (n << 16) | (d << 12) | (random.randint(0, 15 if q else 7) << 8) | (B1() << 7) | (q << 6) | (B1() << 5) | m
def g_tbl():
    return 0xF3B00800 | (B1() << 22) | (R4() << 16) | (R4() << 12) | (random.randint(0, 3) << 8) | (B1() << 7) | (B1() << 6) | (B1() << 5) | R4()
def g_dup():
    q = B1(); d = R4() & (~1 if q else 15)
    imm4 = random.choice([1, 3, 5, 7, 9, 11, 13, 15, 2, 6, 10, 14, 4, 12])
    return 0xF3B00C00 | (B1() << 22) | (imm4 << 16) | (d << 12) | (q << 6) | (B1() << 5) | R4()

def g_scalar():
    q = B1(); d, n, m = qpair(q); size = random.randint(1, 2); opc = random.choice([0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13])
    if opc in (2, 3, 6, 7, 10, 11): d &= ~1; n = R4()
    sreg = random.getrandbits(3) if size == 1 else R4()
    return 0xF2800040 | (q << 24) | (B1() << 22) | (size << 20) | (n << 16) | (d << 12) | (opc << 8) | (B1() << 7) | (B1() << 5) | (sreg if size == 2 else (sreg | (B1() << 3)))
def g_ldst():
    rn = random.choice([8, 9, 10, 11]); L = B1(); rm = random.choice([15, 15, 13, 12])
    k = random.choice(['multi', 'multi', 'single', 'all'])
    def pick(extent):
        d = random.randint(0, 31 - extent); return d >> 4, d & 15
    if k == 'multi':
        typ = random.choice([7, 10, 6, 2, 8, 9, 3, 4, 5, 0, 1]); size = random.randint(0, 3 if typ in (7, 10, 6, 2) else 2)
        ext = {7: 0, 10: 1, 6: 2, 2: 3, 8: 1, 9: 2, 3: 3, 4: 2, 5: 4, 0: 3, 1: 6}[typ]
        D, Vd = pick(ext)
        return 0xF4000000 | (D << 22) | (L << 21) | (rn << 16) | (Vd << 12) | (typ << 8) | (size << 6) | rm
    nn = random.randint(1, 4)
    if k == 'single':
        size = random.randint(0, 2); ia = random.getrandbits(4)
        inc = 1 if size == 0 else (2 if ia & (2 if size == 1 else 4) else 1)
        D, Vd = pick((nn - 1) * inc)
        return 0xF4800000 | (D << 22) | (L << 21) | (rn << 16) | (Vd << 12) | (size << 10) | ((nn - 1) << 8) | (ia << 4) | rm
    T = B1(); D, Vd = pick(((nn - 1) * (2 if T else 1)) + (1 if (nn == 1 and T) else 0))
    return 0xF4A00C00 | (D << 22) | (rn << 16) | (Vd << 12) | ((nn - 1) << 8) | (random.randint(0, 2) << 6) | (T << 5) | rm
def g_vdupc():
    q = B1(); dreg = random.getrandbits(5) & (~1 if q else 31); B = B1(); E = B1()
    if B and E: E = 0
    return 0xEE800B10 | (B << 22) | (q << 21) | ((dreg & 15) << 16) | (random.randint(0, 12) << 12) | ((dreg >> 4) << 7) | (E << 5)
GROUPS = {'3same': g_3same, 'shift': g_shift, 'modimm': g_modimm, '3diff': g_3diff, '2misc': g_2misc, 'vext': g_vext, 'tbl': g_tbl, 'dup': g_dup, 'scalar': g_scalar, 'ldst': g_ldst, 'vdupc': g_vdupc}
WEIGHT = {'3same': 6, 'shift': 4, 'modimm': 2, '3diff': 3, '2misc': 5, 'vext': 1, 'tbl': 1, 'dup': 1, 'scalar': 4, 'ldst': 6, 'vdupc': 1}
names = [g for g in GROUPS if not ONLY or g in ONLY]; weights = [WEIGHT[g] for g in names]
def wrap(insn):
    if THUMB:
        top = insn >> 24
        if top == 0xF4: return [0xF900 | ((insn >> 16) & 0xff), insn & 0xffff]
        if top == 0xEE: return [0xE000 | ((insn >> 16) & 0xfff), insn & 0xffff]
        return [0xEF00 | (((insn >> 24) & 1) << 12) | ((insn >> 16) & 0xff), insn & 0xffff]
    return [insn]
uc = Uc(UC_ARCH_ARM, UC_MODE_THUMB if THUMB else UC_MODE_ARM)
uc.ctl_set_cpu_model(UC_CPU_ARM_CORTEX_A15)
uc.mem_map(CODE, 0x10000); uc.mem_map(DATA, 0x10000)
uc.reg_write(UC_ARM_REG_C1_C0_2, uc.reg_read(UC_ARM_REG_C1_C0_2) | (0xf << 20)); uc.reg_write(UC_ARM_REG_FPEXC, 0x40000000)
REGS = [UC_ARM_REG_R0 + i for i in range(13)] + [UC_ARM_REG_SP, UC_ARM_REG_LR]; DREGS = [UC_ARM_REG_D0 + i for i in range(32)]
recs, skipped = [], 0
while len(recs) < N:
    g = random.choices(names, weights)[0]
    words = []
    for _ in range(random.choice([1, 1, 2])): words += wrap(GROUPS[g]())
    code = b''.join(struct.pack('<H' if THUMB else '<I', w) for w in words)
    r_in = [random.getrandbits(32) for _ in range(15)]
    r_in[12] = 4 * random.randint(-4, 4) & 0xffffffff
    for p in (8, 9, 10, 11): r_in[p] = DATA + WIN_OFF + 0x80 + 4 * random.randint(-8, 8)
    r_in[13] = DATA + WIN_OFF + 0xa0
    nz = random.getrandbits(4) << 28
    d_in = [rdreg() for _ in range(32)]
    fpscr_in = (random.getrandbits(2) << 22) | (random.getrandbits(1) << 24) | (random.getrandbits(1) << 25) | (random.getrandbits(4) << 28)
    mem_in = bytes(random.getrandbits(8) for _ in range(WIN))
    uc.ctl_flush_tb(); uc.mem_write(DATA, b'\xa5' * 0x1000); uc.mem_write(DATA + WIN_OFF, mem_in)
    uc.mem_write(CODE, b'\x00' * 0x1000); uc.mem_write(CODE, code)
    uc.reg_write(UC_ARM_REG_CPSR, nz | 0x10 | (0x20 if THUMB else 0))
    for i, r in enumerate(REGS): uc.reg_write(r, r_in[i])
    for i, r in enumerate(DREGS): uc.reg_write(r, d_in[i])
    uc.reg_write(UC_ARM_REG_FPSCR, fpscr_in)
    try: uc.emu_start(CODE | (1 if THUMB else 0), CODE + len(code), count=300)
    except UcError: skipped += 1; continue
    if uc.reg_read(UC_ARM_REG_PC) != CODE + len(code): skipped += 1; continue
    recs.append(vecfmt.pack_rec(1 if THUMB else 0, code, r_in, nz, mem_in, [uc.reg_read(r) for r in REGS], uc.reg_read(UC_ARM_REG_CPSR) & 0xf8000000,
                bytes(uc.mem_read(DATA + WIN_OFF, WIN)), (d_in, fpscr_in, [uc.reg_read(r) for r in DREGS], uc.reg_read(UC_ARM_REG_FPSCR)), relax=True))
with open('vec.bin', 'wb') as f: f.write(struct.pack('<I', len(recs))); f.write(b''.join(recs))
print('vectors', len(recs), 'oracle-skipped', skipped)
