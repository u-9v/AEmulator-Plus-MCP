/* Added for AEmulator Plus, 2026-12-14: files shared from other apps into a VM's SD card folder. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption

/**
 * The part of "Share > AEmulator Plus" that does not need Android: what a shared file may be called, where it may go, which
 * shares are refused, and the copy itself. (The activity that asks for the VM and the folder is ui/ShareToVmActivity.)
 *
 * What the sender hands over is not trusted. Its file name can be anything ("../../x", control characters, 400 bytes), and a
 * URI can point at this app's own private files, which another app could not read but this one can. The destination is a
 * folder the person picked inside the VM's card folder, and nothing is written outside it.
 */
object SdcardShare {
    const val FALLBACK_NAME = "shared file"

    /** characters FAT and the phone's emulated storage refuse in a name, plus the two path separators */
    private val BAD = charArrayOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')

    /** [raw] (what the sender calls the file) as a name for a file in a folder of ours: never a path, never empty, at most 255 bytes. */
    fun cleanName(raw: String?): String {
        var n = raw.orEmpty().substringAfterLast('/').substringAfterLast('\\')
        n = n.filter { it >= ' ' && it != '\u007f' }.map { if (it in BAD) '_' else it }.joinToString("").trim()
        if (n.isEmpty() || n == "." || n == "..") return FALLBACK_NAME
        return limitBytes(n, 255)
    }

    /** [name] cut to [max] UTF-8 bytes; a short extension (".apk") is kept and the part before it is what gets cut. */
    private fun limitBytes(name: String, max: Int): String {
        fun bytes(s: String) = s.toByteArray(Charsets.UTF_8).size
        if (bytes(name) <= max) return name
        val dot = name.lastIndexOf('.')
        val ext = if (dot > 0 && name.length - dot <= 16) name.substring(dot) else ""
        var base = name.substring(0, name.length - ext.length)
        while (base.isNotEmpty() && bytes(base) + bytes(ext) > max) {
            // a code point, not a char: a surrogate pair must not be cut in half
            base = base.substring(0, base.offsetByCodePoints(base.length, -1))
        }
        // (an extension is at most 16 chars, so the result fits even when the whole base had to go)
        return base.ifEmpty { "file" } + ext
    }

    private fun absent(f: File) = !Files.exists(f.toPath(), LinkOption.NOFOLLOW_LINKS)

    /** [name] in [dir], or "name (2).ext", "name (3).ext" ... when that is taken: an existing file is never overwritten. */
    fun unique(dir: File, name: String): File {
        val first = File(dir, name)
        if (absent(first)) return first
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 2
        while (true) {
            val f = File(dir, "$base ($i)$ext")
            if (absent(f)) return f
            i++
        }
    }

    /** True when [dir] really is [root] or a folder below it (links resolved: a link out of the card folder is outside). */
    fun inside(root: File, dir: File): Boolean = try {
        dir.canonicalFile.toPath().startsWith(root.canonicalFile.toPath())
    } catch (e: IOException) { false }

    /**
     * May a share with this URI be saved? Only what the share sheet really hands over: a content:// URI of another app, or a
     * file:// path outside this app's private data. A URI of this app's own provider (authority starts with [ownPackage]) or a
     * path inside [privateRoots] would make this app copy files that only it can read onto storage that others can.
     * [authority] may carry a user id ("10@com.x.provider").
     */
    fun acceptable(scheme: String?, authority: String?, path: String?, ownPackage: String, privateRoots: List<File>): Boolean =
        when (scheme?.lowercase()) {
            "content" -> {
                val a = authority?.substringAfterLast('@')?.lowercase().orEmpty()
                a.isNotEmpty() && !a.startsWith(ownPackage.lowercase())
            }
            "file" -> path != null && path.startsWith("/") && privateRoots.none { inside(it, File(path)) }
            else -> false
        }

    /**
     * Writes [input] into [dest] under [name] (cleaned, and made unique if taken) and returns the new file. The bytes go to a
     * temporary file first, so a failed copy leaves nothing half-written under the final name.
     */
    fun save(dest: File, root: File, name: String, input: InputStream): File {
        if (!dest.isDirectory || !inside(root, dest)) throw IOException("Not a folder of the card: ${dest.path}")
        val temp = Files.createTempFile(dest.toPath(), ".aemu-share-", ".tmp")
        try {
            Files.copy(input, temp, StandardCopyOption.REPLACE_EXISTING)
            temp.toFile().setReadable(true, false)
            val clean = cleanName(name)
            repeat(8) {
                val target = unique(dest, clean)
                try {
                    Files.move(temp, target.toPath())
                    return target
                } catch (_: FileAlreadyExistsException) { /* taken since unique() looked: pick the next number */ }
            }
            throw IOException("Cannot find a free name for $clean")
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}
