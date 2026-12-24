#!/bin/bash
# AOSP=<dir> fetch.sh <api>...  : shallow AOSP trees (aosp-mirror-neo) per release, .git removed
declare -A BR=([26]=oreo-release [27]=oreo-mr1-release [28]=pie-release [29]=android10-release [30]=android11-release [31]=android12-release [33]=android13-release [34]=android14-release [35]=android15-release [36]=android16-release [37]=android17-release)
for api in "$@"; do
  d=${AOSP:?set AOSP to the directory for the trees}/$api; mkdir -p $d; cd $d
  for spec in hardware_interfaces:platform_hardware_interfaces hardware_libhardware:platform_hardware_libhardware system_libhidl:platform_system_libhidl \
      system_tools_hidl:platform_system_tools_hidl system_core:platform_system_core system_libhwbinder:platform_system_libhwbinder system_libfmq:platform_system_libfmq \
      system_media:platform_system_media system_libbase:platform_system_libbase system_logging:platform_system_logging system_keymaster:platform_system_keymaster \
      bionic:platform_bionic frameworks_av:platform_frameworks_av libcxx:platform_external_libcxx libcxxabi:platform_external_libcxxabi tinyxml2:platform_external_tinyxml2 \
      boringssl:platform_external_boringssl frameworks_native:platform_frameworks_native libnativehelper:platform_libnativehelper; do
    n=${spec%:*}; r=${spec#*:}; [ -d $n ] && continue
    ( GIT_TERMINAL_PROMPT=0 git clone -q --depth 1 -b ${BR[$api]} https://github.com/aosp-mirror-neo/$r $n 2>/dev/null && rm -rf $n/.git \
      && case $n in boringssl) find $n -mindepth 1 -maxdepth 1 ! -name src ! -name include -exec rm -rf {} +; [ -d $n/src ] && find $n/src -mindepth 1 -maxdepth 1 ! -name include -exec rm -rf {} + ;;
         frameworks_av) find $n -type f ! -name '*.h' ! -path '*libeffects*' ! -path '*libmedia/*' ! -path '*libmediahelper/*' ! -path '*libaudiofoundation*' -delete ;; frameworks_native) find $n -type f ! -name "*.h" -delete ;; bionic) rm -rf $n/tests $n/benchmarks $n/linker ;; esac ) || echo "api $api: no $n" &
  done; wait
  echo "api $api: $(du -sm . | cut -f1) MB"
done
