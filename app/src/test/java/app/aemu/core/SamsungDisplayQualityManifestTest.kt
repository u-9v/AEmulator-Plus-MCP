package app.aemu.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-12-22: Samsung SM-A276U (One UI 8.5, Android 16 / API 36). DisplayQuality-hal completes init and only aborts in
 * AServiceManager_addService when its VINTF fragment is parked, leaving system_server's main thread blocked forever in
 * SemDisplayQualityAidlClient.<init> -> ServiceManager.waitForService(...ISehDisplayQuality/default) until Watchdog kills it.
 */
class SamsungDisplayQualityManifestTest {
    @Test fun keepsSamsungDisplayQualityFragmentsOnSamsungFirmware() {
        assertTrue(TreeFixer.keepSamsungDisplayQualityFragment("vendor.samsung.hardware.displayquality-default.xml", samsung = true))
        assertTrue(TreeFixer.keepSamsungDisplayQualityFragment("vendor.samsung.hardware.displayquality-service.xml", samsung = true))
    }

    @Test fun doesNotKeepOnNonSamsungFirmware() {
        assertFalse(TreeFixer.keepSamsungDisplayQualityFragment("vendor.samsung.hardware.displayquality-default.xml", samsung = false))
    }

    @Test fun doesNotKeepUnrelatedVendorFragments() {
        assertFalse(TreeFixer.keepSamsungDisplayQualityFragment("vendor.samsung.hardware.kg30-manifest.xml", samsung = true))
        assertFalse(TreeFixer.keepSamsungDisplayQualityFragment("vendor.qti.hardware.display.composer-service.xml", samsung = true))
        assertFalse(TreeFixer.keepSamsungDisplayQualityFragment("displayquality.xml", samsung = true))
    }
}
