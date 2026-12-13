package app.aemu.core

/**
 * The SELinux the guest's kernel has (VM setting "SELinux" under OS behavior). The values are the ones of the
 * `androidboot.selinux` kernel command-line argument, plus [DISABLED] (a kernel built without SELinux).
 *
 * The decisions are made by the aemusel daemon (native/aemu_selinux): [PERMISSIVE] never denies anything but still
 * runs the firmware's own policy and lets the guest believe it can enforce; [ENFORCING] denies for real;
 * [DISABLED] has no selinuxfs, no labels and no policy to load.
 */
enum class SelinuxMode(val id: String, val daemonArg: String) {
    PERMISSIVE("permissive", "permissive"),
    ENFORCING("enforcing", "enforcing"),
    DISABLED("disabled", "disabled");

    /** The value of `androidboot.selinux` for the guest's command line, or null when the kernel has no SELinux. */
    val bootArg: String? get() = if (this == DISABLED) null else id

    companion object {
        val DEFAULT = DISABLED

        /** The mode saved under [id]; anything unknown is [DEFAULT]. */
        fun parse(id: String?): SelinuxMode = entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: DEFAULT
    }
}
