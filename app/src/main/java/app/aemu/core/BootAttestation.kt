/* Added for AEmulator Plus, 2026-12-13: the attested side of the "Bootloader state" VM setting. GPL-3.0. */
package app.aemu.core

import java.io.File
import java.io.RandomAccessFile
import java.security.SecureRandom

/**
 * Two changes to the guest's software attestation, both only while the setting is not Stock:
 *  - the AOSP software attestation certificates (EC and RSA, root and signing certificate) are swapped for same-length
 *    re-issues (tools/attest/gen_certs.py: not expired, "Hardware Attestation" names, own roots), in place, in whatever
 *    library carries exactly those bytes; Stock swaps them back;
 *  - libaemu_attest.so (native/attest) is preloaded into the keymaster / keystore services to write RootOfTrust.
 */
object BootAttestation {
    const val ASSET_DIR = "attest"
    private val CERTS = listOf("ec_inter", "ec_root", "rsa_inter", "rsa_root")
    private val CANDIDATE = Regex("keymaster|keymint|keystore|softkey|attestation", RegexOption.IGNORE_CASE)
    private val TREES = listOf("system", "vendor", "odm", "system_ext", "apex")

    /** The values shared by the boot properties and the attestation: stable per VM. */
    class Identity(val key: String, val digest: String)

    fun identity(file: File): Identity {
        val saved = runCatching { file.readLines() }.getOrDefault(emptyList())
        if (saved.size >= 2 && saved.take(2).all { it.matches(Regex("[0-9a-f]{64}")) }) return Identity(saved[0], saved[1])
        fun random() = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        return Identity(random(), random()).also { id ->
            file.parentFile?.mkdirs()
            file.writeText(id.key + "\n" + id.digest + "\n")
        }
    }

    fun environment(state: AvbState, id: Identity): String =
        "${if (state.locked) 1 else 0}:${state.attestationValue}:${id.key}:${id.digest}"

    /** (from, to) pairs for [fresh] certificates or back to the originals. */
    fun certificatePairs(fresh: Boolean, asset: (String) -> ByteArray): List<Pair<ByteArray, ByteArray>> = CERTS.flatMap {
        val old = asset("$it.orig.der")
        val new = asset("$it.new.der")
        // the first re-issue (EC only, still under the AOSP names): a tree that was booted with it is moved on too
        val first = if (it.startsWith("ec_")) asset("$it.v1.der") else null
        require(old.size == new.size && (first == null || first.size == old.size)) { "$it: a replacement has another length" }
        val to = if (fresh) new else old
        listOfNotNull(if (fresh) old else new, first).map { from -> from to to }
    }

    /** Patches every candidate file of the guest tree in place (inode, mode and size are kept). Returns the files changed. */
    fun swapCertificates(root: File, pairs: List<Pair<ByteArray, ByteArray>>): List<File> {
        val rootPath = root.canonicalPath + File.separator
        val changed = ArrayList<File>()
        val seen = HashSet<String>()
        for (tree in TREES) {
            // the top directory may be a link (vendor -> system/vendor); links further down are not followed out of the tree
            val top = File(root, tree).canonicalFile
            if (!(top.path + File.separator).startsWith(rootPath)) continue
            top.walkTopDown().filter { it.isFile && CANDIDATE.containsMatchIn(it.name) && it.length() < (32L shl 20) }.forEach { f ->
                val real = f.canonicalPath
                if (!real.startsWith(rootPath) || !seen.add(real)) return@forEach
                val bytes = f.readBytes()
                val hits = pairs.flatMap { (from, to) -> offsets(bytes, from).map { it to to } }
                if (hits.isEmpty()) return@forEach
                RandomAccessFile(f, "rw").use { out -> for ((at, to) in hits) { out.seek(at.toLong()); out.write(to) } }
                changed += f
            }
        }
        return changed
    }

    private fun offsets(haystack: ByteArray, needle: ByteArray): List<Int> {
        val found = ArrayList<Int>()
        var i = 0
        while (i <= haystack.size - needle.size) {
            if (haystack[i] == needle[0]) {
                var j = 1
                while (j < needle.size && haystack[i + j] == needle[j]) j++
                if (j == needle.size) { found += i; i += j; continue }
            }
            i++
        }
        return found
    }

    /** A service that signs attestations: the keymaster / KeyMint HAL, or keystore with its software fallback. */
    fun signs(name: String, program: String): Boolean {
        val file = program.substringAfterLast('/')
        if (name.startsWith("aemu-keystore") || file.startsWith("wait_for_")) return false
        return listOf(name, file).any { it.contains("keymaster") || it.contains("keymint") || it.contains("keystore") }
    }
}
