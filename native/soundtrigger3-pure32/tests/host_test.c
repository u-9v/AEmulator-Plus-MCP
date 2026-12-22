/* Host test of the replies: cc -DHOST_TEST -o t host_test.c && ./t */
#define main stub_main
#include "../soundtrigger3_stub.c"
#undef main
#include <assert.h>
#include <stdio.h>
#include <string.h>

struct AParcel { int32_t pos, w[256]; char type[256]; const char *s[256]; };
static struct AStatus { int32_t code; } st;
int32_t AParcel_writeInt32(AParcel *p, int32_t v) { p->type[p->pos] = 'i'; p->w[p->pos++] = v; return 0; }
int32_t AParcel_writeBool(AParcel *p, bool v) { p->type[p->pos] = 'b'; p->w[p->pos++] = v; return 0; }
int32_t AParcel_writeString(AParcel *p, const char *s, int32_t n) { assert((int32_t)strlen(s) == n); p->type[p->pos] = 's'; p->s[p->pos++] = s; return 0; }
int32_t AParcel_getDataPosition(const AParcel *p) { return p->pos; }
int32_t AParcel_setDataPosition(const AParcel *p, int32_t v) { ((AParcel *)p)->pos = v; return 0; }
AStatus *AStatus_newOk(void) { st.code = 0; return &st; }
AStatus *AStatus_fromServiceSpecificError(int32_t c) { st.code = c; return &st; }
int32_t AParcel_writeStatusHeader(AParcel *p, const AStatus *s) { return AParcel_writeInt32(p, s->code); }
void AStatus_delete(AStatus *s) { (void)s; }
AIBinder_Class *AIBinder_Class_define(const char *d, void *(*c)(void *), void (*x)(void *), int32_t (*t)(AIBinder *, uint32_t, const AParcel *, AParcel *)) { (void)d; (void)c; (void)x; (void)t; return 0; }
AIBinder *AIBinder_new(const AIBinder_Class *c, void *a) { (void)c; (void)a; return 0; }
void AIBinder_markVintfStability(AIBinder *b) { (void)b; }
int32_t AServiceManager_addService(AIBinder *b, const char *n) { (void)b; (void)n; return 0; }
void ABinderProcess_joinThreadPool(void) {}
int __android_log_print(int p, const char *t, const char *f, ...) { (void)p; (void)t; (void)f; return 0; }
int usleep(unsigned u) { (void)u; return 0; }

int main(void) {
    static AParcel p;
    assert(on_transact(0, 1, 0, &p) == 0);
    assert(p.w[0] == 0 && p.w[1] == 1);
    assert(p.w[2] == p.pos - 2);                       /* size covers the parcelable exactly */
    char got[32] = {0};
    for (int i = 3; i < p.pos; i++) got[i - 3] = p.type[i];
    assert(strcmp(got, "ssissiiiibibbii") == 0);       /* Properties V4 field types in order */
    for (uint32_t c = 2; c <= 11; c++) { memset(&p, 0, sizeof p); assert(on_transact(0, c, 0, &p) == 0); assert(p.pos == 1 && p.w[0] == (c == 2 ? 0 : 2)); }
    memset(&p, 0, sizeof p); assert(on_transact(0, 16777215, 0, &p) == 0 && p.w[1] == 1);
    assert(on_transact(0, 12, 0, &p) == -74);
    puts("ok");
    return 0;
}
