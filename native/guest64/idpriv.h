// Added 2026-12-09: who may change the ids, and which SELinux context an app process shows.
//
// Before, every set*uid()/set*gid() of the guest simply succeeded, so an app process (uid 10100) that called setresuid(10000) got
// the other uid, where a phone answers EPERM (the "setresuid privilege change" / "susfsSideChannel" tests of the detectors).
// And /proc/<pid>/attr/current read "u:r:su:s0" for every process, an app's included (the "self SELinux context" /
// "selfProcessIoc" tests: "the app already runs in the KernelSU su domain").
//
// The rule is the kernel's: a process with CAP_SETUID/CAP_SETGID may set any id; one without may only set an id to one it already
// has. Who has the capability: uid below 10000 (root, system, shell... the services of the image, as before), and an app / WebView
// zygote, which the framework gives CAP_SETUID/CAP_SETGID through capset() to be able to start its isolated children. A plain app
// does a capset() without them after its setresuid(), which is what takes the capability away here (idp_capset). A process that
// never made a capset() call, and has an app uid, has not got it.
//
// Included by each run64.c just before trap2_base(); it needs g_uid, g_gid (and nothing else of the file).
#ifndef AEMU_IDPRIV_H
#define AEMU_IDPRIV_H

#define IDP_CAP_SETGID 6
#define IDP_CAP_SETUID 7

static int g_idp_perm = -1;      // the process may hold CAP_SETUID/SETGID at all: it started as root/system (the zygote it was forked from) and has not dropped them
static int g_idp_setid_cap;      // 1: capset() left it CAP_SETUID and CAP_SETGID (an app / WebView zygote, to start isolated children)

static void idp_init(int uid) { if (g_idp_perm < 0) g_idp_perm = uid < 10000; }     // first use: still the zygote's ids

// capset(header, data): data = struct { u32 effective, permitted, inheritable; } [2]; CAP_SETUID/CAP_SETGID are in the low words.
// A process that is not allowed them (a plain app: its capset() asks for none, and after that it can never get them back) stays without.
static void idp_capset(int uid, const void *data) {
    idp_init(uid);
    if (!data) return;
    const unsigned *d = (const unsigned *)data;
    unsigned want = (1u << IDP_CAP_SETUID) | (1u << IDP_CAP_SETGID);
    int perm = g_idp_perm && (d[1] & want) == want;
    g_idp_setid_cap = perm;
    g_idp_perm = perm;
}

// may this process set ids freely? (uid below 10000: root, system, shell... the services of the image, as before)
static int idp_priv(int cur_uid) { idp_init(cur_uid); return cur_uid < 10000 || g_idp_setid_cap; }

// an unprivileged call may only name ids the process already has (-1 = leave as it is)
static int idp_same(int v, int r, int e) { return v == -1 || v == r || v == e; }
static int idp_ok3(int cur_uid, int r, int e, int a0, int a1, int a2) {
    return idp_priv(cur_uid) || (idp_same(a0, r, e) && idp_same(a1, r, e) && idp_same(a2, r, e));
}

// --- the SELinux context of an app (appId = uid % 100000): the categories follow the AOSP seapp_contexts (levelFrom=all):
// c<appId & 0xff>, c<256 + ((appId >> 8) & 3)>, c<512 + (user & 0xff)>, c<768 + ((user >> 8) & 3)>.
// 0: the uid is not an app's (keep the legacy context), else the length of the line (with the newline) written to [out].
static void idp_put(char **o, const char *s) { while (*s) *(*o)++ = *s++; }
static void idp_putn(char **o, unsigned v) {
    char t[12]; int n = 0;
    do { t[n++] = (char)('0' + v % 10); v /= 10; } while (v);
    while (n) *(*o)++ = t[--n];
}
static unsigned idp_context(char *out, unsigned uid, int zygote) {
    unsigned user = uid / 100000, app = uid % 100000;
    char *o = out;
    if (app >= 90000 && app <= 99999) {                       // isolated process
        idp_put(&o, "u:r:isolated_app:s0:c"); idp_putn(&o, 512 + (user & 0xff));
        idp_put(&o, ",c"); idp_putn(&o, 768 + ((user >> 8) & 3));
    } else if (app >= 10000 && app <= 19999) {                // an application
        unsigned id = app - 10000;
        idp_put(&o, zygote ? "u:r:app_zygote:s0:c" : "u:r:untrusted_app:s0:c");
        if (zygote) { idp_putn(&o, 512 + (user & 0xff)); idp_put(&o, ",c"); idp_putn(&o, 768 + ((user >> 8) & 3)); }
        else {
            idp_putn(&o, id & 0xff); idp_put(&o, ",c"); idp_putn(&o, 256 + ((id >> 8) & 3));
            idp_put(&o, ",c"); idp_putn(&o, 512 + (user & 0xff)); idp_put(&o, ",c"); idp_putn(&o, 768 + ((user >> 8) & 3));
        }
    } else return 0;
    *o++ = '\n'; *o = 0;
    return (unsigned)(o - out);
}

// which process a /proc path is about, for /proc/<pid>/attr/current: 0 = this one (self, thread-self, own pid), else the pid
static long idp_attr_pid(const char *path, long mypid) {
    const char *p = path + 6;                                 // after "/proc/"
    if (p[0] >= '1' && p[0] <= '9') {
        long v = 0;
        while (*p >= '0' && *p <= '9') v = v * 10 + (*p++ - '0');
        return v == mypid ? 0 : v;
    }
    return 0;                                                 // self/..., thread-self/...
}

// The text of /proc/<path>/attr/current: an app's own context, else the legacy "u:r:su:s0" (root and the services of the image).
// IDP_OTHER_UID(pid, &uid) is defined by the runner that can read the ids another process left (ids_put/ids_read), else 0.
static unsigned idp_attr_line(char *out, const char *path) {
    long mypid = S0(NR_getpid), pid = idp_attr_pid(path, mypid);
    unsigned uid = (unsigned)g_uid; int zy = g_idp_setid_cap, known = 1;
    if (pid) {
        known = 0; zy = 0;
#ifdef IDP_HAVE_IDS
        { u64 id[2]; if (ids_read(pid, id)) { uid = (unsigned)id[0]; known = 1; } }
#endif
    }
    unsigned n = known ? idp_context(out, uid, zy) : 0;
    if (!n) { const char *s = "u:r:su:s0\n"; n = 10; for (unsigned i = 0; i <= n; i++) out[i] = s[i]; }
    return n;
}

// Added 2026-12-12: stat() of /proc/<pid>/attr/current. It was answered with an all-zero struct (device 0, inode 0, owner root and
// every time 1970): a detector that compares the node's ctime with the clock got "now minus fifty-seven years" (Duck Detector's
// SELinux card: "attr/current ctime delta ns=-1797026762467877417", the NativeTest bit that reads as SELinux Hide). A kernel's proc
// inode is a regular file, mode 0666, size 0 (proc files are empty to stat), one link, made when the task's /proc entry was first
// looked up. The phone has the same node: its device, inode and times are kept (the guest sees the same numbers every time it asks);
// the owner is the guest task's (the phone's answer is the app's uid, which the guest does not use for an app process). Where the phone
// refuses the stat (an Android 17 host's policy), /proc/<pid> gives the times, and failing that the clock.
static void idp_attr_stat(struct kstat *st, const char *path) {
    long r = S4(NR_newfstatat, AT_FDCWD, path, st, 0);
    if (r != 0) {
        char d[48]; u64 n = slen(path); n = n > 13 ? n - 13 : 0; if (n > sizeof d - 1) n = sizeof d - 1;
        memcpy(d, path, n); d[n] = 0;
        r = n ? S4(NR_newfstatat, AT_FDCWD, d, st, 0) : -1;
        if (r != 0) {
            struct { i64 s, n; } ts = { 0, 0 };
            memset(st, 0, sizeof *st);
            S2(113 /* clock_gettime, aarch64 */, 5 /* CLOCK_REALTIME_COARSE */, &ts);
            st->at = st->mt = st->ct = ts.s; st->atn = st->mtn = st->ctn = ts.n;
            st->st_dev = 0x16; st->st_ino = 0x80000000ull + (u64)S0(NR_getpid);
        }
    }
    st->st_mode = 0100666; st->st_size = 0; st->st_blocks = 0; st->st_nlink = 1;
    st->st_uid = (u32)g_uid; st->st_gid = (u32)g_gid;
}

#endif
