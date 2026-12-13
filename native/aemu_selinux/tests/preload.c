// SPDX-License-Identifier: GPL-3.0-or-later
// Test glue: makes this process see a kernel with SELinux by routing the file operations real libselinux does
// (selinuxfs, /proc/<pid>/attr, security.selinux xattrs) to aemusel. It is what an engine's syscall layer does.
#define _GNU_SOURCE
#include "../include/aemusel.h"
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/statfs.h>
#include <sys/statvfs.h>
#include <sys/xattr.h>
#include <unistd.h>

#define MNT "/sys/fs/selinux/"
#define MAXFD 1024
static aemusel *S;
static void *page;
static aemusel_fh *fh[MAXFD];
static char *attr_name[MAXFD];
static long long fpos[MAXFD];
static char attr_buf[MAXFD][600]; static int attr_len[MAXFD], attr_pos[MAXFD];

#define REAL(ret, name, args) static ret (*r_##name) args; if (!r_##name) r_##name = dlsym(RTLD_NEXT, #name)

static void init(void)
{
    if (S) return;
#ifdef RPC
    S = aemusel_client_open(getenv("AEMUSEL_SOCK"));      /* the daemon owns the policy, the tasks and the status page */
    if (!S) { perror("aemusel_client_open"); abort(); }
#else
    aemusel_cfg c = { .mode = AEMUSEL_ENFORCING };
    S = aemusel_new(&c);
    page = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
    aemusel_set_status_page(S, page);
#endif
    aemusel_task_add(S, getpid(), 0);
}
aemusel *test_instance(void) { init(); return S; }

static int is_attr(const char *p, char *which)
{   // /proc/self/attr/X, /proc/thread-self/attr/X, /proc/<n>/attr/X, /proc/self/task/<t>/attr/X
    if (strncmp(p, "/proc/", 6)) return 0;
    const char *a = strstr(p, "/attr/");
    if (!a) return 0;
    strcpy(which, a + 6);
    return 1;
}

static int do_open(const char *path, int flags)
{
    REAL(int, open, (const char *, int, ...));
    char which[32];
    int wr = (flags & O_ACCMODE) != O_RDONLY, fd;
    if (!strncmp(path, MNT, strlen(MNT)) || !strcmp(path, "/sys/fs/selinux")) {
        struct aemusel_stat st;
        const char *rel = path + (strlen(path) > strlen(MNT) - 1 ? strlen(MNT) : strlen(path));
        int rc = aemusel_fs_stat(S, rel, &st);
        if (rc) { errno = -rc; return -1; }
        fd = r_open("/dev/null", O_RDWR);
        if (st.is_dir) return fd;
        aemusel_fh *h;
        rc = aemusel_fs_open(S, getpid(), rel, wr, &h);
        if (rc) { close(fd); errno = -rc; return -1; }
        fh[fd] = h; fpos[fd] = 0;
        return fd;
    }
    if (is_attr(path, which)) {
        fd = r_open("/dev/null", O_RDWR);
        attr_name[fd] = strdup(which);
        attr_len[fd] = -1; attr_pos[fd] = 0;
        return fd;
    }
    return -2;
}

int open(const char *path, int flags, ...)
{
    REAL(int, open, (const char *, int, ...));
    va_list ap; va_start(ap, flags); mode_t m = va_arg(ap, mode_t); va_end(ap);
    init();
    int fd = do_open(path, flags);
    return fd == -2 ? r_open(path, flags, m) : fd;
}
int open64(const char *p, int f, ...) { va_list ap; va_start(ap, f); mode_t m = va_arg(ap, mode_t); va_end(ap); return open(p, f, m); }
int openat(int d, const char *path, int flags, ...)
{
    REAL(int, openat, (int, const char *, int, ...));
    va_list ap; va_start(ap, flags); mode_t m = va_arg(ap, mode_t); va_end(ap);
    init();
    if (path[0] == '/') { int fd = do_open(path, flags); if (fd != -2) return fd; }
    return r_openat(d, path, flags, m);
}
int openat64(int d, const char *p, int f, ...) { va_list ap; va_start(ap, f); mode_t m = va_arg(ap, mode_t); va_end(ap); return openat(d, p, f, m); }

FILE *fopen(const char *path, const char *mode)
{
    REAL(FILE *, fopen, (const char *, const char *));
    if (!strcmp(path, "/proc/filesystems")) { static char t[] = "nodev\tselinuxfs\n"; return fmemopen(t, strlen(t), "r"); }
    return r_fopen(path, mode);
}
FILE *fopen64(const char *p, const char *m) { return fopen(p, m); }

ssize_t read(int fd, void *buf, size_t n)
{
    REAL(ssize_t, read, (int, void *, size_t));
    if (fd >= 0 && fd < MAXFD && fh[fd]) {
        extern off_t lseek(int, off_t, int);
        ssize_t r = aemusel_fs_read(fh[fd], buf, n, fpos[fd]);
        if (r < 0) { errno = (int)-r; return -1; }
        // transactional files: libselinux reads once; plain files: a second read must hit EOF
        fpos[fd] += r;
        return r;
    }
    if (fd >= 0 && fd < MAXFD && attr_name[fd]) {
        if (attr_len[fd] < 0) {
            int l = aemusel_task_get(S, getpid(), attr_name[fd], attr_buf[fd], sizeof attr_buf[fd]);
            attr_len[fd] = l < 0 ? 0 : l;
        }
        int rem = attr_len[fd] - attr_pos[fd];
        if (rem <= 0) return 0;
        if ((size_t)rem > n) rem = (int)n;
        memcpy(buf, attr_buf[fd] + attr_pos[fd], rem);
        attr_pos[fd] += rem;
        return rem;
    }
    return r_read(fd, buf, n);
}
ssize_t pread(int fd, void *buf, size_t n, off_t off)
{
    REAL(ssize_t, pread, (int, void *, size_t, off_t));
    if (fd >= 0 && fd < MAXFD && fh[fd]) { ssize_t r = aemusel_fs_read(fh[fd], buf, n, off); if (r < 0) { errno = (int)-r; return -1; } return r; }
    return r_pread(fd, buf, n, off);
}
ssize_t pread64(int fd, void *buf, size_t n, off_t off) { return pread(fd, buf, n, off); }
off_t lseek(int fd, off_t off, int wh)
{
    REAL(off_t, lseek, (int, off_t, int));
    if (fd >= 0 && fd < MAXFD && (fh[fd] || attr_name[fd])) return 0;
    return r_lseek(fd, off, wh);
}

ssize_t write(int fd, const void *buf, size_t n)
{
    REAL(ssize_t, write, (int, const void *, size_t));
    if (fd >= 0 && fd < MAXFD && fh[fd]) {
        ssize_t r = aemusel_fs_write(fh[fd], buf, n, 0);
        if (r < 0) { errno = (int)-r; return -1; }
        return r;
    }
    if (fd >= 0 && fd < MAXFD && attr_name[fd]) {
        int r = aemusel_task_set(S, getpid(), getpid(), attr_name[fd], buf, n);
        if (r < 0) { errno = -r; return -1; }
        return r;
    }
    return r_write(fd, buf, n);
}
int close(int fd)
{
    REAL(int, close, (int));
    if (fd >= 0 && fd < MAXFD) {
        if (fh[fd]) { aemusel_fs_close(fh[fd]); fh[fd] = NULL; }
        if (attr_name[fd]) { free(attr_name[fd]); attr_name[fd] = NULL; }
    }
    return r_close(fd);
}
void *mmap(void *a, size_t l, int p, int f, int fd, off_t o)
{
    REAL(void *, mmap, (void *, size_t, int, int, int, off_t));
    if (fd >= 0 && fd < MAXFD && fh[fd]) {
        size_t ml; const void *m = aemusel_fs_map(fh[fd], &ml);
        if (m) { page = (void *)m; return (void *)m; }
        errno = ENODEV; return MAP_FAILED;
    }
    return r_mmap(a, l, p, f, fd, o);
}
void *mmap64(void *a, size_t l, int p, int f, int fd, off_t o) { return mmap(a, l, p, f, fd, o); }
int munmap(void *a, size_t l)
{
    REAL(int, munmap, (void *, size_t));
    if (a == page) return 0;
    return r_munmap(a, l);
}
int statfs(const char *p, struct statfs *b)
{
    REAL(int, statfs, (const char *, struct statfs *));
    if (!strncmp(p, "/sys/fs/selinux", 15)) { memset(b, 0, sizeof *b); b->f_type = 0xf97cff8c; return 0; }
    return r_statfs(p, b);
}
int statfs64(const char *p, struct statfs64 *b) { return statfs(p, (struct statfs *)b); }
int fstatfs(int fd, struct statfs *b)
{
    REAL(int, fstatfs, (int, struct statfs *));
    if (fd >= 0 && fd < MAXFD && fh[fd]) { memset(b, 0, sizeof *b); b->f_type = 0xf97cff8c; return 0; }
    return r_fstatfs(fd, b);
}
int access(const char *p, int m)
{
    REAL(int, access, (const char *, int));
    if (!strcmp(p, "/etc/selinux/config")) return 0;   /* the non-Android libselinux wants it; Android's build does not */
    if (!strncmp(p, "/sys/fs/selinux", 15)) { struct aemusel_stat st; return aemusel_fs_stat(S, p + (strlen(p) > 16 ? 16 : strlen(p)), &st) ? -1 : 0; }
    return r_access(p, m);
}

// xattrs on real files: key = (dev, ino)
static int inode_of(const char *path, int fd, struct aemusel_inode *in, char *pb, size_t pbn)
{
    struct stat st;
    memset(in, 0, sizeof *in);
    int rc = fd >= 0 ? fstat(fd, &st) : lstat(path, &st);
    if (rc) return -1;
    in->mode = st.st_mode; in->dev = st.st_dev; in->ino = st.st_ino; in->fstype = "ext4";
    if (path) { snprintf(pb, pbn, "%s", path); in->path = pb; } else in->path = "/unknown";
    return 0;
}
ssize_t lgetxattr(const char *p, const char *n, void *v, size_t s)
{
    REAL(ssize_t, lgetxattr, (const char *, const char *, void *, size_t));
    if (strncmp(n, "security.", 9)) return r_lgetxattr(p, n, v, s);
    init();
    struct aemusel_inode in; char pb[512];
    if (inode_of(p, -1, &in, pb, sizeof pb)) return -1;
    int r = aemusel_xattr_get(S, &in, n, v, s);
    if (r < 0) { errno = -r; return -1; }
    return r;
}
ssize_t getxattr(const char *p, const char *n, void *v, size_t s) { return lgetxattr(p, n, v, s); }
ssize_t fgetxattr(int fd, const char *n, void *v, size_t s)
{
    init();
    struct aemusel_inode in; char pb[512];
    if (inode_of(NULL, fd, &in, pb, sizeof pb)) return -1;
    int r = aemusel_xattr_get(S, &in, n, v, s);
    if (r < 0) { errno = -r; return -1; }
    return r;
}
int lsetxattr(const char *p, const char *n, const void *v, size_t s, int f)
{
    REAL(int, lsetxattr, (const char *, const char *, const void *, size_t, int));
    if (strncmp(n, "security.", 9)) return r_lsetxattr(p, n, v, s, f);
    init();
    struct aemusel_inode in; char pb[512];
    if (inode_of(p, -1, &in, pb, sizeof pb)) return -1;
    int r = !strcmp(n, "security.selinux") ? aemusel_inode_set_label(S, getpid(), &in, v, s) : aemusel_xattr_set(S, &in, n, v, s);
    if (r < 0) { errno = -r; return -1; }
    return 0;
}
int setxattr(const char *p, const char *n, const void *v, size_t s, int f) { return lsetxattr(p, n, v, s, f); }

int statvfs(const char *p, struct statvfs *b)
{
    REAL(int, statvfs, (const char *, struct statvfs *));
    if (!strncmp(p, "/sys/fs/selinux", 15)) { memset(b, 0, sizeof *b); return 0; }
    return r_statvfs(p, b);
}
int statvfs64(const char *p, struct statvfs64 *b) { return statvfs(p, (struct statvfs *)b); }

/* glibc's fortified entry points (the distro libselinux is built with _FORTIFY_SOURCE) */
int __open64_2(const char *p, int f) { return open(p, f, 0); }
int __open_2(const char *p, int f) { return open(p, f, 0); }
ssize_t __read_chk(int fd, void *b, size_t n, size_t bl) { (void)bl; return read(fd, b, n); }

/* directories of the virtual selinuxfs */
#include <dirent.h>
struct fakedir { unsigned magic; char name[64][96]; int isdir[64]; int n, pos; struct dirent de; };
#define FDMAGIC 0xfa4ed1a5u
struct cbarg { struct fakedir *d; };
static int dircb(void *u, const char *name, int is_dir)
{
    struct fakedir *d = ((struct cbarg *)u)->d;
    if (d->n < 64) { snprintf(d->name[d->n], 96, "%s", name); d->isdir[d->n++] = is_dir; }
    return 0;
}
static const char *selrel(const char *p)
{
    if (strncmp(p, "/sys/fs/selinux", 15)) return NULL;
    p += 15;
    while (*p == '/') p++;
    return p;
}
DIR *opendir(const char *path)
{
    REAL(DIR *, opendir, (const char *));
    const char *rel = selrel(path);
    if (!rel) return r_opendir(path);
    init();
    struct fakedir *d = calloc(1, sizeof *d);
    struct cbarg a = { d };
    d->magic = FDMAGIC;
    int rc = aemusel_fs_readdir(S, rel, dircb, &a);
    if (rc) { free(d); errno = -rc; return NULL; }
    return (DIR *)d;
}
struct dirent *readdir(DIR *dp)
{
    REAL(struct dirent *, readdir, (DIR *));
    struct fakedir *d = (struct fakedir *)dp;
    if (d->magic != FDMAGIC) return r_readdir(dp);
    if (d->pos >= d->n) return NULL;
    memset(&d->de, 0, sizeof d->de);
    snprintf(d->de.d_name, sizeof d->de.d_name, "%s", d->name[d->pos]);
    d->de.d_type = d->isdir[d->pos] ? DT_DIR : DT_REG;
    d->pos++;
    return &d->de;
}
struct dirent64 *readdir64(DIR *dp) { return (struct dirent64 *)readdir(dp); }
int closedir(DIR *dp)
{
    REAL(int, closedir, (DIR *));
    if (((struct fakedir *)dp)->magic == FDMAGIC) { free(dp); return 0; }
    return r_closedir(dp);
}
int scandir(const char *path, struct dirent ***nl, int (*sel)(const struct dirent *), int (*cmp)(const struct dirent **, const struct dirent **))
{
    REAL(int, scandir, (const char *, struct dirent ***, int (*)(const struct dirent *), int (*)(const struct dirent **, const struct dirent **)));
    if (!selrel(path)) return r_scandir(path, nl, sel, cmp);
    DIR *d = opendir(path);
    if (!d) return -1;
    struct dirent **out = NULL; int n = 0; struct dirent *e;
    while ((e = readdir(d))) {
        if (sel && !sel(e)) continue;
        out = realloc(out, (n + 1) * sizeof *out);
        out[n] = malloc(sizeof **out); memcpy(out[n], e, sizeof *e); n++;
    }
    closedir(d);
    if (cmp && n) qsort(out, n, sizeof *out, (int (*)(const void *, const void *))cmp);
    *nl = out;
    return n;
}
int scandir64(const char *p, struct dirent64 ***nl, int (*s)(const struct dirent64 *), int (*c)(const struct dirent64 **, const struct dirent64 **)) { return scandir(p, (struct dirent ***)nl, (void *)s, (void *)c); }
