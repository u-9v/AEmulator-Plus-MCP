/* Added for AEmulator Plus, 2026-12-08: unit tests for firmware-verified device fail scenarios.
 * GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile

class FailScenarioTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun avbState_bootProperties_matchApiAndSamsung() {
        assertTrue(AvbState.STOCK.bootProperties(api = 30, isSamsung = true).isEmpty())
        assertEquals("green", AvbState.GREEN.bootProperties(api = 30)["ro.boot.verifiedbootstate"])
        assertTrue(AvbState.ORANGE.bootProperties(api = 22, isSamsung = false).isEmpty())

        // API 23–25: Verified Boot 1.0 (no vbmeta properties)
        val vb1 = AvbState.ORANGE.bootProperties(api = 23, isSamsung = false)
        assertEquals("orange", vb1["ro.boot.verifiedbootstate"])
        assertEquals("0", vb1["ro.boot.flash.locked"])
        assertEquals("enforcing", vb1["ro.boot.veritymode"])
        assertNull(vb1["ro.boot.vbmeta.device_state"])
        assertNull(vb1["ro.boot.warranty_bit"])

        // API 26+: AVB 2.0 + Samsung warranty bit
        val avb2Samsung = AvbState.YELLOW.bootProperties(api = 29, isSamsung = true)
        assertEquals("yellow", avb2Samsung["ro.boot.verifiedbootstate"])
        assertEquals("locked", avb2Samsung["ro.boot.vbmeta.device_state"])
        assertEquals("1", avb2Samsung["ro.boot.flash.locked"])
        assertEquals("enforcing", avb2Samsung["ro.boot.veritymode"])
        assertEquals("1", avb2Samsung["ro.boot.warranty_bit"])

        val red = AvbState.RED.bootProperties(api = 31, isSamsung = false)
        assertEquals("red", red["ro.boot.verifiedbootstate"])
        assertEquals("eio", red["ro.boot.veritymode"])
        assertEquals("locked", red["ro.boot.vbmeta.device_state"])
    }

    @Test
    fun avbState_fromId_handlesLegacyRedIds() {
        assertEquals(AvbState.STOCK, AvbState.fromId(null))
        assertEquals(AvbState.STOCK, AvbState.fromId("unknown"))
        assertEquals(AvbState.YELLOW, AvbState.fromId("YELLOW"))
        assertEquals(AvbState.ORANGE, AvbState.fromId("orange"))
        assertEquals(AvbState.RED, AvbState.fromId("red"))
        assertEquals(AvbState.RED, AvbState.fromId("red_corrupt"))
        assertEquals(AvbState.RED, AvbState.fromId("red_no_os"))
    }

    @Test
    fun avbState_cmdlineString_includesVbmetaOnlyOnApi26Plus() {
        val api23 = AvbState.ORANGE.cmdlineString(api = 23)
        assertTrue(api23.contains("androidboot.verifiedbootstate=orange"))
        assertTrue(api23.contains("androidboot.flash.locked=0"))
        assertFalse(api23.contains("vbmeta"))

        val api28 = AvbState.RED.cmdlineString(api = 28)
        assertTrue(api28.contains("androidboot.verifiedbootstate=red"))
        assertTrue(api28.contains("androidboot.veritymode=eio"))
        assertTrue(api28.contains("androidboot.vbmeta.device_state=locked"))
    }

    @Test
    fun inspect_stockRecoveryWithAllFlags_enablesRecoveryScenarios() {
        val root = tmp.newFolder("root_stock")
        val rec = tmp.newFolder("rec_stock")
        File(root, "system/bin").mkdirs()
        File(root, "system/bin/rild").writeText("elf")
        File(rec, "sbin").mkdirs()
        File(rec, "sbin/recovery").writeBytes(
            "ELF\u0000prompt_and_wipe_data\u0000update_package\u0000reason\u0000locale\u0000".toByteArray(Charsets.US_ASCII),
        )

        val support = FirmwareFailInspector.inspect(
            root = root,
            recoveryDir = rec,
            api = 29,
            brand = "google",
            skin = "Pixel",
            model = "Pixel 4",
            buildPropSamsung = false,
            radioEnabled = true,
            inRecovery = false,
            lowPowerBoot = false,
            nativeBoot = false,
        )

        assertTrue(support.modemCrash.supported)
        assertTrue(support.cantLoadRecovery.supported)
        assertTrue(support.recovery.supportsReason)
        assertTrue(support.recovery.supportsLocale)
        assertTrue(support.verifiedBoot.supported)
        assertTrue(support.failedUpdate.supported)
    }

    @Test
    fun inspect_twrpWithoutPromptAndWipe_disablesCantLoadButAllowsFailedUpdate() {
        val root = tmp.newFolder("root_twrp")
        val rec = tmp.newFolder("rec_twrp")
        File(rec, "twres").mkdirs()
        File(rec, "sbin").mkdirs()
        File(rec, "sbin/recovery").writeBytes("ELF\u0000update_package\u0000".toByteArray(Charsets.US_ASCII))

        val support = FirmwareFailInspector.inspect(
            root = root,
            recoveryDir = rec,
            api = 28,
            brand = "samsung",
            skin = "One UI",
            model = "SM-G973F",
            buildPropSamsung = true,
            radioEnabled = true,
            inRecovery = false,
            lowPowerBoot = false,
            nativeBoot = false,
        )

        assertTrue(support.isSamsung)
        assertFalse(support.cantLoadRecovery.supported)
        assertEquals(FailUnsupportedReason.RECOVERY_NO_PROMPT_AND_WIPE, support.cantLoadRecovery.reason)
        assertEquals("TWRP", support.cantLoadRecovery.detail)

        assertTrue(support.failedUpdate.supported)
        assertFalse(support.modemCrash.supported)
        assertEquals(FailUnsupportedReason.NO_TELEPHONY_STACK, support.modemCrash.reason)
    }

    @Test
    fun inspect_noRecoveryAndOldApiAndNoRil_disablesUnsupportedScenarios() {
        val root = tmp.newFolder("root_old")
        val rec = tmp.newFolder("rec_empty")
        File(root, "system").mkdirs()
        File(root, "system/build.prop").writeText("ro.radio.noril=true\n")
        File(root, "system/bin").mkdirs()
        File(root, "system/bin/rild").writeText("elf")

        val support = FirmwareFailInspector.inspect(
            root = root,
            recoveryDir = rec,
            api = 19,
            brand = "asus",
            skin = "AOSP",
            model = "Nexus 7",
            buildPropSamsung = false,
            radioEnabled = true,
            inRecovery = false,
            lowPowerBoot = false,
            nativeBoot = false,
        )

        assertFalse(support.cantLoadRecovery.supported)
        assertEquals(FailUnsupportedReason.NO_RECOVERY_INSTALLED, support.cantLoadRecovery.reason)
        assertFalse(support.failedUpdate.supported)
        assertEquals(FailUnsupportedReason.NO_RECOVERY_INSTALLED, support.failedUpdate.reason)
        assertFalse(support.verifiedBoot.supported)
        assertEquals(FailUnsupportedReason.AVB_REQUIRES_API_23, support.verifiedBoot.reason)
        assertFalse(support.modemCrash.supported)
        assertEquals(FailUnsupportedReason.NO_TELEPHONY_STACK, support.modemCrash.reason)
    }

    @Test
    fun inspect_radioDisabled_disablesModemCrash() {
        val root = tmp.newFolder("root_radio_off")
        val rec = tmp.newFolder("rec_radio_off")
        File(root, "system/bin").mkdirs()
        File(root, "system/bin/rild").writeText("elf")

        val support = FirmwareFailInspector.inspect(
            root = root,
            recoveryDir = rec,
            api = 26,
            brand = "samsung",
            skin = "Samsung Experience",
            model = "SM-G930U",
            buildPropSamsung = true,
            radioEnabled = false,
            inRecovery = false,
            lowPowerBoot = false,
            nativeBoot = false,
        )

        assertFalse(support.modemCrash.supported)
        assertEquals(FailUnsupportedReason.RADIO_DISABLED, support.modemCrash.reason)
    }

    @Test
    fun staging_cantLoadRecovery_writesCommandAndOneShotArgs() {
        val root = tmp.newFolder("stage_root")
        val bin = tmp.newFolder("stage_bin")
        val caps = RecoveryCapabilities(
            installed = true,
            supportsPromptAndWipe = true,
            supportsReason = true,
            supportsLocale = true,
        )

        val args = RecoveryFailStaging.stageCantLoadRecovery(root, bin, RecoveryCorruptReason.RESCUE_PARTY, caps)
        assertEquals(listOf("--prompt_and_wipe_data", "--reason=RescueParty", "--locale=en-US"), args)

        val cmdText = File(root, "cache/recovery/command").readText()
        assertTrue(cmdText.contains("--prompt_and_wipe_data"))
        assertTrue(cmdText.contains("--reason=RescueParty"))

        // Consumed once and then cleared
        assertEquals(args, RecoveryFailStaging.consumeRecoveryArgs(bin))
        assertTrue(RecoveryFailStaging.consumeRecoveryArgs(bin).isEmpty())
    }

    @Test
    fun staging_failedUpdate_stagesRealArtifactsAndBypassesHostOta() {
        val root = tmp.newFolder("upd_root")
        val bin = tmp.newFolder("upd_bin")
        val caps = RecoveryCapabilities(installed = true, supportsUpdatePackage = true, supportsLocale = true)

        // 1. Unsigned valid ZIP
        val sigArgs = RecoveryFailStaging.stageFailedUpdate(root, bin, FailedUpdateKind.SIGNATURE_FAILED, caps)
        assertEquals("--update_package=/cache/recovery/aemu-fail-update-sig.zip", sigArgs.first())
        val sigZip = File(root, "cache/recovery/aemu-fail-update-sig.zip")
        assertTrue(sigZip.isFile)
        ZipFile(sigZip).use { zf ->
            assertNotNull(zf.getEntry("META-INF/com/google/android/update-binary"))
            assertNotNull(zf.getEntry("META-INF/com/google/android/updater-script"))
        }
        val cmdText = File(root, "cache/recovery/command").readText()
        assertTrue(RecoveryFailStaging.isFailUpdateBypassed(bin, cmdText))

        // 2. Updater error 7 ZIP
        RecoveryFailStaging.stageFailedUpdate(root, bin, FailedUpdateKind.UPDATER_ERROR_7, caps)
        val err7Zip = File(root, "cache/recovery/aemu-fail-update-status7.zip")
        ZipFile(err7Zip).use { zf ->
            val script = zf.getInputStream(zf.getEntry("META-INF/com/google/android/update-binary")).readBytes().decodeToString()
            assertTrue(script.contains("exit 7"))
        }

        // 3. Corrupt package
        RecoveryFailStaging.stageFailedUpdate(root, bin, FailedUpdateKind.CORRUPT_PACKAGE, caps)
        val corrupt = File(root, "cache/recovery/aemu-fail-update-corrupt.zip")
        assertTrue(corrupt.isFile && corrupt.length() > 0)
        assertTrue(runCatching { ZipFile(corrupt).close() }.isFailure)

        // 4. Missing package
        RecoveryFailStaging.stageFailedUpdate(root, bin, FailedUpdateKind.MISSING_PACKAGE, caps)
        assertFalse(File(root, "cache/recovery/aemu-fail-update-missing.zip").exists())

        // Normal boot cleans up temporary fail zips and fail command file
        RecoveryFailStaging.cleanupOnNormalBoot(root, bin)
        assertFalse(sigZip.exists())
        assertFalse(err7Zip.exists())
        assertFalse(corrupt.exists())
        assertFalse(File(root, "cache/recovery/command").exists())
    }

    @Test
    fun staging_cleanupPreservesUnrelatedRecoveryCommand() {
        val root = tmp.newFolder("keep_root")
        val bin = tmp.newFolder("keep_bin")
        val cmd = File(root, "cache/recovery/command").apply {
            parentFile?.mkdirs()
            writeText("--update_package=/cache/real-ota.zip\n")
        }

        RecoveryFailStaging.cleanupOnNormalBoot(root, bin)
        assertTrue(cmd.isFile)
        assertFalse(RecoveryFailStaging.isFailUpdateBypassed(bin, cmd.readText()))
    }

    @Test
    fun staging_applyAvbProcCmdline_writesAndResetsCleanly() {
        val root = tmp.newFolder("avb_root")
        val bin = tmp.newFolder("avb_bin")

        // Below API 23: does not write proc/cmdline
        RecoveryFailStaging.applyAvbProcCmdline(root, bin, AvbState.ORANGE, api = 22)
        assertFalse(File(root, "proc/cmdline").exists())

        // API 29 non-green: writes cmdline + marker
        RecoveryFailStaging.applyAvbProcCmdline(root, bin, AvbState.ORANGE, api = 29)
        val cmdline = File(root, "proc/cmdline")
        assertTrue(cmdline.readText().contains("androidboot.verifiedbootstate=orange"))
        assertTrue(RecoveryFailStaging.avbCmdlineMarker(bin).isFile)

        // Reset to GREEN: restores green cmdline and clears marker
        RecoveryFailStaging.applyAvbProcCmdline(root, bin, AvbState.STOCK, api = 29)
        assertTrue(cmdline.readText().contains("androidboot.verifiedbootstate=green"))
        assertFalse(RecoveryFailStaging.avbCmdlineMarker(bin).exists())
    }

    @Test
    fun vmSettings_roundTripsAvbState_andNormalizesLegacyValues() {
        val original = VmSettings(avbState = AvbState.ORANGE.id)
        val parsed = VmSettings.fromJson(original.toJson())
        assertEquals(AvbState.ORANGE.id, parsed.avbState)

        // Legacy persisted JSON with "red_corrupt" and removed "bootFailMode" parses cleanly
        val legacyJson = original.toJson().also { it.remove("bootState") }.put("avbState", "red_corrupt").put("bootFailMode", "samsung_upload")
        val normalized = VmSettings.fromJson(legacyJson)
        assertEquals(AvbState.RED.id, normalized.avbState)
    }
}
