package app.aemu.core

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class UbuntuTouchTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun put(root: File, path: String, text: String = "x") {
        File(root, path).also { it.parentFile.mkdirs() }.writeText(text)
    }

    private val lsb20 = "DISTRIB_ID=Ubuntu\nDISTRIB_RELEASE=20.04\nDISTRIB_CODENAME=focal\nDISTRIB_DESCRIPTION=\"Ubuntu 20.04 LTS\"\n"

    /** A Halium "partition" layout: the device's system partition is the Ubuntu rootfs, the Android image is inside it. */
    private fun ut(prefix: String = "system/", lsb: String = lsb20, android: Boolean = true): File = tmp.newFolder().also { r ->
        put(r, "${prefix}etc/lsb-release", lsb)
        put(r, "${prefix}usr/bin/lomiri")
        put(r, "${prefix}lib/systemd/systemd")
        if (android) put(r, "${prefix}var/lib/lxc/android/system.img")
    }

    @Test fun recognisesARootfsImportedAsTheSystemPartition() {
        val r = ut("system/")
        assertTrue(UbuntuTouch.isUbuntuTouch(r))
        assertEquals(File(r, "system"), UbuntuTouch.rootfsDir(r))
    }

    @Test fun recognisesARootfsImportedAsTheTreeRoot() {
        val r = ut("")
        assertTrue(UbuntuTouch.isUbuntuTouch(r))
        assertEquals(r, UbuntuTouch.rootfsDir(r))
    }

    @Test fun plainUbuntuAndAndroidAreNotUbuntuTouch() {
        val server = tmp.newFolder().also { put(it, "system/etc/lsb-release", lsb20); put(it, "system/lib/systemd/systemd") }
        assertFalse(UbuntuTouch.isUbuntuTouch(server))
        val android = tmp.newFolder().also { put(it, "system/framework/framework.jar"); put(it, "system/build.prop", "ro.build.version.sdk=30\n") }
        assertFalse(UbuntuTouch.isUbuntuTouch(android))
        assertNull(UbuntuTouch.skin(android))
        assertFalse(UbuntuTouch.isUbuntuTouch(tmp.newFolder()))
    }

    @Test fun otherDistributionsWithAMarkerAreNotUbuntuTouch() {
        assertFalse(UbuntuTouch.isUbuntuTouch(ut(lsb = "DISTRIB_ID=Debian\nDISTRIB_RELEASE=12\n")))
    }

    @Test fun skinNamesTheUbuntuRelease() {
        assertEquals("Ubuntu Touch 20.04", UbuntuTouch.skin(ut()))
        assertEquals("Ubuntu Touch 16.04", UbuntuTouch.skin(ut(lsb = "DISTRIB_ID=Ubuntu\nDISTRIB_RELEASE=16.04\n")))
        assertEquals("Ubuntu Touch", UbuntuTouch.skin(ut(lsb = "DISTRIB_ID=Ubuntu\n")))
        assertTrue(UbuntuTouch.isSkin("Ubuntu Touch 20.04"))
        assertFalse(UbuntuTouch.isSkin("Firefox OS"))
        assertFalse(UbuntuTouch.isSkin(null))
    }

    @Test fun lsbReleaseValuesAreUnquoted() {
        assertEquals("Ubuntu 20.04 LTS", UbuntuTouch.parseKeyValues(lsb20)["DISTRIB_DESCRIPTION"])
        assertEquals("focal", UbuntuTouch.parseKeyValues(lsb20)["DISTRIB_CODENAME"])
    }

    @Test fun channelComesFromSystemImage() {
        val r = ut()
        assertNull(UbuntuTouch.channel(r))
        put(r, "system/etc/system-image/channel.ini", "[service]\nbase: system-image.ubports.com\nchannel: 20.04/arm64/android9plus/stable\ndevice: FP4\n")
        assertEquals("20.04/arm64/android9plus/stable", UbuntuTouch.channel(r))
    }

    @Test fun findsTheAndroidContainerImageOnlyWhenTheRootfsCarriesIt() {
        assertEquals(File(ut(), "system/var/lib/lxc/android/system.img").name, UbuntuTouch.androidContainerImage(ut())!!.name)
        assertNull(UbuntuTouch.androidContainerImage(ut(android = false)))
    }

    @Test fun recognisesHaliumsInitramfs() {
        assertTrue(UbuntuTouch.isHaliumRamdisk(listOf("init", "./scripts/halium", "bin/sh")))
        assertTrue(UbuntuTouch.isHaliumRamdisk(listOf("conf/conf.d/halium")))
        assertTrue(UbuntuTouch.isHaliumRamdisk(listOf("init", "scripts/touch", "conf/conf.d/touch"))) // Fairphone 2 (16.04) boot.img
        assertFalse(UbuntuTouch.isHaliumRamdisk(listOf("init", "init.rc", "sbin/adbd")))
    }

    @Test fun systempartIsReadFromTheKernelCommandLine() {
        val fp4 = "console=ttyMSM0,115200,n8 buildvariant=user console=tty0 systempart=/dev/mapper/system"
        assertEquals("/dev/mapper/system", UbuntuTouch.systemPartition(fp4))
        assertNull(UbuntuTouch.systemPartition("console=ttyMSM0 androidboot.hardware=qcom"))
    }

    private fun elf(cls: Int, machine: Int): ByteArray = ByteArray(20).also {
        it[0] = 0x7f; it[1] = 'E'.code.toByte(); it[2] = 'L'.code.toByte(); it[3] = 'F'.code.toByte()
        it[4] = cls.toByte(); it[18] = (machine and 0xff).toByte(); it[19] = (machine shr 8).toByte()
    }

    @Test fun abiIsReadFromTheShell() {
        assertEquals("armeabi-v7a", UbuntuTouch.elfAbi(elf(1, 40)))
        assertEquals("arm64-v8a", UbuntuTouch.elfAbi(elf(2, 183)))
        assertNull(UbuntuTouch.elfAbi(elf(2, 62)))
        assertNull(UbuntuTouch.elfAbi(ByteArray(20)))
        val r = ut()
        assertNull(UbuntuTouch.abi(r))
        File(r, "system/bin").mkdirs(); File(r, "system/bin/bash").writeBytes(elf(1, 40))
        assertEquals("armeabi-v7a", UbuntuTouch.abi(r))
    }

    @Test fun placeholderPropertiesFollowTheRootfs() {
        val r = ut(); File(r, "system/bin").mkdirs(); File(r, "system/bin/bash").writeBytes(elf(1, 40))
        val xenial = UbuntuTouch.parseKeyValues(UbuntuTouch.synthBuildProp(ut(lsb = "DISTRIB_ID=Ubuntu\nDISTRIB_RELEASE=16.04\n").also { File(it, "system/bin").mkdirs(); File(it, "system/bin/bash").writeBytes(elf(1, 40)) }))
        assertEquals("22", xenial["ro.build.version.sdk"])
        assertEquals("armeabi-v7a", xenial["ro.product.cpu.abi"])
        val focal = UbuntuTouch.parseKeyValues(UbuntuTouch.synthBuildProp(ut()))
        assertEquals("30", focal["ro.build.version.sdk"])
        assertEquals("arm64-v8a", focal["ro.product.cpu.abi"])
    }

    @Test fun hoistMakesTheRootfsTheRootAndStashesTheInitramfs() {
        val r = ut("system/")
        put(r, "system/system/placeholder")           // a rootfs has its own `system` mount point
        put(r, "etc/halium-marker", "initramfs etc")    // what the boot image's ramdisk put at the root
        put(r, "init", "initramfs init")
        put(r, "system/init", "rootfs init")          // (the real rootfs has /init too)
        put(r, "scripts/halium")
        java.nio.file.Files.createSymbolicLink(File(r, "system/bin/sh").also { it.parentFile.mkdirs() }.toPath(), java.nio.file.Paths.get("bash"))
        assertTrue(UbuntuTouch.hoistRootfs(r))
        assertEquals(r, UbuntuTouch.rootfsDir(r))
        assertTrue(File(r, "etc/lsb-release").isFile)
        assertTrue(File(r, "system/placeholder").isFile)  // the rootfs' own system dir, now at /system
        assertTrue(java.nio.file.Files.isSymbolicLink(File(r, "bin/sh").toPath()))
        assertEquals("rootfs init", File(r, "init").readText())
        assertEquals("initramfs init", File(r, ".halium-initramfs/init").readText())
        assertTrue(File(r, "scripts/halium").isFile)      // no collision: left where it was
        assertEquals("initramfs etc", File(r, ".halium-initramfs/etc/halium-marker").readText())
        assertFalse(File(r, ".ut-rootfs").exists())
        assertFalse(UbuntuTouch.hoistRootfs(r))          // already done
        assertFalse(UbuntuTouch.hoistRootfs(tmp.newFolder()))
    }

    @Test fun graphicsBridgeIsInstalledUnderTheNamesQtAsksFor() {
        val r = tmp.newFolder()
        UbuntuTouch.installGraphics(r, "BRIDGE".byteInputStream())
        val dir = File(r, "opt/aemu-castgl")
        assertEquals("BRIDGE", File(dir, "libEGL.so").readText())
        for (n in listOf("libEGL.so.1", "libGLESv2.so", "libGLESv2.so.2")) {
            assertEquals("libEGL.so", java.nio.file.Files.readSymbolicLink(File(dir, n).toPath()).toString())
        }
        UbuntuTouch.installGraphics(r, "NEW".byteInputStream())   // a second boot replaces it
        assertEquals("NEW", File(dir, "libEGL.so.1").readText())
        assertTrue(File(r, "tmp").isDirectory)
    }

    @Test fun environmentIsTheOneTheDisplayPathNeeds() {
        val e = UbuntuTouch.env(540, 1170, 200)
        assertEquals("eglfs", e["DHD_ENV_QT_QPA_PLATFORM"])
        assertEquals("none", e["DHD_ENV_QT_QPA_EGLFS_INTEGRATION"])
        assertEquals("540", e["DHD_ENV_QT_QPA_EGLFS_WIDTH"])
        assertEquals("1170", e["DHD_ENV_QT_QPA_EGLFS_HEIGHT"])
        assertEquals("69", e["DHD_ENV_QT_QPA_EGLFS_PHYSICAL_WIDTH"])      // 540 px at 200 dpi
        assertEquals("149", e["DHD_ENV_QT_QPA_EGLFS_PHYSICAL_HEIGHT"])
        assertTrue(e["DHD_ENV_LD_LIBRARY_PATH"]!!.startsWith("/opt/aemu-castgl:"))
        assertTrue(e.keys.all { it.startsWith("DHD_ENV_") })
        assertEquals("69", UbuntuTouch.env(540, 1170, 0)["DHD_ENV_QT_QPA_EGLFS_PHYSICAL_WIDTH"])   // no density: the default
    }

    @Test fun sessionAndServiceAgree() {
        val r = tmp.newFolder()
        UbuntuTouch.writeSession(r, "16.04")
        val qml = File(r, "opt/aemu-ut/session.qml").readText()
        assertTrue(qml.contains("import Ubuntu.Components 1.3"))
        assertTrue(qml.contains("Ubuntu Touch 16.04"))
        val svc = UbuntuTouch.service()
        assertEquals(listOf("/usr/lib/arm-linux-gnueabihf/qt5/bin/qmlscene", "/opt/aemu-ut/session.qml"), svc.argv)
    }

    @Test fun absoluteSymlinksStayInsideTheTree() {
        val r = tmp.newFolder()
        put(r, "lib/arm-linux-gnueabihf/libpng12.so.0.54.0", "PNG")
        val nio = java.nio.file.Files::class.java
        java.nio.file.Files.createSymbolicLink(File(r, "lib/arm-linux-gnueabihf/libpng12.so.0").toPath(), java.nio.file.Paths.get("libpng12.so.0.54.0"))   // relative: untouched
        File(r, "usr/lib/arm-linux-gnueabihf").mkdirs()
        java.nio.file.Files.createSymbolicLink(File(r, "usr/lib/arm-linux-gnueabihf/libpng12.so.0").toPath(), java.nio.file.Paths.get("/lib/arm-linux-gnueabihf/libpng12.so.0"))
        java.nio.file.Files.createSymbolicLink(File(r, "dangling").toPath(), java.nio.file.Paths.get("/nowhere/at/all"))
        assertEquals(2, UbuntuTouch.relinkAbsoluteSymlinks(r))
        val l = File(r, "usr/lib/arm-linux-gnueabihf/libpng12.so.0")
        assertEquals("../../../lib/arm-linux-gnueabihf/libpng12.so.0", java.nio.file.Files.readSymbolicLink(l.toPath()).toString())
        assertEquals("PNG", l.readText())                                    // resolves inside the tree now
        assertEquals("nowhere/at/all", java.nio.file.Files.readSymbolicLink(File(r, "dangling").toPath()).toString())
        assertEquals(0, UbuntuTouch.relinkAbsoluteSymlinks(r))                // idempotent
    }

    private fun put2(root: File, path: String, text: String = "x") = put(root, path, text)

    @Test fun mirPlatformsAreFoundByTheirAbiSuffix() {
        val r = tmp.newFolder()
        assertNull(UbuntuTouch.mirPlatformLibs(r))
        for (n in listOf("graphics-android-caf.so.15", "graphics-android.so.15", "input-evdev.so.7")) put(r, "usr/lib/arm-linux-gnueabihf/mir/server-platform/$n")
        val (g, i) = UbuntuTouch.mirPlatformLibs(r)!!
        assertEquals("/usr/lib/arm-linux-gnueabihf/mir/server-platform/graphics-android.so.15", g)   // not the caf one
        assertEquals("/usr/lib/arm-linux-gnueabihf/mir/server-platform/input-evdev.so.7", i)
        assertFalse(UbuntuTouch.hasUnity8(r))
        for (f in listOf("usr/bin/unity8", "usr/bin/dbus-daemon", "usr/lib/accountsservice/accounts-daemon")) put(r, f)
        assertTrue(UbuntuTouch.hasUnity8(r))
    }

    @Test fun containerHalsReplaceTheBoardsOwn() {
        val r = tmp.newFolder()
        for (n in listOf("hwcomposer.msm8974.so", "gralloc.msm8974.so", "gralloc.default.so", "audio.primary.msm8974.so", "power.default.so")) put(r, "android/system/lib/hw/$n", "old $n")
        UbuntuTouch.installContainerHals(r, "HWC".byteInputStream(), "GRALLOC".byteInputStream())
        val hw = File(r, "android/system/lib/hw")
        assertEquals("HWC", File(hw, "hwcomposer.default.so").readText())
        assertEquals("GRALLOC", File(hw, "gralloc.default.so").readText())          // the container's generic gralloc is replaced
        assertFalse(File(hw, "hwcomposer.msm8974.so").exists())
        assertTrue(File(r, "android/system/lib/hw.disabled/hwcomposer.msm8974.so").isFile)
        assertTrue(File(hw, "audio.primary.msm8974.so").isFile)                      // only the display HALs move
        assertTrue(File(hw, "power.default.so").isFile)
        UbuntuTouch.installContainerHals(r, "HWC2".byteInputStream(), "GR2".byteInputStream())   // a second boot
        assertEquals("HWC2", File(hw, "hwcomposer.default.so").readText())
        assertFalse(UbuntuTouch.containerReady(r))
        put(r, "android/system/lib/libhardware.so")
        assertTrue(UbuntuTouch.containerReady(r))
    }

    @Test fun sensorsPluginIsTakenOutOfQtsPluginFolder() {
        val r = tmp.newFolder()
        assertFalse(UbuntuTouch.disableSensorsPlugin(r))
        put(r, "usr/lib/arm-linux-gnueabihf/qt5/plugins/sensors/libqtubuntu_sensors_plugins.so")
        put(r, "usr/lib/arm-linux-gnueabihf/qt5/plugins/sensors/libqtsensors_generic.so")
        assertTrue(UbuntuTouch.disableSensorsPlugin(r))
        assertFalse(File(r, "usr/lib/arm-linux-gnueabihf/qt5/plugins/sensors/libqtubuntu_sensors_plugins.so").exists())
        assertTrue(File(r, "usr/lib/arm-linux-gnueabihf/qt5/plugins/sensors/libqtsensors_generic.so").isFile)
        assertTrue(File(r, "opt/aemu-ut/disabled/libqtubuntu_sensors_plugins.so").isFile)
        assertFalse(UbuntuTouch.disableSensorsPlugin(r))
    }

    @Test fun unity8FindsItsQmlThroughARelativeLink() {
        val r = tmp.newFolder()
        put(r, "usr/share/unity8/OrientedShell.qml", "QML")
        UbuntuTouch.prepareUnity8Dirs(r)
        val link = File(r, "opt/aemu-ut/u8src/qml")
        assertTrue(java.nio.file.Files.isSymbolicLink(link.toPath()))
        assertFalse(java.nio.file.Files.readSymbolicLink(link.toPath()).isAbsolute)
        assertEquals("QML", File(link, "OrientedShell.qml").readText())                // resolves inside the tree
        assertTrue(File(r, "var/lib/AccountsService/users").isDirectory)
    }

    @Test fun unity8EnvironmentSelectsMirAndTheBuses() {
        val r = tmp.newFolder()
        for (n in listOf("graphics-android.so.15", "input-evdev.so.7")) put(r, "usr/lib/arm-linux-gnueabihf/mir/server-platform/$n")
        val e = UbuntuTouch.unity8Env(r, 540, 960, 200)
        assertEquals("mirserver", e["DHD_ENV_QT_QPA_PLATFORM"])
        assertEquals("/usr/lib/arm-linux-gnueabihf/mir/server-platform/graphics-android.so.15", e["DHD_ENV_MIR_SERVER_PLATFORM_GRAPHICS_LIB"])
        assertEquals("22", e["DHD_ENV_HYBRIS_ANDROID_SDK_VERSION"])
        assertEquals("540x960", e["DHD_ENV_AEMU_FB_SIZE"])
        assertEquals("unix:path=/tmp/ut-sysbus", e["DHD_ENV_DBUS_SYSTEM_BUS_ADDRESS"])
        assertTrue(e["DHD_ENV_LD_LIBRARY_PATH"]!!.startsWith("/opt/aemu-castgl:"))     // the bridge is still Mir's EGL
        assertTrue(e["DHD_ENV_LD_LIBRARY_PATH"]!!.contains("qt5/plugins/platforms"))   // libqpa-mirserver.so
        assertEquals("/opt/aemu-ut/u8src", e["DHD_ENV_UNITY_SOURCE_DIR"])
    }

    @Test fun servicesStartInDependencyOrder() {
        val names = UbuntuTouch.unity8Services().map { it.name }
        assertEquals(listOf("ut_sysbus", "ut_sessionbus", "ut_accounts", UbuntuTouch.UNITY8_SERVICE), names)
        assertEquals(listOf("/usr/bin/unity8", "--mode=full-shell"), UbuntuTouch.unity8Services().last().argv)
    }

    @Test fun touchScreenIsDescribedForUdevWithRelativeLinks() {
        val r = tmp.newFolder()
        UbuntuTouch.prepareTouchInput(r, 540, 960)
        UbuntuTouch.prepareTouchInput(r, 540, 960)   // every boot calls it again
        assertTrue(File(r, "dev/input/event0").isFile)
        assertEquals("13:64\n", File(r, "sys/dev/char/13:64/dev").readText())
        assertTrue(File(r, "run/udev/data/c13:64").readText().contains("E:ID_INPUT_TOUCHSCREEN=1"))
        for (l in listOf("sys/dev/char/13:64", "sys/class/input/event0", "sys/class/input/input0"))
            assertTrue(l, !java.nio.file.Files.readSymbolicLink(File(r, l).toPath()).isAbsolute)
    }

    @Test fun touchShimIsInstalledWhereTheEnvironmentPreloadsIt() {
        val r = tmp.newFolder()
        UbuntuTouch.installTouchShim(r, "so".byteInputStream())
        assertEquals("so", File(r, UbuntuTouch.TOUCH_SHIM.removePrefix("/")).readText())
    }

    @Test fun batteryPanelIsMovedOutOnce() {
        val r = tmp.newFolder()
        val f = File(r, "usr/share/ubuntu/settings/system/battery.settings")
        f.parentFile!!.mkdirs(); f.writeText("{}")
        assertTrue(UbuntuTouch.disableBatteryPanel(r))
        assertTrue(!f.exists() && File(r, "opt/aemu-ut/disabled/battery.settings").isFile)
        assertTrue(!UbuntuTouch.disableBatteryPanel(r))
    }

    @Test fun homeFoldersExistAndOnlyTheEmptyWizardMarkerGoes() {
        val r = tmp.newFolder()
        val empty = File(r, "tmp/.config/ubuntu-system-settings/wizard-has-run").apply { parentFile?.mkdirs(); createNewFile() }
        val real = File(r, "data/.config/ubuntu-system-settings/wizard-has-run").apply { parentFile?.mkdirs(); writeText("16.04") }
        UbuntuTouch.prepareHomes(r)
        assertTrue(!empty.exists() && real.isFile)
        for (d in listOf("data/.config/dconf", "data/.cache", "data/.local/share")) assertTrue(d, File(r, d).isDirectory)
    }

    @Test fun emptyStandInsLeaveDevButRealEntriesStay() {
        val r = tmp.newFolder()
        val dev = File(r, "dev").apply { mkdirs() }
        for (n in listOf("urandom", "null", "zero")) File(dev, n).createNewFile()
        File(dev, "__properties__").writeText("x")
        File(dev, "input").mkdirs(); File(dev, "input/event0").createNewFile()
        java.nio.file.Files.createSymbolicLink(File(dev, "ptmx").toPath(), java.nio.file.Paths.get("pts/ptmx"))
        assertEquals(4, UbuntuTouch.prepareDevNodes(r))
        assertTrue(!File(dev, "urandom").exists())
        assertTrue(File(dev, "__properties__").isFile && File(dev, "input/event0").isFile)
        assertEquals(0, UbuntuTouch.prepareDevNodes(r))
    }

    @Test fun theScreenFileHasTheSizeOfTwoPages() {
        val r = tmp.newFolder()
        assertEquals(540L * 1170 * 8, UbuntuTouch.prepareFramebuffer(r, 540, 1170).length())
        assertEquals(1170L * 540 * 8, UbuntuTouch.prepareFramebuffer(r, 1170, 540).length())
    }

    @Test fun theBusesUseTheirOwnConfigurations() {
        val r = tmp.newFolder()
        UbuntuTouch.writeBusConfigs(r)
        for (s in UbuntuTouch.unity8Services().take(2)) {
            val conf = File(r, s.argv[1].removePrefix("--config-file=/")).readText()
            assertTrue(conf.contains("<allow_anonymous/>"))
            assertTrue(!conf.contains("<user>"))
        }
    }

    @Test fun thePreloadIsListedOnceForTheGuestLoader() {
        val r = tmp.newFolder()
        File(r, "etc").mkdirs(); File(r, "etc/ld.so.preload").writeText("/lib/other.so\n")
        repeat(2) { UbuntuTouch.installTouchShim(r, "so".byteInputStream()) }
        assertEquals("/lib/other.so\n${UbuntuTouch.TOUCH_SHIM}\n", File(r, "etc/ld.so.preload").readText())
    }

    @Test fun homeFoldersAreCreatedThroughTheDanglingDataLink() {
        val r = tmp.newFolder()
        java.nio.file.Files.createSymbolicLink(File(r, "data").toPath(), java.nio.file.Paths.get("android/data"))
        UbuntuTouch.prepareHomes(r)
        assertTrue(File(r, "android/data/.config/ubuntu-system-settings").isDirectory)
        assertTrue(File(r, "data/.config/dconf").isDirectory)
    }
}
