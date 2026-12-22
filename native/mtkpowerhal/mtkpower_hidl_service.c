/* AEmulator Plus, 2026-12-17. GPL-3.0.
 * Stand-in for MediaTek's power HAL service, vendor.mediatek.hardware.mtkpower::IMtkPower (HIDL, versions 1.0 - 1.2).
 *
 * Why: MediaTek's framework build calls IMtkPower from system_server's ActivityManagerService with the AMS lock held
 * (PowerHalWrapper.amsBoostResume -> nativeMtkPowerHint, also NotifyAppState / NotifyAppCrash ...). The HAL is declared in the
 * manifest, so HidlServiceManagement.getService() does not give up: it asks hwservicemanager to start the "lazy HAL" and retries
 * once a second for ever. The board's own program (vendor.mediatek.hardware.mtkpower@1.0-service) is set aside by the engine
 * (it registers the AIDL IPower and takes IPower/default away from the engine's service, GuestVm.startService), so nothing
 * answered: the AMS lock was held for ever, every system_server handler thread queued behind it, the watchdog killed
 * system_server after 60 s and zygote exited with code 137.
 *
 * This service answers every IMtkPower call at once with "no error" and zeros: there is no CPU governor, GPU or scenario
 * table to program here. Methods that return a string or a struct get a reply the client fails to read, which is an error
 * for the caller and not a wait. It is registered under the newest version of the interface that the device manifest
 * allows (1.2, then 1.1, then 1.0; hwservicemanager refuses what the manifest does not declare) and serves the older ones too.
 * Transaction codes are not looked at: every call from 1 up gets the same answer (oneway calls get none).
 *
 * Same method as native/gnsshal/gnss_hidl_service.c: speaks hwbinder by hand (radio_binder.h: no libhidl, no C++), one thread.
 * Built with zig: native/mtkpowerhal/build-service-zig.sh. */
#include "../radiohal/radio_binder.h"
#undef LOG
#define LOG(prio, ...) __android_log_print(prio, "aemu-mtkpower", __VA_ARGS__)

#define D_12 "vendor.mediatek.hardware.mtkpower@1.2::IMtkPower"
#define D_11 "vendor.mediatek.hardware.mtkpower@1.1::IMtkPower"
#define D_10 "vendor.mediatek.hardware.mtkpower@1.0::IMtkPower"
#define D_PERF "vendor.mediatek.hardware.mtkpower@1.0::IMtkPerf"
#define D_BASE "android.hidl.base@1.0::IBase"

static const char *const CHAIN12[] = { D_12, D_11, D_10, D_BASE };
static const char *const CHAIN11[] = { D_11, D_10, D_BASE };
static const char *const CHAIN10[] = { D_10, D_BASE };
static const char *const *const CHAINS[3] = { CHAIN12, CHAIN11, CHAIN10 };
static const u32 CHAIN_LEN[3] = { 4, 3, 2 };
/* Added 2026-12-18: the second interface of the HAL, IMtkPerf@1.0 (perfLockAcquire, perfCusLockHint ...). */
static const char *const CHAIN_PERF[] = { D_PERF, D_BASE };

static u8 g_node;
static u8 g_node_perf;       /* its own node: the cookie of a transaction says which interface it is for */
static int g_level;          /* index into CHAINS of the version being registered / registered */
static u32 g_calls;

struct sync { int state; struct btd tr; };
static void process_br(const u8 *buf, size_t len, struct sync *s);

static int wait_reply(struct sync *s) {
    u8 rb[2048] __attribute__((aligned(8)));
    memset(s, 0, sizeof *s);
    int tries = 0;
    while (!s->state) {
        size_t n = 0;
        if (rw(rb, sizeof rb, &n) < 0) {
            struct { int fd; short events, revents; } f = { g_fd, 1, 0 };
            poll(&f, 1, 500);
            if (++tries > 40) s->state = 2;
            continue;
        }
        process_br(rb, n, s);
    }
    return s->state == 1 ? 0 : -1;
}

/* ---- answers ------------------------------------------------------------------------------------------------------- */
/* status "ok" followed by zeros: void, bool and int32 results all read as 0 / false */
static void reply_zeros(void) {
    struct pb p;
    pb_init(&p, 64, 1);
    for (int i = 0; i < 8; i++) pb_i32(&p, 0);
    send_txn(BC_REPLY, 0, 0, 0, &p);
}

static void ibase(u32 code, int oneway, u64 cookie) {
    struct pb p;
    const char *const *chain = cookie == (u64)(uptr)&g_node_perf ? CHAIN_PERF : CHAINS[g_level];
    u32 chain_len = cookie == (u64)(uptr)&g_node_perf ? 2 : CHAIN_LEN[g_level];
    switch (code) {
    case IB_PING: case IB_DEBUG: reply_ok_empty(); break;
    case IB_CHAIN:
        pb_init(&p, 512, 8);
        pb_i32(&p, 0);
        pb_string_vec(&p, chain, chain_len);
        send_txn(BC_REPLY, 0, 0, 0, &p);
        break;
    case IB_DESCRIPTOR:
        pb_init(&p, 256, 4);
        pb_i32(&p, 0);
        pb_string(&p, chain[0]);
        send_txn(BC_REPLY, 0, 0, 0, &p);
        break;
    case IB_HASH_CHAIN:
        pb_init(&p, 128, 4);
        pb_i32(&p, 0);
        pb_empty_vec(&p);
        send_txn(BC_REPLY, 0, 0, 0, &p);
        break;
    case IB_SYSPROPS: case IB_INSTRUMENTATION: break;
    default: if (!oneway) reply_status(UNKNOWN_TRANSACTION); break;
    }
}

static void handle_txn(const struct btd *tr) {
    int oneway = (tr->flags & TF_ONE_WAY) != 0;
    struct req r;
    int bad = req_parse(tr, &r) < 0;
    u64 buf = tr->buffer;
    if (bad || (tr->cookie != (u64)(uptr)&g_node && tr->cookie != (u64)(uptr)&g_node_perf)) {
        if (!oneway) reply_status(UNKNOWN_TRANSACTION);
    } else if (tr->code >= 0x0f000000u) {
        ibase(tr->code, oneway, tr->cookie);
    } else {
        /* the first calls are logged: the code and size of what the framework really sends */
        if (g_calls < 40) { g_calls++; LOG(L_INFO, "call code %u, %u bytes%s", tr->code, (u32)tr->data_size, oneway ? " (oneway)" : ""); }
        if (!oneway) reply_zeros();
    }
    w_cmd(BC_FREE_BUFFER, &buf, 8);
}

static void process_br(const u8 *buf, size_t len, struct sync *s) {
    const u8 *p = buf, *end = buf + len;
    while (p + 4 <= end) {
        u32 cmd;
        memcpy(&cmd, p, 4);
        u32 sz = (cmd >> 16) & 0x3fff;
        p += 4;
        if (p + sz > end) break;
        switch (cmd) {
        case BR_TRANSACTION: case BR_TRANSACTION_SEC_CTX: {
            struct btd tr;
            memcpy(&tr, p, sizeof tr);
            handle_txn(&tr);
            break;
        }
        case BR_REPLY: {
            struct btd tr;
            memcpy(&tr, p, sizeof tr);
            if (s && !s->state) { s->tr = tr; s->state = 1; }
            else { u64 b = tr.buffer; w_cmd(BC_FREE_BUFFER, &b, 8); }
            break;
        }
        case BR_DEAD_REPLY: case BR_FAILED_REPLY:
            if (s && !s->state) s->state = 2;
            break;
        case BR_INCREFS: case BR_ACQUIRE: {
            u8 b[16];
            memcpy(b, p, 16);
            w_cmd(cmd == BR_INCREFS ? BC_INCREFS_DONE : BC_ACQUIRE_DONE, b, 16);
            break;
        }
        default: break;
        }
        p += sz;
    }
}

/* ---- start-up ------------------------------------------------------------------------------------------------------ */
static int register_node(void *node, const char *name) {
    struct pb p;
    pb_init(&p, 512, 8);
    pb_cstr(&p, "android.hidl.manager@1.0::IServiceManager");
    pb_string(&p, name);
    pb_node(&p, node);
    send_txn(BC_TRANSACTION, 0, SM_ADD, 0, &p);
    struct sync s;
    int ok = 0;
    if (wait_reply(&s) == 0) {
        const struct btd *tr = &s.tr;
        if (!(tr->flags & TF_STATUS_CODE) && tr->data_size >= 8) {
            i32 status, val;
            memcpy(&status, (const void *)(uptr)tr->buffer, 4);
            memcpy(&val, (const void *)(uptr)(tr->buffer + 4), 4);
            ok = status == 0 && val != 0;
        }
        u64 buf = tr->buffer;
        w_cmd(BC_FREE_BUFFER, &buf, 8);
    }
    rw(NULL, 0, NULL);
    g_ap = 0;
    return ok;
}

static int svc_open(void) {
    i32 version[2] = { 0, 0 };
    u32 zero = 0;
    g_fd = open("/dev/hwbinder", O_RDWR | O_CLOEXEC | 04000);
    if (g_fd < 0) { LOG(L_ERR, "cannot open /dev/hwbinder"); return -1; }
    if (ioctl(g_fd, (int)BINDER_VERSION, version) < 0 || version[0] != 8) LOG(L_WARN, "binder protocol version %d (expected 8)", version[0]);
    if (mmap(NULL, 1024 * 1024 - 8192, PROT_READ, MAP_PRIVATE | MAP_NORESERVE, g_fd, 0) == (void *)-1) { LOG(L_ERR, "cannot map the transaction buffer"); return -1; }
    ioctl(g_fd, (int)BINDER_SET_MAX_THREADS, &zero);
    w_cmd(BC_ENTER_LOOPER, NULL, 0);
    rw(NULL, 0, NULL);
    return 0;
}

int main(int argc, char **argv, char **envp) {
    (void)argc; (void)argv; (void)envp;
    if (svc_open() < 0) return 1;
    int ok = 0;
    /* hwservicemanager may not be up yet, and takes only the versions the manifest declares: newest first */
    for (int i = 0; i < 240 && !ok; i++) {
        for (g_level = 0; g_level < 3 && !ok; g_level++) ok = register_node(&g_node, "default");
        if (ok) { g_level--; break; }
        g_level = 2;
        usleep(500000);
    }
    if (!ok) { LOG(L_ERR, D_10 "/default was not accepted by hwservicemanager (not declared in the VINTF manifest?)"); return 1; }
    LOG(L_INFO, "registered %s/default", CHAINS[g_level][0]);
    /* IMtkPerf is a second HAL interface of the same package: PowerHalWrapper.nativePerfCusLockHint (system_server's ui thread,
     * from enableScreenAfterBoot -> startedWakingUp -> the screen-on boost) asks for it and waits for ever, once a second, if
     * nobody serves it: the watchdog kills system_server after 65 s (zygote exit 137). Same answers as for IMtkPower. */
    int perf_ok = 0;
    for (int i = 0; i < 20 && !perf_ok; i++) {
        perf_ok = register_node(&g_node_perf, "default");
        if (!perf_ok) usleep(500000);
    }
    if (perf_ok) LOG(L_INFO, "registered " D_PERF "/default");
    else LOG(L_ERR, D_PERF "/default was not accepted by hwservicemanager (not declared in the VINTF manifest?), calls to it will wait");
    for (;;) {
        u8 rb[8192] __attribute__((aligned(8)));
        size_t n = 0;
        rw(NULL, 0, NULL);
        g_ap = 0;
        if (rw(rb, sizeof rb, &n) < 0) { usleep(50000); continue; }
        process_br(rb, n, NULL);
        rw(NULL, 0, NULL);
        g_ap = 0;
    }
}

typedef void init_func_t(int, char *[], char *[]);
typedef void fini_func_t(void);
__attribute__((section(".preinit_array"), used)) init_func_t *__PREINIT_ARRAY__[2] = { (init_func_t *)-1, 0 };
__attribute__((section(".init_array.0"), used)) init_func_t *__INIT_ARRAY__[2] = { (init_func_t *)-1, 0 };
__attribute__((section(".fini_array.0"), used)) fini_func_t *__FINI_ARRAY__[2] = { (fini_func_t *)-1, 0 };
__attribute__((used)) void *__dso_handle = 0;
__attribute__((used)) static void _start_main(void *raw_args) {
    struct { init_func_t **preinit_array; init_func_t **init_array; fini_func_t **fini_array; } array;
    array.preinit_array = __PREINIT_ARRAY__;
    array.init_array = __INIT_ARRAY__;
    array.fini_array = __FINI_ARRAY__;
    __libc_init(raw_args, 0, main, &array);
}
#if defined(__aarch64__)
__asm__(".text; .global _start; .type _start,%function; _start:"
        "bti j; mov x29,#0; mov x30,#0; mov x0,sp; b _start_main; .size _start, .-_start");
#elif defined(__x86_64__)
__asm__(".text; .global _start; .type _start,@function; _start:"
        "xor %ebp,%ebp; mov %rsp,%rdi; and $-16,%rsp; call _start_main; .size _start, .-_start");
#elif defined(__arm__)
/* the 32-bit build, for firmware with no 64-bit side; the binder structs stay the 64-bit-protocol ones */
__asm__(".text; .arm; .global _start; .type _start,%function; _start:"
        "mov fp,#0; mov lr,#0; mov r0,sp; b _start_main; .size _start, .-_start");
#else
#error "no process entry point for this architecture"
#endif
