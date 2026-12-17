# qemu_kk_new_aemuplus

Only our changes to QEMU 8.2.4 (the translator behind `libqemu_aemuplus_arm.so` / `libqemu_aemuplus_x86.so`); the QEMU source itself is not included.

- `patches/*.patch`: apply in order to a pristine QEMU 8.2.4 tree with `patch -p1`.
- `src/*`: new files, copied into `linux-user/`.
- `src-target/i386/target_proc.h`: replaces `linux-user/i386/target_proc.h`.

Base archive: https://github.com/qemu/qemu/archive/refs/tags/v8.2.4.tar.gz (sha256 `f446b29757094234c7a766a47af3d35a93d62d331f03befffd2e969d1c05ea56`).


Credits to SENSES for this QEMU source!!

## Recovery hardware quirks handled in the translator (2026-12-13)

These used to be byte-signature patches on the recovery binary (`RecoveryImage`, `ElfPatch`) and are now emulator behaviour:

| Quirk | Where | Replaces |
|---|---|---|
| `pld`/`pldw` with bits 15:12 clear, `pldw` on CPUs without v7 MP | `patches/0114-arm-pld-pldw-any-cpu.patch` | `ElfPatch.fixPldHints`, `TreeFixer.pldHints`, recovery pld rewrite |
| `FBIOPUT_VSCREENINFO` honoured (32 bpp → real pitch, `smem_len`, layout); agreed format published to `GUEST_FB_INFO` | `src/guest_fb.c` | `RecoveryImage.patchFramebuffer` |
| EVIOC* answers on a FIFO at `dev/input/event<N>` (absolute `open()` now reaches it too); `GUEST_INPUT_PROTO=B` advertises `ABS_MT_SLOT`, a client reading its range writes `GUEST_INPUT_INFO` | `src/guest_input.c`, `src/guest_binder.c` | `RecoveryImage.patchEvdevProbes` |
| `KDSETMODE` / `KDGETMODE` answered on `dev/tty0` (the minui of Android 1.0 / 1.1 opens it and gives up silently, before it opens fb0, when the ioctl fails); the app creates the node for API 1..2 only (`RecoveryImage.needsTty0`) | `src/guest_fb.c` | nothing (those recoveries drew nothing) |

The app still applies the old patches when no translator runs (native 32-bit recovery) or when
`RecoveryImage.TRANSLATOR_HANDLES_RECOVERY_HW` is false (ship that with a libqemu built before these changes).

The `dev/tty0` row has its own switch, `RecoveryImage.TRANSLATOR_ANSWERS_TTY`: it needs a libqemu built from this `src/guest_fb.c`. With an older libqemu set it
false and the app leaves the node out, as before.

## Samsung 1.5 display surface (2026-12-17)

Samsung's `libui` (`EGLDisplaySurface::mapFrameBuffer`, Android 1.5, e.g. GT-I5700 I5700XXIK7) issues private s3c-fb ioctls on fb0 after the
standard ones and gives up on the first failure, leaving the window without its magic word / size / base: SurfaceFlinger then crashed
system_server (SIGSEGV, PC = 0) and zygote exited with it. `src/guest_fb.c` now answers `S3C_FB_VS_START` (0x4667), `S3C_FB_SET_VSYNC_INT`
(0x40044735) and `S3C_FB_OSD_STOP` (0x46ca) next to the two it already answered. Needs a libqemu built from this `src/guest_fb.c`.
