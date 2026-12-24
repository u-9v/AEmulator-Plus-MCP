#!/bin/sh
# Added for AEmulator Plus, 2026-12-19. GPL-3.0.
# Ubuntu Touch's second stage on a PC: the real Unity8 (with its Mir server) of an armhf image, run by qemu-arm on Mir's android platform,
# drawing through the GL bridge into a framebuffer file. The same chain as GuestVm.doUbuntuTouch's second stage (docs/ubuntu-touch.md).
#   sh tools/ubuntu-touch-unity8-pc-demo.sh ubports-<hash>_tar.xz device-<hash>_tar.xz [workdir] [seconds]
# needs what ubuntu-touch-pc-demo.sh needs, plus e2fsprogs (debugfs). Writes $WORK/unity8.png.
set -eu
RTAR=$1; DTAR=$2; WORK=${3:-/tmp/ut-demo}; SECS=${4:-100}; X=${WIDTH:-540}; Y=${HEIGHT:-960}
HERE=$(cd "$(dirname "$0")/.." && pwd); R=$WORK/rootfs; M=/usr/lib/arm-linux-gnueabihf
# 1. the rootfs, the GL bridge and the host renderer (the first stage's script does that; its own session is stopped at once)
if [ ! -x "$WORK/hostmain" ] || [ ! -d "$R/usr" ]; then sh "$HERE/tools/ubuntu-touch-pc-demo.sh" "$RTAR" "$WORK" >/dev/null 2>&1 || true; fi
# 2. the Android container: its image is in the device tarball
if [ ! -f "$R/android/system/lib/libhardware.so" ]; then
  python3 - "$DTAR" "$R" <<'PY'
import sys, tarfile, shutil, os
tar, root = sys.argv[1], sys.argv[2]
want = "system/var/lib/lxc/android/system.img"
with tarfile.open(tar, "r:*") as tf:
    for m in tf:
        if m.name == want:
            dst = os.path.join(root, "var/lib/lxc/android"); os.makedirs(dst, exist_ok=True)
            with tf.extractfile(m) as i, open(os.path.join(dst, "system.img"), "wb") as o: shutil.copyfileobj(i, o)
            break
    else: sys.exit("no " + want + " in " + tar)
PY
  mkdir -p "$R/android/system"; debugfs -R "rdump / $R/android/system" "$R/var/lib/lxc/android/system.img" >/dev/null 2>&1
fi
# 3. the display HALs: the board's own are moved aside, the project's hwcomposer and the gralloc of native/ubuntutouch take their place
H=$R/android/system/lib/hw; mkdir -p "$R/android/system/lib/hw.disabled"
for f in hwcomposer gralloc copybit memtrack camera lights; do mv "$H"/$f.*.so "$R/android/system/lib/hw.disabled/" 2>/dev/null || true; done
cp "$HERE/app/src/main/assets/engines/ubuntutouch/hwcomposer.default.so" "$H/hwcomposer.default.so"   # with the hotplug Mir needs for touch
sh "$HERE/native/ubuntutouch/build-zig.sh" "$H/gralloc.default.so" >/dev/null
# 4. no sensor service: Qt's Ubuntu sensors plugin would block the shell
mkdir -p "$WORK/disabled"; mv "$R$M/qt5/plugins/sensors/libqtubuntu_sensors_plugins.so" "$WORK/disabled/" 2>/dev/null || true
# 5. Unity8's QML through a relative link (UNITY_SOURCE_DIR), runtime folders
mkdir -p "$R/opt/aemu-ut/u8src" "$R/var/run/dbus" "$R/var/lib/AccountsService/users" "$R/run/user/0" "$R/tmp"
ln -sfn ../../../usr/share/unity8 "$R/opt/aemu-ut/u8src/qml"
# 6. run
pkill hostmain 2>/dev/null || true; pkill qemu-arm 2>/dev/null || true; sleep 1
SOCK=$WORK/gl.sock; FB=$WORK/fb.raw; rm -f "$SOCK" /tmp/ut-bus /tmp/ut-sysbus; head -c $((X*Y*4)) /dev/zero > "$FB"
LIBGL_ALWAYS_SOFTWARE=1 "$WORK/hostmain" "$SOCK" > "$WORK/host.log" 2>&1 < /dev/null & HOST=$!
trap 'kill $HOST 2>/dev/null || true; pkill qemu-arm 2>/dev/null || true' EXIT
for i in $(seq 1 25); do [ -S "$SOCK" ] && break; sleep 0.2; done
BASE="LD_LIBRARY_PATH=/opt/aemu-castgl:$M:/lib/arm-linux-gnueabihf:$M/qt5/plugins/platforms,QT_PLUGIN_PATH=$M/qt5/plugins,QML2_IMPORT_PATH=$M/qt5/qml:/usr/share/unity8/qml,HOME=/tmp,XDG_RUNTIME_DIR=/tmp"
BUS="DBUS_SESSION_BUS_ADDRESS=unix:path=/tmp/ut-bus,DBUS_SYSTEM_BUS_ADDRESS=unix:path=/tmp/ut-sysbus"
T=$((SECS + 30))
svc() { name=$1; env=$2; shift 2; QEMU_SET_ENV="$env" timeout -s KILL $T qemu-arm -L "$R" "$R$1" "${@:-}" > "$WORK/$name.log" 2>&1 < /dev/null & }
QEMU_SET_ENV="$BASE" timeout -s KILL $T qemu-arm -L "$R" "$R/usr/bin/dbus-daemon" --system --address=unix:path=/tmp/ut-sysbus --nofork --nopidfile > "$WORK/sysbus.log" 2>&1 < /dev/null &
QEMU_SET_ENV="$BASE" timeout -s KILL $T qemu-arm -L "$R" "$R/usr/bin/dbus-daemon" --session --address=unix:path=/tmp/ut-bus --nofork --nopidfile > "$WORK/sessionbus.log" 2>&1 < /dev/null &
sleep 3
QEMU_SET_ENV="$BASE,$BUS" timeout -s KILL $T qemu-arm -L "$R" "$R/usr/lib/accountsservice/accounts-daemon" > "$WORK/accounts.log" 2>&1 < /dev/null &
sleep 4
MIRD=/usr/lib/arm-linux-gnueabihf/mir/server-platform
GFXLIB=$(cd "$R$MIRD" && ls graphics-android.so.* | head -1); INLIB=$(cd "$R$MIRD" && ls input-evdev.so.* | head -1)
U8="QT_QPA_PLATFORM=mirserver,MIR_SERVER_PLATFORM_GRAPHICS_LIB=$MIRD/$GFXLIB,MIR_SERVER_PLATFORM_INPUT_LIB=$MIRD/$INLIB,HYBRIS_ANDROID_SDK_VERSION=22,AEMU_FB_SIZE=${X}x$Y,UNITY_SOURCE_DIR=/opt/aemu-ut/u8src,UNITY_BINARY_DIR=/opt/aemu-ut/u8src,QT_QPA_EGLFS_WIDTH=$X,QT_QPA_EGLFS_HEIGHT=$Y,AEMU_CAST_FB=$FB,AEMU_CAST_FB_SIZE=${X}x$Y"
QEMU_SET_ENV="$BASE,$BUS,$U8" timeout -s KILL $SECS qemu-arm -L "$R" "$R/usr/bin/unity8" --mode=full-shell > "$WORK/unity8.log" 2>&1 < /dev/null &
sleep "$SECS"
python3 - "$FB" "$WORK/unity8.png" "$X" "$Y" <<'PY'
import sys, zlib, struct
fb, out, w, h = sys.argv[1], sys.argv[2], int(sys.argv[3]), int(sys.argv[4])
d = open(fb, "rb").read()
rows = b"".join(b"\0" + bytes(sum(([d[i + 2], d[i + 1], d[i]] for i in range(y * w * 4, (y + 1) * w * 4, 4)), [])) for y in range(h))
def ch(t, b): c = struct.pack(">I", len(b)) + t + b; return c + struct.pack(">I", zlib.crc32(t + b) & 0xffffffff)
open(out, "wb").write(b"\x89PNG\r\n\x1a\n" + ch(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0)) + ch(b"IDAT", zlib.compress(rows)) + ch(b"IEND", b""))
print("frame:", out, "non-zero bytes:", sum(1 for b in d[::5] if b) * 5, "of", len(d))
PY
