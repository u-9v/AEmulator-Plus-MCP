/* Added for AEmulator Plus, 2026-12-08: firmware-verified device failure scenarios
 * (live modem/CP crashes, real /sbin/recovery corrupt-data & failed-update boots,
 * and real Android Verified Boot properties / /proc/cmdline).
 * GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Android Verified Boot (Verified Boot 1.0 on API 23–25, AVB 2.0 on API 26+) boot states.
 *
 * STOCK is the default (no overrides). Every other state injects the real
 * bootloader `ro.boot.*` system properties and `/proc/cmdline` flags (`androidboot.*`) so
 * the guest firmware itself observes that verified boot state on the next boot, and drives the attested RootOfTrust
 * ([BootAttestation]).
 */
enum class AvbState(val id: String) {
    /** Nothing is changed: no boot properties, no attestation hook, the original software attestation certificates. */
    STOCK("stock"),
    GREEN("green"),
    YELLOW("yellow"),
    ORANGE("orange"),
    RED("red");

    val isSet: Boolean get() = this != STOCK
    val locked: Boolean get() = this != ORANGE
    /** KeyMint VerifiedBootState: Verified, SelfSigned, Unverified, Failed. */
    val attestationValue: Int get() = when (this) { STOCK, GREEN -> 0; YELLOW -> 1; ORANGE -> 2; RED -> 3 }

    /** Real bootloader properties injected into the guest when this AVB state is active. */
    fun bootProperties(api: Int = 26, isSamsung: Boolean = false): Map<String, String> {
        if (this == STOCK || api < MIN_API) return emptyMap()
        val props = LinkedHashMap<String, String>()
        when (this) {
            STOCK -> return emptyMap()
            GREEN -> {
                props["ro.boot.verifiedbootstate"] = "green"
                props["ro.boot.flash.locked"] = "1"
                props["ro.boot.veritymode"] = "enforcing"
                if (api >= 26) props["ro.boot.vbmeta.device_state"] = "locked"
            }
            YELLOW -> {
                props["ro.boot.verifiedbootstate"] = "yellow"
                props["ro.boot.flash.locked"] = "1"
                props["ro.boot.veritymode"] = "enforcing"
                if (api >= 26) props["ro.boot.vbmeta.device_state"] = "locked"
            }
            ORANGE -> {
                props["ro.boot.verifiedbootstate"] = "orange"
                props["ro.boot.flash.locked"] = "0"
                props["ro.boot.veritymode"] = "enforcing"
                if (api >= 26) props["ro.boot.vbmeta.device_state"] = "unlocked"
            }
            RED -> {
                props["ro.boot.verifiedbootstate"] = "red"
                props["ro.boot.flash.locked"] = "1"
                props["ro.boot.veritymode"] = "eio"
                if (api >= 26) props["ro.boot.vbmeta.device_state"] = "locked"
            }
        }
        if (isSamsung) props["ro.boot.warranty_bit"] = if (this == GREEN) "0" else "1"
        return props
    }

    /** Kernel `/proc/cmdline` tokens matching this verified boot state. */
    fun cmdlineString(api: Int = 26): String = when (this) {
        STOCK -> "androidboot.verifiedbootstate=green androidboot.veritymode=enforcing"
        GREEN -> buildString {
            append("androidboot.verifiedbootstate=green androidboot.veritymode=enforcing androidboot.flash.locked=1")
            if (api >= 26) append(" androidboot.vbmeta.device_state=locked")
        }
        YELLOW -> buildString {
            append("androidboot.verifiedbootstate=yellow androidboot.veritymode=enforcing androidboot.flash.locked=1")
            if (api >= 26) append(" androidboot.vbmeta.device_state=locked")
        }
        ORANGE -> buildString {
            append("androidboot.verifiedbootstate=orange androidboot.veritymode=enforcing androidboot.flash.locked=0")
            if (api >= 26) append(" androidboot.vbmeta.device_state=unlocked")
        }
        RED -> buildString {
            append("androidboot.verifiedbootstate=red androidboot.veritymode=eio androidboot.flash.locked=1")
            if (api >= 26) append(" androidboot.vbmeta.device_state=locked")
        }
    }

    companion object {
        /** Android 6.0 (Marshmallow) introduced Verified Boot `ro.boot.verifiedbootstate`. */
        const val MIN_API = 23

        /** Android 8.0 (Oreo) introduced AVB 2.0 `ro.boot.vbmeta.*` properties. */
        const val AVB2_API = 26

        fun fromId(id: String?): AvbState {
            val normalized = id?.trim()?.lowercase() ?: return STOCK
            if (normalized == "red_corrupt" || normalized == "red_no_os") return RED
            return entries.firstOrNull { it.id == normalized } ?: STOCK
        }
    }
}

/** How a real RIL / Radio HAL modem (CP) crash behaves. */
enum class ModemCrashMode(val id: String) {
    /** Subsystem Restart (SSR): crashes RIL/Radio HAL, then automatically restarts after [FailScenarioPolicy.MODEM_SSR_RECOVER_MS]. */
    SSR_RECOVER("ssr"),
    /** Persistent crash: keeps RIL/Radio HAL down until recovered manually or the VM reboots. */
    PERMANENT("permanent");

    companion object {
        fun fromId(id: String?): ModemCrashMode =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: SSR_RECOVER
    }
}

/** Standard `--reason=` argument passed to real `/sbin/recovery` alongside `--prompt_and_wipe_data`. */
enum class RecoveryCorruptReason(val id: String, val flagValue: String) {
    DATA_CORRUPT("data_corrupt", "data_corrupt"),
    RESCUE_PARTY("rescue_party", "RescueParty"),
    INIT_USER0_FAILED("init_user0_failed", "init_user0_failed"),
    FS_MGR_MOUNT_ALL("fs_mgr_mount_all", "fs_mgr_mount_all");

    companion object {
        fun fromId(id: String?): RecoveryCorruptReason =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: DATA_CORRUPT
    }
}

/** Real failing update package staged in `/cache/recovery/` for the firmware's own `/sbin/recovery` to fail on. */
enum class FailedUpdateKind(val id: String, val fileName: String) {
    /** Valid ZIP without a valid OEM whole-file signature (triggers real signature verification error in stock recovery). */
    SIGNATURE_FAILED("sig", "aemu-fail-update-sig.zip"),
    /** Truncated/corrupt non-ZIP file (triggers real failed-to-map / corrupt archive error in recovery). */
    CORRUPT_PACKAGE("corrupt", "aemu-fail-update-corrupt.zip"),
    /** Points `--update_package` to a nonexistent file (triggers real "Can't open ..." error in recovery). */
    MISSING_PACKAGE("missing", "aemu-fail-update-missing.zip"),
    /** Valid ZIP whose `update-binary` prints an assert failure and exits with status 7 (real ERROR: 7 on custom/eng recoveries, signature error on release stock recoveries). */
    UPDATER_ERROR_7("status7", "aemu-fail-update-status7.zip");

    val guestPath: String get() = "/cache/recovery/$fileName"

    companion object {
        fun fromId(id: String?): FailedUpdateKind =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: SIGNATURE_FAILED
    }
}

/** Structured explanation for why a failure scenario is disabled on the currently open firmware. */
enum class FailUnsupportedReason {
    NOT_IN_ANDROID_MODE,
    RADIO_DISABLED,
    NO_TELEPHONY_STACK,
    NO_RECOVERY_INSTALLED,
    RECOVERY_NO_PROMPT_AND_WIPE,
    RECOVERY_NO_UPDATE_PACKAGE,
    AVB_REQUIRES_API_23,
}

/** Whether a specific failure scenario is genuinely supported by the currently open firmware. */
data class ScenarioSupport(
    val supported: Boolean,
    val reason: FailUnsupportedReason? = null,
    /** Optional technical detail shown when supported (or recovery name when unsupported). */
    val detail: String? = null,
)

/** Capabilities detected directly from the VM's unpacked `/sbin/recovery` binary. */
data class RecoveryCapabilities(
    val installed: Boolean = false,
    val kind: RecoveryImage.Kind = RecoveryImage.Kind.STOCK,
    val supportsPromptAndWipe: Boolean = false,
    val supportsUpdatePackage: Boolean = false,
    val supportsReason: Boolean = false,
    val supportsLocale: Boolean = false,
)

/** Complete capability matrix probed from the currently open VM's firmware. */
data class FirmwareFailSupport(
    val isSamsung: Boolean,
    val api: Int,
    val recovery: RecoveryCapabilities,
    val modemCrash: ScenarioSupport,
    val cantLoadRecovery: ScenarioSupport,
    val verifiedBoot: ScenarioSupport,
    val failedUpdate: ScenarioSupport,
)

/** Pure helper functions and policies for firmware failure scenarios. */
object FailScenarioPolicy {
    /** Default automatic recovery delay for Subsystem Restart (SSR) modem crashes. */
    const val MODEM_SSR_RECOVER_MS = 6_000L

    private val SAMSUNG_MODEL_PREFIXES = listOf("SM-", "GT-", "SHV-", "SCH-", "SGH-", "SPH-", "SC-", "SCV", "SHW-", "EK-")

    /** True when the VM represents a Samsung firmware (brand, TouchWiz/One UI skin, model prefix, or CSC). */
    fun isSamsungDevice(
        brand: String,
        skin: String,
        model: String,
        buildPropSamsung: Boolean = false,
    ): Boolean {
        if (buildPropSamsung) return true
        if (brand.equals("samsung", ignoreCase = true)) return true
        if (skin.contains("touchwiz", ignoreCase = true) ||
            skin.contains("one ui", ignoreCase = true) ||
            skin.contains("samsung", ignoreCase = true)
        ) return true
        val upperModel = model.trim().uppercase()
        return SAMSUNG_MODEL_PREFIXES.any { upperModel.startsWith(it) }
    }
}

/**
 * Inspects a VM's actual firmware tree and unpacked recovery binary to determine which
 * failure mechanisms the firmware genuinely implements and can execute in user-mode emulation.
 */
object FirmwareFailInspector {

    /**
     * Scans `<recoveryDir>/sbin/recovery` for the actual getopt option strings compiled into
     * the firmware's recovery binary (`prompt_and_wipe_data`, `update_package`, `reason`, `locale`).
     */
    fun inspectRecovery(recoveryDir: File): RecoveryCapabilities {
        val bin = File(recoveryDir, "sbin/recovery")
        if (!bin.isFile) return RecoveryCapabilities(installed = false)
        val kind = RecoveryImage.kindOf(recoveryDir)
        val bytes = runCatching { bin.readBytes() }.getOrNull() ?: return RecoveryCapabilities(installed = true, kind = kind)
        val supportsPrompt = containsAscii(bytes, "prompt_and_wipe_data")
        val supportsUpdate = containsAscii(bytes, "update_package")
        val supportsReason = containsAscii(bytes, "reason")
        val supportsLocale = containsAscii(bytes, "locale")
        return RecoveryCapabilities(
            installed = true,
            kind = kind,
            supportsPromptAndWipe = supportsPrompt,
            supportsUpdatePackage = supportsUpdate,
            supportsReason = supportsReason,
            supportsLocale = supportsLocale,
        )
    }

    /**
     * Returns true when the firmware's root tree actually contains a telephony / RIL stack
     * (and does not declare `ro.radio.noril=true` on API > 8).
     */
    fun hasTelephonyStack(root: File, api: Int): Boolean {
        if (api > 8) {
            val noRil = readProp(root, "ro.radio.noril")?.trim()?.lowercase()
            if (noRil == "true" || noRil == "yes" || noRil == "1") return false
        }
        val probes = listOf(
            "system/bin/rild",
            "vendor/bin/rild",
            "system/bin/hw/rild",
            "vendor/bin/hw/rild",
            "system/lib/libril.so",
            "system/lib64/libril.so",
            "vendor/lib/libril.so",
            "vendor/lib64/libril.so",
            "system/framework/telephony-common.jar",
            "system/priv-app/TeleService",
            "system/priv-app/TeleService.apk",
            "system/priv-app/SecTeleService",
            "system/app/Phone.apk",
            "system/app/SecPhone.apk",
            "system/app/TeleService",
            "system/app/TeleService.apk",
        )
        if (probes.any { File(root, it).exists() }) return true
        if (api >= 26) {
            for (manifest in listOf("vendor/etc/vintf/manifest.xml", "system/etc/vintf/manifest.xml", "vendor/manifest.xml")) {
                val f = File(root, manifest)
                if (f.isFile && runCatching { f.readText().contains("android.hardware.radio") }.getOrDefault(false)) {
                    return true
                }
            }
            val vintfDir = File(root, "vendor/etc/vintf/manifest")
            if (vintfDir.isDirectory && vintfDir.listFiles().orEmpty().any {
                    it.isFile && runCatching { it.readText().contains("android.hardware.radio") }.getOrDefault(false)
                }
            ) return true
        }
        return false
    }

    /** Probes all failure scenarios against the currently open firmware. */
    fun inspect(
        root: File,
        recoveryDir: File,
        api: Int,
        brand: String,
        skin: String,
        model: String,
        buildPropSamsung: Boolean,
        radioEnabled: Boolean,
        inRecovery: Boolean,
        lowPowerBoot: Boolean,
        nativeBoot: Boolean,
    ): FirmwareFailSupport {
        val isSamsung = FailScenarioPolicy.isSamsungDevice(brand, skin, model, buildPropSamsung)
        val rec = inspectRecovery(recoveryDir)

        val modemCrash = when {
            inRecovery || lowPowerBoot || nativeBoot ->
                ScenarioSupport(false, FailUnsupportedReason.NOT_IN_ANDROID_MODE)
            !radioEnabled ->
                ScenarioSupport(false, FailUnsupportedReason.RADIO_DISABLED)
            !hasTelephonyStack(root, api) ->
                ScenarioSupport(false, FailUnsupportedReason.NO_TELEPHONY_STACK)
            else -> ScenarioSupport(
                supported = true,
                detail = if (api >= 26) "Radio HAL (aemu-radio)" else "RIL (/dev/socket/rild)",
            )
        }

        val cantLoadRecovery = when {
            !rec.installed ->
                ScenarioSupport(false, FailUnsupportedReason.NO_RECOVERY_INSTALLED)
            !rec.supportsPromptAndWipe ->
                ScenarioSupport(false, FailUnsupportedReason.RECOVERY_NO_PROMPT_AND_WIPE, detail = recoveryKindName(rec.kind))
            else -> ScenarioSupport(
                supported = true,
                detail = "${recoveryKindName(rec.kind)} (--prompt_and_wipe_data)",
            )
        }

        val verifiedBoot = when {
            api < AvbState.MIN_API ->
                ScenarioSupport(false, FailUnsupportedReason.AVB_REQUIRES_API_23)
            else -> ScenarioSupport(
                supported = true,
                detail = if (api >= AvbState.AVB2_API) "AVB 2.0 (ro.boot.vbmeta.*)" else "Verified Boot 1.0 (ro.boot.verifiedbootstate)",
            )
        }

        val failedUpdate = when {
            !rec.installed ->
                ScenarioSupport(false, FailUnsupportedReason.NO_RECOVERY_INSTALLED)
            !rec.supportsUpdatePackage ->
                ScenarioSupport(false, FailUnsupportedReason.RECOVERY_NO_UPDATE_PACKAGE, detail = recoveryKindName(rec.kind))
            else -> ScenarioSupport(
                supported = true,
                detail = "${recoveryKindName(rec.kind)} (--update_package)",
            )
        }

        return FirmwareFailSupport(
            isSamsung = isSamsung,
            api = api,
            recovery = rec,
            modemCrash = modemCrash,
            cantLoadRecovery = cantLoadRecovery,
            verifiedBoot = verifiedBoot,
            failedUpdate = failedUpdate,
        )
    }

    private fun recoveryKindName(kind: RecoveryImage.Kind): String = when (kind) {
        RecoveryImage.Kind.TWRP -> "TWRP"
        RecoveryImage.Kind.ORANGEFOX -> "OrangeFox"
        RecoveryImage.Kind.CWM -> "ClockworkMod"
        RecoveryImage.Kind.STOCK -> "Stock recovery"
    }

    private fun readProp(root: File, key: String): String? {
        val prefix = "$key="
        for (rel in listOf("vendor/build.prop", "system/build.prop", "default.prop", "prop.default")) {
            val f = File(root, rel)
            if (!f.isFile) continue
            val value = runCatching {
                f.useLines { lines ->
                    lines.map { it.trim() }
                        .firstOrNull { it.startsWith(prefix) }
                        ?.removePrefix(prefix)
                }
            }.getOrNull()
            if (value != null) return value
        }
        return null
    }

    internal fun containsAscii(haystack: ByteArray, needle: String): Boolean {
        val n = needle.toByteArray(Charsets.US_ASCII)
        if (n.isEmpty() || haystack.size < n.size) return false
        val first = n[0]
        val max = haystack.size - n.size
        var i = 0
        while (i <= max) {
            if (haystack[i] == first) {
                var j = 1
                while (j < n.size && haystack[i + j] == n[j]) j++
                if (j == n.size) return true
            }
            i++
        }
        return false
    }
}

/**
 * Stages real recovery arguments and failing OTA packages for the firmware's own `/sbin/recovery`,
 * and cleans up temporary test artifacts on the next normal Android boot.
 */
object RecoveryFailStaging {
    const val FAIL_UPDATE_PREFIX = "aemu-fail-update-"
    private const val RECOVERY_ARGS_FILE = "recovery-args"
    private const val BYPASS_OTA_FILE = "recovery-bypass-ota"
    private const val AVB_CMDLINE_MARKER = "avb-cmdline.marker"

    fun argsFile(binDir: File): File = File(binDir, RECOVERY_ARGS_FILE)
    fun bypassOtaFile(binDir: File): File = File(binDir, BYPASS_OTA_FILE)
    fun avbCmdlineMarker(binDir: File): File = File(binDir, AVB_CMDLINE_MARKER)

    /**
     * Stages real arguments for `/sbin/recovery` to show its native "Can't load Android system"
     * (`--prompt_and_wipe_data`) screen. Returns the staged argument list.
     */
    fun stageCantLoadRecovery(
        rootDir: File,
        binDir: File,
        reason: RecoveryCorruptReason,
        caps: RecoveryCapabilities,
    ): List<String> {
        val args = mutableListOf("--prompt_and_wipe_data")
        if (caps.supportsReason) args += "--reason=${reason.flagValue}"
        if (caps.supportsLocale) args += "--locale=en-US"
        writeRecoveryCommandAndArgs(rootDir, binDir, args, bypassHostOta = false)
        return args
    }

    /**
     * Stages a real failing update artifact in `/cache/recovery/` and writes `--update_package=...`
     * so the firmware's own `/sbin/recovery` runs and genuinely fails (bypassing host-side `DeltaOta`).
     */
    fun stageFailedUpdate(
        rootDir: File,
        binDir: File,
        kind: FailedUpdateKind,
        caps: RecoveryCapabilities,
    ): List<String> {
        val cacheRec = File(rootDir, "cache/recovery").apply { mkdirs() }
        val pkg = File(cacheRec, kind.fileName)
        when (kind) {
            FailedUpdateKind.SIGNATURE_FAILED -> writeUnsignedOtaZip(pkg, exitCode = 0)
            FailedUpdateKind.UPDATER_ERROR_7 -> writeUnsignedOtaZip(pkg, exitCode = 7)
            FailedUpdateKind.CORRUPT_PACKAGE -> {
                // Invalid ZIP header & truncated payload so minzip / ZipArchive fails opening/mapping.
                pkg.writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00, 0x00, 0x00, 0xFF.toByte(), 0xEE.toByte(), 0xDD.toByte(), 0xCC.toByte()))
                pkg.setReadable(true, false)
            }
            FailedUpdateKind.MISSING_PACKAGE -> {
                pkg.delete()
            }
        }
        val args = mutableListOf("--update_package=${kind.guestPath}")
        if (caps.supportsLocale) args += "--locale=en-US"
        writeRecoveryCommandAndArgs(rootDir, binDir, args, bypassHostOta = true)
        return args
    }

    /**
     * Consumes and deletes the one-shot recovery CLI arguments before launching `/sbin/recovery`.
     */
    fun consumeRecoveryArgs(binDir: File): List<String> {
        val f = argsFile(binDir)
        bypassOtaFile(binDir).delete()
        if (!f.isFile) return emptyList()
        val lines = runCatching {
            f.readLines(Charsets.UTF_8).map { it.trim() }.filter { it.isNotEmpty() }
        }.getOrDefault(emptyList())
        f.delete()
        return lines
    }

    /**
     * True when `/cache/recovery/command` belongs to a deliberate failed-update recovery boot
     * that must be handled by the firmware's own `/sbin/recovery` rather than host-side [OtaRecovery] / [DeltaOta].
     */
    fun isFailUpdateBypassed(binDir: File, commandText: String?): Boolean {
        if (bypassOtaFile(binDir).isFile) return true
        return commandText != null && commandText.contains(FAIL_UPDATE_PREFIX)
    }

    /**
     * Removes temporary failed-update test packages and stale fail-scenario recovery command files
     * when the VM boots normally into Android.
     */
    fun cleanupOnNormalBoot(rootDir: File, binDir: File) {
        argsFile(binDir).delete()
        bypassOtaFile(binDir).delete()
        val cacheRec = File(rootDir, "cache/recovery")
        if (cacheRec.isDirectory) {
            cacheRec.listFiles().orEmpty()
                .filter { it.isFile && it.name.startsWith(FAIL_UPDATE_PREFIX) }
                .forEach { it.delete() }
            val cmd = File(cacheRec, "command")
            if (cmd.isFile) {
                val txt = runCatching { cmd.readText(Charsets.UTF_8) }.getOrDefault("")
                if (txt.contains(FAIL_UPDATE_PREFIX) || txt.contains("--prompt_and_wipe_data")) {
                    cmd.delete()
                }
            }
        }
    }

    /**
     * Updates `<root>/proc/cmdline` to reflect [avbState] on API >= 23, or cleans up a previously
     * written cmdline when reset to [AvbState.STOCK].
     */
    fun applyAvbProcCmdline(rootDir: File, binDir: File, avbState: AvbState, api: Int) {
        val cmdline = File(rootDir, "proc/cmdline")
        val marker = avbCmdlineMarker(binDir)
        if (avbState.isSet && api >= AvbState.MIN_API) {
            runCatching {
                cmdline.parentFile?.mkdirs()
                cmdline.writeText(avbState.cmdlineString(api) + "\n", Charsets.UTF_8)
                cmdline.setReadable(true, false)
                marker.parentFile?.mkdirs()
                marker.writeText(avbState.id)
            }
        } else if (marker.isFile) {
            runCatching {
                cmdline.writeText(AvbState.STOCK.cmdlineString(api) + "\n", Charsets.UTF_8)
                cmdline.setReadable(true, false)
            }
            marker.delete()
        }
    }

    private fun writeRecoveryCommandAndArgs(
        rootDir: File,
        binDir: File,
        args: List<String>,
        bypassHostOta: Boolean,
    ) {
        val text = args.joinToString("\n") + "\n"
        val cmd = File(rootDir, "cache/recovery/command")
        cmd.parentFile?.mkdirs()
        cmd.writeText(text, Charsets.UTF_8)
        cmd.setReadable(true, false)

        val argsOut = argsFile(binDir)
        argsOut.parentFile?.mkdirs()
        argsOut.writeText(text, Charsets.UTF_8)

        val bypass = bypassOtaFile(binDir)
        if (bypassHostOta) bypass.writeText("1", Charsets.UTF_8) else bypass.delete()
    }

    private fun writeUnsignedOtaZip(dest: File, exitCode: Int) {
        val script = if (exitCode == 7) {
            """
            #!/sbin/sh
            OUTFD=${'$'}2
            if [ -n "${'$'}OUTFD" ]; then
              echo "ui_print Verifying current system..." >&${'$'}OUTFD
              echo "ui_print assert failed: apply_patch_check(\"/system/build.prop\")" >&${'$'}OUTFD
              echo "ui_print Updater process ended with ERROR: 7" >&${'$'}OUTFD
            fi
            exit 7
            """.trimIndent() + "\n"
        } else {
            "#!/sbin/sh\nexit 1\n"
        }
        val updaterScript = "ui_print(\"Verifying package...\");\nabort(\"Installation aborted.\");\n"
        val buf = ByteArrayOutputStream()
        ZipOutputStream(buf).use { zos ->
            zos.putNextEntry(ZipEntry("META-INF/com/google/android/update-binary"))
            zos.write(script.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("META-INF/com/google/android/updater-script"))
            zos.write(updaterScript.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        dest.parentFile?.mkdirs()
        FileOutputStream(dest).use { it.write(buf.toByteArray()) }
        dest.setReadable(true, false)
    }
}
