package app.aemu.core

import java.io.File

/**
 * Starts and feeds aemuseld (native/aemu_selinux), the daemon that is the guest's SELinux: it loads the firmware's own policy
 * and answers selinuxfs, /proc/<pid>/attr, security.selinux xattrs and domain transitions for every guest process, whatever
 * engine runs it. The engines find it through [ENV_SOCK].
 */
object SelinuxDaemon {
    /** the daemon's socket, put in the environment of every guest service so the engines can connect (GUEST_*: the qemu layer carries them to every child and keeps them from the guest) */
    const val ENV_SOCK = "GUEST_SELINUX_SOCK"
    /** permissive / enforcing (the engines hide SELinux altogether when the daemon is not running) */
    const val ENV_MODE = "GUEST_SELINUX_MODE"
    /** the same two for the native arm64 engine's runner (its own prefix) */
    const val ENV64_SOCK = "AEMU64_SELINUX_SOCK"
    const val ENV64_MODE = "AEMU64_SELINUX_MODE"
    const val BINARY = "libaemuseld.so"

    /** The binary policy of the firmware, as the guest's init would load it; null when there is none. */
    fun policyFile(root: File): File? = listOf(
        "sepolicy",                                   // 5.0 - 9: monolithic, in the root
        "system/etc/selinux/precompiled_sepolicy",    // 10+: system's
        "vendor/etc/selinux/precompiled_sepolicy",    // 9 - 10: vendor's
        "odm/etc/selinux/precompiled_sepolicy",
        "system/sepolicy",
    ).map { File(root, it) }.firstOrNull { it.isFile && it.length() > 1024 }

    /**
     * 2026-12-11: a split policy (firmware with no [policyFile], e.g. a GSI): the CIL files its init would hand to secilc, in
     * init's order; empty when there are none. The mappings only go with a vendor policy, which declares the versioned
     * attributes they use.
     */
    fun cilFiles(root: File): List<File> {
        fun first(vararg paths: String) = paths.map { File(root, it) }.firstOrNull { it.isFile }
        fun part(p: String, name: String) = first("$p/etc/selinux/$name", "system/$p/etc/selinux/$name")
        val plat = first("system/etc/selinux/plat_sepolicy.cil") ?: return emptyList()
        val vendor = first("vendor/etc/selinux/vendor_sepolicy.cil", "vendor/etc/selinux/nonplat_sepolicy.cil")
        val version = if (vendor == null) null
            else first("vendor/etc/selinux/plat_sepolicy_vers.txt")?.readText()?.trim()?.takeIf { it.isNotEmpty() }
        return listOfNotNull(
            plat,
            version?.let { first("system/etc/selinux/mapping/$it.cil") },
            version?.let { first("system/etc/selinux/mapping/$it.compat.cil") },
            part("system_ext", "system_ext_sepolicy.cil"),
            version?.let { part("system_ext", "mapping/$it.cil") },
            part("product", "product_sepolicy.cil"),
            version?.let { part("product", "mapping/$it.cil") },
            if (version == null) null else first("vendor/etc/selinux/plat_pub_versioned.cil"),
            vendor,
            if (vendor == null) null else part("odm", "odm_sepolicy.cil"),
        )
    }

    /**
     * The file_contexts of the firmware's partitions, general first: where two patterns match the same prefix the later one
     * wins, so vendor and product can override the platform's. (The binary file_contexts.bin of 5.0 - 7.x is not read.)
     */
    fun fileContexts(root: File): List<File> = listOf(
        "file_contexts", "plat_file_contexts", "system/etc/selinux/plat_file_contexts",
        "nonplat_file_contexts", "vendor/etc/selinux/nonplat_file_contexts", "vendor/etc/selinux/vendor_file_contexts",
        "system_ext/etc/selinux/system_ext_file_contexts", "system/system_ext/etc/selinux/system_ext_file_contexts",
        "product/etc/selinux/product_file_contexts", "system/product/etc/selinux/product_file_contexts",
        "odm/etc/selinux/odm_file_contexts",
    ).map { File(root, it) }.filter { it.isFile }

    /** The command line of the daemon for one boot. */
    fun command(bin: File, sock: File, mode: SelinuxMode, root: File, store: File, log: File, tree: File? = null,
                kernel: String = ""): List<String> {
        val cmd = arrayListOf(bin.absolutePath, "--sock", sock.absolutePath, "--mode", mode.daemonArg,
            "--label-store", store.absolutePath, "--log", log.absolutePath, "--init-pid", "1")
        // no init writes selinuxfs/enforce in this guest: an enforcing boot has to start enforcing
        if (mode == SelinuxMode.ENFORCING) cmd += listOf("--initial-enforce", "1")
        // the native engine reads the directories of selinuxfs from the image: the daemon keeps their placeholders up to date
        tree?.let { cmd += listOf("--tree", it.absolutePath) }
        if (statusFromBoot(kernel)) cmd += "--status-from-boot"
        val binary = policyFile(root)
        if (binary != null) cmd += listOf("--policy", binary.absolutePath)
        // Added for AEmulator Plus (2026-12-16): the engine's own services run as init and a binary policy has no domain for
        // them (a split one gets one when it is compiled, see aemusel_cil.c)
        if (binary != null && mode == SelinuxMode.ENFORCING) cmd += "--permissive-init"
        else for (f in cilFiles(root)) cmd += listOf("--cil", f.absolutePath)
        for (f in fileContexts(root)) cmd += listOf("--file-contexts", f.absolutePath)
        return cmd
    }

    /** Linux 6.10+ counts the boot's policy load and setenforce in selinuxfs/status; older kernels show 0 and 0 there. */
    fun statusFromBoot(release: String): Boolean {
        val m = Regex("""^(\d+)\.(\d+)""").find(release) ?: return false
        val (major, minor) = m.destructured
        return major.toInt() > 6 || (major.toInt() == 6 && minor.toInt() >= 10)
    }

    /** What the engines need in their environment. */
    fun env(sock: File, mode: SelinuxMode, engine: Engine): Map<String, String> =
        if (engine == Engine.N64) mapOf(ENV64_SOCK to sock.absolutePath, ENV64_MODE to mode.id)
        else mapOf(ENV_SOCK to sock.absolutePath, ENV_MODE to mode.id)

    /**
     * Whether this boot's guest gets its SELinux from the daemon: the setting is not "disabled", a release old enough for the
     * policy formats the daemon reads (5.0+) and a build that ships the daemon. Both engine families: qemu (patch 0113) and the
     * native arm64 engine (selinux64.h; its 32-bit programs run in qemu without the daemon).
     */
    fun wanted(img: GuestImage, paths: VmPaths): Boolean =
        img.api >= 21 &&
            SelinuxMode.parse(img.settings.selinuxMode) != SelinuxMode.DISABLED &&
            paths.nativeBin(BINARY).canExecute()

    /**
     * Whether the guest's (32-bit) libselinux stays the stock one: every program talks to the daemon, the 32-bit ones too
     * (qemu engines through patch 0113; on the native engine the runner traps qemu's own system calls, see se32_register in
     * selinux64.h). A libselinux patched to report "disabled" would make zygote's selinux_android_setcontext() do nothing, and
     * every 32-bit app (Chrome, the 32-bit WebView) would stay in u:r:zygote:s0 and be refused the activity service.
     */
    fun stockGuestLibs(img: GuestImage, paths: VmPaths): Boolean = wanted(img, paths)
}
