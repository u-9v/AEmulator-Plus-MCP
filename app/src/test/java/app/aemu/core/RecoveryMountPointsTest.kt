package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RecoveryMountPointsTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun removableVolumeFoldersAreCreatedWhenTheRootIsReadOnly() {
        val r = tmp.newFolder("recovery")
        File(r, "etc").mkdirs()
        File(r, "etc/recovery.fstab").writeText(
            "/data ext4 /dev/block/mmcblk0p20\n" +
            "/external_sd vfat /dev/block/mmcblk1p1 /dev/block/mmcblk1 flags=display=\"SD\";storage;removable\n" +
            "/usb-otg auto /dev/block/sda1 /dev/block/sda flags=display=\"USB\";storage;removable\n"
        )
        val made = RecoveryImage.createMountPoints(r)
        assertTrue(File(r, "external_sd").isDirectory)
        assertTrue(File(r, "usb-otg").isDirectory)
        assertTrue("/external_sd" in made && "/usb-otg" in made)
        // second run changes nothing
        assertEquals(emptyList<String>(), RecoveryImage.createMountPoints(r))
    }

    @Test fun internalVolumesAreNotTouched() {
        val r = tmp.newFolder("recovery2")
        File(r, "etc").mkdirs()
        File(r, "etc/recovery.fstab").writeText("/data ext4 /dev/block/mmcblk0p20\n/cache ext4 /dev/block/mmcblk0p19\n")
        RecoveryImage.createMountPoints(r)
        assertTrue(!File(r, "data").exists())
        assertTrue(!File(r, "cache").exists())
    }
}
