package app.aemu.core

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

/**
 * The codec passthrough plugin (native/codechal, built by build-hal-zig.sh) that TreeFixer.prepareCodec puts into the guest as libstagefrighthw.so:
 * one shared object per guest ABI, of the right class and machine, exporting the two entry points the OMX store looks up and nothing the plugin
 * object's layout could be confused with.
 */
class CodecAssetsTest {
    private val assets = File("src/main/assets")
    private val builds = listOf(
        Triple(CodecEmu.PLUGIN_ARM32, 1, 40),      // ELFCLASS32, EM_ARM
        Triple(CodecEmu.PLUGIN_ARM64, 2, 183),     // ELFCLASS64, EM_AARCH64
        Triple(CodecEmu.PLUGIN_X86, 1, 3),         // EM_386
        Triple(CodecEmu.PLUGIN_X86_64, 2, 62),     // EM_X86_64
    )

    @Test fun everyBuildIsThereWithTheRightClassAndMachine() {
        for ((path, cls, machine) in builds) {
            val f = File(assets, path)
            assertTrue("$path missing (sh native/codechal/build-hal-zig.sh)", f.isFile)
            val h = f.inputStream().use { i -> ByteArray(20).also { i.read(it) } }
            assertEquals("$path: ELF magic", 0x7f, h[0].toInt() and 0xFF)
            assertEquals("$path: ELF magic", "ELF", String(h, 1, 3))
            assertEquals("$path: class", cls, h[4].toInt())
            assertEquals("$path: machine", machine, ByteBuffer.wrap(h, 18, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt())
        }
    }

    @Test fun everyBuildExportsTheEntryPointsTheStoreLooksUp() {
        for ((path, _, _) in builds) {
            val text = String(File(assets, path).readBytes(), Charsets.ISO_8859_1)
            assertTrue("$path: createOMXPlugin", text.contains("createOMXPlugin"))
            assertTrue("$path: destroyOMXPlugin", text.contains("destroyOMXPlugin"))
            assertTrue("$path: soname", text.contains("libstagefrighthw.so"))
        }
    }

    @Test fun theNamesTheXmlDeclaresAreTheOnesTheBinaryBuilds() {
        // omx_plugin.c builds "OMX.aemu.%s.%s" from its tag table; the XML declares CodecEmu.omxName, and a name in one but not the other is a codec nobody can open
        val text = String(File(assets, CodecEmu.PLUGIN_ARM64).readBytes(), Charsets.ISO_8859_1)
        assertTrue("name pattern", text.contains("OMX.aemu.%s.%s"))
        for (f in CodecEmu.FORMATS) assertTrue("tag ${f.tag}", text.contains(f.tag))
        for (f in CodecEmu.FORMATS) assertTrue("MIME ${f.mime}", text.contains(f.mime))
    }
}
