/* Added for AEmulator Plus, 2026-12-21: KaiOS firmware (feature phones: Nokia 2780 Flip, 8110 4G, 6300 4G...). GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.io.File

/**
 * KaiOS is the Firefox OS (B2G) lineage carried on feature phones. Two generations are in the wild:
 *
 *  - **KaiOS 2.x** (Gecko 48, Android 4.4-era Gonk, no Treble): the same userland as Firefox OS 2.x. It boots through the Firefox OS
 *    path ([FirefoxOs], `GuestVm.doMmi`); this object only gives it its own name and the screen of the phones it is made for.
 *  - **KaiOS 3.x** (Gecko 84, Android 10 base, Treble): a real Android 10 userland (hwservicemanager, HIDL HALs in /vendor/bin/hw,
 *    bionic, apex, netd, audioserver, 32-bit ARM) with no zygote, no system_server and no SurfaceFlinger. `/system/bin/b2g.sh`
 *    starts Gecko (`/system/b2g/b2g`), next to three small Gonk helpers (gonkservices, gonksched, fakeappops) and the Rust `api-daemon`
 *    that serves the device APIs to Gaia's web apps (contacts, settings, telephony...). The sample this was written against is the
 *    Nokia 2780 Flip (`WND`, Qualcomm QM215 / MSM8937 board, 00.2238.20.13, Gecko 84.0.3).
 *
 * The generic Android plan cannot start a KaiOS 3 tree (it asks for a zygote and a SurfaceFlinger that are not there), and the
 * framework-less path of Firefox OS starts only binderd + servicemanager (no hwbinder, so none of the HALs Gecko's display and audio
 * go through). `GuestVm.doKaiOs` is the third way: the Treble service managers and HALs of the tree's own init (taken from the
 * generic plan, with the engine's composer / allocator in place of the board's, exactly as for an Android 10 phone), then the KaiOS
 * helpers, then Gecko. This object supplies what that path needs:
 *  - recognising the tree ([isKaiOs], [isTreble]) and naming it ([skin]: "KaiOS 3.0");
 *  - the service list ([plan]) and the program that is started ([service]);
 *  - the keypad (the phone has no touch screen: [KEYLAYOUT]).
 */
object KaiOs {
    const val SKIN = "KaiOS"

    private const val B2G_DIR = "system/b2g"

    /**
     * The 32-bit ARM translator of a KaiOS 3 tree: libqemu_arm.so with setsockopt(SO_MARK) accepted, without which netd refuses every
     * TCP connection (tools/patch_qemu_arm_so_mark.py). Other firmware keeps libqemu_arm.so.
     */
    const val TRANSLATOR = "libqemu_kaios.so"

    /**
     * The phone's port that stands for the guest's loopback port 80 (AEMU64_PORT80, native/guest64/29/run64.c). api-daemon serves the
     * apps there, and a program of the phone may hold 80. A free port, the same for every service while the app's process lives.
     */
    val loopbackPort80: Int by lazy { java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort } }

    /**
     * The phones KaiOS is made for have a 2.4" - 2.8" QVGA panel. Gaia lays out for 240x320 CSS pixels at a device pixel ratio of 1, which
     * Gecko takes from the panel's dpi; 160 dpi is the mdpi step, so the ratio comes out exactly 1 (see [FirefoxOs.displayEnv]).
     */
    const val DEFAULT_WIDTH = 240
    const val DEFAULT_HEIGHT = 320
    const val DEFAULT_DENSITY = 160

    /** The init service of Gecko, as init.b2g.rc names it. */
    const val SERVICE = "b2g"

    /** Gecko's launcher and its library are in the tree (the same test as Firefox OS: both generations ship `/system/b2g/b2g`). */
    private fun hasGecko(root: File): Boolean =
        File(root, "$B2G_DIR/b2g").isFile &&
            (File(root, "$B2G_DIR/libxul.so").isFile || File(root, "$B2G_DIR/application.ini").isFile)

    /**
     * KaiOS rather than Firefox OS: Gecko plus a mark KaiOS Technologies left. Any one of them is enough, because a repacked or
     * partial dump loses some: the vendor line of application.ini (`Vendor=KAIOS`), the `/system/kaios` directory (api-daemon,
     * updater, kota.json), the api-daemon start script, or a KaiOS Store app in the web-app folder.
     */
    fun isKaiOs(root: File): Boolean {
        if (!hasGecko(root)) return false
        val vendor = runCatching { FirefoxOs.parseIni(File(root, "$B2G_DIR/application.ini").readText(Charsets.UTF_8))["Vendor"] }.getOrNull()
        if (vendor != null && vendor.equals("KAIOS", ignoreCase = true)) return true
        if (File(root, "system/kaios").isDirectory) return true
        if (File(root, "system/bin/api-daemon.sh").isFile) return true
        return File(root, "$B2G_DIR/webapps").listFiles().orEmpty().any { it.name.startsWith("kaios-") }
    }

    /**
     * KaiOS 3.x: a Treble Android userland under Gecko. Its init has a hwservicemanager and the HALs are programs in
     * /vendor/bin/hw (in an imported tree `system/vendor` leads to the same directory). 2.x has none of these and takes the Firefox OS path.
     */
    fun isTreble(root: File): Boolean =
        isKaiOs(root) && File(root, "system/bin/hwservicemanager").isFile

    /** Gecko milestone of the build ("84.0.3"): platform.ini [Build] Milestone, else application.ini [App] Version. */
    fun geckoMilestone(root: File): String? = FirefoxOs.geckoMilestone(root)

    /**
     * The KaiOS release a Gecko milestone belongs to. KaiOS 2.0 and 2.5 are both Gecko 48 (the milestone cannot tell them apart; the
     * name says 2.5, which almost every 2.x phone in use runs), KaiOS 3.0 and 3.1 are both Gecko 84. Null for another milestone.
     */
    internal fun releaseFor(milestone: String?): String? {
        val major = milestone?.trim()?.split('.')?.firstOrNull()?.toIntOrNull() ?: return null
        return when (major) {
            48 -> "2.5"
            84 -> "3.0"
            else -> null
        }
    }

    /** "KaiOS 3.0" for a KaiOS tree (just "KaiOS" when the release is not known), else null. */
    fun skin(root: File): String? {
        if (!isKaiOs(root)) return null
        val release = releaseFor(geckoMilestone(root))
        return if (release != null) "$SKIN $release" else SKIN
    }

    fun isSkin(skin: String?): Boolean = skin != null && skin.startsWith(SKIN)

    /** What init.b2g.rc starts for Gecko: /system/bin/b2g.sh (which sets LD_PRELOAD, LD_LIBRARY_PATH, GRE_HOME and runs /system/b2g/b2g) as root. */
    fun service(root: File): GuestService? {
        if (!isKaiOs(root)) return null
        val argv = if (File(root, "system/bin/b2g.sh").isFile) listOf("/system/bin/b2g.sh") else listOf("/system/bin/sh", "-c", INLINE_START)
        return GuestService(SERVICE, argv, uid = 0, gid = 0)
    }

    /** b2g.sh's environment inline, for a tree whose script is missing (a repacked tree): Treble layout, 32-bit. */
    private const val INLINE_START =
        "umask 0027; export TMPDIR=/data/local/tmp; mkdir -p \$TMPDIR; chmod 1777 \$TMPDIR; ulimit -n 8192; " +
            "export LD_PRELOAD=/system/b2g/libmozglue.so; " +
            "export LD_LIBRARY_PATH=/vendor/lib:/system/lib:/system/b2g:/apex/com.android.runtime/lib; " +
            "export GRE_HOME=/system/b2g; export MOZ_SANDBOX_CRASH_ON_ERROR=1; exec /system/b2g/b2g"

    /** The binder service stand-in (native/binder-stub): where it is in the app's assets and where it goes in the tree. */
    const val STUB_ASSET = "engines/kaios/aemu-binderstub"
    const val STUB_PATH = "system/bin/aemu-binderstub"

    /**
     * Binder services that are asked for and not there (name to interface descriptor): vold (never started here; apexd and Gecko ask),
     * wificond (no Wi-Fi) and imsservicemanager (no IMS). Each lookup of a missing one waits 5 s.
     */
    private val STUBBED = listOf("vold" to "android.os.IVold", "wificond" to "android.net.wifi.IWificond", "imsservicemanager" to "imsservicemanager")

    fun stubServices(root: File): List<GuestService> =
        if (!File(root, STUB_PATH).isFile) emptyList()
        else STUBBED.map { (name, descriptor) -> GuestService("aemu-$name", listOf("/$STUB_PATH", name, descriptor), uid = 0, gid = 0, optional = true) }

    /**
     * Programs of the Gonk layer of KaiOS 3 that init.b2g.rc starts (all `class main`, root), in the order they must be up:
     *  - gonkservices: the native services Gecko reaches over binder;
     *  - gonksched: the scheduler / process-priority helper b2gkillerd and Gecko talk to;
     *  - fakeappops: registers a permissive "appops" service, so the audio and camera servers' permission checks (which would
     *    otherwise wait for a system_server) answer at once. It is KaiOS's counterpart of Firefox OS's fakeperm (see [FirefoxOs.fakeperm]);
     *  - api-daemon: the Rust daemon behind Gaia's device APIs (/system/bin/api-daemon.sh sets up its directories and runs
     *    /system/kaios/api-daemon). It is started before Gecko, which connects to it while the system app loads.
     * Each exists only in a tree that has it: a program that is not there is not started.
     */
    internal val SUPPORT = listOf("fakeappops", "gonkservices", "gonksched")

    fun supportServices(root: File): List<GuestService> {
        val out = ArrayList<GuestService>()
        for (n in SUPPORT) {
            if (File(root, "system/bin/$n").isFile) out += GuestService(n, listOf("/system/bin/$n"), uid = 0, gid = 0, delayMs = 200, optional = true)
        }
        if (File(root, "system/bin/api-daemon.sh").isFile)
            out += GuestService("api-daemon", listOf("/system/bin/api-daemon.sh"), uid = 0, gid = 0, delayMs = 500, optional = true)
        return out
    }

    /**
     * Services of the generic Android plan that a KaiOS 3 tree must not get: there is no zygote or SurfaceFlinger to start (the
     * generic planner falls back to a zygote with app_process32 when init.rc names none, and KaiOS ships app_process32 for its
     * tools), installd needs the zygote's package world, and the boot animation is SurfaceFlinger's.
     */
    private val NOT_KAIOS = setOf("zygote", "zygote_secondary", "surfaceflinger", "installd", "bootanim", "gpuservice", "gpu",
        // Qualcomm telephony / IMS / Wi-Fi / TEE daemons: no modem, Wi-Fi chip or secure world here (each exited at once in the first log)
        "QtiTelephonyService", "ims-daemon", "vendor.ims_rtp_daemon", "vendor.imsqmidaemon", "vendor.tftp_server", "rsu-daemon",
        "qseecom-service", "vendor.wifi_hal_legacy", "wificond", "gnss_service",
        // keystore aborts at once ("no viable keymaster device found"): there is no keymaster HAL here (log 48hh3v)
        "keystore")
    // Fixed 2026-12-21 (log 48hh3v, fifth): "cameraserver" used to be in the set above (it died at once on libandroidicu.so, a link error
    // the namespace config has since cured). Without it nothing publishes "media.camera", and Gecko's main thread sat in GonkHal's
    // "CameraService not published, waiting..." loop (5 x 1 s lookups, forever; the trace of b2g ends in nanosleep + binder
    // write/read pairs), so the system app never finished loading and no frame was ever drawn. The camera service needs no camera
    // provider to register (it then reports no camera), so it is started again.

    /**
     * The boot plan of a KaiOS 3 tree. [base] is the generic Android plan of the same tree (the service managers, the HALs
     * the vendor manifest lists, netd, audio): zygote and SurfaceFlinger are taken out of it, KaiOS's helpers and finally Gecko are put
     * behind it. A Gecko that is already in [base] (a firmware whose init the planner picked it up from) is not started twice.
     */
    fun plan(root: File, base: List<GuestService>): List<GuestService> {
        val b2g = service(root) ?: return base
        val kept = base.filter { it.name !in NOT_KAIOS && it.name != SERVICE && it.name != "api-daemon" && it.name !in SUPPORT }
        // the stand-ins go right behind servicemanager: apexd, early in the plan, already asks for vold
        val at = kept.indexOfFirst { it.name == "servicemanager" } + 1
        return kept.take(at) + stubServices(root) + kept.drop(at) + supportServices(root) + b2g
    }

    /**
     * The key layout of the keypad. The phone's own is `matrix_keypad.kl` (a Linux input device of that name); the emulator's keyboard
     * device is called "AEmulator_Keyboard" and a layout is looked up by the device's name, so the same table is written under that name.
     * It is KaiOS's table: the two soft keys are SOFT_LEFT / SOFT_RIGHT on the Linux codes 357 and 358 (what the nav strip's keys and a
     * host keyboard send), ENTER is the centre key (352), CALL / ENDCALL the green and red keys (231 / 107) and 158 is the C / back key.
     * Gaia reads them as SoftLeft, SoftRight, Enter, Call, EndCall and Backspace.
     */
    const val KEYLAYOUT = """key 2       1
key 3       2
key 4       3
key 5       4
key 6       5
key 7       6
key 8       7
key 9       8
key 10      9
key 11      0
key 357     SOFT_LEFT
key 358     SOFT_RIGHT
key 103     DPAD_UP
key 108     DPAD_DOWN
key 105     DPAD_LEFT
key 106     DPAD_RIGHT
key 352     ENTER
key 231     CALL
key 158     DEL
key 107     ENDCALL
key 139     MENU
key 522     STAR
key 523     POUND
key 115     VOLUME_UP
key 114     VOLUME_DOWN
key 102     HOME     WAKE
key 116     POWER    WAKE
"""

    /**
     * The layout of the device that carries the navigation strip (TreeFixer.keyLayout, "dhd-touch" and the other names), made a KaiOS
     * keypad's: the soft keys (357 / 358), the Enter key (352) and the centre key (353) are added, and 158, which the generic layout calls BACK, is the
     * C key of the keypad, DEL (Backspace, the key Gaia's screens go back on). Lines the generic text already has are not repeated:
     * a layout with a code twice is rejected whole by the guest's key-layout parser.
     */
    fun touchLayout(text: String): String {
        val out = text.lines().filter { !it.startsWith("key 158 ") }.toMutableList()
        while (out.isNotEmpty() && out.last().isEmpty()) out.removeAt(out.size - 1)
        val have = out.mapNotNull { Regex("^key (\\d+) ").find(it)?.groupValues?.get(1) }.toMutableSet()
        fun add(code: Int, label: String) { if (have.add(code.toString())) out += "key $code $label" }
        add(158, "DEL"); add(357, "SOFT_LEFT"); add(358, "SOFT_RIGHT"); add(352, "ENTER")
        // (the strip's centre key sends the code the firmware's Generic.kl gives DPAD_CENTER, 353 in Android's, see InputService.detectHome)
        add(353, "DPAD_CENTER")
        return out.joinToString("\n") + "\n"
    }

    /** Name of the keyboard device the emulator registers (see InputService): its layout file is `<name>.kl`. */
    const val KEYBOARD_DEVICE = "AEmulator_Keyboard"

    /**
     * Writes [KEYLAYOUT] under the keyboard device's name in the system and vendor key-layout folders that exist (idempotent: the file is
     * rewritten only when it differs). Returns the number of files written. Not done for a tree whose layouts are missing altogether.
     */
    fun installKeyLayout(root: File): Int {
        var n = 0
        for (dir in listOf("system/usr/keylayout", "vendor/usr/keylayout")) {
            val d = File(root, dir)
            if (!d.isDirectory) continue
            val f = File(d, "$KEYBOARD_DEVICE.kl")
            if (f.isFile && f.readText(Charsets.UTF_8) == KEYLAYOUT) continue
            f.writeText(KEYLAYOUT, Charsets.UTF_8)
            f.setReadable(true, false)
            n++
        }
        return n
    }

    /** The properties that make Gecko lay out for this panel (the rest of the display is told through fb0's size, [FirefoxOs.displayEnv]). */
    // Added 2026-12-21: b2g.sh (read from the firmware) turns kaios.log.filter into NSPR_LOG_MODULES when kaios.log.enable is 1, so the
    // filter has to be "module:level" pairs (an earlier "*" matched nothing). Diagnostic, to see whether Gecko ever fetches the system
    // app and starts a content process (log 48hh3v: it idles after the boot animation); remove once the shell loads.
    private const val LOG_MODULES = "nsHttp:3,nsSocketTransport:3,DocLoader:3,nsDocShell:3,ContentParent:3,BrowserParent:3,Console:4"

    fun propertyOverrides(density: Int): Map<String, String> = mapOf(
        "ro.sf.lcd_density" to density.toString(),
        "kaios.log.enable" to "1", "kaios.log.filter" to LOG_MODULES)

    /** Name of the file in the image directory that keeps the engine's gralloc (see [plainGralloc]). */
    const val KEEP_GRALLOC = "keepgralloc"

    /**
     * Added 2026-12-21 (log 48hh3v, seventh). The engine's gralloc.default.so is built with AEMU_META: every buffer it allocates carries a
     * note, and the GL bridge's swap (native/glbridge/guest.c bridge_swap) sees the note and leaves the frame on the HOST (OP_SWAP_BUF),
     * writing nothing into the guest's memory. That is for a compositor that shows host frames (debug.aemu.gl=3, which KaiOS's composer
     * cannot, see GuestVm.doKaiOs); the composer here copies the buffer's guest memory to fb0, which was zeros: Gecko presented ~800
     * frames, "window buffer ..." was never logged by the bridge, and fb0 held two values. The plain AOSP module the wrapper sits on
     * ([PLAIN_GRALLOC], the same file the wrapper dlopens) leaves no note, so the bridge reads each frame back into the buffer instead.
     * Returns true when vendor/lib/hw/gralloc.default.so is the plain module afterwards. The wrapper is written again by every start
     * of the tree fixer, so this runs after it, each boot.
     */
    const val PLAIN_GRALLOC = "vendor/lib/libgralloc_aosp.so"
    const val GRALLOC = "vendor/lib/hw/gralloc.default.so"

    fun plainGralloc(root: File): Boolean {
        val plain = File(root, PLAIN_GRALLOC)
        val dst = File(root, GRALLOC)
        if (!plain.isFile || plain.length() < 4096) return false
        if (dst.isFile && dst.length() == plain.length() && dst.readBytes().contentEquals(plain.readBytes())) return true
        val tmp = File(dst.parentFile, ".gralloc.default.so.tmp")
        plain.copyTo(tmp, overwrite = true)
        tmp.setReadable(true, false); tmp.setExecutable(true, false)
        if (dst.exists() && !dst.delete()) { tmp.delete(); return false }
        return tmp.renameTo(dst)
    }

    /** The init service of the Rust daemon behind Gaia's device APIs, see [supportServices]. */
    const val API_DAEMON = "api-daemon"

    /** The text of /proc/uptime for [ms] since boot: "seconds idle". api-daemon needs both fields; the idle time is not known. */
    fun uptimeText(ms: Long): String = "${ms / 1000}.${(ms % 1000 / 10).toString().padStart(2, '0')} 0.00\n"

    /**
     * Added 2026-12-21: api-daemon reads /proc/uptime for its elapsed time, and a phone refuses that file to an app (the upstream
     * source opens it with `expect`). This was not the abort of log 48hh3v, see [installRtcNode]. So the tree has it
     * (the runner prefers the tree's file under /proc); the caller rewrites it while the VM runs. Written aside and renamed,
     * so that a reader never sees an empty file (the daemon indexes the second field).
     */
    fun writeUptime(root: File, ms: Long): Boolean {
        val dir = File(root, "proc")
        if (!dir.isDirectory && !dir.mkdirs()) return false
        val tmp = File(dir, ".uptime.tmp")
        tmp.writeText(uptimeText(ms), Charsets.UTF_8)
        tmp.setReadable(true, false)
        return tmp.renameTo(File(dir, "uptime"))
    }

    /**
     * Added 2026-12-21 (from the firmware's api-daemon binary): setting the clock opens /dev/rtc0 and calls `unwrap()` on the result
     * (services/time/src/time_device.rs:117, release build: panic = abort), so without the node the daemon died, and with it
     * every page it serves. An empty file is enough: the RTC_SET_TIME ioctl fails on it, which the daemon only logs.
     */
    fun installRtcNode(root: File): Boolean {
        val f = File(root, "dev/rtc0")
        if (f.isFile) return true
        f.parentFile?.mkdirs()
        if (!f.createNewFile()) return false
        f.setReadable(true, false)
        return true
    }

    /** Wi-Fi HALs a vendor manifest promises and nothing here serves. */
    private val WIFI_HALS = setOf("android.hardware.wifi", "android.hardware.wifi.supplicant", "android.hardware.wifi.hostapd",
        "vendor.qti.hardware.wifi.supplicant", "vendor.qti.hardware.wifi.hostapd")

    /**
     * Added 2026-12-21 (log 48hh3v): the Wi-Fi HAL is not started (there is no Wi-Fi chip, see [NOT_KAIOS]) but the manifest still
     * declared it, so getService waited for ever ("Waited one second for android.hardware.wifi@1.0::IWifi/default", 77 times).
     * A HAL that is not declared is answered "not there" at once. Returns the number of manifest files changed (idempotent).
     */
    fun dropWifiHals(root: File): Int {
        val files = listOf("vendor", "system/vendor", "odm").flatMap { p ->
            listOf(File(root, "$p/manifest.xml"), File(root, "$p/etc/vintf/manifest.xml")) +
                File(root, "$p/etc/vintf/manifest").listFiles().orEmpty()
        }
        val hal = Regex("<hal\\b[^>]*>.*?</hal>", RegexOption.DOT_MATCHES_ALL)
        val name = Regex("<name>\\s*([^<\\s]+)\\s*</name>")
        var n = 0
        for (f in files) {
            if (!f.isFile) continue
            val text = f.readText(Charsets.UTF_8)
            // the first <name> of a <hal> is its package (the interfaces' names come after it)
            val out = hal.replace(text) { m -> if (name.find(m.value)?.groupValues?.get(1) in WIFI_HALS) "" else m.value }
            if (out == text) continue
            f.setWritable(true)
            f.writeText(out, Charsets.UTF_8)
            n++
        }
        return n
    }

    /** Environment for the translator: the physical size of fb0, so the panel comes out at exactly [density] dpi. */
    fun displayEnv(width: Int, height: Int, density: Int): Map<String, String> = FirefoxOs.displayEnv(width, height, density)
}
