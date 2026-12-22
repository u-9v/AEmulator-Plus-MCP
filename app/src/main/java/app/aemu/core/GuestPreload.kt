package app.aemu.core

import java.io.File

/**
 * LD_PRELOAD of the guest programs.
 *
 * libaemushim.so is built against bionic (DT_NEEDED libc.so, undefined __errno@LIBC), so it cannot be loaded by a glibc
 * userland: Google TV firmware (Marvell Berlin, e.g. Hisense GX1200V) links its native binaries against /lib/ld-linux.so.3
 * + libc.so.6 and has no libc.so, and every service died with
 * "error while loading shared libraries: libc.so: cannot open shared object file". libashmemshim.so has no
 * dependencies and works with either.
 */
object GuestPreload {
    const val ASHMEM = "/system/lib/libashmemshim.so"
    const val SHIM = "/system/lib/libaemushim.so"
    /**
     * Makes setrlimit() report success (see shim/rlimit_shim.c): Dalvik's system_server child aborts the VM when the host
     * refuses to raise RLIMIT_MEMLOCK. No dependencies, bionic firmware only.
     */
    const val RLIMIT = "/system/lib/libaemurlimit.so"
    /**
     * Answers the extended-attribute calls (get/set xattr) that the phone's kernel refuses with ENOSYS (see xattr_shim.c):
     * the 32-bit installd of a firmware with no 64-bit side cannot make any app's data directory without them.
     * No dependencies except bionic's __errno; bionic firmware only.
     */
    const val XATTR = "/system/lib/libaemuxattr.so"

    /**
     * The same library for programs under /vendor. Their linker namespace ("(default)": default_library_paths=/vendor/lib,
     * permitted_paths=/odm:/vendor) refuses anything under /system/lib, so a preload from [XATTR] ends in
     * "CANNOT LINK EXECUTABLE ... is not accessible for the namespace" and exit code 1 before main().
     */
    const val XATTR_VENDOR = "/vendor/lib/libaemuxattr.so"

    /**
     * The soname of the library: each linker namespace finds it in its own search path (/system/lib for a system program,
     * /vendor/lib for a vendor one), so it works for a program whose path is not known to the runner.
     */
    const val XATTR_NAME = "libaemuxattr.so"

    /** the preload path of [XATTR] that the namespace of the program at [program] (a guest path) allows */
    fun xattrFor(program: String?): String =
        if (program != null && (program.startsWith("/vendor/") || program.startsWith("/odm/") ||
                program.startsWith("/system/vendor/"))) XATTR_VENDOR else XATTR

    /**
     * Modified for AEmulator Plus (2026-12-19). What goes into LD_PRELOAD: the bare soname [XATTR_NAME] when the tree has the library
     * in both /system/lib and /vendor/lib (TreeFixer installs both), else [xattrFor]'s path.
     *
     * A path decided from the program's name was wrong whenever the name did not say where the program lives. init starts the
     * applets of /vendor/bin/toybox_vendor by bare name ("mkdir", "chown", "cat", "grep", "stop", "rm"), which got the /system/lib path:
     *
     *   F linker: CANNOT LINK EXECUTABLE "mkdir": library "/system/lib/libaemuxattr.so" needed or dlopened by "/vendor/bin/toybox_vendor"
     *     is not accessible for the namespace "(default)"
     *
     * (the vendor rc scripts of chargemonitor, the tee and Huawei services run those first, so they stopped at their first command); and a
     * system program started by a vendor one (netd -> /system/bin/netutils-wrapper-1.0) inherited the /vendor/lib path:
     *
     *   F linker: CANNOT LINK EXECUTABLE "/system/bin/iptables-wrapper-1.0": library "/vendor/lib/libaemuxattr.so" needed or dlopened by
     *     "/system/bin/netutils-wrapper-1.0" is not accessible for the namespace "(default)"
     *
     * A soname is looked up in the namespace's own library paths, which holds for both.
     */
    fun xattrPreload(program: String?, treeHasBoth: Boolean): String = if (treeHasBoth) XATTR_NAME else xattrFor(program)

    /**
     * Contains the binder daemon's bare-object fault (see [BinderGuard]). Never preloaded unless the VM has been
     * armed; sits in front of [SHIM] because it hands every ioctl on to the shim's.
     */
    const val GUARD = BinderGuard.LIB

    /** glibc-only: emulates the Marvell /dev/shm_cache + /dev/shm_noncache devices (see shm_shim.c) */
    const val SHMSHIM = "/system/lib/libshmshim.so"

    /**
     * glibc dynamic loader in the tree and no bionic linker. ld-linux.so.3 is the ARM EABI loader (Marvell Berlin Google TV);
     * ld-linux.so.2 is the x86-32 one (Logitech Revue / Intel CE4100 Google TV, glibc 2.7). Modified for AEmulator Plus,
     * 2026-10-27: the x86 name was missing, so an x86 glibc firmware got none of the glibc-only handling.
     */
    fun isGlibcFirmware(root: File): Boolean =
        (File(root, "lib/ld-linux.so.3").exists() || File(root, "lib/ld-linux.so.2").exists() || File(root, "lib/ld-linux-armhf.so.3").exists()) &&
            !File(root, "system/bin/linker").exists()

    fun value(glibc: Boolean, xattr: Boolean = false, xattrPath: String = XATTR, guard: Boolean = false): String =
        if (glibc) "$ASHMEM:$SHMSHIM" else "$ASHMEM:" + (if (guard) "$GUARD:" else "") + "$SHIM:$RLIMIT" + (if (xattr) ":$xattrPath" else "")
}
