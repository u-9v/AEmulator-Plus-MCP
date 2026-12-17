package app.aemu.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class BootAttestationTest {
    private val assets = listOf("src/main/assets/attest", "app/src/main/assets/attest").map(::File).first { it.isDirectory }
    private fun asset(name: String) = File(assets, name).readBytes()

    @Test fun swapAndRestore() {
        val root = Files.createTempDirectory("attest").toFile()
        val lib = File(root, "vendor/lib64/libpuresoftkeymasterdevice.so").apply { parentFile!!.mkdirs() }
        val original = byteArrayOf(1, 2, 3) + asset("ec_inter.orig.der") + byteArrayOf(4) + asset("ec_root.orig.der") +
            asset("rsa_inter.orig.der") + asset("rsa_root.orig.der")
        lib.writeBytes(original)
        assertEquals(1, BootAttestation.swapCertificates(root, BootAttestation.certificatePairs(true, ::asset)).size)
        assertFalse(original.contentEquals(lib.readBytes()))
        assertEquals(original.size, lib.readBytes().size)
        BootAttestation.swapCertificates(root, BootAttestation.certificatePairs(false, ::asset))
        assertArrayEquals(original, lib.readBytes())
        root.deleteRecursively()
    }

    @Test fun firstReissueIsMovedOn() {
        val root = Files.createTempDirectory("attest").toFile()
        val lib = File(root, "system/lib/libkeymaster_portable.so").apply { parentFile!!.mkdirs() }
        lib.writeBytes(asset("ec_root.v1.der"))
        BootAttestation.swapCertificates(root, BootAttestation.certificatePairs(true, ::asset))
        assertArrayEquals(asset("ec_root.new.der"), lib.readBytes())
        root.deleteRecursively()
    }

    @Test fun whoSigns() {
        assertTrue(BootAttestation.signs("keystore2", "/system/bin/keystore2"))
        assertTrue(BootAttestation.signs("vendor.keymaster-3-0", "/vendor/bin/hw/android.hardware.keymaster@3.0-service"))
        assertFalse(BootAttestation.signs("aemu-keystore", "/system/bin/app_process"))
        assertFalse(BootAttestation.signs("wait_for_keymaster", "/system/bin/wait_for_keymaster"))
    }
}
