#!/usr/bin/env python3
"""Generate differential-test vectors: random A32 snippets, expected state from Unicorn (ARM Cortex-A15 model)."""
import random, struct, sys, vecfmt
from unicorn import *
from unicorn.arm_const import *

CODE, DATA, WIN_OFF, WIN = 0x10000000, 0x20000000, 0x800, 256
random.seed(int(sys.argv[2]) if len(sys.argv) > 2 else 1)
N = int(sys.argv[1]) if len(sys.argv) > 1 else 2000
only = sys.argv[3].split(',') if len(sys.argv) > 3 else None
COND = [0,1,2,3,4,5,6,7,8,9,10,11,12,13] + [14]*10
SPECIAL = [0, 1, 2, 0x7fffffff, 0x80000000, 0xffffffff, 0xfffffffe, 0x80000001, 0x0000ffff, 0xffff0000, 0x12345678, 0xdeadbeef, 31, 32, 33, 255, 256]
def rv(): return random.choice(SPECIAL) if random.random() < 0.5 else random.getrandbits(32)
def R(hi=12): return random.randint(0, hi)
def B1(): return random.getrandbits(1)

# ---- encoders
def dpi(c, op, S, rn, rd, imm8, rot): return (c<<28)|(1<<25)|(op<<21)|(S<<20)|(rn<<16)|(rd<<12)|(rot<<8)|imm8
def dpr(c, op, S, rn, rd, imm5, typ, rm): return (c<<28)|(op<<21)|(S<<20)|(rn<<16)|(rd<<12)|(imm5<<7)|(typ<<5)|rm
def dprs(c, op, S, rn, rd, rs, typ, rm): return (c<<28)|(op<<21)|(S<<20)|(rn<<16)|(rd<<12)|(rs<<8)|(typ<<5)|0x10|rm
def ldst(c, I, P, U, B, W, L, rn, rt, off): return (c<<28)|(1<<26)|(I<<25)|(P<<24)|(U<<23)|(B<<22)|(W<<21)|(L<<20)|(rn<<16)|(rt<<12)|off
def extra(c, P, U, Ib, W, L, rn, rt, S, H, off):
    hi, lo = (off>>4)&15, off&15
    return (c<<28)|(P<<24)|(U<<23)|(Ib<<22)|(W<<21)|(L<<20)|(rn<<16)|(rt<<12)|(hi<<8)|0x90|(S<<6)|(H<<5)|lo
def ldm(c, P, U, W, L, rn, lst): return (c<<28)|(1<<27)|(P<<24)|(U<<23)|(W<<21)|(L<<20)|(rn<<16)|lst
def movw(c, rd, v): return (c<<28)|0x03000000|((v>>12)<<16)|(rd<<12)|(v&0xfff)
def movt(c, rd, v): return (c<<28)|0x03400000|((v>>12)<<16)|(rd<<12)|(v&0xfff)
def bcc(c, off): return (c<<28)|0x0a000000|(off&0xffffff)
def bl(c, off): return (c<<28)|0x0b000000|(off&0xffffff)
def bx(c, rm): return (c<<28)|0x012fff10|rm
def blx(c, rm): return (c<<28)|0x012fff30|rm

ALU = [0,1,2,3,4,5,6,7,12,13,14,15]  # non-test ops
def g_dp(hi=12, allow_pc_rn=True):
    c = random.choice(COND); op = random.randint(0, 15)
    S = 1 if 8 <= op <= 11 else random.randint(0, 1)
    rn = 15 if (allow_pc_rn and random.random() < 0.04) else R(hi); rd = R(hi)
    kind = random.choice(['i', 'r', 'r', 's'])
    if kind == 'i': return [dpi(c, op, S, rn, rd, random.choice([random.getrandbits(8), 0, 1, 0xff]), random.randint(0, 15))]
    if kind == 'r':
        imm5 = random.choice([0, 1, 31, random.randint(0, 31)]); return [dpr(c, op, S, rn, rd, imm5, random.randint(0, 3), R(hi))]
    logical = op in (0, 1, 8, 9, 12, 13, 14, 15)
    if S and logical: S = 0 if op < 8 or op > 11 else S
    if S and logical: return g_dp(hi, allow_pc_rn)
    return [dprs(c, op, S, R(hi), rd, R(hi), random.randint(0, 3), R(hi))]
def g_mul(hi=12):
    c = random.choice(COND); r = lambda: R(hi)
    k = random.choice(['mul', 'mla', 'mls', 'long'])
    if k == 'mul': return [(c<<28)|(random.randint(0,1)<<20)|(r()<<16)|(r()<<8)|0x90|r()]
    if k == 'mla': return [(c<<28)|(1<<21)|(random.randint(0,1)<<20)|(r()<<16)|(r()<<12)|(r()<<8)|0x90|r()]
    if k == 'mls': return [(c<<28)|0x00600090|(r()<<16)|(r()<<12)|(r()<<8)|r()]
    hi_, lo_ = r(), r()
    while lo_ == hi_: lo_ = r()
    return [(c<<28)|0x00800090|(random.randint(0,1)<<22)|(random.randint(0,1)<<21)|(random.randint(0,1)<<20)|(hi_<<16)|(lo_<<12)|(r()<<8)|r()]
def g_misc(hi=12):
    c = random.choice(COND); rd, rm, rn = R(hi), R(hi), R(hi)
    k = random.choice(['clz','rev','rev16','revsh','rbit','ubfx','sbfx','bfi','bfc','sdiv','udiv','ext','movw','movt','smulxy','smlaxy','smulwy','smlawy','smlalxy','qop','smmul','smmla','smmls','ssat','usat'])
    x, y, R_ = random.getrandbits(1), random.getrandbits(1), random.getrandbits(1)
    if k == 'smulxy': return [(c<<28)|0x01600080|(x<<5)|(y<<6)|(rd<<16)|(rn<<8)|rm]
    if k == 'smlaxy': return [(c<<28)|0x01000080|(x<<5)|(y<<6)|(rd<<16)|(R(hi)<<12)|(rn<<8)|rm]
    if k == 'smulwy': return [(c<<28)|0x012000a0|(y<<6)|(rd<<16)|(rn<<8)|rm]
    if k == 'smlawy': return [(c<<28)|0x01200080|(y<<6)|(rd<<16)|(R(hi)<<12)|(rn<<8)|rm]
    if k == 'smlalxy':
        lo_ = R(hi)
        while lo_ == rd: lo_ = R(hi)
        return [(c<<28)|0x01400080|(x<<5)|(y<<6)|(rd<<16)|(lo_<<12)|(rn<<8)|rm]
    if k == 'qop': return [(c<<28)|0x01000050|(random.randint(0,3)<<21)|(rn<<16)|(rd<<12)|rm]
    if k == 'smmul': return [(c<<28)|0x0750f010|(R_<<5)|(rd<<16)|(rn<<8)|rm]
    if k == 'smmla': return [(c<<28)|0x07500010|(R_<<5)|(rd<<16)|(R(hi)<<12)|(rn<<8)|rm]
    if k == 'smmls': return [(c<<28)|0x075000d0|(R_<<5)|(rd<<16)|(R(hi)<<12)|(rn<<8)|rm]
    if k == 'ssat': return [(c<<28)|0x06a00010|(random.randint(0,31)<<16)|(rd<<12)|(random.randint(0,31)<<7)|(random.getrandbits(1)<<6)|rm]
    if k == 'usat': return [(c<<28)|0x06e00010|(random.randint(0,31)<<16)|(rd<<12)|(random.randint(0,31)<<7)|(random.getrandbits(1)<<6)|rm]
    if k == 'clz': return [(c<<28)|0x016f0f10|(rd<<12)|rm]
    if k == 'rev': return [(c<<28)|0x06bf0f30|(rd<<12)|rm]
    if k == 'rev16': return [(c<<28)|0x06bf0fb0|(rd<<12)|rm]
    if k == 'revsh': return [(c<<28)|0x06ff0fb0|(rd<<12)|rm]
    if k == 'rbit': return [(c<<28)|0x06ff0f30|(rd<<12)|rm]
    lsb = random.randint(0, 31); w = random.randint(1, 32 - lsb)
    if k == 'ubfx': return [(c<<28)|0x07e00050|((w-1)<<16)|(rd<<12)|(lsb<<7)|rm]
    if k == 'sbfx': return [(c<<28)|0x07a00050|((w-1)<<16)|(rd<<12)|(lsb<<7)|rm]
    if k == 'bfi': return [(c<<28)|0x07c00010|((lsb+w-1)<<16)|(rd<<12)|(lsb<<7)|rm]
    if k == 'bfc': return [(c<<28)|0x07c0001f|((lsb+w-1)<<16)|(rd<<12)|(lsb<<7)]
    if k == 'sdiv': return [(c<<28)|0x0710f010|(rd<<16)|(rm<<8)|rn]
    if k == 'udiv': return [(c<<28)|0x0730f010|(rd<<16)|(rm<<8)|rn]
    if k == 'ext':
        base = random.choice([0x06af0070, 0x06bf0070, 0x06ef0070, 0x06ff0070])   # sxtb sxth uxtb uxth
        rot = random.randint(0, 3)
        if random.random() < 0.4: base = (base & ~0x000f0000) | (rn << 16)
        return [(c<<28)|base|(rd<<12)|(rot<<10)|rm]
    if k == 'movw': return [movw(c, rd, random.getrandbits(16))]
    return [movt(c, rd, random.getrandbits(16))]
PTR = [8, 9, 10, 11]
def g_mem():
    c = random.choice(COND); base = random.choice(PTR); rt = R(7)
    k = random.choice(['wb', 'wb', 'wbr', 'ex', 'exr', 'ldm', 'strd', 'swp'])
    if k == 'swp': return [(c<<28)|0x01000090|(random.getrandbits(1)<<22)|(base<<16)|(R(7)<<12)|R(7)]
    if k in ('wb', 'wbr'):
        P = random.randint(0, 1); W = random.randint(0, 1) if P else 0; U = random.randint(0, 1); B = random.randint(0, 1); L = random.randint(0, 1)
        wback = (not P) or W
        if wback and rt == base: rt = R(7)
        if k == 'wb': off = random.choice([0, 4, 8, random.randint(0, 0x40), 0x7, 0x3]); return [ldst(c, 0, P, U, B, W, L, base, rt, off)]
        sh = random.randint(0, 2); return [ldst(c, 1, P, U, B, W, L, base, rt, (sh<<7)|12)]   # Rm = r12, lsl sh
    if k in ('ex', 'exr'):
        P = random.randint(0, 1); W = random.randint(0, 1) if P else 0; U = random.randint(0, 1); L = random.randint(0, 1)
        S, H = random.choice([(0,1),(1,0),(1,1)]) if L else random.choice([(0,1),(1,0),(1,1)])
        if S and not H:  # ldrsb (L) or ldrd (!L)
            if not L: rt &= ~1
        if S and H and not L: rt &= ~1
        if (not P) and W: W = 0
        wback = (not P) or W
        if wback and (rt == base or ((S and not L) and rt + 1 == base)): rt = 0 if base != 0 and base != 1 else 2
        if not L and S and (H or not H): pass
        if k == 'ex': return [extra(c, P, U, 1, W, L, base, rt, S, H, random.choice([0, 2, 4, 8, random.randint(0, 0x3c)]))]
        return [extra(c, P, U, 0, W, L, base, rt, S, H, 12)]
    if k == 'ldm':
        P = random.randint(0, 1); U = random.randint(0, 1); W = random.randint(0, 1); L = random.randint(0, 1)
        regs = random.sample(range(0, 8), random.randint(1, 6)); lst = sum(1 << r for r in regs)
        if L and W and (lst >> base) & 1: W = 0
        return [ldm(c, P, U, W, L, base, lst)]
    rt = random.choice([0, 2, 4, 6]); return [extra(c, 1, 1, 1, 0, 0, base, rt, 1, 1, 8)]
def g_branch():
    c = random.choice(COND)
    k = random.choice(['cb', 'cb2', 'bl', 'bx', 'blx', 'loop', 'pop', 'ex', 'mrc'])
    pre = [dpr(14, 10, 1, R(4), 0, 0, 0, R(4))]                      # cmp rA, rB
    MOV = lambda rd, v: dpi(14, 13, 0, 0, rd, v, 0)
    if k == 'cb':  return pre + [bcc(c, 0), MOV(0, 0x11), MOV(1, 0x22)]
    if k == 'cb2': return pre + [bcc(c, 1), MOV(0, 0x11), MOV(2, 0x33), MOV(1, 0x22)]
    if k == 'bl':  return [bl(c, 0), MOV(0, 0x11), MOV(1, 0x22)]
    if k in ('bx', 'blx'):
        tgt = CODE + 16 + 4 * (1 if k == 'blx' else 0)
        return [movw(14, 5, tgt & 0xffff), movt(14, 5, tgt >> 16), (bx(c, 5) if k == 'bx' else blx(c, 5)), MOV(0, 0x11), MOV(1, 0x22)] if k == 'bx' else \
               [movw(14, 5, (CODE+16) & 0xffff), movt(14, 5, (CODE+16) >> 16), blx(c, 5), MOV(0, 0x11), MOV(1, 0x22)]
    if k == 'loop': return [MOV(0, random.randint(1, 6)), dpi(14, 2, 1, 0, 0, 1, 0), bcc(1, -3 & 0xffffff), MOV(1, 0x22)]
    if k == 'pop':
        tgt = CODE + 20
        return [movw(14, 5, tgt & 0xffff), movt(14, 5, tgt >> 16), ldst(14, 0, 1, 0, 0, 1, 0, 13, 5, 4), ldm(c, 0, 1, 1, 1, 13, 0x8001), MOV(0, 0x11), MOV(1, 0x22)][:0] or \
               [movw(14, 5, tgt & 0xffff), movt(14, 5, tgt >> 16), ldst(14, 0, 1, 0, 0, 1, 0, 13, 5, 4), ldm(14, 0, 1, 1, 1, 13, 0x8001), MOV(0, 0x11), MOV(1, 0x22)]
    if k == 'ex': return [dpi(14,4,0,8,4,0,0), 0xe1980f9f & ~0xf000 | (0<<12), dpi(14,4,0,0,0,1,0), 0xe1884f90 & ~0xf000f | (1<<12) | 0] if False else \
                         [0xe1980f9f, dpi(14,4,0,0,0,1,0), 0xe1881f90]   # ldrex r0,[r8]; add r0,r0,#1; strex r1,r0,[r8]
    return [0xee1d0f70 | (R(7) << 12)]                              # mrc p15,0,rX,c13,c0,3


def g_media(hi=12):
    c = random.choice(COND); rd, rn, rm, ra = R(hi), R(hi), R(hi), R(hi)
    k = random.choice(['par', 'par', 'par', 'par', 'sel', 'pkh', 'sat16', 'xt16', 'usad', 'dual', 'smlald', 'umaal', 'mrs', 'msr', 'msri'])
    if k == 'par':
        pre = random.choice([1, 2, 3, 5, 6, 7]); op2 = random.choice([0, 1, 2, 3, 4, 7])
        return [(c << 28) | 0x06000f10 | (pre << 20) | (rn << 16) | (rd << 12) | (op2 << 5) | rm]
    if k == 'sel': return [(c << 28) | 0x06800fb0 | (rn << 16) | (rd << 12) | rm]
    if k == 'pkh': return [(c << 28) | (0x06800010 if B1() else 0x06800050) | (rn << 16) | (rd << 12) | (random.randint(0, 31) << 7) | rm]
    if k == 'sat16': return [(c << 28) | random.choice([0x06a00f30, 0x06e00f30]) | (random.randint(0, 15) << 16) | (rd << 12) | rm]
    if k == 'xt16':
        base = random.choice([0x06800070, 0x06c00070]); rn_ = random.choice([15, rn])
        return [(c << 28) | base | (rn_ << 16) | (rd << 12) | (random.randint(0, 3) << 10) | rm]
    if k == 'usad': return [(c << 28) | 0x07800010 | (rd << 16) | (ra << 12) | (rm << 8) | rn] if B1() else [(c << 28) | 0x0780f010 | (rd << 16) | (rm << 8) | rn]
    if k == 'dual':
        base = random.choice([0x07000010, 0x07000050]) | (B1() << 5)
        return [(c << 28) | base | (rd << 16) | ((ra if B1() else 15) << 12) | (rm << 8) | rn]
    if k == 'smlald':
        lo = ra
        while lo == rd: lo = R(hi)
        return [(c << 28) | random.choice([0x07400010, 0x07400050]) | (B1() << 5) | (rd << 16) | (lo << 12) | (rm << 8) | rn]
    if k == 'umaal':
        lo = ra
        while lo == rd: lo = R(hi)
        return [(c << 28) | 0x00400090 | (rd << 16) | (lo << 12) | (rm << 8) | rn]
    if k == 'mrs': return [(c << 28) | 0x010f0000 | (rd << 12)]
    if k == 'msr': return [(c << 28) | 0x0120f000 | (random.randint(1, 3) << 18) | rm]
    return [(c << 28) | 0x0320f000 | (random.randint(1, 3) << 18) | (random.randint(0, 15) << 8) | random.getrandbits(8)]

def g_flagchain():
    """4-8 flag-heavy instructions: S forms everywhere, conditional consumers, carry-in ops, branches over instructions."""
    out = []
    for _ in range(random.randint(4, 8)):
        k = random.random()
        c = 14 if random.random() < 0.65 else random.randint(0, 13)
        if k < 0.55:                                         # data processing with S biased on
            op = random.randint(0, 15); S = 1 if (8 <= op <= 11 or random.random() < 0.75) else 0
            rd, rn, rm = R(5), R(5), R(5)
            kind = random.choice(['i', 'r', 'r', 's'])
            if kind == 'i': out.append(dpi(c, op, S, rn, rd, random.choice([random.getrandbits(8), 0, 1, 0xff, 0x80]), random.randint(0, 15)))
            elif kind == 'r': out.append(dpr(c, op, S, rn, rd, random.choice([0, 1, 31, random.randint(0, 31)]), random.randint(0, 3), rm))
            else:
                if S and op in (0, 1, 8, 9, 12, 13, 14, 15): op = random.choice([2, 4, 5, 6])
                out.append(dprs(c, op, S, rn, rd, R(5), random.randint(0, 3), rm))
        elif k < 0.70: out.append((c << 28) | (random.randint(0, 1) << 20) | (R(5) << 16) | (R(5) << 8) | 0x90 | R(5))      # mul(s)
        elif k < 0.80: out.append(bcc(random.randint(0, 13), 0)); out.append(dpi(14, 13, random.getrandbits(1), 0, R(5), random.getrandbits(8), 0))   # b<c> over a movs
        elif k < 0.90:
            op = random.choice([5, 6, 7]); out.append(dpr(c, op, random.getrandbits(1), R(5), R(5), random.choice([0, 3]), 3 if random.random() < 0.3 else 0, R(5)))  # adc/sbc/rsc (and RRX)
        else: out.append((c << 28) | 0x010f0000 | (R(5) << 12) if False else dpr(c, 10, 1, R(5), 0, 0, 0, R(5)))   # cmp
    return out

def gen_one():
    cat = random.choice(['dp', 'dp', 'dp', 'mul', 'misc', 'mem', 'mem', 'br', 'media', 'media', 'flags', 'flags', 'flags'])
    if only and cat not in only: return gen_one()
    n = random.randint(1, 3)
    if cat == 'dp': return sum((g_dp(12) for _ in range(n)), [])
    if cat == 'flags': return g_flagchain()
    if cat == 'media': return sum((g_media(12) if random.random() < 0.8 else g_dp(12) for _ in range(n)), [])
    if cat == 'mul': return sum((g_mul(12) if random.random() < 0.6 else g_dp(12) for _ in range(n)), [])
    if cat == 'misc': return sum((g_misc(12) if random.random() < 0.7 else g_dp(12) for _ in range(n)), [])
    if cat == 'mem':
        out = []
        for _ in range(n):
            out += g_mem() if random.random() < 0.65 else g_dp(7, False)
        return out
    return g_branch()

uc = Uc(UC_ARCH_ARM, UC_MODE_ARM)
uc.ctl_set_cpu_model(UC_CPU_ARM_CORTEX_A15)
uc.mem_map(CODE, 0x10000); uc.mem_map(DATA, 0x10000)
REGS = [UC_ARM_REG_R0 + i for i in range(13)] + [UC_ARM_REG_SP, UC_ARM_REG_LR]
recs, skipped = [], 0
while len(recs) < N:
    words = gen_one()
    code = b''.join(struct.pack('<I', w & 0xffffffff) for w in words)
    r_in = [rv() for _ in range(15)]
    for p in PTR: r_in[p] = DATA + WIN_OFF + 0x80 + 4 * random.randint(-8, 8)
    r_in[12] = 4 * random.randint(-4, 4) & 0xffffffff
    r_in[13] = DATA + WIN_OFF + 0xa0; r_in[14] = rv()
    nz = (random.getrandbits(4) << 28) | (random.getrandbits(1) << 27) | (random.getrandbits(4) << 16)
    mem_in = bytes(random.getrandbits(8) for _ in range(WIN))
    uc.ctl_flush_tb()
    uc.mem_write(DATA, b'\xa5' * 0x1000); uc.mem_write(DATA + WIN_OFF, mem_in)
    uc.mem_write(CODE, code + b'\x00\x00\x00\x00')
    uc.reg_write(UC_ARM_REG_CPSR, nz | 0x10)      # switch to USR mode first: SP/LR are banked
    for i, r in enumerate(REGS): uc.reg_write(r, r_in[i])
    try: uc.emu_start(CODE, CODE + len(code), count=200)
    except UcError: skipped += 1; continue
    if uc.reg_read(UC_ARM_REG_PC) != CODE + len(code): skipped += 1; continue
    r_out = [uc.reg_read(r) for r in REGS]
    nz_out = uc.reg_read(UC_ARM_REG_CPSR) & 0xf80f0000
    mem_out = bytes(uc.mem_read(DATA + WIN_OFF, WIN))
    recs.append(vecfmt.pack_rec(0, code, r_in, nz, mem_in, r_out, nz_out, mem_out))
with open('vec.bin', 'wb') as f:
    f.write(struct.pack('<I', len(recs))); f.write(b''.join(recs))
print('vectors', len(recs), 'oracle-skipped', skipped)
