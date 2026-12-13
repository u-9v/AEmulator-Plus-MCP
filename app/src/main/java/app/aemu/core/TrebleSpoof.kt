/* Added for AEmulator Plus, 2026-12-08. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

/**
 * Optional properties that make apps see a Project Treble and/or system-as-root device. Spoofed, not emulated: no vendor
 * partition is split off and nothing is remounted.
 *
 * The Treble set is written when the zygote starts (and taken back before a zygote restart): the engine boots these images
 * with ro.treble.enabled=false on purpose, so the init-time work (linker configuration, the early HAL lookup) still sees that. It
 * cannot wait for boot completion: Build.IS_TREBLE_ENABLED is read once, when the zygote preloads android.os.Build, and an
 * app gets the zygote's value, so a later write left getprop (true) and Build.IS_TREBLE_ENABLED (false) disagreeing.
 */
object TrebleSpoof {
    const val MIN_API = 27

    fun supported(api: Int): Boolean = api >= MIN_API

    /** A VNDK version the image already has is kept. */
    fun trebleProps(api: Int, enabled: Boolean, current: (String) -> String?): Map<String, String> {
        if (!enabled || !supported(api)) return emptyMap()
        val vndk = current("ro.vndk.version")?.takeIf { it.isNotEmpty() } ?: api.toString()
        return linkedMapOf("ro.treble.enabled" to "true", "ro.vndk.version" to vndk, "ro.vndk.lite" to "false")
    }

    fun sarProps(api: Int, enabled: Boolean): Map<String, String> =
        if (enabled && supported(api)) mapOf("ro.build.system_root_image" to "true") else emptyMap()

    /** System-as-root mount table: "/" is the system image and /system is not a mount point of its own. */
    fun sarMounts(mounts: LinkedHashMap<String, String>) {
        mounts["/"] = "/dev/root / ext4 ro,relatime 0 0"
        mounts.remove("/system")
    }

    /**
     * Fixed 2026-12-09: "There's an internal problem with your device" at every boot with the Treble spoof on.
     *
     * Build.isBuildConsistent() (system_server, shown by ActivityTaskManager at systemReady) compares the partitions' fingerprints
     * only while Build.IS_TREBLE_ENABLED is false; once it is true (the spoof writes ro.treble.enabled=true when the zygote starts)
     * it runs libvintf's VintfObject.verifyWithoutAvb() instead. Here that fails: there is no device compatibility matrix
     * ("No device matrix file from device or from update package", result -19), and the framework matrix asks the device for
     * things a generic image on this engine cannot show (every non-optional HAL, the vendor NDK / system SDK lists, the kernel's
     * SELinux policy version, which libselinux cannot read without selinuxfs). Nothing here is a real Treble device, so the matrices
     * are only what the check reads: the framework ones are made to ask for nothing that is not optional, and an empty device matrix
     * is put in when the image has none. The kernel entries are left as they are (the default kernel of 12+ is the one they name).
     */
    const val EMPTY_DEVICE_MATRIX =
        "<!-- the build check at boot (Build.isBuildConsistent, Treble spoof on) wants a device matrix to be there; it asks nothing of the framework -->\n" +
        "<compatibility-matrix version=\"1.0\" type=\"device\">\n</compatibility-matrix>\n"

    private val HAL_TAG = Regex("<hal\\b(?![^>]*\\boptional\\s*=)([^>]*?)(/?)>")
    private val NDK_SDK = Regex("<(vendor-ndk|system-sdk)\\b[^>]*>.*?</\\1>\\s*", RegexOption.DOT_MATCHES_ALL)
    private val SEPOLICY_VERSION = Regex("<kernel-sepolicy-version>\\s*[1-9][0-9]*\\s*</kernel-sepolicy-version>")

    /** A framework compatibility matrix that asks the device for nothing it cannot give; null when there is nothing to change. */
    fun relaxFrameworkMatrix(text: String): String? {
        if (!text.contains("type=\"framework\"")) return null
        val out = text
            .replace(HAL_TAG) { "<hal${it.groupValues[1]} optional=\"true\"${it.groupValues[2]}>" }
            .replace(NDK_SDK, "")
            .replace(SEPOLICY_VERSION, "<kernel-sepolicy-version>0</kernel-sepolicy-version>")
        return out.takeIf { it != text }
    }
}
