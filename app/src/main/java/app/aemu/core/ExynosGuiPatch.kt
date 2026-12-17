package app.aemu.core

/**
 * libgui of the Galaxy S5 mini (SM-G800F, Exynos 3, Android 6.0.1) writes eight bytes at offset 0x60 of a queued
 * buffer's handle. A handle that is not of Samsung's gralloc gives "invalid gralloc handle (at ...)" and a null
 * pointer, and SurfaceFlinger dies on the first frame (SIGSEGV at 0x60, libgui.so+0x3090a). The Galaxy S6 layout of
 * gralloc_exynos.c (write at 0x90) does not fit this build. The two stores are replaced with NOPs; nothing here reads
 * what they would have written. The signature is the Thumb code at the faulting instruction.
 */
internal object ExynosGuiPatch {
    private fun bytes(hex: String) = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    // str r2,[r1] ; str r0,[r1,#4] ; add r1,sp,#124 ; ldr r0,[sp,#60] ; cmp r0,#0 ; itt eq ; ldreq r0,[r4,#20] ; ...
    private val signature = bytes("0a6048601fa90f98002804bf6069d0f8")
    private val nops = bytes("00bf00bf")

    /** Patches [data] in place; true only when the code was found exactly once. */
    fun skipHandleWrite(data: ByteArray): Boolean {
        var found = -1
        for (i in 0..data.size - signature.size step 2) {
            if (signature.indices.all { data[i + it] == signature[it] }) {
                if (found >= 0) return false
                found = i
            }
        }
        if (found < 0) return false
        nops.copyInto(data, found)
        return true
    }
}
