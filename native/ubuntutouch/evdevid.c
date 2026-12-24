/* Added for AEmulator Plus, 2026-12-21. GPL-3.0.
 * Ubuntu Touch only, preloaded into the guest (glibc armhf). The translator already answers open() and the EVIOC* questions of
 * /dev/input/event0, but the descriptor it hands out is a socket and the node in the tree is an empty file. The socket is also made non-blocking when asked (see mark). libinput stat()s the node and
 * fstat()s the descriptor, and looks the device up in udev by that number (UbuntuTouch.prepareTouchInput: /sys/dev/char/13:64), so both
 * must say "character device 13:64". */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <fcntl.h>
#include <errno.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <unistd.h>

#define EXPORT __attribute__((visibility("default")))
#define NODE "/dev/input/event0"
#define NEXT(name) do { if (!real) real = dlsym(RTLD_NEXT, name); } while (0)
/* open() and friends are looked up once, before the program starts: a first call that looks its real function up can come while another
 * thread holds the loader's lock and waits for this one (Unity8 hung before Mir started, 2026-12-23) */
static int (*real_open)(const char *, int, ...), (*real_open64)(const char *, int, ...);
static int (*real_open_2)(const char *, int), (*real_open64_2)(const char *, int);
static int (*real_close)(int);
static void find_real(void) {
    if (!real_open) real_open = dlsym(RTLD_NEXT, "open");
    if (!real_open64) real_open64 = dlsym(RTLD_NEXT, "open64");
    if (!real_open_2) real_open_2 = dlsym(RTLD_NEXT, "__open_2");
    if (!real_open64_2) real_open64_2 = dlsym(RTLD_NEXT, "__open64_2");
    if (!real_close) real_close = dlsym(RTLD_NEXT, "close");
}

static volatile char ours[1024];          /* descriptors that are the touch device */
static int is_node(const char *p) { return p && !strcmp(p, NODE); }
static int is_ours(int fd) { return fd >= 0 && fd < (int)sizeof ours && ours[fd]; }
/* The translator's socket is a blocking one whatever open() asked for (Android's EventHub polls first and does not care). libevdev reads
 * until EAGAIN, so Mir's input thread would hang in read(): the caller's O_NONBLOCK is applied here. */
static int mark(const char *p, int flags, int fd) {
    if (fd < 0 || fd >= (int)sizeof ours) return fd;
    ours[fd] = is_node(p);
    if (ours[fd] && (flags & O_NONBLOCK)) fcntl(fd, F_SETFL, fcntl(fd, F_GETFL) | O_NONBLOCK);
    return fd;
}

#define OPEN(name, real)                                                                    \
    EXPORT int name(const char *p, int flags, ...) {                                        \
        mode_t m = 0;                                                                       \
        if (flags & O_CREAT) { va_list a; va_start(a, flags); m = va_arg(a, mode_t); va_end(a); } \
        if (!real) find_real();                                                             \
        return mark(p, flags, real(p, flags, m));                                           \
    }
OPEN(open, real_open)
OPEN(open64, real_open64)
/* what _FORTIFY_SOURCE builds (Ubuntu's) call for open(path, flags) */
#define OPEN2(name, real)                                                                   \
    EXPORT int name(const char *p, int flags) {                                             \
        if (!real) find_real();                                                             \
        return mark(p, flags, real(p, flags));                                              \
    }
OPEN2(__open_2, real_open_2)
OPEN2(__open64_2, real_open64_2)

EXPORT int close(int fd) {
    if (!real_close) find_real();
    if (is_ours(fd)) ours[fd] = 0;
    return real_close(fd);
}

#define AS_EVENT0(b) do { (b)->st_mode = S_IFCHR | 0660; (b)->st_rdev = makedev(13, 64); } while (0)
/* glibc before 2.33 (xenial's is 2.23): stat() and fstat() are these */
#define XSTAT(name, type, argtype, test)                                                    \
    EXPORT int name(int v, argtype a, struct type *b) {                                     \
        static int (*real)(int, argtype, struct type *);                                    \
        NEXT(#name);                                                                        \
        int rc = real(v, a, b);                                                             \
        if (rc == 0 && test(a)) AS_EVENT0(b);                                               \
        return rc;                                                                          \
    }
XSTAT(__xstat, stat, const char *, is_node)
XSTAT(__xstat64, stat64, const char *, is_node)
XSTAT(__fxstat, stat, int, is_ours)
XSTAT(__fxstat64, stat64, int, is_ours)

/* Not touch, but the same preload (added 2026-12-23): GLib's D-Bus clients (accounts-daemon, the accounts library in Unity8, dconf) open a
 * connection by sending their credentials as SCM_CREDENTIALS. The translator says the guest is root while the phone knows an app's user, so
 * the kernel refuses the claim ("Error sending credentials: Operation not permitted"). The message is always sent without it: the bus reads
 * who is there from the socket (SO_PEERCRED). Other ancillary data (file descriptors) stays. One line per process says what happened. */
static void say(const char *what, int err) {
    char b[160];
    int n = snprintf(b, sizeof b, "aemu-preload[%d %s]: %s%s%s\n", (int)getpid(), program_invocation_short_name, what,
                     err ? ": " : "", err ? strerror(err) : "");
    if (n > 0 && write(2, b, (size_t)n < sizeof b ? (size_t)n : sizeof b) < 0) { /* nothing to tell it to */ }
}
__attribute__((constructor)) static void loaded(void) { find_real(); say("loaded", 0); }

EXPORT ssize_t sendmsg(int fd, const struct msghdr *msg, int flags) {
    static ssize_t (*real)(int, const struct msghdr *, int);
    static int told;
    NEXT("sendmsg");
    if (!msg || !msg->msg_controllen) return real(fd, msg, flags);
    struct msghdr m = *msg;
    int creds = 0;
    for (struct cmsghdr *c = CMSG_FIRSTHDR(&m); c; c = CMSG_NXTHDR(&m, c))
        if (c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_CREDENTIALS) creds = 1;
    if (!creds) return real(fd, msg, flags);
    char *keep = malloc(msg->msg_controllen);
    if (!keep) return real(fd, msg, flags);
    size_t len = 0;
    for (struct cmsghdr *c = CMSG_FIRSTHDR(&m); c; c = CMSG_NXTHDR(&m, c)) {
        if (c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_CREDENTIALS) continue;
        memcpy(keep + len, c, c->cmsg_len);
        len += CMSG_ALIGN(c->cmsg_len);
    }
    m.msg_control = len ? keep : 0;
    m.msg_controllen = len;
    ssize_t n = real(fd, &m, flags);
    int e = errno;
    if (!told) { told = 1; say("login sent without credentials", n < 0 ? e : 0); }
    free(keep);
    errno = e;
    return n;
}
