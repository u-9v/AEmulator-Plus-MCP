/* Prints the sizes, offsets and values of the real OMX headers (OMX_HEADERS=<dir>); abi_mine.c prints the same from omx_abi.h; run.sh diffs the two. */
#include <stdio.h>
#include <stddef.h>
#include <OMX_Core.h>
#include <OMX_Component.h>
#include <OMX_Audio.h>
#include <OMX_AudioExt.h>
#include <OMX_Video.h>
#include <OMX_VideoExt.h>
#include <OMX_IndexExt.h>
#include <OMX_IVCommon.h>
#define V(x) printf("%s %lu\n", #x, (unsigned long)(unsigned)(x))
#define S(t) printf("sizeof %s %zu\n", #t, sizeof(t))
#define FV(m) printf("video.%s %zu\n", #m, offsetof(OMX_PARAM_PORTDEFINITIONTYPE, format.video.m))
#define AV(m) printf("audio.%s %zu\n", #m, offsetof(OMX_PARAM_PORTDEFINITIONTYPE, format.audio.m))
#define O(t, m) printf("offsetof %s.%s %zu\n", #t, #m, offsetof(t, m))
int main(void) {
#include "abi_list.h"
    return 0;
}
