// SPDX-License-Identifier: GPL-2.0-or-later
//
// aemusel: a policy-driven SELinux "kernel" for the AEmulator engines.
//
// Real SELinux lives in the kernel and cannot run on the phone. Everything Android's userspace (init, libselinux,
// servicemanager, installd, zygote, system_server ...) asks of the kernel is answered here from the firmware's own
// binary policy: the selinuxfs tree, /proc/<pid>/attr/..., security.selinux xattrs, domain transitions at exec, file
// labels at creation and SO_PEERSEC contexts. Decisions come from libsepol (LGPL-2.1+, third_party/libsepol), which
// evaluates the same policydb the Linux kernel's security server does.
//
// One instance per emulated "boot". It is not tied to qemu: the engines forward the guest's file/proc/xattr/exec
// events to it (directly, or through aemusel_rpc.h when the engine has several processes).
//
// All functions are thread-safe (one big lock). Strings are NUL-terminated; sizes returned include the NUL for
// contexts, as the kernel's do. Errors are -errno.
#ifndef AEMUSEL_H
#define AEMUSEL_H

#include <stddef.h>
#include <stdint.h>
#include <sys/types.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct aemusel aemusel;

typedef void (*aemusel_log_fn)(void *user, const char *line);

/* The VM setting "SELinux" (OS behavior). */
enum {
    AEMUSEL_PERMISSIVE = 0,    /* the guest runs its policy and can even setenforce 1, but nothing is ever denied:
                                  every decision carries the permissive flag and "enforce" reads back what it wrote */
    AEMUSEL_ENFORCING = 1,     /* real enforcement: denials are real (userspace AVCs, exec, labels, selinuxfs) */
    AEMUSEL_DISABLED = 2,      /* no SELinux in the kernel: no selinuxfs, no labels, nothing to ask */
};

typedef struct aemusel_cfg {
    int mode;                  /* AEMUSEL_* */
    int policyvers;            /* what /sys/fs/selinux/policyvers reports; 0 = 33 (what libsepol can read) */
    int initial_enforce;       /* ENFORCING: value of "enforce" before init writes it (a kernel boots with what the
                                  command line says; Android's init then sets it from ro.boot.selinux) */
    int force_permissive;      /* internal: derived from mode */
    int checkreqprot;
    int permissive_init;       /* mark the domain of init permissive in every binary policy loaded (the engine's own programs run in it) */
    int status_from_boot;      /* kernels >= 6.10: the status page's counters include the boot's events (see se_status_update) */
    const char *label_store;   /* file that keeps security.selinux labels across boots; NULL = memory only */
    aemusel_log_fn log;        /* "avc:  denied ..." lines and notices (may be NULL) */
    void *log_user;
} aemusel_cfg;

aemusel *aemusel_new(const aemusel_cfg *cfg);
void aemusel_free(aemusel *s);

/* ------------------------------------------------------------------ policy */

/* The "load" file: replace the policy. A policy that cannot be read keeps the old one. */
int aemusel_load_policy(aemusel *s, const void *data, size_t len);
int aemusel_policy_loaded(aemusel *s);
/* Not through the client: how many times a policy was loaded or booleans committed (the status page may not show it). */
uint32_t aemusel_policy_generation(aemusel *s);

/* ---- daemon ---------------------------------------------------------------------------------------------------
 * One instance serves every guest process (and every engine) of a boot over a unix socket. The same API below is
 * available to a client process through libaemusel_client.a: aemusel_client_open() returns an aemusel* whose
 * calls go over the socket. (Not available through the client: aemusel_new, aemusel_policy_blob.) */
int aemusel_serve(aemusel *s, const char *sock_path);               /* blocks; returns only on error */
int aemusel_serve_thread(aemusel *s, const char *sock_path);        /* listens in a background thread */
aemusel *aemusel_client_open(const char *sock_path);                /* NULL on failure (errno set) */
/* Client only: the shared status page file (owned by the client; dup it, reopen it read-only to give it to a guest). -1 if none. */
int aemusel_status_fd(aemusel *c);
int aemusel_mode(aemusel *s);
/* "policy" file contents (the binary policy as loaded). */
const void *aemusel_policy_blob(aemusel *s, size_t *len);

/* ------------------------------------------------------------------ decisions */

struct aemusel_avd {
    uint32_t allowed, decided, auditallow, auditdeny, seqno, flags;
};
#define AEMUSEL_AVD_PERMISSIVE 1u

/* canonicalise a context ("context" file). Returns length with NUL. */
int aemusel_canon_context(aemusel *s, const char *in, size_t inlen, char *out, size_t cap);
int aemusel_class_index(aemusel *s, const char *tclass);   /* 0 if unknown */
int aemusel_compute_av(aemusel *s, const char *scon, const char *tcon, unsigned tclass, struct aemusel_avd *avd);
/* kernel-side object check: perms is a space separated list. 0 allowed; -EACCES denied (also logged). */
int aemusel_check(aemusel *s, const char *scon, const char *tcon, const char *tclass, const char *perms,
                  const char *audit_extra);
/* enforcement as the guest set it (the "enforce" file) */
int aemusel_enforcing(aemusel *s);

/* ioctl / xperms (policy version 30+): 1 allowed, 0 not. *known = 0 when no xperm rule exists for the pair. */
int aemusel_ioctl_allowed(aemusel *s, const char *scon, const char *tcon, const char *tclass, unsigned cmd);

/* ------------------------------------------------------------------ selinuxfs (virtual /sys/fs/selinux) */

struct aemusel_stat {
    int is_dir, is_chr;
    unsigned mode;             /* permission bits */
    unsigned long long size;
    unsigned long long ino;
};
typedef struct aemusel_fh aemusel_fh;

int aemusel_fs_stat(aemusel *s, const char *rel, struct aemusel_stat *st);
int aemusel_fs_readdir(aemusel *s, const char *rel, int (*cb)(void *u, const char *name, int is_dir), void *u);
int aemusel_fs_open(aemusel *s, int actor_pid, const char *rel, int writable, aemusel_fh **out);
ssize_t aemusel_fs_read(aemusel_fh *h, void *buf, size_t n, long long off);
ssize_t aemusel_fs_write(aemusel_fh *h, const void *buf, size_t n, long long off);
/* status page / policy for mmap(): pointer valid until close. */
const void *aemusel_fs_map(aemusel_fh *h, size_t *len);
void aemusel_fs_close(aemusel_fh *h);
/* The status page is kept in the buffer the engine gives (e.g. a shared mapping); 4096 bytes. */
void aemusel_set_status_page(aemusel *s, void *page);

/* ------------------------------------------------------------------ tasks (/proc/<pid>/attr/...) */

#define AEMUSEL_NO_NEW_PRIVS 1u
#define AEMUSEL_NOSUID       2u

int aemusel_task_add(aemusel *s, int pid, int parent_pid);      /* fork/clone; parent <= 0: a new "kernel" task */
void aemusel_task_del(aemusel *s, int pid);
int aemusel_task_exists(aemusel *s, int pid);
/* which: current, exec, fscreate, keycreate, sockcreate, prev. Returns length with NUL, 0 when unset. */
int aemusel_task_get(aemusel *s, int pid, const char *which, char *out, size_t cap);
int aemusel_task_set(aemusel *s, int pid, int actor_pid, const char *which, const char *val, size_t len);
/* execve of a file labelled file_ctx: applies the domain transition (setexeccon / type_transition) and the
   process:transition, file:entrypoint, file:execute_no_trans checks. *newctx is the context after the exec. */
/* Privileged, for the daemon's own startup (not on the wire): the task starts in the given context, or in the "init"
   initial SID's when ctx is NULL, with no checks, as the kernel's first process gets it. */
int aemusel_task_boot(aemusel *s, int pid, const char *ctx);
/* where the guest's "/" is on the host: lets a file in an app's data directory inherit that directory's label */
void aemusel_set_image_root(aemusel *s, const char *root);
int aemusel_task_exec(aemusel *s, int pid, const char *file_ctx, unsigned flags, char *newctx, size_t cap);

/* ------------------------------------------------------------------ files */

struct aemusel_inode {
    const char *path;          /* guest path (relative to the image root, leading '/') for file_contexts matching */
    unsigned mode;             /* st_mode */
    unsigned long long dev, ino;
    const char *fspath;        /* path inside that filesystem for genfscon ("/sys/kernel/x" on proc); NULL = path */
    const char *fstype;        /* guest filesystem type for genfscon/fs_use ("ext4", "proc", "tmpfs" ...) or NULL */
};

/* the label getxattr("security.selinux") shows. Returns length with NUL. */
int aemusel_inode_label(aemusel *s, const struct aemusel_inode *in, char *out, size_t cap);
/* setxattr("security.selinux"): relabelfrom/relabelto/associate checks, then stored. */
int aemusel_inode_set_label(aemusel *s, int pid, const struct aemusel_inode *in, const char *val, size_t len);
/* label of a file about to be created in a directory labelled dir_ctx (fscreate, else type_transition by name). */
int aemusel_inode_create_label(aemusel *s, int pid, const char *dir_ctx, unsigned mode, const char *name,
                               char *out, size_t cap);
/* The file is gone (unlink of the last link) or moved: drop its stored label. */
void aemusel_inode_forget(aemusel *s, unsigned long long dev, unsigned long long ino);
/* load file_contexts (text form) used for files that carry no stored label. Returns number of specs. */
int aemusel_load_file_contexts(aemusel *s, const char *path);
void aemusel_clear_file_contexts(aemusel *s);
/* other security.* / user.* attributes the kernel keeps for a file (restorecon_last ...). */
int aemusel_xattr_get(aemusel *s, const struct aemusel_inode *in, const char *name, void *buf, size_t cap);
int aemusel_xattr_set(aemusel *s, const struct aemusel_inode *in, const char *name, const void *v, size_t n);
int aemusel_xattr_remove(aemusel *s, const struct aemusel_inode *in, const char *name);
int aemusel_xattr_list(aemusel *s, const struct aemusel_inode *in, char *buf, size_t cap);

/* ------------------------------------------------------------------ sockets */

/* The class name of socket(domain, type, protocol). */
const char *aemusel_socket_class(aemusel *s, int domain, int type, int protocol);
/* context of a new socket made by pid (sockcreate, else the transition rule). */
int aemusel_socket_label(aemusel *s, int pid, int domain, int type, int protocol, char *out, size_t cap);

#ifdef __cplusplus
}
#endif
#endif
