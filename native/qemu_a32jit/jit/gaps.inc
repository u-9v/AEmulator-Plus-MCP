/* Rare / media instructions implemented through C helpers (and a few inline): parallel add/sub, SEL, USAD8, SSAT16/USAT16,
 * XTB16 family, dual 16-bit multiplies, PKH, UMAAL, MRS/MSR. Included after dsp.inc. */
typedef struct { int kind; uint32_t v; } HArg;
#define HR(n) ((HArg){ 0, (uint32_t)(n) })
#define HI(x) ((HArg){ 1, (uint32_t)(x) })
typedef uint64_t (*HelperFn)(A32State *, uint32_t, uint32_t, uint32_t, uint32_t, uint32_t);

static void fpc_flush(T *t);   /* defined with the FP register cache (no-op until then) */

static void a64_mov64(Em *e, int rd, uint64_t v) {
    int first = 1;
    for (int hw = 0; hw < 4; hw++) {
        uint32_t h = (v >> (16 * hw)) & 0xffff;
        if (!h && !(hw == 3 && first)) continue;
        if (first) { a64_movz_x(e, rd, h, hw); first = 0; } else a64_movk_x(e, rd, h, hw);
    }
}
/* Call fn(state, args...) from generated code. Guest r0..r14 are spilled/reloaded, host NZCV is preserved (in x19). */
static void call_helper(T *t, HelperFn fn, int nargs, const HArg *args, int rd, int rd2) {
    Em *e = &t->e;
    fpc_flush(t);
    a64_mrs_nzcv(e, TR);
    for (int i = 0; i < 14; i += 2) a64_stp(e, i, i + 1, STATE, i * 4);
    a64_str_u(e, SZ_W, 14, STATE, 56);
    for (int k = 0; k < nargs; k++) {
        if (args[k].kind == 0) a64_ldr_u(e, SZ_W, 1 + k, STATE, args[k].v * 4); else a64_mov32(e, 1 + k, args[k].v);
    }
    a64_movx(e, 0, STATE);
    a64_mov64(e, T1, (uint64_t)(uintptr_t)fn);
    a64_blr(e, T1);
    if (rd >= 0) a64_str_u(e, SZ_W, 0, STATE, rd * 4);
    if (rd2 >= 0) { a64_lsrix(e, 0, 0, 32); a64_str_u(e, SZ_W, 0, STATE, rd2 * 4); }
    for (int i = 0; i < 14; i += 2) a64_ldp(e, i, i + 1, STATE, i * 4);
    a64_ldr_u(e, SZ_W, 14, STATE, 56);
    a64_msr_nzcv(e, TR);
}

/* ---------------- helper implementations ---------------- */
static uint64_t h_par(A32State *s, uint32_t a, uint32_t b, uint32_t code, uint32_t u4, uint32_t u5) {
    (void)u4; (void)u5;
    int kind = code >> 4, op = code & 15, uns = kind >= 3, mode = kind % 3;      /* mode: 0 plain, 1 saturating, 2 halving */
    int n = op >= 4 ? 4 : 2, w = op >= 4 ? 8 : 16;
    uint32_t mask = (1u << w) - 1, res = 0, ge = 0;
    for (int i = 0; i < n; i++) {
        int ash = i * w, bsh = ash, sub = 0;
        switch (op) {
        case 0: sub = 0; break;
        case 1: bsh = i ? 0 : 16; sub = i ? 0 : 1; break;                          /* ASX: hi = a.hi + b.lo ; lo = a.lo - b.hi */
        case 2: bsh = i ? 0 : 16; sub = i ? 1 : 0; break;                          /* SAX: hi = a.hi - b.lo ; lo = a.lo + b.hi */
        case 3: sub = 1; break;
        case 4: sub = 0; break;
        case 5: sub = 1; break;
        }
        int64_t x, y;
        if (uns) { x = (a >> ash) & mask; y = (b >> bsh) & mask; }
        else { x = (int32_t)((a >> ash) << (32 - w)) >> (32 - w); y = (int32_t)((b >> bsh) << (32 - w)) >> (32 - w); }
        int64_t r = sub ? x - y : x + y;
        if (mode == 0) {
            int g = uns ? (sub ? r >= 0 : r >= (1 << w)) : (r >= 0);
            if (g) ge |= (w == 8) ? (1u << i) : (3u << (2 * i));
            res |= ((uint32_t)r & mask) << ash;
        } else if (mode == 1) {
            int64_t mx = uns ? (int64_t)mask : (1 << (w - 1)) - 1, mn = uns ? 0 : -(1 << (w - 1));
            if (r > mx) r = mx; if (r < mn) r = mn;
            res |= ((uint32_t)r & mask) << ash;
        } else res |= ((uint32_t)(r >> 1) & mask) << ash;
    }
    if (mode == 0) s->ge = ge;
    return res;
}
static uint64_t h_usad8(A32State *s, uint32_t a, uint32_t b, uint32_t acc, uint32_t u4, uint32_t u5) {
    (void)s; (void)u4; (void)u5;
    uint32_t sum = acc;
    for (int i = 0; i < 4; i++) { int x = (a >> (8 * i)) & 0xff, y = (b >> (8 * i)) & 0xff; sum += x > y ? x - y : y - x; }
    return sum;
}
static uint64_t h_sel(A32State *s, uint32_t a, uint32_t b, uint32_t u3, uint32_t u4, uint32_t u5) {
    (void)u3; (void)u4; (void)u5;
    uint32_t r = 0;
    for (int i = 0; i < 4; i++) r |= (((s->ge >> i) & 1) ? a : b) & (0xffu << (8 * i));
    return r;
}
static uint64_t h_ssat16(A32State *s, uint32_t a, uint32_t n, uint32_t sgn, uint32_t u4, uint32_t u5) {
    (void)u4; (void)u5;
    int32_t mx = sgn ? (1 << (n - 1)) - 1 : (1 << n) - 1, mn = sgn ? -(1 << (n - 1)) : 0;
    uint32_t r = 0;
    for (int i = 0; i < 2; i++) {
        int32_t v = (int16_t)(a >> (16 * i)), o = v;
        if (v > mx) v = mx; if (v < mn) v = mn;
        if (v != o) s->q = 1;
        r |= ((uint32_t)v & 0xffff) << (16 * i);
    }
    return r;
}
static uint64_t h_ext16(A32State *s, uint32_t rn, uint32_t rm, uint32_t code, uint32_t rot, uint32_t u5) {
    (void)s; (void)u5;
    uint32_t r = rot ? (rm >> rot) | (rm << (32 - rot)) : rm;
    int32_t lo, hi;
    if (code & 1) { lo = r & 0xff; hi = (r >> 16) & 0xff; } else { lo = (int8_t)r; hi = (int8_t)(r >> 16); }
    if (code & 2) { lo += (int16_t)rn; hi += (int16_t)(rn >> 16); }
    return ((uint32_t)lo & 0xffff) | (((uint32_t)hi & 0xffff) << 16);
}
static uint64_t h_smuad(A32State *s, uint32_t a, uint32_t b, uint32_t acc, uint32_t code, uint32_t u5) {
    (void)u5;
    if (code & 1) b = (b >> 16) | (b << 16);
    int32_t p1 = (int32_t)(int16_t)a * (int16_t)b, p2 = (int32_t)(int16_t)(a >> 16) * (int16_t)(b >> 16), t;
    if (code & 2) t = (int32_t)((uint32_t)p1 - (uint32_t)p2);
    else { t = (int32_t)((uint32_t)p1 + (uint32_t)p2); if (((p1 ^ t) & (p2 ^ t)) < 0) s->q = 1; }
    if (code & 4) { int32_t r = (int32_t)((uint32_t)t + acc); if ((((int32_t)acc ^ r) & (t ^ r)) < 0) s->q = 1; t = r; }
    return (uint32_t)t;
}
static uint64_t h_smlald(A32State *s, uint32_t a, uint32_t b, uint32_t lo, uint32_t hi, uint32_t code) {
    (void)s;
    if (code & 1) b = (b >> 16) | (b << 16);
    int64_t p1 = (int64_t)(int16_t)a * (int16_t)b, p2 = (int64_t)(int16_t)(a >> 16) * (int16_t)(b >> 16);
    uint64_t acc = ((uint64_t)hi << 32) | lo;
    acc += (uint64_t)((code & 2) ? p1 - p2 : p1 + p2);
    return acc;
}

/* ---------------- decoders ---------------- */
/* kind: 0 S 1 Q 2 SH 3 U 4 UQ 5 UH ; op: 0 ADD16 1 ASX 2 SAX 3 SUB16 4 ADD8 5 SUB8 */
static int par_core(T *t, int kind, int op, int rd, int rn, int rm) {
    if (rd == 15 || rn == 15 || rm == 15) return 0;
    HArg a[3] = { HR(rn), HR(rm), HI(kind * 16 + op) };
    call_helper(t, h_par, 3, a, rd, -1);
    return 1;
}
static int sel_core(T *t, int rd, int rn, int rm) {
    if (rd == 15 || rn == 15 || rm == 15) return 0;
    HArg a[2] = { HR(rn), HR(rm) }; call_helper(t, h_sel, 2, a, rd, -1); return 1;
}
static int usad8_core(T *t, int rd, int rn, int rm, int ra) {
    if (rd == 15 || rn == 15 || rm == 15 || ra == 15) return 0;
    HArg a[3] = { HR(rn), HR(rm), ra < 0 ? HI(0) : HR(ra) }; call_helper(t, h_usad8, 3, a, rd, -1); return 1;
}
static int ssat16_core(T *t, int sgn, int rd, int rn, int n) {
    if (rd == 15 || rn == 15) return 0;
    HArg a[3] = { HR(rn), HI(n), HI(sgn) }; call_helper(t, h_ssat16, 3, a, rd, -1); return 1;
}
static int ext16_core(T *t, int uns, int rd, int rn, int rm, int rot) {
    if (rd == 15 || rm == 15) return 0;
    HArg a[4] = { rn == 15 ? HI(0) : HR(rn), HR(rm), HI(uns | (rn == 15 ? 0 : 2)), HI(rot) };
    call_helper(t, h_ext16, 4, a, rd, -1); return 1;
}
static int smuad_core(T *t, int rd, int ra, int rn, int rm, int x, int sub) {
    if (rd == 15 || rn == 15 || rm == 15 || ra == 15 && 0) return 0;
    HArg a[4] = { HR(rn), HR(rm), ra < 0 ? HI(0) : HR(ra), HI(x | (sub << 1) | (ra < 0 ? 0 : 4)) };
    call_helper(t, h_smuad, 4, a, rd, -1); return 1;
}
static int smlald_core(T *t, int rlo, int rhi, int rn, int rm, int x, int sub) {
    if (rlo == 15 || rhi == 15 || rlo == rhi || rn == 15 || rm == 15) return 0;
    HArg a[5] = { HR(rn), HR(rm), HR(rlo), HR(rhi), HI(x | (sub << 1)) };
    call_helper(t, h_smlald, 5, a, rlo, rhi); return 1;
}
static int pkh_core(T *t, int tb, int rd, int rn, int rm, int imm5) {
    Em *e = &t->e;
    if (rd == 15 || rn == 15 || rm == 15) return 0;
    if (!tb) {                                                   /* PKHBT: (Rn & 0xffff) | ((Rm << imm) & 0xffff0000) */
        if (imm5) a64_lsli(e, T1, rm, imm5); else a64_mov(e, T1, rm);
        a64_bfm(e, T1, rn, 0, 15);
    } else {                                                     /* PKHTB: (Rn & 0xffff0000) | ((Rm ASR imm) & 0xffff) */
        a64_asri(e, T1, rm, imm5 ? imm5 : 31);
        a64_mov(e, T2, rn);
        a64_bfm(e, T2, T1, 0, 15);
        a64_mov(e, T1, T2);
    }
    a64_mov(e, rd, T1);
    return 1;
}
/* MRS Rd, APSR/CPSR */
static int mrs_core(T *t, int rd) {
    Em *e = &t->e;
    if (rd == 15) return 0;
    a64_mrs_nzcv(e, T1);
    a64_lsri(e, T1, T1, 28); a64_lsli(e, T1, T1, 28);
    a64_ldr_u(e, SZ_W, T2, STATE, OFF(q)); a64_lsli(e, T2, T2, 27); a64_orr(e, T1, T1, T2, SH_LSL, 0);
    a64_ldr_u(e, SZ_W, T2, STATE, OFF(ge)); a64_lsli(e, T2, T2, 16); a64_orr(e, T1, T1, T2, SH_LSL, 0);
    a64_mov32(e, T2, 0x10); a64_orr(e, rd, T1, T2, SH_LSL, 0);                 /* mode bits; EPSR (T, IT) reads as zero */
    return 1;
}
/* MSR APSR_<mask>, value-in-register (src): mask bit1 = nzcvq, bit0 = g */
static int msr_core(T *t, int mask, int src) {
    Em *e = &t->e;
    if (src == 15) return 0;
    if (mask & 2) {
        a64_lsri(e, T1, src, 28); a64_lsli(e, T1, T1, 28); a64_msr_nzcv(e, T1);
        a64_ubfm(e, T1, src, 27, 27); a64_str_u(e, SZ_W, T1, STATE, OFF(q));
    }
    if (mask & 1) { a64_ubfm(e, T1, src, 16, 19); a64_str_u(e, SZ_W, T1, STATE, OFF(ge)); }
    return 1;
}

/* ARM: returns 2 when the encoding is not one of ours */
static int gaps_arm(T *t, uint32_t insn) {
    int rd = (insn >> 12) & 15, rn = (insn >> 16) & 15, rm = insn & 15;
    if ((insn & 0x0f800010) == 0x06000010 && (insn & 0x0f00) == 0x0f00) {                    /* parallel add/subtract */
        int pre = (insn >> 20) & 7, op2 = (insn >> 5) & 7;
        static const int kmap[8] = { -1, 0, 1, 2, -1, 3, 4, 5 };
        static const int omap[8] = { 0, 1, 2, 3, 4, -1, -1, 5 };
        if (kmap[pre] < 0 || omap[op2] < 0) return 0;
        return par_core(t, kmap[pre], omap[op2], rd, rn, rm);
    }
    if ((insn & 0x0ff000f0) == 0x068000b0) return sel_core(t, rd, rn, rm);                   /* SEL */
    if ((insn & 0x0ff00070) == 0x06800010) return pkh_core(t, 0, rd, rn, rm, (insn >> 7) & 31);
    if ((insn & 0x0ff00070) == 0x06800050) return pkh_core(t, 1, rd, rn, rm, (insn >> 7) & 31);
    if ((insn & 0x0ff00ff0) == 0x06a00f30) return ssat16_core(t, 1, rd, rm, ((insn >> 16) & 15) + 1);
    if ((insn & 0x0ff00ff0) == 0x06e00f30) return ssat16_core(t, 0, rd, rm, (insn >> 16) & 15);
    if ((insn & 0x0ff003f0) == 0x06800070) return ext16_core(t, 0, rd, rn, rm, ((insn >> 10) & 3) * 8);
    if ((insn & 0x0ff003f0) == 0x06c00070) return ext16_core(t, 1, rd, rn, rm, ((insn >> 10) & 3) * 8);
    if ((insn & 0x0ff0f0f0) == 0x0780f010) return usad8_core(t, (insn >> 16) & 15, rm, (insn >> 8) & 15, -1);
    if ((insn & 0x0ff000f0) == 0x07800010) return usad8_core(t, (insn >> 16) & 15, rm, (insn >> 8) & 15, rd);
    if ((insn & 0x0ff000d0) == 0x07000010 || (insn & 0x0ff000d0) == 0x07000050) {
        int ra = rd == 15 ? -1 : rd;
        return smuad_core(t, (insn >> 16) & 15, ra, rm, (insn >> 8) & 15, (insn >> 5) & 1, (insn >> 6) & 1);
    }
    if ((insn & 0x0ff000d0) == 0x07400010 || (insn & 0x0ff000d0) == 0x07400050)
        return smlald_core(t, rd, (insn >> 16) & 15, rm, (insn >> 8) & 15, (insn >> 5) & 1, (insn >> 6) & 1);
    return 2;
}

/* ARMv8 CRC32{B,H,W} / CRC32C{B,H,W}: the same operation in A64. A host without it (none expected) leaves them to the embedder. */
static int crc_core(T *t, int sz, int c, int rd, int rn, int rm) {
    if (sz == 3 || rd == 15 || rn == 15 || rm == 15 || !(getauxval(AT_HWCAP) & (1u << 7) /* HWCAP_CRC32 */)) return 0;
    em(&t->e, 0x1AC04000u | ((uint32_t)c << 12) | ((uint32_t)sz << 10) | (rm << 16) | (rn << 5) | rd);
    return 1;
}
