/* Minimal AArch64 encoder for the A32->A64 JIT. Only what the translator needs.
 * All "w" forms unless stated; guest values live zero-extended in X regs. */
#ifndef A64_H
#define A64_H
#include <stdint.h>
#include <stddef.h>

#define WZR 31
#define XZR 31
#define SP_REG 31

/* condition codes (identical numbering to the A32 cond field for 0..14) */
enum { C_EQ, C_NE, C_CS, C_CC, C_MI, C_PL, C_VS, C_VC, C_HI, C_LS, C_GE, C_LT, C_GT, C_LE, C_AL, C_NV };
enum { SH_LSL, SH_LSR, SH_ASR, SH_ROR };

typedef struct { uint32_t *p; } Em;           /* write cursor */
static inline uint32_t *em_here(Em *e) { return e->p; }
static inline void em(Em *e, uint32_t i) { *e->p++ = i; }

/* ---- moves / constants ---- */
static inline void a64_movz_x(Em *e, int rd, uint32_t imm16, int hw) { em(e, 0xD2800000u | (hw << 21) | (imm16 << 5) | rd); }
static inline void a64_movk_x(Em *e, int rd, uint32_t imm16, int hw) { em(e, 0xF2800000u | (hw << 21) | (imm16 << 5) | rd); }
static inline void a64_movz(Em *e, int rd, uint32_t imm16, int hw) { em(e, 0x52800000u | (hw << 21) | (imm16 << 5) | rd); }
static inline void a64_movn(Em *e, int rd, uint32_t imm16, int hw) { em(e, 0x12800000u | (hw << 21) | (imm16 << 5) | rd); }
static inline void a64_movk(Em *e, int rd, uint32_t imm16, int hw) { em(e, 0x72800000u | (hw << 21) | (imm16 << 5) | rd); }
static inline void a64_mov32(Em *e, int rd, uint32_t v) {
    uint32_t lo = v & 0xffff, hi = v >> 16;
    if (hi == 0) a64_movz(e, rd, lo, 0);
    else if (lo == 0) a64_movz(e, rd, hi, 1);
    else if (hi == 0xffff) a64_movn(e, rd, (~lo) & 0xffff, 0);
    else if (lo == 0xffff) a64_movn(e, rd, (~hi) & 0xffff, 1);
    else { a64_movz(e, rd, lo, 0); a64_movk(e, rd, hi, 1); }
}
/* orr wd, wzr, wm  (mov) */
static inline void a64_mov(Em *e, int rd, int rm) { em(e, 0x2A0003E0u | (rm << 16) | rd); }
/* 64-bit mov xd, xm */
static inline void a64_movx(Em *e, int rd, int rm) { em(e, 0xAA0003E0u | (rm << 16) | rd); }

/* ---- add/sub immediate (12 bit, optional lsl 12) ---- */
static inline void a64_addi(Em *e, int rd, int rn, uint32_t imm12, int sh12, int s) { em(e, (s ? 0x31000000u : 0x11000000u) | (sh12 << 22) | (imm12 << 10) | (rn << 5) | rd); }
static inline void a64_subi(Em *e, int rd, int rn, uint32_t imm12, int sh12, int s) { em(e, (s ? 0x71000000u : 0x51000000u) | (sh12 << 22) | (imm12 << 10) | (rn << 5) | rd); }
/* x-register forms */
static inline void a64_addix(Em *e, int rd, int rn, uint32_t imm12) { em(e, 0x91000000u | (imm12 << 10) | (rn << 5) | rd); }

/* ---- add/sub/logical shifted register (w) ---- */
static inline void a64_add(Em *e, int rd, int rn, int rm, int sh, int amt, int s) { em(e, (s ? 0x2B000000u : 0x0B000000u) | (sh << 22) | (rm << 16) | (amt << 10) | (rn << 5) | rd); }
static inline void a64_sub(Em *e, int rd, int rn, int rm, int sh, int amt, int s) { em(e, (s ? 0x6B000000u : 0x4B000000u) | (sh << 22) | (rm << 16) | (amt << 10) | (rn << 5) | rd); }
static inline void a64_adc(Em *e, int rd, int rn, int rm, int s) { em(e, (s ? 0x3A000000u : 0x1A000000u) | (rm << 16) | (rn << 5) | rd); }
static inline void a64_sbc(Em *e, int rd, int rn, int rm, int s) { em(e, (s ? 0x7A000000u : 0x5A000000u) | (rm << 16) | (rn << 5) | rd); }
static inline void a64_and(Em *e, int rd, int rn, int rm, int sh, int amt) { em(e, 0x0A000000u | (sh << 22) | (rm << 16) | (amt << 10) | (rn << 5) | rd); }
static inline void a64_bic(Em *e, int rd, int rn, int rm, int sh, int amt) { em(e, 0x0A200000u | (sh << 22) | (rm << 16) | (amt << 10) | (rn << 5) | rd); }
static inline void a64_orr(Em *e, int rd, int rn, int rm, int sh, int amt) { em(e, 0x2A000000u | (sh << 22) | (rm << 16) | (amt << 10) | (rn << 5) | rd); }
static inline void a64_orn(Em *e, int rd, int rn, int rm, int sh, int amt) { em(e, 0x2A200000u | (sh << 22) | (rm << 16) | (amt << 10) | (rn << 5) | rd); }
static inline void a64_eor(Em *e, int rd, int rn, int rm, int sh, int amt) { em(e, 0x4A000000u | (sh << 22) | (rm << 16) | (amt << 10) | (rn << 5) | rd); }
static inline void a64_ands(Em *e, int rd, int rn, int rm, int sh, int amt) { em(e, 0x6A000000u | (sh << 22) | (rm << 16) | (amt << 10) | (rn << 5) | rd); }
/* x-register add (64-bit) */
static inline void a64_addx(Em *e, int rd, int rn, int rm) { em(e, 0x8B000000u | (rm << 16) | (rn << 5) | rd); }

static inline void a64_bics(Em *e, int rd, int rn, int rm, int sh, int amt) { em(e, 0x6A200000u | (sh << 22) | (rm << 16) | (amt << 10) | (rn << 5) | rd); }
/* logical immediate (32-bit). Returns 1 and the 12-bit (N:immr:imms) field if v is encodable. */
static inline int a64_bitmask32(uint32_t v, uint32_t *field) {
    if (v == 0 || v == 0xffffffffu) return 0;
    for (int size = 2; size <= 32; size <<= 1) {
        uint32_t emask = size == 32 ? 0xffffffffu : ((1u << size) - 1);
        uint32_t rep = 0; (void)rep;
        for (int ones = 1; ones < size; ones++) {
            uint32_t base = (1u << ones) - 1;
            for (int r = 0; r < size; r++) {
                uint32_t el = r ? (((base >> r) | (base << (size - r))) & emask) : base;
                uint32_t full = 0;
                for (int k = 0; k < 32; k += size) full |= el << k;
                if (full == v) { uint32_t prefix = 0x3f & ~((size << 1) - 1); *field = (r << 6) | (prefix | (ones - 1)); return 1; }
            }
        }
    }
    return 0;
}
static inline void a64_and_imm(Em *e, int rd, int rn, uint32_t f) { em(e, 0x12000000u | ((f >> 6) << 16) | ((f & 0x3f) << 10) | (rn << 5) | rd); }
static inline void a64_orr_imm(Em *e, int rd, int rn, uint32_t f) { em(e, 0x32000000u | ((f >> 6) << 16) | ((f & 0x3f) << 10) | (rn << 5) | rd); }
static inline void a64_eor_imm(Em *e, int rd, int rn, uint32_t f) { em(e, 0x52000000u | ((f >> 6) << 16) | ((f & 0x3f) << 10) | (rn << 5) | rd); }
static inline void a64_ands_imm(Em *e, int rd, int rn, uint32_t f) { em(e, 0x72000000u | ((f >> 6) << 16) | ((f & 0x3f) << 10) | (rn << 5) | rd); }

/* ---- variable shifts (w) ---- */
static inline void a64_lslv(Em *e, int rd, int rn, int rm) { em(e, 0x1AC02000u | (rm << 16) | (rn << 5) | rd); }
static inline void a64_lsrv(Em *e, int rd, int rn, int rm) { em(e, 0x1AC02400u | (rm << 16) | (rn << 5) | rd); }
static inline void a64_asrv(Em *e, int rd, int rn, int rm) { em(e, 0x1AC02800u | (rm << 16) | (rn << 5) | rd); }
static inline void a64_rorv(Em *e, int rd, int rn, int rm) { em(e, 0x1AC02C00u | (rm << 16) | (rn << 5) | rd); }

/* ---- bitfield (w) ---- */
static inline void a64_ubfm(Em *e, int rd, int rn, int immr, int imms) { em(e, 0x53000000u | (immr << 16) | (imms << 10) | (rn << 5) | rd); }
static inline void a64_sbfm(Em *e, int rd, int rn, int immr, int imms) { em(e, 0x13000000u | (immr << 16) | (imms << 10) | (rn << 5) | rd); }
static inline void a64_bfm(Em *e, int rd, int rn, int immr, int imms) { em(e, 0x33000000u | (immr << 16) | (imms << 10) | (rn << 5) | rd); }
static inline void a64_extr(Em *e, int rd, int rn, int rm, int lsb) { em(e, 0x13800000u | (rm << 16) | (lsb << 10) | (rn << 5) | rd); }
static inline void a64_lsli(Em *e, int rd, int rn, int n) { a64_ubfm(e, rd, rn, (32 - n) & 31, 31 - n); }
static inline void a64_lsri(Em *e, int rd, int rn, int n) { a64_ubfm(e, rd, rn, n, 31); }
static inline void a64_asri(Em *e, int rd, int rn, int n) { a64_sbfm(e, rd, rn, n, 31); }
static inline void a64_rori(Em *e, int rd, int rn, int n) { a64_extr(e, rd, rn, rn, n); }
static inline void a64_uxtb(Em *e, int rd, int rn) { a64_ubfm(e, rd, rn, 0, 7); }
static inline void a64_uxth(Em *e, int rd, int rn) { a64_ubfm(e, rd, rn, 0, 15); }
static inline void a64_sxtb(Em *e, int rd, int rn) { a64_sbfm(e, rd, rn, 0, 7); }
static inline void a64_sxth(Em *e, int rd, int rn) { a64_sbfm(e, rd, rn, 0, 15); }

/* ---- conditional select ---- */
static inline void a64_csel(Em *e, int rd, int rn, int rm, int cond) { em(e, 0x1A800000u | (rm << 16) | (cond << 12) | (rn << 5) | rd); }
static inline void a64_csinc(Em *e, int rd, int rn, int rm, int cond) { em(e, 0x1A800400u | (rm << 16) | (cond << 12) | (rn << 5) | rd); }
static inline void a64_cset(Em *e, int rd, int cond) { a64_csinc(e, rd, WZR, WZR, cond ^ 1); }
static inline void a64_cmpi(Em *e, int rn, uint32_t imm12) { a64_subi(e, WZR, rn, imm12, 0, 1); }

/* ---- multiply / divide / misc ---- */
static inline void a64_madd(Em *e, int rd, int rn, int rm, int ra) { em(e, 0x1B000000u | (rm << 16) | (ra << 10) | (rn << 5) | rd); }
static inline void a64_msub(Em *e, int rd, int rn, int rm, int ra) { em(e, 0x1B008000u | (rm << 16) | (ra << 10) | (rn << 5) | rd); }
static inline void a64_umaddl(Em *e, int rd, int rn, int rm, int ra) { em(e, 0x9BA00000u | (rm << 16) | (ra << 10) | (rn << 5) | rd); }
static inline void a64_smaddl(Em *e, int rd, int rn, int rm, int ra) { em(e, 0x9B200000u | (rm << 16) | (ra << 10) | (rn << 5) | rd); }
static inline void a64_udiv(Em *e, int rd, int rn, int rm) { em(e, 0x1AC00800u | (rm << 16) | (rn << 5) | rd); }
static inline void a64_sdiv(Em *e, int rd, int rn, int rm) { em(e, 0x1AC00C00u | (rm << 16) | (rn << 5) | rd); }
static inline void a64_clz(Em *e, int rd, int rn) { em(e, 0x5AC01000u | (rn << 5) | rd); }
static inline void a64_rbit(Em *e, int rd, int rn) { em(e, 0x5AC00000u | (rn << 5) | rd); }
static inline void a64_rev(Em *e, int rd, int rn) { em(e, 0x5AC00800u | (rn << 5) | rd); }
static inline void a64_rev16(Em *e, int rd, int rn) { em(e, 0x5AC00400u | (rn << 5) | rd); }
/* x-reg: lsr xd,xn,#n / lsl */
static inline void a64_lsrix(Em *e, int rd, int rn, int n) { em(e, 0xD340FC00u | (n << 16) | (rn << 5) | rd); }
static inline void a64_orrx(Em *e, int rd, int rn, int rm, int sh, int amt) { em(e, 0xAA000000u | (sh << 22) | (rm << 16) | (amt << 10) | (rn << 5) | rd); }
static inline void a64_lslix(Em *e, int rd, int rn, int n) { em(e, 0xD3400000u | (((64 - n) & 63) << 16) | ((63 - n) << 10) | (rn << 5) | rd); }
static inline void a64_movx_w(Em *e, int rd, int rn) { a64_mov(e, rd, rn); } /* zero-extends */
static inline void a64_cmpx_zero(Em *e, int rn) { em(e, 0xF100001Fu | (rn << 5)); } /* cmp xn,#0 */

/* ---- system ---- */
static inline void a64_mrs_cntvct(Em *e, int xt) { em(e, 0xD53BE040u | xt); }
static inline void a64_mrs_cntfrq(Em *e, int xt) { em(e, 0xD53BE000u | xt); }
static inline void a64_mrs_nzcv(Em *e, int rt) { em(e, 0xD53B4200u | rt); }
static inline void a64_msr_nzcv(Em *e, int rt) { em(e, 0xD51B4200u | rt); }
static inline void a64_nop(Em *e) { em(e, 0xD503201Fu); }
static inline void a64_dmb_ish(Em *e) { em(e, 0xD5033BBFu); }
static inline void a64_dsb_ish(Em *e) { em(e, 0xD5033B9Fu); }
static inline void a64_isb(Em *e) { em(e, 0xD5033FDFu); }
static inline void a64_clrex(Em *e) { em(e, 0xD5033F5Fu); }

/* ---- branches (offsets in instructions, relative to the branch itself) ---- */
static inline void a64_b(Em *e, int32_t off) { em(e, 0x14000000u | ((uint32_t)off & 0x03ffffff)); }
static inline void a64_bl(Em *e, int32_t off) { em(e, 0x94000000u | ((uint32_t)off & 0x03ffffff)); }
static inline void a64_bcond(Em *e, int cond, int32_t off) { em(e, 0x54000000u | (((uint32_t)off & 0x7ffff) << 5) | cond); }
static inline void a64_br(Em *e, int rn) { em(e, 0xD61F0000u | (rn << 5)); }
static inline void a64_blr(Em *e, int rn) { em(e, 0xD63F0000u | (rn << 5)); }
static inline void a64_ret(Em *e) { em(e, 0xD65F03C0u); }
static inline void a64_cbz(Em *e, int rt, int32_t off) { em(e, 0x34000000u | (((uint32_t)off & 0x7ffff) << 5) | rt); }
static inline void a64_cbnz(Em *e, int rt, int32_t off) { em(e, 0x35000000u | (((uint32_t)off & 0x7ffff) << 5) | rt); }
static inline void a64_tbz(Em *e, int rt, int bit, int32_t off) { em(e, 0x36000000u | (bit << 19) | (((uint32_t)off & 0x3fff) << 5) | rt); }
static inline void a64_tbnz(Em *e, int rt, int bit, int32_t off) { em(e, 0x37000000u | (bit << 19) | (((uint32_t)off & 0x3fff) << 5) | rt); }
/* patch helpers */
static inline void a64_patch_b(uint32_t *site, uint32_t *target) { *site = 0x14000000u | (((uint32_t)(target - site)) & 0x03ffffff); }
static inline void a64_patch_imm19(uint32_t *site, uint32_t *target) { *site = (*site & ~(0x7ffffu << 5)) | ((((uint32_t)(target - site)) & 0x7ffff) << 5); }
static inline void a64_patch_imm14(uint32_t *site, uint32_t *target) { *site = (*site & ~(0x3fffu << 5)) | ((((uint32_t)(target - site)) & 0x3fff) << 5); }

/* ---- loads / stores. Rn is an X register holding a zero-extended guest address ---- */
enum { SZ_B = 0, SZ_H = 1, SZ_W = 2 };
/* unsigned scaled immediate offset */
static inline void a64_ldr_u(Em *e, int sz, int rt, int rn, uint32_t byteoff) { em(e, (0x39400000u | (sz << 30)) | ((byteoff >> sz) << 10) | (rn << 5) | rt); }
static inline void a64_str_u(Em *e, int sz, int rt, int rn, uint32_t byteoff) { em(e, (0x39000000u | (sz << 30)) | ((byteoff >> sz) << 10) | (rn << 5) | rt); }
/* signed-extended loads to w: LDRSB/LDRSH */
static inline void a64_ldrs_u(Em *e, int sz, int rt, int rn, uint32_t byteoff) { em(e, (0x39C00000u | (sz << 30)) | ((byteoff >> sz) << 10) | (rn << 5) | rt); }
/* unscaled signed imm9 (LDUR/STUR) */
static inline void a64_ldur(Em *e, int sz, int rt, int rn, int off) { em(e, (0x38400000u | (sz << 30)) | (((uint32_t)off & 0x1ff) << 12) | (rn << 5) | rt); }
static inline void a64_stur(Em *e, int sz, int rt, int rn, int off) { em(e, (0x38000000u | (sz << 30)) | (((uint32_t)off & 0x1ff) << 12) | (rn << 5) | rt); }
static inline void a64_ldurs(Em *e, int sz, int rt, int rn, int off) { em(e, (0x38C00000u | (sz << 30)) | (((uint32_t)off & 0x1ff) << 12) | (rn << 5) | rt); }
/* pairs of w regs, signed offset scaled by 4 (-256..252) */
static inline void a64_ldp(Em *e, int rt, int rt2, int rn, int off) { em(e, 0x29400000u | ((((uint32_t)(off >> 2)) & 0x7f) << 15) | (rt2 << 10) | (rn << 5) | rt); }
static inline void a64_stp(Em *e, int rt, int rt2, int rn, int off) { em(e, 0x29000000u | ((((uint32_t)(off >> 2)) & 0x7f) << 15) | (rt2 << 10) | (rn << 5) | rt); }
/* x-reg pairs, offset scaled by 8; pre-index store / post-index load */
static inline void a64_stpx(Em *e, int rt, int rt2, int rn, int off) { em(e, 0xA9000000u | ((((uint32_t)(off >> 3)) & 0x7f) << 15) | (rt2 << 10) | (rn << 5) | rt); }
static inline void a64_ldpx(Em *e, int rt, int rt2, int rn, int off) { em(e, 0xA9400000u | ((((uint32_t)(off >> 3)) & 0x7f) << 15) | (rt2 << 10) | (rn << 5) | rt); }
static inline void a64_stpx_pre(Em *e, int rt, int rt2, int rn, int off) { em(e, 0xA9800000u | ((((uint32_t)(off >> 3)) & 0x7f) << 15) | (rt2 << 10) | (rn << 5) | rt); }
static inline void a64_ldpx_post(Em *e, int rt, int rt2, int rn, int off) { em(e, 0xA8C00000u | ((((uint32_t)(off >> 3)) & 0x7f) << 15) | (rt2 << 10) | (rn << 5) | rt); }
/* x-reg load/store 64-bit, scaled imm */
static inline void a64_ldrx_u(Em *e, int rt, int rn, uint32_t byteoff) { em(e, 0xF9400000u | ((byteoff >> 3) << 10) | (rn << 5) | rt); }
static inline void a64_strx_u(Em *e, int rt, int rn, uint32_t byteoff) { em(e, 0xF9000000u | ((byteoff >> 3) << 10) | (rn << 5) | rt); }

/* exclusives (w / b / h) */
static inline void a64_ldxr(Em *e, int sz, int rt, int rn) { em(e, (0x085F7C00u | (sz << 30)) | (rn << 5) | rt); }
static inline void a64_stxr(Em *e, int sz, int rs, int rt, int rn) { em(e, (0x08007C00u | (sz << 30)) | (rs << 16) | (rn << 5) | rt); }
/* acquire / release forms: LDAXR, STLXR, LDAXP, STLXP, LDAR, STLR */
static inline void a64_ldaxr(Em *e, int sz, int rt, int rn) { em(e, (0x085FFC00u | (sz << 30)) | (rn << 5) | rt); }
static inline void a64_stlxr(Em *e, int sz, int rs, int rt, int rn) { em(e, (0x0800FC00u | (sz << 30)) | (rs << 16) | (rn << 5) | rt); }
static inline void a64_ldaxp(Em *e, int rt, int rt2, int rn) { em(e, 0x887F8000u | (rt2 << 10) | (rn << 5) | rt); }
static inline void a64_stlxp(Em *e, int rs, int rt, int rt2, int rn) { em(e, 0x88208000u | (rs << 16) | (rt2 << 10) | (rn << 5) | rt); }
static inline void a64_ldar(Em *e, int sz, int rt, int rn) { em(e, (0x08DFFC00u | (sz << 30)) | (rn << 5) | rt); }
static inline void a64_stlr(Em *e, int sz, int rt, int rn) { em(e, (0x089FFC00u | (sz << 30)) | (rn << 5) | rt); }
static inline void a64_ldxp(Em *e, int rt, int rt2, int rn) { em(e, 0x887F0000u | (rt2 << 10) | (rn << 5) | rt); }
static inline void a64_stxp(Em *e, int rs, int rt, int rt2, int rn) { em(e, 0x88200000u | (rs << 16) | (rt2 << 10) | (rn << 5) | rt); }

#endif

/* ===== scalar FP / SIMD&FP load-store ===== (included from a64.h users that need them) */
#ifndef A64_FP_H
#define A64_FP_H
enum { FS = 0, FD = 1 };    /* S / D scalar type */
static inline void a64f_ldr(Em *e, int sz /*2=S 3=D 4=Q*/, int rt, int rn, uint32_t off) {
    if (sz == 4) em(e, 0x3DC00000u | ((off >> 4) << 10) | (rn << 5) | rt);
    else em(e, (0x3D400000u | (sz << 30)) | ((off >> sz) << 10) | (rn << 5) | rt);
}
static inline void a64f_str(Em *e, int sz, int rt, int rn, uint32_t off) {
    if (sz == 4) em(e, 0x3D800000u | ((off >> 4) << 10) | (rn << 5) | rt);
    else em(e, (0x3D000000u | (sz << 30)) | ((off >> sz) << 10) | (rn << 5) | rt);
}
#define FT(ty) ((ty) ? 0x00400000u : 0u)
static inline void a64f_bin(Em *e, uint32_t base, int ty, int rd, int rn, int rm) { em(e, base | FT(ty) | (rm << 16) | (rn << 5) | rd); }
static inline void a64f_fadd(Em *e, int ty, int d, int n, int m) { a64f_bin(e, 0x1E202800u, ty, d, n, m); }
static inline void a64f_fsub(Em *e, int ty, int d, int n, int m) { a64f_bin(e, 0x1E203800u, ty, d, n, m); }
static inline void a64f_fmul(Em *e, int ty, int d, int n, int m) { a64f_bin(e, 0x1E200800u, ty, d, n, m); }
static inline void a64f_fdiv(Em *e, int ty, int d, int n, int m) { a64f_bin(e, 0x1E201800u, ty, d, n, m); }
static inline void a64f_fnmul(Em *e, int ty, int d, int n, int m) { a64f_bin(e, 0x1E208800u, ty, d, n, m); }
static inline void a64f_un(Em *e, uint32_t base, int ty, int rd, int rn) { em(e, base | FT(ty) | (rn << 5) | rd); }
static inline void a64f_fabs(Em *e, int ty, int d, int n) { a64f_un(e, 0x1E20C000u, ty, d, n); }
static inline void a64f_fneg(Em *e, int ty, int d, int n) { a64f_un(e, 0x1E214000u, ty, d, n); }
static inline void a64f_fsqrt(Em *e, int ty, int d, int n) { a64f_un(e, 0x1E21C000u, ty, d, n); }
static inline void a64f_fmov(Em *e, int ty, int d, int n) { a64f_un(e, 0x1E204000u, ty, d, n); }
static inline void a64f_frinti(Em *e, int ty, int d, int n) { a64f_un(e, 0x1E27C000u, ty, d, n); }
static inline void a64f_fcvt_sd(Em *e, int d, int n) { em(e, 0x1E22C000u | (n << 5) | d); }   /* d = (double) s */
static inline void a64f_fcvt_ds(Em *e, int d, int n) { em(e, 0x1E624000u | (n << 5) | d); }   /* s = (float) d */
static inline void a64f_fcmp(Em *e, int ty, int n, int m, int signal) { em(e, 0x1E202000u | FT(ty) | (m << 16) | (n << 5) | (signal ? 0x10 : 0)); }
static inline void a64f_fcmp0(Em *e, int ty, int n, int signal) { em(e, 0x1E202008u | FT(ty) | (n << 5) | (signal ? 0x10 : 0)); }
static inline void a64f_fmovi(Em *e, int ty, int d, int imm8) { em(e, 0x1E201000u | FT(ty) | (imm8 << 13) | d); }
static inline void a64f_fma(Em *e, uint32_t base, int ty, int d, int n, int m, int a) { em(e, base | (ty ? 0x00400000u : 0) | (m << 16) | (a << 10) | (n << 5) | d); }
/* base: FMADD 0x1F000000, FMSUB 0x1F008000, FNMADD 0x1F200000, FNMSUB 0x1F208000 */
/* int<->fp in SIMD regs (scalar forms): value stays in the V register */
static inline void a64f_scvtf_v(Em *e, int ty, int d, int n) { em(e, (ty ? 0x5E61D800u : 0x5E21D800u) | (n << 5) | d); }
static inline void a64f_ucvtf_v(Em *e, int ty, int d, int n) { em(e, (ty ? 0x7E61D800u : 0x7E21D800u) | (n << 5) | d); }
static inline void a64f_fcvtzs_v(Em *e, int ty, int d, int n) { em(e, (ty ? 0x5EE1B800u : 0x5EA1B800u) | (n << 5) | d); }
static inline void a64f_fcvtzu_v(Em *e, int ty, int d, int n) { em(e, (ty ? 0x7EE1B800u : 0x7EA1B800u) | (n << 5) | d); }
/* GPR<->FP */
static inline void a64f_scvtf_w(Em *e, int ty, int d, int wn) { em(e, (ty ? 0x1E620000u : 0x1E220000u) | (wn << 5) | d); }
static inline void a64f_ucvtf_w(Em *e, int ty, int d, int wn) { em(e, (ty ? 0x1E630000u : 0x1E230000u) | (wn << 5) | d); }
static inline void a64f_fcvtzs_w(Em *e, int ty, int wd, int n) { em(e, (ty ? 0x1E780000u : 0x1E380000u) | (n << 5) | wd); }
static inline void a64f_fcvtzu_w(Em *e, int ty, int wd, int n) { em(e, (ty ? 0x1E790000u : 0x1E390000u) | (n << 5) | wd); }
static inline void a64f_fmov_ws(Em *e, int wd, int sn) { em(e, 0x1E260000u | (sn << 5) | wd); }
static inline void a64f_fmov_sw(Em *e, int sd, int wn) { em(e, 0x1E270000u | (wn << 5) | sd); }
static inline void a64f_cvtfx(Em *e, int uns, int ty, int d, int wn, int fbits) { em(e, (uns ? 0x1E030000u : 0x1E020000u) | (ty ? 0x00400000u : 0) | ((64 - fbits) << 10) | (wn << 5) | d); }
static inline void a64f_fcvtfx(Em *e, int uns, int ty, int wd, int n, int fbits) { em(e, (uns ? 0x1E190000u : 0x1E180000u) | (ty ? 0x00400000u : 0) | ((64 - fbits) << 10) | (n << 5) | wd); }
static inline void a64f_frintx(Em *e, int ty, int d, int n) { a64f_un(e, 0x1E274000u, ty, d, n); }
static inline void a64f_fcvt_hs(Em *e, int d, int n) { em(e, 0x1E23C000u | (n << 5) | d); }   /* h = (half) s */
static inline void a64f_fcvt_sh(Em *e, int d, int n) { em(e, 0x1EE24000u | (n << 5) | d); }   /* s = (float) h */
static inline void a64_msr_fpcr(Em *e, int xt) { em(e, 0xD51B4400u | xt); }
static inline void a64_mrs_fpcr(Em *e, int xt) { em(e, 0xD53B4400u | xt); }
static inline void a64_msr_fpsr(Em *e, int xt) { em(e, 0xD51B4420u | xt); }
static inline void a64_mrs_fpsr(Em *e, int xt) { em(e, 0xD53B4420u | xt); }
#endif
