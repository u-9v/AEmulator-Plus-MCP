/* DSP / saturating / media extras shared by ARM and Thumb decoders. Included after the cores in a32jit.c. */
static inline void sxtw_(Em *e, int xd, int wn) { em(e, 0x93407C00u | (wn << 5) | xd); }
static inline void cmpx_(Em *e, int xn, int xm) { em(e, 0xEB00001Fu | (xm << 16) | (xn << 5)); }
static inline void subx_(Em *e, int xd, int xn, int xm) { em(e, 0xCB000000u | (xm << 16) | (xn << 5) | xd); }
static inline void cselx_(Em *e, int xd, int xn, int xm, int cond) { em(e, 0x9A800000u | (xm << 16) | (cond << 12) | (xn << 5) | xd); }
static inline void asrx_(Em *e, int xd, int xn, int n) { em(e, 0x93400000u | (n << 16) | (63 << 10) | (xn << 5) | xd); }
static inline void half_(Em *e, int wd, int wn, int top) { if (top) a64_sbfm(e, wd, wn, 16, 31); else a64_sxth(e, wd, wn); }
static void qset_(T *t, int wreg) {                        /* Q |= wreg (clobbers T2) */
    Em *e = &t->e;
    a64_ldr_u(e, SZ_W, T2, STATE, OFF(q));
    a64_orr(e, T2, T2, wreg, SH_LSL, 0);
    a64_str_u(e, SZ_W, T2, STATE, OFF(q));
}
/* flags are saved in T0 by callers */
static void ovf32_(T *t, int x64, int ovf_acc) {               /* x64 holds a signed 64-bit value: saturate to int32 in place, OR overflow into ovf_acc */
    Em *e = &t->e;
    sxtw_(e, T1, x64);
    cmpx_(e, x64, T1);                                          /* NE -> does not fit */
    asrx_(e, T2, x64, 63);
    a64_mov32(e, TR, 0x7fffffff);
    a64_eor(e, T2, T2, TR, SH_LSL, 0);
    a64_csel(e, x64, T2, x64, C_NE);
    a64_cset(e, T1, C_NE);
    a64_orr(e, ovf_acc, ovf_acc, T1, SH_LSL, 0);
}
/* 16x16 multiply family. acc: ra reg or -1. */
static int smulxy_core(T *t, int rd, int ra, int rn, int topn, int rm, int topm) {
    Em *e = &t->e;
    if (rd == 15 || rn == 15 || rm == 15 || (ra == 15)) return 0;
    half_(e, TB, rn, topn); half_(e, TC, rm, topm);
    if (ra < 0) { a64_madd(e, rd, TB, TC, WZR); return 1; }
    a64_mrs_nzcv(e, T0);
    sxtw_(e, TD, ra);
    a64_smaddl(e, T1, TB, TC, TD);
    sxtw_(e, T2, T1);
    cmpx_(e, T1, T2);
    a64_cset(e, TR, C_NE);
    a64_msr_nzcv(e, T0);
    a64_mov(e, rd, T1);
    qset_(t, TR);
    return 1;
}
static int smulwy_core(T *t, int rd, int ra, int rn, int rm, int topm) {
    Em *e = &t->e;
    if (rd == 15 || rn == 15 || rm == 15 || ra == 15) return 0;
    half_(e, TC, rm, topm);
    a64_smaddl(e, T1, rn, TC, XZR);
    asrx_(e, T1, T1, 16);
    if (ra < 0) { a64_mov(e, rd, T1); return 1; }
    a64_mrs_nzcv(e, T0);
    sxtw_(e, TD, ra);
    a64_addx(e, T1, T1, TD);
    sxtw_(e, T2, T1);
    cmpx_(e, T1, T2);
    a64_cset(e, TR, C_NE);
    a64_msr_nzcv(e, T0);
    a64_mov(e, rd, T1);
    qset_(t, TR);
    return 1;
}
static int smlalxy_core(T *t, int rlo, int rhi, int rn, int topn, int rm, int topm) {
    Em *e = &t->e;
    if (rlo == 15 || rhi == 15 || rlo == rhi || rn == 15 || rm == 15) return 0;
    half_(e, TB, rn, topn); half_(e, TC, rm, topm);
    a64_lslix(e, TD, rhi, 32); a64_orrx(e, TD, TD, rlo, SH_LSL, 0);
    a64_smaddl(e, T1, TB, TC, TD);
    a64_mov(e, rlo, T1);
    a64_lsrix(e, T2, T1, 32);
    a64_mov(e, rhi, T2);
    return 1;
}
/* kind 0 SMMUL/SMMLA (ra<0 -> MUL), 1 SMMLS */
static int smmul_core(T *t, int kind, int rd, int ra, int rn, int rm, int rnd) {
    Em *e = &t->e;
    if (rd == 15 || rn == 15 || rm == 15 || ra == 15) return 0;
    a64_smaddl(e, T1, rn, rm, XZR);
    if (ra >= 0) { a64_lslix(e, T2, ra, 32); if (kind) subx_(e, T1, T2, T1); else a64_addx(e, T1, T2, T1); }
    if (rnd) { a64_mov32(e, TB, 0x80000000u); a64_addx(e, T1, T1, TB); }
    a64_lsrix(e, T1, T1, 32);
    a64_mov(e, rd, T1);
    return 1;
}
/* op: 0 QADD 1 QSUB 2 QDADD 3 QDSUB ; Rd = f(Rm, Rn) */
static int qadd_core(T *t, int op, int rd, int rm, int rn) {
    Em *e = &t->e;
    if (rd == 15 || rm == 15 || rn == 15) return 0;
    a64_mrs_nzcv(e, T0);
    a64_movz(e, TD, 0, 0);
    sxtw_(e, TB, rm); sxtw_(e, TC, rn);
    if (op >= 2) { a64_lslix(e, TC, TC, 1); ovf32_(t, TC, TD); sxtw_(e, TC, TC); }
    if (op & 1) subx_(e, TB, TB, TC); else a64_addx(e, TB, TB, TC);
    ovf32_(t, TB, TD);
    a64_msr_nzcv(e, T0);
    a64_mov(e, rd, TB);
    qset_(t, TD);
    return 1;
}
/* SSAT (sgn=1, n=1..32) / USAT (sgn=0, n=0..31), operand shifted by LSL/ASR imm */
static int ssat_core(T *t, int sgn, int rd, int rn, int n, int sh, int imm5) {
    Em *e = &t->e;
    if (rd == 15 || rn == 15) return 0;
    int src = rn;
    if (sh == 0 && imm5) { a64_lsli(e, TD, rn, imm5); src = TD; }
    else if (sh == 1) { a64_asri(e, TD, rn, imm5 ? imm5 : 31); src = TD; }
    a64_mrs_nzcv(e, T0);
    sxtw_(e, TB, src);
    uint32_t hi, lo;
    if (sgn) { hi = n >= 32 ? 0x7fffffffu : ((1u << (n - 1)) - 1); lo = n >= 32 ? 0x80000000u : (uint32_t)(-(int32_t)(1u << (n - 1))); }
    else { hi = (1u << n) - 1; lo = 0; }
    a64_mov32(e, T1, hi);
    if (lo) { a64_mov32(e, T2, lo); sxtw_(e, T2, T2); } else a64_movz(e, T2, 0, 0);
    cmpx_(e, TB, T1); cselx_(e, TC, T1, TB, C_GT);
    cmpx_(e, TC, T2); cselx_(e, TC, T2, TC, C_LT);
    cmpx_(e, TC, TB); a64_cset(e, TR, C_NE);
    a64_msr_nzcv(e, T0);
    a64_mov(e, rd, TC);
    qset_(t, TR);
    return 1;
}
/* SWP / SWPB */
static int swp_core(T *t, int byte, int rn, int rt, int rm) {
    Em *e = &t->e;
    if (rn == 15 || rt == 15 || rm == 15 || rn == rt || rn == rm) return 0;
    uint32_t *top = here(t);
    a64_ldxr(e, byte ? SZ_B : SZ_W, T1, rn);
    a64_stxr(e, byte ? SZ_B : SZ_W, T2, rm, rn);
    a64_cbnz(e, T2, (int32_t)(top - here(t)));
    a64_mov(e, rt, T1);
    return 1;
}
