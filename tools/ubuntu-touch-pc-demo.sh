#!/bin/sh
# Added for AEmulator Plus, 2026-12-19. GPL-3.0.
# Ubuntu Touch's first stage on a PC: the real armhf rootfs, run by qemu-arm, drawing through the GL bridge into a framebuffer file.
# The same chain as GuestVm.doUbuntuTouch (see docs/ubuntu-touch.md), with the phone's side stood in for: host.c on Mesa's llvmpipe,
# fb0 as a file. Writes $WORK/fb.png.
#   sh tools/ubuntu-touch-pc-demo.sh ubports-<hash>_tar.xz [workdir]
# needs: qemu-user, gcc, libegl-dev libgles-dev libegl-mesa0 libgl1-mesa-dri, python3 with ziglang (pip install ziglang)
set -eu
TAR=$1; WORK=${2:-/tmp/ut-demo}; W=${WIDTH:-360}; H=${HEIGHT:-640}
HERE=$(cd "$(dirname "$0")/.." && pwd); G=$HERE/native/glbridge
SOCK=$WORK/gl.sock; ROOT=$WORK/rootfs; FB=$WORK/fb.raw
mkdir -p "$WORK"
if [ ! -d "$ROOT/usr" ]; then
python3 - "$TAR" "$ROOT" <<'PY'
import os, sys, shutil, tarfile
tar, root = sys.argv[1], sys.argv[2]
os.makedirs(root, exist_ok=True)
tf = tarfile.open(tar, "r:*")
for m in tf:
    if not m.name.startswith("system/") or m.name == "system/": continue      # the system partition becomes the root
    p = os.path.join(root, m.name[len("system/"):])
    os.makedirs(os.path.dirname(p), exist_ok=True)
    if m.isdir():
        os.makedirs(p, exist_ok=True)
    elif m.issym():
        t = m.linkname
        if t.startswith("/"):   # absolute -> relative inside the tree (GuestVm does this with UbuntuTouch.relinkAbsoluteSymlinks)
            t = os.path.relpath(os.path.join(root, t[1:]), os.path.dirname(p))
        if os.path.lexists(p): os.remove(p)
        os.symlink(t, p)
    elif m.islnk():
        src = os.path.join(root, m.linkname[len("system/"):])
        if os.path.lexists(p): os.remove(p)
        if os.path.exists(src): shutil.copy2(src, p)
    elif m.isfile():
        with tf.extractfile(m) as i, open(p, "wb") as o: shutil.copyfileobj(i, o)
        os.chmod(p, m.mode & 0o7777)
PY
fi
# the bridge, guest side (armhf glibc) and host side (this PC), with a socket path that exists here
KH=$WORK/khr; mkdir -p "$KH"; for d in EGL GLES GLES2 GLES3 KHR; do [ -d /usr/include/$d ] && ln -sfn /usr/include/$d "$KH/$d"; done
mkdir -p "$ROOT/opt/aemu-castgl" "$ROOT/opt/aemu-ut" "$ROOT/tmp"
python3 -m ziglang cc -target arm-linux-gnueabihf.2.19 -shared -fPIC -O2 -s -fvisibility=hidden -fno-stack-protector -D_GNU_SOURCE -U_FORTIFY_SOURCE \
  -Wno-unused-function "-DAEMU_GL_SOCKET=\"$SOCK\"" -I "$KH" -I "$G" -Wl,-z,lazy -Wl,-soname,libEGL.so -o "$ROOT/opt/aemu-castgl/libEGL.so" "$G/castgl.c" -lpthread -ldl
for n in libEGL.so.1 libGLESv2.so libGLESv2.so.2 libGLESv1_CM.so.1; do ln -sf libEGL.so "$ROOT/opt/aemu-castgl/$n"; done
( cd "$G/tests/desktop" && gcc -O1 -g -D_GNU_SOURCE "-DAEMU_GL_SOCKET=\"$SOCK\"" -I. -I.. -I../.. -w -include hostshim.h -o "$WORK/hostmain" hostmain.c -lEGL -lGLESv2 -lpthread )
cat > "$ROOT/opt/aemu-ut/session.qml" <<'QML'
import QtQuick 2.4
import Ubuntu.Components 1.3
MainView {
    width: units.gu(40); height: units.gu(71)
    theme.name: "Ubuntu.Components.Themes.SuruDark"
    Page {
        header: PageHeader { title: "Ubuntu Touch" }
        Column {
            anchors { top: parent.top; topMargin: units.gu(8); left: parent.left; right: parent.right; margins: units.gu(2) }
            spacing: units.gu(2)
            Label { text: "Running on AEmulator"; textSize: Label.Large }
            Button { text: "Button"; color: UbuntuColors.orange }
            Switch { checked: true }
            Slider { width: parent.width; value: 0.4 }
        }
    }
}
QML
rm -f "$SOCK" "$FB"; head -c $((W*H*4)) /dev/zero > "$FB"
LIBGL_ALWAYS_SOFTWARE=1 "$WORK/hostmain" "$SOCK" > "$WORK/host.log" 2>&1 < /dev/null & HOST=$!
trap 'kill $HOST 2>/dev/null || true' EXIT
for i in $(seq 1 25); do [ -S "$SOCK" ] && break; sleep 0.2; done
M=/usr/lib/arm-linux-gnueabihf
QEMU_SET_ENV="QT_QPA_PLATFORM=eglfs,QT_QPA_EGLFS_INTEGRATION=none,QT_QPA_EGLFS_FB=$FB,QT_QPA_EGLFS_WIDTH=$W,QT_QPA_EGLFS_HEIGHT=$H,QT_QPA_EGLFS_PHYSICAL_WIDTH=57,QT_QPA_EGLFS_PHYSICAL_HEIGHT=102,QT_QPA_EGLFS_DEPTH=32,QT_QPA_EGLFS_DISABLE_INPUT=1,AEMU_CAST_FB=$FB,AEMU_CAST_FB_SIZE=${W}x$H,LD_LIBRARY_PATH=/opt/aemu-castgl:$M:/lib/arm-linux-gnueabihf,QT_PLUGIN_PATH=$M/qt5/plugins,QML2_IMPORT_PATH=$M/qt5/qml,HOME=/tmp,XDG_RUNTIME_DIR=/tmp" \
  timeout 60 qemu-arm -L "$ROOT" "$ROOT$M/qt5/bin/qmlscene" /opt/aemu-ut/session.qml > "$WORK/session.log" 2>&1 &
Q=$!
# the session runs until killed: stop it once the frame is in the file
for i in $(seq 1 50); do sleep 1; python3 -c "import sys; d=open('$FB','rb').read(); sys.exit(0 if sum(1 for b in d[::997] if b) > 50 else 1)" && break; done
sleep 2; kill $Q 2>/dev/null || true
python3 - "$FB" "$WORK/fb.png" "$W" "$H" <<'PY'
import sys, zlib, struct
fb, out, w, h = sys.argv[1], sys.argv[2], int(sys.argv[3]), int(sys.argv[4])
d = open(fb, "rb").read()
rows = b"".join(b"\0" + bytes(sum(([d[i + 2], d[i + 1], d[i]] for i in range(y * w * 4, (y + 1) * w * 4, 4)), [])) for y in range(h))
def ch(t, b): c = struct.pack(">I", len(b)) + t + b; return c + struct.pack(">I", zlib.crc32(t + b) & 0xffffffff)
open(out, "wb").write(b"\x89PNG\r\n\x1a\n" + ch(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0)) + ch(b"IDAT", zlib.compress(rows)) + ch(b"IEND", b""))
print("frame:", out, "non-zero bytes:", sum(1 for b in d if b), "of", len(d))
PY
