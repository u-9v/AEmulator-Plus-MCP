/* AEmulator Plus, 2026-12-21. GPL-3.0.
 * Stand-in for a binder service that KaiOS 3 asks for and nothing here provides: aemu-binderstub <name> [descriptor].
 * Without a registration, getService() waits 5 s each time and returns null. This registers the name and refuses every call, so
 * the caller learns at once that the feature does not work. No interface method is implemented.
 * Exception, 2026-12-21 (log 48hh3v): "vold". Gecko's VoldProxy calls IVold::setListener (and reset, monitor, ...) and treats a refusal
 * as fatal ("gVold->setListener failed!": VolumeManager stayed in 'Starting' and AutoMounter waited for ever). The vold stand-in
 * therefore accepts every call: a good status (what the AIDL C++ proxy reads first), then zeros for any result. There is no disk
 * here, so it announces no volume. */
#include <stdint.h>
#include <stddef.h>

typedef struct AIBinder AIBinder;
typedef struct AIBinder_Class AIBinder_Class;
typedef struct AParcel AParcel;
extern AIBinder_Class *AIBinder_Class_define(const char *, void *(*)(void *), void (*)(void *), int32_t (*)(AIBinder *, uint32_t, const AParcel *, AParcel *));
extern AIBinder *AIBinder_new(const AIBinder_Class *, void *);
extern int32_t AServiceManager_addService(AIBinder *, const char *);
extern int32_t AParcel_writeInt32(AParcel *, int32_t);
extern void ABinderProcess_joinThreadPool(void);
extern int __android_log_print(int, const char *, const char *, ...);
extern int usleep(unsigned);
extern void _exit(int) __attribute__((noreturn));
extern void __libc_init(void *, void (*)(void), int (*)(int, char **, char **), const void *) __attribute__((noreturn));

#define STATUS_UNKNOWN_TRANSACTION (-74)

/* set in main: the service accepts every call (vold) instead of refusing it */
static int g_accept;

static void *on_create(void *args) { return args; }
static void on_destroy(void *data) { (void)data; }
static int32_t on_transact(AIBinder *b, uint32_t code, const AParcel *in, AParcel *out) {
    (void)b; (void)in;
    if (g_accept) {
        /* Status (EX_NONE = 0), then room for a bool / int / empty-string answer: the caller reads only what its method returns */
        AParcel_writeInt32(out, 0);
        AParcel_writeInt32(out, 0);
        AParcel_writeInt32(out, 0);
        return 0;
    }
    __android_log_print(4, "aemu-binderstub", "refused call %u", (unsigned)code);
    return STATUS_UNKNOWN_TRANSACTION;
}

int main(int argc, char **argv, char **envp) {
    (void)envp;
    if (argc < 2) return 2;
    const char *name = argv[1];
    g_accept = name[0] == 'v' && name[1] == 'o' && name[2] == 'l' && name[3] == 'd' && name[4] == 0;
    AIBinder_Class *cls = AIBinder_Class_define(argc > 2 ? argv[2] : name, on_create, on_destroy, on_transact);
    AIBinder *svc = AIBinder_new(cls, NULL);
    int ok = 0;
    for (int t = 0; t < 120 && !ok; t++) {
        ok = AServiceManager_addService(svc, name) == 0;
        if (!ok) usleep(500000);
    }
    __android_log_print(ok ? 4 : 6, "aemu-binderstub", ok ? "registered %s" : "servicemanager refused %s", name);
    if (!ok) return 1;
    ABinderProcess_joinThreadPool();
    return 1;
}

/* what the NDK's crtbegin_dynamic.o provides; zig has no bionic crt (as in native/composer32) */
typedef void init_func_t(int, char *[], char *[]);
typedef void fini_func_t(void);
__attribute__((section(".preinit_array"), used)) init_func_t *__PREINIT_ARRAY__ = (init_func_t *)-1;
__attribute__((section(".init_array.0"), used)) init_func_t *__INIT_ARRAY__ = (init_func_t *)-1;
__attribute__((section(".fini_array.0"), used)) fini_func_t *__FINI_ARRAY__ = (fini_func_t *)-1;
__attribute__((used)) void *__dso_handle = 0;
__attribute__((used)) static void _start_main(void *raw_args) {
    struct { init_func_t **preinit_array; init_func_t **init_array; fini_func_t **fini_array; } array;
    array.preinit_array = &__PREINIT_ARRAY__;
    array.init_array = &__INIT_ARRAY__;
    array.fini_array = &__FINI_ARRAY__;
    __libc_init(raw_args, 0, main, &array);
}
__asm__(".text; .arm; .global _start; .type _start,%function; .p2align 2; _start:"
        "mov fp,#0; mov lr,#0; mov r0,sp; bl _start_main; .size _start, .-_start");
