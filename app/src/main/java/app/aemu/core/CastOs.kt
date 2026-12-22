/* Added for AEmulator Plus, 2026-12-15: CastOS (first-generation Chromecast) firmware. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.io.File

/**
 * CastOS is not Android: the boot.img ramdisk is the root file system (init, glibc 2.19, loader), and a SquashFS mounted at
 * /system holds a shell, a few daemons, /system/bin/boot_animation and cast_shell (a Chromium). No framework, zygote,
 * servicemanager or SurfaceFlinger.
 *
 * Only the boot animation is supported: it draws through Marvell's proprietary PE library, replaced by
 * native/castos/castfb.c, which draws on fb0. cast_shell (the Cast UI) needs the Vivante GPU's EGL and is not started.
 */
object CastOs {
    const val SKIN = "CastOS"
    const val SERVICE = "boot_animation"
    const val DEFAULT_WIDTH = 1280
    const val DEFAULT_HEIGHT = 720
    const val DEFAULT_DENSITY = 160

    /** Guest path the display library is installed to. */
    const val SHIM = "/system/lib/libaemu_castfb.so"
    const val SHIM_ASSET = "engines/castos/libaemu_castfb.so"

    fun isCastOs(root: File): Boolean =
        File(root, "system/chrome/cast_shell").isFile && File(root, "system/bin/boot_animation").isFile

    /**
     * What the imported tree lacks to run a program at all, or null. glibc lives in the boot.img ramdisk, which stock OTAs
     * ship xz-compressed (EurekaROM: gzip), and a newer system image also links libc++, which an older ramdisk does not carry. To be called after the
     * tree's symlinks were made (libc.so.6 is one).
     */
    fun missingLibrary(root: File): String? {
        for (name in listOf("ld-linux-armhf.so.3", "libc.so.6")) if (!File(root, "lib/$name").exists()) return name
        val program = runCatching { String(File(root, "system/bin/boot_animation").readBytes(), Charsets.ISO_8859_1) }.getOrDefault("")
        val cxx = "libc++.so.1"
        if (program.contains("\u0000$cxx\u0000") && listOf("lib", "system/lib").none { File(root, "$it/$cxx").exists() }) return cxx
        return null
    }

    /**
     * CastOS 1.20 and later: boot_animation draws through Marvell's AMP client (libampclient), which talks by RPC to ampservice,
     * a daemon that drives the SoC (libamphal) and cannot run here: the client gives up with "Connect server fail" and an
     * assertion in amp_event_listener.c (log 1.30, j8986r). Such an image gets [ANIMATION] instead.
     */
    fun animationNeedsAmp(root: File): Boolean = runCatching {
        String(File(root, "system/bin/boot_animation").readBytes(), Charsets.ISO_8859_1).contains("libampclient")
    }.getOrDefault(false)

    /** "CastOS 1.16" (ro.build.version.release of the ramdisk is the CastOS version, not an Android one). */
    fun skin(root: File): String? {
        if (!isCastOs(root)) return null
        val release = runCatching {
            File(root, "build.prop").readLines().firstOrNull { it.startsWith("ro.build.version.release=") }?.substringAfter('=')?.trim()
        }.getOrNull()
        return if (release.isNullOrEmpty()) SKIN else "$SKIN $release"
    }

    fun isSkin(skin: String?): Boolean = skin != null && skin.startsWith(SKIN)

    /** Our own player of the image's animation frames (native/castos/bootanim.c): static, needs nothing of the guest. */
    const val ANIMATION = "/system/bin/aemu_bootanim"
    const val ANIMATION_ASSET = "engines/castos/aemu_bootanim"

    /** The vendor's boot_animation where its libraries can be stood in for (1.16: castfb.c), else the frame player. */
    fun animationService(root: File): GuestService =
        if (animationNeedsAmp(root)) GuestService(SERVICE, listOf(ANIMATION), uid = 0, gid = 0) else service()

    fun service(): GuestService = GuestService(SERVICE, listOf("/system/bin/boot_animation"), uid = 0, gid = 0)

    const val GL_ASSET = "engines/castos/libaemu_castgl.so"
    const val STUBS = "/system/lib/libaemu_caststubs.so"
    const val STUBS_ASSET = "engines/castos/libaemu_caststubs.so"

    /** The Cast UI: Chromium in one process (the engine's translator does not run a zygote's children; sandboxing needs a kernel). */
    fun shellService(configPort: Int = 0, multiProcess: Boolean = true): GuestService = GuestService(
        "cast_shell",
        listOf(
            "/system/chrome/cast_shell", "--no-sandbox", "--no-zygote", "--enable-logging=stderr",
            // The idle screen is a WebUI page and a cast app is a web page: Chromium will not show both in one renderer process
            // (FATAL render_frame_host_manager.cc "HasWebUIBindings" the moment CC1AD845 was launched with --single-process).
            // The renderers are exec'd from /proc/self/exe, which the translator re-enters; the GL runs in the browser process.
            // GuestVm falls back to one process (idle screen only) if this does not start.
            if (multiProcess) "--in-process-gpu" else "--single-process",
            // the VM's network is one wired interface, guest0 (the translator's netlink): no wifi controller, so the setup state
            // follows the ethernet path instead of waiting for wifi on mlan0 (log 13:33: OBTAINING_IP -> BAD_AP, "Set me up")
            "--no-wifi", "--primary-netif=guest0", "--netif-for-unique-ids=guest0",
        ) + (if (configPort > 0) listOf(
            // the app whitelist (see CastConfigServer): the firmware's own address for it, http://localhost/ on port 80, cannot exist here
            "--config-download-server-url=http://127.0.0.1:$configPort/google-why-are-you-being-so-evilzz-whitelist",
            "--config-app-download-server-url=http://127.0.0.1:$configPort/google-we-love-you-really-stay-awesom",
        ) else emptyList()),
        uid = 0, gid = 0,
    )

    /**
     * The GL bridge (native/glbridge/castgl.c) takes the place of the Vivante libEGL.so / libGLESv2.so (one file, two names:
     * a second copy would be a second driver with its own state); the originals stay beside it as *.vivante. The display and
     * media libraries are stood in for by [SHIM] and [STUBS], which are preloaded.
     */
    fun installGraphics(ctx: android.content.Context, root: File) {
        val lib = File(root, "system/lib")
        for (name in listOf("libEGL.so", "libGLESv2.so")) {
            val f = File(lib, name)
            val keep = File(lib, "$name.vivante")
            if (!keep.exists() && f.exists() && !java.nio.file.Files.isSymbolicLink(f.toPath())) f.renameTo(keep)
        }
        File(lib, "libEGL.so").delete()
        EngineAssets.open(ctx, GL_ASSET).use { src -> File(lib, "libEGL.so").outputStream().use { src.copyTo(it) } }
        File(lib, "libEGL.so").setExecutable(true, false)
        File(lib, "libGLESv2.so").delete()
        java.nio.file.Files.createSymbolicLink(File(lib, "libGLESv2.so").toPath(), java.nio.file.Paths.get("libEGL.so"))
        File(root, ANIMATION.removePrefix("/")).let { f ->
            EngineAssets.open(ctx, ANIMATION_ASSET).use { src -> f.outputStream().use { src.copyTo(it) } }
            f.setExecutable(true, false)
        }
        File(root, STUBS.removePrefix("/")).let { f ->
            EngineAssets.open(ctx, STUBS_ASSET).use { src -> f.outputStream().use { src.copyTo(it) } }
            f.setExecutable(true, false)
        }
        for (d in listOf("tmp", "data/chrome/home", "data/share/chrome")) File(root, d).mkdirs()
        // init.rc writes this at every boot ("write /etc/hosts 127.0.0.1 localhost", /etc/hosts -> /tmp/hosts), and without it "localhost"
        // does not resolve: the whitelist download failed with ERR_NAME_NOT_RESOLVED
        runCatching { File(root, "tmp/hosts").writeText("127.0.0.1 localhost\n") }
        // The firmware moves persist.chrome.tos_accepted into the pref "tos-accepted" of .eureka.conf ONCE (log: "Migrate system
        // property ... to pref 'tos-accepted': value=0") and reads only the pref afterwards, so the property seed came too late.
        // Set the pref itself. (Nothing in the VM can accept the terms otherwise: that is the Home app's job.)
        File(root, "data/chrome/home/.eureka.conf").let { conf ->
            runCatching {
                val prefs = if (conf.isFile) org.json.JSONObject(conf.readText()) else org.json.JSONObject()
                if (!prefs.optBoolean("tos-accepted", false)) {
                    prefs.put("tos-accepted", true)
                    conf.parentFile?.mkdirs()
                    conf.writeText(prefs.toString())
                }
            }
        }
        // Chromium's shared memory is made in /dev/shm, which the translator leaves to the phone for new files (EACCES): castshm.c
        // (in the preloaded stubs) moves those paths to /data/shm. Mode 1777 as /dev/shm has on the device.
        File(root, "data/shm").let { d ->
            d.mkdirs()
            runCatching { android.system.Os.chmod(d.path, 1023) }.onFailure { d.setReadable(true, false); d.setWritable(true, false); d.setExecutable(true, false) }
        }
    }

    /**
     * The device is shown as set up. Without this the home page stays on "Set me up" (message code 10): the setup state is
     * CONNECTED_TOS_NOT_ACCEPTED (63, "can happen for ethernet"), which it counts as not connected, and only the Google Home app
     * on a phone could finish the setup. Terms of service accepted and "ready to cast" shown, as after a finished setup; values
     * the guest saved itself (/data/property) win over these.
     */
    fun setupDefaults(): Map<String, String> = mapOf(
        "persist.chrome.tos_accepted" to "1",
        "persist.chrome.imax.readytocast" to "1",
    )

    /** The guest's environment: init.rc's library path, and the stand-ins preloaded (the engine's shims are for bionic). */
    fun env(): Map<String, String> = mapOf(
        "DHD_ENV_LD_LIBRARY_PATH" to "/system/lib:/lib:/system/chrome:/system/chrome/lib:/system/oem_cast_shlib",
        "DHD_ENV_LD_PRELOAD" to "$SHIM:$STUBS",
        "DHD_ENV_HOME" to "/data/chrome/home",
    )
}
