# Build with: make            (needs aarch64-linux-gnu-gcc; run tests under qemu-aarch64 on an x86 host)
CC       = aarch64-linux-gnu-gcc
CFLAGS  ?= -O1 -g -Wall -Wno-unused-function -Wno-parentheses -Wno-unused-variable -static
SRCS     = a32jit.c a32jit.h a64.h thumb.inc dsp.inc gaps.inc vfp.inc neon.inc flagfx.inc
LOWTEXT  = -Wl,-Ttext-segment=0x60000000      # keep the low 1.5 GB free for guest addresses
all: harness jrun faulttest faultvec harness_nolive edgetest fxcheck
harness: harness.c $(SRCS);       $(CC) $(CFLAGS) -o $@ harness.c a32jit.c
harness_nolive: harness.c $(SRCS); $(CC) $(CFLAGS) -DA32JIT_NO_LIVENESS -o $@ harness.c a32jit.c
jrun: jrun.c $(SRCS);             $(CC) -O2 -g -Wall -Wno-unused-function -Wno-parentheses -Wno-unused-variable -static $(LOWTEXT) -o $@ jrun.c a32jit.c
faulttest: faulttest.c $(SRCS);   $(CC) $(CFLAGS) $(LOWTEXT) -o $@ faulttest.c a32jit.c
faultvec: faultvec.c $(SRCS);     $(CC) $(CFLAGS) $(LOWTEXT) -o $@ faultvec.c a32jit.c
clean:; rm -f harness harness_nolive jrun faulttest faultvec edgetest fxcheck tests/*.bin tests/corpus/out/*
edgetest: tests/edgetest.c $(SRCS);  $(CC) $(CFLAGS) $(LOWTEXT) -o $@ tests/edgetest.c a32jit.c
fxcheck: tests/fxcheck.c $(SRCS);    $(CC) -O2 -g -static $(LOWTEXT) -o $@ tests/fxcheck.c
