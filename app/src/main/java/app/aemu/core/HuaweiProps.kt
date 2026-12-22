/* AEmulator Plus addition: Huawei EMUI property chain. GPL-3.0; see LICENSE. */
package app.aemu.core

import java.io.File

/**
 * Huawei (EMUI 8/9 and later, HarmonyOS 2) firmware does not keep its identity in build.prop. Its own init reads a chain of
 * `local.prop` files after the build.prop files, one per layer of the "cust" scheme:
 *
 *   system/emui/base | oversea | oversea_honor | lite | superlite | pad  /prop/local.prop   (the EMUI flavour)
 *   odm/etc/prop, odm/hw_odm/<ODM>/prop                                                    (the hardware variant)
 *   product/etc/prop, product/hw/default/prop, product/region_comm/oversea/prop            (the product layer)
 *   product/hw_oem/<OEM>/prop, product/special_cust/<OEM>/hw/<region>/prop                (the model, e.g. JAT-L41HW)
 *   preas/oversea/prop                                                                      (the overseas package)
 *
 * EMUI 10 / 11 flagships (NOH, kirin9000) keep the product layer in a partition of its own, hw_product, with the same
 * folders as product/ above; both are read, hw_product over product.
 *   cust/hw/<region>/prop                                                                   (the region / carrier)
 *
 * and exports CUST_POLICY_DIRS (the same directories, the most specific first) to every process: libcfgfilepolicy and the
 * framework's HwCfgFilePolicy look up hw_launcher_default_config.xml, the default workspace, the wallpaper list, the
 * theme and the preinstalled-app lists in those directories.
 *
 * This VM runs no Huawei init: the property area came from build.prop only, so ro.build.version.emui, ro.product.model,
 * ro.config.marketing_name, ro.build.hw_emui_api_level ... were never set ("ro.build.version.emui is not defined",
 * the model of Settings > About was the board name, the launcher found no default layout, wallpaper or icon pack) and
 * "env CUST_POLICY_DIRS not set, use default" was logged by every process that reads a Huawei config file.
 */
object HuaweiProps {
    class Result(val props: LinkedHashMap<String, String>, val policyDirs: List<String>, val notes: List<String>) {
        val policyEnv: String get() = policyDirs.joinToString(":")
    }

    private val EMPTY = Result(LinkedHashMap(), emptyList(), emptyList())

    /**
     * Added 2026-12-20: [rel] under the root, or under system/ when only the system image carries it. Right after the import (the
     * Analyzer) a system image of Android 9+ still holds the product partition as system/product and the partitions it folded in
     * (odm, preas) are not at the root yet: TreeFixer promotes them when the VM starts. Looking only at the root found no
     * product/etc/prop/local.prop at analysis time, so the EMUI version (which EMUI 9.1 keeps there) was never seen.
     */
    private fun at(root: File, rel: String): File {
        val direct = File(root, rel)
        if (direct.exists()) return direct
        val inSystem = File(root, "system/$rel")
        return if (inSystem.exists()) inSystem else direct
    }

    /** The partitions that carry the product layer, lowest priority first. */
    private val PRODUCTS = listOf("product", "hw_product")

    /** The property files of the layers; [rel] is the directory that holds `prop/local.prop`. */
    private class Layer(val label: String, val dir: File, val rel: String)

    /** True for a tree with the Huawei local.prop scheme. */
    fun isEmui(root: File): Boolean =
        File(root, "system/emui/base/prop/local.prop").isFile ||
            (at(root, "product/hw_oem").isDirectory && at(root, "product/etc/prop/local.prop").isFile) ||
            at(root, "hw_product/hw_oem").isDirectory ||
            at(root, "odm/hw_odm").isDirectory

    /**
     * The properties and policy directories of the tree under [root].
     *
     * [known] are the properties already decided (the VM settings' boot properties and what the app manages): they pick the
     * model directory and win over the files. [tree] are the values of the firmware's build.prop files (brand, model hints).
     * [hints] are free texts that may carry the model name (the import's file name, the image name).
     */
    fun resolve(root: File, known: Map<String, String>, tree: Map<String, String>, hints: List<String>): Result {
        if (!isEmui(root)) return EMPTY
        val notes = ArrayList<String>()
        val ctx = LinkedHashMap<String, String>().apply { putAll(tree); putAll(known) }
        @Suppress("NAME_SHADOWING")
        val hints = hints + runCatching { File(root, PACKAGE_NOTE).readLines().filter { it.isNotBlank() } }.getOrDefault(emptyList())
        val layers = ArrayList<Layer>()

        fun layer(label: String, rel: String) {
            val d = at(root, rel)
            if (d.isDirectory) layers += Layer(label, d, rel)
        }

        // 1. the EMUI flavour: base always; "oversea" with the overseas package; "oversea_honor" for the Honor brand there
        val overseas = at(root, "preas/oversea").isDirectory || PRODUCTS.any { at(root, "$it/region_comm/oversea").isDirectory }
        val honor = listOf("ro.product.brand", "ro.product.odm.brand", "ro.product.system.brand")
            .any { ctx[it].equals("honor", ignoreCase = true) }
        layer("emui base", "system/emui/base")
        val flavour = File(root, "system/emui")
        if (overseas && flavour.isDirectory) {
            layer("emui oversea", "system/emui/oversea")
            if (honor) layer("emui oversea_honor", "system/emui/oversea_honor")
        } else if (ctx["ro.build.characteristics"]?.contains("tablet") == true) layer("emui pad", "system/emui/pad")

        // 2. the hardware variant (odm)
        layer("odm", "odm/etc")
        val odmDir = pick(listOf(at(root, "odm/hw_odm")), "odm", listOf("ro.hw.odmName", "ro.product.hw_odm", "ro.boot.hw_odm"), ctx, hints, notes, suffix = "", guess = false)
        if (odmDir != null) layers += Layer("odm ${odmDir.name}", odmDir, "odm/hw_odm/${odmDir.name}")

        // 3. the product layer
        for (p in PRODUCTS) {
            layer(p, "$p/etc")
            layer("$p default", "$p/hw/default")
            if (overseas) layer("$p oversea", "$p/region_comm/oversea")
        }

        val named = regionNamedBy(root, ctx, hints)

        // 4. the model (hw_oem) and its region specifics
        val oemDir = pick(PRODUCTS.reversed().map { at(root, "$it/hw_oem") }, "model",
            listOf("ro.hw.oemName", "ro.product.hw_oem", "ro.boot.hw_oem", "ro.product.model", "ro.product.odm.model"), ctx, hints, notes,
            suffix = "HW", guess = true,
            // nothing names the model: one with a folder for the package's region, and for an overseas build not a mainland one
            prefer = { d ->
                (if (named != null && PRODUCTS.any { at(root, "$it/special_cust/${d.name}/hw/$named").isDirectory }) 2 else 0) +
                    (if (overseas && !MAINLAND.containsMatchIn(d.name)) 1 else 0)
            })
        var region: String? = null
        if (oemDir != null) {
            val p = if (oemDir.parentFile == at(root, "hw_product/hw_oem")) "hw_product" else "product"
            layers += Layer("model ${oemDir.name}", oemDir, "$p/hw_oem/${oemDir.name}")
            val sc = at(root, "$p/special_cust/${oemDir.name}/hw")
            // the model's own region folder: the named region when it has one, nothing when the model has no folder for it
            // (a layer of another country would be worse than none), else the usual pick
            region = if (named != null) named.takeIf { File(sc, it).isDirectory } else pickRegion(sc, ctx, notes)
            if (region != null) layers += Layer("model region $region", File(sc, region), "$p/special_cust/${oemDir.name}/hw/$region")
        }

        // 5. the overseas package and the region
        if (overseas) layer("preas oversea", "preas/oversea")
        // Added 2026-12-19: the region the customization package names (update_sd_cust_JAT-L41HW_hw_eea.zip -> eea). Without it the
        // pick fell to the first of "normal, eu, eea ..." that exists: "eu", another region's launcher layout and carrier files.
        val custRegion = (named?.takeIf { at(root, "cust/hw/$it").isDirectory } ?: region?.takeIf { at(root, "cust/hw/$it").isDirectory })
            ?: pickRegion(at(root, "cust/hw"), ctx, notes)
        if (named != null && custRegion == named) notes += "cust region $named: named by the customization package"
        if (custRegion != null) layers += Layer("cust $custRegion", at(root, "cust/hw/$custRegion"), "cust/hw/$custRegion")

        // the files, lowest priority first; a later file's value replaces an earlier one's (the local.prop chain overwrites the
        // generic build.prop: ro.product.manufacturer is "unknown" in the system's, HUAWEI in the chain's)
        val props = LinkedHashMap<String, String>()
        val skipped = ArrayList<String>()
        var files = 0
        for (l in layers) {
            val f = File(l.dir, "prop/local.prop")
            if (!f.isFile) continue
            val text = runCatching { f.readText(Charsets.UTF_8) }.getOrNull() ?: continue
            val parsed = PropArea.parseProps(text)
            if (parsed.isEmpty()) continue
            files++
            for ((k, v) in parsed) if (k !in known && !managed(k)) {
                // Added 2026-12-19: "no-need" is the cust scheme's "nothing to do" marker (the guest logged "software version: no-need",
                // Settings > About showed it as the build number). Real init fills the build identity from the version image; here it
                // must never replace the value build.prop has.
                if (isPlaceholder(k, v)) { skipped += "$k (${l.rel})"; continue }
                props[k] = v
            }
            notes += "${l.rel}/prop/local.prop: ${parsed.size} properties (${l.label})"
        }

        if (skipped.isNotEmpty()) notes += "placeholder values (no-need) not taken: ${skipped.joinToString()}"

        // what the real init also derives, so the apps that ask for them find them
        derive(props, ctx, oemDir?.name, custRegion)

        // CUST_POLICY_DIRS: the most specific directory first, then up to the EMUI flavour
        // Modified 2026-12-19: /product/etc and /odm/etc stay in the list. On a split EMUI 9.1 tree the product layer's own files are
        // there (product/etc/media/bootanimation.zip, vbootanim.conf, xml/hw_launcher_default_config.xml): libcfgfilepolicy looks a
        // file up as <dir>/<relative name> in every directory of the list, so with these two left out the Huawei boot animation
        // was never found and bootanimation fell back to the AOSP one. They are the lowest layers of their group, so a model or
        // region file still wins.
        val dirs = layers.map { "/" + it.rel }.reversed().toMutableList()
        val dataCust = File(root, "data/cust")
        if (dataCust.isDirectory) dirs.add(0, "/data/cust")
        notes += "CUST_POLICY_DIRS=${dirs.joinToString(":")}"
        if (files == 0) return Result(LinkedHashMap(), dirs, notes)
        return Result(props, dirs, notes)
    }

    /** Properties this app decides itself on every start (display, boot, debug, emulator plumbing); the firmware's value never replaces them. */
    private val MANAGED = setOf(
        "ro.sf.lcd_density", "ro.sf.hwrotation", "ro.zygote", "ro.secure", "ro.debuggable", "ro.adb.secure", "ro.serialno", "ro.hardware",
        "ro.property_service.version", "persist.sys.usb.config", "persist.sys.timezone", "ro.setupwizard.mode", "ro.build.type", "ro.opengles.version",
    )
    private val MANAGED_PREFIX = listOf("qemu.", "ro.kernel.", "ro.aemu.", "debug.aemu.", "ro.boot.", "ro.crypto.", "init.svc.", "sys.", "service.")

    /** A build / version property whose value is the cust scheme's "no-need" marker; public for the test. */
    fun isPlaceholder(k: String, v: String): Boolean =
        v.trim().equals("no-need", ignoreCase = true) &&
            (k.startsWith("ro.build.") || k.contains("version", ignoreCase = true) || k.contains("display", ignoreCase = true))

    /** True for a property the app owns ([MANAGED]); public for the test. */
    fun managed(k: String): Boolean = k in MANAGED || MANAGED_PREFIX.any { k.startsWith(it) }

    /**
     * What the files may leave out and the directory names give: the model directory names the model (JAT-L41HW -> JAT-L41), the
     * region directory the country. The generic MediaTek system says manufacturer "unknown"; a Huawei phone says HUAWEI.
     */
    private fun derive(props: LinkedHashMap<String, String>, ctx: Map<String, String>, oem: String?, region: String?) {
        fun have(k: String) = !props[k].isNullOrEmpty() || !ctx[k].isNullOrEmpty()
        if (oem != null) {
            if (!have("ro.hw.oemName")) props["ro.hw.oemName"] = oem
            val model = oem.removeSuffix("HW")
            val board = ctx["ro.product.device"]
            // only when nothing named a model: the board's codename (k62v1_64_mex_a32) is not one
            if (props["ro.product.model"].isNullOrEmpty() && (ctx["ro.product.model"].isNullOrEmpty() || ctx["ro.product.model"] == board))
                props["ro.product.model"] = model
        }
        if (region != null && !have("ro.hw.country")) props["ro.hw.country"] = region
        val man = props["ro.product.manufacturer"] ?: ctx["ro.product.manufacturer"]
        if (man.isNullOrEmpty() || man.equals("unknown", ignoreCase = true)) props["ro.product.manufacturer"] = "HUAWEI"
        // Android 10+ reads the partition-qualified names; the system's follow the plain ones
        for (w in listOf("model", "manufacturer"))
            props["ro.product.$w"]?.let { v -> if (props["ro.product.system.$w"].isNullOrEmpty()) props["ro.product.system.$w"] = v }
    }

    /**
     * Which of the directories in [parent] the phone was. A property of [ctx] that names it (the VM settings' boot properties win)
     * or a text in [hints] that holds the name; with neither, the directory of the largest version family (the first, listed in the
     * log so the person can choose another with the boot property `ro.hw.oemName`).
     */
    private fun pick(parents: List<File>, what: String, keys: List<String>, ctx: Map<String, String>, hints: List<String>, notes: MutableList<String>, suffix: String, guess: Boolean, prefer: (File) -> Int = { 0 }): File? {
        val dirs = parents.flatMap { it.listFiles().orEmpty().toList() }.filter { it.isDirectory && File(it, "prop/local.prop").isFile }
            .distinctBy { it.name }.sortedBy { it.name.lowercase() }
        if (dirs.isEmpty()) return null
        fun norm(s: String) = s.trim().uppercase().replace("_", "-")
        fun matches(d: File, w: String): Boolean {
            val n = norm(d.name); val x = norm(w)
            if (x.isEmpty()) return false
            return n == x || n == x + norm(suffix) || (suffix.isNotEmpty() && n.removeSuffix(norm(suffix)) == x)
        }
        for (k in keys) {
            val w = ctx[k] ?: continue
            dirs.firstOrNull { matches(it, w) }?.let { notes += "$what directory ${it.name}: from $k=$w"; return it }
        }
        // the longest directory name found in a hint text wins (JAT-L21AHW over JAT-L21)
        val text = hints.joinToString(" ") { norm(it) }
        dirs.filter { d -> norm(d.name).let { n -> text.contains(n) || (suffix.isNotEmpty() && text.contains(n.removeSuffix(norm(suffix)))) } }
            .maxByOrNull { it.name.length }?.let { notes += "$what directory ${it.name}: named in the image's source name"; return it }
        // nothing says which one: the hardware variant (odm) is left out, the model takes the first, with the list
        if (!guess) { notes += "$what directory not named by the firmware (candidates: ${dirs.joinToString { it.name }}), none loaded"; return null }
        val first = dirs.maxByOrNull(prefer)!!   // ties: the first by name
        notes += "$what directory not named by the firmware: using ${first.name} (candidates: ${dirs.joinToString { it.name }}); " +
            "set ro.hw.oemName=<name> in the VM settings > boot properties to pick another"
        return first
    }

    /** A mainland China model code (NOH-AN00, NOH-AN00HK, JAD-AL50): only used to rank a guess on an overseas build. */
    private val MAINLAND = Regex("(?i)-(AL|TL|AN|TN|CL)\\d")

    /** Where the importer notes the names of the customization packages it took (update_sd_cust_JAT-L41HW_hw_eea.zip ...). */
    const val PACKAGE_NOTE = ".aemu-huawei-package"

    /**
     * The cust region a customization package's own name spells out (update_sd_cust_JAT-L41HW_hw_eea.zip -> eea): the package is
     * what the phone was flashed with, so it beats a guess from the locale. Only a region the tree has a folder for counts.
     */
    private fun regionNamedBy(root: File, ctx: Map<String, String>, hints: List<String>): String? {
        if (!ctx["ro.hw.country"].isNullOrEmpty() || !ctx["ro.hw.custPath"].isNullOrEmpty()) return null   // the settings / firmware say it
        val rx = Regex("(?i)(?:^|[^a-z0-9])hw[_-]([a-z0-9]+)")
        fun has(r: String) = at(root, "cust/hw/$r").isDirectory ||
            PRODUCTS.any { p -> at(root, "$p/special_cust").listFiles().orEmpty().any { File(it, "hw/$r").isDirectory } }
        return hints.flatMap { h -> rx.findAll(h).map { it.groupValues[1].lowercase() }.toList() }.firstOrNull { has(it) }
    }

    /** The region directory under [base] (`.../hw/<region>`): by ro.hw.country / ro.product.locale.region, else the one that fits the locale. */
    private fun pickRegion(base: File, ctx: Map<String, String>, notes: MutableList<String>): String? {
        val dirs = base.listFiles().orEmpty().filter { it.isDirectory }.map { it.name }.sorted()
        if (dirs.isEmpty()) return null
        listOf("ro.hw.country", "ro.hw.custPath", "ro.product.locale.region").forEach { k ->
            val v = ctx[k]?.substringAfterLast('/')?.lowercase() ?: return@forEach
            dirs.firstOrNull { it.equals(v, ignoreCase = true) }?.let { return it }
        }
        // overseas builds without a stated region: the generic one, else the first
        val pref = listOf("normal", "eu", "eea", "meafnaf", "la", "cea")
        val r = pref.firstOrNull { it in dirs } ?: dirs.first()
        notes += "region directory of ${base.name} not named by the firmware: using $r (candidates: ${dirs.joinToString()})"
        return r
    }
}
