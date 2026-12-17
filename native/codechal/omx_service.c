// aemu-omx-service: android.hardware.media.omx@1.0::IOmx and ::IOmxStore for Android 11 and later, for a guest whose firmware has no OMX service
// (Codec2-only vendors; the engine's own launcher is an Android 8.1 build that cannot link there). It does what AOSP's main_codecservice.cpp does:
// make the framework's Omx (which loads libstagefrighthw.so, the host codec plugin, through OMXMaster) and OmxStore, register both, serve.
// No AOSP headers and no NDK, in the way of guest64/30/hal/omxstore_host.c: the C++ entry points are taken by their mangled names from the guest's
// own libstagefright_omx.so, android.hardware.media.omx@1.0.so and libhidlbase.so. The constructors and registerAsService have the same
// signature in Android 11, 14, 15 and 16 (checked against the AOSP sources of each). 64-bit libc++ (std::string 24 bytes, short form up to 22).
// What is not done, against AOSP's launcher: the minijail (the engine's runner makes the guest's seccomp a no-op), ProcessState::initWithDriver
// (the OMX HAL speaks hwbinder only) and the vendor.media.omx property (always on).
// Build: sh build-service-zig.sh. Host test of the call sequence: sh tests/service_test.sh.
#include <stddef.h>

#ifdef HOST_TEST
#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#define LOGI(...) (fprintf(stderr, "I: " __VA_ARGS__), fputc('\n', stderr))
#define LOGE(...) (fprintf(stderr, "E: " __VA_ARGS__), fputc('\n', stderr))
#define DIE(code) exit(code)
#else
extern void *dlopen(const char *, int);
extern void *dlsym(void *, const char *);
extern char *dlerror(void);
extern void *calloc(size_t, size_t);
extern void *memcpy(void *, const void *, size_t);
extern void *memset(void *, int, size_t);
extern size_t strlen(const char *);
extern int __android_log_print(int, const char *, const char *, ...);
extern void _exit(int) __attribute__((noreturn));
extern void __libc_init(void *, void (*)(void), int (*)(int, char **, char **), void *);
#define LOGI(...) __android_log_print(4, "aemu-omx", __VA_ARGS__)
#define LOGE(...) __android_log_print(6, "aemu-omx", __VA_ARGS__)
#define DIE(code) _exit(code)
#endif

#define RTLD_NOW_ 2

struct str { unsigned char b[24]; };   // std::string, short form: length * 2, then the characters
struct vec { void *b, *e, *c; };       // std::vector: begin, end, end of capacity

#define OMX_STORE_CTOR "_ZN7android8hardware5media3omx4V1_014implementation8OmxStoreC1ERKNS_2spINS3_4IOmxEEEPKcRKNSt3__16vectorINSD_12basic_stringIcNSD_11char_traitsIcEENSD_9allocatorIcEEEENSI_ISK_EEEESO_SC_"
#define OMX_CTOR "_ZN7android8hardware5media3omx4V1_014implementation3OmxC1Ev"
#define REG_OMX "_ZN7android8hardware5media3omx4V1_04IOmx17registerAsServiceERKNSt3__112basic_stringIcNS5_11char_traitsIcEENS5_9allocatorIcEEEE"
#define REG_STORE "_ZN7android8hardware5media3omx4V1_09IOmxStore17registerAsServiceERKNSt3__112basic_stringIcNS5_11char_traitsIcEENS5_9allocatorIcEEEE"

static int mkstr(struct str *s, const char *t) {
    size_t n = strlen(t);
    if (n > 22) return -1;
    memset(s, 0, sizeof *s);
    s->b[0] = (unsigned char)(n * 2);
    memcpy(s->b + 1, t, n);
    return 0;
}

static void *need(void *lib, const char *sym) {
    void *p = lib ? dlsym(lib, sym) : 0;
    if (!p) { LOGE("missing entry point %s", sym); DIE(1); }
    return p;
}

int main(int argc, char **argv, char **envp) {
    (void)argc; (void)argv; (void)envp;
    void *base = dlopen("libhidlbase.so", RTLD_NOW_);
    void *omxlib = dlopen("libstagefright_omx.so", RTLD_NOW_);
    void *iface = dlopen("android.hardware.media.omx@1.0.so", RTLD_NOW_);
    if (!base || !omxlib || !iface) { LOGE("dlopen: %s", dlerror()); return 1; }
    void (*configure)(unsigned long, int) = need(base, "_ZN7android8hardware22configureRpcThreadpoolEmb");
    void (*join)(void) = need(base, "_ZN7android8hardware17joinRpcThreadpoolEv");
    void (*omxCtor)(void *) = need(omxlib, OMX_CTOR);
    void (*storeCtor)(void *, void **, const char *, const struct vec *, const struct vec *, const char *) = need(omxlib, OMX_STORE_CTOR);
    int (*regOmx)(void *, const struct str *) = need(iface, REG_OMX);
    int (*regStore)(void *, const struct str *) = need(iface, REG_STORE);

    // the codec lists the store reads, where OmxStore looks by default: /odm/etc, /vendor/etc, /etc (media_codecs.xml carries the host codecs' include)
    static struct str dirs[3], files[1], name;
    if (mkstr(&dirs[0], "/odm/etc") || mkstr(&dirs[1], "/vendor/etc") || mkstr(&dirs[2], "/etc") || mkstr(&files[0], "media_codecs.xml") || mkstr(&name, "default")) return 1;
    struct vec d = { &dirs[0], &dirs[3], &dirs[3] }, f = { &files[0], &files[1], &files[1] };

    configure(64, 0);
    void *omx = calloc(1, 4096);       // larger than Omx and OmxStore; freed by nobody, the process lives as long as they do
    void *store = calloc(1, 4096);
    if (!omx || !store) return 1;
    omxCtor(omx);
    int r = regOmx(omx, &name);        // the IOmx sub-object is the first base: its address is the object's
    if (r != 0) { LOGE("cannot register IOmx: %d", r); return 1; }
    LOGI("IOmx registered");
    void *omxSp = omx;                 // an sp<IOmx> is the one pointer
    storeCtor(store, &omxSp, "default", &d, &f, "/data/misc/media/media_codecs_profiling_results.xml");
    r = regStore(store, &name);
    if (r != 0) { LOGE("cannot register IOmxStore: %d", r); return 1; }
    LOGI("IOmxStore registered");
    join();
    return 0;
}

#ifndef HOST_TEST
typedef void init_func_t(int, char *[], char *[]);
typedef void fini_func_t(void);
__attribute__((section(".preinit_array"), used)) init_func_t *__PREINIT_ARRAY__[2] = { (init_func_t *)-1, 0 };
__attribute__((section(".init_array.0"), used)) init_func_t *__INIT_ARRAY__[2] = { (init_func_t *)-1, 0 };
__attribute__((section(".fini_array.0"), used)) fini_func_t *__FINI_ARRAY__[2] = { (fini_func_t *)-1, 0 };
__attribute__((used)) void *__dso_handle = 0;
__attribute__((used)) static void _start_main(void *raw_args) {
    struct { init_func_t **preinit_array; init_func_t **init_array; fini_func_t **fini_array; } array;
    array.preinit_array = __PREINIT_ARRAY__;
    array.init_array = __INIT_ARRAY__;
    array.fini_array = __FINI_ARRAY__;
    __libc_init(raw_args, 0, main, &array);
}
#if defined(__aarch64__)
__asm__(".text; .global _start; .type _start,%function; _start:"
        "bti j; mov x29,#0; mov x30,#0; mov x0,sp; b _start_main; .size _start, .-_start");
#elif defined(__x86_64__)
__asm__(".text; .global _start; .type _start,@function; _start:"
        "xor %ebp,%ebp; mov %rsp,%rdi; and $-16,%rsp; call _start_main; .size _start, .-_start");
#else
#error "no process entry point for this architecture"
#endif
#endif
