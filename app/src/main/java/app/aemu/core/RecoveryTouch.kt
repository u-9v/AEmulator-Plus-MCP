/* Added for AEmulator Plus, 2026-12-15: recoveries that rotate their touch input. */
package app.aemu.core

/**
 * Some TWRP builds are compiled for a panel whose touch axes do not match the screen (RECOVERY_TOUCHSCREEN_SWAP_XY,
 * RECOVERY_TOUCHSCREEN_FLIP_X / _FLIP_Y) and transform every touch inside libminuitwrp. The emulated touch screen already
 * reports screen coordinates, so such a build puts each tap somewhere else and turns a horizontal swipe into a vertical
 * one. The host therefore applies the inverse transform before sending. The flags leave no property or string behind, so
 * they are known per device; `run/recovery.touch` (words "swapxy", "flipx", "flipy", or "none") overrides the table.
 */
data class RecoveryTouch(val swapXY: Boolean = false, val flipX: Boolean = false, val flipY: Boolean = false) {

    /** The raw coordinates to report so that the recovery sees a touch at ([x], [y]) of a [w] x [h] screen. */
    fun raw(x: Int, y: Int, w: Int, h: Int): Pair<Int, Int> {
        if (w < 2 || h < 2) return x to y
        val sx = if (flipX) (w - 1 - x).coerceIn(0, w - 1) else x
        val sy = if (flipY) (h - 1 - y).coerceIn(0, h - 1) else y
        // the axis ranges stay those of the screen (ABS X is 0..w-1), so swapped values are rescaled into them
        return if (swapXY) scale(sy, h - 1, w - 1) to scale(sx, w - 1, h - 1) else sx to sy
    }

    private fun scale(v: Int, from: Int, to: Int) = ((v.toLong() * to + from / 2) / from).toInt()

    companion object {
        /** ro.product.device of TWRP builds known to transform touch. Gemini PDA: checked against its libminuitwrp.so. */
        private val DEVICES = mapOf("geminipda" to RecoveryTouch(swapXY = true, flipY = true))

        /** The transform for a recovery with this default.prop; [override] is the text of run/recovery.touch, if any. */
        fun of(defaultProp: String, twrp: Boolean, override: String?): RecoveryTouch? {
            if (override != null) {
                val words = override.lowercase().split(Regex("[\\s,]+")).toSet()
                return RecoveryTouch("swapxy" in words, "flipx" in words, "flipy" in words).takeIf { it != RecoveryTouch() }
            }
            if (!twrp) return null
            val device = Regex("(?m)^ro\\.(?:product|omni)\\.device=(.+)$").find(defaultProp)?.groupValues?.get(1)?.trim()
            return DEVICES[device]
        }
    }
}
