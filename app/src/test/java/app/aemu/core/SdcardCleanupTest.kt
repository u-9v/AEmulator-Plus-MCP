package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SdcardCleanupTest {
    private fun tree(vararg installed: String): Pair<File, File> {
        val root = Files.createTempDirectory("guest").toFile()
        val card = Files.createTempDirectory("card").toFile()
        File(root, "data/system").mkdirs()
        File(root, "data/system/packages.list").writeText(installed.joinToString("\n") { "$it 10100 0 /data/user/0/$it default:targetSdkVersion=32 none 0 1 1" })
        return root to card
    }

    private fun dir(card: File, rel: String) = File(card, rel).apply { mkdirs(); File(this, "f").writeText("x") }

    @Test fun removeFoldersTakesAllThreeKinds() {
        val (_, card) = tree("a.b")
        for (k in listOf("data", "obb", "media")) dir(card, "Android/$k/com.termux")
        dir(card, "Android/data/com.other")
        assertEquals(3, SdcardCleanup.removeFolders(card, "com.termux").size)
        assertFalse(File(card, "Android/data/com.termux").exists())
        assertTrue(File(card, "Android/data/com.other").exists())
    }

    @Test fun removeFoldersRefusesNamesThatAreNotPackages() {
        val (_, card) = tree("a.b")
        dir(card, "Android/data/com.keep")
        assertTrue(SdcardCleanup.removeFolders(card, "../../DCIM").isEmpty())
        assertTrue(SdcardCleanup.removeFolders(card, "com.keep/..").isEmpty())
        assertTrue(File(card, "Android/data/com.keep").exists())
    }

    @Test fun sweepRemovesOnlyWhatTheGuestHadAndNoLongerHas() {
        val (root, card) = tree("com.installed")
        File(root, "data/system/graphicsstats/1/com.termux/1002").mkdirs()          // had it, uninstalled
        dir(card, "Android/data/com.termux")
        dir(card, "Android/data/com.installed")                                     // installed
        dir(card, "Android/data/com.game.staged")                                   // never in the guest: game data put there before the install
        val removed = SdcardCleanup.sweep(root, card) {}
        assertEquals(listOf("Android/data/com.termux"), removed)
        assertTrue(File(card, "Android/data/com.installed").exists())
        assertTrue(File(card, "Android/data/com.game.staged").exists())
    }

    @Test fun sweepDoesNothingWithoutAPackageList() {
        val root = Files.createTempDirectory("guest").toFile()
        val card = Files.createTempDirectory("card").toFile()
        File(root, "data/system/graphicsstats/1/com.termux").mkdirs()
        dir(card, "Android/data/com.termux")
        assertTrue(SdcardCleanup.sweep(root, card) {}.isEmpty())
        assertTrue(File(card, "Android/data/com.termux").exists())
    }
}
