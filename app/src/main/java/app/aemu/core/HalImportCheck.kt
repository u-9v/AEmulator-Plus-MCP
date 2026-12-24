package app.aemu.core

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

/**
 * Whether the libraries of a guest tree provide everything an engine binary imports, so that a HAL which cannot load is
 * found before boot and not by the Watchdog. A HAL that is declared and never registers leaves its client waiting for ever.
 *
 * It answers only "is every needed library there, and is every strong undefined symbol defined by one of them". It does
 * not follow linker namespaces, symbol versions or behaviour. When it cannot tell (a file it cannot read), it says nothing
 * is missing. No Android classes here, so it can be tested on a plain JVM.
 */
object HalImportCheck {
    private class Elf(val needed: List<String>, val defined: Set<String>, val undefined: List<String>)

    private fun parse(f: File): Elf? = runCatching {
        val d = f.readBytes()
        if (d.size < 64 || d[0] != 0x7f.toByte() || d[1] != 'E'.code.toByte() || d[5].toInt() != 1) return null
        val wide = d[4].toInt() == 2
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        fun word(at: Int) = if (wide) b.getLong(at).toInt() else b.getInt(at)
        val shoff = word(if (wide) 0x28 else 0x20)
        val shent = b.getShort(if (wide) 0x3a else 0x2e).toInt() and 0xffff
        val shnum = b.getShort(if (wide) 0x3c else 0x30).toInt() and 0xffff
        if (shoff <= 0 || shnum == 0) return null
        class Sec(val type: Int, val off: Int, val size: Int, val link: Int)
        val secs = (0 until shnum).map {
            val s = shoff + it * shent
            Sec(b.getInt(s + 4), word(s + if (wide) 24 else 16), word(s + if (wide) 32 else 20), b.getInt(s + if (wide) 40 else 24))
        }
        fun str(at: Int): String {
            var e = at
            while (d[e].toInt() != 0) e++
            return String(d, at, e - at, Charsets.US_ASCII)
        }
        val dynsym = secs.firstOrNull { it.type == 11 } ?: return null
        val names = secs[dynsym.link].off
        val defined = HashSet<String>()
        val undefined = ArrayList<String>()
        val entry = if (wide) 24 else 16
        for (i in 1 until dynsym.size / entry) {
            val s = dynsym.off + i * entry
            val name = b.getInt(s)
            if (name == 0) continue
            val bind = (d[s + if (wide) 4 else 12].toInt() and 0xff) shr 4
            val index = b.getShort(s + if (wide) 6 else 14).toInt() and 0xffff
            if (index != 0) defined.add(str(names + name)) else if (bind != 2) undefined.add(str(names + name))    // 2: weak
        }
        val needed = ArrayList<String>()
        secs.firstOrNull { it.type == 6 }?.let { dyn ->
            val step = if (wide) 16 else 8
            var p = dyn.off
            while (p + step <= dyn.off + dyn.size) {
                val tag = word(p)
                if (tag == 0) break
                if (tag == 1) needed.add(str(secs[dyn.link].off + word(p + step / 2)))
                p += step
            }
        }
        Elf(needed, defined, undefined)
    }.getOrNull()

    /** [rel] inside [root], with links followed as the guest would (an absolute target is a path of the guest). */
    private fun resolve(root: File, rel: String): File? {
        val todo = ArrayDeque(rel.split('/'))
        var at = root
        var links = 0
        while (todo.isNotEmpty()) {
            val part = todo.removeFirst()
            if (part.isEmpty() || part == ".") continue
            if (part == "..") { if (at != root) at = at.parentFile ?: root; continue }
            val next = File(at, part)
            if (Files.isSymbolicLink(next.toPath())) {
                if (++links > 40) return null
                var target = Files.readSymbolicLink(next.toPath()).toString()
                if (target.startsWith(root.path + "/")) target = target.removePrefix(root.path)
                if (target.startsWith("/")) at = root
                target.split('/').asReversed().forEach { todo.addFirst(it) }
            } else at = next
        }
        return at.takeIf { it.isFile }
    }

    /** The directories a vendor HAL's libraries come from, the ones searched first at the front. */
    private fun searchDirs(root: File, lib: String): List<String> {
        val version = listOf("vendor/build.prop", "system/vendor/build.prop").firstNotNullOfOrNull { p ->
            resolve(root, p)?.readLines()?.firstOrNull { it.startsWith("ro.vndk.version=") }?.substringAfter('=')?.trim()
        }
        val vndk = listOfNotNull(version).flatMap { v ->
            listOf("apex/com.android.vndk.v$v/$lib", "system/$lib/vndk-sp-$v", "system/$lib/vndk-$v")
        }
        val others = File(root, "system/$lib").list().orEmpty().filter { it.startsWith("vndk") }.sorted().map { "system/$lib/$it" } +
            File(root, "apex").list().orEmpty().filter { it.startsWith("com.android.vndk") }.sorted().map { "apex/$it/$lib" }
        return (listOf("odm/$lib", "vendor/$lib", "system/vendor/$lib") + vndk + others +
            listOf("apex/com.android.runtime/$lib/bionic", "system/$lib")).distinct()
    }

    /**
     * What keeps [files] (paths under [root], installed together) from loading, as "library x (needed by y)" or
     * "symbol (imported by y)". Empty when nothing is missing. Entries that are not ELF files are ignored.
     */
    fun missing(root: File, files: List<String>): List<String> {
        val out = LinkedHashSet<String>()
        val own = files.map { File(root, it) }
        for (start in own) {
            val first = parse(start) ?: continue
            val lib = if (start.readBytes()[4].toInt() == 2) "lib64" else "lib"
            val dirs = searchDirs(root, lib)
            val defined = HashSet(first.defined)
            val closure = arrayListOf(start.name to first)
            val seen = HashSet<String>()
            val lost = ArrayList<String>()
            var unreadable = false
            var i = 0
            while (i < closure.size) {
                val (name, elf) = closure[i++]
                for (need in elf.needed) {
                    if (!seen.add(need)) continue
                    val file = own.firstOrNull { it.name == need && it.parentFile?.name == lib }
                        ?: dirs.firstNotNullOfOrNull { resolve(root, "$it/$need") }
                    if (file == null) { lost.add("$need (needed by $name)"); continue }
                    val dep = parse(file)
                    if (dep == null) { unreadable = true; continue }
                    defined.addAll(dep.defined)
                    closure.add(need to dep)
                }
            }
            // no C library anywhere: the tree is not laid out as this expects, so nothing found here can be trusted
            if (lost.any { it.startsWith("libc.so ") }) continue
            lost.forEach { out.add("library $it") }
            // symbols are only judged when the whole closure was read
            if (lost.isEmpty() && !unreadable)
                first.undefined.filter { it !in defined }.forEach { out.add("$it (imported by ${start.name})") }
        }
        return out.toList()
    }
}
