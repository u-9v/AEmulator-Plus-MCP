#!/bin/sh
# gralloc.default.so for the Android container of an Ubuntu Touch image (see gralloc_ut.c): zig cc, thumb-linux-musleabi, as native/hwc1fb.
#   sh build-zig.sh [output]     (default: ../../app/src/main/assets/engines/ubuntutouch/gralloc.default.so)
set -eu
ZIG=${ZIG:-python3 -m ziglang}
HERE=$(dirname "$0")
OUT=${1:-$HERE/../../app/src/main/assets/engines/ubuntutouch/gralloc.default.so}
mkdir -p "$(dirname "$OUT")"
STUB=$(mktemp -d); trap 'rm -rf "$STUB"' EXIT
cat > "$STUB/libc.c" <<'EOT'
void *calloc(unsigned long n, unsigned long s) { (void)n; (void)s; return 0; }
void free(void *p) { (void)p; }
char *getenv(const char *n) { (void)n; return 0; }
int open(const char *p, int f, ...) { (void)p; (void)f; return -1; }
int close(int fd) { (void)fd; return 0; }
int unlink(const char *p) { (void)p; return 0; }
int ftruncate(int fd, long n) { (void)fd; (void)n; return 0; }
void *mmap(void *a, unsigned long n, int p, int f, int fd, long o) { (void)a; (void)n; (void)p; (void)f; (void)fd; (void)o; return 0; }
int munmap(void *a, unsigned long n) { (void)a; (void)n; return 0; }
int getpid(void) { return 0; }
EOT
T="--target=thumb-linux-musleabi -mcpu=cortex_a8 -mfloat-abi=softfp -fPIC -shared -nostdlib -ffreestanding -fno-builtin"
$ZIG cc $T -Os -Wl,-soname,libc.so -o "$STUB/libc.so" "$STUB/libc.c"
$ZIG cc $T -Os -fvisibility=hidden -fno-stack-protector -fno-exceptions -fno-unwind-tables -fno-asynchronous-unwind-tables \
  -Wl,-z,norelro -Wl,--build-id=none -Wl,--hash-style=sysv -Wl,--no-undefined -Wl,-s -Wl,-soname,gralloc.default.so \
  -DHAL_MODULE_INFO_SYM=HMI -o "$OUT" "$HERE/gralloc_ut.c" "$STUB/libc.so"
if command -v readelf >/dev/null 2>&1; then
  BAD=$(readelf --dyn-syms "$OUT" | awk '$7 == "UND" && $8 != "" {print $8}' | grep -v -x -E 'calloc|free|getenv|open|close|unlink|ftruncate|mmap|munmap|getpid' || true)
  [ -z "$BAD" ] || { echo "error: $OUT imports $BAD" >&2; exit 1; }
fi
ls -l "$OUT"
