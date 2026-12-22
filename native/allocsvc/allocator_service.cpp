/*
 * android.hardware.graphics.allocator@2.0-service of the native arm64 engine (Android 8.x, kernels 26 and 27).
 *
 * Android 8 keeps the graphics allocator in a HAL service of its own (/vendor/bin/hw/...allocator@2.0-service, init
 * service gralloc-2-0). A firmware whose tree has the passthrough implementation (android.hardware.graphics.allocator@2.0-impl.so)
 * and the rc file but no such program (a 32-bit-only MediaTek tree is one) has nothing that registers
 * android.hardware.graphics.allocator@2.0::IAllocator/default: SurfaceFlinger logs "Gralloc2: gralloc-alloc is missing"
 * and aborts, and TreeFixer takes the HAL out of the manifest, which makes the abort immediate (a client waits for a
 * hwbinder entry the manifest promises, it asks once for one it does not).
 *
 * This is what AOSP's service main() does, registerPassthroughServiceImplementation<IAllocator>(), without AOSP's
 * headers: the interface library (android.hardware.graphics.allocator@2.0.so) is dlopen()ed and its own getService()
 * and registerAsService() are called through their mangled names. getService(name, true) loads the firmware's
 * ...@2.0-impl.so and calls its HIDL_FETCH_IAllocator, which opens the gralloc module (the engine's, native/grallocwrap).
 *
 * Only the first word of an sp<> and the three words of a libc++ std::string are touched, both the same in every
 * layout of libc++ (an empty string is all zeros; the text is put in with the library's own assign()).
 */
#include <stddef.h>
#include <stdint.h>
#ifdef AEMU_NO_BIONIC_HEADERS
/* built with zig (build-zig.sh), which has no bionic headers: the few functions used, as the NDK's headers declare them */
extern "C" {
void *dlopen(const char *file, int flags);
void *dlsym(void *handle, const char *name);
char *dlerror(void);
int __android_log_print(int prio, const char *tag, const char *fmt, ...);
__attribute__((noreturn)) void __libc_init(void *raw_args, void (*onexit)(void), int (*slingshot)(int, char **, char **), const void *structors);
}
#if defined(__LP64__)
#define RTLD_NOW 0x2
#define RTLD_GLOBAL 0x100
#else
#define RTLD_NOW 0x0
#define RTLD_GLOBAL 0x2
#endif
#define ANDROID_LOG_INFO 4
#define ANDROID_LOG_ERROR 6
#else
#include <dlfcn.h>
#include <android/log.h>
#endif

#define TAG "allocator@2.0-service"
#define ERR(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)
#define INFO(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

/* a class with a destructor is returned through a hidden pointer, as android::sp<T> is */
struct Sp {
    void *p;
    Sp() : p(0) {}
    ~Sp() {}
};
struct CxxString { uintptr_t w[3]; };       /* std::string of libc++: three words in either word size */

typedef Sp (*get_service_fn)(const CxxString *name, bool get_stub);
typedef int (*register_fn)(void *self, const CxxString *name);
typedef void *(*assign_fn)(CxxString *self, const char *s);
typedef void (*configure_fn)(size_t max_threads, bool caller_will_join);
typedef void (*join_fn)(void);

/* Fix (2026-12-21): Android 10 moved configureRpcThreadpool / joinRpcThreadpool from libhidltransport.so (now an empty stub) into
 * libhidlbase.so: the service died on Android 10 with "symbol _ZN7android8hardware22configureRpcThreadpoolEjb not found". The
 * second library is only the fallback, as in composer_service.cpp. */
static void *need2(void *a, void *b, const char *sym) {
    void *f = a ? dlsym(a, sym) : 0;
    if (!f && b) f = dlsym(b, sym);
    if (!f) ERR("symbol %s not found: %s", sym, dlerror());
    return f;
}

static void *need(void *lib, const char *sym) {
    void *f = lib ? dlsym(lib, sym) : 0;
    if (!f) ERR("symbol %s not found: %s", sym, dlerror());
    return f;
}

int main() {
    void *iface = dlopen("android.hardware.graphics.allocator@2.0.so", RTLD_NOW | RTLD_GLOBAL);
    if (!iface) { ERR("android.hardware.graphics.allocator@2.0.so: %s", dlerror()); return 1; }
    void *cxx = dlopen("libc++.so", RTLD_NOW | RTLD_GLOBAL);
    void *hb = dlopen("libhidlbase.so", RTLD_NOW | RTLD_GLOBAL);
    void *ht = dlopen("libhidltransport.so", RTLD_NOW | RTLD_GLOBAL);     /* empty or absent on Android 10+: only a fallback */
    if (!cxx || (!hb && !ht)) { ERR("libc++.so / libhidlbase.so / libhidltransport.so: %s", dlerror()); return 1; }

    get_service_fn get_service = (get_service_fn)need(iface,
        "_ZN7android8hardware8graphics9allocator4V2_010IAllocator10getServiceERKNSt3__112basic_stringIcNS5_11char_traitsIcEENS5_9allocatorIcEEEEb");
    register_fn register_as_service = (register_fn)need(iface,
        "_ZN7android8hardware8graphics9allocator4V2_010IAllocator17registerAsServiceERKNSt3__112basic_stringIcNS5_11char_traitsIcEENS5_9allocatorIcEEEE");
    assign_fn assign = (assign_fn)need(cxx, "_ZNSt3__112basic_stringIcNS_11char_traitsIcEENS_9allocatorIcEEE6assignEPKc");
    configure_fn configure = (configure_fn)need2(hb, ht, "_ZN7android8hardware22configureRpcThreadpoolEjb");
    join_fn join = (join_fn)need2(hb, ht, "_ZN7android8hardware17joinRpcThreadpoolEv");
    if (!get_service || !register_as_service || !assign || !configure || !join) return 1;

    CxxString name = {{0, 0, 0}};
    assign(&name, "default");

    configure(1, true);
    Sp svc = get_service(&name, true);      /* true: the passthrough implementation of the firmware's ...-impl.so */
    if (!svc.p) {
        ERR("Could not get passthrough implementation for android.hardware.graphics.allocator@2.0::IAllocator/default.");
        return 1;
    }
    int st = register_as_service(svc.p, &name);
    if (st != 0) { ERR("Could not register android.hardware.graphics.allocator@2.0::IAllocator/default (status %d)", st); return 1; }
    INFO("Registration complete for android.hardware.graphics.allocator@2.0::IAllocator/default.");
    join();
    return 1;       /* the thread pool does not return */
}

#ifdef AEMU_NO_BIONIC_HEADERS
/* what the NDK's crtbegin_dynamic.o provides, since zig has no bionic crt (same block as native/composer32/composer_service.cpp) */
typedef void init_func_t(int, char *[], char *[]);
typedef void fini_func_t(void);
extern "C" {
__attribute__((section(".preinit_array"), used)) init_func_t *__PREINIT_ARRAY__ = (init_func_t *)-1;
__attribute__((section(".init_array.0"), used)) init_func_t *__INIT_ARRAY__ = (init_func_t *)-1;
__attribute__((section(".fini_array.0"), used)) fini_func_t *__FINI_ARRAY__ = (fini_func_t *)-1;
__attribute__((used)) void *__dso_handle = 0;

__attribute__((used)) static void _start_main(void *raw_args) {
    struct { init_func_t **preinit_array; init_func_t **init_array; fini_func_t **fini_array; } array;
    array.preinit_array = &__PREINIT_ARRAY__;
    array.init_array = &__INIT_ARRAY__;
    array.fini_array = &__FINI_ARRAY__;
    __libc_init(raw_args, 0, (int (*)(int, char **, char **))&main, &array);
}
}
#if defined(__arm__)
__asm__(".text; .arm; .global _start; .type _start,%function; .p2align 2; _start:"
        "mov fp,#0; mov lr,#0; mov r0,sp; bl _start_main; .size _start, .-_start");
#elif defined(__aarch64__)
__asm__(".text; .global _start; .type _start,%function; _start:"
        "bti j; mov x29,#0; mov x30,#0; mov x0,sp; b _start_main; .size _start, .-_start");
#endif
#endif
