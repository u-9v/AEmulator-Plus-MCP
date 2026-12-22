/* Flag-effect decoding for liveness analysis. For each guest instruction: which NZCV flags it reads (rd), which it definitely
 * writes (wr), and whether it leaves the block (statically / dynamically / ends it). Anything not understood is treated as
 * "reads everything" so the optimizer can never be wrong by omission.  Flag bit layout: N=8 Z=4 C=2 V=1. */
typedef struct { uint8_t rd, wr, ends, exit; uint32_t target; int len; } FxI;     /* exit: 0 none, 1 static, 2 dynamic */
static const uint8_t cond_rd[16] = { FZ, FZ, FC, FC, FN, FN, FV, FV, FC | FZ, FC | FZ, FN | FV, FN | FV, FZ | FN | FV, FZ | FN | FV, 0, 0 };

/* ARMv8 VSEL{EQ,VS,GE,GT} carries its condition in bits 21:20 instead of a cond field. It is not translated (TCG runs it),
 * but TCG still reads the flags the JIT computed, so liveness must see the read. */
static const uint8_t vsel_rd[4] = { FZ, FV, FN | FV, FZ | FN | FV };

static void fx_apply_cond(FxI *o, int cond) {
    if (cond != 14 && cond != 15) { o->rd |= cond_rd[cond]; o->wr = 0; if (o->ends) o->ends = 0; }
}
/* data-processing flag effects. cdef: logical op's carry-out is defined (not just "keep C") */
static void fx_dp(FxI *o, int op, int S, int cdef, int readsC) {
    int logical = (op == 0 || op == 1 || op == 8 || op == 9 || op == 12 || op == 13 || op == 14 || op == 15);
    if (readsC || op == 5 || op == 6 || op == 7) o->rd |= FC;
    if (S) o->wr = logical ? (FN | FZ | (cdef ? FC : 0)) : FALL;
}
static int fx_arm(uint32_t pc, uint32_t insn, FxI *o) {
    memset(o, 0, sizeof *o); o->len = 4;
    int cond = insn >> 28;
    if (cond == 15) {
        if ((insn & 0xfe000000) == 0xfa000000) { o->ends = 1; o->exit = 2; }              /* BLX imm: a call */
        else if ((insn & 0xff800c50) == 0xfe000800) o->rd = vsel_rd[(insn >> 20) & 3];     /* VSEL (H, S, D) */
        return 4;
    }
    switch ((insn >> 25) & 7) {
    case 0:
        if ((insn & 0x90) == 0x90) { if ((insn & 0x60) == 0 && !(insn & (1 << 24)) && ((insn >> 20) & 1)) o->wr = FN | FZ; }
        else if ((insn & 0x01900000) == 0x01000000) {
            uint32_t top = insn & 0x0ff000f0;
            if (top == 0x01200010 || top == 0x01200030 || (insn & 0x0ff000f0) == 0x01200070) { o->ends = 1; o->exit = 2; }
            else if ((insn & 0x0fff0fff) == 0x010f0000) o->rd = FALL;
            else if ((insn & 0x0fb0fff0) == 0x0120f000) { if ((insn >> 18) & 2) o->wr = FALL; }
        } else {
            int op = (insn >> 21) & 15, S = (insn >> 20) & 1, rdn = (insn >> 12) & 15;
            int regshift = (insn & 0x10), type = (insn >> 5) & 3, imm5 = (insn >> 7) & 31;
            int cdef = !regshift && !(type == 0 && imm5 == 0);
            fx_dp(o, op, S, cdef, !regshift && type == 3 && imm5 == 0);
            if (!(op >= 8 && op <= 11) && rdn == 15) { o->ends = 1; o->exit = 2; o->wr = 0; }
        }
        break;
    case 1:
        if ((insn & 0x01900000) == 0x01000000) {
            if ((insn & 0x0fb0f000) == 0x0320f000 && (insn & 0x000f0000) && ((insn >> 18) & 2)) o->wr = FALL;
        } else {
            int op = (insn >> 21) & 15, S = (insn >> 20) & 1, rdn = (insn >> 12) & 15;
            fx_dp(o, op, S, ((insn >> 8) & 15) != 0, 0);
            if (!(op >= 8 && op <= 11) && rdn == 15) { o->ends = 1; o->exit = 2; o->wr = 0; }
        }
        break;
    case 2: case 3:
        if (((insn >> 25) & 7) == 3 && (insn & 0x10)) break;                              /* media */
        if (((insn >> 25) & 7) == 3 && (insn & 0xfe0) == 0x060) o->rd = FC;               /* [rn, rm, rrx] offset */
        if (((insn >> 20) & 1) && ((insn >> 12) & 15) == 15) { o->ends = 1; o->exit = 2; }
        break;
    case 4:
        if (((insn >> 20) & 1) && (insn & 0x8000)) { o->ends = 1; o->exit = 2; }
        break;
    case 5: {
        int32_t off = (int32_t)(insn << 8) >> 6;
        if (insn & 0x01000000) { o->ends = 1; o->exit = 2; }                              /* BL: a call */
        else { o->ends = 1; o->exit = 1; o->target = pc + 8 + off; }
        break;
    }
    case 6: break;
    case 7:
        if (insn & 0x01000000) { o->ends = 1; o->exit = 2; }                              /* SVC */
        else if ((insn & 0x0fffffff) == 0x0ef1fa10) o->wr = FALL;                         /* VMRS APSR_nzcv, FPSCR */
        break;
    }
    fx_apply_cond(o, cond);
    if (cond != 14 && o->exit == 0 && 0) o->ends = 0;
    return 4;
}
/* Thumb: itstate is the architectural state for *this* instruction; updated by the caller. */
static int fx_thumb(uint32_t pc, uint32_t *itstate, FxI *o) {
    memset(o, 0, sizeof *o);
    uint32_t h1 = *(const uint16_t *)(uintptr_t)pc, h2 = 0;
    int is32 = (h1 >> 11) >= 0x1d;
    o->len = is32 ? 4 : 2;
    if (is32) h2 = *(const uint16_t *)(uintptr_t)(pc + 2);
    int init = (*itstate & 0xf) != 0, cond = init ? (int)(*itstate >> 4) : 14;
    int S = !init, it_set = 0;
    uint32_t h = h1;
    if (!is32) {
        switch (h >> 12) {
        case 0: case 1:
            if ((h >> 11) == 3) { if (S) o->wr = FALL; }
            else if (S) { int type = (h >> 11) & 3, imm5 = (h >> 6) & 31; o->wr = FN | FZ | ((type == 0 && imm5 == 0) ? 0 : FC); }
            break;
        case 2: case 3: { int op = (h >> 11) & 3; if (op == 0) { if (S) o->wr = FN | FZ; } else if (op == 1) o->wr = FALL; else if (S) o->wr = FALL; break; }
        case 4:
            if ((h >> 11) == 9) break;
            if (((h >> 10) & 3) == 0) {
                int op = (h >> 6) & 15;
                switch (op) {
                case 0: case 1: case 12: case 14: case 15: case 2: case 3: case 4: case 7: case 13: if (S) o->wr = FN | FZ; break;
                case 8: o->wr = FN | FZ; break;
                case 5: case 6: o->rd = FC; if (S) o->wr = FALL; break;
                case 9: if (S) o->wr = FALL; break;
                case 10: case 11: o->wr = FALL; break;
                }
            } else {
                int op = (h >> 8) & 3, rd = ((h >> 4) & 8) | (h & 7);
                if (op == 1) o->wr = FALL;
                else if (op == 3) { o->ends = 1; o->exit = 2; }
                else if (rd == 15) { o->ends = 1; o->exit = 2; }
            }
            break;
        case 11:
            if ((h & 0xf500) == 0xb100) { o->exit = 1; o->target = pc + 4 + ((((h >> 9) & 1) << 6) | (((h >> 3) & 31) << 1)); }
            else if ((h & 0xf600) == 0xb400) { if (((h >> 11) & 1) && (h & 0x100)) { o->ends = 1; o->exit = 2; } }
            else if ((h & 0xff00) == 0xbe00) { o->ends = 1; o->exit = 2; }
            else if ((h & 0xff00) == 0xbf00 && (h & 15) && ((h >> 4) & 15) != 15) it_set = 1;
            break;
        case 13: {
            int c = (h >> 8) & 15;
            if (c == 15 || c == 14) { o->ends = 1; o->exit = 2; }
            else { o->rd = cond_rd[c]; o->exit = 1; o->target = pc + 4 + (uint32_t)(((int32_t)(int8_t)(h & 0xff)) * 2); }
            break;
        }
        case 14:
            if ((h >> 11) == 0x1c) { o->ends = 1; o->exit = 1; o->target = pc + 4 + (uint32_t)(((int32_t)((h & 0x7ff) << 21) >> 21) * 2); }
            break;
        }
    } else {
        int op1 = (h1 >> 11) & 3;
        if (op1 == 1) {
            if (h1 & 0x0400) { if (h1 == 0xeef1 && h2 == 0xfa10) o->wr = FALL; }
            else if (h1 & 0x0200) {                                                      /* DP shifted register */
                int op4 = (h1 >> 5) & 15, Sb = (h1 >> 4) & 1, rd = (h2 >> 8) & 15, type = (h2 >> 4) & 3, imm5 = (((h2 >> 12) & 7) << 2) | ((h2 >> 6) & 3);
                static const signed char opmap[16] = { 0, 14, 12, 15, 1, -1, -1, -1, 4, -1, 5, 6, -1, 2, 3, -1 };
                int op = opmap[op4];
                if (op < 0) { o->rd = FALL; }
                else {
                    int test = (rd == 15 && Sb);
                    if (test) op = op4 == 0 ? 8 : op4 == 4 ? 9 : op4 == 8 ? 11 : 10;
                    fx_dp(o, op, Sb, !(type == 0 && imm5 == 0), type == 3 && imm5 == 0);
                }
            } else if (!(h1 & 0x0040)) { if (((h1 >> 4) & 1) && (h2 & 0x8000)) { o->ends = 1; o->exit = 2; } }
            else { if (((h1 >> 7) & 1) && !((h1 >> 8) & 1) && !((h1 >> 5) & 1) && ((h1 >> 4) & 1) && ((h2 >> 4) & 15) < 2) { o->ends = 1; o->exit = 2; } }
        } else if (op1 == 2) {
            if (!(h2 & 0x8000)) {
                if (!(h1 & 0x0200)) {
                    int op4 = (h1 >> 5) & 15, Sb = (h1 >> 4) & 1, rd = (h2 >> 8) & 15;
                    uint32_t imm12 = (((h1 >> 10) & 1) << 11) | (((h2 >> 12) & 7) << 8) | (h2 & 0xff);
                    static const signed char opmap[16] = { 0, 14, 12, 15, 1, -1, -1, -1, 4, -1, 5, 6, -1, 2, 3, -1 };
                    int op = opmap[op4];
                    if (op < 0) o->rd = FALL;
                    else { int test = (rd == 15 && Sb); if (test) op = op4 == 0 ? 8 : op4 == 4 ? 9 : op4 == 8 ? 11 : 10; fx_dp(o, op, Sb, (imm12 >> 10) != 0, 0); }
                }
            } else {
                int b14 = (h2 >> 14) & 1, b12 = (h2 >> 12) & 1;
                int s = (h1 >> 10) & 1, j1 = (h2 >> 13) & 1, j2 = (h2 >> 11) & 1;
                if (!b14 && !b12) {
                    if (((h1 >> 7) & 7) != 7) {
                        uint32_t imm = (s << 20) | (j2 << 19) | (j1 << 18) | ((h1 & 0x3f) << 12) | ((h2 & 0x7ff) << 1);
                        o->rd = cond_rd[(h1 >> 6) & 15]; o->exit = 1; o->target = pc + 4 + (uint32_t)(((int32_t)(imm << 11)) >> 11);
                    } else if ((h1 & 0xfff0) == 0xf380 && (h2 & 0xf3ff) == 0x8000) { if (h2 & 0x0800) o->wr = FALL; }
                    else if (h1 == 0xf3ef) o->rd = FALL;
                } else if (!b14 && b12) {
                    uint32_t i1 = !(j1 ^ s), i2 = !(j2 ^ s);
                    uint32_t imm = (s << 24) | (i1 << 23) | (i2 << 22) | ((h1 & 0x3ff) << 12) | ((h2 & 0x7ff) << 1);
                    o->ends = 1; o->exit = 1; o->target = pc + 4 + (uint32_t)(((int32_t)(imm << 7)) >> 7);
                } else { o->ends = 1; o->exit = 2; }
            }
        } else {
            if ((h1 & 0xff80) == 0xfe00 && (h2 & 0x0c50) == 0x0800) o->rd = vsel_rd[(h1 >> 4) & 3];          /* VSEL */
            else if ((h1 & 0xfe00) == 0xf800) { int L = (h1 >> 4) & 1; if (L && ((h2 >> 12) & 15) == 15 && ((h1 >> 5) & 3) == 2) { o->ends = 1; o->exit = 2; } }
            else if ((h1 & 0xff00) == 0xfa00 && (h2 & 0xf000) == 0xf000 && !(h1 & 0x80) && ((h2 >> 4) & 15) == 0) {   /* shift by register */
                if ((h1 >> 4) & 1) o->wr = FN | FZ;
            }
        }
    }
    if (it_set) { *itstate = h & 0xff; return o->len; }
    if (init) {
        fx_apply_cond(o, cond);
        if (cond != 14) { if (o->exit == 2 || o->exit == 1) o->ends = 0; }
        if ((*itstate & 7) == 0) *itstate = 0; else *itstate = (*itstate & 0xe0) | ((*itstate << 1) & 0x1f);
    }
    return o->len;
}
/* Lookahead reads guest code that may never execute. To keep that safe and coherent it stays inside the 4 KB page the block
 * starts in (known mapped, since the block itself is fetched from it), and records what it consulted so that invalidating
 * those bytes also drops the block that relied on them. */
typedef struct { uint32_t page, lo, hi; } Peek;
static int fx_fetch(Peek *p, uint32_t pc, int thumb, uint32_t *itstate, FxI *o) {
    if ((pc & ~0xfffu) != p->page) return 0;
    uint32_t len = 4;
    if (thumb) {
        len = (*(const uint16_t *)(uintptr_t)pc >> 11) >= 0x1d ? 4 : 2;
        if (((pc + len - 1) & ~0xfffu) != p->page) return 0;
        fx_thumb(pc, itstate, o);
    } else fx_arm(pc, *(const uint32_t *)(uintptr_t)pc, o);
    if (pc < p->lo) p->lo = pc;
    if (pc + len > p->hi) p->hi = pc + len;
    return 1;
}
/* Flags that may still be read on the path starting at pc before being (definitely) overwritten; unresolved bits stay live. */
static uint8_t fx_peek_live(Peek *p, uint32_t key, int depth) {
    uint32_t pc = key & ~1u, it = 0; int thumb = key & 1;
    uint8_t unresolved = FALL, live = 0;
    for (int i = 0; i < 12 && unresolved; i++) {
        FxI o;
        if (!fx_fetch(p, pc, thumb, &it, &o)) break;
        live |= o.rd & unresolved;
        if (o.exit == 2) { live |= unresolved; return live; }
        if (o.exit == 1) {
            if (depth > 0 && o.ends) { live |= fx_peek_live(p, o.target | thumb, depth - 1) & unresolved & ~(o.wr); return live; }
            live |= unresolved; if (o.ends) return live;                                   /* conditional branch: be conservative */
        }
        if (o.ends) { return live | unresolved; }
        unresolved &= ~o.wr;
        pc += o.len;
    }
    return live | unresolved;
}
