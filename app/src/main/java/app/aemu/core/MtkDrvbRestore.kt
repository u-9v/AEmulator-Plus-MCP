/* AEmulator Plus. GPL-3.0; see LICENSE. */
package app.aemu.core

import java.io.File
import java.security.MessageDigest

/**
 * The one libmtk_drvb.so build whose check runs unpatched on the emulated /dev/devmap. Earlier versions overwrote the first
 * two instructions of mtk_drvb_do_check and sec_drv_base_check; they are written back here (reconstructed from the function
 * bodies). The file is recognised by its SHA-256 with those two 8-byte windows zeroed. No Android classes.
 */
object MtkDrvbRestore {
    private const val SIZE = 11942L
    private const val DIGEST = "501ee933525230c9d505f893949085abdebacd98cf66a28a3138895ae9c45f5a"
    private val ENTRIES = listOf(
        0x870 to intArrayOf(0xe59f0228.toInt(), 0xe3a03000.toInt()), // ldr r0, ="/dev/devmap"; mov r3, #0
        0xaec to intArrayOf(0xe92d47f0.toInt(), 0xe3500000.toInt()), // push {r4-r10, lr}; cmp r0, #0
    )

    fun isKnown(f: File): Boolean {
        if (!f.isFile || f.length() != SIZE) return false
        val d = f.readBytes()
        for ((off, _) in ENTRIES) d.fill(0, off, off + 8)
        return MessageDigest.getInstance("SHA-256").digest(d).joinToString("") { "%02x".format(it) } == DIGEST
    }

    /** True when [f] is the known build; stubbed entry points get their instructions back. */
    fun restore(f: File): Boolean {
        if (!isKnown(f)) return false
        val d = f.readBytes()
        var changed = false
        for ((off, words) in ENTRIES) {
            // only the stub (mov r0, #0; bx lr) is replaced
            if (word(d, off) != 0xe3a00000.toInt() || word(d, off + 4) != 0xe12fff1e.toInt()) continue
            words.forEachIndexed { i, w -> for (b in 0..3) d[off + i * 4 + b] = (w ushr (8 * b)).toByte() }
            changed = true
        }
        if (changed) f.writeBytes(d)
        return true
    }

    private fun word(d: ByteArray, o: Int) = (0..3).fold(0) { a, b -> a or ((d[o + b].toInt() and 0xff) shl (8 * b)) }
}
