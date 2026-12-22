package app.aemu.core

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Точечные правки 32-битных ARM-библиотек гостя по именам экспортируемых функций.
 *
 * Нужны для проверок «настоящего железа», которые на эмуляторе проваливаются заведомо и
 * при провале роняют процесс (MediaTek DRVB) — их обходим так же, как обошёл бы их любой
 * эмулятор: функция проверки сразу возвращает «успех».
 */
object ElfPatch {
    private const val ARM_RET0 = 0xE3A00000.toInt()   // mov r0, #0
    private const val ARM_BX_LR = 0xE12FFF1E.toInt()  // bx lr
    private const val THUMB_RET0 = 0x47702000         // movs r0, #0 ; bx lr

    /** Адрес → смещение в файле, для каждой функции из списка. null — не ELF32 ARM или символа нет. */
    fun symbols(f: File, names: Set<String>, includeSymtab: Boolean = false): Map<String, Long>? =
        runCatching { f.readBytes() }.getOrNull()?.let { symbolsIn(it, names, includeSymtab) }

    /** The same for the bytes of an ELF file. */
    fun symbolsIn(d: ByteArray, names: Set<String>, includeSymtab: Boolean = false): Map<String, Long>? =
        symbolsMatching(d, includeSymtab) { it in names }

    /** Like [symbolsIn], for every function whose name satisfies [wanted] (a pattern instead of a fixed list). */
    fun symbolsMatching(d: ByteArray, includeSymtab: Boolean = false, wanted: (String) -> Boolean): Map<String, Long>? {
        if (d.size >= 52 && d[0] == 0x7f.toByte() && d[1] == 'E'.code.toByte()) {
            if (d[4] == 2.toByte()) {
                val machine = (d[18].toInt() and 0xff) or ((d[19].toInt() and 0xff) shl 8)
                return elf64Symbols(d, machine, includeSymtab, wanted)
            }
        }
        return elfSymbols(d, EM_ARM, includeSymtab, wanted)
    }

    private const val EM_386 = 3
    private const val EM_ARM = 40
    private const val EM_AARCH64 = 183

    private fun elf64Symbols(d: ByteArray, machine: Int, includeSymtab: Boolean, wanted: (String) -> Boolean): Map<String, Long>? {
        if (d.size < 64 || d[0] != 0x7f.toByte() || d[1] != 'E'.code.toByte() || d[4] != 2.toByte()) return null
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        if ((b.getShort(18).toInt() and 0xffff) != machine) return null
        val shoff = b.getLong(40); val shentsize = b.getShort(58).toInt() and 0xffff; val shnum = b.getShort(60).toInt() and 0xffff
        val phoff = b.getLong(32); val phentsize = b.getShort(54).toInt() and 0xffff; val phnum = b.getShort(56).toInt() and 0xffff
        if (shoff <= 0 || shentsize < 64 || shoff + shnum.toLong() * shentsize > d.size) return null
        class Load(val off: Long, val va: Long, val size: Long)
        val loads = ArrayList<Load>()
        for (i in 0 until phnum) {
            val ph = (phoff + i.toLong() * phentsize).toInt()
            if (b.getInt(ph) == 1) loads.add(Load(b.getLong(ph + 8), b.getLong(ph + 16), b.getLong(ph + 32)))
        }
        val out = HashMap<String, Long>()
        for (i in 0 until shnum) {
            val sh = (shoff + i.toLong() * shentsize).toInt()
            val shType = b.getInt(sh + 4)
            if (shType != 11 && !(includeSymtab && shType == 2)) continue
            val symOff = b.getLong(sh + 24); val symSize = b.getLong(sh + 32); val link = b.getInt(sh + 40)
            if (link <= 0 || link >= shnum || symOff < 0 || symOff + symSize > d.size) continue
            val strSh = (shoff + link.toLong() * shentsize).toInt()
            val strOff = b.getLong(strSh + 24); val strSize = b.getLong(strSh + 32)
            if (strOff < 0 || strOff + strSize > d.size) continue
            var o = symOff
            while (o + 24 <= symOff + symSize) {
                val nameOff = b.getInt(o.toInt()); val stInfo = d[(o + 4).toInt()].toInt() and 0xff
                val stVal = b.getLong((o + 8).toInt())
                if ((stInfo and 0xf) == 2 && stVal != 0L) { // STT_FUNC
                    var e = (strOff + nameOff).toInt(); val s0 = e
                    while (e < d.size && d[e] != 0.toByte()) e++
                    val name = String(d, s0, e - s0, Charsets.US_ASCII)
                    if (wanted(name)) {
                        loads.firstOrNull { stVal >= it.va && stVal + 8 <= it.va + it.size }?.let {
                            out[name] = it.off + (stVal - it.va)
                        }
                    }
                }
                o += 24
            }
        }
        return out
    }

    /**
     * [symbolsMatching] for the ELF32 machine [machine] (EM_ARM or EM_386). Only an ARM symbol carries the Thumb bit (bit 40 of
     * the result); an x86 function address is used as it is.
     */
    private fun elfSymbols(d: ByteArray, machine: Int, includeSymtab: Boolean, wanted: (String) -> Boolean): Map<String, Long>? {
        if (d.size < 52 || d[0] != 0x7f.toByte() || d[1] != 'E'.code.toByte() || d[4] != 1.toByte()) return null
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        if (b.getShort(18).toInt() != machine) return null
        val shoff = b.getInt(32); val shentsize = b.getShort(46).toInt() and 0xffff; val shnum = b.getShort(48).toInt() and 0xffff
        val phoff = b.getInt(28); val phentsize = b.getShort(42).toInt() and 0xffff; val phnum = b.getShort(44).toInt() and 0xffff
        if (shoff <= 0 || shoff + shnum * shentsize > d.size) return null
        val out = HashMap<String, Long>()
        for (i in 0 until shnum) {
            val sh = shoff + i * shentsize
            val shType = b.getInt(sh + 4)
            // SHT_DYNSYM; with includeSymtab also SHT_SYMTAB (vendor libs keep their static functions only there)
            if (shType != 11 && !(includeSymtab && shType == 2)) continue
            val symOff = b.getInt(sh + 16); val symSize = b.getInt(sh + 20); val link = b.getInt(sh + 24)
            val strOff = b.getInt(shoff + link * shentsize + 16)
            var s = symOff
            while (s + 16 <= symOff + symSize && s + 16 <= d.size) {
                val nameOff = b.getInt(s); val value = b.getInt(s + 4).toLong() and 0xffffffffL
                val info = d[s + 12].toInt()
                if ((info and 0xf) == 2 && value != 0L) { // STT_FUNC
                    var e = strOff + nameOff
                    while (e < d.size && d[e] != 0.toByte()) e++
                    val name = String(d, strOff + nameOff, e - strOff - nameOff, Charsets.US_ASCII)
                    if (wanted(name)) {
                        // виртуальный адрес → смещение в файле по заголовкам программы
                        val va = if (machine == EM_ARM) value and 0xfffffffeL else value
                        for (p in 0 until phnum) {
                            val ph = phoff + p * phentsize
                            if (b.getInt(ph) != 1) continue
                            val off = b.getInt(ph + 4).toLong() and 0xffffffffL
                            val vaddr = b.getInt(ph + 8).toLong() and 0xffffffffL
                            val filesz = b.getInt(ph + 16).toLong() and 0xffffffffL
                            if (va >= vaddr && va + 8 <= vaddr + filesz) {
                                out[name] = (off + va - vaddr) or (if (machine == EM_ARM) (value and 1L) shl 40 else 0L) // бит 40 — Thumb
                            }
                        }
                    }
                }
                s += 16
            }
        }
        return out
    }

    /** What an ELF64 file defines and what it needs from others (undefined, not weak), by its .dynsym section; null when unreadable. */
    class DynSyms(val defined: Set<String>, val undefined: Set<String>)

    fun dynSyms64(f: File): DynSyms? {
        if (f.length() < 64 || f.length() > 64L shl 20) return null
        val d = runCatching { f.readBytes() }.getOrNull() ?: return null
        if (d[0] != 0x7f.toByte() || d[1] != 'E'.code.toByte() || d[4] != 2.toByte()) return null
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        val shoff = b.getLong(40); val shentsize = b.getShort(58).toInt() and 0xffff; val shnum = b.getShort(60).toInt() and 0xffff
        if (shoff <= 0 || shentsize < 64 || shoff + shnum.toLong() * shentsize > d.size) return null
        for (i in 0 until shnum) {
            val sh = (shoff + i.toLong() * shentsize).toInt()
            if (b.getInt(sh + 4) != 11) continue                                  // SHT_DYNSYM
            val off = b.getLong(sh + 24); val size = b.getLong(sh + 32); val link = b.getInt(sh + 40)
            if (link <= 0 || link >= shnum || off < 0 || off + size > d.size) return null
            val strSh = (shoff + link.toLong() * shentsize).toInt()
            val strOff = b.getLong(strSh + 24); val strSize = b.getLong(strSh + 32)
            if (strOff < 0 || strOff + strSize > d.size) return null
            fun name(n: Int): String {
                var e = (strOff + n).toInt(); val s0 = e
                while (e < d.size && d[e] != 0.toByte()) e++
                return String(d, s0, e - s0, Charsets.US_ASCII)
            }
            val defined = HashSet<String>(); val undefined = HashSet<String>()
            var o = off + 24
            while (o + 24 <= off + size) {
                val nm = b.getInt(o.toInt()); val bind = (d[(o + 4).toInt()].toInt() and 0xff) shr 4; val shndx = b.getShort((o + 6).toInt()).toInt() and 0xffff
                if (nm != 0) {
                    if (shndx != 0) defined.add(name(nm)) else if (bind != 2) undefined.add(name(nm))
                }
                o += 24
            }
            return DynSyms(defined, undefined)
        }
        return null
    }

    /** The DT_NEEDED names of an ELF64 (little endian) file; null when it is not one. */
    fun needed64(f: File): List<String>? {
        if (f.length() < 64 || f.length() > 64L shl 20) return null
        val d = runCatching { f.readBytes() }.getOrNull() ?: return null
        if (d[0] != 0x7f.toByte() || d[1] != 'E'.code.toByte() || d[4] != 2.toByte()) return null
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        val phoff = b.getLong(32); val phentsize = b.getShort(54).toInt() and 0xffff; val phnum = b.getShort(56).toInt() and 0xffff
        if (phoff <= 0 || phentsize < 56 || phoff + phnum.toLong() * phentsize > d.size) return null
        class Load(val off: Long, val va: Long, val size: Long)
        val loads = ArrayList<Load>()
        var dynOff = -1L; var dynSize = 0L
        for (i in 0 until phnum) {
            val ph = (phoff + i.toLong() * phentsize).toInt()
            val off = b.getLong(ph + 8); val va = b.getLong(ph + 16); val filesz = b.getLong(ph + 32)
            when (b.getInt(ph)) { 1 -> loads.add(Load(off, va, filesz)); 2 -> { dynOff = off; dynSize = filesz } }
        }
        if (dynOff < 0 || dynOff + dynSize > d.size) return null
        var strVa = -1L
        val names = ArrayList<Long>()
        var e = dynOff
        while (e + 16 <= dynOff + dynSize) {
            val tag = b.getLong(e.toInt()); val v = b.getLong(e.toInt() + 8)
            if (tag == 0L) break
            if (tag == 5L) strVa = v
            if (tag == 1L) names.add(v)
            e += 16
        }
        val strOff = loads.firstOrNull { strVa >= it.va && strVa < it.va + it.size }?.let { it.off + strVa - it.va } ?: return null
        return names.mapNotNull { n ->
            val start = strOff + n
            if (start < 0 || start >= d.size) return@mapNotNull null
            var end = start.toInt(); while (end < d.size && d[end] != 0.toByte()) end++
            String(d, start.toInt(), end - start.toInt(), Charsets.US_ASCII)
        }
    }

    /** The DT_NEEDED names of an ELF32 (little endian) file; null when it is not one. The 32-bit twin of [needed64]. */
    fun needed32(f: File): List<String>? {
        if (f.length() < 52 || f.length() > 64L shl 20) return null
        val d = runCatching { f.readBytes() }.getOrNull() ?: return null
        if (d[0] != 0x7f.toByte() || d[1] != 'E'.code.toByte() || d[4] != 1.toByte()) return null
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        val phoff = b.getInt(28); val phentsize = b.getShort(42).toInt() and 0xffff; val phnum = b.getShort(44).toInt() and 0xffff
        if (phoff <= 0 || phentsize < 32 || phoff.toLong() + phnum.toLong() * phentsize > d.size) return null
        class Load(val off: Long, val va: Long, val size: Long)
        val loads = ArrayList<Load>()
        var dynOff = -1L; var dynSize = 0L
        for (i in 0 until phnum) {
            val ph = phoff + i * phentsize
            val off = b.getInt(ph + 4).toLong() and 0xffffffffL
            val va = b.getInt(ph + 8).toLong() and 0xffffffffL
            val filesz = b.getInt(ph + 16).toLong() and 0xffffffffL
            when (b.getInt(ph)) { 1 -> loads.add(Load(off, va, filesz)); 2 -> { dynOff = off; dynSize = filesz } }
        }
        if (dynOff < 0 || dynOff + dynSize > d.size) return null
        var strVa = -1L
        val names = ArrayList<Long>()
        var e = dynOff
        while (e + 8 <= dynOff + dynSize) {
            val tag = b.getInt(e.toInt()); val v = b.getInt(e.toInt() + 4).toLong() and 0xffffffffL
            if (tag == 0) break
            if (tag == 5) strVa = v
            if (tag == 1) names.add(v)
            e += 8
        }
        val strOff = loads.firstOrNull { strVa >= it.va && strVa < it.va + it.size }?.let { it.off + strVa - it.va } ?: return null
        return names.mapNotNull { n ->
            val start = strOff + n
            if (start < 0 || start >= d.size) return@mapNotNull null
            var end = start.toInt(); while (end < d.size && d[end] != 0.toByte()) end++
            String(d, start.toInt(), end - start.toInt(), Charsets.US_ASCII)
        }
    }

    /** What an ELF32 (little endian) file defines and what it needs from others (undefined, not weak), by its .dynsym section; null when unreadable. */
    fun dynSyms32(f: File): DynSyms? {
        if (f.length() < 52 || f.length() > 64L shl 20) return null
        val d = runCatching { f.readBytes() }.getOrNull() ?: return null
        if (d[0] != 0x7f.toByte() || d[1] != 'E'.code.toByte() || d[4] != 1.toByte()) return null
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        val shoff = b.getInt(32); val shentsize = b.getShort(46).toInt() and 0xffff; val shnum = b.getShort(48).toInt() and 0xffff
        if (shoff <= 0 || shentsize < 40 || shoff.toLong() + shnum.toLong() * shentsize > d.size) return null
        for (i in 0 until shnum) {
            val sh = shoff + i * shentsize
            if (b.getInt(sh + 4) != 11) continue                                  // SHT_DYNSYM
            val off = b.getInt(sh + 16).toLong() and 0xffffffffL; val size = b.getInt(sh + 20).toLong() and 0xffffffffL; val link = b.getInt(sh + 24)
            if (link <= 0 || link >= shnum || off + size > d.size) return null
            val strSh = shoff + link * shentsize
            val strOff = b.getInt(strSh + 16).toLong() and 0xffffffffL; val strSize = b.getInt(strSh + 20).toLong() and 0xffffffffL
            if (strOff + strSize > d.size) return null
            fun name(n: Int): String {
                var e = (strOff + n).toInt(); val s0 = e
                while (e < d.size && d[e] != 0.toByte()) e++
                return String(d, s0, e - s0, Charsets.US_ASCII)
            }
            val defined = HashSet<String>(); val undefined = HashSet<String>()
            var o = off
            while (o + 16 <= off + size) {
                val nm = b.getInt(o.toInt()); val bind = (d[(o + 12).toInt()].toInt() and 0xff) shr 4; val shndx = b.getShort((o + 14).toInt()).toInt() and 0xffff
                if (nm != 0) {
                    if (shndx != 0) defined.add(name(nm)) else if (bind != 2) undefined.add(name(nm))
                }
                o += 16
            }
            return DynSyms(defined, undefined)
        }
        return null
    }

    /**
     * Rewrites a DT_NEEDED entry of a 32-bit ARM ELF file in place ([to] must not be longer than [from]; the string is
     * overwritten and NUL-terminated, the bytes after it are left alone in case another string shares the tail).
     * Returns the number of entries changed.
     */
    fun redirectNeeded(f: File, from: String, to: String): Int {
        if (to.length > from.length || f.length() < 64 || f.length() > 64L shl 20) return 0
        val d = runCatching { f.readBytes() }.getOrNull() ?: return 0
        if (d[0] != 0x7f.toByte() || d[1] != 'E'.code.toByte() || d[4] != 1.toByte()) return 0
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        if (b.getShort(18).toInt() != 40) return 0
        val phoff = b.getInt(28); val phentsize = b.getShort(42).toInt() and 0xffff; val phnum = b.getShort(44).toInt() and 0xffff
        if (phoff <= 0 || phentsize < 32 || phoff + phnum * phentsize > d.size) return 0
        class Load(val off: Long, val va: Long, val size: Long)
        val loads = ArrayList<Load>()
        var dynOff = -1L; var dynSize = 0L
        for (i in 0 until phnum) {
            val ph = phoff + i * phentsize
            val off = b.getInt(ph + 4).toLong() and 0xffffffffL
            when (b.getInt(ph)) {
                1 -> loads.add(Load(off, b.getInt(ph + 8).toLong() and 0xffffffffL, b.getInt(ph + 16).toLong() and 0xffffffffL))
                2 -> { dynOff = off; dynSize = b.getInt(ph + 16).toLong() and 0xffffffffL }
            }
        }
        if (dynOff < 0 || dynOff + dynSize > d.size) return 0
        fun toFile(va: Long): Long? = loads.firstOrNull { va >= it.va && va < it.va + it.size }?.let { it.off + va - it.va }
        var strVa = -1L
        val needed = ArrayList<Long>()
        var e = dynOff
        while (e + 8 <= dynOff + dynSize) {
            val tag = b.getInt(e.toInt()); val v = b.getInt(e.toInt() + 4).toLong() and 0xffffffffL
            if (tag == 0) break
            if (tag == 5) strVa = v
            if (tag == 1) needed.add(v)
            e += 8
        }
        val strOff = toFile(strVa) ?: return 0
        val want = from.toByteArray(Charsets.US_ASCII)
        val hits = ArrayList<Long>()
        for (n in needed) {
            val p = strOff + n
            if (p < 0 || p + want.size + 1 > d.size) continue
            var same = d[(p + want.size).toInt()] == 0.toByte()
            for (k in want.indices) if (d[(p + k).toInt()] != want[k]) { same = false; break }
            if (same) hits.add(p)
        }
        if (hits.isEmpty()) return 0
        if (!f.canWrite()) f.setWritable(true, true)
        val repl = to.toByteArray(Charsets.US_ASCII) + byteArrayOf(0)
        RandomAccessFile(f, "rw").use { raf -> for (p in hits) { raf.seek(p); raf.write(repl) } }
        return hits.size
    }

    /**
     * Added for AEmulator Plus (2026-11-18). [redirectNeeded] for a 64-bit little-endian ELF file (AArch64 or x86-64): rewrites
     * every DT_NEEDED entry named [from] to [to] in place ([to] must not be longer than [from]; the string is overwritten and
     * NUL-terminated, the bytes after it are left alone in case another string shares the tail). Returns the number of entries
     * changed.
     */
    fun redirectNeeded64(f: File, from: String, to: String): Int {
        if (to.length > from.length || f.length() < 64 || f.length() > 64L shl 20) return 0
        val d = runCatching { f.readBytes() }.getOrNull() ?: return 0
        if (d[0] != 0x7f.toByte() || d[1] != 'E'.code.toByte() || d[4] != 2.toByte() || d[5] != 1.toByte()) return 0
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        val phoff = b.getLong(32); val phentsize = b.getShort(54).toInt() and 0xffff; val phnum = b.getShort(56).toInt() and 0xffff
        if (phoff <= 0 || phentsize < 56 || phoff + phnum.toLong() * phentsize > d.size) return 0
        class Load(val off: Long, val va: Long, val size: Long)
        val loads = ArrayList<Load>()
        var dynOff = -1L; var dynSize = 0L
        for (i in 0 until phnum) {
            val ph = (phoff + i.toLong() * phentsize).toInt()
            val off = b.getLong(ph + 8)
            when (b.getInt(ph)) {
                1 -> loads.add(Load(off, b.getLong(ph + 16), b.getLong(ph + 32)))
                2 -> { dynOff = off; dynSize = b.getLong(ph + 32) }
            }
        }
        if (dynOff < 0 || dynOff + dynSize > d.size) return 0
        fun toFile(va: Long): Long? = loads.firstOrNull { va >= it.va && va < it.va + it.size }?.let { it.off + va - it.va }
        var strVa = -1L
        val needed = ArrayList<Long>()
        var e = dynOff
        while (e + 16 <= dynOff + dynSize) {
            val tag = b.getLong(e.toInt()); val v = b.getLong(e.toInt() + 8)
            if (tag == 0L) break
            if (tag == 5L) strVa = v
            if (tag == 1L) needed.add(v)
            e += 16
        }
        val strOff = toFile(strVa) ?: return 0
        val want = from.toByteArray(Charsets.US_ASCII)
        val hits = ArrayList<Long>()
        for (n in needed) {
            val p = strOff + n
            if (p < 0 || p + want.size + 1 > d.size) continue
            var same = d[(p + want.size).toInt()] == 0.toByte()
            for (k in want.indices) if (d[(p + k).toInt()] != want[k]) { same = false; break }
            if (same) hits.add(p)
        }
        if (hits.isEmpty()) return 0
        if (!f.canWrite()) f.setWritable(true, true)
        val repl = to.toByteArray(Charsets.US_ASCII) + byteArrayOf(0)
        RandomAccessFile(f, "rw").use { raf -> for (p in hits) { raf.seek(p); raf.write(repl) } }
        return hits.size
    }

    /**
     * Switches off the load-time constructors (DT_INIT and DT_INIT_ARRAY) of an ELF file, 32-bit or 64-bit, little
     * endian, in place: DT_INIT_ARRAYSZ becomes 0 and DT_INIT is renamed to a tag the linker ignores (the dynamic
     * section keeps its size, so nothing else moves). Returns 1 when the file was changed, 0 when it has no
     * constructors left (already patched, or none to begin with) or is not such an ELF file.
     */
    fun disableInit(f: File): Int {
        if (f.length() < 64 || f.length() > 64L shl 20) return 0
        val d = runCatching { f.readBytes() }.getOrNull() ?: return 0
        if (d[0] != 0x7f.toByte() || d[1] != 'E'.code.toByte() || d[5] != 1.toByte()) return 0
        val is64 = when (d[4].toInt()) { 2 -> true; 1 -> false; else -> return 0 }
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        val phoff = if (is64) b.getLong(32) else b.getInt(28).toLong() and 0xffffffffL
        val phentsize = b.getShort(if (is64) 54 else 42).toInt() and 0xffff
        val phnum = b.getShort(if (is64) 56 else 44).toInt() and 0xffff
        if (phoff <= 0 || phentsize < (if (is64) 56 else 32) || phoff + phnum.toLong() * phentsize > d.size) return 0
        var dynOff = -1L; var dynSize = 0L
        for (i in 0 until phnum) {
            val ph = (phoff + i.toLong() * phentsize).toInt()
            if (b.getInt(ph) != 2) continue
            if (is64) { dynOff = b.getLong(ph + 8); dynSize = b.getLong(ph + 32) }
            else { dynOff = b.getInt(ph + 4).toLong() and 0xffffffffL; dynSize = b.getInt(ph + 16).toLong() and 0xffffffffL }
        }
        if (dynOff < 0 || dynOff + dynSize > d.size) return 0
        val esz = if (is64) 16 else 8
        var changed = 0
        var e = dynOff
        while (e + esz <= dynOff + dynSize) {
            val at = e.toInt()
            val tag = if (is64) b.getLong(at) else b.getInt(at).toLong()
            if (tag == 0L) break
            val valAt = at + esz / 2
            when (tag) {
                12L -> { if (is64) b.putLong(at, IGNORED_TAG) else b.putInt(at, IGNORED_TAG.toInt()); changed++ }                  // DT_INIT
                27L -> {                                                                                                          // DT_INIT_ARRAYSZ
                    val v = if (is64) b.getLong(valAt) else b.getInt(valAt).toLong()
                    if (v != 0L) { if (is64) b.putLong(valAt, 0) else b.putInt(valAt, 0); changed++ }
                }
            }
            e += esz
        }
        if (changed == 0) return 0
        if (!f.canWrite()) f.setWritable(true, true)
        RandomAccessFile(f, "rw").use { raf -> raf.seek(dynOff); raf.write(d, dynOff.toInt(), dynSize.toInt()) }
        return 1
    }

    /** An unused dynamic tag in the OS-specific range: the linker only notes it, it never acts on it. */
    private const val IGNORED_TAG = 0x6000000fL

    /**
     * Cache-hint instructions the emulated CPU refuses (SIGILL on the first memcpy of every process).
     *
     * MediaTek's bionic memcpy starts with `pld [r1]` / `pldw [r0]` pairs. Two things in them upset qemu-user:
     * PLDW (the 0xf590xxxx form, R bit clear) needs the v7 multiprocessing extension, and qemu also insists that
     * bits 15:12 of every PLD/PLDW are 1111, while this firmware's assembler left them 0000 (real silicon ignores
     * both). The hint has no architectural effect, so the words are rewritten into a plain valid
     * `pld [Rn, #imm]`: R bit set, bits 15:12 = 1111 (0xf5900000 -> 0xf5d0f000).
     *
     * The bit pattern alone cannot tell ARM code from Thumb-2: a 4-aligned word whose upper halfword is 0xf5xx is
     * also the first half of a Thumb `bl`/`blx`, and clustered calls satisfy any "another hint nearby" test. Rewriting
     * those flips bit 6 of the call or turns the preceding 16-bit instruction into the prefix of a `bl`
     * (`e638 f5de` -> `f638 f5de`, a call to nowhere): libart.so died in every ART process right after its options
     * were logged. A word is therefore only touched when another PLD/PLDW word sits within 16 bytes AND the
     * instructions on at least one side look like ARM code (mostly condition field 0xE, "always"); Thumb-2 streams fail
     * that test. Only 4-aligned words inside executable segments of 32-bit ARM ELF files are considered.
     *
     * The "mostly condition 0xE" test has a blind spot: the 64-byte copy loops of the same memcpy are full of `bcc`/`ldmcs`/
     * `stmcs`, so they scored below two thirds on both sides and were skipped (every guest process then died with SIGILL at
     * `pldw [r0]` in the linker, exit code 132). A PLDW (0xf59x....) whose halfwords cannot be read as Thumb-2 at all is
     * proof of ARM code ([notThumb]); next to one, a hint is rewritten without the condition-field vote. The "another
     * hint within 16 bytes" requirement stays for every word: without it a lone constant in a table
     * (0xf59e6d5e in libGLESv1_CM_swiftshader.so) would be "fixed" and corrupted.
     * Returns the number of words changed (already fixed files give 0).
     */
    fun fixPldHints(f: File): Int {
        if (f.length() < 64 || f.length() > 64L shl 20) return 0
        val d = runCatching { f.readBytes() }.getOrNull() ?: return 0
        val fixes = pldHintOffsets(d, f.name)
        if (fixes.isEmpty()) return 0
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        if (!f.canWrite()) f.setWritable(true, true)
        RandomAccessFile(f, "rw").use { raf ->
            for (o in fixes) {
                val w = b.getInt(o) or 0x0040f000
                raf.seek(o.toLong()); raf.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(w).array())
            }
        }
        return fixes.size
    }

    /** File offsets of the words [fixPldHints] rewrites in the bytes [d] of an ELF file (none unless it is a 32-bit ARM ELF). */
    fun pldHintOffsets(d: ByteArray, name: String? = null): List<Int> {
        val modes = functionModes(d)
        // Only bionic itself carries the hand-written ARM memcpy with the malformed hints; anything else without a symbol
        // that proves ARM mode is Thumb-2 code in disguise (libart.so, libLLVM.so, ... lost 46 calls to this).
        val bionic = name == null || name == "libc.so" || name == "linker"
        if (d.size < 64 || d[0] != 0x7f.toByte() || d[1] != 'E'.code.toByte() || d[4] != 1.toByte()) return emptyList()
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        if (b.getShort(18).toInt() != 40) return emptyList()
        val phoff = b.getInt(28); val phentsize = b.getShort(42).toInt() and 0xffff; val phnum = b.getShort(44).toInt() and 0xffff
        if (phoff <= 0 || phentsize < 32 || phoff + phnum * phentsize > d.size) return emptyList()
        val fixes = ArrayList<Int>()
        for (i in 0 until phnum) {
            val ph = phoff + i * phentsize
            if (b.getInt(ph) != 1 || (b.getInt(ph + 24) and 1) == 0) continue // PT_LOAD with PF_X
            val start = (b.getInt(ph + 4) + 3) and 3.inv()
            val segEnd = minOf(b.getInt(ph + 4) + b.getInt(ph + 16), d.size)
            if (start < 0 || segEnd - start < 4) continue
            val end = minOf(segEnd, d.size - 3)
            var o = start
            while (o < end) {
                val w = b.getInt(o)
                // A hint always needs company (pldNear): a lone 0xf5.. word is far more likely a constant in a table than a
                // cache hint (a lone one in libGLESv1_CM_swiftshader.so is exactly that). Next to another hint, either the
                // surrounding words must look like ARM code (armAround), or a PLDW among them must be impossible to read as
                // Thumb-2 (notThumb / anchorNear). The second proof is what catches the 64-byte copy loops
                // (`pldw [r0]; pldw [r0, #0x40]; subs r2, r2, #0x40; bcc ...`): they are full of conditional instructions,
                // so armAround's "mostly condition 0xE" vote rejected them and every process died in its first memcpy.
                if (pldNeedsFix(w) && pldNear(b, o, start, segEnd)) {
                    val proven = notThumb(b, o, segEnd) || anchorNear(b, o, start, segEnd)
                    if (proven || armAround(b, o, start, segEnd)) {
                        val va = (b.getInt(ph + 8).toLong() and 0xffffffffL) + (o - b.getInt(ph + 4))
                        val arm = modes.armAt(va)
                        // the name/symbol gate is unchanged; only inside bionic may the Thumb proof outrank a symbol claiming Thumb
                        if (arm == true || (arm == null && bionic) || (proven && bionic)) fixes.add(o)
                    }
                }
                o += 4
            }
        }
        return fixes
    }

    /** Function symbols with a size, as virtual-address ranges; the low bit of the value tells Thumb (1) from ARM (0). */
    class FunctionModes(private val starts: LongArray, private val ends: LongArray, private val thumb: BooleanArray) {
        /** true: inside an ARM function, false: inside a Thumb function, null: no symbol covers [va]. */
        fun armAt(va: Long): Boolean? {
            var lo = 0; var hi = starts.size - 1; var best = -1
            while (lo <= hi) { val mid = (lo + hi) ushr 1; if (starts[mid] <= va) { best = mid; lo = mid + 1 } else hi = mid - 1 }
            // ranges may nest or overlap (aliases): look a little further back for one that still covers va
            var i = best
            var steps = 0
            while (i >= 0 && steps < 8) { if (va < ends[i]) return !thumb[i]; i--; steps++ }
            return null
        }
    }

    fun functionModes(d: ByteArray): FunctionModes {
        val s = ArrayList<LongArray>()
        if (d.size >= 52 && d[0] == 0x7f.toByte() && d[4] == 1.toByte()) {
            val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
            val shoff = b.getInt(32); val shentsize = b.getShort(46).toInt() and 0xffff; val shnum = b.getShort(48).toInt() and 0xffff
            if (shoff > 0 && shoff + shnum * shentsize <= d.size) for (i in 0 until shnum) {
                val sh = shoff + i * shentsize
                val t = b.getInt(sh + 4)
                if (t != 11 && t != 2) continue // SHT_DYNSYM, SHT_SYMTAB
                val off = b.getInt(sh + 16); val size = b.getInt(sh + 20)
                var q = off
                while (q + 16 <= off + size && q + 16 <= d.size) {
                    val value = b.getInt(q + 4).toLong() and 0xffffffffL; val sz = b.getInt(q + 8).toLong() and 0xffffffffL
                    if ((d[q + 12].toInt() and 0xf) == 2 && value != 0L && sz > 0L)
                        s.add(longArrayOf(value and 1L.inv(), (value and 1L.inv()) + sz, value and 1L))
                    q += 16
                }
            }
        }
        s.sortBy { it[0] }
        return FunctionModes(LongArray(s.size) { s[it][0] }, LongArray(s.size) { s[it][1] }, BooleanArray(s.size) { s[it][2] == 1L })
    }

    /** ARM PLD/PLDW with a base register other than pc (the literal form is left alone). */
    private fun pldHint(w: Int) = (w and 0xff300000.toInt()) == 0xf5100000.toInt() && ((w ushr 16) and 0xf) != 15

    /** A hint qemu rejects: PLDW (R bit clear) or a PLD whose bits 15:12 are not 1111. */
    private fun pldNeedsFix(w: Int) = pldHint(w) && ((w and 0x00400000) == 0 || ((w ushr 12) and 0xf) != 0xf)

    /**
     * True for a PLDW word (U set, R clear: 0xf59x....) at [o] that no Thumb-2 reading can explain, so it must be ARM code.
     * A 4-aligned word is two halfwords; its upper one (0xf59x) is either the first half of a 32-bit Thumb-2 instruction
     * or the second half of one:
     *  - as a first half it is "data processing, modified immediate" with op = 1100, which is unallocated, unless the
     *    following halfword has bit 15 set (then it is a valid `b<cond>.w` / `bl` / `blx`);
     *  - as a second half it needs a 32-bit prefix (0xe800..0xffff) in the lower halfword.
     * So with a lower halfword below 0xe800 and a next halfword with bit 15 clear it is neither (the crash in zygote and
     * every other guest process was `0000 f590 | 0040 f590 | 2040 e252`, i.e. pldw [r0]; pldw [r0, #0x40]; subs r2, r2, #0x40).
     * [hi] is the end of the executable segment.
     */
    private fun notThumb(b: ByteBuffer, o: Int, hi: Int): Boolean {
        val w = b.getInt(o)
        if (!pldHint(w) || (w and 0x00c00000) != 0x00800000) return false
        if ((w and 0xffff) >= 0xe800) return false
        if (o + 8 > hi) return false
        return (b.getInt(o + 4) and 0x8000) == 0
    }

    /** A [notThumb] word within 16 bytes of [o] (not [o] itself), inside the segment that spans [lo] up to [hi]. */
    private fun anchorNear(b: ByteBuffer, o: Int, lo: Int, hi: Int): Boolean {
        for (k in -4..4) {
            if (k == 0) continue
            val q = o + k * 4
            if (q >= lo && q + 4 <= hi && notThumb(b, q, hi)) return true
        }
        return false
    }

    /** Another PLD/PLDW word within 16 bytes of [o], inside the segment that spans [lo] up to [hi]. */
    private fun pldNear(b: ByteBuffer, o: Int, lo: Int, hi: Int): Boolean {
        for (k in -4..4) {
            if (k == 0) continue
            val q = o + k * 4
            if (q >= lo && q + 4 <= hi && pldHint(b.getInt(q))) return true
        }
        return false
    }

    /**
     * True when the words on at least one side of [o] look like ARM code: of the next (or previous) six non-hint words,
     * at least two thirds carry condition field 0xE ("always"). Thumb-2 streams have that top nibble about one word in
     * seven, so they do not pass; the other side may be the tail of an unrelated function, hence "at least one side".
     */
    private fun armAround(b: ByteBuffer, o: Int, lo: Int, hi: Int): Boolean {
        for (step in intArrayOf(-4, 4)) {
            var q = o + step
            var seen = 0
            var always = 0
            var steps = 0
            while (q >= lo && q + 4 <= hi && seen < 6 && steps < 12) {
                val w = b.getInt(q)
                if (!pldHint(w)) {
                    seen++
                    if ((w ushr 28) == 0xe) always++
                }
                q += step
                steps++
            }
            if (seen >= 4 && always * 3 >= seen * 2) return true
        }
        return false
    }

    /** The bytes returnZero() writes over a function entry: 4 for Thumb (bit 40 of [v]), 8 for ARM. */
    fun retZeroBytes(v: Long): ByteArray {
        val thumb = (v shr 40) and 1L == 1L
        val want = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).apply {
            if (thumb) putInt(THUMB_RET0).putInt(THUMB_RET0) else putInt(ARM_RET0).putInt(ARM_BX_LR)
        }.array()
        return want.copyOf(if (thumb) 4 else 8)
    }

    /**
     * New body of bionic's cacheflush(start, end, flags) for firmware older than 2.3 (see [execCacheflush]):
     *
     *     stmfd sp!, {r7, lr}
     *     bic   r0, r0, #0xff ; bic r0, r0, #0xf00   @ start rounded down to a page
     *     sub   r1, r1, r0                           @ length up to `end` (the kernel rounds it up to pages)
     *     mov   r2, #7                               @ PROT_READ | PROT_WRITE | PROT_EXEC
     *     mov   r7, #125                             @ __NR_mprotect
     *     svc   #0
     *     ldmfd sp!, {r7, pc}
     *
     * Exactly the 8 words (32 bytes) of the stock stub: 7 instructions plus the `.word 0xf0002` literal.
     * The real cache-flush syscall is dropped on purpose: qemu-user keeps translated code coherent by write-protecting
     * the pages it translated, and it ignores the syscall. r0 is left holding mprotect()'s result (0 on success).
     */
    val CACHEFLUSH_EXEC = intArrayOf(
        0xE92D4080.toInt(), 0xE3C000FF.toInt(), 0xE3C00C0F.toInt(), 0xE0411000.toInt(),
        0xE3A02007.toInt(), 0xE3A0707D.toInt(), 0xEF000000.toInt(), 0xE8BD8080.toInt()
    )
    private const val ARM_NR_CACHEFLUSH = 0x000F0002
    private const val ARM_SWI_0 = 0xEF000000.toInt()
    private const val ARM_NOP = 0xE1A00000.toInt()

    /**
     * What to write over the stock ARM `cacheflush` stub that starts at file offset [off] of [d], or null when the
     * bytes there are not that stub (or are already patched). The stub is
     *
     *     stmfd sp!, {r4, r7} ; ldr r7, =0xf0002 ; swi #0 ; ldmfd sp!, {r4, r7} ; movs r0, r0 ; bxpl lr ; b __set_syscall_errno
     *     .word 0xf0002
     *
     * (or a close variant) and its literal pool sits right behind it, so the region to overwrite is from [off] to the end of
     * that literal. It is only used when the `ldr r7` really loads that very literal and a `swi #0` follows, and when the
     * region is at least as long as [CACHEFLUSH_EXEC]; any padding left over becomes nops.
     */
    fun cacheflushExecBytes(d: ByteArray, off: Int): ByteArray? {
        if (off < 0 || off % 4 != 0 || off + 4 * 12 > d.size) return null
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        if (b.getInt(off) == CACHEFLUSH_EXEC[0] && b.getInt(off + 4) == CACHEFLUSH_EXEC[1]) return null // already patched
        var lit = -1
        for (i in 0 until 12) if (b.getInt(off + 4 * i) == ARM_NR_CACHEFLUSH) { lit = i; break }
        if (lit < CACHEFLUSH_EXEC.size - 1) return null
        var ldr = -1; var swi = -1
        for (i in 0 until lit) {
            val w = b.getInt(off + 4 * i)
            // ldr r7, [pc, #imm12]: pc reads as this instruction + 8
            if ((w and 0xfffff000.toInt()) == 0xE59F7000.toInt() && 4 * i + 8 + (w and 0xfff) == 4 * lit) ldr = i
            if (w == ARM_SWI_0) swi = i
        }
        if (ldr < 0 || swi < ldr) return null
        val out = ByteBuffer.allocate(4 * (lit + 1)).order(ByteOrder.LITTLE_ENDIAN)
        for (w in CACHEFLUSH_EXEC) out.putInt(w)
        while (out.hasRemaining()) out.putInt(ARM_NOP)
        return out.array()
    }

    /**
     * libaemushim's cacheflush() makes the page range executable before the real call, but only firmware with LD_PRELOAD
     * support in its linker (2.3+) ever loads that shim. Before that, Cupcake/Donut/Eclair/Froyo libpixelflinger still
     * assembles its scanline code into malloc()ed heap and calls cacheflush() on it, a real kernel runs it from there,
     * and qemu-user does not: SurfaceFlinger died with SIGSEGV at the first generated scanline (PC at the very start of
     * the "ARMAssembler: generated scanline_..." range, in an rw-p mapping), i.e. on the first menu, and took
     * system_server and zygote with it. Patches the libc [f] so that cacheflush() itself does the mprotect.
     * Returns 1 when patched, 0 when not applicable / already patched.
     */
    fun execCacheflush(f: File): Int {
        val d = runCatching { f.readBytes() }.getOrNull() ?: return 0
        val sym = symbolsIn(d, setOf("cacheflush"))?.get("cacheflush") ?: return 0
        if ((sym shr 40) and 1L == 1L) return 0 // Thumb: not the stock stub
        val off = (sym and 0xffffffffffL).toInt()
        val code = cacheflushExecBytes(d, off) ?: return 0
        if (!f.canWrite()) f.setWritable(true, true)
        RandomAccessFile(f, "rw").use { raf -> raf.seek(off.toLong()); raf.write(code) }
        return 1
    }

    /**
     * Modified for AEmulator Plus, 2026-11-12. An earlier build made 4.2 SurfaceFlinger's fake vsync thread run by turning
     * the "is this display allocated?" branch at the top of HWComposer::eventControl() into a nop
     * (`lsrs.w r2, r0, r1 ; tst r2, r3 ; beq return` -> `... ; nop`). That was a workaround for the missing hwcomposer
     * module; the engine now installs one (native/hwc1fb) and SurfaceFlinger's stock code runs unmodified. This undoes the
     * old patch in a tree that already carries it: the branch's original halfword is read from the same place in [stock],
     * the copy of libsurfaceflinger.so made before it was ever patched. Nothing is touched unless the live file has exactly
     * the patched shape and the stock file has a conditional branch at the same offset and identical bytes before it.
     * Returns 1 when undone, 0 when there was nothing to undo.
     */
    fun revertHwcEventControlPatch(f: File, stock: File): Int {
        val name = "_ZN7android10HWComposer12eventControlEiii"
        val d = runCatching { f.readBytes() }.getOrNull() ?: return 0
        val s = runCatching { stock.readBytes() }.getOrNull() ?: return 0
        if (s.size != d.size) return 0
        val v = symbolsIn(d, setOf(name))?.get(name) ?: return 0
        if ((v shr 40) and 1L != 1L) return 0                                   // Thumb code only
        val off = (v and 0xffffffffffL).toInt() and 1.inv()
        fun u16(b: ByteArray, o: Int) = (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8)
        var i = off
        while (i + 8 <= minOf(off + 96, d.size)) {
            // lsrs.w r2, r0, r1 (fa30 f201) ; tst r2, r3 (421a) ; nop (bf00): the patched shape
            if (u16(d, i) == 0xfa30 && u16(d, i + 2) == 0xf201 && u16(d, i + 4) == 0x421a && u16(d, i + 6) == 0xbf00) {
                if ((i until i + 6).any { d[it] != s[it] } || (u16(s, i + 6) and 0xff00) != 0xd000) return 0   // not our patch
                if (!f.canWrite()) f.setWritable(true, true)
                RandomAccessFile(f, "rw").use { raf -> raf.seek((i + 6).toLong()); raf.write(s, i + 6, 2) }
                return 1
            }
            i += 2
        }
        return 0
    }

    /** Сделать функции «return 0». Возвращает число изменённых (уже исправленные не считаются). */
    fun returnZero(f: File, names: Set<String>, includeSymtab: Boolean = false): Int =
        returnZeroMatching(f, includeSymtab) { it in names }

    /** [returnZero] for every function whose name satisfies [wanted]. */
    fun returnZeroMatching(f: File, includeSymtab: Boolean = false, wanted: (String) -> Boolean): Int =
        returnValueMatching(f, 0, includeSymtab, wanted)

    /** [returnZero] for the functions in [names], but they report [value] (0..255) instead of 0. */
    fun returnValue(f: File, names: Set<String>, value: Int, includeSymtab: Boolean = false): Int =
        returnValueMatching(f, value, includeSymtab) { it in names }

    private fun returnValueMatching(f: File, value: Int, includeSymtab: Boolean, wanted: (String) -> Boolean): Int {
        require(value in 0..255)
        val d = runCatching { f.readBytes() }.getOrNull() ?: return 0
        if (d.size < 52) return 0
        val is64 = d[4] == 2.toByte()
        val machine = (d[18].toInt() and 0xff) or ((d[19].toInt() and 0xff) shl 8)
        val syms = symbolsMatching(d, includeSymtab, wanted) ?: return 0
        var n = 0
        RandomAccessFile(f, "rw").use { raf ->
            for ((_, v) in syms) {
                val thumb = !is64 && ((v shr 40) and 1L == 1L)
                val off = v and 0xffffffffffL
                val want = when {
                    is64 && machine == EM_AARCH64 -> {
                        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                            .putInt(0xd2800000.toInt() or (value shl 5)) // mov x0, #value
                            .putInt(0xd65f03c0.toInt())                 // ret
                            .array()
                    }
                    thumb -> {
                        val thumbCode = THUMB_RET0 or value             // movs r0, #value ; bx lr
                        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(thumbCode).array()
                    }
                    else -> {
                        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                            .putInt(ARM_RET0 or value)
                            .putInt(ARM_BX_LR)
                            .array()
                    }
                }
                val have = ByteArray(want.size)
                raf.seek(off); raf.readFully(have)
                if (have.contentEquals(want)) continue
                raf.seek(off); raf.write(want)
                n++
            }
        }
        return n
    }

    private const val PT_LOAD = 1
    private const val PT_ARM_EXIDX = 0x70000001
    /** Strings of the statically linked DRVB client (libdrvb.a): its crash routine logs its own name before it kills the process. */
    private val DRVB_CLIENT_MARKS = listOf("drvb_crash_heap", "drvb_crack_heap")
    /** The crash routine is a small function; anything bigger around a trap is some other code and is left alone. */
    private const val DRVB_TRAP_FN_MAX = 0x100

    private fun containsAscii(d: ByteArray, s: String): Boolean {
        val n = s.length
        outer@ for (i in 0..d.size - n) {
            for (k in 0 until n) if (d[i + k] != s[k].code.toByte()) continue@outer
            return true
        }
        return false
    }

    /**
     * Added for AEmulator Plus, 2026-12-19. MediaTek's DRVB client is also linked statically (libdrvb.a) into stripped libraries
     * (libnativecheck-jni.so of Android 5/6 firmware: no .symtab, crash routine not exported), where [returnZeroMatching] by name
     * cannot reach it. Its crash routine ends in a deliberate trap: Thumb `str rN, [rN]` (rN is 0) then `udf #imm8`.
     *
     * A trap of that shape also appears in unrelated code (`__builtin_trap`, unreachable paths, often in the cold tail of a big function),
     * so a function is only stubbed when ALL of these hold; otherwise nothing is written:
     *  - the file carries the client's own strings ([DRVB_CLIENT_MARKS]), not just the word "drvb";
     *  - the unwind table (PT_ARM_EXIDX) names the function around the trap, and the function is at most [DRVB_TRAP_FN_MAX] bytes;
     *  - the trap is the last instruction of that function (only alignment padding follows it): the crash routine ends there.
     *
     * With [apply] false nothing is written and the number of functions that would change is returned, so the caller can back the
     * file up first. A function that already is `movs r0, #0 ; bx lr` is not counted. Returns 0 for anything but an ARM ELF32 file.
     */
    fun stubDrvbTraps(f: File, apply: Boolean = true): Int {
        val d = runCatching { f.readBytes() }.getOrNull() ?: return 0
        if (d.size < 52 || d[0] != 0x7f.toByte() || d[1] != 'E'.code.toByte() || d[4] != 1.toByte()) return 0
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        if (b.getShort(18).toInt() != EM_ARM) return 0
        if (DRVB_CLIENT_MARKS.none { containsAscii(d, it) }) return 0
        val phoff = b.getInt(28); val phentsize = b.getShort(42).toInt() and 0xffff; val phnum = b.getShort(44).toInt() and 0xffff
        if (phoff <= 0 || phentsize < 32 || phoff.toLong() + phnum.toLong() * phentsize > d.size) return 0
        class Seg(val off: Int, val va: Long, val size: Int, val flags: Int)
        val loads = ArrayList<Seg>()
        var exidx: Seg? = null
        for (i in 0 until phnum) {
            val ph = phoff + i * phentsize
            val type = b.getInt(ph)
            val seg = Seg(b.getInt(ph + 4), b.getInt(ph + 8).toLong() and 0xffffffffL, b.getInt(ph + 16), b.getInt(ph + 24))
            if (seg.off < 0 || seg.size < 0 || seg.off.toLong() + seg.size > d.size) continue
            if (type == PT_LOAD) loads.add(seg) else if (type == PT_ARM_EXIDX) exidx = seg
        }
        val ex = exidx ?: return 0
        // function starts from the unwind index: word 0 of every 8-byte entry is a prel31 offset from the entry itself
        val starts = ArrayList<Long>()
        for (o in 0 until ex.size / 8) {
            val rel = (b.getInt(ex.off + o * 8) shl 1) shr 1
            starts.add((ex.va + o * 8L + rel) and 0xffffffffL and 1L.inv())
        }
        starts.sort()
        if (starts.isEmpty()) return 0
        fun vaToOff(va: Long): Int? = loads.firstOrNull { va >= it.va && va + 4 <= it.va + it.size }?.let { (it.off + (va - it.va)).toInt() }
        val targets = java.util.TreeSet<Long>()
        for (seg in loads) {
            if ((seg.flags and 1) == 0) continue // PF_X
            var p = seg.off
            val end = seg.off + seg.size - 4
            while (p <= end) {
                val h = b.getShort(p).toInt() and 0xffff
                val n = b.getShort(p + 2).toInt() and 0xffff
                // str rN, [rN, #0]  (0110 0 00000 nnn ttt, n == t) then udf #imm8 (1101 1110 imm8)
                if ((h and 0xffc0) == 0x6000 && ((h shr 3) and 7) == (h and 7) && (n and 0xff00) == 0xde00) {
                    val va = seg.va + (p - seg.off)
                    val i = starts.binarySearch(va).let { if (it >= 0) it else -it - 2 }
                    if (i >= 0 && i + 1 < starts.size) {
                        val fn = starts[i]; val next = starts[i + 1]
                        val trapEnd = va + 4
                        // small function; the trap is its last instruction (what follows it up to the next function is padding only)
                        val off = vaToOff(trapEnd)
                        val onlyPadding = off != null && trapEnd <= next && next - trapEnd <= 4 &&
                            (0 until (next - trapEnd).toInt()).all { d[off + it] == 0.toByte() }
                        if (va < next && next - fn in 4..DRVB_TRAP_FN_MAX.toLong() && onlyPadding) targets.add(fn)
                    }
                }
                p += 2
            }
        }
        var changed = 0
        val stub = byteArrayOf(0x00, 0x20, 0x70, 0x47) // movs r0, #0 ; bx lr
        val raf = if (apply) RandomAccessFile(f, "rw") else null
        try {
            for (va in targets) {
                val off = vaToOff(va) ?: continue
                if (d.copyOfRange(off, off + 4).contentEquals(stub)) continue
                raf?.seek(off.toLong()); raf?.write(stub)
                changed++
            }
        } finally { raf?.close() }
        return changed
    }

    /**
     * Added for AEmulator Plus, 2026-12-20. Every 32-bit libmtk_drvb.so of a guest tree. Android 4-6 firmware keeps it in system/lib,
     * Android 7 in system/vendor/lib (reached as vendor/lib through the /vendor symlink); looking in one place only left the other
     * unpatched, and every MediaTek client then crashed itself on purpose. A symlinked file is not returned, and a library reached by two
     * paths is returned once (the first path, so a copy under system/ wins over the /vendor alias). lib64 is searched too (2026-12-20): the
     * answer routine written by [drvbAlwaysAnswer] has an A64 form for it.
     */
    fun findDrvbLibs(root: File): List<File> {
        val seen = HashSet<String>()
        val out = ArrayList<File>()
        // Modified for AEmulator Plus (2026-12-20): the 64-bit directories too. A 64-bit zygote / system_server (Meizu M6T, Android 7.0 MT6750)
        // loads system/vendor/lib64/libmtk_drvb.so through libaed; left unpatched, its check failed and system_server jumped to 0xddeeaadd (SIGBUS).
        for (dir in listOf("system/lib", "system/vendor/lib", "vendor/lib", "system/lib64", "system/vendor/lib64", "vendor/lib64")) {
            val f = File(root, "$dir/libmtk_drvb.so")
            if (!f.isFile || java.nio.file.Files.isSymbolicLink(f.toPath())) continue
            val key = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)
            if (seen.add(key)) out.add(f)
        }
        return out
    }

    /**
     * MediaTek libmtk_drvb.so: sec_drv_base_check(cmd, answer) signs the caller's 6-word [answer], and the caller verifies it.
     * Its entry is replaced by the success path alone: mtk_drvb_respond_prepare(0, answer) unless already prepared, then
     * mtk_drvb_respond(answer). No check, no daemon, no /dev/devmap. Returns true when written, false when already there,
     * null when the library does not have the three functions as ARM code.
     */
    fun drvbAlwaysAnswer(f: File): Boolean? {
        val d = runCatching { f.readBytes() }.getOrNull() ?: return null
        // Added for AEmulator Plus (2026-12-20): an AArch64 library gets the same routine in A64 code (see [drvbAlwaysAnswerAarch64]).
        // Without it a 64-bit system_server (Meizu M6T, Android 7.0, MT6750) got an unsigned answer, the client linked into
        // lib64/libnativecheck-jni.so rejected it and stored through a null pointer on purpose (SIGSEGV addr 0, then zygote exit 137).
        if (d.size >= 64 && d[0] == 0x7f.toByte() && d[1] == 'E'.code.toByte() && d[4] == 2.toByte() &&
            ((d[18].toInt() and 0xff) or ((d[19].toInt() and 0xff) shl 8)) == EM_AARCH64) return drvbAlwaysAnswerAarch64(f, d)
        // 32-bit ARM otherwise: the routine below is ARM/Thumb code, and a 64-bit ELF has no Thumb bit to tell the two apart
        if (d.size < 52 || d[0] != 0x7f.toByte() || d[1] != 'E'.code.toByte() || d[4] != 1.toByte()) return null
        if ((d[18].toInt() and 0xff) or ((d[19].toInt() and 0xff) shl 8) != EM_ARM) return null
        val names = setOf("sec_drv_base_check", "mtk_drvb_respond_prepare", "mtk_drvb_respond")
        val syms = symbolsIn(d, names) ?: return null
        if (syms.size != names.size) return null
        // all three in the same instruction set (bit 40 of a symbol is its Thumb bit); a mix is not something this knows how to write
        val thumb = syms.values.map { (it shr 40) != 0L }
        if (thumb.all { it }) return drvbAlwaysAnswerThumb(f, d, syms)
        if (thumb.any { it }) return null
        val at = syms.getValue("sec_drv_base_check").toInt()
        fun branch(op: Int, index: Int, to: String) =
            op or (((syms.getValue(to).toInt() - (at + index * 4 + 8)) shr 2) and 0x00ffffff)
        val code = intArrayOf(
            0xe92d4010.toInt(), // push {r4, lr}
            0xe1a04001.toInt(), // mov r4, r1
            0xe5912014.toInt(), // ldr r2, [r1, #20]
            0xe3003043.toInt(), // movw r3, #0x0043
            0xe3453423.toInt(), // movt r3, #0x5423
            0xe1120003.toInt(), // tst r2, r3
            0x03a00000,         // moveq r0, #0
            branch(0x0b000000, 7, "mtk_drvb_respond_prepare"), // bleq
            0xe1a00004.toInt(), // mov r0, r4
            0xe8bd4010.toInt(), // pop {r4, lr}
            branch(0xea000000.toInt(), 10, "mtk_drvb_respond"), // b
        )
        if (at + code.size * 4 > d.size) return null
        val want = ByteBuffer.allocate(code.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply { code.forEach { putInt(it) } }.array()
        if (d.copyOfRange(at, at + want.size).contentEquals(want)) return false
        RandomAccessFile(f, "rw").use { raf -> raf.seek(at.toLong()); raf.write(want) }
        return true
    }

    /** File offset and size of every named STT_FUNC of an ELF64 AArch64 file (.dynsym, and .symtab when [includeSymtab]); null when unreadable. */
    private fun elf64FuncExtents(d: ByteArray, includeSymtab: Boolean, wanted: (String) -> Boolean): Map<String, Pair<Int, Int>>? {
        if (d.size < 64 || d[0] != 0x7f.toByte() || d[1] != 'E'.code.toByte() || d[4] != 2.toByte()) return null
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        if ((b.getShort(18).toInt() and 0xffff) != EM_AARCH64) return null
        val shoff = b.getLong(40); val shentsize = b.getShort(58).toInt() and 0xffff; val shnum = b.getShort(60).toInt() and 0xffff
        if (shoff <= 0 || shentsize < 64 || shoff + shnum.toLong() * shentsize > d.size) return null
        val loads = elf64Loads(d, b)
        val out = HashMap<String, Pair<Int, Int>>()
        for (i in 0 until shnum) {
            val sh = (shoff + i.toLong() * shentsize).toInt()
            val shType = b.getInt(sh + 4)
            if (shType != 11 && !(includeSymtab && shType == 2)) continue
            val symOff = b.getLong(sh + 24); val symSize = b.getLong(sh + 32); val link = b.getInt(sh + 40)
            if (link <= 0 || link >= shnum || symOff < 0 || symOff + symSize > d.size) continue
            val strSh = (shoff + link.toLong() * shentsize).toInt()
            val strOff = b.getLong(strSh + 24); val strSize = b.getLong(strSh + 32)
            if (strOff < 0 || strOff + strSize > d.size) continue
            var o = symOff
            while (o + 24 <= symOff + symSize) {
                val nameOff = b.getInt(o.toInt()).toLong() and 0xffffffffL
                val stInfo = d[(o + 4).toInt()].toInt() and 0xff
                val shndx = b.getShort((o + 6).toInt()).toInt() and 0xffff
                val stVal = b.getLong((o + 8).toInt()); val stSize = b.getLong((o + 16).toInt())
                if ((stInfo and 0xf) == 2 && shndx != 0 && stVal != 0L && nameOff < strSize) {
                    var e = (strOff + nameOff).toInt(); val s0 = e
                    val strEnd = (strOff + strSize).toInt()
                    while (e < strEnd && d[e] != 0.toByte()) e++
                    val name = String(d, s0, e - s0, Charsets.US_ASCII)
                    if (wanted(name)) loads.firstOrNull { stVal >= it.va && stVal + 4 <= it.va + it.size }?.let { ld ->
                        out[name] = (ld.off + (stVal - ld.va)).toInt() to stSize.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                    }
                }
                o += 24
            }
        }
        return out
    }

    /**
     * Added for AEmulator Plus, 2026-12-20. [drvbAlwaysAnswer] for an AArch64 libmtk_drvb.so (64-bit MediaTek firmware: Meizu M6T, Android 7.0).
     * The same entry as the ARM and Thumb ones, in A64 code (x1 is the caller's answer, the other arguments are as the 32-bit routine has them):
     *
     *   stp x29, x30, [sp, #-32]! ; str x19, [sp, #16] ; mov x29, sp ; mov x19, x1
     *   ldr w2, [x1, #20] ; mov w3, #0x43 ; movk w3, #0x5423, lsl #16 ; tst w2, w3
     *   b.ne skip ; mov w0, #0 ; bl mtk_drvb_respond_prepare
     *   skip: mov x0, x19 ; ldr x19, [sp, #16] ; ldp x29, x30, [sp], #32 ; b mtk_drvb_respond
     *
     * 60 bytes at the entry of sec_drv_base_check. Written only when the function is at least that long and the other two functions are
     * not inside the bytes it replaces. Assumes the answer is an array of 32-bit words in the 64-bit build too (as in the 32-bit one).
     */
    private fun drvbAlwaysAnswerAarch64(f: File, d: ByteArray): Boolean? {
        val names = setOf("sec_drv_base_check", "mtk_drvb_respond_prepare", "mtk_drvb_respond")
        val fn = elf64FuncExtents(d, includeSymtab = true) { it in names } ?: return null
        if (fn.size != names.size) return null
        val at = fn.getValue("sec_drv_base_check").first; val atSize = fn.getValue("sec_drv_base_check").second
        val prep = fn.getValue("mtk_drvb_respond_prepare").first; val resp = fn.getValue("mtk_drvb_respond").first
        val len = 60
        if (at < 0 || at % 4 != 0 || at + len > d.size || atSize < len) return null
        if (prep in at until at + len || resp in at until at + len) return null
        fun branch(op: Int, from: Int, to: Int): Int? {
            val words = (to - from) / 4
            if ((to - from) % 4 != 0 || words < -(1 shl 25) || words >= (1 shl 25)) return null
            return op or (words and 0x03ffffff)
        }
        val bl = branch(0x94000000.toInt(), at + 10 * 4, prep) ?: return null
        val tail = branch(0x14000000, at + 14 * 4, resp) ?: return null
        val code = intArrayOf(
            0xa9be7bfd.toInt(), // stp x29, x30, [sp, #-32]!
            0xf9000bf3.toInt(), // str x19, [sp, #16]
            0x910003fd.toInt(), // mov x29, sp
            0xaa0103f3.toInt(), // mov x19, x1
            0xb9401422.toInt(), // ldr w2, [x1, #20]
            0x52800863,         // mov w3, #0x43
            0x72aa8463,         // movk w3, #0x5423, lsl #16
            0x6a03005f,         // tst w2, w3
            0x54000061,         // b.ne skip (3 instructions on)
            0x52800000,         // mov w0, #0
            bl,                 // bl mtk_drvb_respond_prepare
            0xaa1303e0.toInt(), // skip: mov x0, x19
            0xf9400bf3.toInt(), // ldr x19, [sp, #16]
            0xa8c27bfd.toInt(), // ldp x29, x30, [sp], #32
            tail,               // b mtk_drvb_respond
        )
        val want = ByteBuffer.allocate(len).order(ByteOrder.LITTLE_ENDIAN).apply { code.forEach { putInt(it) } }.array()
        if (d.copyOfRange(at, at + len).contentEquals(want)) return false
        RandomAccessFile(f, "rw").use { raf -> raf.seek(at.toLong()); raf.write(want) }
        return true
    }

    /**
     * DIAGNOSTIC, added for AEmulator Plus 2026-12-20 together with the AArch64 answer routine; REMOVE once the 64-bit zygote crash is
     * confirmed fixed. Describes an AArch64 library for the log: its functions with "drvb", "check" or "JNI" in the name (offset, size)
     * and the instruction words around [faultVa] (the first fault system_server took: libnativecheck-jni.so +0x12f4, null store), so the
     * next report says what the trap really is without the firmware at hand.
     */
    fun diagAarch64(f: File, faultVa: Long): List<String> {
        val d = runCatching { f.readBytes() }.getOrNull() ?: return listOf("${f.name}: unreadable")
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        if (d.size < 64 || d[0] != 0x7f.toByte() || d[4] != 2.toByte() || (b.getShort(18).toInt() and 0xffff) != EM_AARCH64)
            return listOf("${f.name}: not an AArch64 ELF (${d.size} bytes)")
        val out = ArrayList<String>()
        val fns = elf64FuncExtents(d, includeSymtab = true) { n ->
            n.contains("drvb", true) || n.contains("check", true) || n.contains("JNI") || n.contains("crash", true)
        }.orEmpty()
        out.add("${f.name}: ${d.size} bytes, ${fns.size} matching function(s)")
        fns.entries.sortedBy { it.value.first }.take(40).forEach { out.add("  fn ${it.key} @0x${Integer.toHexString(it.value.first)} size ${it.value.second}") }
        val ld = elf64Loads(d, b).firstOrNull { faultVa >= it.va && faultVa < it.va + it.size }
        if (ld == null) { out.add("  fault va 0x${java.lang.Long.toHexString(faultVa)}: in no segment"); return out }
        val at = (ld.off + (faultVa - ld.va)).toInt() and 3.inv()
        val from = maxOf(at - 0x30, ld.off.toInt() and 3.inv()); val to = minOf(at + 0x20, (ld.off + ld.size).toInt() - 4, d.size - 4)
        out.add("  code around va 0x${java.lang.Long.toHexString(faultVa)} (file offset 0x${Integer.toHexString(at)}):")
        var o = from
        while (o <= to) {
            out.add("    ${if (o == at) ">" else " "} +0x${Integer.toHexString(o - ld.off.toInt() + ld.va.toInt())}: ${"%08x".format(b.getInt(o))}")
            o += 4
        }
        return out
    }

    /** Thumb-2 `bl`/`b.w` (T1/T4 encoding, [op] = 0xD000 for bl, 0x9000 for b.w) from the code at [from] to [to]; both are file offsets of one segment. */
    internal fun thumbBranch(from: Int, to: Int, op: Int = 0xD000): ByteArray {
        val off = to - (from + 4)
        require(off % 2 == 0 && off >= -(1 shl 24) && off < (1 shl 24)) { "branch out of range" }
        val sgn = (off shr 24) and 1; val i1 = (off shr 23) and 1; val i2 = (off shr 22) and 1
        val j1 = (i1 xor sgn).inv() and 1; val j2 = (i2 xor sgn).inv() and 1
        val hw1 = 0xF000 or (sgn shl 10) or ((off shr 12) and 0x3ff)
        val hw2 = op or (j1 shl 13) or (j2 shl 11) or ((off shr 1) and 0x7ff)
        return ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putShort(hw1.toShort()).putShort(hw2.toShort()).array()
    }

    /**
     * Added for AEmulator Plus, 2026-12-19. The same entry as [drvbAlwaysAnswer] for a Thumb-2 libmtk_drvb.so (Android 5/6 firmware: the three
     * functions are Thumb code). Before this the library fell through to stubbing sec_drv_base_check as `movs r0, #0 ; bx lr`, which leaves the
     * caller's answer unsigned: libdrvb.a's drvb_fc_respond() then rejects it, drvb_f0() reports failure and MediaTek's own code gives up
     * (libmtksqlite3_android.so: "Could not register dialer search functions", SettingsProvider cannot open settings.db, system_server dies).
     *
     *   push {r4, lr} ; mov r4, r1 ; ldr r2, [r1, #20] ; movw r3, #0x0043 ; movt r3, #0x5423 ; tst r2, r3
     *   bne skip ; movs r0, #0 ; bl mtk_drvb_respond_prepare ; skip: mov r0, r4 ; bl mtk_drvb_respond ; pop {r4, pc}
     *
     * 32 bytes at the entry of sec_drv_base_check (132 bytes in the library this was written for, 0x1b30 of the MT6580 / Android 6 build).
     */
    private fun drvbAlwaysAnswerThumb(f: File, d: ByteArray, syms: Map<String, Long>): Boolean? {
        fun off(n: String) = (syms.getValue(n) and 0xffffffffffL).toInt()
        val at = off("sec_drv_base_check"); val prep = off("mtk_drvb_respond_prepare"); val resp = off("mtk_drvb_respond")
        val len = 32
        if (at < 0 || at + len > d.size) return null
        // never write over the two functions it calls
        if (prep in at until at + len || resp in at until at + len) return null
        val want = ByteBuffer.allocate(len).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0xb510.toShort())               // push {r4, lr}
            putShort(0x460c.toShort())               // mov r4, r1
            putShort(0x694a.toShort())               // ldr r2, [r1, #20]
            putShort(0xf240.toShort()); putShort(0x0343.toShort()) // movw r3, #0x0043
            putShort(0xf2c5.toShort()); putShort(0x4323.toShort()) // movt r3, #0x5423
            putShort(0x421a.toShort())               // tst r2, r3
            putShort(0xd102.toShort())               // bne skip
            putShort(0x2000.toShort())               // movs r0, #0
            put(thumbBranch(at + position(), prep))  // bl mtk_drvb_respond_prepare
            putShort(0x4620.toShort())               // skip: mov r0, r4
            put(thumbBranch(at + position(), resp))  // bl mtk_drvb_respond
            putShort(0xbd10.toShort())               // pop {r4, pc}
        }.array()
        if (d.copyOfRange(at, at + len).contentEquals(want)) return false
        RandomAccessFile(f, "rw").use { raf -> raf.seek(at.toLong()); raf.write(want) }
        return true
    }

    /** IPCThreadState::attemptIncStrongHandle(int32_t): the only place libbinder sends BC_ATTEMPT_ACQUIRE */
    const val ATTEMPT_ACQUIRE_FN = "_ZN7android14IPCThreadState22attemptIncStrongHandleEi"
    private const val BC_ATTEMPT_ACQUIRE = 0x4008630a               // _IOW('c', 10, struct {int, int}) of the 32-bit protocol
    private const val ARM_MVN_R0_37 = 0xE3E00025.toInt()             // mvn r0, #37  (r0 = -38 = INVALID_OPERATION)
    private const val THUMB_MOVS_R0_37 = 0x2025                      // movs r0, #37
    private const val THUMB_MVNS_R0_R0 = 0x43C0                      // mvns r0, r0
    private const val THUMB_BX_LR = 0x4770                           // bx lr
    private const val ATTEMPT_ACQUIRE_WINDOW = 0x300                 // the literal that holds the command sits behind the code (Thumb pools can be far)

    /** The bytes [attemptAcquireFails] writes at the entry of the function: `mvn r0,#37 ; bx lr` (8) or the Thumb form (6). */
    fun attemptAcquireBytes(thumb: Boolean): ByteArray {
        val b = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        if (thumb) b.putShort(THUMB_MOVS_R0_37.toShort()).putShort(THUMB_MVNS_R0_R0.toShort()).putShort(THUMB_BX_LR.toShort())
        else b.putInt(ARM_MVN_R0_37).putInt(ARM_BX_LR)
        return b.array().copyOf(if (thumb) 6 else 8)
    }

    /**
     * Added for AEmulator Plus, 2026-11-20. Android 1.x..4.x libbinder (inside libutils.so before Android 2.0/2.2) asks the driver for BC_ATTEMPT_ACQUIRE whenever a
     * weak reference to a REMOTE object is promoted (IPCThreadState::attemptIncStrongHandle, from BpBinder::onIncStrongAttempted),
     * and then waits for BR_ACQUIRE_RESULT. A kernel driver never supported the command (\"BC_ATTEMPT_ACQUIRE not supported\",
     * the ioctl fails with EINVAL) and AOSP later compiled the call out (HAS_BC_ATTEMPT_ACQUIRE 0, INVALID_OPERATION). The
     * stand's translator parses the write buffer, does not know the command, reports \"command buffer not parsed to the end ...
     * first word 0x4008630a\", throws the rest of the buffer away and goes on to read: the answer never comes and the calling
     * thread waits for it for ever (Samsung GT-I7500, Android 1.5: AudioFlinger's thread; setRouting from AudioService.<init>
     * then waits behind it and system_server's ServerThread never gets past it).
     *
     * The function now returns INVALID_OPERATION at its entry: the promotion fails, as it does on a device. Only a function
     * that really holds the command's constant is touched (a libbinder that already compiled the call out is left as it is),
     * and a function that is already patched is not written again. Returns the number of functions changed (0 or 1).
     */
    fun attemptAcquireFails(f: File): Int {
        val d = runCatching { f.readBytes() }.getOrNull() ?: return 0
        val sym = symbolsIn(d, setOf(ATTEMPT_ACQUIRE_FN))?.get(ATTEMPT_ACQUIRE_FN) ?: return 0
        val thumb = (sym shr 40) and 1L == 1L
        val off = (sym and 0xffffffffffL).toInt()
        val want = attemptAcquireBytes(thumb)
        if (off < 0 || off + want.size > d.size) return 0
        if (d.copyOfRange(off, off + want.size).contentEquals(want)) return 0
        val end = minOf(off + ATTEMPT_ACQUIRE_WINDOW, d.size - 4)
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        var holds = false
        var p = off
        while (p <= end) { if (b.getInt(p) == BC_ATTEMPT_ACQUIRE) { holds = true; break }; p += 2 }
        if (!holds) return 0
        RandomAccessFile(f, "rw").use { raf -> raf.seek(off.toLong()); raf.write(want) }
        return 1
    }

    /**
     * Added for AEmulator Plus, 2026-10-27. [returnZero] for the functions in [names] of an ELF32 file of either machine: ARM code
     * for an ARM file, `xor eax,eax ; ret` for an x86-32 file, 0 for anything else. Used for the glibc of a Google TV firmware
     * (ARM Berlin libc-2.12.2.so, x86 Revue libc-2.7.so). The other [returnZero] callers stay ARM-only on purpose.
     */
    fun returnZeroAnyArch(f: File, names: Set<String>, includeSymtab: Boolean = false): Int {
        val d = runCatching { f.readBytes() }.getOrNull() ?: return 0
        if (d.size < 52) return 0
        val machine = (d[18].toInt() and 0xff) or ((d[19].toInt() and 0xff) shl 8)
        if (machine == EM_ARM) return returnZero(f, names, includeSymtab)
        if (machine != EM_386) return 0
        val syms = elfSymbols(d, EM_386, includeSymtab) { it in names } ?: return 0
        val want = byteArrayOf(0x31, 0xC0.toByte(), 0xC3.toByte())   // xor eax, eax ; ret
        var n = 0
        RandomAccessFile(f, "rw").use { raf ->
            for ((_, v) in syms) {
                val off = v and 0xffffffffffL
                val have = ByteArray(want.size)
                raf.seek(off); raf.readFully(have)
                if (have.contentEquals(want)) continue
                raf.seek(off); raf.write(want)
                n++
            }
        }
        return n
    }

    /**
     * Thumb "mov r0, r5 ; pop {r2-r6, pc}" - the common exit of SurfaceTextureClient::unlockAndPost() in the 4.0 libgui:
     * r5 holds the queueBuffer() status. Replacing the mov with "movs r0, #0" makes the call always report success.
     */
    private val THUMB_MOV_R0_R5_POP = byteArrayOf(0x28, 0x46, 0x7c, 0xbd.toByte())
    private val THUMB_MOVS_R0_0 = byteArrayOf(0x00, 0x20)

    /**
     * ICS libgui: when SurfaceTexture::queueBuffer() refuses a buffer (EINVAL, "slot N is current!"),
     * Surface.unlockCanvasAndPost() turns that into an IllegalArgumentException. In an app it only kills the app,
     * but a window drawn on a system_server thread (an app-error dialog) makes the exception fatal to the whole
     * system process, so zygote exits and everything collapses. Report success instead: the frame is dropped.
     * Only an exact, single match inside the function is patched; anything else is left alone.
     * Returns 1 when patched, 0 when already patched / not applicable.
     */
    fun unlockAndPostNeverFails(f: File): Int {
        val name = "_ZN7android20SurfaceTextureClient13unlockAndPostEv"
        val d = runCatching { f.readBytes() }.getOrNull() ?: return 0
        val sym = symbolsIn(d, setOf(name))?.get(name) ?: return 0
        if ((sym shr 40) and 1L != 1L) return 0 // Thumb only
        val start = (sym and 0xffffffffffL).toInt()
        val size = symbolSize(d, name) ?: return 0
        if (size < 16 || start + size > d.size) return 0
        var hit = -1
        var i = start
        while (i + THUMB_MOV_R0_R5_POP.size <= start + size) {
            if (THUMB_MOV_R0_R5_POP.indices.all { d[i + it] == THUMB_MOV_R0_R5_POP[it] }) {
                if (hit >= 0) return 0 // ambiguous
                hit = i
            }
            i += 2
        }
        if (hit < 0) return 0
        RandomAccessFile(f, "rw").use { raf -> raf.seek(hit.toLong()); raf.write(THUMB_MOVS_R0_0) }
        return 1
    }

    private const val ARM_CMP_R0_0 = 0xE3500000.toInt() // cmp r0, #0
    private const val POLICY_CTOR_C1 = "_ZN7android18AudioPolicyServiceC1Ev"
    private const val POLICY_CTOR_C2 = "_ZN7android18AudioPolicyServiceC2Ev"
    private const val POLICY_FACTORY = "createAudioPolicyManager"

    /**
     * Samsung 2.x/3.x libaudioflinger: AudioPolicyService() reads ro.kernel.qemu and, when it is set, skips
     * createAudioPolicyManager() altogether ("emulator: generic policy" - a branch that was compiled out of this build).
     * mpPolicyManager stays NULL and the next statement, mpPolicyManager->setSystemProperty(), dereferences it:
     *
     *     bl   property_get            ; ro.kernel.qemu
     *     cmp  r0, #0
     *     beq  create                  ; not an emulator -> create the manager
     *     ...                          ; emulator: fall through with mpPolicyManager == NULL, crash in setSystemProperty
     *   create:
     *     add  r0, r4, #16
     *     bl   createAudioPolicyManager
     *
     * The emulator needs ro.kernel.qemu=1 for the mediaserver so that the audio HAL picks the emulator output, so the
     * property stays and the "beq" becomes an unconditional "b": the firmware's own policy library is always created.
     *
     * [words] are the ARM instructions of the constructor, the first one at virtual address [base]; [isFactory] tells
     * whether a call target is the PLT stub of createAudioPolicyManager. Returns the index of the "beq" to rewrite, or
     * null when there is no single, unambiguous match (also when it was rewritten before).
     */
    fun policyBranchIn(words: IntArray, base: Long, isFactory: (Long) -> Boolean): Int? {
        fun target(i: Int): Long {
            var off = words[i] and 0x00ffffff
            if (off and 0x00800000 != 0) off = off or 0xff000000.toInt()
            return base + 4L * i + 8 + off.toLong() * 4
        }
        var found: Int? = null
        for (i in words.indices) {
            if (words[i] ushr 24 != 0xEB) continue // bl, condition "always"
            if (!isFactory(target(i) and 0xffffffffL)) continue
            val callAt = base + 4L * i
            for (j in 1 until i) {
                if (words[j] ushr 24 != 0x0A) continue // beq
                if (words[j - 1] != ARM_CMP_R0_0) continue
                val to = target(j)
                if (to <= base + 4L * j || to < callAt - 8 || to > callAt) continue
                if (found != null && found != j) return null // ambiguous
                found = j
            }
        }
        return found
    }

    /** PLT stub address -> imported function name, for the old ARM linker layout (20-byte header, 12-byte stubs). */
    private fun pltStubs(d: ByteArray): Map<Long, String> {
        val out = HashMap<Long, String>()
        if (d.size < 52 || d[0] != 0x7f.toByte() || d[4] != 1.toByte()) return out
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        val shoff = b.getInt(32); val shentsize = b.getShort(46).toInt() and 0xffff; val shnum = b.getShort(48).toInt() and 0xffff
        if (shoff <= 0 || shoff + shnum * shentsize > d.size) return out
        fun rot(x: Int): Long {
            val imm = x and 0xff; val r = ((x shr 8) and 0xf) * 2
            return (Integer.rotateRight(imm, r).toLong()) and 0xffffffffL
        }
        for (i in 0 until shnum) {
            val sh = shoff + i * shentsize
            if (b.getInt(sh + 4) != 9) continue // SHT_REL
            val plt = b.getInt(sh + 28) // sh_info: the section the relocations belong to
            if (plt <= 0 || plt >= shnum) continue
            val ps = shoff + plt * shentsize
            val pType = b.getInt(ps + 4); val pFlags = b.getInt(ps + 8)
            if (pType != 1 || pFlags and 4 == 0) continue // PROGBITS, executable
            val pAddr = b.getInt(ps + 12).toLong() and 0xffffffffL; val pOff = b.getInt(ps + 16); val pSize = b.getInt(ps + 20)
            val dyn = shoff + b.getInt(sh + 24) * shentsize
            val symOff = b.getInt(dyn + 16)
            val strOff = b.getInt(shoff + b.getInt(dyn + 24) * shentsize + 16)
            val got = HashMap<Long, String>()
            val relOff = b.getInt(sh + 16); val relSize = b.getInt(sh + 20)
            var r = relOff
            while (r + 8 <= relOff + relSize && r + 8 <= d.size) {
                val info = b.getInt(r + 4)
                if ((info and 0xff) == 22) { // R_ARM_JUMP_SLOT
                    val nameOff = strOff + b.getInt(symOff + (info ushr 8) * 16)
                    var e = nameOff
                    while (e < d.size && d[e] != 0.toByte()) e++
                    got[b.getInt(r).toLong() and 0xffffffffL] = String(d, nameOff, e - nameOff, Charsets.US_ASCII)
                }
                r += 8
            }
            var p = 0
            while (p + 12 <= pSize && pOff + p + 12 <= d.size) {
                val w0 = b.getInt(pOff + p); val w1 = b.getInt(pOff + p + 4); val w2 = b.getInt(pOff + p + 8)
                // add ip, pc, #x ; add ip, ip, #y ; ldr pc, [ip, #z]!
                if ((w0 and 0xfffff000.toInt()) == 0xE28FC000.toInt() && (w1 and 0xfffff000.toInt()) == 0xE28CC000.toInt() &&
                    (w2 and 0xfffff000.toInt()) == 0xE5BCF000.toInt()) {
                    val slot = (pAddr + p + 8 + rot(w0 and 0xfff) + rot(w1 and 0xfff) + (w2 and 0xfff)) and 0xffffffffL
                    got[slot]?.let { out[pAddr + p] = it }
                }
                p += 4
            }
        }
        return out
    }

    /**
     * File offsets of the "beq" that [policyBranchIn] picks in the AudioPolicyService constructors of [d] (the firmware
     * has two complete copies, C1 and C2, at different addresses); empty when nothing matches.
     */
    fun policyBranchOffsets(d: ByteArray): List<Int> {
        val names = setOf(POLICY_CTOR_C1, POLICY_CTOR_C2)
        val syms = symbolsIn(d, names) ?: return emptyList()
        val stubs = pltStubs(d)
        if (stubs.values.none { it == POLICY_FACTORY }) return emptyList()
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        val phoff = b.getInt(28); val phentsize = b.getShort(42).toInt() and 0xffff; val phnum = b.getShort(44).toInt() and 0xffff
        val hits = HashSet<Int>()
        for ((name, v) in syms) {
            if ((v shr 40) and 1L == 1L) continue // the Samsung build is ARM, not Thumb
            val start = (v and 0xffffffffffL).toInt()
            val size = symbolSize(d, name) ?: continue
            if (size < 16 || start % 4 != 0 || start + size > d.size) continue
            var base = -1L
            for (p in 0 until phnum) {
                val ph = phoff + p * phentsize
                if (b.getInt(ph) != 1) continue
                val off = b.getInt(ph + 4).toLong() and 0xffffffffL
                val vaddr = b.getInt(ph + 8).toLong() and 0xffffffffL
                val filesz = b.getInt(ph + 16).toLong() and 0xffffffffL
                if (start >= off && start < off + filesz) base = vaddr + start - off
            }
            if (base < 0) continue
            val words = IntArray(size / 4) { b.getInt(start + it * 4) }
            val at = policyBranchIn(words, base) { t -> stubs[t] == POLICY_FACTORY } ?: continue
            hits.add(start + at * 4)
        }
        return hits.sorted()
    }

    /**
     * Makes AudioPolicyService() create the firmware's audio policy even when ro.kernel.qemu is set (see
     * [policyBranchIn]). Returns 1 when patched, 0 when already patched or not applicable. Only an exact match is touched.
     */
    fun policyManagerAlways(f: File): Int {
        val d = runCatching { f.readBytes() }.getOrNull() ?: return 0
        val at = policyBranchOffsets(d)
        if (at.isEmpty()) return 0
        RandomAccessFile(f, "rw").use { raf ->
            for (o in at) { raf.seek(o + 3L); raf.write(0xEA) } // beq -> b (top byte of the LE word)
        }
        return at.size
    }

    /** st_size of the dynamic function symbol [name], or null. */
    fun symbolSize(d: ByteArray, name: String): Int? {
        if (d.size < 52 || d[0] != 0x7f.toByte() || d[4] != 1.toByte()) return null
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        val shoff = b.getInt(32); val shentsize = b.getShort(46).toInt() and 0xffff; val shnum = b.getShort(48).toInt() and 0xffff
        if (shoff <= 0 || shoff + shnum * shentsize > d.size) return null
        for (i in 0 until shnum) {
            val sh = shoff + i * shentsize
            if (b.getInt(sh + 4) != 11) continue
            val symOff = b.getInt(sh + 16); val symSize = b.getInt(sh + 20); val link = b.getInt(sh + 24)
            val strOff = b.getInt(shoff + link * shentsize + 16)
            var s = symOff
            while (s + 16 <= symOff + symSize && s + 16 <= d.size) {
                val nameOff = b.getInt(s)
                var e = strOff + nameOff
                while (e < d.size && d[e] != 0.toByte()) e++
                if (String(d, strOff + nameOff, e - strOff - nameOff, Charsets.US_ASCII) == name) return b.getInt(s + 8)
                s += 16
            }
        }
        return null
    }

    /**
     * Thumb context of the crash in libsurfaceflinger.so (KitKat, Tegra/Tango build, SIGSEGV addr 0x68 at +0x1e77e):
     *
     *     blx  r1               ; 4788   (vtable call just before)
     *     ldr  r0, [r5, #8]     ; 68a8   optional HAL device pointer, NULL: "hwcomposer module not found"
     *     ldr  r3, [r0, #0x68]  ; 6e83   <- reads the hook from the NULL device
     *     cbz  r3, skip         ; b113
     *     mov  r1, r6 ; mov r2, r4 ; blx r3
     *
     * hwcomposer.* is parked on purpose (see TreeFixer.sanitize), so the device is always NULL here. The hook is
     * optional (guarded by cbz r3), so "ldr r3,[r0,#0x68]" becomes "movs r3,#0" and the call is skipped.
     */
    private val SF_HOOK_CONTEXT = byteArrayOf(
        0x88.toByte(), 0x47, 0xa8.toByte(), 0x68, 0x83.toByte(), 0x6e, 0x13, 0xb1.toByte(),
        0x31, 0x46, 0x22, 0x46, 0x98.toByte(), 0x47,
    )
    private const val SF_HOOK_LOAD_AT = 4 // index of "6e83" inside SF_HOOK_CONTEXT
    private val THUMB_MOVS_R3_0 = byteArrayOf(0x00, 0x23)

    /** File offsets of the "ldr r3,[r0,#0x68]" words [skipNullDeviceHook] rewrites; only a single, exact match counts. */
    fun skipNullDeviceHookOffsets(d: ByteArray): List<Int> {
        if (d.size < 52 || d[0] != 0x7f.toByte() || d[1] != 'E'.code.toByte() || d[4] != 1.toByte()) return emptyList()
        val hits = ArrayList<Int>()
        var i = 0
        val last = d.size - SF_HOOK_CONTEXT.size
        while (i <= last) {
            var ok = true
            for (k in SF_HOOK_CONTEXT.indices) if (d[i + k] != SF_HOOK_CONTEXT[k]) { ok = false; break }
            if (ok) hits.add(i + SF_HOOK_LOAD_AT)
            i += 2
        }
        return if (hits.size == 1) hits else emptyList()
    }

    /** libsurfaceflinger: do not call the optional hook of the missing HAL device. 1 when patched, 0 otherwise. */
    fun skipNullDeviceHook(f: File): Int {
        val d = runCatching { f.readBytes() }.getOrNull() ?: return 0
        val at = skipNullDeviceHookOffsets(d).firstOrNull() ?: return 0
        RandomAccessFile(f, "rw").use { raf -> raf.seek(at.toLong()); raf.write(THUMB_MOVS_R3_0) }
        return 1
    }

    private val THUMB_NOP2 = byteArrayOf(0x00, 0xbf.toByte(), 0x00, 0xbf.toByte()) // nop ; nop

    /**
     * Eclair/Froyo libsurfaceflinger: Layer::onDraw() paints a layer that has no texture yet (current buffer's texture
     * name == -1, i.e. nothing was ever queued) by calling LayerBase::clearWithOpenGL(clip), which disables blending and
     * fills the layer's region with 0,0,0,0, so on an RGB565 screen it is opaque black. The Nexus One Launcher's
     * AllApps3D RenderScript SurfaceView is such a layer (480x762, [0x0] buffer, setSurface w h 0x0): its GL context never
     * gets going, it stays visible without a single frame and blacks out everything below it except the status bar.
     * Returns the file offset of the 32-bit `bl clearWithOpenGL(Region)` inside Layer::onDraw, or null when the function,
     * the symbol or the single call is not there (anything else is left alone).
     */
    fun skipUndrawnLayerClearOffset(d: ByteArray): Int? {
        val onDraw = "_ZNK7android5Layer6onDrawERKNS_6RegionE"
        val clear = "_ZNK7android9LayerBase15clearWithOpenGLERKNS_6RegionE"
        val syms = symbolsIn(d, setOf(onDraw, clear)) ?: return null
        val a = syms[onDraw] ?: return null
        val c = syms[clear] ?: return null
        if ((a shr 40) and 1L != 1L || (c shr 40) and 1L != 1L) return null // Thumb only
        val start = (a and 0xffffffffffL).toInt()
        val target = (c and 0xffffffffffL).toInt()
        val size = symbolSize(d, onDraw) ?: return null
        if (size < 16 || start + size > d.size) return null
        fun u16(o: Int) = (d[o].toInt() and 0xff) or ((d[o + 1].toInt() and 0xff) shl 8)
        var hit = -1
        var i = start
        while (i + 4 <= start + size) {
            val h1 = u16(i); val h2 = u16(i + 2)
            if ((h1 and 0xf800) == 0xf000 && (h2 and 0xd000) == 0xd000) { // 32-bit bl
                val s = (h1 shr 10) and 1
                val i1 = ((h2 shr 13) and 1 xor s) xor 1
                val i2 = ((h2 shr 11) and 1 xor s) xor 1
                var off = (s shl 24) or (i1 shl 23) or (i2 shl 22) or ((h1 and 0x3ff) shl 12) or ((h2 and 0x7ff) shl 1)
                if (s == 1) off = off or (-1 shl 25)
                if (i + 4 + off == target) { if (hit >= 0) return null; hit = i } // ambiguous
                i += 4
            } else i += 2
        }
        return if (hit >= 0) hit else null
    }

    /** libsurfaceflinger (Eclair/Froyo): a layer that was never drawn into is skipped instead of cleared to black. 1 when patched. */
    fun skipUndrawnLayerClear(f: File): Int {
        val d = runCatching { f.readBytes() }.getOrNull() ?: return 0
        val at = skipUndrawnLayerClearOffset(d) ?: return 0
        if (!f.canWrite()) f.setWritable(true, true)
        RandomAccessFile(f, "rw").use { raf -> raf.seek(at.toLong()); raf.write(THUMB_NOP2) }
        return 1
    }

    /**
     * AArch64 BTI (branch target identification). A 64-bit library whose GNU property note asks for BTI is mapped PROT_BTI by
     * bionic's linker, and the host kernel then raises SIGILL (ILL_ILLOPC, PSTATE.BTYPE=01, i.e. "pst ...1400" in the crash
     * report) for an indirect branch (PLT: br x17) that lands on code with no landing pad. Some firmware libraries claim BTI
     * while their exported functions are hand-written / stubbed and start with a plain instruction (libntf.so: GetNtFeature is
     * "mov x0, #0 ; ret"): surfaceflinger and audioserver die at the first call into them.
     *
     * Clears the BTI bit of AARCH64_FEATURE_1_AND in such a library (only when some exported function really lacks a landing
     * pad; a correct BTI library is left alone). With [force] the bit is cleared whatever the exports look like: the stub
     * can be a function the dynamic symbol table does not list (libsurfaceflinger.so: a "mov x0, #-1 ; ret" target of its
     * own PLT, SIGILL at the first call). Returns 1 when the file was changed.
     */
    fun dropBtiIfBroken(f: File, force: Boolean = false, dryRun: Boolean = false): Int {
        val len = f.length()
        if (len < 64 || len > 256L shl 20) return 0
        var bitPos = -1L
        try {
            RandomAccessFile(f, "r").use { raf ->
                val h = ByteArray(64); raf.readFully(h)
                if (h[0] != 0x7f.toByte() || h[1] != 'E'.code.toByte() || h[4] != 2.toByte() || h[5] != 1.toByte()) return 0
                val hb = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
                if ((hb.getShort(18).toInt() and 0xffff) != 183) return 0            // EM_AARCH64
                val phoff = hb.getLong(32); val phentsize = hb.getShort(54).toInt() and 0xffff; val phnum = hb.getShort(56).toInt() and 0xffff
                if (phoff <= 0 || phentsize < 56 || phnum > 128 || phoff + phnum.toLong() * phentsize > len) return 0
                val ph = ByteArray(phnum * phentsize); raf.seek(phoff); raf.readFully(ph)
                val pb = ByteBuffer.wrap(ph).order(ByteOrder.LITTLE_ENDIAN)
                var noteOff = -1L; var noteSize = 0L
                for (i in 0 until phnum) if (pb.getInt(i * phentsize) == 0x6474e553) { noteOff = pb.getLong(i * phentsize + 8); noteSize = pb.getLong(i * phentsize + 32) }
                if (noteOff <= 0 || noteSize < 16 || noteSize > 4096 || noteOff + noteSize > len) return 0
                val nt = ByteArray(noteSize.toInt()); raf.seek(noteOff); raf.readFully(nt)
                val nb = ByteBuffer.wrap(nt).order(ByteOrder.LITTLE_ENDIAN)
                var o = 0; var found = -1L
                while (found < 0 && o + 12 <= nt.size) {
                    val namesz = nb.getInt(o); val descsz = nb.getInt(o + 4); val type = nb.getInt(o + 8)
                    if (namesz < 0 || descsz < 0) break
                    val desc = o + 12 + ((namesz + 3) and 3.inv())
                    if (type == 5 && namesz == 4 && nt[o + 12] == 'G'.code.toByte() && nt[o + 13] == 'N'.code.toByte()) { // NT_GNU_PROPERTY_TYPE_0
                        var q = desc
                        while (q + 8 <= desc + descsz && q + 8 <= nt.size) {
                            val prType = nb.getInt(q); val prSize = nb.getInt(q + 4)
                            if (prSize < 0) break
                            if (prType == 0xc0000000.toInt() && prSize >= 4 && q + 12 <= nt.size) {   // GNU_PROPERTY_AARCH64_FEATURE_1_AND
                                if ((nb.getInt(q + 8) and 1) != 0) found = noteOff + q + 8     // BTI
                                break
                            }
                            q += 8 + ((prSize + 7) and 7.inv())
                        }
                    }
                    o = desc + ((descsz + 7) and 7.inv())
                }
                if (found < 0) return 0
                bitPos = found
            }
        } catch (_: Exception) { return 0 }
        if (bitPos < 0) return 0
        val d = runCatching { f.readBytes() }.getOrNull() ?: return 0
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        val phoff = b.getLong(32); val phentsize = b.getShort(54).toInt() and 0xffff; val phnum = b.getShort(56).toInt() and 0xffff
        val shoff = b.getLong(40); val shentsize = b.getShort(58).toInt() and 0xffff; val shnum = b.getShort(60).toInt() and 0xffff
        val haveSections = shoff > 0 && shentsize >= 64 && shoff + shnum.toLong() * shentsize <= d.size
        if (!haveSections && !force) return 0
        class Load(val off: Long, val va: Long, val size: Long)
        val loads = (0 until phnum).map { phoff.toInt() + it * phentsize }.filter { b.getInt(it) == 1 }
            .map { Load(b.getLong(it + 8), b.getLong(it + 16), b.getLong(it + 32)) }
        fun fileOff(v: Long): Int? = loads.firstOrNull { v >= it.va && v < it.va + it.size }?.let { (v - it.va + it.off).toInt() }
        var broken = false
        for (i in 0 until (if (haveSections) shnum else 0)) {
            val sh = (shoff + i.toLong() * shentsize).toInt()
            if (b.getInt(sh + 4) != 11) continue                                       // SHT_DYNSYM
            val off = b.getLong(sh + 24); val size = b.getLong(sh + 32)
            if (off < 0 || off + size > d.size) return 0
            var o = off + 24
            while (o + 24 <= off + size) {
                val info = d[(o + 4).toInt()].toInt() and 0xf; val shndx = b.getShort((o + 6).toInt()).toInt() and 0xffff
                val value = b.getLong((o + 8).toInt())
                if (info == 2 && shndx != 0 && value != 0L) {                          // a defined STT_FUNC
                    val fo = fileOff(value)
                    if (fo != null && fo + 4 <= d.size) {
                        val ins = b.getInt(fo)
                        // bti / bti c / bti j / bti jc, paciasp, pacibsp (the last two are valid "bti c" landing pads)
                        val pad = (ins and 0xffffff3f.toInt()) == 0xd503241f.toInt() || ins == 0xd503233f.toInt() || ins == 0xd503237f.toInt()
                        if (!pad) { broken = true; break }
                    }
                }
                o += 24
            }
            break
        }
        if (!broken && !force) return 0
        if (dryRun) return 1                                                       // would change, nothing written
        if (!f.canWrite()) f.setWritable(true, true)
        RandomAccessFile(f, "rw").use { raf ->
            val cur = ByteArray(1); raf.seek(bitPos); raf.readFully(cur)
            cur[0] = (cur[0].toInt() and 1.inv()).toByte()
            raf.seek(bitPos); raf.write(cur)
        }
        return 1
    }

    private const val AARCH64_NOP = 0xd503201f.toInt()
    private const val AARCH64_MOV_W0_0 = 0x52800000
    private val HWC_MEMBER_RE = Regex("HWComposer\\d")
    private const val HWC_EVENT_CONTROL_OFF = 0x88
    private const val HWC_EVENT_CONTROL_WINDOW_BACK = 8
    private const val HWC_EVENT_CONTROL_WINDOW_FWD = 4
    private const val HWC_EVENT_CONTROL_BL_WINDOW = 4

    private fun isAarch64LdrXImm(w: Int) = (w and 0xffc00000.toInt()) == 0xf9400000.toInt()
    private fun isAarch64Blr(w: Int) = (w and 0xfffffc1f.toInt()) == 0xd63f0000.toInt()
    private fun isAarch64Bl(w: Int) = (w and 0xfc000000.toInt()) == 0x94000000.toInt()
    private fun isAarch64MovX0(w: Int, rm: Int) = w == (0xaa0003e0.toInt() or (rm shl 16))
    private fun isAarch64Branch(w: Int) = ((w ushr 26) and 7) == 5 && w != AARCH64_NOP
    private fun aarch64Imm12(w: Int) = (w ushr 10) and 0xfff

    private fun clobbersAarch64Gpr(w: Int, reg: Int): Boolean {
        if ((w and 0x0a000000) == 0x08000000) { // Load/Store group (ARMv8 C4.1)
            if ((w and 0x04000000) != 0) return false // V=1: SIMD/FP load/store
            if ((w and 0x3a000000) == 0x28000000) { // ldp / stp / ldnp / stnp
                return (w and 0x00400000) != 0 && ((w and 31) == reg || ((w ushr 10) and 31) == reg)
            }
            if ((w and 0x3a000000) == 0x38000000) { // ldr / str / ldur / stur / ldrsw...
                return ((w ushr 22) and 3) != 0 && (w and 31) == reg
            }
            return (w and 31) == reg
        }
        if ((w and 0x0e000000) == 0x0e000000) return false // SIMD/FP data processing
        return (w and 31) == reg
    }

    private class Elf64Load(val off: Long, val va: Long, val size: Long, val flags: Int)

    private fun elf64Loads(d: ByteArray, b: ByteBuffer): List<Elf64Load> {
        val phoff = b.getLong(32); val phentsize = b.getShort(54).toInt() and 0xffff; val phnum = b.getShort(56).toInt() and 0xffff
        if (phoff <= 0 || phentsize < 56 || phoff + phnum.toLong() * phentsize > d.size) return emptyList()
        val loads = ArrayList<Elf64Load>()
        for (i in 0 until phnum) {
            val ph = (phoff + i.toLong() * phentsize).toInt()
            if (b.getInt(ph) == 1) {
                val flags = b.getInt(ph + 4)
                val off = b.getLong(ph + 8)
                val va = b.getLong(ph + 16)
                val size = b.getLong(ph + 32)
                if (off >= 0 && size >= 8 && off + size <= d.size) loads.add(Elf64Load(off, va, size, flags))
            }
        }
        return loads
    }

    /** File-offset ranges `(start, end)` of defined ELF64 functions, split into matching [wanted] vs other symbols. */
    private fun elf64FuncRangesSplit(
        d: ByteArray,
        b: ByteBuffer,
        loads: List<Elf64Load>,
        wanted: (String) -> Boolean,
    ): Pair<List<Pair<Int, Int>>, List<Pair<Int, Int>>> {
        val shoff = b.getLong(40); val shentsize = b.getShort(58).toInt() and 0xffff; val shnum = b.getShort(60).toInt() and 0xffff
        if (shoff <= 0 || shentsize < 64 || shoff + shnum.toLong() * shentsize > d.size) return emptyList<Pair<Int, Int>>() to emptyList()
        val matched = ArrayList<Pair<Int, Int>>()
        val others = ArrayList<Pair<Int, Int>>()
        val seenMatched = HashSet<Pair<Int, Int>>()
        val seenOthers = HashSet<Pair<Int, Int>>()
        for (i in 0 until shnum) {
            val sh = (shoff + i.toLong() * shentsize).toInt()
            val shType = b.getInt(sh + 4)
            if (shType != 11 && shType != 2) continue
            val symOff = b.getLong(sh + 24); val symSize = b.getLong(sh + 32); val link = b.getInt(sh + 40)
            if (link <= 0 || link >= shnum || symOff < 0 || symOff + symSize > d.size) continue
            val strSh = (shoff + link.toLong() * shentsize).toInt()
            val strOff = b.getLong(strSh + 24); val strSize = b.getLong(strSh + 32)
            if (strOff < 0 || strOff + strSize > d.size) continue
            var o = symOff
            while (o + 24 <= symOff + symSize) {
                val nameOff = b.getInt(o.toInt()).toLong() and 0xffffffffL
                val stInfo = d[(o + 4).toInt()].toInt() and 0xff
                val shndx = b.getShort((o + 6).toInt()).toInt() and 0xffff
                val stVal = b.getLong((o + 8).toInt())
                val stSize = b.getLong((o + 16).toInt())
                if ((stInfo and 0xf) == 2 && shndx != 0 && stVal != 0L && stSize >= 8L && nameOff < strSize) {
                    var e = (strOff + nameOff).toInt(); val s0 = e
                    val strEnd = (strOff + strSize).toInt()
                    while (e < strEnd && d[e] != 0.toByte()) e++
                    val name = String(d, s0, e - s0, Charsets.US_ASCII)
                    loads.firstOrNull { stVal >= it.va && stVal + 8 <= it.va + it.size }?.let { ld ->
                        val start = (ld.off + (stVal - ld.va)).toInt()
                        val end = minOf(start.toLong() + stSize, ld.off + ld.size, d.size.toLong()).toInt()
                        if (start >= 0 && start % 4 == 0 && end - start >= 8) {
                            val r = start to end
                            if (wanted(name)) {
                                if (seenMatched.add(r)) matched.add(r)
                            } else {
                                if (seenOthers.add(r)) others.add(r)
                            }
                        }
                    }
                }
                o += 24
            }
        }
        return matched to others
    }

    /** Removes [exclude] half-open intervals from [base] intervals, keeping 4-byte-aligned pieces of at least 8 bytes. */
    private fun subtractCodeRanges(base: List<Pair<Int, Int>>, exclude: List<Pair<Int, Int>>): List<Pair<Int, Int>> {
        if (exclude.isEmpty()) return base
        val merged = ArrayList<Pair<Int, Int>>()
        for (r in exclude.sortedWith(compareBy<Pair<Int, Int>>({ it.first }, { it.second }))) {
            val s = r.first and 3.inv()
            val e = (r.second + 3) and 3.inv()
            if (e <= s) continue
            if (merged.isEmpty() || s > merged.last().second) merged.add(s to e)
            else if (e > merged.last().second) merged[merged.lastIndex] = merged.last().first to e
        }
        val out = ArrayList<Pair<Int, Int>>()
        for ((bs, be) in base) {
            var cur = bs
            for ((es, ee) in merged) {
                if (ee <= cur) continue
                if (es >= be) break
                if (es > cur && es - cur >= 8) out.add(cur to es)
                cur = maxOf(cur, ee)
                if (cur >= be) break
            }
            if (cur < be && be - cur >= 8) out.add(cur to be)
        }
        return out
    }

    /**
     * Added for AEmulator Plus, 2026-12-09. Samsung's 64-bit Nougat SurfaceFlinger (SM-G930U, msm8996, API 24)
     * forwards dynamic display-resolution changes (e.g. WQHD 1440x2560 -> FHD 1080x1920 at WindowManager startup)
     * through a custom event (event=10, enabled=(h << 15) | (w << 1) | 1) in HWComposer::eventControl(). Unlike the
     * stock EVENT_VSYNC path, that branch locks mEventControlLock and dereferences this->mHwc->eventControl without
     * checking mHwc != NULL:
     *
     *     bl   pthread_mutex_lock@plt   ; &this->mEventControlLock
     *     ldr  x0, [x19, #0x18]         ; x0 = this->mHwc (NULL when hwcomposer.* is parked)
     *     mov  w1, w21 ; mov w2, w23 ; mov w3, w20
     *     ldr  x8, [x0, #0x88]          ; <- SIGSEGV at addr 0x88 (offsetof(hwc_composer_device_1_t, eventControl))
     *     blr  x8
     *
     * When no 64-bit hwcomposer module is present in the tree, mHwc is always NULL; replacing `ldr xT, [xR, #0x88]`
     * with `nop` and the matching `blr xT` with `mov w0, #0` (NO_ERROR) skips the call while letting the epilogue
     * unlock mEventControlLock and return cleanly.
     *
     * In Android 6.0+/7.0 `libsurfaceflinger.so` is built with `-fvisibility=hidden` and stripped of `.symtab`, so
     * `HWComposer::eventControl` is absent from `.dynsym`. Executable `PT_LOAD` (`PF_X`) segments are therefore
     * scanned as well (minus any exported/named non-HWComposer symbols), requiring the 4-argument C HAL call shape
     * (`bl` + `x0 = mHwc` + `w1, w2, w3` written before `blr`) in unnamed regions so `ANativeWindow::perform` (also
     * at `+0x88` on LP64) in other classes is untouched.
     * Returns the `(ldrFileOffset, blrFileOffset)` pairs to patch; empty when not applicable or already patched.
     */
    fun skipNullHwcEventControl64Offsets(d: ByteArray): List<Pair<Int, Int>> {
        if (d.size < 64 || d[0] != 0x7f.toByte() || d[1] != 'E'.code.toByte() || d[2] != 'L'.code.toByte() ||
            d[3] != 'F'.code.toByte() || d[4] != 2.toByte() || d[5] != 1.toByte()) return emptyList()
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        if ((b.getShort(18).toInt() and 0xffff) != EM_AARCH64) return emptyList()
        val loads = elf64Loads(d, b)
        val execRanges = loads.filter { (it.flags and 1) != 0 }.mapNotNull { ld ->
            val start = ((ld.off + 3) and 3L.inv()).toInt()
            val end = (minOf(ld.off + ld.size, d.size.toLong()) and 3L.inv()).toInt()
            if (end - start >= 8) start to end else null
        }
        if (execRanges.isEmpty()) return emptyList()
        val (hwcRanges, otherSymRanges) = elf64FuncRangesSplit(d, b, loads) { HWC_MEMBER_RE.containsMatchIn(it) }
        val unnamedExecRanges = subtractCodeRanges(execRanges, hwcRanges + otherSymRanges)
        val out = ArrayList<Pair<Int, Int>>()
        val seen = HashSet<Int>()

        fun scanRange(start: Int, end: Int, strict: Boolean) {
            val count = (end - start) / 4
            fun w(i: Int) = b.getInt(start + i * 4)
            for (i in 1 until count - 1) {
                val loadFn = w(i)
                if (!isAarch64LdrXImm(loadFn) || aarch64Imm12(loadFn) != HWC_EVENT_CONTROL_OFF / 8) continue
                val fnReg = loadFn and 31
                val hwcReg = (loadFn ushr 5) and 31
                if (fnReg !in 4..30 || hwcReg == 31) continue
                var ldrIdx = -1
                var j = i - 1
                val jMin = maxOf(0, i - HWC_EVENT_CONTROL_WINDOW_BACK)
                while (j >= jMin) {
                    val p = w(j)
                    if (isAarch64LdrXImm(p) && (p and 31) == hwcReg && ((p ushr 5) and 31) != 31) {
                        val off = aarch64Imm12(p) * 8
                        if (off == 0x18 || off == 0x10) ldrIdx = j
                        break
                    }
                    if (isAarch64Branch(p) || clobbersAarch64Gpr(p, hwcReg)) break
                    j--
                }
                if (ldrIdx < 0) continue
                val kMax = minOf(count - 1, i + HWC_EVENT_CONTROL_WINDOW_FWD)
                var blrIdx = -1
                for (k in i + 1..kMax) {
                    val q = w(k)
                    if (isAarch64Blr(q) && ((q ushr 5) and 31) == fnReg) { blrIdx = k; break }
                    if (isAarch64Branch(q) || clobbersAarch64Gpr(q, fnReg)) break
                }
                if (blrIdx < 0) continue
                var x0IsHwc = (hwcReg == 0)
                for (k in ldrIdx + 1 until blrIdx) {
                    val ins = w(k)
                    if (isAarch64MovX0(ins, hwcReg)) x0IsHwc = true
                    else if (clobbersAarch64Gpr(ins, 0)) x0IsHwc = false
                }
                if (!x0IsHwc) continue
                if (strict) {
                    var blIdx = -1
                    var m = ldrIdx - 1
                    val mMin = maxOf(0, i - HWC_EVENT_CONTROL_WINDOW_BACK - HWC_EVENT_CONTROL_BL_WINDOW)
                    while (m >= mMin) {
                        val ins = w(m)
                        if (isAarch64Bl(ins)) { blIdx = m; break }
                        if (isAarch64Branch(ins)) break
                        m--
                    }
                    if (blIdx < 0) continue
                    var wroteMask = 0
                    for (k in blIdx + 1 until blrIdx) {
                        val ins = w(k)
                        if (clobbersAarch64Gpr(ins, 1)) wroteMask = wroteMask or 1
                        if (clobbersAarch64Gpr(ins, 2)) wroteMask = wroteMask or 2
                        if (clobbersAarch64Gpr(ins, 3)) wroteMask = wroteMask or 4
                    }
                    if (wroteMask != 7) continue
                }
                val ldrOff = start + i * 4
                val blrOff = start + blrIdx * 4
                if (seen.add(ldrOff)) out.add(ldrOff to blrOff)
            }
        }

        for ((start, end) in hwcRanges) scanRange(start, end, strict = false)
        for ((start, end) in unnamedExecRanges) scanRange(start, end, strict = true)
        out.sortBy { it.first }
        return out
    }

    /** 64-bit libsurfaceflinger: skip unguarded `mHwc->eventControl()` calls when no hwcomposer HAL exists. Returns sites patched. */
    fun skipNullHwcEventControl64(f: File, dryRun: Boolean = false): Int {
        if (f.length() < 64 || f.length() > 64L shl 20) return 0
        val d = runCatching { f.readBytes() }.getOrNull() ?: return 0
        val hits = skipNullHwcEventControl64Offsets(d)
        if (hits.isEmpty()) return 0
        if (dryRun) return hits.size
        if (!f.canWrite()) f.setWritable(true, true)
        val nop = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(AARCH64_NOP).array()
        val mov0 = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(AARCH64_MOV_W0_0).array()
        RandomAccessFile(f, "rw").use { raf ->
            for ((ldrOff, blrOff) in hits) {
                raf.seek(ldrOff.toLong()); raf.write(nop)
                raf.seek(blrOff.toLong()); raf.write(mov0)
            }
        }
        return hits.size
    }
}
