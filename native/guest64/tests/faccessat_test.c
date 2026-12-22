// Host test of the image-root faccessat fallback (x86-64 host, real files).
//
// Android 16 / Samsung (upstream issue #250): libeffectsconfig looks for audio_effects.xml with access(path, R_OK).
// The runner translates the guest's path into the image root on the host, where the parent directory is the app's own
// and the kernel answers the probe with EACCES / ENOENT although openat() serves the file. audioserver then aborts
// ("Failed to load XML effect configuration"), system_server is watchdog-killed and zygote restarts in a loop.
//
// The runner's answer: a read / execute probe that failed so is answered by opening the file
// (access_by_open in native/guest64/<api>/run64.c). The helpers and the decision come out of run64.c's own text, so
// the test follows the source. Build/run:  sh tests/faccessat_test.sh [api]
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <fcntl.h>
#include <errno.h>
#include <sys/stat.h>
#include <sys/syscall.h>
typedef unsigned long u64; typedef long i64; typedef unsigned int u32; typedef unsigned short u16; typedef unsigned char u8;
#define S0(n) sc(n, 0, 0, 0, 0, 0, 0)
#define S1(n, a) sc(n, (long)(a), 0, 0, 0, 0, 0)
#define S2(n, a, b) sc(n, (long)(a), (long)(b), 0, 0, 0, 0)
#define S3(n, a, b, c) sc(n, (long)(a), (long)(b), (long)(c), 0, 0, 0)
#define S4(n, a, b, c, d) sc(n, (long)(a), (long)(b), (long)(c), (long)(d), 0, 0)
#define S5(n, a, b, c, d, e) sc(n, (long)(a), (long)(b), (long)(c), (long)(d), (long)(e), 0)
#define S6(n, a, b, c, d, e, f) sc(n, (long)(a), (long)(b), (long)(c), (long)(d), (long)(e), (long)(f))
static long sc(long, long, long, long, long, long, long);
#include "enums.inc"

#define PATH_MAX 4096
struct kstat { u64 st_dev, st_ino; u32 st_mode, st_nlink, st_uid, st_gid; u64 st_rdev, __pad1; i64 st_size; int st_blksize, __pad2; i64 st_blocks; i64 at, atn, mt, mtn, ct, ctn; u32 __u4, __u5; };
static char g_root[512]; static u64 g_rootlen;

// The runner's own helpers (cut out of run64.c by the script).
#include "helpers.inc"

// The mocked kernel: the image root is a directory the phone's kernel does not let a probe through, so a probe of a
// file under it comes back EACCES / ENOENT although openat() serves it. g_probe_errno says which of the two.
static int g_probe_errno;

static long sc(long nr, long a, long b, long c, long d, long e, long f) {
    long r;
    switch (nr) {
    case NR_openat: r = openat((int)a, (char *)b, (int)c, (int)d); break;
    case NR_close: r = close((int)a); break;
    case NR_faccessat: {
        // the probe of a path under the image root fails the way the phone's kernel fails it; everywhere else the
        // real answer stands
        const char *p = (const char *)b;
        if (g_probe_errno && p && strncmp(p, g_root, g_rootlen) == 0) { errno = g_probe_errno; r = -1; break; }
        r = faccessat((int)a, p, (int)c, 0);
        break;
    }
    case NR_newfstatat: {
        struct stat s;
        // the runner asks for the mode of an open descriptor with an empty path (AT_EMPTY_PATH)
        if (b && !*(char *)b) r = fstat((int)a, &s);
        else r = fstatat((int)a, (char *)b, &s, (int)d);
        if (r == 0) { struct kstat *k = (struct kstat *)c; memset(k, 0, sizeof *k); k->st_mode = s.st_mode; k->st_size = s.st_size; }
        break;
    }
    default: fprintf(stderr, "sc: unmocked syscall %ld\n", nr); abort();
    }
    return r < 0 ? -errno : r;
}

static int fails;
#define CHECK(c) do { if (!(c)) { fprintf(stderr, "FAIL line %d: %s\n", __LINE__, #c); fails++; } } while (0)

// The runner's decision, as it stands in run64.c (cut out of it by the script).
static long faccessat_probe(const char *h1, long mode) {
    long a[4] = { -100 /* AT_FDCWD */, 0, mode, 0 };
    long nr = NR_faccessat;
#include "decision.inc"
}

int main(void) {
    // an image root the probe cannot walk into: the phone's kernel answers EACCES / ENOENT for the files under it
    char dir[] = "/tmp/faccessat-test-XXXXXX";
    if (!mkdtemp(dir)) { perror("mkdtemp"); return 1; }
    snprintf(g_root, sizeof g_root, "%s/root", dir);
    g_rootlen = strlen(g_root);
    if (mkdir(g_root, 0755)) { perror("mkdir"); return 1; }
    char p[PATH_MAX];
    snprintf(p, sizeof p, "%s/audio_effects.xml", g_root);
    int fd = open(p, O_CREAT | O_WRONLY, 0644);
    if (fd < 0) { perror("open"); return 1; }
    write(fd, "<audio_effects_conf version=\"2.0\"/>\n", 34);
    close(fd);
    snprintf(p, sizeof p, "%s/noexec", g_root);
    fd = open(p, O_CREAT | O_WRONLY, 0644);      // readable, not executable
    if (fd < 0) { perror("open"); return 1; }
    close(fd);
    snprintf(p, sizeof p, "%s/runner", g_root);
    fd = open(p, O_CREAT | O_WRONLY, 0755);      // readable and executable
    if (fd < 0) { perror("open"); return 1; }
    close(fd);

    // the guest's path is translated into the image root
    char host[PATH_MAX];
    snprintf(host, sizeof host, "%s/audio_effects.xml", g_root);
    char host_noexec[PATH_MAX];
    snprintf(host_noexec, sizeof host_noexec, "%s/noexec", g_root);
    char host_exec[PATH_MAX];
    snprintf(host_exec, sizeof host_exec, "%s/runner", g_root);
    char host_missing[PATH_MAX];
    snprintf(host_missing, sizeof host_missing, "%s/absent.xml", g_root);
    char outside[PATH_MAX];
    snprintf(outside, sizeof outside, "%s/elsewhere", dir);

    // 1. the phone's kernel answers the probe with EACCES: the file is readable, so the probe must succeed
    g_probe_errno = EACCES;
    CHECK(faccessat_probe(host, 4 /* R_OK */) == 0);
    // 2. and with ENOENT (issue #250): the same answer, the file exists
    g_probe_errno = ENOENT;
    CHECK(faccessat_probe(host, 4 /* R_OK */) == 0);
    // 3. a file the image does not have keeps the kernel's error: it does not open either
    CHECK(faccessat_probe(host_missing, 4 /* R_OK */) == -ENOENT);
    // 4. a path outside the image root keeps the kernel's error
    CHECK(faccessat_probe(outside, 4 /* R_OK */) == -ENOENT);
    // 5. a write probe is not answered by opening the file (the semantics of W_OK stay the kernel's)
    CHECK(faccessat_probe(host, 2 /* W_OK */) == -ENOENT);
    // 6. an execute probe needs an execute bit: a readable file without one keeps the kernel's error
    CHECK(faccessat_probe(host_noexec, 1 /* X_OK */) == -ENOENT);
    // 7. an execute probe of an executable file succeeds
    CHECK(faccessat_probe(host_exec, 1 /* X_OK */) == 0);
    // 8. a read probe of an executable file succeeds as well
    CHECK(faccessat_probe(host_exec, 4 /* R_OK */) == 0);
    // 9. outside the image root the answer stays the kernel's
    g_probe_errno = 0;
    CHECK(faccessat_probe(outside, 4 /* R_OK */) == -ENOENT);

    // the tree is left as it was found
    unlink(host); unlink(host_noexec); unlink(host_exec); rmdir(g_root); rmdir(dir);
    if (fails) { fprintf(stderr, "%d check(s) failed\n", fails); return 1; }
    printf("faccessat fallback: all checks passed\n");
    return 0;
}
