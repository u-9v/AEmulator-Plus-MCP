# libqemu_a32jit.so: the experimental "A32 JIT for 32-bit programs" setting

QEMU 8.2.7 `arm-linux-user` (GPL-2.0) in which [a32jit](jit/) runs the guest code. QEMU still does system calls, signals,
memory mapping and threads. The shipped `libqemu_arm.so` is not modified; the setting only changes which file the native
engine's runner is given (`AEMU64_QEMU`).

* `build.sh` rebuilds the binary. Built with Ubuntu 24.04's gcc 13 / glibc 2.39 (the shipped translator: gcc 11 / glibc 2.35).
* One 64 MB code cache shared by all guest threads (only written pages take memory); fork children inherit it. Each thread
  has its own 256 KB dispatch table. When the cache is full it is emptied with every thread stopped.
* Anything the JIT cannot execute runs as one instruction on TCG, which stops the other threads for that moment.
* `/proc/self/stat` reports the guest thread count (qemu-8.2.7-proc-stat-threads.patch). With 0 there, ART aborts the 32-bit zygote.
* The guest CPU is QEMU's "max", as with libqemu_arm.so. ARMv8 LDA/STL/LDAEX/STLEX and the FP/NEON additions (VSEL, VMAXNM/VMINNM,
  VRINT*, VCVT{A,N,P,M}) and CRC32/CRC32C are translated (test: tests/crc.c); the other ARMv8
  additions run on TCG (correct but slow), and HWCAP2 is 0 under the JIT so libraries do not pick AES/SHA/CRC32.
* A `cacheflush`, or a mapping change that affects executable pages, drops only the blocks on those pages (their first
  instruction, a NOP, is patched into a branch). Data mappings cost nothing.
* Each distinct instruction that falls back to TCG is written to stderr once per process (up to 32).
* The N/Z/C/V flags seen by a guest SIGSEGV handler can be stale when a later instruction would have overwritten them.
* Environment: `AEMU_JIT=0` uses TCG in the same binary; `AEMU_JIT_LOG=1`: see above.
* Carried over from the shipped `libqemu_arm.so`, and required by the runner: ioctls QEMU does not know go to the host
  (binder, ashmem, ion), `process_vm_readv`/`writev` are forwarded, xattr calls answer ENOSYS (`--disable-attr`),
  `prctl(PR_SET_VMA)` and `prctl(PR_SET_SECCOMP)` return 0. The shipped binary's source is not in the tree: after a rebuild, compare the two.

Also run `tests/v8fp.c` (output must equal the `AEMU_JIT=0` output), `tests/smp.c` (threads sharing the cache) and `tests/armv8.c` (build line in the file) as ARM and as Thumb.

Test a build on an x86 PC (all lines must say ok, with and without the JIT):

    arm-linux-gnueabihf-gcc -O2 -march=armv7-a -mfpu=neon -static -o stress tests/stress.c -lpthread -lm
    qemu-aarch64 ../../app/src/main/jniLibs/arm64-v8a/libqemu_a32jit.so -B 0 ./stress

`jit/HANDOFF.md` describes the JIT itself and its own tests.
