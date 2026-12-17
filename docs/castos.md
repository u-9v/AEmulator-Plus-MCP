# CastOS (first-generation Chromecast)

Added 2026-12-15. Imports the firmware, plays its boot animation, then starts the Cast UI (`cast_shell`) on the GL bridge. **Experimental: the Cast UI has not been seen to draw yet.**

- Layout: the `boot.img` ramdisk is the root file system (init, glibc 2.19); the SquashFS `system.img` is `/system`.
- Import: a FlashCast zip with `boot.img` and `system.img` (tested layout: EurekaROM 44433).
- Stock `eureka-b3` OTA: its `boot.img` appears encrypted, so there is no glibc. The import is refused with a message.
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
