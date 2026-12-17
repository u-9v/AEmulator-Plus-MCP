/* Added for AEmulator Plus (2026-12-16). GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.io.File

/**
 * Android 1.x libEGL also loads /system/lib/libhgl.so, the phone maker's hardware driver (Adreno on the Android Dev Phone). It
 * asks SurfaceFlinger for the GPU (requestGPU); from then on that process's GL surfaces come from GPUHardware's PMEM heaps.
 * The files standing in for /dev/pmem_gpu* have no PMEM ioctls, so mapping a surface fails ("not enough memory for layer
 * bitmap") and WindowManager kills the app "for memory" (Fruit Ninja on 1.6). Without the file libEGL uses libagl.so only,
 * as on the SDK emulator: the open bridge, or the firmware's software renderer with the GPU setting off.
 */
object LegacyHardwareGl {
    private const val LIB = "system/lib/libhgl.so"

    /** Sets the hardware driver aside; true when it was there. */
    fun park(root: File): Boolean {
        val lib = File(root, LIB)
        if (!lib.isFile) return false
        val parked = File(root, "system/.aemu-parked/${LIB.replace('/', '#')}")
        parked.parentFile?.mkdirs()
        return lib.renameTo(parked)
    }
}
