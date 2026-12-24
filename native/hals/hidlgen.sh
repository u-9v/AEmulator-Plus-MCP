#!/bin/bash
# hidlgen.sh <api>: build hidl-gen of that release for the host
api=$1; HERE=$(cd "$(dirname "$0")" && pwd); A=${AOSP:?}/$api; T=$A/system_tools_hidl; H=$HERE/../x86_64/gralloc2
[ -x $A/hb/hidl-gen ] && exit 0
rm -rf $A/hb; mkdir -p $A/hb/o; cd $A/hb
cp -r $T src; T=$A/hb/src; grep -rl 'std::set<const FQName' $T | xargs -r sed -i 's/std::set<const FQName/std::set<FQName/g'
B=$A/system_core/base; [ -f $B/file.cpp ] && [ $api -lt 31 ] || B=$A/system_libbase; [ -f $B/file.cpp ] || B=$A/system_core/base
sed 's/semantic_type/value_type/g; /^%pure-parser/d' $T/hidl-gen_y.yy > y.yy
sed -i '/^%skeleton "glr.cc"/a %code requires {\n#include "AST.h"\n#include "Annotation.h"\n#include "ArrayType.h"\n#include "CompoundType.h"\n#include "ConstantExpression.h"\n__has_DocComment\n#include "EnumType.h"\n#include "Interface.h"\n__has_Location\n#include "Method.h"\n#include "Scope.h"\n#include "TypeDef.h"\n#include "VectorType.h"\n__has_Reference\n#include <hidl-util/FQName.h>\n}' y.yy
for h in DocComment Location Reference; do
  if [ -f $T/$h.h ]; then sed -i "s/^__has_$h\$/#include \"$h.h\"/" y.yy; else sed -i "/^__has_$h\$/d" y.yy; fi
done
bison -d -o hidl-gen_y.cpp y.yy 2>bison.log; cp hidl-gen_y.hpp hidl-gen_y.h; flex -o hidl-gen_l.cpp $T/hidl-gen_l.ll
P='typedef yy::parser::location_type YYLTYPE;'
grep -q 'semantic_type\|value_type' hidl-gen_y.h && P="typedef yy::parser::value_type YYSTYPE; $P"
pre='#include "hidl-gen_y.h"'; [ -f $T/hidl-gen_y-helpers.h ] && pre='#include "hidl-gen_y-helpers.h"\n#include "hidl-gen_y.h"'
sed -i "1i $pre\n$P" hidl-gen_l.cpp
INC="-I. -I$T -I$B/include -I$A/system_logging/liblog/include -I$A/system_core/liblog/include -I$A/system_core/include -I$A/system_libhwbinder/include -I/usr/include/jsoncpp"
for d in $(find $T -type d -name 'include*'); do INC="$INC -I$d"; for s in $d/*; do [ -d $s ] && INC="$INC -I$s"; done; done
STD=gnu++17; [ $api -ge 35 ] && STD=gnu++20; X=; [ $api -ge 37 ] && { STD=gnu++23; X="-include stdatomic.h"; }
SRCS="$(ls $T/*.cpp | grep -v 'hidl-gen_') $(find $T/hashing $T/host_utils $T/utils -maxdepth 1 -name '*.cpp' 2>/dev/null)"
[ $api -ge 35 ] && NR= || NR=result
for f in $NR file logging stringprintf strings errors_unix hex parsebool posix_strerror_r chrono_utils threads test_utils liblog_symbols; do [ -f $B/$f.cpp ] && SRCS="$SRCS $B/$f.cpp"; done
L=$H/hidlgen_logstub.cpp; grep -q __android_logger_function $A/system_logging/liblog/include/android/log.h $A/system_core/liblog/include/android/log.h 2>/dev/null || L=$HERE/logold.c
SRCS="$SRCS $L hidl-gen_y.cpp hidl-gen_l.cpp"
i=100; for f in $SRCS; do i=$((i+1)); n=$i; case $f in *FQName.cpp) n=000;; esac
  case $f in *.c) gcc -w -c $f -o o/$n.o 2>>err.log || exit 1; continue;; esac
  g++ -std=$STD -w -O0 -fpermissive -include cstdint -include cstring -include cstdlib -include algorithm -include functional -include memory -include set -include map -include unordered_set -D_GNU_SOURCE '-D__builtin_available(...)=1' $INC $X -c $f -o o/$n.o 2>>err.log || { echo "hidl-gen $api: compile $f failed"; exit 1; }
done
g++ o/*.o -lssl -lcrypto -ljsoncpp -lpthread -o hidl-gen 2>>err.log || { echo "hidl-gen $api: link failed"; grep -m8 'undefined\|multiple' err.log; exit 1; }
echo "hidl-gen $api ok"
