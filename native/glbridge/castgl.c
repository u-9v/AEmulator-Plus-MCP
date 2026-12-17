/* AEmulator Plus, 2026-12-15: the GL bridge's guest driver for glibc firmware (CastOS). GPL-3.0.
 * guest.c built as it is, with what bionic and liblog would give. One library stands in for libEGL.so and libGLESv2.so. */
#define AEMU_GLIBC 1
#include <stdarg.h>
#include <stdio.h>
#include "guest.c"

int __android_log_print(int prio, const char *tag, const char *fmt, ...) {
    (void)prio; va_list ap; va_start(ap, fmt);
    fprintf(stderr, "[%s] ", tag); vfprintf(stderr, fmt, ap); fputc('\n', stderr);
    va_end(ap); return 0;
}
int __system_property_get(const char *name, char *value) { (void)name; value[0] = 0; return 0; }
