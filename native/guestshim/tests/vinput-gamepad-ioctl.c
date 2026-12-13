/* Host-side check of the emulated generic gamepad's evdev answers (vinput.h). No guest, no sockets, no root:
 *   gcc -m64 -Wall -o /tmp/gamepad-ioctl tests/vinput-gamepad-ioctl.c && /tmp/gamepad-ioctl
 * sys3() and fail() are stubbed; only vinput_ioctl() and the path/socket helpers are exercised. */
#include <stdio.h>
#include <string.h>
static long sys3(long n, long a, long b, long c) { (void)n; (void)a; (void)b; (void)c; return -38; }
static int fail(int e) { return e; }
#include "../vinput.h"

#define IOC_READ 0x80000000u
#define EV_IOC(nr, len) (IOC_READ | ((unsigned)(len) << 16) | ('E' << 8) | (nr))
static int bad;
#define CHECK(c) do { if (!(c)) { printf("FAIL line %d: %s\n", __LINE__, #c); bad++; } } while (0)
static int has(const unsigned char *b, unsigned bit) { return (b[bit / 8] >> (bit % 8)) & 1; }
static int any(const unsigned char *b, unsigned len) { for (unsigned i = 0; i < len; i++) if (b[i]) return 1; return 0; }

int main(void) {
    unsigned char b[96]; unsigned short id[4]; int abs[6];
    /* identity */
    memset(b, 0, sizeof b); CHECK(vinput_ioctl(VI_GAMEPAD, EV_IOC(0x06, 80), b) > 0 && !strcmp((char *)b, "AEmulator Gamepad"));
    memset(b, 0, sizeof b); CHECK(vinput_ioctl(VI_GAMEPAD, EV_IOC(0x07, 80), b) > 0 && !strcmp((char *)b, "aemu/gamepad"));
    memset(b, 0, sizeof b); CHECK(vinput_ioctl(VI_GAMEPAD, EV_IOC(0x08, 80), b) > 0 && !strcmp((char *)b, "aemu-gamepad"));
    CHECK(vinput_ioctl(VI_GAMEPAD, EV_IOC(0x02, 8), id) == 0 && id[0] == 6 && id[2] == 6);
    /* keys and axes, no switch: EV_SYN + EV_KEY + EV_ABS */
    memset(b, 0, sizeof b); vinput_ioctl(VI_GAMEPAD, EV_IOC(0x20, 8), b);
    CHECK(has(b, 0) && has(b, 1) && has(b, 3) && !has(b, 5) && !has(b, 2));
    /* the buttons: BTN_A B X Y, the shoulders, triggers, Select Start Mode, thumb clicks; BTN_C (306) and BTN_Z (309) are not there */
    memset(b, 0, sizeof b); vinput_ioctl(VI_GAMEPAD, EV_IOC(0x21, 96), b);
    CHECK(has(b, 304) && has(b, 305) && has(b, 307) && has(b, 308));
    for (unsigned k = 310; k <= 318; k++) CHECK(has(b, k));
    CHECK(!has(b, 306) && !has(b, 309) && !has(b, 272) && !has(b, 330) && !has(b, 320) && !has(b, 30));
    /* the axes: left stick, right stick (Z, RZ), triggers, hat; no multi-touch, no pen axes */
    memset(b, 0, sizeof b); vinput_ioctl(VI_GAMEPAD, EV_IOC(0x23, 16), b);
    CHECK(has(b, 0) && has(b, 1) && has(b, 2) && has(b, 5) && has(b, 9) && has(b, 10) && has(b, 16) && has(b, 17));
    CHECK(!has(b, 3) && !has(b, 4) && !has(b, 24) && !has(b, 53) && !has(b, 57));
    /* nothing pressed at boot, no properties, no switches, no force feedback */
    memset(b, 0xff, sizeof b); vinput_ioctl(VI_GAMEPAD, EV_IOC(0x18, 8), b); CHECK(!any(b, 8));
    memset(b, 0xff, sizeof b); vinput_ioctl(VI_GAMEPAD, EV_IOC(0x09, 4), b); CHECK(!any(b, 4));
    memset(b, 0xff, sizeof b); vinput_ioctl(VI_GAMEPAD, EV_IOC(0x1b, 4), b); CHECK(!any(b, 4));
    memset(b, 0xff, sizeof b); vinput_ioctl(VI_GAMEPAD, EV_IOC(0x20 + 0x15, 4), b); CHECK(!any(b, 4));
    /* EVIOCGABS: value, min, max, fuzz, flat */
    memset(abs, 0x55, sizeof abs); CHECK(vinput_ioctl(VI_GAMEPAD, EV_IOC(0x40 + 0, 24), abs) == 0);
    CHECK(abs[0] == 0 && abs[1] == -32768 && abs[2] == 32767 && abs[3] == 16 && abs[4] == 1024 && abs[5] == 0);
    for (unsigned ax = 1; ax <= 5; ax += (ax == 2 ? 3 : 1)) {   /* Y, Z, RZ */
        memset(abs, 0, sizeof abs); CHECK(vinput_ioctl(VI_GAMEPAD, EV_IOC(0x40 + ax, 24), abs) == 0 && abs[1] == -32768 && abs[2] == 32767);
    }
    for (unsigned ax = 9; ax <= 10; ax++) {
        memset(abs, 0x55, sizeof abs); CHECK(vinput_ioctl(VI_GAMEPAD, EV_IOC(0x40 + ax, 24), abs) == 0 && abs[1] == 0 && abs[2] == 255 && abs[3] == 0 && abs[4] == 0);
    }
    for (unsigned ax = 16; ax <= 17; ax++) {
        memset(abs, 0, sizeof abs); CHECK(vinput_ioctl(VI_GAMEPAD, EV_IOC(0x40 + ax, 24), abs) == 0 && abs[1] == -1 && abs[2] == 1);
    }
    CHECK(vinput_ioctl(VI_GAMEPAD, EV_IOC(0x40 + 3, 24), abs) == -22);       /* RX is not declared */
    CHECK(vinput_ioctl(VI_GAMEPAD, EV_IOC(0x40 + 53, 24), abs) == -22);      /* nor multi-touch */
    CHECK(vinput_ioctl(VI_GAMEPAD, EV_IOC(0x40 + 0, 8), abs) == -22);        /* too small a buffer */
    {   /* a 3-word buffer (older headers): min and max still come back */
        memset(abs, 0, sizeof abs); CHECK(vinput_ioctl(VI_GAMEPAD, EV_IOC(0x40 + 0, 12), abs) == 0 && abs[1] == -32768 && abs[2] == 32767 && abs[3] == 0);
    }
    CHECK(vinput_ioctl(VI_GAMEPAD, 0x90 /* EVIOCGRAB */, b) == 0);
    /* paths and sockets */
    CHECK(!strcmp(vi_socket_of(VI_GAMEPAD_NODE), VI_GAMEPAD_SOCKET) && !strcmp(vi_socket_of_kind(VI_GAMEPAD), "/dev/aemu_gamepad"));
    CHECK(!strcmp(vi_socket_of(VI_SLIDER_NODE), VI_SLIDER_SOCKET) && !strcmp(vi_socket_of(VI_SPEN_NODE), VI_SPEN_SOCKET));
    CHECK(!strcmp(vi_socket_of(VI_PAD_NODE), VI_PAD_SOCKET) && !strcmp(vi_socket_of(VI_KBD_NODE), VI_KBD_SOCKET));
    CHECK(vi_socket_of("/dev/input/event0") == 0);
    CHECK(VI_GAMEPAD > VI_SLIDER && VI_GAMEPAD > VI_SPEN);                    /* vinput_fd() scans PAD..GAMEPAD */
    /* the other devices are unchanged */
    CHECK(vinput_ioctl(VI_SLIDER, EV_IOC(0x02, 8), id) == 0 && id[2] == 5);
    CHECK(vinput_ioctl(VI_SPEN, EV_IOC(0x02, 8), id) == 0 && id[2] == 4);
    CHECK(vinput_ioctl(VI_PAD, EV_IOC(0x02, 8), id) == 0 && id[2] == 2);
    CHECK(vinput_ioctl(VI_KBD, EV_IOC(0x02, 8), id) == 0 && id[2] == 3);
    memset(b, 0, sizeof b); vinput_ioctl(VI_KBD, EV_IOC(0x21, 96), b); CHECK(has(b, 30) && has(b, 248) && !has(b, 304));
    memset(b, 0, sizeof b); vinput_ioctl(VI_PAD, EV_IOC(0x21, 96), b); CHECK(has(b, 272) && has(b, 330) && !has(b, 304));
    memset(b, 0, sizeof b); vinput_ioctl(VI_SPEN, EV_IOC(0x21, 96), b); CHECK(has(b, 320) && has(b, 331) && !has(b, 304));
    memset(b, 0, sizeof b); vinput_ioctl(VI_SPEN, EV_IOC(0x23, 16), b); CHECK(has(b, 24) && !has(b, 16) && !has(b, 2));
    memset(b, 0, sizeof b); vinput_ioctl(VI_SLIDER, EV_IOC(0x1b, 8), b); CHECK(has(b, VI_SLIDER_SW_LID));
    puts(bad ? "FAILED" : "ok");
    return bad != 0;
}
