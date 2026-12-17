package app.aemu.core

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SamsungDownloadableKeystoreParkTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun put(root: File, rel: String, text: String = "stub"): File =
        File(root, rel).apply { parentFile!!.mkdirs(); writeText(text) }

    @Test
    fun parksAppDirectoryAndRemovesDalvikCache() {
        val root = tmp.newFolder()
        put(root, "system/app/DownloadableKeystore/DownloadableKeystore.apk", "apk-bytes")
        put(root, "system/app/DownloadableKeystore/oat/arm64/DownloadableKeystore.odex", "odex-bytes")
        val dksDex = put(root, "data/dalvik-cache/arm64/system@app@DownloadableKeystore@DownloadableKeystore.apk@classes.dex")
        val otherDex = put(root, "data/dalvik-cache/arm64/system@app@OtherApp@OtherApp.apk@classes.dex")

        val moved = TreeFixer.parkSamsungDownloadableKeystore(root)

        assertEquals(1, moved)
        assertFalse(File(root, "system/app/DownloadableKeystore").exists())
        val parkedApk = File(root, "system/.aemu-parked/system#app#DownloadableKeystore/DownloadableKeystore.apk")
        assertTrue(parkedApk.isFile)
        assertEquals("apk-bytes", parkedApk.readText())
        assertTrue(File(root, "system/.aemu-parked/system#app#DownloadableKeystore/oat/arm64/DownloadableKeystore.odex").isFile)
        assertFalse(dksDex.exists())
        assertTrue(otherDex.exists())
    }

    @Test
    fun isIdempotentOnSubsequentRuns() {
        val root = tmp.newFolder()
        put(root, "system/app/DownloadableKeystore/DownloadableKeystore.apk", "original")

        assertEquals(1, TreeFixer.parkSamsungDownloadableKeystore(root))
        assertEquals(0, TreeFixer.parkSamsungDownloadableKeystore(root))
        assertEquals(
            "original",
            File(root, "system/.aemu-parked/system#app#DownloadableKeystore/DownloadableKeystore.apk").readText()
        )
    }

    @Test
    fun parksPrivAppAndFlatApkVariants() {
        val root = tmp.newFolder()
        put(root, "system/priv-app/DownloadableKeystore/DownloadableKeystore.apk", "priv-apk")
        put(root, "system/app/DownloadableKeystore.apk", "flat-apk")
        put(root, "system/app/DownloadableKeystore.odex", "flat-odex")
        val flatDex = put(root, "data/dalvik-cache/system@app@DownloadableKeystore.apk@classes.dex")

        val moved = TreeFixer.parkSamsungDownloadableKeystore(root)

        assertEquals(3, moved)
        assertTrue(File(root, "system/.aemu-parked/system#priv-app#DownloadableKeystore/DownloadableKeystore.apk").isFile)
        assertTrue(File(root, "system/.aemu-parked/system#app#DownloadableKeystore.apk").isFile)
        assertTrue(File(root, "system/.aemu-parked/system#app#DownloadableKeystore.odex").isFile)
        assertFalse(flatDex.exists())
    }

    @Test
    fun replacesStaleParkedCopyWhenRestoredByOta() {
        val root = tmp.newFolder()
        val oldParked = put(root, "system/.aemu-parked/system#app#DownloadableKeystore/DownloadableKeystore.apk", "old")
        oldParked.setWritable(false, false)
        put(root, "system/app/DownloadableKeystore/DownloadableKeystore.apk", "ota-new")

        val moved = TreeFixer.parkSamsungDownloadableKeystore(root)

        assertEquals(1, moved)
        assertFalse(File(root, "system/app/DownloadableKeystore").exists())
        assertEquals(
            "ota-new",
            File(root, "system/.aemu-parked/system#app#DownloadableKeystore/DownloadableKeystore.apk").readText()
        )
    }

    @Test
    fun noOpWhenDownloadableKeystoreIsAbsent() {
        val root = tmp.newFolder()
        put(root, "system/app/Settings/Settings.apk")

        assertEquals(0, TreeFixer.parkSamsungDownloadableKeystore(root))
        assertFalse(File(root, "system/.aemu-parked").exists())
    }
}
