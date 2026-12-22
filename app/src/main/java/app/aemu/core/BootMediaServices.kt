/* AEmulator Sunset addition, 2026-10-03. GPL-3.0. */
package app.aemu.core

import java.io.File

/** Optional firmware boot media only. Never auto-restart or run charging services. */
internal object BootMediaServices {
    /**
     * Boot-sound services: `playsound` (most Samsung firmware) and `powersnd` (older Samsung init.rc files that play
     * the power-on sound through their own service). Each is a disabled oneshot that init starts from a trigger.
     */
    val SOUND_SERVICES = setOf("playsound", "powersnd")

    /** Binaries init's `powersnd` service is known to run, tried in this order when init.rc names none. */
    private val POWERSND_BINARIES = listOf("samsungpowersoundplay", "powersnd")

    private val names = setOf("bootanim", "bootanimation", "samsungani", "playlogos1", "playlogo") + SOUND_SERVICES

    /**
     * Samsung 2.x (Galaxy S, Froyo/Gingerbread-era firmware) has no bootanimation.zip. Its init.rc starts one
     * oneshot service, `playlogos1`, which waits for SurfaceFlinger, paints bootsamsung.qmg / bootsamsungloop.qmg
     * straight into /dev/graphics/fb0, plays /system/etc/PowerOn.wav through MediaPlayer and quits by itself once
     * the framework sets dev.bootcomplete=1. InitPlan skips oneshot services, so it never ran here.
     */
    const val LEGACY_LOGO = "playlogos1"

    /**
     * The same job under another name: Samsung's S5P6442 phones (Galaxy 3 GT-I5801, 2.2) start `playlogo`, which plays
     * /system/media/bootani.qmg once. It also sizes its frames from fb0, but copies a whole screen out of a buffer the size
     * of the animation (240x400 there), so it has to be told the animation's size as the screen size (see [logoEnv]).
     */
    const val PLAYLOGO = "playlogo"
    const val PLAYLOGO_ANIMATION = "system/media/bootani.qmg"
    val LEGACY_LOGOS = listOf(LEGACY_LOGO, PLAYLOGO)

    /** Width and height from a Samsung QMG header ("QM", then little-endian 16-bit sizes at 6 and 8); null if unreadable. */
    fun qmgSize(file: File): Pair<Int, Int>? {
        val h = runCatching { file.inputStream().use { i -> ByteArray(10).also { java.io.DataInputStream(i).readFully(it) } } }
            .getOrNull() ?: return null
        if (h[0] != 'Q'.code.toByte() || h[1] != 'M'.code.toByte()) return null
        fun le16(at: Int) = (h[at].toInt() and 0xff) or ((h[at + 1].toInt() and 0xff) shl 8)
        val w = le16(6); val height = le16(8)
        return if (w in 1..2048 && height in 1..2048) w to height else null
    }

    /**
     * What the translator has to answer the boot logo program on fb0. It recognises `playlogos1` by name; `playlogo` gets
     * 32-bit pixels and the animation's size through its own environment. Empty for every other service.
     */
    fun logoEnv(root: File, service: String): Map<String, String> {
        if (service != PLAYLOGO) return emptyMap()
        val (w, h) = qmgSize(File(root, PLAYLOGO_ANIMATION)) ?: return emptyMap()
        return mapOf("GUEST_FB_LOGO32" to "1", "GUEST_FB_W" to "$w", "GUEST_FB_H" to "$h", "DHD_FB_W" to "$w", "DHD_FB_H" to "$h")
    }

    /** Marker file in the VM's bin directory: its presence turns the legacy boot logo/sound off. */
    const val LEGACY_LOGO_OFF = "no-bootlogo"

    /**
     * The `playlogos1` / `playlogo` service for firmware that uses it, or null (other API levels, binary missing, or an init.rc
     * that does not mention it). Without any readable init.rc the binary alone decides.
     */
    fun legacyLogo(root: File, api: Int): GuestService? {
        if (api !in 1..13) return null
        if (CustomBootAnimation.active(root)) return null      // a custom boot animation zip is shown by the standard program instead
        val rcs = rcFiles(root)
        val declared = InitPlan.parse(rcs).services
        return LEGACY_LOGOS.firstNotNullOfOrNull { if (rcs.isNotEmpty() && declared[it] == null) null else resolve(root, it) }
    }

    /** [plan] with the legacy boot logo placed right before zygote (after mediaserver); unchanged when not applicable. */
    fun withLegacyLogo(plan: List<GuestService>, root: File, api: Int): List<GuestService> {
        if (plan.any { it.name in LEGACY_LOGOS }) return plan
        val logo = legacyLogo(root, api) ?: return plan
        val z = plan.indexOfFirst { it.name == "zygote" }.let { if (it < 0) plan.size else it }
        return plan.toMutableList().also { it.add(z, logo) }
    }

    fun rcFiles(root: File): List<File> = listOf(root, File(root, "system/etc/init"))
        .flatMap { it.listFiles()?.filter { f -> f.isFile && f.name.endsWith(".rc") } ?: emptyList() }
        .filterNot { it.name.startsWith("init.charging") || it.name.startsWith("init.recovery") || it.name.startsWith("lpm") }
        .sortedBy { it.name }
    fun resolve(root: File, name: String): GuestService? {
        if (name !in names) return null
        // "playlogo" is a generic name: only the Samsung one, which has its QMG animation
        if (name == PLAYLOGO && qmgSize(File(root, PLAYLOGO_ANIMATION)) == null) return null
        if (name in setOf("bootanim", "bootanimation", "samsungani") && CustomBootAnimation.active(root)) return standardBootAnim(root)
        val rc = InitPlan.parse(rcFiles(root))
        val aliases = if (name in setOf("bootanim", "bootanimation")) listOf("bootanim", "samsungani", "bootanimation") else listOf(name)
        val service = aliases.firstNotNullOfOrNull { rc.services[it] }
        val argv = service?.argv ?: when (name) {
            "playsound" -> listOf("/system/bin/playsound")
            // the service is named powersnd, its binary is not always: Samsung's Lollipop init.rc runs samsungpowersoundplay
            "powersnd" -> listOf(POWERSND_BINARIES.map { "/system/bin/$it" }.firstOrNull { File(root, it.trimStart('/')).isFile } ?: "/system/bin/powersnd")
            "samsungani" -> listOf("/system/bin/samsungani")
            LEGACY_LOGO, PLAYLOGO -> listOf("/system/bin/$name")
            else -> listOf(if (File(root, "system/bin/samsungani").isFile) "/system/bin/samsungani" else "/system/bin/bootanimation")
        }
        if (argv.isEmpty() || !argv[0].startsWith('/')) return null
        val binary = File(root, argv[0].trimStart('/'))
        if (!binary.isFile || !binary.canonicalPath.startsWith(root.canonicalPath + File.separator)) return null
        return GuestService(if (name in SOUND_SERVICES || name in LEGACY_LOGOS) name else "bootanim", argv,
            service?.sockets?.toMap() ?: emptyMap(), optional = true)
    }
    /**
     * With a custom boot animation zip ([CustomBootAnimation]) the standard program is always the one that runs: whatever the
     * firmware's init.rc names for `bootanim` (Samsung's samsungani, a vendor program) is ignored, and so is playlogos1 (see
     * [legacyLogo]). The rc entry of `bootanim` / `bootanimation` still gives the sockets, and its arguments when it already names
     * the standard program. Null when the firmware has no /system/bin/bootanimation.
     */
    private fun standardBootAnim(root: File): GuestService? {
        val program = "/system/bin/bootanimation"
        if (!File(root, program.trimStart('/')).isFile) return null
        val rc = InitPlan.parse(rcFiles(root))
        val service = rc.services["bootanim"] ?: rc.services["bootanimation"]
        val own = service?.argv?.takeIf { it.firstOrNull()?.substringAfterLast('/') == "bootanimation" && it[0].startsWith('/') && File(root, it[0].trimStart('/')).isFile }
        return GuestService("bootanim", own ?: listOf(program), service?.sockets?.toMap() ?: emptyMap(), optional = true)
    }

    /** True for Samsung TouchWiz firmware (same skin test TreeFixer uses). */
    fun isTouchWiz(skin: String) = skin.contains("TouchWiz", ignoreCase = true)

    /**
     * Boot media to launch proactively on TouchWiz: whichever of samsungani / playsound exist in /system/bin, plus
     * powersnd when the firmware's init declares that service (its binary name is too generic to start on a guess).
     * Anything absent is silently left out; a non-TouchWiz firmware gets nothing.
     */
    fun touchWizBootMedia(root: File, skin: String): List<String> {
        if (!isTouchWiz(skin)) return emptyList()
        val declared = lazy { InitPlan.parse(rcFiles(root)).services.keys }
        return listOf("samsungani", "playsound", "powersnd").filter {
            // powersnd: init must declare the service, and whatever binary it names (or a known one) must exist
            if (it == "powersnd") "powersnd" in declared.value && resolve(root, "powersnd") != null
            else File(root, "system/bin/$it").isFile
        }
    }

    fun triggers(root: File, property: String, value: String): List<Pair<Boolean, String>> {
        // Deliberately not a general init trigger interpreter.
        if (property != "service.bootanim.exit") return emptyList()
        val result = ArrayList<Pair<Boolean, String>>()
        for (file in rcFiles(root)) {
            var matching = false
            for (raw in file.readLines()) {
                val tokens = raw.substringBefore('#').trim().split(Regex("\\s+"))
                if (tokens[0] == "on") matching = tokens.size == 2 && tokens[1] == "property:$property=$value"
                else if (tokens[0] == "service") matching = false
                else if (matching && tokens.size == 2 && tokens[0] in setOf("start", "stop") && tokens[1] in names)
                    result += (tokens[0] == "start") to tokens[1]
            }
        }
        return result.distinct()
    }
}
