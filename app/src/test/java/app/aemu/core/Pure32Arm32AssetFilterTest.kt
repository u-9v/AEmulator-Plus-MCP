package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 2026-12-23: regression tests for Samsung SM-G988U (Galaxy S20 Ultra Snapdragon, Android 10 / API 29) SystemUI ANR:
 * - `engines/n64-28/arm32/` and `engines/n64-29/arm32/` (including the 1,376-byte `mapper@3.0`/`4.0` stubs) must not
 *   be installed onto 64-bit trees (where `vendor/lib/android.hardware.graphics.mapper@3.0.so` shadowed
 *   `system/lib/vndk-sp-29/android.hardware.graphics.mapper@3.0.so` and broke `vendor.media.omx` linking
 *   `IMapper::descriptor`, hanging `mediaserver` -> `WallpaperManagerService` -> `system_server` / `com.android.systemui`)
 * - on pure-32 trees that already ship the real platform `mapper@3.0.so` (Android 10 `vndk-sp-29`), the stub is skipped
 * - stale pure-32 engine files left behind on an already-booted tree are cleaned up safely without touching firmware libs
 */
class Pure32Arm32AssetFilterTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun writeBytes(root: File, rel: String, bytes: ByteArray): File {
        val f = File(root, rel)
        f.parentFile?.mkdirs()
        f.writeBytes(bytes)
        return f
    }

    @Test
    fun guest64SkipsPure32OnlyArm32LayersAndKeepsPlainAndNeededArm32Files() {
        val root = tmp.newFolder("s20u-64")

        assertTrue(
            TreeFixer.shouldSkipPure32EngineAsset(
                guest64 = true,
                asset = "engines/n64-29/arm32/vendor#lib#android.hardware.graphics.mapper@3.0.so",
                root = root,
            ),
        )
        assertTrue(
            TreeFixer.shouldSkipPure32EngineAsset(
                guest64 = true,
                asset = "engines/n64-29/arm32/vendor#lib#android.hardware.graphics.mapper@4.0.so",
                root = root,
            ),
        )
        assertTrue(
            TreeFixer.shouldSkipPure32EngineAsset(
                guest64 = true,
                asset = "engines/n64-29/arm32/vendor#lib#hw#android.hardware.graphics.composer@2.1-impl.so",
                root = root,
            ),
        )
        assertTrue(
            TreeFixer.shouldSkipPure32EngineAsset(
                guest64 = true,
                asset = "engines/n64-28/arm32/vendor#lib#android.hardware.graphics.mapper@3.0.so",
                root = root,
            ),
        )
        assertTrue(
            TreeFixer.shouldSkipPure32EngineAsset(
                guest64 = true,
                asset = "engines/n64-36/arm32/vendor#lib#hw#gralloc.default.so",
                root = root,
            ),
        )
        assertTrue(
            TreeFixer.shouldSkipPure32EngineAsset(
                guest64 = true,
                asset = "engines/n64-33/arm32/vendor#lib#libgralloc_aosp.so",
                root = root,
            ),
        )

        // Plain n64-29 32-bit files and n64-34 32-bit SwiftShader stay enabled on 64-bit trees
        assertFalse(
            TreeFixer.shouldSkipPure32EngineAsset(
                guest64 = true,
                asset = "engines/n64-29/vendor#lib#hw#gralloc.default.so",
                root = root,
            ),
        )
        assertFalse(
            TreeFixer.shouldSkipPure32EngineAsset(
                guest64 = true,
                asset = "engines/n64-29/vendor#lib#hw#android.hardware.graphics.mapper@2.0-impl.so",
                root = root,
            ),
        )
        assertFalse(
            TreeFixer.shouldSkipPure32EngineAsset(
                guest64 = true,
                asset = "engines/n64-34/arm32/system#lib#egl#libEGL_swiftshader.so",
                root = root,
            ),
        )
    }

    @Test
    fun pure32SkipsMapperStubWhenPlatformShipsRealMapperAndKeepsStubOtherwise() {
        val android10 = tmp.newFolder("pure32-api29")
        writeBytes(android10, "system/lib/vndk-sp-29/android.hardware.graphics.mapper@3.0.so", ByteArray(4096) { 1 })

        assertTrue(
            TreeFixer.shouldSkipPure32EngineAsset(
                guest64 = false,
                asset = "engines/n64-29/arm32/vendor#lib#android.hardware.graphics.mapper@3.0.so",
                root = android10,
            ),
        )
        assertFalse(
            TreeFixer.shouldSkipPure32EngineAsset(
                guest64 = false,
                asset = "engines/n64-29/arm32/vendor#lib#android.hardware.graphics.mapper@4.0.so",
                root = android10,
            ),
        )
        assertFalse(
            TreeFixer.shouldSkipPure32EngineAsset(
                guest64 = false,
                asset = "engines/n64-29/arm32/vendor#lib#hw#android.hardware.graphics.composer@2.1-impl.so",
                root = android10,
            ),
        )

        val android9 = tmp.newFolder("pure32-api28")
        assertFalse(
            TreeFixer.shouldSkipPure32EngineAsset(
                guest64 = false,
                asset = "engines/n64-28/arm32/vendor#lib#android.hardware.graphics.mapper@3.0.so",
                root = android9,
            ),
        )
        assertFalse(
            TreeFixer.shouldSkipPure32EngineAsset(
                guest64 = false,
                asset = "engines/n64-28/arm32/vendor#lib#android.hardware.graphics.mapper@4.0.so",
                root = android9,
            ),
        )
    }

    @Test
    fun removeStalePure32EngineFilesCleansUpStubsRestoresParkedAndPreservesFirmwareLibs() {
        val root = tmp.newFolder("s20u-existing")
        val stubBytes = "STUB-1376".toByteArray()
        val realFirmwareBytes = "REAL-FIRMWARE-LIB".toByteArray()
        val parkedOrigBytes = "PARKED-ORIGINAL".toByteArray()

        val staleMapper3 = writeBytes(root, "vendor/lib/android.hardware.graphics.mapper@3.0.so", stubBytes)
        val realMapper4 = writeBytes(root, "vendor/lib/android.hardware.graphics.mapper@4.0.so", realFirmwareBytes)
        val staleComposerImpl = writeBytes(root, "vendor/lib/hw/android.hardware.graphics.composer@2.1-impl.so", stubBytes)
        val parkedComposerImpl = writeBytes(
            root,
            "system/.aemu-parked/vendor#lib#hw#android.hardware.graphics.composer@2.1-impl.so",
            parkedOrigBytes,
        )
        val activeFile = writeBytes(root, "vendor/lib/hw/hwcomposer.default.so", stubBytes)

        val skipped = mapOf(
            "vendor#lib#android.hardware.graphics.mapper@3.0.so" to listOf("engines/n64-29/arm32/vendor#lib#android.hardware.graphics.mapper@3.0.so"),
            "vendor#lib#android.hardware.graphics.mapper@4.0.so" to listOf("engines/n64-29/arm32/vendor#lib#android.hardware.graphics.mapper@4.0.so"),
            "vendor#lib#hw#android.hardware.graphics.composer@2.1-impl.so" to listOf("engines/n64-29/arm32/vendor#lib#hw#android.hardware.graphics.composer@2.1-impl.so"),
            "vendor#lib#hw#hwcomposer.default.so" to listOf("engines/n64-29/arm32/vendor#lib#hw#hwcomposer.default.so"),
        )
        val activeNames = setOf("vendor#lib#hw#hwcomposer.default.so")

        val removed = TreeFixer.removeStalePure32EngineFiles(
            root = root,
            skippedAssets = skipped,
            activeNames = activeNames,
            matchesAsset = { _, f -> f.readBytes().contentEquals(stubBytes) },
        )

        assertEquals(2, removed)
        assertFalse("stale mapper@3.0 stub must be deleted", staleMapper3.exists())
        assertTrue("real firmware mapper@4.0 must not be deleted", realMapper4.isFile)
        assertEquals("REAL-FIRMWARE-LIB", realMapper4.readText())
        assertTrue("parked original must be restored", staleComposerImpl.isFile)
        assertEquals("PARKED-ORIGINAL", staleComposerImpl.readText())
        assertFalse("parked copy should have been moved back", parkedComposerImpl.exists())
        assertTrue("file in activeNames must not be removed", activeFile.isFile)
    }
}
