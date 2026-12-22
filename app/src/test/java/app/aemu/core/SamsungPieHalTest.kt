package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 2026-12-16: regression tests for Samsung SM-A908B (Android 9 / API 28, msmnile) boot fixes:
 * - board health / Samsung exthealth HIDL VINTF declarations (prevents BatteryService NoSuchElementException)
 * - parking board-suffixed graphics.mapper@2.0-impl-*.so beside the engine's plain -impl.so
 * - skipping competing board graphics allocator and keymaster@4.x HAL services
 */
class SamsungPieHalTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun writeFile(root: File, rel: String, content: String): File {
        val f = File(root, rel)
        f.parentFile?.mkdirs()
        f.writeText(content)
        return f
    }

    private val engineManifest28 = """
        <manifest version="1.0" type="device">
            <hal format="hidl">
                <name>android.hardware.graphics.allocator</name>
                <transport>hwbinder</transport>
                <version>2.0</version>
                <interface>
                    <name>IAllocator</name>
                    <instance>default</instance>
                </interface>
            </hal>
        </manifest>
    """.trimIndent() + "\n"

    private val samsungParkedManifest = """
        <manifest version="1.0" type="device">
            <hal format="hidl">
                <name>android.hardware.health</name>
                <transport>hwbinder</transport>
                <version>2.0</version>
                <interface>
                    <name>IHealth</name>
                    <instance>default</instance>
                    <instance>backup</instance>
                </interface>
            </hal>
            <hal format="hidl">
                <name>vendor.samsung.hardware.exthealth</name>
                <transport>hwbinder</transport>
                <version>1.0</version>
                <interface>
                    <name>IExtHealth</name>
                    <instance>exthealth</instance>
                </interface>
            </hal>
        </manifest>
    """.trimIndent() + "\n"

    @Test
    fun declareBoardHealthHalRestoresParkedSamsungBlocksOnApi28AndIsIdempotent() {
        val root = tmp.newFolder("a908b-api28")
        writeFile(root, "vendor/bin/hw/android.hardware.health@2.0-service.samsung", "")
        val vintfManifest = writeFile(root, "vendor/etc/vintf/manifest.xml", engineManifest28)
        val legacyManifest = writeFile(root, "vendor/manifest.xml", engineManifest28)
        writeFile(root, "system/.aemu-parked/vendor#etc#vintf#manifest.xml", samsungParkedManifest)

        val updatedFirst = TreeFixer.declareBoardHealthHal(root, api = 28)
        assertEquals(2, updatedFirst)

        for (manifest in listOf(vintfManifest, legacyManifest)) {
            val text = manifest.readText()
            assertTrue("health@2.0 must be restored", text.contains("<name>android.hardware.health</name>"))
            assertTrue("parked backup instance must be preserved", text.contains("<instance>backup</instance>"))
            assertTrue("exthealth@1.0 must be restored", text.contains("<name>vendor.samsung.hardware.exthealth</name>"))
            assertTrue("exthealth instance must be preserved", text.contains("<instance>exthealth</instance>"))
            assertTrue("manifest closing tag must remain last", text.trimEnd().endsWith("</manifest>"))
        }

        // Second run must be a no-op (no duplicate <hal> entries)
        val updatedSecond = TreeFixer.declareBoardHealthHal(root, api = 28)
        assertEquals(0, updatedSecond)
    }

    @Test
    fun declareBoardHealthHalFallsBackWhenParkedManifestIsAbsent() {
        val root = tmp.newFolder("a908b-fallback")
        writeFile(root, "vendor/bin/hw/android.hardware.health@2.0-service.samsung", "")
        val manifest = writeFile(root, "vendor/etc/vintf/manifest.xml", engineManifest28)

        val updated = TreeFixer.declareBoardHealthHal(root, api = 28)
        assertEquals(1, updated)
        val text = manifest.readText()
        assertTrue(text.contains("<name>android.hardware.health</name>"))
        assertTrue(text.contains("<name>vendor.samsung.hardware.exthealth</name>"))
        assertTrue(text.contains("<instance>exthealth</instance>"))
    }

    @Test
    fun declareBoardHealthHalSkipsWhenNoHealth2ServiceExists() {
        val root = tmp.newFolder("no-health2")
        writeFile(root, "vendor/bin/hw/android.hardware.health@2.0-service.charger", "")
        writeFile(root, "vendor/bin/hw/android.hardware.health@2.0-service.recovery", "")
        val manifest = writeFile(root, "vendor/etc/vintf/manifest.xml", engineManifest28)

        assertEquals(0, TreeFixer.declareBoardHealthHal(root, api = 28))
        assertEquals(engineManifest28, manifest.readText())
    }

    @Test
    fun declareBoardHealthHalWritesOnlyMissingEntriesToFragmentOnApi29Plus() {
        val root = tmp.newFolder("a908b-api29")
        writeFile(root, "vendor/bin/hw/android.hardware.health@2.0-service.samsung", "")
        val manifestWithHealth = engineManifest28.replace(
            "</manifest>",
            """
                <hal format="hidl">
                    <name>android.hardware.health</name>
                    <transport>hwbinder</transport>
                    <version>2.0</version>
                    <interface>
                        <name>IHealth</name>
                        <instance>default</instance>
                    </interface>
                </hal>
            </manifest>
            """.trimIndent(),
        )
        val monolithic = writeFile(root, "vendor/etc/vintf/manifest.xml", manifestWithHealth)
        writeFile(root, "system/.aemu-parked/vendor#etc#vintf#manifest.xml", samsungParkedManifest)

        val updated = TreeFixer.declareBoardHealthHal(root, api = 29)
        assertEquals(1, updated)
        assertEquals("monolithic manifest must stay untouched on API 29+", manifestWithHealth, monolithic.readText())

        val frag = File(root, "vendor/etc/vintf/manifest/aemu.board-health.xml")
        assertTrue("fragment must be created on API 29+", frag.isFile)
        val fragText = frag.readText()
        assertFalse("already-declared health HAL must not be duplicated into fragment", fragText.contains("<name>android.hardware.health</name>"))
        assertTrue("missing exthealth HAL must be declared in fragment", fragText.contains("<name>vendor.samsung.hardware.exthealth</name>"))

        // Idempotent on second run
        assertEquals(0, TreeFixer.declareBoardHealthHal(root, api = 29))
    }

    @Test
    fun declareBoardHealthHalRestoresSamsungSehHealthOnApi29() {
        val root = tmp.newFolder("g981n-api29-parked")
        writeFile(root, "vendor/bin/hw/android.hardware.health@2.0-service.samsung", "")
        writeFile(root, "vendor/lib64/vendor.samsung.hardware.health@1.0.so", "")
        val parkedSeh = """
            <manifest version="1.0" type="device">
                <hal format="hidl">
                    <name>vendor.samsung.hardware.health</name>
                    <transport>hwbinder</transport>
                    <version>1.0</version>
                    <interface>
                        <name>ISehHealth</name>
                        <instance>sehhealth</instance>
                        <instance>backup</instance>
                    </interface>
                </hal>
            </manifest>
        """.trimIndent() + "\n"
        writeFile(root, "system/.aemu-parked/vendor#etc#vintf#manifest.xml", parkedSeh)
        val manifestWithHealth = engineManifest28.replace(
            "</manifest>",
            """
                <hal format="hidl">
                    <name>android.hardware.health</name>
                    <transport>hwbinder</transport>
                    <version>2.0</version>
                    <interface>
                        <name>IHealth</name>
                        <instance>default</instance>
                    </interface>
                </hal>
            </manifest>
            """.trimIndent(),
        )
        writeFile(root, "vendor/etc/vintf/manifest.xml", manifestWithHealth)

        assertEquals(1, TreeFixer.declareBoardHealthHal(root, api = 29))
        val fragText = File(root, "vendor/etc/vintf/manifest/aemu.board-health.xml").readText()
        assertTrue("sehhealth HAL must be declared", fragText.contains("<name>vendor.samsung.hardware.health</name>"))
        assertTrue("parked backup instance must be preserved", fragText.contains("<instance>backup</instance>"))
        assertFalse("exthealth must not be emitted when sehhealth is present", fragText.contains("vendor.samsung.hardware.exthealth"))
    }

    @Test
    fun declareBoardHealthHalFallsBackToSehHealthWhenLibExists() {
        val root = tmp.newFolder("g981n-api29-fallback")
        writeFile(root, "vendor/bin/hw/android.hardware.health@2.0-service.samsung", "")
        writeFile(root, "vendor/lib64/vendor.samsung.hardware.health@1.0.so", "")
        writeFile(root, "vendor/etc/vintf/manifest.xml", engineManifest28)

        assertEquals(1, TreeFixer.declareBoardHealthHal(root, api = 29))
        val fragText = File(root, "vendor/etc/vintf/manifest/aemu.board-health.xml").readText()
        assertTrue(fragText.contains("<name>vendor.samsung.hardware.health</name>"))
        assertTrue(fragText.contains("<name>ISehHealth</name>"))
        assertTrue(fragText.contains("<instance>sehhealth</instance>"))
        assertFalse(fragText.contains("vendor.samsung.hardware.exthealth"))
    }

    @Test
    fun parkBoardGraphicsMapperParksQtiMapperOnlyBesideEngineMapper() {
        val root = tmp.newFolder("mapper-park")
        val engine64 = writeFile(root, "vendor/lib64/hw/android.hardware.graphics.mapper@2.0-impl.so", "engine")
        val qti64 = writeFile(root, "vendor/lib64/hw/android.hardware.graphics.mapper@2.0-impl-qti-display.so", "qti")
        // 32-bit dir without the engine's plain -impl.so must NOT be parked
        val qti32 = writeFile(root, "vendor/lib/hw/android.hardware.graphics.mapper@2.0-impl-qti-display.so", "qti32")

        val parked = TreeFixer.parkBoardGraphicsMapperBesideEngine(root)
        assertEquals(1, parked)
        assertTrue("engine 64-bit mapper must remain in place", engine64.isFile)
        assertFalse("board 64-bit qti mapper must be parked", qti64.exists())
        assertTrue(
            "parked file must live under system/.aemu-parked",
            File(root, "system/.aemu-parked/vendor#lib64#hw#android.hardware.graphics.mapper@2.0-impl-qti-display.so").isFile,
        )
        assertTrue("32-bit mapper without plain engine sibling must not be parked", qti32.isFile)
    }

    @Test
    fun boardAllocatorServiceRegexMatchesCompetingBoardServicesOnly() {
        val re = TreeFixer.BOARD_ALLOCATOR_SERVICE
        assertTrue(re.matches("vendor.qti.hardware.display.allocator@1.0-service"))
        assertTrue(re.matches("vendor.qti.hardware.display.allocator-service"))
        assertTrue(re.matches("android.hardware.graphics.allocator@3.0-service"))
        assertTrue(re.matches("android.hardware.graphics.allocator@4.0-service"))
        assertTrue(re.matches("android.hardware.graphics.allocator@4.0-service.qti"))

        assertFalse(re.matches("android.hardware.graphics.allocator@2.0-service"))
        assertFalse(re.matches("android.hardware.graphics.allocator-service.aemu"))
    }

    @Test
    fun boardKeymasterServiceRegexMatchesKeymaster4Only() {
        val re = TreeFixer.BOARD_KEYMASTER_SERVICE
        assertTrue(re.matches("android.hardware.keymaster@4.0-service"))
        assertTrue(re.matches("android.hardware.keymaster@4.0-service-qti"))
        assertTrue(re.matches("android.hardware.keymaster@4.1-service"))

        assertFalse(re.matches("android.hardware.keymaster@3.0-service"))
        assertFalse(re.matches("android.hardware.keymaster@3.0-service.aemu"))
    }

    @Test
    fun samsungPageboostOverridesDisablesKnownAndFirmwareSpecificFlags() {
        val root = tmp.newFolder("pageboost-samsung")
        writeFile(
            root,
            "system/build.prop",
            """
                ro.config.pageboost.io_prefetch.enabled=true
                ro.config.pageboost.io_prefetch.level=3
                ro.config.pageboost.custom_feature.enabled=true
                ro.config.pageboost.custom_feature.level=2
            """.trimIndent() + "\n",
        )
        val overrides = samsungPageboostOverrides(
            root = root,
            extraProps = mapOf("ro.config.pageboost.vendor_extra.enabled" to "true"),
            samsungSkin = true,
        )
        assertEquals("false", overrides["ro.config.pageboost.enabled"])
        assertEquals("false", overrides["ro.config.pageboost.io_prefetch.enabled"])
        assertEquals("0", overrides["ro.config.pageboost.io_prefetch.level"])
        assertEquals("false", overrides["ro.config.pageboost.vramdisk.enabled"])
        assertEquals("false", overrides["ro.config.pageboost.active_launch.enabled"])
        assertEquals("false", overrides["ro.config.pageboost.custom_feature.enabled"])
        assertEquals("0", overrides["ro.config.pageboost.custom_feature.level"])
        assertEquals("false", overrides["ro.config.pageboost.vendor_extra.enabled"])

        // Non-Samsung tree without pageboost binaries or properties must stay untouched
        val aospRoot = tmp.newFolder("pageboost-aosp")
        writeFile(aospRoot, "system/build.prop", "ro.product.brand=google\n")
        assertTrue(samsungPageboostOverrides(aospRoot, emptyMap(), samsungSkin = false).isEmpty())
    }

    @Test
    fun deduplicateEngineOmxRcSkipsAndDeletesStaleEngineCopyWhenBoardVariantExists() {
        val root = tmp.newFolder("omx-rc-dedup")
        val qcomRc = writeFile(
            root,
            "vendor/etc/init/android.hardware.media.omx@1.0-service_qcom.rc",
            "service vendor.media.omx /vendor/bin/hw/android.hardware.media.omx@1.0-service\n    class main\n",
        )
        val staleEngineRc = writeFile(
            root,
            "vendor/etc/init/android.hardware.media.omx@1.0-service.rc",
            "service mediacodec /vendor/bin/hw/android.hardware.media.omx@1.0-service\n    class main\n",
        )
        val files = linkedMapOf(
            "vendor#etc#init#android.hardware.media.omx@1.0-service.rc" to "engines/n64-28/vendor#etc#init#android.hardware.media.omx@1.0-service.rc",
            "vendor#etc#media_codecs.xml" to "engines/n64-28/vendor#etc#media_codecs.xml",
        )

        assertTrue(TreeFixer.deduplicateEngineOmxRc(root, files))
        assertFalse("engine OMX rc asset must be dropped", files.containsKey("vendor#etc#init#android.hardware.media.omx@1.0-service.rc"))
        assertTrue("unrelated engine asset must remain", files.containsKey("vendor#etc#media_codecs.xml"))
        assertFalse("stale engine OMX rc from earlier boot must be removed", staleEngineRc.exists())
        assertTrue("board _qcom.rc must stay in place", qcomRc.isFile)

        // When no board variant exists, the engine rc asset stays
        val plainRoot = tmp.newFolder("omx-rc-plain")
        val plainFiles = linkedMapOf(
            "vendor#etc#init#android.hardware.media.omx@1.0-service.rc" to "engines/n64-28/vendor#etc#init#android.hardware.media.omx@1.0-service.rc",
        )
        assertFalse(TreeFixer.deduplicateEngineOmxRc(plainRoot, plainFiles))
        assertTrue(plainFiles.containsKey("vendor#etc#init#android.hardware.media.omx@1.0-service.rc"))
    }

    @Test
    fun parkBoardVendorMediaCodecsBesideEngineParksUnreferencedBoardXmlsOnly() {
        val root = tmp.newFolder("vendor-codecs-park")
        writeFile(root, "system/.aemu-parked/vendor#etc#media_codecs.xml", "<MediaCodecs/>")
        val engineMain = writeFile(
            root,
            "vendor/etc/media_codecs.xml",
            """
                <MediaCodecs>
                    <Include href="media_codecs_google_audio.xml" />
                    <Include href="media_codecs_google_video.xml" />
                    <Include href="media_codecs_sec_included.xml" />
                </MediaCodecs>
            """.trimIndent(),
        )
        val googleVideo = writeFile(root, "vendor/etc/media_codecs_google_video.xml", "<MediaCodecs/>")
        val googleC2 = writeFile(root, "vendor/etc/media_codecs_google_c2.xml", "<MediaCodecs/>")
        val perf = writeFile(root, "vendor/etc/media_codecs_performance.xml", "<MediaCodecs/>")
        val secIncluded = writeFile(root, "vendor/etc/media_codecs_sec_included.xml", "<MediaCodecs/>")
        val qcomVendor = writeFile(root, "vendor/etc/media_codecs_vendor.xml", "<MediaCodecs/>")
        val qcomVendorAudio = writeFile(root, "vendor/etc/media_codecs_vendor_audio.xml", "<MediaCodecs/>")
        val dolby = writeFile(root, "vendor/etc/media_codecs_dolby_audio.xml", "<MediaCodecs/>")
        val qcomMpeg2 = writeFile(root, "vendor/etc/media_codecs_qcom_video_mpeg2.xml", "<MediaCodecs/>")
        val secPrimary = writeFile(root, "vendor/etc/media_codecs_sec_primary.xml", "<MediaCodecs/>")
        val secSecondary = writeFile(root, "vendor/etc/media_codecs_sec_secondary.xml", "<MediaCodecs/>")
        val secVideoPrimary = writeFile(root, "vendor/etc/media_codecs_sec_video_primary.xml", "<MediaCodecs/>")
        val secApe = writeFile(root, "vendor/etc/media_codecs_sec_ape.xml", "<MediaCodecs/>")
        val secQcp = writeFile(root, "vendor/etc/media_codecs_sec_qcp.xml", "<MediaCodecs/>")
        val ac4 = writeFile(root, "vendor/etc/media_codecs_ac4.xml", "<MediaCodecs/>")
        val ddp = writeFile(root, "vendor/etc/media_codecs_ddp.xml", "<MediaCodecs/>")

        assertEquals(11, TreeFixer.parkBoardVendorMediaCodecsBesideEngine(root))
        assertTrue(engineMain.isFile)
        assertTrue(googleVideo.isFile)
        assertTrue(googleC2.isFile)
        assertTrue(perf.isFile)
        assertTrue(secIncluded.isFile)
        assertFalse(qcomVendor.exists())
        assertFalse(qcomVendorAudio.exists())
        assertFalse(dolby.exists())
        assertFalse(qcomMpeg2.exists())
        assertFalse(secPrimary.exists())
        assertFalse(secSecondary.exists())
        assertFalse(secVideoPrimary.exists())
        assertFalse(secApe.exists())
        assertFalse(secQcp.exists())
        assertFalse(ac4.exists())
        assertFalse(ddp.exists())
        assertTrue(File(root, "system/.aemu-parked/vendor#etc#media_codecs_vendor.xml").isFile)
        assertTrue(File(root, "system/.aemu-parked/vendor#etc#media_codecs_vendor_audio.xml").isFile)
        assertTrue(File(root, "system/.aemu-parked/vendor#etc#media_codecs_sec_primary.xml").isFile)
        assertTrue(File(root, "system/.aemu-parked/vendor#etc#media_codecs_sec_video_primary.xml").isFile)
        assertTrue(File(root, "system/.aemu-parked/vendor#etc#media_codecs_ac4.xml").isFile)
        assertTrue(File(root, "system/.aemu-parked/vendor#etc#media_codecs_ddp.xml").isFile)
        // Idempotent second run
        assertEquals(0, TreeFixer.parkBoardVendorMediaCodecsBesideEngine(root))

        // Without parked main media_codecs.xml (firmware kept its own), vendor xml must NOT be parked
        val untouchedRoot = tmp.newFolder("vendor-codecs-untouched")
        writeFile(untouchedRoot, "vendor/etc/media_codecs.xml", "<MediaCodecs/>")
        val untouchedVendor = writeFile(untouchedRoot, "vendor/etc/media_codecs_vendor.xml", "<MediaCodecs/>")
        val untouchedSec = writeFile(untouchedRoot, "vendor/etc/media_codecs_sec_primary.xml", "<MediaCodecs/>")
        assertEquals(0, TreeFixer.parkBoardVendorMediaCodecsBesideEngine(untouchedRoot))
        assertTrue(untouchedVendor.isFile)
        assertTrue(untouchedSec.isFile)
    }

    @Test
    fun initPlanDeduplicatesSameArgvHalServicesAndPrefersVendorName() {
        val omxArgv = listOf("/vendor/bin/hw/android.hardware.media.omx@1.0-service")
        val radio1 = GuestService("vendor.radio-aemu-1", listOf("/vendor/bin/hw/android.hardware.radio@1.0-service.aemu"))
        val radio2 = GuestService("vendor.radio-aemu-2", listOf("/vendor/bin/hw/android.hardware.radio@1.0-service.aemu", "2"))
        val engineOmx = GuestService("mediacodec", omxArgv)
        val boardOmx = GuestService("vendor.media.omx", omxArgv)

        val deduped = InitPlan.deduplicateHalServices(listOf(engineOmx, radio1, boardOmx, radio2))
        assertEquals(listOf("vendor.media.omx", "vendor.radio-aemu-1", "vendor.radio-aemu-2"), deduped.map { it.name })
    }

    @Test
    fun kernelA9DeclaresBluetoothAbsentLikeA10() {
        assertTrue("Kernel64.A9 must declare bluetooth absent (aemu-bt answers bluetooth_manager)", "bluetooth" in Kernel64.A9.absentFeatures)
        assertTrue("Kernel64.A9 must declare bluetooth_le absent", "bluetooth_le" in Kernel64.A9.absentFeatures)
    }

    @Test
    fun resetWakeupCountNodeTruncatesBloatedFileAndNormalizesContent() {
        val root = tmp.newFolder("wakeup-count")
        val power = File(root, "sys/power")
        val bloated = writeFile(root, "sys/power/wakeup_count", "0\n00\n00\nmem")

        TreeFixer.resetWakeupCountNode(power)
        assertEquals("0\n", bloated.readText())
        assertTrue(bloated.canWrite())
    }

    @Test
    fun disableBlockingSuspendStateLocksAndTruncatesStateOnApi28WakeupCountLib64() {
        val root = tmp.newFolder("libsuspend-28")
        val power = File(root, "sys/power")
        writeFile(root, "system/lib64/libsuspend.so", "\u0000autosuspend_wakeup_count_init\u0000")
        val state = writeFile(root, "sys/power/state", "memmemmem")

        try {
            assertTrue(TreeFixer.disableBlockingSuspendState(root, power, api = 28))
            assertEquals(0L, state.length())
            assertFalse("state must be read-only to fail autosuspend_init", state.canWrite())
        } finally {
            state.setWritable(true, false)
        }

        // On API 29+ SystemSuspend uses wakeup_count legitimately; state must remain untouched
        val root29 = tmp.newFolder("libsuspend-29")
        val power29 = File(root29, "sys/power")
        writeFile(root29, "system/lib64/libsuspend.so", "\u0000autosuspend_wakeup_count_init\u0000")
        val state29 = writeFile(root29, "sys/power/state", "")
        assertFalse(TreeFixer.disableBlockingSuspendState(root29, power29, api = 29))
        assertTrue(state29.canWrite())
    }

    @Test
    fun isDisabledOnlyInRcFiltersDisabledNonStartedVendorHals() {
        val root = tmp.newFolder("g981n-disabled-rc")
        val icccBin = writeFile(root, "vendor/bin/hw/vendor.samsung.hardware.tlc.iccc@1.0-service", "")
        val arcounterBin = writeFile(root, "vendor/bin/hw/vendor.samsung.hardware.tlc.arcounter@1.0-service", "")
        val wifiBin = writeFile(root, "vendor/bin/hw/vendor.samsung.hardware.wifi@2.0-service", "")
        val noRcBin = writeFile(root, "vendor/bin/hw/vendor.samsung.hardware.norc@1.0-service", "")
        val mixedBin = writeFile(root, "vendor/bin/hw/vendor.samsung.hardware.mixed@1.0-service", "")

        writeFile(
            root,
            "vendor/etc/init/vendor.samsung.hardware.tlc.iccc@1.0-service.rc",
            """
                service icccserv /vendor/bin/hw/vendor.samsung.hardware.tlc.iccc@1.0-service
                    class hal
                    user system
                    oneshot
                    disabled
            """.trimIndent() + "\n",
        )
        writeFile(
            root,
            "vendor/etc/init/vendor.samsung.hardware.tlc.arcounter@1.0-service.rc",
            """
                service arcounterserv /vendor/bin/hw/vendor.samsung.hardware.tlc.arcounter@1.0-service
                    class hal
                    user system
            """.trimIndent() + "\n",
        )
        writeFile(
            root,
            "vendor/etc/init/vendor.samsung.hardware.wifi@2.0-service.rc",
            """
                service vendor.wifi_hal_ext /vendor/bin/hw/vendor.samsung.hardware.wifi@2.0-service
                    class hal
                    user wifi
                    disabled
            """.trimIndent() + "\n",
        )
        writeFile(
            root,
            "vendor/etc/init/vendor.samsung.hardware.mixed@1.0-service.rc",
            """
                service mixed_off /vendor/bin/hw/vendor.samsung.hardware.mixed@1.0-service
                    class hal
                    disabled
                service mixed_on /vendor/bin/hw/vendor.samsung.hardware.mixed@1.0-service
                    class hal
            """.trimIndent() + "\n",
        )

        val rcServices = TreeFixer.boardRcServices(root)
        assertTrue("disabled non-started TLC iccc HAL must be skipped", TreeFixer.isDisabledOnlyInRc(listOf(icccBin), rcServices))
        assertFalse("enabled TLC arcounter HAL must be kept", TreeFixer.isDisabledOnlyInRc(listOf(arcounterBin), rcServices))
        assertFalse("disabled Wi-Fi HAL force-started by InitPlan must be kept", TreeFixer.isDisabledOnlyInRc(listOf(wifiBin), rcServices))
        assertFalse("HAL with no matching rc entry must be kept", TreeFixer.isDisabledOnlyInRc(listOf(noRcBin), rcServices))
        assertFalse("HAL with at least one enabled service must be kept", TreeFixer.isDisabledOnlyInRc(listOf(mixedBin), rcServices))
    }

    @Test
    fun boardCameraProviderPrefixesIncludeSamsungProvider() {
        val prefixes = TreeFixer.BOARD_CAMERA_PROVIDER_PREFIXES
        assertTrue(prefixes.any { "android.hardware.camera.provider@2.4-service_64".startsWith(it) })
        assertTrue(prefixes.any { "vendor.samsung.hardware.camera.provider@3.0-service_64".startsWith(it) })
        assertFalse(prefixes.any { "android.hardware.other@1.0-service".startsWith(it) })
    }
}
