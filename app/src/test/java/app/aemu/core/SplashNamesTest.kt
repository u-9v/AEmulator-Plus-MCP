/* Added for AEmulator Plus, 2026-12-18. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SplashNamesTest {
    @Test fun splashAndLogoFilesInEveryNaming() {
        val names = listOf(
            "logo", "logo.img", "logo.bin", "logo.png", "logo.bmp", "logo.jpg", "logo.jpeg", "logo.webp", "logo.gif", "logo.heic", "logo.avif",
            "splash", "splash.img", "splash.bin", "splash.png", "splash.bmp", "splash.jpg", "splash.jpeg", "splash.webp", "splash.gif",
            "LOGO.BIN", "Splash.IMG", "logo_a.img", "logo_b.bin", "splash_a.img", "logo.img.lz4", "splash.bin.lz4", "logo.lz4",
        )
        for (n in names) assertTrue(n, SplashScreens.isSplashName(n))
        for (n in listOf("logos.png", "logo.xml", "logo.txt", "mylogo.png", "splashscreen.png", "logo-small.png", "logo.bin.bak", "")) assertFalse(n, SplashScreens.isSplashName(n))
    }

    @Test fun rankPrefersSplashThenPartitionDumpsThenPictures() {
        for (n in listOf("splash", "splash.img", "splash.bin", "splash.png", "Splash_a.img")) assertEquals(n, 3, SplashScreens.rank(n))
        for (n in listOf("logo", "logo.img", "logo.bin", "LOGO.BIN", "logo_a.img", "logo.img.lz4")) assertEquals(n, 2, SplashScreens.rank(n))
        for (n in listOf("logo.png", "logo.jpg", "logo.webp", "logo.bmp")) assertEquals(n, 1, SplashScreens.rank(n))
        assertEquals(0, SplashScreens.rank("boot.img"))
    }

    @Test fun familyIsSplashOrLogo() {
        assertEquals("logo", SplashScreens.family("logo.bin"))
        assertEquals("logo", SplashScreens.family("LOGO"))
        assertEquals("splash", SplashScreens.family("splash.img"))
        assertEquals("splash", SplashScreens.family("Splash.PNG"))
        assertNull(SplashScreens.family("boot.img"))
    }

    @Test fun firmwarePicturesAreTheMachinesOwnFiles() {
        // they survive the settings file and travel in a VM archive, like a picture chosen by hand
        for (n in listOf("splash.png", "splash-fw-splash.png", "splash-fw-logo.png", "splash-1766000000000.png")) assertTrue(n, SplashScreens.isOwnFile(n))
        for (n in listOf("splash-fw-boot.png", "splash-fw-.png", "../splash.png", "splash-x.png", "splash-fw-logo.png.bak")) assertFalse(n, SplashScreens.isOwnFile(n))
        assertEquals("splash-fw-splash.png", SplashScreens.firmwareFile("splash"))
        assertEquals("splash-fw-logo.png", SplashScreens.firmwareFile("logo"))
        for (n in listOf("splash.png", "splash-fw-splash.png", "splash-fw-logo.png")) assertTrue(n, SplashScreens.isFirmwareFile(n))
        assertFalse(SplashScreens.isFirmwareFile("splash-1766000000000.png"))
    }

    @Test fun theMachineStartsWithTheBestRankedFirmwarePicture() {
        assertNull(SplashScreens.firmwareChoice(emptyMap()))
        assertEquals(SplashScreens.FIRMWARE_LOGO, SplashScreens.firmwareChoice(mapOf("logo" to 2)))
        assertEquals(SplashScreens.FIRMWARE_SPLASH, SplashScreens.firmwareChoice(mapOf("splash" to 3)))
        // a splash.* file (rank 3) beats a logo.bin (2); on a tie the splash one is taken
        assertEquals(SplashScreens.FIRMWARE_SPLASH, SplashScreens.firmwareChoice(mapOf("splash" to 3, "logo" to 2)))
        assertEquals(SplashScreens.FIRMWARE_SPLASH, SplashScreens.firmwareChoice(mapOf("logo" to 3, "splash" to 3)))
    }
}
