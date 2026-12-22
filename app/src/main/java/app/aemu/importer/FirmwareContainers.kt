/* Modified for AEmulator Plus, 2026-12-19: destination() remembers the folders it has already proven to be inside the root (checked again when the folder's inode changes), instead of two canonicalPath calls per written file. */
/* Adapted from AEmulator Sunset FirmwareContainers.kt (2026-10-07), GPL-3.0; see LICENSE and NOTICE.md.
 * Only the signature and path-safety helpers are used by AEmulator Plus. */
package app.aemu.importer

/** Compression signatures take precedence over misleading download suffixes (e.g. .tgz.tar). */
internal object FirmwareContainers {
    enum class Compression { GZIP, XZ, BZIP2 }
    fun compression(h: ByteArray): Compression? = when {
        h.size >= 2 && h[0] == 0x1f.toByte() && h[1] == 0x8b.toByte() -> Compression.GZIP
        h.size >= 6 && h.copyOfRange(0, 6).contentEquals(byteArrayOf(0xfd.toByte(), 0x37, 0x7a, 0x58, 0x5a, 0)) -> Compression.XZ
        h.size >= 3 && h[0] == 'B'.code.toByte() && h[1] == 'Z'.code.toByte() && h[2] == 'h'.code.toByte() -> Compression.BZIP2
        else -> null
    }
    private fun requireSafeRelative(relative: String) {
        require(!relative.startsWith('/') && !relative.contains('\\') && !relative.contains('\u0000') &&
            relative.split('/').none { it == ".." }) { "Unsafe firmware path" }
    }

    private class VerifiedDir(val dev: Long, val ino: Long, val rootReal: String)

    // Directories already proven to lie inside their root, keyed by path. canonicalPath costs a stat/readlink per path component
    // (twice per file, for the root and for the folder): thousands of files in one folder paid that every time. A hit also needs the
    // folder to still be the same inode, so a folder that was removed and made again as a link somewhere else is looked at again.
    private val verified = java.util.concurrent.ConcurrentHashMap<String, VerifiedDir>()
    private val rootReals = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun inodeOf(d: java.io.File): LongArray? = try {
        android.system.Os.stat(d.path).let { longArrayOf(it.st_dev, it.st_ino) }
    } catch (e: Throwable) { null } // missing folder, or no android.system.Os (JVM unit tests): the full check below

    /**
     * Only the folder that holds [file] is resolved, never [file] itself: the entry may be a symlink (one made a moment ago,
     * or one of a pair that points at each other once several images are merged), and resolving it is exactly what makes the
     * system answer "too many symbolic links". A parent that cannot be resolved because of a link loop is not an escape:
     * nothing can be written through it, so the caller's own write or symlink call fails on that entry alone.
     */
    private fun requireInside(root: java.io.File, file: java.io.File) {
        val parent = file.parentFile ?: return
        val rootReal = rootReals[root.path] ?: root.canonicalPath.also { rootReals[root.path] = it }
        val id = inodeOf(parent)
        if (id != null) {
            val hit = verified[parent.path]
            if (hit != null && hit.dev == id[0] && hit.ino == id[1] && hit.rootReal == rootReal) return
        }
        val real = try { parent.canonicalPath } catch (e: java.io.IOException) { return }
        require(real == rootReal || real.startsWith(rootReal + java.io.File.separator)) { "Firmware path escapes guest root" }
        if (id != null) {
            if (verified.size > 50_000) verified.clear()
            if (rootReals.size > 64) rootReals.clear()
            verified[parent.path] = VerifiedDir(id[0], id[1], rootReal)
        }
    }

    fun destination(root: java.io.File, relative: String): java.io.File {
        requireSafeRelative(relative)
        val file = java.io.File(root, relative)
        requireInside(root, file)
        return file
    }

    fun checkLink(relative: String, target: String) {
        require(target.isNotEmpty() && !target.contains('\\') && !target.contains('\u0000')) { "Unsafe firmware symlink" }
        val parent = relative.substringBeforeLast('/', "")
        val path = if (target.startsWith('/')) target.trimStart('/') else if (parent.isEmpty()) target else "$parent/$target"
        require(!java.nio.file.Paths.get(path).normalize().startsWith("..")) { "Firmware symlink escapes guest root" }
    }

    /**
     * Samsung Odin firmware packages (Android 7+) include an encrypted `meta-data/fota.zip`
     * carrying FOTA / target-files metadata (`META/file_contexts.bin`, etc.), never flashable partitions.
     */
    fun isSamsungFotaMetaZip(path: String, base: String = path.replace('\\', '/').substringAfterLast('/')): Boolean {
        if (!base.endsWith(".zip", true)) return false
        if (base.equals("fota.zip", true)) return true
        val p = path.replace('\\', '/').removePrefix("./").trimStart('/').lowercase()
        return p.startsWith("meta-data/") || p.contains("/meta-data/")
    }

    /** True when the ZIP has file entries and every single one of them is encrypted (e.g. Samsung's `meta-data/fota.zip`). */
    fun isEncryptedZip(entries: List<org.apache.commons.compress.archivers.zip.ZipArchiveEntry>): Boolean {
        var anyFile = false
        for (e in entries) {
            if (e.isDirectory) continue
            anyFile = true
            if (!e.generalPurposeBit.usesEncryption()) return false
        }
        return anyFile
    }
}
