#ifndef A32JIT_H
#define A32JIT_H
#include <stdint.h>
#include <stddef.h>

/* Guest (ARM32) CPU state. Offsets are used by generated code, keep r[] first. */
typedef struct A32State {
    uint32_t r[16];        /* 0   r0..r14; r[15] = next-PC key on exit (bit0 = Thumb) */
    uint32_t nzcv;         /* 64  host-format flags in bits 31..28 (N Z C V) */
    uint32_t thumb;        /* 68  1 = Thumb state at entry (set by a32jit_run) */
    uint32_t exit_reason;  /* 72 */
    uint32_t exit_info;    /* 76  SVC immediate, UNDEF opcode, ... */
    uint32_t irq;          /* 80  nonzero: leave at the next block boundary */
    uint32_t tpidrurw;     /* 84  cp15 c13 c0 2 */
    uint32_t tpidruro;     /* 88  cp15 c13 c0 3 */
    uint32_t q;            /* 92  sticky saturation flag (0/1) */
    uint32_t ge;           /* 96  GE[3:0] */
    uint32_t itstate;      /* 100 */
    uint32_t fpscr;        /* 104 guest FPSCR image: control bits, compare flags N Z C V (31:28); cumulative bits live in fpcum / host FPSR while running */
    uint32_t fpcum;        /* 108 cumulative FP exception bits (host FPSR image, synced at enter/exit) */
    uint64_t dtab;         /* 112 dispatch table base (set by the JIT) */
    uint64_t d[32] __attribute__((aligned(16)));   /* 128 VFP/NEON D registers (Q n = d[2n], d[2n+1]) */
    uint32_t excl_pad[2];
    uint64_t prof[4];      /* profile mode: [0] host insns executed, [1] guest insns executed, [2] blocks entered, [3] unused */
} A32State;

enum {
    A32_EXIT_NONE = 0,
    A32_EXIT_LOOKUP = 1,   /* internal */
    A32_EXIT_IRQ = 2,      /* a32.irq was set */
    A32_EXIT_SVC = 3,      /* exit_info = imm24, r[15] = PC after the SVC (with Thumb bit) */
    A32_EXIT_UNDEF = 4,    /* exit_info = opcode, r[15] = key of the instruction itself */
    A32_EXIT_BKPT = 5,
    A32_EXIT_UNSUPPORTED = 6, /* valid instruction the JIT cannot do yet; r[15] = key of it */
    A32_EXIT_PREFETCH = 7,    /* fetch hook refused this address; r[15] = key of it */
    A32_EXIT_KTRAP = 8,       /* reserved for the embedder's fetch hook (e.g. a kernel helper page) */
    A32_EXIT_FULL = 9,        /* shared mode only: call a32jit_flush with no thread inside a32jit_run, then run again */
};

typedef struct Jit Jit;

Jit *a32jit_new(size_t cache_bytes);
void a32jit_set_profile(Jit *j, int on);   /* must be set before translating; counts executed host/guest instructions into A32State.prof */
void a32jit_free(Jit *j);
/* Run guest code from s->r[15] (bit0 of r[15] ignored; s->thumb selects the state).
 * Returns an A32_EXIT_* reason (never LOOKUP). On return r[15] holds a key
 * (bit0 = Thumb) and s->thumb is updated. */
int a32jit_run(Jit *j, A32State *s);
/* Drop translations overlapping [start,end). Safe while other threads run. Returns 0 (shared mode) if a flush is needed. */
int a32jit_invalidate(Jit *j, uint32_t start, uint32_t end);
/* One Jit may serve many threads, each with its own A32State. In shared mode a full cache is reported, not flushed. */
void a32jit_set_shared(Jit *j, int on);
void a32jit_thread_exit(void);             /* frees the calling thread's dispatch table */
void a32jit_fork_prepare(Jit *j);
void a32jit_fork_parent(Jit *j);
void a32jit_fork_child(Jit *j);
void a32jit_flush(Jit *j);
/* Optional: asked before guest bytes at pc are fetched. Return 0 to allow, or the A32_EXIT_* to report instead. */
void a32jit_set_fetch_hook(Jit *j, int (*hook)(uint32_t pc));
/* Optional: taken around each translation (outside the Jit's own lock). The fetch hook is only called while it is held,
 * so the embedder can write-protect the page there to catch code rewritten without a cacheflush. */
void a32jit_set_code_lock(Jit *j, void (*lock)(void), void (*unlock)(void));
/* Map a host pc inside generated code to the guest pc of the instruction (0 if unknown). */
uint32_t a32jit_host_to_guest(Jit *j, const void *host_pc, int *thumb);
typedef struct { uint32_t pc; int thumb; uint32_t itstate; } A32FaultInfo;
/* Describe the guest instruction a host pc (inside generated code) belongs to. Guest r0..r14 are live in host x0..x14 and
 * guest NZCV in host PSTATE at that point. Returns 0 if the pc is not in generated code. */
int a32jit_fault_info(Jit *j, const void *host_pc, A32FaultInfo *out);
/* stats */
typedef struct { uint64_t blocks, insns, flushes, lookups; } A32Stats;
void a32jit_stats(Jit *j, A32Stats *st);


/* Guest-visible FPSCR when the JIT is not running. */
#define A32_FPSCR_CUM 0x0800009fu
static inline uint32_t a32_get_fpscr(const A32State *s) { return (s->fpscr & ~A32_FPSCR_CUM) | (s->fpcum & A32_FPSCR_CUM); }
static inline void a32_set_fpscr(A32State *s, uint32_t v) { s->fpscr = v & ~A32_FPSCR_CUM; s->fpcum = v & A32_FPSCR_CUM; }

#endif
