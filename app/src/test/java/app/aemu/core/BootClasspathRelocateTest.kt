package app.aemu.core

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class BootClasspathRelocateTest {
    private fun tree(vararg files: String): File {
        val root = File.createTempFile("bcp", "").apply { delete(); mkdirs() }
        for (f in files) File(root, f).apply { parentFile.mkdirs(); writeText("x") }
        return root
    }

    @Test fun android10RestoresMissingImageJarBeforeConscrypt() {
        val root = tree("system/framework/zframework.z.jar")
        try {
            val dir = File(root, "system/framework/arm64").apply { mkdirs() }
            fun image(name: String, count: Int, address: Int) {
                val header = java.nio.ByteBuffer.allocate(20).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                header.put("art\n074\u0000".toByteArray()).putInt(0).putInt(count).putInt(address)
                File(dir, name).writeBytes(header.array())
            }
            val core = "/apex/com.android.runtime/javalib/core-oj.jar"
            val tail = "/apex/com.android.conscrypt/javalib/conscrypt.jar"
            val original = "$core:/system/framework/framework.jar:$tail"
            val fixed = "$core:/system/framework/framework.jar:/system/framework/zframework.z.jar:$tail"
            image("boot.art", 3, 0x1000)
            image("boot-framework.art", 0, 0x2000)
            image("boot-zframework.z.art", 0, 0x3000)
            assertEquals(fixed, BootClasspathRepair.addImageJars(root, original))
            assertEquals(fixed, BootClasspathRepair.addImageJars(root, fixed))
            image("boot.art", 4, 0x1000)
            assertEquals(original, BootClasspathRepair.addImageJars(root, original))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun jarThatMovedToAnotherModuleIsFoundThere() {
        val root = tree("apex/com.android.art/javalib/core-oj.jar", "apex/com.android.i18n/javalib/core-icu4j.jar")
        val list = "/apex/com.android.art/javalib/core-oj.jar:/apex/com.android.art/javalib/core-icu4j.jar:/system/framework/framework.jar"
        assertEquals("/apex/com.android.art/javalib/core-oj.jar:/apex/com.android.i18n/javalib/core-icu4j.jar:/system/framework/framework.jar",
            BootClasspathRepair.relocate(root, list))
    }

    @Test fun existingEntriesAndUnknownJarsStay() {
        val root = tree("apex/com.android.art/javalib/core-oj.jar")
        val list = "/apex/com.android.art/javalib/core-oj.jar:/system/framework/framework-atb-backward-compatibility.jar"
        assertEquals(list, BootClasspathRepair.relocate(root, list))
    }
}
