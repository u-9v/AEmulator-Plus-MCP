package app.aemu.importer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UbuntuTouchPackageTest {
    @Test fun theContainerImageIsAFileOfTheRootfs() {
        assertTrue(UbuntuTouchPackage.isContainerImage("system/var/lib/lxc/android/system.img"))
        assertTrue(UbuntuTouchPackage.isContainerImage("var/lib/lxc/android/android-rootfs.img"))
        assertTrue(!UbuntuTouchPackage.isContainerImage("system.img"))
        assertTrue(!UbuntuTouchPackage.isContainerImage("firmware/system.img"))
    }

    @Test fun theDeviceTarballIsKnownByItsName() {
        val h = "34df11d9e8612b16827ffb9da811ea8414af95c200bbcf6860402c2c4be94158"
        assertTrue(UbuntuTouchPackage.isDeviceTarball("device-${h}_tar.xz"))
        assertTrue(UbuntuTouchPackage.isDeviceTarball("Download/device-$h.tar.xz"))
        assertTrue(!UbuntuTouchPackage.isDeviceTarball("ubports-$h.tar.xz"))
        assertTrue(!UbuntuTouchPackage.isDeviceTarball("device-tree.img"))
    }

    @Test fun absoluteLinksStayInTheRootfsUntilItIsMovedUp() {
        assertEquals("/system/lib/x.so", UbuntuTouchPackage.linkTarget("system/usr/lib/x.so", "/lib/x.so", true))
        assertEquals("../x", UbuntuTouchPackage.linkTarget("system/usr/lib/y", "../x", true))
        assertEquals("/lib/x.so", UbuntuTouchPackage.linkTarget("system/usr/lib/x.so", "/lib/x.so", false))
        assertEquals("/sbin/a", UbuntuTouchPackage.linkTarget("init", "/sbin/a", true))
    }
}
