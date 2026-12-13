/* AEmulator Plus. GPL-3.0; see LICENSE.
 * MediaTek /dev/devmap, as far as libmtk_drvb.so reads it (MT6589 firmware). The library does open() +
 * ioctl(0x80046401, &word): word in = register index, word out = value. It then signs its own answer to
 * sec_drv_base_check(), so DRVB passes with the stock libraries and nothing patched.
 *   index 0x14: chip code; the library wants bits 8..15 to be 0x64 or 0x65
 *   index 3:    (v & 0x388) in {0x80, 0x88}; bit 0x1000 skips the /dev/mtk_disp register checks */
#ifndef MTKDRVB_H
#define MTKDRVB_H

#define MTKDRVB_IOC_READ 0x80046401u
#define MTKDRVB_SLOTS 16

static volatile int g_drvb_fd[MTKDRVB_SLOTS];   /* fd + 1; 0 = free */

static int drvb_slot(int fd) {
    for (int i = 0; i < MTKDRVB_SLOTS; i++) if (g_drvb_fd[i] == fd + 1) return i;
    return -1;
}

/* -4096: not ours; otherwise an fd or -errno */
static long drvb_open(const char *path) {
    static const char dev[] = "/dev/devmap";
    if (!path) return -4096;
    for (unsigned i = 0; i < sizeof dev; i++) if (path[i] != dev[i]) return -4096;
    long fd = sys3(SYS_open, (long)"/dev/null", 2 /* O_RDWR */, 0);
    if (fd < 0) return fd;
    for (int i = 0; i < MTKDRVB_SLOTS; i++)
        if (__sync_bool_compare_and_swap(&g_drvb_fd[i], 0, (int)fd + 1)) return fd;
    sys3(SYS_close, fd, 0, 0);
    return -24; /* EMFILE */
}

static void drvb_closed(int fd) {
    int i = drvb_slot(fd);
    if (i >= 0) g_drvb_fd[i] = 0;
}

static long drvb_ioctl(int fd, unsigned req, void *arg) {
    if (req != MTKDRVB_IOC_READ || drvb_slot(fd) < 0) return -4096;
    if (!arg) return -14; /* EFAULT */
    unsigned *w = (unsigned *)arg;
    if (*w == 0x14) *w = 0x6589;
    else if (*w == 3) *w = 0x1080;
    else return -22; /* EINVAL: a register nobody has been seen to read */
    return 0;
}
#endif
