package app.aemu.core

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder

class HwcEventControl64Test {
    @get:Rule val tmp = TemporaryFolder()

    // AArch64 instruction encoders
    private fun ldrX(rt: Int, rn: Int, offsetBytes: Int): Int =
        0xf9400000.toInt() or ((offsetBytes / 8) shl 10) or (rn shl 5) or rt

    private fun movW(rd: Int, rm: Int): Int =
        0x2a0003e0 or (rm shl 16) or rd // orr Wd, wzr, Wm

    private fun blr(rn: Int): Int = 0xd63f0000.toInt() or (rn shl 5)
    private fun bl(words: Int): Int = 0x94000000.toInt() or (words and 0x03ffffff)
    private val strX0Sp8 = 0xf9000400.toInt() or (31 shl 5) // str x0, [sp, #8]
    private val cbzX0Skip5 = 0xb4000000.toInt() or (5 shl 5) // cbz x0, +20
    private fun ret(): Int = 0xd65f03c0.toInt()

    private val nop = 0xd503201f.toInt()
    private val movW0Zero = 0x52800000

    /** Minimal ELF64 AArch64 with a single PT_LOAD, .dynsym and .dynstr containing [funcs]. */
    private fun elf64(funcs: List<Pair<String, IntArray>>, machine: Int = 183): Pair<ByteArray, Map<String, Int>> {
        val codeOff = 0x200
        val symOff = 0x600
        val strOff = 0x800
        val shOff = 0xa00
        val total = 0xc00
        val d = ByteArray(total)
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)

        // ELF64 header
        d[0] = 0x7f; d[1] = 'E'.code.toByte(); d[2] = 'L'.code.toByte(); d[3] = 'F'.code.toByte()
        d[4] = 2; d[5] = 1; d[6] = 1
        b.putShort(16, 3) // ET_DYN
        b.putShort(18, machine.toShort())
        b.putInt(20, 1)
        b.putLong(32, 64) // e_phoff
        b.putLong(40, shOff.toLong()) // e_shoff
        b.putShort(52, 64) // e_ehsize
        b.putShort(54, 56) // e_phentsize
        b.putShort(56, 1)  // e_phnum
        b.putShort(58, 64) // e_shentsize
        b.putShort(60, 3)  // e_shnum (null, .dynsym, .dynstr)

        // PT_LOAD covering [0, total) at va == file offset
        b.putInt(64, 1) // PT_LOAD
        b.putInt(68, 5) // PF_R | PF_X
        b.putLong(64 + 8, 0)
        b.putLong(64 + 16, 0)
        b.putLong(64 + 32, total.toLong())
        b.putLong(64 + 40, total.toLong())

        var curCode = codeOff
        var curStr = strOff + 1 // byte 0 is NUL
        var curSym = symOff + 24 // entry 0 is STN_UNDEF
        val offsets = HashMap<String, Int>()
        for ((name, words) in funcs) {
            offsets[name] = curCode
            for ((idx, w) in words.withIndex()) b.putInt(curCode + (idx * 4), w)
            val nameAt = curStr - strOff
            val nb = name.toByteArray(Charsets.US_ASCII)
            nb.copyInto(d, curStr)
            curStr += nb.size + 1

            b.putInt(curSym, nameAt)
            d[curSym + 4] = ((1 shl 4) or 2).toByte() // STB_GLOBAL | STT_FUNC
            b.putShort(curSym + 6, 1) // defined section
            b.putLong(curSym + 8, curCode.toLong())
            b.putLong(curSym + 16, (words.size * 4).toLong())
            curSym += 24
            curCode += words.size * 4
        }

        // Section 1: SHT_DYNSYM (link = 2)
        val sh1 = shOff + 64
        b.putInt(sh1 + 4, 11) // SHT_DYNSYM
        b.putLong(sh1 + 24, symOff.toLong())
        b.putLong(sh1 + 32, (curSym - symOff).toLong())
        b.putInt(sh1 + 40, 2) // sh_link = .dynstr

        // Section 2: SHT_STRTAB
        val sh2 = shOff + 128
        b.putInt(sh2 + 4, 3) // SHT_STRTAB
        b.putLong(sh2 + 24, strOff.toLong())
        b.putLong(sh2 + 32, (curStr - strOff).toLong())

        return d to offsets
    }

    @Test
    fun patchesSamsungNougatUnguardedEventControl() {
        // Exact sequence seen in SM-G930U Android 7.0 crash dump (libsurfaceflinger.so +0x44464..+0x4447c):
        // bl pthread_mutex_lock; ldr x0,[x19,#0x18]; mov w1,w21; mov w2,w23; mov w3,w20; ldr x8,[x0,#0x88]; blr x8
        val fn = intArrayOf(
            bl(-16),
            ldrX(0, 19, 0x18),
            movW(1, 21),
            movW(2, 23),
            movW(3, 20),
            ldrX(8, 0, 0x88),
            blr(8),
            bl(-20), // pthread_mutex_unlock
            ret(),
        )
        val (d, offs) = elf64(listOf("_ZN7android10HWComposer12eventControlEiii" to fn))
        val base = offs.getValue("_ZN7android10HWComposer12eventControlEiii")

        assertEquals(listOf(base + 5 * 4 to base + 6 * 4), ElfPatch.skipNullHwcEventControl64Offsets(d))

        val f = tmp.newFile("libsurfaceflinger.so").apply { writeBytes(d) }
        assertEquals(1, ElfPatch.skipNullHwcEventControl64(f, dryRun = true))
        assertArrayEquals(d, f.readBytes())

        assertEquals(1, ElfPatch.skipNullHwcEventControl64(f))
        val patched = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(nop, patched.getInt(base + 5 * 4))
        assertEquals(movW0Zero, patched.getInt(base + 6 * 4))
        // Unlock call right after remains untouched
        assertEquals(bl(-20), patched.getInt(base + 7 * 4))
        // Idempotent on second run
        assertEquals(0, ElfPatch.skipNullHwcEventControl64(f))
    }

    @Test
    fun patchesBothVsyncAndCustomEventSitesInEventControl() {
        val fn = intArrayOf(
            // Stock EVENT_VSYNC path (reloads mHwc after ATRACE_CALL)
            bl(-10),
            ldrX(0, 19, 0x18),
            movW(1, 21),
            movW(2, 23),
            movW(3, 20),
            ldrX(9, 0, 0x88),
            blr(9),
            ret(),
            // Samsung custom event=10 path
            bl(-16),
            ldrX(0, 19, 0x18),
            movW(1, 21),
            movW(2, 23),
            movW(3, 20),
            ldrX(8, 0, 0x88),
            blr(8),
            ret(),
        )
        val (d, offs) = elf64(listOf("_ZN7android10HWComposer12eventControlEiii" to fn))
        val base = offs.getValue("_ZN7android10HWComposer12eventControlEiii")
        assertEquals(
            listOf(base + 5 * 4 to base + 6 * 4, base + 13 * 4 to base + 14 * 4),
            ElfPatch.skipNullHwcEventControl64Offsets(d),
        )
    }

    @Test
    fun ignoresAlreadyGuardedWithCbz() {
        val fn = intArrayOf(
            ldrX(0, 19, 0x18),
            cbzX0Skip5, // null check separates the load from the dereference
            movW(1, 21),
            ldrX(8, 0, 0x88),
            blr(8),
            ret(),
        )
        val (d, _) = elf64(listOf("_ZN7android10HWComposer12eventControlEiii" to fn))
        assertTrue(ElfPatch.skipNullHwcEventControl64Offsets(d).isEmpty())
    }

    @Test
    fun ignoresDifferentFieldOrClobberedRegister() {
        val fn = intArrayOf(
            ldrX(0, 19, 0x18),
            ldrX(0, 19, 0x20), // overwrites x0 from a different field before the +0x88 dereference
            ldrX(8, 0, 0x88),
            blr(8),
            ret(),
        )
        val (d, _) = elf64(listOf("_ZN7android10HWComposer12eventControlEiii" to fn))
        assertTrue(ElfPatch.skipNullHwcEventControl64Offsets(d).isEmpty())
    }

    @Test
    fun ignoresNonHwComposerFunctionsLikeANativeWindowPerform() {
        // ANativeWindow::perform is also at +0x88 on LP64, so non-HWComposer symbols must never be touched
        val fn = intArrayOf(
            ldrX(0, 19, 0x18),
            movW(1, 21),
            ldrX(8, 0, 0x88),
            blr(8),
            ret(),
        )
        val (d, _) = elf64(listOf("_ZN7android13DisplayDevice10setSurfaceEP13ANativeWindow" to fn))
        assertTrue(ElfPatch.skipNullHwcEventControl64Offsets(d).isEmpty())
    }

    @Test
    fun ignoresNonAarch64Elf() {
        val fn = intArrayOf(ldrX(0, 19, 0x18), ldrX(8, 0, 0x88), blr(8), ret())
        val (d, _) = elf64(listOf("_ZN7android10HWComposer12eventControlEiii" to fn), machine = 62) // EM_X86_64
        assertTrue(ElfPatch.skipNullHwcEventControl64Offsets(d).isEmpty())
    }

    @Test
    fun supportsNonVirtualHwComposerOffset0x10AndStoreAndScheduledMov() {
        val fn = intArrayOf(
            ldrX(0, 19, 0x10),
            strX0Sp8, // spilling x0 does not clobber x0
            movW(1, 21),
            ldrX(8, 0, 0x88),
            movW(2, 23),
            blr(8),
            ret(),
        )
        val (d, offs) = elf64(listOf("_ZN7android12ExHWComposer12eventControlEiii" to fn))
        val base = offs.getValue("_ZN7android12ExHWComposer12eventControlEiii")
        assertEquals(listOf(base + 3 * 4 to base + 5 * 4), ElfPatch.skipNullHwcEventControl64Offsets(d))
    }

    /** Minimal ELF64 with hidden/unnamed code in PT_LOAD PF_X and optionally exported unrelated symbols. */
    private fun elf64WithHiddenCode(
        exportedFuncs: List<Pair<String, IntArray>>,
        hiddenCode: IntArray,
        includeSections: Boolean = true,
    ): Pair<ByteArray, Int> {
        val codeOff = 0x200
        val symOff = 0x600
        val strOff = 0x800
        val shOff = 0xa00
        val total = 0xc00
        val d = ByteArray(total)
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)

        d[0] = 0x7f; d[1] = 'E'.code.toByte(); d[2] = 'L'.code.toByte(); d[3] = 'F'.code.toByte()
        d[4] = 2; d[5] = 1; d[6] = 1
        b.putShort(16, 3) // ET_DYN
        b.putShort(18, 183) // EM_AARCH64
        b.putInt(20, 1)
        b.putLong(32, 64) // e_phoff
        b.putLong(40, if (includeSections) shOff.toLong() else 0L)
        b.putShort(52, 64) // e_ehsize
        b.putShort(54, 56) // e_phentsize
        b.putShort(56, 1)  // e_phnum
        b.putShort(58, 64) // e_shentsize
        b.putShort(60, if (includeSections) 3 else 0)

        // PT_LOAD PF_R | PF_X covering [0, total)
        b.putInt(64, 1)
        b.putInt(68, 5)
        b.putLong(64 + 8, 0)
        b.putLong(64 + 16, 0)
        b.putLong(64 + 32, total.toLong())
        b.putLong(64 + 40, total.toLong())

        var curCode = codeOff
        var curStr = strOff + 1
        var curSym = symOff + 24
        for ((name, words) in exportedFuncs) {
            for ((idx, w) in words.withIndex()) b.putInt(curCode + idx * 4, w)
            if (includeSections) {
                val nameAt = curStr - strOff
                val nb = name.toByteArray(Charsets.US_ASCII)
                nb.copyInto(d, curStr)
                curStr += nb.size + 1

                b.putInt(curSym, nameAt)
                d[curSym + 4] = ((1 shl 4) or 2).toByte() // STB_GLOBAL | STT_FUNC
                b.putShort(curSym + 6, 1)
                b.putLong(curSym + 8, curCode.toLong())
                b.putLong(curSym + 16, (words.size * 4).toLong())
                curSym += 24
            }
            curCode += words.size * 4
        }

        val hiddenStart = curCode
        for ((idx, w) in hiddenCode.withIndex()) b.putInt(hiddenStart + idx * 4, w)

        if (includeSections) {
            val sh1 = shOff + 64
            b.putInt(sh1 + 4, 11) // SHT_DYNSYM
            b.putLong(sh1 + 24, symOff.toLong())
            b.putLong(sh1 + 32, (curSym - symOff).toLong())
            b.putInt(sh1 + 40, 2)

            val sh2 = shOff + 128
            b.putInt(sh2 + 4, 3) // SHT_STRTAB
            b.putLong(sh2 + 24, strOff.toLong())
            b.putLong(sh2 + 32, (curStr - strOff).toLong())
        }
        return d to hiddenStart
    }

    @Test
    fun patchesHiddenVisibilityEventControlInPfX() {
        // Android 6.0/7.0 libsurfaceflinger.so is built with -fvisibility=hidden and stripped of .symtab:
        // .dynsym exports only SurfaceFlinger entry points while HWComposer::eventControl is unnamed in PF_X.
        val sfInit = intArrayOf(bl(-4), ret())
        val sfRun = intArrayOf(
            // Even if an exported non-HWComposer function had a +0x88 call, subtracting named non-HWC ranges excludes it.
            bl(-8),
            ldrX(0, 19, 0x18),
            movW(1, 21),
            movW(2, 23),
            movW(3, 20),
            ldrX(8, 0, 0x88),
            blr(8),
            ret(),
        )
        val hiddenEventControl = intArrayOf(
            bl(-16), // pthread_mutex_lock
            ldrX(0, 19, 0x18),
            movW(1, 21),
            movW(2, 23),
            movW(3, 20),
            ldrX(8, 0, 0x88),
            blr(8),
            bl(-20), // pthread_mutex_unlock
            ret(),
        )
        val (d, hiddenBase) = elf64WithHiddenCode(
            exportedFuncs = listOf(
                "_ZN7android14SurfaceFlinger4initEv" to sfInit,
                "_ZN7android14SurfaceFlinger3runEv" to sfRun,
            ),
            hiddenCode = hiddenEventControl,
        )
        assertEquals(
            listOf(hiddenBase + 5 * 4 to hiddenBase + 6 * 4),
            ElfPatch.skipNullHwcEventControl64Offsets(d),
        )
    }

    @Test
    fun patchesSectionlessElf64EventControlInPfX() {
        val hiddenEventControl = intArrayOf(
            bl(-16),
            movW(1, 21),
            movW(2, 23),
            movW(3, 20),
            ldrX(0, 19, 0x18),
            ldrX(8, 0, 0x88),
            blr(8),
            bl(-20),
            ret(),
        )
        val (d, hiddenBase) = elf64WithHiddenCode(
            exportedFuncs = emptyList(),
            hiddenCode = hiddenEventControl,
            includeSections = false,
        )
        assertEquals(
            listOf(hiddenBase + 5 * 4 to hiddenBase + 6 * 4),
            ElfPatch.skipNullHwcEventControl64Offsets(d),
        )
    }

    @Test
    fun ignoresUnnamedThreeArgPerformCallInPfX() {
        // Unnamed ANativeWindow::perform(win, op, arg) only writes w1 and w2 (not w3) and lacks the 4-arg eventControl shape
        val threeArgPerform = intArrayOf(
            bl(-12),
            ldrX(0, 19, 0x18),
            movW(1, 21),
            movW(2, 23),
            ldrX(8, 0, 0x88),
            blr(8),
            ret(),
        )
        val (d, _) = elf64WithHiddenCode(
            exportedFuncs = emptyList(),
            hiddenCode = threeArgPerform,
            includeSections = false,
        )
        assertTrue(ElfPatch.skipNullHwcEventControl64Offsets(d).isEmpty())
    }

    @Test
    fun scansBundled64BitSurfaceFlingerAssetsWithoutFalsePositives() {
        val assetsRoot = java.io.File("src/main/assets/engines").let {
            if (it.isDirectory) it else java.io.File("app/src/main/assets/engines")
        }
        for (tag in listOf("n64-21", "n64-23", "n64-25")) {
            val sf = java.io.File(assetsRoot, "$tag/system#lib64#libsurfaceflinger.so")
            assertTrue("expected bundled asset $sf", sf.isFile)
            val hits = ElfPatch.skipNullHwcEventControl64Offsets(sf.readBytes())
            // n64-21 and n64-23 are HWC1 (at most the single stock HWComposer::eventControl call site);
            // n64-25 is HWC2 and must have 0 hits.
            if (tag == "n64-25") {
                assertTrue("n64-25 (HWC2) should have 0 hits, got $hits", hits.isEmpty())
            } else {
                assertTrue("$tag should have at most 1 hit (HWComposer::eventControl), got $hits", hits.size <= 1)
            }
        }
    }
}
