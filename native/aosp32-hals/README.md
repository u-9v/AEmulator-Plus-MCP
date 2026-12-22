# 32-bit HALs for Android 16 (engines/n64-36/arm32)

Recorded build steps, run by hand with sources in /tmp. NOT re-run from a clean checkout; untested on a device.
Compiler: clang 18 + lld. crtbegin/crtend from bionic arch-common; compiler_rt built with zig 0.17.1.
Link stubs: libeffects.so (EffectCreate, EffectCreateOnDevice, EffectDumpEffects, EffectGetDescriptor, EffectQueryEffect, EffectQueryNumberEffects, EffectRelease).
service.cpp: hardware/interfaces/audio/common/all-versions/default/service, linked -pie.
Keymaster files: unchanged copies from engines/n64-34/arm32 (not rebuilt).

Sources (github.com/aosp-mirror-neo):
- platform_bionic @ 0b981d1ec055efaef86d8a5d402cf1b3167ba10b
- platform_external_libcxx @ d387ee3a2765e94899e3eb445870e7f2dc1eb2b1
- platform_frameworks_av @ e2f098935447ca4945946de5cb69db843fe3f003
- platform_hardware_interfaces @ 1a56e38edc2f2f6189ef405ee1edce554e15cbc0
- platform_hardware_libhardware @ 7e08958a6cbe2b02c9d80a66fba68fd8a864d73d
- platform_prebuilts_vndk_v33 @ d79ad875113d34c9665a65b8a33dcf7a4fb7dcf1
- platform_prebuilts_vndk_v34 @ c8a125b446f5bb1e6a1ef0816f429f95508d74db
- platform_system_core @ fc827be3f9fd76b98859b0c9fe3e79d0d426c3cf
- platform_system_libbase @ 6d19b5c690fa4220c10e42c2326150bbd4d4b7bb
- platform_system_libfmq @ 2f538a2ce58e459721a81cc54f68a8296f874b0c
- platform_system_libhidl @ b0ef8291501f69e6532a1bd84920824eb8f6ac95
- platform_system_logging @ bcac7c30d88a3773a7c0bc9f5617a23a886331fd
- platform_system_media @ 375121a4b16141b7177d801bf9506284642a7a56
- platform_system_memory_libmemunreachable @ 6417a0b4de782746ec1d68ca4b32b515255e6bb2
- platform_system_tools_hidl @ d11716d0c896b6850c53ba59642570d60966843a
