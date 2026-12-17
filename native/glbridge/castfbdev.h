/* AEmulator Plus, 2026-12-15: the Vivante fbdev window functions CastOS's EGL platform asks eglGetProcAddress for. GPL-3.0.
 * There is one display and every window is the whole screen (castwin.h), so these only hand out tokens of the right size. */
static int cfb_token;
#define FBX __attribute__((visibility("default")))
FBX void *fbGetDisplay(void *context) { (void)context; return &cfb_token; }
FBX void *fbGetDisplayByIndex(int index) { (void)index; return &cfb_token; }
FBX void fbGetDisplayGeometry(void *d, int *w, int *h) { (void)d; castos_window(); if (w) *w = cw.w; if (h) *h = cw.h; }
FBX void fbGetDisplayInfo(void *d, int *w, int *h, unsigned long *physical, int *stride, int *bpp) {
    fbGetDisplayGeometry(d, w, h);
    if (physical) *physical = ~0ul;
    if (stride) *stride = cw.w * 4;
    if (bpp) *bpp = 32;
}
FBX void fbDestroyDisplay(void *d) { (void)d; }
FBX void *fbCreateWindow(void *d, int x, int y, int w, int h) { (void)d; (void)x; (void)y; (void)w; (void)h; return &cfb_token; }
FBX void fbDestroyWindow(void *w) { (void)w; }
FBX int fbSetDisplayOption(void *d, int option, ...) { (void)d; (void)option; return 0; }   /* (what it sets, e.g. the plane's format: nothing to set here) */
static void *castos_proc(const char *name) {
#define P(n) if (!strcmp(name, #n)) return (void *)n;
    P(fbGetDisplay) P(fbGetDisplayByIndex) P(fbGetDisplayGeometry) P(fbGetDisplayInfo) P(fbDestroyDisplay) P(fbCreateWindow) P(fbDestroyWindow) P(fbSetDisplayOption)
#undef P
    return 0;
}
