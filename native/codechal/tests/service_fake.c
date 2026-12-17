// Stands in for libhidlbase.so, libstagefright_omx.so and android.hardware.media.omx@1.0.so in the host test of omx_service.c: it exports the
// same mangled names, decodes what the launcher passes (the std::string and std::vector layouts, the sp<IOmx> pointer) and prints it.
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
struct str { unsigned char b[24]; };
struct vec { void *b, *e, *c; };
static const char *S(const struct str *s, char *o) { int n = s->b[0] / 2; memcpy(o, s->b + 1, (size_t)n); o[n] = 0; return o; }
static void *g_omx;

void f_cfg(unsigned long n, int w) __asm__("_ZN7android8hardware22configureRpcThreadpoolEmb");
void f_cfg(unsigned long n, int w) { printf("configureRpcThreadpool %lu %d\n", n, w); }
void f_join(void) __asm__("_ZN7android8hardware17joinRpcThreadpoolEv");
void f_join(void) { printf("joinRpcThreadpool\n"); }
void f_omx(void *p) __asm__("_ZN7android8hardware5media3omx4V1_014implementation3OmxC1Ev");
void f_omx(void *p) { unsigned char *b = p; for (int i = 0; i < 4096; i++) if (b[i]) { printf("Omx memory not zeroed\n"); exit(3); } b[0] = 0xAB; g_omx = p; printf("Omx()\n"); }
int f_regomx(void *self, const struct str *n) __asm__("_ZN7android8hardware5media3omx4V1_04IOmx17registerAsServiceERKNSt3__112basic_stringIcNS5_11char_traitsIcEENS5_9allocatorIcEEEE");
int f_regomx(void *self, const struct str *n) { char o[32]; printf("IOmx::registerAsService %s self_is_omx=%d\n", S(n, o), ((unsigned char *)self)[0] == 0xAB); return 0; }
void f_store(void *self, void **omx, const char *owner, const struct vec *d, const struct vec *f, const char *prof)
    __asm__("_ZN7android8hardware5media3omx4V1_014implementation8OmxStoreC1ERKNS_2spINS3_4IOmxEEEPKcRKNSt3__16vectorINSD_12basic_stringIcNSD_11char_traitsIcEENSD_9allocatorIcEEEENSI_ISK_EEEESO_SC_");
void f_store(void *self, void **omx, const char *owner, const struct vec *d, const struct vec *f, const char *prof) {
    char o[32]; (void)self;
    printf("OmxStore(omx_ok=%d (%02x), owner=%s, dirs=", *omx == g_omx, ((unsigned char *)*omx)[0], owner);
    for (struct str *s = d->b; (void *)s < d->e; s++) printf("%s%s", S(s, o), (void *)(s + 1) < d->e ? "," : "");
    printf(", files=");
    for (struct str *s = f->b; (void *)s < f->e; s++) printf("%s", S(s, o));
    printf(", profiling=%s, cap_ok=%d)\n", prof, d->c == d->e && f->c == f->e);
}
int f_regstore(void *self, const struct str *n) __asm__("_ZN7android8hardware5media3omx4V1_09IOmxStore17registerAsServiceERKNSt3__112basic_stringIcNS5_11char_traitsIcEENS5_9allocatorIcEEEE");
int f_regstore(void *self, const struct str *n) { char o[32]; (void)self; printf("IOmxStore::registerAsService %s\n", S(n, o)); return 0; }
