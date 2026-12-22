# Host hardware codecs

**Settings → Host hardware codecs** (per VM, off by default, applies at the next full boot) makes the guest's **video decoders and encoders run on this phone's
hardware codecs** instead of the software codecs inside the guest. The guest's own codecs (libavc, libhevc, libvpx) run on the same phone CPU that already runs
the whole guest, so they are slow; the phone's hardware decoder and encoder are not.

Decoding and encoding happen on the host (`MediaCodec`); only compressed data goes into the guest's side of a decode, and only compressed data comes out of an encode.
H.264, H.265, VP8, VP9, MPEG-4 and H.263, whichever of them the phone's hardware offers.

It is optional and experimental, see **Limits**: **it has not been run on a booted guest.**

## How it works

The guest's media codec service (`android.hardware.media.omx@1.0`, process `mediacodec`) loads a vendor plugin, `libstagefrighthw.so`, through `OMXMaster` /
`OMXStore::addPlugin` (the same loading code in Android 8.1 and 16: `createOMXPlugin`, optional `destroyOMXPlugin`, a plugin object with four virtual methods).
Ours lists `OMX.aemu.<codec>.decoder` and `.encoder` and implements each as an OpenMAX IL component whose work is done by the host:

```
 app → MediaCodec → ACodec → OMXNodeInstance          (the guest's own framework, unchanged)
                               │  OMX IL calls: UseBuffer, EmptyThisBuffer, FillThisBuffer, SendCommand ...
                          libstagefrighthw.so         (native/codechal/omx_plugin.c)
                               │  /dev/aemu_codec: one connection per codec instance
                          CodecBridge                 (CodecBridge.kt, in the app)
                               │  MediaCodec, synchronous mode, two threads per session
                          the phone's hardware codec
```

This is the same shape as the GPS receiver: freestanding C in the guest (`codec_core.h` is the shared link layer, like `gnss_core.h`), a framed protocol over a unix socket
under the guest root (`dev/aemu_codec`, made by `UnixServer`), a host bridge in Kotlin, and `TreeFixer` installing the guest pieces before boot. Frames move the way the
camera's do: as bytes over the socket, which for a 1080p NV12 frame (3 MB) at 30 fps is ~90 MB/s, well inside what a unix socket carries.

### The wire protocol

`u32le length (= 5 + payload)`, `u8 op`, `u32le id`, payload; strings are `u16` length + UTF-8. `CodecProtocol.kt` and `native/codechal/codec_core.h` are the two halves.

| Op | Direction | Payload |
|---|---|---|
| `HELLO` | guest → host | `"CDC1"`, version, API level; answer: status, sessions in use, session limit (the host refuses past 8) |
| `CAPS` | guest → host | answer: the hardware codecs the host offers (kind, MIME type, max size, max bitrate, max frame rate) |
| `OPEN` | guest → host | kind, MIME type, size, frame rate, bitrate, pixel format, GOP, profile, level, bitrate mode, flags |
| `INPUT` | guest → host | pts, flags, data: an access unit (decoder) or a raw frame (encoder); no answer, the socket is the flow control |
| `FLUSH` / `CONFIG` / `CLOSE` | guest → host | flush (answered once the host dropped what it held), live bitrate / sync-frame request, end |
| `EV_FORMAT` | host → guest | decoder output size and layout, before the first frame and on a change |
| `EV_FRAME` / `EV_AU` | host → guest | a decoded frame / an encoded access unit (codec config flagged), with pts and flags |
| `EV_EOS` / `EV_ERROR` | host → guest | the end of the stream was reached / the host codec failed |

A raw frame is always laid out the same on both sides: luma rows 16 apart, 16 rows per slice, then the two chroma planes (I420) or interleaved UV (NV12).
The guest reads a frame straight from the socket into the OMX output buffer, so a decode costs one copy on the guest side.

### What each side does

**Guest plugin** (`native/codechal/omx_plugin.c`, same source for arm, arm64, x86, x86_64). Two ports, the states Loaded / Idle / Executing / Pause / Invalid,
`UseBuffer` and `AllocateBuffer`. One thread runs the commands; one does the socket I/O non-blocking in both directions at once, so a full socket
never stops the other direction and a missing output buffer never stops the input. No callback into the framework is made with the component's lock held.
The decoder reconfigures its output port the way ACodec expects (port-settings event, new-format frames held until the port was disabled and enabled again).
Metadata mode (`OMX.google.android.index.storeANWBufferInMetadata`) is how a **Surface** works: decoded frames are written into the window's buffer
(`AHardwareBuffer_lock`, as YV12 or RGBA), an encoder's input Surface is read as RGBA, BGRA or YV12.
A host that is full or missing makes `makeComponentInstance` fail, and the framework then takes its next codec for that type, the software one.

**Host bridge** (`CodecBridge.kt`). One `MediaCodec` per connection. A decoder's output is read through `Image`, so any vendor colour layout works, and written in the layout
above; the picture size comes from each frame's crop rectangle. A flush discards what the codec holds, re-queues a decoder's codec-specific data (`flush()` drops it) and
answers under the output lock, so no frame of the old stream can follow the answer. The probe (`CodecBridge.probe`) lists what `MediaCodecList` says is hardware
(`isHardwareAccelerated && !isSoftwareOnly` from Android 10, by name before), one codec per type, and that list is the single source for what the guest is told, what the XML declares and what the host will open.

### What gets installed

`TreeFixer.prepareCodec`, after the engine files are laid down, at every start:

* the plugin as `libstagefrighthw.so` in `vendor/lib` and/or `vendor/lib64` (per the guest's ABIs); a firmware plugin found there goes aside, as the import already does;
* `media_codecs_aemu.xml` next to the guest's `media_codecs.xml` and an `<Include>` line in it. **This file matters**: `OmxStore` builds its list of codecs from `media_codecs.xml`, *not*
  from what a plugin enumerates, so a component that is only in the plugin is never offered. The entries carry the host's real size, bitrate and frame-rate limits;
* with the setting off, or when the tree has no OMX service, all of it is removed again (and the empty `libstagefrighthw` stub the import installs for libraries that name it is put back).

The names sort before `OMX.google.*`, so a client asking for `video/avc` gets the hardware codec first (the list is not re-ordered unless `debug.stagefright.swcodec` is set).
The setting is offered for API 26-37 on the universal and native engines; it does something only where the guest runs an OMX codec service. Which one that is depends on the Android version:

| Android | the OMX service that loads the plugin |
|---|---|
| 8.0 - 10 (API 26-29) | the engine's own launcher (`engines/n64-NN`, an Android 8.1 build), or the firmware's |
| 11 - 16+ (API 30+) | the firmware's own, when its vendor image still has `android.hardware.media.omx@1.0-service`; otherwise the engine's `omx_service.c` (below) |

The engine's 8.1 launcher is **not** used from Android 11 on (`CodecEmu.ENGINE_OMX_SERVICE_MAX_API`): it calls `OmxStore`'s 8.x constructor and `MediaCodecsXmlParser::defaultSearchDirs`, which Android 11 and later no
longer export (compared against the AOSP sources of 8.1, 11, 14, 15 and 16), so it cannot link against a newer system's `libstagefright_omx.so`.

### The OMX service for Android 11 and later (`omx_service.c`)

A Codec2-only vendor image has no OMX service, so nothing loads the plugin. `omx_service.c` is the engine's replacement, written the way `guest64/30/hal/omxstore_host.c` is: a bionic program built with Zig against
stub `libc.so` / `libdl.so` / `liblog.so` (`build-service-zig.sh`, arm64 and x86_64, 6 KB), with no AOSP headers. It does what `main_codecservice.cpp` does: `dlopen`s the guest's own `libhidlbase.so`,
`libstagefright_omx.so` and `android.hardware.media.omx@1.0.so`, takes the C++ entry points by their mangled names (`implementation::Omx()`, `implementation::OmxStore(sp<IOmx> const&, char const*, vector<string> const&, vector<string> const&, char const*)`,
`IOmx::registerAsService`, `IOmxStore::registerAsService`, the thread pool), registers `IOmx/default` and `IOmxStore/default` and serves. The real `Omx` then loads `libstagefrighthw.so`, the host codec plugin.
The two constructors have the same signature in Android 11, 14, 15 and 16. Left out against AOSP's launcher: the minijail (the engine's runner makes the guest's seccomp a no-op), `ProcessState::initWithDriver`, and the
`vendor.media.omx` property.

`prepareCodec` installs it (`vendor/bin/hw/android.hardware.media.omx@1.0-service.aemu`, `vendor/etc/init/aemu-omx.rc`, a `vendor/etc/vintf/manifest/aemu-omx.xml` fragment unless a manifest already declares the HAL, and an
empty `media_codecs.xml` when the guest has none) only when **the guest's own libraries export every name the program takes**: `ownOmxServiceProblem` reads `.dynsym` of the three libraries in the tree, and a system with
another layout gets nothing and the log says which name was missing. That check exists because a declared HAL with nothing behind it makes every codec-list client wait for ever (the engine's `omxDead` logic is about the same thing).
Switching the setting off removes all of it.
It is not installed on an image that already runs `aemu-omxstore` (the engine's codec-less `IOmxStore` of the GSI 10/11 layers): that program registers `IOmxStore/default` itself, and a second registration of the interface is not something to risk. Such an image keeps its software codecs, and the log says why.

### Audio and AV1

AV1 (`video/av01`) is one more video format: nothing in the plugin is codec specific beyond the OMX coding type (`OMX_VIDEO_CodingAV1`, 14) and the role `video_decoder.av1`.

Audio (`audio/mp4a-latm` AAC, `audio/mpeg` MP3, `audio/flac`, `audio/opus`) uses the same two ports, the same socket and the same buffer machinery; the ports are `OMX_PortDomainAudio`, the compressed side is the access unit and the "raw" side is
interleaved 16-bit PCM. Roles `audio_decoder.aac|mp3|flac|opus` and `audio_encoder.aac|flac` (ACodec refuses an Opus encoder and there is no MP3 encoder, so those two are decode-only). On the wire the video fields are reused:

| message | audio meaning |
|---|---|
| `OPEN` width / height | sample rate / channel count |
| `OPEN` profile, GOP | AAC object type (OMX and MediaCodec number them alike), FLAC compression level |
| `OPEN`, appended (audio only) | size of one guest output buffer; the host cuts decoded PCM to whole sample frames that fit it, each piece with its own pts |
| `EV_FORMAT` width / height / stride | sample rate / channels / 16 (a change makes the plugin raise a port-settings event, as a new picture size does) |

An encoder's PCM goes to the host codec in pieces when its input buffer is smaller. Codec-specific data (the AAC `AudioSpecificConfig`; Opus's three; FLAC's STREAMINFO) arrives as config buffers, like SPS/PPS. A host codec that reports float
or 8-bit PCM is converted to 16-bit. The parameters the plugin answers are `OMX_IndexParamAudioPortFormat`, `...Pcm`, `...Aac`, `...Mp3`, `...Flac`, `...AndroidOpus`, with the layouts of the real headers (checked like the rest).

Phones have almost no hardware audio decoders, so audio takes the host's **software** codec when there is no hardware one (`CodecEmu.select(..., audioSoftware = true)`, the first thing to flip if audio misbehaves): it runs natively whatever the guest's engine
(the old engine emulates its CPU). Video stays hardware-only.

## Limits

* **Not run on a booted guest.** The plugin, the Kotlin and the installer were never run together with real Android. What is tested:
  * `native/codechal/tests/run.sh`: the plugin, as a library, against a fake host bridge and an OMX client written to behave like ACodec (AddressSanitizer + UBSan, 40 runs in a row; ThreadSanitizer reports nothing in the plugin, only in the test's own host counters):
    enumeration and names, decode with byte buffers (frames checked pixel by pixel), flush, end of stream, output-port reconfiguration to a new size, decode into a Surface buffer (YV12 with a wider stride, RGBA),
    encode (codec config first, key-frame flag, live bitrate and sync requests, host parameters), encode from a Surface (RGBA → I420 colour checked), a full host, a lost link, no host;
  * the OMX ABI declared in `omx_abi.h` is compared with the real Android headers of 8.1, 14, 15 and 16 (identical on 14-16): 195 sizes, offsets and values, and on arm, i386, arm64 and x86_64 (this found two wrong guesses: a constant, and the name of an Opus field);
  * audio and AV1 in the plugin tests: AV1 decode, the four audio components' parameters (PCM, AAC, MP3, FLAC, Opus; wrong index and wrong port rejected), an AAC decode with the PCM checked byte by byte, a decoder that reports another sample rate (port reconfiguration), an AAC encode (config first, then the unit, the host got the PCM unchanged);
  * `native/codechal/tests/service_test.sh`: `omx_service.c` against fake libraries that export the mangled names and print what they are given (call order, `std::string` / `std::vector` layouts, that the `IOmx` the store gets is the one registered; a missing entry point ends it with a message);
  * the plugin builds for the four ABIs with Zig (`build-hal-zig.sh`), exports only `createOMXPlugin` and `destroyOMXPlugin`, and needs only libc, liblog, libdl and libutils;
  * the Kotlin (protocol, frame packing for I420 / NV12 / padded / cropped planes, selection, XML, include-line editing) is unit-tested on the JVM, and the host files compile against `android.jar` (API 34) with Kotlin 2.2.21; the bytes Kotlin writes were fed to the plugin's parser.
  Not tested: real `MediaCodec` hardware, a real `mediacodec` process loading the plugin (namespaces, `libutils` symbols), ACodec's use of the component, the Gradle build, the UI.
* **`omx_service.c` has never run on Android.** What is tested is its call sequence (above) and that it builds; that `Omx` really constructs in 4096 zeroed bytes (it is smaller), that the `IOmx` sub-object is the object's first base (its address is the object's), that
  the `std::string` short form is the one the guest's libc++ uses (the same assumption `omxstore_host.c` makes), and what the real `OmxStore` does with an `OmxStore` built without the performance and shaping XML files, are read from the AOSP sources, not observed. If it fails to start
  although the check passed, a declared `IOmx` with nothing registered can hold up boot: turn the setting off. Not covered: 32-bit-only trees, and `ro.media.xml_variant.*`.
* **Codec2 guests whose libraries do not have the names** keep their software codecs, and `prepareCodec` says so in the log. A Codec2 front end would sit on the same bridge and `codec_core.h`, but its interfaces (HIDL/AIDL `IComponentStore`, `C2Param` blobs, block pools) need the AOSP C++ libraries and are not written.
* **Audio has not run against a real host codec or a real ACodec.** The OMX audio parameters were written from ACodec's source (`setupAACCodec`, `setupRawAudioFormat`, ...) and the plugin tests use an ACodec-like client, so a codec that needs its config data in the `MediaFormat` at configure time (the plugin passes it as config buffers after start) is the likely first failure.
  Not done: adaptive playback, 10-bit / HDR, secure buffers, `OMX_IndexParamAudioAndroidAacPresentation` (DRC), AAC / Opus encoder bit-rate changes while running.
  On devices whose first API level is 33 or later the framework also hides OMX software codecs; the plugin's names are not affected, but whether a given image's framework still builds an OMX codec list is a property of that build.
* **Surface mode is the least verified part.** It relies on the framework asking for dynamic window buffers (`kPortModeDynamicANWBuffer`, read from ACodec of 8.1 and 16), on the window buffer being CPU-writable
  YV12 or RGBA (the plugin offers YV12 and asks for CPU write usage), and on `libnativewindow`. It converts planar YUV to RGBA on the guest CPU when a window is RGBA. If video stops playing with the setting on, turn it off.
  Only `kMetadataBufferTypeANWBuffer` is supported for an encoder's input Surface (camera-style gralloc metadata is not).
* **Android 14 (API 34) guests, HEVC decode (2026-12-21).** Surface (metadata) output reports `nFilledLen` as `sizeof(VideoNativeMetadata)` and writes the consumed fence back as -1 (a frame-sized length overruns ACodec's 24 byte ABuffer and aborts the process).
  The window buffer (`ANativeWindowBuffer*`) is converted to the `AHardwareBuffer*` the `AHardwareBuffer_*` calls take: through `ANativeWindowBuffer_getHardwareBuffer` when libnativewindow has it, otherwise by an offset (0, or minus two pointers) probed once against the buffer's width and height.
  HEVC answers `OMX_IndexParamVideoProfileLevelQuerySupported` (Main, level 6.2), so the framework's decoder search picks the hardware decoder; `OMX_IndexParamVideoAndroidRequiresSwRenderer` is 0 and the image grid index is declined. A client's `OMX_PARAM_PORTDEFINITIONTYPE` without `pNativeRender` / `pNativeWindow` (96 / 88 bytes) is read and answered in its own size; the plugin logs the first port definition whose `nSize` differs from its own.
  On the host, `CodecBridge` orders a flush against the pump's `dequeueOutputBuffer` (a flush used to cancel the dequeue, and the exception ended the session). Not verified on a device by the person who made these changes: only the plugin tests (host, AddressSanitizer) and the ABI comparison with the real headers ran.
* **Not there:** tunnelled playback, secure buffers and DRM, adaptive playback, EGL images, HDR, audio, B-frame control, per-frame QP, intra refresh. The host codec's defaults decide those.
  An encoder gets the guest's profile and level when the host takes them, and without them when the host does not. VP8 / HEVC / VP9 encoder parameters are accepted and ignored.
* A phone has a handful of hardware codec contexts: at most 8 instances, and the host's own limit per codec; a decoder the host cannot open falls back to software.
* Frames and access units that do not fit the guest's buffer are dropped with a log line; all raw frames use the 16-aligned layout, so a width that is not a multiple of 16 costs a little padding.
* Recovery and native-UI VMs are not offered; the old 2.x fallback engine is not either.

Rebuild: `sh native/codechal/build-hal-zig.sh` (four ABIs; needs only Zig 0.17, `pip install ziglang`). Test: `sh native/codechal/tests/run.sh` (gcc; set `OMX_HEADERS` to the OpenMAX headers of
`frameworks/native/headers/media_plugin/media/openmax` to include the ABI comparison).
