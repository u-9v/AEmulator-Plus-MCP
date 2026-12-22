. ./env.sh
S=$L/llndk-stub; SP=$L/vndk-sp; C=$L/vndk-core
P=android.hardware.audio
STD="$SP/libc++.so $SP/libhidlbase.so $SP/libutils.so $SP/libcutils.so $S/liblog.so $S/libc.so $S/libm.so $S/libdl.so"
ln_so() { # out objs... -- libs...
  out=$1; shift
  ld.lld -m armelf_linux_eabi --exclude-libs libcrt_rt.a -shared -z now -z relro --hash-style=both --build-id=sha1 -soname $out -o out/$out crtbegin_so.o "$@" $STD libcrt_rt.a crtend_so.o --no-undefined 2>out/$out.err; }
ln_so $P.common-util.so obj/commonutil/*.o
ln_so $P.common@6.0.so obj/common60/*.o
ln_so $P.common@6.0-util.so obj/common60util/*.o out/$P.common-util.so out/$P.common@6.0.so
ln_so $P@6.0.so obj/audio60/*.o out/$P.common@6.0.so $SP/android.hidl.safe_union@1.0.so
ln_so $P@6.0-util.so obj/audio60util/*.o out/$P.common@6.0.so out/$P@6.0.so out/$P.common@6.0-util.so
ln_so $P.effect@6.0.so obj/effect60/*.o out/$P.common@6.0.so $SP/android.hidl.safe_union@1.0.so $SP/android.hidl.memory@1.0.so
ln_so $P@6.0-impl.so obj/impl/*.o out/$P@6.0.so out/$P@6.0-util.so out/$P.common@6.0.so out/$P.common@6.0-util.so out/$P.common-util.so $C/libfmq.so $SP/libhardware.so $C/libmedia_helper.so $SP/libbase.so
ln_so $P.effect@6.0-impl.so obj/effimpl/*.o out/$P.effect@6.0.so out/$P.common@6.0.so out/$P.common@6.0-util.so out/$P.common-util.so $C/libfmq.so $SP/libhidlmemory.so $SP/android.hidl.memory@1.0.so $SP/libbase.so stubs/libeffects.so
