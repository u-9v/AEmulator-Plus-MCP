package app.aemu.core

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** The OMX service the engine lays down for Android 11+ guests without one (native/codechal/omx_service.c) and the decisions around it. */
class CodecServiceTest {
    private val src = File("../native/codechal/omx_service.c").readText()
    private fun define(name: String): String = Regex("""#define $name "([^"]+)"""").find(src)?.groupValues?.get(1) ?: error("$name not in omx_service.c")

    @Test fun theNamesTheKotlinSideChecksAreTheOnesTheLauncherTakes() {
        val needs = CodecEmu.ownServiceNeeds
        assertTrue(define("OMX_CTOR") in needs["libstagefright_omx.so"]!!)
        assertTrue(define("OMX_STORE_CTOR") in needs["libstagefright_omx.so"]!!)
        assertTrue(define("REG_OMX") in needs["android.hardware.media.omx@1.0.so"]!!)
        assertTrue(define("REG_STORE") in needs["android.hardware.media.omx@1.0.so"]!!)
        for (n in needs["libhidlbase.so"]!!) assertTrue("$n is in omx_service.c", src.contains("\"$n\""))
        assertEquals("nothing is checked that the launcher does not take", 6, needs.values.sumOf { it.size })
    }

    @Test fun aLibraryThatLacksAnEntryPointIsReportedByName() {
        val all = CodecEmu.ownServiceNeeds["libstagefright_omx.so"]!!.toSet()
        assertEquals(emptyList<String>(), CodecEmu.ownServiceMissing("libstagefright_omx.so", all))
        assertEquals(listOf(define("OMX_STORE_CTOR")), CodecEmu.ownServiceMissing("libstagefright_omx.so", all - define("OMX_STORE_CTOR")))
        assertEquals("an Android 8.1 library has neither constructor of Android 11+", 2, CodecEmu.ownServiceMissing("libstagefright_omx.so", setOf("_ZN7android8hardware5media3omx4V1_014implementation8OmxStoreC1EPKcPS6_S6_S6_S6_")).size)
        assertEquals(emptyList<String>(), CodecEmu.ownServiceMissing("libunknown.so", emptySet()))
    }

    @Test fun theServiceLoadsItsLibrariesFromWhereTheyWereChecked() {
        assertEquals("the system's libhidlbase before anything else", "system/lib64", CodecEmu.OWN_SERVICE_LIB_DIRS.first())
        assertTrue("never the vendor's: the engine's VNDK 28 stack is there", CodecEmu.OWN_SERVICE_LIB_DIRS.none { it.startsWith("vendor/") })
        // the runner keeps the path in a 200-byte buffer together with "LD_LIBRARY_PATH="
        assertTrue(CodecEmu.OWN_SERVICE_LIB_DIRS.joinToString(":") { "/$it" }.length < 180)
    }

    @Test fun theRcSectionIsAnOmxServiceAndNamesTheProgram() {
        val rc = CodecEmu.ownServiceRc
        assertTrue(rc.startsWith("service vendor.media.omx /vendor/bin/hw/${CodecEmu.OWN_SERVICE_BIN}\n"))
        assertTrue(rc.contains("user mediacodec"))
        assertTrue("the engine's dead-HAL check looks for the package in the rc or the program name", CodecEmu.OWN_SERVICE_BIN.startsWith("android.hardware.media.omx@"))
        assertTrue(rc.endsWith("\n"))
    }

    @Test fun theManifestDeclaresBothInterfacesOfTheHal() {
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(CodecEmu.ownServiceManifest.byteInputStream())
        assertEquals("device", doc.documentElement.getAttribute("type"))
        assertEquals("android.hardware.media.omx", doc.getElementsByTagName("name").item(0).textContent)
        val names = (0 until doc.getElementsByTagName("interface").length).map { (doc.getElementsByTagName("interface").item(it) as org.w3c.dom.Element).getElementsByTagName("name").item(0).textContent }
        assertEquals(listOf("IOmx", "IOmxStore"), names)
        assertEquals("1.0", doc.getElementsByTagName("version").item(0).textContent)
        assertEquals("hwbinder", doc.getElementsByTagName("transport").item(0).textContent)
    }

    @Test fun anEmptyCodecListTakesTheIncludeLikeAnyOther() {
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(CodecEmu.EMPTY_CODECS_XML.byteInputStream())
        assertEquals("MediaCodecs", doc.documentElement.tagName)
        val with = CodecEmu.withInclude(CodecEmu.EMPTY_CODECS_XML)
        assertNotNull("the include line goes in", with)
        assertTrue(with!!.contains(CodecEmu.XML_NAME))
        val back = CodecEmu.withoutInclude(with)
        assertNotNull(back)
        assertEquals(CodecEmu.EMPTY_CODECS_XML.replace(Regex("\\s+"), ""), back!!.replace(Regex("\\s+"), ""))
    }

    @Test fun theBuildsAreBionicProgramsOfTheShapeTheOtherHalsHave() {
        for ((asset, machine) in listOf(CodecEmu.OWN_SERVICE_ARM64 to 183, CodecEmu.OWN_SERVICE_X86_64 to 62)) {
            val f = File("src/main/assets/$asset")
            assertTrue("$asset is built (sh native/codechal/build-service-zig.sh)", f.isFile)
            val d = f.readBytes()
            assertEquals("ELF", String(d, 1, 3))
            assertEquals("64-bit", 2, d[4].toInt())
            assertEquals("machine", machine, (d[18].toInt() and 0xFF) or ((d[19].toInt() and 0xFF) shl 8))
            assertEquals("a position-independent executable", 3, (d[16].toInt() and 0xFF) or ((d[17].toInt() and 0xFF) shl 8))
            val text = String(d, Charsets.ISO_8859_1)
            assertTrue("bionic's linker", text.contains("/system/bin/linker64"))
            for (lib in listOf("libdl.so", "libc.so", "liblog.so")) assertTrue("needs $lib", text.contains(lib))
            for (n in CodecEmu.ownServiceNeeds.values.flatten()) assertTrue("takes $n", text.contains(n))
        }
    }

    @Test fun theCodecLessStoreOfTheGsiLayersIsWhatTheServiceStaysClearOf() {
        val layer = File("src/main/assets/engines/n64-30-gsi/system#bin#${CodecEmu.OMX_STORE_STUB}")
        assertTrue("the asset the check looks for exists", layer.isFile)
        assertTrue(File("src/main/assets/engines/n64-30-gsi/vendor#etc#init#${CodecEmu.OMX_STORE_STUB}.rc").isFile)
    }

    @Test fun apiLevelsAreSplitBetweenTheEnginesLauncherAndTheOwnService() {
        for (api in 26..29) { assertTrue(CodecEmu.engineOmxServiceFits(api)); assertTrue(api < CodecEmu.OWN_SERVICE_MIN_API) }
        for (api in 30..37) assertFalse(CodecEmu.engineOmxServiceFits(api))
        assertEquals("no gap and no overlap", CodecEmu.ENGINE_OMX_SERVICE_MAX_API + 1, CodecEmu.OWN_SERVICE_MIN_API)
    }
}
