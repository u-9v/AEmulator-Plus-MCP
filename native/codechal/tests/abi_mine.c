#include <stdio.h>
#include <stddef.h>
#include "../omx_abi.h"
#define V(x) printf("%s %lu\n", #x, (unsigned long)(unsigned)(x))
#define S(t) printf("sizeof %s %zu\n", #t, sizeof(t))
#define FV(m) printf("video.%s %zu\n", #m, offsetof(OMX_PARAM_PORTDEFINITIONTYPE, video.m))
/* mine names the union's video member directly: the audio port definition overlays the same bytes (AUD_CONC / AUD_ENC in omx_plugin.c) */
#define AUDMAP_cMIMEType video.cMIMEType
#define AUDMAP_pNativeRender video.pNativeRender
#define AUDMAP_bFlagErrorConcealment video.nFrameWidth
#define AUDMAP_eEncoding video.nFrameHeight
#define AV(m) printf("audio.%s %zu\n", #m, offsetof(OMX_PARAM_PORTDEFINITIONTYPE, AUDMAP_##m))
#define O(t, m) printf("offsetof %s.%s %zu\n", #t, #m, offsetof(t, m))
int main(void) {
#define format video   /* mine names the union's video member directly */
#include "abi_list.h"
    return 0;
}
