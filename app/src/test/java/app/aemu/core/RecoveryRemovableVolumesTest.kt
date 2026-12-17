package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RecoveryRemovableVolumesTest {
    private fun mount(line: String) = RecoveryImage.removableMount(line)

    @Test fun removableVolumesAreFound() {
        assertEquals("/external_sd", mount("/external_sd auto /dev/block/mmcblk1p1 flags=display=\"SD\";storage;removable"))
        assertEquals("/usbotg", mount("/usbotg vfat /dev/block/sda1 /dev/block/sda"))
        assertEquals("/mycard", mount("/dev/block/mmcblk1p1 /mycard vfat defaults flags=removable"))
        assertEquals("/usbotg", mount("/devices/platform/usb auto auto defaults voldmanaged=usbotg:auto"))
    }

    @Test fun internalVolumesAreKept() {
        assertNull(mount("/data ext4 /dev/block/by-name/userdata flags=encryptable=footer"))
        assertNull(mount("/dev/block/by-name/system /system ext4 ro wait"))
        assertNull(mount("/sdcard vfat /dev/block/mmcblk0p9 flags=removable"))
        assertNull(mount("# /external_sd auto /dev/block/mmcblk1p1"))
    }
}
