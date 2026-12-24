/* GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * Detects and breaks symbolic link cycles inside a guest root tree.
 *
 * When multiple firmware images are merged into one tree, two images can form a cycle that only closes
 * after both sides are present — for example Samsung / AOSP system-as-root builds where `system.img`
 * creates `/odm` as a real directory whose children link into `/vendor/odm/<subd>` (`odm/etc ->
 * ../vendor/odm/etc`, etc.), while `vendor.img` links `/vendor/odm -> ../odm`. Checking each link only
 * when it is created misses this: `/odm/etc` is initially dangling (`ENOENT`), and `/vendor/odm` points
 * to the real directory `/odm` (so `stat(/vendor/odm)` succeeds), yet once both exist every traversal of
 * `/odm/etc/...` fails with `ELOOP` (-40). `libvintf` treats `ELOOP` reading `/odm/etc/vintf/manifest.xml`
 * as a fatal parse error and discards the entire device HAL manifest, causing SurfaceFlinger, keystore2,
 * audioserver, and vendor HALs to crash and `system_server` to stall on `Watchdog`.
 *
 * Resolution is performed purely via `readSymbolicLink` relative to the guest root (matching POSIX chroot
 * semantics without touching host paths or depending on `android.system.Os`), and only removes symlinks
 * that are actual members of a cycle — leaving non-looping symlinks, real files, and directories intact.
 */
object SymlinkLoops {
    const val MAX_SYMLINKS = 40
    private const val MAX_BREAKS_PER_LINK = 16

    private val SKIP_TOP = setOf(
        "acct", "apex", "cache", "config", "d", "data", "debug_ramdisk", "dev",
        "linkerconfig", "metadata", "mnt", "proc", "sdcard", "second_stage_resources",
        "storage", "sys", "tmp"
    )

    private val NESTED_PARTITION_DIRS = listOf(
        "system/vendor", "system/odm", "system/product", "system/system_ext",
        "vendor/odm", "vendor/vendor_dlkm", "odm/odm_dlkm", "mi_ext/product"
    )

    private val VINTF_PARTITIONS = listOf(
        "odm", "vendor", "system", "product", "system_ext",
        "system/vendor", "system/odm", "vendor/odm", "system/product", "system/system_ext"
    )

    private class ResolveResult(val looped: Boolean, val counts: LinkedHashMap<Path, Int>)

    /** True if resolving [link] inside [root] hits a symlink loop (more than [MAX_SYMLINKS] expansions). */
    fun isLoop(root: File, link: File): Boolean {
        val rootPath = root.toPath().toAbsolutePath().normalize()
        val linkPath = link.toPath().toAbsolutePath().normalize()
        if (!linkPath.startsWith(rootPath) || linkPath == rootPath) return false
        return resolve(rootPath, relSegments(rootPath, linkPath)).looped
    }

    /**
     * If resolving [link] inside [root] enters a symlink cycle, removes one symlink that is actually
     * part of the cycle (never an innocent bystander that merely points into a cycle elsewhere) and
     * returns the removed file; returns null when [link] does not loop.
     */
    fun breakLoop(root: File, link: File): File? {
        val rootPath = root.toPath().toAbsolutePath().normalize()
        val linkPath = link.toPath().toAbsolutePath().normalize()
        return breakLoop(rootPath, linkPath)?.toFile()
    }

    private fun breakLoop(rootPath: Path, linkPath: Path): Path? {
        val victim = findCycleMember(rootPath, linkPath) ?: return null
        if (!victim.startsWith(rootPath) || victim == rootPath) return null
        if (!Files.isSymbolicLink(victim)) return null
        return if (runCatching { Files.deleteIfExists(victim) }.getOrDefault(false)) victim else null
    }

    /**
     * Returns a symlink inside [rootPath] that belongs to the cycle reached from [linkPath],
     * or null if resolving [linkPath] terminates without looping.
     */
    internal fun findCycleMember(rootPath: Path, linkPath: Path): Path? {
        if (!linkPath.startsWith(rootPath) || linkPath == rootPath) return null
        val res = resolve(rootPath, relSegments(rootPath, linkPath))
        if (!res.looped) return null
        // Prefer linkPath itself when it is directly inside the cycle.
        if ((res.counts[linkPath] ?: 0) >= 2) return linkPath
        // Otherwise pick a symlink repeated in the cycle — preferring one that loops on its own
        // (e.g. /odm/etc rather than /vendor/odm when /vendor/odm -> ../odm points to a real dir).
        val repeated = res.counts.entries.filter { it.value >= 2 }.map { it.key }
        if (repeated.isEmpty()) return null
        return repeated.firstOrNull { cand ->
            resolve(rootPath, relSegments(rootPath, cand)).looped
        } ?: repeated.first()
    }

    /**
     * Scans partition roots, their immediate subdirectories, nested partition roots, and VINTF paths
     * under [root] and removes every symlink participating in a cycle. Returns the number of links removed.
     */
    fun repair(root: File, log: (String) -> Unit = {}): Int {
        val rootPath = root.toPath().toAbsolutePath().normalize()
        if (!Files.isDirectory(rootPath, LinkOption.NOFOLLOW_LINKS)) return 0
        val candidates = LinkedHashSet<Path>()

        fun collectLinks(dir: Path) {
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return
            runCatching {
                Files.newDirectoryStream(dir).use { stream ->
                    for (entry in stream) {
                        if (Files.isSymbolicLink(entry)) candidates.add(entry)
                    }
                }
            }
        }

        val topDirs = ArrayList<Path>()
        runCatching {
            Files.newDirectoryStream(rootPath).use { stream ->
                for (entry in stream) {
                    val name = entry.fileName?.toString() ?: continue
                    if (Files.isSymbolicLink(entry)) {
                        candidates.add(entry)
                    } else if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS) &&
                        !name.startsWith(".") && name !in SKIP_TOP
                    ) {
                        topDirs.add(entry)
                    }
                }
            }
        }
        for (dir in topDirs) collectLinks(dir)
        for (rel in NESTED_PARTITION_DIRS) collectLinks(rootPath.resolve(rel))
        for (part in VINTF_PARTITIONS) {
            val etc = rootPath.resolve("$part/etc")
            if (Files.isSymbolicLink(etc)) {
                candidates.add(etc)
            } else if (Files.isDirectory(etc, LinkOption.NOFOLLOW_LINKS)) {
                val vintf = etc.resolve("vintf")
                if (Files.isSymbolicLink(vintf)) {
                    candidates.add(vintf)
                } else if (Files.isDirectory(vintf, LinkOption.NOFOLLOW_LINKS)) {
                    collectLinks(vintf)
                    collectLinks(vintf.resolve("manifest"))
                }
            }
        }

        val sorted = candidates.sortedBy { relString(rootPath, it) }
        val removed = ArrayList<String>()
        for (link in sorted) {
            if (!Files.isSymbolicLink(link)) continue
            var guard = 0
            while (guard++ < MAX_BREAKS_PER_LINK) {
                val victim = breakLoop(rootPath, link) ?: break
                removed += relString(rootPath, victim)
                if (victim == link) break
            }
        }
        if (removed.isNotEmpty()) {
            val shown = removed.take(12).joinToString()
            val tail = if (removed.size > 12) ", …" else ""
            log("symlinks: ${removed.size} looping link(s) removed ($shown$tail)")
        }
        return removed.size
    }

    private fun resolve(rootPath: Path, startRel: List<String>): ResolveResult {
        val cur = ArrayList<String>()
        val pending = ArrayDeque<String>(startRel)
        val counts = LinkedHashMap<Path, Int>()
        var expansions = 0
        while (pending.isNotEmpty()) {
            val seg = pending.removeFirst()
            if (seg.isEmpty() || seg == ".") continue
            if (seg == "..") {
                if (cur.isNotEmpty()) cur.removeAt(cur.size - 1)
                continue
            }
            cur.add(seg)
            val candidate = runCatching { pathOf(rootPath, cur) }.getOrNull()
                ?: return ResolveResult(false, counts)
            if (!Files.isSymbolicLink(candidate)) {
                if (pending.isNotEmpty() && !Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS)) {
                    return ResolveResult(false, counts)
                }
                continue
            }
            counts[candidate] = (counts[candidate] ?: 0) + 1
            expansions++
            if (expansions > MAX_SYMLINKS) {
                return ResolveResult(true, counts)
            }
            val target = runCatching { Files.readSymbolicLink(candidate).toString().replace('\\', '/') }
                .getOrNull() ?: return ResolveResult(false, counts)
            cur.removeAt(cur.size - 1)
            if (target.startsWith("/")) cur.clear()
            val parts = target.split('/')
            for (i in parts.size - 1 downTo 0) {
                val p = parts[i]
                if (p.isNotEmpty()) pending.addFirst(p)
            }
        }
        return ResolveResult(false, counts)
    }

    private fun pathOf(rootPath: Path, segments: List<String>): Path {
        var p = rootPath
        for (s in segments) p = p.resolve(s)
        return p
    }

    private fun relString(rootPath: Path, p: Path): String =
        rootPath.relativize(p).toString().replace('\\', '/')

    private fun relSegments(rootPath: Path, p: Path): List<String> =
        relString(rootPath, p).split('/').filter { it.isNotEmpty() }
}
