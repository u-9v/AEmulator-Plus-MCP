#include <stdio.h>
#include <stdarg.h>
#include <stdlib.h>
int __android_log_write(int p, const char *t, const char *m) { if (p >= 5) fprintf(stderr, "%s: %s\n", t ? t : "", m); return 0; }
int __android_log_buf_write(int b, int p, const char *t, const char *m) { return __android_log_write(p, t, m); }
int __android_log_vprint(int p, const char *t, const char *f, va_list ap) { char b[2048]; vsnprintf(b, sizeof b, f, ap); return __android_log_write(p, t, b); }
int __android_log_print(int p, const char *t, const char *f, ...) { va_list ap; va_start(ap, f); __android_log_vprint(p, t, f, ap); va_end(ap); return 0; }
int __android_log_buf_print(int b, int p, const char *t, const char *f, ...) { va_list ap; va_start(ap, f); __android_log_vprint(p, t, f, ap); va_end(ap); return 0; }
void __android_log_assert(const char *c, const char *t, const char *f, ...) { fprintf(stderr, "assert %s\n", c ? c : ""); abort(); }
int __android_log_is_loggable(int p, const char *t, int d) { return p >= d; }
