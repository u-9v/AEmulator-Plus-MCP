#!/bin/sh
# Builds libqemu_a32jit.so: QEMU 8.2.7 arm-linux-user (static-pie, AArch64) with a32jit as its CPU core.
# Needs: gcc-aarch64-linux-gnu libc6-dev-arm64-cross pkg-config flex bison curl python3, pip install meson ninja
# usage: ./build.sh [workdir]
set -e
HERE=$(cd "$(dirname "$0")" && pwd); W=${1:-$HERE/_work}; P=$W/prefix; mkdir -p "$W" "$P"; cd "$W"
get() { [ -f "$2" ] || curl -fsSL -o "$2" "$1"; tar xzf "$2"; }
get https://codeload.github.com/qemu/qemu/tar.gz/refs/tags/v8.2.7 qemu.tgz
get https://codeload.github.com/GNOME/glib/tar.gz/refs/tags/2.80.0 glib.tgz
get https://github.com/PCRE2Project/pcre2/releases/download/pcre2-10.42/pcre2-10.42.tar.gz pcre2.tgz
get https://github.com/madler/zlib/releases/download/v1.3.1/zlib-1.3.1.tar.gz zlib.tgz
(cd zlib-1.3.1 && CHOST=aarch64-linux-gnu CC=aarch64-linux-gnu-gcc CFLAGS="-O2 -fPIE" ./configure --static --prefix="$P" && make -j4 install)
(cd pcre2-10.42 && ./configure --host=aarch64-linux-gnu --prefix="$P" --disable-shared --with-pic CFLAGS=-O2 && make -j4 install)
cat > cross.ini <<X
[binaries]
c = 'aarch64-linux-gnu-gcc'
cpp = 'aarch64-linux-gnu-g++'
ar = 'aarch64-linux-gnu-ar'
strip = 'aarch64-linux-gnu-strip'
pkg-config = 'pkg-config'
[properties]
pkg_config_libdir = '$P/lib/pkgconfig'
needs_exe_wrapper = true
[host_machine]
system = 'linux'
cpu_family = 'aarch64'
cpu = 'aarch64'
endian = 'little'
X
cd glib-2.80.0
# only glib, gthread and gmodule are needed; drop the rest and its downloads
sed -i "s/^subdir('gobject')$//; s/^subdir('gio')$//; s/^subdir('girepository')$//; s/^subdir('fuzzing')$//; s/^subdir('tests')$//; /gvdb/ s/^/#/; s/^libffi_dep = dependency.*/libffi_dep = dependency('', required : false)/" meson.build
rm -rf _b
meson setup _b --cross-file ../cross.ini --prefix="$P" --libdir=lib --default-library=static --buildtype=release -Dnls=disabled \
  -Dlibmount=disabled -Dselinux=disabled -Dxattr=false -Dlibelf=disabled -Dtests=false -Dglib_debug=disabled
meson install -C _b
cd ../qemu-8.2.7
patch -p1 -N < "$HERE/qemu-8.2.7-a32jit.patch"
patch -p1 -N < "$HERE/qemu-8.2.7-proc-stat-threads.patch"
mkdir -p linux-user/arm/a32jit
cp "$HERE"/jit/a32jit.c "$HERE"/jit/a32jit.h "$HERE"/jit/a64.h "$HERE"/jit/*.inc linux-user/arm/a32jit/
printf '#!/bin/sh\nPKG_CONFIG_LIBDIR=%s/lib/pkgconfig exec pkg-config --static "$@"\n' "$P" > ../aarch64-pkg-config
chmod +x ../aarch64-pkg-config
rm -rf build; mkdir build; cd build
PKG_CONFIG="$W/aarch64-pkg-config" ../configure --cross-prefix=aarch64-linux-gnu- --host-cc=gcc --static --enable-pie \
  --target-list=arm-linux-user --disable-system --disable-tools --disable-docs --disable-werror --disable-plugins \
  --disable-guest-agent --disable-fdt --disable-slirp --disable-capstone --disable-libnfs --disable-attr --extra-ldflags="-Wl,-z,max-page-size=65536"
ninja qemu-arm
aarch64-linux-gnu-strip -o "$HERE/../../app/src/main/jniLibs/arm64-v8a/libqemu_a32jit.so" qemu-arm
echo "built libqemu_a32jit.so"
