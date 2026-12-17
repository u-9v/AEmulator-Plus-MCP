# Rebuilding libqemu_aemuplus_{arm,x86}.so with zig (recipe used 2026-12-13)

Host: x86_64 Linux, `pip install ziglang meson ninja` (zig 0.17.1 = clang 22.1.8, the same clang as the shipped binaries).
Target: aarch64-linux-musl, static, non-PIE.

1. Sources: QEMU 8.2.4 + `patches/0001..0114` (`patch -p1`) + `src/*` copied into `linux-user/`
   + `src-target/i386/target_proc.h`.
2. Static deps for aarch64-linux-musl (zig cc wrappers `aarch64-cc/-ar/-ranlib`, prefix P):
   zlib 1.3.1 (`./configure --static`), libffi 3.4.6, pcre2 10.42 (`--host=aarch64-linux-musl --disable-shared`),
   glib 2.80.0 + gvdb 0854af0 (meson cross file; `--default-library=static -Dnls=disabled -Dlibmount=disabled
   -Dselinux=disabled -Dxattr=false -Dlibelf=disabled -Dtests=false -Dintrospection=disabled -Dsysprof=disabled`).
3. QEMU configure (PKG_CONFIG_LIBDIR=P/lib/pkgconfig):
   `../configure --cross-prefix=aarch64- --cc=aarch64-cc --cxx=aarch64-c++ --host-cc=gcc --cpu=aarch64 --static
    --disable-pie --target-list=arm-linux-user,i386-linux-user --disable-system --disable-tools --disable-docs
    --disable-werror --disable-plugins --disable-guest-agent --disable-fdt --disable-slirp --disable-libnfs
    --extra-cflags="-O2 -UNDEBUG" --extra-ldflags="-Wl,-z,max-page-size=16384 -Wl,-z,stack-size=0x1000000"`
   (no -Ttext-segment: zig's linker rejects it and already links static non-PIE at 0x1000000.)
4. Gotchas: the aarch64-cc wrapper must link QEMU's thin `.fa` archives through a sibling `.a` symlink; tests/fp/meson.build
   needs `subdir_done()` when the berkeley-softfloat subproject is unavailable; zig defines NDEBUG (`-UNDEBUG`).
5. `ninja qemu-arm qemu-i386`, then relink each with `-Wl,--strip-all` (zig objcopy cannot strip) and name the results
   libqemu_aemuplus_arm.so / libqemu_aemuplus_x86.so.
