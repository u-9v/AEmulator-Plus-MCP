package app.aemu.core

import android.system.Os
import app.aemu.importer.AbLayout
import app.aemu.importer.BootImage
import java.io.File
import java.io.RandomAccessFile

/**
 * Recovery mode: the ramdisk of a recovery.img (stock, TWRP, OrangeFox, CWM…) unpacked into <image>/recovery.
 * The VM runs its /sbin/recovery under translator sharing the framebuffer and touch.
 */
object RecoveryImage {
    fun dir(paths: VmPaths) = File(paths.dir, "recovery")
    fun installed(paths: VmPaths) = File(dir(paths), "sbin/recovery").isFile

    /** Where Android 10+ ramdisks (and the TWRP / OrangeFox built from them) keep the recovery program. */
    const val SYSTEM_PROGRAM = "system/bin/recovery"

    fun hasProgram(rd: List<BootImage.CpioEntry>) = rd.any { it.name == "sbin/recovery" || it.name == SYSTEM_PROGRAM }

    /** The program's path inside the recovery root [r]; for the new layout, sbin/recovery is only a link to it. */
    fun programPath(r: File): String =
        if (java.nio.file.Files.isSymbolicLink(File(r, "sbin/recovery").toPath()) && File(r, SYSTEM_PROGRAM).isFile) SYSTEM_PROGRAM
        else "sbin/recovery"

    /** The Android release (API level) the recovery was built from, or 0 when its properties do not say. */
    fun sdk(r: File): Int = listOf("prop.default", "default.prop").firstNotNullOfOrNull { name ->
        runCatching { Regex("(?m)^ro\\.build\\.version\\.sdk=(\\d+)").find(File(r, name).readText())?.groupValues?.get(1)?.toInt() }.getOrNull()
    } ?: 0
    fun fb(paths: VmPaths) = File(dir(paths), "dev/graphics/fb0")
    fun framebufferPage(paths: VmPaths) = File(dir(paths), "dev/aemu_fbpage")

    /**
     * Since patches 0114 and guest_fb.c / guest_input.c of the translator (2026-12-13) the translator itself accepts the
     * pld/pldw hints, answers a recovery's FBIOPUT_VSCREENINFO honestly (real 32 bpp pitch) and answers EVIOC* on the input
     * FIFO. The binary patches for those three ([ElfPatch.pldHintOffsets], [patchFramebuffer], [patchEvdevProbes]) are only
     * applied when the recovery runs WITHOUT the translator (native 32-bit execution). Set false when shipping with a
     * libqemu_aemuplus_* built before those changes.
     */
    const val TRANSLATOR_HANDLES_RECOVERY_HW = true

    /**
     * Added for AEmulator Plus (2026-12-13): the translator answers KDSETMODE / KDGETMODE on <recovery root>/dev/tty0 (guest_fb.c).
     * Needed by the recovery of Android 1.0 / 1.1, see [needsTty0]. False with a libqemu built before that change: the file is then
     * left out as it always was (the old recovery draws nothing either way, but a stale translator must not be given a node
     * whose ioctl it cannot answer).
     */
    const val TRANSLATOR_ANSWERS_TTY = true

    /**
     * The minui of Android 1.0 / 1.1 (API 1 and 2, pre-1.0 builds run as API 1) starts gr_init() with open("/dev/tty0") and
     * ioctl(KDSETMODE, KD_GRAPHICS) and returns -1, silently, before it opens fb0 when either fails: no "can't open" line in
     * tmp/recovery.log, no descriptor of fb0, an all-zero fb0 and "active fb swap failed!" on every redraw. From 1.5 on a
     * missing tty0 is non-fatal (and an existing one whose ioctl fails is fatal, which is why the tree has none for them).
     */
    internal fun needsTty0(api: Int): Boolean = api in 1..2

    /** Host files the translator writes what a recovery negotiated into. */
    fun fbInfo(paths: VmPaths) = File(paths.bin, "recovery.fbinfo")
    fun inputInfo(paths: VmPaths) = File(paths.bin, "recovery.ininfo")

    private fun le32(d: ByteArray, o: Int) = (d[o].toInt() and 0xFF) or ((d[o + 1].toInt() and 0xFF) shl 8) or
        ((d[o + 2].toInt() and 0xFF) shl 16) or ((d[o + 3].toInt() and 0xFF) shl 24)

    /** Pixel format a recovery negotiated (0 RGB565, 1 R,G,B,A/X, 2 B,G,R,A) from guest_fb.c's info file, or null. */
    fun readFbInfo(f: File): Int? = runCatching { f.readBytes() }.getOrNull()
        ?.takeIf { it.size >= 16 && le32(it, 0) == 0x4e494246 }?.let { le32(it, 8) }?.takeIf { it in 0..2 }

    /** True once a recovery client proved it speaks multitouch protocol B (guest_input.c's info file). */
    fun readInputProtocolB(f: File): Boolean = runCatching { f.readBytes() }.getOrNull()
        ?.let { it.size >= 8 && le32(it, 0) == 0x4e494e49 && le32(it, 4) == 1 } == true

    enum class Kind { TWRP, ORANGEFOX, CWM, STOCK }

    /** Which recovery the unpacked ramdisk in [dir] is; anything that is not a known custom one counts as stock. */
    fun kindOf(dir: File): Kind {
        val prop = runCatching { File(dir, "default.prop").readText() }.getOrDefault("")
        return when {
            Regex("ro\\.twrp\\.version=").containsMatchIn(prop) || File(dir, "twres").isDirectory -> Kind.TWRP
            File(dir, "sbin/orangefox.sh").exists() || prop.contains("orangefox", true) -> Kind.ORANGEFOX
            prop.contains("cwm", true) || File(dir, "res/images/icon_clockwork.png").exists() ||
                File(dir, "sbin/recovery").takeIf { it.isFile }?.let { f ->
                    runCatching { String(f.readBytes(), Charsets.ISO_8859_1).contains("CWM-based Recovery") }.getOrDefault(false)
                } == true -> Kind.CWM
            else -> Kind.STOCK
        }
    }

    fun kind(paths: VmPaths): Kind = kindOf(dir(paths))

    /**
     * Whether the recovery binary knows the `-t` / `--show_text` option (Android 2.2 and later; Cupcake / Donut / Eclair builds
     * show their menu from the key combination only). Such a recovery is started with it, see GuestVm.doRecovery.
     */
    fun supportsShowText(paths: VmPaths): Boolean =
        runCatching { String(File(dir(paths), "sbin/recovery").readBytes(), Charsets.ISO_8859_1).contains("show_text") }.getOrDefault(false)

    fun isElf64(paths: VmPaths): Boolean = File(dir(paths), "sbin/recovery").let { f ->
        f.isFile && runCatching {
            f.inputStream().use {
                val b = ByteArray(5)
                it.read(b) == 5 && b[0] == 0x7f.toByte() && b[1] == 'E'.code.toByte() && b[2] == 'L'.code.toByte() && b[3] == 'F'.code.toByte() && b[4] == 2.toByte()
            }
        }.getOrDefault(false)
    }

    /** Unpacks a recovery (or boot) image; false when it holds no recovery program. */
    fun install(paths: VmPaths, image: ByteArray, log: (String) -> Unit): Boolean {
        val rd = runCatching { BootImage.ramdisk(image) }.getOrNull()
        if (rd.isNullOrEmpty() || !hasProgram(rd)) { log("recovery: image has no recovery program"); return false }
        return installEntries(paths, rd, log)
    }

    /**
     * Early Samsung kernels (Galaxy S / Tab, Froyo and Gingerbread) carry the recovery inside the kernel: the one built-in
     * initramfs holds Android's init.rc and services AND the recovery (/sbin/recovery, /res/images, /res/recovery.fstab,
     * /recovery.rc). There is no recovery partition; the kernel's /init reads `bootmode=` from the command line and runs
     * /recovery.rc (2), /fota.rc, /lpm.rc, /factorytest.rc or /init.rc. So the ramdisk of the boot image is the recovery's
     * root file system as well. A ramdisk that has /sbin/recovery and no Android of its own (no zygote) is a plain recovery
     * image and is not this (see [AbLayout.isRecoveryRamdisk]).
     */
    fun isEmbedded(rd: List<BootImage.CpioEntry>): Boolean =
        rd.any { it.name == "sbin/recovery" && (it.mode and 0xF000) == 0x8000 } && !AbLayout.isRecoveryRamdisk(rd)

    /** The boot-mode init script the kernel's init runs for recovery (`bootmode=2`), when the ramdisk has one; for the log only. */
    fun embeddedScript(rd: List<BootImage.CpioEntry>): String? = rd.firstOrNull { it.name == "recovery.rc" }?.name

    /** Unpacks the recovery embedded in the ramdisk [rd] of the boot image (see [isEmbedded]); false when there is none. */
    fun installEmbedded(paths: VmPaths, rd: List<BootImage.CpioEntry>, log: (String) -> Unit): Boolean {
        if (!isEmbedded(rd)) return false
        log("recovery: embedded in the kernel's initramfs (Samsung style${embeddedScript(rd)?.let { ", started by /$it" } ?: ""})")
        return installEntries(paths, rd, log)
    }

    /** Unpacks the files of a recovery ramdisk into [dir]. */
    fun installEntries(paths: VmPaths, rd: List<BootImage.CpioEntry>, log: (String) -> Unit): Boolean {
        val out = dir(paths)
        // never deleteRecursively: system/, data/, sdcard/ in it are links to the firmware's partitions and card
        ImageStore.wipe(out)
        out.mkdirs()
        val base = out.canonicalPath
        for (e in rd) {
            val n = e.name.trimStart('/')
            if (n.isEmpty() || n == ".") continue
            val f = File(out, n)
            if (!f.canonicalPath.startsWith(base)) continue
            when (e.mode and 0xF000) {
                0x4000 -> f.mkdirs()
                0xA000 -> { f.parentFile?.mkdirs(); runCatching { Os.symlink(String(e.data), f.path) } }
                0x8000 -> {
                    f.parentFile?.mkdirs(); f.writeBytes(e.data)
                    if (e.mode and 0x49 != 0) f.setExecutable(true, false)
                    f.setReadable(true, false)
                }
            }
        }
        // the rest of the app looks for sbin/recovery
        if (rd.none { it.name == "sbin/recovery" } && File(out, SYSTEM_PROGRAM).isFile) {
            File(out, "sbin").mkdirs()
            Os.symlink("../$SYSTEM_PROGRAM", File(out, "sbin/recovery").path)
        }
        val name = runCatching { File(out, "default.prop").readText() }.getOrDefault("")
            .let { Regex("twrp", RegexOption.IGNORE_CASE).containsMatchIn(it) }.let { if (it) "TWRP" else "" }
        log("recovery: installed ${rd.size} files ${name}".trim())
        return true
    }

    /**
     * Added for AEmulator Plus (2026-12-13): the translator's switches for a 32-bit recovery. The one translator
     * (libqemu_aemuplus_*) reads GUEST_<X> only, and what the former libqemu_kk did by default is now a switch:
     *  - without GUEST_FB_W/H every recovery was told the panel is 480x800;
     *  - without GUEST_FB_PAGES=2, smem_len is one RGB565 screen. minui clears and draws two screens of its mapping,
     *    so it ran past the end of it and died with SIGSEGV in gr_init (exit code 139).
     * No GUEST_INPUT: recovery reads its keys and touch from the FIFO ([InputService.openRecoveryFifo]).
     */
    fun translatorEnv(arch: GuestArch, width: Int, height: Int, fbInfo: File? = null, inputInfo: File? = null, protocolB: Boolean = false,
                      fb32: Boolean = false): Map<String, String> {
        val m = LinkedHashMap<String, String>()
        m["GUEST_FB_W"] = width.toString()
        m["GUEST_FB_H"] = height.toString()
        // A minui that draws 32-bit pixels whatever the driver says (see [drawsOnly32Bit]) is told 32 bpp from the first
        // FBIOGET. No second page for it: with GUEST_FB_PAGES=2 the translator would then report four 32-bit screens
        // (smem_len), twice what the fb0 file holds. With one page minui draws into memory and copies each frame.
        if (fb32) m[TranslatorModes.FB_32BPP] = "1" else m[TranslatorModes.FB_PAGES] = "2"
        if (TRANSLATOR_HANDLES_RECOVERY_HW) {
            fbInfo?.let { m[TranslatorModes.FB_INFO] = it.absolutePath }
            inputInfo?.let { m[TranslatorModes.INPUT_INFO] = it.absolutePath }
            if (protocolB) m[TranslatorModes.INPUT_PROTO] = "B"
        }
        if (arch == GuestArch.ARM) { // as libqemu_kk behaved
            m[TranslatorModes.PATH_TOPDIRS] = "1"
            m[TranslatorModes.THUMB_ODD_PC] = "1"
        }
        return m
    }

    /** Where [writeCpuinfo] puts the file, as the recovery sees it. */
    const val CPUINFO_PATH = "/dev/aemu_cpuinfo"

    /**
     * Added for AEmulator Plus (2026-12-15): TWRP's get_device_id() reads /proc/cpuinfo for a "Serial" line, else a "Hardware"
     * one. With neither (a phone's arm64 kernel prints none) TWRP 2.8.1 copies its never initialised hardware_id into the 64 byte
     * device_id: its log shows the tail of the "Features" line as the id, and it aborted shortly afterwards (exit 139, 0xdeadbaad).
     * Returns [cpuinfo] with a "Serial" line, adding one made from [seed] when there is none.
     */
    internal fun cpuinfoWithSerial(cpuinfo: String, seed: String): String {
        if (cpuinfo.lineSequence().any { it.startsWith("Serial") }) return cpuinfo
        val text = if (cpuinfo.isEmpty() || cpuinfo.endsWith("\n")) cpuinfo else cpuinfo + "\n"
        return text + "Serial\t\t: " + String.format("%016x", seed.hashCode().toLong() and 0xffffffffL) + "\n"
    }

    /** The recovery's /proc/cpuinfo (served by libaemushim, see AEMU_CPUINFO), written into its own tree. */
    fun writeCpuinfo(paths: VmPaths, cpuinfo: String, seed: String): File =
        File(dir(paths), CPUINFO_PATH.removePrefix("/")).apply {
            parentFile?.mkdirs()
            writeText(cpuinfoWithSerial(cpuinfo, seed))
            setReadable(true, false)
        }

    /** What [prepare] learned about the recovery's own binary, for the input service and the screen view. */
    data class Prepared(
        /** the recovery reads touch as multitouch protocol B (LG-style swipe gestures): InputService must send that */
        val touchProtocolB: Boolean = false,
        /** pixel format it draws in (0 = RGB565, 1 = RGBA/RGBX_8888, 2 = BGRA_8888) when the binary tells, else null */
        val format: Int? = null,
        /** human-readable notes for the VM log */
        val notes: List<String> = emptyList(),
        val preloadedTouchProtocolB: Boolean = false,
        /** the translator has to report a 32 bpp framebuffer; [format] is then final (see [drawsOnly32Bit]) */
        val fb32: Boolean = false,
    )

    /** Runtime pieces the ramdisk lacks: device nodes qemu emulates, mount points, the shared framebuffer. */
    fun prepare(paths: VmPaths, sdcard: File?, log: (String) -> Unit = {}, api: Int = 0, settings: VmSettings? = null): Prepared {
        val r = dir(paths)
        // Added 2026-12-16: the ramdisk's absolute links (etc -> /system/etc ...) must point inside this tree, see [relinkAbsoluteSymlinks]
        relinkAbsoluteSymlinks(r, log)
        for (d in listOf("dev/graphics", "dev/input", "tmp", "cache", "data", "system", "sdcard", "proc", "sys", "etc")) File(r, d).mkdirs()
        runCatching { RandomAccessFile(framebufferPage(paths), "rw").use { it.writeInt(-1) } }
        // no tty0 for Cupcake and later: minui gives up on graphics when it opens one but KDSETMODE fails; without it, it skips
        // the step. Android 1.0 / 1.1 are the other way round: their minui needs the node and the translator answers its ioctls
        if (TRANSLATOR_ANSWERS_TTY && needsTty0(api)) {
            runCatching {
                val tty = File(r, "dev/tty0")
                if (!tty.isFile) { tty.delete(); tty.createNewFile() }
                tty.setReadable(true, false); tty.setWritable(true, false)
                log("recovery: /dev/tty0 provided (the minui of Android 1.0 / 1.1 needs it before it opens the framebuffer)")
            }.onFailure { log("recovery: cannot create dev/tty0: ${it.message}") }
        } else File(r, "dev/tty0").delete()

        // Sizing framebuffer: TWRP and minui expect at least 2 pages of double buffering.
        val fb = fb(paths)
        val (w, h) = runCatching { File(paths.root, "dhd.fbgeom").readText().trim().split(Regex("\\s+")).map { it.toInt() } }
            .getOrNull()?.takeIf { it.size >= 2 }?.let { it[0] to it[1] } ?: ((settings?.width ?: 720) to (settings?.height ?: 1280))
        val minSize = (w.toLong() * h * 4 * 2).coerceAtLeast(paths.fb.length())
        runCatching {
            if (java.nio.file.Files.isSymbolicLink(fb.toPath())) fb.delete()
            fb.parentFile?.mkdirs()
            if (!fb.exists() || fb.length() < minSize) {
                RandomAccessFile(fb, "rw").use { it.setLength(minSize) }
            }
        }

        // dynamic recoveries (TWRP, OrangeFox) get librecshim.so preloaded: mount points look mounted, evdev ioctls answered
        runCatching {
            for (lib in listOf("librecshim.so", "libaemushim.so")) {
                EngineAssets.open(paths.ctx, "engines/common/$lib").use { i -> File(r, "sbin/$lib").outputStream().use { i.copyTo(it) } }
                File(r, "sbin/$lib").setReadable(true, false)
            }
        }
        File(r, "dev/aemu_power").let { if (!it.exists()) it.createNewFile() }
        runCatching { File(r, "dhd.fbgeom").writeText("$w $h\n") }

        // Virtual mount table for TWRP/OrangeFox: redirected from /proc/mounts and /proc/self/mounts
        val mounts = """
rootfs / rootfs rw,relatime 0 0
tmpfs /dev tmpfs rw,nosuid,relatime,mode=755 0 0
devpts /dev/pts devpts rw,relatime,mode=600 0 0
proc /proc proc rw,relatime 0 0
sysfs /sys sysfs rw,relatime 0 0
/dev/block/bootdevice/by-name/system /system ext4 rw,relatime 0 0
/dev/block/bootdevice/by-name/userdata /data ext4 rw,relatime 0 0
/dev/block/bootdevice/by-name/cache /cache ext4 rw,relatime 0 0
/dev/block/bootdevice/by-name/boot /boot emmc rw,relatime 0 0
/dev/block/bootdevice/by-name/recovery /recovery emmc rw,relatime 0 0
/data/media/0 /sdcard vfat rw,relatime 0 0
""".trimIndent()
        runCatching { File(r, "tmp/aemu_mounts").writeText(mounts + "\n") }

        // TWRP theme density & flags in default.prop
        runCatching {
            val defProp = File(r, "default.prop")
            val existing = if (defProp.isFile) defProp.readText() else ""
            val density = settings?.density?.takeIf { it > 0 } ?: 320
            val sb = java.lang.StringBuilder(existing)
            if (!existing.contains("ro.sf.lcd_density")) sb.append("\nro.sf.lcd_density=$density\n")
            if (!existing.contains("ro.twrp.boot")) sb.append("ro.twrp.boot=1\n")
            if (!existing.contains("ro.boot.recovery")) sb.append("ro.boot.recovery=1\n")
            if (!existing.contains("ro.product.model")) sb.append("ro.product.model=AEmulator Guest\n")
            defProp.writeText(sb.toString())
        }

        // the system's partitions and memory card, for recoveries that browse or flash files
        for ((name, target) in listOf("system" to File(paths.root, "system"), "data" to File(paths.root, "data"), "cache" to File(paths.root, "cache"))) {
            val link = File(r, name)
            if (!java.nio.file.Files.isSymbolicLink(link.toPath()) && (!link.exists() || (link.isDirectory && !hasFiles(link)))) {
                ImageStore.wipe(link); runCatching { Os.symlink(target.absolutePath, link.path) }
            }
        }
        if (sdcard != null) {
            val link = File(r, "sdcard")
            if (link.isDirectory && link.list().isNullOrEmpty()) { link.delete(); runCatching { Os.symlink(sdcard.absolutePath, link.path) } }
        }
        runCatching { fbInfo(paths).delete(); inputInfo(paths).delete() }
        ensureRecoveryFstab(r, log)
        return prepareStatic(r, log, api, TRANSLATOR_HANDLES_RECOVERY_HW)
    }

    // ---- statically linked recoveries (stock AOSP / vendor ones) --------------------------------------------
    // They cannot get librecshim/libaemushim through LD_PRELOAD, so what the shims do for TWRP is done here:
    // the binary and the tree are adjusted instead.

    private fun prepareStatic(r: File, log: (String) -> Unit, api: Int, translatorDoesHw: Boolean = false): Prepared {
        val bin = File(r, "sbin/recovery")
        val data = runCatching { bin.readBytes() }.getOrNull() ?: return Prepared()
        if (!isStaticArmElf(data)) {
            // Added 2026-12-13 (Acer B1-730HD, x86, KitKat): a static i386 recovery used to skip everything below, so the
            // fstab's block devices did not exist ("stat /dev/block/mmcblk0p4 try 1..10: Permission denied", 20 s lost
            // in wait_for_file) and /proc/mounts was missing. Those two steps do not depend on the CPU.
            if (GuestArch.elfInfo(bin) == (1 to GuestArch.EM_386)) {
                val notes = ArrayList<String>()
                stubBlockDevices(r)?.let { notes += "stubbed $it block device nodes" }
                stubProcMounts(r)
                notes.forEach { log("recovery: $it") }
                return Prepared(notes = notes)
            }
            // Modified for AEmulator Plus (2026-12-15): a 64-bit recovery (TWRP 3.7 on an arm64 tree) has no librecshim.
            // TWRP decides "is it mounted" by comparing st_dev of the mount point and its parent, not by /proc/mounts, and
            // here both are plain folders of one host file system. For a removable volume TWPartition::Mount() (mount(2) is
            // accepted and changes nothing) then calls Update_Size(), which calls Mount() again: a stack overflow (SIGSEGV,
            // exit 139, the log ending at "Data backup size is 0MB"). There is no card or OTG drive to offer here, so those
            // volumes are taken out of the recovery's own fstab.
            if (GuestArch.elfInfo(bin)?.first == 2) {
                if (looksLikeTwrp(r, data)) {
                    val dropped = dropRemovableVolumes(r)
                    if (dropped.isNotEmpty()) log("recovery: removable volumes left out of the fstab: ${dropped.joinToString(" ")}")
                    val made = createMountPoints(r)
                    if (made.isNotEmpty()) log("recovery: mount point folders created: ${made.joinToString(" ")}")
                }
                stubProcMounts(r, force = true)
                log("recovery: /proc/mounts written for the 64-bit recovery")
            }
            // Added 2026-12-15: a dynamic 32-bit TWRP / OrangeFox has the same loop when the volume's folder cannot be created
            // (Vanzo A315: "Can not create '/external_sd' folder"): librecshim can only make an existing folder look mounted.
            if (GuestArch.elfInfo(bin) == (1 to GuestArch.EM_ARM) && looksLikeTwrp(r, data)) {
                val dropped = dropRemovableVolumes(r)
                if (dropped.isNotEmpty()) log("recovery: removable volumes left out of the fstab: ${dropped.joinToString(" ")}")
                // Added 2026-12-15 (Google GMS ARM64 image, TWRP 3.x 32-bit): the fstab edit above found nothing to drop, and the
                // loop came back: mkdir("/external_sd") answers EROFS (the recovery's root is read-only), TWRP never sees a folder,
                // Mount() -> Update_Size() -> Mount() overflows the stack (exit 139 right after "Data backup size is ...MB").
                // librecshim makes "<mount>/." look like another device, but only for a folder that exists, so make them all here.
                val made = createMountPoints(r)
                if (made.isNotEmpty()) log("recovery: mount point folders created: ${made.joinToString(" ")}")
            }
            return Prepared(preloadedTouchProtocolB = GuestArch.elfInfo(bin) == (1 to GuestArch.EM_ARM))
        }
        val notes = ArrayList<String>()
        // pre-2.3 recoveries draw with libpixelflinger, which assembles scanline code into malloc()ed heap and then calls
        // cacheflush(); qemu-user will not run that non-PROT_EXEC page (SIGSEGV with PC at the start of an rw-p heap range)
        val flush = patchCacheflushExec(data)
        if (flush > 0) {
            runCatching { bin.writeBytes(data) }.onFailure { log("recovery: cacheflush patch failed: ${it.message}") }
                .onSuccess { notes += "cacheflush() makes generated code executable (static libc before 2.3)" }
        }
        // bionic 6.0+ (a static recovery carries its own libc) aborts at start-up when personality(PER_LINUX32) fails,
        // and it does on hosts without AArch32; TreeFixer.personalityNoop() only covers the system tree, not this one
        val pers = patchPersonality(data)
        if (pers > 0) {
            runCatching { bin.writeBytes(data) }.onFailure { log("recovery: personality patch failed: ${it.message}") }
                .onSuccess { notes += "personality(PER_LINUX32) made a no-op ($pers)" }
        }
        // the Android app sandbox (seccomp) kills the whole process with SIGSYS inside umount()/umount2()/syslog(); the stock
        // recovery unmounts /efs, /cache... and reads the kernel log on its way up (exit code 159, last trace line is the call).
        // The preloaded shims cannot reach a static binary and libqemu_kk passes the call to the host, so it never gets there
        val um = patchUmount(data)
        if (um > 0) {
            runCatching { bin.writeBytes(data) }.onFailure { log("recovery: umount patch failed: ${it.message}") }
                .onSuccess { notes += "umount()/umount2()/syslog() answered without a system call ($um)" }
        }
        // pld/pldw: the translator accepts them itself (patch 0114); only a native run still needs the words rewritten
        if (!translatorDoesHw) {
            // MediaTek's bionic memcpy (linked into a static recovery too) starts with `pldw [r0]` pairs: PLDW needs the v7 MP
            // extension and qemu insists on bits 15:12 = 1111. Added 2026-12-13 (BLU Life One, MT6589): the recovery died with
            // SIGILL (exit 132) 0.011 s after start at PC 0x5aee4. TreeFixer.pldHints() only walks the system tree.
            // name = null: the binary is its own libc, so the bionic gate applies.
            val pld = runCatching { ElfPatch.pldHintOffsets(data, null) }.onFailure { log("recovery: pld scan failed: ${it.message}") }.getOrDefault(emptyList())
            if (pld.isNotEmpty()) {
                val b = java.nio.ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                for (o in pld) b.putInt(o, b.getInt(o) or 0x0040f000)
                runCatching { bin.writeBytes(data) }.onFailure { log("recovery: pld patch failed: ${it.message}") }
                    .onSuccess { notes += "pld/pldw cache hints rewritten for qemu (${pld.size})" }
            }
        }
        stubBlockDevices(r)?.let { notes += "stubbed $it block device nodes" }
        stubProcMounts(r)
        if (translatorDoesHw) {
            // evdev probes and the framebuffer pitch are answered by the translator (guest_input.c, guest_fb.c); the pixel format
            // and the touch protocol come back through the info files while the recovery runs (GuestVm)
            val fb32 = drawsOnly32Bit(api, data) && !looksLikeTwrp(r, data)
            // RGBX_8888 is what AOSP's minui draws unless the board was built for another order
            val api2 = if (fb32) 1 else chooseFormat(api, null) { false }
            if (fb32) notes += "framebuffer reported as 32 bpp (this recovery draws 32-bit pixels whatever the driver says)"
            notes += "input probes and framebuffer pitch answered by the translator"
            notes.forEach { log("recovery: $it") }
            return Prepared(format = api2, notes = notes, fb32 = fb32)
        }
        // the input FIFO cannot answer EVIOCG* ioctls; vendor recoveries that probe the device (LG: EVIOCGNAME,
        // EVIOCGBIT(EV_ABS) and EVIOCGBIT(0)) would close it and run without any input at all
        val mask = runCatching { patchEvdevProbes(bin, data) }.onFailure { log("recovery: input patch failed: ${it.message}") }.getOrDefault(0)
        if (mask != 0) notes += "input probes accepted (${Integer.toBinaryString(mask)})"
        // stock recoveries print no "Pixel format:" line (TWRP does), so read the setup out of the binary; the same
        // spot is where minui derives its row pitch, which qemu answers for 16 bpp (see patchFramebuffer)
        val fb = runCatching { patchFramebuffer(data)?.also { if (it.patched > 0) bin.writeBytes(data) } }
            .onFailure { log("recovery: framebuffer patch failed: ${it.message}") }.getOrNull()
        val format = chooseFormat(api, fb?.format) { fbWants32Bit(data) }
        if (format != null) notes += when (format) { 0 -> "framebuffer RGB565"; 2 -> "framebuffer BGRA_8888"; else -> "framebuffer 32 bpp RGBX" }
        if (fb != null && fb.patched > 0) notes += "framebuffer pitch matched to the host (${fb.patched} instructions)"
        notes.forEach { log("recovery: $it") }
        return Prepared(touchProtocolB = mask and 1 != 0, format = format, notes = notes)
    }

    /**
     * Android 5.0+ minui prints what FBIOGET_VSCREENINFO answered as "(possibly inaccurate)" and then draws 32-bit pixels,
     * while it takes the row pitch and the pixel size from the driver. Told RGB565 it draws a scrambled screen (Huawei
     * JAT-L41, EMUI 9.1: "surface_blit, pixel_bytes error", rows written at half the pitch).
     */
    internal fun drawsOnly32Bit(api: Int, bin: ByteArray): Boolean =
        api >= 21 && String(bin, Charsets.ISO_8859_1).contains("fb0 reports (possibly inaccurate)")

    /**
     * The pixel format the screen view should read the recovery's framebuffer in (0 RGB565, 1 RGBX_8888, 2 BGRA_8888), or null
     * when nothing is known. [patched] is what [patchFramebuffer] read from the binary and always wins. Otherwise minui before
     * ICS (API < 14: Eclair, Froyo, Gingerbread) draws RGB565 by definition (`vi.bits_per_pixel = 16`), whatever the byte
     * heuristic [wants32] makes of its ARM code: a 16 bpp buffer read as 32 bpp shows the picture four times over (two rows
     * side by side, two pages stacked) in scrambled colours. [wants32] is only consulted for newer firmware.
     */
    internal fun chooseFormat(api: Int, patched: Int?, wants32: () -> Boolean): Int? =
        patched ?: if (api in 1..13) 0 else if (wants32()) 1 else null

    /**
     * Static twin of [ElfPatch.execCacheflush]: a statically linked recovery carries its own copy of bionic's stock ARM
     * `cacheflush` stub and has no symbols to find it by. The stub's literal `0xf0002` (__ARM_NR_cacheflush) sits at most
     * 11 words behind its `stmfd sp!, {...}` entry; [ElfPatch.cacheflushExecBytes] checks the rest (the `ldr r7` that loads
     * that very literal, a following `swi #0`) and returns null for anything that is not the stub or is already patched.
     * Patches [d] in place and returns how many stubs were rewritten.
     */
    internal fun patchCacheflushExec(d: ByteArray): Int {
        val b = java.nio.ByteBuffer.wrap(d).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        var n = 0
        var i = 0
        while (i + 4 <= d.size) {
            if (b.getInt(i) == 0x000F0002) {
                for (k in 1..11) {
                    val off = i - 4 * k
                    if (off < 0) break
                    if ((b.getInt(off) and 0xffff0000.toInt()) == 0xE92D0000.toInt()) { // stmfd sp!, {...}
                        val code = ElfPatch.cacheflushExecBytes(d, off)
                        if (code != null) { System.arraycopy(code, 0, d, off, code.size); n++ }
                        break
                    }
                }
            }
            i += 4
        }
        return n
    }

    /**
     * Same patch as TreeFixer.personalityNoop(), for the static recovery binary: the personality syscall stub
     * (mov ip,r7; mov r7,#136 | ldr r7,[pc,#x]; swi #0) gets "mov r0,#0" instead of the swi. Returns the number of
     * stubs patched; already patched or pre-6.0 binaries have no such stub and give 0.
     */
    internal fun patchPersonality(d: ByteArray): Int {
        val b = java.nio.ByteBuffer.wrap(d).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        var n = 0
        var i = 0
        while (i + 12 <= d.size) {
            if (b.getInt(i) == 0xe1a0c007.toInt() && b.getInt(i + 8) == 0xef000000.toInt()) {
                val w = b.getInt(i + 4)
                val nr = when {
                    w == 0xe3a07088.toInt() -> 136
                    w and 0xfffff000.toInt() == 0xe59f7000.toInt() ->
                        (i + 4 + 8 + (w and 0xfff)).takeIf { it + 4 <= d.size }?.let { b.getInt(it) } ?: -1
                    else -> -1
                }
                if (nr == 136) { b.putInt(i + 8, 0xe3a00000.toInt()); n++ }
            }
            i += 4
        }
        return n
    }

    /**
     * Static recovery stubs for syscalls the Android app sandbox (seccomp) answers with SIGSYS: umount (EABI 22) and
     * umount2 (52) get `mvn r0,#21` (-EINVAL, "not a mount point"), syslog/klogctl (103; the stock recovery reads the
     * kernel log into /tmp/kernel.log) gets `mov r0,#0` (an empty log). Same answers as qemu-senses patches 0072/0073.
     * The stub is `mov r7,#nr; swi #0` (older bionic saves registers first: `stmfd sp!,{r4,r7}` / `mov ip,r7` /
     * `mov ip,sp` within the three words before); the swi is replaced, so the stub's own error path sets errno and
     * returns. Returns the number of stubs patched; Thumb stubs and already patched binaries give 0.
     */
    internal fun patchUmount(d: ByteArray): Int {
        val b = java.nio.ByteBuffer.wrap(d).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val answers = mapOf(
            0xe3a07016.toInt() to 0xe3e00015.toInt(), // mov r7,#22  umount   -> r0 = -EINVAL
            0xe3a07034.toInt() to 0xe3e00015.toInt(), // mov r7,#52  umount2  -> r0 = -EINVAL
            0xe3a07067.toInt() to 0xe3a00000.toInt(), // mov r7,#103 syslog   -> r0 = 0
        )
        var n = 0
        var i = 0
        while (i + 8 <= d.size) {
            val answer = answers[b.getInt(i)]
            if (answer != null && b.getInt(i + 4) == 0xef000000.toInt()) {
                var prologue = false
                for (k in 1..3) {
                    val o = i - 4 * k
                    if (o < 0) break
                    val p = b.getInt(o)
                    if ((p and 0xffff0000.toInt()) == 0xe92d0000.toInt() || p == 0xe1a0c007.toInt() || p == 0xe1a0c00d.toInt()) { prologue = true; break }
                }
                if (prologue) { b.putInt(i + 4, answer); n++ }
            }
            i += 4
        }
        return n
    }

    /**
     * Added for AEmulator Plus (2026-12-14): does the recovery at [bin] need a system-property area of its own?
     *
     * A static recovery carries its own bionic, and that bionic's __system_property_find() walks the (dotted) property name down a
     * tree that starts at area + 0x80. With no area mapped it dereferences NULL + 0x80 + 0x10 (SIGSEGV at 0x90, `ldr r3,[r6,#16]` with
     * r6 = 0x80, right behind strrchr(name, '.')) the moment the recovery reads its first property, which is just after the UI came up
     * (LG L34C, KitKat, exit code 139 in 0.075 s). That was fixed for static i386 recoveries only; a static ARM one under the
     * translator has exactly the same libc and was left out. Not needed (or possible) for:
     *  - a 64-bit recovery: the native engine serves the area itself (AEMU64_PROPS);
     *  - a dynamic ARM recovery (TWRP, OrangeFox): its libc is the firmware's and librecshim covers it, and LD_PRELOAD (which the
     *    runner's wrapper has to drop) is what keeps those shims working.
     */
    internal fun needsPropertyArea(bin: File, arch: GuestArch, is64: Boolean): Boolean {
        if (is64) return false
        return when (arch) {
            GuestArch.X86 -> true
            GuestArch.ARM -> runCatching { isStaticArmElf(bin.readBytes()) }.getOrDefault(false)
            else -> false
        }
    }

    private fun isStaticArmElf(d: ByteArray): Boolean {
        if (d.size < 64 || d[0] != 0x7F.toByte() || d[1] != 'E'.code.toByte() || d[2] != 'L'.code.toByte() || d[3] != 'F'.code.toByte()) return false
        if (d[4].toInt() != 1 || d[5].toInt() != 1) return false // ELF32, little endian
        fun u16(o: Int) = (d[o].toInt() and 0xFF) or ((d[o + 1].toInt() and 0xFF) shl 8)
        fun u32(o: Int) = u16(o) or (u16(o + 2) shl 16)
        if (u16(18) != 40) return false // EM_ARM
        val off = u32(28); val sz = u16(42); val n = u16(44)
        for (i in 0 until n) {
            val h = off + i * sz
            if (h + 4 > d.size) return false
            if (u32(h) == 3) return false // PT_INTERP: dynamic, the preloaded shims cover it
        }
        return true
    }

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun indexOf(h: ByteArray, n: ByteArray, from: Int = 0): Int {
        var i = from
        outer@ while (i <= h.size - n.size) {
            for (j in n.indices) if (h[i + j] != n[j]) { i++; continue@outer }
            return i
        }
        return -1
    }

    /** a Thumb-2 "cmp r0,#0; b<cond> fail; …; b<cond> ok" pair after an input ioctl: nop the first, make the second unconditional */
    private class ProbePatch(val sig: ByteArray, val nopAt: Int, val branchAt: Int)

    private val probePatches = listOf(
        // LG KitKat recovery (G Watch…): ev_add_device — EVIOCGBIT(EV_ABS) must show ABS_MT_POSITION_X/Y (bit 0)
        ProbePatch(hex("002804dda87900f06001602904d0"), 2, 12),
        // the same family's ev_init — EVIOCGBIT(0) must show EV_KEY or EV_REL (bit 1)
        ProbePatch(hex("002803db019b13f0060f03d1"), 2, 10),
        // Samsung ICS stock recovery (Galaxy Tab 8.9 GT-P7300…): the same EVIOCGBIT(0) check, but its result buffer
        // lives at [sp,#0xc]. Without this the FIFO fails the ioctl, minui closes event0 and no volume/power key arrives.
        ProbePatch(hex("002803db039b13f0060f03d1"), 2, 10),
        // CWM 6.0.x built from CyanogenMod 10.x (Prestigio PMP7079D3G_QUAD…): the same ev_init check, but the mask is 0xe
        // (EV_KEY | EV_REL | EV_ABS, CM's minui also takes touch devices). Without it the FIFO fails the ioctl, minui
        // closes event0 and neither Volume Up/Down nor Power ever reaches the menu.
        ProbePatch(hex("002803db039b13f00e0f03d1"), 2, 10),
    )

    /** Bit mask of the known probes now neutralised (patched now or earlier); 0 = none of the known code is in the binary. */
    private fun patchEvdevProbes(bin: File, data: ByteArray): Int {
        val before = data.copyOf()
        val mask = patchEvdevProbes(data)
        if (!data.contentEquals(before)) bin.writeBytes(data)
        return mask
    }

    /** The in-memory part of [patchEvdevProbes]: patches [data] in place, returns the mask of probes now neutralised. */
    internal fun patchEvdevProbes(data: ByteArray): Int {
        var mask = 0
        for ((i, p) in probePatches.withIndex()) {
            val at = indexOf(data, p.sig)
            if (at >= 0) {
                data[at + p.nopAt] = 0x00; data[at + p.nopAt + 1] = 0xBF.toByte()   // nop
                data[at + p.branchAt + 1] = 0xE0.toByte()                           // Bcc.N -> B.N, same target
                mask = mask or (1 shl i)
            } else {
                val done = p.sig.copyOf().also {
                    it[p.nopAt] = 0x00; it[p.nopAt + 1] = 0xBF.toByte(); it[p.branchAt + 1] = 0xE0.toByte()
                }
                if (indexOf(data, done) >= 0) mask = mask or (1 shl i)
            }
        }
        return mask
    }

    private fun u16(d: ByteArray, o: Int) = (d[o].toInt() and 0xFF) or ((d[o + 1].toInt() and 0xFF) shl 8)
    private fun put16(d: ByteArray, o: Int, v: Int) { d[o] = v.toByte(); d[o + 1] = (v shr 8).toByte() }

    /**
     * @param format  pixel format minui draws in, as the host screen view numbers it (0 RGB565, 1 RGBA/RGBX, 2 BGRA)
     * @param patched instructions changed by this call (0 when nothing matched or an earlier run already did it)
     */
    internal class FbFix(val format: Int?, val patched: Int)

    /**
     * qemu answers FBIOGET_FSCREENINFO with line_length = width * 2 whatever bit depth the guest asked for (it
     * pretends to be a 16 bpp panel) and never records FBIOPUT_VSCREENINFO. TWRP divides line_length by the
     * bits_per_pixel qemu reports (16), so it lands on `width` pixels per row. AOSP's minui divides by its own
     * PIXEL_SIZE (4): its rows come out `width/2` pixels apart and its second page starts at yres*line_length
     * (half of where the host reads it), so the screen shows up as several cropped, interleaved copies.
     *
     * The right fix is to let minui see the real pitch: [hookLineLength] doubles `fi.line_length` once, right after
     * the FBIOGET_FSCREENINFO ioctl succeeded, so every later use of it is right for 32 bpp at once: the stride,
     * the second page, the size of the in-memory surface minui draws into and the size gr_flip copies to the
     * screen. Fixing only the stride and the second page is not enough: minui malloc()s `yres * line_length` bytes
     * for its drawing surface and gr_flip() copies that many, so with the halved pitch only the TOP HALF of the
     * screen was ever drawn and sent to the host (the Moto 360 recovery: bottom half unreadable).
     *
     * When the hook cannot be placed (no recognisable ioctl check, no room for it) the per-site fix is used, which
     * changes minui's gr_init in the binary, right after its FBIOGET_FSCREENINFO (movw #0x4602):
     *  - `lsrs rD, rM, #2` (stride = line_length / 4) becomes `#1`: stride = `width`
     *  - `add.w rD, rN, rOff` that follows `cmp.w rX, rOff, lsl #1` (second page = first + yres*line_length)
     *    becomes `add.w rD, rN, rOff, lsl #1`: the page starts `width*height*4` bytes in, like the host reads it
     * It also returns the pixelflinger format that gr_init stores in the surface (`strb rT, [rN, #20]`), because
     * stock recoveries do not say what they draw in: 5 is BGRA_8888 (Moto 360), 1/2 are RGBA/RGBX (LG).
     * Only Thumb-2 code is understood; null when the binary has no such setup.
     */
    internal fun patchFramebuffer(d: ByteArray): FbFix? {
        var at = 0
        var anchor = -1
        var format: Int? = null
        while (at + 4 <= d.size) {
            // movw rX, #0x4602 (FBIOGET_FSCREENINFO): F244 | imm3=6 imm8=02, any register
            if (u16(d, at) == 0xF244 && (u16(d, at + 2) and 0xF0FF) == 0x6002) {
                var found: Int? = null
                var j = at + 4
                val limit = minOf(d.size - 2, at + 0x200)
                while (j < limit && found == null) {
                    val h = u16(d, j)
                    if ((h and 0xFFC0) == 0x7500) { // strb rT, [rN, #20] = GGLSurface.format
                        val rt = h and 7
                        var k = j - 2
                        while (k >= maxOf(at, j - 24)) {
                            val m = u16(d, k)
                            if ((m and 0xF800) == 0x2000 && ((m shr 8) and 7) == rt) { found = m and 0xFF; break }
                            k -= 2
                        }
                    }
                    j += 2
                }
                if (anchor < 0 || (format == null && found != null)) { anchor = at; format = found }
                if (found != null) break
            }
            at += 2
        }
        if (anchor < 0) return null
        val host = when (format) { 4 -> 0; 1, 2 -> 1; 5 -> 2; else -> null }
        if (format == 4) return FbFix(host, 0) // 16 bpp: line_length is already right
        val end = grInitEnd(d, anchor)
        hookLineLength(d, anchor, end)?.let { return FbFix(host, it) }
        var patched = 0
        var j = anchor + 4
        while (j < end) {
            val h = u16(d, j)
            if ((h and 0xFFC0) == 0x0880) { put16(d, j, (h and 0x3F) or 0x0840); patched++ } // lsrs rD, rM, #2 -> #1
            j += 2
        }
        if (patched == 0) return FbFix(host, 0)
        j = anchor + 4
        while (j < end) {
            // cmp.w rN, rOff, lsl #1: is the double buffering test (smem_len >= 2 * yres * line_length)
            if ((u16(d, j) and 0xFFF0) == 0xEBB0 && (u16(d, j + 2) and 0xFFF0) == 0x0F40) {
                val off = u16(d, j + 2) and 0xF
                var k = j + 4
                while (k < minOf(end, j + 0x40)) {
                    val h1 = u16(d, k); val h2 = u16(d, k + 2)
                    // add.w rD, rN, rM (no shift)
                    if ((h1 and 0xFFF0) == 0xEB00 && (h2 and 0xF0F0) == 0) {
                        val rn = h1 and 0xF; val rm = h2 and 0xF
                        if (rm == off) { put16(d, k + 2, h2 or 0x40); patched++; break }
                        if (rn == off) { put16(d, k, (h1 and 0xFFF0) or rm); put16(d, k + 2, (h2 and 0xFFF0) or rn or 0x40); patched++; break }
                    }
                    k += 2
                }
                break
            }
            j += 2
        }
        return FbFix(host, patched)
    }

    /** gr_init ends at its `pop.w {…, pc}` */
    private fun grInitEnd(d: ByteArray, anchor: Int): Int {
        var end = minOf(d.size - 4, anchor + 0x180)
        var j = anchor + 4
        while (j < end) { if (u16(d, j) == 0xE8BD && (u16(d, j + 2) and 0x8000) != 0) { end = j; break }; j += 2 }
        return end
    }

    // ---- line_length hook ------------------------------------------------------------------------------------

    private const val HOOK_BYTES = 20                 // push r0 / ldr / lsl / str / pop r0
    // the cave holds HOOK_BYTES, then the displaced instructions (4 or 6 bytes), then the 4-byte branch back
    private fun caveBytes(moved: Int) = HOOK_BYTES + moved + 4

    private fun u32(d: ByteArray, o: Int) = u16(d, o) or (u16(d, o + 2) shl 16)
    private fun put32(d: ByteArray, o: Int, v: Int) { put16(d, o, v and 0xFFFF); put16(d, o + 2, v ushr 16) }

    /** B.W (T4) `from` -> `to`, both as offsets in the same segment; the two halfwords packed low-first, null when out of range */
    private fun encodeBw(from: Int, to: Int): Int? {
        val off = to - (from + 4)
        if (off < -(1 shl 24) || off >= (1 shl 24) || off and 1 != 0) return null
        val s = (off shr 24) and 1
        val j1 = (if (((off shr 23) and 1) xor s == 0) 1 else 0)
        val j2 = (if (((off shr 22) and 1) xor s == 0) 1 else 0)
        val h1 = 0xF000 or (s shl 10) or ((off shr 12) and 0x3FF)
        val h2 = 0x9000 or (j1 shl 13) or (j2 shl 11) or ((off shr 1) and 0x7FF)
        return h1 or (h2 shl 16)
    }

    /** where the B.W at [at] goes, as an offset, or null when it is not one */
    private fun decodeBw(d: ByteArray, at: Int): Int? {
        val h1 = u16(d, at); val h2 = u16(d, at + 2)
        if ((h1 and 0xF800) != 0xF000 || (h2 and 0xD000) != 0x9000) return null
        val s = (h1 shr 10) and 1
        val i1 = ((h2 shr 13) and 1 xor s) xor 1
        val i2 = ((h2 shr 11) and 1 xor s) xor 1
        var off = (s shl 24) or (i1 shl 23) or (i2 shl 22) or ((h1 and 0x3FF) shl 12) or ((h2 and 0x7FF) shl 1)
        if (s == 1) off = off or (-1 shl 25)
        return at + 4 + off
    }

    /** a 16-bit Thumb instruction that can be moved elsewhere unchanged: nothing PC-relative, no branch, no IT */
    private fun relocatable16(h: Int): Boolean {
        if ((h and 0xF800) == 0x4800) return false                         // ldr rN,[pc,#imm]
        if ((h and 0xF800) == 0xA000) return false                         // adr / add rN,pc,#imm
        if ((h and 0xF000) == 0xD000) return false                         // b<cond>, svc, udf
        if ((h and 0xF800) == 0xE000) return false                         // b
        if ((h and 0xF500) == 0xB100) return false                         // cbz / cbnz
        if ((h and 0xFF00) == 0xBD00) return false                         // pop {..., pc}
        if ((h and 0xFF00) == 0xBF00 && h != 0xBF00) return false          // it / hints other than nop
        if ((h and 0xFC00) == 0x4400) {                                    // add/cmp/mov on high registers, bx/blx
            if ((h and 0xFF00) == 0x4700) return false
            val rm = (h shr 3) and 0xF
            val rd = (h and 7) or ((h shr 4) and 8)
            if (rm == 15 || rd == 15) return false
        }
        return true
    }

    /**
     * Length (4 or 6 bytes) of the whole instructions at [at] that a 4-byte B.W can replace, or null when one of them
     * cannot be moved: a 32-bit instruction, two 16-bit ones, or a 16-bit one followed by a 32-bit one.
     */
    private fun movedLength(d: ByteArray, at: Int): Int? {
        var n = 0
        while (n < 4) {
            if (at + n + 2 > d.size) return null
            val wide = (u16(d, at + n) and 0xF800) >= 0xE800
            if (wide) {
                if (at + n + 4 > d.size || !relocatable32(d, at + n)) return null
                n += 4
            } else {
                if (!relocatable16(u16(d, at + n))) return null
                n += 2
            }
        }
        return n
    }

    private fun signExtend(v: Int, bits: Int) = (v shl (32 - bits)) shr (32 - bits)

    /** whether a branch in [from, to) lands in [lo, hi); a linear sweep, so a false alarm only means the hook is not used */
    private fun branchInto(d: ByteArray, from: Int, to: Int, lo: Int, hi: Int): Boolean {
        var j = from and 1.inv()
        while (j + 2 <= to) {
            val h = u16(d, j)
            var target: Int? = null
            when {
                (h and 0xF000) == 0xD000 && ((h shr 8) and 0xF) < 0xE -> target = j + 4 + 2 * signExtend(h and 0xFF, 8)
                (h and 0xF800) == 0xE000 -> target = j + 4 + 2 * signExtend(h and 0x7FF, 11)
                (h and 0xF500) == 0xB100 -> target = j + 4 + ((((h shr 9) and 1) shl 6) or (((h shr 3) and 0x1F) shl 1))
                (h and 0xF800) == 0xF000 && j + 4 <= d.size -> {
                    val h2 = u16(d, j + 2)
                    if ((h2 and 0xD000) == 0x9000) target = decodeBw(d, j)
                    else if ((h2 and 0xD000) == 0x8000) { // b<cond>.w
                        val s = (h shr 10) and 1
                        val imm = (s shl 20) or (((h2 shr 11) and 1) shl 19) or (((h2 shr 13) and 1) shl 18) or
                            ((h and 0x3F) shl 12) or ((h2 and 0x7FF) shl 1)
                        target = j + 4 + signExtend(imm, 21)
                    }
                }
            }
            if (target != null && target >= lo && target < hi) return true
            j += 2
        }
        return false
    }

    /** a 32-bit Thumb-2 instruction that can be moved elsewhere unchanged: nothing PC-relative, no branch */
    private fun relocatable32(d: ByteArray, at: Int): Boolean {
        val h1 = u16(d, at); val h2 = u16(d, at + 2)
        if ((h1 and 0xF800) < 0xE800) return false                         // a 16-bit instruction
        if ((h1 and 0xF800) == 0xF000 && (h2 and 0x8000) != 0) return false // branches, bl, misc control
        if ((h1 and 0xFE00) == 0xF800 && (h1 and 0xF) == 0xF) return false  // ldr/str with Rn = pc (literal)
        if ((h1 and 0xFE50) == 0xE850 && (h1 and 0xF) == 0xF) return false  // ldrd/ldrex… literal
        if ((h1 and 0xFFF0) == 0xE8D0) return false                         // tbb/tbh/ldrex…
        if ((h1 and 0xFBFF) == 0xF2AF || (h1 and 0xFBFF) == 0xF20F) return false // adr.w
        return true
    }

    /**
     * Doubles fi.line_length right after minui's FBIOGET_FSCREENINFO succeeded (see [patchFramebuffer]); the
     * instruction that follows the ioctl's error check is moved into free space at the end of the executable
     * segment, behind a few instructions that scale the field, and replaced with a branch there:
     *
     *     push {r0}; ldr.w r0,[rFI,#0x2c]; lsl.w r0,r0,#1; str.w r0,[rFI,#0x2c]; pop {r0}   (no flags touched)
     *     <the moved instruction(s)>; b.w back
     *
     * A B.W needs 4 bytes, so what is moved is one 32-bit instruction, or two 16-bit ones (or a 16-bit and a 32-bit one,
     * the B.W then being followed by a nop). Samsung's ICS recovery has `str r5,[sp]; movs r2,#3` right there.
     *
     * Recognised shape (AOSP 4.4 / Wear gr_init): `movw r1,#0x4602; …; mov r2,rFI; bl ioctl; cmp r0,#0; bge ok`
     * with rFI a callee-saved register (it is the address of `fi`). Returns the number of words changed, 0 when the
     * hook is already there, null when the binary does not look like that (the caller then falls back).
     * A binary an older version of this app patched piecewise (stride and second page) is put back first.
     */
    private fun hookLineLength(d: ByteArray, anchor: Int, end: Int): Int? {
        // the ioctl call and the register that holds &fi
        var rFi = -1
        var bl = -1
        var j = anchor + 4
        while (j < minOf(d.size - 4, anchor + 0x20)) {
            val h = u16(d, j)
            if ((h and 0xFF87) == 0x4602) rFi = (h shr 3) and 0xF                  // mov r2, rM
            val h2 = u16(d, j + 2)
            if ((h and 0xF800) == 0xF000 && ((h2 and 0xD000) == 0xD000 || (h2 and 0xD000) == 0xC000)) { bl = j; break } // bl / blx
            j += 2
        }
        if (bl < 0 || rFi !in 4..11) return null
        // cmp r0,#0 ; bge/bpl ok (the hook goes to `ok`)  |  cmp r0,#0 ; blt/bmi fail (the hook goes right behind it)
        if (bl + 8 > d.size || u16(d, bl + 4) != 0x2800) return null
        val br = u16(d, bl + 6)
        if ((br and 0xF000) != 0xD000) return null
        val cond = (br shr 8) and 0xF
        val imm = (br and 0xFF).let { if (it >= 0x80) it - 0x100 else it }
        val hook = when {
            (cond == 0xA || cond == 0x5) && imm >= 0 -> bl + 6 + 4 + 2 * imm
            (cond == 0xB || cond == 0x4) && imm > 0 -> bl + 8
            else -> return null
        }
        if (hook + 4 > d.size) return null

        // already installed? (the moved instruction is behind a branch into the cave, whose first word is ours)
        decodeBw(d, hook)?.let { cave ->
            if (cave in 0..d.size - HOOK_BYTES - 4 && u32(d, cave) == 0x0D04F84D && u32(d, cave + 4) == (0x002CF8D0 or rFi)) return 0
        }
        val moved = movedLength(d, hook) ?: return null
        // nothing may jump into the middle of what is moved (a jump to `hook` itself is fine: it runs the B.W)
        if (branchInto(d, maxOf(0, anchor - 0x200), minOf(d.size - 4, end), hook + 2, hook + moved)) return null

        // free space: zero padding behind the last executable segment, still inside its last page
        val size = caveBytes(moved)
        val cave = findCave(d, hook, size) ?: return null
        val back = encodeBw(cave.start + HOOK_BYTES + moved, hook + moved) ?: return null
        val there = encodeBw(hook, cave.start) ?: return null
        put32(d, cave.start, 0x0D04F84D)                            // str r0,[sp,#-4]!  (push {r0})
        put32(d, cave.start + 4, 0x002CF8D0 or rFi)                 // ldr.w r0,[rFI,#0x2c]
        put32(d, cave.start + 8, 0x0040EA4F)                        // lsl.w r0,r0,#1
        put32(d, cave.start + 12, 0x002CF8C0 or rFi)                // str.w r0,[rFI,#0x2c]
        put32(d, cave.start + 16, 0x0B04F85D)                       // ldr r0,[sp],#4  (pop {r0})
        System.arraycopy(d, hook, d, cave.start + HOOK_BYTES, moved) // the instructions the branch replaces
        put32(d, cave.start + HOOK_BYTES + moved, back)
        put32(d, hook, there)
        if (moved == 6) put16(d, hook + 4, 0xBF00)                  // nop over the tail of the second instruction
        put32(d, cave.header + 16, cave.fileSize + cave.start + size - cave.end) // p_filesz
        put32(d, cave.header + 20, cave.memSize + cave.start + size - cave.end)  // p_memsz
        var changed = 3
        // an earlier version of this app halved the stride and doubled the second page instead: undo that, the
        // hook makes the original instructions right
        changed += undoPitchPatch(d, anchor, end)
        return changed
    }

    private class Cave(val start: Int, val end: Int, val header: Int, val fileSize: Int, val memSize: Int)

    /** zero bytes after the end of the executable PT_LOAD holding [at] that the loader maps anyway (rest of its page) */
    private fun findCave(d: ByteArray, at: Int, size: Int): Cave? {
        if (d.size < 64 || u32(d, 0) != 0x464C457F || d[4].toInt() != 1 || d[5].toInt() != 1) return null
        val off = u32(d, 28); val sz = u16(d, 42); val n = u16(d, 44)
        if (sz < 32 || off < 52 || off + n * sz > d.size) return null
        for (i in 0 until n) {
            val h = off + i * sz
            if (u32(d, h) != 1 || (u32(d, h + 24) and 1) == 0) continue            // PT_LOAD, executable
            val po = u32(d, h + 4); val va = u32(d, h + 8); val fs = u32(d, h + 16); val ms = u32(d, h + 20)
            if (at < po || at + 4 > po + fs || fs != ms) continue
            val end = po + fs
            val start = (end + 3) and 3.inv()
            val pageEndVa = (va + fs + 0xFFF) and 0xFFF.inv()
            val pageEnd = po + (pageEndVa - va)                             // end of the last mapped page, as a file offset
            if (start + size > pageEnd || start + size > d.size) return null
            for (k in 0 until n) {                                          // no other segment may use that page
                val g = off + k * sz
                if (k == i || u32(d, g) != 1) continue
                val gv = u32(d, g + 8); val gm = u32(d, g + 20)
                if (gm != 0 && gv < pageEndVa && gv + gm > va + fs) return null
            }
            for (k in end until start + size) if (d[k].toInt() != 0) return null
            return Cave(start, end, h, fs, ms)
        }
        return null
    }

    /**
     * Reverts what [patchFramebuffer] used to do per site (`lsrs …,#1` strides, `add.w … lsl #1` for the second
     * page) in binaries patched by an older version; only when the second page's patched `add.w` is there, since
     * that is what tells an old patch apart from an original instruction.
     */
    private fun undoPitchPatch(d: ByteArray, anchor: Int, end: Int): Int {
        var j = anchor + 4
        var undone = 0
        while (j < end) {
            if ((u16(d, j) and 0xFFF0) == 0xEBB0 && (u16(d, j + 2) and 0xFFF0) == 0x0F40) {
                val off = u16(d, j + 2) and 0xF
                var k = j + 4
                while (k < minOf(end, j + 0x40)) {
                    val h1 = u16(d, k); val h2 = u16(d, k + 2)
                    // add.w rD, rN, rM, lsl #1 with rM = the cmp's operand: the old patch's result
                    if ((h1 and 0xFFF0) == 0xEB00 && (h2 and 0xF0F0) == 0x0040 && (h2 and 0xF) == off) {
                        put16(d, k + 2, h2 and 0x40.inv()); undone++
                        var m = anchor + 4
                        while (m < end) {
                            val h = u16(d, m)
                            if ((h and 0xFFC0) == 0x0840) { put16(d, m, (h and 0x3F) or 0x0880); undone++ }
                            m += 2
                        }
                        return undone
                    }
                    k += 2
                }
                break
            }
            j += 2
        }
        return 0
    }

    /**
     * minui's fbdev setup stores bits_per_pixel (0x20) just before FBIOPUT_VSCREENINFO (0x4601). Looks for a
     * `movw rX,#0x4601` and an immediate 0x20 in the code right before it (Thumb-2 and ARM encodings).
     */
    private fun fbWants32Bit(d: ByteArray): Boolean {
        fun b(i: Int) = d[i].toInt() and 0xFF
        for (i in 0 until d.size - 4) {
            val thumbMovw = b(i) == 0x44 && b(i + 1) == 0xF2 && b(i + 2) == 0x01 && (b(i + 3) and 0xF0) == 0x60
            val armMovw = b(i) == 0x01 && (b(i + 1) and 0x0F) == 0x06 && b(i + 2) == 0x04 && b(i + 3) == 0xE3
            if (!thumbMovw && !armMovw) continue
            for (j in maxOf(0, i - 128) until i) {
                if (b(j) == 0x20 && b(j + 1) in 0x20..0x27) return true                                   // movs rN,#0x20
                if (j + 3 < d.size && b(j) == 0x4F && b(j + 1) == 0xF0 && b(j + 2) == 0x20 && (b(j + 3) and 0xF0) == 0) return true // mov.w rN,#0x20
                if (j + 3 < d.size && b(j) == 0x20 && (b(j + 1) and 0x0F) == 0 && b(j + 2) == 0xA0 && b(j + 3) == 0xE3) return true // mov rN,#0x20
            }
        }
        return false
    }

    private val removableMounts = setOf("/external_sd", "/external_sdcard", "/sdcard1", "/usbotg", "/usb-otg", "/usb_otg", "/usbstorage")

    /**
     * The mount point of a fstab / twrp.flags [line] that describes a removable volume, else null. Removable: flagged
     * "removable" or "voldmanaged=", or one of the usual card / OTG mount points. /sdcard is kept: it is the internal storage.
     */
    internal fun removableMount(line: String): String? {
        val p = line.trim().takeIf { it.isNotEmpty() && !it.startsWith("#") }?.split(Regex("\\s+")) ?: return null
        if (p.size < 2) return null
        val voldManaged = Regex("voldmanaged=([^:,;\\s]+)").find(line)?.groupValues?.get(1)
        // "<mount> <type> <device>" or "<device> <mount> <type>"; a vold line has "auto" for the mount point
        val mount = if (p[1].startsWith("/") && !p[1].startsWith("/dev/")) p[1] else if (voldManaged != null) "/$voldManaged" else p[0]
        val flagged = voldManaged != null || p.drop(2).any { f -> f.split(';', ',', '=').any { it.trim('"') == "removable" } }
        return mount.takeIf { it != "/sdcard" && (flagged || it in removableMounts) }
    }

    /**
     * Added 2026-12-16 (OrangeFox R12 on "Google GMS on ARM64", 64-bit, exit 255 after 0.1 s: "Unable to open fstab at
     * '/etc/recovery.fstab'" although the file is in the tree). A recovery ramdisk's links are absolute (etc -> /system/etc,
     * etc/mtab -> /proc/mounts ...). The translator puts the recovery's root in front of the PATH a system call gets, but the
     * host kernel resolves a link's TARGET itself, from the host's root, where /system/etc does not exist. Every file behind
     * such a link was missing for the recovery. Rewritten here as links relative to the link's own folder, so both views agree.
     * Links of ours out of the tree (system, data, cache, sdcard) and the kernel's own folders (proc, sys, dev) are left alone.
     * Safe to run again: a relative link is skipped.
     */
    internal fun relinkAbsoluteSymlinks(r: File, log: (String) -> Unit = {}): Int {
        val root = r.absoluteFile.toPath().normalize()
        val outside = r.absoluteFile.parentFile?.parent ?: r.absolutePath
        var n = 0
        val skipTop = setOf("proc", "sys", "dev")
        runCatching {
            java.nio.file.Files.walkFileTree(root, object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                override fun visitFile(file: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                    if (attrs.isSymbolicLink) {
                        runCatching {
                            val target = java.nio.file.Files.readSymbolicLink(file).toString()
                            val top = target.trimStart('/').substringBefore('/')
                            if (target.startsWith("/") && !target.startsWith(outside) && top !in skipTop && top.isNotEmpty()) {
                                val dest = root.resolve(target.trimStart('/')).normalize()
                                val rel = file.parent.relativize(dest).toString().ifEmpty { "." }
                                java.nio.file.Files.delete(file)
                                java.nio.file.Files.createSymbolicLink(file, java.nio.file.Paths.get(rel))
                                n++
                            }
                        }
                    }
                    return java.nio.file.FileVisitResult.CONTINUE
                }
                // never walk into a folder that is a link of ours to the firmware (links are not followed by walkFileTree anyway)
                override fun visitFileFailed(file: java.nio.file.Path, exc: java.io.IOException) = java.nio.file.FileVisitResult.CONTINUE
            })
        }.onFailure { log("recovery: absolute links not rewritten: ${it.message}") }
        if (n > 0) log("recovery: $n absolute symlinks of the ramdisk rewritten to point inside the tree")
        return n
    }

    /**
     * Added 2026-12-16: TWRP / OrangeFox read /etc/recovery.fstab first and fail out of recovery without it ("Critical Error:
     * Unable to open fstab"). When that path does not resolve to a file in the tree, copy the fstab the ramdisk keeps elsewhere
     * (system/etc, res, twrp.fstab) to etc/recovery.fstab. Returns true when /etc/recovery.fstab is there afterwards.
     */
    internal fun ensureRecoveryFstab(r: File, log: (String) -> Unit = {}): Boolean {
        fun usable(f: File?) = f != null && f.isFile && f.length() > 0 && f.canRead()
        if (usable(guestFile(r, "etc/recovery.fstab"))) return true
        val src = listOf("system/etc/recovery.fstab", "system/etc/twrp.fstab", "etc/twrp.fstab", "res/recovery.fstab", "system_root/system/etc/recovery.fstab", "vendor/etc/recovery.fstab")
            .firstNotNullOfOrNull { n -> guestFile(r, n)?.takeIf { usable(it) } }
        if (src == null) { log("recovery: no recovery.fstab found in the tree (stock recoveries before Android 2.x have none)"); return false }
        val etc = File(r, "etc")
        val dest = File(etc, "recovery.fstab")
        // a dangling link for etc/recovery.fstab (or for etc itself) is replaced by a real file in a real folder
        if (java.nio.file.Files.isSymbolicLink(dest.toPath())) runCatching { dest.delete() }
        if (java.nio.file.Files.isSymbolicLink(etc.toPath()) && guestFile(r, "etc")?.isDirectory != true) runCatching { etc.delete() }
        etc.mkdirs()
        val ok = runCatching {
            if (java.nio.file.Files.isSymbolicLink(etc.toPath())) {
                // etc -> system/etc and system/etc/recovery.fstab absent: write into the folder the link leads to
                File(guestFile(r, "etc") ?: etc, "recovery.fstab").let { src.copyTo(it, overwrite = true); it.setReadable(true, false) }
            } else {
                src.copyTo(dest, overwrite = true); dest.setReadable(true, false)
            }
            true
        }.getOrElse { log("recovery: cannot place /etc/recovery.fstab: ${it.message}"); false }
        if (ok) log("recovery: /etc/recovery.fstab was missing, copied from ${src.relativeTo(r).path}")
        return ok
    }

    /**
     * Added 2026-12-18 (Motorola ThinkPhone, A/B, stock recovery, exit 134 after 0.035 s: "Error updating for slotselect",
     * "failed to load fstab from '/etc/recovery.fstab'", then "Check failed: !fstab.empty()"). libfs_mgr turns every
     * "slotselect" line of an fstab into "<partition>_a" / "_b" from ro.boot.slot_suffix (or androidboot.slot_suffix of the
     * kernel command line) and refuses the WHOLE file when it finds neither. The recovery has no bootloader, so nothing sets it.
     * True when one of the recovery's fstab files carries a slotselect flag, i.e. when the property is needed.
     */
    internal fun fstabNeedsSlotSuffix(r: File): Boolean {
        for (name in listOf("etc/recovery.fstab", "system/etc/recovery.fstab", "res/recovery.fstab", "etc/twrp.fstab", "system/etc/twrp.fstab", "vendor/etc/recovery.fstab")) {
            val f = guestFile(r, name)?.takeIf { it.isFile } ?: continue
            val hit = runCatching {
                f.readLines().any { line ->
                    val t = line.trim()
                    !t.startsWith("#") && Regex("(^|[\\s,:;])slotselect(_other)?($|[\\s,:;])").containsMatchIn(t)
                }
            }.getOrDefault(false)
            if (hit) return true
        }
        return false
    }

    /** Properties the recovery's own area needs on top of the ramdisk's default.prop (empty for a recovery with a plain fstab). */
    internal fun recoveryBootProps(r: File): Map<String, String> =
        if (fstabNeedsSlotSuffix(r)) linkedMapOf("ro.boot.slot_suffix" to "_a", "ro.boot.slot" to "a") else emptyMap()

    /** [path] inside the recovery root [r], following the ramdisk's symlinks as the guest sees them (absolute = under [r]). */
    private fun guestFile(r: File, path: String): File? {
        val todo = ArrayDeque(path.split('/'))
        var done = r
        var hops = 0
        while (todo.isNotEmpty()) {
            val part = todo.removeFirst()
            if (part.isEmpty() || part == ".") continue
            if (part == "..") { if (done != r) done = done.parentFile ?: r; continue }
            val next = File(done, part)
            if (!java.nio.file.Files.isSymbolicLink(next.toPath())) { done = next; continue }
            if (++hops > 16) return null
            val target = java.nio.file.Files.readSymbolicLink(next.toPath()).toString()
            // a link of ours out of the root (/system, /data...) points at the firmware's partitions: never edit those
            if (target.startsWith(r.absoluteFile.parentFile?.parent ?: r.absolutePath)) return null
            if (target.startsWith("/")) done = r
            todo.addAll(0, target.split('/'))
        }
        return done
    }

    /**
     * TWRP / OrangeFox by the tree (default.prop, twres, orangefox.sh) or, when a repacked ramdisk has lost those, by the
     * binary itself: a dynamic recovery that carries TWRP's own strings is one.
     */
    private fun looksLikeTwrp(r: File, bin: ByteArray): Boolean {
        if (kindOf(r).let { it == Kind.TWRP || it == Kind.ORANGEFOX }) return true
        if (File(r, "twres").isDirectory || File(r, "sbin/twrp").exists()) return true
        return runCatching {
            val text = String(bin, Charsets.ISO_8859_1)
            text.contains("TWRP") || text.contains("twrp") || text.contains("Update_Size") || text.contains("Backup folder set to")
        }.getOrDefault(false)
    }

    /**
     * The recovery's root is read-only, so TWRP's own mkdir() of a volume's mount point answers EROFS ("Can not create
     * '/external_sd' folder") and it loops in Mount()/Update_Size(). Make every folder it will ask for: the volumes of the
     * fstab (removable ones included, even when the fstab line could not be dropped) and the usual card / OTG names.
     */
    internal fun createMountPoints(r: File): List<String> {
        val wanted = LinkedHashSet<String>()
        for (name in listOf("etc/recovery.fstab", "etc/twrp.fstab", "etc/twrp.flags", "system/etc/recovery.fstab", "system/etc/twrp.flags", "res/recovery.fstab")) {
            val f = guestFile(r, name)?.takeIf { it.isFile } ?: continue
            for (line in runCatching { f.readLines() }.getOrDefault(emptyList())) {
                // a line commented out by dropRemovableVolumes ("# aemu: ...") still names a folder TWRP may ask for
                val t = line.trim().removePrefix("#").trim().removePrefix("aemu:").trim()
                val mount = removableMount(t)
                if (mount != null && mount.startsWith("/") && mount.length > 1 && mount != "/sdcard") wanted += mount
            }
        }
        wanted += listOf("/external_sd", "/usb-otg")   // the two librecshim is told about (AEMU_MOUNTS)
        val made = ArrayList<String>()
        for (m in wanted) {
            val rel = m.trim('/')
            if (rel.isEmpty() || rel.contains("..")) continue
            // never replace or shadow the real trees (/system, /data, /cache are links to the firmware's partitions)
            if (rel in setOf("system", "data", "cache", "sdcard", "proc", "sys", "dev", "etc", "sbin", "tmp", "boot", "recovery")) continue
            val dir = File(r, rel)
            if (java.nio.file.Files.isSymbolicLink(dir.toPath()) || dir.isDirectory) continue
            if (dir.exists()) continue
            if (runCatching { dir.mkdirs() }.getOrDefault(false)) {
                runCatching { dir.setReadable(true, false); dir.setWritable(true, false); dir.setExecutable(true, false) }
                made += m
            }
        }
        return made
    }

    /** Comments the removable volumes out of the recovery's fstab files; returns their mount points. */
    internal fun dropRemovableVolumes(r: File): List<String> {
        val dropped = LinkedHashSet<String>()
        for (name in listOf("etc/recovery.fstab", "etc/twrp.fstab", "etc/twrp.flags", "system/etc/recovery.fstab", "system/etc/twrp.flags")) {
            val f = guestFile(r, name)?.takeIf { it.isFile } ?: continue
            var changed = false
            val lines = f.readLines().map { line ->
                val mount = removableMount(line)
                if (mount == null) line else { dropped += mount; changed = true; "# aemu: $line" }
            }
            if (changed) runCatching { f.writeText(lines.joinToString("\n", postfix = "\n")) }
        }
        return dropped.toList()
    }

    private class Vol(val mount: String, val fs: String, val device: String)

    /** recovery.fstab in either column order: "<device> <mount> <type>" (newer) or "<mount> <type> <device>" (older) */
    private fun volumes(r: File): List<Vol> {
        val fstab = listOf("etc/recovery.fstab", "etc/twrp.fstab", "res/recovery.fstab").mapNotNull { guestFile(r, it) }.firstOrNull { it.isFile } ?: return emptyList()
        return fstab.readLines().mapNotNull { line ->
            val p = line.trim().takeIf { it.isNotEmpty() && !it.startsWith("#") }?.split(Regex("\\s+")) ?: return@mapNotNull null
            if (p.size < 3) null
            else if (p[0].startsWith("/dev/") || p[0] == "ramdisk" || p[0] == "tmpfs") Vol(p[1], p[2], p[0])
            else Vol(p[0], p[1], p[2])
        }
    }

    /**
     * Block device paths from recovery.fstab as empty files: without them the recovery polls for every
     * partition once a second (wait_for_file) and takes tens of seconds to show anything.
     */
    private fun stubBlockDevices(r: File): Int? {
        var made = 0
        for (v in volumes(r)) {
            if (!v.device.startsWith("/dev/block/")) continue
            val f = File(r, v.device.removePrefix("/"))
            if (f.exists()) continue
            runCatching { f.parentFile?.mkdirs(); f.createNewFile(); f.setReadable(true, false); f.setWritable(true, false); made++ }
        }
        return made.takeIf { it > 0 }
    }

    /** /proc/mounts for the recovery's volume scan ("E:failed to scan mounted volumes" otherwise, on screen and in the log) */
    private fun stubProcMounts(r: File, force: Boolean = false) {
        val f = File(r, "proc/mounts")
        if (f.exists() && !force) return
        val text = StringBuilder()
        // "auto" (TWRP's removable storage) is reported as vfat; the tree has a directory at every mount point
        val fsOk = setOf("ext4", "ext3", "ext2", "f2fs", "vfat", "rfs", "ramdisk") + if (force) setOf("auto") else emptySet()
        val seen = HashSet<String>()
        if (force) {
            text.append("rootfs / rootfs rw 0 0\nproc /proc proc rw 0 0\nsysfs /sys sysfs rw 0 0\n")
            text.append("/data/media /sdcard vfat rw 0 0\n"); seen += "/sdcard"
        }
        for (v in volumes(r)) {
            if (v.fs in fsOk && v.mount.length > 1 && v.mount.startsWith("/") && seen.add(v.mount))
                text.append("${v.device} ${v.mount} ${if (v.fs == "ramdisk") "tmpfs" else if (v.fs == "auto") "vfat" else v.fs} rw 0 0\n")
        }
        if (text.isNotEmpty()) runCatching { f.parentFile?.mkdirs(); f.writeText(text.toString()); f.setReadable(true, false) }
    }

    /** a ramdisk mount point may hold empty folders (TWRP: system/bin); it still gets linked to the partition */
    private fun hasFiles(d: File): Boolean = d.listFiles().orEmpty().any {
        java.nio.file.Files.isSymbolicLink(it.toPath()) || !it.isDirectory || hasFiles(it)
    }
}
