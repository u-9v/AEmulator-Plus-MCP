package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RecoverySlotSuffixTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun tree(name: String, fstab: String): File {
        val r = tmp.newFolder(name)
        File(r, "system/etc").mkdirs()
        File(r, "system/etc/recovery.fstab").writeText(fstab)
        return r
    }

    @Test fun slotselectFstabGetsASuffix() {
        val r = tree("ab", "/dev/block/by-name/system /system ext4 ro wait,slotselect,first_stage_mount\n" +
            "/dev/block/by-name/userdata /data f2fs rw wait,check,fileencryption=aes-256-xts,wrappedkey\n")
        assertTrue(RecoveryImage.fstabNeedsSlotSuffix(r))
        assertEquals("_a", RecoveryImage.recoveryBootProps(r)["ro.boot.slot_suffix"])
    }

    @Test fun plainFstabIsLeftAlone() {
        val r = tree("plain", "/dev/block/mmcblk0p20 /data ext4 rw wait\n# slotselect in a comment\n")
        assertFalse(RecoveryImage.fstabNeedsSlotSuffix(r))
        assertTrue(RecoveryImage.recoveryBootProps(r).isEmpty())
    }
}
