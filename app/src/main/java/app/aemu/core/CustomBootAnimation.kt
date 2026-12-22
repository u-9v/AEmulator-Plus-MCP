/* Added for AEmulator Plus, 2026-12-19: a boot animation zip chosen in the VM settings. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipFile

/**
 * A boot animation the person imported in the VM settings (Screen section). The zip is kept in the machine's folder as
 * `bootanim-<time>.zip` ([VmSettings.bootAnim] names it, as [VmSettings.splash] names a picture) and, at every start, is put
 * into the places Android's BootAnimation reads, as `bootanimation.zip`:
 *
 *  - `/data/local` (read first up to Android 4.4 and by some later builds), `/oem/media` (first of the three from 5.0),
 *    `/product/media` (when the firmware has a product partition) and `/system/media`. Putting it in all of them makes it win
 *    on every release, whatever order that release uses.
 *  - A file the firmware has in one of those places is not lost: it is moved to `bootanimation.zip.aemu-orig` beside it the
 *    first time, a `.aemu-custom` file beside it says the zip there is ours, and when the machine goes back to the firmware's
 *    animation the original is put back and our copy removed ([sync] with null).
 *  - The firmware's own animation program is not used while a custom zip is in force: [BootMediaServices] starts
 *    /system/bin/bootanimation for `bootanim` / `samsungani` and does not start `playlogos1` (Samsung 2.x paints its logo
 *    straight into fb0 and never reads a zip). That is switched on by [MARK] in the tree, which is only written when the
 *    firmware has the standard program and the release is [MIN_API_FORCED] or newer: below 4.1 the standard animation never
 *    quits on its own and GuestVm does not start it (it would stay on top of the UI), so those keep their own program.
 */
internal object CustomBootAnimation {
    /** Top-level file in the guest tree: a custom zip is in force, so the standard boot animation program is the one that runs. */
    const val MARK = ".aemu-custom-bootanim"
    const val NAME = "bootanimation.zip"
    private const val DARK = "bootanimation-dark.zip"
    private const val OURS = ".aemu-custom"
    private const val ORIG = ".aemu-orig"

    /** First release whose standard boot animation quits by itself when service.bootanim.exit is set (4.1); see GuestVm.onCtl. */
    const val MIN_API_FORCED = 16

    /** Largest zip taken in (animations are a few MB, the big ones some tens). */
    const val MAX_BYTES = 256L * 1024 * 1024

    private val OWN_FILE = Regex("bootanim-[0-9]{1,19}\\.zip")
    fun isOwnFile(name: String) = OWN_FILE.matches(name)
    fun newName() = "bootanim-${System.currentTimeMillis()}.zip"

    /** True while a custom zip is in force in [root] (see [MARK]). */
    fun active(root: File) = File(root, MARK).isFile

    /**
     * Checks that [zip] is a boot animation the way BootAnimation reads one: `desc.txt` at the top level, whose first line has
     * the width, height and frame rate, and at least one picture. Returns null when it is, else why it is not.
     */
    fun problem(zip: File): String? = runCatching {
        ZipFile(zip).use { z ->
            val desc = z.getEntry("desc.txt") ?: return@use "no desc.txt at the top level of the zip (a folder inside the zip does not count)"
            val first = z.getInputStream(desc).bufferedReader().useLines { it.map(String::trim).firstOrNull { l -> l.isNotEmpty() } }
            val nums = first?.split(Regex("\\s+"))?.take(3)?.map { it.toIntOrNull() }.orEmpty()
            if (nums.size < 3 || nums.any { it == null || it <= 0 }) return@use "the first line of desc.txt is not \"width height fps\""
            val pictures = z.entries().asSequence().any { !it.isDirectory && Regex("(?i).*\\.(png|jpe?g)").matches(it.name) }
            if (!pictures) "the zip has no pictures" else null
        }
    }.getOrElse { "not a zip file" }

    /** Copies [input] to [dest] when it is a boot animation; false (and nothing left behind) when it is not or is too big. */
    fun save(input: InputStream, dest: File): Boolean {
        val part = File(dest.parentFile, dest.name + ".tmp")
        return runCatching {
            dest.parentFile?.mkdirs()
            var total = 0L
            part.outputStream().use { out ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_BYTES) error("too big")
                    out.write(buf, 0, n)
                }
            }
            problem(part) == null && part.renameTo(dest)
        }.getOrDefault(false).also { if (part.exists()) part.delete() }
    }

    /** The zip this machine uses now: the file [VmSettings.bootAnim] names, when it is there and still valid. */
    fun fileFor(vmDir: File, settings: VmSettings, log: (String) -> Unit = {}): File? {
        if (!isOwnFile(settings.bootAnim)) return null
        val f = File(vmDir, settings.bootAnim)
        if (!f.isFile) { log("custom boot animation: ${settings.bootAnim} is missing, the firmware's animation is used"); return null }
        problem(f)?.let { log("custom boot animation: ${settings.bootAnim}: $it, the firmware's animation is used"); return null }
        return f
    }

    private fun isLink(f: File) = Files.isSymbolicLink(f.toPath())

    /** Directories BootAnimation reads, with whether to create them. */
    private fun places(root: File, create: Boolean): List<File> {
        val product = listOf("product", "system/product").map { File(root, it) }.firstOrNull { it.isDirectory }
        val out = ArrayList<File>()
        val data = File(root, "data")
        if (data.isDirectory) File(data, "local").let { if (create) it.mkdirs(); if (it.isDirectory) out += it }
        File(root, "oem/media").let { if (create) it.mkdirs(); if (it.isDirectory) out += it }
        if (product != null) File(product, "media").let { if (create) it.mkdirs(); if (it.isDirectory) out += it }
        File(root, "system/media").let { if (create) it.mkdirs(); if (it.isDirectory) out += it }
        return out
    }

    private fun names(dir: File): List<String> {
        // the dark variant is only touched where the firmware has one (a dark-theme boot would read it before the plain one)
        val dark = File(dir, DARK).let { isLink(it) || it.exists() || File(dir, "$DARK$OURS").exists() }
        return if (dark) listOf(NAME, DARK) else listOf(NAME)
    }

    private fun take(dir: File, name: String, zip: File) {
        val dest = File(dir, name)
        val marker = File(dir, "$name$OURS")
        if (!marker.exists()) {
            // first time here: what the firmware has is set aside (a link is moved as a link)
            if (isLink(dest) || dest.exists()) Files.move(dest.toPath(), File(dir, "$name$ORIG").toPath(), StandardCopyOption.REPLACE_EXISTING)
            marker.writeText("custom boot animation of AEmulator Plus; ${name}$ORIG is the firmware's\n")
        } else if (dest.isFile && !isLink(dest) && dest.length() == zip.length() && dest.lastModified() == zip.lastModified()) {
            return
        } else Files.deleteIfExists(dest.toPath())
        Files.copy(zip.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
        dest.setLastModified(zip.lastModified())
        dest.setReadable(true, false)
    }

    private fun giveBack(dir: File, name: String): Boolean {
        val marker = File(dir, "$name$OURS")
        if (!marker.exists()) return false
        val dest = File(dir, name)
        val orig = File(dir, "$name$ORIG")
        Files.deleteIfExists(dest.toPath())
        if (isLink(orig) || orig.exists()) Files.move(orig.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
        marker.delete()
        return true
    }

    /**
     * Brings the tree to what the settings say: with [zip] it is installed in every place and [MARK] is written (when the firmware
     * has /system/bin/bootanimation); with null whatever an earlier start installed is taken back. Runs at every start.
     */
    fun sync(root: File, zip: File?, api: Int, log: (String) -> Unit) {
        val mark = File(root, MARK)
        if (zip == null) {
            var restored = 0
            for (dir in places(root, false)) for (n in listOf(NAME, DARK)) if (giveBack(dir, n)) restored++
            if (mark.exists()) { mark.delete(); log("custom boot animation: removed, the firmware's own is used again") }
            else if (restored > 0) log("custom boot animation: $restored file(s) given back")
            return
        }
        var placed = 0
        for (dir in places(root, true)) for (n in names(dir)) { take(dir, n, zip); placed++ }
        val program = File(root, "system/bin/bootanimation").isFile && api >= MIN_API_FORCED
        if (program) mark.writeText(zip.name + "\n") else mark.delete()
        log("custom boot animation: ${zip.name} (${zip.length() / 1024} KB) installed as $NAME in $placed place(s)" +
            if (program) "; the firmware's alternative boot animation programs (samsungani, playlogos1) are not used"
            else if (api < MIN_API_FORCED) "; API $api's boot animation program never quits by itself here, so the firmware's own boot animation stays (its zip is replaced all the same)"
            else "; the firmware has no /system/bin/bootanimation, so its own boot animation program stays and may not read the zip")
    }
}
