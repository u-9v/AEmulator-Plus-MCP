/* AEmulator Plus, 2026-12-22. GPL-3.0.
 * The parts of a UBports system-image download that the general firmware rules get wrong. A device is two tarballs: ubports-*.tar.xz (the
 * Ubuntu rootfs) and device-*.tar.xz (partitions/ plus system/, an overlay on that rootfs which carries the Android container). Both file
 * the root file system under system/. */
package app.aemu.importer

object UbuntuTouchPackage {
    private val CONTAINER = Regex("^(system/)?var/lib/lxc/android/(system|android-rootfs)\\.img$")
    private val DEVICE_TARBALL = Regex("(?i)^device-[0-9a-f]{64}[._]tar([._]xz)?$")

    /**
     * The Android system of the LXC container. It has the name of a phone's system partition but is a file of the Ubuntu rootfs: the boot
     * unpacks it to android/system itself (GuestVm.prepareUbuntuTouchContainer). Read as a partition it was unpacked over the rootfs.
     */
    fun isContainerImage(path: String): Boolean = CONTAINER.matches(path.removePrefix("./").trimStart('/'))

    /** The device tarball goes over the rootfs, so it is read after it whatever order the files were picked in. */
    fun isDeviceTarball(name: String): Boolean = DEVICE_TARBALL.matches(name.replace('\\', '/').substringAfterLast('/'))

    /**
     * The target to give a link of the tree while the rootfs still lies under system/. The first boot moves it up to the tree root
     * (UbuntuTouch.hoistRootfs), so an absolute target must mean "from the rootfs", or the relative link made of it climbs one level too far.
     */
    fun linkTarget(link: String, target: String, rootfsUnderSystem: Boolean): String =
        if (rootfsUnderSystem && link.trimStart('/').startsWith("system/") && target.startsWith("/")) "/system$target" else target
}
