/* Added for AEmulator Plus, 2026-12-19. GPL-3.0.
 * PC-test stand-in for the translator's /dev/input/event0 (the app does not use it): LD_PRELOAD for a glibc armhf guest. open("/dev/input/event0")
 * returns a FIFO ($UTINPUT_FIFO, default /tmp/ut-touch.fifo) that a test writes raw 32-bit struct input_event records into, and the EVIOC*
 * questions of libevdev are answered for a multi-touch (protocol B) direct touch screen of $UTINPUT_SIZE=WxH. */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <unistd.h>

static int evfds[32], nev, W = 540, H = 960;          /* descriptors that are the touch device (closed ones leave the table) */
static int is_evfd(int fd) { for (int i = 0; i < nev; i++) if (evfds[i] == fd) return 1; return 0; }
static void add_evfd(int fd) { if (!is_evfd(fd) && nev < 32) evfds[nev++] = fd; }
static void del_evfd(int fd) { for (int i = 0; i < nev; i++) if (evfds[i] == fd) { evfds[i] = evfds[--nev]; return; } }
static int (*r_close)(int);
int close(int fd) { if (!r_close) r_close = dlsym(RTLD_NEXT, "close"); del_evfd(fd); return r_close(fd); }
static int (*r_open_2)(const char *, int), (*r_open64_2)(const char *, int);
static int (*r_open)(const char *, int, ...), (*r_open64)(const char *, int, ...), (*r_ioctl)(int, unsigned long, ...);
__attribute__((constructor)) static void init(void)
{
    r_open = dlsym(RTLD_NEXT, "open"); r_open64 = dlsym(RTLD_NEXT, "open64"); r_ioctl = dlsym(RTLD_NEXT, "ioctl");
    r_open_2 = dlsym(RTLD_NEXT, "__open_2"); r_open64_2 = dlsym(RTLD_NEXT, "__open64_2");
    const char *s = getenv("UTINPUT_SIZE"); if (s) sscanf(s, "%dx%d", &W, &H);
}
static int is_ev(const char *p) { return p && !strcmp(p, "/dev/input/event0"); }
static int open_ev(int flags)
{
    const char *f = getenv("UTINPUT_FIFO"); if (!f) f = "/tmp/ut-touch.fifo";
    mkfifo(f, 0600);
    int fd = r_open(f, O_RDWR | (flags & O_NONBLOCK) | O_CLOEXEC);   /* O_RDWR: no end-of-file while nobody writes */
    if (fd >= 0) add_evfd(fd);
    return fd;
}
int open(const char *p, int flags, ...)
{
    mode_t m = 0; if (flags & O_CREAT) { va_list a; va_start(a, flags); m = va_arg(a, mode_t); va_end(a); }
    if (is_ev(p)) return open_ev(flags);
    return r_open(p, flags, m);
}
int open64(const char *p, int flags, ...)
{
    mode_t m = 0; if (flags & O_CREAT) { va_list a; va_start(a, flags); m = va_arg(a, mode_t); va_end(a); }
    if (is_ev(p)) return open_ev(flags);
    return r_open64(p, flags, m);
}
/* libinput'"'"'s path backend stat()s the node to find its device number: a character device 13:64 */
static int fake_stat(const char *p, struct stat *b)
{
    memset(b, 0, sizeof *b); b->st_mode = S_IFCHR | 0660; b->st_rdev = makedev(13, 64); b->st_nlink = 1; b->st_blksize = 4096;
    (void)p; return 0;
}
static int (*r_xstat)(int, const char *, struct stat *), (*r_lxstat)(int, const char *, struct stat *);
static int (*r_xstat64)(int, const char *, struct stat64 *), (*r_lxstat64)(int, const char *, struct stat64 *);
int __xstat(int v, const char *p, struct stat *b) { if (is_ev(p)) return fake_stat(p, b); if (!r_xstat) r_xstat = dlsym(RTLD_NEXT, "__xstat"); return r_xstat(v, p, b); }
int __lxstat(int v, const char *p, struct stat *b) { if (is_ev(p)) return fake_stat(p, b); if (!r_lxstat) r_lxstat = dlsym(RTLD_NEXT, "__lxstat"); return r_lxstat(v, p, b); }
int __xstat64(int v, const char *p, struct stat64 *b) { if (is_ev(p)) return fake_stat(p, (struct stat *)b); if (!r_xstat64) r_xstat64 = dlsym(RTLD_NEXT, "__xstat64"); return r_xstat64(v, p, b); }
int __lxstat64(int v, const char *p, struct stat64 *b) { if (is_ev(p)) return fake_stat(p, (struct stat *)b); if (!r_lxstat64) r_lxstat64 = dlsym(RTLD_NEXT, "__lxstat64"); return r_lxstat64(v, p, b); }
/* fstat() of the descriptor: libinput finds the udev device from its st_rdev (/sys/dev/char/13:64), a FIFO would say 0:0 */
static int (*r_fxstat)(int, int, struct stat *), (*r_fxstat64)(int, int, struct stat64 *);
int __fxstat(int v, int fd, struct stat *b) { if (fd >= 0 && is_evfd(fd)) return fake_stat(0, b); if (!r_fxstat) r_fxstat = dlsym(RTLD_NEXT, "__fxstat"); return r_fxstat(v, fd, b); }
int __fxstat64(int v, int fd, struct stat64 *b) { if (fd >= 0 && is_evfd(fd)) return fake_stat(0, (struct stat *)b); if (!r_fxstat64) r_fxstat64 = dlsym(RTLD_NEXT, "__fxstat64"); return r_fxstat64(v, fd, b); }
/* the fortified entry points (_FORTIFY_SOURCE builds, as Ubuntu's): open(path, flags) without O_CREAT is compiled to these */
int __open_2(const char *p, int flags) { if (is_ev(p)) return open_ev(flags); return r_open_2(p, flags); }
int __open64_2(const char *p, int flags) { if (is_ev(p)) return open_ev(flags); return r_open64_2(p, flags); }
static void setbit(unsigned char *b, int n) { b[n / 8] |= 1 << (n % 8); }
static int fake_ioctl(unsigned long req, void *arg)
{
    unsigned nr = _IOC_NR(req), size = _IOC_SIZE(req);
    if (_IOC_TYPE(req) != 'E') return 0;
    if (nr == _IOC_NR(EVIOCGVERSION)) { *(int *)arg = EV_VERSION; return 0; }
    if (nr == _IOC_NR(EVIOCGID)) { struct input_id *i = arg; i->bustype = 0x19; i->vendor = 1; i->product = 1; i->version = 1; return 0; }
    if (nr == 0x06) { const char *n = "AEmulator Touchscreen"; size_t l = strlen(n) + 1; if (l > size) l = size; memcpy(arg, n, l); return (int)l; }
    if (nr == 0x07 || nr == 0x08) { errno = ENOENT; return -1; }                       /* phys, uniq */
    if (nr == 0x09) { memset(arg, 0, size); setbit(arg, INPUT_PROP_DIRECT); return 0; } /* EVIOCGPROP */
    if (nr == 0x0a) {                                                                   /* EVIOCGMTSLOTS: code, then one value per slot */
        int *v = arg; int code = v[0]; memset(v + 1, 0, size - 4);
        if (code == ABS_MT_TRACKING_ID) for (unsigned i = 1; i < size / 4; i++) v[i] = -1;   /* no finger down */
        return 0;
    }
    if (nr == 0x18 || nr == 0x19 || nr == 0x1b) { memset(arg, 0, size); return 0; }  /* key, led, sw state */
    if (nr >= 0x20 && nr < 0x40) {                                                      /* EVIOCGBIT(ev) */
        int ev = nr - 0x20; unsigned char *b = arg; memset(b, 0, size);
        if (ev == 0) { setbit(b, EV_SYN); setbit(b, EV_KEY); setbit(b, EV_ABS); }
        else if (ev == EV_KEY) setbit(b, BTN_TOUCH);
        else if (ev == EV_ABS) { setbit(b, ABS_MT_SLOT); setbit(b, ABS_MT_TRACKING_ID); setbit(b, ABS_MT_POSITION_X); setbit(b, ABS_MT_POSITION_Y); }
        return 0;
    }
    if (nr >= 0x40 && nr < 0x80) {                                                      /* EVIOCGABS(abs) */
        int abs = nr - 0x40; struct input_absinfo *a = arg; memset(a, 0, sizeof *a);
        if (abs == ABS_MT_SLOT) a->maximum = 9;
        else if (abs == ABS_MT_TRACKING_ID) a->maximum = 65535;
        else if (abs == ABS_MT_POSITION_X) { a->maximum = W - 1; a->resolution = 10; }
        else if (abs == ABS_MT_POSITION_Y) { a->maximum = H - 1; a->resolution = 10; }
        return 0;
    }
    return 0;                                                                           /* EVIOCGRAB, EVIOCSCLOCKID ... */
}
int ioctl(int fd, unsigned long req, ...)
{
    va_list a; va_start(a, req); void *arg = va_arg(a, void *); va_end(a);
    if (fd >= 0 && is_evfd(fd)) {
        int rc = fake_ioctl(req, arg);
        if (getenv("UTINPUT_TRACE")) fprintf(stderr, "utinput: ioctl nr=0x%02x size=%u -> %d\n", _IOC_NR(req), _IOC_SIZE(req), rc);
        return rc;
    }
    return r_ioctl(fd, req, arg);
}


/* UTINPUT_TRACE=1: report what is read from the device */
static ssize_t (*r_read)(int, void *, size_t);
ssize_t read(int fd, void *buf, size_t n)
{
    if (!r_read) r_read = dlsym(RTLD_NEXT, "read");
    ssize_t rc = r_read(fd, buf, n);
    if (fd >= 0 && is_evfd(fd) && rc > 0 && getenv("UTINPUT_TRACE")) fprintf(stderr, "utinput: read %d bytes from the device\n", (int)rc);
    return rc;
}
