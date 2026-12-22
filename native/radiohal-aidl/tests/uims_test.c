/* Host test of the Unisoc IImsRadio (AIDL) stand-in in radio_aidl_service.c: registration, meta transactions, the one
 * synchronous call (setImsResponseFunctions), oneway requests and out-of-range codes.  Build and run: sh tests/run_uims.sh */
#define AEMU_HOST_TEST 1
#include <stdio.h>
#include <stdint.h>
#include "../radio_aidl_service.c"

struct AParcel { u8 *d; size_t len, cap, pos; };
struct AIBinder_Class { const char *desc; };
struct AIBinder { const struct AIBinder_Class *cls; void *user; };
struct AStatus { int x; };
static char g_names[8][128];
static int g_added, g_fail_add;

static AParcel *np(void) { AParcel *p = calloc(1, sizeof *p); p->cap = 4096; p->d = calloc(1, p->cap); return p; }
static void put(AParcel *p, const void *s, size_t n) { memcpy(p->d + p->pos, s, n); p->pos += n; if (p->pos > p->len) p->len = p->pos; }
AIBinder_Class *AIBinder_Class_define(const char *d, void *(*c)(void *), void (*x)(void *), i32 (*t)(AIBinder *, u32, const AParcel *, AParcel *)) { AIBinder_Class *k = calloc(1, sizeof *k); k->desc = d; return k; }
AIBinder *AIBinder_new(const AIBinder_Class *c, void *a) { AIBinder *b = calloc(1, sizeof *b); b->cls = c; b->user = on_create(a); return b; }
void AIBinder_markVintfStability(AIBinder *b) {}
void *AIBinder_getUserData(AIBinder *b) { return b->user; }
_Bool AIBinder_associateClass(AIBinder *b, const AIBinder_Class *c) { return 1; }
i32 AIBinder_prepareTransaction(AIBinder *b, AParcel **in) { *in = np(); return 0; }
i32 AIBinder_transact(AIBinder *b, u32 code, AParcel **in, AParcel **out, u32 flags) { *out = NULL; return 0; }
void AIBinder_decStrong(AIBinder *b) {}
AIBinder_DeathRecipient *AIBinder_DeathRecipient_new(void (*f)(void *)) { return (AIBinder_DeathRecipient *)1; }
i32 AIBinder_linkToDeath(AIBinder *b, AIBinder_DeathRecipient *r, void *c) { return 0; }
i32 AServiceManager_addService(AIBinder *b, const char *n) {
    if (g_fail_add) return -1;
    if (g_added < 8) { strncpy(g_names[g_added], n, 127); }
    g_added++;
    return 0;
}
i32 ABinderProcess_setupPolling(int *fd) { return 0; }
i32 ABinderProcess_handlePolledCommands(void) { return 0; }
void AParcel_delete(AParcel *p) { if (p) { free(p->d); free(p); } }
i32 AParcel_setDataPosition(const AParcel *p, i32 pos) { ((AParcel *)p)->pos = (size_t)pos; return 0; }
i32 AParcel_getDataPosition(const AParcel *p) { return (i32)p->pos; }
i32 AParcel_writeInt32(AParcel *p, i32 v) { put(p, &v, 4); return 0; }
i32 AParcel_writeInt64(AParcel *p, i64 v) { put(p, &v, 8); return 0; }
i32 AParcel_writeFloat(AParcel *p, float v) { put(p, &v, 4); return 0; }
i32 AParcel_writeDouble(AParcel *p, double v) { put(p, &v, 8); return 0; }
i32 AParcel_writeString(AParcel *p, const char *s, i32 n) {
    put(p, &n, 4); if (n < 0) return 0;
    for (i32 i = 0; i < n; i++) { uint16_t c = (u8)s[i]; put(p, &c, 2); }
    uint16_t z = 0; put(p, &z, 2); while (p->pos & 3) { u8 q = 0; put(p, &q, 1); } return 0;
}
i32 AParcel_writeByteArray(AParcel *p, const signed char *d, i32 n) { return 0; }
i32 AParcel_writeStatusHeader(AParcel *p, const AStatus *s) { i32 z = 0; put(p, &z, 4); return 0; }
i32 AParcel_readInt32(const AParcel *p, i32 *v) { return -1; }
i32 AParcel_readString(const AParcel *p, void *sd, _Bool (*al)(void *, i32, char **)) { return -1; }
i32 AParcel_readStrongBinder(const AParcel *p, AIBinder **b) { return -1; }
AStatus *AStatus_newOk(void) { return calloc(1, sizeof(AStatus)); }
void AStatus_delete(AStatus *s) { free(s); }

static int g_bad;
#define CHECK(c, ...) do { if (!(c)) { g_bad++; printf("FAIL line %d: ", __LINE__); printf(__VA_ARGS__); printf("\n"); } } while (0)

static i32 txn(int slot, u32 code, AParcel **out) {
    AParcel *in = np();
    *out = np();
    i32 r = on_transact_uims(g_uims[slot], code, in, *out);
    AParcel_delete(in);
    return r;
}

int main(void) {
    svc_init();

    /* first instance: slot1 and slot2 are registered under the interface's own descriptor */
    g_slot = 0; g_added = 0; uims_register();
    CHECK(g_added == 2, "registered %d services, expected 2", g_added);
    CHECK(!strcmp(g_names[0], "vendor.unisoc.hardware.radio.ims.IImsRadio/slot1"), "name 0: %s", g_names[0]);
    CHECK(!strcmp(g_names[1], "vendor.unisoc.hardware.radio.ims.IImsRadio/slot2"), "name 1: %s", g_names[1]);
    CHECK(!strcmp(g_uims[0]->cls->desc, "vendor.unisoc.hardware.radio.ims.IImsRadio"), "descriptor %s", g_uims[0]->cls->desc);

    /* second instance (second SIM's modem) must not register them again */
    g_slot = 1; g_added = 0; uims_register();
    CHECK(g_added == 0, "second instance registered %d", g_added);
    g_slot = 0;

    /* not declared in the VINTF manifest: gives up quietly after the first refusal */
    g_added = 0; g_fail_add = 1; uims_register(); g_fail_add = 0;
    CHECK(g_added == 0, "undeclared service counted as registered");

    for (int slot = 0; slot < NUIMS; slot++) {
        AParcel *o;
        /* getInterfaceVersion: status header (0) + int 2 */
        CHECK(txn(slot, 0x00ffffffu, &o) == 0, "version rc");
        i32 w[2]; memcpy(w, o->d, 8);
        CHECK(o->len == 8 && w[0] == 0 && w[1] == 2, "version reply len=%zu hdr=%d v=%d", o->len, w[0], w[1]);
        AParcel_delete(o);
        /* getInterfaceHash: status header + String16 of the 40 hex digits */
        CHECK(txn(slot, 0x00fffffeu, &o) == 0, "hash rc");
        i32 h[2]; memcpy(h, o->d, 8);
        CHECK(h[0] == 0 && h[1] == 40, "hash header %d len %d", h[0], h[1]);
        char hs[41]; for (int i = 0; i < 40; i++) hs[i] = (char)((uint16_t)o->d[8 + 2 * i]); hs[40] = 0;
        CHECK(!strcmp(hs, "70beebfb650e6191eb01f274476db7462ba8633c"), "hash %s", hs);
        AParcel_delete(o);
        /* setImsResponseFunctions (78) is the one synchronous call: the status header is what the Java proxy reads */
        CHECK(txn(slot, 78, &o) == 0, "srf rc");
        CHECK(o->len == 4 && *(i32 *)o->d == 0, "srf reply len=%zu", o->len);
        AParcel_delete(o);
        /* every other request is oneway: accepted, nothing written */
        for (u32 c = 1; c <= 107; c++) {
            if (c == 78) continue;
            CHECK(txn(slot, c, &o) == 0 && o->len == 0, "code %u rc/len", c);
            AParcel_delete(o);
        }
        /* codes outside the interface are refused */
        CHECK(txn(slot, 0, &o) == STATUS_UNKNOWN_TRANSACTION, "code 0"); AParcel_delete(o);
        CHECK(txn(slot, 108, &o) == STATUS_UNKNOWN_TRANSACTION, "code 108"); AParcel_delete(o);
    }
    printf(g_bad ? "%d FAILED\n" : "ok\n", g_bad);
    return g_bad != 0;
}
