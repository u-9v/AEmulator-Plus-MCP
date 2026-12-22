V=/tmp/platform_prebuilts_vndk_v34/arm/include; L=/tmp/platform_prebuilts_vndk_v34/arm/arch-arm-armv7-a-neon/shared
B=/tmp/platform_bionic/libc; HI=/tmp/platform_hardware_interfaces/audio; G=/tmp/hg/gen
Z="python3 -m ziglang"
SYS="-nostdlibinc -nostdinc++ -isystem /tmp/platform_external_libcxx/include -isystem $B/include -isystem $B/kernel/uapi -isystem $B/kernel/uapi/asm-arm -isystem $B/kernel/android/uapi -isystem /tmp/platform_bionic/libm/include"
INC="-I$G -I/tmp/platform_prebuilts_vndk_v34/arm/include/hardware/libhardware/include_all"
for d in system/libhidl/base/include system/libhidl/transport/include system/libhidl/libhidlmemory/include system/libhwbinder/include system/core/libutils/include system/core/libcutils/include system/core/libsystem/include system/logging/liblog/include_vndk system/libbase/include system/libfmq/include system/libfmq/base system/core/libsystem/include hardware/libhardware/include hardware/libhardware_legacy/include system/media/audio/include system/media/audio_utils/include system/media/audio_effects/include frameworks/av/media/libmedia/include; do [ -d $V/$d ] && INC="$INC -I$V/$d"; done
for d in /tmp/platform_system_media/audio/include /tmp/platform_system_media/audio_utils/include /tmp/platform_system_media/audio_effects/include /tmp/platform_system_libfmq/base /tmp/platform_frameworks_av/media/utils/include /tmp/platform_frameworks_av/media/libaudiofoundation/include /tmp/platform_frameworks_av/media/libmedia/include; do [ -d $d ] && INC="$INC -I$d"; done
INC="$INC -I$HI/common/all-versions/default/include -I$HI/common/all-versions/util/include -I$HI/common/all-versions/default -I$HI/core/all-versions/default/include -I$HI/core/all-versions/default/util/include"
CXX="clang++ --target=armv7a-linux-androideabi29 -fno-addrsig  -march=armv7-a -mfloat-abi=softfp -mfpu=neon -mthumb $SYS $INC -D__ANDROID__ -D__ANDROID_VNDK__ -DANDROID -std=gnu++20 -O2 -fPIC -fno-exceptions -fno-rtti -fno-stack-protector -fno-sanitize=all -fvisibility=default -w -DMAJOR_VERSION=6 -DMINOR_VERSION=0 -include common/all-versions/VersionMacro.h"

GH=/tmp/platform_prebuilts_vndk_v34/arm/include/generated-headers
for d in $(find $GH -type d -name gen -path "*android.hidl.*"); do CXX="$CXX -I$d"; done
CXX="$CXX -I/tmp/platform_frameworks_av/media/libeffects/factory/include"
CXX="$CXX -I/tmp/platform_frameworks_av/media/libmediahelper/include"
CXX="$CXX -I$HI/effect/all-versions/default/util/include -I$HI/effect/all-versions/default"
CXX="$CXX -I/tmp/platform_system_memory_libmemunreachable/include"
