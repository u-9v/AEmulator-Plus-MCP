package app.aemu.importer

/**
 * Recognises the split-sparse naming schemes (`system` by default, any other partition such as `vendor`, `super`, `product` or `cust` by name) found in vendor firmware and puts the
 * chunks in the right order:
 *
 *   system.img_sparsechunk.N   system.img_sparsechunkN   system_sparsechunk.N  system_sparsechunkN
 *   system.img.N               system.imgN               system.N              system_N
 *
 * N is any number (compared numerically, so 10 comes after 2). The first chunk is 0 or 1
 * depending on what the archive has — nothing is assumed, the chunks are simply sorted by N, so
 * a set that starts at 0 and a set that starts at 1 both work, as does a set with gaps.
 */
object SparseChunks {
    /**
     * Partitions whose chunks may also use the loose schemes (`system.0`, `vendor_3`): those names are ambiguous on their own, so
     * they are trusted only for the partitions every split package has. Any other partition (product, system_ext, odm, cust,
     * my_*, boot ...) is recognised by the explicit schemes only (`name.img_sparsechunk.N`, `name_sparsechunkN`, `name.img.N`).
     */
    private val LOOSE_OK = setOf("system", "vendor", "super")
    private val NAME = nameRegex("system")

    /** The slot suffix "_a" is the active slot and is part of the name; "_b" files are never matched. */
    private fun nameRegex(partition: String): Regex {
        val head = "(" + Regex.escape(partition) + "(?:_a)?"
        val strong = "(?:\\.img)?_sparsechunk\\.?|\\.img\\.?"
        return Regex("(?i)" + head + (if (partition in LOOSE_OK) "(?:$strong|[._])" else "(?:$strong)") + ")(\\d{1,9})")
    }

    private val ANY_STRONG = Regex("(?i)([a-z][a-z0-9_]*?)(?:_a)?(?:(?:\\.img)?_sparsechunk\\.?|\\.img\\.?)(\\d{1,9})")
    private val ANY_LOOSE = Regex("(?i)(system|vendor|super)(?:_a)?[._](\\d{1,9})")

    /**
     * The partition a chunk file belongs to ("super" for super.img_sparsechunk.3, "system_ext" for system_ext.img.0), or null if
     * the name is no chunk of any partition. Slot "_a" is dropped, "_b" copies are no chunks at all.
     */
    fun partitionOf(path: String): String? {
        val b = baseName(path)
        val m = ANY_STRONG.matchEntire(b) ?: ANY_LOOSE.matchEntire(b) ?: return null
        val name = m.groupValues[1].lowercase()
        return if (name.endsWith("_b")) null else name
    }

    /** Every partition that has chunk files among [paths]. */
    fun partitions(paths: Collection<String>): Set<String> = paths.mapNotNullTo(LinkedHashSet()) { partitionOf(it) }

    class Chunk(val path: String, val index: Int)

    /** Index of [path] if its file name is one of the chunk variants, else null. */
    fun indexOf(path: String): Int? = indexOf(path, "system")

    /** Same for the chunks of another partition (`vendor`, ...). */
    fun indexOf(path: String, partition: String): Int? =
        (if (partition == "system") NAME else nameRegex(partition)).matchEntire(baseName(path))?.groupValues?.get(2)?.toIntOrNull()

    fun isChunkName(path: String) = indexOf(path) != null

    private fun baseName(path: String) = path.replace('\\', '/').substringAfterLast('/')

    /**
     * Picks the chunk set out of [paths]: chunks are grouped by folder and naming scheme (so
     * `system.0`/`system.1` don't mix with `system.img.0`), the largest complete-looking group
     * wins (ties: the shallowest folder, then the first name), and the result is sorted by N.
     * Returns an empty list when there is no chunk — a lone `system.0` is not treated as a set
     * unless it is the only candidate, which the caller verifies by the sparse magic anyway.
     */
    fun select(paths: Collection<String>, partition: String = "system"): List<String> {
        val name = if (partition == "system") NAME else nameRegex(partition)
        val groups = LinkedHashMap<String, MutableList<Chunk>>()
        for (p in paths) {
            val norm = p.replace('\\', '/')
            val m = name.matchEntire(norm.substringAfterLast('/')) ?: continue
            val idx = m.groupValues[2].toIntOrNull() ?: continue
            val key = norm.substringBeforeLast('/', "") + "/" + m.groupValues[1].lowercase()
            groups.getOrPut(key) { ArrayList() }.add(Chunk(p, idx))
        }
        val best = groups.entries.minWithOrNull(
            compareBy<Map.Entry<String, MutableList<Chunk>>>({ -it.value.size },
                { it.key.substringBeforeLast('/').count { c -> c == '/' } }, { it.key })
        ) ?: return emptyList()
        // the same index twice in one group (e.g. system.1 and system.01): keep the first seen
        return best.value.distinctBy { it.index }.sortedBy { it.index }.map { it.path }
    }
}
