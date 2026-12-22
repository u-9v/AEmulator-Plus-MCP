#!/usr/bin/env python3
"""Fault-precision vectors: random Thumb/ARM code with an IT block whose loads/stores may hit unmapped memory."""
import random, struct, sys
from unicorn import *
from unicorn.arm_const import *
CODE, DATA = 0x10000000, 0x20000000
BAD = 0x7fff0000
N = int(sys.argv[1]); random.seed(int(sys.argv[2]))
uc = Uc(UC_ARCH_ARM, UC_MODE_THUMB); uc.ctl_set_cpu_model(UC_CPU_ARM_CORTEX_A15)
uc.mem_map(CODE, 0x10000); uc.mem_map(DATA, 0x10000)
REGS = [UC_ARM_REG_R0 + i for i in range(13)] + [UC_ARM_REG_SP, UC_ARM_REG_LR]
def ldst16():                 # ldr/str/ldrb/ldrh rt,[rn,#imm] with rn in r4..r7 (some hold BAD), rt in r0..r2
    op = random.choice([0x6800, 0x6000, 0x7800, 0x7000, 0x8800, 0x8000]); rn = random.randint(4, 7); rt = random.randint(0, 2)
    return [op | (random.randint(0, 4) << 6) | (rn << 3) | rt]
def alu16(): return [random.choice([0x1c40, 0x3201, 0x1a40, 0x4351, 0x2a05, 0x4081]) ]   # adds/subs/muls/cmp (some set flags)
recs = []
while len(recs) < N:
    fc = random.randint(0, 13); mask = random.randint(1, 15); cnt = 4 - ((mask & -mask).bit_length() - 1)
    pre = [random.choice([0x2100 | random.randint(0, 255), 0x4288, 0x2a00 | random.randint(0, 255)])]
    body = []
    for _ in range(cnt): body += ldst16() if random.random() < 0.6 else alu16()
    hw = pre + [0xbf00 | (fc << 4) | mask] + body
    code = b''.join(struct.pack('<H', h) for h in hw)
    r_in = [random.getrandbits(32) for _ in range(15)]
    for p in range(4, 8): r_in[p] = BAD if random.random() < 0.35 else DATA + 0x800 + 4 * random.randint(0, 8)
    r_in[13] = DATA + 0x900
    nz = random.getrandbits(4) << 28
    def run(n_insns):
        c = b''.join(struct.pack('<H', h) for h in hw[:n_insns])
        uc.ctl_flush_tb(); uc.mem_write(DATA, b'\x5a' * 0x1000); uc.mem_write(CODE, b'\0' * 0x1000); uc.mem_write(CODE, c)
        uc.reg_write(UC_ARM_REG_CPSR, nz | 0x30)
        for i, r in enumerate(REGS): uc.reg_write(r, r_in[i])
        try: uc.emu_start(CODE | 1, CODE + len(c), count=100)
        except UcError as e: return e.errno
        return 0
    fault_k = None
    for k in range(len(hw)):
        if run(k + 1) in (UC_ERR_READ_UNMAPPED, UC_ERR_WRITE_UNMAPPED):
            fault_k = k; break
    if fault_k is None: continue
    assert run(fault_k) == 0                                     # state right before the faulting instruction
    cpsr = uc.reg_read(UC_ARM_REG_CPSR)
    it = ((cpsr >> 8) & 0xfc) | ((cpsr >> 25) & 3)
    rec = struct.pack('<II24H', 1, len(hw), *(hw + [0] * (24 - len(hw)))) + struct.pack('<18I', *r_in, nz, CODE + 2 * fault_k, it) + struct.pack('<16I', *[uc.reg_read(r) for r in REGS], cpsr & 0xf0000000)
    recs.append(rec)
with open('fv.bin', 'wb') as f: f.write(struct.pack('<I', len(recs))); f.write(b''.join(recs))
print('fault vectors', len(recs))
