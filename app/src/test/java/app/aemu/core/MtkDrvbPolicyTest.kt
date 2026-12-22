package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MediaTek's DRVB platform check (issue #251: the Masstel N660s, MT6735, Android 6.0). The check asks the chip
 * something only a real MediaTek chip answers and punishes the process with 0xddeeaadd when the answer is wrong.
 */
class MtkDrvbPolicyTest {
    @Test fun thePoisonValueIsTheOneTheCheckWrites() {
        assertEquals(0xddeeaaddL, MtkDrvbPolicy.POISON)
    }

    @Test fun findsTheCheckEntryPointsOfTheKnownVersions() {
        assertTrue(MtkDrvbPolicy.checkName("sec_drv_base_check"))
        assertTrue(MtkDrvbPolicy.checkName("mtk_drvb_basechk"))
        assertTrue(MtkDrvbPolicy.checkName("platform_init"))
        assertTrue(MtkDrvbPolicy.checkName("platform_advchk"))
        assertTrue(MtkDrvbPolicy.checkName("drvb_ext_input"))
        assertTrue(MtkDrvbPolicy.checkName("mtk_drvb_do_check"))
        assertTrue(MtkDrvbPolicy.checkName("drvb_check_platform"))
    }

    @Test fun findsThePatternCheckOfTheNativeCheckLibrary() {
        // the JNI native of com.mediatek.common.jpe.NativeCheck and the names the check goes by
        assertTrue(MtkDrvbPolicy.checkName("Java_com_mediatek_common_jpe_NativeCheck_ncheckMtk"))
        assertTrue(MtkDrvbPolicy.checkName("ncheckMtk"))
        assertTrue(MtkDrvbPolicy.checkName("checkMtk"))
        assertTrue(MtkDrvbPolicy.checkName("cre_pattern_verify"))
    }

    @Test fun leavesTheOtherFunctionsAlone() {
        assertFalse(MtkDrvbPolicy.checkName("sec_drv_base_sign"))
        assertFalse(MtkDrvbPolicy.checkName("mtk_drvb_respond"))
        assertFalse(MtkDrvbPolicy.checkName("Java_com_mediatek_common_jpe_NativeCheck_other"))
        assertFalse(MtkDrvbPolicy.checkName("strcmp"))
    }

    @Test fun theGenericNamesAreOnlyUsedInTheLibraryThatHasThem() {
        // platform_init is the check in libmtk_drvb.so, but a library of the DRM framework may have a function of that
        // name too, so it is not stubbed there
        assertTrue(MtkDrvbPolicy.checkName("platform_init"))
        assertFalse(MtkDrvbPolicy.patternCheckName("platform_init"))
        assertFalse(MtkDrvbPolicy.patternCheckName("platform_advchk"))
        assertTrue(MtkDrvbPolicy.patternCheckName("sec_drv_base_check"))
        assertTrue(MtkDrvbPolicy.patternCheckName("drvb_check_platform"))
        assertTrue(MtkDrvbPolicy.patternCheckName("ncheckMtk"))
    }

    @Test fun findsTheCrashRoutines() {
        assertTrue(MtkDrvbPolicy.crashName("drvb_crash_heap"))
        assertTrue(MtkDrvbPolicy.crashName("drvb_crash"))
        assertTrue(MtkDrvbPolicy.crashName("drvb_crack_heap"))
        assertFalse(MtkDrvbPolicy.crashName("drvb_f0"))
        assertFalse(MtkDrvbPolicy.crashName("sec_drv_base_check"))
    }

    @Test fun readsTheFailureFromTheGuestLog() {
        assertTrue(MtkDrvbPolicy.failed("E DrmMtkPlugIn: onOpenDecryptSession() : This is not an MTK platform!"))
        assertTrue(MtkDrvbPolicy.failed("D [DRVB] drvb_f0: CRE_PATTER_2 verify fail DRVB(0x6014)"))
        assertTrue(MtkDrvbPolicy.failed("E JpeException: error - not mtk"))
        assertFalse(MtkDrvbPolicy.failed("I Zygote: Process 8079 exited due to signal (11)"))
        assertFalse(MtkDrvbPolicy.failed(""))
    }

    @Test fun theRejectionIsRecognizedInTheWordingsOfTheVersions() {
        // the plug-in of the Android 6.0 Masstel N660s (issue #251) writes "not a MTK", the older ones "not an MTK"
        assertTrue(MtkDrvbPolicy.failed("E DrmMtkPlugIn: onOpenDecryptSession() : This is not a MTK platform!"))
        assertTrue(MtkDrvbPolicy.failed("E DrmCtaPlugIn: [ERROR]onOpenDecryptSession() : This is not a MTK platform!"))
        assertTrue(MtkDrvbPolicy.failed("E DrmMtkPlugIn: onOpenDecryptSession() : This is not an MTK platform!"))
        assertTrue(MtkDrvbPolicy.failed("E DrmMtkPlugIn: onOpenDecryptSession() : this is not a mtk platform!"))
        // the marker of the library is the same text
        assertTrue(MtkDrvbPolicy.carriesCheck("xxxnot a MTK platformxxx".toByteArray()))
    }

    @Test fun seesTheCheckInALibraryByItsStrings() {
        // a stripped library keeps its functions out of the symbol table, but the strings of the check are in it
        val lib = "[DRVB] drvb_f0: CRE_PATTER_2 verify fail DRVB(0x6014)".toByteArray(Charsets.ISO_8859_1)
        assertTrue(MtkDrvbPolicy.carriesCheck(lib))
        assertFalse(MtkDrvbPolicy.carriesCheck(ByteArray(0)))
        assertFalse(MtkDrvbPolicy.carriesCheck("libc.so".toByteArray(Charsets.ISO_8859_1)))
    }

    @Test fun theLibrariesAndTheDirectoriesAreTheOnesThatCarryIt() {
        assertTrue(MtkDrvbPolicy.LIBRARIES.contains("libnativecheck-jni.so"))
        assertTrue(MtkDrvbPolicy.LIBRARIES.contains("libmtk_drvb.so"))
        assertTrue(MtkDrvbPolicy.LIBRARIES.contains("libdrmmtkutil.so"))
        assertTrue(MtkDrvbPolicy.DIRECTORIES.contains("system/lib"))
        assertTrue(MtkDrvbPolicy.DIRECTORIES.contains("system/lib64"))
        assertTrue(MtkDrvbPolicy.DIRECTORIES.contains("vendor/lib64"))
    }
}
