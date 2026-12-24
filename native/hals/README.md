# Missing HALs, per release (2026-12-23)

Output: `app/src/main/assets/engines/fill/<api>/<x86|x86_64|arm32>/<hal>/`. TreeFixer (installFillHals) installs a group only when
the firmware has no HAL of that kind.

    export AOSP=/path/for/trees ZIG="python3 -m ziglang"
    ./fetch.sh 26 27 28 29 30 31 33 34 35 36 37     # aosp-mirror-neo, one release branch each
    for a in 26 27 28 29 30 31 33 34 35 36 37; do ./hidlgen.sh $a && ./gen.sh $a; done
    sed -i 's/#error "We should enable alloc_size for clang."/#define __BIONIC_ALLOC_SIZE(...)/' $AOSP/26/bionic/libc/include/malloc.h
    ./patch.sh $AOSP
    ./run.sh          # repeat until it prints ALLDONE

Host tools: g++ bison flex libssl-dev libjsoncpp-dev binutils binutils-arm-linux-gnueabi, pip ziglang.

- Our own modules (gralloc, hwcomposer, audio, sensors) are copied from their existing builds; power.default is power_none.c.
- Android 15-17 audio, composer and gralloc are Android 14's builds (the newer sources need libraries these branches lack).
- Audio is HIDL 6.0 from Android 11 on.
- Nothing here has been booted.
