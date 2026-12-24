# Ubuntu Touch (UBports, on Halium)

## Checked against real images (2026-12-19, later the same day)

Three sets of files were opened for this work; only the third has a root file system.

1. **Fairphone 4 `boot.img`** (Halium, kernel 4.19, `systempart=/dev/mapper/system`): kernel + initramfs only.
2. **Volla Phone X23 bootstrap** (`vidofnir`, Halium 12, MediaTek): `boot.img`, `vendor_boot.img`, `lk`, `dtbo`, `vbmeta` and a 9.6 GB sparse
   `super.img` whose `vendor_a` (924 MB, Android 12 / sdk 32) holds data and whose `system_a` (8.3 GB) has **0 MB of data**: the installer
   writes the rootfs there later. Neither ramdisk downloads anything; the only network code is `scripts/panic/telnet`, a USB-RNDIS debug shell.
3. **UBports installer downloads, Fairphone 2** (`ubports` rootfs, `device` and `keyring` tarballs): the first real tree.
   - rootfs: **Ubuntu 16.04.7 (xenial), armhf (32-bit ARM)**, 1.5 GB unpacked, under `system/`, with systemd 229, Unity8, Mir 0.2x, libhybris
     (`eglplatform_{fbdev,null,hwcomposer}`) and `graphics-android.so` as the *only* Mir graphics platform. `var/lib/lxc/android/` holds
     the container config but no image;
   - device tarball: `partitions/{boot,recovery,splash}.img` and `system/var/lib/lxc/android/system.img` (158 MB ext4): the Android container,
     **Android 5.1.1, sdk 22, armeabi-v7a**, `Fairphone/FP2`. It is a minimal Halium build: `servicemanager`, bionic and the msm8974 HALs
     (`hwcomposer`, `gralloc`, `audio.primary`...), **no framework, no zygote, no SurfaceFlinger**, so it is not an Android the emulator can boot;
   - the FP2 `boot.img` ramdisk is the older UBports initramfs (`scripts/touch`), not Halium's;
   - `core/UbuntuTouch.kt` was run on this tree: recognised as `Ubuntu Touch 16.04`, ABI `armeabi-v7a` (read from `bin/bash`);
   - the rootfs binaries run under a desktop `qemu-arm` (`dpkg --print-architecture` = armhf, `systemd --version` = 229). A 32-bit
     glibc userland is what the ARM translator (and CastOS) already deals with.

The pieces in this set, unlike the Fairphone 4 one, are all armhf, which makes the first stage of a boot path (run the Ubuntu userland through the ARM
translator with the guest root remapped) a known quantity. The graphics are still the open problem: Mir can only draw through libhybris and the
container's `hwcomposer`/`gralloc` for a Snapdragon 801, so those two would have to be replaced by the emulator's own display path.


Added 2026-12-19. **Status: Unity8 (the real shell, with its Mir 1.8 server) runs on a PC through this project's translator chain, from the
Fairphone 2 image (armhf, 16.04). It has not been built or run in the app, and it is not interactive.**

| Piece | State |
|---|---|
| Import / recognition (`UbuntuTouch.kt`) | written, 25 JVM tests, run on the real rootfs |
| First stage: a Qt session on the toolkit | run on a PC (`tools/ubuntu-touch-pc-demo.sh`) |
| **Mir** | **runs on a PC**: Mir 1.8.1's `android` platform through libhybris, on the CastOS GL bridge (below) |
| **Unity8** | **runs on a PC**: shell panel (Wi-Fi, clock) and the first-run wizard are drawn (`unity8-on-mir.png`); `tools/ubuntu-touch-unity8-pc-demo.sh` (run end to end on 2026-12-21) |
| systemd | **not used**: not possible as PID 1 here; the session is the buses, accounts-daemon and unity8 started in order |
| `GuestVm.doUbuntuTouch` (the phone's side of both stages) | written from `doCastOs`, **never compiled or run** |
| Touch input | **works on a PC in Unity8** (tap, wizard "Next"); the app's side is written, not built (see "Touch") |
| Apps, sound, network, power, notifications | **not done** |

Images that are not armhf (Halium 9+ ports such as the Fairphone 4 and the Volla X23 are aarch64) are recognised and stop with a message.

## What the sample `boot.img` is

The file given for this work (Fairphone 4, UBports, 100 MB) was taken apart:

| Part | Finding |
|---|---|
| Header | Android boot image **v2**, page size 4096, kernel at 0x8000, ramdisk at 0x1000000, DTB 2,015,460 bytes (the rest of the 100 MB is zero padding) |
| Kernel | 48.8 MB arm64 `Image`, Linux **4.19.157-perf+**, built from `kernel-fairphone-sm7225` (Snapdragon 750G) |
| Ramdisk | 5.3 MB gzip cpio, 356 entries: a **Halium initramfs** (`BOOT=halium`, `scripts/halium`, busybox, `parse-android-dynparts`, `losetup`, `dmsetup`, `e2fsck`, `resize2fs`, `switch_root`) |
| Command line | `... androidboot.hardware=qcom ... buildvariant=user console=tty0 systempart=/dev/mapper/system` |

It is **not** the whole system. It contains no Ubuntu rootfs, no Android `system.img`, no vendor blobs and no `/data`. `scripts/halium`
shows what it expects to find on the phone: with `systempart=/dev/mapper/system` the root file system is the device's **system
partition** (an ext4 Ubuntu tree whose `var/lib/lxc/android/system.img` is the Android image Halium uses for the hardware), mounted
`ro`, with `userdata` mounted next to it for writable paths and the vendor partitions bind-mounted into the LXC container `android`.
(Other Halium ports use `rootfs.img` + `system.img` on userdata, or a `halium-rootfs` folder; the script handles all three.)

The kernel and DTB in the file are of no use to this emulator: it runs guest programs on the phone's own kernel and never boots one.
What the importer takes from a boot image is its ramdisk, as for CastOS.

## What is implemented (before the first stage)

- `core/UbuntuTouch.kt`: recognises the Ubuntu root file system, either as the tree root (`rootfs.img` imported alone) or as `system/`
  (the way a Halium system partition is imported): `etc/lsb-release` says Ubuntu **and** a Lomiri/unity8/Halium marker exists
  (`usr/bin/lomiri`, `usr/share/lomiri`, `var/lib/lxc/android`, `etc/ubuntu-touch-session.d` ...). Plain Ubuntu, Debian and Android trees
  are not taken for it. Reads the release (`Ubuntu Touch 20.04`), the UBports channel (`etc/system-image/channel.ini`), the Android
  container image, Halium's initramfs and `systempart=`.
- `importer/Importer.kt`: such a tree is accepted (it has no framework and no `build.prop`, which the importer refuses otherwise); a
  Halium ramdisk is logged.
- `importer/Analyzer.kt`: named `Ubuntu Touch <release>`, starts at 540x1170 / 200 dpi (half the Fairphone 4 panel at the same scale), no
  "missing build.prop / boot.img" warnings, `VERSION` 28 so images imported earlier are re-analysed. The Ubuntu rootfs has no Android
  properties, so a placeholder `build.prop` is written (`sdk=30`, `arm64-v8a`); the real Android release is inside the nested
  `system.img`, which is not unpacked.
- `core/GuestVm.kt`: `doUbuntuTouch()`, see "First stage" below.

## First stage (what `doUbuntuTouch` does)

1. refuses a tree that is not armhf (`UbuntuTouch.abi`, read from the rootfs's own `bin/bash`);
2. `hoistRootfs`: the rootfs came in as `system/`, but its absolute paths (`/lib/ld-linux-armhf.so.3`) are looked up in the translator's guest
   root, the tree root, so it is moved up one level; files of the boot image's initramfs that collide are kept in `.halium-initramfs/`;
3. `relinkAbsoluteSymlinks`: 417 of the rootfs's symlinks are absolute (`libpng12.so.0 -> /lib/...`). The host kernel would resolve them
   against the phone, so they are made relative. (On the PC run the missing fix-up showed as `libpng12.so.0: file too short`.)
4. `installGraphics`: the CastOS bridge as `/opt/aemu-castgl/libEGL.so` and the names Qt asks for (`libEGL.so.1`, `libGLESv2.so.2` ...);
5. starts the GPU bridge host, the property and frame servers as CastOS does, then `qmlscene /opt/aemu-ut/session.qml` with the environment of
   `UbuntuTouch.env` (`QT_QPA_PLATFORM=eglfs`, `QT_QPA_EGLFS_INTEGRATION=none`, size and physical size given, the bridge first in
   `LD_LIBRARY_PATH`).

What the PC run found, which is why those variables are there: Qt's software scene graph is not enough (`Ubuntu.Components`' `UbuntuShape` needs
OpenGL: Button, Switch and Slider crash without it); the platform plugin `offscreen` has no GL context; `eglfs` with a DRM device integration
aborts (`Could not find DRM device!`) and with `none` it needs the physical size, or it opens `/dev/fb0` and gives up. castgl's
`eglCreateWindowSurface` ignores the native window under `AEMU_GLIBC` and returns the whole screen, which is exactly what `eglfs`'s window
needs; nothing in the bridge was changed.

Not done: touch input (`QT_QPA_EGLFS_DISABLE_INPUT=1`; the emulator's input device would have to be given to Qt), sound, network, a launcher.

## Second stage: Unity8 on Mir (what the PC run needed, in the order it was found)

`UbuntuTouch.hasUnity8` selects it; `GuestVm.prepareUbuntuTouchContainer` and `doUbuntuTouch` do the steps below, `UbuntuTouch.unity8Env` and
`unity8Services` give the environment and the programs.

1. **Unity8 needs its QML found.** It looks next to its binary only if that is `/usr/bin`, read from `/proc/self/exe`, which under the translator is
   the host path. `UNITY_SOURCE_DIR` redirects it; the folder holds a *relative* `qml` link to `/usr/share/unity8` (an absolute one is resolved by
   the host kernel and fails: the same reason `relinkAbsoluteSymlinks` exists).
2. **Mir needs a graphics platform.** The rootfs has only `graphics-android` (libhybris), selected with `MIR_SERVER_PLATFORM_GRAPHICS_LIB`;
   `QT_QPA_PLATFORM=mirserver` makes Unity8 run Mir inside itself. libhybris loads Android's `libhardware` and the HALs from `/system/lib`,
   which on a device is the Android container (`/android/system`): the rootfs's `var/lib/lxc/android/system.img` is unpacked there with the
   importer's own ext4 reader (`UbuntuTouchContainer`; on the real 158 MB FP2 image it gives the same 1,230 files and 395 links as `debugfs`, in 6 s).
   `HYBRIS_ANDROID_SDK_VERSION=22` tells libhybris which Android it is.
3. **The container's Qualcomm hwcomposer aborts on purpose** (it reads `/sys/.../fb0`, tries `/dev/binder`, `tgkill`). The board's HALs are moved aside
   (`hw_get_module` tries the board's names before `default`) and the project's framebuffer `hwcomposer.default.so` (engines/kk) is used.
4. **The container's generic gralloc needs fb0 ioctls and ashmem.** They come from Android code as raw syscalls, so a `LD_PRELOAD` on the PC could
   not answer them (the app's translator does it at the syscall level). `native/ubuntutouch/gralloc_ut.c` is a small replacement (2.8 KB, built by
   `build-zig.sh`): `malloc` buffers, an `fb0` device whose `post()` does nothing. The shell's own window needs nothing more: **Mir's EGL is the
   CastOS GL bridge** (first in `LD_LIBRARY_PATH`, castgl makes every window surface the whole screen), so the frames go to fb0 as in the first stage.
5. **Qt's Ubuntu sensors plugin freezes the shell**: it asks the platform API's test backend for an accelerometer that is never created and blocks
   the UI thread. The plugin is moved out of Qt's folder; Unity8 runs without an orientation sensor.
6. **`libaccountsservice` aborts without its daemon** (`accounts_proxy != NULL`). The rootfs's real `accounts-daemon` runs on a system bus.
   (The system bus warns about unknown users `polkitd`, `nfc`; harmless here.)

Result on the PC (540x960 at 100 s, software rendering of an emulated ARM, a few frames per second at best): Unity8's panel with the Wi-Fi
indicator and the clock, over the first-run wizard's language page. `unity8-on-mir.png` is the framebuffer. The log still lists D-Bus services that
are missing (thumbnailer, libertine, telephony, `ubuntu-app-launch` information for the stock apps, powerd): Unity8 carries on without them.

What the second stage does **not** have: touch (Mir's evdev platform has no devices and Qt's own input is off, so the wizard cannot be advanced),
apps (their buffers go through gralloc and shared memory between processes; this gralloc is process-local), systemd, upstart, logind, the
modem, sound, network. The display size was Mir's own default of 540x960 on the PC; in the app it should come from the translator's fb0.

## What stood in the way of the shell (and what was done about it)

The Ubuntu Touch *shell* is a whole distribution's session, and each layer needs something this engine does not provide (the toolkit session
above is one program, which is why it could be started):

1. **systemd as PID 1.** `/sbin/init` of the rootfs expects to be the first process with cgroups, mounts, udev and namespaces. The engine
   starts guest programs as ordinary processes of the phone and runs its own `init` plan; there is no PID 1 to hand over to. (The ramdisk's
   job, mounting the rootfs and `switch_root`, is what the importer already does.) A first step would be to skip systemd and start only
   what the session needs, by hand.
2. **The Android container.** Ubuntu Touch reaches the GPU, display, input, sensors and modem through **libhybris**, which loads the Android
   `libc`/HAL libraries from an LXC container running the Android `init`. That container needs the device's real vendor blobs (Adreno,
   `hwcomposer`, `gralloc`) from the Fairphone's vendor partition, which no package of this kind carries and which would not run here anyway.
   The emulator's own graphics path (the GL bridge, `native/glbridge/castgl.c` for glibc guests) would have to stand in for libhybris'
   EGL/`hwcomposer` calls, as `castgl.c` stands in for Vivante's libEGL on CastOS.
3. **Mir and Lomiri.** The shell is Lomiri on the Mir compositor with its `android` platform. Mir would need either that stand-in or a
   software/offscreen platform that draws to `fb0`; Qt5's QPA plugin (`mirclient`/`wayland`), Lomiri's services over D-Bus and
   AppArmor-confined apps (Click packages, `ubuntu-app-launch`) come on top. AppArmor and LXC need kernel features the phone's kernel does not
   grant to an app.
4. **Architecture.** Everything is aarch64 glibc, so it belongs on the native arm64 engine (as 64-bit Android does), not the ARM translator.
   Nothing in that engine runs a glibc userland with a `systemd` tree yet; CastOS is the nearest case and it is 32-bit.

## What would be needed to continue

1. **The rootfs.** A real Ubuntu Touch image for the same device: the `system` partition image / UBports `rootfs` for FP4 (the file the
   `boot.img` is flashed with). With it, the first test is the import itself (an ext4, `usr`-merged tree with absolute symlinks, 1 GB or more).
2. A decision on the display path (item 2 and 3): a `castgl`-style bridge under libhybris, or Mir's software platform on `fb0`.
3. A first target smaller than the whole session: start `lomiri` alone, or only a Qt5 test app, in the rootfs under the arm64 runner with
   the guest root remapped (`tools/patch_qemu_guest_roots.py` shows how the translators do it), the way `doCastOs` runs `cast_shell`.

## Not verified

- No Gradle build; the Kotlin edits to `Analyzer.kt`, `Importer.kt`, `GuestImage.kt` and `GuestVm.kt` were only read through (the new file and its
  test were compiled with kotlinc 2.1.20 and run).
- No Ubuntu Touch rootfs was available, so the detection is written from the known layout of UBports images, not from one. Whether the importer's
  ext4 reader copes with the rootfs (size, `usr`-merge symlinks, device nodes) is unknown.

## Touch (2026-12-21)

1. **Mir dropped every touch.** It sends the display configuration once while it is being built, and the input seat subscribes too late. The seat
   then knows no output, `LibInputDevice::is_output_active` is false and every touch frame is discarded without a log line (seen: libinput was
   asked to scale to width 0). A display hotplug makes the Android platform send the configuration again. `hwc1fb.c` built with
   `AEMU_UT_HOTPLUG` (`engines/ubuntutouch/hwcomposer.default.so`; the KitKat binary is unchanged) sends one at 5, 15, 30, 60 and 120 s.
   On a phone where Mir is not ready by 120 s, touch would stay dead.
2. **The translator's touch device is not one libinput accepts as it is.** `libqemu_aemuplus_arm.so` answers open and EVIOC* for
   `/dev/input/event0`, but hands out a blocking socket, and the node is an empty file: no device number, and `read()` would hang Mir's input
   thread. `native/ubuntutouch/evdevid.c` (preloaded) fakes `stat`/`fstat` as character device 13:64 and applies `O_NONBLOCK`.
3. The device declares multi-touch protocol A, so `doUbuntuTouch` sets `input.mtMode = 0`; libinput converts it with mtdev.

Checked: Unity8 with touch from the PC stand-in (`utinput.c`, protocol B). Separately, the rootfs's libinput under the real
`libqemu_aemuplus_arm.so` (run with qemu-aarch64), with `evdevid.so` and a script writing the frames `InputService` writes: down/up at the right
coordinates. **Not checked:** Unity8 itself under the real translator (too slow under two emulators), and anything in the app.
`GuestVm.unity8Env` uses `DHD_ENV_` variables, which only the 32-bit engines' runner translates: on the native arm64 engine the second stage
would not get its environment.

## Apps: first steps (2026-12-22, PC only, nothing wired into the app)

Goal: several apps open in Unity8. **State: one app (System Settings) gets as far as Unity8's launch screen, then crashes (exit 139).**

What was needed, in order:
1. 16.04 starts apps through Upstart. `/sbin/upstart --user --no-startup-event` runs as an ordinary program; then
   `initctl --user notify-dbus-address <session bus>`. Its session folder is `$XDG_RUNTIME_DIR/upstart/sessions`.
2. The `application*.conf` jobs need a cgroup manager (`CGroupManagerNotAvailable`). Run copies without the `cgroup` and `apparmor` lines, with
   `console none` added (logging needs a pty that was not there), via `--confdir`.
3. Jobs get a clean environment: set it with `initctl --user set-env -g NAME=value`.
4. Stock qemu-arm cannot exec an ARM program from a guest: `native/ubuntutouch/pc/utexec.c` (PC only). With it the
   `application-legacy` job spawns System Settings, which then aborts under Upstart (output not captured).
5. Unity8's Mir refuses app connections by default: `MIR_SERVER_ENABLE_MIRCLIENT=1`, `MIR_SERVER_FILE=/tmp/mir_socket`.
6. Run by hand (`QT_QPA_PLATFORM=ubuntumirclient`, `MIR_SOCKET`, `APP_ID`, `--desktop_file_hint=...`; the first-run wizard skipped with
   `~/.config/ubuntu-system-settings/wizard-has-run`), System Settings is accepted by qtmir and gets a launch screen, then segfaults.

### Later the same day
- The segfault was Settings' battery plugin (`BatteryItem` uses a null UPower device). Moving
  `/usr/share/ubuntu/settings/system/battery.settings` away avoids it; the app then draws its pages (frames read back non-empty).
- `gralloc_ut.c` now backs each buffer with an unlinked file in `/tmp` (numFds 1) and maps it in `register_buffer`. Unity8 and touch still work.
- **Apps show in Unity8 (PC).** The black window had three causes in the GL bridge (`native/glbridge/guest.c`): `eglCreateWindowSurface`
  replaced every window with the Cast OS stand-in (apps now set `AEMU_GL_APP_WINDOW=1`; the shell must not); Mir leaves a client buffer's
  format at -1 (read from the gralloc handle); hybris's library is `libhardware.so.2`. System Settings draws its menu, and a qmlscene
  program ran in front of it at the same time. Ubuntu Touch ships its own bridge build, `engines/ubuntutouch/libaemu_castgl.so`.
- `disableBatteryPanel` moves the crashing battery panel out on every boot.
- Not done: a tap inside Settings changed nothing; a right-edge swipe did not switch apps; apps were started by hand (no Upstart, no
  Mir client socket or app environment in the Android app).
- Later on 2026-12-22: `doUbuntuTouch` now starts System Settings 20 s after Mir's socket appears (first-run wizard skipped), and passes plain
  variables on the native arm64 engine. Neither is compiled or run in the app.

## First run on a phone (OnePlus PLR110, Android 17), 2026-12-22

The app built, the image imported and the container unpacked. Then: both buses quit ("Short read from /dev/urandom": empty files in /dev),
and Unity8 stopped at `EGL_BAD_ALLOC` (no dev/graphics/fb0). Fixed by `prepareDevNodes`, `prepareFramebuffer`, `GUEST_FB_LOGO32` and
view format 2. Both failures and the fixed screen path were reproduced on a PC under `libqemu_aemuplus_arm.so`; not yet run on the phone.

## Second run on the phone, 2026-12-23

The session bus ran and Unity8 loaded its QML and the touchscreen, then aborted in the accounts library: no system bus ("Failed to drop
capabilities"). GLib clients also could not log in ("Error sending credentials"). Fixed by `writeBusConfigs` and a `sendmsg` fallback in
`evdevid.c`. Buses, a libdbus client, a GLib client and accounts-daemon were checked under the real translator as an unprivileged user.

## Third run on the phone, 2026-12-23

Both buses ran; Unity8 ran 27 s. accounts-daemon exited 0 and Unity8 logged "Error sending credentials": the `sendmsg` fix did not take
effect, cause not found (under the real translator on a PC it did). Now loaded through `etc/ld.so.preload`, strips the credentials always,
and logs `aemu-preload[...]` lines so that the next log shows whether it ran.

## Fourth run on the phone, 2026-12-23

accounts-daemon logged in; Unity8 then hung before Mir started. Reproduced on a PC: the preload's `open` wrappers looked their real functions
up on first use. They are now all looked up in the constructor. The library had not run inside Unity8 before (the PC shell tests used
`utinput.so`). Checked on a PC: Unity8 starts with it, the setup wizard renders and takes taps.

## Fifth run on the phone, 2026-12-24

Unity8 drew on the screen, shown doubled. `GUEST_FB_LOGO32` did not reach the translator: the screen was 16 bit (diag.txt) and the view, told
32 bit, read two guest lines as one. Both the variable and the view's override are gone: RGB565 on both sides, the view's default.

## Sixth run on the phone, 2026-12-24

Display and touch worked and the wizard reached its last page; no home screen was reported. The log ends about 10 s after that page, so what
followed on the phone is not known. Found: guest HOME=/data without its folders (dconf could not save), and the upgrade wizard because of
`skipWizard`'s empty marker. Both fixed (`prepareHomes`). On a PC with the wizard switched off, Unity8 shows its edge-swipe tutorial over
the home screen; Android's own edge gestures may take those swipes.

## Seventh run on the phone, 2026-12-24: wallpaper and panel, no launcher

Reproduced on a PC. The rootfs's `/data` is a link to `android/data`, which nothing created; with HOME=/data the wizard could not write
`wizard-has-run`, Unity8 hid it but kept `wizard.active`, so the launcher was not pinned and the tutorial stayed paused. `prepareHomes` now
creates the link's target. With it, on the PC: "Get started", the tutorial, the top swipe (panel), the long left swipe (application drawer).
`GuestScreen.edgeAssist` moves a touch that starts near an edge onto it (not tried on a phone). Starting apps from the drawer is not done:
there is no Upstart.
