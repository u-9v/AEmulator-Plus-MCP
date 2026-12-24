package app.aemu.core

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * What a thread of a hung guest program waits on, read from the host side (the guest has no debuggerd): the futex word, where it
 * lives, its first 16 bytes (a bionic mutex keeps its owner's tid there) and the code addresses found on the thread's stack.
 * The stack is scanned, not unwound, so some of the addresses may be left over from earlier calls.
 */
internal object FutexProbe {
    class Mapping(val start: Long, val end: Long, val exec: Boolean, val offset: Long, val name: String)

    fun parseMaps(lines: List<String>): List<Mapping> = lines.mapNotNull { line ->
        val f = line.trim().split(Regex("\\s+"), limit = 6)
        if (f.size < 5) return@mapNotNull null
        val start = f[0].substringBefore('-').toLongOrNull(16) ?: return@mapNotNull null
        val end = f[0].substringAfter('-').toLongOrNull(16) ?: return@mapNotNull null
        Mapping(start, end, 'x' in f[1], f[2].toLongOrNull(16) ?: 0L, f.getOrElse(5) { "[anon]" })
    }

    /** "libc.so+0x23a6c" (the offset in the file), or null if the address is not mapped */
    fun locate(maps: List<Mapping>, address: Long): String? {
        val m = maps.firstOrNull { address >= it.start && address < it.end } ?: return null
        return "${m.name.substringAfterLast('/')}+0x${(address - m.start + m.offset).toString(16)}"
    }

    /** the fields of /proc/<pid>/task/<tid>/syscall for a futex wait: futex address and stack pointer */
    fun futexWait(syscallLine: String, futexNr: Int = 98): Pair<Long, Long>? {
        val f = syscallLine.trim().split(' ')
        if (f.size < 9 || f[0] != futexNr.toString()) return null
        fun hex(s: String) = s.removePrefix("0x").toLongOrNull(16)
        return (hex(f[1]) ?: return null) to (hex(f[7]) ?: return null)
    }

    fun describe(pid: Int, tid: String): String {
        val task = File("/proc/$pid/task/$tid")
        val (futex, sp) = runCatching { futexWait(File(task, "syscall").readText()) }.getOrNull() ?: return ""
        return runCatching {
            val maps = parseMaps(File("/proc/$pid/maps").readLines())
            RandomAccessFile("/proc/$pid/mem", "r").use { mem ->
                fun read(at: Long, n: Int) = ByteArray(n).also { mem.seek(at); mem.readFully(it) }
                val word = read(futex, 16).joinToString("") { "%02x".format(it) }
                val room = maps.firstOrNull { sp >= it.start && sp < it.end }?.let { it.end - sp } ?: 0L
                val stack = ByteBuffer.wrap(read(sp, minOf(room, 4096L).toInt() and -8)).order(ByteOrder.LITTLE_ENDIAN)
                val code = ArrayList<String>()
                while (stack.remaining() >= 8 && code.size < 24) {
                    val a = stack.long
                    if (maps.any { it.exec && a >= it.start && a < it.end }) locate(maps, a)?.let { code += it }
                }
                "      futex 0x${futex.toString(16)} (${locate(maps, futex) ?: "?"}) = $word\n" +
                    "      stack: ${code.joinToString(" ")}\n"
            }
        }.getOrElse { "      futex 0x${futex.toString(16)}: not readable (${it.message})\n" }
    }
}
