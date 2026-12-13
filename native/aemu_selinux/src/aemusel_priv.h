// SPDX-License-Identifier: GPL-3.0-or-later
#ifndef AEMUSEL_PRIV_H
#define AEMUSEL_PRIV_H

#include <pthread.h>
#include <regex.h>
#include <stdint.h>
#include <stdio.h>

#include <sepol/policydb/avtab.h>
#include <sepol/policydb/conditional.h>
#include <sepol/policydb/ebitmap.h>
#include <sepol/policydb/policydb.h>
#include <sepol/policydb/services.h>
#include <sepol/policydb/sidtab.h>
#include <sepol/policydb/util.h>

#include "../include/aemusel.h"

#define SE_CTX_MAX 512
#define SE_SID_KERNEL 1
#define SE_SID_SECURITY 2
#define SE_SID_UNLABELED 3
#define SE_SID_FS 4
#define SE_SID_FILE 5

/* tasks */
struct se_task {
    int pid;
    char *attr[6];                 /* current, exec, fscreate, keycreate, sockcreate, prev */
    struct se_task *next;
};
enum { SA_CUR, SA_EXEC, SA_FSCREATE, SA_KEYCREATE, SA_SOCKCREATE, SA_PREV };

/* stored labels / attributes of files, keyed by inode */
struct se_lbl {
    unsigned long long ino, dev;
    char *ctx;                     /* security.selinux, NULL if only other attributes */
    struct se_xat *xats;
    struct se_lbl *next;
};
struct se_xat { char *name; void *val; size_t len; struct se_xat *next; };

struct se_fcspec {
    regex_t re;
    char *ctx;
    unsigned type;                 /* S_IFMT bits, 0 = any */
    int prefix_len, has_meta;
};

/*
 * Added 2026-12-12: the access vector cache's statistics (avc/cache_stats, avc/hash_stats, ss/sidtab_hash_stats). A kernel keeps
 * one row of counters per possible CPU and counts every avc_has_perm(); selinuxfs used to print one row of zeros, which an app
 * that compares the rows with the CPUs it sees (Duck Detector's "AVC lookup profile": "row 0 of 1; possible CPUs=8") reads as
 * a kernel whose AVC is bypassed. The decisions made for the guest (se_check) are the lookups; a decision seen before is a hit.
 */
#define SE_AVC_SLOTS 512
#define SE_AVC_CPUS 64
struct se_avcent { uint64_t key; struct se_avcent *next; };
struct se_avc {
    unsigned ncpu;
    uint64_t row[SE_AVC_CPUS][6];        /* lookups hits misses allocations reclaims frees */
    struct se_avcent *cache[SE_AVC_SLOTS];
    unsigned entries;
    struct se_avcent *sids[SE_AVC_SLOTS];  /* the contexts that were turned into SIDs: the SID table's own hash */
    unsigned sid_entries;
};

struct aemusel {
    pthread_mutex_t mu;
    aemusel_cfg cfg;     /* cfg.force_permissive is derived from cfg.mode */

    policydb_t *pdb;
    sidtab_t sidtab;
    uint8_t *blob;
    size_t blob_len;
    uint32_t policyload;
    int enforce, checkreqprot;
    int status_live;     /* the guest has opened the status page: from now on its counters move */
    unsigned avc_threshold;
    unsigned nbools;
    int *bool_pending;

    uint8_t *status, *static_status;

    struct se_task *tasks[256];
    char *boot_ctx;                /* the domain of the guest's init (aemusel_task_boot), the default of tasks without a parent */
    struct se_lbl *lbl[1024];
    char *image_root;              /* host directory of the guest's "/" (aemusel_set_image_root); NULL: unknown */
    FILE *store;
    unsigned store_lines, store_live;

    struct se_fcspec *fc;
    int nfc, fc_skipped;

    struct se_avc avc;
};

/* aemusel.c */
char *se_strdup(const char *s);
void se_avc_flush(aemusel *s);
void se_set_cpu(int cpu);                 /* the CPU the next request of this thread ran on (-1: unknown) */
void se_avc_note(aemusel *s, const char *scon, const char *tcon, const char *tclass);
size_t se_avc_cache_stats(aemusel *s, char *out, size_t cap);
size_t se_avc_hash_stats(aemusel *s, int sidtab, char *out, size_t cap);
void se_log(aemusel *s, const char *fmt, ...);
void se_bind(aemusel *s);
int se_has_policy(aemusel *s);
void se_status_update(aemusel *s, int policy_event);
void se_status_open(aemusel *s);          /* call with s->mu held */
int se_load_policy_locked(aemusel *s, const void *data, size_t len);
int se_class_by_name(aemusel *s, const char *name);
int se_compute_av(aemusel *s, const char *scon, const char *tcon, unsigned cls, struct aemusel_avd *a);
int se_check(aemusel *s, const char *scon, const char *tcon, const char *tclass, const char *perms, const char *extra);
int ctx2sid_pub(aemusel *s, const char *c, uint32_t *sid);
int se_check_security(aemusel *s, int actor_pid, const char *perm);
int se_compute_sid(aemusel *s, int kind, const char *scon, const char *tcon, unsigned cls, const char *name,
                   char **out);

/* task.c */
void se_task_cur(aemusel *s, int pid, char *out, size_t cap);
int aemusel_task_host_shell(aemusel *s, int pid);
const char *se_task_attr(aemusel *s, int pid, int which);
void se_tasks_free(aemusel *s);

/* label.c */
void se_labels_open(aemusel *s);
void se_labels_free(aemusel *s);
const char *se_class_of_mode(unsigned mode);

/* fs.c: aemusel_fh internals live in aemusel_fs.c */

#endif
