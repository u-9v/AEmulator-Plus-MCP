# AEmulator Plus modification notice

**AEmulator Plus** is a modified fork of
[drel4/AEmulator-Sunset](https://github.com/drel4/AEmulator-Sunset), which is a modified fork of [uxazu/AEmulator](https://github.com/uxazu/AEmulator). It remains licensed
under the GNU General Public License, version 3; see [LICENSE](LICENSE).

The upstream project grew from the HTC Desire HD and HTC One M7 emulators by
the [original engine author](https://t.me/istratiit_ech). Those credits and the
upstream Git history are intentionally preserved.

**Modification statement:** AEmulator Plus was derived from AEmulator Sunset
`0.0.0.3-sunset.30`. Modifications by somerandomusernam2 (GitHub display name
somerandomusername2) are dated from 2026-10-04; the individual changes are recorded in this
repository's Git history. Files modified for Plus carry a dated
"Modified for AEmulator Plus" notice.

This work has been
modified by somerandomusernam2 and contributors to AEmulator Sunset. Original copyright,
license notices, credits and Git history are retained; no upstream authorship
is claimed for Plus's additions.

Source code for AEmulator Plus releases, including the exact tagged revision
used to build each APK, is published at:

<https://github.com/somerandomusernam2/AEmulator-Plus>

The Plus and Sunset application and fork-owned modifications are released under GPL-3.0.
This does not relicense independently licensed dependencies or user firmware.
See [build/source instructions](docs/build-source.md) and the
[source/licensing audit](docs/license-audit.md).

## Dated modifications

- **2026-10-04**: fork of Sunset `0.0.0.3-sunset.30`; Plus application changes
  (settings, importers, UI, helper bridges) from this date onward.
- **2026-10-11**: host microphone input. Added the host-side bridge
  (`app/src/main/java/app/aemu/core/MicBridge.kt`, `MicProtocol.kt`), the
  guest-side channel in `native/audiohal/audio_hal.c` and rebuilt the six
  `app/src/main/assets/engines/kk/audio.primary.*.so` libraries from that
  source with `native/audiohal/build-zig.sh` (LLVM/`zig cc`, no NDK). These six
  binaries are now reproducible from source tracked in this repository;
  `audio.primary.default.so` (the inherited HTC-layout HAL for Sense ROMs) is
  unchanged and still has no source mapping here.
- **2026-10-12**: merged from the AEmulator Super Plus fork (itself forked from Plus `0.0.0.2.9`;
  GPL-3.0), by manual diff against the fork point. Only these
  features were taken: European Portuguese (`pt-PT`: `app/l10n/langs/pt-PT.py`,
  `app/src/main/res/values-pt-rPT/strings.xml`, language list and `locales_config.xml`); Wi-Fi signal
  strength and nearby (locked) networks (`WifiEmu.kt`, `app/guest-wifi/**` and the rebuilt
  `aemu-wifi.jar`); configurable fake SIM cards (`SimCard.kt`, `SimSettings.kt`, `LegacySimIo.kt`, the
  SIM handling in `RilStub` in `Stubs.kt`, and the matching `VmSettings` fields and settings UI).
  Not taken: the 3D firmware library and the Android 8.x / Treble work.
- **2026-10-12** (second merge from the same fork): the VM screen theme editor. Added
  `app/src/main/java/app/aemu/core/VmTheme.kt` and `app/src/main/java/app/aemu/ui/ThemeSettings.kt`; the glyph
  sets, colours and press feedback in `HoloNavigation.kt`; the theme hooks in `VmActivity.kt`
  (bar, frame picture, rounded screen corners) and `AppSettingsActivity.kt` (the theme row replaces the navbar
  style switch); the `holoNavbar` flag in `AppPrefs.kt`; the `th_*` and `as_navbar_holo` strings
  (en, pt-BR, pt-PT). Not taken: the 3D firmware library and the other Super Plus changes.

- **2026-10-14**: raw NAND partition dumps (`mtd0.img`, `mtd1.img`, ... as found in HTC Sooner firmware). Added
  `app/src/main/java/app/aemu/importer/NandDump.kt`; `Importer.kt` (`importMtdDump`, hooks in `handle()` and the 7z
  loop); `Yaffs2Reader.kt` (the 2048+64 "sector row" spare layout); `BootImage.kt` (kernel with an appended gzip
  ramdisk, no `ANDROID!` header).

- **2026-10-23**: Android-x86 ISO images (live CD / installer `.iso`, also Bliss OS, PrimeOS ...). Added
  `app/src/main/java/app/aemu/importer/Iso9660.kt` (read-only ISO 9660 / Rock Ridge reader) and
  `app/src/test/java/app/aemu/importer/Iso9660Test.kt`; `Importer.kt` (`importIso`, the ISO probe in `handle()`); the
  `imp_iso_no_system` string; `docs/import-format-support.md`, `docs/x86-guest.md` and the README feature list.

**Unresolved source-provenance gap:** this checkout contains inherited prebuilt
engine binaries for which matching source, patches and build instructions have
not been located or verified. The tagged checkout can rebuild the APK using
those prebuilts, but is not established as complete Corresponding Source for
every bundled component. This notice is not a claim of full GPL compliance;
publishing notices or hashes does not remedy missing required source.

- **2026-10-24**: raw Spreadtrum/Unisoc partition dumps whose images are numbered in partition-table order
  (`26.system.img`, `28.vendor.img`, `25.boot.img` ...): `PartitionNames.kt` ignores the numeric prefix (the vendor
  partition was never read, so the guest lacked the firmware's own /vendor HAL services and passthrough impls) and
  `PartitionNamesTest.kt` covers it; `TreeFixer.kt` keeps a 32-bit firmware's own allocator/keymaster service instead
  of the engine's stand-in host. Binary patches of the inherited 32-bit engine hosts (no source in this tree): the
  mangled name `configureRpcThreadpool` had length prefix 20 instead of 22 (allocator host for kernels 26/27, audio and
  sensors hosts for kernel 34), and the kernel-27 plain audio host now loads `android.hardware.audio@2.0-impl.so`
  instead of the MediaTek-only `-impl-mediatek` name. Not boot-tested.
- **2026-10-24 (2)**: the engine's 32-bit allocator host also had a wrong hand-written mangled name for
  `std::string` (missing one `E` after `char_traitsIc`; fixed in `native/allocsvc/allocator_service.cpp`, the shipped
  binary cannot be patched in place). On a 32-bit firmware `TreeFixer.kt` now puts the firmware's own allocator /
  keymaster service back when an earlier start replaced it with the engine's host.
- **2026-10-24 (3)**: the one-time restart of the system after the first boot (past the setup wizard) now happens only
  when "Skip setup wizard" is switched on, and that setting is offered for every release from API 16 up (it was
  hidden above API 25).
- **2026-10-28**: the Google TV Streamer Pro (`kirkwoodpro`) boot patch of 2026-10-25 is removed (`LockSettingsBlobPatch.kt`, its
  test and `TreeFixer.lockSettingsBlobGuard()`; the dex reading helpers the Watchdog patch shares with it moved to
  `DexTools.kt`). It hid the symptom (`SyntheticPasswordCrypto.createBlob` failing in `KeyStore.setEntry`, then zygote exit 137)
  and not the cause: the 32-bit software keymaster HAL crashes inside `importKey` (exit 139) when its libraries are of two
  releases, because `libkeymaster_portable` calls virtual methods of objects `libsoftkeymasterdevice` builds and the vtable
  slots differ (the backtrace ends in `PureSoftKeymasterContext::~PureSoftKeymasterContext()` called from
  `SymmetricKeyFactory::ImportKey`). `KeymasterLibs.kt` brought missing libraries over one by one, so a firmware that has part of
  the family in `/vendor/lib` ended up with a mixture; it now makes the whole family the platform's copy (the firmware's files
  are kept in `system/.aemu-parked`) and logs where each member comes from. `TreeFixer.systemWatchdogGuard()` puts back the stock
  `services.jar` when the one in the tree was patched by the removed code.
- **2026-10-30**: recovery embedded in the kernel (early Samsung style, Galaxy S GT-I9000 and its generation). The kernel's
  built-in initramfs holds Android's `init.rc` and the 3e recovery (`/sbin/recovery`, `/res`, `/recovery.rc`) in one cpio, and
  `/init` picks one by the `bootmode=` command-line argument; there is no recovery partition in the Odin package. When the
  firmware brings no recovery image, `Importer.kt` now installs the boot ramdisk as the recovery too
  (`RecoveryImage.isEmbedded` / `installEmbedded`; a ramdisk with `/sbin/recovery` and no zygote is still a plain recovery
  image). `RecoveryImage` also reads `/res/recovery.fstab` and accepts `rfs` volumes. Tested by `RecoveryEmbeddedTest.kt`.
  Not boot-tested in the app.
- **2026-10-30 (2)**: a recovery that exits with code 159 (SIGSYS, killed by Android's app sandbox in a system call it does
  not allow) switches `run/recovery.strace` on, so the next try writes `run/recovery.trace`, and its tail goes into
  `run/recovery-last.log` (`GuestVm.kt`).
- **2026-11-07**: two boot failures fixed (not boot-tested on a phone).
  1. Android 12L (API 32) runs on kernel 31, whose runner (`native/guest64/31/run64.c`) did not translate `SO_PEERCRED`
     (kernels 33+ do). The 32-bit zygote therefore saw system_server as the app's uid and died with "Only system UID is allowed
     to connect to Zygote" (`zygote_secondary exited (code 0)`). The translation block of kernel 33 is now in kernel 31;
     `libaemu64_31.so` is rebuilt from it.
  2. Android 14 (kernel 34): the engine's audio service registered HAL 4.0 only, and 14's AudioFlinger found no usable
     version ("Found no HAL version", null deref in `AudioFlinger::onFirstRef`, audioserver exit 139, black screen). The
     engine's 4.0 implementation libraries are removed from `n64-34-own`, so the service registers 2.0 (its fallback), and the
     manifests of `n64-34-own` / `n64-34-gsi` declare audio and audio.effect 2.0.
- **2026-11-09**: several machines at once, in one window with tabs (written without a build or a phone: not compiled, not
  tested). Each machine runs in a process slot of its own (`:vm`, `:vm1`..`:vm3`, with `:binderN` / `:glN` helpers for the
  GB engine): `core/VmSlots.kt` (slot bookkeeping), `core/TabRegistry.kt` (the open tabs, shared between processes),
  `core/KeeperSlots.kt`, `ui/VmActivitySlots.kt`, `dev/lk/dhd/BinderSlot{1,2,3}.java`, `GlSlot{1,2,3}.java`, and the
  matching manifest entries. `Keeper.kt`, `LiveVmStatus.kt`, `VmStorageLease.kt` (one lock per slot; reset/import/export take
  all of them) and `GuestVm.kt` (`killLeftovers` now only ends the processes of its own machine) were made per slot. The
  library and every machine window share one task and one tab bar (`ui/TabBar.kt`): a small library tab, then one tab per
  open machine named with its first 10 characters and "..."; closing a tab asks whether to minimize (the tab goes, the
  machine keeps running) or shut down. `VmActivity.kt`, `MainActivity.kt`, `Home.kt`, `Library3D.kt`, `LibraryModel.kt` adapted;
  the VNC server takes the first free port from 5900.
- **2026-11-09**: two machines on one tab (split screen), on top of the multi-instance tabs (written without a build or a
  phone: not compiled, not tested). Pressing, holding and dragging a tab onto the machine's screen shows a preview of the half
  it will take (top, bottom, left or right, like snapping a window); dropping it there makes one tab of two machines, titled
  "2 tabs". Each machine keeps a window of its own (its own tab bar, navigation bar and menu button) and the two windows
  share the screen: the base window is made half of the screen, the other machine's window is a translucent overlay
  activity (`VmOverlayActivity*`, `Theme.AEmulator.Vm.Overlay`) on its other half, so the base window stays visible and
  running beneath it. `core/TabRegistry.kt` stores tabs of two machines (`base+overlay@side`) and re-fits every window when
  the list changes; `core/SplitLayout.kt` (geometry), `ui/SplitDrop.kt` (drag shadow and drop zones), `ui/TabBar.kt`,
  `ui/VmActivity.kt` and `AndroidManifest.xml` adapted. Closing a tab of two asks: separate, minimize both or shut down both.
- **2026-11-10**: fix for the split-screen tabs (not compiled, not tested): the tab bar's dialogs are a transparent window of
  their own over the whole screen (`ui/TabDialogActivity.kt`, `Theme.AEmulator.TabDialog`) instead of a dialog of one half,
  which the other half covered. The close button of a tab of two machines now asks to split it back into two tabs (nothing is
  closed), and the dialog goes away by itself when its tab changes.

## 2026-11-15: HTTP debugger

Added the HTTP debugger (`app/src/main/java/app/aemu/netdebug/`, `native/common/aemu_nethook.h`, `docs/http-debugger.md`) and
its hooks in `GuestVm`, `GuestRunner`, `DnsProxy`, `GuestImage`, the VM menu and settings, and the native engine's
runner (`native/guest64/*/run64.c`).

## Native archive library (native/archive), 2026-11-18

`libaemuarc.so` vendors unmodified decoder sources: zlib 1.3.1 (zlib license), bzip2 1.0.8 (bzip2 license), LZ4 1.10.0 library (BSD-2-Clause),
Zstandard 1.5.7 (BSD-3-Clause, chosen from BSD/GPLv2), Brotli 1.1.0 (MIT), and the 7-Zip 25.01 LZMA SDK `C/` directory (public domain, Igor Pavlov).
`native/archive/jni/jni.h` and `jni_md.h` are from OpenJDK (GPLv2 with Classpath Exception). The licenses are kept in `native/archive/third_party/*/`.

## 2026-11-19: board AIDL declarations on ColorOS 16.0.0 (API 37)

`core/TreeFixer.kt` (`restoreFirmwareAidlDeclarations`): the hwservicemanager gate is kept; ColorOS 16.0.0 on API 37 passes it
(`isColorOs16OnApi37`) but only the performance HAL declarations are restored (`COLOROS16_AIDL_ALLOWED`) (not compiled, not
tested). Restoring every board declaration there made system_server wait on services nothing serves until the watchdog
killed it.
- **2026-11-19**: CPU and GPU spoofing on the qemu engines. New `native/glid/`
  (`libaemuglid.so`, built with `native/glid/build-zig.sh`, no NDK): preloaded into the
  engine's GL servers, it answers GL_VENDOR / GL_RENDERER from the chip the VM reports
  (`app/src/main/java/app/aemu/core/GlIdentity.kt`, `GuestVm.kt`). `native/guestshim/aemushim.c`
  serves `/proc/cpuinfo` from the reported chip's file (`TreeFixer.kt`, `GuestRunner.kt`);
  `app/src/main/assets/engines/common/libaemushim.so` was rebuilt from it with
  `native/guestshim/build-zig.sh`.

## 2026-11-22: S-Pen input method

Emulated `sec_e-pen` digitizer (VM settings, opt-in) and a navigation-bar toggle that routes touches to it. Host side:
`core/VirtualInput.kt` (`SPenProtocol`), `core/InputService.kt`, `core/GuestVm.kt`, `core/GuestRunner.kt`, `ui/GuestScreen.kt`,
`ui/VmActivity.kt`, `ui/NavigationSettings.kt`. Guest side: `native/guestshim/vinput.h` (ARM and x86-32 shims) and every
`native/guest64/*/run64.c`.

## 2026-11-24: YAFFS2 page-only dumps

`importer/Yaffs2Reader.kt` reads spare-less (no OOB) NAND dumps through the YAFFS2 checkpoint (marker search, object records,
tnode chunk maps, chunk size / start chunk detection); tests in `Yaffs2ReaderTest.kt`, notes in `docs/yaffs2-import.md`.

## 2026-11-25: Xperia Play slider and gamepad input method

Opt-in setting shown only for an R800 machine, a navigation-bar button that slides the keypad out and in, and a floating gamepad.
Host side: `core/VirtualInput.kt` (`XperiaPlayPad`, `SliderProtocol`, policy), `core/InputService.kt`, `core/GuestVm.kt`,
`core/GuestImage.kt`, `core/TreeFixer.kt`, `ui/VirtualInputUi.kt`, `ui/VmActivity.kt`, `ui/NavigationSettings.kt`,
`ui/SettingsSheet.kt`, strings in `res/values/sunset_controls.xml`. Guest side: `native/guestshim/vinput.h` (switch device
`AEmulator Slider`); `libaemushim.so` of `common` and `common-x86` were rebuilt with `build-zig.sh` / `build-x86.sh` (the same
sources without this change rebuild bit-identical to the previous binaries). The native arm64 runners are not changed and the
feature is off there. The Kotlin app code was not compiled with Gradle and nothing was run on a device or in qemu (only
`VirtualInput.kt` and `XperiaPlayTest.kt` were compiled with a stand-alone kotlinc, and `tests/vinput-slider-ioctl.c` run on
the host); the strings exist in English only.

## 2026-11-25: Open GL bridge for the 32-bit engines

ARM firmware of every released Android (1.0 - 7.x, not pre-1.0 builds) on the KK and GB engines draws through the open GPU bridge
(`native/glbridge`, served by `GlHost`) instead of the closed `glserverd` / `libGLES.so` / `libGLES_dhd.so` pair; x86 firmware on the KK
engine already did and now shares the same `egl.cfg` rule. A file `glclosed` in the image's directory puts one machine back on the closed
driver. Host side: `core/OpenGl.kt` (new), `core/TreeFixer.kt` (`eglConfig`), `core/GuestVm.kt` (`openBridge`, no `glserverd` for these
machines and none for the 32-bit programs of a kernel whose `gpuBridge32Open` is set). Guest side: `native/glbridge/guest.c` now reads the
window's call table by `common.version` (2.0 - 4.1: `dequeueBuffer` / `lockBuffer` / `queueBuffer` slots, no fences, as AOSP's libagl; before,
the 4.2+ slots were called and are empty there), and handles the `egl_native_window_t` of 1.0 - 1.6 (`bridge_swap_egl`; the driver is installed
as `libagl.so`, the original kept as `libagl.so.aemu-sw`); `poll` and `prctl` are weak imports. Analysis of the AOSP sources it is based on,
and the list of what is not verified, in `docs/open-gl-bridge.md`; test `OpenGlTest.kt`.

The two drivers are **not part of this change**: `engines/kk/libGLES_aemu.so` (armv7) and `engines/common-x86_64/system#lib#egl#libGLES_aemu.so`
(i386, the x86-kk one) have to be rebuilt from the new `guest.c` with `native/glbridge/build32-zig.sh` and `build-x86-zig.sh i386`; the
binaries in the shipped asset directory are the previous ones until then. The Kotlin app code was not compiled with Gradle and nothing was
run on a device or in qemu (only the two drivers were built, not loaded in a guest); 1.0 / 1.1 / 1.5 are taken from the 1.6 sources.

- **2026-11-29**: XAPK / APKS / APKM support in VM menu › Install APK, and working split-APK installs in Install app from
  phone. Added `app/src/main/java/app/aemu/core/SplitApk.kt` (binary-manifest reader, split classification, choice of the
  splits that fit the guest's ABIs and density) and `core/ApkInstaller.kt` (bundle reading, staging in the shared card,
  install through a `pm install-create` / `install-write` / `install-commit` session, XAPK game data copied to
  `Android/obb` and `Android/data`); `ui/VmActivity.kt` (`installApk`, `installHostApp` now call `ApkInstaller`); new strings
  in `res/values*/strings_install_app.xml` (English, Russian, Simplified Chinese; other languages fall back to English).
  The old host-app install ran `pm install-multiple`, which is not a `pm` command (adb's client builds it from the session
  calls), so it always fell back to the base APK alone and reported `INSTALL_FAILED_MISSING_SPLIT`. The Kotlin code was not
  compiled with Gradle and nothing was run on a device or in qemu; the manifest reader and the split choice were checked
  with a Python port against generated manifests, and the session script in dash and bash with a stub `pm`.

- **2026-11-29**: Android 17 runner (`native/guest64/37/run64.c`, rebuilt `app/src/main/jniLibs/arm64-v8a/libaemu64_37.so` with
  `sh native/guest64/build-zig.sh 37`; the same change is in the runners of 10, 11, 12, 13, 14, 15 and 16, `native/guest64/{29,30,31,33,34,35,36}/run64.c`): Chrome's sandboxed processes and WebView's isolated renderers were killed at start
  (`ActivityManager: Bad startResult PID ... with actual UID 10592 (expected UID 90001)`, then "Force stopping ... start failure").
  `young_zygote_child` looked for "zygote" only in the first 40 bytes of the parent's command line; the Rust zygote (`zygote_next`)
  and the app zygote forked from it are started through this runner, so their command line begins with the host path of
  `libaemu64_37.so` and the word comes after it: the child got no wait for the ids it leaves at `setresuid()`, and
  `/proc/<pid>/status` showed the phone's uid. Now the whole command line is searched, the wait no longer stalls when the child's
  ids equal its parent's, and the window is 5 s (child younger than 10 s) instead of 3 s (younger than 3 s). One line per wait
  (`ids-wait pid=... zygote=... steps=... ids=yes|NONE`, at most 150 a boot) goes to `dev/aemu-xattr.log` in the log bundle. Not run on
  a device or in qemu: the unmodified source was built first and is byte-identical to the shipped binary; the changed one only built.

- **2026-11-30**: lock screen options and credential saving on the native engine. Two gaps, one report: "the lock screen
  settings show only Swipe and None". (1) The picker: Settings of 10+ hides PIN, pattern and password when the device
  declares no `android.software.secure_lock_screen` feature (`ChooseLockGenericController.isScreenLockVisible` ->
  `LockPatternUtils.hasSecureLockScreen` -> `PackageManager.hasSystemFeature`, read once by `LockSettingsService` at its
  start). ROMs that carry no declaration (several vendor and TV builds) showed exactly Swipe and None, on every release
  from 10 to 17. `core/TreeFixer.kt` now writes `system/etc/permissions/aemu-secure-lock.xml` declaring the feature for
  api 29+ and deletes it when the firmware declares it itself (a `<feature name=...>` in any etc/permissions xml of
  system, vendor, odm, product or system_ext). 9 and below ask no such question (checked against the Settings sources of
  5.0, 6.0, 7.1, 8.0, 9.0). (2) Saving: gatekeeperd lost its software fallback when the HAL became HIDL in 8.0, so the
  hardware module the HIDL passthrough opens had to exist or every enroll/verify died ("Unable to open GateKeeper HAL",
  no `android.service.gatekeeper.IGateKeeperService`, Settings throws "Failed to create gatekeeper"). 8.0 - 17 had no
  module the loader would find: `gatekeeper.default.so` of kernel 28 (2026-11-21) is now built into every kernel from 26
  up — `app/src/main/assets/engines/n64-{26,27,29,30,31,33,34,35,36,37}/vendor#lib{,64}#hw#gatekeeper.default.so`, the
  same `native/guest64/28/gatekeeper_default.c` unchanged, byte-identical to the 28 pair (`sh
  native/guest64/build-gatekeeper-zig.sh <tag>` now builds any tag; kernel 28's own pair is untouched). 6.0 - 7.1 keep
  gatekeeperd's built-in software GateKeeper ("falling back to software GateKeeper", verified in the 6.0 gatekeeperd
  source) and need nothing. `core/TreeFixer.kt` also sets a Treble tree's board gatekeeper modules
  (`gatekeeper.<board>.so`, the TEE ones libhardware picks over "default" through ro.board.platform) aside in
  `vendor/lib(64)/hw` and `odm/lib(64)/hw`, like its keystore ones, so the loader falls back to the software module.
  5.0/5.1 are left as they are: their gatekeeper handle layout (uint32 version) and verify signature differ from 6.0's
  and could not be verified against a reachable 5.0 source, so no module is shipped there. Known remaining gap, not
  fixed here: a GSI tree (no firmware vendor side) has no gatekeeper HIDL service program to load any module, so
  enroll/verify needs the engine to ship the service binary (an AOSP build, not a zig one). The Kotlin code was not
  compiled with Gradle and nothing was run on a device or in qemu; the gatekeeper module was verified by rebuilding
  kernel 28 from the unmodified source (byte-identical to the shipped pair) before building the new pairs.

## 2026-12-01: Vulkan bridge, Vulkan 1.1 physical-device queries

- **2026-12-01**: programs that use Vulkan crashed in the guest on Android 17. Android's loader tells every program that the instance is 1.1 or newer and forwards
  `vkGetPhysicalDeviceProperties2`, `vkGetPhysicalDeviceFeatures2` and the other 1.1 physical-device queries to the driver without checking that it has them; the bridge's
  driver (`native/vkbridge/guest.c`, Vulkan 1.0) had none, so the loader called a null pointer (Chrome's GPU process, a Vulkan sample app; both in `libvulkan.so`
  `GetPhysicalDeviceProperties2+56` / `GetPhysicalDeviceFeatures2+56`). The driver now answers all of them under the core and the `_KHR` names, answers
  `vkEnumeratePhysicalDeviceGroups`, and lists the instance extensions `VK_KHR_get_physical_device_properties2` and `VK_KHR_external_{memory,semaphore,fence}_capabilities`;
  every answer is built on the 1.0 call and nothing new goes to the host. `native/vkbridge/tests/e2e.c` gained `vk11_case` (it fails on the old driver and passes on the new one) and
  its instance-extension check now expects the four. Rebuilt with `sh native/vkbridge/build-guest-zig.sh`:
  `app/src/main/assets/engines/vulkan/{arm64,x86_64}/system#lib64#hw#vulkan.default.so` (the script rebuilt the old pair byte-identical from the old source first). The desktop
  suite passes (lavapipe, also with ASan + UBSan); the rebuilt drivers were not run on a device or in qemu, and nothing was run after the change on a phone.

## 2026-12-01 (second change): Vulkan bridge, device creation, GPU identity, hwui over Vulkan

- **2026-12-01**: Vulkan programs still drew nothing on Android 17 (seen with "Vulkan Android Test" and others). Cause, from the guest's logcat: Android's loader asks the
  driver for every Vulkan 1.0 device command when a program makes a device and fails `vkCreateDevice` with `VK_ERROR_INITIALIZATION_FAILED` when one is missing
  (`E vulkan: missing dev proc: vkGetDeviceMemoryCommitment` ... 22 lines: events, query pools, sparse, pipeline cache data and merging, render area granularity); the bridge's driver
  had 99 of the 121. `native/vkbridge/gen.py` now generates 19 more commands (`vkCreate/Destroy/Get/Set/ResetEvent`, `vkCmdSet/Reset/WaitEvents`, `vkCreate/DestroyQueryPool`,
  `vkGetQueryPoolResults`, `vkCmdBegin/EndQuery`, `vkCmdResetQueryPool`, `vkCmdWriteTimestamp`, `vkCmdCopyQueryPoolResults`, `vkGetDeviceMemoryCommitment`,
  `vkGetRenderAreaGranularity`, `vkMergePipelineCaches`) and `guest.c` answers three itself (`vkGetPipelineCacheData`: no data, `vkGetImageSparseMemoryRequirements`: none,
  `vkQueueBindSparse`: not present). Generator fix found on the way: an array the host fills (`outarr`) was sized with the length truncated to 32 bits while the real call got the
  64-bit length (a hostile guest could make the phone's driver write past the buffer through `vkGetQueryPoolResults`); it is now compared at 64 bits. `tests/e2e.c` gained
  `loader_case` (all 121 commands, list written by gen.py from the registry) and `extras_case`; the desktop suite passes (1008 checks, also under ASan + UBSan).
- **2026-12-01**: the Vulkan device reports the chip the VM reports: `VkIdentity.kt` (new) turns the preset's GL strings into deviceName / vendorID / deviceID / deviceType, `host.c`
  (`vkhost_identity`, hook `vkh_fix_vkGetPhysicalDeviceProperties`, generator `HOST_FIX`) applies it to every properties answer, `VkHost.identity`, `VulkanBridge.prepare`. A chip
  without Vulkan (Adreno before 500, Mali-T / 4xx, PowerVR SGX / Series 6, Tegra 2-4, Intel Atom) and the Host chip show the phone's own. Device IDs are best effort, see `VkIdentity.kt`.
- **2026-12-01**: `GuestVm.kt`: with the Vulkan bridge up and API 29+, hwui is set to `debug.hwui.renderer=skiavk` / `ro.hwui.use_vulkan=true` (was always `skiagl` / `false`); a file `hwui-gl`
  in the VM's folder keeps Skia over GL.
- Rebuilt with `build-host-zig.sh` (libaemuvk.so; its libc stand-in list gained `pthread_mutex_lock/unlock`) and `build-guest-zig.sh`. Kotlin was compiled only for `VkIdentity.kt`
  (standalone, run against sample GPU strings); nothing was built with Gradle and nothing was run on a phone or in qemu.
- **2026-12-01**: `host.c`: a physical device is now an entry of ONE instance (`tbl_find_real_in`, `vkh_remove_ent`, `Conn.last_pd`), so a phone driver that answers two instances with the same
  physical device handle gives the guest two objects, and destroying one instance no longer frees what the other still uses. Reason: with `libvulkan.so` of the guest (disassembled:
  `GetPhysicalDeviceProperties2` reads the table through the first word of the physical device object and calls slot 424, then slot 432) the Chrome GPU-process crash at pc 0 is a table that is
  not the live instance's; the loader fills those slots from the driver unconditionally, and the bridge driver does return both names. This is the best explanation found,
  NOT confirmed (needs the phone). `tests/e2e.c` `instances_case`: two live instances, destroy the first, use the second.

## 2026-12-03: Vulkan bridge, textures of hardware buffers follow their gralloc buffer

- **2026-12-03**: `native/vkbridge/guest.c`: an AHardwareBuffer sampled as a texture (usage without GPU colour output) was copied into its phone-side image once, at bind; later writes by
  SurfaceFlinger's screenshots, other images of the same buffer or the CPU never reached the GPU (HyperOS 4 launcher: stale picture during app open / close animations). Such an image is now filled again
  before a submit when the gralloc's count of writes moved (`ahb_refresh`), and a barrier from `UNDEFINED` keeps the content of a bound hardware-buffer image. `tests/e2e.c` gained the matching case;
  both guest drivers were rebuilt with `build-guest-zig.sh` (same imports). The desktop suite passes; nothing was run on a phone.

## 2026-12-03: Spoofed memory type, battery, screen size and HDR

Added `app/src/main/java/app/aemu/core/DeviceSpoof.kt` (battery cell identity, screen diagonal, HDR claim),
`app/src/main/java/app/aemu/ui/SpoofSettings.kt` (the settings), new `VmSettings` fields, and `ro.aemu.dpi_x` / `ro.aemu.dpi_y` /
`ro.aemu.hdr` handling in `native/hwcomposer/hwcomposer.c`, `native/hwchal/hwc.c` and `native/hwc1fb/hwc1fb.c` (the prebuilt engine
libraries must be rebuilt to pick this up). The RAM type properties were extended and are now pinned in `GuestVm.kt`.
All of it reports values to the guest; none of it emulates the hardware.

## 2026-12-03: hwcomposer libraries rebuilt for the spoofed screen density / HDR

The 2026-12-03 entry above changed `native/hwchal/hwc.c`, `native/hwc1fb/hwc1fb.c` and `native/hwcomposer/hwcomposer.c` (`ro.aemu.dpi_x` / `ro.aemu.dpi_y` / `ro.aemu.hdr`)
without rebuilding the prebuilt libraries. They are rebuilt now, with zig 0.17.1 (`pip install ziglang`) and the unchanged build scripts:

- `native/hwchal/build-zig64.sh` -> `engines/n64-{26,27,28,29,30,31,33,34,35,36,37}/vendor#lib64#hw#hwcomposer.default.so`
- `native/hwchal/build-zig.sh` -> `engines/n64-{26,27,28}/vendor#lib#hw#hwcomposer.default.so`
- `native/hwcomposer/build-zig.sh` -> `engines/n64-{28,30,31,33,34}/arm32/vendor#lib#hw#hwcomposer.default.so`
- `native/hwc1fb/build-zig.sh` -> `engines/kk/hwcomposer.default.so`
- `native/x86_64/build-hwcomposer.sh` -> `engines/common-x86_64/vendor#lib64#hw#hwcomposer.default.so`

Before the rebuild, the scripts were run on the previous sources and gave byte-identical copies of the shipped files, so the toolchain is the one that built them.
`native/hwc1fb/hwc1fb.c`: `dpi_prop` no longer zero-initialises its 92-byte buffer (`= {0}` compiles to a `memset` call, and the 4.2 - 4.4 guest's import list in
`build-zig.sh` allows no `memset`; the buffer is read only after a successful `__system_property_get`, which NUL-terminates it). The import set of every rebuilt library
is the same as before. Nothing was run on a device or in qemu.

## 2026-12-03: Vulkan bridge, 32-bit guest drivers (arm32, x86) for Android 8.0 and newer

- **2026-12-03**: `native/vkbridge/build-guest-zig.sh` now also builds `app/src/main/assets/engines/vulkan/arm32/system#lib#hw#vulkan.default.so` (thumb-linux-musleabi, Cortex-A8 / VFPv3-D16 / softfp, ELF flags
  soft-float ABI) and `.../x86/system#lib#hw#vulkan.default.so` (x86-linux-musl, SSSE3, `-mstackrealign`), from the same `guest.c`. Imports are the 64-bit drivers' set with `mmap64` / `ftruncate64`
  for `mmap` / `ftruncate`, all `@LIBC`, no compiler-runtime helper. `guest.c`: `AEMU_BIONIC32` block (bionic's prototypes for the three calls whose 32-bit musl declarations differ, plain `dlsym`),
  `aemu_u64a` for the 64-bit atomic counters (i386 aligns a uint64_t to 4), `note_ctr_inc` / `note_ctr_get` for the gralloc write counter, and a refused map of 4 GB or more on 32-bit; the arm64 and
  x86-64 drivers rebuilt from the changed source are byte-identical to the shipped ones. `core/VulkanBridge.kt` installs a 32-bit driver (vendor/lib/hw, else system/lib/hw) only when the guest's API is 26 or
  more (`MIN_API_32`; the 64-bit one from 24), alone or next to the 64-bit one; ARM firmware gets arm32, x86 and x86-64 firmware get x86. `app/src/test/.../VulkanBridgeBitsTest.kt` covers the rule.
  `native/vkbridge/tests/run-desktop.sh --m32` (new) runs the desktop suite with the driver and the test application built as 32-bit programs against the 64-bit host: all pass. The Kotlin was not
  compiled with Gradle (no Android toolchain here); the arm32 driver was only built and its call sites read in the assembly; nothing was run on a device or in qemu.

- **2026-12-05, host camera on the native arm64 engine and on Android 2.3.** The host camera (CAM2 passthrough: the phone's real
  sizes, frame rates, zoom, flash, focus, real Camera2 stills, the machine's custom camera spec) was only for the universal engine,
  Android 4.0-7.1. Now: (1) `native/camerahal` is 64-bit safe (pointer-sized reserved words, `camera_info` of module API 2.4,
  `open_legacy`/`set_callbacks`/`set_torch_mode`) and `build-zig.sh` builds `camera.aemu_host64.so` (module 1.0, Android 5-7.0),
  `camera.aemu_host64_24.so` (module 2.4, Android 8-10) and `camera.aemu_host_24.so` (arm32, 7.1) with zig, no NDK;
  (2) `native/camerahal-n64/camera_hal3_host.c` (new, built on `camera_hal3.c`) is a HAL 3.3 for Android 11-17 whose static
  characteristics, stream sizes, frame rates, zoom (`SCALER_CROP_REGION`), flash, AF trigger, exposure compensation and BLOB stills come from
  the host; `build3-host-zig.sh` builds `camera.aemu_host3.so` and `camera.aemu_host3_notags.so` (kernel 37); (3) `native/camerahal-legacy`
  (new, C++ against the AOSP 2.3.7 headers fetched by `fetch-headers.py`) builds `libcamera.aemu.so`, the stock-2.3 `HAL_*` camera
  for API 9-10; (4) `core/CameraSupport.kt` (new) decides where it applies; `TreeFixer` installs the right file as
  `camera.aemu_host.so` (native engine, selected by `ro.hardware.camera=aemu_host`) or over `system/lib/libcamera.so` (2.3, the original is
  kept and restored); `GuestVm`/`SettingsSheet` offer the setting and the spec picker there; `CameraSpec` tells HAL 3 the sensor size
  (`aemu-sensor-mm`). Everything is behind the machine's Host camera setting (off by default): with it off nothing changes. Checked: all
  HALs compile and link with zig with only bionic imports (LIBC-versioned for the 64-bit ones); the HAL1 host smoke test passes
  with the 64-bit layout asserts; the policy code compiled with kotlinc and its checks ran on the JVM. NOT done: Gradle build, any run on a
  device or in qemu with a real firmware (the HAL 3 metadata, the 2.3 C++ ABI and the gralloc layouts are untested); camcorder
  profiles (`media_profiles.xml`) are not adjusted on the native engine; Android 1.x-2.2, 3.x and HTC/Samsung/Qualcomm 2.3 camera interfaces have no host camera.

- **2026-12-05, native engine camera HAL per Android release (3.2 / 3.3 / 3.4).** No new passthrough features: the host HAL 3
  (`native/camerahal-n64/camera_hal3_host.c`) is built for three declared device versions (`-DCAM_HAL3_VERSION=0x302/0x303/0x304`,
  default 3.3 unchanged: the rebuilt `camera.aemu_host3.so` and `camera.aemu_host3_notags.so` are byte-identical to the shipped ones).
  The AOSP `camera3.h` of android-8.0.0_r1, 8.1.0_r1 and 9.0.0_r1 show the same layout for 3.2 - 3.4 (physical-camera fields are 3.5), so only
  `common.version` and `camera_info.device_version` differ. New assets `camera.aemu_host3_32.so`, `camera.aemu_host3_34.so`,
  `camera.aemu_host3_34_notags.so`. `CameraSupport.nativePlacements` now gives Android 8.0 the 3.2 HAL and 8.1 the 3.3 HAL (before: HAL1 module 2.4);
  HAL1 stays for 5.x - 7.x. **3.4 is not selected for any release yet**: no engine tree has `camera.device@3.4-impl.so` and the shipped
  providers only load device 3.2 / 3.3, so `TreeFixer` picks 3.4 only when the tree has that library (`has34Impl`); until then 9 - 10 keep HAL1
  and 11 - 17 the 3.3 HAL. `TreeFixer` also replaces an earlier file of ours instead of parking it as if it were the firmware's.
  Checked: zig builds of all five variants, each binary holds only its own version constant (device template and `camera_info`);
  `CameraSupportTest` (updated, plus a check that every selectable file is a shipped asset) compiled with kotlinc against stubs and ran on the JVM: all pass.
  NOT done: Gradle build, `TreeFixer.kt` compile, any run on a device or in qemu (the 8.0 / 8.1 HAL 3 paths and the 3.4 device are untested),
  `camera.device@3.4-impl.so` / `android.hardware.camera.device@3.4` for the engine trees (AOSP-built, needs the AOSP tree).

- **2026-12-05, camera device 3.4 stack for the native engine (Android 9 - 17).** New assets `engines/camera34/`: `camera.device@3.2-impl.so`,
  `camera.device@3.3-impl.so`, `camera.device@3.4-impl.so`, `android.hardware.camera.device@3.4.so` and `android.hardware.camera.provider@2.4-impl.so`,
  built from the AOSP source of android-9.0.0_r1 (hardware/interfaces camera, libhidl, libfmq, libhwbinder, libhardware, system/media, libc++/libc++abi,
  bionic headers; Apache-2.0) by `native/camera-device34/build.sh` (clang 18 + lld, `aarch64-linux-android28`, `-fno-rtti` like the shipped libraries,
  HIDL code from a `hidl-gen` built from system/tools/hidl 9.0.0_r1). The shipped 3.2 / 3.3 libraries are from an older source release (their
  `ResultBatcher::registerBatch` has another signature than the 9.0 3.4 session needs), so the three device libraries are one set, not mixed with the
  shipped ones. Local changes: the provider (`native/camera-device34/CameraProvider.cpp.diff`) drops the external USB provider and offers a 3.4 HAL as
  `device@3.4` (stock 9.0 only does that for a 3.5 HAL and shows a 3.4 HAL as 3.3), and `hidl/ConcurrentMap.h` `setLocked` takes a const key (stock 9.0 does not
  compile with current clang). `TreeFixer.installCamera34Stack` installs the set when the host camera is on, the release is 9 - 17 and the tree has the engine's
  own provider and `camera.device@3.3-impl.so`; the originals are parked (`.host-camera34`) and put back when it is turned off. With the set in place
  `has34Impl` is true and `nativePlacements` gives 9 - 17 the 3.4 HAL (before: HAL1 module 2.4 for 9 and 10, the 3.3 HAL for 11 - 17).
  Checked: all sources compile and link; every undefined symbol of the five libraries resolves in the shipped `aemu-vndk` libraries or in the set itself
  (libc, liblog and libsync come from the firmware); the constructor and `HIDL_FETCH_ICameraProvider` exports have the names the shipped libraries use.
  NOT done: Gradle build and test run, any run on a device or in qemu (the 3.4 device, the 9.0 libraries on Android 9 - 17 and the headers from an
  8.1 libutils / current clang against the 9.0 libc++ are untested), builds for 32-bit guests, `camera.device@3.4-external-impl` (USB cameras).
- **2026-12-05, emulated Bluetooth with a Bluetooth manager.** New VM setting `bluetoothEmulated` (VM settings › Emulated Bluetooth) and
  a **Bluetooth manager** entry in the ⋮ menu while it is on. New files: `core/BtEmuModel.kt`, `BtEmuStore.kt` (per-VM JSON store),
  `BtEmuFakeSource.kt` (fake devices: scan, GATT, RFCOMM, pairing), `BtEmuMesh.kt` (VM-to-VM over abstract local sockets, uid-checked),
  `BtEmuBackend.kt` (the adapter the guest sees: fake devices + other VMs + only the phone devices on the host list),
  `ui/BluetoothManagerDialog.kt`, `res/values/bt_emu.xml`, `docs/emulated-bluetooth.md`, `test/.../BtEmuTest.kt`. Modified:
  `BluetoothSession.kt` (`BtBackend.attachEvents`/`visible`, defaults keep the host backend unchanged), `BluetoothBridge.kt` (modes),
  `GuestImage.kt`, `GuestVm.kt`, `ui/VmActivity.kt`, `ui/SettingsSheet.kt`, `app/build.gradle.kts` (test dependency `org.json`).
  Checked: the core files and `BluetoothBridge.kt` compile with kotlinc against `android.jar`; `BtEmuTest` (22 tests, the real session and
  wire protocol, two VMs over an in-memory transport) and the existing `BluetoothBridgeTest` pass on the JVM. NOT done: Gradle build,
  compiling `BluetoothManagerDialog.kt`, `VmActivity.kt`, `SettingsSheet.kt` and `GuestVm.kt` (Compose and the rest of the app were not
  available), any run on a device, the abstract sockets between real `:vm` processes, translations.

- **2026-12-05, generic guest Bluetooth client for Android 4.1-7.1.** New `app/guest-bt-any` (`AnyBinder`, `AnyCore`, `AnyUtil`, `AnyBtService`, `build.sh`)
  and the asset `engines/kk/aemu-bt-any.jar`, installed by `TreeFixer` and started by `GuestVm` on API 16-18 and 21-25 (19-20 keep the typed
  `aemu-bt.jar`). Classic Bluetooth only; no BLE there. `bluetoothSupported` and the settings toggles now cover API 16-25 instead of 9-25, because
  nothing below 4.1 ever had a client. Checked: the jar builds (javac + dalvik-exchange); on a JVM, `MarshalTest` runs the aidl-generated Proxy of AOSP
  4.1.2, 4.2.2, 4.3, 4.4w, 5.0, 5.1.1, 6.0.1, 7.0.0 and 7.1.2 against `AnyBinder` (every method of IBluetooth and IBluetoothManager, arguments,
  results and defaults), and `BroadcastArgsTest` checks the activity-manager call for each. NOT done: running it in any guest, vendor frameworks that
  differ from AOSP, BLE on 4.1-4.3 and 5.0-7.1, serial on 4.1.

## 2026-12-05 — Emulated NFC (AEmulator Plus)
Added `app/guest-nfc/` (guest NFC service; its `aidl/` files are copies of AOSP `frameworks/base/core/java/android/nfc`, Apache-2.0, tags in `aidl/SOURCES.txt`),
`NfcProtocol.kt`, `NfcTags.kt`, `NfcHostTag.kt`, `NfcBridge.kt`, `NfcEmu.kt`, `ui/NfcManagerDialog.kt`, `docs/emulated-nfc.md`; modified `GuestImage.kt`,
`GuestVm.kt`, `TreeFixer.kt`, `DiagExport.kt`, `GuestLog.kt`, `VmActivity.kt`, `SettingsSheet.kt`, `AndroidManifest.xml`, `res/values/strings.xml`. GPL-3.0.

## 2026-12-06 — Emulated GPS (AEmulator Plus)
Added `native/gnsshal/` (an emulated GNSS receiver in C: `gnss_core.h`, the legacy `gps.default.so` module `gps_hal.c`, the HIDL service `gnss_hidl_service.c` and the AIDL service `gnss_aidl_service.c`, Zig build scripts,
host tests with fakes of libbinder_ndk and the hwbinder kernel), `GpsEmu.kt`, `GpsProtocol.kt`, `GpsBridge.kt`, `ui/GpsManagerDialog.kt`, `ui/GpsMap.kt`, `tools/gen-world-map.py`, `docs/emulated-gps.md`,
tests `GpsGeoTest.kt`, `GpsProtocolTest.kt`, `GpsSettingsTest.kt`, the assets `engines/common*/gps.aemu_host*.so`, `engines/gnss-hal*/` and `gps/world.bin` (country outlines generated from Natural Earth
`ne_50m_admin_0_countries`, public domain); modified `GuestImage.kt`, `GuestVm.kt`, `TreeFixer.kt`, `VmActivity.kt`, `SettingsSheet.kt`, `res/values/strings.xml`, `README.md`.
The HIDL service includes `native/radiohal/radio_binder.h`. The service interfaces follow AOSP `hardware/interfaces/gnss` (Apache-2.0: HIDL 1.0 to 2.1, AIDL version 2) and `hardware/libhardware/include/hardware/gps.h` (Apache-2.0);
only the transaction codes, struct layouts and the interface version hash are taken from them.
The map picker can fetch OpenStreetMap tiles (© OpenStreetMap contributors, ODbL data; tile usage policy followed). GPL-3.0. Not run on a booted guest, see `docs/emulated-gps.md`.

## 2026-12-06 — Vulkan bridge: flicker of animated windows (textures filled from a half-drawn buffer)
Modified `native/vkbridge/guest.c` (`ahb_hash`, `ahbrec.sig` / `watch_until`, `ahb_upload_ex`, `ahb_refresh`: a texture's buffer is compared with the pixels its last fill sent for one second and filled
again when they differ, because the gralloc's write count moves when a buffer is locked, before it is drawn), `native/vkbridge/tests/e2e.c` (new case), `native/vkbridge/STATUS.md`; rebuilt the four
guest drivers `app/src/main/assets/engines/vulkan/{arm64,x86_64,arm32,x86}/system#lib*#hw#vulkan.default.so` from that source (`build-guest-zig.sh all`). GPL-3.0.

## 2026-12-06 — Vulkan bridge: GL-bridge frames fetched without holding the driver's lock (SurfaceFlinger stall)
Modified `native/vkbridge/guest.c` (`ahb_refresh`, `ahb_gl_fetch`, `ahb_host_fetch`, `ahb_put_rows`, perf counter `PF_FETCH`: the round trip to the GL host for a texture's newer frame is made with the
driver's lock released, bounded to 300 ms, with a backoff after a slow or failed one), `native/vkbridge/tests/e2e.c` (GL host stand-in, new case), `native/vkbridge/tests/run-desktop.sh` (`AEMU_GL_SOCKET` for the
test build), `native/vkbridge/STATUS.md`; rebuilt the four guest drivers `app/src/main/assets/engines/vulkan/{arm64,x86_64,arm32,x86}/system#lib*#hw#vulkan.default.so` from that source. GPL-3.0.

- **2026-12-06, camera manager.** New **Camera manager** entry in the ⋮ menu while the VM's camera setting is on: each guest camera can be fed
  by its own phone camera, another phone camera (front/rear swapped), an imported image or video, or a test pattern, while the reported
  camera specs stay unchanged. New files: `core/CameraEmuStore.kt`, `CameraEmuFrames.kt`, `CameraEmuFeed.kt`, `CameraEmuImport.kt`,
  `ui/CameraManagerDialog.kt`, `res/values/camera_emu.xml`, `docs/emulated-camera.md`, `test/.../CameraEmuTest.kt`. Modified:
  `HostCameraBridge.kt` (routes, live source swap, static feed), `GuestVm.kt`, `ImageStore.kt` (cleanup), `ui/VmActivity.kt`.
  Checked: the new core files and `HostCameraBridge.kt` compile with kotlinc against `android.jar` (API 34) and `CameraEmuTest` (17 tests) passes
  on the JVM; the Compose dialog, the app build and a real device run were not checked here.

## 2026-12-07 — Kernel capability layer for the native engine, Android 12+ (AEmulator Plus)
Added `native/guest64/kfeat.h` (capabilities found by trying, in a forked child, kept per kernel build in `dev/.aemu-kfeat`; a stand-in for
the read-only mask of an ashmem region on a kernel without `F_SEAL_FUTURE_WRITE`; the release uname() shows when the phone's kernel is lower than the common kernel of the guest's Android release: 4.19.100-master for 12-13, 5.4.100-master for 14-15, 5.10.100-master for 16, 6.1.100-master for 17, and a kernel of the settings spoofer always wins), `native/guest64/tests/kfeat_test.{c,sh}`,
`tools/patch_guest64_kfeat.py`, `docs/kernel-features.md`. Modified `native/guest64/{31,33,34,35,36,37}/run64.c` (by that script) and
`DiagExport.kt`, `HostKernel.kt`, `TreeFixer.kt`; rebuilt `app/src/main/jniLibs/arm64-v8a/libaemu64_{31,33,34,35,36,37}.so` with zig (`build-zig.sh`). A kernel that has the feature runs the code it ran before. Checked: all six runners build with zig; the host test passes under
qemu-aarch64 (including the forced "missing" mode and the release rules); a built runner starts, probes and caches under qemu-aarch64.
NOT done: running on a phone (the uname trap, a kernel without the seal), an Android boot, compiling the Kotlin changes; the libraries are zig builds, not the NDK builds they replace. GPL-3.0.

## 2026-12-07 — MADV_WIPEONFORK, clone3 and close_range stand-ins for phones with an older kernel (AEmulator Plus)

Every guest program died in libc start-up on a phone with a 3.18 kernel (`arc4random data MADV_WIPEONFORK failed: Invalid argument`, then
`aemu64: fatal signal 6` in linkerconfig, servicemanager, zygote, ...): bionic's `arc4random` asks for `madvise(MADV_WIPEONFORK)` on its state page
and aborts when the kernel answers EINVAL (`libc/upstream-openbsd/android/include/arc4random.h`, android17-release). `native/guest64/kfeat.h`
has three new capabilities, found like the others by trying them in a forked child; a phone that has one is never touched:
- `wipe_on_fork` (accepted, and a forked child sees the page zeroed). Without it the runner's seccomp filter sends madvise advice 18/19 to the
  trap handler, which keeps the ranges (`kf_madvise_wipe`), and sends every fork-style `clone` (no `CLONE_VM`) there too: `kf_fork` makes the
  call and zeroes the ranges in the child, as the kernel would. bionic's `_rs_forkdetect` is empty, so answering "ok" alone would have left a
  forked child with its parent's random stream. Threads, vfork and posix_spawn (`CLONE_VM`) are not trapped.
- `close_range`: `posix_spawn(POSIX_SPAWN_CLOEXEC_DEFAULT)` exits 127 when it fails. Stand-in: the descriptors are listed from `/proc/self/fd`
  and get close-on-exec, or are closed through the runner's own close handler. `CLOSE_RANGE_UNSHARE` is not done.
- `clone3`: bionic's public `clone3()` has no fallback. Where the probe says ENOSYS (a kernel before 5.3, or an app policy that answers so), a
  plain fork-style call is made with `clone`; a new stack, `CLONE_VM`, `CLONE_PIDFD`, `CLONE_INTO_CGROUP`, `CLONE_CLEAR_SIGHAND` and `set_tid`
  still answer ENOSYS, as before.
Changed: `native/guest64/kfeat.h`, `native/guest64/{31,33,34,35,36,37}/run64.c` (31, 33 and 34 had no madvise rule in the filter and got one; the
filter array grew from 160/192 to 224 entries, the longest filter is about 145), `native/guest64/tests/kfeat_test.c`; rebuilt
`app/src/main/jniLibs/arm64-v8a/libaemu64_{31,33,34,35,36,37}.so` with `sh native/guest64/build-zig.sh <tag>`. An old `dev/.aemu-kfeat` is ignored
and probed again. Tested: `sh native/guest64/tests/kfeat_test.sh` and `sigsys_stack_test.sh` under qemu-aarch64 (probes, forced-missing paths,
fork wipe in a real child, clone3 argument handling, close_range, cache upgrade). The seccomp filter and trap handlers were compiled but not run on
a 3.18 phone. Runners 21-30 do not use `kfeat.h` and were not changed.

- **2026-12-07, second SIM slot on Android 8 and newer (dual SIM).** The "Dual SIM" setting only did anything on Android 4.4-7.1 (a second RIL
  socket, `rild2`); on 8 and newer the guest got one `IRadio/slot1`, one Phone and no second SIM. `native/radiohal/radio_service.c` / `radio_emit.h`
  (HIDL, Android 8-13) and `native/radiohal-aidl/radio_aidl_service.c` (AIDL, Android 14+): the service runs once per slot; started with the
  argument `2` it registers the `slot2` instances, reads `/vendor/etc/aemu-radio2.conf` and talks on `/dev/socket/aemu-radio2`; the radio config
  service (first instance only) reports two slots / modems when the first file says `slots=2` (second card in `sim2=`, `iccid2=`, `ef_iccid2=`).
  `native/radiohal-aidl/tests`: a two-slot scenario (`up2.conf`, `SLOTS=2`). `radio-hal` assets rebuilt (both HIDL file names now carry the same
  program). `TreeFixer.kt`: the radio declarations list `slot2`, a second init service `aemu-radio2`, `aemu-radio2.conf`. `Stubs.kt` (`RilStub`): a HAL
  socket and a `halConfig` per slot. `GuestVm.kt`: the second modem is created on Android 4.4 and newer, and the telephony properties carry
  the real slot count (2) instead of 1 on Android 10+.

## 2026-12-08: zygote exit 137 on MediaTek firmware (NativeCheck "not mtk"), dpfd log flood

- `SocProfile.kt` (`firmwareChipId`), `SocPresetTable.kt` (new MT6589 row), `TreeFixer.kt`: a VM whose SoC setting is on its default now reports the
  MediaTek chip a MediaTek firmware is built for (from `ro.mediatek.platform` / `ro.board.platform` and the `*.mtNNNN.so` HAL names) instead of the phone's
  own chip. MediaTek's `NativeCheck.checkMtk` threw "error - not mtk", the settings provider did not start, system_server died and zygote exited with 137
  (BLU Life One, MT6589). A chip chosen in the VM settings (a preset or the custom chip) is always used as it is.
- `SettingsSheet.kt`, `SocProfile.kt`, `GuestImage.kt`, `strings` (all locales): the SoC setting's "Host" entry is now called "Default" and stores the blank default;
  an older stored "host" is read as Default. Default is what the firmware needs (see above), else the phone's own chip. The phone's own chip can no longer be forced on a MediaTek firmware.
- `InitPlan.kt`: `dpfd` (MediaTek display-processor daemon) is skipped like `mdpd`: it retried a missing MDP ioctl with no pause (1.1 million log lines, 176 MB of dev/log/main).
- Not built with Gradle and not run on a device or in qemu.

## 2026-12-08: zygote crash on 1.x/2.x guests with Bluetooth off

`GuestVm.startService` now gives the zygote of the qemu engines `DBUS_FATAL_WARNINGS=0` (as `DHD_ENV_DBUS_FATAL_WARNINGS`). The
framework's own Bluetooth service has no D-Bus daemon to reach; libdbus' failed check called `abort()` in system_server and zygote
exited with 137. Bluetooth stays an optional VM setting (off by default). Not built with Gradle and not run on a device.

## 2026-12-08: Project Treble / system-as-root spoofing, binder descriptor fix

- `TrebleSpoof.kt` (new), `GuestImage.kt`, `GuestVm.kt`, `TreeFixer.kt`, `SettingsSheet.kt`, `strings`: two optional VM settings for Android 8.1+ images.
- `native/guest64/26..37/bclient.c`: a closed binder descriptor is removed from the runner's table. The `libaemu64_*.so` binaries need rebuilding.
- **2026-12-12**: MediaTek 5.x/6.0 mediaserver crash (Fly FS408): added the `AEMU_MTK_TAIL` build of
  `native/audiohal/audio_hal.c` (`audio.primary.aosp-mtk.so`, built with `build-zig.sh`) and its selection in
  `TreeFixer.kt`.
- **2026-12-12**: `TreeFixer.kt`: software GL is linked as `libGLES.so` on ARM 5.x/6.0 with the Phone GPU off; the graphics
  allocator stays declared when MediaTek's `merged_hal_service` serves it.

## 2026-12-13: Firefox OS (B2G) firmware import and boot

- `core/FirefoxOs.kt` (new): recognises a Gonk Firefox OS tree (`system/b2g/b2g` with `libxul.so` or `application.ini`), names it from the Gecko
  milestone in `platform.ini` ("Firefox OS 1.1"), and supplies the start of Gecko (`/system/bin/b2g.sh`, or the same environment inline) and `mediaserver`.
- `GuestVm.kt`: `firefoxOs`; `nativeBoot` is also true for a framework-less Firefox OS tree, and `doMmi` starts Gecko through it: no factory-mode
  properties, the normal touch mode, `mediaserver` first, Gecko started again (up to 3 times) when it exits. `doBoot` refuses a tree without
  `framework.jar`, so this tree could not be started before.
- `Analyzer.kt`: skin "Firefox OS <release>" ahead of the form-factor and vendor rules, a 320x480 / 160 dpi default screen, profile version 27 (images
  imported earlier are re-analysed once).
- `NavControls.kt`, `VmActivity.kt`: Home, Back, volume and power as the default buttons of a Firefox OS image.
- `FirefoxOsTest.kt` (new), `docs/firefox-os.md` (new), `docs/import-format-support.md`, `README.md`.
- Not built with Gradle and not run on a device or in qemu. The logic of `FirefoxOs.kt` and its test were compiled and run on a JVM against the extracted ZTE Open V1.1.0B01 system tree.

## 2026-12-13 — Host hardware codecs (AEmulator Plus)
Added `native/codechal/` (hardware codec passthrough: `omx_abi.h`, `codec_core.h`, the OpenMAX vendor plugin `omx_plugin.c`, a Zig build script, host tests with a fake host bridge and an OMX client, an ABI comparison against the Android headers),
`CodecEmu.kt`, `CodecProtocol.kt`, `CodecFrames.kt`, `CodecBridge.kt`, `docs/emulated-codec.md`, tests `CodecProtocolTest.kt`, `CodecFramesTest.kt`, `CodecEmuTest.kt`, the assets `engines/common*/libstagefrighthw.aemu_host*.so`;
modified `GuestImage.kt`, `GuestVm.kt`, `TreeFixer.kt`, `MediaCodecsPolicy.kt`, `SettingsSheet.kt`, `res/values*/strings.xml`, `README.md`.
`omx_abi.h` declares the layouts of OpenMAX IL 1.1.2 (Khronos) as Android 8.1 and 16 use them (`frameworks/native` `media_plugin/media/openmax`, `media/hardware/HardwareAPI.h`, Apache-2.0 / Khronos licence): only values, struct layouts and the plugin base class's virtual
method order are taken from them, and `tests/abi_real.c` and `abi_mine.c` (`run.sh`, `abi_cross.sh`) check every one against the real headers. The plugin contract follows `frameworks/av` `OMXStore` / `OMXMaster` (Apache-2.0). GPL-3.0. Not run on a booted guest, see `docs/emulated-codec.md`.

## 2026-12-14: zygote 137 on an Android 8.1 Samsung firmware (native arm64 engine): the ANR dump of system_server

- Log of SM-G610M (Android 8.1, 32-bit firmware under qemu-arm): `Zygote: Process <system_server> exited cleanly (1)`, so system_server
  ended by itself (status 1), not by a signal; zygote's own SIGKILL after that is the "137". Just before: system_server dumping itself
  (`libdebuggerd_client: started dumping process`), `libbacktrace: Timed out waiting for signal handler to get ucontext data`,
  `libc: attempted to use currently-in-use fallback allocator`, `libc: recursed signal handler call, exiting`. The mechanism is read from
  that log, not proven; the slowness that causes the ANR in the first place (system_server's main thread in `TelecomService.onBind` for
  20+ s) is not explained.
- `native/xattrshim/xattr_shim.c`: `tgkill(…, 33)` (libbacktrace's thread signal) fails at once with EINVAL, every other call goes to the
  kernel. `libaemushim.so` has the same guard, but the native arm64 engine preloads only `libaemuxattr.so` into a 32-bit-only firmware
  (`libaemushim.so: missing in the guest tree` in the diag), so the guard was absent here.
- `native/xattrshim/build-zig.sh` (new, same recipe as `native/guestshim/build-zig.sh`); `assets/engines/common/libaemuxattr.so` rebuilt with
  it (TreeFixer installs the new file into the guest tree at the next start).
- `core/DumpDeathPolicy.kt` (new) and `GuestVm.kt`: the "SIGKILL (cause not established)" failure names this chain when the log shows it.
  More specific causes assigned after it still win. `DumpDeathPolicyTest.kt` (new).
- Not built with Gradle and not run on a device. The rebuilt library was run under qemu-arm in a freestanding test (signal 33 returns
  EINVAL and the process survives; signal 0 and a bad tid reach the kernel; the same call without the guard kills the process).
  `DumpDeathPolicy` and its test were compiled and run on a JVM, including against the uploaded guest log (finds pid 31671).
  The shipped library was built with zig, not the NDK (its `__errno` import carries the `@LIBC` tag, like `libaemushim.so`).

## 2026-12-14: "Share > AEmulator Plus": save a file from another app into a VM's SD card folder

- `ui/ShareToVmActivity.kt` (new, exported, ACTION_SEND / ACTION_SEND_MULTIPLE of `*/*`, label "AEmulator Plus"): the share sheet entry. A dialog lists the
  VMs (name, brand + model, Android version, ID); tapping one opens the built-in folder chooser rooted at that VM's card folder on the phone
  (`<storage>/AEmulator/<name> (<id>)`, or the folder the VM's card was pointed at); "Save here" copies the shared files into the folder shown.
  The copy runs in that window (the right to read a shared content:// URI ends with it); a failure removes what was already written.
  A share with no file in it (plain text) gets a notice, nothing is saved.
- `core/SdcardShare.kt` (new, no Android types): the sender's file name is cleaned (never a path, no characters FAT refuses, at most 255 bytes
  with the extension kept), a taken name becomes "name (2).ext" (nothing is overwritten), the destination must be inside the card folder
  (links resolved), the bytes go to a temporary file first. Shares are refused when the URI is of this app's own `FileProvider` or a `file://`
  path inside the app's private data: another app could otherwise make this one copy files only it can read onto shared storage.
- `core/Sdcard.kt`: `resolve()`, the card folder of a VM that has not booted yet (after a boot: the folder the guest was given; before it: what
  `choose()` would pick, so the file is where the guest will look). `ui/VmFileBrowser.kt`: `FolderChooserDialog` is `internal` instead of private.
- `AndroidManifest.xml`, `res/values/strings_share_to_vm.xml` and `values-ru`: the other locales fall back to English until translated.
- `SdcardShareTest.kt` (new).
- Not built with Gradle and not run on a device: the activity (Compose) was checked against the signatures it calls only. `SdcardShare` and its
  13 tests were compiled and run on a JVM.

## 2026-12-16 — Host codecs: AV1, audio, an OMX service for Android 11+ (AEmulator Plus)
Added `native/codechal/omx_service.c`, `build-service-zig.sh`, `tests/service_fake.c`, `tests/service_test.sh`, `app/.../core/CodecAudio.kt`, the tests `CodecAudioTest.kt`, `CodecServiceTest.kt`, the assets `engines/codec-omx/` and `engines/codec-omx-x86_64/`;
modified `omx_plugin.c`, `omx_abi.h`, `tests/plugin_test.c`, `tests/abi_*`, `CodecEmu.kt`, `CodecProtocol.kt`, `CodecBridge.kt`, `TreeFixer.kt`, `res/values/strings.xml`, `docs/emulated-codec.md`, `README.md`, and the four `libstagefrighthw.aemu_host*.so`.
AV1 and AAC / MP3 / FLAC / Opus (decoders; AAC and FLAC also encoders) through the same plugin and bridge; an OMX service for guests of Android 11+ without one, which takes the framework's `Omx` and `OmxStore` from the guest's own libraries by mangled name
(the engine's Android 8.1 launcher cannot link there). OpenMAX audio layouts and values come from `frameworks/native` `media_plugin/media/openmax` (Apache-2.0 / Khronos licence), compared with the real headers of Android 8.1, 14, 15 and 16 by `tests/abi_*`;
the service follows `frameworks/av` `services/mediacodec/main_codecservice.cpp` and `media/libstagefright/omx` (Apache-2.0). GPL-3.0. Not run on a booted guest.

## 2026-12-16: Editable on-screen gamepad controls (profiles, bindings, per-game choice, import / export)

The fixed floating pad of the generic Gamepad input method is replaced by full-screen on-screen controls with an editor.

- `core/PadLayout.kt` (new, no Android types except `org.json`): profile / element / binding model, sanitising of every field, JSON file format
  (`aemu-pad-profile`, version 1). `core/PadActions.kt` (new): reference-counted press / release of bindings (two elements on one target share it),
  D-pad and stick geometry. `core/PadLayoutStore.kt` (new): profile library plus the profile each machine uses, one JSON file in `filesDir`.
  `core/PadChoices.kt` (new): names of the gamepad buttons and keyboard keys offered.
- `core/InputService.kt`: `virtualTouch()` / `virtualTouchRelease()`; fingers held by a "touch" binding are added to the real ones in `touch()`.
- `ui/PadControls.kt` (new): overlay and editor (add / move / resize / remove / duplicate buttons, D-pad, sticks; per-element and per-profile opacity;
  gamepad / D-pad / trigger / keyboard / screen-point / none bindings; profile menu: new, duplicate, rename, delete, import, export).
  `ui/VmActivity.kt` hosts it and the file pickers; `ui/GuestScreen.kt` `guestPoint()`; `ui/VirtualInputUi.kt` loses the old fixed `GamepadWindow`.
- Strings in `res/values/pad_editor.xml` (English only; other locales fall back to it); `vi_gamepad_sub` reworded in English.
- The built-in layout is never changed: editing it makes a copy. Profiles are shared by the machines that pick them; duplicate one for a machine of its own.
- Not built with Gradle and not run on a device. The model, JSON, binding engine and store (`PadLayoutTest.kt`, 31 tests) were compiled and run on a
  stand-alone kotlinc with a small `org.json` / JUnit stand-in. The Compose code in `PadControls.kt` and the activity edits were only read through and
  checked for syntax, not type-checked against Compose.

## 2026-12-16: firmware GPS driver no longer put back when Emulated GPS is off

- `core/TreeFixer.kt` `removeGnssLegacy()` moved every parked `gps.*.so` back, including the ones `sanitize()` had set aside at import. On a Samsung
  GT-S7568 (`gps.sc8810.so`) system_server then crashed with SIGSEGV in thread LocationManager right after boot completion.
- `core/GpsEmu.kt` `settleFirmwareModules()` (new) keeps them aside and sets aside again the ones an earlier build restored.
- `GpsFirmwareModulesTest.kt` (new, 5 tests) compiled and run on a stand-alone kotlinc with small stand-ins. Not built with Gradle, not run on a device.

## 2026-12-16: no sound on firmware with only a board audio policy module

- `sanitize()` sets `audio_policy.<board>.so` aside expecting a default module. Samsung SM-G130H 4.4.2 has only `audio_policy.scx15.so`, so
  AudioPolicyService had no module: no output, `AudioTrack: Could not get audio output`.
- `core/BoardAudioPolicy.kt` (new), called from `TreeFixer.fixup()` up to API 19, installs the parked module as `audio_policy.default.so` when none exists.
- `BoardAudioPolicyTest.kt` (new, 5 tests) compiled and run on a stand-alone kotlinc with small stand-ins. Not built with Gradle, not run on a device.

## 2026-12-20: Android 9 Huawei (tug3eb): audio policy configuration never loaded

- audioserver reads audio_policy_configuration.xml only from `/odm/etc/audio`, `/vendor/etc/audio` and `odm/etc` (log: "Could not parse ... document", three times); the firmware's file is in `/vendor/etc`. The policy ran on built-in defaults: "APM::VolumeCurve: missing device_category 3/5 for stream N".
- `core/AudioPolicyXmlDir.kt` (new), called from `TreeFixer.fixup()` for API 26+, copies the firmware's file and its `xi:include` files into `vendor/etc/audio` when none of the searched directories has one. The originals stay.
- `AudioPolicyXmlDirTest.kt` (new, 4 tests). Not built with Gradle, not run on a device.
- Same boot, `media.audio_policy` still never published (audioserver main thread in nanosleep, after the policy manager and its modules are up). The firmware's `vendor/etc/audio_effects.xml` (5832 bytes) had been replaced by an empty list (321 bytes): `engineAudioEffects()` looked for effect libraries in `lib64/soundfx` only and this 32-bit tree has them in `vendor/lib/soundfx`. It now also looks in the 32-bit directories of a pure 32-bit tree and puts the parked firmware list back when every library it names is there. Not run on a device; the cause of the stall is not confirmed.

## 2026-12-16: Android 1.x GL apps killed "for memory" (Fruit Ninja on 1.6)

- `libEGL` of 1.x loaded the firmware's `libhgl.so` beside the bridge; its `requestGPU` made SurfaceFlinger serve the app's surfaces from PMEM, which
  the stand-in device files cannot map. `core/LegacyHardwareGl.kt` (new), called from `TreeFixer.eglConfig()`, sets the driver aside.
- `LegacyHardwareGlTest.kt` compiled and run on a stand-alone kotlinc with small stand-ins. Not built with Gradle, not run on a device.

## 2026-12-16: Firefox OS radio (SIM status, incoming calls and messages, signal)

- `core/GeckoModem.kt` (new): the modem of a Firefox OS guest, the RIL socket protocol of Android 4.x as Gecko's `ril_worker.js` uses it: radio power,
  SIM card (ready / absent / PIN / PUK, live), registration, operator, signal, calls (incoming, outgoing, waiting, conference), short messages
  (`SmsPdu`: GSM 7-bit, UCS-2, concatenated) in both directions, USSD, network selection, the data call. `GeckoQuirks` reads the `ro.moz.ril.*` switches
  of the firmware's `build.prop`. Reuses `LegacySimIo` and `SimCards` for the SIM files. No Android classes.
- `core/GeckoRilStub.kt` (new): serves the modem on `/dev/socket/rilproxy`.
- `GuestVm.kt`: `startGeckoRadio` before Gecko starts (only with the Radio setting on), `ro.moz.ril.numclients=1` for a dual-SIM Gecko, `ringCall`,
  `hangUpCall`, `receiveSms`, `setReportedNetworkType` for Firefox OS, teardown step.
- `ui/VmActivity.kt`, `res/values/strings_firefox_radio.xml` (new): *Radio and SIM card* dialog (SIM state, signal, network type), *Caller hangs up*,
  messages and calls routed to the Firefox OS modem. Other locales fall back to English until translated.
- `GeckoModemTest.kt` (new, 22 tests), `tools/gecko-ril-check/` (new): runs the firmware's own `ril_worker.js` against the modem.
- `docs/firefox-os.md`, `README.md`.
- Not built with Gradle and not run on a device. `GeckoModem`, `GeckoQuirks` and `SmsPdu` and the 22 tests were compiled and run on a JVM, and the modem was
  run against the unmodified RIL workers of the ZTE Open, Nexus S and Spice Mi-FX1 firmwares (see `docs/firefox-os.md`). The Compose dialog and the `GuestVm`
  wiring were checked against the signatures they call only.

## 2026-12-17: Settings crashing on Dalvik guests (aemu-wifi segfault)

`WifiStub.watch()` called `getClass()` on an `IBinder` in a log line. javac emitted `invoke-interface IBinder.getClass`: Dalvik threw
NoSuchMethodError the first time and segfaulted the second, "wifi" died, and every `WifiManager` user crashed with a
NullPointerException (Android 4.2.2 TouchWiz: Settings, Dropbox, AllShare). The call is removed and `aemu-wifi.jar` rebuilt.

## 2026-12-18: adb shell runs as root (uid 0)

`AdbServer` started every `shell:` / `exec:` command with the guest identity 2000 (shell), so `id` printed `uid=2000(shell)` and
commands that need root were refused. They now start as uid/gid 0 (`GuestRunner.shellEnv(root = true)`). `adb unroot` switches
back to 2000 and `adb root` to 0 again, for the running VM. The in-app terminal is unchanged. This is the guest's emulated
credentials only: the phone's kernel still sees the app's own uid.

## 2026-12-19: zygote exiting on Android 8/9 (system_server ArrayIndexOutOfBoundsException in LocalDisplayAdapter)

- **2026-12-19**: `native/hwcomposer/hwcomposer.c`: the display's only config is now id 0 (`HWC_CONFIG_ID`), it was id 1. SurfaceFlinger of Android 8 and 9 passes the active
  config's HWC id to DisplayManager, which uses it as an index into the config array, so `updatePhysicalDisplayInfoLocked` threw `ArrayIndexOutOfBoundsException: length=1; index=1`,
  system_server died ("FATAL EXCEPTION IN SYSTEM PROCESS: android.display") and zygote exited with it, every boot. Rebuilt
  `app/src/main/assets/engines/n64-{28,30,31,33,34}/arm32/vendor#lib#hw#hwcomposer.default.so` with `native/hwcomposer/build-zig.sh`; the unpatched source rebuilds to the shipped file byte for
  byte, so only this change differs. `native/x86_64/tests/hwc-host-smoke.c` asks for config 0. Not run in a guest; the x86-64 and 64-bit hwc builds were not rebuilt.

## 2026-12-19: no primary audio module and a video-telephony HAL that never appears (32-bit MediaTek Android 9 firmware)

- **2026-12-19**: `TreeFixer.installPrimaryAudioHalOfPure32Treble()`: on a pure 32-bit Treble tree that has a board audio HAL implementation (`android.hardware.audio@4.0-impl-mediatek.so`) and no
  `audio.primary.*.so` in `/vendor/lib/hw`, `/odm/lib/hw` or `/system/vendor/lib/hw`, the engine's 32-bit null-sink module (`engines/common/audio32/audio.primary.default.so`) is put into `/vendor/lib/hw`.
  `sanitize()` had set the board's modules aside and the only stand-in left was in `/system/lib/hw`, which a vendor process does not search: `DevicesFactoryHAL: loadAudioInterface couldn't load audio hw module
  audio.primary (No such file or directory)`, `Failed to open primary output`, `AudioPolicyService not published, waiting...`. The output is silent. A firmware's own module is never replaced.
- **2026-12-19**: `TreeFixer.parkVideoTelephonyWithoutImpl()`: `vendor.mediatek.hardware.videotelephony@1.0-impl.so` is set aside at import (it is not an `android.hardware` implementation, so `isHidlImpl()` does not keep it),
  so `vtservice_hidl` served nothing while the manifest declared `IVideoTelephony` and `vtservice` waited for it every second (`Waited one second for ...IVideoTelephony/default`). Without the implementation, both programs and their
  `init.vtservice.rc` go to `system/.aemu-parked` and `dropHalsWithoutService()` drops the declaration (`vtDead`). Not compiled or run: no Android toolchain here.

## 2026-12-19: Ubuntu Touch (Halium) images recognised and imported

- `core/UbuntuTouch.kt` (new): recognises an Ubuntu Touch root file system (as the tree root or as `system/`), names it `Ubuntu Touch <release>`, reads the
  UBports channel, the nested Android container image, Halium's initramfs and the kernel's `systempart=`. No Android classes.
- `importer/Importer.kt`: accepts such a tree, logs a Halium initramfs. `importer/Analyzer.kt`: name, 540x1170 / 200 dpi defaults, placeholder `build.prop`, no
  false missing-part warnings, `VERSION` 28. `core/GuestImage.kt`: `displayVersion`. `core/GuestVm.kt`: `doUbuntuTouch` stops the start with a clear message.
- `res/values/strings_ubuntutouch.xml` (new, English only), `UbuntuTouchTest.kt` (new, 10 tests), `docs/ubuntu-touch.md`, `README.md`.
- First-stage boot for armhf (16.04) images (`UbuntuTouch.hoistRootfs`, `relinkAbsoluteSymlinks`, `installGraphics`, `env`, `GuestVm.doUbuntuTouch`,
  `tools/ubuntu-touch-pc-demo.sh`): a Qt session on Ubuntu Touch's toolkit through the CastOS GL bridge, **run on a PC** with the Fairphone 2 rootfs;
  `GuestVm` was not compiled or run. No Unity8 / Mir / systemd. See `docs/ubuntu-touch.md`. Not built with Gradle.
- Second stage (Unity8 on Mir), same day: `UbuntuTouch.kt` (`hasUnity8`, `mirPlatformLibs`, `installContainerHals`, `disableSensorsPlugin`, `prepareUnity8Dirs`, `unity8Env`,
  `unity8Services`), `core/UbuntuTouchContainer.kt` (new: unpacks the Android container with `Ext4Reader`), `GuestVm.prepareUbuntuTouchContainer` and the second-stage
  branch of `doUbuntuTouch`, `native/ubuntutouch/` (new: `gralloc_ut.c`, `build-zig.sh`), `assets/engines/ubuntutouch/gralloc.default.so` (built from it),
  `tools/ubuntu-touch-unity8-pc-demo.sh`, 6 more tests. Run on a PC with the Fairphone 2 image; **`GuestVm` and the asset use were not compiled or run**.


## 2026-12-20: Honor 9 (hi3660, EMUI 9): zygote 137 from a null DisplayPowerController

- Chain: the engine's Android 9 vendor manifest left out the Huawei display HALs, so hwservicemanager answered "Cannot find entry" and DisplayEngineService had "binder is null"; `HwEyeProtectionSplineImpl.getLcdPanelName()` threw an NPE, the DisplayPowerController constructor failed ("BOOT FAILURE making Power Manager Service ready"), and WindowManager's first brightness call killed system_server; zygote then exited with 137.
- `TreeFixer.FRAMEWORK_CLIENT_HAL_DECLARATIONS`: hwdisplay.displayengine@1.1, hwdisplay@1.0 and light@2.0 declared (only when their service program is in the tree).
- `InitPlan.displayEngineFallback` (new): starts `/system/bin/displayengineserver` when it is in the tree and nothing planned runs it.
- `DisplayEngineFallbackTest.kt` (new, 4 tests) compiled and run on a stand-alone kotlinc with stand-ins. Not built with Gradle, not run on a device. No firmware file is edited.

## 2026-12-20: Honor 9 (hi3660, EMUI 9): zygote 137 again, now from the panel query of the display-engine HAL

- Log of the run after the HAL declarations fix (displayengineserver and both display HALs now start and register): `HISIFB_DISPLAY_ENGINE_INIT` / `HISIFB_DISPLAY_ENGINE_PARAM_GET` on `/dev/graphics/fb0` returned -1 (fb0 is a plain file: ENOTTY), so `getPanelInfo failed!`, `Cannot find processor of feature(id:11)`, `getLcdPanelName() getEffect failed! ret=-1`, `HwEyeProtectionSplineImpl.getLcdPanelName()` NPE on `trim()`, `BOOT FAILURE making Power Manager Service ready`, DisplayPowerController null, and the first brightness call from WindowManager killed system_server (zygote: 137).
- `native/guest64/<tag>/run64.c`, all 16 levels (21-27, 28, 29, 30, 31, 33-37): `hisifb_ioctl_fix()` answers an ioctl that the kernel refused with ENOTTY, only in a program of `vendor.huawei.hardware.hwdisplay*` and only on `/dev/graphics/fb0`, with success and an all-zero answer (empty panel name). No firmware file is edited. The driver's request numbers and structures are not known here, so the answer is generic. Same code in every level (EMUI 8 / 9 / 10 boards ask the same questions).
- `app/src/main/jniLibs/arm64-v8a/libaemu64_<tag>.so` rebuilt with `sh native/guest64/build-zig.sh <tag>` (zig 0.17.1, `pip install ziglang`). Before the change, the same command rebuilt all 16 shipped files byte for byte, so the new files differ from the old ones only by this change. Helper tested in isolation with stand-ins (4 cases). Not run on a device.
- Follow-up, same day: the second log (after the first change was built) still had `ioctl(HISIFB_DISPLAY_ENGINE_*) return -1` and the same boot failure, so the first version either was not in the build or never saw the request. `hisifb_ioctl_pre()` now runs first in the ioctl case (before ashmem / input / binder), answers any refusal by the kernel (not only ENOTTY) on fb0 for the `hardware.hwdisplay*` programs, and says so: "aemu64: display HAL fb0 ioctl hook on in <exe>" at the first ioctl of such a program, and "aemu64: fb0 ioctl 0x<cmd> refused (-<errno>), answered 0" for the first 16 answers (stderr and `dev/aemu_crash.log`). No such line in the next log = the runner in the build is the old one, or the HAL is not run by libaemu64.

## 2026-12-20: Meizu M6T (MT6750, Flyme 7 / Android 7.0): zygote 137, audioserver SIGSEGV, telephony restarting

- `core/MeizuProps.kt`, `GuestVm.kt`: Flyme's `DisplayPowerController.initMultiColorDeviceBrightnessConfig()` looks `ro.meizu.tptype` up in a map (`W`, `B`, `Blue`, `Gold`) and unboxes the result; the property is set by a vendor init script that does not run here, so the constructor threw a `NullPointerException`, the display power controller stayed null and the first wake lock killed system_server (zygote exit 137). A Meizu / Flyme tree without a valid value now gets `ro.meizu.tptype=W`. `ro.meizu.tpid` is not set (an empty value takes the normal brightness path). Not run on a device.
- `TreeFixer.kt`: the MediaTek audio HAL with the vendor-slot tail (`audio.primary.aosp-mtk.so`) was installed for API 21..23 only; API 24 / 25 got the plain AOSP-layout HAL. MediaTek's AudioFlinger of Nougat reads vendor slots past `audio_hw_device` ("GetAudioData dev->GetAudioData is null", then `audioserver` SIGSEGV code 139 in a Binder thread, fault address 0 or an odd junk pointer, `createTrack error: Broken pipe`). The range is now `MTK_VENDOR_SLOT_API` (21..25). The version-word patch of `AudioHalAbi` has no site in the `aosp-mtk` build (checked), so that HAL keeps version 2.0 as for 21..23. Not run on a device.
- `Stubs.kt`: on a MediaTek firmware the filler answer to an unknown RIL request has eight elements (it was four) and `DEVICE_IDENTITY` has eight strings (the first four as before). `com.android.phone` died on every connect with `ArrayIndexOutOfBoundsException: length=4; index=4` in `com.mediatek.phone.PhoneInterfaceManagerEx$DeviceIdQueryHandler.handleMessage` (line 3229), and after five restarts in a minute the modem fell back to "radio unavailable". Which request that handler reads is NOT known: TeleService's dex was not in the logs, so this is a guess from the exception (an answer one element too short); the unhandled MediaTek requests 2068 and 2153 are the other candidates. Not run on a device.

## 2026-12-20: importer extraction: decode and write overlap

- `importer/PipelinedCopy.kt` (new), `importer/Importer.kt` (`writeFile`, `spill`, `copyReporting`, `extractSevenZ`, `extractRarNative`): the big extraction copies alternated "read (decode) one 1 MB block, write one 1 MB block" on one thread, so the CPU idled during every flash write and the flash during every decode (time ~ decode + write). The reads of an entry now run on a helper thread, up to two blocks ahead of the writes (time ~ max(decode, write)). Writes, byte counters, progress, free-space checks and cancel stay on the importer's thread; an entry under 2 MB never starts a helper; errors from either side reach the caller as the same exception, and the helper has left the source before the call returns. `app/src/test/java/app/aemu/importer/PipelinedCopyTest.kt` covers integrity, error propagation, cancel and the overlap itself.

## 2026-12-20: native scans for the layout recorder and boot images

- `native/archive/src/arc_scan.c` (new), `src/arc_jni.c`, `include/aemuarc.h`, `sources.sh`, `tests/test_scan.c`, `tests/run.sh`, `README.md`; `archive/Scan.java` (new), `archive/NativeArc.java`; `core/SystemLayout.kt` (`Capture.finish`), `importer/BootImage.kt` (`fromZImage`, `fromAppendedRamdisk`, `findCpio`, `findBannerInCompressed`); tests `ScanTest.kt`. The all-zero test of every block that is not file data (a whole image's worth, per byte in Kotlin) is one native pass per megabyte, and the byte-by-byte scans for the start of a compressed kernel / ramdisk / cpio in a boot image run in libaemuarc. Java loops with identical results stay as the fallback. `jniLibs/arm64-v8a/libaemuarc.so` rebuilt with `build.sh android` (zig 0.17.1).

## 2026-12-21: LG L20 D100 (MT6572, KDZ with a MediaTek TOT): "no system, boot or recovery found"

- `importer/tools/FirmwareToolset.java` (`Lg.extractTot`; new `Lg.readSisi`, `fillNamesSisi`, `mtkName`), test `importer/tools/LgMtkTotTest.java`: the `.bin` inside the encrypted KDZ of LG's MediaTek phones (LGD100AT-00-V10d, next to `LGUP_MT6572.dll`) is a 0xAA55DD44 TOT whose chunks have no name at any of the offsets `fillNames44dd` reads, so every chunk was written as `part_N.img` and nothing was recognised as system, boot or recovery. The names are in a table of `SISI` records at 0x80000 (0x140 bytes each: file name at +0x10, MediaTek partition name at +0x100, u64 start at +0x120 where 0 means "right after the previous partition", u64 size at +0x128) and the 16-byte chunk entries at 0x2010 are eMMC addresses, so a chunk is named after the partition whose range holds its address (ANDROID is system, BOOTIMG boot, RECOVERY recovery). The image is also sized from the table: the system ext4 counts 384000 blocks of 4096 bytes and a file cut at the last chunk (about 94 % of that) would not mount. A TOT without a SISI table takes the name-table code as before.

## 2026-12-19: CastOS (Chromecast firmware): import, boot to the Cast UI, a Cast menu (AEmulator Plus)

Added `app/.../core/CastOs.kt`, `CastSender.kt`, `CastSession.kt`, `CastConfigServer.kt`, `LocalMediaServer.kt`, `ui/CastManagerDialog.kt`, `res/values/strings_cast.xml`, `native/castos/` (`castfb.c`, `castnet.c`, `castshm.c`, `castamp.c`, `caststubs.c`, `gen_stubs.py`, `bootanim.c`, `stb_image.h`, `build-zig.sh`), `native/glbridge/castgl.c`, `castwin.h`, `castfbdev.h`, `build-castos-zig.sh`, the assets `engines/castos/`, `tests/castos/`, `docs/castos.md`;
modified `core/GuestVm.kt` (`doCastOs`), `GuestImage.kt`, `GuestPreload.kt`, `importer/Analyzer.kt`, `importer/Importer.kt`, `ui/VmActivity.kt`, `native/glbridge/guest.c` (`AEMU_GLIBC`), `res/values/strings_messages.xml`.
First-generation Chromecast firmware (CastOS 1.16 EurekaROM, 1.30 stock): glibc userland from the boot ramdisk, the GL bridge built for glibc as the guest's libEGL / libGLESv2, preloaded stand-ins for the Marvell / Vivante calls (generated from the import tables by `gen_stubs.py`),
an own player for the image's boot animation where the vendor one needs the SoC's AMP server, the receiver's app whitelist served from the image, and a CASTV2 sender with a file server for the Cast menu. Run under desktop qemu-arm with both firmware trees and in the app from the logs sent; the multi-process mode and casting on 1.30 are not verified.
`native/castos/stb_image.h` is stb_image v2.34 by Sean Barrett (nothings.org/stb), public domain / MIT. GPL-3.0.

## 2026-12-21: Meizu M6T (Flyme 7.0 / Android 7.0): netd waits for ever on a sock_diag request

- `native/guest64/{24,25}/run64.c`: netd's `SockDiag` writes its requests with `writev()`, which was not trapped, so on the socket pair that stands for the netlink socket nothing answered; netd waited in `recvmsg` and system_server's main thread with it. `writev` is now trapped and answered on emulated netlink sockets (passed through on all others), and `sendmsg` answers all pieces of a message, not only the first. Same handling as in the runners of 26 and later, with the buffer on the stack. A request longer than 2048 bytes still gets no answer.
- Rebuilt `app/src/main/jniLibs/arm64-v8a/libaemu64_{24,25}.so` with `build-zig.sh`: 24 with zig 0.13.0, 25 with zig 0.17.1 (the versions that rebuild the previous files byte for byte). Tested under qemu-aarch64 with the filter program and SIGSYS handler of each `run64.c` (the filter interpreted by the test, as qemu-user has no seccomp). Not run on a device.

## libqemu_a32jit.so (2026-12-21)

QEMU 8.2.7 (GPL-2.0) with the a32jit CPU core, statically linked with glib 2.80.0 (LGPL-2.1+), PCRE2 10.42 (BSD), zlib 1.3.1 and
glibc 2.39 (LGPL-2.1+). Source changes and the build script: `native/qemu_a32jit/`.

## PMEM stand-ins answer PMEM ioctls (2026-12-22)

- New `native/qemu_kk_new_aemuplus/src/guest_pmem.{c,h}` and `patches/0115-guest-pmem-ioctls.patch`; rebuilt `libqemu_aemuplus_arm.so`.
  `libqemu_aemuplus_x86.so` was not rebuilt.
- Tested with a 32-bit ARM ioctl / mmap program under qemu-aarch64. Not run with a firmware or on a device.

## 2026-12-17: the `faccessat` fallback of the native engine (Samsung Android 16, upstream issue #250)

Upstream issue #250 (Samsung SM-A266B, One UI 8.5, Android 16): `libeffectsconfig` looks for `audio_effects.xml` with
`access(path, R_OK)`, the runner translates the guest's path into the image root on the host, where the phone's kernel
answers the probe with `EACCES` / `ENOENT` although `openat()` serves the file. `audioserver` aborts ("Failed to load XML
effect configuration"), `system_server` is watchdog-killed and zygote restarts in a loop.

- **The fix is already in this tree, in every runner.** `native/guest64/<api>/run64.c` (all sixteen releases, 21 to 37)
  answers a read / execute probe that failed with `EACCES` or `ENOENT` under the image root by opening the file
  (`access_by_open()`), and keeps the kernel's error for a file the image does not have, for a write probe and for an
  execute probe of a file without an execute bit. The rule, the two helpers (`access_by_open`, `maps_root_at`, plus
  `xok_by_mode` on 17) and the syscall numbers are byte for byte the same in every profile.
- **The shipped binaries carry it.** All sixteen `app/src/main/jniLibs/arm64-v8a/libaemu64_<api>.so` were rebuilt from the
  source of this tree with `sh native/guest64/build-zig.sh <api>` and came out byte for byte identical to the committed
  ones (`sha256`), so the runner that runs on the phone is the runner that was read. No rebuild was needed.
- **`native/guest64/tests/faccessat_test.{c,sh}` (new).** A host test (x86-64, real files) of the fallback: the helpers and
  the decision are cut out of `run64.c` itself, so the test follows the source. It answers with `EACCES` and with `ENOENT`
  (the case of #250), keeps the kernel's error for a file the image does not have, for a write probe and for an execute
  probe of a file without an execute bit, and leaves a path outside the image root to the kernel. It fails on a runner
  whose fallback does not answer the `ENOENT` probe, which was checked by reverting the decision in a copy of the tree.
- Checked: the test passes for all sixteen releases, `sh native/guest64/tests/vmount_test.sh 37` still passes, and
  `native/guest64/tests/kfeat_test.c` still compiles with zig. Not run on a device: the Android 16 image of #250 was not
  booted here, so the fix itself is taken from the upstream source and not measured on the firmware.

## 2026-12-21: Ubuntu Touch touch input

- `native/hwc1fb/hwc1fb.c`, `build-zig.sh`: optional build (`AEMU_UT_HOTPLUG`) that sends display hotplugs after start; new binary
  `assets/engines/ubuntutouch/hwcomposer.default.so`. `engines/kk/hwcomposer.default.so` is unchanged.
- `native/ubuntutouch/evdevid.c`, `build-evdevid.sh` (new), `assets/engines/ubuntutouch/evdevid.so`: touch preload for the guest.
- `core/UbuntuTouch.kt`: `prepareTouchInput`, `installTouchShim`. `core/GuestVm.kt`: `doUbuntuTouch` sets up touch and starts the input server.
- `UbuntuTouchTest.kt`: 2 tests. `native/ubuntutouch/pc/utinput.c`, `tools/ut_tap.py`: PC test helpers.

## 2026-12-22: Ubuntu Touch app windows

- `native/glbridge/guest.c`: app processes can keep their own window; blank buffer format and `libhardware.so.2` handled (glibc build only).
  `build-castos-zig.sh`: note on the second output, `assets/engines/ubuntutouch/libaemu_castgl.so` (new binary; Cast OS's is unchanged).
- `native/ubuntutouch/gralloc_ut.c`, `build-zig.sh`, `gralloc.default.so`: buffers shared between processes.
- `native/ubuntutouch/pc/utexec.c` (new): PC test helper.
- `core/UbuntuTouch.kt`, `core/GuestVm.kt`: `disableBatteryPanel`, `GL_ASSET`. `UbuntuTouchTest.kt`: 1 test.


## 2026-12-23: conference calls

- `core/CallBook.kt` (new): several calls at once with hold, swap, merge, private call and hang-up of one party.
- `core/Stubs.kt`: RIL requests 12-17 and 52 act on single calls; `ringConference`; Samsung 6.0 call list layout
  (call type, call domain, extras before voice privacy).
- `core/GuestVm.kt`, `ui/VmActivity.kt`, `res/values/strings.xml`: "Conference call" menu entry and dialog.

## 2026-12-24: boot failures on Android 8.1, 10 and 13 firmware

- `core/GuestRunner.kt`: Android 10 (N64) guests get `BootClasspathRepair.addImageJars` applied to BOOTCLASSPATH.
- `core/TreeFixer.kt`: engine vintf fragments no longer declare a HAL the firmware already declares.
- `core/GuestVm.kt`: the system is started again (twice at most) after the Android 8.x Settings generation tracker race.

## 2026-12-24: zygote 137 on Verizon SM-N930V, Android 6.0.1 (native arm64 engine): `set_sched_policy`

- From the firmware's `libart.so` and `libandroid_runtime.so`: the forked system_server calls `FatalError` right after
  "set_sched_policy(0, SP_DEFAULT) failed" (`libandroid_runtime.so` +0x109540). The log of the same boot has
  "add_tid_to_cgroup failed; fd=-1". Removing `dev/cpuset` (2026-12-23) did not stop it.
- `native/guest64/23/run64.c`: every `tasks` / `cgroup.procs` path under `/dev/cpuctl` and `/dev/cpuset` is `/dev/null`.
  `libaemu64_23.so` rebuilt with `build-zig.sh 23`. The firmware's `libcutils.so` was not examined.
- The path matcher was tested on the build host. Not run on a device; the APK was not built.
- Later the same day: the same `/dev/null` redirect in every `native/guest64/<tag>/run64.c` (21-37); all 16
  `libaemu64_<tag>.so` rebuilt (24 with ziglang 0.13.0, the others with 0.17.1, as each shipped library was built).
  The rebuilt 30, 31, 35, 36 and 37 also carry the 2026-12-23 `/dev/binder` descriptor change that was in their
  source but not in their shipped libraries. Not run on a device.
