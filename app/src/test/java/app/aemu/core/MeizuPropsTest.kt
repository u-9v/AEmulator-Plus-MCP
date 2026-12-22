package app.aemu.core

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MeizuPropsTest {
    private val flyme = mapOf("ro.product.brand" to "Meizu", "ro.product.model" to "M6T")

    @Test fun flymeWithoutTheColourGetsAValueTheFrameworkMapKnows() {
        val d = MeizuProps.defaults(flyme, emptyMap())
        assertEquals(MeizuProps.DEFAULT_TP_TYPE, d[MeizuProps.TP_TYPE])
        assertTrue(d[MeizuProps.TP_TYPE] in MeizuProps.TP_TYPES)
    }

    @Test fun anEmptyOrUnknownColourIsReplaced() {
        assertEquals("W", MeizuProps.defaults(flyme, mapOf(MeizuProps.TP_TYPE to ""))[MeizuProps.TP_TYPE])
        assertEquals("W", MeizuProps.defaults(flyme, mapOf(MeizuProps.TP_TYPE to "unknown"))[MeizuProps.TP_TYPE])
    }

    @Test fun aValidColourIsKept() {
        assertTrue(MeizuProps.defaults(flyme, mapOf(MeizuProps.TP_TYPE to "Gold")).isEmpty())
        assertTrue(MeizuProps.defaults(flyme + (MeizuProps.TP_TYPE to "B"), emptyMap()).isEmpty())
    }

    @Test fun otherFirmwareIsLeftAlone() {
        assertTrue(MeizuProps.defaults(mapOf("ro.product.brand" to "samsung"), emptyMap()).isEmpty())
    }

    @Test fun readsTheBuildPropOfATree() {
        val r = kotlin.io.path.createTempDirectory("meizu").toFile()
        File(r, "system").mkdirs()
        File(r, "system/build.prop").writeText("ro.product.brand=Meizu\nro.product.flyme.model=m1811\n")
        assertTrue(MeizuProps.isFlyme(MeizuProps.treeProps(r)))
    }
}
