/* Added for AEmulator Plus, 2026-12-22. GPL-3.0. PC test only: stock qemu-arm cannot execve() an ARM program (the app's translator does).
 * LD_PRELOAD: an exec of an ARM ELF goes through $UTEXEC_QEMU -L $UTEXEC_ROOT; a script goes through its ARM interpreter. */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <elf.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

extern char **environ;
int execve(const char *path, char *const argv[], char *const envp[])
{
    static int (*real)(const char *, char *const[], char *const[]);
    if (!real) real = dlsym(RTLD_NEXT, "execve");
    const char *q = getenv("UTEXEC_QEMU"), *root = getenv("UTEXEC_ROOT");
    char full[1024], head[256] = { 0 }, interp[1024];
    if (!q || !root) return real(path, argv, envp);
    size_t rl = strlen(root);
    snprintf(full, sizeof full, "%s%s", strncmp(path, root, rl) ? root : "", path);
    int fd = open(full, O_RDONLY);
    if (fd < 0) return real(path, argv, envp);
    ssize_t n = read(fd, head, sizeof head - 1);
    close(fd);
    char *av[256];
    int a = 0, i = 0;
    av[a++] = (char *)q; av[a++] = "-L"; av[a++] = (char *)root;
    if (n > 20 && !memcmp(head, ELFMAG, 4) && head[18] == EM_ARM) {
        av[a++] = full;
        if (argv[0]) i = 1;
    } else if (n > 2 && head[0] == '#' && head[1] == '!') {
        char *p = head + 2;
        while (*p == ' ') p++;
        char *end = p + strcspn(p, " \n"), *arg = 0;
        if (*end == ' ') { arg = end + 1; arg[strcspn(arg, "\n")] = 0; }
        *end = 0;
        snprintf(interp, sizeof interp, "%s%s", root, p);
        av[a++] = interp;
        if (arg && *arg) av[a++] = arg;
        av[a++] = full;
        if (argv[0]) i = 1;
    } else
        return real(path, argv, envp);
    for (; argv[i] && a < 255; i++) av[a++] = argv[i];
    av[a] = 0;
    return real(q, av, envp);
}
int execv(const char *p, char *const a[]) { return execve(p, a, environ); }
int execvpe(const char *f, char *const a[], char *const e[])
{
    if (strchr(f, '/')) return execve(f, a, e);
    const char *path = getenv("PATH"), *root = getenv("UTEXEC_ROOT");
    for (const char *p = path ? path : "/usr/bin:/bin"; *p;) {
        size_t n = strcspn(p, ":");
        char c[512], g[1024];
        snprintf(c, sizeof c, "%.*s/%s", (int)n, p, f);
        snprintf(g, sizeof g, "%s%s", root ? root : "", c);
        if (!access(g, X_OK)) return execve(c, a, e);
        p += n + (p[n] == ':');
    }
    return execve(f, a, e);
}
int execvp(const char *f, char *const a[]) { return execvpe(f, a, environ); }
