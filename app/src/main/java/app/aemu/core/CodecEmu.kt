/* Added for AEmulator Plus (2026-12-13): host codec passthrough. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import app.aemu.core.CodecProtocol as C

/**
 * Hardware codec passthrough: the guest's media codec service gets video decoders and encoders that run on the host phone's hardware
 * codecs ([CodecBridge], MediaCodec) instead of the software codecs inside the guest, which are slow on a phone CPU that runs the whole
 * guest. Optional, off by default (the setting is [VmSettings.hwCodec]).
 *
 * The guest side is native/codechal/omx_plugin.c: libstagefrighthw.so, the vendor plugin the guest's own OMX service
 * (android.hardware.media.omx@1.0, process "mediacodec") loads, listing OMX.aemu.<codec>.decoder / .encoder. The framework only offers
 * an OMX node that media_codecs.xml declares (OmxStore builds its role list from that file, not from the plugin), so the tree gets
 * media_codecs_aemu.xml, written from what the host's codecs can really do ([codecsXml]). Names sort before OMX.google.*, so a client
 * that asks for "video/avc" gets the hardware codec first and the software one as the fallback when the host refuses (no free slot).
 *
 * Where it works: releases with an OMX service in the tree (Android 8 - 14 in the engine sets, any release whose firmware ships one).
 * A Codec2-only guest keeps its software codecs (docs/emulated-codec.md, "Limits").
 */
object CodecEmu {
    const val MIN_API = 26
    const val MAX_API = 37

    /** the bridge socket, under the guest root */
    const val SOCKET_PATH = "dev/aemu_codec"
    const val PLUGIN_NAME = "libstagefrighthw.so"
    const val XML_NAME = "media_codecs_aemu.xml"
    const val OMX_SERVICE = "android.hardware.media.omx@1.0-service"

    const val PLUGIN_ARM32 = "engines/common/libstagefrighthw.aemu_host.so"
    const val PLUGIN_ARM64 = "engines/common/libstagefrighthw.aemu_host64.so"
    const val PLUGIN_X86 = "engines/common-x86/libstagefrighthw.aemu_host.so"
    const val PLUGIN_X86_64 = "engines/common-x86_64/libstagefrighthw.aemu_host.so"

    /** how many codec instances the host runs for the guest at once (a phone has a handful of hardware codec contexts) */
    const val MAX_SESSIONS = 8

    /**
     * The OMX service launchers the engine itself ships (engines/n64-NN: android.hardware.media.omx@1.0-service) are Android 8.1 builds. They
     * call OmxStore's 8.x constructor and MediaCodecsXmlParser::defaultSearchDirs; Android 11 and later export a different constructor (it takes
     * the IOmx and std::vector<std::string> search dirs) and a function instead of that data member, so such a launcher does not link against a
     * newer system's libstagefright_omx.so. Up to Android 10 the engine's launcher is the one that runs; from 11 on the only OMX service a guest
     * can have is the firmware's own (a vendor image that still includes it), which is built for its own system.
     */
    const val ENGINE_OMX_SERVICE_MAX_API = 29

    // ---- the engine's own OMX service for Android 11 and later (native/codechal/omx_service.c) ------------------------------------

    /** from this API level on a guest without a firmware OMX service gets [OWN_SERVICE_BIN] (the plugin is what it loads) */
    const val OWN_SERVICE_MIN_API = 30
    const val OWN_SERVICE_BIN = "android.hardware.media.omx@1.0-service.aemu"
    const val OWN_SERVICE_ARM64 = "engines/codec-omx/vendor#bin#hw#$OWN_SERVICE_BIN"
    const val OWN_SERVICE_X86_64 = "engines/codec-omx-x86_64/vendor#bin#hw#$OWN_SERVICE_BIN"
    /** the engine's codec-less IOmxStore for GSI 10/11 (engines/n64-*-gsi): it registers IOmxStore/default itself, so the OMX service must not run beside it */
    const val OMX_STORE_STUB = "aemu-omxstore"
    const val OWN_SERVICE_RC = "vendor/etc/init/aemu-omx.rc"
    const val OWN_SERVICE_MANIFEST = "vendor/etc/vintf/manifest/aemu-omx.xml"

    /** The rc section: AOSP's own (frameworks/av/services/mediacodec/android.hardware.media.omx@1.0-service.rc) for this program. */
    val ownServiceRc = "service vendor.media.omx /vendor/bin/hw/$OWN_SERVICE_BIN\n    class main\n    user mediacodec\n    group camera drmrpc mediadrm audio\n    ioprio rt 4\n"

    /** The HAL declaration hwservicemanager checks before it lets the service register (what a vendor manifest says of a board with OMX). */
    val ownServiceManifest = """<manifest version="1.0" type="device">
    <hal format="hidl">
        <name>android.hardware.media.omx</name>
        <transport>hwbinder</transport>
        <version>1.0</version>
        <interface>
            <name>IOmx</name>
            <instance>default</instance>
        </interface>
        <interface>
            <name>IOmxStore</name>
            <instance>default</instance>
        </interface>
    </hal>
</manifest>
"""

    /** a media_codecs.xml for a guest that has none (a Codec2-only vendor): no codec of its own, the host's come in by an include line */
    const val EMPTY_CODECS_XML = "<?xml version=\"1.0\" encoding=\"utf-8\" ?>\n<MediaCodecs>\n</MediaCodecs>\n"

    /**
     * What the launcher takes from the guest's libraries by name (the same strings as in omx_service.c, which a test compares): library file name
     * to the symbols it must export. The guest's own libstagefright_omx.so has the constructors, the interface library registerAsService, and
     * libhidlbase the thread pool; a system that lacks one of them (another layout) does not get the service.
     */
    val ownServiceNeeds: Map<String, List<String>> = mapOf(
        "libstagefright_omx.so" to listOf(
            "_ZN7android8hardware5media3omx4V1_014implementation3OmxC1Ev",
            "_ZN7android8hardware5media3omx4V1_014implementation8OmxStoreC1ERKNS_2spINS3_4IOmxEEEPKcRKNSt3__16vectorINSD_12basic_stringIcNSD_11char_traitsIcEENSD_9allocatorIcEEEENSI_ISK_EEEESO_SC_",
        ),
        "android.hardware.media.omx@1.0.so" to listOf(
            "_ZN7android8hardware5media3omx4V1_04IOmx17registerAsServiceERKNSt3__112basic_stringIcNS5_11char_traitsIcEENS5_9allocatorIcEEEE",
            "_ZN7android8hardware5media3omx4V1_09IOmxStore17registerAsServiceERKNSt3__112basic_stringIcNS5_11char_traitsIcEENS5_9allocatorIcEEEE",
        ),
        "libhidlbase.so" to listOf(
            "_ZN7android8hardware22configureRpcThreadpoolEmb",
            "_ZN7android8hardware17joinRpcThreadpoolEv",
        ),
    )

    /**
     * Where [OWN_SERVICE_BIN] takes its libraries from, in search order: the directories the installer checks [ownServiceNeeds] in, and the
     * service's AEMU64_LIBPATH, so that what was checked is what gets loaded. Without it the vendor namespace looks in /vendor/lib64 first and
     * finds the engine's VNDK 28 libhidlbase.so that the graphics mapper stack puts there, which has no configureRpcThreadpool
     * ("missing entry point", exit code 1).
     */
    val OWN_SERVICE_LIB_DIRS = listOf("system/lib64", "system/lib64/vndk-sp", "system_ext/lib64")

    /** the names of [ownServiceNeeds] that a library's exports lack (empty = the service can run against it) */
    fun ownServiceMissing(lib: String, exported: Set<String>): List<String> = ownServiceNeeds[lib].orEmpty().filter { it !in exported }

    /** whether an OMX service launcher the engine ships can serve a guest of this API level (see [ENGINE_OMX_SERVICE_MAX_API]) */
    fun engineOmxServiceFits(api: Int) = api <= ENGINE_OMX_SERVICE_MAX_API

    fun supported(engine: Engine, api: Int, recovery: Boolean, nativeUi: Boolean) =
        (engine == Engine.KK || engine == Engine.N64) && api in MIN_API..MAX_API && !recovery && !nativeUi

    /** Whether the settings screen offers the switch for [img] (asks the engine the VM will really run on, like [GpsEmu.offered]). */
    fun offered(img: GuestImage, binder64: Boolean = false) =
        supported(img.effective(binder64).engine, img.api, recovery = false, nativeUi = false)

    /** a format the plugin knows: its MIME type, the tag in the OMX names and roles, whether it is audio ([CodecAudio]) */
    class Format(val mime: String, val tag: String, val audio: Boolean = false)

    val FORMATS = listOf(
        Format("video/avc", "avc"), Format("video/hevc", "hevc"), Format("video/x-vnd.on2.vp8", "vp8"),
        Format("video/x-vnd.on2.vp9", "vp9"), Format("video/mp4v-es", "mpeg4"), Format("video/3gpp", "h263"),
        Format("video/av01", "av1"),
        Format("audio/mp4a-latm", "aac", audio = true), Format("audio/mpeg", "mp3", audio = true),
        Format("audio/flac", "flac", audio = true), Format("audio/opus", "opus", audio = true),
    )

    /** The guest's OMX framework has no encoder for these (ACodec refuses an Opus encoder, there is no MP3 encoder): decoders only. */
    fun hasEncoder(f: Format) = f.mime != "audio/opus" && f.mime != "audio/mpeg"

    fun tagOf(mime: String) = FORMATS.firstOrNull { it.mime == mime }?.tag

    /** the OMX component name the plugin gives a codec (omx_plugin.c: add_codec) */
    fun omxName(kind: Int, mime: String): String? =
        tagOf(mime)?.let { "OMX.aemu.$it.${if (kind == C.KIND_ENCODER) "encoder" else "decoder"}" }

    /** What the host knows about one of its codecs (made from a MediaCodecInfo by [CodecBridge.probe]). */
    data class HostCodec(
        val name: String, val kind: Int, val mime: String, val hardware: Boolean,
        val minWidth: Int, val minHeight: Int, val maxWidth: Int, val maxHeight: Int, val maxBitrate: Int, val maxFps: Int, val maxInstances: Int,
    )

    /** A codec that is software on the host as well (the guest's own are no slower than those): by flag where the API has it, else by name. */
    fun isSoftwareName(name: String): Boolean {
        val n = name.lowercase()
        return n.startsWith("omx.google.") || n.startsWith("c2.android.") || n.startsWith("c2.google.") || n.contains(".sw.") ||
            n.startsWith("omx.ffmpeg.") || n.endsWith(".sw") || n.startsWith("c2.goldfish.")
    }

    /**
     * One hardware codec per (kind, format): the first the list offers that is not software and has sane limits. [all] is the host's list in
     * the order MediaCodecList gives it (the platform's preference).
     *
     * Audio is different: phones have almost no hardware audio decoders, so the host's own codec is taken even when it is software
     * ([audioSoftware]): it runs natively whatever engine the guest is on (the old engine emulates its CPU), and a hardware one wins when
     * there is one. For audio [HostCodec.maxWidth] is the highest sample rate, [HostCodec.maxHeight] the most channels, [HostCodec.maxFps] unused.
     */
    fun select(all: List<HostCodec>, audioSoftware: Boolean = true): List<HostCodec> {
        val out = ArrayList<HostCodec>()
        for (f in FORMATS) for (kind in intArrayOf(C.KIND_DECODER, C.KIND_ENCODER)) {
            if (kind == C.KIND_ENCODER && !hasEncoder(f)) continue
            val c = if (f.audio) {
                val ok = all.filter { it.kind == kind && it.mime == f.mime && it.maxWidth >= 8000 && it.maxHeight >= 1 && (audioSoftware || (it.hardware && !isSoftwareName(it.name))) }
                ok.firstOrNull { it.hardware && !isSoftwareName(it.name) } ?: ok.firstOrNull()
            } else {
                all.firstOrNull { it.kind == kind && it.mime == f.mime && it.hardware && !isSoftwareName(it.name) && it.maxWidth >= 176 && it.maxHeight >= 144 }
            }
            if (c != null) out += c
        }
        return out
    }

    fun caps(codecs: List<HostCodec>): List<C.Cap> = codecs.map { C.Cap(it.kind, it.mime, it.maxWidth, it.maxHeight, it.maxBitrate, it.maxFps) }

    /** media_codecs_aemu.xml: an <Included> file for the guest's media_codecs.xml, one entry per codec with the host's limits */
    fun codecsXml(codecs: List<HostCodec>): String {
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"utf-8\" ?>\n")
        sb.append("<!-- AEmulator Plus: the host's hardware codecs (docs/emulated-codec.md). Written at every start from what the host reports. -->\n")
        sb.append("<Included>\n")
        for ((title, kind) in listOf("Decoders" to C.KIND_DECODER, "Encoders" to C.KIND_ENCODER)) {
            val list = codecs.filter { it.kind == kind }
            if (list.isEmpty()) continue
            sb.append("    <$title>\n")
            for (c in list) {
                val name = omxName(c.kind, c.mime) ?: continue
                if (CodecAudio.isAudio(c.mime)) {   // limits as the platform's own audio codec entries give them
                    val hi = c.maxWidth.coerceIn(CodecAudio.MIN_RATE, CodecAudio.MAX_RATE)
                    val lo = c.minWidth.coerceIn(CodecAudio.MIN_RATE, hi)
                    sb.append("        <MediaCodec name=\"$name\" type=\"${c.mime}\">\n")
                    sb.append("            <Limit name=\"channel-count\" max=\"${c.maxHeight.coerceIn(1, 8)}\" />\n")
                    sb.append("            <Limit name=\"sample-rate\" ranges=\"$lo-$hi\" />\n")
                    if (c.maxBitrate > 0) sb.append("            <Limit name=\"bitrate\" range=\"1-${c.maxBitrate}\" />\n")
                    sb.append("        </MediaCodec>\n")
                    continue
                }
                val blocks = ((c.maxWidth + 15) / 16).toLong() * ((c.maxHeight + 15) / 16)
                val fps = c.maxFps.coerceAtLeast(30)
                val minW = c.minWidth.coerceIn(2, c.maxWidth); val minH = c.minHeight.coerceIn(2, c.maxHeight)
                sb.append("        <MediaCodec name=\"$name\" type=\"${c.mime}\">\n")
                sb.append("            <Limit name=\"size\" min=\"${minW}x$minH\" max=\"${c.maxWidth}x${c.maxHeight}\" />\n")
                sb.append("            <Limit name=\"alignment\" value=\"2x2\" />\n")
                sb.append("            <Limit name=\"block-size\" value=\"16x16\" />\n")
                sb.append("            <Limit name=\"block-count\" range=\"1-$blocks\" />\n")
                sb.append("            <Limit name=\"blocks-per-second\" range=\"1-${blocks * fps}\" />\n")
                if (c.maxBitrate > 0) sb.append("            <Limit name=\"bitrate\" range=\"1-${c.maxBitrate}\" />\n")
                sb.append("        </MediaCodec>\n")
            }
            sb.append("    </$title>\n")
        }
        sb.append("</Included>\n")
        return sb.toString()
    }

    /** the line that makes the guest's main media_codecs.xml read [XML_NAME] */
    val INCLUDE_LINE = "    <Include href=\"$XML_NAME\" />"

    /** [main] with the include added before its closing tag; null when it is there already or the file has no <MediaCodecs> */
    fun withInclude(main: String): String? {
        if (main.contains(XML_NAME)) return null
        val at = main.lastIndexOf("</MediaCodecs>")
        if (at < 0) return null
        return main.substring(0, at) + INCLUDE_LINE + "\n" + main.substring(at)
    }

    /** [main] without the include line; null when it is not there */
    fun withoutInclude(main: String): String? {
        if (!main.contains(XML_NAME)) return null
        val kept = main.lines().filterNot { it.contains(XML_NAME) }
        return kept.joinToString("\n")
    }
}
