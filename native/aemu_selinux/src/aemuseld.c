// SPDX-License-Identifier: GPL-3.0-or-later
// aemuseld: the SELinux daemon of one emulated boot.
//   aemuseld --sock PATH [--mode permissive|enforcing|disabled] [--initial-enforce 0|1] [--policy FILE | --cil FILE...] [--init-pid N] [--tree DIR]
//            [--permissive-init]
//            [--label-store FILE] [--file-contexts FILE]... [--log FILE] [--policyvers N]
#define _GNU_SOURCE
#include "../include/aemusel.h"
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <signal.h>
#include <pthread.h>
#include <sys/stat.h>
#include <fcntl.h>
#include <unistd.h>

/*
 * --tree DIR: the directory the native engine shows as /sys/fs/selinux. The runner answers the files from the daemon but reads
 * directories (class/, booleans/, ...) from the image, so they are made here as placeholders (empty files; every open of one
 * goes to the daemon) and again whenever the policy changes.
 */
struct tree { aemusel *s; const char *dir; };

struct listing { char names[600][96]; int isdir[600]; int n; };
static int list_cb(void *u, const char *name, int is_dir)
{
    struct listing *l = u;
    if (l->n < 600 && strlen(name) < 96 && !strchr(name, '/') && name[0] != '.') { strcpy(l->names[l->n], name); l->isdir[l->n++] = is_dir; }
    return 0;
}

static void tree_dir(aemusel *s, const char *rel, const char *host, int depth)
{
    struct listing *l = calloc(1, sizeof *l);                    /* 57 KB: not on a small thread stack */
    char sub[1024], h2[4096];
    if (!l || depth > 4) { free(l); return; }
    if (aemusel_fs_readdir(s, rel, list_cb, l) != 0) { free(l); return; }
    mkdir(host, 0755);
    for (int i = 0; i < l->n; i++) {
        snprintf(h2, sizeof h2, "%s/%s", host, l->names[i]);
        if (l->isdir[i]) {
            snprintf(sub, sizeof sub, "%s%s%s", rel, rel[0] ? "/" : "", l->names[i]);
            tree_dir(s, sub, h2, depth + 1);
        } else {
            int fd = open(h2, O_WRONLY | O_CREAT, 0644);
            if (fd >= 0) close(fd);
        }
    }
    free(l);
}

/* mkdir -p of the directories above [path]: an image older than Android 10 has no /sys/fs to put selinuxfs in */
static void make_parents(const char *path)
{
    char p[4096];
    snprintf(p, sizeof p, "%s", path);
    for (char *q = p + 1; *q; q++)
        if (*q == '/') { *q = 0; mkdir(p, 0755); *q = '/'; }
}

static uint32_t tree_generation(aemusel *s) { return aemusel_policy_generation(s); }

static FILE *logf_;

static void se_note(const char *dir) { if (logf_) { fprintf(logf_, "aemuseld: cannot make %s: %s\n", dir, strerror(errno)); fflush(logf_); } }

static void *tree_thread(void *a)
{
    struct tree *t = a;
    uint32_t seen = tree_generation(t->s);                       /* main() made the first tree */
    for (;;) {
        usleep(300000);
        uint32_t gen = tree_generation(t->s);
        if (gen != seen) { seen = gen; tree_dir(t->s, "", t->dir, 0); }
    }
    return NULL;
}
#include "aemusel_cil.h"

static void logline(void *u, const char *l)
{
    (void)u;
    if (logf_) { fprintf(logf_, "%s\n", l); fflush(logf_); }
}

int main(int argc, char **argv)
{
    aemusel_cfg cfg = { 0 };
    const char *sock = NULL, *policy = NULL, *fcs[16], *cils[16];
    int ncil = 0;
    int nfc = 0, init_pid = 0;
    const char *tree = NULL;
    logf_ = stderr;
    /* 2026-12-11: nothing in the guest writes selinuxfs/enforce (the engines start the services themselves, there is no init
     * that does setenforce 1 after load), so an ENFORCING daemon has to start enforcing; the guest reads this value */
    cfg.initial_enforce = 1;
    for (int i = 1; i < argc; i++) {
        const char *a = argv[i], *v = i + 1 < argc ? argv[i + 1] : NULL;
        if (!strcmp(a, "--sock") && v) sock = argv[++i];
        else if (!strcmp(a, "--mode") && v) {
            v = argv[++i];
            cfg.mode = !strcmp(v, "enforcing") ? AEMUSEL_ENFORCING : !strcmp(v, "disabled") ? AEMUSEL_DISABLED : AEMUSEL_PERMISSIVE;
        }
        else if (!strcmp(a, "--initial-enforce") && v) cfg.initial_enforce = atoi(argv[++i]);
        else if (!strcmp(a, "--status-from-boot")) cfg.status_from_boot = 1;
        else if (!strcmp(a, "--permissive-init")) cfg.permissive_init = 1;
        else if (!strcmp(a, "--policyvers") && v) cfg.policyvers = atoi(argv[++i]);
        else if (!strcmp(a, "--policy") && v) policy = argv[++i];
        else if (!strcmp(a, "--cil") && v && ncil < 16) cils[ncil++] = argv[++i];
        else if (!strcmp(a, "--label-store") && v) cfg.label_store = argv[++i];
        else if (!strcmp(a, "--file-contexts") && v && nfc < 16) fcs[nfc++] = argv[++i];
        else if (!strcmp(a, "--tree") && v) tree = argv[++i];
        else if (!strcmp(a, "--init-pid") && v) init_pid = atoi(argv[++i]);
        else if (!strcmp(a, "--log") && v) { logf_ = fopen(argv[++i], "a"); }
        else { fprintf(stderr, "usage: aemuseld --sock PATH [--mode permissive|enforcing|disabled] ...\n"); return 2; }
    }
    if (!sock) { fprintf(stderr, "aemuseld: --sock is required\n"); return 2; }
    signal(SIGPIPE, SIG_IGN);
    cfg.log = logline;
    aemusel *s = aemusel_new(&cfg);
    if (!s) return 1;
    if (policy && cfg.mode != AEMUSEL_DISABLED) {
        FILE *f = fopen(policy, "rb");
        if (f) {
            fseek(f, 0, SEEK_END); long n = ftell(f); rewind(f);
            void *b = n > 0 ? malloc((size_t)n) : NULL;
            if (b && fread(b, 1, (size_t)n, f) == (size_t)n) {
                int rc = aemusel_load_policy(s, b, (size_t)n);
                if (rc) {
                    char m[160];
                    snprintf(m, sizeof m, "aemuseld: the policy file was not loaded (error %d): the guest runs with no policy", rc);
                    logline(NULL, m);
                }
            } else logline(NULL, "aemuseld: the policy file could not be read from disk");
            free(b); fclose(f);
        } else logline(NULL, "aemuseld: the policy file cannot be opened");
    }
    if (!policy && ncil && cfg.mode != AEMUSEL_DISABLED) {     /* split policy: compile it, as init would */
        void *b = NULL;
        size_t n = 0;
        if (aemusel_compile_cil(cils, ncil, &b, &n) || aemusel_load_policy(s, b, n)) {
            fprintf(stderr, "aemuseld: the CIL policy did not compile or load\n");
            return 1;
        }
        fprintf(stderr, "aemuseld: compiled %d CIL file(s) into a %zu byte policy\n", ncil, n);
        free(b);
    }
    if (init_pid > 0 && cfg.mode != AEMUSEL_DISABLED) aemusel_task_boot(s, init_pid, NULL);   /* the guest's init */
    for (int i = 0; i < nfc; i++) aemusel_load_file_contexts(s, fcs[i]);
    if (tree && cfg.mode != AEMUSEL_DISABLED) {
        static struct tree t;
        /* the tree is <image root>/sys/fs/selinux */
        static const char sfs[] = "/sys/fs/selinux";
        size_t tl = strlen(tree), sl = sizeof sfs - 1;
        if (tl > sl && !strcmp(tree + tl - sl, sfs)) {
            char *root = strndup(tree, tl - sl);
            aemusel_set_image_root(s, root);
            free(root);
        }
        pthread_t th;
        t.s = s; t.dir = tree;
        make_parents(tree);
        tree_dir(s, "", tree, 0);                                /* complete before the first client can connect */
        struct stat st;
        if (stat(tree, &st) != 0) se_note(tree);
        pthread_attr_t at;
        pthread_attr_init(&at);
        pthread_attr_setstacksize(&at, 1 << 20);
        if (pthread_create(&th, &at, tree_thread, &t) == 0) pthread_detach(th);
    }
    int rc = aemusel_serve(s, sock);
    fprintf(stderr, "aemuseld: %s\n", strerror(-rc));
    return 1;
}
