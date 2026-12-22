package app.aemu.core

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class KaiOsTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun put(root: File, path: String, text: String = "x") { File(root, path).also { it.parentFile.mkdirs() }.writeText(text) }

    /** The files of the Nokia 2780 Flip tree (00.2238.20.13) that decide. */
    private fun kaios3(): File = tmp.newFolder().also { r ->
        put(r, "system/b2g/b2g"); put(r, "system/b2g/libxul.so")
        put(r, "system/b2g/application.ini", "[App]\nVendor=KAIOS\nName=b2g\nVersion=84.0.3\n")
        put(r, "system/b2g/platform.ini", "[Build]\nMilestone=84.0.3\n")
        put(r, "system/bin/b2g.sh"); put(r, "system/bin/hwservicemanager"); put(r, "system/bin/api-daemon.sh")
        for (n in KaiOs.SUPPORT) put(r, "system/bin/$n")
        put(r, "system/usr/keylayout/x.kl")
    }

    private fun firefox(): File = tmp.newFolder().also { r ->
        put(r, "system/b2g/b2g"); put(r, "system/b2g/libxul.so")
        put(r, "system/b2g/application.ini", "[App]\nVendor=Mozilla\nVersion=18.0\n")
    }

    @Test fun recognisesKaiOs3AndNotAsFirefoxOs() {
        val r = kaios3()
        assertTrue(KaiOs.isKaiOs(r)); assertTrue(KaiOs.isTreble(r))
        assertFalse(FirefoxOs.isFirefoxOs(r))
        assertEquals("KaiOS 3.0", KaiOs.skin(r))
    }

    @Test fun firefoxOsIsNotKaiOs() {
        val r = firefox()
        assertFalse(KaiOs.isKaiOs(r)); assertNull(KaiOs.skin(r)); assertTrue(FirefoxOs.isFirefoxOs(r))
    }

    @Test fun kaios2StaysOnTheFirefoxPath() {
        val r = firefox().also { put(it, "system/b2g/application.ini", "[App]\nVendor=KAIOS\nVersion=48.0\n") }
        assertTrue(KaiOs.isKaiOs(r)); assertFalse(KaiOs.isTreble(r)); assertTrue(FirefoxOs.isFirefoxOs(r))
        assertEquals("KaiOS 2.5", KaiOs.skin(r))
    }

    @Test fun planDropsZygoteAndSurfaceFlingerAndEndsWithGecko() {
        val r = kaios3()
        fun s(n: String) = GuestService(n, listOf("/system/bin/$n"))
        val names = KaiOs.plan(r, listOf(s("servicemanager"), s("surfaceflinger"), s("zygote"), s("audioserver"))).map { it.name }
        assertEquals(listOf("servicemanager", "audioserver", "fakeappops", "gonkservices", "gonksched", "api-daemon", "b2g"), names)
    }

    @Test fun planPutsStandInsBehindServiceManager() {
        val r = kaios3().also { put(it, KaiOs.STUB_PATH, "x") }
        fun s(n: String) = GuestService(n, listOf("/system/bin/$n"))
        val names = KaiOs.plan(r, listOf(s("servicemanager"), s("apexd"))).map { it.name }
        assertEquals(listOf("servicemanager", "aemu-vold", "aemu-wificond", "aemu-imsservicemanager", "apexd"), names.take(5))
    }

    @Test fun touchLayoutHasNoDuplicateCodes() {
        val t = KaiOs.touchLayout("key 158 BACK WAKE\nkey 357 X\nkey 232 DPAD_CENTER\n")
        val codes = t.lines().filter { it.startsWith("key ") }.map { it.split(' ')[1] }
        assertEquals(codes.size, codes.toSet().size)
        assertTrue(t.contains("key 158 DEL")); assertTrue(t.contains("key 358 SOFT_RIGHT"))
    }

    @Test fun keyLayoutIsInstalledOnce() {
        val r = kaios3()
        assertEquals(1, KaiOs.installKeyLayout(r)); assertEquals(0, KaiOs.installKeyLayout(r))
    }

    @Test fun planKeepsCameraServerSoGeckoCanFindMediaCamera() {
        val r = kaios3()
        fun s(n: String) = GuestService(n, listOf("/system/bin/$n"))
        val names = KaiOs.plan(r, listOf(s("servicemanager"), s("cameraserver"), s("qseecom-service"))).map { it.name }
        assertTrue(names.contains("cameraserver"))
        assertFalse(names.contains("qseecom-service"))
    }

    @Test fun plainGrallocReplacesTheWrapperAndIsIdempotent() {
        val r = tmp.newFolder()
        put(r, KaiOs.PLAIN_GRALLOC, "p".repeat(5000)); put(r, KaiOs.GRALLOC, "wrapper")
        assertTrue(KaiOs.plainGralloc(r))
        assertEquals("p".repeat(5000), File(r, KaiOs.GRALLOC).readText())
        assertTrue(KaiOs.plainGralloc(r))
        assertFalse(File(r, "vendor/lib/hw/.gralloc.default.so.tmp").exists())
    }

    @Test fun plainGrallocNeedsTheAospModule() {
        val r = tmp.newFolder().also { put(it, KaiOs.GRALLOC, "wrapper") }
        assertFalse(KaiOs.plainGralloc(r))
        assertEquals("wrapper", File(r, KaiOs.GRALLOC).readText())
    }
}
