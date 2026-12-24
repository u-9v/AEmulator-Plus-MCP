package app.aemu.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** DEXP A555 (Unisoc ums312, Android 11, 32-bit): the boot hung on keymaster@4.0 and memtrack. */
class UnisocHalTest {
    @Test
    fun vendorPrefixedImplsAreHidlImpls() {
        for (n in listOf("thermal@2.0", "boot@1.1", "cplog_connmgr@1.0", "log@1.0", "network@1.0"))
            assertTrue(n, TreeFixer.HIDL_IMPL.matches("vendor.sprd.hardware.$n-impl.so"))
        assertTrue(TreeFixer.HIDL_IMPL.matches("android.hardware.keymaster@3.0-impl.so"))
        assertTrue(TreeFixer.HIDL_IMPL.matches("motorola.hardware.audio@2.0-impl.so"))
        assertFalse(TreeFixer.HIDL_IMPL.matches("enhance.ums312.so"))
    }

    @Test
    fun unisocKeymasterNeedsTheTee() {
        assertTrue(TreeFixer.TEE_HAL_SERVICE.matches("android.hardware.keymaster@4.1-unisoc.service"))
        assertTrue(TreeFixer.TEE_HAL_SERVICE.matches("android.hardware.keymaster@4.0-service.amlogic"))
        assertFalse(TreeFixer.TEE_HAL_SERVICE.matches("android.hardware.keymaster@3.0-service"))
        // Unisoc's other "-unisoc" services are not secure-world ones
        assertFalse(TreeFixer.TEE_HAL_SERVICE.matches("android.hardware.bluetooth@1.1-service.unisoc"))
    }
}
