. ./env.sh
rm -f cmds
add() { # module source [flags]
  mkdir -p obj/$1; o=obj/$1/$(echo ${2#/tmp/} | tr '/' '_').o; echo "$CXX $3 -c $2 -o $o 2>$o.log || { echo FAIL $2; grep -m4 error $o.log; }" >> cmds; }
H=android/hardware/audio
for f in $G/$H/common/6.0/*All.cpp $G/$H/common/6.0/types.cpp; do [ -f $f ] && add common60 $f; done
for f in $G/$H/6.0/*.cpp; do add audio60 $f; done
for f in $G/$H/effect/6.0/*.cpp; do add effect60 $f; done
C=$HI/common/all-versions/default
add commonutil $C/EffectMap.cpp
for f in HidlUtils HidlUtilsCommon UuidUtils; do add common60util $C/$f.cpp; done
add audio60util $HI/core/all-versions/default/util/CoreUtils.cpp
for f in Device DevicesFactory ParametersUtil PrimaryDevice Stream StreamIn StreamOut; do add impl $HI/core/all-versions/default/$f.cpp; done
for f in $HI/effect/all-versions/default/*.cpp $HI/effect/all-versions/default/util/*.cpp; do [ -f $f ] && add effimpl $f "-I$HI/effect/all-versions/default"; done
cat cmds | xargs -d '\n' -P8 -I{} bash -c '{}'
