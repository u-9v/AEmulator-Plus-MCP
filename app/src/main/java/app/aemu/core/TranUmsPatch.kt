/* AEmulator Plus addition, 2026-12-16. GPL-3.0; see LICENSE. */
package app.aemu.core

import java.io.File
import java.io.RandomAccessFile
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.Inflater
import java.util.zip.ZipFile

/**
 * Transsion firmware (Tssi, Android 16): SystemUI dies again and again with
 * `NoClassDefFoundError: android.app.unipnp.UniEvent` from UmsReportEvent.reportEvent (a usage report sent after a GPU boost). The class
 * is Transsion's addition to the framework and no jar of the imported system has it. reportEvent() is made to return at once.
 *
 * The APK is edited where it is: writing the zip anew would drop its APK Signing Block, and the package manager would then not take
 * SystemUI at all. (A system app's content digests are not verified at the scan, its certificates are only read from that block.)
 * No Android classes here, so it runs on a plain JVM.
 */
object TranUmsPatch {
    const val CLASS_DESC = "Lcom/transsion/systemui/util/UmsReportEvent;"
    const val METHOD = "reportEvent"
    /** the class the method needs: an image that has it is left alone */
    const val NEEDS = "Landroid/app/unipnp/UniEvent;"
    const val APK = "priv-app/TranSystemUI/TranSystemUI.apk"

    private const val RETURN_VOID: Byte = 0x0e
    private val DEX_NAME = Regex("classes[0-9]*\\.dex")

    private fun result(o: WatchdogPatch.Outcome, detail: String = "") = WatchdogPatch.Result(o, detail)

    private fun isDex(d: ByteArray) = d.size >= 112 && d[0] == 'd'.code.toByte() && d[1] == 'e'.code.toByte() &&
        d[2] == 'x'.code.toByte() && d[3] == '\n'.code.toByte()

    /** whether a jar of [jars] defines [NEEDS] */
    fun hasClass(jars: List<File>): Boolean = jars.any { jar ->
        runCatching {
            ZipFile(jar).use { z ->
                z.entries().asSequence().filter { DEX_NAME.matches(it.name) }.any { e ->
                    val d = z.getInputStream(e).use { it.readBytes() }
                    isDex(d) && DexTools.methodCode(DexTools.Dex(d), METHOD, NEEDS) != null
                }
            }
        }.getOrDefault(false)
    }

    /** Patches every void [METHOD] of the class in [d] (a plain dex) in place. */
    fun patchDex(d: ByteArray): WatchdogPatch.Result {
        if (!isDex(d)) return result(WatchdogPatch.Outcome.ABSENT, "not a dex")
        return try {
            val found = DexTools.methodCode(DexTools.Dex(d), METHOD, CLASS_DESC, voidOnly = true)
                ?: return result(WatchdogPatch.Outcome.ABSENT)
            if (found.isEmpty()) return result(WatchdogPatch.Outcome.UNEXPECTED, "no void $METHOD() in the class")
            var changed = false
            for (code in found) {
                val insns = DexTools.u4(d, code + 12)
                val start = code + 16
                if (insns <= 0 || start + 2L * insns > d.size) return result(WatchdogPatch.Outcome.UNEXPECTED, "code item out of range")
                if (d[start] == RETURN_VOID && d[start + 1] == 0.toByte()) continue
                val len = DexTools.insnLength(d[start].toInt() and 0xff)
                if (len > insns) return result(WatchdogPatch.Outcome.UNEXPECTED, "first instruction runs past the code item")
                d[start] = RETURN_VOID
                for (k in 1 until 2 * len) d[start + k] = 0
                changed = true
            }
            if (!changed) return result(WatchdogPatch.Outcome.ALREADY)
            DexTools.fixHeader(d)
            result(WatchdogPatch.Outcome.PATCHED)
        } catch (e: RuntimeException) {
            result(WatchdogPatch.Outcome.UNEXPECTED, "unreadable dex: ${e.message}")
        }
    }

    private class Entry(val name: String, val method: Int, val flags: Int, val csize: Int, val usize: Int, val local: Long, val central: Long)

    private fun RandomAccessFile.le(at: Long, n: Int): Long {
        seek(at)
        var v = 0L
        for (i in 0 until n) v = v or (readUnsignedByte().toLong() shl (8 * i))
        return v
    }

    private fun RandomAccessFile.putLe32(at: Long, v: Long) {
        seek(at)
        for (i in 0 until 4) write((v ushr (8 * i)).toInt() and 0xff)
    }

    private fun entries(f: RandomAccessFile): List<Entry> {
        val tail = minOf(f.length(), 22L + 0xffff).toInt()
        val end = (f.length() - 22 downTo f.length() - tail).firstOrNull { it >= 0 && f.le(it, 4) == 0x06054b50L }
            ?: throw IllegalArgumentException("not a zip")
        var at = f.le(end + 16, 4)
        return List(f.le(end + 10, 2).toInt()) {
            require(f.le(at, 4) == 0x02014b50L) { "bad central directory" }
            val nameLen = f.le(at + 28, 2).toInt()
            val name = ByteArray(nameLen).also { f.seek(at + 46); f.readFully(it) }.toString(Charsets.UTF_8)
            val e = Entry(name, f.le(at + 10, 2).toInt(), f.le(at + 8, 2).toInt(), f.le(at + 20, 4).toInt(), f.le(at + 24, 4).toInt(), f.le(at + 42, 4), at)
            at += 46 + nameLen + f.le(at + 30, 2) + f.le(at + 32, 2)
            e
        }
    }

    private fun inflate(packed: ByteArray, size: Int): ByteArray {
        val inf = Inflater(true)
        try {
            inf.setInput(packed)
            val out = ByteArray(size)
            var n = 0
            while (n < size) {
                val got = inf.inflate(out, n, size - n)
                require(got > 0) { "truncated entry" }
                n += got
            }
            return out
        } finally { inf.end() }
    }

    /** raw deflate of [data], null when it does not fit into [room] bytes */
    private fun deflate(data: ByteArray, room: Int): ByteArray? {
        val def = Deflater(Deflater.BEST_COMPRESSION, true)
        try {
            def.setInput(data); def.finish()
            val out = ByteArray(room + 1)
            var n = 0
            while (!def.finished() && n < out.size) n += def.deflate(out, n, out.size - n)
            return if (def.finished() && n <= room) out.copyOf(n) else null
        } finally { def.end() }
    }

    /** Patches the dex of [f] that has the class, without moving anything else in the zip. */
    private fun patchInPlace(f: RandomAccessFile): WatchdogPatch.Result {
        for (e in entries(f).filter { DEX_NAME.matches(it.name) }) {
            val at = e.local + 30 + f.le(e.local + 26, 2) + f.le(e.local + 28, 2)
            val raw = ByteArray(e.csize).also { f.seek(at); f.readFully(it) }
            val dex = when (e.method) { 0 -> raw.copyOf(); 8 -> inflate(raw, e.usize); else -> continue }
            val r = patchDex(dex)
            if (r.outcome == WatchdogPatch.Outcome.ABSENT) continue
            if (r.outcome != WatchdogPatch.Outcome.PATCHED) return r
            val packed = if (e.method == 0) dex else deflate(dex, e.csize)
                ?: return result(WatchdogPatch.Outcome.UNEXPECTED, "the patched ${e.name} does not compress into its old place")
            val crc = CRC32().apply { update(dex) }.value
            f.seek(at); f.write(packed)
            if (packed.size < e.csize) f.write(ByteArray(e.csize - packed.size))
            f.putLe32(e.central + 16, crc); f.putLe32(e.central + 20, packed.size.toLong())
            if (e.flags and 8 == 0) { f.putLe32(e.local + 14, crc); f.putLe32(e.local + 18, packed.size.toLong()) }
            else { // a data descriptor follows the data, with or without its signature
                val dd = at + e.csize
                f.putLe32(if (f.le(dd, 4) == 0x08074b50L) dd + 4 else dd, crc)
            }
            return r
        }
        return result(WatchdogPatch.Outcome.ABSENT)
    }

    /** Patches [apk] through a copy that replaces it only when the patch is in; [backup] keeps the stock file. */
    fun patchApk(apk: File, backup: File?): WatchdogPatch.Result {
        val tmp = File(apk.path + ".aemu-tmp")
        return try {
            apk.copyTo(tmp, overwrite = true)
            tmp.setWritable(true)
            val r = RandomAccessFile(tmp, "rw").use { patchInPlace(it) }
            if (r.outcome == WatchdogPatch.Outcome.PATCHED) {
                if (backup != null && !backup.isFile) { backup.parentFile?.mkdirs(); apk.copyTo(backup) }
                check(tmp.renameTo(apk)) { "cannot replace ${apk.name}" }
            }
            r
        } catch (e: Exception) {
            result(WatchdogPatch.Outcome.UNEXPECTED, e.message ?: e.javaClass.simpleName)
        } finally { tmp.delete() }
    }
}
