/* GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Added for AEmulator Plus (2026-12-19). HUAWEI / MediaTek, Android 9 (k62v1_64_mex_a32): the touch panel HAL module
 * /vendor/lib/hw/hw_touchscreen.default.so (32-bit) needs /vendor/lib/libthpinterface.so, and that file of the firmware is an
 * ELF64 one:
 *   Could not load /vendor/lib/hw/hw_touchscreen.default.so from default namespace: dlopen failed:
 *   "/vendor/lib/libthpinterface.so" is 64-bit instead of 32-bit.
 *   Could not get passthrough implementation for vendor.huawei.hardware.tp@1.0::ITouchscreen/default.
 * so ITouchscreen never registers, HwInputManagerServiceEx.connectToHidl() throws NoSuchElementException, there is no
 * InputManagerService, WindowManagerService.main() returns null and system_server dies on wm.detectSafeMode() (the zygote exits).
 *
 * [repair] looks at the 32-bit modules it is given and at the libraries they name in DT_NEEDED (and theirs, in turn). A name that
 * the 32-bit library directories have only as an ELF64 file cannot be loaded by a 32-bit program, whatever else is there:
 *  - a 32-bit file of that name elsewhere in the tree (system/.aemu-parked) takes its place, the wrong file goes to
 *    system/.aemu-parked (name + ".elf64"), nothing is deleted;
 *  - otherwise nothing is changed and the log says so (a stub library would only move the failure).
 * The cause that was found (2026-12-19) is fixed in the importer (HuaweiApp.isRecoverySide): the recovery's vendor ramdisk of
 * a Huawei UPDATE.APP was laid over /vendor. This is the safety net for a tree that was imported before.
 */
object WrongClassLibs {
    /** the library directories the linker of a 32-bit vendor program looks in, in the order of its search path */
    val LIB32_DIRS = listOf("vendor/lib", "system/vendor/lib", "odm/lib", "system/lib")

    /** EI_CLASS of an ELF file (1 = 32-bit, 2 = 64-bit), 0 when [f] is not an ELF file */
    fun elfClass(f: File): Int = runCatching {
        f.inputStream().use { i ->
            val h = ByteArray(5)
            if (i.read(h) == 5 && h[0] == 0x7f.toByte() && h[1] == 'E'.code.toByte() && h[2] == 'L'.code.toByte() && h[3] == 'F'.code.toByte()) h[4].toInt() else 0
        }
    }.getOrDefault(0)

    /**
     * The ELF64 files that lie directly in the 32-bit library directories of [root] (library directories are scanned one level
     * deep, plus their hw/ directory), as `dir/name (size, mtime)`. A pure 32-bit tree has none, so a hit says that something put
     * 64-bit files there: the firmware, or a step of the import. Logging only; [repair] decides what to do about the ones it needs.
     */
    fun scan(root: File): List<String> {
        val out = ArrayList<String>()
        for (d in LIB32_DIRS) for (sub in listOf("", "/hw")) {
            File(root, d + sub).listFiles().orEmpty().sortedBy { it.name }.forEach { f ->
                if (f.isFile && f.name.endsWith(".so") && elfClass(f) == 2)
                    out += "$d$sub/${f.name} (${f.length()} bytes, ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date(f.lastModified()))})"
            }
        }
        return out
    }

    /** Repairs the libraries [modules] (32-bit files of the tree below [root]) need; returns the names that were repaired. */
    fun repair(root: File, modules: List<File>, log: (String) -> Unit = {}): List<String> {
        val repaired = ArrayList<String>()
        val seen = HashSet<String>()
        val queue = ArrayDeque<File>()
        modules.filter { it.isFile && elfClass(it) == 1 }.forEach { queue.add(it) }
        while (queue.isNotEmpty()) {
            val f = queue.removeFirst()
            for (name in ElfPatch.needed32(f).orEmpty()) {
                if (!seen.add(name)) continue
                val found = LIB32_DIRS.map { File(root, "$it/$name") }.filter { it.isFile }
                if (found.isEmpty()) continue                                   // missing, not of the wrong class: not this step's
                val good = found.firstOrNull { elfClass(it) == 1 }
                if (good != null) { queue.add(good); continue }
                val wrong = found.filter { elfClass(it) == 2 }
                if (wrong.isEmpty()) continue                                   // not an ELF file at all: left alone
                // the file the linker would take first is the one that has to change; the others are 64-bit as well
                val first = wrong.first()
                val replacement = findOwn32(root, name)
                if (replacement == null) {
                    // Nothing to put there that is the firmware's. An empty library would only move the failure to the first call
                    // (the real one exports dozens of functions), so the tree is left as it is and the log says what is wrong.
                    log("$name: the file in ${first.parentFile?.relativeTo(root)?.path} is 64-bit and a 32-bit program cannot load it " +
                        "(needed by ${f.name}), and the tree has no 32-bit copy of it; import the firmware again")
                    continue
                }
                val dst = File(root, "system/.aemu-parked/${first.relativeTo(root).path.replace('/', '#')}.elf64")
                dst.parentFile?.mkdirs()
                if (dst.exists()) dst.delete()
                if (!first.renameTo(dst)) continue
                first.writeBytes(replacement.readBytes())
                first.setReadable(true, false); first.setExecutable(true, false)
                repaired += name
                log("$name: the file in ${first.parentFile?.relativeTo(root)?.path} is 64-bit and a 32-bit program cannot load it " +
                    "(needed by ${f.name}); the 32-bit copy of ${replacement.relativeTo(root).path} takes its place, the 64-bit file is in system/.aemu-parked")
                queue.add(first)
            }
        }
        return repaired
    }

    /** a 32-bit file of that name that is not in a library directory of the search path: parked copies of the firmware's own */
    private fun findOwn32(root: File, name: String): File? {
        val parked = File(root, "system/.aemu-parked")
        val candidates = listOf("vendor#lib#$name", "system#vendor#lib#$name", "odm#lib#$name", "system#lib#$name")
        for (c in candidates) File(parked, c).takeIf { it.isFile && elfClass(it) == 1 }?.let { return it }
        return null
    }

    /**
     * A minimal ARM32 (EM_ARM, ET_DYN) shared object with the soname [soname], one data symbol, no code and no imports;
     * the Kotlin twin of tools/gen_empty_arm_so.py. [needed] adds DT_NEEDED entries (tests use them to build a module).
     * One RW PT_LOAD, PT_DYNAMIC, classic SysV hash (bionic reads it).
     */
    fun stub(soname: String, needed: List<String> = emptyList(), marker: String = "__aemu_stub"): ByteArray {
        val strtab = java.io.ByteArrayOutputStream()
        strtab.write(0)
        val nameOff = strtab.size(); strtab.write(marker.toByteArray(Charsets.US_ASCII)); strtab.write(0)
        val soOff = strtab.size(); strtab.write(soname.toByteArray(Charsets.US_ASCII)); strtab.write(0)
        val neededOffs = needed.map { n -> strtab.size().also { strtab.write(n.toByteArray(Charsets.US_ASCII)); strtab.write(0) } }
        val str = strtab.toByteArray()
        val ehdrSz = 52; val phdrSz = 32; val nph = 2
        val hashOff = ehdrSz + phdrSz * nph
        val hashLen = 20                                            // nbucket=1 nchain=2 bucket[0]=1 chain[0]=0 chain[1]=0
        val symOff = (hashOff + hashLen + 3) and 3.inv()
        val dynOff = (symOff + 16 * 2 + 7) and 7.inv()
        val dynCount = 6 + neededOffs.size + 1                      // HASH STRTAB SYMTAB STRSZ SYMENT SONAME NEEDED... NULL
        val strOff = dynOff + dynCount * 8
        val dataOff = (strOff + str.size + 3) and 3.inv()
        val total = dataOff + 4
        val b = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        // ELF header
        b.put(byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 1, 1, 1, 0)); b.position(16)
        b.putShort(3); b.putShort(40); b.putInt(1); b.putInt(0); b.putInt(ehdrSz); b.putInt(0); b.putInt(0x05000000)
        b.putShort(ehdrSz.toShort()); b.putShort(phdrSz.toShort()); b.putShort(nph.toShort()); b.putShort(40); b.putShort(0); b.putShort(0)
        // program headers: PT_LOAD over the whole file (RW), PT_DYNAMIC
        for (v in intArrayOf(1, 0, 0, 0, total, total, 6, 0x1000)) b.putInt(v)
        for (v in intArrayOf(2, dynOff, dynOff, dynOff, dynCount * 8, dynCount * 8, 6, 4)) b.putInt(v)
        // hash
        b.position(hashOff); for (v in intArrayOf(1, 2, 1, 0, 0)) b.putInt(v)
        // symbols: the null one and a GLOBAL OBJECT with a section index != 0
        b.position(symOff)
        for (i in 0 until 4) b.putInt(0)
        b.putInt(nameOff); b.putInt(dataOff); b.putInt(4); b.put(((1 shl 4) or 1).toByte()); b.put(0); b.putShort(1)
        // dynamic section
        b.position(dynOff)
        fun dyn(tag: Int, v: Int) { b.putInt(tag); b.putInt(v) }
        dyn(4, hashOff); dyn(5, strOff); dyn(6, symOff); dyn(10, str.size); dyn(11, 16); dyn(14, soOff)
        neededOffs.forEach { dyn(1, it) }
        dyn(0, 0)
        b.position(strOff); b.put(str)
        b.position(dataOff); b.putInt(1)
        return b.array()
    }
}
