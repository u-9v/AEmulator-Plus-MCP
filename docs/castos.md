# CastOS (first-generation Chromecast)

Added 2026-12-15. Imports the firmware, plays its boot animation, then starts the Cast UI (`cast_shell`) on the GL bridge. **Experimental: the Cast UI has not been seen to draw yet.**

- Layout: the `boot.img` ramdisk is the root file system (init, glibc 2.19); the SquashFS `system.img` is `/system`.
- Import: a FlashCast zip with `boot.img` and `system.img` (tested layout: EurekaROM 44433).
- Stock OTAs (eureka-b3 159268, earth-b4 113131): the boot.img is NOT encrypted (an earlier version of this file said so: wrong, see "Correction" below); its ramdisk is xz-compressed and carries glibc 2.23 and libc++.
  Its system also needs `libc++.so.1`, which the EurekaROM 44433 ramdisk does not have.
- Boot: `core/CastOs.kt`, `GuestVm.doCastOs`. Only `/system/bin/boot_animation` is started, with
  `native/castos/castfb.c` preloaded in place of Marvell's graphics libraries.
- GL: `native/glbridge/castgl.c` (+ `castwin.h`, `castfbdev.h`, build with `build-castos-zig.sh`) is guest.c built for glibc. It is
  installed as the guest's libEGL.so / libGLESv2.so (the Vivante ones are kept as *.vivante). Window surfaces are the whole screen,
  copied to fb0 on eglSwapBuffers. `native/castos/caststubs.c` answers the Marvell / Vivante-2D calls cast_shell imports with 0.

## Verified
The unchanged `boot_animation` with the preload, under Ubuntu's `qemu-arm` writing to a plain file: frames are correct.
- The GL bridge (glibc build) with the real host.c on Mesa llvmpipe, from an armhf GLES2 program under desktop qemu-arm: a triangle
  and a clear colour arrive in the framebuffer, no GL errors.
- cast_shell under desktop qemu-arm against the same host: boots Chromium, reaches the EurekaIdleScreen app, creates a GLES2 context
  on the host. No frame was seen within 70 s (software emulation; not tried longer).
The Kotlin changes were **not compiled**, and nothing was run in the app or under its translator.

## First test in the app (2026-12-15, log 57wgvq)
Import, boot animation (fb0 is 16 bpp there; drawn correctly per the log), GL host on the phone's GPU, and cast_shell up to
"App starting: EurekaIdleScreen" all ran. cast_shell then aborted: Chromium could not create shared memory in /dev/shm. The guest /dev/shm existed (1777) but the translator sends NEW files
under /dev to the phone (only /dev/socket, fb0... are rooted), so the second log (13:27) still said EACCES. Fixed by
native/castos/castshm.c (in libaemu_caststubs.so): mkstemp/open/access/unlink/stat of /dev/shm/* go to /data/shm/*.
Tested under desktop qemu-arm. Whatever fails next is not known yet.

## Third log (13:33): the UI is up
cast_shell painted the home page ("TimeToFirstPaint 7.1 s"), network Up, activated. It showed "Set me up" (code 10) because the setup
state was CONNECTED_TOS_NOT_ACCEPTED (63); the page counts that as disconnected and there is no wifi ssid in the VM. Seeded
persist.chrome.tos_accepted=1 and persist.chrome.imax.readytocast=1 (+ setup.tos_accepted in .eureka.conf) so it shows the ready screen.
A Chromecast has no input of its own (the Home app or an HDMI-CEC remote drive it), so there is nothing to press on this screen.

## Still "Set me up" after the TOS seed (user report)
The 13:33 log never shows tos as the blocker: setup_state goes UNKNOWN -> OBTAINING_IP (40) -> BAD_AP (41) after a timeout, no
"Primary netif changed" line ever appears, "Wifi is inactive: wifi_netif=mlan0". The state machine follows wifi; the VM only has the
wired guest0. cast_shell has --no-wifi (dummy wifi controller), --primary-netif and --netif-for-unique-ids: now passed.

## Fourth log (22:21): wired flags took effect, TOS and the interface did not
With --no-wifi the state is UNKNOWN -> DISCONNECTED (10) instead of waiting for wifi. Still "Set me up", two causes in the log:
- "Migrate system property 'persist.chrome.tos_accepted' to pref 'tos-accepted': value=0": the firmware copies the property into the
  pref once and then reads only the pref (.eureka.conf, top-level "tos-accepted"). The earlier setup.tos_accepted guess was wrong;
  CastOs.installGraphics now sets "tos-accepted": true in the JSON itself.
- "Could not get IP address for netif: guest0" and "MAC address for guest0: 00:00:00:00:00:00": net_util asks by ioctl
  (SIOCGIFADDR/HWADDR...), which the translator passes to the phone (it only emulates netlink). native/castos/castnet.c (in
  libaemu_caststubs.so) answers them for guest0: 10.0.2.15/24, MAC 52:54:00:12:34:56 (the same for every VM), flags, index, mtu.
  SIOCGIWNAME still fails, so guest0 is not wireless. Tested under desktop qemu-arm.
No wifi emulator / setup-app simulator was needed for these.

## Cast menu (VM menu, CastOS VMs only)
`ui/CastManagerDialog.kt`, `core/CastSession.kt`, `core/CastSender.kt`, `core/LocalMediaServer.kt`. Pick a web address or a file of the
phone; play / pause / seek / volume / stop. Like the NFC and Bluetooth managers it is a dialog opened from the VM menu (`Dlg.CAST`).
- The VM's sockets are the phone's own, so the receiver is at 127.0.0.1:8009 and a file is served to it from a tiny HTTP server on
  127.0.0.1 (ranges, so a player can seek). The sender speaks CASTV2 itself (protobuf framing + JSON; no Cast SDK, no mDNS).
- Tested here: the wire format against the real protobuf library in both directions; the whole flow against a fake receiver (TLS and
  plain); the media server (range, HEAD, CORS, 404, 416); and the real firmware's receiver under desktop qemu-arm: connect, CONNECT,
  GET_STATUS answered, LAUNCH answered LAUNCH_ERROR NOT_FOUND (that sandbox has no way to Google).
- **The receiver is not TLS here.** Port 8009 logs "Got too long message: len=369296129" (0x16030301, a TLS hello) and "Insecure Cast V2
  Sender connection is accepted": without the device certificate (the firmware cannot load it: "Failed to load client certificate
  module") it takes plain TCP. CastSender tries TLS first and falls back to plain.
- **Unknown until a phone run:** whether LAUNCH of the Default Media Receiver (CC1AD845) works. The firmware looks the app up at
  Google (clients3.google.com) and loads its page from gstatic. NOT_FOUND shows in the dialog if the lookup fails.
  The firmware has --config-app-download-server-url ("only for testing purpose"): a local app config + receiver page would remove the
  dependency on Google; not done.
- guest0's interface index: castnet.c now also answers if_nametoindex / if_indextoname (libc's own ioctl never goes through the preload):
  the SSDP / mDNS multicast joins failed with "No such device" because the index was 0.
- Casting FROM other VMs or devices (their Cast button): needs them to discover the receiver (mDNS) over the phone's network. Not
  verified; the mDNS socket was bound to the VM's made-up address 10.0.2.15. The menu does not depend on it.

## Cast menu: first phone test ("It doesn't connect", log 22:21)
The VM log had no cast: lines and the receiver logged no connection at all (not even a failed one): the dialog never tried. It only
connected when Cast was pressed, so it showed "Not connected yet" for good. Now it connects when it opens, keeps trying for 150 s
(the receiver is not listening for the first minute or so after the VM starts: "Connection refused"), shows what the last attempt
said, has a Connect button, and writes every step to the VM log (cast: ...). TLS-then-plain fallback is logged only when it works.
Other devices still cannot find the receiver: its interface address comes from the translator's netlink (10.0.2.15, a constant
in guest_net.c), which a preload cannot change; the mDNS / SSDP errors in the log are that. A translator build that reads the
phone's address from the environment (and a WifiManager.MulticastLock) would be needed.

## NOT_FOUND for every app (log 2026-12-16)
The receiver downloads its app list ("config") from `http://localhost/google-why-are-you-being-so-evilzz-whitelist?m=Chromecast&...` (EurekaROM
patched the address; stock firmware asks Google). On the ROM a lighttpd on port 80 runs whitelist-cgi, which serves
/system/usr/share/eureka-apps/configs/apps.conf (or /data/eureka/apps.conf, downloaded by whitelist-sync). The VM has neither, and
the download failed with ERR_NAME_NOT_RESOLVED: init.rc's `write /etc/hosts "127.0.0.1 localhost"` (/etc/hosts -> /tmp/hosts) was
skipped by the direct launch. Without the list every LAUNCH is NOT_FOUND, whatever the app.
- CastOs.installGraphics writes tmp/hosts.
- CastConfigServer serves apps.conf on a loopback port (an app cannot bind port 80) and cast_shell gets it through
  --config-download-server-url / --config-app-download-server-url. Each request is logged ("cast: the receiver asked for ...").
- CC1AD845 (Default Media Receiver) is in the ROM's apps.conf; its page is https://www.gstatic.com/eureka/player/player.html (needs the
  VM's internet); YouTube (233637DE) is there too.
- NOT VERIFIED: that the flag replaces the whole address (the log line "Downloading config: url=..." will show what the firmware
  built from it). The sandbox cannot reproduce the connectivity check (it uses https://clients3.google.com/generate_204), so the
  firmware never reached the download there.

## Log 2026-12-17: the whitelist was fetched and rejected; cast apps crash single-process
- The firmware did ask CastConfigServer (flag works) and logged "Invalid config response data: )]}' {...": the ROM's apps.conf has a
  SPACE after the JSON guard, the firmware strips ")]}'" + LINE FEED only. Reproduced in the sandbox with the real cast_shell by
  faking the connectivity check (hidden flag --connectivity-check-url=http://127.0.0.1:PORT/generate_204, answered 204) and serving the
  file: space -> "Invalid config response data"; line feed -> "Got Json config response: {...}", "Config successfully downloaded",
  "New idle screen config saved". CastConfigServer.normalize() does it (the end-to-end run used the real class).
- With the list loaded LAUNCH CC1AD845 is accepted: "Got application start request for: CC1AD845", "Load url:
  https://www.gstatic.com/eureka/player/player.html?skin=..." (the VM needs the internet for this page), "App starting: CC1AD845".
- Then, with --single-process: FATAL render_frame_host_manager.cc "Check failed: !...HasWebUIBindings": the idle screen is chrome://home
  (WebUI) and Chromium will not put it and a web page in one renderer. So casting cannot work single-process.
  cast_shell now runs with --in-process-gpu instead (renderers are exec'd from /proc/self/exe; the translator re-enters on execve,
  patches 0005/0067/0068). NOT TESTED: the sandbox has no binfmt_misc, so it cannot exec ARM binaries. If cast_shell ends within 90 s
  of its start in this mode, GuestVm logs it and starts it single-process (idle screen only).
- What the Default Media Receiver plays: media files / direct links (mp4, mp3, jpg ...). A web page (https://example.com) or a YouTube
  page is not media: LOAD_FAILED. YouTube needs its own app (233637DE), not done.

## CastOS 1.30 (stock, glibc 2.23, image j8986r; log 2026-12-18)
Not EurekaROM: no apps.conf (the receiver asks Google's own config URL; CastConfigServer says so and is not used), and ampservice,
libamphal, libamprpc_server ... are in the image. boot_animation links libampclient (Marvell AMP, RPC to ampservice on the SoC):
"connect: Connection refused", "Connect server fail", Assertion in amp_event_listener.c, exit 134 after 20 s. The VM treated that as
fatal, so cast_shell was never started. Now: any animation failure only logs, then cast_shell starts; and an animation that needs
libampclient is replaced by native/castos/bootanim.c (see below). Whether cast_shell works on 1.30 is not known (its libcast_media
probably uses AMP as well).

### The AMP boot animation: our own player (2026-12-19)
The AMP client cannot work without ampservice (it drives the SoC), so the vendor animation cannot run on 1.30. native/castos/bootanim.c is a
static (musl) program that does what the animation does: finds the frames the image ships (logo<N>p_10fps<NNNN>.png under
/system/res/images, /res/images, /system/chrome/res/images, /system/res), picks the logo set whose height is the largest that fits the
screen, and shows them centred, in order, at the fps the name gives, decoding with stb_image (public domain, native/castos/stb_image.h).
Tested under qemu-arm with the 1.16 image's frames (60 frames at 10 fps in 6 s, logo drawn where the vendor animation draws it). NOT seen on
1.30: its frame names and folder are assumed to be the same; if it finds none it logs "no animation frames found" and exits 2, which is
not fatal. 1.16 keeps the vendor animation (castfb.c).

## CastOS 1.30 from its real files (earth-b4 / "chorizo" OTA 113131, 2026-12-19)
The user uploaded the OTA; its system.img has the same tree as the j8986r log (ampservice, boot_animation, libampclient ...). Its boot.img is
NOT encrypted (see "Correction"); the binaries need at most GLIBC_2.17.
- Boot animation: res/images/SuperG_Boot_In_0024_Layer.png .. 0090 (67 frames, 300x300, the Google "G"); the vendor code starts its frame
  index at 24 and paces 41666666 ns = 24 fps (movw/movt in boot_animation). bootanim.c now takes the frame number as the LAST digit run of the
  name (suffix "_Layer" allowed) and defaults to 24 fps. Tested with the real frames under qemu-arm: 67 frames in 3.2 s, correct colours.
- Cast libraries: libcast_graphics -> MV_GFX_2D_*, AMP_SHM_CleanCache, gcoHAL_Commit (+ NEEDED libGAL, libgraphics, libampclient);
  libcast_media -> 99 AMP_* functions (loaded later, NEEDED libampclient + libengine); libcast_cryptokeys -> MV_NETFLIX_*.
  libGAL.so and libengine.so call AMP_Initialize, libgraphics AMP_FACTORY_CreateDisplayService: with the real client every one of them aborts
  the process ("Connect server fail", CORBA COMM_FAILURE, SIGABRT), reproduced here by calling AMP_Initialize through the real 1.30
  libampclient under qemu-arm. libaemu_caststubs.so now stubs all of them (native/castos/gen_stubs.py reads the import tables of the trees
  it is given: 1.16 and 1.30; 337 stubs, a superset of the old 70): AMP_Initialize returns 0 and nothing else happens (verified).
- All switches the VM passes to cast_shell exist in the 1.30 binary (no-wifi, primary-netif, netif-for-unique-ids, config-download-server-url,
  connectivity-check-url, in-process-gpu, no-zygote). (Later run: see "Correction".) A stock image has no EurekaROM apps.conf: the receiver asks Google's own config URL.

## Correction: a stock boot.img is not encrypted; 1.30 runs to the idle screen (2026-12-19)
Earlier text here and in replies said the stock OTAs' boot.img is encrypted. Wrong: that came from a high-entropy sample of what is
compressed data, taken without parsing the header (the stock image has a 256 / 332 byte wrapper before "ANDROID!"). The kernel starts with ARM
instructions (a plain zImage) and the ramdisk with the xz magic fd 37 7a 58 5a 00; xz -> cpio newc gives glibc 2.23 (Gentoo 2.23-r10), libc++.so.1,
libc++abi, init.rc, app.conf. The app's BootImage already reads this (it is how the j8986r import had libc-2.23.so). Both stock OTAs here
(eureka-b3 159268, earth-b4 113131) carry glibc 2.23 + libc++ in their own ramdisk.
With that, the real 1.30 tree (ramdisk + system.img) was assembled in the sandbox and its cast_shell run under qemu-arm with the stubs and the GL
bridge (single-process, a PC GL host). It failed three times; each was found with gdb and fixed:
1. chromecast::MarvellPresentationEngine::MarvellPresentationEngine() (libengine.so, called by libcast_avsettings through GetInstance()) asserts
   when AMP_Initialize / AMP_FACTORY_CreateDisplayService / MV_GFX_2D_Open hand back null handles (__android_log_assert = SIGILL).
   castamp.c: GetInstance() returns a zeroed object instead; the constructor never runs.
2. libcast_bluetooth_2.0.so (Fluoride) is a binder client: ProcessState::self() aborts without /dev/binder. gen_stubs.py now stubs every
   bluetooth_v2_shlib entry point cast_shell imports (64 + 9 WEAK ones, nm type w: the generator had skipped them; LeScanner::SetDelegate
   then segfaulted). Initialize() returns false -> "Failed to initialize Bluetooth" (the firmware's own path), SetDelegate etc. do nothing.
3. (the generator also lost gco2D_*: its pattern missed the digit.)
Result: "Listening to port:8009", "App started: EurekaIdleScreen", "Show screen: welcome-1", running for the 58 s observed. (The sandbox has no
internet: SETUP_STATE_CHECKING_GLOBAL_CONNECTIVITY_BAD_ROUTER is that.) NOT seen: the same in the app on a phone, casting on 1.30 (AMP media
is not there, so a played file will not decode), and the multi-process mode.
