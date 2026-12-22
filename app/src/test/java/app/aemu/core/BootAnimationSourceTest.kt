package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths

class BootAnimationSourceTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun file(root: File, rel: String, text: String = "x") = File(root, rel).also { it.parentFile!!.mkdirs(); it.writeText(text) }

    // the itel A681L tree of the log: tr_* partitions with apps and build.prop only, no media anywhere
    @Test fun noAnimationAnywhereChangesNothing() {
        val root = tmp.newFolder("tree")
        File(root, "product/app").mkdirs(); File(root, "tr_product/app").mkdirs(); file(root, "tr_manifest/build.prop")
        assertNull(BootAnimationSource.apply(root) {})
        assertTrue(BootAnimationSource.report(root).any { it.startsWith("no bootanimation.zip") })
    }

    @Test fun trProductAnimationIsLinkedIntoProduct() {
        val root = tmp.newFolder("tree")
        File(root, "product/app").mkdirs()
        file(root, "tr_product/media/bootanimation.zip", "itel")
        assertEquals("tr_product/media/bootanimation.zip", BootAnimationSource.apply(root) {})
        val dest = File(root, "product/media/bootanimation.zip")
        assertEquals("itel", dest.readText())
        assertEquals("../../tr_product/media/bootanimation.zip", Files.readSymbolicLink(dest.toPath()).toString())
        assertNull(BootAnimationSource.apply(root) {})
    }

    @Test fun firmwaresOwnProductAnimationWins() {
        val root = tmp.newFolder("tree")
        file(root, "product/media/bootanimation.zip", "own"); file(root, "tr_product/media/bootanimation.zip", "other")
        assertNull(BootAnimationSource.apply(root) {})
        assertEquals("own", File(root, "product/media/bootanimation.zip").readText())
    }

    @Test fun aospDefaultInSystemDoesNotBlockTheBrandsAnimation() {
        val root = tmp.newFolder("tree")
        File(root, "product").mkdirs()
        file(root, "system/media/bootanimation.zip", "aosp"); file(root, "odm/media/bootanimation.zip", "odm")
        assertEquals("odm/media/bootanimation.zip", BootAnimationSource.apply(root) {})
    }

    @Test fun danglingLinkIsReplacedAndAppsAreNotSearched() {
        val root = tmp.newFolder("tree")
        File(root, "product/media").mkdirs()
        Files.createSymbolicLink(File(root, "product/media/bootanimation.zip").toPath(), Paths.get("../../gone.zip"))
        file(root, "tr_region/app/Foo/bootanimation.zip", "inapp"); file(root, "tr_region/etc/bootanimation.zip", "etc")
        assertEquals("tr_region/etc/bootanimation.zip", BootAnimationSource.apply(root) {})
    }
}
