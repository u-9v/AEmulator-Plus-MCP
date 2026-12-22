/* AEmulator Plus, 2026-12-13. GPL-3.0.
 * The part of the OpenMAX IL 1.1.2 / Android OMX ABI the host codec passthrough uses, declared here so the plugin builds without
 * the AOSP headers (as native/gnsshal does). Written from OMX_Core.h, OMX_Component.h, OMX_Video.h, OMX_IVCommon.h, OMX_IndexExt.h
 * of Android 8.1 and 16 (identical for everything used here); tests/abi_test.c asserts every size, offset and value below against
 * the real headers. */
#ifndef AEMU_OMX_ABI_H
#define AEMU_OMX_ABI_H

#include <stdint.h>
#include <stddef.h>

typedef uint32_t OMX_U32;
typedef int32_t OMX_S32;
typedef int64_t OMX_TICKS;
typedef uint8_t OMX_U8;
typedef void *OMX_PTR;
typedef void *OMX_HANDLETYPE;
typedef int32_t OMX_ERRORTYPE;

#define OMX_ErrorNone 0
#define OMX_ErrorInsufficientResources ((OMX_ERRORTYPE)0x80001000)
#define OMX_ErrorUndefined ((OMX_ERRORTYPE)0x80001001)
#define OMX_ErrorComponentNotFound ((OMX_ERRORTYPE)0x80001003)
#define OMX_ErrorBadParameter ((OMX_ERRORTYPE)0x80001005)
#define OMX_ErrorNotImplemented ((OMX_ERRORTYPE)0x80001006)
#define OMX_ErrorNoMore ((OMX_ERRORTYPE)0x8000100E)
#define OMX_ErrorTimeout ((OMX_ERRORTYPE)0x80001011)
#define OMX_ErrorInvalidState ((OMX_ERRORTYPE)0x8000100A)
#define OMX_ErrorSameState ((OMX_ERRORTYPE)0x80001012)
#define OMX_ErrorIncorrectStateTransition ((OMX_ERRORTYPE)0x80001017)
#define OMX_ErrorIncorrectStateOperation ((OMX_ERRORTYPE)0x80001018)
#define OMX_ErrorUnsupportedSetting ((OMX_ERRORTYPE)0x80001019)
#define OMX_ErrorUnsupportedIndex ((OMX_ERRORTYPE)0x8000101A)
#define OMX_ErrorBadPortIndex ((OMX_ERRORTYPE)0x8000101B)
#define OMX_ErrorPortUnpopulated ((OMX_ERRORTYPE)0x8000101C)

/* OMX_COMMANDTYPE */
enum { OMX_CommandStateSet = 0, OMX_CommandFlush, OMX_CommandPortDisable, OMX_CommandPortEnable, OMX_CommandMarkBuffer };
/* OMX_STATETYPE */
enum { OMX_StateInvalid = 0, OMX_StateLoaded, OMX_StateIdle, OMX_StateExecuting, OMX_StatePause, OMX_StateWaitForResources };
/* OMX_EVENTTYPE */
enum { OMX_EventCmdComplete = 0, OMX_EventError, OMX_EventMark, OMX_EventPortSettingsChanged, OMX_EventBufferFlag };

#define OMX_BUFFERFLAG_EOS 0x1u
#define OMX_BUFFERFLAG_DECODEONLY 0x4u
#define OMX_BUFFERFLAG_SYNCFRAME 0x20u
#define OMX_BUFFERFLAG_CODECCONFIG 0x80u

#define OMX_PortDomainAudio 0u
#define OMX_PortDomainVideo 1u
#define OMX_DirInput 0u
#define OMX_DirOutput 1u

/* OMX_INDEXTYPE values used */
#define OMX_IndexParamVideoInit 0x01000004u
/* audio (OMX_Index.h, OMX_IndexExt.h; the same on Android 8.1 and 14 - 16) */
#define OMX_IndexParamAudioPortFormat 0x04000001u
#define OMX_IndexParamAudioPcm 0x04000002u
#define OMX_IndexParamAudioAac 0x04000003u
#define OMX_IndexParamAudioMp3 0x04000005u
#define OMX_IndexParamAudioFlac 0x0400001Cu
#define OMX_IndexParamAudioAndroidOpus 0x6F400002u
#define OMX_IndexParamAudioInit 0x01000002u
#define OMX_IndexParamImageInit 0x01000003u
#define OMX_IndexParamOtherInit 0x01000005u
#define OMX_IndexParamStandardComponentRole 0x01000017u
#define OMX_IndexParamPortDefinition 0x02000001u
#define OMX_IndexParamCompBufferSupplier 0x02000002u
#define OMX_IndexParamVideoPortFormat 0x06000001u
#define OMX_IndexParamVideoBitrate 0x06000004u
#define OMX_IndexParamVideoMpeg4 0x0600000Au
#define OMX_IndexParamVideoAvc 0x0600000Du
#define OMX_IndexParamVideoH263 0x0600000Eu
#define OMX_IndexParamVideoProfileLevelQuerySupported 0x0600000Fu
#define OMX_IndexParamVideoProfileLevelCurrent 0x06000010u
#define OMX_IndexConfigVideoBitrate 0x06000011u
#define OMX_IndexConfigVideoFramerate 0x06000012u
#define OMX_IndexConfigVideoIntraVOPRefresh 0x06000013u
#define OMX_IndexConfigCommonOutputCrop 0x0700000Fu
#define OMX_IndexParamVideoVp8 0x6F600004u
#define OMX_IndexParamVideoHevc 0x6F600008u
#define OMX_IndexParamVideoVp9 0x6F60000Eu
#define OMX_IndexParamVideoAndroidImageGrid 0x6F600010u
#define OMX_IndexParamVideoAndroidRequiresSwRenderer 0x6F600011u
#define OMX_VIDEO_HEVCProfileMain 0x1u
#define OMX_VIDEO_HEVCMainTierLevel62 0x1000000u
#define OMX_IndexParamVideoAndroidVp8Encoder 0x6F600007u
#define OMX_IndexConfigAndroidIntraRefresh 0x6F60000Au
#define OMX_IndexParamConsumerUsageBits 0x6F800004u
/* our own indices for Android's string extensions (GetExtensionIndex): in the vendor range */
#define AEMU_IdxEnableNativeBuffers 0x7F100001u
#define AEMU_IdxGetNativeUsage 0x7F100002u
#define AEMU_IdxStoreMetaData 0x7F100003u
#define AEMU_IdxStoreANWBuffer 0x7F100004u
#define AEMU_IdxPrependSpsPps 0x7F100005u
#define AEMU_IdxConsumerUsage 0x7F100006u

/* OMX_VIDEO_CODINGTYPE */
#define OMX_VIDEO_CodingUnused 0u
#define OMX_VIDEO_CodingH263 3u
#define OMX_VIDEO_CodingMPEG4 4u
#define OMX_VIDEO_CodingAVC 7u
#define OMX_VIDEO_CodingVP8 9u
#define OMX_VIDEO_CodingVP9 10u
#define OMX_VIDEO_CodingHEVC 11u
#define OMX_VIDEO_CodingAV1 14u
/* OMX_AUDIO_CODINGTYPE */
#define OMX_AUDIO_CodingPCM 2u
#define OMX_AUDIO_CodingAAC 0x15u
#define OMX_AUDIO_CodingMP3 0x16u
#define OMX_AUDIO_CodingFLAC 0x1Cu
#define OMX_AUDIO_CodingAndroidOPUS 0x6F100002u
#define OMX_AUDIO_AACObjectLC 2u
#define OMX_AUDIO_AACStreamFormatMP4FF 5u
#define OMX_AUDIO_AACToolAll 0x7FFFFFFFu
#define OMX_AUDIO_MAXCHANNELS 16
/* OMX_COLOR_FORMATTYPE */
#define OMX_COLOR_FormatUnused 0u
#define OMX_COLOR_FormatYUV420Planar 0x13u
#define OMX_COLOR_FormatYUV420SemiPlanar 0x15u
#define OMX_COLOR_FormatAndroidOpaque 0x7F000789u
/* gralloc / AHardwareBuffer pixel formats */
#define HAL_PIXEL_FORMAT_RGBA_8888 1u
#define HAL_PIXEL_FORMAT_RGBX_8888 2u
#define HAL_PIXEL_FORMAT_BGRA_8888 5u
#define HAL_PIXEL_FORMAT_YV12 0x32315659u

typedef struct { uint8_t major, minor, revision, step; } OMX_VERSIONTYPE;   /* a u32 in the headers' union */

typedef struct OMX_BUFFERHEADERTYPE {
    OMX_U32 nSize;
    OMX_VERSIONTYPE nVersion;
    OMX_U8 *pBuffer;
    OMX_U32 nAllocLen, nFilledLen, nOffset;
    OMX_PTR pAppPrivate, pPlatformPrivate, pInputPortPrivate, pOutputPortPrivate;
    OMX_HANDLETYPE hMarkTargetComponent;
    OMX_PTR pMarkData;
    OMX_U32 nTickCount;
    OMX_TICKS nTimeStamp;
    OMX_U32 nFlags, nOutputPortIndex, nInputPortIndex;
} OMX_BUFFERHEADERTYPE;

typedef struct OMX_CALLBACKTYPE {
    OMX_ERRORTYPE (*EventHandler)(OMX_HANDLETYPE, OMX_PTR, OMX_U32 ev, OMX_U32 d1, OMX_U32 d2, OMX_PTR evdata);
    OMX_ERRORTYPE (*EmptyBufferDone)(OMX_HANDLETYPE, OMX_PTR, OMX_BUFFERHEADERTYPE *);
    OMX_ERRORTYPE (*FillBufferDone)(OMX_HANDLETYPE, OMX_PTR, OMX_BUFFERHEADERTYPE *);
} OMX_CALLBACKTYPE;

typedef struct OMX_COMPONENTTYPE {
    OMX_U32 nSize;
    OMX_VERSIONTYPE nVersion;
    OMX_PTR pComponentPrivate, pApplicationPrivate;
    OMX_ERRORTYPE (*GetComponentVersion)(OMX_HANDLETYPE, char *name, OMX_VERSIONTYPE *cv, OMX_VERSIONTYPE *sv, uint8_t *uuid);
    OMX_ERRORTYPE (*SendCommand)(OMX_HANDLETYPE, OMX_U32 cmd, OMX_U32 p1, OMX_PTR data);
    OMX_ERRORTYPE (*GetParameter)(OMX_HANDLETYPE, OMX_U32 idx, OMX_PTR p);
    OMX_ERRORTYPE (*SetParameter)(OMX_HANDLETYPE, OMX_U32 idx, OMX_PTR p);
    OMX_ERRORTYPE (*GetConfig)(OMX_HANDLETYPE, OMX_U32 idx, OMX_PTR p);
    OMX_ERRORTYPE (*SetConfig)(OMX_HANDLETYPE, OMX_U32 idx, OMX_PTR p);
    OMX_ERRORTYPE (*GetExtensionIndex)(OMX_HANDLETYPE, char *name, OMX_U32 *idx);
    OMX_ERRORTYPE (*GetState)(OMX_HANDLETYPE, OMX_U32 *state);
    OMX_ERRORTYPE (*ComponentTunnelRequest)(OMX_HANDLETYPE, OMX_U32, OMX_HANDLETYPE, OMX_U32, OMX_PTR);
    OMX_ERRORTYPE (*UseBuffer)(OMX_HANDLETYPE, OMX_BUFFERHEADERTYPE **, OMX_U32 port, OMX_PTR priv, OMX_U32 size, OMX_U8 *buf);
    OMX_ERRORTYPE (*AllocateBuffer)(OMX_HANDLETYPE, OMX_BUFFERHEADERTYPE **, OMX_U32 port, OMX_PTR priv, OMX_U32 size);
    OMX_ERRORTYPE (*FreeBuffer)(OMX_HANDLETYPE, OMX_U32 port, OMX_BUFFERHEADERTYPE *);
    OMX_ERRORTYPE (*EmptyThisBuffer)(OMX_HANDLETYPE, OMX_BUFFERHEADERTYPE *);
    OMX_ERRORTYPE (*FillThisBuffer)(OMX_HANDLETYPE, OMX_BUFFERHEADERTYPE *);
    OMX_ERRORTYPE (*SetCallbacks)(OMX_HANDLETYPE, OMX_CALLBACKTYPE *, OMX_PTR);
    OMX_ERRORTYPE (*ComponentDeInit)(OMX_HANDLETYPE);
    OMX_ERRORTYPE (*UseEGLImage)(OMX_HANDLETYPE, OMX_BUFFERHEADERTYPE **, OMX_U32, OMX_PTR, void *);
    OMX_ERRORTYPE (*ComponentRoleEnum)(OMX_HANDLETYPE, OMX_U8 *role, OMX_U32 idx);
} OMX_COMPONENTTYPE;

typedef struct { OMX_U32 nSize; OMX_VERSIONTYPE nVersion; OMX_U32 nPortIndex; } omx_hdr_t;   /* the leading fields every param has */

typedef struct {
    OMX_U32 nSize; OMX_VERSIONTYPE nVersion; OMX_U32 nPortIndex, eDir, nBufferCountActual, nBufferCountMin, nBufferSize;
    OMX_U32 bEnabled, bPopulated, eDomain;
    struct {   /* OMX_VIDEO_PORTDEFINITIONTYPE inside the format union */
        char *cMIMEType; void *pNativeRender;
        OMX_U32 nFrameWidth, nFrameHeight; OMX_S32 nStride; OMX_U32 nSliceHeight, nBitrate, xFramerate, bFlagErrorConcealment;
        OMX_U32 eCompressionFormat, eColorFormat; void *pNativeWindow;
    } video;
    OMX_U32 bBuffersContiguous, nBufferAlignment;
} OMX_PARAM_PORTDEFINITIONTYPE;

typedef struct { OMX_U32 nSize; OMX_VERSIONTYPE nVersion; OMX_U32 nPortIndex, nIndex, eCompressionFormat, eColorFormat, xFramerate; } OMX_VIDEO_PARAM_PORTFORMATTYPE;
typedef struct { OMX_U32 nSize; OMX_VERSIONTYPE nVersion; OMX_U32 nPorts, nStartPortNumber; } OMX_PORT_PARAM_TYPE;
typedef struct { OMX_U32 nSize; OMX_VERSIONTYPE nVersion; OMX_U8 cRole[128]; } OMX_PARAM_COMPONENTROLETYPE;
typedef struct { OMX_U32 nSize; OMX_VERSIONTYPE nVersion; OMX_U32 nPortIndex, eProfile, eLevel, nProfileIndex; } OMX_VIDEO_PARAM_PROFILELEVELTYPE;
typedef struct { OMX_U32 nSize; OMX_VERSIONTYPE nVersion; OMX_U32 nPortIndex, eControlRate, nTargetBitrate; } OMX_VIDEO_PARAM_BITRATETYPE;
typedef struct { OMX_U32 nSize; OMX_VERSIONTYPE nVersion; OMX_U32 nPortIndex; OMX_S32 nLeft, nTop; OMX_U32 nWidth, nHeight; } OMX_CONFIG_RECTTYPE;
typedef struct { OMX_U32 nSize; OMX_VERSIONTYPE nVersion; OMX_U32 nPortIndex, nEncodeBitrate; } OMX_VIDEO_CONFIG_BITRATETYPE;
typedef struct { OMX_U32 nSize; OMX_VERSIONTYPE nVersion; OMX_U32 nPortIndex, xEncodeFramerate; } OMX_CONFIG_FRAMERATETYPE;
typedef struct { OMX_U32 nSize; OMX_VERSIONTYPE nVersion; OMX_U32 nPortIndex, IntraRefreshVOP; } OMX_CONFIG_INTRAREFRESHVOPTYPE;
typedef struct { OMX_U32 nSize; OMX_VERSIONTYPE nVersion; OMX_U32 nPortIndex, nU32; } OMX_PARAM_U32TYPE;

/* audio parameters */
typedef struct { OMX_U32 nSize; OMX_VERSIONTYPE nVersion; OMX_U32 nPortIndex, nIndex, eEncoding; } OMX_AUDIO_PARAM_PORTFORMATTYPE;
typedef struct {
    OMX_U32 nSize; OMX_VERSIONTYPE nVersion; OMX_U32 nPortIndex, nChannels, eNumData, eEndian, bInterleaved, nBitPerSample, nSamplingRate, ePCMMode;
    OMX_U32 eChannelMapping[OMX_AUDIO_MAXCHANNELS];
} OMX_AUDIO_PARAM_PCMMODETYPE;
typedef struct {
    OMX_U32 nSize; OMX_VERSIONTYPE nVersion; OMX_U32 nPortIndex, nChannels, nSampleRate, nBitRate, nAudioBandWidth, nFrameLength, nAACtools, nAACERtools,
        eAACProfile, eAACStreamFormat, eChannelMode;
} OMX_AUDIO_PARAM_AACPROFILETYPE;
typedef struct { OMX_U32 nSize; OMX_VERSIONTYPE nVersion; OMX_U32 nPortIndex, nChannels, nBitRate, nSampleRate, nAudioBandWidth, eChannelMode, eFormat; } OMX_AUDIO_PARAM_MP3TYPE;
typedef struct { OMX_U32 nSize; OMX_VERSIONTYPE nVersion; OMX_U32 nPortIndex, nChannels, nSampleRate, nCompressionLevel; } OMX_AUDIO_PARAM_FLACTYPE;
typedef struct { OMX_U32 nSize; OMX_VERSIONTYPE nVersion; OMX_U32 nPortIndex, nChannels, nBitRate, nSampleRate, nAudioBandWidth; } OMX_AUDIO_PARAM_ANDROID_OPUSTYPE;

/* Android extensions (media/hardware/HardwareAPI.h) */
typedef struct { OMX_U32 nSize; OMX_VERSIONTYPE nVersion; OMX_U32 nPortIndex; OMX_U32 enable; } EnableAndroidNativeBuffersParams;
typedef struct { OMX_U32 nSize; OMX_VERSIONTYPE nVersion; OMX_U32 nPortIndex; OMX_U32 nUsage; } GetAndroidNativeBufferUsageParams;
typedef struct { OMX_U32 nSize; OMX_VERSIONTYPE nVersion; OMX_U32 nPortIndex; OMX_U32 bStoreMetaData; } StoreMetaDataInBuffersParams;
typedef struct { OMX_U32 nSize; OMX_VERSIONTYPE nVersion; OMX_U32 bEnable; } PrependSPSPPSToIDRFramesParams;

/* MetadataBufferType.h / HardwareAPI.h: what a buffer holds in metadata mode */
#define kMetadataBufferTypeANWBuffer 2
typedef struct { int32_t eType; void *pBuffer; int32_t nFenceFd; } VideoNativeMetadata;   /* natural layout of the build's ABI */

#define GRALLOC_USAGE_SW_READ_OFTEN 0x3u
#define GRALLOC_USAGE_SW_WRITE_OFTEN 0x30u

#endif
