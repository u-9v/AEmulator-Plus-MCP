package app.aemu.core

import java.io.File

/**
 * Added for AEmulator Plus (2026-12-17). MediaTek's "DRVB" platform check on ART firmware (Android 5.0+).
 *
 * MediaTek's frameworks ask the chip whether it really is a MediaTek chip before they hand out DRM keys, and the
 * question is answered by a pattern check in the chip's own library, not by a property: with the properties, the
 * cpuinfo and the soc0 of the right chip the check still fails here, because there is no MediaTek chip under the
 * emulator. When the check fails it does not simply report the failure: it writes 0xddeeaadd over the registers
 * and over the heap and jumps to that address, so the process dies with SIGSEGV.
 *
 * Where the check lives depends on the firmware. On Android 4.x it is com.mediatek.common.jpe.NativeCheck's
 * native half, libnativecheck-jni.so, and [MtkNativeCheckPatch] cuts the Java side of it (that patch is for Dalvik
 * only). On Android 5.0+ the Java class is gone and the check is reached from the DRM plug-in
 * (DrmMtkPlugIn: "onOpenDecryptSession() : This is not an MTK platform!"), and the library that carries it is
 * libnativecheck-jni.so together with the DRM libraries. The Masstel N660s (MT6735, Android 6.0) died that way:
 * drmserver crashed in its Binder_1 thread at 0xddeeaadd and system_server died with it, so zygote exited with 137.
 *
 * The check's own functions are local symbols of a stripped library, so they are often not in the symbol table at
 * all. [carriesCheck] therefore also looks at the strings the library carries, and [names] lists what was found,
 * so the log of the next run says what is there to patch.
 */
object MtkDrvbPolicy {
    /** The value MediaTek's DRVB check writes over the registers and the heap before it jumps there. */
    const val POISON = 0xddeeaaddL

    /**
     * The strings the check and the crash routine leave in the library (they name the functions).
     *
     * The wording of the rejection differs between the versions of the plug-in: the one of the Android 6.0
     * Masstel N660s logs "This is not a MTK platform!" (with an "a"), the older ones "This is not an MTK
     * platform!". Both are listed, and [failed] matches either of them.
     */
    val MARKERS = listOf(
        "CRE_PATTER", "drvb_crash", "DRVB POST PROCESS DONE", "drvb_f0",
        "not a MTK platform", "not an MTK platform",
    )

    /** The libraries that carry the check on the firmwares that have it. */
    val LIBRARIES = listOf("libmtk_drvb.so", "libnativecheck-jni.so", "libdrmmtkutil.so", "libdrmframework.so")

    /** The directories those libraries live in (a 64-bit firmware keeps them in the lib64 directories). */
    val DIRECTORIES = listOf(
        "system/lib", "system/lib64", "vendor/lib", "vendor/lib64",
        "system/vendor/lib", "system/vendor/lib64", "odm/lib", "odm/lib64",
    )

    /**
     * The entry points of the platform check: they have to report success, the way the check of a real chip does.
     * The names differ between the versions (sec_drv_base_check, mtk_drvb_basechk, platform_init, drvb_ext_input),
     * and the pattern check of libnativecheck-jni.so is reached through a JNI native (ncheckMtk) or a function whose
     * name says what it does (checkMtk, cre_pattern...).
     */
    fun checkName(n: String): Boolean {
        if (n in setOf("mtk_drvb_basechk", "platform_init", "platform_advchk", "drvb_ext_input")) return true
        return patternCheckName(n)
    }

    /**
     * The names that only MediaTek's DRVB code has, and that are therefore safe to stub in any library. The generic
     * ones of [checkName] (platform_init and the like) are left out on purpose: they are only known to be the check
     * in libmtk_drvb.so, and a library of the DRM framework may well have a function of that name.
     */
    fun patternCheckName(n: String): Boolean {
        val l = n.lowercase()
        if (l.startsWith("mtk_drvb_") && (l.contains("check") || l.contains("chk"))) return true
        if (l.startsWith("sec_drv_base_check")) return true
        if (l.startsWith("drvb_") && (l.contains("check") || l.contains("chk"))) return true
        if (l.contains("checkmtk") || l.contains("mtkcheck")) return true
        if (l.startsWith("java_") && l.contains("ncheck")) return true
        if (l.contains("cre_pattern") || l.contains("crepattern")) return true
        return false
    }

    /** The routines that wreck the calling process when the check fails (named "crash" or "crack"). */
    fun crashName(n: String): Boolean {
        val l = n.lowercase()
        return l.contains("drvb_crash") || l.contains("crack_heap")
    }

    /**
     * Whether the guest log shows MediaTek's DRVB check failing.
     *
     * The plug-in of the Android 6.0 Masstel N660s writes "This is not a MTK platform!", the older ones
     * "This is not an MTK platform!", and both the MediaTek plug-in (DrmMtkPlugIn) and the CTA one (DrmCtaPlugIn)
     * write it, so the wording is matched loosely on the "not a(n) MTK platform" part.
     */
    fun failed(log: String): Boolean =
        REJECTED.containsMatchIn(log) || log.contains("[DRVB]") ||
            log.contains("CRE_PATTER") || log.contains("DRVB POST PROCESS DONE") ||
            log.contains("drvb_crash") || log.contains("error - not mtk")

    /** The rejection of the check, in the wordings the versions of the plug-in use. */
    private val REJECTED = Regex("""not an? MTK platform""", RegexOption.IGNORE_CASE)

    /** Whether the file carries the DRVB check (its strings say so even when its symbols are not visible). */
    fun carriesCheck(f: File): Boolean {
        if (!f.isFile) return false
        val d = runCatching { f.readBytes() }.getOrNull() ?: return false
        return carriesCheck(d)
    }

    /** The same for the bytes of the file. */
    fun carriesCheck(d: ByteArray): Boolean {
        if (d.isEmpty()) return false
        val text = String(d, Charsets.ISO_8859_1)
        return MARKERS.any { text.contains(it) }
    }

    /** The names of the DRVB-like functions of the file that are in its symbol table (an empty list when none are). */
    fun names(f: File): List<String> {
        if (!f.isFile) return emptyList()
        val d = runCatching { f.readBytes() }.getOrNull() ?: return emptyList()
        val syms = ElfPatch.symbolsMatching(d, includeSymtab = true) {
            val l = it.lowercase()
            l.contains("drvb") || l.contains("checkmtk") || l.contains("ncheck") || l.contains("cre_pattern")
        } ?: return emptyList()
        return syms.keys.sorted()
    }
}
