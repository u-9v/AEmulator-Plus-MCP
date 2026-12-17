package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class EffectsLibSourceTest {
    @get:Rule val tmp = TemporaryFolder()

    private val engineDirs = listOf("vendor/lib64/aemu-audio")
    private val hasSymbol = { f: File -> f.readText() == "has" }

    private fun put(path: String, text: String) =
        File(tmp.root, path).apply { parentFile?.mkdirs(); writeText(text) }

    private fun parked(effects: String) {
        put("system/.aemu-parked/vendor#lib64#libeffects.so", effects)
        put("system/.aemu-parked/vendor#lib64#libeffectsconfig.so", "config")
    }

    @Test fun firmwareCopyServesWhenTheEngineHasNone() {
        parked("has")
        val src = EffectsLibSource.find(tmp.root, engineDirs, hasSymbol)!!
        assertEquals("vendor#lib64#libeffects.so", src.effects.name)
        assertEquals("vendor#lib64#libeffectsconfig.so", src.config.name)
    }

    @Test fun engineCopyStillComesFirst() {
        parked("has")
        put("vendor/lib64/aemu-audio/libeffects.so", "has")
        put("vendor/lib64/aemu-audio/libeffectsconfig.so", "config")
        val src = EffectsLibSource.find(tmp.root, engineDirs, hasSymbol)!!
        assertEquals("libeffects.so", src.effects.name)
    }

    @Test fun copyWithoutTheSymbolIsNotUsed() {
        parked("old")
        assertNull(EffectsLibSource.find(tmp.root, engineDirs, hasSymbol))
    }
}
