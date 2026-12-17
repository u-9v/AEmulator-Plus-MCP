package app.aemu.core

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FirefoxOsTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun put(root: File, path: String, text: String = "x") {
        File(root, path).also { it.parentFile.mkdirs() }.writeText(text)
    }

    /** The files of the ZTE Open V1.1.0B01 tree that decide: Gecko's launcher and library, its two .ini files, the start script. */
    private fun ffos(script: Boolean = true, milestone: String? = "18.1"): File = tmp.newFolder().also { r ->
        put(r, "system/b2g/b2g")
        put(r, "system/b2g/libxul.so")
        put(r, "system/b2g/application.ini", "[App]\nVendor=Mozilla\nName=B2G\nVersion=18.0\nBuildID=20131204161642\n")
        if (milestone != null) put(r, "system/b2g/platform.ini", "[Build]\nBuildID=20131204161642\nMilestone=$milestone\n")
        if (script) put(r, "system/bin/b2g.sh", "#!/system/bin/sh\nexec /system/b2g/b2g\n")
        put(r, "system/build.prop", "ro.build.version.sdk=15\n")
    }

    private fun android(): File = tmp.newFolder().also { r ->
        put(r, "system/framework/framework.jar")
        put(r, "system/bin/app_process")
        put(r, "system/build.prop", "ro.build.version.sdk=19\n")
    }

    @Test fun recognisesTheZteOpenTree() {
        assertTrue(FirefoxOs.isFirefoxOs(ffos()))
    }

    @Test fun anAndroidTreeIsNotFirefoxOs() {
        val r = android()
        assertFalse(FirefoxOs.isFirefoxOs(r))
        assertNull(FirefoxOs.skin(r))
        assertNull(FirefoxOs.service(r))
    }

    @Test fun anEmptyTreeAndALauncherWithoutItsLibrariesAreNotFirefoxOs() {
        assertFalse(FirefoxOs.isFirefoxOs(tmp.newFolder()))
        val r = tmp.newFolder().also { put(it, "system/b2g/b2g") }
        assertFalse(FirefoxOs.isFirefoxOs(r))
    }

    @Test fun applicationIniAloneIsEnoughWithTheLauncher() {
        val r = tmp.newFolder().also { put(it, "system/b2g/b2g"); put(it, "system/b2g/application.ini", "[App]\nVersion=26.0\n") }
        assertTrue(FirefoxOs.isFirefoxOs(r))
        assertEquals("Firefox OS 1.2", FirefoxOs.skin(r))
    }

    @Test fun skinNamesTheReleaseFromTheGeckoMilestone() {
        assertEquals("Firefox OS 1.1", FirefoxOs.skin(ffos(milestone = "18.1")))
        assertEquals("Firefox OS 1.0", FirefoxOs.skin(ffos(milestone = "18.0")))
        assertEquals("Firefox OS 1.4", FirefoxOs.skin(ffos(milestone = "30.0")))
        assertEquals("Firefox OS 2.2", FirefoxOs.skin(ffos(milestone = "37.0a1")))
    }

    @Test fun skinFallsBackToApplicationIniAndThenToThePlainName() {
        // no platform.ini: application.ini's Version (18.0) names the release
        assertEquals("Firefox OS 1.0", FirefoxOs.skin(ffos(milestone = null)))
        // a milestone that is not on a Firefox OS train
        assertEquals("Firefox OS", FirefoxOs.skin(ffos(milestone = "99.0")))
        // no ini file says anything
        val r = tmp.newFolder().also { put(it, "system/b2g/b2g"); put(it, "system/b2g/libxul.so") }
        assertEquals("Firefox OS", FirefoxOs.skin(r))
    }

    @Test fun releaseForKnowsTheTrainsAndRejectsGarbage() {
        assertEquals("1.1", FirefoxOs.releaseFor("18.1"))
        assertEquals("1.2", FirefoxOs.releaseFor("26.0"))
        assertEquals("1.3", FirefoxOs.releaseFor("28.0"))
        assertEquals("2.0", FirefoxOs.releaseFor("32.0"))
        assertEquals("2.5", FirefoxOs.releaseFor("44.0"))
        assertNull(FirefoxOs.releaseFor("27.0"))
        assertNull(FirefoxOs.releaseFor("abc"))
        assertNull(FirefoxOs.releaseFor(""))
        assertNull(FirefoxOs.releaseFor(null))
    }

    @Test fun parseIniReadsFlatKeysAndSkipsSectionsAndComments() {
        val m = FirefoxOs.parseIni("; c\n# c\n[Build]\nMilestone = 18.1 \n\n[App]\nName=B2G\nMilestone=other\nbroken line\n=novalue\n")
        assertEquals("18.1", m["Milestone"])   // the first of a repeated key wins
        assertEquals("B2G", m["Name"])
        assertEquals(2, m.size)
    }

    @Test fun skinPredicateMatchesOnlyTheFirefoxNames() {
        assertTrue(FirefoxOs.isSkin("Firefox OS"))
        assertTrue(FirefoxOs.isSkin("Firefox OS 1.1"))
        assertFalse(FirefoxOs.isSkin("AOSP"))
        assertFalse(FirefoxOs.isSkin(null))
    }

    @Test fun serviceStartsTheScriptInitStarts() {
        val s = FirefoxOs.service(ffos())!!
        assertEquals("b2g", s.name)
        assertEquals(listOf("/system/bin/b2g.sh"), s.argv)
        assertEquals(0, s.uid)
        assertEquals(0, s.gid)
    }

    @Test fun serviceWithoutTheScriptSetsTheSameEnvironmentInline() {
        val s = FirefoxOs.service(ffos(script = false))!!
        assertEquals(listOf("/system/bin/sh", "-c"), s.argv.take(2))
        val cmd = s.argv[2]
        assertTrue(cmd, cmd.contains("LD_PRELOAD=/system/b2g/libmozglue.so"))
        assertTrue(cmd, cmd.contains("LD_LIBRARY_PATH=/vendor/lib:/system/lib:/system/b2g"))
        assertTrue(cmd, cmd.contains("GRE_HOME=/system/b2g"))
        assertTrue(cmd, cmd.endsWith("exec /system/b2g/b2g"))
    }

    @Test fun mediaserverOnlyWhenTheTreeHasIt() {
        val r = ffos()
        assertNull(FirefoxOs.mediaserver(r))
        put(r, "system/bin/mediaserver")
        val m = FirefoxOs.mediaserver(r)!!
        assertEquals("mediaserver", m.name)
        assertEquals(listOf("/system/bin/mediaserver"), m.argv)
        assertTrue(m.optional)
    }

    @Test fun fakepermOnlyWhenTheTreeHasIt() {
        val r = ffos()
        assertNull(FirefoxOs.fakeperm(r))
        put(r, "system/bin/fakeperm")
        val f = FirefoxOs.fakeperm(r)!!
        assertEquals("fakeperm", f.name)
        assertEquals(listOf("/system/bin/fakeperm"), f.argv)
        assertTrue(f.optional)
    }

    @Test fun aFirefoxTreeIsFrameworklessForTheNativeBoot() {
        // the boot path (GuestVm.nativeBoot) needs both: no framework.jar and a Firefox OS tree
        val r = ffos()
        assertTrue(MmiBoot.frameworkless(r))
        assertTrue(FirefoxOs.isFirefoxOs(r))
        assertFalse(MmiBoot.frameworkless(android()))
    }

    @Test fun defaultScreenIsTheHvgaOfThePhonesItWasMadeFor() {
        assertEquals(320, FirefoxOs.DEFAULT_WIDTH)
        assertEquals(480, FirefoxOs.DEFAULT_HEIGHT)
        assertEquals(160, FirefoxOs.DEFAULT_DENSITY)
    }

    @Test fun fb0PanelSizeGivesExactlyTheChosenDensity() {
        // the real ZTE Open: 320x480 at 165 dpi; Gecko's DPI is width_px * 25.4 / width_mm
        val env = FirefoxOs.displayEnv(320, 480, 165)
        assertEquals("49", env["GUEST_FB_MM_W"])
        assertEquals("74", env["GUEST_FB_MM_H"])
        assertEquals(165.0, 320 * 25.4 / 49, 1.5)
        assertEquals(165.0, 480 * 25.4 / 74, 1.5)
        assertEquals("1", FirefoxOs.displayEnv(1, 1, 960)["GUEST_FB_MM_W"]) // never 0
    }

    @Test fun prefsBlockIsWrittenOnceAndCanBeLeftOut() {
        val r = ffos()
        put(r, "system/b2g/defaults/pref/user.js", "pref(\"a\", 1);\n")
        assertTrue(FirefoxOs.pinPrefs(r))
        assertTrue(FirefoxOs.pinPrefs(r))
        val f = File(r, "system/b2g/defaults/pref/user.js").readText()
        assertTrue(f.startsWith("pref(\"a\", 1);"))
        assertEquals(1, Regex("dom\\.ipc\\.tabs\\.disabled").findAll(f).count())
        assertTrue(FirefoxOs.pinPrefs(r, keepOop = true))
        assertEquals("pref(\"a\", 1);\n", File(r, "system/b2g/defaults/pref/user.js").readText())
    }
}
