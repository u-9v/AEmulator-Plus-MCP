# KaiOS firmware

Written against the Nokia 2780 Flip (`WND`, QM215/MSM8937, KaiOS 3.0 build 00.2238.20.13, Gecko 84.0.3, EDL package).

## What the image is
KaiOS 3 is Gecko (`/system/b2g/b2g`, started by `b2g.sh`) on a 32-bit Treble Android 10 userland: hwservicemanager, HIDL HALs in `/vendor/bin/hw`,
apex, netd, audioserver. No zygote, system_server, SurfaceFlinger or framework.jar. Helpers: `fakeappops`, `gonkservices`, `gonksched`, and the
Rust `api-daemon` (device APIs for the web apps). KaiOS 2.x (Gecko 48) is Firefox OS underneath and uses the Firefox OS path.

## What the app does (`core/KaiOs.kt`, `GuestVm.doKaiOs`)
- Recognised by `Vendor=KAIOS`, `system/kaios`, `api-daemon.sh` or a `kaios-*` web app; named `KaiOS 3.0` (Gecko 84) / `KaiOS 2.5` (Gecko 48).
  `FirefoxOs.isFirefoxOs` is false for Treble KaiOS.
- Starts at 240x320, 160 dpi. fb0's physical size follows the density, as for Firefox OS.
- Boot: binderd + hwbinderd + vndbinderd, then the tree's own init plan without zygote/SurfaceFlinger (the engine's composer/allocator replace the
  board's through `startService`), then fakeappops, gonkservices, gonksched, api-daemon, and Gecko last. Gecko is restarted up to 3 times.
- Keys: soft left/right (357/358), D-pad, centre, Call/End, C = backspace (158 -> DEL). Default nav strip `NavControls.KAIOS_BUTTONS`;
  the touch-device layout is made KaiOS's by `KaiOs.touchLayout`.

## Gecko's library path (2026-12-21)

The API 29 runner removes `LD_LIBRARY_PATH` on every exec (the linker's namespaces decide instead). That also removed the one `b2g.sh`
sets, and `/system/b2g/b2g` died with `library "libmozglue.so" not found` (log 48hh3v). A value that names `/system/b2g` is now kept,
and `/apex/com.android.runtime/lib` is added to its end (`libxul.so` then needed `libandroidicu.so` from there).

## netd and eBPF (2026-12-21)

Nothing runs `bpfloader`, so `netd` waited for `bpf.progs_loaded` and Gecko's first name lookup never returned. The KaiOS boot sets
`bpf.progs_loaded=1` and `ro.product.first_api_level=27`.

## Radio and Codec2 (2026-12-21)

* `mediaswcodec` could not link the preloaded `libaemuxattr.so` from its APEX namespace; it now starts without it.
* Gecko waits for `android.hardware.radio@1.1`; `hidl11=1` in `aemu-radio.conf` makes the 32-bit service register it (rebuilt armv7 asset).
* The KaiOS boot now writes that configuration and serves the modem socket.

## Black screen: the composer dropped every frame (2026-12-21)

Gecko drew and presented, and `hwc2fb` logged `no mappable fd in client target`. `native/hwcomposer/build-zig.sh` compiles against musl
headers (64-bit `off_t`) and runs against 32-bit bionic (32-bit), so `lseek` returned a few bytes as each buffer's size; `mmap` and
`pwrite` had the same mismatch. `hwcomposer.c` now declares them as bionic does; `hwcomposer.default.so` is rebuilt for every
`engines/n64-*/arm32` set (the same file, so it also affects 32-bit firmware of kernels 28-34 that copies to fb0).

## Black screen again: mode 3 with the firmware's own gralloc (2026-12-21, third log)

`debug.aemu.gl=3` was chosen because `hwcomposer.default.so` mentions the property, but direct presentation also needs the AEMU_META
gralloc to leave the bridge's note in each buffer. KaiOS keeps the firmware's own allocator, so `direct_present()` found no note and
`hwc2fb` copied guest memory that mode 3 never writes (`blit: fd=.. size=155648`, `gpu_frames_submitted 0`, fb0 all `000000ff`).
`doKaiOs` now always picks mode 2 (frames read back on swap) unless a `glmode` file in the image directory says otherwise.
The `keystore` abort (no keymaster) and the missing `libandroidicu.so` for `mediaserver` are separate and do not cause this.

## Missing binder services (2026-12-21)

vold, wificond and imsservicemanager are not there, and each lookup waited 5 s. `native/binder-stub` registers those names and
refuses every call. Storage management, Wi-Fi and IMS still do not work. The wificond stand-in registered on a phone (log 09:18);
the vold and imsservicemanager ones have not been run.

## No TCP connection: SO_MARK in qemu-arm (2026-12-21)

Gecko requested its apps from api-daemon (`127.0.0.1:80`) and no connection was ever made (about 400 attempts reached
`CONNECTING_TO`, none `CONNECTED_TO`). netd's fwmarkd sets `SO_MARK` on each socket, and `libqemu_arm.so` answered
`ENOPROTOOPT` itself. KaiOS 3 therefore runs on its own `libqemu_kaios.so`, built from `libqemu_arm.so` by
`tools/patch_qemu_arm_so_mark.py`; other firmware is unchanged.

## Every app file "404 Not Found": port 80 of the phone (2026-12-21)

The 404 answers did not look like api-daemon's: most likely another program of the phone holds 127.0.0.1:80, the runner gave
api-daemon a random port instead (still logged as `:80`), and Gecko talked to that program. The guest's loopback port 80 is now a
free port of the phone (`AEMU64_PORT80`, KaiOS only; `libaemu64_29.so` rebuilt with `native/guest64/build-zig.sh 29`).

## Gecko's main thread waits for `media.camera` (2026-12-21, fifth log)

With the network and the apps served (HTTP 200 for the shared and system files), the screen was still black: `gpu_frames_submitted 0`,
`framebuffer_updates 0`. The thread dump shows Gecko's main thread (`20571`) in `nanosleep`, and logcat repeats
`Service media.camera didn't start. Returning NULL` / `GonkHal: CameraService not published, waiting...` for the whole run (the tail of
`b2g.log` is binder write/read pairs between sleeps). `cameraserver` had been taken out of the plan (`KaiOs.NOT_KAIOS`) after the first log,
where it died on `libandroidicu.so`; that link error is gone, so nothing published `media.camera`. It is started again. It registers
without a camera provider (the provider HAL is dropped from the manifest on this tree) and then reports no camera.
Still to check on a phone: that Gecko goes on after the lookup returns, and the 404s for `system.localhost/resources/branding/initlogo.png`
and `resources/power/carrier_power_on.png` (boot-animation pictures, probably harmless).

## Content processes exit at once: /proc/sys/kernel/pid_max (2026-12-21, sixth log)

With `cameraserver` back, Gecko's main thread idles normally, the system app and every web app's manifest are fetched (HTTP 200), and
the screen was still black. The parent logged `PContent::Msg_SetPermissionsWithKey ... Channel error: cannot send/recv` repeatedly, and
libEGL was loaded again and again by new processes. In the trace of b2g the forkserver's child (31624) ends with
`openat("/proc/sys/kernel/pid_max") = -1 errno=13 (Permission denied)` followed by `exit_group(127)`: a content process has dropped to an
app uid, and the phone's real /proc refuses that file. `TreeFixer.procNetNodes` now serves it from the tree (`32768`, 0644) for KaiOS.
(The two `b2g` entries in `aemu_crash.log` are from an older run with `libqemu_arm.so`; they are not this failure.)

## Black screen, frames presented: the gralloc leaves them on the host (2026-12-21, seventh log)

Content processes now live (ftu, keyboard, launcher), the system app logs `system-ready`, and `FramebufferSurface: presentLocked` fires about
800 times, yet fb0 holds two values and `framebuffer_updates` is 1. The GL bridge (`native/glbridge/guest.c`, `bridge_swap`) logs
`window buffer ... -> N bpp` on the first swaps of a window, and that line never appears: only a buffer with an AEMU_META note takes the
early `OP_SWAP_BUF` branch, which keeps the frame on the host and writes nothing into the buffer. The tree's `vendor/lib/hw/gralloc.default.so`
is the engine's wrapper (the original is under `system/.aemu-parked`), built with `-DAEMU_META` (it carries `/dev/socket/aemu_gl`). Mode 3
(`direct_present`) is what shows such frames and did not work for this composer (third log), so mode 2 copied zeros.
`doKaiOs` now puts `libgralloc_aosp.so` (the module the wrapper sits on) in place of the wrapper after the tree fixer, each boot
(`KaiOs.plainGralloc`; a `keepgralloc` file in the image directory skips it). Without notes the bridge locks each window buffer and reads
the frame back into it, which is what `hwc2fb` copies. Expected in the next log: `gralloc: the plain AOSP module ...` in the app log,
`aemu-gl: window buffer 240x320 ...` and `swaps of thread Compositor ...: ... % not zero` in logcat. YV12 buffers (video) are not provided by the plain module.

## api-daemon aborts when the clock is set (2026-12-21)

`api-daemon` aborted on a `TimeService` request. It serves the apps too, so the setup screen's language list stayed empty, and once
Gecko died on a null pointer. From the firmware's binary and the logged addresses: setting the clock opens `/dev/rtc0` and unwraps the
result (`services/time/src/time_device.rs:117`). The tree had no such node; `doKaiOs` now creates an empty one. An earlier guess
(`/proc/uptime`) was wrong: the daemon still aborted with that file in place. The watchdog restarts api-daemon up to 3 times, and
`keystore` (abort: no viable keymaster device) is no longer started.

## Wi-Fi hang, host D-pad (2026-12-21)

The vendor manifest declared the Wi-Fi HALs, nothing served them, and `getService` waited for ever. `doKaiOs` now removes those entries.
A keyboard or D-pad on the host was only forwarded in recovery; KaiOS now gets its arrows and Enter. The log shows the on-screen D-pad's
codes (103, 105, 106) being sent, and no reason was found for the guest ignoring them.

## Not verified
Not built with Gradle, not run in qemu or on a phone. Only `KaiOs.kt` was compiled and run on a JVM against a tree made from the real firmware files.
- Graphics: Gecko 84 needs EGL/HWC through the engine's composer and allocator; untested.
- Gecko content processes may need prefs pinned (as `FirefoxOs.pinPrefs`); none are written.
- Radio: not emulated (Gecko 84 uses HIDL IRadio, not the RIL socket of `GeckoModem`). Wi-Fi, Bluetooth, GPS, camera not wired.
- Import of the EDL package (`rawprogram0.xml`, sparse system/vendor) relies on the existing EDL importer; not run.
- Icons `KeyboardDoubleArrowLeft/Right` assumed present in the icon set.
