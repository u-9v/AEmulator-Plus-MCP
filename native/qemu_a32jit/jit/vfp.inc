/* VFPv3/v4 scalar support (single + double, D32). Guest D registers live in A32State.d[]; S(n) is the 32-bit word n of that array. */
#define DOFF(n) ((uint32_t)(offsetof(A32State, d) + 8u * (n)))
#define SOFF(n) ((uint32_t)(offsetof(A32State, d) + 4u * (n)))
#define FV0 16
#define FV1 17
#define FV2 18
#define FV3 19
static inline uint32_t fpoff(int dp, int idx) { return dp ? DOFF(idx) : SOFF(idx); }
static inline void fld(T *t, int dp, int v, int idx) { a64f_ldr(&t->e, dp ? 3 : 2, v, STATE, fpoff(dp, idx)); }
static inline void fst(T *t, int dp, int v, int idx) { a64f_str(&t->e, dp ? 3 : 2, v, STATE, fpoff(dp, idx)); }
static inline int vidx(int dp, int hi4, int bit) { return dp ? ((bit << 4) | hi4) : ((hi4 << 1) | bit); }

/* A64 scalar encodings used for the ARMv8 AArch32 additions (bit 22 selects double) */
#define V8_FRINTN 0x1E244000u
#define V8_FRINTP 0x1E24C000u
#define V8_FRINTM 0x1E254000u
#define V8_FRINTZ 0x1E25C000u
#define V8_FRINTA 0x1E264000u
#define V8_FRINTX 0x1E274000u
#define V8_FRINTI 0x1E27C000u
static inline void v8_un(Em *e, uint32_t op, int dp, int d, int n) { em(e, op | (dp ? 0x00400000u : 0) | (n << 5) | d); }

/* The unconditional VFP instructions of ARMv8 (same word in ARM and Thumb): VSEL, VMAXNM/VMINNM, VRINT{A,N,P,M},
 * VCVT{A,N,P,M}. AArch32 and A64 give them the same results. */
static int vfp_v8(T *t, uint32_t insn) {
    Em *e = &t->e;
    int size = (insn >> 8) & 3;
    if ((insn & 0x00000c10) != 0x00000800 || size < 2) return 0;          /* single and double only (no half) */
    int dp = size == 3;
    int d = vidx(dp, (insn >> 12) & 15, (insn >> 22) & 1);
    int n = vidx(dp, (insn >> 16) & 15, (insn >> 7) & 1);
    int m = vidx(dp, insn & 15, (insn >> 5) & 1);
    if ((insn & 0xff800040) == 0xfe000000) {                              /* VSEL: EQ VS GE GT */
        static const uint8_t cc[4] = { 0, 6, 10, 12 };
        fld(t, dp, FV0, n); fld(t, dp, FV1, m);
        em(e, 0x1E200C00u | (dp ? 0x00400000u : 0) | (FV1 << 16) | (cc[(insn >> 20) & 3] << 12) | (FV0 << 5) | FV2);
        fst(t, dp, FV2, d);
        return 1;
    }
    if ((insn & 0xffb00000) == 0xfe800000) {                              /* VMAXNM / VMINNM */
        fld(t, dp, FV0, n); fld(t, dp, FV1, m);
        em(e, ((insn & 0x40) ? 0x1E207800u : 0x1E206800u) | (dp ? 0x00400000u : 0) | (FV1 << 16) | (FV0 << 5) | FV2);
        fst(t, dp, FV2, d);
        return 1;
    }
    int rm = (insn >> 16) & 3;                                            /* A N P M */
    if ((insn & 0xffbc00c0) == 0xfeb80040) {                              /* VRINTA/N/P/M */
        static const uint32_t op[4] = { V8_FRINTA, V8_FRINTN, V8_FRINTP, V8_FRINTM };
        fld(t, dp, FV0, m); v8_un(e, op[rm], dp, FV2, FV0); fst(t, dp, FV2, d);
        return 1;
    }
    if ((insn & 0xffbc0040) == 0xfebc0040) {                              /* VCVTA/N/P/M to a 32-bit integer in Sd */
        static const uint32_t op[4] = { 0x1E240000u, 0x1E200000u, 0x1E280000u, 0x1E300000u };   /* FCVT{A,N,P,M}S */
        int sd = vidx(0, (insn >> 12) & 15, (insn >> 22) & 1);
        fld(t, dp, FV0, m);
        em(e, op[rm] | ((insn & 0x80) ? 0 : 0x10000u) | (dp ? 0x00400000u : 0) | (FV0 << 5) | T1);
        a64_str_u(e, SZ_W, T1, STATE, SOFF(sd));
        return 1;
    }
    return 0;
}

static int vfp_dp(T *t, uint32_t insn, int dp) {
    Em *e = &t->e;
    int p = (insn >> 23) & 1, q = (insn >> 20) & 3, s = (insn >> 6) & 1;
    int d = vidx(dp, (insn >> 12) & 15, (insn >> 22) & 1);
    int n = vidx(dp, (insn >> 16) & 15, (insn >> 7) & 1);
    int m = vidx(dp, insn & 15, (insn >> 5) & 1);
    if (!dp && 0) return 0;
    if (!(p && q == 3)) {
        int key = (p << 3) | (q << 1) | s;
        fld(t, dp, FV0, n); fld(t, dp, FV1, m);
        switch (key) {
        case 0: case 1: case 2: case 3: {                       /* VMLA VMLS VNMLS VNMLA (not fused) */
            fld(t, dp, FV2, d);
            /* ARM: product is rounded first, then negated (if needed) *before* the add */
            if (key == 0) { a64f_fmul(e, dp, FV3, FV0, FV1); a64f_fadd(e, dp, FV2, FV2, FV3); }                                   /* VMLA:  Sd + prod */
            else if (key == 1) { a64f_fnmul(e, dp, FV3, FV0, FV1); a64f_fadd(e, dp, FV2, FV2, FV3); }                            /* VMLS:  Sd + (-prod) */
            else if (key == 2) { a64f_fneg(e, dp, FV2, FV2); a64f_fmul(e, dp, FV3, FV0, FV1); a64f_fadd(e, dp, FV2, FV2, FV3); }   /* VNMLS: -Sd + prod */
            else { a64f_fneg(e, dp, FV2, FV2); a64f_fnmul(e, dp, FV3, FV0, FV1); a64f_fadd(e, dp, FV2, FV2, FV3); }               /* VNMLA: -Sd + (-prod) */
            break;
        }
        case 4: a64f_fmul(e, dp, FV2, FV0, FV1); break;
        case 5: a64f_fnmul(e, dp, FV2, FV0, FV1); break;
        case 6: a64f_fadd(e, dp, FV2, FV0, FV1); break;
        case 7: a64f_fsub(e, dp, FV2, FV0, FV1); break;
        case 8: a64f_fdiv(e, dp, FV2, FV0, FV1); break;
        case 10: case 11: case 12: case 13: {                   /* VFNMS VFNMA VFMA VFMS */
            fld(t, dp, FV2, d);
            uint32_t base = key == 10 ? 0x1F208000u : key == 11 ? 0x1F200000u : key == 12 ? 0x1F000000u : 0x1F008000u;
            a64f_fma(e, base, dp, FV2, FV0, FV1, FV2);
            break;
        }
        default: return 0;
        }
        fst(t, dp, FV2, d);
        return 1;
    }
    /* extension space */
    if (!s) {
        if ((insn & 0xf0) != 0) return 0;
        int imm8 = ((insn >> 12) & 0xf0) | (insn & 0xf);
        a64f_fmovi(e, dp, FV2, imm8);
        fst(t, dp, FV2, d);
        return 1;
    }
    int opc2 = (insn >> 16) & 15, op7 = (insn >> 7) & 1;
    switch (opc2) {
    case 6:                                                     /* ARMv8 VRINTR (FPSCR rounding) / VRINTZ */
        fld(t, dp, FV0, m);
        v8_un(e, op7 ? V8_FRINTZ : V8_FRINTI, dp, FV2, FV0);
        fst(t, dp, FV2, d);
        return 1;
    case 0: fld(t, dp, FV0, m); if (op7) a64f_fabs(e, dp, FV2, FV0); else a64f_fmov(e, dp, FV2, FV0); fst(t, dp, FV2, d); return 1;
    case 1: fld(t, dp, FV0, m); if (op7) a64f_fsqrt(e, dp, FV2, FV0); else a64f_fneg(e, dp, FV2, FV0); fst(t, dp, FV2, d); return 1;
    case 4: case 5: {                                           /* VCMP / VCMPE */
        fld(t, dp, FV0, d);
        if (opc2 == 4) fld(t, dp, FV1, m);
        a64_mrs_nzcv(e, T0);
        if (opc2 == 4) a64f_fcmp(e, dp, FV0, FV1, op7); else a64f_fcmp0(e, dp, FV0, op7);
        a64_mrs_nzcv(e, T1);
        a64_lsri(e, T1, T1, 28); a64_lsli(e, T1, T1, 28);
        a64_ldr_u(e, SZ_W, T2, STATE, OFF(fpscr));
        a64_ubfm(e, T2, T2, 0, 27);
        a64_orr(e, T2, T2, T1, SH_LSL, 0);
        a64_str_u(e, SZ_W, T2, STATE, OFF(fpscr));
        a64_msr_nzcv(e, T0);
        return 1;
    }
    case 7:
        if (!op7) {                                             /* ARMv8 VRINTX */
            fld(t, dp, FV0, m); v8_un(e, V8_FRINTX, dp, FV2, FV0); fst(t, dp, FV2, d);
            return 1;
        }
        if (dp) {                                               /* VCVT.F32.F64 Sd, Dm */
            int sd = vidx(0, (insn >> 12) & 15, (insn >> 22) & 1);
            fld(t, 1, FV0, m); a64f_fcvt_ds(e, FV2, FV0); fst(t, 0, FV2, sd);
        } else {                                                /* VCVT.F64.F32 Dd, Sm */
            int dd = vidx(1, (insn >> 12) & 15, (insn >> 22) & 1);
            fld(t, 0, FV0, m); a64f_fcvt_sd(e, FV2, FV0); fst(t, 1, FV2, dd);
        }
        return 1;
    case 8: {                                                   /* VCVT.F32/F64.S32/U32 */
        int sm = vidx(0, insn & 15, (insn >> 5) & 1);
        a64f_ldr(e, 2, FV0, STATE, SOFF(sm));
        a64f_fmov_ws(e, T1, FV0);
        if (op7) a64f_scvtf_w(e, dp, FV2, T1); else a64f_ucvtf_w(e, dp, FV2, T1);
        fst(t, dp, FV2, d);
        return 1;
    }
    case 12: case 13: {                                         /* VCVT.U32/S32.F32/F64 (round toward zero) / VCVTR (FPSCR rounding) */
        int sd = vidx(0, (insn >> 12) & 15, (insn >> 22) & 1);
        fld(t, dp, FV0, m);
        if (!op7) a64f_frintx(e, dp, FV0, FV0);                 /* VCVTR: round per FPSCR (raises inexact), then convert exactly */
        if (opc2 == 13) a64f_fcvtzs_w(e, dp, T1, FV0); else a64f_fcvtzu_w(e, dp, T1, FV0);
        a64_str_u(e, SZ_W, T1, STATE, SOFF(sd));
        return 1;
    }
    case 2: case 3: {                                           /* VCVTB / VCVTT: half <-> single (single-precision registers only) */
        if (dp) return 0;
        int T = op7, sd = vidx(0, (insn >> 12) & 15, (insn >> 22) & 1), sm = vidx(0, insn & 15, (insn >> 5) & 1);
        if (opc2 == 2) {                                        /* f16 -> f32 */
            a64f_ldr(e, 1, FV0, STATE, SOFF(sm) + 2 * T);
            a64f_fcvt_sh(e, FV2, FV0); fst(t, 0, FV2, sd);
        } else {                                                /* f32 -> f16, other half of Sd untouched */
            fld(t, 0, FV0, sm);
            a64f_fcvt_hs(e, FV2, FV0);
            a64f_str(e, 1, FV2, STATE, SOFF(sd) + 2 * T);
        }
        return 1;
    }
    case 10: case 11: case 14: case 15: {                       /* VCVT between fixed-point and floating-point */
        int uns = opc2 & 1, to_fixed = (opc2 >> 2) & 1, sx = op7, size = sx ? 32 : 16;
        int imm5 = ((insn & 15) << 1) | ((insn >> 5) & 1), fbits = size - imm5;
        if (fbits < 0 || fbits > 32 || (sx == 0 && imm5 > 16)) return 0;
        if (fbits == 0 && 0) return 0;
        if (!to_fixed) {
            if (sx) a64_ldr_u(e, SZ_W, T1, STATE, fpoff(dp, d));
            else if (uns) a64_ldr_u(e, SZ_H, T1, STATE, fpoff(dp, d)); else a64_ldrs_u(e, SZ_H, T1, STATE, fpoff(dp, d));
            if (fbits == 0) { if (uns) a64f_ucvtf_w(e, dp, FV2, T1); else a64f_scvtf_w(e, dp, FV2, T1); }
            else a64f_cvtfx(e, uns, dp, FV2, T1, fbits);
            fst(t, dp, FV2, d);
            return 1;
        }
        fld(t, dp, FV0, d);
        if (fbits == 0) { if (uns) a64f_fcvtzu_w(e, dp, T1, FV0); else a64f_fcvtzs_w(e, dp, T1, FV0); }
        else a64f_fcvtfx(e, uns, dp, T1, FV0, fbits);
        if (!sx) {                                              /* saturate to 16 bits; out of range raises Invalid Operation */
            a64_mrs_nzcv(e, T0);
            if (uns) a64_uxth(e, T2, T1); else a64_sxth(e, T2, T1);
            a64_sub(e, WZR, T1, T2, SH_LSL, 0, 1);
            uint32_t *fit = here(t); a64_bcond(e, C_EQ, 0);
            if (uns) a64_movz(e, T1, 0xffff, 0); else { a64_asri(e, T1, T1, 31); a64_mov32(e, T2, 0x7fff); a64_eor(e, T1, T1, T2, SH_LSL, 0); }
            a64_mrs_fpsr(e, T2); a64_mov32(e, TB, 1); a64_orr(e, T2, T2, TB, SH_LSL, 0); a64_msr_fpsr(e, T2);
            a64_patch_imm19(fit, here(t));
            a64_msr_nzcv(e, T0);
        }
        if (dp) {                                               /* whole D register is written: sign- or zero-extended result */
            if (!uns) em(e, 0x93407C00u | (T1 << 5) | T1);              /* sxtw x16, w16 */
            a64_strx_u(e, T1, STATE, DOFF(d));
        } else a64_str_u(e, SZ_W, T1, STATE, SOFF(d));                  /* whole S register */
        return 1;
    }
    }
    return 0;
}

static int vfp_xfer(T *t, uint32_t insn, int dp) {
    Em *e = &t->e;
    int rt = (insn >> 12) & 15;
    int L = (insn >> 20) & 1;
    if (!dp) {
        int opc = (insn >> 21) & 7;
        if (opc == 0 && (insn & 0x6f) == 0) {                   /* VMOV Sn <-> Rt */
            if (rt == 15) return 0;
            int sn = vidx(0, (insn >> 16) & 15, (insn >> 7) & 1);
            if (L) a64_ldr_u(e, SZ_W, rt, STATE, SOFF(sn)); else a64_str_u(e, SZ_W, rt, STATE, SOFF(sn));
            return 1;
        }
        if (opc == 7 && (insn & 0x0000000f) == 0 && ((insn >> 5) & 3) == 0) {
            int reg = (insn >> 16) & 15;
            if (reg != 1) return 0;                             /* only FPSCR */
            if (L) {                                            /* VMRS */
                if (rt == 15) {                                 /* APSR_nzcv <- FPSCR[31:28] */
                    a64_ldr_u(e, SZ_W, T1, STATE, OFF(fpscr));
                    a64_lsri(e, T1, T1, 28); a64_lsli(e, T1, T1, 28);
                    a64_msr_nzcv(e, T1);
                } else {
                    a64_mov32(e, TB, A32_FPSCR_CUM);
                    a64_ldr_u(e, SZ_W, T1, STATE, OFF(fpscr));
                    a64_bic(e, T1, T1, TB, SH_LSL, 0);
                    a64_mrs_fpsr(e, T2);
                    a64_and(e, T2, T2, TB, SH_LSL, 0);
                    a64_orr(e, rt, T1, T2, SH_LSL, 0);
                }
                return 1;
            }
            if (rt == 15) return 0;                             /* VMSR */
            a64_mov(e, TC, rt);
            a64_mov32(e, TB, 0x0008ff60);                              /* trap-enable and reserved bits are RAZ/WI */
            a64_bic(e, TC, TC, TB, SH_LSL, 0);
            /* LEN/STRIDE (short vectors): not translated. TCG executes this VMSR, and the embedder must keep the thread
             * on an interpreter that implements them until they are clear again. */
            a64_ubfm(e, T1, TC, 16, 21);
            uint32_t *scalar = here(t);
            a64_cbz(e, T1, 0);
            exit_reason(t, A32_EXIT_UNSUPPORTED, insn, t->pc | t->thumb);
            a64_patch_imm19(scalar, here(t));
            a64_mov32(e, TB, A32_FPSCR_CUM);
            a64_and(e, T2, TC, TB, SH_LSL, 0); a64_msr_fpsr(e, T2);
            a64_bic(e, T1, TC, TB, SH_LSL, 0); a64_str_u(e, SZ_W, T1, STATE, OFF(fpscr));
            a64_ubfm(e, T1, TC, 22, 26); a64_lsli(e, T1, T1, 22); a64_msr_fpcr(e, T1);
            return 1;
        }
        return 0;
    }
    /* coproc 11: VMOV between core register and a NEON/VFP scalar */
    if ((insn & 0x0000001f) != 0x10 || (insn & 0x0000000f) != 0) return 0;
    if (rt == 15) return 0;
    if (!L && ((insn >> 23) & 1)) {                              /* VDUP Qd/Dd, Rt */
        int B = (insn >> 22) & 1, Qb = (insn >> 21) & 1, E = (insn >> 5) & 1;
        int dreg = (((insn >> 7) & 1) << 4) | ((insn >> 16) & 15);
        uint32_t imm5 = B ? (E ? 0 : 1) : (E ? 2 : 4);
        if (B && E) return 0;
        if (Qb && (dreg & 1)) return 0;
        em(e, 0x0E000C00u | (Qb << 30) | (imm5 << 16) | (rt << 5) | 22);
        a64f_str(e, Qb ? 4 : 3, 22, STATE, DOFF(dreg));
        return 1;
    }
    int b = (insn >> 22) & 1, a = (insn >> 21) & 1, c = (insn >> 6) & 1, dd = (insn >> 5) & 1, U = (insn >> 23) & 1;
    int reg = L ? (((insn >> 7) & 1) << 4) | ((insn >> 16) & 15) : (((insn >> 7) & 1) << 4) | ((insn >> 16) & 15);
    int size, lane;
    if (b) { size = 0; lane = (a << 2) | (c << 1) | dd; }
    else if (dd) { size = 1; lane = (a << 1) | c; }
    else if (!c) { size = 2; lane = a; }
    else return 0;
    uint32_t off = DOFF(reg) + (lane << size);
    if (!L) {
        if (!((insn >> 23) & 1) == 0 && 0) return 0;
        a64_str_u(e, size, rt, STATE, off);
    } else {
        if (size == 2 && U) return 0;
        if (U || size == 2) a64_ldr_u(e, size, rt, STATE, off); else a64_ldrs_u(e, size, rt, STATE, off);
    }
    return 1;
}

static int vfp_xfer64(T *t, uint32_t insn, int dp) {
    Em *e = &t->e;
    int rt = (insn >> 12) & 15, rt2 = (insn >> 16) & 15, L = (insn >> 20) & 1;
    if ((insn & 0xd0) != 0x10 || rt == 15 || rt2 == 15) return 0;
    if (L && rt == rt2) return 0;
    uint32_t off;
    if (dp) off = DOFF(vidx(1, insn & 15, (insn >> 5) & 1));
    else { int sm = vidx(0, insn & 15, (insn >> 5) & 1); if (sm >= 31) return 0; off = SOFF(sm); }
    if (L) { a64_ldr_u(e, SZ_W, rt, STATE, off); a64_ldr_u(e, SZ_W, rt2, STATE, off + 4); }
    else { a64_str_u(e, SZ_W, rt, STATE, off); a64_str_u(e, SZ_W, rt2, STATE, off + 4); }
    return 1;
}

static int vfp_ldst(T *t, uint32_t insn, int dp) {
    Em *e = &t->e;
    int P = (insn >> 24) & 1, U = (insn >> 23) & 1, W = (insn >> 21) & 1, L = (insn >> 20) & 1, rn = (insn >> 16) & 15;
    int d = vidx(dp, (insn >> 12) & 15, (insn >> 22) & 1);
    uint32_t imm8 = insn & 0xff;
    uint32_t pcbase = t->thumb ? ((t->pc + 4) & ~3u) : t->pc + 8;
    if (P && !W) {                                              /* VLDR / VSTR */
        int bh = rn;
        if (rn == 15) { a64_mov32(e, TD, pcbase); bh = TD; }
        if (U) a64_addi(e, T0, bh, imm8 * 4, 0, 0); else a64_subi(e, T0, bh, imm8 * 4, 0, 0);
        if (dp) {
            if (L) { a64_ldrx_u(e, T1, T0, 0); a64_strx_u(e, T1, STATE, DOFF(d)); }
            else { a64_ldrx_u(e, T1, STATE, DOFF(d)); a64_strx_u(e, T1, T0, 0); }
        } else {
            if (L) { a64_ldr_u(e, SZ_W, T1, T0, 0); a64_str_u(e, SZ_W, T1, STATE, SOFF(d)); }
            else { a64_ldr_u(e, SZ_W, T1, STATE, SOFF(d)); a64_str_u(e, SZ_W, T1, T0, 0); }
        }
        return 1;
    }
    if (!((!P && U) || (P && !U && W))) return 0;               /* IA, or DB with writeback */
    if (rn == 15 && (W || !L)) return 0;
    uint32_t words = imm8;
    int count = dp ? (words >> 1) : words;                      /* odd word counts (FLDMX/FSTMX) transfer an extra unused word */
    if (count == 0 || (dp && (d + count > 32)) || (!dp && (d + count > 32))) return 0;
    int bh = rn;
    if (rn == 15) { a64_mov32(e, TD, pcbase); bh = TD; }
    if (P) a64_subi(e, T0, bh, words * 4, 0, 0); else a64_mov(e, T0, bh);
    if (dp) {
        for (int k = 0; k < count; k++) {
            if (L) { a64_ldrx_u(e, T1, T0, 8 * k); a64_strx_u(e, T1, STATE, DOFF(d + k)); }
            else { a64_ldrx_u(e, T1, STATE, DOFF(d + k)); a64_strx_u(e, T1, T0, 8 * k); }
        }
    } else {
        for (int k = 0; k < count; k++) {
            if (L) { a64_ldr_u(e, SZ_W, T1, T0, 4 * k); a64_str_u(e, SZ_W, T1, STATE, SOFF(d + k)); }
            else { a64_ldr_u(e, SZ_W, T1, STATE, SOFF(d + k)); a64_str_u(e, SZ_W, T1, T0, 4 * k); }
        }
    }
    if (W) { if (U) a64_addi(e, rn, rn, words * 4, 0, 0); else a64_subi(e, rn, rn, words * 4, 0, 0); }
    return 1;
}

static int vfp_arm(T *t, uint32_t insn) {
    int cp = (insn >> 8) & 15;
    if (cp == 15 && (insn & 0x0ff00000) == 0x0c500000) return sysreg_core(t, insn);     /* MRRC p15 */
    if (cp != 10 && cp != 11) return 0;
    int dp = cp == 11;
    switch ((insn >> 24) & 15) {
    case 14: return (insn & 0x10) ? vfp_xfer(t, insn, dp) : vfp_dp(t, insn, dp);
    case 12: if ((insn & 0x0fe00000) == 0x0c400000) return vfp_xfer64(t, insn, dp); return vfp_ldst(t, insn, dp);
    case 13: return vfp_ldst(t, insn, dp);
    }
    return 0;
}
