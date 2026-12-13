package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The matrices the Treble spoof's build check (Build.isBuildConsistent -> libvintf) reads, see [TrebleSpoof.relaxFrameworkMatrix]. */
class TrebleBuildCheckTest {
    private val matrix = """
        <compatibility-matrix version="1.0" type="framework" level="6">
            <hal format="hidl" optional="true"><name>android.hardware.a</name><version>1.0</version></hal>
            <hal format="hidl"><name>android.hardware.b</name><version>2.0</version></hal>
            <hal format="aidl" updatable-via-apex="true"><name>android.hardware.c</name><version>1</version></hal>
            <kernel version="5.10.43"><config><key>CONFIG_X</key><value type="tristate">y</value></config></kernel>
            <sepolicy><kernel-sepolicy-version>30</kernel-sepolicy-version></sepolicy>
            <vendor-ndk><version>32</version></vendor-ndk>
            <system-sdk><version>29</version></system-sdk>
        </compatibility-matrix>
    """.trimIndent()

    @Test fun halsBecomeOptionalOnce() {
        val out = TrebleSpoof.relaxFrameworkMatrix(matrix)!!
        assertEquals(3, Regex("""<hal [^>]*optional="true"[^>]*>""").findAll(out).count())
        assertFalse(out.contains("optional=\"true\" optional"))
        assertTrue(out.contains("""<hal format="hidl" optional="true"><name>android.hardware.b"""))
        assertTrue(out.contains("""<hal format="aidl" updatable-via-apex="true" optional="true">"""))
    }

    @Test fun sepolicyVersionAndNdkListsAreDropped() {
        val out = TrebleSpoof.relaxFrameworkMatrix(matrix)!!
        assertTrue(out.contains("<kernel-sepolicy-version>0</kernel-sepolicy-version>"))
        assertFalse(out.contains("vendor-ndk"))
        assertFalse(out.contains("system-sdk"))
        assertTrue(out.contains("""<kernel version="5.10.43">"""))
    }

    @Test fun idempotentAndFrameworkOnly() {
        val once = TrebleSpoof.relaxFrameworkMatrix(matrix)!!
        assertNull(TrebleSpoof.relaxFrameworkMatrix(once))
        assertNull(TrebleSpoof.relaxFrameworkMatrix(TrebleSpoof.EMPTY_DEVICE_MATRIX))
        assertNotNull(TrebleSpoof.EMPTY_DEVICE_MATRIX)
        assertTrue(TrebleSpoof.EMPTY_DEVICE_MATRIX.contains("type=\"device\""))
    }
}
