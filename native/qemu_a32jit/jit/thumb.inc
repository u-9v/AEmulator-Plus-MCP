/* Thumb-2 (T16 + T32) decoders. Included from a32jit.c; relies on the cores defined there. */
#define BITS(x, hi, lo) (((x) >> (lo)) & ((1u << ((hi) - (lo) + 1)) - 1))
static inline int32_t sext(uint32_t v, int bits) { return (int32_t)(v << (32 - bits)) >> (32 - bits); }

static uint32_t thumb_expand_imm(uint32_t imm12) {
    uint32_t imm8 = imm12 & 0xff;
    if ((imm12 >> 10) == 0) {
        switch ((imm12 >> 8) & 3) {
        case 0: return imm8;
        case 1: return (imm8 << 16) | imm8;
        case 2: return (imm8 << 24) | (imm8 << 8);
        default: return imm8 * 0x01010101u;
        }
    }
    return rot_imm(0x80 | (imm12 & 0x7f), (imm12 >> 7) & 31);
}

static int dp_imm(T *t, int op, int S, int rn, int rd, uint32_t imm) {
    DP d = { 0 }; d.op = op; d.S = S; d.rn = rn; d.rd = rd; d.kind = 0; d.imm = imm; return dp_core(t, &d);
}
static int dp_reg(T *t, int op, int S, int rn, int rd, int rm, int type, int imm5) {
    DP d = { 0 }; d.op = op; d.S = S; d.rn = rn; d.rd = rd; d.kind = 1; d.rm = rm; d.type = type; d.imm5 = imm5; return dp_core(t, &d);
}
static int dp_regsh(T *t, int op, int S, int rn, int rd, int rm, int type, int rs) {
    DP d = { 0 }; d.op = op; d.S = S; d.rn = rn; d.rd = rd; d.kind = 2; d.rm = rm; d.type = type; d.rs = rs; return dp_core(t, &d);
}
static int ls_imm(T *t, int L, int sz, int sgn, int rt, int rn, uint32_t imm, int P, int U, int W, uint32_t lit) {
    LS s = { 0 }; s.L = L; s.sz = sz; s.sgn = sgn; s.rt = rt; s.rn = rn; s.imm = imm; s.P = P; s.U = U; s.W = W; s.litbase = lit; return ldst_core(t, &s);
}
static int ls_reg(T *t, int L, int sz, int sgn, int rt, int rn, int rm, int imm5) {
    LS s = { 0 }; s.L = L; s.sz = sz; s.sgn = sgn; s.rt = rt; s.rn = rn; s.P = 1; s.U = 1; s.regoff = 1; s.rm = rm; s.type = SH_LSL; s.imm5 = imm5; return ldst_core(t, &s);
}
/* conditional/unconditional static branch helper: target is a full key (bit0 = Thumb) */
static void branch_static(T *t, uint32_t key, int cond) {
    uint32_t *s = cond_begin(t, cond);
    exit_static(t, key);
    cond_end(t, s);
}

/* ------------------------------------------------------------------ 16-bit */
static int th16(T *t, uint32_t h, int init) {
    Em *e = &t->e;
    uint32_t pc = t->pc;
    int S = !init;
    switch (h >> 12) {
    case 0: case 1:
        if ((h >> 11) == 3) {
            int I = (h >> 10) & 1, sub = (h >> 9) & 1, x = (h >> 6) & 7, rn = (h >> 3) & 7, rd = h & 7;
            if (I) return dp_imm(t, sub ? OP_SUB : OP_ADD, S, rn, rd, x);
            return dp_reg(t, sub ? OP_SUB : OP_ADD, S, rn, rd, x, SH_LSL, 0);
        }
        return dp_reg(t, OP_MOV, S, 0, h & 7, (h >> 3) & 7, (h >> 11) & 3, (h >> 6) & 31);
    case 2: case 3: {
        int op = (h >> 11) & 3, rd = (h >> 8) & 7; uint32_t imm = h & 0xff;
        switch (op) {
        case 0: return dp_imm(t, OP_MOV, S, 0, rd, imm);
        case 1: return dp_imm(t, OP_CMP, 1, rd, 0, imm);
        case 2: return dp_imm(t, OP_ADD, S, rd, rd, imm);
        default: return dp_imm(t, OP_SUB, S, rd, rd, imm);
        }
    }
    case 4:
        if ((h >> 11) == 9) return ls_imm(t, 1, SZ_W, 0, (h >> 8) & 7, 15, (h & 0xff) * 4, 1, 1, 0, (pc + 4) & ~3u);
        if (((h >> 10) & 3) == 0) {
            int op = (h >> 6) & 15, rm = (h >> 3) & 7, rdn = h & 7;
            switch (op) {
            case 0: return dp_reg(t, OP_AND, S, rdn, rdn, rm, 0, 0);
            case 1: return dp_reg(t, OP_EOR, S, rdn, rdn, rm, 0, 0);
            case 2: return dp_regsh(t, OP_MOV, S, 0, rdn, rdn, SH_LSL, rm);
            case 3: return dp_regsh(t, OP_MOV, S, 0, rdn, rdn, SH_LSR, rm);
            case 4: return dp_regsh(t, OP_MOV, S, 0, rdn, rdn, SH_ASR, rm);
            case 5: return dp_reg(t, OP_ADC, S, rdn, rdn, rm, 0, 0);
            case 6: return dp_reg(t, OP_SBC, S, rdn, rdn, rm, 0, 0);
            case 7: return dp_regsh(t, OP_MOV, S, 0, rdn, rdn, SH_ROR, rm);
            case 8: return dp_reg(t, OP_TST, 1, rdn, 0, rm, 0, 0);
            case 9: return dp_imm(t, OP_RSB, S, rm, rdn, 0);
            case 10: return dp_reg(t, OP_CMP, 1, rdn, 0, rm, 0, 0);
            case 11: return dp_reg(t, OP_CMN, 1, rdn, 0, rm, 0, 0);
            case 12: return dp_reg(t, OP_ORR, S, rdn, rdn, rm, 0, 0);
            case 13: return mul_core(t, 0, S, rdn, 0, rdn, rm);
            case 14: return dp_reg(t, OP_BIC, S, rdn, rdn, rm, 0, 0);
            default: return dp_reg(t, OP_MVN, S, 0, rdn, rm, 0, 0);
            }
        }
        {   /* 010001 special data / branch exchange */
            int op = (h >> 8) & 3, rm = (h >> 3) & 15, rd = ((h >> 4) & 8) | (h & 7);
            switch (op) {
            case 0: return dp_reg(t, OP_ADD, 0, rd, rd, rm, 0, 0);
            case 1: return dp_reg(t, OP_CMP, 1, rd, 0, rm, 0, 0);
            case 2: return dp_reg(t, OP_MOV, 0, 0, rd, rm, 0, 0);
            default:
                if (rm == 15) {                       /* BX pc: the Thumb-to-ARM veneer (BLX pc is UNPREDICTABLE) */
                    if (h & 0x80) return 0;
                    exit_static(t, (pc + 4) & ~3u); t->ended = 1; return 1;
                }
                if (h & 0x80) { a64_mov(e, TR, rm); a64_mov32(e, 14, (pc + 2) | 1); branch_interwork(t, TR); }
                else branch_interwork(t, rm);
                t->ended = 1; return 1;
            }
        }
    case 5: {
        int op = (h >> 9) & 7, rm = (h >> 6) & 7, rn = (h >> 3) & 7, rt = h & 7;
        static const unsigned char L[8] = { 0, 0, 0, 1, 1, 1, 1, 1 }, SZ[8] = { 2, 1, 0, 0, 2, 1, 0, 1 }, SG[8] = { 0, 0, 0, 1, 0, 0, 0, 1 };
        return ls_reg(t, L[op], SZ[op], SG[op], rt, rn, rm, 0);
    }
    case 6: case 7: {
        int B = (h >> 12) & 1, L = (h >> 11) & 1; uint32_t imm5 = (h >> 6) & 31;
        return ls_imm(t, L, B ? SZ_B : SZ_W, 0, h & 7, (h >> 3) & 7, B ? imm5 : imm5 * 4, 1, 1, 0, 0);
    }
    case 8: return ls_imm(t, (h >> 11) & 1, SZ_H, 0, h & 7, (h >> 3) & 7, ((h >> 6) & 31) * 2, 1, 1, 0, 0);
    case 9: return ls_imm(t, (h >> 11) & 1, SZ_W, 0, (h >> 8) & 7, 13, (h & 0xff) * 4, 1, 1, 0, 0);
    case 10: {
        int rd = (h >> 8) & 7; uint32_t imm = (h & 0xff) * 4;
        if (!((h >> 11) & 1)) { a64_mov32(e, rd, ((pc + 4) & ~3u) + imm); return 1; }
        return dp_imm(t, OP_ADD, 0, 13, rd, imm);
    }
    case 11: {
        if ((h & 0xff00) == 0xb000) return dp_imm(t, (h & 0x80) ? OP_SUB : OP_ADD, 0, 13, 13, (h & 0x7f) * 4);
        if ((h & 0xf500) == 0xb100) {                                   /* CBZ / CBNZ */
            int nz = (h >> 11) & 1, rn = h & 7;
            uint32_t off = (((h >> 9) & 1) << 6) | (((h >> 3) & 31) << 1);
            uint32_t *site = here(t);
            if (nz) a64_cbz(e, rn, 0); else a64_cbnz(e, rn, 0);
            exit_static(t, (pc + 4 + off) | 1);
            a64_patch_imm19(site, here(t));
            return 1;
        }
        if ((h & 0xff00) == 0xb200) return ext_core(t, (h >> 6) & 3 ? (((h >> 6) & 3) == 1 ? 0 : ((h >> 6) & 3) == 2 ? 3 : 2) : 1, h & 7, (h >> 3) & 7, 0, 15);
        if ((h & 0xf600) == 0xb400) {
            int L = (h >> 11) & 1, R = (h >> 8) & 1; uint32_t list = h & 0xff;
            if (L) return ldstm_core(t, 1, 0, 1, 1, 13, list | (R << 15));
            return ldstm_core(t, 0, 1, 0, 1, 13, list | (R << 14));
        }
        if ((h & 0xff00) == 0xba00) { int k = (h >> 6) & 3; if (k == 2) return 0; return rev_core(t, k == 3 ? 2 : k, h & 7, (h >> 3) & 7); }
        if ((h & 0xff00) == 0xbe00) { exit_reason(t, A32_EXIT_BKPT, h & 0xff, pc | 1); t->ended = 1; return 1; }
        if ((h & 0xff00) == 0xbf00) {
            if (h & 15) {
                if (((h >> 4) & 15) == 15) return 0;
                t->itstate = h & 0xff; t->it_set = 1; return 1;
            }
            a64_nop(e); return 1;
        }
        if ((h & 0xffe8) == 0xb660) { a64_nop(e); return 1; }          /* CPSID/CPSIE: no effect in user mode */
        return 0;
    }
    case 12: {
        int L = (h >> 11) & 1, rn = (h >> 8) & 7; uint32_t list = h & 0xff;
        return ldstm_core(t, L, 0, 1, !(L && ((list >> rn) & 1)), rn, list);
    }
    case 13: {
        int cond = (h >> 8) & 15;
        if (cond == 15) { exit_reason(t, A32_EXIT_SVC, h & 0xff, (pc + 2) | 1); t->ended = 1; return 1; }
        if (cond == 14) { exit_reason(t, A32_EXIT_UNDEF, h, pc | 1); t->ended = 1; return 1; }
        branch_static(t, (pc + 4 + (sext(h & 0xff, 8) * 2)) | 1, cond);
        return 1;
    }
    case 14:
        if ((h >> 11) == 0x1c) { exit_static(t, (pc + 4 + sext(h & 0x7ff, 11) * 2) | 1); t->ended = 1; return 1; }
        return 0;
    }
    return 0;
}

/* ------------------------------------------------------------------ 32-bit */
static int th32(T *t, uint32_t h1, uint32_t h2, int init) {
    Em *e = &t->e;
    uint32_t pc = t->pc;
    int op1 = (h1 >> 11) & 3;
    (void)init;
    if (op1 == 1) {
        if (h1 & 0x0400) {                                              /* coprocessor space: VFP; NEON data-processing 0xEFxx later */
            if ((h1 & 0xff00) == 0xee00 && (h2 & 0x0f00) == 0x0f00) return sysreg_core(t, 0xE0000000u | ((h1 & 0x0fffu) << 16) | h2);
            if (h1 >= 0xec00 && h1 <= 0xeeff) return vfp_arm(t, 0xE0000000u | ((h1 & 0x0fffu) << 16) | h2);
            if ((h1 & 0xef00) == 0xef00) return neon_dp(t, 0xF2000000u | (((h1 >> 12) & 1) << 24) | ((h1 & 0xff) << 16) | h2);
            return 0;
        }
        if (h1 & 0x0200) {                                              /* data processing, shifted register */
            if (h2 & 0x8000) return 0;
            int op4 = (h1 >> 5) & 15, S = (h1 >> 4) & 1, rn = h1 & 15;
            int rd = (h2 >> 8) & 15, rm = h2 & 15, type = (h2 >> 4) & 3, imm5 = (((h2 >> 12) & 7) << 2) | ((h2 >> 6) & 3);
            int op;
            int test = (rd == 15 && S);
            switch (op4) {
            case 0: op = test ? OP_TST : OP_AND; break;
            case 1: op = OP_BIC; break;
            case 2: op = rn == 15 ? OP_MOV : OP_ORR; break;
            case 3: op = rn == 15 ? OP_MVN : OP_ORN; break;
            case 4: op = test ? OP_TEQ : OP_EOR; break;
            case 8: op = test ? OP_CMN : OP_ADD; break;
            case 10: op = OP_ADC; break;
            case 11: op = OP_SBC; break;
            case 13: op = test ? OP_CMP : OP_SUB; break;
            case 14: op = OP_RSB; break;
            case 6: if (S || (h2 & 0x10)) return 0; return pkh_core(t, (h2 >> 5) & 1, rd, rn, rm, imm5);
            default: return 0;
            }
            int isTest = (op >= OP_TST && op <= OP_CMN);
            if (!isTest && (rd == 15 || rd == 13 && op != OP_ADD && op != OP_SUB && op != OP_MOV)) return 0;
            if (rm == 15 || (rn == 15 && op != OP_MOV && op != OP_MVN)) return 0;
            if (isTest) return dp_reg(t, op, 1, rn, 0, rm, type, imm5);
            return dp_reg(t, op, S, rn == 15 ? 0 : rn, rd, rm, type, imm5);
        }
        if (!(h1 & 0x0040)) {                                           /* load/store multiple */
            int pu = (h1 >> 7) & 3, W = (h1 >> 5) & 1, L = (h1 >> 4) & 1, rn = h1 & 15;
            if (pu != 1 && pu != 2) return 0;
            if (h2 & 0x2000) return 0;
            return ldstm_core(t, L, pu == 2, pu == 1, W, rn, h2);
        }
        /* load/store dual, exclusive, table branch */
        {
            int p = (h1 >> 8) & 1, u = (h1 >> 7) & 1, w = (h1 >> 5) & 1, l = (h1 >> 4) & 1, rn = h1 & 15;
            int rt = (h2 >> 12) & 15, rt2 = (h2 >> 8) & 15;
            if (!p && !u && !w) {                                       /* LDREX / STREX */
                uint32_t off = (h2 & 0xff) * 4;
                if (l) return excl_core(t, 9, rn, rt, 0, off, EXCL_PLAIN);
                return excl_core(t, 8, rn, rt2, rt, off, EXCL_PLAIN);
            }
            if (!p && u && !w) {
                int sel = (h2 >> 4) & 15;
                if (l) {
                    if (sel == 0 || sel == 1) {                         /* TBB / TBH */
                        int rm = h2 & 15;
                        if (rm == 13 || rm == 15) return 0;
                        int base = rn;
                        if (rn == 15) { a64_mov32(e, TD, pc + 4); base = TD; }
                        a64_add(e, T0, base, rm, SH_LSL, sel, 0);
                        acc_u(t, 1, sel ? SZ_H : SZ_B, 0, TR, T0, 0);
                        a64_mov32(e, T1, pc + 4);
                        a64_add(e, T1, T1, TR, SH_LSL, 1, 0);
                        em(e, 0x32000000u | (T1 << 5) | T1);              /* orr w16,w16,#1 */
                        exit_dispatch(t); t->ended = 1; return 1;
                    }
                }
                /* sel 4,5,7: LDREXB/H/D; ARMv8 adds 8..10 (LDA/STL B, H, word) and 12..15 (LDAEX/STLEX B, H, word, D) */
                int ord = sel < 8 ? EXCL_PLAIN : sel < 12 ? ORDERED : EXCL_ACQREL;
                int size = sel & 3;                                     /* 0 B, 1 H, 2 word, 3 D */
                if (sel < 4 || sel == 6 || sel == 11) return 0;
                if (sel < 8 && size == 2) return 0;
                if (l) {
                    if (size == 3) return excl_core(t, 11, rn, rt, rt2, 0, ord);
                    return excl_core(t, size == 0 ? 13 : size == 1 ? 15 : 9, rn, rt, 0, 0, ord);
                }
                int rd = h2 & 15;
                if (size == 3) return strexd_core(t, rn, rd, rt, rt2, ord);
                return excl_core(t, size == 0 ? 12 : size == 1 ? 14 : 8, rn, rd, rt, 0, ord);
            }
            if (!p && !w) return 0;
            return ldrd_core(t, l, rt, rt2, rn, p, u, w, (h2 & 0xff) * 4, -1, (pc + 4) & ~3u);
        }
    }
    if (op1 == 2) {
        if (!(h2 & 0x8000)) {
            int i = (h1 >> 10) & 1, rn = h1 & 15, rd = (h2 >> 8) & 15;
            uint32_t imm12 = (i << 11) | (((h2 >> 12) & 7) << 8) | (h2 & 0xff);
            if (!(h1 & 0x0200)) {                                       /* modified immediate */
                int op4 = (h1 >> 5) & 15, S = (h1 >> 4) & 1, op;
                int test = (rd == 15 && S);
                switch (op4) {
                case 0: op = test ? OP_TST : OP_AND; break;
                case 1: op = OP_BIC; break;
                case 2: op = rn == 15 ? OP_MOV : OP_ORR; break;
                case 3: op = rn == 15 ? OP_MVN : OP_ORN; break;
                case 4: op = test ? OP_TEQ : OP_EOR; break;
                case 8: op = test ? OP_CMN : OP_ADD; break;
                case 10: op = OP_ADC; break;
                case 11: op = OP_SBC; break;
                case 13: op = test ? OP_CMP : OP_SUB; break;
                case 14: op = OP_RSB; break;
                default: return 0;
                }
                int isTest = (op >= OP_TST && op <= OP_CMN);
                if (!isTest && (rd == 15 || (rd == 13 && op != OP_ADD && op != OP_SUB && op != OP_MOV))) return 0;
                if (rn == 15 && op != OP_MOV && op != OP_MVN) return 0;
                DP d = { 0 }; d.op = op; d.S = isTest ? 1 : S; d.rn = rn == 15 ? 0 : rn; d.rd = isTest ? 0 : rd; d.kind = 0;
                d.imm = thumb_expand_imm(imm12); d.imm_c = (imm12 >> 10) != 0;
                return dp_core(t, &d);
            }
            int op5 = (h1 >> 4) & 31;                                    /* plain binary immediate */
            int lsb = (((h2 >> 12) & 7) << 2) | ((h2 >> 6) & 3);
            if (rd == 13 && op5 != 0 && op5 != 10) { if (op5 == 4 || op5 == 12) return 0; }
            switch (op5) {
            case 0: case 10: {
                if (rd == 15) return 0;
                if (rn == 15) { uint32_t b = (pc + 4) & ~3u; a64_mov32(e, rd, op5 == 0 ? b + imm12 : b - imm12); return 1; }
                return dp_imm(t, op5 == 0 ? OP_ADD : OP_SUB, 0, rn, rd, imm12);
            }
            case 4: case 12: {
                if (rd == 15 || rd == 13) return 0;
                uint32_t v = ((h1 & 15) << 12) | imm12;
                if (op5 == 4) a64_mov32(e, rd, v); else a64_movk(e, rd, v, 1);
                return 1;
            }
            case 16: case 18: if (op5 == 18 && !lsb) return (h2 & 0x30) ? 0 : ssat16_core(t, 1, rd, rn, (h2 & 15) + 1); return ssat_core(t, 1, rd, rn, (h2 & 31) + 1, (h1 >> 5) & 1, lsb);
            case 24: case 26: if (op5 == 26 && !lsb) return (h2 & 0x30) ? 0 : ssat16_core(t, 0, rd, rn, h2 & 15); return ssat_core(t, 0, rd, rn, h2 & 31, (h1 >> 5) & 1, lsb);
            case 20: return bfx_core(t, 1, rd, rn, lsb, (h2 & 31) + 1);
            case 28: return bfx_core(t, 0, rd, rn, lsb, (h2 & 31) + 1);
            case 22: { int msb = h2 & 31; if (msb < lsb) return 0; return bfi_core(t, rd, rn, lsb, msb - lsb + 1); }
            default: return 0;
            }
        }
        /* branches and miscellaneous control */
        {
            int s = (h1 >> 10) & 1, j1 = (h2 >> 13) & 1, j2 = (h2 >> 11) & 1;
            int b14 = (h2 >> 14) & 1, b12 = (h2 >> 12) & 1;
            if (!b14 && !b12) {
                if (((h1 >> 7) & 7) != 7) {                             /* B<cond>.W */
                    uint32_t imm = (s << 20) | (j2 << 19) | (j1 << 18) | (((h1 >> 0) & 0x3f) << 12) | ((h2 & 0x7ff) << 1);
                    branch_static(t, (pc + 4 + sext(imm, 21)) | 1, (h1 >> 6) & 15);
                    return 1;
                }
                if (h1 == 0xf3bf && (h2 & 0xff00) == 0x8f00) {
                    switch ((h2 >> 4) & 15) {
                    case 2: a64_clrex(e); return 1;
                    case 4: a64_dsb_ish(e); return 1;
                    case 5: a64_dmb_ish(e); return 1;
                    case 6: a64_isb(e); return 1;
                    }
                    return 0;
                }
                if (h1 == 0xf3af && (h2 & 0xff00) == 0x8000) { a64_nop(e); return 1; }
                if ((h1 & 0xfff0) == 0xf380 && (h2 & 0xf3ff) == 0x8000 && (h2 & 0x0c00)) return msr_core(t, (h2 >> 10) & 3, h1 & 15);
                if (h1 == 0xf3ef && (h2 & 0xf0ff) == 0x8000) return mrs_core(t, (h2 >> 8) & 15);
                return 0;
            }
            if (!b14 && b12) {                                          /* B.W */
                uint32_t i1 = !(j1 ^ s), i2 = !(j2 ^ s);
                uint32_t imm = (s << 24) | (i1 << 23) | (i2 << 22) | ((h1 & 0x3ff) << 12) | ((h2 & 0x7ff) << 1);
                exit_static(t, (pc + 4 + sext(imm, 25)) | 1); t->ended = 1; return 1;
            }
            if (b14 && !b12 && (h1 & 0xfff0) == 0xf7f0 && 0) return 0;
            uint32_t i1 = !(j1 ^ s), i2 = !(j2 ^ s);
            if (b14 && b12) {                                           /* BL */
                uint32_t imm = (s << 24) | (i1 << 23) | (i2 << 22) | ((h1 & 0x3ff) << 12) | ((h2 & 0x7ff) << 1);
                a64_mov32(e, 14, (pc + 4) | 1);
                exit_static(t, (pc + 4 + sext(imm, 25)) | 1); t->ended = 1; return 1;
            }
            if (h2 & 1) return 0;                                       /* BLX imm */
            uint32_t imm = (s << 24) | (i1 << 23) | (i2 << 22) | ((h1 & 0x3ff) << 12) | ((h2 & 0x7ff) << 1);
            a64_mov32(e, 14, (pc + 4) | 1);
            exit_static(t, ((pc + 4) & ~3u) + sext(imm, 25)); t->ended = 1; return 1;
        }
    }
    /* op1 == 3 */
    if ((h1 & 0xff00) == 0xfe00) return vfp_v8(t, ((uint32_t)h1 << 16) | h2);                        /* ARMv8 VFP */
    if ((h1 & 0xef00) == 0xef00) return neon_dp(t, 0xF2000000u | (((h1 >> 12) & 1) << 24) | ((h1 & 0xff) << 16) | h2);   /* 0xFFxx */
    if ((h1 & 0xff10) == 0xf900) return nldst(t, 0xF4000000u | ((h1 & 0xff) << 16) | h2);                                      /* VLDn/VSTn */
    if ((h1 & 0xfe00) == 0xf800) {                                      /* load/store single */
        int size = (h1 >> 5) & 3, sgn = (h1 >> 8) & 1, L = (h1 >> 4) & 1, rn = h1 & 15, rt = (h2 >> 12) & 15;
        if (size == 3 || (!L && sgn) || (sgn && size == 2)) return 0;
        if (L && rt == 15 && size != 2) { a64_nop(e); return 1; }       /* PLD / PLI */
        uint32_t lit = (pc + 4) & ~3u;
        if (rn == 15) { if (!L) return 0; return ls_imm(t, 1, size, sgn, rt, 15, h2 & 0xfff, 1, (h1 >> 7) & 1, 0, lit); }
        if (h1 & 0x80) return ls_imm(t, L, size, sgn, rt, rn, h2 & 0xfff, 1, 1, 0, lit);
        if (h2 & 0x800) {
            int P = (h2 >> 10) & 1, U = (h2 >> 9) & 1, W = (h2 >> 8) & 1;
            if (!P && !W) return 0;
            return ls_imm(t, L, size, sgn, rt, rn, h2 & 0xff, P, U, W, lit);
        }
        if (((h2 >> 6) & 0x3f) == 0) return ls_reg(t, L, size, sgn, rt, rn, h2 & 15, (h2 >> 4) & 3);
        return 0;
    }
    if ((h1 & 0xffe0) == 0xfac0 && (h2 & 0xf0c0) == 0xf080)             /* CRC32 / CRC32C */
        return crc_core(t, (h2 >> 4) & 3, (h1 >> 4) & 1, (h2 >> 8) & 15, h1 & 15, h2 & 15);
    if ((h1 & 0xff80) == 0xfa80 && (h2 & 0xf080) == 0xf000) {           /* parallel add/subtract */
        static const int omap[8] = { 4, 0, 1, -1, 5, 3, 2, -1 };
        int op1 = (h1 >> 4) & 7, u = (h2 >> 6) & 1, pp = (h2 >> 4) & 3;
        if (omap[op1] < 0 || pp == 3) return 0;
        return par_core(t, u * 3 + pp, omap[op1], (h2 >> 8) & 15, h1 & 15, h2 & 15);
    }
    if ((h1 & 0xfff0) == 0xfaa0 && (h2 & 0xf0f0) == 0xf080) return sel_core(t, (h2 >> 8) & 15, h1 & 15, h2 & 15);
    if ((h1 & 0xfff0) == 0xfa80 && (h2 & 0xf0c0) == 0xf080)             /* QADD/QDADD/QSUB/QDSUB */
        return qadd_core(t, ((h2 >> 4) & 3) == 0 ? 0 : ((h2 >> 4) & 3) == 1 ? 2 : ((h2 >> 4) & 3) == 2 ? 1 : 3, (h2 >> 8) & 15, h2 & 15, h1 & 15);
    if ((h1 & 0xff00) == 0xfa00 && (h2 & 0xf000) == 0xf000) {           /* data processing (register) */
        int op2 = (h2 >> 4) & 15, rn = h1 & 15, rd = (h2 >> 8) & 15, rm = h2 & 15;
        if (!(h1 & 0x80) && op2 == 0)                                     /* register-specified shifts */
            return dp_regsh(t, OP_MOV, (h1 >> 4) & 1, 0, rd, rn, (h1 >> 5) & 3, rm);
        if (!(h1 & 0x80) && (op2 & 8)) {
            int sel = (h1 >> 4) & 7, rot = ((h2 >> 4) & 3) * 8;
            if (sel == 2 || sel == 3) return ext16_core(t, sel == 3, rd, rn, rm, rot);
            int kind = sel == 0 ? 1 : sel == 1 ? 3 : sel == 4 ? 0 : sel == 5 ? 2 : -1;
            if (kind < 0) return 0;
            return ext_core(t, kind, rd, rm, rot, rn);
        }
        if ((h1 & 0xfff0) == 0xfa90 && (h2 & 0xf0c0) == 0xf080 && (h2 & 15) == (unsigned)rn) {
            int k = (h2 >> 4) & 3;
            return rev_core(t, k == 0 ? 0 : k == 1 ? 1 : k == 2 ? 3 : 2, rd, rn);
        }
        if ((h1 & 0xfff0) == 0xfab0 && op2 == 8 && rm == rn) { if (rd == 15 || rn == 15) return 0; a64_clz(e, rd, rn); return 1; }
        return 0;
    }
    if ((h1 & 0xfff0) == 0xfb70 && (h2 & 0xf0) == 0) { int ra = (h2 >> 12) & 15; return usad8_core(t, (h2 >> 8) & 15, h1 & 15, h2 & 15, ra == 15 ? -1 : ra); }
    if (((h1 & 0xfff0) == 0xfb20 || (h1 & 0xfff0) == 0xfb40) && (h2 & 0xe0) == 0) {   /* SMUAD/SMLAD/SMUSD/SMLSD */
        int ra = (h2 >> 12) & 15;
        return smuad_core(t, (h2 >> 8) & 15, ra == 15 ? -1 : ra, h1 & 15, h2 & 15, (h2 >> 4) & 1, (h1 & 0xfff0) == 0xfb40);
    }
    if (((h1 & 0xfff0) == 0xfbc0 || (h1 & 0xfff0) == 0xfbd0) && (h2 & 0xe0) == 0xc0)   /* SMLALD / SMLSLD */
        return smlald_core(t, (h2 >> 12) & 15, (h2 >> 8) & 15, h1 & 15, h2 & 15, (h2 >> 4) & 1, (h1 & 0xfff0) == 0xfbd0);
    if ((h1 & 0xfff0) == 0xfbe0 && (h2 & 0xf0) == 0x60) return mul_core(t, 2, 0, (h2 >> 8) & 15, (h2 >> 12) & 15, h1 & 15, h2 & 15);   /* UMAAL */
    if ((h1 & 0xfff0) == 0xfb10 && (h2 & 0x00c0) == 0) {                /* SMUL/SMLA<x><y> */
        int ra = (h2 >> 12) & 15;
        return smulxy_core(t, (h2 >> 8) & 15, ra == 15 ? -1 : ra, h1 & 15, (h2 >> 5) & 1, h2 & 15, (h2 >> 4) & 1);
    }
    if ((h1 & 0xfff0) == 0xfb30 && (h2 & 0x00e0) == 0) {                /* SMULW/SMLAW<y> */
        int ra = (h2 >> 12) & 15;
        return smulwy_core(t, (h2 >> 8) & 15, ra == 15 ? -1 : ra, h1 & 15, h2 & 15, (h2 >> 4) & 1);
    }
    if (((h1 & 0xfff0) == 0xfb50 || (h1 & 0xfff0) == 0xfb60) && (h2 & 0x00e0) == 0) {   /* SMMUL/SMMLA/SMMLS */
        int ra = (h2 >> 12) & 15;
        return smmul_core(t, (h1 & 0xfff0) == 0xfb60, (h2 >> 8) & 15, ra == 15 ? -1 : ra, h1 & 15, h2 & 15, (h2 >> 4) & 1);
    }
    if ((h1 & 0xfff0) == 0xfbc0 && (h2 & 0x00c0) == 0x0080)             /* SMLAL<x><y> */
        return smlalxy_core(t, (h2 >> 12) & 15, (h2 >> 8) & 15, h1 & 15, (h2 >> 5) & 1, h2 & 15, (h2 >> 4) & 1);
    if ((h1 & 0xfff0) == 0xfb00) {                                      /* multiply */
        int rn = h1 & 15, ra = (h2 >> 12) & 15, rd = (h2 >> 8) & 15, rm = h2 & 15, op = (h2 >> 4) & 15;
        if (op == 0) return ra == 15 ? mul_core(t, 0, 0, rd, 0, rn, rm) : mul_core(t, 1, 0, rd, ra, rn, rm);
        if (op == 1) return mul_core(t, 3, 0, rd, ra, rn, rm);
        return 0;
    }
    if ((h1 & 0xff80) == 0xfb80) {                                      /* long multiply, divide */
        int sel = (h1 >> 4) & 7, rn = h1 & 15, rlo = (h2 >> 12) & 15, rhi = (h2 >> 8) & 15, rm = h2 & 15;
        switch (sel) {
        case 0: if ((h2 & 0xf0) != 0) return 0; return mul_core(t, 6, 0, rhi, rlo, rn, rm);
        case 2: if ((h2 & 0xf0) != 0) return 0; return mul_core(t, 4, 0, rhi, rlo, rn, rm);
        case 4: if ((h2 & 0xf0) != 0) return 0; return mul_core(t, 7, 0, rhi, rlo, rn, rm);
        case 6: if ((h2 & 0xf0) != 0) return 0; return mul_core(t, 5, 0, rhi, rlo, rn, rm);
        case 1: if ((h2 & 0xf0f0) != 0xf0f0) return 0; return div_core(t, 0, rhi, rn, rm);
        case 3: if ((h2 & 0xf0f0) != 0xf0f0) return 0; return div_core(t, 1, rhi, rn, rm);
        }
        return 0;
    }
    return 0;
}

static int tr_thumb(T *t, uint32_t *len) {
    uint32_t pc = t->pc;
    uint32_t h1 = *(const uint16_t *)(uintptr_t)pc, h2 = 0;
    int is32 = (h1 >> 11) >= 0x1d;
    if (is32) { h2 = *(const uint16_t *)(uintptr_t)(pc + 2); *len = 4; } else *len = 2;
    int init = (t->itstate & 0xf) != 0;
    int cond = init ? (int)(t->itstate >> 4) : C_AL;
    if (cond == 15) cond = C_AL;
    t->it_set = 0;
    uint32_t *skip = cond_begin(t, cond);
    int ok = is32 ? th32(t, h1, h2, init) : th16(t, h1, init);
    if (!ok) {
        cond_end(t, skip);
        uint32_t *s2 = cond_begin(t, cond);
        exit_reason(t, A32_EXIT_UNSUPPORTED, is32 ? (h1 << 16) | h2 : h1, pc | 1);
        cond_end(t, s2);
        if (cond == C_AL) t->ended = 1;
    } else {
        cond_end(t, skip);
        if (cond != C_AL) t->ended = 0;
    }
    if (init && !t->it_set) {
        if ((t->itstate & 7) == 0) t->itstate = 0;
        else t->itstate = (t->itstate & 0xe0) | ((t->itstate << 1) & 0x1f);
    }
    return 1;
}
