/* Modified for AEmulator Plus, 2026-12-05: emulated Bluetooth setting.
 * Modified for AEmulator Sunset, 2026-10-03: persisted motion and host-display options.
 * Modified for AEmulator Super Plus, 2026-10-11: fake SIM card slots, Wi-Fi signal and neighbours.
 * Modified for AEmulator Super Plus, 2026-10-23: CDMA modem option.
 * Modified for AEmulator Plus, 2026-10-28: Android 14+ system_server watchdog option.
 * Modified for AEmulator Plus, 2026-11-25: Xperia Play input method (slider and gamepad) setting; 2026-12-09: generic gamepad setting.
 * GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import org.json.JSONArray
import org.json.JSONObject

/** Настройки конкретного образа, которые пользователь может менять. */
data class VmSettings(
    val width: Int = 540,
    val height: Int = 960,
    val density: Int = 240,
    /** аппаратная отрисовка через GPU телефона (иначе программный растеризатор прошивки) */
    val gpu: Boolean = true,
    /** hwui в гостевых приложениях (4.x) */
    val hwui: Boolean = true,
    /** JIT Dalvik; без него стабильнее, но медленнее */
    val jit: Boolean = true,
    /** ART (5.0+): compile apps fully to machine code at install/first boot; off = interpret-only, fast first boot */
    val fullDexopt: Boolean = false,
    /** частота развёртки гостя, Гц */
    val fbHz: Int = 60,
    /** касаний в секунду, которые шлём гостю */
    val touchHz: Int = 60,
    /** HTTP/HTTPS-прокси с современным TLS для старых браузеров */
    val netProxy: Boolean = true,
    /** HTTP debugger (netdebug): the guest's HTTP/HTTPS goes through a logging proxy with rules; applies at the next full VM boot */
    val netDebug: Boolean = false,
    /** Emulated VPN (added 2026-11-29): a VPN app in the guest can create its tunnel (/dev/tun) and the guest's TCP, UDP and DNS go through it while it is up; on by default, native engine only. Applies at the next full VM boot. */
    val vpn: Boolean = true,
    /** Proxy (added for AEmulator Plus; SOCKS5 or HTTP/HTTPS, [proxyType]): the guest's TCP connections and DNS go through the proxy [socksHost]:[socksPort]; native engine only, off by default. Applies at the next full VM boot. */
    val socks: Boolean = false,
    val socksHost: String = "",
    val socksPort: Int = 1080,
    /** login of the proxy (RFC 1929); empty = none */
    val socksUser: String = "",
    val socksPass: String = "",
    /** kind of the proxy (see app.aemu.socks.ProxyType): "socks5", "http" (CONNECT) or "https" (CONNECT over TLS). The `socks*` names above are older than this setting and stay, so saved VMs keep working. */
    val proxyType: String = "socks5",
    /** ADB over the network (AdbServer) was switched on for this VM: it is started again once the guest's adbd is up at every boot. Set from the ADB dialog, not the settings sheet. */
    val adbNet: Boolean = false,
    val lowRam: Boolean = false,
    /** How eagerly the host kills cached guest processes: a [MemoryMode] id (light, medium, aggressive). Applies at the next full VM boot. */
    val memoryMode: String = MemoryMode.DEFAULT.id,
    /** The guest kernel's SELinux: a [SelinuxMode] id (permissive, enforcing, disabled). Applies at the next full VM boot. */
    val selinuxMode: String = SelinuxMode.DEFAULT.id,
    val showFrame: Boolean = false,
    val showNavBar: Boolean = true,
    val hideMenuButton: Boolean = false,
    val navButtons: String = NavControls.DEFAULT_BUTTONS,
    val trackball: Boolean = false,
    val trackballDpad: Boolean = false,
    val trackballStepDp: Int = 18,
    /**
     * Input method "mouse": an emulated touchpad replaces the touch screen (the guest has no touch device any more, every key then
     * goes through the keyboard device); applies at the next full VM boot.
     */
    val mouse: Boolean = false,
    /**
     * Input method "keyboard": an emulated keyboard device and the floating keyboard (or the keys a skin draws). Touch and mouse are
     * left alone; applies at the next full VM boot.
     */
    val keyboard: Boolean = false,
    /** Input method "keypad": a feature-phone key window; independent of touch, [mouse] and [keyboard]. */
    val keypad: Boolean = false,
    /**
     * Input method "S-Pen" (opt-in): the guest gets an extra digitizer named sec_e-pen, and a navigation-bar button switches
     * "S-Pen mode" on and off; while it is on every touch on the guest screen is reported as coming from the pen. Independent
     * of [mouse], [keyboard] and [keypad]; applies at the next full VM boot (the guest only looks for input devices at boot).
     */
    val spen: Boolean = false,
    /**
     * Input method "Xperia Play" (offered only for an R800 machine, see [VirtualInputPolicy.isXperiaPlayModel]): the guest gets
     * a slider switch (a device named AEmulator Slider reporting SW_LID), and a navigation-bar button slides the keypad out and in;
     * while it is out a floating gamepad (D-pad, Cross/Circle/Square/Triangle, L, R, Start, Select, Menu, Play) sends its keys
     * through the ordinary key device. Independent of the other input methods; applies at the next full VM boot (the guest only
     * looks for input devices then).
     */
    val xperiaPlay: Boolean = false,
    /**
     * Input method "Gamepad" (any machine from Android 3.1, see [VirtualInputPolicy.gamepadSupported]): the guest gets an extra
     * external game controller, an evdev device named AEmulator Gamepad with two analog sticks, two analog triggers, a hat and
     * the usual buttons; a navigation-bar button opens a floating on-screen pad for it, and a physical controller connected to
     * the host phone drives it as well. Independent of the other input methods (the touch screen and the keys stay as they
     * are); applies at the next full VM boot (the guest only looks for input devices then).
     */
    val gamepad: Boolean = false,
    val keepScreenOn: Boolean = true,
    /** the guest phone's notification LED drawn above its screen (0.0.0.3) */
    val showLed: Boolean = true,
    val vibration: Boolean = true,
    val hostBattery: Boolean = true,
    val folderShare: Boolean = false,
    /** Host camera; on by default since 2026-12-18 (it cannot crash the guest, unlike GPS and Bluetooth); applies at the next full VM boot. */
    val camera: Boolean = true,
    /** Added for AEmulator Plus, 2026-12-03: host camera passthrough specs, see [CameraSpec.encode]; blank = everything the host offers. */
    val cameraSpec: String = "",
    /** Explicit host-microphone opt-in (guest app records from the phone microphone); applies at the next full VM boot. */
    val microphone: Boolean = false,
    /** Fingerprint sensor emulation for BiometricPrompt/FingerprintManager; applies at the next full VM boot. */
    val fingerprint: Boolean = true,
    /** Experimental host Bluetooth passthrough (scan, RFCOMM, GATT); applies at the next full VM boot. */
    val bluetooth: Boolean = false,
    /** Added for AEmulator Plus (2026-12-05): emulated Bluetooth with the manager in the ⋮ menu; replaces [bluetooth] (host passthrough moves into the manager); applies at the next full VM boot. */
    /** Added for AEmulator Plus: emulate VR headset connected to VM; sets dock/vr switch state and VR properties. */
    val vrHeadset: Boolean = false,
    /** The type of VR headset emulated ([VrHeadsetType.id]); default generic. */
    val vrHeadsetType: String = VrHeadsetType.GENERIC.id,
    /** Added for AEmulator Plus: emulate Samsung DeX on compatible Samsung devices; shows DeX option in the ⋮ menu. */
    val dexEmulation: Boolean = false,
    /** Whether emulated Samsung DeX is currently connected (toggled from the ⋮ menu). */
    val dexConnected: Boolean = false,
    /** Emulated Samsung DeX connection type ([DexConnectionType.id]). */
    val dexConnectionType: String = DexConnectionType.DEX_STATION.id,
    /** Added for AEmulator Plus: enable Android desktop mode emulation in the ⋮ menu on Android 16 QPR3 (SDK 36.1)+ guests. */
    val desktopModeEmulation: Boolean = false,
    /** Whether emulated Android desktop mode is currently active (toggled from the ⋮ menu). */
    val desktopModeEnabled: Boolean = false,
    val bluetoothEmulated: Boolean = false,
    /** Added for AEmulator Plus (2026-12-05): emulated NFC. On = the guest has an NFC adapter and the VM menu gets the NFC manager; applies at the next full VM boot. */
    val nfc: Boolean = false,
    /** Where the NFC manager's tags come from: an [NfcMode] id (emulated = virtual tags, host = the phone's reader). Changed from the manager itself. */
    val nfcMode: String = NfcMode.EMULATED.id,
    /** Added for AEmulator Plus (2026-12-06): emulated GPS. On = the guest gets a GPS receiver (a HAL) fed from the GPS manager in the ⋮ menu; applies at the next full VM boot. */
    val gps: Boolean = false,
    /** The position the GPS manager last set, [GpsFix.encode] form; blank = [GpsFix.DEFAULT]. Changed from the manager itself, while the VM runs. */
    val gpsFix: String = "",
    /** Added for AEmulator Plus (2026-12-13): hardware codec passthrough. On = the guest's video decoders and encoders run on the host phone's hardware codecs ([CodecEmu]); applies at the next full VM boot. */
    val hwCodec: Boolean = false,
    /** Debug: let SurfaceFlinger's fatal signals reach the firmware's own crash handler (tombstone in logcat) instead of the runner's short report. */
    val sfTombstone: Boolean = false,
    val rootMethod: RootMethod = RootMethod.NONE,
    val motionSensors: Boolean = false,
    /** Run the guest without any sensors; null = automatic (on for Nougat+ Wear SDK builds, see [SensorHalApi.crashesWithHostSensors]). */
    val disableSensors: Boolean? = null,
    /** The guest's own navigation bar / taskbar (qemu.hw.mainkeys=0): plain yes/no. Set at import: yes for Android desktop builds, no for every other image. */
    val guestNavBar: Boolean = false,
    /** With host motion sensors: 0 = disabled (real orientation), 1 = locked to 0°, 2 = locked to 180°, 3 = no gyroscope (see [GyroLock]). */
    val gyroLock: Int = GyroLock.DISABLED,
    val hostResolution: Boolean = false,
    /** The device skin this machine wears (a [VmTheme] id); null = the skin chosen in the app settings. */
    val skinId: String? = null,
    /** The guest screen size follows the wearing skin's own resolution (its skinWidth x skinHeight), the way [hostResolution] follows the phone. */
    val skinResolution: Boolean = false,
    /** Splash screen: "" = the app settings' default, "none", or a picture in the machine's folder (see [SplashScreens]). */
    val splash: String = "",
    /** Custom boot animation: "" = the firmware's own, or a zip in the machine's folder (see [CustomBootAnimation]). */
    val bootAnim: String = "",
    /**
     * Added for AEmulator Plus X (2026-12-17): where the screenshots of this machine are saved (see [ScreenshotDest]).
     * "" = as the app settings say (see [CaptureLocation]), "card" = the machine's own card folder, "none" = not saved,
     * "machine" = the machine's own folder inside the app, "public" = the phone's "Pictures/AEmulator",
     * anything else = a folder under the phone's "Pictures".
     */
    val screenshotDir: String = ScreenshotDest.DEFAULT,
    /** Size the VM display at exact 1:1 physical pixels (from width x height) when it fits in the window, shrinking proportionally if smaller space is available. */
    val scale1x: Boolean = false,
    val skipSetupWizard: Boolean = false,
    val disableGoogleApps: Boolean = false,
    val mtMode: Int = 0,
    /** старый движок для 2.x (GL через pbuffer, только GLES 1.x) — запасной вариант */
    val legacyEngine: Boolean = false,
    /** guest RAM budget in MB, 0 = automatic */
    val ramMb: Int = 0,
    /** Added for AEmulator Plus (2026-11-19): size of the disk the guest reports, in GB (one of [StorageSpoof.PRESETS_GB]); 0 = the phone's own disk. */
    val storageGb: Int = 0,
    /** Flash type the guest reports ([StorageType.id]); blank = the guest's default. */
    val storageType: String = "",
    /** Added for AEmulator Plus (2026-12-07): the SD card the guest sees ([SdSource.id]; blank = off, the shared folder as before). */
    val sdSource: String = "",
    /** Card size in MB, decimal (1 GB = 1000 MB); see [SdCardSpoof]. */
    val sdSizeMb: Int = SdCardSpoof.DEFAULT_MB,
    /** Host folder of a folder card; blank = <phone storage>/AEmuPlus-SD. */
    val sdDir: String = "",
    /** Host .img file of an image card. */
    val sdImage: String = "",
    /** Maker the card reports ([SdBrand.id]); blank = the first one. */
    val sdBrand: String = "",
    /** Card class the card reports ([SdKind.id]); blank = by size (SD / SDHC / SDXC). */
    val sdKind: String = "",
    /** Added for AEmulator Plus (2026-12-08): report Project Treble support / system-as-root (8.1+), see [TrebleSpoof]. */
    val spoofTreble: Boolean = false,
    val spoofSar: Boolean = false,
    /** Added for AEmulator Plus (2026-11-21): memory type the guest reports ([RamType.id]); blank = nothing reported. */
    val ramType: String = "",
    /** emulate the radio (RIL); off = tablet-like firmware without telephony */
    val radio: Boolean = true,
    /**
     * A 32-bit-only firmware of Android 8.0+ (armeabi-v7a, e.g. Wear OS 9) runs on the native arm64 engine with qemu-arm
     * translating its programs. The universal engine's binder daemon speaks binder protocol 7, but 8.0+ userspace
     * wants 8 (the 64-bit binder structs): servicemanager exits at once and nothing else comes up.
     */
    val translate32: Boolean = true,
    /**
     * Added for AEmulator Plus (2026-12-21): run 32-bit ARM programs of the native engine with the experimental A32 JIT
     * ([GuestArch.ARM_A32_JIT]) instead of libqemu_arm.so. On by default since 2026-12-22; applies at the next start.
     */
    val a32Jit: Boolean = true,
    /** IMEI reported by the fake modem; blank = default sample IMEI */
    val imei: String = "",
    /** ro.serialno / ro.boot.serialno reported to the guest; blank = default sample serial */
    val serial: String = "",
    /** Extra properties given to the guest at boot, one key=value per line: what a phone's boot loader passes (ro.boot.hwc ...) */
    val bootProps: String = "",
    /** kernel version shown in /proc/version and uname -r; blank = built-in default. A full "Linux version ..." line is used as is */
    val kernel: String = "",
    /** branch/local-version suffix appended to the release (e.g. "perf" -> <release>-perf); blank = none. Ignored when [kernel] is a full "Linux version ..." line */
    val kernelBranch: String = "",
    /** commit id appended to the release as -g<id> (e.g. "1a2b3c4d"); blank = none. Ignored when [kernel] is a full "Linux version ..." line */
    val kernelCommit: String = "",
    /** user in (user@host) of /proc/version; blank = kleaf. Ignored when [kernel] is a full "Linux version ..." line */
    val kernelUser: String = "",
    /** host in (user@host) of /proc/version; blank = .build-host. Ignored when [kernel] is a full "Linux version ..." line */
    val kernelHost: String = "",
    /** compiler text of /proc/version; blank = "gcc version 4.6". Ignored when [kernel] is a full "Linux version ..." line */
    val kernelCompiler: String = "",
    /** build counter after the # sign; blank = 1. Ignored when [kernel] is a full "Linux version ..." line */
    val kernelBuild: String = "",
    /** build flags after the counter; blank = "SMP PREEMPT". Ignored when [kernel] is a full "Linux version ..." line */
    val kernelFlags: String = "",
    /** build date at the end of /proc/version; blank = "Thu Jan 1 00:00:00 UTC 2026". Ignored when [kernel] is a full "Linux version ..." line */
    val kernelDate: String = "",
    /** gsm.version.baseband and the modem's baseband answer; blank = default */
    val baseband: String = "",
    /** radio technology the fake modem reports (see [NetworkType]); default 2G (EDGE) */
    val networkType: Int = NetworkType.DEFAULT,
    /**
     * CDMA modem emulation (see [CdmaMode]); null = automatic: on when the firmware has telephony.lteOnCdmaDevice=1,
     * off otherwise. Applies at the next full VM boot.
     */
    val cdma: Boolean? = null,
    /** extra qemu options; KEY=VALUE tokens are passed as environment variables */
    val qemuArgs: String = "",
    /** Guest services whose qemu system calls are traced into the service log, comma separated ("mediaserver,zygote"). */
    val straceServices: String = "",
    /** ro.hardware given to the guest at launch; blank = whatever the firmware defines */
    val hardware: String = "",
    /**
     * Added for AEmulator Plus (2026-11-19). The chip the guest reports (see [SocProfiles]): in /proc/cpuinfo, in
     * /sys/devices/soc0, ro.board.platform and (Android 12+) ro.soc.model / ro.soc.manufacturer. Blank = the image's default
     * (Yellowstone on a Project Tango image, the phone's own chip on any other), a preset id, "custom"; blank or an old "host" is Default.
     * Applies at the next full VM boot.
     */
    val soc: String = "",
    /** The chip described by the user, used when [soc] is "custom". */
    val socCustom: SocSpec? = null,
    /** Emulated Wi-Fi: the guest sees a connected Wi-Fi network [wifiSsid] that carries the host's internet; applies at the next full VM boot. */
    val wifi: Boolean = false,
    /** Name of the emulated Wi-Fi network. */
    val wifiSsid: String = WifiEmu.DEFAULT_SSID,
    /** Passphrase of the emulated network (not used when [wifiSecurity] is open). */
    val wifiPassword: String = "",
    /** Joined to [wifiSsid] at boot; off = the guest starts without a connection and joins from its own Settings. */
    val wifiAutoConnect: Boolean = true,
    /** Speed limit of the emulated network as typed ("50 Mbps", "800 Kbps", "1 Gbps"); blank = no limit. See [WifiEmu.speedKbps]. */
    val wifiSpeed: String = "",
    /** Security type of the emulated network. */
    val wifiSecurity: WifiSecurity = WifiSecurity.NONE,
    /** Frequency band(s) of the emulated network (6 GHz only shows on Android 12+ guests). */
    val wifiBand: WifiBand = WifiBand.GHZ24,
    /** Wi-Fi standard the guest reports for the network (Android 11+); auto follows the band. */
    val wifiStandard: WifiStandard = WifiStandard.AUTO,
    /** Fake SIM in slot 1 (see [SimCard]); blank fields = the operator of the firmware's APN list, as before. */
    val sim: SimCard = SimCard(),
    /** Second slot: only used with [dualSim] on firmware built for two SIMs. */
    val sim2: SimCard = SimCard(present = false),
    val dualSim: Boolean = false,
    /** Auto-route calls & SMS to matching VM SIM numbers when another running VM has that number set; default true. */
    val autoRouteInterVm: Boolean = true,
    /** Bars the emulated Wi-Fi shows, 1..4 (see [WifiEmu.rssiFor]). */
    val wifiSignal: Int = WifiEmu.MAX_BARS,
    /** More joinable networks next to [wifiSsid], each with its own name, password and signal (at most [WifiEmu.MAX_EXTRA]). */
    val wifiExtra: List<WifiNetworkDef> = emptyList(),
    /** Guest thermal_zone17 shows the phone's real sensor; off (default) = a constant cool 30 C (see [ThermalSysfs]). */
    val thermalPassthrough: Boolean = false,
    /** Value of thermal_zone17/temp in millidegrees set by the user; null = follow [thermalPassthrough]. */
    val thermalTemp: Int? = null,
    /**
     * Android 14+ only: stop system_server's own Watchdog (see [WatchdogPatch]). A boot slower than its 60 s limit is
     * otherwise killed over and over. A real deadlock is no longer recovered by a restart. Applies at the next full VM boot.
     */
    val disableWatchdog: Boolean = false,
    /** Off by default. On: the GPU bridge keeps its last 16k GL calls (with the GL error and state of every draw) in memory; the log export writes them as gl-trace.txt. Takes effect at the next start. */
    val glTrace: Boolean = false,
    /** Off by default, needs [gpu]. On: 64-bit guests of Android 7.0+ on the 64-bit engine get a Vulkan 1.0 driver that plays on the phone's own Vulkan (see [VulkanBridge]). Applies at the next start. */
    val vulkan: Boolean = false,
    /**
     * Android 10-13 only, off by default. system_server waits up to 60 s for the permission controller app to grant the
     * default runtime permissions; translated x86 code on an ARM phone cannot answer in time and system_server dies
     * ("Error granting/upgrading runtime permissions", zygote exit 137). On: services.jar is patched so the wait returns at
     * once (see [WatchdogPatch]) and dex2oat is kept from recompiling the patched jar ([Dex2oatSkip]). Applies at the next full boot.
     */
    val skipPermissionWait: Boolean = false,
    /**
     * Added for AEmulator Plus (2026-11-01). Android 14+ only, off by default. On: the engine prepares an ART boot image
     * the guest can load in place ([CcBootImage]: the firmware's image rebuilt for this runtime, or one built from
     * scratch for a firmware that ships none, as a GSI does). Off: nothing is built or patched and zygote is told to run
     * without a boot image (imageless: slower start-up, but nothing of the image can fail). Applies at the next full VM boot.
     */
    val useArtBootImage: Boolean = false,
    /**
     * Android 5.0+: dex2oat is replaced by a stub that always fails, so nothing is compiled in the guest ([Dex2oatDisable]).
     * Optional and risky (crashes, glitches, firmware that needs a boot image cannot start). Applies at the next full VM boot.
     */
    val disableDex2oat: Boolean = false,
    /** Added for AEmulator Plus (2026-12-03): spoofed battery ([BatteryTech.id], blank = the firmware's own). */
    val batteryTech: String = "",
    /** Battery temperature in tenths of a degree C; [BatterySpoof.AUTO_TEMP] = not spoofed. */
    val batteryTempC10: Int = BatterySpoof.AUTO_TEMP,
    /** Battery voltage in mV; 0 = not spoofed. */
    val batteryMv: Int = 0,
    /** Battery design capacity in mAh (the "size" and power profile); 0 = not spoofed. */
    val batteryMah: Int = 0,
    /** Battery charge cycle count; -1 = not spoofed. */
    val batteryCycles: Int = -1,
    /** Screen diagonal in tenths of an inch (turns the resolution into the reported pixels per inch); 0 = not spoofed. */
    val screenDiagonal10: Int = 0,
    /** HDR types the display claims ([HdrSupport.id]); blank = none. */
    val hdr: String = "",
    /** Android Verified Boot state ([AvbState.id]); default "stock" (nothing changed). Applies at the next boot (API 23+). */
    val avbState: String = AvbState.STOCK.id,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("width", width).put("height", height).put("density", density)
        .put("gpu", gpu).put("hwui", hwui).put("jit", jit).put("fullDexopt", fullDexopt).put("fbHz", fbHz)
        .put("touchHz", touchHz).put("netProxy", netProxy).put("netDebug", netDebug).put("vpn", vpn).put("socks", socks).put("socksHost", socksHost).put("socksPort", socksPort).put("socksUser", socksUser).put("socksPass", socksPass).put("proxyType", proxyType).put("adbNet", adbNet).put("lowRam", lowRam).put("memoryMode", memoryMode).put("selinuxMode", selinuxMode)
        .put("showFrame", showFrame).put("showNavBar", showNavBar)
        .put("hideMenuButton", hideMenuButton)
        .put("navButtons", NavControls.encode(NavControls.parse(navButtons)))
        .put("trackball", trackball).put("trackballDpad", trackballDpad)
        .put("trackballStepDp", trackballStepDp.coerceIn(4, 48))
        .put("vrHeadset", vrHeadset).put("vrHeadsetType", vrHeadsetType)
        .put("dexEmulation", dexEmulation).put("dexConnected", dexConnected).put("dexConnectionType", dexConnectionType)
        .put("desktopModeEmulation", desktopModeEmulation).put("desktopModeEnabled", desktopModeEnabled)
        .put("mouse", mouse).put("keyboard", keyboard).put("keypad", keypad).put("spen", spen).put("xperiaPlay", xperiaPlay).put("gamepad", gamepad)
        .put("keepScreenOn", keepScreenOn).put("showLed", showLed).put("translate32", translate32).put("a32Jit", a32Jit).put("mtMode", mtMode).put("legacyEngine", legacyEngine)
        .put("vibration", vibration)
        .put("hostBattery", hostBattery)
        .put("folderShare", folderShare)
        .put("camera", camera)
        .put("cameraSpec", CameraSpec.parse(cameraSpec).encode())
        .put("microphone", microphone)
        .put("fingerprint", fingerprint)
        .put("bluetooth", bluetooth)
        .put("bluetoothEmulated", bluetoothEmulated)
        .put("nfc", nfc).put("nfcMode", nfcMode)
        .put("gps", gps).put("gpsFix", gpsFix)
        .put("hwCodec", hwCodec)
        .put("sfTombstone", sfTombstone)
        .put("rootMethod", rootMethod.id)
        .put("motionSensors", motionSensors).put("disableSensors", disableSensors).put("guestNavBar", guestNavBar).put("gyroLock", gyroLock).put("hostResolution", hostResolution).put("skinResolution", skinResolution).put("splash", splash).put("bootAnim", bootAnim).put("screenshotDir", ScreenshotDest.normalize(screenshotDir)).put("scale1x", scale1x)
        .apply { if (skinId != null) put("skinId", skinId) }
        .put("skipSetupWizard", skipSetupWizard)
        .put("disableGoogleApps", disableGoogleApps)
        .put("sdSource", sdSource).put("sdSizeMb", sdSizeMb).put("sdDir", sdDir).put("sdImage", sdImage).put("sdBrand", sdBrand).put("sdKind", sdKind)
        .put("ramMb", ramMb).put("storageGb", storageGb).put("storageType", storageType).put("ramType", ramType).put("spoofTreble", spoofTreble).put("spoofSar", spoofSar).put("batteryTech", batteryTech).put("batteryTempC10", batteryTempC10).put("batteryMv", batteryMv).put("batteryMah", batteryMah).put("batteryCycles", batteryCycles).put("screenDiagonal10", screenDiagonal10).put("hdr", hdr).put("radio", radio).put("imei", imei).put("serial", serial).put("bootProps", bootProps).put("kernel", kernel).put("kernelBranch", kernelBranch).put("kernelCommit", kernelCommit).put("kernelUser", kernelUser).put("kernelHost", kernelHost).put("kernelCompiler", kernelCompiler).put("kernelBuild", kernelBuild).put("kernelFlags", kernelFlags).put("kernelDate", kernelDate).put("baseband", baseband).put("networkType", networkType).apply { if (cdma != null) put("cdma", cdma) }.put("qemuArgs", qemuArgs).put("straceServices", straceServices)
        .put("hardware", hardware)
        .put("soc", soc).apply { if (socCustom != null) put("socCustom", socCustom.toJson()) }
        .put("wifi", wifi).put("wifiSsid", wifiSsid).put("wifiPassword", wifiPassword).put("wifiSecurity", wifiSecurity.id).put("wifiAutoConnect", wifiAutoConnect).put("wifiSpeed", wifiSpeed).put("wifiBand", wifiBand.id).put("wifiStandard", wifiStandard.id)
        .put("sim", sim.toJson()).put("sim2", sim2.toJson()).put("dualSim", dualSim).put("autoRouteInterVm", autoRouteInterVm)
        .put("wifiSignal", wifiSignal)
        .put("wifiExtra", JSONArray(wifiExtra.map { it.toJson() }))
        .put("thermalPassthrough", thermalPassthrough).put("thermalTemp", thermalTemp ?: JSONObject.NULL)
        .put("disableWatchdog", disableWatchdog)
        .put("glTrace", glTrace)
        .put("vulkan", vulkan)
        .put("skipPermissionWait", skipPermissionWait)
        .put("useArtBootImage", useArtBootImage)
        .put("disableDex2oat", disableDex2oat)
        .put("bootState", AvbState.fromId(avbState).id)

    companion object {
        const val NAV_DEFAULT = "back,home,recents,menu"
        val NAV_ALL = listOf("back", "home", "recents", "menu", "search", "voldown", "volup", "power", "dpad")

        /** Luhn-valid sample IMEI from the standard; the guest has no real modem */
        const val DEFAULT_IMEI = "490154203237518"

        /** Serial the guest sees when none is set (what the property template always used) */
        const val DEFAULT_SERIAL = "0123456789abcdef"

        /** Characters allowed in a serial: safe for adb, Build.SERIAL and property values (max 91 bytes). */
        const val SERIAL_MAX = 32
        /** Most lines / bytes of the extra boot properties (a value is at most 91 bytes, like any property). */
        const val BOOT_PROPS_LINES = 64
        private val PROP_KEY = Regex("[A-Za-z0-9_.\\-]{1,64}")

        /** Keeps the well-formed `key=value` lines (comments and blanks go), at most [BOOT_PROPS_LINES], values of up to 91 bytes. */
        fun parseBootProps(text: String): LinkedHashMap<String, String> {
            val out = LinkedHashMap<String, String>()
            for (raw in text.lineSequence()) {
                val ln = raw.trim()
                if (ln.isEmpty() || ln.startsWith("#")) continue
                val i = ln.indexOf('=')
                if (i <= 0) continue
                val k = ln.substring(0, i).trim()
                val v = ln.substring(i + 1).trim()
                if (!PROP_KEY.matches(k) || v.toByteArray().size > 91 || v.any { it.code < 32 }) continue
                out[k] = v
                if (out.size >= BOOT_PROPS_LINES) break
            }
            return out
        }
        fun cleanBootProps(text: String): String = parseBootProps(text).entries.joinToString("\n") { "${it.key}=${it.value}" }

        /** Suggested ro.hardware values for the settings menu (any other value can be typed). */
        val HARDWARE_PRESETS = listOf("goldfish", "ranchu", "qcom")

        /** Characters allowed in ro.hardware: it names HAL libraries (gralloc.<hw>.so, init.<hw>.rc), so no path or shell characters. */
        const val HARDWARE_MAX = 32
        fun cleanHardware(v: String): String =
            v.filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-' || it == '.' }.take(HARDWARE_MAX)

        /**
         * Release shown when no kernel version is set (a typed one or the one imported from boot.img always wins): a fake, realistic-looking
         * release per Android version, never the host's real one. Before GKI (Android 11 and older) it is the newest kernel line that
         * Android version's common kernels supported (Gingerbread 2.6.35, ICS 3.0, Jelly Bean 3.4, KitKat 3.10, Lollipop/Marshmallow 3.18,
         * Nougat 4.4, Oreo 4.9, Pie 4.14, Android 10 4.19, Android 11 5.4); from Android 12 on a GKI release. The 6.6 / 6.12 / 6.18 ones are
         * >= 6.2, which a 32-bit-only userspace's netd refuses (see GuestRunner); those firmwares need a kernel set by hand.
         * A Nexus Q tree (stock or CyanogenMod: ro.product.model = "Nexus Q") keeps the 3.0.31 it was built for.
         */
        fun defaultKernel(api: Int = 0, root: java.io.File? = null): String = when {
            isNexusQ(root) -> "3.0.31-g9f818de"   // the Nexus Q (ICS 4.0.x) needs its own 3.0.31
            api >= 37 -> "6.18.21-android17-5-gedb80646c73d-ab16663371-4k"
            api == 36 -> "6.12.69-android16-6-g5fd39602326e-ab16372235-4k"
            api == 35 -> "6.6.30-android15-7-gbb616d66d8a9-ab11968886"
            api == 34 -> "6.1.99-android14-11-gd7dac4b14270-ab12946699"
            api == 33 -> "5.10.107-android13-4-00003-g777901393eee-ab8910922"
            api >= 31 -> "5.10.43-android12-9-00027-gaae44f81e3f5-ab7748709"
            api == 30 -> "5.4.86-g3f7c1e9a5d24"
            api == 29 -> "4.19.157-g8b2d5f0a3c71"
            api == 28 -> "4.14.117-g1e6a9c4f8b30"
            api >= 26 -> "4.9.186-g5d0e3a7b1c92"
            api >= 24 -> "4.4.205-g2f8b7d1c6e49"
            api >= 21 -> "3.18.140-g9c3f6a2e1d87"
            api >= 19 -> "3.10.108-g4a1c7e9d2b05"
            api >= 16 -> "3.4.113-g7e2d1b8f3a46"
            api >= 14 -> "3.0.101-g6fb96c9d1a2e"
            api >= 9 -> "2.6.35.7-g8ca2f0d"
            api == 8 -> "2.6.32.9-00124-gf1a8bb2"
            else -> "2.6.29-00479-g3c7df37"
        }

        const val DEFAULT_KERNEL_DATE = "Thu Jan 1 00:00:00 UTC 2026"
        private val BUILD_PROP_FILES = listOf("system/build.prop", "build.prop", "vendor/build.prop", "odm/etc/build.prop", "product/etc/build.prop",
            "system/default.prop", "default.prop")
        /**
         * Build date for /proc/version when none is set: the guest's own compile date (ro.build.date, else ro.build.date.utc) out of the
         * build.prop files of the tree [root]; [DEFAULT_KERNEL_DATE] when missing or unreadable.
         */
        private fun treeProp(root: java.io.File, k: String): String? = BUILD_PROP_FILES.firstNotNullOfOrNull { f ->
            runCatching { PropArea.parseProps(java.io.File(root, f).readText())[k]?.trim()?.takeIf { it.isNotEmpty() } }.getOrNull()
        }
        /** True for a Nexus Q firmware: its build.prop says ro.product.model=Nexus Q (stock and CyanogenMod steelhead alike). */
        fun isNexusQ(root: java.io.File?): Boolean = root != null && treeProp(root, "ro.product.model").equals("Nexus Q", ignoreCase = true)

        fun guestBuildDate(root: java.io.File?): String {
            if (root == null) return DEFAULT_KERNEL_DATE
            fun prop(k: String) = treeProp(root, k)
            prop("ro.build.date")?.let { d -> cleanText(d, 40).replace(Regex("\\s+"), " ").takeIf { Regex("\\b(19|20)\\d\\d\\b").containsMatchIn(it) }?.let { return it } }
            prop("ro.build.date.utc")?.toLongOrNull()?.takeIf { it > 0 }?.let { utc ->
                runCatching {
                    java.text.SimpleDateFormat("EEE MMM d HH:mm:ss 'UTC' yyyy", java.util.Locale.US)
                        .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date(utc * 1000))
                }.getOrNull()?.let { return it }
            }
            return DEFAULT_KERNEL_DATE
        }
        /**
         * Changed 2026-11-28: the baseband version a VM reports when none is set (was "AEmulator"): 1.00.<guest API level, 2 digits>.<the last
         * part of the app's version, "0.0.0.3.17" -> 17>, e.g. 1.00.37.17 or 1.00.09.17.
         */
        fun defaultBaseband(api: Int): String = "1.00.${api.toString().padStart(2, '0')}.${app.aemu.BuildConfig.VERSION_NAME.substringAfterLast('.')}"
        const val KERNEL_MAX = 120
        const val BASEBAND_MAX = 64

        /** Single line of printable ASCII (no newline, so /proc/version and property values stay well-formed). */
        private fun cleanLine(v: String, max: Int): String = v.filter { it in ' '..'~' }.take(max)
        fun cleanKernel(v: String): String = cleanLine(v, KERNEL_MAX)
        /**
         * The kernel setting itself: a full "Linux version ..." line is kept up to [BANNER_MAX] (real banners are 130-180 characters, and the
         * [KERNEL_MAX] cap cut off the build counter, flags and date at their end: /proc/version and uname -v lost the date); a plain release is
         * capped as before.
         */
        fun cleanKernelField(v: String): String = if (v.trimStart().startsWith("Linux version")) cleanBanner(v) else cleanKernel(v)
        /** Longest linux_banner line read from a kernel image (the importer's own scan stops at the same length). */
        const val BANNER_MAX = 512
        /** A whole linux_banner read from a kernel: printable ASCII, but not cut at [KERNEL_MAX], which would drop the build date at its end. */
        fun cleanBanner(v: String): String = cleanLine(v, BANNER_MAX)
        const val TOKEN_MAX = 32
        /** Release/user/host pieces: letters, digits and . _ - + only, so the line stays parseable ("Linux version REL (user@host)") */
        fun cleanToken(v: String, max: Int): String = v.filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '.' || it == '_' || it == '-' || it == '+' }.take(max)
        /** Free text piece of /proc/version: printable ASCII without parentheses or # */
        /** Compiler text keeps its own parentheses (real banners: "gcc version 4.4.3 (GCC) "), only # is dropped */
        fun cleanCompiler(v: String): String = cleanLine(v, 80).filter { it != '#' }.trim()
        fun cleanText(v: String, max: Int): String = cleanLine(v, max).filter { it != '(' && it != ')' && it != '#' }.trim()
        fun cleanBaseband(v: String): String = cleanLine(v, BASEBAND_MAX)

        /** Release part for uname -r: the word after "Linux version " if a full line was typed, else the first token. */
        fun kernelRelease(v: String, api: Int = 0, root: java.io.File? = null): String {
            val t = cleanKernel(v).trim().removePrefix("Linux version").trim()
            return t.substringBefore(' ').ifEmpty { defaultKernel(api, root) }
        }

        private fun isFullLine(v: String) = cleanKernelField(v).trim().startsWith("Linux version")
        /** True when any kernel setting differs from the default, so uname -r / /proc/version must be composed */
        fun kernelCustom(s: VmSettings): Boolean = listOf(s.kernel, s.kernelBranch, s.kernelCommit, s.kernelUser, s.kernelHost,
            s.kernelCompiler, s.kernelBuild, s.kernelFlags, s.kernelDate).any { it.isNotBlank() }
        /** uname -r: base release + "-branch" + "-g<commit>" (a full typed line wins and is used unchanged) */
        fun kernelRelease(s: VmSettings, api: Int = 0, root: java.io.File? = null): String {
            val base = kernelRelease(s.kernel, api, root)
            if (isFullLine(s.kernel)) return base
            return base + (if (s.kernelBranch.isNotBlank()) "-" + s.kernelBranch.trim('-') else "") +
                (if (s.kernelCommit.isNotBlank()) "-g" + s.kernelCommit.removePrefix("g") else "")
        }
        /** The "#<build> <flags> <date>" tail of a linux_banner (what uname -v shows): from the last " #<digits>" on. null when there is none. */
        private fun bannerTail(line: String): String? =
            Regex("""(?:^|\s)#\d+(?=\s|$)""").findAll(line).lastOrNull()?.let { line.substring(it.range.first).trim() }

        /**
         * Changed 2026-12-09: the version field of uname (uname -v), "#<build> <flags> <date>", composed here from the same settings as
         * [procVersion] so the two can no longer disagree (before, qemu printed a fixed "#1 SMP PREEMPT" without the date or the
         * flags/counter of the settings, and /proc/version a fixed 2018 line). A full "Linux version ..." line gives its own tail.
         */
        fun kernelVersion(s: VmSettings, buildDate: String = DEFAULT_KERNEL_DATE): String {
            if (isFullLine(s.kernel)) {
                // the full line is capped like the one in procVersion(v); the tail is what follows the compiler
                bannerTail(cleanKernelField(s.kernel).trim())?.let { return it }
            }
            val build = cleanToken(s.kernelBuild.removePrefix("#"), TOKEN_MAX).ifBlank { "1" }
            val flags = s.kernelFlags.ifBlank { "SMP PREEMPT" }
            val date = s.kernelDate.ifBlank { buildDate }
            return "#$build ${flags.trim()} $date".replace(Regex(" {2,}"), " ")
        }
        /** Whole /proc/version from all kernel settings; blank ones get the defaults ([buildDate] = [guestBuildDate] of the guest). */
        fun procVersion(s: VmSettings, api: Int = 0, buildDate: String = DEFAULT_KERNEL_DATE, root: java.io.File? = null): String {
            if (isFullLine(s.kernel)) return procVersion(s.kernel)
            val user = s.kernelUser.ifBlank { "kleaf" }; val host = s.kernelHost.ifBlank { ".build-host" }
            // Nougat's Settings (DeviceInfoUtils.getFormattedKernelVersion) matches "(gcc.+? )": the compiler group must
            // start with "gcc" and end with a space before the closing parenthesis, as in real banners
            // ("(gcc version 4.9 (GCC) )"). Without it the regex fails and Settings shows the kernel version as unavailable.
            val cc = s.kernelCompiler.ifBlank { if (api >= 31) "Android clang version 14.0.7, LLD 14.0.7" else "gcc version 4.6" }.trim() + " "
            return "Linux version ${kernelRelease(s, api, root)} ($user@$host) ($cc) ${kernelVersion(s, buildDate)}".replace("  ", " ") + "\n"
        }

        /** Full /proc/version text for the setting. */
        fun procVersion(v: String): String {
            val t = cleanKernelField(v).trim()
            return if (t.startsWith("Linux version")) t + "\n"
            else "Linux version ${kernelRelease(t)} (kleaf@.build-host) (gcc version 4.6 ) #1 SMP PREEMPT Thu Jan 1 00:00:00 UTC 2026\n"
        }

        /** The service names of a "mediaserver, zygote" list (commas, blanks or both); only characters valid in a file name are kept. */
        fun straceNames(v: String): Set<String> =
            v.split(',', ' ', '\t', ';', '\n').map { n -> n.substringBefore(':').filter { it.isLetterOrDigit() && it.code < 128 || it == '_' || it == '-' || it == '.' } }
                .filter { it.isNotEmpty() && it != "." && it != ".." }.toCollection(LinkedHashSet())

        /** Modified for AEmulator Plus (2026-11-29): the names of that list written with ":all" ("zygote:all"): the native runner then traces
         *  EVERY system call of the service and of what it forks (apps, for zygote), not only the ones it intercepts itself (paths, ids ...). */
        fun straceAllNames(v: String): Set<String> =
            v.split(',', ' ', '\t', ';', '\n').filter { it.substringAfter(':', "").equals("all", ignoreCase = true) }
                .map { n -> n.substringBefore(':').filter { it.isLetterOrDigit() && it.code < 128 || it == '_' || it == '-' || it == '.' } }
                .filter { it.isNotEmpty() && it != "." && it != ".." }.toCollection(LinkedHashSet())

        /** the proxy's host name or IP literal: letters, digits, dots, dashes, colons (IPv6) and underscores, no spaces or slashes */
        fun cleanSocksHost(v: String): String = v.filter { it.isLetterOrDigit() || it == '.' || it == '-' || it == ':' || it == '_' }.take(253)

        fun cleanSerial(v: String): String = v.filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }.take(SERIAL_MAX)

        /** Random 16-char lowercase hex serial, like most real devices report. */
        fun randomSerial(): String = (1..16).joinToString("") { "0123456789abcdef"[(0..15).random()].toString() }

        /** Random Luhn-valid IMEI with a test TAC prefix. */
        fun randomImei(): String {
            val d = IntArray(14) { if (it < 2) intArrayOf(3, 5)[it] else (0..9).random() }
            var sum = 0
            for (i in 0 until 14) { var x = d[i]; if (i % 2 == 1) { x *= 2; if (x > 9) x -= 9 }; sum += x }
            return d.joinToString("") + ((10 - sum % 10) % 10)
        }

        fun fromJson(o: JSONObject?): VmSettings {
            if (o == null) return VmSettings()
            val d = VmSettings()
            return VmSettings(
                width = o.optInt("width", d.width),
                height = o.optInt("height", d.height),
                density = o.optInt("density", d.density),
                gpu = o.optBoolean("gpu", d.gpu),
                hwui = o.optBoolean("hwui", d.hwui),
                jit = o.optBoolean("jit", d.jit),
                fullDexopt = o.optBoolean("fullDexopt", d.fullDexopt),
                fbHz = o.optInt("fbHz", d.fbHz),
                touchHz = o.optInt("touchHz", d.touchHz),
                netProxy = o.optBoolean("netProxy", d.netProxy),
                netDebug = o.optBoolean("netDebug", d.netDebug),
                vpn = o.optBoolean("vpn", d.vpn),
                socks = o.optBoolean("socks", d.socks),
                socksHost = cleanSocksHost(o.optString("socksHost", d.socksHost)),
                socksPort = o.optInt("socksPort", d.socksPort).takeIf { it in 1..65535 } ?: d.socksPort,
                socksUser = o.optString("socksUser", d.socksUser).take(255),
                socksPass = o.optString("socksPass", d.socksPass).take(255),
                proxyType = app.aemu.socks.ProxyType.of(o.optString("proxyType", d.proxyType)).id,
                adbNet = o.optBoolean("adbNet", d.adbNet),
                lowRam = o.optBoolean("lowRam", d.lowRam),
                memoryMode = MemoryMode.parse(o.optString("memoryMode", d.memoryMode)).id,
                selinuxMode = SelinuxMode.parse(o.optString("selinuxMode", d.selinuxMode)).id,
                showFrame = o.optBoolean("showFrame", d.showFrame),
                showNavBar = o.optBoolean("showNavBar", d.showNavBar),
                hideMenuButton = o.optBoolean("hideMenuButton", d.hideMenuButton),
                navButtons = NavControls.encode(NavControls.parse(o.optString("navButtons", d.navButtons))),
                trackball = o.optBoolean("trackball", false),
                trackballDpad = o.optBoolean("trackballDpad", false),
                vrHeadset = o.optBoolean("vrHeadset", d.vrHeadset),
                vrHeadsetType = VrHeadsetType.byId(o.optString("vrHeadsetType", d.vrHeadsetType)).id,
                dexEmulation = o.optBoolean("dexEmulation", d.dexEmulation),
                dexConnected = o.optBoolean("dexConnected", d.dexConnected),
                dexConnectionType = DexConnectionType.byId(o.optString("dexConnectionType", d.dexConnectionType)).id,
                desktopModeEmulation = o.optBoolean("desktopModeEmulation", d.desktopModeEmulation),
                desktopModeEnabled = o.optBoolean("desktopModeEnabled", d.desktopModeEnabled),
                trackballStepDp = o.optInt("trackballStepDp", 18).coerceIn(4, 48),
                // "mouseKeyboard" is what older saves called the two together: both stay on for them
                mouse = o.optBoolean("mouse", o.optBoolean("mouseKeyboard", false)),
                keyboard = o.optBoolean("keyboard", o.optBoolean("mouseKeyboard", false)),
                keypad = o.optBoolean("keypad", false),
                spen = o.optBoolean("spen", false),
                xperiaPlay = o.optBoolean("xperiaPlay", false),
                gamepad = o.optBoolean("gamepad", false),
                keepScreenOn = o.optBoolean("keepScreenOn", d.keepScreenOn),
                showLed = o.optBoolean("showLed", d.showLed),
                vibration = o.optBoolean("vibration", d.vibration),
                hostBattery = o.optBoolean("hostBattery", d.hostBattery),
                folderShare = o.optBoolean("folderShare", d.folderShare),
                camera = o.optBoolean("camera", d.camera),
                cameraSpec = CameraSpec.parse(o.optString("cameraSpec", d.cameraSpec)).encode(),
                microphone = o.optBoolean("microphone", d.microphone),
                fingerprint = o.optBoolean("fingerprint", d.fingerprint),
                bluetooth = o.optBoolean("bluetooth", d.bluetooth),
                bluetoothEmulated = o.optBoolean("bluetoothEmulated", d.bluetoothEmulated),
                nfc = o.optBoolean("nfc", d.nfc),
                nfcMode = NfcMode.byId(o.optString("nfcMode", d.nfcMode)).id,
                gps = o.optBoolean("gps", d.gps),
                gpsFix = o.optString("gpsFix", d.gpsFix),
                hwCodec = o.optBoolean("hwCodec", d.hwCodec),
                sfTombstone = o.optBoolean("sfTombstone", d.sfTombstone),
                rootMethod = RootMethod.fromId(o.optString("rootMethod",
                    if (o.optBoolean("magisk")) RootMethod.MAGISK.id else d.rootMethod.id)),
                motionSensors = o.optBoolean("motionSensors", false),
                disableSensors = if (o.has("disableSensors")) o.optBoolean("disableSensors") else null,
                guestNavBar = o.optBoolean("guestNavBar", d.guestNavBar),
                gyroLock = GyroLock.sanitize(o.optInt("gyroLock", GyroLock.DISABLED)),
                hostResolution = o.optBoolean("hostResolution", false),
                skinId = o.optString("skinId", "").trim().takeIf { it.isNotEmpty() && it.length <= 80 },
                skinResolution = o.optBoolean("skinResolution", false),
                splash = o.optString("splash", "").takeIf { it == SplashScreens.NONE || SplashScreens.isOwnFile(it) }.orEmpty(),
                bootAnim = o.optString("bootAnim", "").takeIf { CustomBootAnimation.isOwnFile(it) }.orEmpty(),
                screenshotDir = ScreenshotDest.normalize(o.optString("screenshotDir", d.screenshotDir)),
                scale1x = o.optBoolean("scale1x", false),
                skipSetupWizard = o.optBoolean("skipSetupWizard", d.skipSetupWizard),
                disableGoogleApps = o.optBoolean("disableGoogleApps", false),
                mtMode = o.optInt("mtMode", d.mtMode),
                legacyEngine = o.optBoolean("legacyEngine", false),
                ramMb = o.optInt("ramMb", 0),
                storageGb = StorageSpoof.sanitizeGb(o.optInt("storageGb", 0)),
                spoofTreble = o.optBoolean("spoofTreble", false),
                spoofSar = o.optBoolean("spoofSar", false),
                storageType = StorageType.parse(o.optString("storageType", ""))?.id ?: "",
                sdSource = SdSource.parse(o.optString("sdSource", ""))?.id ?: "",
                sdSizeMb = SdCardSpoof.sanitizeMb(o.optInt("sdSizeMb", SdCardSpoof.DEFAULT_MB)),
                sdDir = o.optString("sdDir", "").trim().take(400),
                sdImage = o.optString("sdImage", "").trim().take(400),
                sdBrand = SdBrand.parse(o.optString("sdBrand", ""))?.id ?: "",
                sdKind = SdKind.parse(o.optString("sdKind", ""))?.id ?: "",
                ramType = RamType.parse(o.optString("ramType", ""))?.id ?: "",
                batteryTech = BatteryTech.parse(o.optString("batteryTech", ""))?.id ?: "",
                batteryTempC10 = BatterySpoof.sanitizeTemp(o.optInt("batteryTempC10", BatterySpoof.AUTO_TEMP)),
                batteryMv = BatterySpoof.sanitizeMv(o.optInt("batteryMv", 0)),
                batteryMah = o.optInt("batteryMah", 0).takeIf { it in 1..BatterySpoof.MAH_MAX } ?: 0,
                batteryCycles = BatterySpoof.sanitizeCycles(o.optInt("batteryCycles", -1)),
                screenDiagonal10 = DisplaySpoof.sanitizeDiagonal10(o.optInt("screenDiagonal10", 0)),
                hdr = HdrSupport.parse(o.optString("hdr", ""))?.id ?: "",
                radio = o.optBoolean("radio", true),
                translate32 = o.optBoolean("translate32", true),
                a32Jit = o.optBoolean("a32Jit", true),
                imei = o.optString("imei", ""),
                serial = cleanSerial(o.optString("serial", "")),
                bootProps = cleanBootProps(o.optString("bootProps", "")),
                kernel = cleanKernelField(o.optString("kernel", "")),
                kernelBranch = cleanToken(o.optString("kernelBranch", ""), TOKEN_MAX),
                kernelCommit = cleanToken(o.optString("kernelCommit", ""), 40),
                kernelUser = cleanToken(o.optString("kernelUser", ""), TOKEN_MAX),
                kernelHost = cleanToken(o.optString("kernelHost", ""), 64),
                kernelCompiler = cleanCompiler(o.optString("kernelCompiler", "")),
                kernelBuild = o.optString("kernelBuild", "").filter { it in '0'..'9' }.take(6),
                kernelFlags = cleanText(o.optString("kernelFlags", ""), 40),
                kernelDate = cleanText(o.optString("kernelDate", ""), 40),
                baseband = cleanBaseband(o.optString("baseband", "")),
                networkType = NetworkType.normalize(o.optInt("networkType", d.networkType)),
                cdma = if (o.has("cdma") && !o.isNull("cdma")) o.optBoolean("cdma") else null,
                qemuArgs = o.optString("qemuArgs", ""),
                straceServices = o.optString("straceServices", ""),
                hardware = cleanHardware(o.optString("hardware", "")),
                soc = SocProfiles.clean(o.optString("soc", "")),
                socCustom = SocSpec.fromJson(o.optJSONObject("socCustom")),
                wifi = o.optBoolean("wifi", d.wifi),
                wifiSsid = WifiEmu.cleanSsid(o.optString("wifiSsid", d.wifiSsid), WifiEmu.LONG_SSID_MIN_API).ifEmpty { WifiEmu.DEFAULT_SSID },
                wifiPassword = WifiEmu.cleanPassword(o.optString("wifiPassword", "")),
                wifiAutoConnect = o.optBoolean("wifiAutoConnect", true),
                wifiSpeed = WifiEmu.cleanSpeed(o.optString("wifiSpeed", "")),
                wifiBand = WifiBand.fromId(o.optString("wifiBand", "")),
                wifiStandard = WifiStandard.fromId(o.optString("wifiStandard", "")),
                wifiSecurity = WifiSecurity.fromId(o.optString("wifiSecurity", ""), if (o.optString("wifiPassword", "").isEmpty()) WifiSecurity.NONE else WifiSecurity.WPA2),
                sim = SimCard.fromJson(o.optJSONObject("sim")),
                sim2 = o.optJSONObject("sim2")?.let { SimCard.fromJson(it) } ?: d.sim2,
                dualSim = o.optBoolean("dualSim", false),
                autoRouteInterVm = o.optBoolean("autoRouteInterVm", d.autoRouteInterVm),
                wifiSignal = o.optInt("wifiSignal", d.wifiSignal).coerceIn(1, WifiEmu.MAX_BARS),
                wifiExtra = o.optJSONArray("wifiExtra")?.let { a -> (0 until minOf(a.length(), WifiEmu.MAX_EXTRA)).mapNotNull { a.optJSONObject(it)?.let(WifiNetworkDef::fromJson) } } ?: emptyList(),
                thermalPassthrough = o.optBoolean("thermalPassthrough", d.thermalPassthrough),
                thermalTemp = if (o.has("thermalTemp") && !o.isNull("thermalTemp")) o.optInt("thermalTemp").coerceIn(ThermalSysfs.MIN_MILLI_C, ThermalSysfs.MAX_MILLI_C) else null,
                disableWatchdog = o.optBoolean("disableWatchdog", d.disableWatchdog),
                glTrace = o.optBoolean("glTrace", d.glTrace),
                vulkan = o.optBoolean("vulkan", d.vulkan),
                skipPermissionWait = o.optBoolean("skipPermissionWait", d.skipPermissionWait),
                useArtBootImage = o.optBoolean("useArtBootImage", d.useArtBootImage),
                disableDex2oat = o.optBoolean("disableDex2oat", d.disableDex2oat),
                // "avbState" is the older key: every VM was saved with its default "green", which meant "change nothing"
                avbState = AvbState.fromId(o.optString("bootState",
                    o.optString("avbState").takeIf { it.isNotEmpty() && it != "green" } ?: d.avbState)).id,
            )
        }
    }
}

/** Служба гостя, которую мы запускаем вместо init. */
/** One extra emulated Wi-Fi network: name, WPA2 passphrase (blank = open) and bars. */
enum class WifiSecurity(val id: String) {
    NONE("none"), WPA2("wpa2"), WPA_WPA2("wpa"), WPA3("wpa3");
    companion object {
        fun fromId(id: String, fallback: WifiSecurity) = entries.firstOrNull { it.id == id } ?: fallback
    }
}

enum class WifiBand(val id: String) {
    GHZ24("24"), GHZ5("5"), DUAL("dual"), GHZ6("6");
    companion object {
        fun fromId(id: String) = entries.firstOrNull { it.id == id } ?: GHZ24
    }
}

enum class WifiStandard(val id: String) {
    AUTO("auto"), N("n"), AC("ac"), AX("ax"), BE("be");
    companion object {
        fun fromId(id: String) = entries.firstOrNull { it.id == id } ?: AUTO
    }
}

data class WifiNetworkDef(val ssid: String = "", val password: String = "", val signal: Int = WifiEmu.MAX_BARS, val security: WifiSecurity = WifiSecurity.WPA2, val speed: String = "",
                          val band: WifiBand = WifiBand.GHZ24, val standard: WifiStandard = WifiStandard.AUTO) {
    fun toJson(): JSONObject = JSONObject().put("ssid", ssid).put("password", password).put("signal", signal).put("security", security.id).put("speed", speed).put("band", band.id).put("standard", standard.id)
    companion object {
        fun fromJson(o: JSONObject) = WifiNetworkDef(
            WifiEmu.cleanSsid(o.optString("ssid", ""), WifiEmu.LONG_SSID_MIN_API), WifiEmu.cleanPassword(o.optString("password", "")),
            o.optInt("signal", WifiEmu.MAX_BARS).coerceIn(1, WifiEmu.MAX_BARS),
            WifiSecurity.fromId(o.optString("security", ""), if (o.optString("password", "").isEmpty()) WifiSecurity.NONE else WifiSecurity.WPA2),
            WifiEmu.cleanSpeed(o.optString("speed", "")),
            WifiBand.fromId(o.optString("band", "")), WifiStandard.fromId(o.optString("standard", "")))
    }
}

data class GuestService(
    val name: String,
    val argv: List<String>,
    /** сокеты init: имя → права (например "zygote" → "0666") */
    val sockets: Map<String, String> = emptyMap(),
    val uid: Int = 0,
    val gid: Int = 0,
    /** ждать появления этого сокета перед следующей службой */
    val waitSocket: String? = null,
    val delayMs: Long = 0,
    val restart: Boolean = false,
    /** вендорский демон: если упадёт — не страшно */
    val optional: Boolean = false,
    /** not started at boot: the guest asks for it with ctl.start (a service outside init's started classes) */
    val onDemand: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("optional", optional).put("onDemand", onDemand)
        .put("name", name)
        .put("argv", JSONArray(argv))
        .put("sockets", JSONObject(sockets as Map<*, *>))
        .put("uid", uid).put("gid", gid)
        .put("waitSocket", waitSocket ?: JSONObject.NULL)
        .put("delayMs", delayMs).put("restart", restart)

    companion object {
        fun fromJson(o: JSONObject): GuestService {
            val argv = o.getJSONArray("argv").let { a -> List(a.length()) { a.getString(it) } }
            val socks = o.optJSONObject("sockets")?.let { s -> s.keys().asSequence().associateWith { s.getString(it) } } ?: emptyMap()
            return GuestService(
                name = o.getString("name"),
                argv = argv,
                sockets = socks,
                uid = o.optInt("uid", 0),
                gid = o.optInt("gid", 0),
                waitSocket = if (o.isNull("waitSocket")) null else o.optString("waitSocket"),
                delayMs = o.optLong("delayMs", 0),
                restart = o.optBoolean("restart", false),
                optional = o.optBoolean("optional", false),
                onDemand = o.optBoolean("onDemand", false),
            )
        }
    }
}

/**
 * Импортированный образ прошивки. Всё, что нужно для запуска, выводится из самой прошивки
 * при импорте (build.prop, init*.rc, состав /system) — никаких захардкоженных профилей устройств.
 */
data class GuestImage(
    val id: String,
    val name: String,
    val release: String,
    val api: Int,
    val brand: String,
    val model: String,
    val skin: String,
    val engine: Engine,
    val abi: String = "armeabi-v7a",
    /**
     * Instruction set of the firmware's own programs (see [GuestArch]); detected at import from the ELF files, so it
     * also holds for a firmware whose ro.product.cpu.abi says something else. Picks the translator and the
     * architecture's guest-side helper libraries; the engine stays the universal one.
     */
    val arch: GuestArch = GuestArch.ARM,
    val bootclasspath: String,
    val exports: Map<String, String>,
    val dirs: List<String>,
    val services: List<GuestService>,
    val sdcardPath: String,
    /** тома из storage_list.xml, которыми управляет vold (не эмулируемые): о них должна знать заглушка vold */
    val volumes: List<String> = emptyList(),
    val settings: VmSettings,
    val createdAt: Long,
    val sizeBytes: Long = 0,
    val sourceName: String = "",
    val runtime: String = "dalvik",
    val warnings: List<String> = emptyList(),
    val lastBootMs: Long = 0,
    val bootCount: Int = 0,
    /** версия анализатора, которым построен профиль; устаревший профиль пересчитывается перед запуском */
    val profileVersion: Int = 0,
    /** container: id of the image whose /system this one shares (its own /data, card and settings) */
    val baseId: String = "",
    /** ro.build.id of the firmware (e.g. LCA43), shown next to the Android version */
    val buildId: String = "",
    /** Minor SDK level from ro.build.version.sdk_minor / sdk_full (e.g. 1 for SDK 36.1 / Android 16 QPR2+). */
    val apiMinor: Int = 0,
    /** Export-author note: consumed only after a reported, stable normal boot. */
    val oneTimeNote: String = "",
) {
    val displayVersion: String get() = (if (CastOs.isSkin(skin) || UbuntuTouch.isSkin(skin)) skin else "Android $release (API $api)") + if (buildId.isNotBlank()) " (Build $buildId)" else ""

    /** True when the guest runs without any sensors (the user's choice, else automatic; see [SensorHalApi.sensorsOff]). */
    val sensorsOff: Boolean get() = sensorsOff(settings)
    fun sensorsOff(s: VmSettings): Boolean = SensorHalApi.sensorsOff(s.disableSensors, api, skin, brand, model)

    /** Движок с учётом выбора пользователя. */
    fun effective(binder64: Boolean = false): GuestImage = copy(engine = when {
        // x86-32 up to 7.x: the universal engine has a translator for it (libqemu_aemuplus_x86.so); no 2.x fallback
        arch == GuestArch.X86 && api < GuestArch.X86.n64MinApi -> Engine.KK
        // Added for AEmulator Plus (2026-11-04): x86-32 from 8.0 and x86-64 (5.0+) run on the native engine, whose runner starts
        // libqemu_i386.so / libqemu_x86_64.so for the firmware's programs the way it starts libqemu_arm.so for a 32-bit ARM one
        arch.foreign -> Engine.N64
        abi == "arm64-v8a" -> Engine.N64
        settings.legacyEngine && api < 14 -> Engine.GB
        // a 32-bit firmware of 8.0+, or an older one built for the 64-bit binder structs (Android Things 1.0, ...): the
        // universal engine's binder daemon speaks protocol 7 only
        settings.translate32 && (api >= 26 || binder64) && abi.startsWith("armeabi") -> Engine.N64
        else -> Engine.KK
    })

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("release", release).put("api", api)
        .put("brand", brand).put("model", model).put("skin", skin)
        .put("engine", engine.id).put("abi", abi).put("arch", arch.id)
        .put("bootclasspath", bootclasspath)
        .put("exports", JSONObject(exports as Map<*, *>))
        .put("dirs", JSONArray(dirs))
        .put("services", JSONArray(services.map { it.toJson() }))
        .put("sdcardPath", sdcardPath)
        .put("volumes", JSONArray(volumes))
        .put("settings", settings.toJson())
        .put("createdAt", createdAt).put("sizeBytes", sizeBytes)
        .put("sourceName", sourceName).put("runtime", runtime)
        .put("warnings", JSONArray(warnings))
        .put("lastBootMs", lastBootMs).put("bootCount", bootCount)
        .put("profileVersion", profileVersion)
        .put("baseId", baseId)
        .put("buildId", buildId)
        .put("apiMinor", apiMinor)
        .put("oneTimeNote", OneTimeVmNote.normalize(oneTimeNote))

    companion object {
        fun fromJson(o: JSONObject): GuestImage {
            val ex = o.optJSONObject("exports")
            val exports = ex?.keys()?.asSequence()?.associateWith { ex.getString(it) } ?: emptyMap()
            val dirs = o.optJSONArray("dirs")?.let { a -> List(a.length()) { a.getString(it) } } ?: emptyList()
            val svcs = o.optJSONArray("services")?.let { a -> List(a.length()) { GuestService.fromJson(a.getJSONObject(it)) } } ?: emptyList()
            val warn = o.optJSONArray("warnings")?.let { a -> List(a.length()) { a.getString(it) } } ?: emptyList()
            return GuestImage(
                id = o.getString("id"),
                name = o.optString("name", "Android"),
                release = o.optString("release", "?"),
                api = o.optInt("api", 19),
                brand = o.optString("brand", ""),
                model = o.optString("model", ""),
                skin = o.optString("skin", "AOSP"),
                engine = Engine.byId(o.optString("engine")),
                abi = o.optString("abi", "armeabi-v7a"),
                arch = GuestArch.byId(o.optString("arch", "arm")),
                bootclasspath = o.optString("bootclasspath", ""),
                exports = exports,
                dirs = dirs,
                services = svcs,
                sdcardPath = o.optString("sdcardPath", "/mnt/sdcard"),
                volumes = o.optJSONArray("volumes")?.let { a -> List(a.length()) { a.getString(it) } } ?: emptyList(),
                settings = VmSettings.fromJson(o.optJSONObject("settings")),
                createdAt = o.optLong("createdAt", 0),
                sizeBytes = o.optLong("sizeBytes", 0),
                sourceName = o.optString("sourceName", ""),
                runtime = o.optString("runtime", "dalvik"),
                warnings = warn,
                lastBootMs = o.optLong("lastBootMs", 0),
                bootCount = o.optInt("bootCount", 0),
                profileVersion = o.optInt("profileVersion", 0),
                baseId = o.optString("baseId", ""),
                buildId = o.optString("buildId", ""),
                apiMinor = o.optInt("apiMinor", 0).coerceAtLeast(0),
                oneTimeNote = OneTimeVmNote.normalize(o.optString("oneTimeNote", "")),
            )
        }
    }
}
