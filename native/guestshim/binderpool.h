/*
 * Binder pool growth. The prebuilt binderd (libbinderd_kk / _gb, no source) asks for another pool thread only after a
 * call has already found none free, and queues that BR_SPAWN_LOOPER as ordinary process work, which only a free pool
 * thread can read. Once every pool thread is blocked the request is never delivered: system_server's main thread held
 * the ActivityManager lock in a call to com.lge.systemserver, whose call back waited for a system_server pool thread,
 * all of them waiting for that lock (LG-D100, 4.4.2: Watchdog, then zygote exit 137). The kernel driver asks while the
 * last free thread is taking work; the same is done here, by adding BR_SPAWN_LOOPER in front of what that thread read.
 * As in the driver, only a process that has set a thread maximum is asked (libbinder does, with 15). servicemanager sets
 * none, and its own C loop takes BR_SPAWN_LOOPER for a fatal error ("parse: OOPS 29197"): it exited on the first call
 * and the boot hung with every process pinging handle 0.
 */
#define BC_REGISTER_LOOPER_ 0x630b
#define BC_ENTER_LOOPER_ 0x630c
#define BC_EXIT_LOOPER_ 0x630d
#define BR_SPAWN_LOOPER_ 0x720d
#define BINDER_SET_MAX_THREADS_ 0x40046205u
#define BP_SLOTS 64
#define BP_MAX_THREADS 16   /* the framework's own limit: 15 spawned plus the first */

static struct { volatile int tid, idle; } g_bp[BP_SLOTS];
static volatile int g_bp_asked;   /* a thread was asked for and has not registered yet */

static volatile unsigned g_bp_max;   /* the process's BINDER_SET_MAX_THREADS; 0 = never ask */

static void bp_set_max(unsigned n) { g_bp_max = n; }

static int bp_find(int tid) {
    for (int k = 0; k < BP_SLOTS; k++) if (g_bp[k].tid == tid) return k;
    return -1;
}

/* a looper command in the write buffer of thread `tid` */
static void bp_command(int tid, unsigned cmd) {
    if (cmd == BC_EXIT_LOOPER_) {
        int k = bp_find(tid);
        if (k >= 0) { g_bp[k].idle = 0; g_bp[k].tid = 0; }
        return;
    }
    if (cmd != BC_ENTER_LOOPER_ && cmd != BC_REGISTER_LOOPER_) return;
    if (cmd == BC_REGISTER_LOOPER_) g_bp_asked = 0;
    if (bp_find(tid) >= 0) return;
    for (int k = 0; k < BP_SLOTS; k++) if (__sync_bool_compare_and_swap(&g_bp[k].tid, 0, tid)) return;
}

/* around the driver call: a pool thread is free while it reads and waits for no reply */
static void bp_idle(int tid, int idle) {
    int k = bp_find(tid);
    if (k >= 0) g_bp[k].idle = idle;
}

/* thread `tid` has just read a transaction: 1 when it was the last free pool thread and another should be started */
static int bp_want_thread(int tid) {
    if (!g_bp_max || bp_find(tid) < 0) return 0;
    int n = 0;
    for (int k = 0; k < BP_SLOTS; k++) {
        if (!g_bp[k].tid) continue;
        if (g_bp[k].tid != tid && g_bp[k].idle) return 0;
        n++;
    }
    /* n: the pool as it is, the first thread included (the driver's maximum does not count that one) */
    return n < BP_MAX_THREADS && (unsigned)n <= g_bp_max && __sync_bool_compare_and_swap(&g_bp_asked, 0, 1);
}

/* puts BR_SPAWN_LOOPER at `start` of the read buffer (libbinder runs it before the transaction); new length */
static long bp_insert(unsigned char *rb, long start, long end, long size) {
    if (end + 4 > size) { g_bp_asked = 0; return end; }
    for (long i = end - 1; i >= start; i--) rb[i + 4] = rb[i];
    *(unsigned *)(rb + start) = BR_SPAWN_LOOPER_;
    return end + 4;
}
