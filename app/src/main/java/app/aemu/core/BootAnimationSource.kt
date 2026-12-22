package app.aemu.core

import java.io.File
import java.nio.file.Files
import java.nio.file.Paths

/**
 * Added for AEmulator Plus (2026-12-18): an itel A681L (Transsion "Tssi", Android 16 Go) showed the stock AOSP boot animation.
 *
 * Android's BootAnimation reads exactly three places (frameworks/base/cmds/bootanimation/BootAnimation.cpp):
 * /oem/media/bootanimation.zip, /product/media/bootanimation.zip and /system/media/bootanimation.zip. With none of them it
 * draws its built-in "ANDROID" text and shine, which is what the guest did: the imported tree had no media directory at all
 * in system, product or odm.
 *
 * Transsion (itel / Infinix / TECNO) splits its brand and region content into its own partitions (tr_product, tr_region,
 * tr_carrier, tr_company, tr_preload, tr_misc, tr_overlayfs, tr_manifest), mounted by the board's init, which this engine
 * does not run, and an OEM may keep the animation in odm or vendor as well. A firmware that ships the animation there never
 * showed it. [apply] looks for a bootanimation.zip in those partitions and links it into the product partition, the first of
 * the places BootAnimation reads after /oem. A firmware that already has one in /oem or /product is left alone, and nothing
 * is ever copied or removed.
 */
internal object BootAnimationSource {
    const val NAME = "bootanimation.zip"

    /** Partitions that may hold the OEM's animation, most specific first. Other tr_* and my_* partitions are added after these. */
    private val FIRST = listOf("tr_product", "tr_region", "tr_carrier", "tr_company", "tr_preload", "tr_misc", "tr_overlayfs")
    private val LAST = listOf("mi_ext/product", "mi_ext", "hw_product", "odm", "vendor/odm", "vendor", "system_ext", "system/system_ext", "cust", "preload")

    /** Directories never searched: they hold apps, libraries and runtime state, not a boot animation. */
    private val SKIP = setOf(
        "app", "priv-app", "lib", "lib64", "bin", "framework", "apex", "overlay", "fonts", "usr", "dev", "proc", "sys", "data",
        "mnt", "storage", "sdcard", "cache", ".aemu-oat", ".aemu-parked", ".aemu-odex", "oat",
    )

    private fun usable(f: File) = runCatching { f.isFile && f.length() > 0 }.getOrDefault(false)
    private fun isLink(f: File) = Files.isSymbolicLink(f.toPath())

    /** The places BootAnimation itself reads, in its order. */
    fun standardPlaces(root: File): List<File> = listOf("oem/media", "product/media", "system/product/media", "system/media").map { File(root, "$it/$NAME") }

    /**
     * The OEM's own animation in the places BootAnimation reads before /system (oem, product), or null. /system/media is left out on
     * purpose: a stock AOSP animation there must not stop the brand's own one from a tr_* partition being used instead (product wins).
     */
    fun oemHit(root: File): File? = standardPlaces(root).take(3).firstOrNull(::usable)

    /** Partition folders to search, in order: the tr_* ones, any other tr_* / my_* the tree has, then the generic ones. */
    private fun searchRoots(root: File): List<File> {
        val top = root.list().orEmpty().toList()
        val other = top.filter { (it.startsWith("tr_") && it !in FIRST) || it.startsWith("my_") }.sorted()
        return (FIRST + other + LAST).distinct().map { File(root, it) }.filter { it.isDirectory }
    }

    /** bootanimation.zip files under [dir], at most [depth] levels down, without entering the directories of [SKIP]. */
    private fun scan(dir: File, depth: Int, out: MutableList<File>) {
        val children = dir.listFiles() ?: return
        for (c in children.sortedBy { it.name }) {
            if (c.name == NAME && usable(c)) out += c
            else if (depth > 0 && c.isDirectory && !isLink(c) && c.name !in SKIP) scan(c, depth - 1, out)
        }
    }

    /** Every bootanimation.zip the partitions hold (for the diagnostics): path relative to the tree. */
    fun find(root: File): List<String> {
        val hits = ArrayList<File>()
        for (r in searchRoots(root)) scan(r, 3, hits)
        return hits.map { it.relativeTo(root).path }.distinct()
    }

    /**
     * Links the OEM animation into /product/media when BootAnimation would otherwise find none.
     * @return the tree path that was linked to, or null when nothing was changed
     */
    fun apply(root: File, log: (String) -> Unit): String? {
        oemHit(root)?.let { return null }
        // a link there that points nowhere (an earlier run, or a flattened-link leftover) is replaced; a real file is never touched
        val product = File(root, "product").takeIf { it.isDirectory } ?: File(root, "system/product").takeIf { it.isDirectory } ?: File(root, "product")
        val dest = File(product, "media/$NAME")
        val rootPath = root.canonicalPath + File.separator
        val src = run {
            val hits = ArrayList<File>()
            for (r in searchRoots(root)) { scan(r, 3, hits); if (hits.isNotEmpty()) break }
            hits.firstOrNull { runCatching { it.canonicalPath.startsWith(rootPath) }.getOrDefault(false) }
        } ?: return null
        val destPath = dest.toPath()
        if (isLink(dest) || dest.exists()) {
            if (dest.isFile && dest.length() > 0) return null
            Files.delete(destPath)
        }
        dest.parentFile?.mkdirs()
        Files.createSymbolicLink(destPath, Paths.get(dest.parentFile!!.toPath().relativize(src.toPath()).toString()))
        val rel = src.relativeTo(root).path
        log("boot animation: the firmware's $rel is linked as ${dest.relativeTo(root).path} (BootAnimation reads only /oem, /product and /system media; without it the AOSP animation is drawn)")
        return rel
    }

    /** One line for the diagnostics: what BootAnimation will find and where the firmware keeps animations. */
    fun report(root: File): List<String> {
        val out = ArrayList<String>()
        for (f in standardPlaces(root)) {
            val rel = f.relativeTo(root).path
            val link = if (isLink(f)) " -> " + runCatching { Files.readSymbolicLink(f.toPath()) }.getOrNull() else ""
            out += "$rel: " + (if (usable(f)) "${f.length()} bytes$link" else if (isLink(f)) "broken link$link" else "missing")
        }
        val found = find(root)
        out += if (found.isEmpty()) "no ${NAME} in any other partition (searched: ${searchRoots(root).joinToString { it.relativeTo(root).path }})"
               else "found in: " + found.joinToString()
        // other animation carriers, in case the OEM uses a different file name or a video
        val extra = ArrayList<String>()
        for (r in searchRoots(root)) File(r, "media").takeIf { it.isDirectory }?.listFiles().orEmpty()
            .filter { it.isFile && Regex("(?i).*(boot|power|shutdown|startup).*\\.(zip|mp4|gif|ogg|mkv|webm)").matches(it.name) }
            .forEach { extra += it.relativeTo(root).path }
        if (extra.isNotEmpty()) out += "other boot media: " + extra.joinToString()
        return out
    }
}
