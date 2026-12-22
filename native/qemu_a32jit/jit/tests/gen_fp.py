#!/usr/bin/env python3
"""VFP differential vectors. usage: gen_fp.py N seed [arm|thumb]"""
import random, struct, sys, vecfmt
from unicorn import *
from unicorn.arm_const import *
CODE, DATA, WIN_OFF, WIN = 0x10000000, 0x20000000, 0x800, 256
N = int(sys.argv[1]) if len(sys.argv) > 1 else 2000
random.seed(int(sys.argv[2]) if len(sys.argv) > 2 else 1)
MODE = sys.argv[3] if len(sys.argv) > 3 else 'arm'
THUMB = MODE == 'thumb'
SF = [0x00000000, 0x80000000, 0x3f800000, 0xbf800000, 0x3f000000, 0x40000000, 0x40490fdb, 0x7149f2ca, 0x0da24260, 0x7e967699, 0x7f7fffff, 0xff7fffff,
      0x7f800000, 0xff800000, 0x7fc00000, 0x7f800001, 0xffc00000, 0xff800001, 0x00000001, 0x007fffff, 0x00800000, 0x80000001, 0x807fffff, 0x80800000,
      0x4f000000, 0xcf000000, 0x4effffff, 0x4b800000, 0x3effffff, 0x42c80000, 0xc2c80000, 0x41200000, 0x7f000000, 0x00ffffff, 0x3f7fffff, 0x33800000]
DF = [0x0000000000000000, 0x8000000000000000, 0x3ff0000000000000, 0xbff0000000000000, 0x400921fb54442d18, 0x7fefffffffffffff, 0xffefffffffffffff,
      0x7ff0000000000000, 0xfff0000000000000, 0x7ff8000000000000, 0x7ff0000000000001, 0xfff8000000000000, 0x0000000000000001, 0x000fffffffffffff,
      0x0010000000000000, 0x8000000000000001, 0x41e0000000000000, 0xc1e0000000000000, 0x41dfffffffc00000, 0x4330000000000000, 0x3ff8000000000000,
      0x47efffffe0000000, 0x36a0000000000000, 0x4059000000000000, 0x7fe0000000000000, 0x0020000000000000]
def rsf(): return random.choice(SF) if random.random() < 0.8 else random.getrandbits(32)
def rdf(): return random.choice(DF) if random.random() < 0.8 else random.getrandbits(64)
def rdreg():
    k = random.random()
    if k < 0.4: return rsf() | (rsf() << 32)
    if k < 0.9: return rdf()
    return random.getrandbits(64)
PTR = [8, 9, 10, 11]
def cond(): return 14 if THUMB or random.random() < 0.75 else random.randint(0, 13)
def wrap(insn):
    """returns list of code words (32-bit words for ARM, halfwords for Thumb)"""
    if THUMB: return [0xE000 | ((insn >> 16) & 0xfff), insn & 0xffff]
    return [insn]
def sidx():  return random.getrandbits(4), random.getrandbits(1)
def vfp_dp():
    dp = random.getrandbits(1); c = cond()
    cp = 0xb if dp else 0xa
    Vd, D = random.getrandbits(4), random.getrandbits(1)
    Vn, N_ = random.getrandbits(4), random.getrandbits(1)
    Vm, M = random.getrandbits(4), random.getrandbits(1)
    if not dp:                                   # single: any of 32 S regs
        pass
    kind = random.choice(['arith'] * 5 + ['ext'] * 5 + ['imm', 'cmp', 'cmp', 'cvt', 'cvt', 'cvt', 'fix', 'fix', 'fix', 'vcvtr', 'half'])
    base = (c << 28) | 0x0E000000 | (cp << 8)
    if kind == 'arith':
        p = random.getrandbits(1); q = random.getrandbits(2); s = random.getrandbits(1)
        if p and q == 3: q = 2
        if p and q == 0 and s: s = 0
        return base | (p << 23) | (D << 22) | (q << 20) | (Vn << 16) | (Vd << 12) | (N_ << 7) | (s << 6) | (M << 5) | Vm
    ext = base | (1 << 23) | (D << 22) | (3 << 20) | (Vd << 12) | (1 << 6) | (M << 5) | Vm
    if kind == 'vcvtr':
        return ext | (random.choice([12, 13]) << 16)                  # op7 = 0 -> VCVTR (FPSCR rounding)
    if kind == 'half':
        cpb = (c << 28) | 0x0E000000 | (0xa << 8)
        return cpb | (1 << 23) | (D << 22) | (3 << 20) | (random.choice([2, 3]) << 16) | (Vd << 12) | (random.getrandbits(1) << 7) | (1 << 6) | (M << 5) | Vm
    if kind == 'fix':
        sx = random.getrandbits(1); imm5 = random.randint(0, 32 if sx else 16)
        return base | (1 << 23) | (D << 22) | (3 << 20) | (random.choice([10, 11, 14, 15]) << 16) | (Vd << 12) | (sx << 7) | (1 << 6) | ((imm5 & 1) << 5) | (imm5 >> 1)
    if kind == 'imm':
        imm8 = random.getrandbits(8)
        return base | (1 << 23) | (D << 22) | (3 << 20) | ((imm8 >> 4) << 16) | (Vd << 12) | (imm8 & 15)
    if kind == 'ext':
        opc2, op7 = random.choice([(0, 0), (0, 1), (1, 0), (1, 1)])
        return ext | (opc2 << 16) | (op7 << 7)
    if kind == 'cmp':
        op7 = random.getrandbits(1)
        if random.random() < 0.3: return ext & ~0xf & ~(1 << 5) | (5 << 16) | (op7 << 7)
        return ext | (4 << 16) | (op7 << 7)
    which = random.choice(['f2f', 'i2f', 'i2f', 'f2i', 'f2i'])
    if which == 'f2f': return ext | (7 << 16) | (1 << 7)
    if which == 'i2f': return ext | (8 << 16) | (random.getrandbits(1) << 7)
    return ext | (random.choice([12, 13]) << 16) | (1 << 7)
def vfp_xfer():
    c = cond(); k = random.choice(['s', 's', 'sc', 'msr', 'mrs', 'p64', 'p64s'])
    rt = random.choice([r for r in range(0, 13)])
    if k == 's':    return (c << 28) | 0x0E000A10 | (random.getrandbits(1) << 20) | (random.getrandbits(4) << 16) | (rt << 12) | (random.getrandbits(1) << 7)
    if k == 'sc':
        L = random.getrandbits(1); U = random.getrandbits(1) if L else 0
        sel = random.choice([(1, 0, 0, 0), (1, 0, 1, 1), (0, 0, 0, 0), (0, 1, 1, 1), (0, 1, 1, 0), (1, 1, 0, 1)])   # opc1(2) + opc2(2) forms; crude
        opc1 = random.randint(0, 3); opc2 = random.randint(0, 3)
        top = (opc1 >> 1) & 1
        if not top and not (opc2 & 1) and (opc2 & 2): opc2 &= 1      # keep valid 32/16-bit patterns
        v = (c << 28) | 0x0E000B10 | (U << 23) | (opc1 << 21) | (L << 20) | (random.getrandbits(4) << 16) | (rt << 12) | (random.getrandbits(1) << 7) | (opc2 << 5)
        return v
    if k == 'msr':  return (c << 28) | 0x0EE10A10 | (rt << 12)
    if k == 'mrs':  return (c << 28) | 0x0EF10A10 | ((15 if random.random() < 0.3 else rt) << 12)
    rt2 = random.choice([r for r in range(0, 13) if r != rt])
    if k == 'p64':  return (c << 28) | 0x0C400B10 | (random.getrandbits(1) << 20) | (rt2 << 16) | (rt << 12) | (random.getrandbits(1) << 5) | random.getrandbits(4)
    sm = random.getrandbits(5)
    while sm >= 31: sm = random.getrandbits(5)
    return (c << 28) | 0x0C400A10 | (random.getrandbits(1) << 20) | (rt2 << 16) | (rt << 12) | ((sm & 1) << 5) | (sm >> 1)
def vfp_mem():
    c = cond(); dp = random.getrandbits(1); rn = random.choice(PTR)
    Vd, D = random.getrandbits(4), random.getrandbits(1); L = random.getrandbits(1)
    k = random.choice(['ldr', 'ldr', 'ldm', 'dbm'])
    if k == 'ldr': return (c << 28) | 0x0D000A00 | (random.getrandbits(1) << 23) | (D << 22) | (L << 20) | (rn << 16) | (Vd << 12) | (dp << 8) | random.randint(0, 12)
    cnt = random.randint(1, 6) * (2 if dp else 1) if dp else random.randint(1, 8)
    if dp:
        while (D << 4 | Vd) + cnt // 2 > 32: Vd = random.getrandbits(4); D = random.getrandbits(1)
    else:
        while ((Vd << 1) | D) + cnt > 32: Vd = random.getrandbits(4); D = random.getrandbits(1)
    if dp and random.random() < 0.3: cnt |= 1
    if k == 'ldm': return (c << 28) | 0x0C800A00 | (random.getrandbits(1) << 21) | (D << 22) | (L << 20) | (rn << 16) | (Vd << 12) | (dp << 8) | cnt
    return (c << 28) | 0x0D200A00 | (D << 22) | (L << 20) | (rn << 16) | (Vd << 12) | (dp << 8) | cnt
def is_cvt_to_int(i): return (i >> 24) & 15 == 14 and ((i >> 8) & 14) == 10 and (i & 0x10) == 0 and ((i >> 23) & 1) and ((i >> 20) & 3) == 3 and ((i >> 6) & 1) and ((i >> 16) & 15) in (12, 13, 14, 15)
def is_vmrs_core(i): return (i & 0x0fff0fff) == 0x0ef10a10 and ((i >> 12) & 15) != 15
def gen_one():
    while True:
        n = random.randint(1, 3); insns = []
        for _ in range(n):
            k = random.random()
            insns.append(vfp_dp() if k < 0.6 else vfp_xfer() if k < 0.8 else vfp_mem())
        if any(is_cvt_to_int(i) for i in insns) and any(is_vmrs_core(i) for i in insns): continue
        out = []
        for i in insns: out += wrap(i)
        return out

uc = Uc(UC_ARCH_ARM, UC_MODE_THUMB if THUMB else UC_MODE_ARM)
uc.ctl_set_cpu_model(UC_CPU_ARM_CORTEX_A15)
uc.mem_map(CODE, 0x10000); uc.mem_map(DATA, 0x10000)
uc.reg_write(UC_ARM_REG_C1_C0_2, uc.reg_read(UC_ARM_REG_C1_C0_2) | (0xf << 20))
uc.reg_write(UC_ARM_REG_FPEXC, 0x40000000)
REGS = [UC_ARM_REG_R0 + i for i in range(13)] + [UC_ARM_REG_SP, UC_ARM_REG_LR]
DREGS = [UC_ARM_REG_D0 + i for i in range(32)]
recs, skipped = [], 0
while len(recs) < N:
    words = gen_one()
    code = b''.join(struct.pack('<H' if THUMB else '<I', w & (0xffff if THUMB else 0xffffffff)) for w in words)
    r_in = [random.getrandbits(32) for _ in range(15)]
    for p in PTR: r_in[p] = DATA + WIN_OFF + 0x80 + 4 * random.randint(-8, 8)
    r_in[13] = DATA + WIN_OFF + 0xa0
    nz = random.getrandbits(4) << 28
    d_in = [rdreg() for _ in range(32)]
    fpscr_in = (random.getrandbits(4) << 28) | (random.getrandbits(2) << 22) | (random.getrandbits(1) << 24) | (random.getrandbits(1) << 25)
    if random.random() < 0.1: fpscr_in |= random.getrandbits(5) | (random.getrandbits(1) << 7)
    mem_in = bytes(random.getrandbits(8) for _ in range(WIN))
    uc.ctl_flush_tb()
    uc.mem_write(DATA, b'\xa5' * 0x1000); uc.mem_write(DATA + WIN_OFF, mem_in)
    uc.mem_write(CODE, b'\x00' * 0x1000); uc.mem_write(CODE, code)
    uc.reg_write(UC_ARM_REG_CPSR, nz | 0x10 | (0x20 if THUMB else 0))
    for i, r in enumerate(REGS): uc.reg_write(r, r_in[i])
    for i, r in enumerate(DREGS): uc.reg_write(r, d_in[i])
    uc.reg_write(UC_ARM_REG_FPSCR, fpscr_in)
    try: uc.emu_start(CODE | (1 if THUMB else 0), CODE + len(code), count=300)
    except UcError: skipped += 1; continue
    if uc.reg_read(UC_ARM_REG_PC) != CODE + len(code): skipped += 1; continue
    r_out = [uc.reg_read(r) for r in REGS]
    nz_out = uc.reg_read(UC_ARM_REG_CPSR) & 0xf8000000
    d_out = [uc.reg_read(r) for r in DREGS]
    fpscr_out = uc.reg_read(UC_ARM_REG_FPSCR)
    mem_out = bytes(uc.mem_read(DATA + WIN_OFF, WIN))
    recs.append(vecfmt.pack_rec(1 if THUMB else 0, code, r_in, nz, mem_in, r_out, nz_out, mem_out, (d_in, fpscr_in, d_out, fpscr_out), relax=2))
with open('vec.bin', 'wb') as f:
    f.write(struct.pack('<I', len(recs))); f.write(b''.join(recs))
print('vectors', len(recs), 'oracle-skipped', skipped)
