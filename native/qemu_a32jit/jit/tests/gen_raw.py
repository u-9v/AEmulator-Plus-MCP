#!/usr/bin/env python3
"""Decoder fuzz: single RANDOM encodings (not just the ones a hand-written generator knows), oracle = Unicorn.
usage: gen_raw.py N seed arm|thumb|thumbit"""
import random, struct, sys, vecfmt
from unicorn import *
from unicorn.arm_const import *
CODE, DATA, WIN_OFF, WIN = 0x10000000, 0x20000000, 0x800, 256
N, seed, mode = int(sys.argv[1]), int(sys.argv[2]), sys.argv[3]
random.seed(seed)
thumb = mode != 'arm'
SPECIAL = [0, 1, 2, 0x7fffffff, 0x80000000, 0xffffffff, 0x80000001, 0xffff, 0xffff0000, 0x7f800000, 0xff800000, 0x7fc00000, 0x3f800000, 31, 32, 33, 255, 256]
def rv(): return random.choice(SPECIAL) if random.random() < 0.5 else random.getrandbits(32)

def word():
    """returns (bytes, text-ish)"""
    r = random.getrandbits
    if not thumb:
        k = random.random()
        if k < 0.70:  # conditional space, uniform over bits 27:0
            w = (random.choice([14] * 8 + list(range(14))) << 28) | r(28)
        else:         # unconditional space: NEON, hints, v8 FP
            w = 0xf0000000 | r(28)
            if random.random() < 0.6: w = random.choice([0xf2, 0xf3, 0xf4, 0xfe]) << 24 | r(24)
        if (w >> 28) != 15 and (w & 0x0e000090) == 0x00000010 and 15 in (w >> 16 & 15, w >> 12 & 15, w >> 8 & 15, w & 15):
            return word()     # register-shifted register with PC: UNPREDICTABLE
        return struct.pack('<I', w)
    if random.random() < 0.25:
        while True:
            h = r(16)
            if (h >> 11) < 0x1d and not (h & 0xff00 == 0xbf00 and h & 0xf): break    # IT would swallow the SVC
        return struct.pack('<H', h)
    h1 = random.choice([0x1d, 0x1e, 0x1f]) << 11 | r(11)
    return struct.pack('<HH', h1, r(16))

uc = Uc(UC_ARCH_ARM, UC_MODE_THUMB if thumb else UC_MODE_ARM)
uc.ctl_set_cpu_model(UC_CPU_ARM_CORTEX_A15)
uc.mem_map(CODE, 0x10000); uc.mem_map(DATA, 0x10000)
bad = [False]
def hook(u, access, addr, size, value, ud):
    if not (DATA <= addr and addr + size <= DATA + 0x1000): bad[0] = True
    if access == UC_MEM_WRITE and not (DATA + WIN_OFF <= addr and addr + size <= DATA + WIN_OFF + WIN): bad[0] = True
uc.hook_add(UC_HOOK_MEM_READ | UC_HOOK_MEM_WRITE, hook)
def intr(u, no, ud): bad[0] = True; u.emu_stop()
uc.hook_add(UC_HOOK_INTR, intr)
uc.reg_write(UC_ARM_REG_C1_C0_2, uc.reg_read(UC_ARM_REG_C1_C0_2) | (0xf << 20))
uc.reg_write(UC_ARM_REG_FPEXC, 0x40000000)
REGS = [UC_ARM_REG_R0 + i for i in range(13)] + [UC_ARM_REG_SP, UC_ARM_REG_LR]
recs, tries = [], 0
while len(recs) < N and tries < N * 60:
    tries += 1
    ins = word()
    code = ins
    it = None
    if mode == 'thumbit':
        it = 0xbf00 | (random.randrange(14) << 4) | random.choice([8, 4, 0xc])
        n = 1 if it & 0xf == 8 else 2
        if n == 2: ins2 = word(); code = ins + ins2
        code = struct.pack('<H', it) + code
    ptrs = random.random() < 0.5
    r_in = [rv() for _ in range(15)]
    for i in range(13):
        if ptrs and random.random() < 0.7: r_in[i] = DATA + WIN_OFF + 0x80 + 4 * random.randint(-8, 8)
        elif random.random() < 0.2: r_in[i] = random.randint(0, 40)
    r_in[13] = DATA + WIN_OFF + 0x80
    nz = (random.getrandbits(4) << 28) | (random.getrandbits(1) << 27) | (random.getrandbits(4) << 16)
    mem_in = bytes(random.getrandbits(8) for _ in range(WIN))
    d_in = [random.choice([random.getrandbits(64), 0, 0x3ff0000000000000, 0x7ff0000000000001, 0x3f8000007fc00000, 0x8000000000000001, 0x000fffff00000001, 0xffffffffffffffff]) for _ in range(32)]
    f_in = random.choice([0, 0x00400000, 0x00800000, 0x00c00000, 0x01000000, 0x02000000, 0x03000000, 0x04000000]) | (random.getrandbits(4) << 28)
    uc.ctl_flush_tb()
    uc.mem_write(DATA, b'\xa5' * 0x1000); uc.mem_write(DATA + WIN_OFF, mem_in)
    uc.mem_write(CODE, code + b'\x00' * 8)
    uc.reg_write(UC_ARM_REG_CPSR, nz | 0x10 | (0x20 if thumb else 0))
    for i, reg in enumerate(REGS): uc.reg_write(reg, r_in[i])
    for i in range(32): uc.reg_write(UC_ARM_REG_D0 + i, d_in[i])
    uc.reg_write(UC_ARM_REG_FPSCR, f_in)
    f_in = uc.reg_read(UC_ARM_REG_FPSCR)
    bad[0] = False
    try: uc.emu_start(CODE | (1 if thumb else 0), CODE + len(code), count=20)
    except UcError: continue
    if bad[0] or uc.reg_read(UC_ARM_REG_PC) != CODE + len(code): continue
    cpsr = uc.reg_read(UC_ARM_REG_CPSR)
    if (cpsr & 0x1f) != 0x10 or bool(cpsr & 0x20) != thumb or (cpsr & 0x200): continue
    r_out = [uc.reg_read(x) for x in REGS]
    mem_out = bytes(uc.mem_read(DATA + WIN_OFF, WIN))
    d_out = [uc.reg_read(UC_ARM_REG_D0 + i) for i in range(32)]
    f_out = uc.reg_read(UC_ARM_REG_FPSCR)
    recs.append(vecfmt.pack_rec(int(thumb), code, r_in, nz, mem_in, r_out, cpsr & 0xf80f0000, mem_out, fp=(d_in, f_in, d_out, f_out), relax=True))
with open('raw.bin', 'wb') as f:
    f.write(struct.pack('<I', len(recs))); f.write(b''.join(recs))
print('vectors', len(recs), 'tries', tries)
