/* AEmulator Plus, 2026-12-22. GPL-3.0.
 * 32-bit stand-in for android.hardware.soundtrigger3.ISoundTriggerHw/default, for 32-bit-only firmware (Pixel Watch 4).
 * The board declares the AIDL HAL, but the library that serves it needs the DSP and is set aside, so system_server's main
 * thread waits in ServiceManager.waitForService() for ever. This reports a sound trigger module that holds no models.
 * Written against libbinder_ndk directly (no AIDL compiler). Method order and the Properties layout are those of the V4
 * libraries in engines/n64-37-own. native/soundtrigger3-stub is the 64-bit counterpart. */
#include <stdint.h>
#include <stddef.h>
#include <stdbool.h>

typedef struct AIBinder AIBinder;
typedef struct AIBinder_Class AIBinder_Class;
typedef struct AParcel AParcel;
typedef struct AStatus AStatus;
extern AIBinder_Class *AIBinder_Class_define(const char *, void *(*)(void *), void (*)(void *), int32_t (*)(AIBinder *, uint32_t, const AParcel *, AParcel *));
extern AIBinder *AIBinder_new(const AIBinder_Class *, void *);
extern void AIBinder_markVintfStability(AIBinder *);
extern int32_t AServiceManager_addService(AIBinder *, const char *);
extern void ABinderProcess_joinThreadPool(void);
extern int32_t AParcel_writeInt32(AParcel *, int32_t);
extern int32_t AParcel_writeBool(AParcel *, bool);
extern int32_t AParcel_writeString(AParcel *, const char *, int32_t);
extern int32_t AParcel_getDataPosition(const AParcel *);
extern int32_t AParcel_setDataPosition(const AParcel *, int32_t);
extern AStatus *AStatus_newOk(void);
extern AStatus *AStatus_fromServiceSpecificError(int32_t);
extern int32_t AParcel_writeStatusHeader(AParcel *, const AStatus *);
extern void AStatus_delete(AStatus *);
extern int __android_log_print(int, const char *, const char *, ...);
extern int usleep(unsigned);
extern void __libc_init(void *, void (*)(void), int (*)(int, char **, char **), const void *) __attribute__((noreturn));

#define DESCRIPTOR "android.hardware.soundtrigger3.ISoundTriggerHw"
#define STATUS_UNKNOWN_TRANSACTION (-74)
#define OPERATION_NOT_SUPPORTED 2            /* android.media.soundtrigger.Status */
#define TX_GET_PROPERTIES 1
#define TX_REGISTER_GLOBAL_CALLBACK 2
#define TX_LAST_METHOD 11                    /* setParameter */
#define TX_GET_INTERFACE_HASH 16777214
#define TX_GET_INTERFACE_VERSION 16777215

static void write_string(AParcel *p, const char *s) {
    int32_t n = 0;
    while (s[n]) n++;
    AParcel_writeString(p, s, n);
}

static void write_header(AParcel *out, AStatus *s) {
    AParcel_writeStatusHeader(out, s);
    AStatus_delete(s);
}

/* a non-null android.media.soundtrigger.Properties: presence flag, then the size-prefixed fields */
static void write_properties(AParcel *p) {
    AParcel_writeInt32(p, 1);
    int32_t start = AParcel_getDataPosition(p);
    AParcel_writeInt32(p, 0);
    write_string(p, "AEmulator");                               /* implementor */
    write_string(p, "soundtrigger3 stand-in (no engine)");      /* description */
    AParcel_writeInt32(p, 1);                                   /* version */
    write_string(p, "00000000-0000-0000-0000-000000000000");    /* uuid: the framework parses it */
    write_string(p, "");                                        /* supportedModelArch */
    for (int i = 0; i < 4; i++) AParcel_writeInt32(p, 0);       /* maxSoundModels, maxKeyPhrases, maxUsers, recognitionModes */
    AParcel_writeBool(p, false);                                /* captureTransition */
    AParcel_writeInt32(p, 0);                                   /* maxBufferMs */
    AParcel_writeBool(p, false);                                /* concurrentCapture */
    AParcel_writeBool(p, false);                                /* triggerInEvent */
    AParcel_writeInt32(p, 0);                                   /* powerConsumptionMw */
    AParcel_writeInt32(p, 0);                                   /* audioCapabilities */
    int32_t end = AParcel_getDataPosition(p);
    AParcel_setDataPosition(p, start);
    AParcel_writeInt32(p, end - start);
    AParcel_setDataPosition(p, end);
}

static int32_t on_transact(AIBinder *b, uint32_t code, const AParcel *in, AParcel *out) {
    (void)b; (void)in;
    if (code == TX_GET_PROPERTIES) {
        write_header(out, AStatus_newOk());
        write_properties(out);
    } else if (code == TX_REGISTER_GLOBAL_CALLBACK) {
        write_header(out, AStatus_newOk());
    } else if (code > TX_REGISTER_GLOBAL_CALLBACK && code <= TX_LAST_METHOD) {
        write_header(out, AStatus_fromServiceSpecificError(OPERATION_NOT_SUPPORTED));
    } else if (code == TX_GET_INTERFACE_VERSION) {
        write_header(out, AStatus_newOk());
        AParcel_writeInt32(out, 1);                             /* the firmware's soundtrigger3-V1 */
    } else if (code == TX_GET_INTERFACE_HASH) {
        write_header(out, AStatus_newOk());
        write_string(out, "notfrozen");
    } else {
        return STATUS_UNKNOWN_TRANSACTION;
    }
    return 0;
}

static void *on_create(void *args) { return args; }
static void on_destroy(void *data) { (void)data; }

int main(int argc, char **argv, char **envp) {
    (void)argc; (void)argv; (void)envp;
    AIBinder_Class *cls = AIBinder_Class_define(DESCRIPTOR, on_create, on_destroy, on_transact);
    AIBinder *svc = AIBinder_new(cls, NULL);
    AIBinder_markVintfStability(svc);       /* a VINTF HAL: system_server is refused a vendor-stability binder */
    int ok = 0;
    for (int t = 0; t < 120 && !ok; t++) {
        ok = AServiceManager_addService(svc, DESCRIPTOR "/default") == 0;
        if (!ok) usleep(500000);
    }
    __android_log_print(ok ? 4 : 6, "aemu-soundtrigger3", ok ? "registered" : "servicemanager refused the registration");
    if (!ok) return 1;
    ABinderProcess_joinThreadPool();
    return 1;
}

#ifndef HOST_TEST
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
#endif
