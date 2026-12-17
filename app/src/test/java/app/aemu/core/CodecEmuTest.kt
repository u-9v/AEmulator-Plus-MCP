package app.aemu.core

import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import app.aemu.core.CodecEmu.HostCodec
import app.aemu.core.CodecProtocol as C

class CodecEmuTest {
    private fun hc(name: String, kind: Int, mime: String, hw: Boolean = true, w: Int = 4096, h: Int = 2160) =
        HostCodec(name, kind, mime, hw, 64, 64, w, h, 40_000_000, 60, 8)

    @Test fun offIsTheDefaultAndSurvivesJson() {
        assertFalse(VmSettings().hwCodec)
        val back = VmSettings.fromJson(VmSettings(hwCodec = true).toJson())
        assertTrue(back.hwCodec)
        assertFalse(VmSettings.fromJson(null).hwCodec)
        assertFalse("images saved before the setting existed", VmSettings.fromJson(org.json.JSONObject("{\"gps\":true}")).hwCodec)
    }

    @Test fun supportRules() {
        assertTrue(CodecEmu.supported(Engine.N64, 27, recovery = false, nativeUi = false))
        assertTrue(CodecEmu.supported(Engine.KK, 26, recovery = false, nativeUi = false))
        assertTrue(CodecEmu.supported(Engine.N64, 34, recovery = false, nativeUi = false))
        assertFalse("no OMX service before 8.0", CodecEmu.supported(Engine.N64, 25, recovery = false, nativeUi = false))
        assertFalse(CodecEmu.supported(Engine.GB, 30, recovery = false, nativeUi = false))
        assertFalse(CodecEmu.supported(Engine.N64, 30, recovery = true, nativeUi = false))
        assertFalse(CodecEmu.supported(Engine.N64, 30, recovery = false, nativeUi = true))
        assertFalse(CodecEmu.supported(Engine.N64, CodecEmu.MAX_API + 1, recovery = false, nativeUi = false))
    }

    @Test fun namesMatchWhatThePluginBuilds() {
        assertEquals("OMX.aemu.avc.decoder", CodecEmu.omxName(C.KIND_DECODER, "video/avc"))
        assertEquals("OMX.aemu.hevc.encoder", CodecEmu.omxName(C.KIND_ENCODER, "video/hevc"))
        assertEquals("OMX.aemu.vp8.decoder", CodecEmu.omxName(C.KIND_DECODER, "video/x-vnd.on2.vp8"))
        assertNull(CodecEmu.omxName(C.KIND_DECODER, "video/unknown"))
        // OMX nodes sort by name: ours come before the framework's software ones, so a client asking for a type gets the hardware codec first
        assertTrue("OMX.aemu.avc.decoder" < "OMX.google.h264.decoder")
    }

    @Test fun selectKeepsOneHardwareCodecPerKindAndFormat() {
        val all = listOf(
            hc("OMX.google.h264.decoder", C.KIND_DECODER, "video/avc", hw = false),
            hc("c2.android.avc.decoder", C.KIND_DECODER, "video/avc", hw = true),     // software by name, whatever the flag says
            hc("c2.vendor.avc.decoder", C.KIND_DECODER, "video/avc"),
            hc("c2.vendor.avc.decoder.low-latency", C.KIND_DECODER, "video/avc"),
            hc("c2.vendor.avc.encoder", C.KIND_ENCODER, "video/avc"),
            hc("c2.vendor.vp8.decoder", C.KIND_DECODER, "video/x-vnd.on2.vp8", w = 100, h = 100),   // too small to be useful
            hc("c2.vendor.hevc.decoder", C.KIND_DECODER, "video/hevc"),
            hc("c2.vendor.mpeg2.decoder", C.KIND_DECODER, "video/mpeg2"),             // not a format the plugin knows
        )
        val sel = CodecEmu.select(all)
        assertEquals(listOf("c2.vendor.avc.decoder", "c2.vendor.avc.encoder", "c2.vendor.hevc.decoder"), sel.map { it.name })
        assertEquals(emptyList<HostCodec>(), CodecEmu.select(emptyList()))
        assertTrue(CodecEmu.isSoftwareName("OMX.google.aac.decoder"))
        assertFalse(CodecEmu.isSoftwareName("OMX.qcom.video.decoder.avc"))
    }

    @Test fun xmlIsWellFormedAndDeclaresWhatIsOffered() {
        val codecs = CodecEmu.select(listOf(hc("a", C.KIND_DECODER, "video/avc"), hc("b", C.KIND_ENCODER, "video/avc"), hc("c", C.KIND_DECODER, "video/hevc")))
        val xml = CodecEmu.codecsXml(codecs)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml.byteInputStream())
        assertEquals("Included", doc.documentElement.tagName)
        val mc = doc.getElementsByTagName("MediaCodec")
        assertEquals(3, mc.length)
        val names = (0 until mc.length).map { (mc.item(it) as org.w3c.dom.Element).getAttribute("name") }
        assertEquals(listOf("OMX.aemu.avc.decoder", "OMX.aemu.hevc.decoder", "OMX.aemu.avc.encoder"), names)
        assertEquals(1, doc.getElementsByTagName("Decoders").length)
        assertEquals(1, doc.getElementsByTagName("Encoders").length)
        assertTrue(xml.contains("<Limit name=\"size\" min=\"64x64\" max=\"4096x2160\" />"))
        assertTrue("blocks: 256 x 135", xml.contains("range=\"1-34560\""))
        assertTrue(xml.contains("<Limit name=\"bitrate\" range=\"1-40000000\" />"))
        assertEquals("nothing offered, nothing declared", 0, DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(CodecEmu.codecsXml(emptyList()).byteInputStream()).getElementsByTagName("MediaCodec").length)
    }

    @Test fun includeLineIsAddedOnceAndRemoved() {
        val main = "<?xml version=\"1.0\"?>\n<MediaCodecs>\n    <Include href=\"media_codecs_google_video.xml\" />\n</MediaCodecs>\n"
        val with = CodecEmu.withInclude(main)!!
        assertTrue(with.contains("<Include href=\"media_codecs_aemu.xml\" />"))
        assertTrue("the framework's own include stays", with.contains("media_codecs_google_video.xml"))
        assertTrue("inside the root element", with.indexOf("media_codecs_aemu.xml") < with.indexOf("</MediaCodecs>"))
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(with.byteInputStream())
        assertNull("not twice", CodecEmu.withInclude(with))
        assertEquals(main.trim(), CodecEmu.withoutInclude(with)!!.trim())
        assertNull("nothing to remove", CodecEmu.withoutInclude(main))
        assertNull("not a media_codecs.xml", CodecEmu.withInclude("<Other/>"))
    }

    private fun audio(name: String, kind: Int, mime: String, hw: Boolean = false, maxRate: Int = 48000, maxCh: Int = 2) =
        HostCodec(name, kind, mime, hw, 8000, 1, maxRate, maxCh, 512_000, 0, 16)

    @Test fun av1IsOneMoreVideoFormat() {
        val sel = CodecEmu.select(listOf(hc("c2.vendor.av1.decoder", C.KIND_DECODER, "video/av01"), hc("c2.android.av1.decoder", C.KIND_DECODER, "video/av01", hw = false)))
        assertEquals(listOf("c2.vendor.av1.decoder"), sel.map { it.name })
        assertEquals("av1", CodecEmu.tagOf("video/av01"))
        assertEquals("OMX.aemu.av1.decoder", CodecEmu.omxName(C.KIND_DECODER, "video/av01"))
    }

    @Test fun audioTakesTheHostsOwnCodecWhenThereIsNoHardwareOne() {
        val all = listOf(
            audio("c2.android.aac.decoder", C.KIND_DECODER, "audio/mp4a-latm"),
            audio("c2.android.aac.encoder", C.KIND_ENCODER, "audio/mp4a-latm"),
            audio("c2.android.mp3.decoder", C.KIND_DECODER, "audio/mpeg"),
            audio("c2.android.flac.decoder", C.KIND_DECODER, "audio/flac", maxRate = 655350, maxCh = 8),
            audio("c2.android.opus.decoder", C.KIND_DECODER, "audio/opus"),
        )
        assertEquals(listOf("c2.android.aac.decoder", "c2.android.aac.encoder", "c2.android.mp3.decoder", "c2.android.flac.decoder", "c2.android.opus.decoder"), CodecEmu.select(all).map { it.name })
        assertEquals("video stays hardware-only", emptyList<HostCodec>(), CodecEmu.select(listOf(hc("c2.android.avc.decoder", C.KIND_DECODER, "video/avc"))))
        assertEquals("opt out of software audio", emptyList<HostCodec>(), CodecEmu.select(all, audioSoftware = false))
    }

    @Test fun aHardwareAudioCodecBeatsASoftwareOne() {
        val sel = CodecEmu.select(listOf(audio("c2.android.aac.decoder", C.KIND_DECODER, "audio/mp4a-latm"), audio("c2.vendor.aac.decoder", C.KIND_DECODER, "audio/mp4a-latm", hw = true)))
        assertEquals(listOf("c2.vendor.aac.decoder"), sel.map { it.name })
        val only = CodecEmu.select(listOf(audio("c2.vendor.aac.decoder", C.KIND_DECODER, "audio/mp4a-latm", hw = true)), audioSoftware = false)
        assertEquals(1, only.size)
    }

    @Test fun opusAndMp3AreDecodeOnly() {
        for (m in listOf("audio/opus", "audio/mpeg")) assertFalse(m, CodecEmu.hasEncoder(CodecEmu.FORMATS.first { it.mime == m }))
        for (m in listOf("audio/mp4a-latm", "audio/flac", "video/avc")) assertTrue(m, CodecEmu.hasEncoder(CodecEmu.FORMATS.first { it.mime == m }))
        val sel = CodecEmu.select(listOf(audio("c2.android.opus.encoder", C.KIND_ENCODER, "audio/opus"), audio("c2.android.mp3.encoder", C.KIND_ENCODER, "audio/mpeg")))
        assertEquals("the guest's framework has no encoder for them", emptyList<HostCodec>(), sel)
    }

    @Test fun audioEntriesCarryTheLimitsOfAnAudioCodec() {
        val xml = CodecEmu.codecsXml(CodecEmu.select(listOf(
            audio("c2.android.aac.decoder", C.KIND_DECODER, "audio/mp4a-latm", maxRate = 96000, maxCh = 8),
            audio("c2.android.aac.encoder", C.KIND_ENCODER, "audio/mp4a-latm"),
            hc("c2.vendor.av1.decoder", C.KIND_DECODER, "video/av01"),
        )))
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml.byteInputStream())
        val codecs = doc.getElementsByTagName("MediaCodec")
        val byName = (0 until codecs.length).associate { (codecs.item(it) as org.w3c.dom.Element).let { e -> e.getAttribute("name") to e } }
        val dec = byName["OMX.aemu.aac.decoder"]!!
        assertEquals("audio/mp4a-latm", dec.getAttribute("type"))
        val limits = (0 until dec.getElementsByTagName("Limit").length).map { dec.getElementsByTagName("Limit").item(it) as org.w3c.dom.Element }.associate { it.getAttribute("name") to it }
        assertEquals("8", limits["channel-count"]!!.getAttribute("max"))
        assertEquals("8000-96000", limits["sample-rate"]!!.getAttribute("ranges"))
        assertEquals("1-512000", limits["bitrate"]!!.getAttribute("range"))
        assertEquals("no picture limits on an audio codec", null, limits["size"])
        assertTrue("the encoder is declared", byName.containsKey("OMX.aemu.aac.encoder"))
        assertTrue("and the AV1 decoder, with its size limits", byName["OMX.aemu.av1.decoder"]!!.getElementsByTagName("Limit").length > 0)
    }

    @Test fun theEnginesOmxLauncherIsAnEightPointOneBuildAndServesUpToAndroidTen() {
        for (api in 26..29) assertTrue("API $api", CodecEmu.engineOmxServiceFits(api))
        for (api in listOf(30, 31, 33, 34, 35, 36, 37)) assertFalse("API $api: only the firmware's own service can serve it", CodecEmu.engineOmxServiceFits(api))
    }
}
