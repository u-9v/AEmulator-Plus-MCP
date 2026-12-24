#!/bin/bash
# patch.sh <aosp dir> : what today's compiler / the branch heads need in the fetched trees (idempotent)
cd "$1" || exit 1
grep -rlE 'sp<[A-Za-z_]+>::make\(' */hardware_interfaces --include='*.cpp' | xargs -r sed -i -E 's/\bsp<([A-Za-z_]+)>::make\(/new \1(/g'
# (this libutils' sp<> has no operator bool)
sed -i -E 's/\bif \((streamOut|streamIn)\) \{/if (\1 != nullptr) {/' */hardware_interfaces/audio/core/all-versions/default/Device.cpp
for f in */system_core/libutils/include/utils/StrongPointer.h; do
  grep -q 'operator bool' $f || sed -i 's/^\( *\)inline T\* *get() const.*$/&\n\1explicit operator bool() const { return m_ptr != nullptr; }/' $f
done
