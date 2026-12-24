package app.aemu.core

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import org.junit.Assert.*
import org.junit.Test

class SymlinkLoopsTest {
    private fun fixture(test: (File) -> Unit) {
        val root = Files.createTempDirectory("aemu-symlink-loops").toFile()
        try {
            test(root)
        } finally {
            // Delete symlinks explicitly first so recursive delete never follows a directory symlink on any OS.
            root.walkBottomUp().forEach { f ->
                runCatching { Files.deleteIfExists(f.toPath()) }
            }
        }
    }

    private fun ln(root: File, rel: String, target: String): File {
        val f = File(root, rel)
        f.parentFile?.mkdirs()
        Files.createSymbolicLink(f.toPath(), Paths.get(target))
        return f
    }

    private fun put(root: File, rel: String, text: String): File =
        File(root, rel).apply { parentFile?.mkdirs(); writeText(text) }

    @Test
    fun samsungS20OdmVendorLoopIsBroken() = fixture { root ->
        val odmSubdirs = listOf(
            "app", "bin", "etc", "firmware", "framework",
            "lib", "lib64", "overlay", "priv-app", "usr"
        )
        File(root, "odm").mkdirs()
        for (d in odmSubdirs) ln(root, "odm/$d", "../vendor/odm/$d")
        ln(root, "vendor/odm", "../odm")
        ln(root, "odm_dlkm/etc", "../odm/odm_dlkm/etc")
        ln(root, "system/vendor", "../vendor")
        put(root, "vendor/etc/vintf/manifest.xml", "<manifest/>")

        assertTrue(SymlinkLoops.isLoop(root, File(root, "odm/etc")))
        assertFalse(SymlinkLoops.isLoop(root, File(root, "vendor/odm")))
        assertFalse(SymlinkLoops.isLoop(root, File(root, "odm_dlkm/etc")))
        assertFalse(SymlinkLoops.isLoop(root, File(root, "system/vendor")))

        val logs = ArrayList<String>()
        assertEquals(odmSubdirs.size, SymlinkLoops.repair(root) { logs += it })
        assertTrue(logs.any { it.contains("10 looping link(s) removed") && it.contains("odm/etc") })

        for (d in odmSubdirs) {
            assertFalse("odm/$d should be removed", Files.exists(File(root, "odm/$d").toPath(), LinkOption.NOFOLLOW_LINKS))
        }
        assertTrue(Files.isDirectory(File(root, "odm").toPath(), LinkOption.NOFOLLOW_LINKS))
        assertTrue(Files.isSymbolicLink(File(root, "vendor/odm").toPath()))
        assertTrue(Files.isSymbolicLink(File(root, "odm_dlkm/etc").toPath()))
        assertTrue(Files.isSymbolicLink(File(root, "system/vendor").toPath()))
        assertEquals("<manifest/>", File(root, "vendor/etc/vintf/manifest.xml").readText())

        // Idempotent on second boot
        assertEquals(0, SymlinkLoops.repair(root))
    }

    @Test
    fun directMutualPartitionLoopIsBroken() = fixture { root ->
        ln(root, "odm", "vendor/odm")
        ln(root, "vendor/odm", "../odm")

        assertTrue(SymlinkLoops.isLoop(root, File(root, "odm")))
        assertTrue(SymlinkLoops.isLoop(root, File(root, "vendor/odm")))

        assertEquals(1, SymlinkLoops.repair(root))
        assertFalse(SymlinkLoops.isLoop(root, File(root, "odm")))
        assertFalse(SymlinkLoops.isLoop(root, File(root, "vendor/odm")))
        assertEquals(0, SymlinkLoops.repair(root))
    }

    @Test
    fun realFilesInOdmStayReachableThroughVendorOdm() = fixture { root ->
        put(root, "odm/build.prop", "ro.odm.build=1\n")
        ln(root, "odm/etc", "../vendor/odm/etc")
        ln(root, "vendor/odm", "../odm")

        assertEquals(1, SymlinkLoops.repair(root))
        assertFalse(Files.isSymbolicLink(File(root, "odm/etc").toPath()))
        assertTrue(Files.isSymbolicLink(File(root, "vendor/odm").toPath()))
        assertEquals("ro.odm.build=1\n", File(root, "vendor/odm/build.prop").readText())
    }

    @Test
    fun validAndDanglingSymlinksAreLeftAlone() = fixture { root ->
        put(root, "vendor/odm/etc/vintf/manifest.xml", "<manifest/>")
        ln(root, "odm/etc", "../vendor/odm/etc")
        File(root, "system/lib64").mkdirs()
        ln(root, "system/lib64/arm64", ".")
        put(root, "real_v/b", "ok")
        ln(root, "v", "real_v")
        ln(root, "real_v/a", "../v/b")
        ln(root, "vendor/etc/vintf/manifest/telephony.xml", "/proc/oplusVersion/telephony.xml")

        assertFalse(SymlinkLoops.isLoop(root, File(root, "odm/etc")))
        assertFalse(SymlinkLoops.isLoop(root, File(root, "system/lib64/arm64")))
        assertFalse(SymlinkLoops.isLoop(root, File(root, "real_v/a")))
        assertFalse(SymlinkLoops.isLoop(root, File(root, "vendor/etc/vintf/manifest/telephony.xml")))
        assertEquals(0, SymlinkLoops.repair(root))
        assertTrue(Files.isSymbolicLink(File(root, "odm/etc").toPath()))
        assertTrue(Files.isSymbolicLink(File(root, "system/lib64/arm64").toPath()))
        assertTrue(Files.isSymbolicLink(File(root, "real_v/a").toPath()))
        assertTrue(Files.isSymbolicLink(File(root, "vendor/etc/vintf/manifest/telephony.xml").toPath()))
    }

    @Test
    fun breakLoopRemovesCycleMemberNotBystander() = fixture { root ->
        ln(root, "odm/etc", "../vendor/odm/etc")
        ln(root, "vendor/odm", "../odm")
        val bystander = ln(root, "etc/odm_vintf", "../odm/etc/vintf")

        val victim = SymlinkLoops.breakLoop(root, bystander)
        assertNotNull(victim)
        assertEquals(File(root, "odm/etc").toPath().normalize(), victim!!.toPath().normalize())
        assertTrue(Files.isSymbolicLink(bystander.toPath()))
        assertTrue(Files.isSymbolicLink(File(root, "vendor/odm").toPath()))
        assertFalse(Files.isSymbolicLink(File(root, "odm/etc").toPath()))
        assertFalse(SymlinkLoops.isLoop(root, bystander))
    }

    @Test
    fun vintfManifestSymlinkCyclesAreRemoved() = fixture { root ->
        ln(root, "vendor/etc/vintf/manifest/self.xml", "self.xml")
        ln(root, "vendor/etc/vintf/manifest/a.xml", "b.xml")
        ln(root, "vendor/etc/vintf/manifest/b.xml", "a.xml")
        put(root, "vendor/etc/vintf/manifest/good.xml", "<manifest/>")

        assertEquals(2, SymlinkLoops.repair(root))
        assertFalse(Files.isSymbolicLink(File(root, "vendor/etc/vintf/manifest/self.xml").toPath()))
        assertFalse(SymlinkLoops.isLoop(root, File(root, "vendor/etc/vintf/manifest/a.xml")))
        assertFalse(SymlinkLoops.isLoop(root, File(root, "vendor/etc/vintf/manifest/b.xml")))
        assertEquals("<manifest/>", File(root, "vendor/etc/vintf/manifest/good.xml").readText())
    }

    @Test
    fun absoluteGuestSymlinkLoopIsBrokenInsideGuestRoot() = fixture { root ->
        ln(root, "odm/etc", "/vendor/odm/etc")
        ln(root, "vendor/odm", "/odm")

        assertTrue(SymlinkLoops.isLoop(root, File(root, "odm/etc")))
        assertEquals(1, SymlinkLoops.repair(root))
        assertFalse(Files.isSymbolicLink(File(root, "odm/etc").toPath()))
        assertTrue(Files.isSymbolicLink(File(root, "vendor/odm").toPath()))
    }
}
