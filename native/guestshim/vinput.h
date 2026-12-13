/* Emulator-owned evdev touchpad and keyboard for the "mouse and keyboard" input method, the emulated S-Pen digitizer
 * ("sec_e-pen", input method "S-Pen" in VM settings; see SPenProtocol in the app) and the Xperia Play slider switch
 * ("AEmulator Slider", input method "Xperia Play" in the settings of an R800 VM; see XperiaPlayProtocol in the app) and the
 * generic gamepad ("AEmulator Gamepad", input method "Gamepad"; see GamepadProtocol in the app).
 * Same technique as trackball.h: the guest's EventHub finds an empty node in /dev/input (made by the app), open()
 * returns a socket to the app and the EVIOC* questions are answered here, so no guest binary or file is patched.
 * Self-contained: needs only sys3() and fail() from the including shim. Used by the ARM shim (aemushim.c) and the x86-32 shim
 * (aemushim_x86.c); the two differ in how a socket is made (own system calls on ARM, socketcall on i386). */
#ifndef VINPUT_H
#define VINPUT_H

#define VI_PAD_NODE "/dev/input/aemu-touchpad"
#define VI_PAD_SOCKET "/dev/aemu_touchpad"
#define VI_KBD_NODE "/dev/input/aemu-keyboard"
#define VI_KBD_SOCKET "/dev/aemu_keyboard"
#define VI_SPEN_NODE "/dev/input/aemu-spen"
#define VI_SPEN_SOCKET "/dev/aemu_spen"
#define VI_SLIDER_NODE "/dev/input/aemu-slider"
#define VI_SLIDER_SOCKET "/dev/aemu_slider"
#define VI_GAMEPAD_NODE "/dev/input/aemu-gamepad"
#define VI_GAMEPAD_SOCKET "/dev/aemu_gamepad"
#define VI_NONE 0
#define VI_PAD 1
#define VI_KBD 2
#define VI_SPEN 3
#define VI_SLIDER 4
#define VI_GAMEPAD 5
#define VI_PAD_MAX 4095
/* The pen digitizer: single-touch "Wacom" protocol. Keep in step with SPenProtocol (VirtualInput.kt). */
#define VI_SPEN_XY_MAX 16383
#define VI_SPEN_PRESSURE_MAX 4095
#define VI_SPEN_DISTANCE_MAX 255
#define VI_SPEN_TILT_MAX 63
/* The slider: a switch-only device (EV_SW, SW_LID = 0). The guest reads SW_LID = 1 as "lid shut" and 0 as "lid open"; a
 * slider phone reports its slider that way (the Xperia Play's framework-res sets config_bypass_keyguard_if_slider_open and
 * config_lidNavigationAccessibility for it). A VM always boots with the slider shut: EVIOCGSW (the state the guest reads
 * before any event) says so, and the app sends the real state as the first event of every connection. Keep in step with
 * XperiaPlayProtocol (VirtualInput.kt). */
#define VI_SLIDER_SW_LID 0
/* The gamepad: an external controller with the layout of Android's Generic.kl. Keep in step with GamepadProtocol
 * (VirtualInput.kt) and the runner's gamepad_ioctl(). Buttons BTN_A/B/X/Y (304 305 307 308), BTN_TL/TR/TL2/TR2 (310..313),
 * BTN_SELECT/START/MODE (314 315 316), BTN_THUMBL/THUMBR (317 318); axes ABS_X/Y (left stick), ABS_Z/RZ (right stick),
 * ABS_GAS/BRAKE (triggers), ABS_HAT0X/HAT0Y (D-pad). */
#define VI_GP_STICK_MIN (-32768)
#define VI_GP_STICK_MAX 32767
#define VI_GP_STICK_FUZZ 16
#define VI_GP_STICK_FLAT 1024
#define VI_GP_TRIGGER_MAX 255

struct vi_sockaddr { unsigned short family; char path[108]; };

static int vi_equal(const char *a, const char *b) {
    if (!a) return 0;
    while (*a && *a == *b) { a++; b++; }
    return *a == *b;
}

#if defined(__i386__)
/* i386 reaches sockets through socketcall(2): the call number and a pointer to the argument words. */
static long vi_socketcall(long call, unsigned long *args) { return sys3(102 /* socketcall */, call, (long)args, 0); }
static long vi_socket(long type) { unsigned long a[3] = { 1 /* AF_UNIX */, (unsigned long)type, 0 }; return vi_socketcall(1, a); }
static long vi_connect(long fd, const void *addr, unsigned long len) {
    unsigned long a[3] = { (unsigned long)fd, (unsigned long)addr, len };
    return vi_socketcall(3, a);
}
static long vi_getpeername(long fd, void *addr, unsigned *len) {
    unsigned long a[3] = { (unsigned long)fd, (unsigned long)addr, (unsigned long)len };
    return vi_socketcall(7, a);
}
#else
static long vi_socket(long type) { return sys3(281 /* socket */, 1 /* AF_UNIX */, type, 0); }
static long vi_connect(long fd, const void *addr, unsigned long len) { return sys3(283 /* connect */, fd, (long)addr, (long)len); }
static long vi_getpeername(long fd, void *addr, unsigned *len) { return sys3(287 /* getpeername */, fd, (long)addr, (long)len); }
#endif

static const char *vi_socket_of(const char *path) {
    if (vi_equal(path, VI_PAD_NODE)) return VI_PAD_SOCKET;
    if (vi_equal(path, VI_KBD_NODE)) return VI_KBD_SOCKET;
    if (vi_equal(path, VI_SPEN_NODE)) return VI_SPEN_SOCKET;
    if (vi_equal(path, VI_SLIDER_NODE)) return VI_SLIDER_SOCKET;
    if (vi_equal(path, VI_GAMEPAD_NODE)) return VI_GAMEPAD_SOCKET;
    return 0;
}

static const char *vi_socket_of_kind(int kind) {
    return kind == VI_PAD ? VI_PAD_SOCKET : kind == VI_KBD ? VI_KBD_SOCKET : kind == VI_SPEN ? VI_SPEN_SOCKET
         : kind == VI_GAMEPAD ? VI_GAMEPAD_SOCKET : VI_SLIDER_SOCKET;
}

/* Raw result; -4096 means the path is not one of ours. */
static long vinput_open(const char *path, int flags) {
    const char *sock = vi_socket_of(path);
    if (!sock) return -4096;
    if (flags & 0100 /* O_CREAT */) return -22;
    struct vi_sockaddr addr;
    for (unsigned i = 0; i < sizeof(addr); i++) ((unsigned char *)&addr)[i] = 0;
    addr.family = 1;
    for (unsigned i = 0; sock[i]; i++) addr.path[i] = sock[i];
    long fd = vi_socket(1 | (flags & 02000000));
    if (fd < 0) return fd;
    // the whole sun_path capacity is passed: QEMU rewrites the guest-root pathname in place
    long r = vi_connect(fd, &addr, sizeof(addr));
    if (r >= 0 && (flags & 04000)) r = sys3(55 /* fcntl */, fd, 4 /* F_SETFL */, 04000);
    if (r < 0) { sys3(6, fd, 0, 0); return r; }
    return fd;
}

/* Which of our devices a descriptor is (by its peer, so dup/fork keep working), VI_NONE otherwise. */
static int vinput_fd(int fd) {
    struct vi_sockaddr addr;
    for (unsigned i = 0; i < sizeof(addr); i++) ((unsigned char *)&addr)[i] = 0;
    unsigned len = sizeof(addr);
    if (vi_getpeername(fd, &addr, &len) < 0 || addr.family != 1) return VI_NONE;
    unsigned n = 0;
    while (n < sizeof(addr.path) && addr.path[n]) n++;
    for (int kind = VI_PAD; kind <= VI_GAMEPAD; kind++) {
        const char *suffix = vi_socket_of_kind(kind);
        unsigned sl = 0;
        while (suffix[sl]) sl++;
        if (n < sl) continue;
        unsigned i = 0;
        while (i < sl && addr.path[n - sl + i] == suffix[i]) i++;
        if (i == sl) return kind;
    }
    return VI_NONE;
}

static void vi_bit(unsigned char *buf, unsigned len, unsigned bit) {
    if (bit / 8 < len) buf[bit / 8] |= 1u << (bit % 8);
}

static int vinput_ioctl(int kind, unsigned req, void *arg) {
    unsigned nr = req & 255, len = (req >> 16) & 0x3fff;
    unsigned char *b = arg;
    if (nr == 0x90 /* EVIOCGRAB */ || nr == 0xa0 /* EVIOCSCLOCKID */ || nr == 0x03 /* EVIOCSREP */) return 0;
    if (!b) return fail(-14 /* EFAULT */);
    if (!(req & 0x80000000u)) return fail(-25 /* ENOTTY */);
    if (nr == 1 /* EVIOCGVERSION */ && len == 4) { *(unsigned *)b = 0x10001; return 0; }
    if (nr == 2 /* EVIOCGID */ && len == 8) {
        unsigned short *id = arg;
        id[0] = 6 /* BUS_VIRTUAL */; id[1] = 0; id[2] = (unsigned short)(kind == VI_PAD ? 2 : kind == VI_KBD ? 3 : kind == VI_SPEN ? 4 : kind == VI_SLIDER ? 5 : 6); id[3] = 1;
        return 0;
    }
    if (nr >= 6 && nr <= 8) { /* name, physical path, unique ID */
        /* The pen carries the name Samsung's input stack looks for (isSpenDevice / hover handling), so a TouchWiz or One UI
         * firmware treats it as its own S-Pen; AOSP ignores the name and goes by the BTN_TOOL_PEN tool type. */
        const char *s = kind == VI_PAD ? (nr == 6 ? "AEmulator Touchpad" : nr == 7 ? "aemu/touchpad" : "aemu-touchpad")
                      : kind == VI_SPEN ? (nr == 6 ? "sec_e-pen" : nr == 7 ? "sec_e-pen/input1" : "aemu-spen")
                      : kind == VI_SLIDER ? (nr == 6 ? "AEmulator Slider" : nr == 7 ? "aemu/slider" : "aemu-slider")
                      : kind == VI_GAMEPAD ? (nr == 6 ? "AEmulator Gamepad" : nr == 7 ? "aemu/gamepad" : "aemu-gamepad")
                                        : (nr == 6 ? "AEmulator Keyboard" : nr == 7 ? "aemu/keyboard" : "aemu-keyboard");
        unsigned i = 0;
        if (!len) return 0;
        while (i + 1 < len && s[i]) { b[i] = s[i]; i++; }
        b[i++] = 0;
        return (int)i;
    }
    if (nr == 9 /* properties */ || nr == 0x18 /* key state */ || nr == 0x19 || nr == 0x1a || nr == 0x1b ||
        (nr >= 0x20 && nr <= 0x3f)) {
        for (unsigned i = 0; i < len; i++) b[i] = 0;
        if (nr == 9 && kind == VI_PAD) vi_bit(b, len, 0 /* INPUT_PROP_POINTER */);
        if (nr == 9 && kind == VI_SPEN) vi_bit(b, len, 1 /* INPUT_PROP_DIRECT: the pen draws on the screen itself */);
        if (nr == 0x1b && kind == VI_SLIDER) vi_bit(b, len, VI_SLIDER_SW_LID);   /* EVIOCGSW: shut until the app says otherwise */
        if (nr == 0x20 && kind == VI_SLIDER) { vi_bit(b, len, 0 /* EV_SYN */); vi_bit(b, len, 5 /* EV_SW */); }   /* a switch, no keys */
        else if (nr == 0x20) { /* EV bits */
            vi_bit(b, len, 0 /* EV_SYN */); vi_bit(b, len, 1 /* EV_KEY */);
            if (kind != VI_KBD) vi_bit(b, len, 3 /* EV_ABS */);
        }
        if (nr == 0x20 + 5 /* SW bits */ && kind == VI_SLIDER) vi_bit(b, len, VI_SLIDER_SW_LID);
        if (nr == 0x21 && kind != VI_SLIDER) { /* KEY bits */
            if (kind == VI_KBD) { for (unsigned k = 1; k < 249; k++) vi_bit(b, len, k); }
            else if (kind == VI_GAMEPAD) {
                vi_bit(b, len, 304); vi_bit(b, len, 305); vi_bit(b, len, 307); vi_bit(b, len, 308);      /* BTN_A B X Y */
                for (unsigned k = 310; k <= 318; k++) vi_bit(b, len, k);   /* TL TR TL2 TR2 SELECT START MODE THUMBL THUMBR */
            }
            else if (kind == VI_SPEN) { vi_bit(b, len, 320 /* BTN_TOOL_PEN */); vi_bit(b, len, 330 /* BTN_TOUCH */); vi_bit(b, len, 331 /* BTN_STYLUS */); }
            else { vi_bit(b, len, 272 /* BTN_LEFT */); vi_bit(b, len, 273 /* BTN_RIGHT */); vi_bit(b, len, 330 /* BTN_TOUCH */); }
        }
        if (nr == 0x23 && kind == VI_PAD) { /* ABS bits: protocol A multi-touch */
            vi_bit(b, len, 48); vi_bit(b, len, 53); vi_bit(b, len, 54); vi_bit(b, len, 57); vi_bit(b, len, 58);
        }
        if (nr == 0x23 && kind == VI_GAMEPAD) { /* ABS bits: X, Y, Z, RZ, GAS, BRAKE, HAT0X, HAT0Y */
            vi_bit(b, len, 0); vi_bit(b, len, 1); vi_bit(b, len, 2); vi_bit(b, len, 5);
            vi_bit(b, len, 9); vi_bit(b, len, 10); vi_bit(b, len, 16); vi_bit(b, len, 17);
        }
        if (nr == 0x23 && kind == VI_SPEN) { /* ABS bits: X, Y, PRESSURE, DISTANCE, TILT_X, TILT_Y */
            vi_bit(b, len, 0); vi_bit(b, len, 1); vi_bit(b, len, 24); vi_bit(b, len, 25); vi_bit(b, len, 26); vi_bit(b, len, 27);
        }
        return (int)len;
    }
    if (nr >= 0x40 && nr < 0x80 && kind == VI_SPEN) { /* EVIOCGABS(axis) of the pen */
        int *a = arg;
        unsigned axis = nr - 0x40, words = len / 4;
        for (unsigned i = 0; i < words && i < 6; i++) a[i] = 0;
        if (words < 3) return fail(-22 /* EINVAL */);
        if (axis == 0 || axis == 1) a[2] = VI_SPEN_XY_MAX;
        else if (axis == 24) a[2] = VI_SPEN_PRESSURE_MAX;
        else if (axis == 25) a[2] = VI_SPEN_DISTANCE_MAX;
        else if (axis == 26 || axis == 27) { a[1] = -VI_SPEN_TILT_MAX; a[2] = VI_SPEN_TILT_MAX; }
        else return fail(-22 /* EINVAL */);
        return 0;
    }
    if (nr >= 0x40 && nr < 0x80 && kind == VI_GAMEPAD) { /* EVIOCGABS(axis) of the pad: value, min, max, fuzz, flat[, resolution] */
        int *a = arg;
        unsigned axis = nr - 0x40, words = len / 4;
        for (unsigned i = 0; i < words && i < 6; i++) a[i] = 0;
        if (words < 3) return fail(-22 /* EINVAL */);
        if (axis == 0 || axis == 1 || axis == 2 || axis == 5) {   /* sticks */
            a[1] = VI_GP_STICK_MIN; a[2] = VI_GP_STICK_MAX;
            if (words > 3) a[3] = VI_GP_STICK_FUZZ;
            if (words > 4) a[4] = VI_GP_STICK_FLAT;
        }
        else if (axis == 9 || axis == 10) a[2] = VI_GP_TRIGGER_MAX;   /* triggers */
        else if (axis == 16 || axis == 17) { a[1] = -1; a[2] = 1; }   /* hat */
        else return fail(-22 /* EINVAL */);
        return 0;
    }
    if (nr >= 0x40 && nr < 0x80 && kind == VI_PAD) { /* EVIOCGABS(axis): value, min, max, fuzz, flat[, resolution] */
        int *a = arg;
        unsigned axis = nr - 0x40, words = len / 4;
        for (unsigned i = 0; i < words && i < 6; i++) a[i] = 0;
        if (words < 3) return fail(-22 /* EINVAL */);
        if (axis == 53 || axis == 54) a[2] = VI_PAD_MAX;
        else if (axis == 48 || axis == 58) a[2] = 255;
        else if (axis == 57) a[2] = 31;
        else return fail(-22 /* EINVAL */);
        return 0;
    }
    return fail(-25 /* ENOTTY */);
}
#endif
