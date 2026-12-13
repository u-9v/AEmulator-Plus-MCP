/*
 * Added for AEmulator Plus (2026-12-09). GPL-3.0; see LICENSE and NOTICE.md.
 *
 * Bluetooth sockets of a BlueZ 4 guest (Android 2.3 - 4.1: bluetoothd + dbus + the kernel's Bluetooth stack).
 *
 * The phone's kernel refuses AF_BLUETOOTH to an app ("Failed to create bluetooth hci socket: Permission denied"), and the
 * guest has no Bluetooth kernel anyway. The host app (BlueZKernel.kt) plays that kernel: an HCI controller behind
 * /dev/aemu_btsock_p, L2CAP / RFCOMM / SCO sockets, and ioctls. Here every socket(AF_BLUETOOTH, ...) becomes a unix
 * socket connected to the host, so read / write / poll / select / fork / dup / close work as they always did and only the
 * calls that carry a Bluetooth address, option or ioctl need to be translated.
 *
 * How a descriptor is recognised later (any process, after fork or exec): the client end of the unix socket is bound to an
 * abstract name "aemubt<kind>-<pid>-<seq>", which getsockname() returns. The same text is the token the host knows the
 * socket by. Control calls (bind, connect, listen, ioctl, options) go over a short connection of their own to
 * /dev/aemu_btctl, because the data connection carries HCI events or RFCOMM bytes at the same time.
 *
 *   data  hello  40 bytes   "ABT1", u8 kind, 3 pad, u32 attach (0, or the id of an accepted connection), token[28]
 *   ctl   request 52 bytes  "BTC1", u32 op, token[32], u32 a1, u32 a2, u32 len, then len bytes
 *   ctl   reply   8 bytes   i32 ret (>= 0, or -errno), u32 len, then len bytes
 *   accept: the listener's data connection yields one 24-byte record per waiting connection: u32 id, u16 alen, u16 0,
 *           sockaddr[16]; accept() then opens a new data connection that says "attach id".
 *
 * Broadcom's own stack (btld, HTC / some Samsung 2.3 builds) never opens a Bluetooth socket: it drives the chip over its serial port,
 * /dev/ttyHS0, and does L2CAP and RFCOMM itself. open() of that path gives an emulated stream socket (kind BTK_UART) that carries the
 * HCI UART (H4) byte stream to the controller in BlueZKernel, and the terminal ioctls on it (baud, flow control, flush) succeed.
 *
 * Without the host service (the setting is off, or the guest is not a BlueZ one) connecting to it fails and the real
 * system call runs, as before.
 */

#define BT_AF 31
#define BTK_HCI 1
#define BTK_L2CAP 2
#define BTK_L2RAW 3
#define BTK_RFCOMM 4
#define BTK_SCO 5
#define BTK_BNEP 6
#define BTK_UART 7   /* the chip's serial port of Broadcom's btld (see below) */

struct bt_un { unsigned short family; char path[108]; };

static unsigned bt_seq;

static unsigned bt_len(const char *s) { unsigned n = 0; while (s[n]) n++; return n; }

static unsigned bt_put_hex(char *o, unsigned v) {
    for (int i = 0; i < 8; i++) o[i] = "0123456789abcdef"[(v >> (28 - 4 * i)) & 15];
    return 8;
}

/* unix socket of [type] connected to [path]; <0: -errno */
static long bt_connect_path(const char *path, int type, const struct bt_un *bind_as, unsigned bind_len) {
    long s = sys3(281, 1, type | 02000000 /* SOCK_CLOEXEC */, 0);
    if (s < 0) return s;
    if (bind_as) {
        long b = sys3(282, s, (long)bind_as, bind_len);
        if (b < 0) { sys3(6, s, 0, 0); return b; }
    }
    struct bt_un a;
    a.family = 1;
    unsigned n = bt_len(path);
    for (unsigned i = 0; i <= n; i++) a.path[i] = path[i];
    long r = sys3(283, s, (long)&a, 2 + n + 1);
    if (r < 0) { sys3(6, s, 0, 0); return r; }
    return s;
}

/* a new emulated socket of [kind]: the data connection, already introduced to the host; <0: -errno */
static long bt_new(int kind, int flags, unsigned attach) {
    struct bt_un me;
    me.family = 1;
    me.path[0] = 0;
    const char *tag = "aemubt";
    unsigned k = 1;
    for (; *tag; tag++) me.path[k++] = *tag;
    me.path[k++] = (char)('0' + kind);
    me.path[k++] = '-';
    k += bt_put_hex(me.path + k, (unsigned)sys3(20 /* getpid */, 0, 0, 0));
    me.path[k++] = '-';
    k += bt_put_hex(me.path + k, __sync_fetch_and_add(&bt_seq, 1));
    int stream = kind == BTK_RFCOMM || kind == BTK_UART;     /* byte streams; the others keep packet boundaries */
    long s = bt_connect_path(stream ? "/dev/aemu_btsock_s" : "/dev/aemu_btsock_p", stream ? 1 : 5, &me, 2 + k);
    if (s < 0) return s;
    unsigned char hello[40];
    for (int i = 0; i < 40; i++) hello[i] = 0;
    hello[0] = 'A'; hello[1] = 'B'; hello[2] = 'T'; hello[3] = '1';
    hello[4] = (unsigned char)kind;
    for (int i = 0; i < 4; i++) hello[8 + i] = (unsigned char)(attach >> (8 * i));
    for (unsigned i = 0; i < k - 1 && i < 28; i++) hello[12 + i] = (unsigned char)me.path[1 + i];
    long w = sys3(4, s, (long)hello, 40);
    if (w != 40) { sys3(6, s, 0, 0); return w < 0 ? w : -5; }
    if (!(flags & 02000000)) sys3(55 /* fcntl */, s, 2 /* F_SETFD */, 0);
    if (flags & 04000 /* SOCK_NONBLOCK */) sys3(55, s, 4 /* F_SETFL */, 04000);
    return s;
}

/* socket(AF_BLUETOOTH, type, protocol): the descriptor, a negative errno, or -4096 for "the host has no Bluetooth service" */
static long bt_socket(int type, int protocol) {
    int flags = type & (04000 | 02000000), t = type & 15, kind;
    if (protocol == 1 && t == 3) kind = BTK_HCI;
    else if (protocol == 0 && t == 5) kind = BTK_L2CAP;
    else if (protocol == 0 && t == 3) kind = BTK_L2RAW;
    else if (protocol == 3 && t == 1) kind = BTK_RFCOMM;
    else if (protocol == 2 && t == 5) kind = BTK_SCO;
    else if (protocol == 4 && t == 3) kind = BTK_BNEP;
    else return -93;                                    /* EPROTONOSUPPORT: HIDP, CMTP, AVDTP... */
    long r = bt_new(kind, flags, 0);
    if (r == -2 /* ENOENT */ || r == -111 /* ECONNREFUSED */ || r == -13 /* EACCES */) return -4096;
    return r;
}

/* is [fd] one of ours: its token (>= 32 bytes) and kind */
static int bt_ours(int fd, char *tok, int *kind) {
    struct bt_un a;
    unsigned len = sizeof a;
    if (fd < 0 || sys3(286 /* getsockname */, fd, (long)&a, (long)&len) < 0) return 0;
    if (a.family != 1 || len < 2 + 9 || a.path[0] != 0) return 0;
    const char *tag = "aemubt";
    for (int i = 0; i < 6; i++) if (a.path[1 + i] != tag[i]) return 0;
    if (kind) *kind = a.path[7] - '0';
    unsigned n = len - 2 - 1;
    if (n > 31) n = 31;
    for (unsigned i = 0; i < n; i++) tok[i] = a.path[1 + i];
    tok[n] = 0;
    return 1;
}

#define BT_OP_BIND 1
#define BT_OP_LISTEN 2
#define BT_OP_CONNECT 3
#define BT_OP_SETOPT 4
#define BT_OP_GETOPT 5
#define BT_OP_NAME 6
#define BT_OP_IOCTL 7
#define BT_CTL_MAX 512

/* one control call; the host's return value (>= 0 or -errno), reply bytes into [out] (length in *outlen) */
static long bt_ctl(const char *tok, unsigned op, unsigned a1, unsigned a2, const void *in, unsigned inlen, void *out, unsigned *outlen) {
    unsigned char buf[52 + BT_CTL_MAX];
    if (inlen > BT_CTL_MAX) return -22;
    for (int i = 0; i < 52; i++) buf[i] = 0;
    buf[0] = 'B'; buf[1] = 'T'; buf[2] = 'C'; buf[3] = '1';
    unsigned f[3] = { a1, a2, inlen };
    for (int i = 0; i < 4; i++) buf[4 + i] = (unsigned char)(op >> (8 * i));
    for (unsigned i = 0; i < 31 && tok[i]; i++) buf[8 + i] = (unsigned char)tok[i];
    for (int j = 0; j < 3; j++) for (int i = 0; i < 4; i++) buf[40 + 4 * j + i] = (unsigned char)(f[j] >> (8 * i));
    for (unsigned i = 0; i < inlen; i++) buf[52 + i] = ((const unsigned char *)in)[i];
    long s = bt_connect_path("/dev/aemu_btctl", 5, 0, 0);
    if (s < 0) return -19;                              /* ENODEV: the host service went away */
    long r = sys3(4, s, (long)buf, 52 + inlen);
    if (r < 0) { sys3(6, s, 0, 0); return r; }
    unsigned char rep[8 + BT_CTL_MAX];
    do r = sys3(3, s, (long)rep, sizeof rep); while (r == -4 /* EINTR */);
    sys3(6, s, 0, 0);
    if (r < 8) return -5;
    long ret = (int)((unsigned)rep[0] | (unsigned)rep[1] << 8 | (unsigned)rep[2] << 16 | (unsigned)rep[3] << 24);
    unsigned n = (unsigned)rep[4] | (unsigned)rep[5] << 8 | (unsigned)rep[6] << 16 | (unsigned)rep[7] << 24;
    if (n > (unsigned)r - 8) n = (unsigned)r - 8;
    if (out && outlen) {
        unsigned m = n < *outlen ? n : *outlen;
        for (unsigned i = 0; i < m; i++) ((unsigned char *)out)[i] = rep[8 + i];
        *outlen = n;
    }
    return ret;
}

/* bind / connect / listen on an emulated socket: -4096 when [fd] is not one */
static long bt_addr_op(int fd, unsigned op, const void *addr, unsigned size) {
    char tok[32];
    if (!bt_ours(fd, tok, 0)) return -4096;
    return bt_ctl(tok, op, 0, 0, addr, size, 0, 0);
}

static long bt_accept(int fd, void *addr, unsigned *alen, int flags) {
    char tok[32]; int kind;
    if (!bt_ours(fd, tok, &kind)) return -4096;
    unsigned char m[24];
    long r;
    do r = sys3(3, fd, (long)m, sizeof m); while (r == -4);
    if (r == 0) return -103;                            /* the host closed the listener: ECONNABORTED */
    if (r < 0) return r;                                /* EAGAIN on a non-blocking listener */
    if (r < 8) return -5;
    unsigned id = (unsigned)m[0] | (unsigned)m[1] << 8 | (unsigned)m[2] << 16 | (unsigned)m[3] << 24;
    unsigned n = (unsigned)m[4] | (unsigned)m[5] << 8;
    if (n > 16) n = 16;
    long c = bt_new(kind, flags, id);
    if (c < 0) return c;
    if (addr && alen) {
        unsigned k = n < *alen ? n : *alen;
        for (unsigned i = 0; i < k; i++) ((unsigned char *)addr)[i] = m[8 + i];
        *alen = n;
    }
    return c;
}

/* getsockname (which = 0) / getpeername (1) */
static long bt_name(int fd, int which, void *addr, unsigned *alen) {
    char tok[32];
    if (!bt_ours(fd, tok, 0)) return -4096;
    unsigned cap = alen ? *alen : 0;
    unsigned char out[32];
    unsigned n = sizeof out;
    long r = bt_ctl(tok, BT_OP_NAME, (unsigned)which, 0, 0, 0, out, &n);
    if (r < 0) return r;
    if (addr && alen) {
        unsigned k = n < cap ? n : cap;
        for (unsigned i = 0; i < k; i++) ((unsigned char *)addr)[i] = out[i];
        *alen = n;
    }
    return 0;
}

/* levels carried by the stack: SOL_HCI 0, SOL_L2CAP 6, SOL_SCO 17, SOL_RFCOMM 18, SOL_BLUETOOTH 274 */
static int bt_level(int level) { return level == 0 || level == 6 || level == 17 || level == 18 || level == 274; }

static long bt_setsockopt(int fd, int level, int name, const void *val, unsigned len) {
    char tok[32];
    if (!bt_level(level) || !bt_ours(fd, tok, 0)) return -4096;
    return bt_ctl(tok, BT_OP_SETOPT, (unsigned)level, (unsigned)name, val, len > 128 ? 128 : len, 0, 0);
}

static long bt_getsockopt(int fd, int level, int name, void *val, unsigned *len) {
    char tok[32];
    if (!bt_level(level) || !bt_ours(fd, tok, 0)) return -4096;
    unsigned cap = len ? *len : 0;
    unsigned char out[128];
    unsigned n = sizeof out;
    unsigned want[1] = { cap };
    long r = bt_ctl(tok, BT_OP_GETOPT, (unsigned)level, (unsigned)name, want, 4, out, &n);
    if (r < 0) return r;
    if (val && len) {
        unsigned k = n < cap ? n : cap;
        for (unsigned i = 0; i < k; i++) ((unsigned char *)val)[i] = out[i];
        *len = k;
    }
    return 0;
}

/* ioctl 'H' (HCI) and 'B' (BNEP). Sizes of the structures each request reads and writes back; 0 = the argument is a value. */
static long bt_ioctl_size(unsigned req, const void *arg) {
    unsigned nr = req & 255;
    if ((req >> 8 & 255) == 'B') return nr == 0xd2 ? 8 : 0;
    switch (nr) {
    case 0xc9: case 0xca: case 0xcb: case 0xcc: return 0;                  /* HCIDEVUP / DOWN / RESET / RESTAT: the device number */
    case 0xd2: { unsigned n = arg ? *(const unsigned short *)arg : 0; if (n > 16) n = 16; return 4 + 8 * n; }
    case 0xd3: return 92;
    case 0xd4: { unsigned n = arg ? ((const unsigned short *)arg)[1] : 0; if (n > 32) n = 32; return 4 + 16 * n; }
    case 0xd5: return 24;
    case 0xd7: return 8;
    case 0xdc: case 0xdd: case 0xde: case 0xdf: case 0xe0: case 0xe1: case 0xe2: case 0xe3: case 0xe4: return 8;
    case 0xe6: case 0xe7: return 6;
    case 0xf0: return 10;
    default: return -1;
    }
}

/* -4096: not ours (the caller runs the system call) */
static long bt_ioctl(int fd, unsigned req, void *arg) {
    unsigned t = req >> 8 & 255;
    if (t != 'H' && t != 'B') return -4096;
    char tok[32];
    if (!bt_ours(fd, tok, 0)) return -4096;
    long size = bt_ioctl_size(req, arg);
    if (size < 0) return -22;
    if (size == 0) return bt_ctl(tok, BT_OP_IOCTL, req, (unsigned)(unsigned long)arg, 0, 0, 0, 0);
    if (!arg) return -14;
    unsigned n = (unsigned)size;
    return bt_ctl(tok, BT_OP_IOCTL, req, 0, arg, n, arg, &n);
}

/* open("/dev/ttyHS0"): the chip's serial port. -4096: not that path, or no host service (the real open runs). */
static long bt_open(const char *path, int flags) {
    if (!path || path[0] != '/' || path[1] != 'd') return -4096;
    const char *p = "/dev/ttyHS0";
    for (int i = 0; p[i] || path[i]; i++) if (p[i] != path[i]) return -4096;
    long r = bt_new(BTK_UART, flags & (04000 | 02000000), 0);
    if (r == -2 || r == -111 || r == -13) return -4096;
    return r;
}

/* terminal ioctls ('T') on the serial port: nothing to configure, everything succeeds. -4096: not ours. */
static long bt_tty_ioctl(int fd, unsigned req, void *arg) {
    if ((req >> 8 & 255) != 'T') return -4096;
    char tok[32]; int kind = 0;
    if (!bt_ours(fd, tok, &kind) || kind != BTK_UART) return -4096;
    if (req == 0x5401 /* TCGETS */ && arg) for (int i = 0; i < 36; i++) ((unsigned char *)arg)[i] = 0;
    if (req == 0x5415 /* TIOCMGET */ && arg) *(unsigned *)arg = 0x1a6;   /* DTR RTS CTS DSR CAR as a live port reports */
    if (req == 0x541B /* FIONREAD */ || req == 0x5411 /* TIOCOUTQ */) return -4096;   /* the socket answers those */
    return 0;
}
