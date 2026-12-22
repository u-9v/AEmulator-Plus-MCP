# ARM32 -> AArch64 JIT for AEmulator-Plus: handoff

Everything here was built and verified inside an **x86_64 sandbox** (1 core, 3 GB) by running the generated arm64 code under
`qemu-aarch64` and comparing against independent ARM32 models. **No real device was ever available, so no speedup has been
measured.** All performance work so far is guided by a dynamic instruction-count proxy (see "Profile mode").

## 1. Goal and context
Replace the CPU core of `libqemu_arm.so` (the ARM32 translator used by the **native (n64) engine** of AEmulator-Plus) with a
purpose-built A32/T32 -> A64 JIT, aiming for several-times-faster CPU execution at the same compatibility. Roadmap used:
1. baseline/oracle  2. integer core (A32+T32)  3. VFP/NEON  4. QEMU integration (not started)  then 5. gap closure + optimisation (current).

### What the AEmulator-Plus zip showed (user-supplied archive)
* Three different QEMU builds: (a) `libqemu_arm.so` = native engine, **stock-ish QEMU 8.2.7 linux-user** (user confirms near stock;
  no source/patches for it in the zip); (b) `libqemu_aemuplus_arm.so` / `_x86.so` = KK/GB engines, QEMU 8.2.4 + 112 patches and ~15k
  lines of `guest_*.c` (binder, ashmem, SELinux...) in `native/qemu_kk_new_aemuplus` (source in zip); (c) x86/x86_64 guest builds.
* Native engine: the runner (`native/guest64/*/run64.c`, `libaemu64_<api>.so`, API 21-37) is itself the process loader, installs a
  seccomp filter + SIGSYS handler that emulates binder/ashmem/xattr/procfs etc., and loads `libqemu_arm.so` (static aarch64 ELF) as
  the "program" with `-B 0` (**guest address == host address**). The translator's own host syscalls hit the same filter.
  So replacing only the CPU loop is viable; the rest of linux-user (ELF load, syscall/struct conversion, signal frames, clone/exec,
  futex, TLS) is reused unchanged. The JIT is designed around guest_base == 0.
* Android 5-17 32-bit userland => only ARMv7-A + Thumb-2 + VFPv3/v4 + NEON needed on the native engine (no ARMv5/6, Jazelle).

## 2. Status
| Area | State |
|---|---|
| A32 + T32 integer core (all data-processing, mul/long mul, ld/st, ldm/stm, exclusives, branches, IT, CBZ, TBB/TBH, DSP, saturating, SWP, bitfield, div, rev, ext) | done, fuzz-clean |
| Media/parallel family (S/Q/SH/U/UQ/UH ADD16/ASX/SAX/SUB16/ADD8/SUB8 + GE, SEL, PKH, USAD8/A8, SSAT16/USAT16, XTB16, SMUAD/SMUSD/SMLAD/SMLSD/SMLALD/SMLSLD, UMAAL, MRS/MSR APSR) | done, fuzz-clean |
| VFPv3/v4 scalar (S/D, fused/non-fused MAC, compare, int/fixed/half conversions, VCVTR, FPSCR, VMOV forms, VLDR/VSTR/VLDM/VSTM incl. FLDMX) | done, fuzz-clean (IXC compared loosely, see 6) |
| NEON (3-same, 3-diff, shifts, modimm, 2-reg-misc, by-scalar, VEXT, VTBL/VTBX, VDUP, f16 VCVT, VLDn/VSTn all forms) | done, fuzz-clean |
| Fault precision (guest pc, live regs r0-r14, NZCV, ITSTATE at a host SIGSEGV) | done, verified vs oracle |
| Real-code corpus (compiler output, ARM+Thumb, -O0/-O2/-Os/-O3, auto-vectorised NEON) | 30/30 integer + 15/15 FP/NEON identical to qemu-arm *before* the liveness work |
| Milestone 4: QEMU 8.2.7 integration | **not started** (plan in section 9) |
| Optimisation | profile mode done; **flag-liveness pass is in progress and NOT yet clean** (section 7) |

Fuzz volumes before the liveness work: ~125k integer, ~30k VFP, ~70k NEON, ~28k media vectors, 1.5k fault vectors, all 0 failures.

## 3. Source layout (`a32jit/`)
| File | Purpose |
|---|---|
| `a32jit.h` | public API, `A32State` (guest state, offsets used by generated code), exit reasons, fault-info API |
| `a64.h` | AArch64 encoder (integer, FP/SIMD loads/stores, bitmask immediates, FP conversions) |
| `a32jit.c` | core: stubs, block cache/chaining/dispatch, ARM translator and shared "cores" (`dp_core`, `ldst_core`, `ldstm_core`, `mul_core`, `excl_core`...), profile mode, block translation incl. liveness pre-pass |
| `thumb.inc` | T16/T32 decoders + IT handling (call the same cores) |
| `dsp.inc` | SMULxy/SMLAxy/SMULWy/SMMUL*/QADD*/SSAT/USAT/SWP |
| `gaps.inc` | helper-call mechanism (`call_helper`) + parallel add/sub, SEL, USAD8, SSAT16, XTB16, dual multiplies, PKH, MRS/MSR |
| `vfp.inc` | scalar VFP |
| `neon.inc` | NEON data-processing + VLDn/VSTn |
| `flagfx.inc` | per-instruction NZCV read/write decode + `fx_peek_live` (liveness analysis, WIP) |
| `harness.c` | differential test runner (vector file -> JIT -> compare), SEGV diagnostics, `HTRACE=1` per-vector trace |
| `jrun.c` | user-mode ELF32 runner (few EABI syscalls); `JRUN_PROF=1` prints host/guest instruction expansion |
| `faultvec.c`, `faulttest.c` | fault-precision checkers |
| `tests/gen.py` `gen_t.py` | ARM / Thumb integer vector generators (Unicorn oracle); categories incl. `media`, `flags` |
| `tests/gen_fp.py` `gen_neon.py` | VFP / NEON generators (`arm`/`thumb`) |
| `tests/gen_fault.py`, `tests/vecfmt.py`, `tests/fxdis.py` | fault vectors, record format, capstone disassembler for a vector |
| `tests/corpus/` | freestanding C programs, `run.sh` (integer), `run_fp.sh` (FP/NEON), `prof.sh` (expansion ratios) |
| `Makefile` | builds all; `harness_nolive` = liveness disabled (`-DA32JIT_NO_LIVENESS`) |

## 4. Design in brief
* **Registers:** guest r0-r14 pinned to host x0-x14 (upper 32 bits always zero); x28=A32State*, x27=dispatch table; x15-x17 and x19-x22 are temporaries.
  Guest NZCV lives in host NZCV (A32 and A64 add/sub/adc/sbc flag semantics are identical, conditions share numbering).
* **Memory:** guest loads/stores are plain host loads/stores on the zero-extended address (guest_base 0). Accepted deviation: base+offset that wraps past 4 GB faults instead of wrapping.
* **State/FP:** D/Q registers stay in `A32State.d[]` (Q n = d[2n], d[2n+1], 16-byte aligned) and are loaded into scratch v16-v31 per instruction. Host FPCR mirrors guest RMode/FZ/DN/AHP; host FPSR carries cumulative flags (synced at enter/exit; `fpcum`). VFP compare flags are kept in the FPSCR image (`fpscr`). NEON FP ops bracket themselves with FPCR=FZ|DN ("standard FPSCR"). `a32_get_fpscr/a32_set_fpscr` compose the guest-visible value.
* **Blocks:** translate from a key (pc | thumb) up to 96 insns; direct chaining (patched `b`), shared indirect dispatch stub (hash table, no flag clobber), irq check in every block prologue, enter/exit stubs spill r0-r14/NZCV/FP regs. Conditional execution via skip branches; IT state tracked at translation time (a block never ends inside an IT).
* **Exits:** `a32jit_run` returns SVC / UNDEF / BKPT / UNSUPPORTED / IRQ; `r[15]` is a key (bit0 = Thumb). Unknown/unsupported encodings return `A32_EXIT_UNSUPPORTED` with the opcode.
* **Helper calls:** rare ops call C helpers via `call_helper` (spill r0-r14, save NZCV in callee-saved x19, call, reload).
* **Faults:** per-instruction map (host offset -> guest pc + architectural ITSTATE); `a32jit_fault_info(host_pc, &info)`. Live guest regs are in host x0-x14 / PSTATE at the fault.
* **Invalidation:** `a32jit_invalidate(start,end)` flushes everything on any overlap (simple). Single-threaded API for now (needs a lock for M4).
* **Profile mode:** `a32jit_set_profile(j,1)`; counts executed host/guest instructions and blocks into `A32State.prof[]`.

## 5. Test infrastructure
Build: `make` (needs `aarch64-linux-gnu-gcc`, `qemu-user`, `gcc-arm-linux-gnueabihf`, python `unicorn` 2.1.4 + `capstone`).
```
cd tests
python3 gen.py 5000 <seed> [media|flags|...]     && qemu-aarch64 ../harness vec.bin 5     # ARM integer
python3 gen_t.py 5000 <seed> [media|flags|...]   && qemu-aarch64 ../harness vec.bin 5     # Thumb integer
python3 gen_fp.py 5000 <seed> arm|thumb          && qemu-aarch64 ../harness vec.bin 5     # VFP
python3 gen_neon.py 5000 <seed> arm|thumb [grp]  && qemu-aarch64 ../harness vec.bin 5     # NEON
python3 gen_fault.py 1500 <seed> && qemu-aarch64 ../faultvec fv.bin                       # fault precision
python3 fxdis.py vec.bin <index>                                                         # disassemble a vector
cd tests/corpus && ./run.sh [sha sortx mathx vmx strx] ; ./run_fp.sh [fpx neonx vecx] ; ./prof.sh [fp]
```
Harness output: `pass= fail= unsupported=`; verbose arg N prints first N failures with inputs. Oracle for state = Unicorn (Cortex-A15 model) run on the same bytes; corpus oracle = `qemu-arm`.

## 6. Oracle quirks / deliberate deviations (important when triaging)
* Unicorn **cannot** be used for fault state (reports a bogus PC, clears ITSTATE) - `gen_fault.py` derives truth by prefix execution.
* IXC (inexact) differs on float->int conversions (A64 FCVTZ* sets it, the oracle does not): VFP suite ignores IXC only (`relax=2`); NEON FP suite ignores all cumulative bits except QC (`relax=1`).
* FPSCR writes clear reserved/trap bits `0x0008ff60`. `VMRS` of FPSID/MVFR is UNDEF in the oracle at user level (left unsupported). `MRS` returns flags|Q|GE|0x10 (T/IT bits read 0).
* VRECPS/VRSQRTS and NEON VMLA.F32 are emulated **unfused** (AArch32 / current QEMU behaviour), not with A64's fused FRECPS/FMLA.
* Generator-invalid encodings produce oracle-only behaviour (see the SSAT16-alias case in section 7). Regs in generated IT/branch tests are kept in ranges that avoid UNPREDICTABLE forms.
* **Do not name a script `dis.py`** in `tests/`: it shadows Python's stdlib `dis` and silently breaks the generators.
* Not supported on purpose: FPSCR LEN/STRIDE short-vector mode (nothing emits it), crypto extensions, ARMv8 AArch32 additions (VSEL, VRINT*, VMAXNM, CRC32...), big-endian SETEND, kernel-mode forms.

## 7. Flag liveness (done) and latest fixes
Liveness is on by default (`-DA32JIT_NO_LIVENESS` or `make harness_nolive` disables it).
The Thumb `flags` failures noted earlier were generator bugs: code over 64 bytes was silently truncated in the vector record,
and UNPREDICTABLE SSAT16/USAT16, SP-destination and PC-operand forms were emitted.

Fixed in the JIT:
* Lookahead stays inside the block's 4 KB page (it could fault on unmapped memory) and the bytes it reads are recorded in
  `dlo/dhi`, so `a32jit_invalidate` drops blocks that depended on them.
* `[rn, rm, rrx]` load/store offsets are now counted as reading C.
* ITSTATE: `a32jit_run` honours `A32State.itstate` on entry (separate "resume blocks") and exits inside IT blocks write it back.

New tests: `tests/edgetest.c` (hand-written cases), `tests/fxcheck.c` (checks `flagfx.inc` against the translator on random
encodings: `fxcheck <n> <seed> arm|thumb|thumbit`), `tests/all.sh <harness> <count> <seed>...` (all differential suites).

Known deviation: liveness does not treat loads/stores as flag readers, so the NZCV seen by a guest fault handler may be stale
(the same applies at UNDEF/UNSUPPORTED exits). This has not been measured or tested by targeted cases.
M4 also still has to turn a translator fetch from unmapped memory into a guest fault.

**Measured effect on real compiler output (dynamic host instructions per guest instruction, `JRUN_PROF=1`):**
```
sha    mthumbO2  liveness OFF ratio=1.566 | ON ratio=1.492 | output-identical
sha    marmO2    liveness OFF ratio=1.520 | ON ratio=1.520 | output-identical
vmx    mthumbO2  liveness OFF ratio=2.557 | ON ratio=1.925 | output-identical
vmx    marmO2    liveness OFF ratio=1.891 | ON ratio=1.891 | output-identical
strx   mthumbO2  liveness OFF ratio=2.286 | ON ratio=1.891 | output-identical
strx   marmO2    liveness OFF ratio=1.891 | ON ratio=1.891 | output-identical
sortx  mthumbO2  liveness OFF ratio=1.532 | ON ratio=1.352 | output-identical
sortx  marmO2    liveness OFF ratio=1.442 | ON ratio=1.442 | output-identical
```
(`output-identical` = JIT output byte-identical to `qemu-arm`.)

### Profile baseline (before liveness; `tests/corpus/prof.sh`)
Dynamic host-instructions per guest instruction on the integer corpus: ~1.5-2.9 (Thumb worst, 2.3-2.9; ARM ~1.5-2). The count excludes the ~10-instruction shared dispatch stub per indirect branch (add `prof[3]` accounting if you want it included).

### Interrupt check (backlog item 2, done)
`A32State.irq` is now checked on backward or self static exits, in the indirect dispatch stub, and in `a32jit_run` before entering
a block, not in every block prologue. Any new way of jumping between blocks (superblocks, shadow call stack, inline lookup)
must keep a check on every possible cycle; `tests/edgetest.c` covers the loop shapes.
Measured gain is marginal. Host/guest ratio over the corpora: integer 1.718 -> 1.687 with the dispatch check counted
(1.665 as `prof.sh` reports it, since it omits the dispatch stub), FP 2.530 -> 2.528. Backlog item 1 (indirect branches) is the
next place to look.

## 8. Optimisation backlog (ordered by expected payoff; none implemented yet except liveness WIP)
1. **Indirect branches / returns:** replace the shared dispatch stub (one badly-predicted `br`) with per-site inline hash lookup; add a **shadow call stack** (guest ret key + host ret addr, verify with eor/cbnz, `ret x` so the hardware RAS predicts); continue translation after `bl` in the same block.
2. **irq check only on backward static exits and in dispatch** instead of every block prologue (saves 2 instrs/block).
3. **FP/NEON register cache** (block-local, Q-pair granularity over v16-v31, dirty write-back at exits/helper calls/cond regions; fault map must describe dirty regs so the signal path can flush). Biggest win for FP/NEON loops (today each op = 2 loads + op + store).
4. **Trace/superblock formation** across unconditional `b`; merge consecutive same-condition instructions (IT blocks, ARM predicated runs) under one skip branch (needs flag-write info from `flagfx`).
5. **Addressing:** register-offset `[rn, rm{, lsl #n}]` as one A64 instruction, pre/post-index forms, direct sp-relative offsets for LDM/STM (keep restartability: write back last), constant-fold literal address computation. (Do **not** fold literal-pool *values* - JITs patch them.)
6. Cheaper `nz_c_keepv` when only some flags live; block-level carry/overflow caching.
7. Larger dispatch table / better hash, smarter invalidation (per-page), code-cache GC instead of full flush.

## 9. Milestone 4 plan (QEMU integration; not started)
1. Build vanilla QEMU 8.2.7 `qemu-arm` (linux-user, static, aarch64 host). Source tarball was fetched from `codeload.github.com/qemu/qemu/tar.gz/refs/tags/v8.2.7` (not in the zip). Needs cross-built static glib/pcre2/libffi/zlib (apt has no arm64 archive in the sandbox; the zip's `native/qemu_kk_new_aemuplus/build_linuxaarch64_zig.sh` shows how the project builds them with zig). Verify against the shipped `libqemu_arm.so` (static-pie, Ubuntu 22.04 GCC 11.4) and the project tests (`tests/qemu`, `native/guestshim/tests`).
2. Replace `cpu_exec()` use in `linux-user/arm/cpu_loop.c` with `a32jit_run` behind an env switch (e.g. `AEMU_JIT=0` -> TCG). Keep `CPUARMState` as source of truth: copy regs[16], NZCV (QEMU stores NF/ZF/CF/VF split), QF, GE, thumb, condexec_bits, TPIDRURO/RW (`cp15`), VFP zregs/fpscr in and out around each run (or alias `A32State.d` to `vfp.zregs`). Map exits to the existing EXCP_SWI/UDEF/BKPT handling (EABI: r7 = number); `cacheflush` (0xf0002) -> `a32jit_invalidate`; `set_tls` (0xf0005) -> `tpidruro`.
3. Host SIGSEGV/SIGBUS inside generated code: use `a32jit_fault_info` + ucontext x0-x14/PSTATE to build the guest fault, then reuse QEMU's guest-signal delivery. Async signals: set `A32State.irq` and leave at the next block.
4. Multi-threading (one host thread per guest thread): lock around translate/invalidate/flush, per-thread `A32State`, shared code cache.
5. Self-modifying code: rely on `cacheflush` + explicit invalidation; consider a page-protect fallback mode for guests that do not flush (ART/Dalvik JIT dual mappings).
6. Interplay with the runner: seccomp/SIGSYS emulation keeps working unchanged because syscalls still go through QEMU's linux-user layer; the runner expects the translator's signal handlers to cooperate with `relay32` (see `run64.c` comments around lines 2630 and 3030).

## 10. Environment notes
* Sandbox: Ubuntu 24.04 x86_64, no root issues; apt/PyPI/GitHub reachable, other domains blocked. Installed: `qemu-user` 8.2.2 (oracle for the corpus), `gcc-aarch64-linux-gnu`, `gcc-arm-linux-gnueabihf`, `unicorn`, `capstone`. No zig, no arm64 libs.
* Tool calls are capped at 300 s and background processes die with the call: the double-emulated corpus (JIT under qemu-aarch64) must be run in slices (`run.sh sha sortx`, ...).
* `jrun`/`harness` must be linked with `-Wl,-Ttext-segment=0x60000000` where guests use low addresses (Makefile does this for `jrun`, `faulttest`, `faultvec`).
* The original AEmulator-Plus zip was extracted to `/tmp` for study; it is not part of this handoff.

## 11. Quick start for the next person
```
tar/zip -x ; cd a32jit ; make
cd tests && python3 gen_t.py 4000 1 && qemu-aarch64 ../harness_nolive vec.bin 3   # known-good baseline
python3 gen_t.py 4000 1 flags && qemu-aarch64 ../harness vec.bin 8                 # the failing liveness case
```
First tasks: (1) fix/triage the liveness failures (section 7) and extend `flags` generators; (2) re-run every suite + corpora; (3) continue the backlog in section 8 using `prof.sh` ratios as the metric; (4) start milestone 4 on a machine/device where speed can actually be measured.


## Milestone 4: integrated into QEMU and the app (2026-12-21)
See `native/qemu_a32jit/README.md`. Verified on x86 under `qemu-aarch64`: `tests/stress.c` (signals, threads, faults, IT resume,
kuser helpers, self-modifying code, fork) and the 45 corpus builds. **Not yet verified:** building the APK, running under the
app's runner (`libaemu64_*`, its seccomp filter and signal wrappers), Android firmware, any real ARM64 CPU, and speed.

Found only by running real programs (now fixed): Thumb MRC p15 fell back to TCG, `strd rX, rX` and `bx pc` were rejected,
and `current_cpu` was unset in the glue. Watch `AEMU_JIT_LOG=1` output on real firmware for more.

Next: measure on a device; then per-block invalidation (Dalvik/ART JIT guests will flush often), per-thread memory,
indirect branches (backlog item 1).

## Shared code cache (2026-12-22)
On a device, boot under the JIT took 64 s against 36 s under QEMU. Causes: every thread translated everything into its own
cache; every mmap/mprotect/munmap made every thread scan all blocks and leave the generated code, and an overlap flushed
the whole cache. Now one `Jit` serves all threads (per-thread dispatch table holding `~key`; lock only for translation and
invalidation), invalidation kills single blocks through a page index, and QEMU reports only executable-page changes.
x86 sandbox under qemu-aarch64 (old JIT / stock QEMU / new): 16 threads + mmap churn 30-42 / 20 / 2.5 s, indirect-call loop
90 / 24 / 6 s. These are not device timings. Single-threaded users of the API are unchanged; multi-threaded ones call
`a32jit_set_shared` and handle `A32_EXIT_FULL`.
