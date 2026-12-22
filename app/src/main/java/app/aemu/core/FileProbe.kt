/* Added for AEmulator Plus (2026-12-18). GPL-3.0; see LICENSE. */
package app.aemu.core

import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Whole-file reads that TreeFixer.fixup() made at every boot, replaced by cheaper ones (the fixup runs before the guest starts, so
 * everything it spends is added to every boot).
 *
 *  - [FileCompare.same]: "are these two files equal" used `a.readBytes().contentEquals(b.readBytes())`, which reads and allocates both
 *    files (libraries of 5-30 MB) even when their sizes differ. Now: sizes first, then a streamed compare that stops at the first
 *    difference.
 *  - [FileProbe.contains]: "does this library mention this symbol / text" read the file, turned it into a String of the same size and
 *    searched that, once per question and boot. Now it searches the file in 1 MB pieces, and the answer is remembered for the file's
 *    path + size + modification time (in memory and, after [save], in a file next to the VM's run files), so an unchanged library is
 *    not read again by later boots. A file that is written has another size or time, which is a new question.
 */
object FileCompare {
    fun same(a: File, b: File): Boolean = runCatching {
        if (!a.isFile || !b.isFile || a.length() != b.length()) false
        else a.inputStream().use { ia -> b.inputStream().use { ib -> streamsEqual(ia, ib) } }
    }.getOrDefault(false)

    /** (own loops: InputStream.readNBytes and Arrays.equals with ranges need a newer Android than the app's minimum) */
    private fun fill(ins: java.io.InputStream, buf: ByteArray): Int {
        var n = 0
        while (n < buf.size) {
            val r = ins.read(buf, n, buf.size - n)
            if (r < 0) break
            n += r
        }
        return n
    }

    private fun streamsEqual(ia: java.io.InputStream, ib: java.io.InputStream): Boolean {
        val x = ByteArray(1 shl 16); val y = ByteArray(1 shl 16)
        while (true) {
            val n = fill(ia, x)
            val m = fill(ib, y)
            if (n != m) return false
            if (n == 0) return true
            for (i in 0 until n) if (x[i] != y[i]) return false
        }
    }
}

object FileProbe {
    private const val MAX_ENTRIES = 20000
    private val answers = ConcurrentHashMap<String, Boolean>()
    @Volatile private var store: File? = null
    @Volatile private var dirty = false

    /** Where the answers are kept between boots (and app starts); loads them on the first call. */
    @Synchronized fun use(file: File) {
        if (store?.path == file.path) return
        store = file
        runCatching {
            if (file.isFile) file.useLines { ls -> ls.forEach { l ->
                val i = l.lastIndexOf('=')
                if (i > 0 && answers.size < MAX_ENTRIES) answers[l.substring(0, i)] = l.substring(i + 1) == "1"
            } }
        }
    }

    @Synchronized fun save() {
        val f = store ?: return
        if (!dirty) return
        runCatching {
            val tmp = File(f.path + ".tmp")
            tmp.writeText(answers.entries.joinToString("\n", postfix = "\n") { "${it.key}=${if (it.value) 1 else 0}" })
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
            dirty = false
        }
    }

    /**
     * "Scanned [f] for [tag] last time and there was nothing to do": for the per-boot passes over every library of the tree (their
     * answer only changes when the file does: path + size + modification time). [markClean] after a pass that changed nothing; a file the
     * pass did change has another size/time afterwards and is looked at once more, then marked.
     */
    fun clean(f: File, tag: String): Boolean = runCatching { answers[cleanKey(f, tag)] == true }.getOrDefault(false)

    fun markClean(f: File, tag: String) {
        runCatching {
            if (answers.size >= MAX_ENTRIES) answers.clear()
            answers[cleanKey(f, tag)] = true; dirty = true
        }
    }

    private fun cleanKey(f: File, tag: String) = "${f.absolutePath}|${f.length()}|${f.lastModified()}|clean:$tag"

    fun contains(f: File, text: String): Boolean = runCatching {
        if (!f.isFile) return@runCatching false
        if (text.isEmpty()) return@runCatching true
        val key = "${f.absolutePath}|${f.length()}|${f.lastModified()}|${text.length}:${text.hashCode()}"
        answers[key]?.let { return@runCatching it }
        val r = search(f, text)
        if (answers.size >= MAX_ENTRIES) answers.clear()
        answers[key] = r; dirty = true
        r
    }.getOrDefault(false)

    private fun search(f: File, text: String): Boolean {
        val keep = text.length - 1
        val buf = ByteArray(1 shl 20)
        var carry = ""
        f.inputStream().use { ins ->
            while (true) {
                val r = ins.read(buf)
                if (r < 0) return false
                val s = carry + String(buf, 0, r, Charsets.ISO_8859_1)
                if (s.contains(text)) return true
                carry = if (s.length > keep) s.substring(s.length - keep) else s
            }
        }
    }
}
