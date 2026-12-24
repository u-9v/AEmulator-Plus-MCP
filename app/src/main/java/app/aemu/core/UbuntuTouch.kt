/* Added for AEmulator Plus, 2026-12-19: Ubuntu Touch (UBports, on Halium) firmware. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.io.File

/**
 * Ubuntu Touch is not an Android system that runs apps, and not a framework-less Gonk tree either: it is a full Ubuntu userland
 * (glibc, systemd, Lomiri on Mir) that runs on an Android kernel through Halium. A phone's flash holds:
 *  - `boot` ("halium-boot"): the device's own kernel and a small initramfs (scripts/halium) that finds the real root file system,
 *    mounts it and `switch_root`s into it. It carries no system at all;
 *  - the root file system: an ext4 Ubuntu tree (etc/lsb-release, lib/systemd, usr/lib/lomiri ...). On Halium 9+ devices (Fairphone 4,
 *    cmdline `systempart=/dev/mapper/system`) it is the device's *system partition*, and the Android image the hardware drivers
 *    need sits inside it as var/lib/lxc/android/system.img ("partition" layout); older ports keep rootfs.img + system.img on
 *    userdata ("halium" layout) or a halium-rootfs folder ("subdir");
 *  - vendor / odm: the Android vendor blobs, mounted into the LXC container "android" that libhybris talks to.
 *
 * What the importer gets from a flashable package therefore lands in one of two places: the rootfs as the tree root (rootfs.img
 * imported on its own) or as `system/` (the device's system partition, which is how the importer takes any `system.img`).
 * [rootfsDir] finds it in both.
 *
 * Recognising, naming and sizing the image, and a first-stage boot (experimental): the armhf rootfs becomes the guest root, and a Qt/QML
 * session built on Ubuntu Touch's own toolkit (Ubuntu.Components) is started through the ARM translator on Qt's eglfs platform, which draws
 * through the GL bridge that CastOS uses (castgl: every window surface is the screen, copied to fb0). That chain was run on a PC
 * with the real FP2 rootfs (docs/ubuntu-touch.md). There is no systemd, no Mir and no Unity8: Mir's only platform in the rootfs is libhybris'
 * Android one, which needs the Snapdragon HALs of the container.
 */
object UbuntuTouch {
    const val SKIN = "Ubuntu Touch"

    /**
     * Half the resolution of the device the images are most often made for (Fairphone 4: 1080x2340, 409 ppi), at half its density,
     * so the same grid-unit scale as on the phone. The VM settings change it.
     */
    const val DEFAULT_WIDTH = 540
    const val DEFAULT_HEIGHT = 1170
    const val DEFAULT_DENSITY = 200

    /** Files and folders only an Ubuntu Touch / Halium root file system has (any one, next to an Ubuntu lsb-release). */
    private val MARKERS = listOf(
        "usr/bin/lomiri", "usr/share/lomiri", "usr/lib/lomiri",
        "usr/bin/unity8", "usr/share/unity8",
        "usr/lib/lxc-android-config", "var/lib/lxc/android", "etc/ubuntu-touch-session.d", "usr/share/ubuntu-touch-session",
    )

    /** Where the Android image of the LXC container is kept inside the rootfs ("system" mode: only /system; "rootfs": a whole root). */
    private val ANDROID_IMAGES = listOf("var/lib/lxc/android/system.img", "var/lib/lxc/android/android-rootfs.img")

    /** The directory that is the Ubuntu root file system: the tree root, or `system/` when it was the device's system partition. Null if neither is. */
    fun rootfsDir(root: File): File? = listOf(root, File(root, "system")).firstOrNull { isRootfs(it) }

    fun isUbuntuTouch(root: File): Boolean = rootfsDir(root) != null

    private fun isRootfs(dir: File): Boolean {
        if (!dir.isDirectory) return false
        val lsb = lsbRelease(dir)
        if (!lsb["DISTRIB_ID"].equals("Ubuntu", ignoreCase = true)) return false
        return MARKERS.any { File(dir, it).exists() }
    }

    /** /etc/lsb-release as key/value pairs (values unquoted); empty when the file is missing. */
    internal fun lsbRelease(dir: File): Map<String, String> {
        val f = File(dir, "etc/lsb-release")
        val text = runCatching { f.readText(Charsets.UTF_8) }.getOrNull() ?: return emptyMap()
        return parseKeyValues(text)
    }

    internal fun parseKeyValues(text: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (raw in text.lineSequence()) {
            val l = raw.trim()
            if (l.isEmpty() || l.startsWith("#")) continue
            val i = l.indexOf('=')
            if (i <= 0) continue
            out.putIfAbsent(l.substring(0, i).trim(), l.substring(i + 1).trim().trim('"', '\''))
        }
        return out
    }

    /** The Ubuntu release of the rootfs ("20.04", "16.04"), or null. */
    fun release(root: File): String? =
        rootfsDir(root)?.let { lsbRelease(it)["DISTRIB_RELEASE"] }?.takeIf { it.isNotBlank() }

    /**
     * The UBports channel the image came from ("20.04/arm64/android9plus/stable"): system-image's channel.ini, which says
     * `channel: ...`. Null when the image has none (a plain rootfs tarball).
     */
    fun channel(root: File): String? {
        val dir = rootfsDir(root) ?: return null
        val f = File(dir, "etc/system-image/channel.ini")
        val text = runCatching { f.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        return text.lineSequence().map { it.trim() }
            .firstOrNull { it.startsWith("channel:") || it.startsWith("channel=") }
            ?.substring("channel:".length)?.trim()?.takeIf { it.isNotEmpty() }
    }

    /** "Ubuntu Touch 20.04" for an Ubuntu Touch tree (just "Ubuntu Touch" when the release is not known), else null. */
    fun skin(root: File): String? {
        if (!isUbuntuTouch(root)) return null
        val rel = release(root)
        return if (rel == null) SKIN else "$SKIN $rel"
    }

    fun isSkin(skin: String?): Boolean = skin != null && skin.startsWith(SKIN)

    /** The Android container image (Halium's system.img or android-rootfs.img) the rootfs carries, or null if it has none or lives on userdata. */
    fun androidContainerImage(root: File): File? {
        val dir = rootfsDir(root) ?: return null
        return ANDROID_IMAGES.map { File(dir, it) }.firstOrNull { it.isFile }
    }

    /**
     * True when the entry names of a boot ramdisk are those of Ubuntu Touch's initramfs: Halium's (scripts/halium, conf/conf.d/halium; Volla X23,
     * Fairphone 4) or the older UBports one of the 16.04 ports (scripts/touch, conf/conf.d/touch; Fairphone 2).
     */
    fun isHaliumRamdisk(names: Collection<String>): Boolean {
        val n = names.map { it.removePrefix("./") }.toSet()
        return listOf("scripts/halium", "conf/conf.d/halium", "scripts/touch", "conf/conf.d/touch").any { it in n }
    }

    /** `systempart=` of a Halium kernel command line: where the rootfs is read from (e.g. /dev/mapper/system); null if the line has none. */
    fun systemPartition(cmdline: String): String? =
        cmdline.split(Regex("\\s+")).firstOrNull { it.startsWith("systempart=") }?.substringAfter('=')?.takeIf { it.isNotEmpty() }

    /**
     * The instruction set of the rootfs, read from the ELF header of its shell (the Ubuntu rootfs of an FP2-era image is armhf, 32-bit; Halium 9+
     * ports are aarch64): "armeabi-v7a" or "arm64-v8a", null when no shell can be read or it is of another machine.
     */
    fun abi(root: File): String? {
        val dir = rootfsDir(root) ?: return null
        for (name in listOf("bin/bash", "usr/bin/bash", "bin/dash", "bin/busybox")) {
            val head = runCatching { File(dir, name).takeIf { it.isFile }?.inputStream()?.use { it.readNBytes(20) } }.getOrNull() ?: continue
            elfAbi(head)?.let { return it }
        }
        return null
    }

    /** ABI named by the first 20 bytes of an ELF file (class at 4, little-endian machine at 18), null if it is not ARM / arm64. */
    internal fun elfAbi(h: ByteArray): String? {
        if (h.size < 20 || h[0] != 0x7f.toByte() || h[1] != 'E'.code.toByte() || h[2] != 'L'.code.toByte() || h[3] != 'F'.code.toByte()) return null
        val machine = (h[18].toInt() and 0xff) or ((h[19].toInt() and 0xff) shl 8)
        return when {
            h[4].toInt() == 1 && machine == 40 -> "armeabi-v7a"
            h[4].toInt() == 2 && machine == 183 -> "arm64-v8a"
            else -> null
        }
    }

    /**
     * Placeholder properties the analysis needs (an Ubuntu rootfs has no Android build.prop). The Android release is that of the nested container
     * image, which is not unpacked here: 16.04 images are the legacy Halium 5.1 ones (the FP2 container: Android 5.1.1, sdk 22, armeabi-v7a),
     * for newer ones nothing in the rootfs says, and Android 11 (sdk 30) is only a guess.
     */
    fun synthBuildProp(root: File): String {
        val rel = release(root)
        val (sdk, android) = if (rel == "16.04") 22 to "5.1" else 30 to "11"
        return "# generated by AEmulator: Ubuntu Touch has no Android build.prop of its own\n" +
            "ro.build.version.sdk=$sdk\nro.build.version.release=$android\n" +
            "ro.product.model=Ubuntu Touch\nro.product.brand=UBports\nro.product.cpu.abi=${abi(root) ?: "arm64-v8a"}\n" +
            (rel?.let { "ro.aemu.ubuntu.release=$it\n" } ?: "")
    }

    // ---- first-stage boot ---------------------------------------------------------------------------------------------------------------

    /** Where the GL bridge (the CastOS one: libaemu_castgl.so) is put in the guest, under the names Qt's eglfs and libhybris users ask for. */
    const val BRIDGE_DIR = "/opt/aemu-castgl"
    const val SESSION_DIR = "/opt/aemu-ut"
    const val SESSION_QML = "$SESSION_DIR/session.qml"
    private const val MULTIARCH_ARMHF = "/usr/lib/arm-linux-gnueabihf"
    const val QMLSCENE = "$MULTIARCH_ARMHF/qt5/bin/qmlscene"
    const val SERVICE = "ut_session"

    /** The names the bridge library is installed under: the rootfs' Qt asks for libEGL.so.1 and libGLESv2.so.2, QLibrary for the unversioned ones. */
    private val BRIDGE_NAMES = listOf("libEGL.so.1", "libGLESv2.so", "libGLESv2.so.2", "libGLESv1_CM.so.1")

    /**
     * Makes the Ubuntu rootfs the root of the tree. The importer leaves a rootfs that came as the system partition in `system/`, but its
     * absolute paths (/lib/ld-linux-armhf.so.3, /usr/lib/...) are looked up in the translator's guest root, which is the tree root. What
     * the boot image's initramfs put at the root (init, bin, etc, scripts ...) would be in the way and is moved to `.halium-initramfs/`.
     * Idempotent: false (nothing done) when the rootfs is already the root, or the tree is not Ubuntu Touch.
     */
    fun hoistRootfs(root: File): Boolean {
        val sys = File(root, "system")
        if (rootfsDir(root) != sys) return false
        val tmp = File(root, ".ut-rootfs")
        if (tmp.exists()) tmp.deleteRecursively()
        move(sys, tmp)
        val stash = File(root, ".halium-initramfs")
        for (e in tmp.listFiles().orEmpty()) {
            val dst = File(root, e.name)
            if (java.nio.file.Files.exists(dst.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                stash.mkdirs()
                val old = File(stash, e.name)
                if (java.nio.file.Files.exists(old.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) old.deleteRecursively()
                move(dst, old)
            }
            move(e, dst)
        }
        tmp.delete()
        return true
    }

    /**
     * Rewrites absolute symlinks (the Ubuntu rootfs has hundreds: usr/lib/.../libpng12.so.0 -> /lib/arm-linux-gnueabihf/libpng12.so.0) as
     * relative ones that stay inside the tree. The host kernel resolves a link's target itself, so an absolute one would lead to the phone's
     * own /lib, not the guest's (TreeFixer does the same for Android trees). Returns how many were rewritten.
     */
    fun relinkAbsoluteSymlinks(root: File): Int {
        val rootPath = root.toPath()
        var n = 0
        java.nio.file.Files.walkFileTree(rootPath, object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
            override fun visitFile(file: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                if (attrs.isSymbolicLink) {
                    val target = java.nio.file.Files.readSymbolicLink(file)
                    if (target.isAbsolute) {
                        val inside = rootPath.resolve(target.toString().removePrefix("/"))
                        val rel = (file.parent ?: rootPath).relativize(inside)
                        java.nio.file.Files.delete(file)
                        java.nio.file.Files.createSymbolicLink(file, rel)
                        n++
                    }
                }
                return java.nio.file.FileVisitResult.CONTINUE
            }
            override fun visitFileFailed(file: java.nio.file.Path, exc: java.io.IOException) = java.nio.file.FileVisitResult.CONTINUE
        })
        return n
    }

    private fun move(from: File, to: File) {
        java.nio.file.Files.move(from.toPath(), to.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    }

    /**
     * Installs the GL bridge library (the stream is libaemu_castgl.so, built for glibc armhf) under [BRIDGE_DIR] of the rootfs. One file, several
     * names (a second copy would be a second driver with its own state, see CastOs.installGraphics), the original EGL of the rootfs untouched:
     * [env] puts this directory first in the library path.
     */
    fun installGraphics(root: File, lib: java.io.InputStream) {
        val dir = File(root, BRIDGE_DIR.removePrefix("/")).apply { mkdirs() }
        val main = File(dir, "libEGL.so")
        main.delete()
        lib.use { src -> main.outputStream().use { src.copyTo(it) } }
        main.setExecutable(true, false)
        for (n in BRIDGE_NAMES) {
            val l = File(dir, n)
            l.delete()
            java.nio.file.Files.createSymbolicLink(l.toPath(), java.nio.file.Paths.get("libEGL.so"))
        }
        for (d in listOf("tmp", "run", "home", "var/tmp")) File(root, d).mkdirs()
    }

    /**
     * The session the first stage shows: a page of Ubuntu Touch's own toolkit (header, button, switch, slider), to prove the toolkit, the
     * Qt stack and the display path. The real shell (Unity8 on Mir) is the next step, see docs/ubuntu-touch.md.
     */
    fun writeSession(root: File, release: String?) {
        val f = File(root, SESSION_QML.removePrefix("/"))
        f.parentFile?.mkdirs()
        f.writeText(
            """
            import QtQuick 2.4
            import Ubuntu.Components 1.3
            MainView {
                width: units.gu(40); height: units.gu(71)
                theme.name: "Ubuntu.Components.Themes.SuruDark"
                Page {
                    header: PageHeader { title: "Ubuntu Touch ${release ?: ""}".trim() }
                    Column {
                        anchors { top: parent.top; topMargin: units.gu(8); left: parent.left; right: parent.right; margins: units.gu(2) }
                        spacing: units.gu(2)
                        Label { text: "Running on AEmulator"; textSize: Label.Large }
                        Button { text: "Button"; color: UbuntuColors.orange }
                        Switch { checked: true }
                        Slider { width: parent.width; value: 0.4 }
                    }
                }
            }
            """.trimIndent() + "\n",
        )
    }

    /** The session as a service of the guest: Qt's qmlscene of the rootfs on the page above. */
    fun service(): GuestService = GuestService(SERVICE, listOf(QMLSCENE, SESSION_QML), uid = 0, gid = 0)

    /**
     * The guest's environment (`DHD_ENV_*` is how the runner hands variables to a guest program). Every value was needed on the PC run: eglfs
     * with no device integration (it would look for a DRM device), the size and the physical size given (or it opens fb0 and gives up),
     * Qt's plugins and QML modules by path, the bridge first in the library path, no input yet (the evdev touch device is not wired).
     */
    fun env(width: Int, height: Int, density: Int): Map<String, String> {
        val dpi = if (density > 0) density else DEFAULT_DENSITY
        val mmW = maxOf(1, Math.round(width * 25.4 / dpi).toInt())
        val mmH = maxOf(1, Math.round(height * 25.4 / dpi).toInt())
        val m = MULTIARCH_ARMHF
        return linkedMapOf(
            "QT_QPA_PLATFORM" to "eglfs",
            "QT_QPA_EGLFS_INTEGRATION" to "none",
            "QT_QPA_EGLFS_FB" to "/dev/graphics/fb0",
            "QT_QPA_EGLFS_WIDTH" to width.toString(),
            "QT_QPA_EGLFS_HEIGHT" to height.toString(),
            "QT_QPA_EGLFS_PHYSICAL_WIDTH" to mmW.toString(),
            "QT_QPA_EGLFS_PHYSICAL_HEIGHT" to mmH.toString(),
            "QT_QPA_EGLFS_DEPTH" to "32",
            "QT_QPA_EGLFS_DISABLE_INPUT" to "1",
            "LD_LIBRARY_PATH" to "$BRIDGE_DIR:$m:/lib/arm-linux-gnueabihf",
            "QT_PLUGIN_PATH" to "$m/qt5/plugins",
            "QML2_IMPORT_PATH" to "$m/qt5/qml",
            "HOME" to "/tmp",
            "XDG_RUNTIME_DIR" to "/tmp",
        ).mapKeys { "DHD_ENV_${it.key}" }
    }

    // ---- second stage: Unity8 on Mir ---------------------------------------------------------------------------------------------------
    //
    // What was run on a PC (tools/ubuntu-touch-unity8-pc-demo.sh): the rootfs's own Unity8 (8.20, Qt 5.12) with its Mir 1.8 server inside (qtmir's
    // mirserver platform plugin), on Mir's *android* platform, which goes through libhybris to the container's libhardware. The container's
    // Qualcomm hwcomposer and gralloc cannot run, so they are replaced: the project's framebuffer hwcomposer (engines/kk) and a gralloc of
    // our own (native/ubuntutouch). Mir's EGL is the CastOS bridge (it is first in the library path), so the frames go to fb0 like those of
    // the first stage. Instead of systemd and upstart: the system bus, the session bus, accounts-daemon and unity8, started in that order.

    const val GRALLOC_ASSET = "engines/ubuntutouch/gralloc.default.so"
    const val HWC_ASSET = "engines/ubuntutouch/hwcomposer.default.so"   // hwc1fb built with AEMU_UT_HOTPLUG: without it Mir drops all touches
    const val TOUCH_SHIM_ASSET = "engines/ubuntutouch/evdevid.so"              // native/ubuntutouch/evdevid.c
    const val TOUCH_SHIM = "/opt/aemu-ut/evdevid.so"
    const val GL_ASSET = "engines/ubuntutouch/libaemu_castgl.so"               // native/glbridge/build-castos-zig.sh, with this path as output

    /** Where the Android container's system image is unpacked: libhybris looks for the Android libraries in /system, which is a link to this. */
    const val CONTAINER_DIR = "android/system"
    const val UNITY8 = "/usr/bin/unity8"
    private const val DBUS_DAEMON = "/usr/bin/dbus-daemon"
    private const val ACCOUNTS_DAEMON = "/usr/lib/accountsservice/accounts-daemon"
    const val SESSION_BUS = "/tmp/ut-bus"
    const val SYSTEM_BUS = "/tmp/ut-sysbus"
    const val UNITY8_SERVICE = "ut_unity8"
    const val MIR_SOCKET = "/tmp/mir_socket"
    const val SETTINGS_SERVICE = "ut_settings"
    private const val SETTINGS = "/usr/bin/system-settings"
    private const val SETTINGS_DESKTOP = "/usr/share/applications/ubuntu-system-settings.desktop"
    private const val UNITY8_SRC = "/opt/aemu-ut/u8src"
    private const val MIR_PLATFORM_DIR = "usr/lib/arm-linux-gnueabihf/mir/server-platform"

    /** The Qualcomm HAL modules of the FP2 container that would run (and abort) instead of the stand-ins: everything named for the board. */
    private const val DISABLED_HALS = "lib/hw.disabled"

    /** True when the rootfs has what the second stage runs: Unity8, the buses and accounts-daemon, and a Mir android graphics platform. */
    fun hasUnity8(root: File): Boolean =
        File(root, UNITY8.removePrefix("/")).isFile && File(root, DBUS_DAEMON.removePrefix("/")).isFile &&
            File(root, ACCOUNTS_DAEMON.removePrefix("/")).isFile && mirPlatformLibs(root) != null

    /**
     * The Mir platform libraries to hand to the server, as guest paths: the android graphics platform (not the "caf" variant, which is for
     * Qualcomm's own display) and the evdev input one. Their file names carry the platform ABI (graphics-android.so.15), so they are looked up.
     */
    fun mirPlatformLibs(root: File): Pair<String, String>? {
        val names = File(root, MIR_PLATFORM_DIR).list()?.sorted() ?: return null
        val gfx = names.firstOrNull { it.startsWith("graphics-android.so") } ?: return null
        val input = names.firstOrNull { it.startsWith("input-evdev.so") } ?: return null
        return "/$MIR_PLATFORM_DIR/$gfx" to "/$MIR_PLATFORM_DIR/$input"
    }

    /** True when the container's libraries are unpacked (libhybris asks libhardware.so first). */
    fun containerReady(root: File): Boolean = File(root, "$CONTAINER_DIR/lib/libhardware.so").isFile

    /**
     * Puts the display HALs in the container: the board's own hwcomposer/gralloc/copybit/... modules are moved aside (hw_get_module tries the
     * board's names before "default"), and [hwc] and [gralloc] become the "default" ones.
     */
    fun installContainerHals(root: File, hwc: java.io.InputStream, gralloc: java.io.InputStream) {
        val hw = File(root, "$CONTAINER_DIR/lib/hw").apply { mkdirs() }
        val aside = File(root, "$CONTAINER_DIR/$DISABLED_HALS").apply { mkdirs() }
        for (f in hw.listFiles().orEmpty()) {
            val n = f.name
            val board = n.endsWith(".so") && n.count { it == '.' } == 2 && !n.endsWith(".default.so") &&
                (n.startsWith("hwcomposer.") || n.startsWith("gralloc.") || n.startsWith("copybit.") || n.startsWith("memtrack.") ||
                    n.startsWith("camera.") || n.startsWith("lights."))
            if (board) { File(aside, n).delete(); move(f, File(aside, n)) }
        }
        for ((name, src) in listOf("hwcomposer.default.so" to hwc, "gralloc.default.so" to gralloc)) {
            val f = File(hw, name)
            f.delete()
            src.use { i -> f.outputStream().use { i.copyTo(it) } }
            f.setExecutable(true, false)
        }
    }

    /**
     * Qt's Ubuntu sensors plugin asks the platform API for an accelerometer; without a sensor service the test backend blocks the calling
     * (UI) thread forever, so the plugin is moved out of Qt's plugin folder. Unity8 runs without an orientation sensor, as on a desktop.
     * Returns true if it was there.
     */
    fun disableSensorsPlugin(root: File): Boolean {
        val f = File(root, "usr/lib/arm-linux-gnueabihf/qt5/plugins/sensors/libqtubuntu_sensors_plugins.so")
        if (!f.isFile) return false
        val dir = File(root, "opt/aemu-ut/disabled").apply { mkdirs() }
        File(dir, f.name).delete()
        move(f, File(dir, f.name))
        return true
    }

    /**
     * The rootfs ships /dev with device nodes, which an app cannot create: the importer leaves empty files in their place. The translator
     * serves a file of the tree before the host's device, so /dev/urandom gave no bytes (dbus-daemon: "Short read from /dev/urandom", both
     * buses gone) and /dev/null kept what was written to it. Without them the host's devices are used. Returns how many were removed.
     */
    fun prepareDevNodes(root: File): Int {
        var n = 0
        for (f in File(root, "dev").listFiles().orEmpty()) {
            val link = java.nio.file.Files.isSymbolicLink(f.toPath())
            // ptmx is a link to pts/ptmx, which is not there
            if ((!link && f.isFile && f.length() == 0L) || (link && f.name == "ptmx" && !f.exists())) { if (f.delete()) n++ }
        }
        return n
    }

    /**
     * The screen: an ordinary file the GL bridge maps and the app's view reads (the translator answers the FBIOGET ioctls on it). An Android
     * boot gets it from TreeFixer, which this boot does not run: without it Unity8 had no window (EGL_BAD_ALLOC). Room for two 32-bit pages.
     */
    fun prepareFramebuffer(root: File, width: Int, height: Int): File {
        val f = File(root, "dev/graphics/fb0")
        f.parentFile?.mkdirs()
        java.io.RandomAccessFile(f, "rw").use { r ->
            r.setLength(0)                                  // nothing of the last run stays on the screen
            r.setLength(width.toLong() * height * 4 * 2)
        }
        return f
    }

    /**
     * System Settings' battery plugin uses the battery it asks UPower for without checking the answer; with no UPower running the whole
     * app segfaults as it starts. Its manifest is moved out of the panel list. Returns true if it was there.
     */
    fun disableBatteryPanel(root: File): Boolean {
        val f = File(root, "usr/share/ubuntu/settings/system/battery.settings")
        if (!f.isFile) return false
        val dir = File(root, "opt/aemu-ut/disabled").apply { mkdirs() }
        File(dir, f.name).delete()
        move(f, File(dir, f.name))
        return true
    }

    /**
     * Unity8 looks for its QML next to its binary only when that is /usr/bin, which it reads from /proc/self/exe: under the translator that is the
     * host path. UNITY_SOURCE_DIR tells it where the QML is instead, so a folder with a `qml` link to /usr/share/unity8 is made. The link is
     * relative: the host kernel resolves links itself.
     */
    fun prepareUnity8Dirs(root: File) {
        val src = File(root, UNITY8_SRC.removePrefix("/")).apply { mkdirs() }
        val link = File(src, "qml")
        link.delete()
        java.nio.file.Files.createSymbolicLink(link.toPath(), java.nio.file.Paths.get("../../../usr/share/unity8"))
        for (d in listOf("var/run/dbus", "var/lib/AccountsService/users", "run/user/0", "tmp", "home")) File(root, d).mkdirs()
    }

    /**
     * The second stage's environment: [env] with Qt's platform changed to Unity8's own (mirserver), the Mir platforms chosen, the two buses,
     * libhybris told which Android it is talking to (5.1: it needs the number), the gralloc stand-in told the screen size, and Unity8's QML found.
     */
    fun unity8Env(root: File, width: Int, height: Int, density: Int): Map<String, String> {
        val (gfx, input) = mirPlatformLibs(root) ?: error("no Mir android platform in the rootfs")
        val m = "/usr/lib/arm-linux-gnueabihf"
        val e = LinkedHashMap(env(width, height, density))
        fun put(k: String, v: String) { e["DHD_ENV_$k"] = v }
        put("QT_QPA_PLATFORM", "mirserver")
        put("LD_LIBRARY_PATH", "$BRIDGE_DIR:$m:/lib/arm-linux-gnueabihf:$m/qt5/plugins/platforms")
        put("QML2_IMPORT_PATH", "$m/qt5/qml:/usr/share/unity8/qml")
        put("MIR_SERVER_PLATFORM_GRAPHICS_LIB", gfx)
        put("MIR_SERVER_PLATFORM_INPUT_LIB", input)
        put("HYBRIS_ANDROID_SDK_VERSION", "22")
        put("AEMU_FB_SIZE", "${width}x$height")
        put("DBUS_SESSION_BUS_ADDRESS", "unix:path=$SESSION_BUS")
        put("DBUS_SYSTEM_BUS_ADDRESS", "unix:path=$SYSTEM_BUS")
        put("UNITY_SOURCE_DIR", UNITY8_SRC)
        put("UNITY_BINARY_DIR", UNITY8_SRC)
        put("MIR_SERVER_ENABLE_MIRCLIENT", "1")   // Mir 1.x takes no app connections without it
        put("MIR_SERVER_FILE", MIR_SOCKET)
        e["LD_PRELOAD"] = TOUCH_SHIM   // no DHD_ENV_: GuestRunner adds a plain LD_PRELOAD to the guest's list and keeps the shims in it
        return e
    }

    /** An app is a Mir client: the shell's environment, with the client platform and a window of its own in the GL bridge. */
    fun appEnv(root: File, width: Int, height: Int, density: Int): Map<String, String> {
        val e = LinkedHashMap(unity8Env(root, width, height, density))
        e.remove("LD_PRELOAD")
        for (k in listOf("MIR_SERVER_ENABLE_MIRCLIENT", "MIR_SERVER_FILE", "UNITY_SOURCE_DIR", "UNITY_BINARY_DIR")) e.remove("DHD_ENV_$k")
        fun put(k: String, v: String) { e["DHD_ENV_$k"] = v }
        put("QT_QPA_PLATFORM", "ubuntumirclient")
        put("MIR_SOCKET", MIR_SOCKET)
        put("APP_ID", "ubuntu-system-settings")
        put("AEMU_GL_APP_WINDOW", "1")
        return e
    }

    fun settingsService(): GuestService =
        GuestService(SETTINGS_SERVICE, listOf(SETTINGS, "--desktop_file_hint=$SETTINGS_DESKTOP"), uid = 0, gid = 0)

    /**
     * The home folders. On the phone the guest's programs were seen with HOME=/data (ScreenshotDirectory, dconf), where nothing below
     * existed, so no setting could be saved. An empty wizard-has-run is what an earlier build left to skip the first-run wizard: Unity8
     * reads it as an older release's and runs the upgrade wizard, so it is taken away (the wizard's own file has a version in it).
     */
    fun prepareHomes(root: File) {
        // the rootfs's /data is a link to android/data, which nothing made: with it dangling no folder below could be created, the first-run
        // wizard could not record that it had finished, and Unity8 kept counting it as running (wallpaper and panel, no launcher)
        val data = File(root, "data").toPath()
        if (java.nio.file.Files.isSymbolicLink(data)) {
            val to = java.nio.file.Files.readSymbolicLink(data)
            if (!to.isAbsolute) File(root, to.toString()).mkdirs()
        }
        for (home in listOf("data", "tmp")) {
            for (d in listOf(".config/dconf", ".config/ubuntu-system-settings", ".cache", ".local/share", "Pictures"))
                File(root, "$home/$d").mkdirs()
            val marker = File(root, "$home/.config/ubuntu-system-settings/wizard-has-run")
            if (marker.isFile && marker.length() == 0L) marker.delete()
        }
    }

    /** The second stage's programs in the order they are started (each needs the one before it): [UNITY8_SERVICE] last. */
    private const val SYSTEM_BUS_CONF = "/opt/aemu-ut/system-bus.conf"
    private const val SESSION_BUS_CONF = "/opt/aemu-ut/session-bus.conf"

    /**
     * The buses' own configurations. The shipped ones do not work in an app: the system bus switches user and drops capabilities ("Failed to
     * drop capabilities: Permission denied"), and both reject clients, because the translator tells the guest it is root while SO_PEERCRED
     * says an app's user. A client refused as root then logs in anonymously. The sockets are in the VM's tree, in the app's private storage.
     */
    fun writeBusConfigs(root: File) {
        fun write(path: String, extra: String) {
            val f = File(root, path.removePrefix("/")).apply { parentFile?.mkdirs() }
            f.writeText(
                "<busconfig>\n$extra  <auth>EXTERNAL</auth>\n  <auth>ANONYMOUS</auth>\n  <allow_anonymous/>\n" +
                    "  <listen>unix:tmpdir=/tmp</listen>\n  <policy context=\"default\">\n    <allow user=\"*\"/>\n    <allow own=\"*\"/>\n" +
                    "    <allow send_destination=\"*\"/>\n    <allow eavesdrop=\"true\"/>\n  </policy>\n</busconfig>\n"
            )
        }
        write(SYSTEM_BUS_CONF, "  <type>system</type>\n")
        write(SESSION_BUS_CONF, "  <type>session</type>\n  <standard_session_servicedirs/>\n")
    }

    fun unity8Services(): List<GuestService> = listOf(
        GuestService("ut_sysbus", listOf(DBUS_DAEMON, "--config-file=$SYSTEM_BUS_CONF", "--address=unix:path=$SYSTEM_BUS", "--nofork", "--nopidfile"), uid = 0, gid = 0),
        GuestService("ut_sessionbus", listOf(DBUS_DAEMON, "--config-file=$SESSION_BUS_CONF", "--address=unix:path=$SESSION_BUS", "--nofork", "--nopidfile"), uid = 0, gid = 0),
        GuestService("ut_accounts", listOf(ACCOUNTS_DAEMON), uid = 0, gid = 0),
        GuestService(UNITY8_SERVICE, listOf(UNITY8, "--mode=full-shell"), uid = 0, gid = 0),
    )

    fun installTouchShim(root: File, so: java.io.InputStream) {
        val f = File(root, TOUCH_SHIM.removePrefix("/")).apply { parentFile?.mkdirs() }
        f.delete()
        so.use { i -> f.outputStream().use { i.copyTo(it) } }
        f.setExecutable(true, false)
        // the guest's loader reads this for every program, the ones a bus starts too; the LD_PRELOAD variable did not do on a phone
        val list = File(root, "etc/ld.so.preload").apply { parentFile?.mkdirs() }
        val lines = if (list.isFile) list.readLines().filter { it.isNotBlank() } else emptyList()
        if (TOUCH_SHIM !in lines) list.writeText((lines + TOUCH_SHIM).joinToString("\n", postfix = "\n"))
    }

    // ---- touch ---------------------------------------------------------------------------------------------------------------------------
    //
    // Mir's evdev platform runs on libinput, which finds its devices through libudev: /sys/class/input and the udev database in /run/udev. A guest
    // under the translator would read the phone's own /sys (the translator uses a path from the guest root only when it exists there), and no
    // udev daemon fills the database, so both are made here for one touch screen. Its node is /dev/input/event0, the one the translator
    // already answers for Android guests (EVIOC* questions, and the events the app writes to it, see InputService); the identity below has to
    // match what it reports: multi-touch protocol B (slots), direct input.

    const val TOUCH_NAME = "AEmulator Touchscreen"
    private const val TOUCH_MAJOR = 13
    private const val TOUCH_MINOR = 64   // event0

    /**
     * Makes /sys/class/input/{input0,event0} and the udev database entry (/run/udev/data/c13:64) of a touch screen [width] x [height] in the
     * guest root. Idempotent.
     */
    fun prepareTouchInput(root: File, width: Int, height: Int) {
        fun w(path: String, text: String) = File(root, path).apply { parentFile?.mkdirs() }.writeText(text)
        fun link(path: String, target: String) {
            val f = File(root, path).apply { parentFile?.mkdirs() }
            java.nio.file.Files.deleteIfExists(f.toPath())
            java.nio.file.Files.createSymbolicLink(f.toPath(), java.nio.file.Paths.get(target))
        }
        val dev = "sys/devices/virtual/input/input0"
        // the input device: its name, identity and capabilities as the kernel's sysfs gives them (hex bitmaps)
        w("$dev/name", "$TOUCH_NAME\n")
        w("$dev/phys", "\n")
        w("$dev/uniq", "\n")
        w("$dev/uevent", "PRODUCT=19/1/1/1\nNAME=\"$TOUCH_NAME\"\nPHYS=\"\"\nEV=b\nKEY=400 0 0 0 0 0\nABS=6618000 0\nPROP=2\n")
        w("$dev/id/bustype", "0019\n"); w("$dev/id/vendor", "0001\n"); w("$dev/id/product", "0001\n"); w("$dev/id/version", "0001\n")
        w("$dev/properties", "2\n")
        w("$dev/capabilities/ev", "b\n")
        w("$dev/capabilities/key", "400 0 0 0 0 0\n")           // BTN_TOUCH (0x14a)
        w("$dev/capabilities/abs", "6618000 0\n")               // MT slot, tracking id, position x/y (0x2f, 0x39, 0x35, 0x36)
        for (c in listOf("rel", "msc", "led", "snd", "ff", "sw")) w("$dev/capabilities/$c", "0\n")
        link("$dev/subsystem", "../../../../class/input")
        // the event node
        val ev = "$dev/event0"
        w("$ev/uevent", "MAJOR=$TOUCH_MAJOR\nMINOR=$TOUCH_MINOR\nDEVNAME=input/event0\n")
        w("$ev/dev", "$TOUCH_MAJOR:$TOUCH_MINOR\n")
        link("$ev/subsystem", "../../../../../class/input")
        link("sys/class/input/input0", "../../devices/virtual/input/input0")
        link("sys/class/input/event0", "../../devices/virtual/input/input0/event0")
        link("sys/dev/char/$TOUCH_MAJOR:$TOUCH_MINOR", "../../devices/virtual/input/input0/event0")   // by device number: what Mir's console services look up
        // libudev reads the properties of a device from the database a udev daemon would keep: ID_INPUT is what libinput insists on
        w("run/udev/data/c$TOUCH_MAJOR:$TOUCH_MINOR", "I:1\nE:ID_INPUT=1\nE:ID_INPUT_TOUCHSCREEN=1\nE:LIBINPUT_DEVICE_GROUP=19/1/1/1:virtual\nG:seat\nQ:seat\n")
        w("run/udev/data/+input:input0", "I:1\nE:ID_INPUT=1\nE:ID_INPUT_TOUCHSCREEN=1\nG:seat\nQ:seat\n")
        // the node itself: an empty file, as for Android guests (the translator takes over the open)
        File(root, "dev/input").mkdirs()
        File(root, "dev/input/event0").createNewFile()
    }
}
