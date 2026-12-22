#!/usr/bin/env python3
"""Thumb-2 differential vectors (oracle: Unicorn, Cortex-A15, Thumb mode)."""
import random, struct, sys, vecfmt
from unicorn import *
from unicorn.arm_const import *
CODE, DATA, WIN_OFF, WIN = 0x10000000, 0x20000000, 0x800, 256
N = int(sys.argv[1]) if len(sys.argv) > 1 else 2000
random.seed(int(sys.argv[2]) if len(sys.argv) > 2 else 1)
only = sys.argv[3].split(',') if len(sys.argv) > 3 and sys.argv[3] else None
SPECIAL = [0, 1, 2, 0x7fffffff, 0x80000000, 0xffffffff, 0xfffffffe, 0x80000001, 0x0000ffff, 0xffff0000, 0x12345678, 0xdeadbeef, 31, 32, 33, 255, 256, 64, 40]
def rv(): return random.choice(SPECIAL) if random.random() < 0.5 else random.getrandbits(32)

def pat(s, ok=None, ov=None):
    s = s.replace(' ', ''); assert len(s) in (16, 32), (s, len(s))
    letters = {}
    for i, c in enumerate(s):
        if c not in '01': letters.setdefault(c, []).append(i)
    def gen():
        for _ in range(200):
            f = {}
            for c, pos in letters.items():
                f[c] = ov[c]() if ov and c in ov else random.getrandbits(len(pos))
            if ok and not ok(f): continue
            bits = list(s)
            for c, pos in letters.items():
                v = f[c]
                for k, p in enumerate(pos): bits[p] = str((v >> (len(pos) - 1 - k)) & 1)
            w = int(''.join(bits), 2)
            return [w] if len(s) == 16 else [w >> 16, w & 0xffff]
        raise RuntimeError('pattern filter too strict: ' + s)
    return gen
LOW = lambda: random.randint(0, 3)           # data regs
PTRL = lambda: random.randint(4, 7)          # low pointer regs
PTRH = lambda: random.randint(8, 11)         # high pointer regs
def nz(*keys): return lambda f: all(f[k] not in (13, 15) for k in keys if k in f)

POOLS = {'alu16': [], 'alu32': [], 'mem16': [], 'mem32': [], 'media': []}
def add(pool, s, ok=None, ov=None): POOLS[pool].append(pat(s, ok, ov))
# ---- T16 ALU
add('alu16', '000 oo iiiii mmm ddd', lambda f: f['o'] != 3)
add('alu16', '00011 i o xxx nnn ddd')
add('alu16', '001 oo ddd iiiiiiii')
add('alu16', '010000 oooo mmm ddd')
add('alu16', '010001 oo D mmmm ddd', lambda f: f['o'] != 3 and (f['D'] * 8 + f['d']) not in (13, 15) and f['m'] != 13)
add('alu16', '10100 ddd iiiiiiii'); add('alu16', '10101 ddd iiiiiiii')
add('alu16', '10110000 s iiiiiii')
add('alu16', '10110010 oo mmm ddd'); add('alu16', '10111010 oo mmm ddd', lambda f: f['o'] != 2)
add('alu16', '1011 1111 0000 0000')
# ---- T16 memory (base r4-r7, data r0-r2, offset reg r3)
add('mem16', '0101 ooo mmm nnn ttt', lambda f: f['t'] < 3, {'m': lambda: 3, 'n': PTRL})
add('mem16', '011 b l iiiii nnn ttt', lambda f: f['t'] < 4, {'n': PTRL})
add('mem16', '1000 l iiiii nnn ttt', lambda f: f['t'] < 4, {'n': PTRL})
add('mem16', '1001 l ttt iiiiiiii', lambda f: f['t'] < 4, {'i': lambda: random.randint(0, 15)})
add('mem16', '1100 L nnn llllllll', lambda f: (f['l'] & (1 << f['n'])) == 0 or f['L'], {'n': PTRL, 'l': lambda: random.getrandbits(4)})
add('mem16', '1011 0 10 r llllllll', lambda f: (f['l'] & 0xf0) == 0, {'l': lambda: random.getrandbits(4)})
add('mem16', '1011 1 10 0 llllllll', lambda f: f['l'] != 0, {'l': lambda: random.getrandbits(4)})
add('mem16', '01001 ttt iiiiiiii', lambda f: f['t'] < 4, {'i': lambda: random.randint(0, 39)})
# ---- T32 ALU (modified imm, shifted reg, plain imm, shifts, extends, mul, div, clz/rev)
VALID4 = (0, 1, 2, 3, 4, 8, 10, 11, 13, 14)
def dpok(f):
    if f['o'] not in VALID4: return False
    if f['d'] == 15: return f['s'] == 1 and f['o'] in (0, 4, 8, 13) and f['n'] not in (13, 15) and f.get('m') not in (13, 15)
    if f['d'] == 13 and (f['o'] == 2 or (f['o'] in (8, 13) and f['n'] != 13)): return False
    if f['d'] == 13 and f['o'] not in (8, 13, 2): return False
    if f['n'] == 13 and f['o'] not in (8, 13): return False
    if f['n'] == 15 and f['o'] not in (2, 3): return False
    if 'm' in f and f['m'] in (13, 15): return False
    return True
add('alu32', '11101 01 oooo s nnnn 0 iii dddd ii tt mmmm', dpok)
add('alu32', '11110 i 0 oooo s nnnn 0 jjj dddd kkkkkkkk', lambda f: dpok(dict(f, m=0)))
add('alu32', '11110 i 1 00000 nnnn 0 jjj dddd kkkkkkkk', lambda f: f['d'] not in (13, 15) and f['n'] != 13 and f['n'] != 15 or (f['n'] == 15 and f['d'] < 13))
add('alu32', '11110 i 1 01010 nnnn 0 jjj dddd kkkkkkkk', lambda f: f['d'] not in (13, 15) and f['n'] != 13 and f['n'] != 15 or (f['n'] == 15 and f['d'] < 13))
add('alu32', '11110 i 1 00100 nnnn 0 jjj dddd kkkkkkkk', lambda f: f['d'] not in (13, 15))
add('alu32', '11110 i 1 01100 nnnn 0 jjj dddd kkkkkkkk', lambda f: f['d'] not in (13, 15))
add('alu32', '11110 0 1 10100 nnnn 0 jjj dddd ll 0 wwwww', lambda f: f['d'] not in (13, 15) and f['n'] not in (13, 15) and ((f['j'] << 2 | f['l']) + f['w'] + 1) <= 32)
add('alu32', '11110 0 1 11100 nnnn 0 jjj dddd ll 0 wwwww', lambda f: f['d'] not in (13, 15) and f['n'] not in (13, 15) and ((f['j'] << 2 | f['l']) + f['w'] + 1) <= 32)
add('alu32', '11110 0 1 10110 nnnn 0 jjj dddd ll 0 wwwww', lambda f: f['d'] not in (13, 15) and f['n'] != 13 and (f['j'] << 2 | f['l']) <= f['w'])
add('alu32', '11111010 0 tt s nnnn 1111 dddd 0000 mmmm', nz('d', 'n', 'm'))
add('alu32', '11111010 0 sss nnnn 1111 dddd 1 rr 0 mmmm', lambda f: f['s'] in (0, 1, 4, 5) and nz('d', 'm')(f) and f['n'] != 13)
add('alu32', '111110101001 mmmm 1111 dddd 10 oo mmmm', lambda f: nz('d')(f), {'m': lambda: 17 * random.randint(0, 12)})
add('alu32', '111110101011 mmmm 1111 dddd 1000 mmmm', lambda f: nz('d')(f), {'m': lambda: 17 * random.randint(0, 12)})
add('alu32', '111110110000 nnnn aaaa dddd 00 oo mmmm', lambda f: nz('d', 'n', 'm')(f) and f['o'] in (0, 1) and ((f['a'] == 15) if f['o'] == 0 else f['a'] != 15), {'a': lambda: random.choice([15, 15, 0, 1, 2, 12]), 'o': lambda: random.choice([0, 1, 0])})
add('alu32', '111110111 sss nnnn llll hhhh 0000 mmmm', lambda f: f['s'] in (0, 2, 4, 6) and nz('l', 'h', 'n', 'm')(f) and f['l'] != f['h'])
add('alu32', '111110111 sss nnnn 1111 dddd 1111 mmmm', lambda f: f['s'] in (1, 3) and nz('d', 'n', 'm')(f))
nzl = lambda *ks: (lambda f: all(f[k] not in (13, 15) for k in ks))
add('alu32', '111110110001 nnnn aaaa dddd 00 ab mmmm', lambda f: nzl('d', 'n', 'm')(f) and f['a'] != 13, {'a': lambda: random.choice([15, 15, 0, 1, 2, 12])})
add('alu32', '111110110011 nnnn aaaa dddd 000 b mmmm', lambda f: nzl('d', 'n', 'm')(f) and f['a'] != 13, {'a': lambda: random.choice([15, 15, 0, 1, 2, 12])})
add('alu32', '111110110101 nnnn aaaa dddd 000 r mmmm', lambda f: nzl('d', 'n', 'm')(f) and f['a'] != 13, {'a': lambda: random.choice([15, 15, 0, 1, 2, 12])})
add('alu32', '111110110110 nnnn aaaa dddd 000 r mmmm', lambda f: nzl('d', 'n', 'm', 'a')(f))
add('alu32', '111110111100 nnnn llll hhhh 10 ab mmmm', lambda f: nzl('l', 'h', 'n', 'm')(f) and f['l'] != f['h'])
add('alu32', '111110101000 nnnn 1111 dddd 10 oo mmmm', nzl('d', 'n', 'm'))
# SSAT/USAT: field 's' is sh (bit 5) : sat_imm (bits 4-0). sh=1 with shift 0 is SSAT16/USAT16, where sat_imm bit 4 must be 0.
def satok(f): return nzl('d', 'n')(f) and not (f['s'] >> 5 and f['j'] == 0 and f['l'] == 0 and f['s'] & 16)
add('alu32', '1111001100 s 0 nnnn 0 jjj dddd ll 0 sssss', satok)
add('alu32', '1111001110 s 0 nnnn 0 jjj dddd ll 0 sssss', satok)

add('media', '111110101 ooo nnnn 1111 dddd 0 u pp mmmm', lambda f: f['o'] in (0, 1, 2, 4, 5, 6) and f['p'] != 3 and nz('d', 'n', 'm')(f))
add('media', '111110101010 nnnn 1111 dddd 1000 mmmm', nz('d', 'n', 'm'))
add('media', '111010101100 nnnn 0 iii dddd ii t 0 mmmm', nz('d', 'n', 'm'))
add('media', '111100110010 nnnn 0000 dddd 0000 ssss', nz('d', 'n'))
add('media', '111100111010 nnnn 0000 dddd 0000 ssss', nz('d', 'n'))
add('media', '11111010001 s nnnn 1111 dddd 1 rr 0 mmmm', lambda f: nz('d', 'm')(f) and f['n'] != 13)
add('media', '111110110111 nnnn aaaa dddd 0000 mmmm', lambda f: nz('d', 'n', 'm')(f) and f['a'] != 13)
add('media', '111110110010 nnnn aaaa dddd 000 x mmmm', lambda f: nz('d', 'n', 'm')(f) and f['a'] != 13)
add('media', '111110110100 nnnn aaaa dddd 000 x mmmm', lambda f: nz('d', 'n', 'm')(f) and f['a'] != 13)
add('media', '11111011110 s nnnn llll hhhh 110 x mmmm', lambda f: nz('l', 'h', 'n', 'm')(f) and f['l'] != f['h'])
add('media', '111110111110 nnnn llll hhhh 0110 mmmm', lambda f: nz('l', 'h', 'n', 'm')(f) and f['l'] != f['h'])
add('media', '111100111000 nnnn 1000 mm 00 00000000', lambda f: f['n'] not in (13, 15) and f['m'] != 0)
add('media', '1111001111101111 1000 dddd 00000000', nz('d'))
# ---- T32 memory (base r8-r11, data r0-r3, offset reg r12)
add('mem32', '1110100 01 0 w L nnnn 00000000 llllllll', lambda f: f['l'] != 0, {'n': PTRH, 'l': lambda: random.getrandbits(4)})
add('mem32', '1110100 10 0 w L nnnn 00000000 llllllll', lambda f: f['l'] != 0, {'n': PTRH, 'l': lambda: random.getrandbits(4)})
add('mem32', '1110100 p u 1 w l nnnn tttt vvvv iiiiiiii', lambda f: (f['p'] or f['w']) and f['t'] != f['v'], {'n': PTRH, 't': LOW, 'v': LOW, 'i': lambda: random.randint(0, 15)})
add('mem32', '111010000101 nnnn tttt 1111 iiiiiiii', ov={'n': PTRH, 't': LOW, 'i': lambda: random.randint(0, 8)})
add('mem32', '111010001101 nnnn tttt 1111 010 b 1111', ov={'n': PTRH, 't': LOW})
def ldst32(): 
    size = random.choice([0, 1, 2]); L = random.getrandbits(1); sgn = (random.getrandbits(1) if (L and size < 2) else 0)
    rn = PTRH(); rt = LOW(); h1 = 0xf800 | (sgn << 8) | (size << 5) | (L << 4) | rn
    form = random.choice(['i12', 'i8', 'reg'])
    if form == 'i12': h1 |= 0x80; h2 = (rt << 12) | random.randint(0, 40)
    elif form == 'i8':
        while True:
            P, U, W = (random.getrandbits(1) for _ in range(3))
            if (P or W) and not (P and U and not W and False) and rn != rt: break
        h2 = (rt << 12) | 0x800 | (P << 10) | (U << 9) | (W << 8) | random.randint(0, 40)
    else: h2 = (rt << 12) | (random.randint(0, 2) << 4) | 12
    return [h1, h2]
POOLS['mem32'].append(ldst32)

def t32_movw(rd, v): return [0xf240 | (((v >> 11) & 1) << 10) | ((v >> 12) & 15), (((v >> 8) & 7) << 12) | (rd << 8) | (v & 0xff)]
def t32_movt(rd, v): return [0xf2c0 | (((v >> 11) & 1) << 10) | ((v >> 12) & 15), (((v >> 8) & 7) << 12) | (rd << 8) | (v & 0xff)]
def gen_branchy():
    k = random.choice(['cb', 'cbz', 'it', 'it', 'it', 'bl', 'loop', 'tb', 'pop', 'bw', 'bxr', 'blxr', 'bcw'])
    CMP = 0x4288                                        # cmp r0,r1
    mov = lambda rd, v: 0x2000 | (rd << 8) | v
    if k == 'cb': return [CMP, 0xd000 | (random.randint(0, 13) << 8), mov(2, 0x11), mov(3, 0x22)]
    if k == 'cbz': return [0xb100 | (random.getrandbits(1) << 11) | random.randint(0, 3), mov(2, 0x11), mov(3, 0x22)]
    if k == 'it':
        fc = random.randint(0, 13); mask = random.randint(1, 15)
        cnt = 4 - ((mask & -mask).bit_length() - 1)
        body = []
        for _ in range(cnt): body += random.choice(POOLS['alu16'] + POOLS['alu16'] + POOLS['alu32'])()
        return [CMP, 0xbf00 | (fc << 4) | mask] + body
    if k == 'bl': return [0xf000, 0xf801, mov(2, 0x11), mov(3, 0x22)]
    if k == 'bw': return [0xf000, 0xb801, mov(2, 0x11), mov(3, 0x22)]
    if k == 'bcw': return [CMP, 0xf000 | (random.randint(0, 13) << 6), 0x8001, mov(2, 0x11), mov(3, 0x22)]
    if k == 'loop': return [mov(0, random.randint(1, 6)), 0x3801, 0xd1fd, mov(1, 0x22)]
    if k == 'tb':
        idx = random.randint(0, 1)
        if random.random() < 0.5: return [0x2100 | idx, 0xe8df, 0xf001, 0x0201, mov(0, 0x11), mov(2, 0x22)]
        return [0x2100 | idx, 0xe8df, 0xf011, 0x0002, 0x0003, mov(0, 0x11), mov(2, 0x22)]
    tgt = (CODE + 12) | 1 if k in ('bxr', 'blxr') else (CODE + 14) | 1
    seq = t32_movw(1, tgt & 0xffff) + t32_movt(1, tgt >> 16)
    if k == 'pop': return seq + [0xb402, 0xbd00, mov(0, 0x11), mov(2, 0x22)]
    return seq + [0x4708 if k == 'bxr' else 0x4788, mov(0, 0x11), mov(2, 0x22)]

def gen_flagchain_t():
    out = []
    mov = lambda rd, v: 0x2000 | (rd << 8) | v
    for _ in range(random.randint(4, 8)):
        k = random.random()
        if k < 0.60: out += random.choice(POOLS['alu16'] + POOLS['alu16'] + POOLS['alu32'])()
        elif k < 0.75: out += [0xd000 | (random.randint(0, 13) << 8) | 0, mov(random.randint(2, 3), random.getrandbits(8))]      # b<c> +0 ; movs rX,#imm
        elif k < 0.85:
            fc = random.randint(0, 13); mask = random.randint(1, 15); cnt = 4 - ((mask & -mask).bit_length() - 1)
            out.append(0xbf00 | (fc << 4) | mask)
            for _ in range(cnt): out += random.choice(POOLS['alu16'] + POOLS['alu32'])()
        elif k < 0.93: out += [0x4140 | random.choice([0, 1]) * 0x40 | (random.randint(0, 3) << 3) | random.randint(0, 3)]       # adcs / sbcs (T16: 0x4140 ADC, 0x4180 SBC)
        else: out += [0x4288 | (random.randint(0, 3) << 3) | random.randint(0, 3)]                                               # cmp
    return out

def gen_one():
    cat = random.choice(['alu16', 'alu16', 'alu32', 'alu32', 'alu32', 'mem16', 'mem32', 'mem32', 'br', 'media', 'media', 'flags', 'flags', 'flags'])
    if only and cat not in only: return gen_one()
    n = random.randint(1, 3)
    if cat == 'br': return gen_branchy()
    if cat == 'flags': return gen_flagchain_t()
    if cat == 'media':
        out = []
        for _ in range(n): out += random.choice(POOLS['media'])()
        return out
    if cat.startswith('alu'):
        out = []
        for _ in range(n): out += random.choice(POOLS['alu16'] + POOLS['alu32'] if cat == 'alu32' else POOLS['alu16'])()
        return out
    return random.choice(POOLS[cat])()

uc = Uc(UC_ARCH_ARM, UC_MODE_THUMB)
uc.ctl_set_cpu_model(UC_CPU_ARM_CORTEX_A15)
uc.mem_map(CODE, 0x10000); uc.mem_map(DATA, 0x10000)
REGS = [UC_ARM_REG_R0 + i for i in range(13)] + [UC_ARM_REG_SP, UC_ARM_REG_LR]
recs, skipped = [], 0
while len(recs) < N:
    hw = gen_one()
    code = b''.join(struct.pack('<H', w & 0xffff) for w in hw)
    if len(code) % 4: code += b'\x00\x00'   # keep a word multiple for the record (padding runs as 'movs r0,r0'? no: 0000 = movs r0,r0 -> changes flags!)
    code = b''.join(struct.pack('<H', w & 0xffff) for w in hw)
    if len(code) > 64: skipped += 1; continue          # record holds 64 bytes of code
    r_in = [rv() for _ in range(15)]
    for p in range(4, 12): r_in[p] = DATA + WIN_OFF + 0x80 + 4 * random.randint(-8, 8)
    r_in[3] = 4 * random.randint(0, 4); r_in[12] = 4 * random.randint(-4, 4) & 0xffffffff
    r_in[13] = DATA + WIN_OFF + 0xa0; r_in[14] = rv()
    nzv = (random.getrandbits(4) << 28) | (random.getrandbits(1) << 27) | (random.getrandbits(4) << 16)
    mem_in = bytes(random.getrandbits(8) for _ in range(WIN))
    uc.ctl_flush_tb()
    uc.mem_write(DATA, b'\xa5' * 0x1000); uc.mem_write(DATA + WIN_OFF, mem_in)
    uc.mem_write(CODE, b'\x00' * 0x1000); uc.mem_write(CODE, code)
    uc.reg_write(UC_ARM_REG_CPSR, nzv | 0x10 | 0x20)
    for i, r in enumerate(REGS): uc.reg_write(r, r_in[i])
    try: uc.emu_start(CODE | 1, CODE + len(code), count=300)
    except UcError: skipped += 1; continue
    if uc.reg_read(UC_ARM_REG_PC) != CODE + len(code): skipped += 1; continue
    r_out = [uc.reg_read(r) for r in REGS]
    nz_out = uc.reg_read(UC_ARM_REG_CPSR) & 0xf80f0000
    mem_out = bytes(uc.mem_read(DATA + WIN_OFF, WIN))
    recs.append(vecfmt.pack_rec(1, code, r_in, nzv, mem_in, r_out, nz_out, mem_out))
with open('vec.bin', 'wb') as f:
    f.write(struct.pack('<I', len(recs))); f.write(b''.join(recs))
print('vectors', len(recs), 'oracle-skipped', skipped)
