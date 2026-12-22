/* Advanced SIMD (NEON) data-processing. Guest D/Q registers live in A32State.d[]. Included after vfp.inc. */
#define NV_N 20
#define NV_M 21
#define NV_D 22
#define NV_T 23
#define A3SAME(q, u, sz, opc, rm, rn, rd) (0x0E200400u | ((q) << 30) | ((u) << 29) | ((sz) << 22) | ((rm) << 16) | ((opc) << 11) | ((rn) << 5) | (rd))
#define A3DIFF(q, u, sz, opc, rm, rn, rd) (0x0E200000u | ((q) << 30) | ((u) << 29) | ((sz) << 22) | ((rm) << 16) | ((opc) << 12) | ((rn) << 5) | (rd))
#define A2MISC(q, u, sz, opc, rn, rd) (0x0E200800u | ((q) << 30) | ((u) << 29) | ((sz) << 22) | ((opc) << 12) | ((rn) << 5) | (rd))
#define ASHIFT(q, u, ihb, opc, rn, rd) (0x0F000400u | ((q) << 30) | ((u) << 29) | ((ihb) << 16) | ((opc) << 11) | ((rn) << 5) | (rd))

static void nld(T *t, int v, int reg, int q) {
    Em *e = &t->e;
    if (q) {
        if (reg & 1) { a64_addix(e, T0, STATE, DOFF(reg)); em(e, 0x3DC00000u | (T0 << 5) | v); }
        else a64f_ldr(e, 4, v, STATE, DOFF(reg));
    } else a64f_ldr(e, 3, v, STATE, DOFF(reg));
}
static void nst(T *t, int v, int reg, int q) {
    Em *e = &t->e;
    if (q) {
        if (reg & 1) { a64_addix(e, T0, STATE, DOFF(reg)); em(e, 0x3D800000u | (T0 << 5) | v); }
        else a64f_str(e, 4, v, STATE, DOFF(reg));
    } else a64f_str(e, 3, v, STATE, DOFF(reg));
}
/* NEON floating point runs with the "standard FPSCR" (FZ=1, DN=1, round-to-nearest) */
static void nfp_begin(T *t) { a64_mov32(&t->e, T1, 0x03000000u); a64_msr_fpcr(&t->e, T1); }
static void nfp_end(T *t) {
    Em *e = &t->e;
    a64_ldr_u(e, SZ_W, T1, STATE, OFF(fpscr));
    a64_ubfm(e, T1, T1, 22, 26); a64_lsli(e, T1, T1, 22); a64_msr_fpcr(e, T1);
}
#define DREG(insn) ((((insn) >> 22) & 1) << 4 | (((insn) >> 12) & 15))
#define NREG(insn) ((((insn) >> 7) & 1) << 4 | (((insn) >> 16) & 15))
#define MREG(insn) ((((insn) >> 5) & 1) << 4 | ((insn) & 15))

static void nfmovi(T *t, int v, int q, int imm8) { em(&t->e, 0x0F00F400u | (q << 30) | ((imm8 >> 5) << 16) | ((imm8 & 31) << 5) | v); }
/* AArch32 VRECPS / VRSQRTS are not fused: step = 2 - n*m (or (3 - n*m)/2) with the product rounded; inf*0 gives 2.0 / 1.5 */
static int nrecps(T *t, int d, int n, int m, int q, int rs) {
    Em *e = &t->e;
    nld(t, NV_N, n, q); nld(t, NV_M, m, q);
    nfp_begin(t);
    em(e, A3SAME(q, 1, 0, 27, NV_M, NV_N, NV_T));                          /* t = n*m */
    nfmovi(t, 25, q, rs ? 0x08 : 0x00);                                    /* 3.0 or 2.0 */
    em(e, A3SAME(q, 0, 2, 26, NV_T, 25, NV_D));                            /* u = c - t */
    if (rs) { nfmovi(t, 26, q, 0x60); em(e, A3SAME(q, 1, 0, 27, 26, NV_D, NV_D)); }   /* u *= 0.5 */
    em(e, A3SAME(q, 0, rs ? 2 : 0, 31, NV_M, NV_N, 24));                   /* fused step: handles inf*0 */
    em(e, A3SAME(q, 0, 0, 28, NV_N, NV_N, 27));                            /* n ordered */
    em(e, A3SAME(q, 0, 0, 28, NV_M, NV_M, 28));                            /* m ordered */
    em(e, A3SAME(q, 0, 0, 3, 28, 27, 27));                                 /* both ordered */
    em(e, A3SAME(q, 0, 0, 28, NV_T, NV_T, 28));                            /* t ordered */
    em(e, A3SAME(q, 0, 1, 3, 28, 27, 27));                                 /* mask = ordered inputs && NaN product */
    em(e, A3SAME(q, 1, 1, 3, NV_D, 24, 27));                               /* bsl: mask ? fused : unfused */
    nfp_end(t);
    nst(t, 27, d, q);
    return 1;
}

static int n3same(T *t, uint32_t insn) {
    Em *e = &t->e;
    int U = (insn >> 24) & 1, size = (insn >> 20) & 3, opc = (insn >> 8) & 15, b4 = (insn >> 4) & 1, q = (insn >> 6) & 1;
    int d = DREG(insn), n = NREG(insn), m = MREG(insn);
    if (q && ((d | n | m) & 1)) return 0;
    uint32_t a64o = 0; int accum = 0, swap = 0, fp = 0, nonfused = 0, a = size >> 1;
    int ouq = U, osz = size;
    switch (opc) {
    case 0: a64o = b4 ? 1 : 0; break;
    case 1: if (!b4) a64o = 2; else { a64o = 3; accum = (U && size >= 1); } break;
    case 2: a64o = b4 ? 5 : 4; break;
    case 3: a64o = b4 ? 7 : 6; break;
    case 4: a64o = b4 ? 9 : 8; swap = 1; break;
    case 5: a64o = b4 ? 11 : 10; swap = 1; break;
    case 6: a64o = b4 ? 13 : 12; break;
    case 7: a64o = b4 ? 15 : 14; accum = b4; break;
    case 8: a64o = b4 ? 17 : 16; break;
    case 9: if (!b4) { a64o = 18; accum = 1; } else { a64o = 19; if (U && size != 0) return 0; } break;
    case 10: a64o = b4 ? 21 : 20; if (q || size == 3) return 0; break;
    case 11: if (!b4) { a64o = 22; if (size == 0 || size == 3) return 0; } else { if (U || q || size == 3) return 0; a64o = 23; } break;
    case 12: if (!b4 || U || (size & 1)) return 0; fp = 1; a64o = 25; accum = 1; break;
    case 13:
        if (size & 1) return 0; fp = 1;
        if (!b4) { a64o = 26; if (U && a == 0 && q) {} if (U && !a && 0) {} if (U && !a) { if (q) return 0; } }
        else if (!U) { fp = 1; nonfused = 1; a64o = 27; accum = 1; }
        else { if (a) return 0; a64o = 27; }
        break;
    case 14:
        if (size & 1) return 0; fp = 1;
        if (!b4) { if (!U && a) return 0; a64o = 28; }
        else { if (!U) return 0; a64o = 29; }
        break;
    case 15:
        if (size & 1) return 0; fp = 1;
        if (!b4) { a64o = 30; if (U && q) return 0; }
        else if (!U) return nrecps(t, d, n, m, q, a);
        else { a64o = 24; ouq = 0; }                                    /* ARMv8 VMAXNM / VMINNM (bit 21 = min) */
        break;
    default: return 0;
    }
    if (!fp && size == 3 && (opc == 0 && !b4 && 0)) return 0;
    int aq = q || (!fp && size == 3);
    nld(t, NV_N, n, q); nld(t, NV_M, m, q);
    if (accum) nld(t, NV_D, d, q);
    if (fp) nfp_begin(t);
    if (nonfused) {                                             /* VMLA.F32 / VMLS.F32: rounded multiply, then add/sub */
        em(e, A3SAME(aq, 1, 0, 27, NV_M, NV_N, NV_T));              /* fmul */
        if (!a) em(e, A3SAME(aq, 0, 0, 26, NV_T, NV_D, NV_D));      /* fadd Vd, Vd, prod */
        else em(e, A3SAME(aq, 0, 2, 26, NV_T, NV_D, NV_D));         /* fsub Vd, Vd, prod */
    } else {
        int rn = swap ? NV_M : NV_N, rm = swap ? NV_N : NV_M;
        em(e, A3SAME(aq, ouq, osz, a64o, rm, rn, NV_D));
    }
    if (fp) nfp_end(t);
    nst(t, NV_D, d, q);
    return 1;
}

static int nmodimm(T *t, uint32_t insn) {
    Em *e = &t->e;
    int q = (insn >> 6) & 1, op = (insn >> 5) & 1, cmode = (insn >> 8) & 15, d = DREG(insn);
    int imm8 = (((insn >> 24) & 1) << 7) | (((insn >> 16) & 7) << 4) | (insn & 15);
    if (q && (d & 1)) return 0;
    int accum = ((cmode & 1) && cmode < 12);                    /* VORR / VBIC immediate read the destination */
    if (accum) nld(t, NV_D, d, q);
    if (cmode == 15 && op) return 0;
    em(e, 0x0F000400u | (q << 30) | (op << 29) | ((imm8 >> 5) << 16) | (cmode << 12) | ((imm8 & 31) << 5) | NV_D);
    nst(t, NV_D, d, q);
    return 1;
}

static int nshift(T *t, uint32_t insn) {
    Em *e = &t->e;
    int U = (insn >> 24) & 1, imm6 = (insn >> 16) & 63, L = (insn >> 7) & 1, q = (insn >> 6) & 1, opc = (insn >> 8) & 15;
    int d = DREG(insn), m = MREG(insn), ihb = (L << 6) | imm6;
    if ((ihb >> 3) == 0) return 0;
    int a64o, accum = 0, narrow = 0, wide = 0, fx = 0, uu = U;
    switch (opc) {
    case 0: a64o = 0; break;
    case 1: a64o = 2; accum = 1; break;
    case 2: a64o = 4; break;
    case 3: a64o = 6; accum = 1; break;
    case 4: if (!U) return 0; a64o = 8; accum = 1; break;
    case 5: a64o = 10; accum = U; break;
    case 6: if (!U) return 0; a64o = 12; break;
    case 7: a64o = 14; break;
    case 8: if (L) return 0; a64o = q ? 17 : 16; narrow = 1; break;
    case 9: if (L) return 0; a64o = q ? 19 : 18; narrow = 1; break;
    case 10: if (L || q) return 0; a64o = 20; wide = 1; break;
    case 14: if (L) return 0; a64o = 28; fx = 1; break;
    case 15: if (L) return 0; a64o = 31; fx = 1; break;
    default: return 0;
    }
    int rq = (narrow || wide) ? 0 : q;                          /* register width of the *shared* operand */
    if (!narrow && !wide && (q && ((d | m) & 1))) return 0;
    if (narrow && (m & 1)) return 0;
    if (wide && (d & 1)) return 0;
    int aq = (narrow || wide) ? 0 : (q || L);
    if (narrow) nld(t, NV_M, m, 1); else nld(t, NV_M, m, rq);
    if (accum) nld(t, NV_D, d, q);
    if (fx) nfp_begin(t);
    em(e, ASHIFT(aq, uu, ihb, a64o, NV_M, NV_D));
    if (fx) nfp_end(t);
    if (wide) nst(t, NV_D, d, 1); else if (narrow) nst(t, NV_D, d, 0); else nst(t, NV_D, d, q);
    return 1;
}

static int n3diff(T *t, uint32_t insn) {
    Em *e = &t->e;
    int U = (insn >> 24) & 1, size = (insn >> 20) & 3, opc = (insn >> 8) & 15;
    int d = DREG(insn), n = NREG(insn), m = MREG(insn);
    if (size == 3) return 0;
    int accum = 0, nq = 0, mq = 0, dq = 1;                      /* register widths: n, m, d */
    switch (opc) {
    case 0: case 2: case 7: case 12: break;
    case 5: case 8: case 10: accum = 1; break;
    case 9: case 11: if (U || size == 0) { return 0; } accum = 1; break;
    case 13: if (U || size == 0) return 0; break;
    case 1: case 3: nq = 1; break;
    case 4: case 6: nq = 1; mq = 1; dq = 0; break;
    case 14: if (U || size != 0) return 0; break;
    default: return 0;
    }
    if ((dq && (d & 1)) || (nq && (n & 1)) || (mq && (m & 1))) return 0;
    nld(t, NV_N, n, nq); nld(t, NV_M, m, mq);
    if (accum) nld(t, NV_D, d, 1);
    em(e, A3DIFF(0, U, size, opc, NV_M, NV_N, NV_D));
    nst(t, NV_D, d, dq);
    return 1;
}

/* one A64 vector instruction on a whole D or Q register, under the "standard FPSCR" */
static int nv8_misc(T *t, uint32_t op, int d, int m, int q) {
    if (q && ((d | m) & 1)) return 0;
    nld(t, NV_M, m, q);
    nfp_begin(t);
    em(&t->e, op | ((uint32_t)q << 30) | (NV_M << 5) | NV_D);
    nfp_end(t);
    nst(t, NV_D, d, q);
    return 1;
}

static int n2misc(T *t, uint32_t insn) {
    Em *e = &t->e;
    int A = (insn >> 16) & 3, size = (insn >> 18) & 3, B = (insn >> 6) & 31, q = (insn >> 6) & 1;
    int d = DREG(insn), m = MREG(insn);
    int bb = B >> 1;                                            /* bits 10:7 */
    int u = 0, op = -1, fp = 0, accum = 0, aq = q, nq = q, dq = q, fsz = size;
    if (A == 0) {
        switch (bb) {
        case 0: u = 0; op = 0; if (size >= 3) return 0; break;                 /* VREV64 */
        case 1: u = 1; op = 0; if (size >= 2) return 0; break;                 /* VREV32 */
        case 2: u = 0; op = 1; if (size) return 0; break;                      /* VREV16 */
        case 4: case 5: u = bb & 1; op = 2; if (size == 3) return 0; break;    /* VPADDL */
        case 8: u = 0; op = 4; if (size == 3) return 0; break;                 /* VCLS */
        case 9: u = 1; op = 4; if (size == 3) return 0; break;                 /* VCLZ */
        case 10: u = 0; op = 5; if (size) return 0; break;                     /* VCNT */
        case 11: u = 1; op = 5; if (size) return 0; break;                     /* VMVN */
        case 12: case 13: u = bb & 1; op = 6; accum = 1; if (size == 3) return 0; break;   /* VPADAL */
        case 14: u = 0; op = 7; if (size == 3) return 0; break;                /* VQABS */
        case 15: u = 1; op = 7; if (size == 3) return 0; break;                /* VQNEG */
        default: return 0;
        }
    } else if (A == 1) {
        int F = (B >> 4) & 1, g = bb & 7;
        if (F && size != 2) return 0;
        if (!F && size == 3) return 0;
        switch (g) {
        case 0: u = 0; op = F ? 12 : 8; break;
        case 1: u = 1; op = F ? 12 : 8; break;
        case 2: u = 0; op = F ? 13 : 9; break;
        case 3: u = 1; op = F ? 13 : 9; break;
        case 4: u = 0; op = F ? 14 : 10; break;
        case 6: u = 0; op = F ? 15 : 11; break;
        case 7: u = 1; op = F ? 15 : 11; break;
        default: return 0;
        }
        fp = F;
    } else if (A == 2) {
        if (size == 2 && (bb == 8 || bb == 9 || bb == 10 || bb == 11 || bb == 13 || bb == 15)) {   /* ARMv8 VRINT */
            uint32_t o = bb == 8 ? 0x0E218800u : bb == 9 ? 0x2E219800u : bb == 10 ? 0x2E218800u
                       : bb == 11 ? 0x0EA19800u : bb == 13 ? 0x0E219800u : 0x0EA18800u;           /* N X A Z M P */
            return nv8_misc(t, o, d, m, q);
        }
        if (bb == 0) {                                          /* VSWP */
            if (size) return 0;
            if (q && ((d | m) & 1)) return 0;
            nld(t, NV_N, d, q); nld(t, NV_M, m, q); nst(t, NV_N, m, q); nst(t, NV_M, d, q); return 1;
        }
        if (bb >= 1 && bb <= 3) {                               /* VTRN / VUZP / VZIP */
            if (q && ((d | m) & 1)) return 0;
            if (size == 3 || (!q && size == 2 && bb != 1)) return 0;
            uint32_t o1 = bb == 1 ? 2 : bb == 2 ? 1 : 3, o2 = o1 | 4;
            nld(t, NV_N, d, q); nld(t, NV_M, m, q);
            em(e, 0x0E000800u | (q << 30) | (size << 22) | (NV_M << 16) | (o1 << 12) | (NV_N << 5) | NV_D);
            em(e, 0x0E000800u | (q << 30) | (size << 22) | (NV_M << 16) | (o2 << 12) | (NV_N << 5) | NV_T);
            nst(t, NV_D, d, q); nst(t, NV_T, m, q);
            return 1;
        }
        if (bb == 4 || bb == 5) {                               /* VMOVN / VQMOVUN / VQMOVN */
            if (size == 3 || (m & 1)) return 0;
            int bit6 = q;
            if (bb == 4 && bit6 == 0) { op = 9; u = 0; }                                    /* XTN */
            else if (bb == 4) { op = 9; u = 1; }                                            /* SQXTUN */
            else { op = 10; u = bit6; }                                                     /* SQXTN / UQXTN */
            nld(t, NV_M, m, 1);
            em(e, A2MISC(0, u, size, op == 9 ? 0x12 : 0x14, NV_M, NV_D));
            nst(t, NV_D, d, 0);
            return 1;
        }
        if ((bb == 12 || bb == 14) && !q && size == 1) {          /* VCVT.F16.F32 / VCVT.F32.F16 */
            if (bb == 12) {
                if (m & 1) return 0;
                nld(t, NV_M, m, 1); nfp_begin(t);
                em(e, 0x0E216800u | (NV_M << 5) | NV_D);                  /* fcvtn Vd.4H, Vn.4S */
                nfp_end(t); nst(t, NV_D, d, 0);
            } else {
                if (d & 1) return 0;
                nld(t, NV_M, m, 0); nfp_begin(t);
                em(e, 0x0E217800u | (NV_M << 5) | NV_D);                  /* fcvtl Vd.4S, Vn.4H */
                nfp_end(t); nst(t, NV_D, d, 1);
            }
            return 1;
        }
        if (bb == 6 && !q) {                                    /* VSHLL (shift = element size) */
            if (size == 3 || (d & 1)) return 0;
            nld(t, NV_M, m, 0);
            em(e, A2MISC(0, 1, size, 0x13, NV_M, NV_D));
            nst(t, NV_D, d, 1);
            return 1;
        }
        return 0;
    } else {                                                    /* A == 3 */
        if (bb < 8) {                                           /* ARMv8 VCVT{A,N,P,M}.{S32,U32}.F32 */
            static const uint32_t o[4] = { 0x0E21C800u, 0x0E21A800u, 0x0EA1A800u, 0x0E21B800u };  /* FCVT{A,N,P,M}S */
            if (size != 2) return 0;
            return nv8_misc(t, o[bb >> 1] | ((bb & 1) << 29), d, m, q);
        }
        int hi = bb >> 2;                                       /* bits 10:9 */
        int F = bb & 2 ? 1 : 0;
        if (hi == 2) {                                          /* VRECPE / VRSQRTE */
            int rs = bb & 1; F = (bb >> 1) & 1;
            if (size != 2) return 0;
            fp = F; u = rs; op = F ? 0x1d : 0x1c; fsz = F ? 2 : 2;
            if (F) fsz = 2;
            goto emit_fp_misc;
        }
        if (hi == 3) {                                          /* VCVT between float and integer */
            int cv = bb & 3;
            if (size != 2) return 0;
            fp = 1;
            if (cv == 0) { u = 0; op = 0x1d; fsz = 0; } else if (cv == 1) { u = 1; op = 0x1d; fsz = 0; }
            else if (cv == 2) { u = 0; op = 0x1b; fsz = 2; } else { u = 1; op = 0x1b; fsz = 2; }
            goto emit_fp_misc;
        }
        return 0;
    }
    (void)nq; (void)dq; (void)aq;
    /* integer / FP two-register ops with matching widths */
    {
        int osz = size;
        if (op >= 8 && op <= 15) { /* compare-with-zero / abs / neg */ }
        static const unsigned char opmap[16] = { 0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0a, 0x0b, 0x0c, 0x0d, 0x0e, 0x0f };
        int a64o = opmap[op];
        if (A == 0) a64o = op == 0 ? 0x00 : op == 1 ? 0x01 : op == 2 ? 0x02 : op == 4 ? 0x04 : op == 5 ? 0x05 : op == 6 ? 0x06 : 0x07;
        if (fp) { osz = 2; }
        if (q && ((d | m) & 1)) return 0;
        int use_q = q || (0);
        nld(t, NV_M, m, q);
        if (accum) nld(t, NV_D, d, q);
        if (fp) nfp_begin(t);
        em(e, A2MISC(use_q, u, osz, a64o, NV_M, NV_D));
        if (fp) nfp_end(t);
        nst(t, NV_D, d, q);
        return 1;
    }
emit_fp_misc:
    if (q && ((d | m) & 1)) return 0;
    nld(t, NV_M, m, q);
    nfp_begin(t);
    em(e, A2MISC(q, u, fsz, op, NV_M, NV_D));
    nfp_end(t);
    nst(t, NV_D, d, q);
    return 1;
}

static int nvext(T *t, uint32_t insn) {
    Em *e = &t->e;
    int q = (insn >> 6) & 1, imm4 = (insn >> 8) & 15, d = DREG(insn), n = NREG(insn), m = MREG(insn);
    if (q && ((d | n | m) & 1)) return 0;
    if (!q && imm4 > 7) return 0;
    nld(t, NV_N, n, q); nld(t, NV_M, m, q);
    em(e, 0x2E000000u | (q << 30) | (NV_M << 16) | (imm4 << 11) | (NV_N << 5) | NV_D);
    nst(t, NV_D, d, q);
    return 1;
}

static int ntbl(T *t, uint32_t insn) {                           /* VTBL / VTBX */
    Em *e = &t->e;
    int len = (insn >> 8) & 3, op = (insn >> 6) & 1, d = DREG(insn), n = NREG(insn), m = MREG(insn);
    int cnt = len + 1;
    if (n + cnt > 32) return 0;
    int k = 0, vr = 26;
    while (k < cnt) {
        if (k + 1 < cnt) { a64_addix(e, T0, STATE, DOFF(n + k)); em(e, 0x3DC00000u | (T0 << 5) | vr); k += 2; }
        else { a64f_ldr(e, 3, vr, STATE, DOFF(n + k)); k++; }
        vr++;
    }
    int nregs = (cnt + 1) / 2;
    nld(t, NV_M, m, 0);
    /* TBL with zero fill for out-of-range lookups (table halves beyond the real length are zero) */
    em(e, 0x0E000000u | (NV_M << 16) | ((nregs - 1) << 13) | (26 << 5) | NV_T);
    if (op) {                                                   /* VTBX: indices >= 8*cnt keep the old destination byte */
        nld(t, NV_D, d, 0);
        int imm8 = cnt * 8;
        em(e, 0x0F00E400u | ((imm8 >> 5) << 16) | ((imm8 & 31) << 5) | 25);        /* movi v25.8b, #imm8 (v25 is free after the lookup) */
        em(e, A3SAME(0, 1, 0, 7, 25, NV_M, 25));                                   /* cmhs v25.8b, idx, v25 */
        em(e, A3SAME(0, 1, 1, 3, NV_T, NV_D, 25));                                 /* bsl: mask ? old : looked-up */
        nst(t, 25, d, 0);
    } else nst(t, NV_T, d, 0);
    return 1;
}

static int nvdup_scalar(T *t, uint32_t insn) {
    Em *e = &t->e;
    int imm4 = (insn >> 16) & 15, q = (insn >> 6) & 1, d = DREG(insn), m = MREG(insn);
    if (q && (d & 1)) return 0;
    if (!(imm4 & 7)) return 0;
    nld(t, NV_M, m, 0);
    em(e, 0x0E000400u | (q << 30) | (imm4 << 16) | (NV_M << 5) | NV_D);
    nst(t, NV_D, d, q);
    return 1;
}

static int nscalar(T *t, uint32_t insn);
static int neon_dp(T *t, uint32_t insn) {
    int U = (insn >> 24) & 1, b23 = (insn >> 23) & 1, b4 = (insn >> 4) & 1, b6 = (insn >> 6) & 1;
    if (!b23) return n3same(t, insn);
    if (b4) {
        if (((insn >> 19) & 7) == 0 && !((insn >> 7) & 1)) return nmodimm(t, insn);
        return nshift(t, insn);
    }
    int size = (insn >> 20) & 3;
    if (size != 3) { if (!b6) return n3diff(t, insn); return nscalar(t, insn); }
    if (!U) return nvext(t, insn);
    switch ((insn >> 10) & 3) {
    case 3: return nvdup_scalar(t, insn);
    case 2: return ntbl(t, insn);
    default: return n2misc(t, insn);
    }
}

/* ---- two registers and a scalar (by-element) ---- */
static int nscalar(T *t, uint32_t insn) {
    Em *e = &t->e;
    int Q = (insn >> 24) & 1, size = (insn >> 20) & 3, opc = (insn >> 8) & 15;
    int d = DREG(insn), n = NREG(insn);
    if (size == 0 || size == 3) return 0;
    int sreg, idx;
    if (size == 1) { sreg = insn & 7; idx = (((insn >> 5) & 1) << 1) | ((insn >> 3) & 1); }
    else { sreg = insn & 15; idx = (insn >> 5) & 1; }
    int a64o, u = 0, accum = 0, fp = 0, nonfused = 0, long_ = 0, q = Q;
    switch (opc) {
    case 0: a64o = 0; u = 1; accum = 1; break;                                  /* VMLA.I */
    case 4: a64o = 4; u = 1; accum = 1; break;                                  /* VMLS.I */
    case 8: a64o = 8; break;                                                    /* VMUL.I */
    case 1: case 5: if (size != 2) return 0; fp = 1; nonfused = 1; accum = 1; a64o = 9; break;   /* VMLA.F / VMLS.F */
    case 9: if (size != 2) return 0; fp = 1; a64o = 9; break;                   /* VMUL.F */
    case 2: a64o = 2; u = Q; accum = 1; long_ = 1; break;                       /* VMLAL */
    case 6: a64o = 6; u = Q; accum = 1; long_ = 1; break;                       /* VMLSL */
    case 10: a64o = 10; u = Q; long_ = 1; break;                                /* VMULL */
    case 3: if (Q) return 0; a64o = 3; accum = 1; long_ = 1; break;             /* VQDMLAL */
    case 7: if (Q) return 0; a64o = 7; accum = 1; long_ = 1; break;             /* VQDMLSL */
    case 11: if (Q) return 0; a64o = 11; long_ = 1; break;                      /* VQDMULL */
    case 12: a64o = 12; if (size == 0) return 0; break;                         /* VQDMULH */
    case 13: a64o = 13; break;                                                  /* VQRDMULH */
    default: return 0;
    }
    if (long_) { q = 0; if (d & 1) return 0; }
    else if (q && ((d | n) & 1)) return 0;
    nld(t, NV_N, n, q);
    a64f_ldr(e, 3, 7, STATE, DOFF(sreg));                                       /* scalar's D register -> v7 */
    if (accum) nld(t, NV_D, d, long_ ? 1 : q);
    int L = size == 1 ? ((idx >> 1) & 1) : (idx & 1), M = size == 1 ? (idx & 1) : 0, H = 0;
    if (fp) nfp_begin(t);
    if (nonfused) {
        em(e, 0x0F000000u | (q << 30) | (0 << 29) | (size << 22) | (L << 21) | (M << 20) | (7 << 16) | (9 << 12) | (H << 11) | (NV_N << 5) | NV_T);   /* fmul t, n, v7[idx] */
        if (opc == 1) em(e, A3SAME(q, 0, 0, 26, NV_T, NV_D, NV_D)); else em(e, A3SAME(q, 0, 2, 26, NV_T, NV_D, NV_D));
    } else {
        em(e, 0x0F000000u | (q << 30) | (u << 29) | (size << 22) | (L << 21) | (M << 20) | (7 << 16) | (a64o << 12) | (H << 11) | (NV_N << 5) | NV_D);
    }
    if (fp) nfp_end(t);
    nst(t, NV_D, d, long_ ? 1 : q);
    return 1;
}

/* ---- VLDn / VSTn ---- */
static void nldst_wb(T *t, int rn, int rm, int bytes) {
    Em *e = &t->e;
    if (rm == 15) return;
    if (rm == 13) a64_addi(e, rn, rn, bytes, 0, 0); else a64_add(e, rn, rn, rm, SH_LSL, 0, 0);
}
static int nldst(T *t, uint32_t insn) {
    Em *e = &t->e;
    int L = (insn >> 21) & 1, rn = (insn >> 16) & 15, rm = insn & 15, d = DREG(insn);
    if (rn == 15) return 0;
    if (!((insn >> 23) & 1)) {                                                  /* multiple structures */
        int type = (insn >> 8) & 15, size = (insn >> 6) & 3;
        int nregs, n, sp;
        switch (type) {
        case 7: nregs = 1; n = 1; sp = 1; break;
        case 10: nregs = 2; n = 1; sp = 1; break;
        case 6: nregs = 3; n = 1; sp = 1; break;
        case 2: nregs = 4; n = 1; sp = 1; break;
        case 8: nregs = 2; n = 2; sp = 1; break;
        case 9: nregs = 2; n = 2; sp = 2; break;
        case 3: nregs = 4; n = 2; sp = 1; break;
        case 4: nregs = 3; n = 3; sp = 1; break;
        case 5: nregs = 3; n = 3; sp = 2; break;
        case 0: nregs = 4; n = 4; sp = 1; break;
        case 1: nregs = 4; n = 4; sp = 2; break;
        default: return 0;
        }
        if (n > 1 && size == 3) return 0;
        if (d + (nregs - 1) * sp >= 32 + 0 && d + (nregs - 1) * sp > 31) return 0;
        if (n == 1) {                                                           /* VLD1/VST1: plain copy */
            for (int k = 0; k < nregs; k++) {
                if (L) { a64_ldrx_u(e, T1, rn, 8 * k); a64_strx_u(e, T1, STATE, DOFF(d + k)); }
                else { a64_ldrx_u(e, T1, STATE, DOFF(d + k)); a64_strx_u(e, T1, rn, 8 * k); }
            }
        } else if (type == 3) {                                                 /* VLD2 with 4 D registers: two Q-wide LD2 halves */
            if (!L) { nld(t, 24, d, 1); nld(t, 25, d + 2, 1); }
            em(e, 0x0C000000u | (1 << 30) | (L << 22) | (8 << 12) | (size << 10) | (rn << 5) | 24);
            if (L) { nst(t, 24, d, 1); nst(t, 25, d + 2, 1); }
        } else {
            uint32_t opc = n == 2 ? 8 : n == 3 ? 4 : 0;
            if (!L) for (int k = 0; k < n; k++) nld(t, 24 + k, d + k * sp, 0);
            em(e, 0x0C000000u | (L << 22) | (opc << 12) | (size << 10) | (rn << 5) | 24);
            if (L) for (int k = 0; k < n; k++) nst(t, 24 + k, d + k * sp, 0);
        }
        nldst_wb(t, rn, rm, nregs * 8);
        return 1;
    }
    int size = (insn >> 10) & 3, nn = ((insn >> 8) & 3) + 1;
    if (size == 3) {                                                            /* all lanes */
        if (!L) return 0;
        int sz = (insn >> 6) & 3, T = (insn >> 5) & 1, a = (insn >> 4) & 1;
        if (sz == 3 || (a && nn == 1 && sz == 0 && 0)) return 0;
        int inc = T ? 2 : 1;
        if (nn == 1) {
            em(e, 0x0D40C000u | (sz << 10) | (rn << 5) | 24);
            nst(t, 24, d, 0); if (T) nst(t, 24, d + 1, 0);
        } else {
            uint32_t base = nn == 2 ? 0x0D60C000u : nn == 3 ? 0x0D40E000u : 0x0D60E000u;
            em(e, base | (sz << 10) | (rn << 5) | 24);
            for (int k = 0; k < nn; k++) nst(t, 24 + k, d + k * inc, 0);
        }
        nldst_wb(t, rn, rm, nn * (1 << sz));
        return 1;
    }
    int ia = (insn >> 4) & 15, esz = 1 << size, idx, inc = 1;
    if (size == 0) idx = ia >> 1;
    else if (size == 1) { idx = ia >> 2; inc = (ia & 2) ? 2 : 1; }
    else { idx = ia >> 3; inc = (ia & 4) ? 2 : 1; }
    if (d + (nn - 1) * inc > 31) return 0;
    for (int k = 0; k < nn; k++) {
        uint32_t so = DOFF(d + k * inc) + idx * esz;
        if (L) { a64_ldr_u(e, size, T1, rn, k * esz); a64_str_u(e, size, T1, STATE, so); }
        else { a64_ldr_u(e, size, T1, STATE, so); a64_str_u(e, size, T1, rn, k * esz); }
    }
    nldst_wb(t, rn, rm, nn * esz);
    return 1;
}
