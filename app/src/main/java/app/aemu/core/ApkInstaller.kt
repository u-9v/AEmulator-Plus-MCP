/* AEmulator Plus addition, 2026-11-29: installs what the person picked on the phone into the running guest: a plain APK,
 * an app bundle (XAPK, APKS, APKM) or an app from the phone's own list together with its splits.
 * GPL-3.0; see LICENSE and NOTICE.md.
 *
 * Why a session: `pm install-multiple` does not exist. `adb install-multiple` is the adb client doing
 * `pm install-create`, `pm install-write` for each file and `pm install-commit`. The old code ran `pm install-multiple`, got
 * "unknown command", fell back to the base APK alone and showed that install's INSTALL_FAILED_MISSING_SPLIT. */
package app.aemu.core

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import app.aemu.R
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

class ApkInstaller(private val ctx: Context, private val vm: GuestVm) {

    private companion object {
        /** Folder in the shared card where the files wait for the guest's package manager; removed afterwards. */
        const val STAGE = "aemu-install"
    }

    private fun log(s: String) = vm.log("install: $s")

    private fun sq(s: String) = "'" + s.replace("'", "'\\''") + "'"

    /**
     * A file picked on the phone: a plain APK as before, or an XAPK / APKS / APKM bundle (recognised by what is inside, not by
     * the extension). Blocking. [say] shows progress; the returned text is the result to show.
     */
    fun installUri(uri: Uri, say: (String) -> Unit): String {
        val card = Sdcard.hostDir(vm.paths) ?: return ctx.getString(R.string.m_failed)
        val copy = if (uri.scheme == "file") null else File(ctx.cacheDir, "aemu-picked.tmp")
        try {
            val local = if (copy == null) File(uri.path ?: return ctx.getString(R.string.m_failed)) else copy
            if (copy != null) {
                val ok = runCatching { ctx.contentResolver.openInputStream(uri)!!.use { i -> copy.outputStream().use { o -> i.copyTo(o) } } }.isSuccess
                if (!ok) return ctx.getString(R.string.m_failed)
            }
            val bundle = runCatching {
                ZipFile(local).use { z -> z.getEntry("AndroidManifest.xml") == null && z.entries().asSequence().any { it.name.endsWith(".apk", true) } }
            }.getOrDefault(false)
            return if (bundle) installBundle(local, card, displayName(uri), say) else installPlain(local, card, displayName(uri))
        } finally {
            copy?.delete()
            File(card, STAGE).deleteRecursively()
        }
    }

    /**
     * An app from the phone's own list: [files] are its base APK first, then its splits ([hostAppApkFiles]). The splits that
     * fit the guest are installed together in one session; if they cannot be matched, the base APK alone is tried.
     */
    fun installHostApp(files: List<File>, label: String): String {
        val card = Sdcard.hostDir(vm.paths) ?: return ctx.getString(R.string.m_failed)
        try {
            val parts = files.map { f ->
                ApkPart(f.name, readMeta(f) ?: SplitNames.fallbackMeta(f.name)) { f.inputStream() }
            }
            val sel = SplitSelector.select(parts, target(), allLanguages = true)
            val chosen = if (sel.error != null) listOf(parts.first()) else sel.chosen
            log("$label: ${files.size} APK(s) on the phone, installing ${chosen.joinToString { it.name }}" +
                (if (sel.missingAbis.isNotEmpty()) "; no split for the guest's ABIs ${sel.missingAbis}" else ""))
            val out = installStaged(stage(card, chosen))
            seedOwners()
            return result(out, label, abiHint(sel))
        } catch (e: Exception) {
            log("$label failed: $e")
            return ctx.getString(R.string.m_install_app_no_apk)
        } finally {
            File(card, STAGE).deleteRecursively()
        }
    }

    private fun installPlain(apk: File, card: File, name: String): String {
        val out = installStaged(stage(card, listOf(ApkPart(apk.name, SplitNames.fallbackMeta(apk.name)) { apk.inputStream() })))
        seedOwners()
        return result(out, name, null)
    }

    private fun installBundle(local: File, card: File, fallbackName: String, say: (String) -> Unit): String {
        return ZipFile(local).use { zip ->
            val all = zip.entries().asSequence().filter { !it.isDirectory }.toList()
            val manifest = all.firstOrNull { it.name.equals("manifest.json", true) }?.let { e ->
                runCatching { JSONObject(zip.getInputStream(e).use { it.readBytes().toString(Charsets.UTF_8) }) }.getOrNull()
            }
            val name = manifest?.optString("name")?.takeIf { it.isNotBlank() } ?: fallbackName
            // an XAPK lists its APKs; otherwise every APK that is not game data or an instant-app variant
            val listed = manifest?.optJSONArray("split_apks")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("file")?.takeIf { f -> f.isNotEmpty() } }.toSet()
            }.orEmpty()
            var apks = all.filter { it.name.endsWith(".apk", true) && !it.name.startsWith("Android/", true) && !it.name.startsWith("instant/", true) }
            if (listed.isNotEmpty()) apks.filter { it.name in listed }.takeIf { it.isNotEmpty() }?.let { apks = it }

            val parts = apks.map { e -> ApkPart(e.name, readMeta(zip, e) ?: SplitNames.fallbackMeta(e.name), groupOf(e.name)) { zip.getInputStream(e) } }
            val sel = SplitSelector.select(parts, target(), allLanguages = false)
            when (sel.error) {
                null -> {}
                SelectError.NEEDS_SPLIT_SUPPORT -> return@use ctx.getString(R.string.m_install_bundle_needs_api21)
                else -> return@use ctx.getString(R.string.m_install_bundle_empty)
            }
            log("$name: bundle of ${parts.size} APK(s), installing ${sel.chosen.joinToString { it.name }}" +
                (if (sel.missingAbis.isNotEmpty()) "; no split for the guest's ABIs ${sel.missingAbis}" else ""))
            val out = installStaged(stage(card, sel.chosen))
            val ok = succeeded(out)
            if (ok) {
                say(ctx.getString(R.string.m_install_obb))
                runCatching { copyExpansions(zip, all, manifest, card) }.onFailure { log("game data: $it") }
            }
            seedOwners()
            result(out, name, abiHint(sel))
        }
    }

    private fun groupOf(entry: String): ApkGroup {
        val n = entry.lowercase(Locale.ROOT)
        return when {
            n.startsWith("standalones/") -> ApkGroup.STANDALONE
            n == "universal.apk" || n.endsWith("/universal.apk") -> ApkGroup.UNIVERSAL
            else -> ApkGroup.SPLIT
        }
    }

    /** The manifest of an APK nested in a bundle: read sequentially, only up to AndroidManifest.xml. */
    private fun readMeta(zip: ZipFile, e: ZipEntry): ApkMeta? = runCatching {
        ZipInputStream(BufferedInputStream(zip.getInputStream(e))).use { zin ->
            var meta: ApkMeta? = null
            while (true) {
                val inner = zin.nextEntry ?: break
                if (inner.name == "AndroidManifest.xml") { meta = Axml.readMeta(zin.readBytes()); break }
            }
            meta
        }
    }.getOrNull()

    private fun readMeta(apk: File): ApkMeta? = runCatching {
        ZipFile(apk).use { z -> z.getEntry("AndroidManifest.xml")?.let { e -> Axml.readMeta(z.getInputStream(e).use { it.readBytes() }) } }
    }.getOrNull()

    /** What the guest can run and show: its ABIs (best first), density, and the languages the person reads. */
    private fun target(): GuestTarget {
        fun prop(k: String) = vm.props.get(k)?.trim()?.takeIf { it.isNotEmpty() }
        val listed = (prop("ro.product.cpu.abilist")
            ?: listOfNotNull(prop("ro.product.cpu.abilist64"), prop("ro.product.cpu.abilist32")).joinToString(","))
            .split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val abis = listed.ifEmpty { listOf(vm.img.abi) + (if (vm.img.abi == "armeabi-v7a") listOf("armeabi") else emptyList()) }
        return GuestTarget(vm.img.api, abis, vm.currentDensity, setOf("en", Locale.getDefault().language.lowercase(Locale.ROOT)))
    }

    /** Copies the chosen APKs, in order, to the shared card as 0.apk, 1.apk... */
    private fun stage(card: File, parts: List<ApkPart>): List<File> {
        val dir = File(card, STAGE).also { it.deleteRecursively(); it.mkdirs() }
        return parts.mapIndexed { i, p ->
            File(dir, "$i.apk").also { dst -> p.open().use { src -> dst.outputStream().use { out -> src.copyTo(out) } } }
        }
    }

    /** One APK: plain `pm install`. Several: an install session, which is what `adb install-multiple` does. */
    private fun installStaged(staged: List<File>): String {
        val guestDir = vm.img.sdcardPath.trimEnd('/') + "/" + STAGE
        val cmd = if (staged.size == 1) "pm install ${vm.pmInstallFlags} " + sq("$guestDir/0.apk") else sessionScript(guestDir, staged)
        val out = runCatching { vm.guestShell(cmd, 900_000) }.getOrElse { it.toString() }
        log("pm output: ${out.trim().take(600)}")
        return out
    }

    /**
     * create → write each file → commit, in one shell run (each `pm` start costs seconds in the guest). Prints only what
     * went wrong or the commit's own answer; the session is abandoned when a step fails.
     */
    private fun sessionScript(guestDir: String, files: List<File>): String {
        val sb = StringBuilder()
        sb.append("out=\$(pm install-create ${vm.pmInstallFlags} 2>&1); sid=\${out#*\\[}; sid=\${sid%%\\]*}; ")
        sb.append("case \"\$sid\" in ''|*[!0-9]*) echo \"\$out\"; exit 1;; esac; ")
        files.forEachIndexed { i, f ->
            sb.append("w=\$(pm install-write -S ${f.length()} \$sid $i.apk ${sq("$guestDir/$i.apk")} 2>&1); ")
            sb.append("case \"\$w\" in *Success*) ;; *) pm install-abandon \$sid; echo \"\$w\"; exit 1;; esac; ")
        }
        sb.append("pm install-commit \$sid 2>&1")
        return sb.toString()
    }

    private fun succeeded(out: String) = out.lines().any { it.trim().startsWith("Success") }

    private fun result(out: String, name: String, hint: String?): String {
        val head = if (succeeded(out)) ctx.getString(R.string.m_install_app_done, name)
            else out.trim().lines().lastOrNull { it.isNotBlank() }?.take(200) ?: ctx.getString(R.string.m_failed)
        return if (hint != null) head + "\n" + hint else head
    }

    private fun abiHint(sel: Selection): String? =
        sel.missingAbis.takeIf { it.isNotEmpty() }?.let { ctx.getString(R.string.m_install_abi_hint, it.joinToString(", ")) }

    private fun seedOwners() {
        runCatching { TreeFixer(ctx, vm.paths, vm.img, vm::log).seedOwners() }
    }

    /**
     * Game data of an XAPK: `Android/obb/...` and `Android/data/...` entries, and the files its manifest lists under
     * "expansions", go to the same place of the shared card. Nothing may leave the card folder.
     */
    private fun copyExpansions(zip: ZipFile, entries: List<ZipEntry>, manifest: JSONObject?, card: File) {
        val wanted = LinkedHashMap<String, String>()   // entry name -> path inside the card
        for (e in entries) if (e.name.startsWith("Android/obb/") || e.name.startsWith("Android/data/")) wanted[e.name] = e.name
        manifest?.optJSONArray("expansions")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val file = o.optString("file")
                val path = o.optString("install_path").removePrefix("/")
                if (file.isNotEmpty() && path.isNotEmpty()) wanted.putIfAbsent(file, path)
            }
        }
        val root = card.canonicalFile
        for ((entryName, rel) in wanted) {
            val e = zip.getEntry(entryName) ?: continue
            val dst = File(root, rel).canonicalFile
            if (!dst.path.startsWith(root.path + File.separator)) { log("game data: skipped $rel"); continue }
            if (dst.isFile && dst.length() == e.size) continue
            dst.parentFile?.mkdirs()
            zip.getInputStream(e).use { src -> dst.outputStream().use { src.copyTo(it) } }
            log("game data: $rel")
        }
    }

    private fun displayName(uri: Uri): String {
        val name = if (uri.scheme == "file") File(uri.path ?: "").name else
            runCatching { ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } }.getOrNull()
                ?: uri.lastPathSegment.orEmpty()
        return name.substringBeforeLast('.', name).ifBlank { "app" }
    }
}
