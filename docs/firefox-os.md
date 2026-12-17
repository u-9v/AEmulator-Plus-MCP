# Firefox OS (B2G) firmware

AEmulator Plus imports and starts Firefox OS images: the ZTE Open (`ZTE_Open_MSM7627A_US_DEV_FFOS_V1.1.0B01`, Android 4.0.4 base,
Gecko 18.1) was the sample this was written against. Other Gonk builds of Firefox OS (Alcatel One Touch Fire, Geeksphone Keon/Peak,
LG Fireweb, the 1.x to 2.x builds of Mozilla's own reference devices) have the same layout.

## What a Firefox OS image is

Firefox OS ("B2G", the Gonk port) runs on an Android kernel and Android's native layer, but it has no Android framework: no
`app_process`, no zygote, no `framework.jar`, no `system_server`, no SurfaceFlinger. Its init starts the usual native daemons and then
one program, `/system/b2g/b2g` (Gecko), through `/system/bin/b2g.sh`. Gecko draws on the framebuffer itself and runs Gaia, the
web-app user interface. A vendor update is a CWM-style `update.zip` with a loose `system/` folder (`system/b2g/...`, `system/bin/...`),
`boot.img` and the radio/bootloader images, so it imports like any other CWM zip (including the zip-in-a-zip of the ZTE download).

## What the app does with it

- **Recognised** by `/system/b2g/b2g` next to `libxul.so` or `application.ini` (`core/FirefoxOs.kt`). The library entry says
  `Firefox OS <release>`, the release being read from the Gecko milestone in `system/b2g/platform.ini` (18.0 = 1.0, 18.1 = 1.1,
  26 = 1.2, 28 = 1.3, 30 = 1.4, 32 = 2.0, 34 = 2.1, 37 = 2.2, 44 = 2.5; any other milestone gives plain `Firefox OS`).
- **Starts at 320x480, 160 dpi**: the screen the platform was made for (Gaia 1.x lays out for it and for 480x800). Change it in the VM settings.
- **Boots through the framework-less path** (the one the ZTE factory-test builds use, `GuestVm.doMmi`), because the generic plan
  (servicemanager, SurfaceFlinger, zygote) has nothing to start: binderd and servicemanager, then `mediaserver` (Gecko's audio
  manager waits for AudioFlinger), then `/system/bin/b2g.sh`, which sets `LD_PRELOAD`, `LD_LIBRARY_PATH` and `GRE_HOME` and execs Gecko.
  fb0 and input come from the host. The VM is shown as running when Gecko has started. A Gecko that exits is started again, as init does,
  up to three times; after that the boot is reported as failed with the program's own log in the VM log.
- **Home, Back, volume and power** buttons are the default navigation strip (a Firefox OS phone has a Home key, not Back/Recents/Menu).
- The guest has no Android framework, so the features that live in it are off for this image, as for the factory-test builds: Wi-Fi,
  Bluetooth, GPS, NFC, camera, microphone, mouse/keyboard/gamepad input.

- **Two-page framebuffer** (`GUEST_FB_PAGES=2`). When EGL does not start, Gecko draws on fb0 itself and uses two screens of it
  whatever `yres_virtual` says. With a one-page fb0 the second buffer lies outside the mapping, and Gecko stayed on the boot logo.

## Not verified

This was written from the firmware and the importer/boot code, not run:

- The change was **not built with Gradle** and **not run on a phone or under the translator**. The new logic (`FirefoxOs.kt`, tested by
  `FirefoxOsTest`) was compiled and run on a JVM against the real ZTE Open tree (`Firefox OS 1.1`, start script `/system/bin/b2g.sh`);
  the edits to `GuestVm.kt`, `Analyzer.kt`, `NavControls.kt` and `VmActivity.kt` were only read through.
- **Graphics are the open question.** Gecko 18 tries EGL first and falls back on `/dev/graphics/fb0` (both strings are in its `libxul.so`).
  This path starts no GL server, so the first boot is expected to draw through fb0. If Gecko stops in its EGL start-up instead, the VM log
  (the `b2g` service log, and `run/strace.keep` for a system-call trace) shows where.
- Networking: nothing in the guest connects it to the host's network (Wi-Fi and the radio are Android-framework features here), so
  Gaia will report no connection.

## Screen size and home screen (2026-12-13, from a run on a phone)

- **Layout ran off the screen.** Gecko has no density property: it takes its DPI from the width/height in millimetres of fb0
  (`FBIOGET_VSCREENINFO`), and the translator's default is a 217 dpi panel whatever the VM's dpi. A 320x480 / 165 dpi VM
  (the real ZTE Open's panel) was therefore laid out at a larger pixel ratio and Gaia overflowed. `GuestVm` now passes
  `GUEST_FB_MM_W/H` computed from the density (`FirefoxOs.displayEnv`) and sets `ro.sf.lcd_density`.
- **Home screen never appeared.** The log shows Gecko forking a content process about every 40 ms and each one ending at once
  (`Channel error: cannot send/recv`, `waitpid ... errno:10`), so the home screen's `mozbrowser` frame never got its browser
  (`this.iframe.setVisible is not a function`). The root cause inside the child (fork + exec of `plugin-container` under the
  translator) was **not** found; without a run there is no strace of it. `FirefoxOs.pinPrefs` writes
  `dom.ipc.tabs.disabled=true` and `dom.ipc.processPrelaunch.enabled=false` into `/system/b2g/defaults/pref/user.js`, so every app
  runs in the main process. Create an empty `run/oop.keep` to leave the vendor settings alone and `run/strace.keep` to trace.
- The ZTE build's `system` app has a broken line in `js/battery_manager.js` (a stray run of spaces inside an identifier, line 88).
  It is in the vendor file, only that script fails to parse and nothing else uses it at start-up, so it is left as shipped.
- Not built or run here, as before.

## Black screen, Gecko idle (2026-12-15, from a log of the Nexus S `B2G-Nexus-S-012113` build, Gecko 18.0a1)

- **Symptom.** fb0 stays all zero, `gpu_frames_submitted` 0, every Gecko thread asleep, `b2g` log only "Opened socket on 9999", and the last
  logcat lines are `ServiceManager: Waiting to check permission android.permission.MODIFY_AUDIO_SETTINGS from uid=0 pid=<gecko>` repeating.
  The main thread of Gecko is in `unix_stream_read_generic` (waiting for a binder reply); binderd reports work "10 s undelivered".
- **Cause.** There is no system_server, so no "permission" service. libbinder's `checkPermission()` in mediaserver then retries
  `checkService("permission")` once a second without end, Gecko's audio-manager call into AudioPolicyService never returns, and Gecko never
  reaches loading the system app. The image's `init.b2g.rc` starts `fakeperm` (class main, root) for exactly this and the boot here did not.
- **Fix.** `GuestVm.doMmi` starts `FirefoxOs.fakeperm` after servicemanager and before mediaserver. Not built or run here.

## Radio: SIM status, incoming calls and messages, signal (2026-12-16)

- **What was missing.** `GuestVm.doMmi` (the framework-less path Firefox OS boots through) never started a modem. Gecko's RIL worker
  (`ril_worker.js`) connects to `/dev/socket/rilproxy` (on a phone: the `rilproxy` daemon in front of `rild`; on the ZTE Open `init.rc` just
  symlinks `rilproxy` to `rild`), found nothing, and Gaia had no radio, no SIM and no network. The menu entries "Fake incoming call" and
  "Fake SMS" were enabled but did nothing: the first asked the Android RIL stub (not running), the second fell back to
  `content insert`, which does not exist on Gonk.
- **What there is now.** `core/GeckoModem.kt` is the modem (no Android classes; the same file runs on a JVM) and `core/GeckoRilStub.kt` serves it on
  `/dev/socket/rilproxy`; `doMmi` starts it before Gecko, and only when the VM's *Radio* setting is on. It speaks the Android 4.x RIL socket
  protocol that Gecko's worker was written for and reports RIL version 6 on connect, so the worker takes the current parcel layouts.
  * **Radio.** Off until Gecko powers it on (airplane mode in Gaia works), then registered on the SIM's operator, with a signal level and a
    radio technology (GPRS, EDGE, UMTS, HSDPA, HSPA) that the menu changes while the VM runs. Gaia's 2G/3G preference limits the technology.
  * **SIM card**, changeable live from *Radio and SIM card*: ready, no card (Gaia shows "emergency calls only"), locked (PIN 1234; three wrong
    PINs block it, the retry count goes back to Gaia), blocked (PUK 12345678, a new PIN is taken). Turning the PIN lock on and off and changing the PIN (Gaia's
    settings) were checked against the ZTE worker, `tools/gecko-ril-check/t_extra.js`. The card's IMSI, ICCID, number and MCC/MNC come from the VM's SIM settings, as for the Android guests.
  * **Calls.** *Fake incoming call* rings in Gaia; answer, reject, hold and resume, and a second call as call waiting (the first goes on hold)
    work (checked against the workers); *Caller hangs up* makes a missed call or ends the call. Joining calls into a conference is implemented
    but was not run. Outgoing calls go through dialling and ringing to connected by themselves.
  * **Messages.** *Fake SMS* delivers to Gaia's Messages: GSM 7-bit (with the extension table), UCS-2, concatenated for long texts, a
    sender name or a number. What Gaia sends is decoded and written to the VM log.
  * USSD (answered with a short "not available" text), available networks, network selection and the data call (`rmnet0`) are answered.
- **The firmware's own quirks are honoured.** Vendor RILs deviate from AOSP's and a build declares it in `build.prop`;
  `GeckoQuirks.fromTree` reads `ro.moz.ril.simstate_extra_field` (ZTE Open: four more ints per SIM application),
  `callstate_extra_int` and `extra_int_2nd_call` (extra ints in the call list) and the modem emits those layouts. A dual-SIM build
  (`ro.moz.ril.numclients=2`, the Spice Mi-FX1) is started with `numclients=1`: the modem has one SIM slot.
- **How it was checked.** The three firmwares were taken apart (ZTE Open V1.1.0B01 and B2G Nexus S 012113: `update.zip`/`boot.img`,
  Spice Mi-FX1: the Spreadtrum `.pac`, its YAFFS2 `system.img`), their `init.rc`/`build.prop`/`ril_worker.js` read, and then
  **their own unmodified RIL workers were run under Node against the modem**: ZTE Open (Gecko 18.1), Nexus S (18.0a1) and Spice Mi-FX1 (28.1),
  39 checks each, all passing; the ZTE additionally with every quirk combination. That found and fixed, before any device: the signal strength
  is plain ints without a count, PIN/PUK application states are 2/3 (not 3/4), `SEND_SMS` carries the SMSC as a separate string (the PDU has no
  SMSC prefix), and Gecko 28 needs `EXIT_EMERGENCY_CALLBACK_MODE` (99), `GET_UNLOCK_RETRY_COUNT` (150) and voice radio tech as 108.
  `tools/gecko-ril-check` is that rig and `GeckoModemTest.kt` (22 tests) covers the modem itself.
- **Not verified.** Not built with Gradle and not run on a device or in qemu: the Compose dialog, `GuestVm` wiring and the socket are checked
  against the signatures they call only. What Gaia's own JavaScript does with the events (the XPCOM layer above the worker: notifications, the
  Messages app, the call screen) was not run; neither was the real Gonk `rilproxy` connection. Open points:
  * *Data connection:* the modem answers `SETUP_DATA_CALL` with `rmnet0`, but Gecko then configures that interface through netd, and there is no
    such interface in the VM; whether Gecko treats that as "connected" is unknown. The guest's network itself is not affected.
  * *Second SIM:* a dual-SIM Spice runs with one SIM; how Gecko 28 names the second client's socket was not determined.
  * *SIM files:* the card has ICCID, SPN, MSISDN and AD (shared with the Android guests); the service table is absent, so Gecko 18 shows the
    network name, not the SPN, and contacts or messages stored on the SIM are not available.
  * Gecko 28 did not read the MSISDN in the Node run (Gaia then shows no own number); Gecko 18 did.
  * Delivery reports for sent messages are not generated.
