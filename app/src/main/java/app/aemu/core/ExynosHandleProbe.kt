package app.aemu.core

import java.io.File

/**
 * Exynos libgui of Android 11 (Vivo V2047A): BufferQueueProducer::queueBuffer() compares numFds + numInts of the queued
 * buffer's handle with 83 and then loads from byte 0x130 of it, or of NULL (SIGSEGV at 0x130, SurfaceFlinger dies).
 * The library logs nothing about it, so the code itself is looked at.
 */
object ExynosHandleProbe {
    /** arm64 code holding `cmp wN, #0x53` followed within four instructions by `ldr xT, [xM, #0x130]` */
    fun wants83Words(code: ByteArray): Boolean {
        fun word(at: Int) = (code[at].toInt() and 0xff) or ((code[at + 1].toInt() and 0xff) shl 8) or
            ((code[at + 2].toInt() and 0xff) shl 16) or ((code[at + 3].toInt() and 0xff) shl 24)
        var at = 0
        while (at + 4 <= code.size) {
            if (word(at) and 0xFFFFFC1F.toInt() == 0x71014C1F) {
                var next = at + 4
                while (next <= at + 16 && next + 4 <= code.size) {
                    if (word(next) and 0xFFFFFC00.toInt() == 0xF9409800.toInt()) return true
                    next += 4
                }
            }
            at += 4
        }
        return false
    }

    fun wants83Words(libgui: File): Boolean = runCatching { wants83Words(libgui.readBytes()) }.getOrDefault(false)
}
