package app.aemu.core

import android.content.Context
import android.os.Environment
import android.system.Os
import java.io.File
import java.nio.file.Files

/**
 * Общая папка «карты памяти»: лежит в памяти телефона (Внутренний накопитель/AEmulator/<образ>),
 * гость видит её по своим путям (/mnt/sdcard, /sdcard, /storage/…) — их подменяет qemu (DHD_SDCARD).
 */
object Sdcard {
    private val LAYOUT = listOf("DCIM", "Download", "Music", "Movies", "Pictures", "Android/data", "Android/obb", "LOST.DIR")
    private val GUEST_PATHS = listOf(
        "mnt/sdcard", "sdcard", "storage/emulated/legacy", "storage/emulated/0",
        "storage/sdcard0", "storage/sdcard", "mnt/shell/emulated/0", "mnt/emmc", "storage/extSdCard",
    )

    fun setup(ctx: Context, paths: VmPaths, img: GuestImage, log: (String) -> Unit): File? {
        val d = choose(ctx, img, log) ?: return null
        val readme = contained(d, File(d, "README-AEmulator.txt"))
        val all = (GUEST_PATHS + img.sdcardPath.trimStart('/')).distinct()

        LAYOUT.forEach { contained(d, File(d, it))?.mkdirs() }
        // Samsung: the card is /mnt/sdcard/external_sd, but qemu maps all of /mnt/sdcard to [d], so the placeholder in the
        // guest tree is hidden and the path does not exist (Settings shows "00"). Create it inside the shared folder.
        img.sdcardPath.trim('/').takeIf { it.startsWith("mnt/sdcard/") }?.let {
            contained(d, File(d, it.removePrefix("mnt/sdcard/")))?.mkdirs()
        }
        if (readme != null && !readme.isFile) runCatching {
            readme.writeText(
                "Shared folder of image \"${img.name}\".\n" +
                    "On the phone: ${d.absolutePath}\n" +
                    "Inside the firmware: ${img.sdcardPath} (and /sdcard)\n\n" +
                    "Put APKs, music and photos here, the guest sees them immediately.\n"
            )
        }
        for (rel in all + listOf("storage/self/primary", "mnt/user/0/primary")) {
            val dir = File(paths.root, rel)
            val parent = dir.parentFile

            if (parent != null && contained(paths.root, parent) != null) placeholder(dir)
        }
        for (rel in listOf("mnt/asec", "mnt/obb", "mnt/secure/asec")) {
            contained(paths.root, File(paths.root, rel))?.mkdirs()
        }
        runCatching { File(paths.bin, "sdcard.path").writeText(d.absolutePath + "\n") }
        log("sdcard: ${d.absolutePath} → guest sees ${img.sdcardPath}")
        return d
    }

    /** guest paths (without the leading /) that show the shared card folder */
    fun guestPaths(img: GuestImage) = (GUEST_PATHS + img.sdcardPath.trimStart('/')).distinct()

    /**
     * Added for AEmulator Plus (2026-12-14): the card folder of [img] for something that is not a boot (a file shared from another
     * app). After a boot this is the folder the guest was given; before the first one, the folder that boot would choose
     * (the same [choose], so the file is where the guest will look). Making that folder is the only thing this does.
     */
    fun resolve(ctx: Context, img: GuestImage, paths: VmPaths): File? = hostDir(paths) ?: choose(ctx, img) { }

    fun hostDir(paths: VmPaths): File? =
        runCatching { File(File(paths.bin, "sdcard.path").readText().trim()) }.getOrNull()?.takeIf { it.isDirectory }

    /**
     * Added for AEmulator Plus X (2026-12-17): the name of the card folder of [img] ("<name> (<id>)").
     * The screenshots of a machine go into its "Pictures" folder (issue #217), so the name is needed
     * before the machine has booted as well.
     */
    fun cardFolderName(img: GuestImage): String = ScreenshotDest.romFolderName(img.name, img.id)

    /** the card folder of [img] in the phone's storage ("AEmulator/<name> (<id>)"), whether it exists or not */
    fun cardFolder(img: GuestImage): File? = runCatching {
        File(File(Environment.getExternalStorageDirectory(), "AEmulator"), cardFolderName(img))
    }.getOrNull()

    private fun choose(ctx: Context, img: GuestImage, log: (String) -> Unit): File? {
        val tries = ArrayList<File>()
        // Added for AEmulator Plus (2026-12-07): a folder card (VM settings > SD card) is the folder the person chose, by default
        // <phone storage>/AEmuPlus-SD. If it cannot be written the older per-image folders below are tried, as for any other card.
        SdCardSpoof.config(img.settings)?.takeIf { it.source == SdSource.DIRECTORY }?.let { cfg ->
            val chosen = cfg.dir.ifEmpty { runCatching { File(Environment.getExternalStorageDirectory(), SdCardSpoof.DEFAULT_DIR_NAME).path }.getOrDefault("") }
            if (chosen.isNotEmpty()) tries.add(File(chosen))
        }
        runCatching {
            if (Environment.getExternalStorageState() == Environment.MEDIA_MOUNTED) {
                tries.add(File(File(Environment.getExternalStorageDirectory(), "AEmulator"), cardFolderName(img)))
            }
        }
        ctx.getExternalFilesDir(null)?.let { tries.add(File(it, "sdcard-${img.id}")) }
        tries.add(File(ctx.filesDir.canonicalFile, "sdcard-${img.id}"))   // canonical: see ImageStore.imagesDir
        for (candidate in tries) {
            val parent = candidate.parentFile
            val canonical = runCatching { candidate.canonicalFile }.getOrNull()

            if (canonical != null && parent != null &&
                runCatching { canonical == File(parent.canonicalFile, candidate.name) }.getOrDefault(false) &&
                writable(canonical)) {
                return canonical
            }
            log("sdcard: ${candidate.absolutePath} unavailable, trying next")
        }
        log("sdcard: no writable location")
        return null
    }

    private fun contained(root: File, file: File): File? = runCatching {
        file.takeIf { it.canonicalFile.toPath().startsWith(root.canonicalFile.toPath()) }
    }.getOrNull()

    private fun writable(d: File): Boolean = runCatching {
        val probe: File

        d.mkdirs()
        if (!d.isDirectory) return false
        probe = File.createTempFile(".aemu-probe-", null, d)
        try {
            probe.writeText("ok")
            probe.length() > 0
        } finally {
            probe.delete()
        }
    }.getOrDefault(false)

    /** В дереве гостя на месте точки монтирования должен быть обычный каталог (не ссылка). */
    private fun link(f: File, target: File) {
        val p = f.toPath()
        if (Files.isSymbolicLink(p)) {
            if (runCatching { Os.readlink(f.absolutePath) }.getOrNull() == target.absolutePath) return
            runCatching { Os.remove(f.absolutePath) }
        } else if (f.isDirectory && f.list().isNullOrEmpty()) f.delete()      // our own empty placeholder
        else if (f.exists()) return                                           // the firmware's own content stays
        f.parentFile?.mkdirs()
        runCatching { Os.symlink(target.absolutePath, f.absolutePath) }
    }

    private fun placeholder(f: File) {
        if (runCatching { Files.isSymbolicLink(f.toPath()) }.getOrDefault(false)) runCatching { Os.remove(f.absolutePath) }
        else if (f.isFile) f.delete()
        f.mkdirs()
    }
}
