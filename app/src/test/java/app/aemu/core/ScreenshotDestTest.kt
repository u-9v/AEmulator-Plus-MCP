package app.aemu.core

import org.junit.Assert.*
import org.junit.Test

/**
 * Added for AEmulator Plus X (2026-12-17): the screenshot destination setting.
 */
class ScreenshotDestTest {

    @Test fun emptyIsTheDefault() {
        assertEquals(ScreenshotDest.DEFAULT, ScreenshotDest.normalize(null))
        assertEquals(ScreenshotDest.DEFAULT, ScreenshotDest.normalize(""))
        assertEquals(ScreenshotDest.DEFAULT, ScreenshotDest.normalize("   "))
        // the default follows the app settings
        assertNull(ScreenshotDest.picturesPath(""))
        assertFalse(ScreenshotDest.isCard(""))
        assertTrue(ScreenshotDest.isCard("card"))
        assertEquals(ScreenshotDest.CARD, ScreenshotDest.normalize("CARD"))
        assertNull(ScreenshotDest.picturesPath("card"))
    }

    @Test fun theSpecialValues() {
        assertEquals(ScreenshotDest.OFF, ScreenshotDest.normalize("none"))
        assertEquals(ScreenshotDest.OFF, ScreenshotDest.normalize("NONE"))
        assertEquals(ScreenshotDest.MACHINE, ScreenshotDest.normalize("machine"))
        assertEquals(ScreenshotDest.PUBLIC, ScreenshotDest.normalize("public"))
        assertTrue(ScreenshotDest.isOff("none"))
        assertFalse(ScreenshotDest.isOff(""))
        assertTrue(ScreenshotDest.isMachine("machine"))
        assertFalse(ScreenshotDest.isMachine("none"))
        assertTrue(ScreenshotDest.isPublic("public"))
        assertFalse(ScreenshotDest.isPublic("machine"))
        // neither of them goes to the phone's Pictures
        assertNull(ScreenshotDest.picturesPath("none"))
        assertNull(ScreenshotDest.picturesPath("machine"))
        assertNull(ScreenshotDest.picturesPath(""))
    }

    @Test fun thePublicFolderIsTheOldPlace() {
        assertEquals("Pictures/AEmulator", ScreenshotDest.picturesPath("public"))
        assertEquals("AEmulator", ScreenshotDest.picturesRelative("public"))
    }

    @Test fun aSubfolderOfPictures() {
        assertEquals("Pictures/AEmulator/Galaxy S3", ScreenshotDest.picturesPath("AEmulator/Galaxy S3"))
        assertEquals("AEmulator/Galaxy S3", ScreenshotDest.picturesRelative("AEmulator/Galaxy S3"))
        // a path without a leading folder is one under Pictures
        assertEquals("Pictures/Shot", ScreenshotDest.picturesPath("Shot"))
    }

    @Test fun separatorsAndEmptyPartsAreCleaned() {
        assertEquals("a/b", ScreenshotDest.normalize("a//b"))
        assertEquals("a/b", ScreenshotDest.normalize("a\\b"))
        assertEquals("a/b", ScreenshotDest.normalize("  a / b  "))
        assertEquals("a", ScreenshotDest.normalize("./a"))
    }

    @Test fun aPathThatClimbsOutIsRefused() {
        assertEquals(ScreenshotDest.DEFAULT, ScreenshotDest.normalize("../secret"))
        assertEquals(ScreenshotDest.DEFAULT, ScreenshotDest.normalize("a/../../b"))
        assertEquals(ScreenshotDest.DEFAULT, ScreenshotDest.normalize(".."))
    }

    @Test fun anAbsolutePathIsRefused() {
        assertEquals(ScreenshotDest.DEFAULT, ScreenshotDest.normalize("/etc/passwd"))
        assertEquals(ScreenshotDest.DEFAULT, ScreenshotDest.normalize("\\windows\\system32"))
        assertEquals(ScreenshotDest.DEFAULT, ScreenshotDest.normalize("C:/Windows"))
    }

    @Test fun namesThePhoneWouldNotTakeAreRefused() {
        assertEquals(ScreenshotDest.DEFAULT, ScreenshotDest.normalize("a:b"))
        assertEquals(ScreenshotDest.DEFAULT, ScreenshotDest.normalize("a*b"))
        assertEquals(ScreenshotDest.DEFAULT, ScreenshotDest.normalize("a?b"))
        assertEquals(ScreenshotDest.DEFAULT, ScreenshotDest.normalize("a\u0001b"))
    }

    @Test fun aVeryLongPathIsShortened() {
        val long = (1..80).joinToString("/") { "folder$it" }
        val n = ScreenshotDest.normalize(long)
        assertTrue(n.length <= ScreenshotDest.MAX_LENGTH)
        assertTrue(n.startsWith("folder1/"))
    }

    @Test fun normalizeIsIdempotent() {
        for (v in listOf("", "card", "none", "machine", "public", "AEmulator/x", "../x", "/x", "a//b")) {
            val once = ScreenshotDest.normalize(v)
            assertEquals(once, ScreenshotDest.normalize(once))
        }
    }

    @Test fun describeNamesTheFolder() {
        // the card folder of the machine (issue #217)
        assertEquals("AEmulator/Galaxy S3 (7f1)/Pictures", ScreenshotDest.describe("card", "Galaxy S3 (7f1)"))
        assertEquals("the machine's card folder", ScreenshotDest.describe("card"))
        assertEquals("as in the app settings", ScreenshotDest.describe(""))
        assertEquals("AEmulator", ScreenshotDest.describe("public"))
        assertEquals("AEmulator/x", ScreenshotDest.describe("AEmulator/x"))
        assertEquals("not saved", ScreenshotDest.describe("none"))
        assertEquals("the machine's folder", ScreenshotDest.describe("machine"))
    }

    @Test fun theCardFolderNameIsCleaned() {
        assertEquals("Galaxy S3 (7f1)", ScreenshotDest.romFolderName("Galaxy S3", "7f1"))
        // the characters a folder name may not hold are replaced
        assertEquals("a_b (7f1)", ScreenshotDest.romFolderName("a:b", "7f1"))
        // a name that is empty falls back to the id of the machine
        assertEquals("7f1 (7f1)", ScreenshotDest.romFolderName("", "7f1"))
        assertEquals("7f1 (7f1)", ScreenshotDest.romFolderName("   ", "7f1"))
        // a long name is shortened
        val long = (1..80).joinToString("") { "n" }
        assertTrue(ScreenshotDest.romFolderName(long, "7f1").length <= 40 + " (7f1)".length)
    }
}
