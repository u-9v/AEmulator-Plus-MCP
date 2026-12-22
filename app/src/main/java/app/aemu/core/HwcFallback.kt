package app.aemu.core

import java.io.File

/**
 * Added for AEmulator Plus, 2026-11-12. Since 2026-11-17 this is only the LAST RESORT: [HwcAbi] reads the firmware's own
 * libsurfaceflinger.so before the stand-in goes in and keeps it out of a vendor-extended SurfaceFlinger (which does not crash
 * with it but draws garbage); the crash fallback below catches what that scan could not see. The stand-in composer (native/hwc1fb, see TreeFixer.framebufferComposer) goes into every
 * 4.2 - 4.4 image first. A vendor-modified SurfaceFlinger (MediaTek's, for one) can call composer entry points the stand-in does
 * not have and dies with SIGSEGV right after it starts. When that happens before the system has booted, the stand-in is taken out
 * again and the system is restarted without it; a marker file in the image directory remembers the verdict, so the image keeps
 * running on the framebuffer HAL alone (the same way QemuFallback remembers the translator choice).
 *
 * To try the stand-in again on an image: delete the file "hwc-standin-off" from its directory.
 */
object HwcFallback {
    private const val MARKER = "hwc-standin-off"
    private const val NAME_STRING = "AEmulator framebuffer hwcomposer"

    private fun marker(paths: VmPaths) = File(paths.dir, MARKER)

    /** a surfaceflinger crashed with the stand-in in place: it stays out of this image */
    fun disabled(paths: VmPaths): Boolean = marker(paths).exists()

    fun disable(paths: VmPaths): Boolean = runCatching { marker(paths).writeText("1"); true }.getOrDefault(false)

    /** the stand-in composer of this engine (it carries its own name string), from this or an earlier build */
    fun isStandIn(f: File): Boolean = f.isFile && runCatching {
        !java.nio.file.Files.isSymbolicLink(f.toPath()) && String(f.readBytes(), Charsets.ISO_8859_1).contains(NAME_STRING)
    }.getOrDefault(false)

    /** the stand-in is in the guest's hw directory right now */
    fun installed(root: File): Boolean = isStandIn(File(root, "system/lib/hw/hwcomposer.default.so"))

    /**
     * Added for AEmulator Plus (2026-12-18). Engine asset of the HWC 1.2 composer (native/hwchal) that GuestVm / TreeFixer lay in
     * for a 64-bit firmware whose own SurfaceFlinger has been put back (GuestVm.useFirmwareSurfaceFlinger) on a kernel that ships no
     * composer of its own (API 21 - 25). The binary is the one of kernels 26 - 29 (hwc.c has no per-kernel code: it recognises the
     * engine gralloc's note by its tag).
     */
    const val FIRMWARE_SF_COMPOSER = "engines/n64-26/vendor#lib64#hw#hwcomposer.default.so"

    /** the guest path that composer goes to (libhardware looks in /vendor/lib64/hw before /system/lib64/hw) */
    const val FIRMWARE_SF_COMPOSER_NAME = "vendor#lib64#hw#hwcomposer.default.so"

    /** marker the SurfaceFlinger swap leaves in system/.aemu-parked */
    fun firmwareSfMarker(root: File) = File(root, "system/.aemu-parked/firmware-sf")

    /** a hwcomposer module a 64-bit SurfaceFlinger can load is in the tree (the board's own is parked at import, the engine's goes in per kernel) */
    fun hasComposer64(root: File): Boolean =
        listOf("system/lib64/hw", "vendor/lib64/hw", "system/vendor/lib64/hw", "odm/lib64/hw").any { dir ->
            File(root, dir).listFiles()?.any { it.isFile && it.name.startsWith("hwcomposer.") && it.name.endsWith(".so") } == true
        }

    /** SIGSEGV (139) or SIGABRT (134) of surfaceflinger: what the vendor-composer mismatch looks like */
    fun isCrashExit(code: Int): Boolean = code == 139 || code == 134

    /** Takes the stand-in out of the tree (the live module and the copy sanitize() parks); true when something was removed. */
    fun remove(root: File): Boolean {
        var removed = false
        File(root, "system/lib/hw/hwcomposer.default.so").takeIf { isStandIn(it) }?.let { removed = it.delete() || removed }
        File(root, "system/.aemu-parked/system#lib#hw#hwcomposer.default.so").takeIf { isStandIn(it) }?.let { removed = it.delete() || removed }
        return removed
    }
}
