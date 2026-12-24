/* ARM32 (A32/T32) -> AArch64 JIT. Guest address == host address (guest_base 0).
 *
 * Register convention in generated code:
 *   x0..x14   guest r0..r14 (upper 32 bits always zero)
 *   x28       A32State*       x27  dispatch table
 *   x15,x16,x17  short-lived scratch (flag fix-ups, addresses, branch keys)
 *   x19..x22  operand temporaries
 *   host NZCV = guest NZCV (identical semantics for add/sub/adc/sbc)
 */
#define _GNU_SOURCE
#include "a32jit.h"
#include "a64.h"
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <sys/mman.h>
#include <sys/auxv.h>
#include <pthread.h>

#define STATE 28
#define DTAB 27
#define T0 15
#define T1 16
#define T2 17
#define TR 19   /* result / pc-dest temp */
#define TB 20   /* operand2 */
#define TC 21   /* carry bit / second temp */
#define TD 22   /* Rn-as-pc temp */
#define OFF(f) ((uint32_t)offsetof(A32State, f))
/* NZCV flag bits as used by the liveness analysis (same layout as nzcv >> 28) */
#define FN 8
#define FZ 4
#define FC 2
#define FV 1
#define FALL 15

#define DT_BITS 14
#define DT_SIZE (1u << DT_BITS)
#define MAP_BITS 19
#define MAP_SIZE (1u << MAP_BITS)
#define MAX_INSNS 96
#define MAX_BLOCKS (1u << 18)        /* < MAP_SIZE, so the block map never fills */
#define PEND_BITS 16
#define GPAGES (1u << 20)            /* 4 KB guest pages in 4 GB */

typedef struct { uint32_t off, gpc, it; } MapEnt;
struct Block;
typedef struct { uint32_t *site; struct Block *owner; } Link;       /* a direct branch, and the block it is in */
typedef struct Block {
    uint32_t key, gstart, gend;
    uint32_t dlo, dhi;               /* guest bytes the liveness lookahead depended on */
    uint32_t resume_it;              /* nonzero: entry in the middle of an IT block (not in the lookup tables) */
    uint32_t *code;
    uint32_t ncode;
    uint32_t dead;                   /* invalidated: code[0] no longer leads into the body */
    uint32_t nmap, capmap;
    MapEnt *map;
    Link *in; uint32_t nin, capin;   /* branches that were patched to jump here */
} Block;
typedef struct { uint32_t *site; Block *owner; uint32_t key, next; } Pending;   /* next: index + 1 */
typedef struct { Block *b; uint32_t next; } PageRef;                         /* next: index + 1 */
typedef struct { uint32_t key, pad; uint64_t code; } DEnt;

struct Jit {
    uint32_t *cache;
    size_t cap, pos;                 /* in instructions */
    void (*enter)(A32State *, void *);
    uint32_t *exit_common, *lookup_exit, *irq_exit, *dispatch;
    size_t base_pos;                 /* start of block area */
    Block **map;
    size_t nblocks;
    Pending *pend;                    /* branch sites waiting for a block, chained by key hash */
    uint32_t npend, cappend, pendfree;
    uint32_t *pendhead;
    Block **all; size_t nall;         /* in order of code address; fixed size so the fault handler can read it */
    uint32_t *pagehead;               /* guest page -> blocks translated from it */
    PageRef *pref; uint32_t npref, cappref, preffree;
    void (*code_lock)(void), (*code_unlock)(void);   /* embedder's lock against guest mapping changes */
    pthread_mutex_t lock;             /* translation, invalidation; map lookups do not take it */
    uint64_t id, epoch;               /* epoch changes on every flush */
    int shared;
    A32Stats st;
    uint64_t killed;
    int profile;
    int (*fetch)(uint32_t pc);
};

/* One dispatch table per host thread: generated code reads key and target without any lock. */
static __thread DEnt *tl_dtab;
static __thread uint64_t tl_id, tl_epoch;
static uint64_t next_id;

static inline uint32_t dt_hash(uint32_t key) { return ((key >> 1) ^ (key >> 15)) & (DT_SIZE - 1); }
static inline uint32_t map_hash(uint32_t key, uint32_t it) { return (((key >> 1) ^ (it << 23)) * 2654435761u) >> (32 - MAP_BITS); }

/* ------------------------------------------------------------------ block map */
/* it: 0 for an ordinary block, the ITSTATE for one that resumes inside an IT block */
static Block *map_find(Jit *j, uint32_t key, uint32_t it) {
    uint32_t h = map_hash(key, it);
    for (;;) {
        Block *b = __atomic_load_n(&j->map[h], __ATOMIC_ACQUIRE);
        if (!b) return NULL;
        if (b->key == key && b->resume_it == it && !__atomic_load_n(&b->dead, __ATOMIC_RELAXED)) return b;
        h = (h + 1) & (MAP_SIZE - 1);
    }
}
static void map_add(Jit *j, Block *b) {
    uint32_t h = map_hash(b->key, b->resume_it);
    for (Block *o; (o = j->map[h]); h = (h + 1) & (MAP_SIZE - 1))
        if (o->dead && o->key == b->key && o->resume_it == b->resume_it) break;   /* reuse: rewrites must not pile up */
    if (!j->map[h]) j->nblocks++;
    __atomic_store_n(&j->map[h], b, __ATOMIC_RELEASE);
}
static void all_add(Jit *j, Block *b) {
    j->all[j->nall] = b;
    __atomic_store_n(&j->nall, j->nall + 1, __ATOMIC_RELEASE);
}
static void dtab_set(Block *b) {
    DEnt *d = &tl_dtab[dt_hash(b->key)];
    d->key = ~b->key; d->code = (uint64_t)(uintptr_t)b->code;     /* inverted: an all-zero entry matches nothing */
}

static inline uint32_t pend_hash(uint32_t key) { return (key * 2654435761u) >> (32 - PEND_BITS); }
/* Drop waiting branches that are inside invalidated blocks. */
static void pend_sweep(Jit *j) {
    for (uint32_t h = 0; h < (1u << PEND_BITS); h++) {
        uint32_t *link = &j->pendhead[h];
        while (*link) {
            uint32_t i = *link;
            Pending *p = &j->pend[i - 1];
            if (p->owner->dead) { *link = p->next; p->next = j->pendfree; j->pendfree = i; }
            else link = &p->next;
        }
    }
}
static void pend_add(Jit *j, uint32_t *site, Block *owner, uint32_t key) {
    if (!j->pendfree && j->npend == j->cappend) {
        if (j->cappend) pend_sweep(j);
        uint32_t nfree = 0;
        for (uint32_t i = j->pendfree; i && nfree < j->cappend / 4; i = j->pend[i - 1].next) nfree++;
        if (!j->cappend || nfree < j->cappend / 4) {      /* grow unless the sweep freed a fair share */
            j->cappend = j->cappend ? j->cappend * 2 : 1024; j->pend = realloc(j->pend, j->cappend * sizeof(Pending));
        }
    }
    uint32_t i = j->pendfree;
    if (i) j->pendfree = j->pend[i - 1].next;
    else i = ++j->npend;
    uint32_t h = pend_hash(key);
    j->pend[i - 1] = (Pending){ site, owner, key, j->pendhead[h] };
    j->pendhead[h] = i;
}
/* a32 B is one of the instructions that may be rewritten while another core executes it */
static void patch_live_b(uint32_t *site, uint32_t *target) {
    a64_patch_b(site, target);
    __builtin___clear_cache((char *)site, (char *)(site + 1));
}
/* point a branch in `owner` at `to`, and remember it so that it can be moved when `to` is invalidated */
static void link_to(Block *to, uint32_t *site, Block *owner) {
    patch_live_b(site, to->code);
    if (to->nin == to->capin) {
        uint32_t n = 0;
        for (uint32_t i = 0; i < to->nin; i++) if (!to->in[i].owner->dead) to->in[n++] = to->in[i];
        to->nin = n;
        if (n >= to->capin / 2) { to->capin = to->capin ? to->capin * 2 : 4; to->in = realloc(to->in, to->capin * sizeof(Link)); }
    }
    to->in[to->nin++] = (Link){ site, owner };
}
static void pend_resolve(Jit *j, Block *b) {
    uint32_t *link = &j->pendhead[pend_hash(b->key)];
    while (*link) {
        uint32_t i = *link;
        Pending *p = &j->pend[i - 1];
        if (p->key == b->key || p->owner->dead) {
            if (p->key == b->key && !p->owner->dead) link_to(b, p->site, p->owner);
            *link = p->next;
            p->next = j->pendfree; j->pendfree = i;
        } else link = &p->next;
    }
}

static void page_add(Jit *j, Block *b, uint32_t lo, uint32_t hi) {     /* guest bytes [lo,hi) */
    if (hi <= lo) return;
    for (uint32_t pg = lo >> 12; pg <= (hi - 1) >> 12; pg++) {
        if (j->pagehead[pg] && j->pref[j->pagehead[pg] - 1].b == b) continue;
        uint32_t i = j->preffree;
        if (i) j->preffree = j->pref[i - 1].next;
        else {
            if (j->npref == j->cappref) { j->cappref = j->cappref ? j->cappref * 2 : 4096; j->pref = realloc(j->pref, j->cappref * sizeof(PageRef)); }
            i = ++j->npref;
        }
        j->pref[i - 1] = (PageRef){ b, j->pagehead[pg] };
        j->pagehead[pg] = i;
    }
}

/* ------------------------------------------------------------------ stubs */
static void gen_stubs(Jit *j) {
    Em e = { j->cache + j->pos };
    uint32_t *enter = e.p;
    /* void enter(A32State *s [x0], void *code [x1]) */
    a64_stpx_pre(&e, 29, 30, SP_REG, -112);
    a64_stpx(&e, 19, 20, SP_REG, 16);
    a64_stpx(&e, 21, 22, SP_REG, 32);
    a64_stpx(&e, 23, 24, SP_REG, 48);
    a64_stpx(&e, 25, 26, SP_REG, 64);
    a64_stpx(&e, 27, 28, SP_REG, 80);
    a64_movx(&e, STATE, 0);
    a64_movx(&e, T1, 1);
    a64_ldrx_u(&e, DTAB, STATE, OFF(dtab));
    a64_ldr_u(&e, SZ_W, T2, STATE, OFF(nzcv));
    a64_msr_nzcv(&e, T2);
    a64_mrs_fpcr(&e, T0); a64_strx_u(&e, T0, SP_REG, 96);                       /* save host FPCR */
    a64_ldr_u(&e, SZ_W, T2, STATE, OFF(fpscr));
    a64_ubfm(&e, T0, T2, 22, 26); a64_lsli(&e, T0, T0, 22); a64_msr_fpcr(&e, T0);   /* AHP DN FZ RMode */
    a64_ldr_u(&e, SZ_W, T2, STATE, OFF(fpcum)); a64_msr_fpsr(&e, T2);
    for (int i = 0; i < 14; i += 2) a64_ldp(&e, i, i + 1, STATE, i * 4);
    a64_ldr_u(&e, SZ_W, 14, STATE, 56);
    a64_br(&e, T1);

    j->exit_common = e.p;
    for (int i = 0; i < 14; i += 2) a64_stp(&e, i, i + 1, STATE, i * 4);
    a64_str_u(&e, SZ_W, 14, STATE, 56);
    a64_mrs_nzcv(&e, T2);
    a64_str_u(&e, SZ_W, T2, STATE, OFF(nzcv));
    a64_mrs_fpsr(&e, T2); a64_str_u(&e, SZ_W, T2, STATE, OFF(fpcum));
    a64_ldrx_u(&e, T0, SP_REG, 96); a64_msr_fpcr(&e, T0);
    a64_ldpx(&e, 19, 20, SP_REG, 16);
    a64_ldpx(&e, 21, 22, SP_REG, 32);
    a64_ldpx(&e, 23, 24, SP_REG, 48);
    a64_ldpx(&e, 25, 26, SP_REG, 64);
    a64_ldpx(&e, 27, 28, SP_REG, 80);
    a64_ldpx_post(&e, 29, 30, SP_REG, 112);
    a64_ret(&e);

    /* key in w16 */
    j->lookup_exit = e.p;
    a64_str_u(&e, SZ_W, T1, STATE, 60);
    a64_movz(&e, T2, A32_EXIT_LOOKUP, 0);
    a64_str_u(&e, SZ_W, T2, STATE, OFF(exit_reason));
    a64_b(&e, (int32_t)(j->exit_common - e.p));

    j->irq_exit = e.p;
    a64_str_u(&e, SZ_W, T1, STATE, 60);
    a64_movz(&e, T2, A32_EXIT_IRQ, 0);
    a64_str_u(&e, SZ_W, T2, STATE, OFF(exit_reason));
    a64_b(&e, (int32_t)(j->exit_common - e.p));

    /* indirect dispatch: key in w16, no flag clobber. The table holds ~key. */
    j->dispatch = e.p;
    a64_ldr_u(&e, SZ_W, T2, STATE, OFF(irq));                               /* indirect branches can close a loop */
    uint32_t *pending = e.p;
    a64_cbnz(&e, T2, 0);
    a64_lsri(&e, T2, T1, 1);
    em(&e, 0x4A400000u | (T1 << 16) | (15 << 10) | (T2 << 5) | T2);       /* eor w17,w17,w16,lsr #15 */
    a64_ubfm(&e, T2, T2, 0, DT_BITS - 1);
    em(&e, 0x8B000000u | (T2 << 16) | (4 << 10) | (DTAB << 5) | T2);       /* add x17,x27,x17,lsl #4 */
    a64_ldr_u(&e, SZ_W, T0, T2, 0);
    em(&e, 0x4A200000u | (T1 << 16) | (T0 << 5) | T0);                      /* eon w15,w15,w16 */
    uint32_t *miss = e.p;
    a64_cbnz(&e, T0, 0);
    a64_ldrx_u(&e, T0, T2, 8);
    a64_br(&e, T0);
    a64_patch_imm19(miss, e.p);
    a64_patch_imm19(pending, j->irq_exit);
    a64_b(&e, (int32_t)(j->lookup_exit - e.p));

    j->enter = (void (*)(A32State *, void *))enter;
    j->pos = e.p - j->cache;
    j->base_pos = j->pos;
    __builtin___clear_cache((char *)j->cache, (char *)e.p);
}

Jit *a32jit_new(size_t cache_bytes) {
    Jit *j = calloc(1, sizeof *j);
    if (cache_bytes > (96u << 20)) cache_bytes = 96u << 20;      /* keep within B range */
    void *m = mmap(NULL, cache_bytes, PROT_READ | PROT_WRITE | PROT_EXEC, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (m == MAP_FAILED) { free(j); return NULL; }
    j->cache = m; j->cap = cache_bytes / 4;
    j->map = calloc(MAP_SIZE, sizeof(Block *));
    j->all = calloc(MAX_BLOCKS, sizeof(Block *));
    j->pendhead = calloc(1u << PEND_BITS, sizeof(uint32_t));
    j->pagehead = calloc(GPAGES, sizeof(uint32_t));
    pthread_mutex_init(&j->lock, NULL);
    j->id = __atomic_add_fetch(&next_id, 1, __ATOMIC_RELAXED);
    gen_stubs(j);
    return j;
}

static void free_blocks(Jit *j) {
    for (size_t i = 0; i < j->nall; i++) {
        Block *b = j->all[i];
        if (b->gend > b->gstart) for (uint32_t pg = b->gstart >> 12; pg <= (b->gend - 1) >> 12; pg++) j->pagehead[pg] = 0;
        if (b->dhi > b->dlo) for (uint32_t pg = b->dlo >> 12; pg <= (b->dhi - 1) >> 12; pg++) j->pagehead[pg] = 0;
        free(b->map); free(b->in); free(b);
    }
    j->nall = 0; j->nblocks = 0; j->npend = 0; j->pendfree = 0; j->npref = 0; j->preffree = 0;
    memset(j->map, 0, MAP_SIZE * sizeof(Block *));
    memset(j->pendhead, 0, (1u << PEND_BITS) * sizeof(uint32_t));
}
/* In shared mode no other thread may be inside a32jit_run. */
void a32jit_flush(Jit *j) {
    pthread_mutex_lock(&j->lock);
    free_blocks(j); j->pos = j->base_pos; j->st.flushes++;
    __atomic_store_n(&j->epoch, j->epoch + 1, __ATOMIC_RELEASE);
    pthread_mutex_unlock(&j->lock);
}
void a32jit_free(Jit *j) { free_blocks(j); free(j->all); free(j->pend); free(j->pendhead); free(j->pref); free(j->pagehead); free(j->map); munmap(j->cache, j->cap * 4); pthread_mutex_destroy(&j->lock); free(j); }
void a32jit_stats(Jit *j, A32Stats *st) { *st = j->st; }
void a32jit_set_profile(Jit *j, int on) { j->profile = on; }
void a32jit_set_shared(Jit *j, int on) { j->shared = on; }
void a32jit_set_fetch_hook(Jit *j, int (*hook)(uint32_t pc)) { j->fetch = hook; }
void a32jit_set_code_lock(Jit *j, void (*lock)(void), void (*unlock)(void)) { j->code_lock = lock; j->code_unlock = unlock; }
void a32jit_fork_prepare(Jit *j) { pthread_mutex_lock(&j->lock); }
void a32jit_fork_parent(Jit *j) { pthread_mutex_unlock(&j->lock); }
void a32jit_fork_child(Jit *j) { pthread_mutex_init(&j->lock, NULL); }
void a32jit_thread_exit(void) { free(tl_dtab); tl_dtab = NULL; tl_id = 0; }

static int full(const Jit *j) { return j->pos + 8192 > j->cap || j->nall + 1 >= MAX_BLOCKS; }

/* Make a block unreachable while other threads may be running it: its first instruction (a NOP until now) becomes a
 * branch to a small exit, and is patched again to the new translation when there is one. */
static int kill_block(Jit *j, Block *b) {
    if (j->pos + 8 > j->cap) return 0;
    uint32_t *stub = j->cache + j->pos;
    Em e = { stub };
    a64_mov32(&e, T1, b->key);
    a64_b(&e, (int32_t)(j->lookup_exit - e.p));
    j->pos = e.p - j->cache;
    __builtin___clear_cache((char *)stub, (char *)e.p);
    __atomic_store_n(&b->dead, 1, __ATOMIC_RELEASE);
    patch_live_b(b->code, stub);              /* for dispatch tables, and branches not moved yet */
    for (uint32_t i = 0; i < b->nin; i++)     /* these go straight to the next translation: no chain of old blocks */
        if (!b->in[i].owner->dead) pend_add(j, b->in[i].site, b->in[i].owner, b->key);
    free(b->in); b->in = NULL; b->nin = b->capin = 0;
    return 1;
}

int a32jit_invalidate(Jit *j, uint32_t start, uint32_t end) {
    int ok = 1;
    if (end <= start) return 1;
    pthread_mutex_lock(&j->lock);
    for (uint32_t pg = start >> 12; pg <= (end - 1) >> 12; pg++) {
        uint32_t *link = &j->pagehead[pg];
        while (*link) {
            uint32_t i = *link;
            Block *b = j->pref[i - 1].b;
            if (!b->dead && ((b->gstart < end && b->gend > start) || (b->dlo < end && b->dhi > start))) {
                ok &= kill_block(j, b);
                /* report heavy retranslation at 1024, 8192, 65536... blocks: each one costs a fault or a flush and a rebuild */
                uint64_t n = ++j->killed;
                if (n >= 1024 && !(n & (n - 1)) && (__builtin_ctzll(n) - 10) % 3 == 0)
                    fprintf(stderr, "a32jit: %llu blocks invalidated, last at %08x\n", (unsigned long long)n, b->gstart);
            }
            if (b->dead) { *link = j->pref[i - 1].next; j->pref[i - 1].next = j->preffree; j->preffree = i; }
            else link = &j->pref[i - 1].next;
        }
    }
    if (!ok && !j->shared) { pthread_mutex_unlock(&j->lock); a32jit_flush(j); return 1; }
    pthread_mutex_unlock(&j->lock);
    return ok;                        /* 0: no room left; the caller must a32jit_flush with the other threads stopped */
}

int a32jit_fault_info(Jit *j, const void *host_pc, A32FaultInfo *out) {
    const uint32_t *p = host_pc;
    size_t lo = 0, hi = __atomic_load_n(&j->nall, __ATOMIC_ACQUIRE);
    while (lo < hi) {                                     /* blocks are allocated at rising addresses */
        size_t mid = (lo + hi) / 2;
        Block *b = j->all[mid];
        if (p < b->code) hi = mid;
        else if (p >= b->code + b->ncode) lo = mid + 1;
        else {
            uint32_t off = p - b->code, gpc = 0, it = 0;
            for (uint32_t k = 0; k < b->nmap && b->map[k].off <= off; k++) { gpc = b->map[k].gpc; it = b->map[k].it; }
            out->pc = gpc; out->thumb = b->key & 1; out->itstate = it;
            return 1;
        }
    }
    return 0;
}
uint32_t a32jit_host_to_guest(Jit *j, const void *host_pc, int *thumb) {
    A32FaultInfo fi;
    if (!a32jit_fault_info(j, host_pc, &fi)) return 0;
    if (thumb) *thumb = fi.thumb;
    return fi.pc;
}

/* ------------------------------------------------------------------ translator context */
typedef struct {
    Jit *j; Em e; Block *blk;
    uint32_t pc;                 /* address of the current instruction */
    int thumb;
    int ended;
    struct { uint32_t *site, *irq; uint32_t key; } ex[128]; int nex;
    uint32_t insns;
    uint32_t itstate; int it_set;
    uint8_t live;                /* NZCV flags live after the current instruction (liveness analysis) */
    int prof_ovh;                /* profiling instructions emitted so far in this block (excluded from the host count) */
} T;

static inline uint32_t *here(T *t) { return t->e.p; }
static inline int32_t rel(T *t, uint32_t *target) { return (int32_t)(target - t->e.p); }

static void prof_exit(T *t) {
    if (!t->j->profile) return;
    Em *e = &t->e;
    uint32_t host = (uint32_t)(e->p - t->blk->code) - t->prof_ovh, guest = t->insns + 1;
    a64_ldrx_u(e, T2, STATE, OFF(prof[0])); a64_addix(e, T2, T2, host & 0xfff); if (host >> 12) em(e, 0x91400000u | ((host >> 12) << 10) | (T2 << 5) | T2); a64_strx_u(e, T2, STATE, OFF(prof[0]));
    a64_ldrx_u(e, T2, STATE, OFF(prof[1])); a64_addix(e, T2, T2, guest); a64_strx_u(e, T2, STATE, OFF(prof[1]));
    t->prof_ovh += 8 + ((host >> 12) ? 1 : 0);
}

static void mark_insn(T *t) {
    Block *b = t->blk;
    if (b->nmap == b->capmap) { b->capmap = b->capmap ? b->capmap * 2 : 32; b->map = realloc(b->map, b->capmap * sizeof(MapEnt)); }
    b->map[b->nmap].off = t->e.p - b->code;
    b->map[b->nmap].gpc = t->pc | 0;
    b->map[b->nmap].it = t->itstate;
    b->nmap++;
}

/* leave the block towards a statically known key */
static void exit_static(T *t, uint32_t key) {
    uint32_t *irq = NULL;
    if ((key & ~1u) <= (t->blk->key & ~1u)) {      /* before prof_exit, so profile mode counts these two */
        a64_ldr_u(&t->e, SZ_W, T1, STATE, OFF(irq));
        irq = here(t);
        a64_cbnz(&t->e, T1, 0);
    }
    prof_exit(t);
    if (t->nex >= 128) { /* cannot happen: blocks are short */ abort(); }
    t->ex[t->nex].irq = irq;
    t->ex[t->nex].site = here(t);
    t->ex[t->nex].key = key;
    t->nex++;
    a64_b(&t->e, 0);
}
/* key already in w16 */
static void exit_dispatch(T *t) { prof_exit(t); a64_b(&t->e, rel(t, t->j->dispatch)); }

static void exit_reason(T *t, int reason, uint32_t info, uint32_t nextkey) {
    Em *e = &t->e;
    prof_exit(t);
    /* ITSTATE to resume with: an SVC has completed, so it advances; other exits stay on the instruction. */
    uint32_t it = (t->itstate & 0xf) ? t->itstate : 0;
    if (it && reason == A32_EXIT_SVC) it = (it & 7) ? (it & 0xe0) | ((it << 1) & 0x1f) : 0;
    if (it) { a64_movz(e, T1, it, 0); a64_str_u(e, SZ_W, T1, STATE, OFF(itstate)); }
    a64_movz(e, T1, reason, 0);
    a64_str_u(e, SZ_W, T1, STATE, OFF(exit_reason));
    a64_mov32(e, T1, info);
    a64_str_u(e, SZ_W, T1, STATE, OFF(exit_info));
    a64_mov32(e, T1, nextkey);
    a64_str_u(e, SZ_W, T1, STATE, 60);
    a64_b(e, rel(t, t->j->exit_common));
}

/* ------------------------------------------------------------------ condition handling */
static uint32_t *cond_begin(T *t, int cond) {
    if (cond == C_AL) return NULL;
    uint32_t *s = here(t);
    a64_bcond(&t->e, cond ^ 1, 0);
    return s;
}
static void cond_end(T *t, uint32_t *s) { if (s) a64_patch_imm19(s, here(t)); }

/* ------------------------------------------------------------------ small helpers */
static inline int src_reg(T *t, int n, int tmp, uint32_t pcoff) {
    if (n != 15) return n;
    a64_mov32(&t->e, tmp, t->pc + pcoff);
    return tmp;
}
static inline uint32_t rot_imm(uint32_t v, int r) { return r ? (v >> r) | (v << (32 - r)) : v; }

/* indirect jump to the guest address in w<reg> with BXWritePC semantics (bit0 selects Thumb) */
static void branch_interwork(T *t, int reg) {
    Em *e = &t->e;
    a64_mov(e, T1, reg);
    uint32_t *tb = here(t);
    a64_tbz(e, T1, 0, 0);               /* -> ARM */
    exit_dispatch(t);                    /* Thumb: key = value (bit0 = 1) */
    a64_patch_imm14(tb, here(t));
    a64_lsri(e, T1, T1, 2);
    a64_lsli(e, T1, T1, 2);
    exit_dispatch(t);
}
/* BranchWritePC: no interworking; key keeps the current state */
static void branch_plain(T *t, int reg) {
    Em *e = &t->e;
    if (t->thumb) { a64_lsri(e, T1, reg, 1); a64_lsli(e, T1, T1, 1); em(e, 0x32000000u | (T1 << 5) | T1); /* orr w16,w16,#1 */ }
    else { a64_lsri(e, T1, reg, 2); a64_lsli(e, T1, T1, 2); }
    exit_dispatch(t);
}

/* N,Z from result register, C either kept (cmode 0) or taken from bit0 of creg (cmode 1); V kept. */
static void nz_c_keepv(T *t, int res, int cmode, int creg) {
    Em *e = &t->e;
    a64_mrs_nzcv(e, T0);
    a64_ands(e, WZR, res, res, SH_LSL, 0);
    a64_mrs_nzcv(e, T1);
    /* T0 holds only NZCV (bits 31:28) and ANDS left C=V=0: copy the low bits across (BFXIL) */
    a64_bfm(e, T1, T0, 0, cmode == 0 ? 29 : 28);       /* old C,V, or old V only */
    if (cmode == 1) a64_orr(e, T1, T1, creg, SH_LSL, 29);
    a64_msr_nzcv(e, T1);
}
/* N,Z set from a 64-bit value in x<res>; C,V kept */
static void nz64_keep_cv(T *t, int res) {
    Em *e = &t->e;
    a64_mrs_nzcv(e, T0);
    em(e, 0xEA000000u | (res << 16) | (res << 5) | 31);       /* ands xzr,xres,xres : N,Z set, C=V=0 */
    a64_mrs_nzcv(e, T1);
    a64_bfm(e, T1, T0, 0, 29);                                /* old C,V */
    a64_msr_nzcv(e, T1);
}

/* ------------------------------------------------------------------ operand 2 */
typedef struct { int reg; int ck; int creg; uint32_t cconst; } Op2;   /* ck: 0 none, 1 in creg bit0, 2 const */

/* shift Rm by an immediate (ARM encoding semantics) into TB; produce carry-out info when want_c */
static void shift_imm(T *t, int rm, int type, int imm5, int want_c, Op2 *o) {
    Em *e = &t->e;
    o->ck = 0; o->creg = TC;
    switch (type) {
    case SH_LSL:
        if (imm5 == 0) { o->reg = rm; return; }
        a64_lsli(e, TB, rm, imm5);
        if (want_c) { a64_ubfm(e, TC, rm, 32 - imm5, 32 - imm5); o->ck = 1; }
        o->reg = TB; return;
    case SH_LSR:
        if (imm5 == 0) { o->reg = WZR; if (want_c) { a64_lsri(e, TC, rm, 31); o->ck = 1; } return; }
        a64_lsri(e, TB, rm, imm5);
        if (want_c) { a64_ubfm(e, TC, rm, imm5 - 1, imm5 - 1); o->ck = 1; }
        o->reg = TB; return;
    case SH_ASR:
        if (imm5 == 0) { a64_asri(e, TB, rm, 31); if (want_c) { a64_lsri(e, TC, rm, 31); o->ck = 1; } o->reg = TB; return; }
        a64_asri(e, TB, rm, imm5);
        if (want_c) { a64_ubfm(e, TC, rm, imm5 - 1, imm5 - 1); o->ck = 1; }
        o->reg = TB; return;
    default:
        if (imm5 == 0) {            /* RRX */
            a64_cset(e, T1, C_CS);
            a64_extr(e, TB, T1, rm, 1);
            if (want_c) { a64_ubfm(e, TC, rm, 0, 0); o->ck = 1; }
            o->reg = TB; return;
        }
        a64_rori(e, TB, rm, imm5);
        if (want_c) { a64_lsri(e, TC, TB, 31); o->ck = 1; }
        o->reg = TB; return;
    }
}

/* register-specified shift. Flags are preserved. Carry-out not supported (returns 0 if want_c). */
static int shift_reg(T *t, int rm, int type, int rs, Op2 *o) {
    Em *e = &t->e;
    o->ck = 0; o->creg = TC;
    a64_mrs_nzcv(e, T0);
    a64_uxtb(e, T1, rs);
    a64_cmpi(e, T1, 32);
    switch (type) {
    case SH_LSL: a64_lslv(e, TB, rm, T1); a64_csel(e, TB, WZR, TB, C_CS); break;
    case SH_LSR: a64_lsrv(e, TB, rm, T1); a64_csel(e, TB, WZR, TB, C_CS); break;
    case SH_ASR: a64_asrv(e, TB, rm, T1); a64_asri(e, TC, rm, 31); a64_csel(e, TB, TC, TB, C_CS); break;
    default: a64_rorv(e, TB, rm, T1); break;
    }
    a64_msr_nzcv(e, T0);
    o->reg = TB;
    return 1;
}

/* register-specified shift with carry-out. C is unchanged when the amount (low byte of Rs) is 0.
 * Result in TB, carry bit in TC; NZCV is restored to its entry value. */
static void shift_reg_c(T *t, int rm, int type, int rs, Op2 *o) {
    Em *e = &t->e;
    a64_mrs_nzcv(e, T0);
    a64_uxtb(e, T1, rs);
    if (type != SH_ROR) {
        a64_mov32(e, T2, 40);
        a64_sub(e, WZR, T1, T2, SH_LSL, 0, 1);
        a64_csel(e, T1, T1, T2, C_LS);                          /* clamp: anything >= 33 behaves like 40 */
    }
    switch (type) {
    case SH_LSL:
        em(e, 0x9AC02000u | (T1 << 16) | (rm << 5) | TB);                           /* lslv xTB, xRm, xT1 */
        em(e, 0xD3400000u | (32 << 16) | (32 << 10) | (TB << 5) | TC);              /* ubfx xTC, xTB, #32, #1 */
        a64_mov(e, TB, TB);
        break;
    case SH_LSR:
        a64_lslix(e, TB, rm, 32);
        em(e, 0x9AC02400u | (T1 << 16) | (TB << 5) | TB);                           /* lsrv */
        em(e, 0xD3400000u | (31 << 16) | (31 << 10) | (TB << 5) | TC);              /* ubfx xTC, xTB, #31, #1 */
        a64_lsrix(e, TB, TB, 32);
        break;
    case SH_ASR:
        em(e, 0x93407C00u | (rm << 5) | TB);                                        /* sxtw xTB, wRm */
        a64_lslix(e, TB, TB, 32);
        em(e, 0x9AC02800u | (T1 << 16) | (TB << 5) | TB);                           /* asrv */
        em(e, 0xD3400000u | (31 << 16) | (31 << 10) | (TB << 5) | TC);
        a64_lsrix(e, TB, TB, 32);
        break;
    default:
        a64_rorv(e, TB, rm, T1);
        a64_lsri(e, TC, TB, 31);
        break;
    }
    a64_ubfm(e, T2, T0, 29, 29);                                                    /* old C */
    a64_cmpi(e, T1, 0);
    a64_csel(e, TC, T2, TC, C_EQ);                                                  /* amount 0 -> C unchanged */
    a64_msr_nzcv(e, T0);
    o->reg = TB; o->ck = 1; o->creg = TC;
}

/* ------------------------------------------------------------------ data processing core */
enum { OP_AND, OP_EOR, OP_SUB, OP_RSB, OP_ADD, OP_ADC, OP_SBC, OP_RSC, OP_TST, OP_TEQ, OP_CMP, OP_CMN, OP_ORR, OP_MOV, OP_BIC, OP_MVN, OP_ORN };
typedef struct { int op, S, rn, rd, kind; uint32_t imm; int imm_c; int rm, type, imm5, rs; } DP;   /* kind 0 imm, 1 reg+imm shift, 2 reg+reg shift */

static int dp_core(T *t, const DP *p) {
    Em *e = &t->e;
    int op = p->op, S = p->S, rn = p->rn, rd = p->rd;
    int logical = (op == OP_AND || op == OP_EOR || op == OP_TST || op == OP_TEQ || op == OP_ORR || op == OP_MOV || op == OP_BIC || op == OP_MVN || op == OP_ORN);
    int testop = (op >= OP_TST && op <= OP_CMN);
    int movlike = (op == OP_MOV || op == OP_MVN);
    int want_c = S && logical;
    int regshift = p->kind == 2;
    int pco = t->thumb ? 4 : (regshift ? 12 : 8);
    Op2 o = { 0 };
    uint32_t imm = p->imm; int use_imm = (p->kind == 0);
    uint8_t lv = t->live;
    int cneed = want_c && (lv & FC);                        /* shifter carry-out is observed later */
    int nz_only = want_c && !(lv & (FC | FV)) && (lv & (FN | FZ));

    if (!testop && rd == 15 && S) return 0;
    if (testop && !(lv & FALL)) return 1;                   /* compare/test whose flags are never read: no code */
    if (!use_imm) {
        int rmh = src_reg(t, p->rm, TD, pco);
        if (regshift) {
            if (p->rs == 15 || p->rm == 15) return 0;
            if (cneed) shift_reg_c(t, rmh, p->type, p->rs, &o); else shift_reg(t, rmh, p->type, p->rs, &o);
        } else shift_imm(t, rmh, p->type, p->imm5, cneed, &o);
    }
    int a = 0;
    if (!movlike) a = src_reg(t, rn, TD, pco);
    int dst = (rd == 15 || testop) ? TR : rd;

    if (use_imm && !logical) {
        int ok = 0, sh = 0; uint32_t v = 0;
        if (imm < 4096) { ok = 1; v = imm; }
        else if (!(imm & 0xfff) && (imm >> 12) < 4096) { ok = 1; sh = 1; v = imm >> 12; }
        if (ok) {
            switch (op) {
            case OP_ADD: a64_addi(e, dst, a, v, sh, S); goto done;
            case OP_SUB: a64_subi(e, dst, a, v, sh, S); goto done;
            case OP_CMP: a64_subi(e, WZR, a, v, sh, 1); goto done;
            case OP_CMN: a64_addi(e, WZR, a, v, sh, 1); goto done;
            default: break;
            }
        }
    }
    int flags_done = 0;
    if (use_imm) {
        o.ck = 0;
        if (cneed && p->imm_c) { o.ck = 2; o.cconst = imm >> 31; }
        uint32_t f;
        if (op == OP_MOV) { a64_mov32(e, dst, imm); goto flags; }
        if (op == OP_MVN) { a64_mov32(e, dst, ~imm); goto flags; }
        if ((op == OP_AND || op == OP_TST) && a64_bitmask32(imm, &f)) {
            if (nz_only) { a64_ands_imm(e, testop ? WZR : dst, a, f); flags_done = 1; } else a64_and_imm(e, dst, a, f);
            goto flags;
        }
        if (op == OP_BIC && a64_bitmask32(~imm, &f)) {
            if (nz_only) { a64_ands_imm(e, dst, a, f); flags_done = 1; } else a64_and_imm(e, dst, a, f);
            goto flags;
        }
        if ((op == OP_ORR) && a64_bitmask32(imm, &f)) { a64_orr_imm(e, dst, a, f); goto flags; }
        if ((op == OP_EOR || op == OP_TEQ) && a64_bitmask32(imm, &f)) { a64_eor_imm(e, dst, a, f); goto flags; }
        a64_mov32(e, TB, imm);
        o.reg = TB;
    }
    {
    int m = o.reg;
    switch (op) {
    case OP_AND: case OP_TST: if (nz_only) { a64_ands(e, testop ? WZR : dst, a, m, SH_LSL, 0); flags_done = 1; } else a64_and(e, dst, a, m, SH_LSL, 0); break;
    case OP_EOR: case OP_TEQ: a64_eor(e, dst, a, m, SH_LSL, 0); break;
    case OP_ORR: a64_orr(e, dst, a, m, SH_LSL, 0); break;
    case OP_BIC: if (nz_only) { a64_bics(e, dst, a, m, SH_LSL, 0); flags_done = 1; } else a64_bic(e, dst, a, m, SH_LSL, 0); break;
    case OP_ORN: a64_orn(e, dst, a, m, SH_LSL, 0); break;
    case OP_MOV: a64_orr(e, dst, WZR, m, SH_LSL, 0); break;
    case OP_MVN: a64_orn(e, dst, WZR, m, SH_LSL, 0); break;
    case OP_SUB: a64_sub(e, dst, a, m, SH_LSL, 0, S); break;
    case OP_RSB: a64_sub(e, dst, m, a, SH_LSL, 0, S); break;
    case OP_ADD: a64_add(e, dst, a, m, SH_LSL, 0, S); break;
    case OP_ADC: a64_adc(e, dst, a, m, S); break;
    case OP_SBC: a64_sbc(e, dst, a, m, S); break;
    case OP_RSC: a64_sbc(e, dst, m, a, S); break;
    case OP_CMP: a64_sub(e, WZR, a, m, SH_LSL, 0, 1); break;
    case OP_CMN: a64_add(e, WZR, a, m, SH_LSL, 0, 1); break;
    }
    }
flags:
    if (want_c && !flags_done && (lv & FALL)) {
        if (!(lv & (FC | FV))) a64_ands(e, WZR, dst, dst, SH_LSL, 0);                  /* only N,Z observed: C,V may be clobbered */
        else if (!(lv & FC)) nz_c_keepv(t, dst, 0, 0);                                   /* V observed, C not */
        else if (o.ck == 1) nz_c_keepv(t, dst, 1, o.creg);
        else if (o.ck == 2) { a64_movz(e, TC, o.cconst, 0); nz_c_keepv(t, dst, 1, TC); }
        else nz_c_keepv(t, dst, 0, 0);
    }
done:
    if (rd == 15 && !testop) { if (t->thumb) branch_plain(t, TR); else branch_interwork(t, TR); t->ended = 1; }
    return 1;
}

static int dp_arm(T *t, uint32_t insn) {
    int I = (insn >> 25) & 1;
    DP d = { 0 };
    d.op = (insn >> 21) & 15; d.S = (insn >> 20) & 1; d.rn = (insn >> 16) & 15; d.rd = (insn >> 12) & 15;
    if (I) { d.kind = 0; d.imm = rot_imm(insn & 0xff, ((insn >> 8) & 15) * 2); d.imm_c = ((insn >> 8) & 15) != 0; }
    else {
        d.rm = insn & 15; d.type = (insn >> 5) & 3;
        if (insn & 0x10) { d.kind = 2; d.rs = (insn >> 8) & 15; } else { d.kind = 1; d.imm5 = (insn >> 7) & 31; }
    }
    return dp_core(t, &d);
}

/* ------------------------------------------------------------------ loads / stores core */
typedef struct { int L, sz, sgn, rt, rn, P, U, W, regoff; uint32_t imm; int rm, type, imm5; uint32_t litbase; } LS;
static void acc_u(T *t, int L, int sz, int sgn, int rt, int rn, uint32_t off) {
    Em *e = &t->e;
    if (L) { if (sgn) a64_ldrs_u(e, sz, rt, rn, off); else a64_ldr_u(e, sz, rt, rn, off); } else a64_str_u(e, sz, rt, rn, off);
}
static void acc_s(T *t, int L, int sz, int sgn, int rt, int rn, int off) {
    Em *e = &t->e;
    if (L) { if (sgn) a64_ldurs(e, sz, rt, rn, off); else a64_ldur(e, sz, rt, rn, off); } else a64_stur(e, sz, rt, rn, off);
}

static int ldst_core(T *t, const LS *p) {
    Em *e = &t->e;
    int rn = p->rn, rt = p->rt, P = p->P, U = p->U, L = p->L, sz = p->sz, sgn = p->sgn;
    int wback = !P || p->W;
    if (wback && (rn == 15 || rn == rt)) return 0;
    int val = rt, pcval = 0;
    if (rt == 15) {
        if (L && sz != SZ_W) return 0;
        if (!L) { if (t->thumb) return 0; pcval = 1; }
        val = TR;
    }
    if (pcval) a64_mov32(e, TR, t->pc + 8);

    if (!p->regoff && P && !p->W && rn != 15) {
        uint32_t imm = p->imm;
        if (U && (imm % (1u << sz)) == 0 && (imm >> sz) < 4096) acc_u(t, L, sz, sgn, val, rn, imm);
        else if (!U && imm <= 256) acc_s(t, L, sz, sgn, val, rn, -(int)imm);
        else if (U && imm < 256) acc_s(t, L, sz, sgn, val, rn, (int)imm);
        else {
            if (U) a64_addi(e, T0, rn, imm, 0, 0); else a64_subi(e, T0, rn, imm, 0, 0);
            acc_u(t, L, sz, sgn, val, T0, 0);
        }
        if (L && rt == 15) { branch_interwork(t, TR); t->ended = 1; }
        return 1;
    }
    int bh = rn;
    if (rn == 15 && !p->regoff && P && !p->W) {        /* literal: the address (not the value, JITs patch it) is constant */
        a64_mov32(e, T0, U ? p->litbase + p->imm : p->litbase - p->imm);
        acc_u(t, L, sz, sgn, val, T0, 0);
        if (L && rt == 15) { branch_interwork(t, TR); t->ended = 1; }
        return 1;
    }
    if (rn == 15) { a64_mov32(e, TD, p->litbase); bh = TD; }
    if (!p->regoff) {
        uint32_t imm = p->imm;
        if (imm > 4095) { a64_mov32(e, T1, imm); if (U) a64_add(e, T0, bh, T1, SH_LSL, 0, 0); else a64_sub(e, T0, bh, T1, SH_LSL, 0, 0); }
        else if (U) a64_addi(e, T0, bh, imm, 0, 0); else a64_subi(e, T0, bh, imm, 0, 0);
    } else {
        int rm = p->rm;
        if (rm == 15) return 0;
        int mreg = rm, sh = SH_LSL, amt = 0;
        if (p->type == SH_LSL) amt = p->imm5;
        else if (p->type == SH_LSR && p->imm5) { sh = SH_LSR; amt = p->imm5; }
        else if (p->type == SH_ASR && p->imm5) { sh = SH_ASR; amt = p->imm5; }
        else { Op2 o; shift_imm(t, rm, p->type, p->imm5, 0, &o); mreg = o.reg; }
        if (U) a64_add(e, T0, bh, mreg, sh, amt, 0); else a64_sub(e, T0, bh, mreg, sh, amt, 0);
    }
    int ar = P ? T0 : bh;
    acc_u(t, L, sz, sgn, val, ar, 0);
    if (wback) a64_mov(e, rn, T0);
    if (L && rt == 15) { branch_interwork(t, TR); t->ended = 1; }
    return 1;
}

/* LDRD/STRD. imm used when rm < 0 */
static int ldrd_core(T *t, int L, int rt, int rt2, int rn, int P, int U, int W, uint32_t imm, int rm, uint32_t litbase) {
    Em *e = &t->e;
    int wback = !P || W;
    if (rt == 15 || rt2 == 15) return 0;          /* rt == rt2 is fine for STRD (glibc memset uses it) */
    if (wback && (rn == 15 || rn == rt || rn == rt2)) return 0;
    if (L && rt == rt2) return 0;
    int bh = rn;
    if (rn == 15) { a64_mov32(e, TD, litbase); bh = TD; }
    if (rm < 0) { if (U) a64_addi(e, T0, bh, imm, 0, 0); else a64_subi(e, T0, bh, imm, 0, 0); }
    else { if (U) a64_add(e, T0, bh, rm, SH_LSL, 0, 0); else a64_sub(e, T0, bh, rm, SH_LSL, 0, 0); }
    int ar = P ? T0 : bh;
    if (ar != T0 && wback) { a64_movx(e, T1, ar); ar = T1; }          /* keep the address if Rn is rewritten */
    int d = L && rt == rn ? TC : rt, d2 = L && rt2 == rn ? TC : rt2;       /* as in LDM */
    if (rt2 == rt + 1) { if (L) a64_ldp(e, d, d2, ar, 0); else a64_stp(e, rt, rt2, ar, 0); }
    else { acc_u(t, L, SZ_W, 0, d, ar, 0); acc_u(t, L, SZ_W, 0, d2, ar, 4); }
    if (d != rt || d2 != rt2) a64_mov(e, rn, TC);
    if (wback) a64_mov(e, rn, T0);
    return 1;
}

/* MRC/MCR p15: the thread ID registers and the CP15 barriers (ARM encoding; Thumb passes the equivalent word) */
static int sysreg_core(T *t, uint32_t insn) {
    Em *e = &t->e;
    int crn = (insn >> 16) & 15, rt = (insn >> 12) & 15, opc2 = (insn >> 5) & 7, crm = insn & 15;
    if ((insn & 0x0ff00fff) == 0x0c500f1e) {                        /* MRRC CNTVCT: the host's counter, as on a phone */
        int rt2 = crn;
        if (rt == 15 || rt2 == 15 || rt == rt2) return 0;
        a64_mrs_cntvct(e, T1);
        a64_mov(e, rt, T1);
        a64_lsrix(e, rt2, T1, 32);
        return 1;
    }
    if ((insn & 0x0fe00f10) == 0x0e000f10 && rt != 15) {
        if (insn & 0x00100000) {                                    /* MRC */
            if (crn == 14 && crm == 0 && opc2 == 0) { a64_mrs_cntfrq(e, rt); return 1; }
            if (crn != 13 || crm != 0 || (opc2 != 2 && opc2 != 3)) return 0;
            a64_ldr_u(e, SZ_W, rt, STATE, opc2 == 2 ? OFF(tpidrurw) : OFF(tpidruro)); return 1;
        }
        if (crn == 13 && crm == 0 && opc2 == 2) { a64_str_u(e, SZ_W, rt, STATE, OFF(tpidrurw)); return 1; }
        if (crn == 7 && ((crm == 10 && (opc2 == 5 || opc2 == 4)) || (crm == 5 && opc2 == 4))) { a64_dmb_ish(e); return 1; }
    }
    return 0;
}

static int ldst_wb_arm(T *t, uint32_t insn) {
    int I = (insn >> 25) & 1;
    if (I && (insn & 0x10)) return 0;
    LS s = { 0 };
    s.P = (insn >> 24) & 1; s.U = (insn >> 23) & 1; s.sz = ((insn >> 22) & 1) ? SZ_B : SZ_W; s.W = (insn >> 21) & 1; s.L = (insn >> 20) & 1;
    s.rn = (insn >> 16) & 15; s.rt = (insn >> 12) & 15; s.litbase = t->pc + 8;
    if (!s.P && s.W) s.W = 0;                         /* LDRT/STRT: normal access */
    if (I) { s.regoff = 1; s.rm = insn & 15; s.type = (insn >> 5) & 3; s.imm5 = (insn >> 7) & 31; }
    else s.imm = insn & 0xfff;
    return ldst_core(t, &s);
}

static int ldst_extra_arm(T *t, uint32_t insn) {
    int P = (insn >> 24) & 1, U = (insn >> 23) & 1, Ib = (insn >> 22) & 1, W = (insn >> 21) & 1, L = (insn >> 20) & 1;
    int rn = (insn >> 16) & 15, rt = (insn >> 12) & 15, S = (insn >> 6) & 1, H = (insn >> 5) & 1;
    if (!P && W) return 0;
    uint32_t imm = ((insn >> 4) & 0xf0) | (insn & 15);
    int rm = insn & 15;
    if (!Ib && rm == 15) return 0;
    if ((!L && S) ) {                                   /* LDRD / STRD */
        if (H && !S) return 0;
        int isst = H;                                   /* S=1,H=0: LDRD ; S=1,H=1: STRD */
        if ((rt & 1) || rt == 14) return 0;
        return ldrd_core(t, !isst, rt, rt + 1, rn, P, U, W, imm, Ib ? -1 : rm, t->pc + 8);
    }
    LS s = { 0 };
    s.P = P; s.U = U; s.W = W; s.L = L; s.rn = rn; s.rt = rt; s.litbase = t->pc + 8;
    if (!L) { if (!(!S && H)) return 0; s.sz = SZ_H; }
    else { if (!S && H) s.sz = SZ_H; else if (S && !H) { s.sz = SZ_B; s.sgn = 1; } else if (S && H) { s.sz = SZ_H; s.sgn = 1; } else return 0; }
    if (rt == 15) return 0;
    if (Ib) s.imm = imm; else { s.regoff = 1; s.rm = rm; s.type = SH_LSL; s.imm5 = 0; }
    return ldst_core(t, &s);
}

/* LDM / STM */
static int ldstm_core(T *t, int L, int P, int U, int W, int rn, uint32_t list) {
    Em *e = &t->e;
    if (rn == 15 || !list) return 0;
    int n = __builtin_popcount(list);
    int pc_in = (list >> 15) & 1;
    if (!L && pc_in && t->thumb) return 0;
    int32_t delta;
    if (U) delta = P ? 4 : 0; else delta = P ? -4 * n : -4 * n + 4;
    if (delta > 0) a64_addi(e, T0, rn, delta, 0, 0);
    else if (delta < 0) a64_subi(e, T0, rn, -delta, 0, 0);
    else a64_mov(e, T0, rn);
    int off = 0;
    uint32_t regs = list & 0x7fff;
    int base_in = L && ((list >> rn) & 1);      /* a fault must leave the base as it was: load it into TC first */
    while (regs) {
        int r = __builtin_ctz(regs);
        regs &= regs - 1;
        int d = base_in && r == rn ? TC : r;
        if (regs && __builtin_ctz(regs) == r + 1) {
            int r2 = r + 1; regs &= regs - 1;
            int d2 = base_in && r2 == rn ? TC : r2;
            if (L) a64_ldp(e, d, d2, T0, off); else a64_stp(e, r, r2, T0, off);
            off += 8;
        } else {
            if (L) a64_ldr_u(e, SZ_W, d, T0, off); else a64_str_u(e, SZ_W, r, T0, off);
            off += 4;
        }
    }
    if (pc_in) {
        if (L) a64_ldr_u(e, SZ_W, TR, T0, off);
        else { a64_mov32(e, TR, t->pc + 8); a64_str_u(e, SZ_W, TR, T0, off); }
    }
    if (base_in) a64_mov(e, rn, TC);
    if (W && !base_in) {
        if (U) a64_addi(e, rn, rn, 4 * n, 0, 0); else a64_subi(e, rn, rn, 4 * n, 0, 0);
    }
    if (L && pc_in) { branch_interwork(t, TR); t->ended = 1; }
    return 1;
}
static int ldstm_arm(T *t, uint32_t insn) {
    if ((insn >> 22) & 1) return 0;
    return ldstm_core(t, (insn >> 20) & 1, (insn >> 24) & 1, (insn >> 23) & 1, (insn >> 21) & 1, (insn >> 16) & 15, insn & 0xffff);
}

/* exclusives: kind = ARM bits 23:20 (8 STREX 9 LDREX 10 STREXD 11 LDREXD 12 STREXB 13 LDREXB 14 STREXH 15 LDREXH)
 * ord = ARM bits 9:8: EXCL_PLAIN, EXCL_ACQREL (ARMv8 LDAEX/STLEX) or ORDERED (ARMv8 LDA/STL, not exclusive) */
enum { ORDERED = 0, EXCL_ACQREL = 2, EXCL_PLAIN = 3 };
static int excl_core(T *t, int kind, int rn, int rd, int rt, uint32_t off, int ord) {
    Em *e = &t->e;
    if (rn == 15 || ord == 1) return 0;
    int ar = rn;
    if (off) { a64_addi(e, T0, rn, off, 0, 0); ar = T0; }
    int sz = (kind & ~1) == 12 ? SZ_B : (kind & ~1) == 14 ? SZ_H : SZ_W;
    switch (kind) {
    case 9: case 13: case 15:
        if (rd == 15) return 0;
        if (ord == ORDERED) a64_ldar(e, sz, rd, ar);
        else if (ord == EXCL_ACQREL) a64_ldaxr(e, sz, rd, ar);
        else a64_ldxr(e, sz, rd, ar);
        return 1;
    case 11:                                                                                    /* rd,rt = Rt,Rt2 */
        if (rd == 15 || rt == 15 || rd == rt || ord == ORDERED) return 0;
        if (ord == EXCL_ACQREL) a64_ldaxp(e, rd, rt, ar); else a64_ldxp(e, rd, rt, ar);
        return 1;
    case 8: case 12: case 14:                                                                   /* rd = status, rt = value */
        if (ord == ORDERED) {
            if (rt == 15) return 0;
            a64_stlr(e, sz, rt, ar);
            return 1;
        }
        if (rd == 15 || rt == 15 || rd == rt || rd == rn) return 0;
        if (ord == EXCL_ACQREL) a64_stlxr(e, sz, rd, rt, ar); else a64_stxr(e, sz, rd, rt, ar);
        return 1;
    }
    return 0;
}
static int strexd_core(T *t, int rn, int rd, int rt, int rt2, int ord) {
    if (rn == 15 || rd == 15 || rt == 15 || rt2 == 15 || rd == rt || rd == rt2 || rd == rn) return 0;
    if (ord == EXCL_ACQREL) a64_stlxp(&t->e, rd, rt, rt2, rn); else a64_stxp(&t->e, rd, rt, rt2, rn);
    return 1;
}
static int swp_core(T *t, int byte, int rn, int rt, int rm);
static int excl_arm(T *t, uint32_t insn) {
    int rn = (insn >> 16) & 15, rd = (insn >> 12) & 15, rt = insn & 15;
    int op = (insn >> 20) & 15;
    int ord = (insn >> 8) & 3;
    if (op >= 8 && (insn & 0x00000c00) != 0x00000c00) return 0;
    if (op == 11) { if ((rd & 1) || rd == 14 || ord == ORDERED) return 0; return excl_core(t, 11, rn, rd, rd + 1, 0, ord); }
    if (op == 10) { if ((rt & 1) || rt == 14 || ord == ORDERED || ord == 1) return 0; return strexd_core(t, rn, rd, rt, rt + 1, ord); }
    if (op >= 8) return excl_core(t, op, rn, rd, rt, 0, ord);
    if ((op == 0 || op == 4) && (insn & 0x00000f00) == 0) return swp_core(t, op == 4, rn, rd, rt);
    return 0;
}

/* ------------------------------------------------------------------ multiply / media cores */
static void mul_flags(T *t, int res) {
    uint8_t lv = t->live;
    if (!(lv & FALL)) return;
    if (!(lv & (FC | FV))) a64_ands(&t->e, WZR, res, res, SH_LSL, 0); else nz_c_keepv(t, res, 0, 0);
}
/* op: 0 MUL 1 MLA 3 MLS 4 UMULL 5 UMLAL 6 SMULL 7 SMLAL ; for long forms rd = RdHi, ra = RdLo */
static int mul_core(T *t, int op, int S, int rd, int ra, int rs, int rm) {
    Em *e = &t->e;
    if (rd == 15 || rs == 15 || rm == 15) return 0;
    switch (op) {
    case 0: a64_madd(e, rd, rm, rs, WZR); if (S) mul_flags(t, rd); return 1;
    case 1: if (ra == 15) return 0; a64_madd(e, rd, rm, rs, ra); if (S) mul_flags(t, rd); return 1;
    case 2: {                                                                                           /* UMAAL */
        if (S || ra == 15 || rd == ra) return 0;
        a64_umaddl(e, T1, rm, rs, ra); a64_addx(e, T1, T1, rd);
        a64_mov(e, ra, T1); a64_lsrix(e, T2, T1, 32); a64_mov(e, rd, T2);
        return 1;
    }
    case 3: if (ra == 15 || S) return 0; a64_msub(e, rd, rm, rs, ra); return 1;
    case 4: case 5: case 6: case 7: {
        int rdhi = rd, rdlo = ra;
        if (rdhi == 15 || rdlo == 15 || rdhi == rdlo) return 0;
        int sgn = (op >> 1) & 1, acc = op & 1;
        if (acc) { a64_lslix(e, T0, rdhi, 32); a64_orrx(e, T0, T0, rdlo, SH_LSL, 0); }
        if (sgn) a64_smaddl(e, T1, rm, rs, acc ? T0 : XZR); else a64_umaddl(e, T1, rm, rs, acc ? T0 : XZR);
        a64_mov(e, rdlo, T1);
        a64_lsrix(e, T2, T1, 32);
        a64_mov(e, rdhi, T2);
        if (S && (t->live & FALL)) nz64_keep_cv(t, T1);
        return 1;
    }
    }
    return 0;
}
static int mul_arm(T *t, uint32_t insn) {
    return mul_core(t, (insn >> 21) & 7, (insn >> 20) & 1, (insn >> 16) & 15, (insn >> 12) & 15, (insn >> 8) & 15, insn & 15);
}
static int bfx_core(T *t, int sgn, int rd, int rn, int lsb, int w) {
    if (rd == 15 || rn == 15 || lsb + w > 32) return 0;
    if (sgn) a64_sbfm(&t->e, rd, rn, lsb, lsb + w - 1); else a64_ubfm(&t->e, rd, rn, lsb, lsb + w - 1);
    return 1;
}
static int bfi_core(T *t, int rd, int rn, int lsb, int w) {
    if (rd == 15 || lsb + w > 32) return 0;
    a64_bfm(&t->e, rd, rn == 15 ? WZR : rn, (32 - lsb) & 31, w - 1);
    return 1;
}
static int div_core(T *t, int uns, int rd, int rn, int rm) {
    if (rd == 15 || rn == 15 || rm == 15) return 0;
    if (uns) a64_udiv(&t->e, rd, rn, rm); else a64_sdiv(&t->e, rd, rn, rm);
    return 1;
}
/* kind: 0 REV 1 REV16 2 REVSH 3 RBIT */
static int rev_core(T *t, int kind, int rd, int rm) {
    Em *e = &t->e;
    if (rd == 15 || rm == 15) return 0;
    switch (kind) {
    case 0: a64_rev(e, rd, rm); break;
    case 1: a64_rev16(e, rd, rm); break;
    case 2: a64_rev16(e, TD, rm); a64_sxth(e, rd, TD); break;
    default: a64_rbit(e, rd, rm); break;
    }
    return 1;
}
/* kind: 0 SXTB 1 SXTH 2 UXTB 3 UXTH ; rn==15: plain extend, else extend-and-add */
static int ext_core(T *t, int kind, int rd, int rm, int rot, int rn) {
    Em *e = &t->e;
    if (rd == 15 || rm == 15) return 0;
    int srcr = rm;
    if (rot) { a64_rori(e, TC, rm, rot); srcr = TC; }
    int dst = rn == 15 ? rd : TD;
    switch (kind) {
    case 0: a64_sxtb(e, dst, srcr); break;
    case 1: a64_sxth(e, dst, srcr); break;
    case 2: a64_uxtb(e, dst, srcr); break;
    default: a64_uxth(e, dst, srcr); break;
    }
    if (rn != 15) a64_add(e, rd, rn, dst, SH_LSL, 0, 0);
    return 1;
}

#include "dsp.inc"
#include "gaps.inc"
#include "vfp.inc"
#include "neon.inc"

static int misc_arm(T *t, uint32_t insn, int *handled_end) {
    if ((insn & 0x0f900df0) == 0x01000040)                                /* CRC32 / CRC32C */
        return crc_core(t, (insn >> 21) & 3, (insn >> 9) & 1, (insn >> 12) & 15, (insn >> 16) & 15, insn & 15);
    Em *e = &t->e;
    int rd = (insn >> 12) & 15, rm = insn & 15;
    (void)handled_end;
    uint32_t top = insn & 0x0ff000f0;
    {
        int rdh = (insn >> 16) & 15, rs = (insn >> 8) & 15, x = (insn >> 5) & 1, y = (insn >> 6) & 1;
        if ((insn & 0x0ff00090) == 0x01600080) return smulxy_core(t, rdh, -1, rm, x, rs, y);            /* SMULxy */
        if ((insn & 0x0ff00090) == 0x01000080) return smulxy_core(t, rdh, rd, rm, x, rs, y);           /* SMLAxy */
        if ((insn & 0x0ff000b0) == 0x012000a0) return smulwy_core(t, rdh, -1, rm, rs, y);              /* SMULWy */
        if ((insn & 0x0ff000b0) == 0x01200080) return smulwy_core(t, rdh, rd, rm, rs, y);              /* SMLAWy */
        if ((insn & 0x0ff00090) == 0x01400080) return smlalxy_core(t, rd, rdh, rm, x, rs, y);          /* SMLALxy */
        if ((insn & 0x0f9000f0) == 0x01000050) return qadd_core(t, (insn >> 21) & 3, rd, rm, rdh);     /* QADD/QSUB/QDADD/QDSUB */
    }
    if ((insn & 0x0fff0fff) == 0x010f0000) return mrs_core(t, rd);                                   /* MRS Rd, APSR */
    if ((insn & 0x0fb0fff0) == 0x0120f000) return msr_core(t, (insn >> 18) & 3, rm);                  /* MSR APSR_<f>, Rn */
    if (top == 0x01200010) { if (rm == 15) return 0; branch_interwork(t, rm); t->ended = 1; return 1; }
    if (top == 0x01200030) {
        if (rm == 15) return 0;
        a64_mov(e, TR, rm); a64_mov32(e, 14, t->pc + 4);
        branch_interwork(t, TR); t->ended = 1; return 1;
    }
    if (top == 0x01600010) { if (rd == 15 || rm == 15) return 0; a64_clz(e, rd, rm); return 1; }
    return 0;
}

static int gaps_arm(T *t, uint32_t insn);
static int media_arm(T *t, uint32_t insn) {
    int rd = (insn >> 12) & 15, rm = insn & 15, rn = (insn >> 16) & 15;
    { int g = gaps_arm(t, insn); if (g != 2) return g; }
    if ((insn & 0x0fe00070) == 0x07e00050 || (insn & 0x0fe00070) == 0x07a00050)
        return bfx_core(t, ((insn >> 22) & 1) == 0, rd, rm, (insn >> 7) & 31, ((insn >> 16) & 31) + 1);
    if ((insn & 0x0fe00070) == 0x07c00010) {
        int lsb = (insn >> 7) & 31, msb = (insn >> 16) & 31;
        if (msb < lsb) return 0;
        return bfi_core(t, rd, rm, lsb, msb - lsb + 1);
    }
    if ((insn & 0x0ff0f0f0) == 0x0710f010 || (insn & 0x0ff0f0f0) == 0x0730f010)
        return div_core(t, (insn >> 21) & 1, (insn >> 16) & 15, insn & 15, (insn >> 8) & 15);
    if ((insn & 0x0ff0f0d0) == 0x0750f010) return smmul_core(t, 0, (insn >> 16) & 15, -1, insn & 15, (insn >> 8) & 15, (insn >> 5) & 1);        /* SMMUL */
    if ((insn & 0x0ff000d0) == 0x07500010) return smmul_core(t, 0, (insn >> 16) & 15, (insn >> 12) & 15, insn & 15, (insn >> 8) & 15, (insn >> 5) & 1); /* SMMLA */
    if ((insn & 0x0ff000d0) == 0x075000d0) return smmul_core(t, 1, (insn >> 16) & 15, (insn >> 12) & 15, insn & 15, (insn >> 8) & 15, (insn >> 5) & 1); /* SMMLS */
    if ((insn & 0x0fe00030) == 0x06a00010) return ssat_core(t, 1, rd, rm, ((insn >> 16) & 31) + 1, (insn >> 6) & 1, (insn >> 7) & 31);           /* SSAT */
    if ((insn & 0x0fe00030) == 0x06e00010) return ssat_core(t, 0, rd, rm, (insn >> 16) & 31, (insn >> 6) & 1, (insn >> 7) & 31);                 /* USAT */
    if ((insn & 0x0fff0ff0) == 0x06bf0f30) return rev_core(t, 0, rd, rm);
    if ((insn & 0x0fff0ff0) == 0x06bf0fb0) return rev_core(t, 1, rd, rm);
    if ((insn & 0x0fff0ff0) == 0x06ff0fb0) return rev_core(t, 2, rd, rm);
    if ((insn & 0x0fff0ff0) == 0x06ff0f30) return rev_core(t, 3, rd, rm);
    if ((insn & 0x0f8003f0) == 0x06800070) {
        int k = (insn >> 20) & 7, rot = ((insn >> 10) & 3) * 8;
        int kind = k == 2 ? 0 : k == 3 ? 1 : k == 6 ? 2 : k == 7 ? 3 : -1;
        if (kind < 0) return 0;
        return ext_core(t, kind, rd, rm, rot, rn);
    }
    return 0;
}

static void fpc_flush(T *t) { (void)t; }
static int tr_arm(T *t, uint32_t insn) {
    Em *e = &t->e;
    int cond = insn >> 28;
    uint32_t pc = t->pc;
    if (cond == 15 && (insn & 0xfe000000) == 0xf2000000) {       /* Advanced SIMD data processing */
        if (!neon_dp(t, insn)) { exit_reason(t, A32_EXIT_UNSUPPORTED, insn, pc | t->thumb); t->ended = 1; }
        return 1;
    }
    if (cond == 15 && (insn & 0xff100000) == 0xf4000000) {       /* Advanced SIMD load/store (bit 20 set: memory hints) */
        if (!nldst(t, insn)) { exit_reason(t, A32_EXIT_UNSUPPORTED, insn, pc | t->thumb); t->ended = 1; }
        return 1;
    }
    if (cond == 15 && (insn & 0xff000000) == 0xfe000000 && vfp_v8(t, insn)) return 1;
    if (cond == 15) {                                   /* unconditional space */
        if ((insn & 0xfe000000) == 0xfa000000) {        /* BLX imm */
            int32_t off = ((int32_t)(insn << 8) >> 6) | (((insn >> 24) & 1) << 1);
            a64_mov32(e, 14, pc + 4);
            exit_static(t, (pc + 8 + off) | 1);
            t->ended = 1; return 1;
        }
        if ((insn & 0xff000000) == 0xf5000000 || (insn & 0xff000000) == 0xf7000000) {
            if ((insn & 0xffffff00) == 0xf57ff000) {    /* barriers / clrex */
                switch ((insn >> 4) & 15) {
                case 1: a64_clrex(e); return 1;
                case 4: a64_dsb_ish(e); return 1;
                case 5: a64_dmb_ish(e); return 1;
                case 6: a64_isb(e); return 1;
                }
                goto unsupported;
            }
            a64_nop(e); return 1;                       /* PLD / PLI */
        }
        if ((insn & 0xff700000) == 0xf4500000 || (insn & 0xff700010) == 0xf6500000) { a64_nop(e); return 1; }   /* PLI */
        goto unsupported;
    unsupported:
        /* Was "return 0", which the caller ignores: the instruction did nothing (ARM-state VSEL, VMAXNM, VRINT, VCVTA...). */
        exit_reason(t, A32_EXIT_UNSUPPORTED, insn, pc | t->thumb);
        t->ended = 1;
        return 1;
    }
    uint32_t *skip = cond_begin(t, cond);
    int ok = 0;
    switch ((insn >> 25) & 7) {
    case 0:
        if ((insn & 0x90) == 0x90) {
            if ((insn & 0x60) == 0) {
                if (!(insn & (1 << 24))) ok = mul_arm(t, insn);
                else if ((insn & 0x00f00f00) == 0x00800f00 || 1) ok = excl_arm(t, insn);
            } else ok = ldst_extra_arm(t, insn);
        } else if ((insn & 0x01900000) == 0x01000000) ok = misc_arm(t, insn, NULL);
        else ok = dp_arm(t, insn);
        break;
    case 1:
        if ((insn & 0x01900000) == 0x01000000) {
            int rd = (insn >> 12) & 15;
            uint32_t v = ((insn >> 4) & 0xf000) | (insn & 0xfff);
            if ((insn & 0x01f00000) == 0x01000000 && rd != 15) { a64_mov32(e, rd, v); ok = 1; }               /* MOVW */
            else if ((insn & 0x01f00000) == 0x01400000 && rd != 15) { a64_movk(e, rd, v, 1); ok = 1; }       /* MOVT */
            else if ((insn & 0x0fb0f000) == 0x0320f000 && (insn & 0x000f0000)) { a64_mov32(e, TB, rot_imm(insn & 0xff, ((insn >> 8) & 15) * 2)); ok = msr_core(t, (insn >> 18) & 3, TB); }  /* MSR APSR, #imm */
            else if ((insn & 0x0fffffff) == 0x0320f000 || (insn & 0x0ffffff0) == 0x0320f000) { a64_nop(e); ok = 1; } /* NOP hint */
            else if ((insn & 0x0fffff00) == 0x0320f000) { a64_nop(e); ok = 1; }
        } else ok = dp_arm(t, insn);
        break;
    case 2: ok = ldst_wb_arm(t, insn); break;
    case 3:
        if (insn & 0x10) ok = media_arm(t, insn); else ok = ldst_wb_arm(t, insn);
        break;
    case 4: ok = ldstm_arm(t, insn); break;
    case 5: {
        int32_t off = (int32_t)(insn << 8) >> 6;
        if (insn & 0x01000000) a64_mov32(e, 14, pc + 4);
        exit_static(t, pc + 8 + off);
        ok = 1;
        if (cond == C_AL) t->ended = 1;
        break;
    }
    case 6: ok = vfp_arm(t, insn); break;
    case 7:
        if (insn & 0x01000000) {                         /* SVC */
            exit_reason(t, A32_EXIT_SVC, insn & 0xffffff, pc + 4);
            ok = 1; if (cond == C_AL) t->ended = 1;
        } else if (((insn >> 8) & 14) == 10) {                                        /* VFP: coprocessors 10/11 */
            ok = vfp_arm(t, insn);
        } else ok = sysreg_core(t, insn);
        break;
    }
    if (!ok) {
        cond_end(t, skip);                               /* (cond was a plain skip: emit the fault under the same condition) */
        /* re-emit under the condition: simpler to fault unconditionally if the cond held */
        uint32_t *s2 = cond_begin(t, cond);
        exit_reason(t, A32_EXIT_UNSUPPORTED, insn, pc | t->thumb);
        cond_end(t, s2);
        if (cond == C_AL) t->ended = 1;
        return 1;
    }
    cond_end(t, skip);
    if (cond != C_AL) t->ended = 0;      /* the fall-through path continues in this block */
    return 1;
}

#include "thumb.inc"
#include "flagfx.inc"

/* ------------------------------------------------------------------ block translation */
static Block *translate(Jit *j, uint32_t key, uint32_t resume_it) {
    Block *b = calloc(1, sizeof *b);
    b->key = key;
    b->code = j->cache + j->pos;
    b->gstart = key & ~1u;
    b->resume_it = resume_it;

    T t = { 0 };
    t.j = j; t.blk = b; t.e.p = b->code; t.thumb = key & 1; t.itstate = resume_it;
    uint32_t pc = key & ~1u;
    a64_nop(&t.e);                    /* kill_block() rewrites it */

    /* flag liveness: which NZCV flags are still observed after each instruction of this block */
    uint8_t live_after[MAX_INSNS + 8]; int fn = 0;
    {
        FxI fx[MAX_INSNS + 8]; uint32_t fpc = pc, fit = 0;
        Peek peek = { pc & ~0xfffu, pc, pc };
        while (!resume_it && fn < MAX_INSNS + 4 && (fn < MAX_INSNS || fit)) {
            FxI o;
            if (!fx_fetch(&peek, fpc, t.thumb, &fit, &o)) break;
            fx[fn++] = o; fpc += o.len;
            if (o.ends) break;
        }
        uint8_t lnext = FALL;
        if (fn && !fx[fn - 1].ends) lnext = fx_peek_live(&peek, fpc | t.thumb, 1);
        for (int i = fn - 1; i >= 0; i--) {
            uint8_t ex = fx[i].exit == 1 ? fx_peek_live(&peek, fx[i].target | t.thumb, 1) : fx[i].exit == 2 ? FALL : 0;
            uint8_t la = (fx[i].ends ? 0 : lnext) | ex;
            live_after[i] = la;
            lnext = (la & ~fx[i].wr) | fx[i].rd;
        }
        b->dlo = peek.lo; b->dhi = peek.hi;
    }
    if (j->profile) { a64_ldrx_u(&t.e, T2, STATE, OFF(prof[2])); a64_addix(&t.e, T2, T2, 1); a64_strx_u(&t.e, T2, STATE, OFF(prof[2])); t.prof_ovh += 3; }
    while (!t.ended && (resume_it ? t.itstate != 0 : t.insns < MAX_INSNS || t.itstate) && (j->cache + j->cap) - t.e.p > 4096) {
        t.pc = pc;
        if (j->fetch && ((pc ^ (key & ~1u)) & ~0xfffu || (t.thumb && (pc & 0xfff) == 0xffe))) {   /* leaving the first page */
            int why = j->fetch(pc);
            if (!why && t.thumb && (pc & 0xfff) == 0xffe && (*(const uint16_t *)(uintptr_t)pc >> 11) >= 0x1d) why = j->fetch(pc + 2);
            if (why) {
                /* Do not remember the refusal (the page may be mapped later): stop here and let the run loop ask again. */
                if (!t.itstate && pc != (key & ~1u)) break;
                mark_insn(&t);
                exit_reason(&t, why, 0, pc | t.thumb);
                t.ended = 1;
                if (b->dhi < pc + 4) b->dhi = pc + 4;          /* so mapping the page later drops this block */
                if (b->dlo > pc || !b->dlo) b->dlo = b->gstart;
                break;
            }
        }
#ifdef A32JIT_NO_LIVENESS
        t.live = FALL;                       /* kill-switch: disable flag-liveness optimisation */
#else
        t.live = (t.insns < (uint32_t)fn) ? live_after[t.insns] : FALL;
#endif
        mark_insn(&t);
        uint32_t len = 4;
        if (t.thumb) { tr_thumb(&t, &len); }
        else { uint32_t insn = *(const uint32_t *)(uintptr_t)pc; tr_arm(&t, insn); }
        pc += len; t.insns++;
    }
    if (!t.ended) exit_static(&t, pc | t.thumb);
    b->gend = pc;

    /* stubs */
    for (int i = 0; i < t.nex; i++) {
        if (t.ex[i].irq) {                               /* interrupt pending: leave with the branch target as next PC */
            a64_patch_imm19(t.ex[i].irq, here(&t));
            a64_mov32(&t.e, T1, t.ex[i].key);
            a64_b(&t.e, rel(&t, j->irq_exit));
        }
        if (!resume_it && t.ex[i].key == key) { link_to(b, t.ex[i].site, b); continue; }         /* itself */
        Block *tb = map_find(j, t.ex[i].key, 0);
        if (tb) { link_to(tb, t.ex[i].site, b); continue; }
        uint32_t *stub = here(&t);
        a64_mov32(&t.e, T1, t.ex[i].key);
        a64_b(&t.e, rel(&t, j->lookup_exit));
        a64_patch_b(t.ex[i].site, stub);
        pend_add(j, t.ex[i].site, b, t.ex[i].key);
    }
    b->ncode = t.e.p - b->code;
    j->pos += b->ncode;
    __builtin___clear_cache((char *)b->code, (char *)t.e.p);

    /* publish only now that the code is complete */
    all_add(j, b);
    page_add(j, b, b->gstart, b->gend);
    page_add(j, b, b->dlo, b->dhi);
    map_add(j, b);
    if (!resume_it) pend_resolve(j, b);
    j->st.blocks++; j->st.insns += t.insns;
    return b;
}

/* May the instruction at key be fetched? 0, or the A32_EXIT_* to report. */
static int fetch_check(Jit *j, uint32_t key) {
    if (!j->fetch) return 0;
    uint32_t pc = key & ~1u;
    int why = j->fetch(pc);
    if (!why && (key & 1) && (pc & 0xfff) == 0xffe && (*(const uint16_t *)(uintptr_t)pc >> 11) >= 0x1d) why = j->fetch(pc + 2);
    return why;
}

int a32jit_run(Jit *j, A32State *s) {
    if (!tl_dtab) tl_dtab = calloc(DT_SIZE, sizeof(DEnt));
    s->dtab = (uint64_t)(uintptr_t)tl_dtab;
    uint32_t key = (s->r[15] & ~1u) | (s->thumb ? 1 : 0);
    for (;;) {
        Block *b;
        uint32_t it = (key & 1) && (s->itstate & 0xf) ? s->itstate & 0xff : 0;
        if (s->irq && !it) {                 /* pending: run nothing (mid-IT, finish the IT block first) */
            s->r[15] = key & ~1u; s->thumb = key & 1;
            return s->exit_reason = A32_EXIT_IRQ;
        }
        s->itstate = 0;                      /* exits taken inside an IT block write it again */
        b = map_find(j, key, it);
        if (!b) {
            /* The embedder's lock comes first: guest mappings stay put from the permission check to the last byte read. */
            int why = 0;
            if (j->code_lock) j->code_lock();
            pthread_mutex_lock(&j->lock);
            if (!(b = map_find(j, key, it)) && !(why = fetch_check(j, key)) && !full(j)) b = translate(j, key, it);
            pthread_mutex_unlock(&j->lock);
            if (j->code_unlock) j->code_unlock();
            if (why) {
                s->r[15] = key & ~1u; s->thumb = key & 1; s->itstate = it;
                return s->exit_reason = why;
            }
            if (!b) {                                     /* code cache full */
                if (j->shared) {
                    s->r[15] = key & ~1u; s->thumb = key & 1; s->itstate = it;
                    return s->exit_reason = A32_EXIT_FULL;
                }
                a32jit_flush(j);
                s->itstate = it;
                continue;
            }
        }
        uint64_t epoch = __atomic_load_n(&j->epoch, __ATOMIC_ACQUIRE);
        if (tl_id != j->id || tl_epoch != epoch) {        /* targets of another cache or before a flush */
            if (tl_id) memset(tl_dtab, 0, DT_SIZE * sizeof(DEnt));   /* a new table is zero already: do not touch it */
            tl_id = j->id; tl_epoch = epoch;
        }
        if (!it) dtab_set(b);
        __asm__ volatile("isb");                          /* the code may have been written by another core */
        s->exit_reason = 0;
        j->enter(s, b->code);
        key = s->r[15];
        s->thumb = key & 1;
        if (s->exit_reason == A32_EXIT_LOOKUP) { j->st.lookups++; continue; }
        s->r[15] = key & ~1u;
        return s->exit_reason;
    }
}
