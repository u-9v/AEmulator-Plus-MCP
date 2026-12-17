/* libaemu_attest.so (AEmulator Plus, 2026-12-13). Preloaded into the guest's keymaster / keystore services when the VM
 * setting "Bootloader state" is not Stock. It interposes BoringSSL's X509_sign: a certificate that carries the Android
 * key attestation extension gets RootOfTrust (tag 704) written into teeEnforced before it is signed. Everything else
 * passes through untouched. The values come from AEMU_ROT="<locked 0|1>:<state 0..3>:<key hex>:<hash hex>".
 * Only public, opaque-pointer libcrypto calls are used, so no struct layout of any release is assumed. */
#include <stddef.h>

extern void *dlopen(const char *, int);
extern void *dlsym(void *, const char *);
extern char *getenv(const char *);
extern void *malloc(size_t);
extern void free(void *);
extern long write(int, const void *, size_t);

#if defined(__ANDROID_STUB__) && !defined(__LP64__)
#define NOW 0 /* 32-bit bionic: RTLD_NOW is 0 and 2 is RTLD_GLOBAL */
#else
#define NOW 2
#endif

typedef unsigned char u8;
typedef struct { u8 *p; size_t n; } Buf;
typedef struct { const u8 *start, *body; size_t len, total; unsigned tag; } Tlv;

static size_t slen(const char *s) { size_t n = 0; while (s[n]) n++; return n; }
static int same(const char *a, const char *b) { while (*a && *a == *b) a++, b++; return *a == *b; }
static void say(const char *m) { if (write(2, m, slen(m)) < 0) return; }
static void put(Buf *b, const void *d, size_t n) { const u8 *s = d; for (size_t i = 0; i < n; i++) b->p[b->n++] = s[i]; }

static int next(const u8 **p, const u8 *end, Tlv *t) {
    const u8 *q = *p;
    if (end - q < 2) return 0;
    t->start = q;
    u8 first = *q++;
    t->tag = first & 0x1f;
    if (t->tag == 0x1f) {
        t->tag = 0;
        u8 c;
        do { if (q >= end) return 0; c = *q++; t->tag = (t->tag << 7) | (c & 0x7f); } while (c & 0x80);
    }
    if (q >= end) return 0;
    size_t len = *q++;
    if (len & 0x80) {
        unsigned k = len & 0x7f;
        if (!k || k > 3 || (size_t)(end - q) < k) return 0;
        for (len = 0; k; k--) len = (len << 8) | *q++;
    }
    if ((size_t)(end - q) < len) return 0;
    t->body = q; t->len = len; t->total = (size_t)(q - t->start) + len;
    *p = q + len;
    return 1;
}

static void head(Buf *b, const u8 *id, size_t idn, size_t len) {
    put(b, id, idn);
    u8 l[4]; size_t n = 0;
    if (len < 128) l[n++] = (u8)len;
    else if (len < 256) { l[n++] = 0x81; l[n++] = (u8)len; }
    else { l[n++] = 0x82; l[n++] = (u8)(len >> 8); l[n++] = (u8)len; }
    put(b, l, n);
}

static int hexval(char c) { return c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'f' ? c - 'a' + 10 : -1; }
static int hex32(const char **s, u8 *out) {
    for (int i = 0; i < 32; i++) {
        int a = hexval((*s)[0]); if (a < 0) return 0;
        int b = hexval((*s)[1]); if (b < 0) return 0;
        out[i] = (u8)(a << 4 | b); *s += 2;
    }
    return 1;
}

/* [704] EXPLICIT RootOfTrust ::= SEQUENCE { key, deviceLocked, verifiedBootState, hash (attestation version 3+) } */
static size_t root_of_trust(const char *env, int version, u8 *out) {
    u8 key[32], hash[32], body[80], seq[90];
    if (!env || (env[0] != '0' && env[0] != '1') || env[1] != ':' || env[2] < '0' || env[2] > '3' || env[3] != ':') return 0;
    u8 locked = env[0] == '1' ? 0xff : 0, state = (u8)(env[2] - '0');
    const char *s = env + 4;
    if (!hex32(&s, key) || *s++ != ':' || !hex32(&s, hash)) return 0;
    Buf b = { body, 0 }, q = { seq, 0 }, o = { out, 0 };
    u8 oct = 0x04, boolean = 0x01, enumr = 0x0a, sq = 0x30, tag704[3] = { 0xbf, 0x85, 0x40 };
    head(&b, &oct, 1, 32); put(&b, key, 32);
    head(&b, &boolean, 1, 1); put(&b, &locked, 1);
    head(&b, &enumr, 1, 1); put(&b, &state, 1);
    if (version >= 3) { head(&b, &oct, 1, 32); put(&b, hash, 32); }
    head(&q, &sq, 1, b.n); put(&q, body, b.n);
    head(&o, tag704, 3, q.n); put(&o, seq, q.n);
    return o.n;
}

/* Copies an AuthorizationList without any 704, inserting [rot] in tag order when given. */
static int auth_list(const Tlv *list, const u8 *rot, size_t rotn, Buf *out) {
    if (list->tag != 0x10) return 0;
    u8 *tmp = malloc(list->len + rotn + 1);
    if (!tmp) return 0;
    Buf b = { tmp, 0 };
    const u8 *p = list->body, *end = p + list->len;
    Tlv t; int placed = !rot;
    while (p < end) {
        if (!next(&p, end, &t)) { free(tmp); return 0; }
        if (t.tag == 704) continue;
        if (!placed && t.tag > 704) { put(&b, rot, rotn); placed = 1; }
        put(&b, t.start, t.total);
    }
    if (!placed) put(&b, rot, rotn);
    u8 sq = 0x30;
    head(out, &sq, 1, b.n); put(out, tmp, b.n);
    free(tmp);
    return 1;
}

/* Returns the new length of the KeyDescription in [out] (capacity n + 256), 0 when it is not understood. */
static size_t rewrite(const u8 *in, size_t n, const char *env, u8 *out) {
    const u8 *p = in, *end = in + n;
    Tlv top, f[8];
    if (n > 60000 || !next(&p, end, &top) || top.tag != 0x10) return 0;
    p = top.body; end = p + top.len;
    for (int i = 0; i < 8; i++) if (!next(&p, end, &f[i])) return 0;
    if (p != end || f[0].tag != 2 || f[0].len < 1) return 0;
    int version = 0;
    for (size_t i = 0; i < f[0].len && i < 3; i++) version = version << 8 | f[0].body[i];
    u8 rot[96];
    size_t rotn = root_of_trust(env, version, rot);
    if (!rotn) return 0;
    u8 *tmp = malloc(n + 256);
    if (!tmp) return 0;
    Buf b = { tmp, 0 }, o = { out, 0 };
    for (int i = 0; i < 6; i++) put(&b, f[i].start, f[i].total);
    if (!auth_list(&f[6], 0, 0, &b) || !auth_list(&f[7], rot, rotn, &b)) { free(tmp); return 0; }
    u8 sq = 0x30;
    head(&o, &sq, 1, b.n); put(&o, tmp, b.n);
    free(tmp);
    return o.n;
}

static void *sym(void *lib, const char *name) {
    void *p = lib ? dlsym(lib, name) : 0;
    return p ? p : dlsym((void *)-1L /* RTLD_NEXT */, name);
}

__attribute__((visibility("default")))
int X509_sign(void *x, void *key, const void *md) {
    void *lib = dlopen("libcrypto.so", NOW);
    int (*real)(void *, void *, const void *) = (int (*)(void *, void *, const void *))sym(lib, "X509_sign");
    if (!real || real == X509_sign) { say("aemu-attest: libcrypto X509_sign not found\n"); return 0; }
    const char *env = getenv("AEMU_ROT");
    int (*count)(void *) = (int (*)(void *))sym(lib, "X509_get_ext_count");
    void *(*ext)(void *, int) = (void *(*)(void *, int))sym(lib, "X509_get_ext");
    void *(*obj)(void *) = (void *(*)(void *))sym(lib, "X509_EXTENSION_get_object");
    void *(*data)(void *) = (void *(*)(void *))sym(lib, "X509_EXTENSION_get_data");
    int (*txt)(char *, int, const void *, int) = (int (*)(char *, int, const void *, int))sym(lib, "OBJ_obj2txt");
    int (*len)(const void *) = (int (*)(const void *))sym(lib, "ASN1_STRING_length");
    const u8 *(*get)(const void *) = (const u8 *(*)(const void *))sym(lib, "ASN1_STRING_get0_data");
    if (!get) get = (const u8 *(*)(const void *))sym(lib, "ASN1_STRING_data");
    int (*set)(void *, const void *, int) = (int (*)(void *, const void *, int))sym(lib, "ASN1_STRING_set");
    if (env && x && count && ext && obj && data && txt && len && get && set) {
        for (int i = 0, c = count(x); i < c; i++) {
            void *e = ext(x, i);
            char oid[64]; oid[0] = 0;
            if (!e || txt(oid, sizeof oid, obj(e), 1) <= 0 || !same(oid, "1.3.6.1.4.1.11129.2.1.17")) continue;
            void *s = data(e);
            int n = len(s);
            u8 *out = n > 0 ? malloc((size_t)n + 256) : 0;
            size_t m = out ? rewrite(get(s), (size_t)n, env, out) : 0;
            if (m && set(s, out, (int)m)) say("aemu-attest: root of trust written\n");
            else say("aemu-attest: attestation extension left as it was\n");
            free(out);
            break;
        }
    }
    return real(x, key, md);
}
