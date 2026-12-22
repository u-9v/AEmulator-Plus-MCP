/* AEmulator Plus, 2026-12-19: CastOS 1.20+ (AMP): the presentation engine singleton, preloaded with caststubs.c. GPL-3.0.
 *
 * chromecast::MarvellPresentationEngine (libengine.so, which exports only GetInstance and the constructor / destructor) opens the
 * SoC's display: MV_OSAL_Init, AMP_Initialize, AMP_FACTORY_CreateDisplayService, gcoOS_Construct, gcoHAL_Construct, gcoHAL_MapMemory,
 * MV_GFX_2D_Open ... and asserts ("Cannot initialize AMP: %d", __android_log_assert = SIGILL) when a handle it expects back is null.
 * The function stubs of caststubs.c return 0 but hand nothing back. libcast_avsettings calls GetInstance() at startup; the first
 * call ended cast_shell (gdb: MarvellPresentationEngine::MarvellPresentationEngine() <- GetInstance() <- libcast_avsettings).
 *
 * So GetInstance returns a zeroed object instead and the constructor never runs. The callers only read the object's fields and
 * call AMP / MV / gco functions on them, which are stubbed (and ignore a null handle). */
#define EXPORT __attribute__((visibility("default")))

/* chromecast::MarvellPresentationEngine::GetInstance() */
EXPORT void *_ZN10chromecast25MarvellPresentationEngine11GetInstanceEv(void)
{
    static char object[8192] __attribute__((aligned(16)));   /* (the real object is a few hundred bytes) */
    return object;
}
