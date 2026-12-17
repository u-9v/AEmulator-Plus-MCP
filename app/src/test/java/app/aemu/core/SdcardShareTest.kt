package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files

class SdcardShareTest {
    private fun tmp(): File = Files.createTempDirectory("sdshare").toFile().canonicalFile
    private fun bytes(s: String) = ByteArrayInputStream(s.toByteArray())
    private fun fails(block: () -> Unit): Boolean = try { block(); false } catch (e: IOException) { true }

    // ---- names ----

    @Test fun aSenderNameIsNeverAPath() {
        assertEquals("x.txt", SdcardShare.cleanName("../../x.txt"))
        assertEquals("c.txt", SdcardShare.cleanName("a/b\\c.txt"))
        assertEquals(SdcardShare.FALLBACK_NAME, SdcardShare.cleanName(".."))
        assertEquals(SdcardShare.FALLBACK_NAME, SdcardShare.cleanName("a/.."))
        assertEquals(SdcardShare.FALLBACK_NAME, SdcardShare.cleanName(""))
        assertEquals(SdcardShare.FALLBACK_NAME, SdcardShare.cleanName(null))
        assertEquals(SdcardShare.FALLBACK_NAME, SdcardShare.cleanName("   "))
    }

    @Test fun charactersTheCardRefusesAreReplacedAndControlCharactersDropped() {
        assertEquals("re_port_.pdf", SdcardShare.cleanName("re:port?.pdf"))
        assertEquals("ab.txt", SdcardShare.cleanName("a\u0000b\n.txt"))
        assertEquals(".nomedia", SdcardShare.cleanName(".nomedia"))   // a hidden file is a legitimate name
        assertEquals("Фото 1.jpg", SdcardShare.cleanName("Фото 1.jpg"))
    }

    @Test fun aLongNameFitsAndKeepsItsExtension() {
        val n = SdcardShare.cleanName("a".repeat(400) + ".apk")
        assertTrue(n.toByteArray(Charsets.UTF_8).size <= 255)
        assertTrue(n.endsWith(".apk"))
        // two-byte letters, and a surrogate pair at the cut: the cut never leaves half of one
        val cyr = SdcardShare.cleanName("ж".repeat(200) + ".zip")
        assertTrue(cyr.toByteArray(Charsets.UTF_8).size <= 255)
        assertTrue(cyr.endsWith(".zip"))
        val emoji = SdcardShare.cleanName("\uD83D\uDE00".repeat(100))   // 4 bytes each
        assertTrue(emoji.toByteArray(Charsets.UTF_8).size <= 255)
        // a half of a pair would not survive the trip through UTF-8
        assertEquals(emoji, String(emoji.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
    }

    // ---- unique names ----

    @Test fun anExistingFileIsNeverOverwritten() {
        val d = tmp()
        File(d, "a.txt").writeText("old")
        val first = SdcardShare.save(d, d, "a.txt", bytes("new1"))
        val second = SdcardShare.save(d, d, "a.txt", bytes("new2"))
        assertEquals("a (2).txt", first.name)
        assertEquals("a (3).txt", second.name)
        assertEquals("old", File(d, "a.txt").readText())
        assertEquals("new1", first.readText())
        assertEquals("new2", second.readText())
    }

    @Test fun nothingIsLeftBehindButTheFile() {
        val d = tmp()
        SdcardShare.save(d, d, "b.bin", bytes("x"))
        assertEquals(listOf("b.bin"), d.list()!!.toList())
    }

    // ---- where it may go ----

    @Test fun aSendersNameCannotLeaveTheFolder() {
        val root = tmp()
        val dest = File(root, "Download").apply { mkdirs() }
        val f = SdcardShare.save(dest, root, "../../escape.txt", bytes("x"))
        assertEquals(dest, f.parentFile)
        assertFalse(File(root.parentFile, "escape.txt").exists())
    }

    @Test fun aFolderOutsideTheCardIsRefused() {
        val root = tmp()
        val other = tmp()
        assertTrue(fails { SdcardShare.save(other, root, "x.txt", bytes("x")) })
        assertTrue(other.list()!!.isEmpty())
        assertTrue(fails { SdcardShare.save(File(root, "missing"), root, "x.txt", bytes("x")) })
    }

    @Test fun aLinkOutOfTheCardFolderIsOutside() {
        val root = tmp()
        val outside = tmp()
        val link = File(root, "out")
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        assertFalse(SdcardShare.inside(root, link))
        assertTrue(fails { SdcardShare.save(link, root, "x.txt", bytes("x")) })
        assertTrue(outside.list()!!.isEmpty())
    }

    @Test fun insideComparesWholePathComponents() {
        val base = tmp()
        val root = File(base, "card").apply { mkdirs() }
        val sibling = File(base, "card2").apply { mkdirs() }   // "card2" starts with "card" as a string, but is not below it
        assertTrue(SdcardShare.inside(root, root))
        assertTrue(SdcardShare.inside(root, File(root, "a/b").apply { mkdirs() }))
        assertFalse(SdcardShare.inside(root, sibling))
    }

    // ---- which shares are accepted ----

    private val pkg = "app.aemu.plus"

    @Test fun aContentUriOfAnotherAppIsAccepted() {
        assertTrue(SdcardShare.acceptable("content", "com.android.providers.downloads.documents", null, pkg, emptyList()))
        assertTrue(SdcardShare.acceptable("CONTENT", "media", null, pkg, emptyList()))
    }

    @Test fun theAppsOwnProviderIsRefused() {
        assertFalse(SdcardShare.acceptable("content", "$pkg.provider", null, pkg, emptyList()))
        assertFalse(SdcardShare.acceptable("content", "APP.AEMU.PLUS.provider", null, pkg, emptyList()))
        // a URI for another user of the phone carries the user id in front of the authority
        assertFalse(SdcardShare.acceptable("content", "10@$pkg.provider", null, pkg, emptyList()))
        assertTrue(SdcardShare.acceptable("content", "10@com.example.files", null, pkg, emptyList()))
    }

    @Test fun otherSchemesAndEmptyAuthoritiesAreRefused() {
        assertFalse(SdcardShare.acceptable("http", "example.com", "/a", pkg, emptyList()))
        assertFalse(SdcardShare.acceptable("android.resource", "x", null, pkg, emptyList()))
        assertFalse(SdcardShare.acceptable("content", null, null, pkg, emptyList()))
        assertFalse(SdcardShare.acceptable("content", "", null, pkg, emptyList()))
        assertFalse(SdcardShare.acceptable(null, null, null, pkg, emptyList()))
    }

    @Test fun aFilePathInsideThePrivateDataIsRefused() {
        val data = tmp()
        val secret = File(data, "files/images/x/image.json").apply { parentFile!!.mkdirs(); writeText("{}") }
        val roots = listOf(data)
        assertFalse(SdcardShare.acceptable("file", null, secret.path, pkg, roots))
        // the same file reached through ".."
        assertFalse(SdcardShare.acceptable("file", null, File(data, "cache/../files/images/x/image.json").path, pkg, roots))
        // and through a link that lives elsewhere
        val link = File(tmp(), "innocent.txt")
        Files.createSymbolicLink(link.toPath(), secret.toPath())
        assertFalse(SdcardShare.acceptable("file", null, link.path, pkg, roots))
        // a file anywhere else is fine; a relative path is not a file URI of the sheet
        assertTrue(SdcardShare.acceptable("file", null, File(tmp(), "photo.jpg").path, pkg, roots))
        assertFalse(SdcardShare.acceptable("file", null, "photo.jpg", pkg, roots))
        assertFalse(SdcardShare.acceptable("file", null, null, pkg, roots))
    }
}
