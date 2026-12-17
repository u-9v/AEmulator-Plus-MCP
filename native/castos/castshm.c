/* AEmulator Plus, 2026-12-15: /dev/shm for CastOS's Chromium, preloaded with caststubs.c. GPL-3.0.
 *
 * Chromium makes its shared memory with mkstemp in /dev/shm and aborts when it cannot (FATAL, shared_memory_posix.cc). The
 * translator keeps /dev to the phone except the few names it knows (/dev/socket, fb0...): a NEW file under /dev/shm lands on
 * the phone's own /dev and is refused, whatever the tree holds. /data is the guest's, so the paths are moved there:
 * /dev/shm/x -> /data/shm/x for the calls Chromium makes with them. (The directory is made by CastOs.installGraphics.) */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <fcntl.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>

#define EXPORT __attribute__((visibility("default")))
#define FROM "/dev/shm"
#define TO "/data/shm"

static const char *fix(const char *p, char *buf, size_t n)
{
    if (p && !strncmp(p, FROM, sizeof(FROM) - 1) && (p[sizeof(FROM) - 1] == 0 || p[sizeof(FROM) - 1] == '/')) {
        snprintf(buf, n, TO "%s", p + sizeof(FROM) - 1);
        return buf;
    }
    return p;
}
#define NEXT(var, name) if (!var) var = dlsym(RTLD_NEXT, name)

EXPORT int open64(const char *p, int flags, ...)
{
    static int (*r)(const char *, int, ...);
    mode_t mode = 0; char b[4096];
    if (flags & O_CREAT) { va_list a; va_start(a, flags); mode = va_arg(a, mode_t); va_end(a); }
    NEXT(r, "open64");
    return r(fix(p, b, sizeof b), flags, mode);
}
EXPORT int open(const char *p, int flags, ...)
{
    static int (*r)(const char *, int, ...);
    mode_t mode = 0; char b[4096];
    if (flags & O_CREAT) { va_list a; va_start(a, flags); mode = va_arg(a, mode_t); va_end(a); }
    NEXT(r, "open");
    return r(fix(p, b, sizeof b), flags, mode);
}
/* (the fortified opens cast_shell was built with) */
EXPORT int __open64_2(const char *p, int flags)
{
    static int (*r)(const char *, int);
    char b[4096]; NEXT(r, "__open64_2");
    return r(fix(p, b, sizeof b), flags);
}
EXPORT int __open_2(const char *p, int flags)
{
    static int (*r)(const char *, int);
    char b[4096]; NEXT(r, "__open_2");
    return r(fix(p, b, sizeof b), flags);
}
EXPORT int access(const char *p, int mode)
{
    static int (*r)(const char *, int);
    char b[4096]; NEXT(r, "access");
    return r(fix(p, b, sizeof b), mode);
}
EXPORT int unlink(const char *p)
{
    static int (*r)(const char *);
    char b[4096]; NEXT(r, "unlink");
    return r(fix(p, b, sizeof b));
}
EXPORT int __xstat64(int v, const char *p, struct stat64 *s)
{
    static int (*r)(int, const char *, struct stat64 *);
    char b[4096]; NEXT(r, "__xstat64");
    return r(v, fix(p, b, sizeof b), s);
}
EXPORT int __lxstat64(int v, const char *p, struct stat64 *s)
{
    static int (*r)(int, const char *, struct stat64 *);
    char b[4096]; NEXT(r, "__lxstat64");
    return r(v, fix(p, b, sizeof b), s);
}
EXPORT int __xstat(int v, const char *p, struct stat *s)
{
    static int (*r)(int, const char *, struct stat *);
    char b[4096]; NEXT(r, "__xstat");
    return r(v, fix(p, b, sizeof b), s);
}

/* mkstemp fills the template in place: the file is made under the new name, and the caller's template gets the same six letters,
 * so that its own later calls (unlink, open) are moved the same way */
static int temp(const char *sym, char *t, int flags, int has_flags)
{
    static int (*r1)(char *), (*r2)(char *, int);
    char b[4096];
    int fd;
    if (fix(t, b, sizeof b) == t) {
        if (has_flags) { r2 = dlsym(RTLD_NEXT, sym); return r2(t, flags); }
        r1 = dlsym(RTLD_NEXT, sym); return r1(t);
    }
    if (has_flags) { r2 = dlsym(RTLD_NEXT, sym); fd = r2(b, flags); }
    else { r1 = dlsym(RTLD_NEXT, sym); fd = r1(b); }
    if (fd >= 0) { size_t n = strlen(t), m = strlen(b); if (n >= 6 && m >= 6) memcpy(t + n - 6, b + m - 6, 6); }
    return fd;
}
EXPORT int mkstemp64(char *t) { return temp("mkstemp64", t, 0, 0); }
EXPORT int mkstemp(char *t) { return temp("mkstemp", t, 0, 0); }
EXPORT int mkostemp64(char *t, int flags) { return temp("mkostemp64", t, flags, 1); }
EXPORT int mkostemp(char *t, int flags) { return temp("mkostemp", t, flags, 1); }
