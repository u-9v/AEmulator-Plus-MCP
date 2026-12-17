/* AEmulator Plus addition. GPL-3.0; see LICENSE. */
package app.aemu.core

/**
 * Asks a recovery binary which keys open its menu by running its own input thread in a small Thumb emulator: events are
 * handed to it in place of the event reader and every key code, alone and with any other held, is tried. The combination
 * is right when a global flag turns on with one press and off with the next (`show_text = !show_text`). Calls made by
 * that thread are not executed. Nothing is assumed about the key codes, so vendor keys are found too.
 *
 * Covers 32-bit ARM executables whose input thread is Thumb-1 code with the test inline (the early AOSP ui.c and vendor
 * builds of it). Anything else returns an empty list, and the caller keeps its usual combination.
 */
object RecoveryKeys {
    /** [held] is kept down (if any) while [key] is pressed. */
    data class Combo(val held: Int?, val key: Int)

    fun analyse(elf: ByteArray): List<Combo> = try {
        val m = Machine.load(elf)
        m?.inputThreads()?.asSequence()?.map { search(m, it) }?.firstOrNull { it.isNotEmpty() } ?: emptyList()
    } catch (_: RuntimeException) {      // a damaged or unexpected file
        emptyList()
    }

    private fun search(m: Machine, f: Int): List<Combo> {
        // a function that does not read an event for a plain press is not the input thread: skip it quickly
        if (m.run(f, listOf(30 to 1)) == null) return emptyList()
        val out = ArrayList<Combo>()
        for (held in heldCandidates(m, f)) for (key in 1..KEY_LAST) {
            if (held == key) continue
            val lead = if (held == 0) emptyList() else listOf(held to 1)
            val after = m.run(f, lead + listOf(key to 1, key to 0, key to 1, key to 0, key to 1)) ?: continue
            val before = lead.size
            // on after the first press (and not before it), off after the second, on after the third. A key queue's
            // length is 1 after the first press too, but never returns to it.
            if (after[before].any {
                    it !in after.getOrElse(before - 1) { emptySet() } && it !in after[before + 2] && it in after[before + 4]
                })
                out.add(Combo(held.takeIf { it != 0 }, key))
            // too many answers means the oracle matched something that is not the menu test
            if (out.size > 64) return emptyList()
        }
        return out
    }

    /**
     * The held keys worth trying: those whose state the thread looks up while some key is pressed. That leaves a few
     * thousand runs instead of a quarter of a million. All of them when its table of held keys cannot be told apart.
     */
    private fun heldCandidates(m: Machine, f: Int): List<Int> {
        fun written(key: Int): Set<Int> {
            val to = HashSet<Int>()
            m.byteStores = to
            m.run(f, listOf(key to 1))
            m.byteStores = null
            return to
        }
        // the table is where pressing 30 and 31 writes two neighbouring bytes
        val next = written(31)
        val table = written(30).filter { it + 1 in next }.map { it - 30 }.singleOrNull()
            ?: return (0..KEY_LAST).toList()
        val read = HashSet<Int>()
        m.byteLoads = read
        for (key in 1..KEY_LAST) m.run(f, listOf(key to 1))
        m.byteLoads = null
        return listOf(0) + read.map { it - table }.filter { it in 1..KEY_LAST }.sorted()
    }

    private const val KEY_LAST = 0x1ff
    private const val STACK_TOP = 0x7f000000
    private const val STACK_SIZE = 0x4000
    private const val REBOOT_MAGIC = 0x01234567

    private class Stop : RuntimeException() {
        override fun fillInStackTrace(): Throwable = this
    }

    private class Machine(private val base: Int, private val image: ByteArray, private val textEnd: Int) {
        private val stack = ByteArray(STACK_SIZE)
        private val dirty = IntArray(4096)
        private val saved = ByteArray(4096)
        private var dirtyCount = 0
        private val r = IntArray(16)
        private var n = false
        private var z = false
        private var c = false
        private var v = false
        /** When set, collects the global addresses read or written a byte at a time. */
        var byteLoads: MutableSet<Int>? = null
        var byteStores: MutableSet<Int>? = null

        private fun half(a: Int): Int {
            val o = a - base
            if (o < 0 || o + 1 >= image.size) throw Stop()
            return (image[o].toInt() and 255) or ((image[o + 1].toInt() and 255) shl 8)
        }

        private fun load(a: Int, size: Int): Int {
            if (size == 1) byteLoads?.add(a)
            var x = 0
            for (i in 0 until size) {
                val p = a + i
                val s = p - (STACK_TOP - STACK_SIZE)
                val b = if (s >= 0 && s < STACK_SIZE) stack[s] else {
                    val o = p - base
                    if (o < 0 || o >= image.size) throw Stop()
                    image[o]
                }
                x = x or ((b.toInt() and 255) shl (8 * i))
            }
            return x
        }

        private fun store(a: Int, x: Int, size: Int) {
            if (size == 1) byteStores?.add(a)
            for (i in 0 until size) {
                val p = a + i
                val b = (x ushr (8 * i)).toByte()
                val s = p - (STACK_TOP - STACK_SIZE)
                if (s >= 0 && s < STACK_SIZE) stack[s] = b else {
                    val o = p - base
                    if (o < textEnd - base || o >= image.size || dirtyCount == dirty.size) throw Stop()
                    dirty[dirtyCount] = o; saved[dirtyCount++] = image[o]; image[o] = b
                }
            }
        }

        /** Thumb functions that compare a key code with KEY_MAX (0x1ff) through a literal pool. */
        fun inputThreads(): List<Int> {
            val found = LinkedHashSet<Int>()
            var a = base
            while (a < textEnd - 1) {
                val op = half(a)
                if (op and 0xf800 == 0x4800) {
                    val lit = ((a + 4) and 3.inv()) + (op and 255) * 4
                    if (lit >= base && lit - base + 4 <= image.size && load(lit, 4) == KEY_LAST) {
                        var p = a
                        while (p > base && p > a - 1024 && half(p) and 0xff00 != 0xb500) p -= 2
                        if (half(p) and 0xff00 == 0xb500) found.add(p)
                    }
                }
                a += 2
            }
            return found.toList()
        }

        /**
         * Runs the function at [entry], feeding it [events] (code to value). Returns, for each event, the global words
         * that are 1 once it was handled; null when the code cannot be followed or asks to reboot.
         */
        fun run(entry: Int, events: List<Pair<Int, Int>>): List<Set<Int>>? {
            val states = ArrayList<Set<Int>>(events.size)
            var next = 0
            try {
                stack.fill(0); r.fill(0)
                r[13] = STACK_TOP - 256
                var pc = entry
                var steps = 0
                while (true) {
                    if (++steps > 4000) return null
                    val op = half(pc)
                    var to = pc + 2
                    if (op and 0xf800 == 0xf000) {          // BL / BLX: a call
                        val low = half(pc + 2)
                        if (low and 0xe800 != 0xe800) return null
                        if (r[0] == REBOOT_MAGIC) return null
                        val s = r[0] - (STACK_TOP - STACK_SIZE)
                        if (r[1] == 0 && s >= 0 && s + 16 <= STACK_SIZE) {      // ev_get(&ev, 0)
                            if (next > 0) states.add(ones())
                            if (next == events.size) return states
                            val (code, value) = events[next++]
                            store(r[0], 0, 4); store(r[0] + 4, 0, 4)
                            store(r[0] + 8, 1, 2); store(r[0] + 10, code, 2); store(r[0] + 12, value, 4)
                        }
                        r[0] = 0; r[1] = 0; r[2] = 0; r[3] = 0; r[12] = 0
                        to = pc + 4
                    } else to = step(op, pc) ?: return null
                    pc = to
                }
            } catch (_: Stop) {
                return null
            } finally {
                while (dirtyCount > 0) { dirtyCount--; image[dirty[dirtyCount]] = saved[dirtyCount] }
            }
        }

        private fun ones(): Set<Int> {
            val out = HashSet<Int>()
            for (i in 0 until dirtyCount) {
                val o = dirty[i] and 3.inv()
                if (o + 4 <= image.size && load(base + o, 4) == 1) out.add(base + o)
            }
            return out
        }

        private fun nz(x: Int): Int { n = x < 0; z = x == 0; return x }
        private fun add(a: Int, b: Int, carry: Int = 0): Int {
            val x = a + b + carry
            c = (a.toLong() and 0xffffffffL) + (b.toLong() and 0xffffffffL) + carry > 0xffffffffL
            v = (a xor x) and (b xor x) < 0
            return nz(x)
        }
        private fun sub(a: Int, b: Int, carry: Int = 1) = add(a, b.inv(), carry)

        private fun shift(kind: Int, x: Int, by: Int): Int {
            if (by == 0) return nz(x)
            return nz(when (kind) {
                0 -> { c = by <= 32 && (x ushr (32 - by)) and 1 != 0; if (by < 32) x shl by else 0 }
                1 -> { c = by <= 32 && (x ushr (by - 1)) and 1 != 0; if (by < 32) x ushr by else 0 }
                2 -> { c = (x shr minOf(by - 1, 31)) and 1 != 0; x shr minOf(by, 31) }
                else -> Integer.rotateRight(x, by).also { c = it < 0 }
            })
        }

        private fun passes(cond: Int): Boolean {
            val t = when (cond shr 1) {
                0 -> z; 1 -> c; 2 -> n; 3 -> v; 4 -> c && !z; 5 -> n == v; else -> !z && n == v
            }
            return if (cond and 1 == 0) t else !t
        }

        private fun reg(i: Int, pc: Int) = if (i == 15) pc + 4 else r[i]

        /** One 16-bit instruction; the next address, or null when it is not one handled here. */
        private fun step(op: Int, pc: Int): Int? {
            val d = op and 7
            val s = (op shr 3) and 7
            val imm5 = (op shr 6) and 31
            val d8 = (op shr 8) and 7
            val imm8 = op and 255
            when (op shr 11) {
                0, 1, 2 -> r[d] = shift(op shr 11, r[s], if (op shr 11 != 0 && imm5 == 0) 32 else imm5)
                3 -> {
                    val b = if (op and 0x400 != 0) imm5 and 7 else r[imm5 and 7]
                    r[d] = if (op and 0x200 != 0) sub(r[s], b) else add(r[s], b)
                }
                4 -> r[d8] = nz(imm8)
                5 -> sub(r[d8], imm8)
                6 -> r[d8] = add(r[d8], imm8)
                7 -> r[d8] = sub(r[d8], imm8)
                8 -> if (op and 0x400 == 0) {
                    val a = r[d]; val b = r[s]
                    when ((op shr 6) and 15) {
                        0 -> r[d] = nz(a and b)
                        1 -> r[d] = nz(a xor b)
                        2 -> r[d] = shift(0, a, b and 255)
                        3 -> r[d] = shift(1, a, b and 255)
                        4 -> r[d] = shift(2, a, b and 255)
                        5 -> r[d] = add(a, b, if (c) 1 else 0)
                        6 -> r[d] = sub(a, b, if (c) 1 else 0)
                        7 -> r[d] = shift(3, a, b and 255)
                        8 -> nz(a and b)
                        9 -> r[d] = sub(0, b)
                        10 -> sub(a, b)
                        11 -> add(a, b)
                        12 -> r[d] = nz(a or b)
                        13 -> r[d] = nz(a * b)
                        14 -> r[d] = nz(a and b.inv())
                        else -> r[d] = nz(b.inv())
                    }
                } else {
                    val m = (op shr 3) and 15
                    val t = d or ((op shr 4) and 8)
                    if (t == 15) return null
                    when ((op shr 8) and 3) {
                        0 -> r[t] += reg(m, pc)
                        1 -> sub(reg(t, pc), reg(m, pc))
                        2 -> r[t] = reg(m, pc)
                        else -> return null
                    }
                }
                9 -> r[d8] = load(((pc + 4) and 3.inv()) + imm8 * 4, 4)
                10, 11 -> {
                    val a = r[s] + r[imm5 and 7]
                    when ((op shr 9) and 7) {
                        0 -> store(a, r[d], 4)
                        1 -> store(a, r[d], 2)
                        2 -> store(a, r[d], 1)
                        3 -> r[d] = load(a, 1).toByte().toInt()
                        4 -> r[d] = load(a, 4)
                        5 -> r[d] = load(a, 2)
                        6 -> r[d] = load(a, 1)
                        else -> r[d] = load(a, 2).toShort().toInt()
                    }
                }
                12 -> store(r[s] + imm5 * 4, r[d], 4)
                13 -> r[d] = load(r[s] + imm5 * 4, 4)
                14 -> store(r[s] + imm5, r[d], 1)
                15 -> r[d] = load(r[s] + imm5, 1)
                16 -> store(r[s] + imm5 * 2, r[d], 2)
                17 -> r[d] = load(r[s] + imm5 * 2, 2)
                18 -> store(r[13] + imm8 * 4, r[d8], 4)
                19 -> r[d8] = load(r[13] + imm8 * 4, 4)
                20 -> r[d8] = ((pc + 4) and 3.inv()) + imm8 * 4
                21 -> r[d8] = r[13] + imm8 * 4
                22, 23 -> when {
                    op and 0xff00 == 0xb000 -> r[13] += if (op and 0x80 != 0) -(op and 127) * 4 else (op and 127) * 4
                    op and 0xfe00 == 0xb400 -> {
                        if (op and 0x100 != 0) { r[13] -= 4; store(r[13], r[14], 4) }
                        for (i in 7 downTo 0) if (op and (1 shl i) != 0) { r[13] -= 4; store(r[13], r[i], 4) }
                    }
                    op and 0xff00 == 0xb200 -> r[d] = when ((op shr 6) and 3) {
                        0 -> r[s].toShort().toInt(); 1 -> r[s].toByte().toInt(); 2 -> r[s] and 0xffff; else -> r[s] and 255
                    }
                    op == 0xbf00 || op == 0x46c0 -> {}
                    else -> return null
                }
                26, 27 -> {
                    val cond = (op shr 8) and 15
                    if (cond >= 14) return null
                    if (passes(cond)) return pc + 4 + (imm8.toByte().toInt() shl 1)
                }
                28 -> return pc + 4 + ((op shl 21) shr 20)
                else -> return null
            }
            return pc + 2
        }

        companion object {
            fun load(elf: ByteArray): Machine? {
                fun u16(o: Int) = (elf[o].toInt() and 255) or ((elf[o + 1].toInt() and 255) shl 8)
                fun u32(o: Int) = u16(o) or (u16(o + 2) shl 16)
                // ELF32, little endian, ARM
                if (elf.size < 52 || u32(0) != 0x464c457f || elf[4].toInt() != 1 || elf[5].toInt() != 1 || u16(18) != 40) return null
                val loads = (0 until u16(44)).map { u32(28) + it * u16(42) }.filter { u32(it) == 1 }
                if (loads.isEmpty()) return null
                val base = loads.minOf { u32(it + 8) }
                val size = loads.maxOf { u32(it + 8) + u32(it + 20) } - base
                if (size <= 0 || size > 32 shl 20) return null
                val image = ByteArray(size)
                var textEnd = base
                for (p in loads) {
                    elf.copyInto(image, u32(p + 8) - base, u32(p + 4), u32(p + 4) + u32(p + 16))
                    if (u32(p + 24) and 1 != 0) textEnd = maxOf(textEnd, u32(p + 8) + u32(p + 16))
                }
                return Machine(base, image, textEnd)
            }
        }
    }
}
