/* AEmulator Plus (2026-12-20): stand-in for Huawei's HiSilicon radio extension HAL.
 *
 * Huawei / HiSilicon firmware (EMUI 9, Kirin 960, Android 9) runs vendor telephony next to the standard radio HAL:
 * the framework's HwRIL layer asks hwservicemanager for
 *       vendor.huawei.hardware.hisiradio@1.0::IHisiRadio/slot1   (slot2 on dual SIM)
 * The firmware's rild registers it; aemu-radio replaces rild and only registers android.hardware.radio@1.0::IRadio, so the
 * lookup never succeeds: system_server and com.android.phone log "getService: Trying again for ...IHisiRadio/slot1" every
 * second (ServiceManagement waits forever) and the radio never comes up.
 *
 * This service registers the interface so the lookup succeeds. Every method is answered with success and no values; the
 * answers of the real HAL come back through the callbacks handed over in setResponseFunctions, which this stand-in never
 * calls, so the vendor layer sees a radio extension that never answers (it has timeouts) instead of one that is missing.
 * Instances come from the command line (default slot1), because hwservicemanager only accepts instances the firmware declares.
 *
 * Wire handling is radio_service.c's (raw hwbinder, no libhidl): see ../radiohal/radio_binder.h.
 */
#include "../radiohal/radio_binder.h"

struct pfd { int fd; short events, revents; };

#define D_BASE "android.hidl.base@1.0::IBase"
#define D_HISI10 "vendor.huawei.hardware.hisiradio@1.0::IHisiRadio"

#define MAXSVC 4
struct svc { const char *name; const char *chain[2]; u8 node; };
/* hwservicemanager registers an instance under every interface in interfaceChain() */
static struct svc g_svc[MAXSVC];
static int g_nsvc;

static int node_of(const struct btd *tr) {
    for (int i = 0; i < g_nsvc; i++) if (tr->cookie == (u64)(uptr)&g_svc[i].node) return i;
    return -1;
}

static void ibase(const struct svc *s, u32 code, int oneway) {
    struct pb p;
    switch (code) {
    case IB_PING: case IB_DEBUG: reply_ok_empty(); break;
    case IB_CHAIN:
        pb_init(&p, 512, 8);
        pb_i32(&p, 0);
        pb_string_vec(&p, s->chain, 2);
        send_txn(BC_REPLY, 0, 0, 0, &p);
        break;
    case IB_DESCRIPTOR:
        pb_init(&p, 256, 4);
        pb_i32(&p, 0);
        pb_string(&p, s->chain[0]);
        send_txn(BC_REPLY, 0, 0, 0, &p);
        break;
    case IB_HASH_CHAIN:
        pb_init(&p, 128, 4);
        pb_i32(&p, 0);
        pb_empty_vec(&p);
        send_txn(BC_REPLY, 0, 0, 0, &p);
        break;
    case IB_SYSPROPS: case IB_INSTRUMENTATION: break;
    default:
        if (!oneway) reply_status(UNKNOWN_TRANSACTION);
        break;
    }
}

static void handle_txn(const struct btd *tr) {
    int oneway = (tr->flags & TF_ONE_WAY) != 0;
    int n = node_of(tr);
    u64 buf = tr->buffer;

    /* 2026-12-19: every call is logged (who asked, which interface, which code) to see whether the IMS client ever reaches us */
    LOG(L_INFO, "hisi-ext: txn pid=%d node=%d(%s/%s) code=0x%x%s", tr->sender_pid, n,
        n >= 0 ? g_svc[n].chain[0] : "?", n >= 0 ? g_svc[n].name : "?", tr->code, oneway ? " oneway" : "");

    if (n < 0) {
        if (!oneway) reply_status(UNKNOWN_TRANSACTION);
    } else if (tr->code >= 0x0f000000u) {
        ibase(&g_svc[n], tr->code, oneway);
    } else if (!oneway) {
        reply_ok_empty();             /* a void method of the extension interface: success, nothing to return */
    }
    w_cmd(BC_FREE_BUFFER, &buf, 8);
}

struct sync { int state; struct btd tr; };
static void process_br(const u8 *buf, size_t len, struct sync *s) {
    const u8 *p = buf, *end = buf + len;
    while (p + 4 <= end) {
        u32 cmd;
        memcpy(&cmd, p, 4);
        u32 sz = (cmd >> 16) & 0x3fff;
        p += 4;
        if (p + sz > end) break;
        switch (cmd) {
        case BR_TRANSACTION: case BR_TRANSACTION_SEC_CTX: { struct btd tr; memcpy(&tr, p, sizeof tr); handle_txn(&tr); break; }
        case BR_REPLY: {
            struct btd tr;
            memcpy(&tr, p, sizeof tr);
            if (s && !s->state) { s->tr = tr; s->state = 1; }
            else { u64 b = tr.buffer; w_cmd(BC_FREE_BUFFER, &b, 8); }
            break;
        }
        case BR_DEAD_REPLY: case BR_FAILED_REPLY: if (s && !s->state) s->state = 2; break;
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

static int wait_reply(struct sync *s) {
    u8 rb[2048] __attribute__((aligned(8)));
    int tries = 0;
    memset(s, 0, sizeof *s);
    while (!s->state) {
        size_t n = 0;
        if (rw(rb, sizeof rb, &n) < 0) {
            struct pfd f;
            f.fd = g_fd; f.events = 1; f.revents = 0;
            poll(&f, 1, 500);
            if (++tries > 40) s->state = 2;
            continue;
        }
        process_br(rb, n, s);
    }
    return s->state == 1 ? 0 : -1;
}

static int register_node(int i) {
    struct pb p;
    struct sync s;
    int ok = 0;
    pb_init(&p, 512, 8);
    pb_cstr(&p, "android.hidl.manager@1.0::IServiceManager");
    pb_string(&p, g_svc[i].name);
    pb_node(&p, &g_svc[i].node);
    send_txn(BC_TRANSACTION, 0, SM_ADD, 0, &p);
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

int main(int argc, char **argv, char **envp) {
    i32 version[2] = { 0, 0 };
    u32 zero = 0;
    int done[MAXSVC] = { 0 };

    (void)envp;
    for (int a = 1; a < argc && g_nsvc < MAXSVC; a++) {
        g_svc[g_nsvc].name = argv[a];
        g_svc[g_nsvc].chain[0] = D_HISI10;
        g_svc[g_nsvc].chain[1] = D_BASE;
        g_nsvc++;
    }
    if (!g_nsvc) { g_svc[0].name = "slot1"; g_svc[0].chain[0] = D_HISI10; g_svc[0].chain[1] = D_BASE; g_nsvc = 1; }
    g_fd = open("/dev/hwbinder", O_RDWR | O_CLOEXEC | 04000);
    if (g_fd < 0) { LOG(L_ERR, "hisi-ext: cannot open /dev/hwbinder"); return 1; }
    if (ioctl(g_fd, (int)BINDER_VERSION, version) < 0 || version[0] != 8) LOG(L_WARN, "hisi-ext: binder protocol version %d (expected 8)", version[0]);
    if (mmap(NULL, 1024 * 1024 - 8192, PROT_READ, MAP_PRIVATE | MAP_NORESERVE, g_fd, 0) == (void *)-1) { LOG(L_ERR, "hisi-ext: cannot map the transaction buffer"); return 1; }
    ioctl(g_fd, (int)BINDER_SET_MAX_THREADS, &zero);
    w_cmd(BC_ENTER_LOOPER, NULL, 0);
    rw(NULL, 0, NULL);
    for (int tries = 0; tries < 240; tries++) {
        int left = 0;
        for (int i = 0; i < g_nsvc; i++) {
            if (done[i]) continue;
            if (register_node(i)) { done[i] = 1; LOG(L_INFO, "hisi-ext: registered %s/%s", g_svc[i].chain[0], g_svc[i].name); }
            else left++;
        }
        if (!left) break;
        usleep(500000);
    }
    for (int i = 0; i < g_nsvc; i++) if (!done[i]) LOG(L_WARN, "hisi-ext: %s/%s was not accepted by hwservicemanager", g_svc[i].chain[0], g_svc[i].name);
    for (;;) {
        u8 rb[8192] __attribute__((aligned(8)));
        struct pfd f;
        rw(NULL, 0, NULL);
        g_ap = 0;
        memset(&f, 0, sizeof f);
        f.fd = g_fd; f.events = 1;
        if (poll(&f, 1, -1) < 0) { usleep(50000); continue; }
        if (f.revents & 1) {
            size_t n = 0;
            if (rw(rb, sizeof rb, &n) < 0) continue;
            process_br(rb, n, NULL);
            rw(NULL, 0, NULL);
            g_ap = 0;
        }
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
__asm__(".text; .global _start; .type _start,%function; _start:"
        "bti j; mov x29,#0; mov x30,#0; mov x0,sp; b _start_main; .size _start, .-_start");
