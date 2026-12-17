// SPDX-License-Identifier: GPL-2.0-or-later
//
// ★ PART OF A MODIFIED QEMU. This file was ADDED to the QEMU sources
// (linux-user) by the ISTRATII_TECH SENSES project and is compiled into
// qemu-arm, therefore it is distributed under the terms of the GNU General
// Public License version 2 or (at your option) any later version.
//
// Full licence text: see COPYING in the project root.
// Everything changed in QEMU is listed in NOTICE.
//
// Copyright (c) 2026 istratiitech <https://github.com/istratiitech>
// Changed: 2026-08-29 … 2026-12-03

/* guest_fb.c — ioctl кадрового буфера для гостя.
 *
 * Зачем. За гостевым /dev/graphics/fb0 у нас стоит обычный файл: гость и
 * приложение отображают его вместе, и путь до экрана телефона на этом уже
 * проверен (см. guest/fbpaint.c, GuestView.kt). Но обычный файл не отвечает на
 * ioctl — а gralloc.default и SurfaceFlinger первым делом спрашивают у драйвера
 * геометрию: FBIOGET_VSCREENINFO и FBIOGET_FSCREENINFO. Без ответов SF не
 * поднимается вовсе.
 *
 * Отвечаем сами: умолчание 480x800, **16 бит RGB565**. Настоящие числа задаёт
 * профиль прошивки — на её родном разрешении и формате её ресурсы встают без
 * сдвигов.
 *
 * ★★ Почему именно 565, а не 8888. gralloc.default в 2.3 объявляет формат
 * кадрового буфера ЖЁСТКО: `dev->device.format = HAL_PIXEL_FORMAT_RGB_565`,
 * что бы ни ответил драйвер (в 4.x это стало условным). Мы сначала отвечали
 * 32 бита — и получили в буфере загрузочный экран изготовителя, нарисованный ДВАЖДЫ
 * рядом и в половину высоты: гость писал по 2 байта на точку в наши 4. Ровно
 * та картинка, по которой формат и опознаётся.
 *
 * ★ Одна страница на весь экран, БЕЗ двойной буферизации: `yres_virtual =
 * yres`. Тогда gralloc.default не делает переключения страниц вовсе (fb_post
 * просто копирует кадр в отображённую область), и приложению не нужно знать,
 * какая половина буфера сейчас показывается. Ценой возможного разрыва картинки
 * — зато без рассинхрона, который иначе пришлось бы отлаживать на живом экране.
 *
 * ★★ Р-144: ДВЕ СТРАНИЦЫ — только по просьбе стенда, переменной GUEST_FB_FLIP.
 * Её стенд ставит, когда композитор гостя рисует программно ПРЯМО в fb0 и
 * кадр показывает вид гостя (путь «кадровый буфер», у 1.x: загрузчик EGL до
 * моста не доходит). Композитор 1.x просит `yres_virtual = 2·yres` и, получив
 * отказ, пишет «page flipping not supported» и рисует в запасной буфер, а на
 * каждом кадре копирует его в fb0 целиком (300 КБ при 320x480) — копия под
 * трансляцией и разрыв, если вид гостя читает посреди копии. С переменной:
 *   * FBIOGET/FBIOPUT_VSCREENINFO отвечают `yres_virtual = 2·yres`, yoffset —
 *     показываемая страница; smem_len — обе страницы (файл стенд и так заводит
 *     на два кадра, Vm.FB_BYTES);
 *   * FBIOPUT_VSCREENINFO и FBIOPAN_DISPLAY с yoffset 0 или yres переключают
 *     показываемую страницу (1.x листает именно FBIOPUT_VSCREENINFO с
 *     FB_ACTIVATE_VBL, gralloc 2.3+ — FBIOPAN_DISPLAY);
 *   * какая страница показана, транслятор пишет в файл листания стенда — путь
 *     в самой переменной (хозяйский, вне дерева гостя): 16 байт, четыре слова
 *     little-endian {знак FB_FLIP_MAGIC, страница, номер листания, страниц}.
 *     Номер листания растёт на каждое переключение — по нему вид гостя
 *     (GuestView.kt) берёт новый кадр без сверки отпечатка, из той половины,
 *     которую гость велел показать. Файл общий для всех процессов гостя:
 *     номер читается из него (pread) и пишется назад, а описатель на миг —
 *     открыл, прочёл, записал, закрыл: гость наших описателей не видит.
 * Без переменной (мост, 2.3+) всё как было: одна страница, `yres_virtual =
 * yres`, FBIOPAN_DISPLAY ничего не делает.
 *
 * ⚠️ Вертикальной развёртки нет: FB_ACTIVATE_VBL здесь не ждёт её, а
 * переключает сразу. Окно разрыва остаётся — вид гостя копирует показанную
 * страницу (доли миллисекунды), а композитор как раз начинает рисовать в неё
 * следующий кадр, — но оно на порядки уже копии целого кадра в одну страницу.
 *
 * ⚠️ Формат задаётся ЗДЕСЬ, и приложение обязано показывать буфер тем же
 * форматом (Bitmap.Config.RGB_565). Разойдётся — картинка сдвоится или цвета
 * перевернутся.
 */
#include "qemu/osdep.h"
#include <stdlib.h>
#include "qemu.h"
#include "user-internals.h"

#include <linux/fb.h>

#include "guest_fb.h"

/*
 * ⚠️ Своё определение: в linux/fb.h FBIO_WAITFORVSYNC объявлен через __u32, а
 * этого типа в нашем окружении нет — сборка падала на «expected expression
 * before __u32». Свой _IOW тоже не годится: макрос проверки типа в этом
 * окружении не разворачивается в константу. Пишем число, с выводом рядом.
 */
/* 0x40044620 = _IOC_WRITE<<30 | 4<<16 | 'F'<<8 | 0x20. */
#define GUEST_FBIO_WAITFORVSYNC 0x40044620u

/* Samsung s3c-fb private ioctls issued by playlogos1 (_IO('F', 201) and an 0x14-byte _IOW('F', 209)); only answered, never acted on. */
#define GUEST_S3CFB_OSD_START   0x000046c9u
#define GUEST_S3CFB_WIN_SIZE    0x401446d1u

/*
 * ★★ Samsung Android 1.5 (GT-I5700 / Spica, I5700XXIK7), SurfaceFlinger died with SIGSEGV (AEmulator Plus, 2026-12-17): zygote then
 * exits on purpose because its system_server is gone, and the app only says "zygote exited (code 137), cause not established".
 *
 * Symptom. logcat: "EGLDisplaySurface::mapFrameBuffer()::S3C_FB_VS_START fail", then "Process N terminated by signal (11)".
 *
 * Cause. Samsung's libui (EGLDisplaySurface::mapFrameBuffer) does not stop at the standard FBIO* calls. After them it issues, in this order,
 *   S3C_FB_VS_START      _IO('F', 103)            0x00004667   <- failed here (ENOTTY: fb0 is a regular file for the host)
 *   S3C_FB_SET_VSYNC_INT _IOW('G', 53, int)       0x40044735
 *   S3C_FB_OSD_SET_INFO  _IOW('F', 209, 20 bytes) 0x401446d1   (GUEST_S3CFB_WIN_SIZE, answered above)
 *   S3C_FB_OSD_START     _IO('F', 201)            0x000046c9   (answered above)
 * and returns the errno of the first one that fails. The EGLDisplaySurface constructor then skips the rest of its set-up: the window's
 * magic word (0x600913), width / height / stride / base and connect() are never filled in. libEGL does not look (it only calls incRef),
 * and the driver is handed a window that is not an egl_native_window_t. The open bridge (libagl.so) took it for an ANativeWindow and
 * called its null common.incRef.
 * The destructor sends S3C_FB_OSD_STOP _IO('F', 202) 0x000046ca.
 *
 * Fix. They are answered like the two above: nothing to start, stop or time on a screen that is a file, and the guest ignores the value.
 */
#define GUEST_S3CFB_VS_START        0x00004667u
#define GUEST_S3CFB_SET_VSYNC_INT   0x40044735u
#define GUEST_S3CFB_OSD_STOP        0x000046cau

/*
 * ★★ Android 1.0 / 1.1 recovery (AEmulator Plus, 2026-12-13): the Linux console ioctls of its minui.
 *
 * Symptom. The recovery of a 1.0 / 1.1 image ran (menu text in tmp/recovery.log, input FIFO open) and drew nothing:
 * fb0 stayed all zeros, its log said "active fb swap failed!" on every frame, and the process never held a descriptor
 * of fb0 at all (fd 3 was /dev/input, the first thing minui opens after the framebuffer).
 *
 * Cause. The minui of Android 1.0 / 1.1 starts gr_init() with open("/dev/tty0") + ioctl(KDSETMODE, KD_GRAPHICS), to take
 * the screen from the kernel's fbcon, and gives up silently (returns -1 before it ever opens fb0) when either fails.
 * Every later release treats a missing tty0 as fine (its comment: "post-Cupcake kernels don't have tty0"), which is why
 * the 1.5+ recoveries drew: the app deleted dev/tty0 for them. Deleting it was the wrong answer for the older minui, and
 * leaving a plain file there is no better, as a regular file answers ENOTTY to KDSETMODE.
 *
 * Fix. KDSETMODE / KDGETMODE on a descriptor of <tree>/dev/tty0 succeed (mode remembered, KD_TEXT at first). The app puts
 * an empty dev/tty0 into the recovery tree for API 1..2 only (RecoveryImage.needsTty0); nothing else opens it.
 */
#define GUEST_KDSETMODE         0x00004b3au
#define GUEST_KDGETMODE         0x00004b3bu

/*
 * ★★★ Раскладка ГОСТЯ, а не хозяина.
 *
 * В struct fb_fix_screeninfo поля smem_start и mmio_start объявлены как
 * `unsigned long`: у 32-битного гостя это 4 байта, у нашего 64-битного хозяина —
 * 8. Заполнив структуру хозяйской раскладкой, мы сдвигаем гостю ВСЁ, что идёт
 * после первого такого поля.
 *
 * Как это выглядело: gralloc.default читал smem_len = 0 и возвращал
 * `return -errno` — а errno там СТАРЫЙ, от последнего неудачного access() при
 * поиске HAL. Наружу выходило «couldn't open framebuffer HAL (No such file or
 * directory)», то есть жалоба на отсутствующий файл там, где файл открыт и
 * прочитан. Следом SurfaceFlinger падал по нулевому указателю на устройство.
 *
 * ⚠️ У fb_var_screeninfo все поля __u32, поэтому его раскладка совпадает и он
 * работал сразу — из-за этого расхождение и выглядело загадочным: половина
 * ioctl отвечала правильно.
 */
struct target_fb_fix_screeninfo {
    char id[16];
    uint32_t smem_start;
    uint32_t smem_len;
    uint32_t type;
    uint32_t type_aux;
    uint32_t visual;
    uint16_t xpanstep;
    uint16_t ypanstep;
    uint16_t ywrapstep;
    uint32_t line_length;
    uint32_t mmio_start;
    uint32_t mmio_len;
    uint32_t accel;
    uint16_t reserved[3];
};
/* 68 байт — ровно столько занимает эта структура у 32-битного ядра. */
QEMU_BUILD_BUG_ON(sizeof(struct target_fb_fix_screeninfo) != 68);

/*
 * Геометрия. Умолчание — 480x800, но один и тот же двоичный файл qemu
 * обслуживает любую прошивку, а экраны у них разные. Поэтому
 * числа берутся из окружения:
 *
 *   GUEST_FB_W, GUEST_FB_H     — точки; GUEST_FB_MM_W, GUEST_FB_MM_H — миллиметры.
 *
 * ⚠️ Приложение (Vm.FB_*) и сборщик дерева (размер файла dev/graphics/fb0)
 * обязаны знать ТЕ ЖЕ числа: буфер меньше, чем xres*yres*bpp/8, гость затрёт
 * за концом отображения.
 *
 * Разбор один раз: FBIOPAN_DISPLAY приходит на каждый кадр, и getenv на
 * каждый вызов был бы расточительством.
 */
#define FB_BPP    16

/*
 * ★★ Samsung 2.x boot logo (playlogos1): 32-bit pixels in a "16 bpp" fb0.
 *
 * Symptom. The Samsung boot animation showed the top half of the picture as
 * colour noise (every 4-byte pixel read as two 16-bit ones) and playlogos1 then
 * aborted inside libQmageDecoder/libc a few frames in.
 *
 * Cause. playlogos1 sizes everything from the bits_per_pixel that
 * FBIOGET_VSCREENINFO reports: the mmap of fb0, the malloc of the decode buffer
 * and the memcpy of every frame are all xres*yres*(bpp/8) (24 is treated like 32:
 * 4 bytes). libQmageDecoder, however, always writes 32-bit BGRA. Told "16 bpp"
 * (what SurfaceFlinger and gralloc.default need, see the note on 565 above) the
 * program allocates half of what the decoder writes: the heap is overrun (abort in
 * libc) and only the first half of the bytes of a frame reach fb0.
 *
 * Fix. That one program is told the truth about the pixels it will write: 32 bpp,
 * BGRA (B at bit 0, A at bit 24), line_length = 4 * xres. Every other process
 * keeps getting RGB565, so the real composer and gralloc are untouched. The app
 * shows fb0 as BGRA_8888 while the logo runs (GuestVm.logoFormat); the logo needs
 * 4 * xres * yres bytes of fb0, which the stand's file always has (two 16-bit
 * pages or more).
 *
 * The program is recognised by the file name of exec_path (the guest path was
 * mapped into the tree, the tail is the name the firmware ships). GUEST_FB_LOGO32=0
 * turns this off, GUEST_FB_LOGO32=1 forces it for every process (tests).
 */
#define FB_LOGO_PROGRAM "playlogos1"
static int fb_bpp_done, fb_bpp32;

static int fb_wide(void)
{
    if (!fb_bpp_done) {
        const char *e = getenv("GUEST_FB_LOGO32");
        const char *b = exec_path ? strrchr(exec_path, '/') : NULL;

        fb_bpp_done = 1;
        if (e && e[0] == '0') {
            fb_bpp32 = 0;
        } else if (e && e[0] == '1') {
            fb_bpp32 = 1;
        } else {
            fb_bpp32 = exec_path &&
                !strcmp(b ? b + 1 : exec_path, FB_LOGO_PROGRAM);
        }
    }
    return fb_bpp32;
}

/*
 * ★★ Honour FBIOPUT_VSCREENINFO (AEmulator Plus, 2026-12-13): the bit depth a client asks for is the bit depth it gets.
 *
 * Symptom. AOSP minui (stock recoveries from ICS on, TWRP, OrangeFox) asks for `bits_per_pixel = PIXEL_SIZE * 8`
 * (32) in FBIOPUT_VSCREENINFO and then derives everything from what the driver answers. This file used to answer
 * "16 bpp, line_length = width * 2" whatever was asked. minui divided that pitch by its own PIXEL_SIZE (4): its rows
 * landed `width/2` pixels apart, the second page started at yres * line_length (half of where the host reads it) and
 * the surface it mallocs and copies was half a screen, so the screen showed up as several cropped, interleaved
 * copies. The host app used to patch those instructions in the recovery binary (RecoveryImage.patchFramebuffer);
 * that was a pattern match on Thumb-2 code of a few known builds and it did nothing for any other.
 *
 * Fix. A real fbdev driver adjusts the request to what the panel can do and returns it from the next
 * FBIOGET_VSCREENINFO. The panel here can do RGB565 and 32-bit pixels, so a request for 32 (or 24, which has no
 * packed meaning here) bpp is accepted as 32 bpp with the channel layout that was asked for, and every later answer
 * (var, fix: line_length, smem_len) is consistent with it. Any other depth keeps the current format. Processes that
 * never ask for 32 bpp (SurfaceFlinger, gralloc, libagl: they echo what FBIOGET gave them) see no change at all.
 *
 * What was agreed is also published for the host app, because it has to read the same bytes the same way:
 * GUEST_FB_INFO=<host path> names a 16-byte little-endian file {FB_INFO_MAGIC, bits_per_pixel, format, line_length};
 * format is the host view's number (0 RGB565, 1 bytes R,G,B,A/X, 2 bytes B,G,R,A), see fb_format_of().
 */
#define FB_INFO_MAGIC 0x4e494246u      /* "FBIN" little-endian */
static int fb_req_bpp;                 /* 0 = nothing asked yet, else 16 or 32 */
static struct fb_bitfield fb_req_red, fb_req_green, fb_req_blue, fb_req_transp;
static const char *fb_info_path;
static int fb_info_done;
static int fb_geom_done;
static int fb_w = 480, fb_h = 800, fb_mm_w = 56, fb_mm_h = 94;

/*
 * ★ Р-144: листание страниц (см. шапку). fb_flip — путь файла листания из
 * GUEST_FB_FLIP (NULL — одна страница, как прежде); fb_pages — 1 или 2;
 * fb_page — показываемая страница по мнению ЭТОГО процесса (FBIOGET отвечает
 * ею; общий номер листания живёт в файле).
 */
#define FB_FLIP_MAGIC 0x50494c46u      /* «FLIP» little-endian */
static const char *fb_flip;
static int fb_pages = 1;
static int fb_legacy2;                /* GUEST_FB_PAGES=2: ответ прежней сборки для 1.x, см. fb_geom_init */
static int fb_page;

static int env_int(const char *name, int dflt)
{
    const char *s = getenv(name);
    if (!s || !*s) {
        return dflt;
    }
    int v = atoi(s);
    return v > 0 ? v : dflt;
}

static void fb_geom_init(void)
{
    if (fb_geom_done) {
        return;
    }
    fb_geom_done = 1;
    fb_w    = env_int("GUEST_FB_W", fb_w);
    fb_h    = env_int("GUEST_FB_H", fb_h);
    /* Физический размер: умолчание снято с экрана 4,3 дюйма при 217 точках на
     * дюйм — плотность тех лет. Если задан
     * только размер в точках, пересчитываем миллиметры по той же плотности,
     * иначе гость посчитал бы себе неверные dpi. */
    fb_mm_w = env_int("GUEST_FB_MM_W", fb_w * 254 / 2170);
    fb_mm_h = env_int("GUEST_FB_MM_H", fb_h * 254 / 2170);
    const char *info = getenv("GUEST_FB_INFO");
    if (info && info[0] == '/') {
        fb_info_path = info;
    }
    const char *flip = getenv("GUEST_FB_FLIP");
    if (flip && flip[0] == '/') {
        fb_flip = flip;
        fb_pages = 2;
    }
    /*
     * ★ GUEST_FB_PAGES=2 — ответ прежних переводчиков для Android 0.9 / 1.0 / 1.1.
     * libagl этих выпусков просит yres_virtual = 2·yres и, получив отказ, пишет
     * «page flipping not supported» и рисует в запасной буфер, который swapBuffers
     * никуда не копирует: fb0 остаётся нулевым. Прежняя сборка (tools/patch_qemu_fb_yres.py)
     * меняла ровно одно: yres_virtual = 2·yres в FBIOGET/FBIOPUT_VSCREENINFO. Всё
     * остальное оставалось её штатным ответом: smem_len — четыре страницы 16 bpp (файл
     * стенда, TreeFixer.makeFb), ypanstep 0, FBIOPAN_DISPLAY принимается без проверки и
     * ничего не делает (вид гостя показывает страницу, что изменилась последней). Так и
     * здесь; настоящее двухстраничное листание — только по GUEST_FB_FLIP (Р-144), и это
     * другое. Включается приложением только там, где стояла та сборка: образы до 1.0 и
     * Android 1.x универсального движка.
     */
    const char *pg = getenv("GUEST_FB_PAGES");
    if (pg && atoi(pg) == 2) {
        fb_legacy2 = 1;
    }
}

/*
 * ★ Р-144: показать страницу [page] — запомнить и записать в файл листания
 * {знак, страница, номер листания + 1, страниц}. Номер — из файла: гостевых
 * процессов, листающих один fb0, может быть несколько (перезапуск
 * композитора), и счёт обязан расти, а не начинаться с нуля. Сбой открытия
 * или записи — молча: вид гостя тогда покажет страницу 0 по отпечатку, как
 * при одной странице (хуже, но не черно).
 */
static void fb_show_page(int page)
{
    uint32_t w[4] = { 0, 0, 0, 0 };

    fb_page = page;
    if (!fb_flip) {
        return;
    }
    int f = open(fb_flip, O_RDWR | O_CLOEXEC);
    if (f < 0) {
        return;
    }
    if (pread(f, w, sizeof w, 0) != (ssize_t)sizeof w || w[0] != FB_FLIP_MAGIC) {
        w[2] = 0;                      /* файл свежий (нули от стенда) — счёт с нуля */
    }
    w[0] = FB_FLIP_MAGIC;
    w[1] = (uint32_t)page;
    w[2] += 1;
    w[3] = (uint32_t)fb_pages;
    if (pwrite(f, w, sizeof w, 0) != (ssize_t)sizeof w) {
        /* не записалось — вид гостя останется на отпечатке страницы 0 */
    }
    close(f);
}

/*
 * ★ Р-144: yoffset из гостевой fb_var_screeninfo (все поля __u32, раскладка
 * гостя совпадает с хозяйской: xres, yres, xres_virtual, yres_virtual,
 * xoffset, yoffset — шестое слово). Только 0 и yres — страницы; прочее
 * (у композитора таких нет) не трогает показ: -1.
 */
static int fb_page_of(abi_ulong arg)
{
    struct fb_var_screeninfo v;

    memcpy(&v, g2h_untagged(arg), sizeof v);
    if (v.yoffset == 0) {
        return 0;
    }
    if (fb_pages == 2 && v.yoffset == (uint32_t)fb_h) {
        return 1;
    }
    return -1;
}

#define FB_W      fb_w
#define FB_H      fb_h
#define FB_MM_W   fb_mm_w
#define FB_MM_H   fb_mm_h

/*
 * Какие описатели — наши. Узнаём по имени файла через /proc/self/fd и
 * запоминаем: FBIOPAN_DISPLAY может приходить на каждый кадр, и readlink на
 * каждый вызов был бы расточительством.
 */
#define FB_MAXFD 8
static int fb_yes[FB_MAXFD], fb_no[FB_MAXFD];

static int fd_in(const int *tbl, int fd)
{
    for (int i = 0; i < FB_MAXFD; i++) {
        if (tbl[i] == fd + 1) {
            return 1;
        }
    }
    return 0;
}

static void fd_add(int *tbl, int fd)
{
    for (int i = 0; i < FB_MAXFD; i++) {
        if (!tbl[i]) {
            tbl[i] = fd + 1;
            return;
        }
    }
}

/* Is [fd] the host file whose path ends in [tail]? yes/no are the per-kind caches (see FB_MAXFD). */
static int fd_names(int fd, const char *tail, int *yes, int *no)
{
    char link[64], target[PATH_MAX];

    if (fd < 0) {
        return 0;
    }
    if (fd_in(yes, fd)) {
        return 1;
    }
    if (fd_in(no, fd)) {
        return 0;
    }
    snprintf(link, sizeof link, "/proc/self/fd/%d", fd);
    ssize_t n = readlink(link, target, sizeof target - 1);
    if (n <= 0) {
        return 0;                      /* не запоминаем: описатель мог закрыться */
    }
    target[n] = 0;
    /*
     * ⚠️ Сравнение по ХВОСТУ пути: слева стоит корень прошивки, а он у
     * приложения на телефоне и на обычном Linux разный.
     */
    size_t tlen = strlen(target), len = strlen(tail);
    int ours = tlen >= len && !strcmp(target + tlen - len, tail);
    fd_add(ours ? yes : no, fd);
    return ours;
}

static int tty_yes[FB_MAXFD], tty_no[FB_MAXFD];
static int tty_mode;                   /* KD_TEXT (0) until the guest says KD_GRAPHICS (1) */

static int is_fb_fd(int fd)
{
    return fd_names(fd, "dev/graphics/fb0", fb_yes, fb_no);
}

static int is_tty_fd(int fd)
{
    return fd_names(fd, "dev/tty0", tty_yes, tty_no);
}

void guest_fb_forget(int fd)
{
    for (int i = 0; i < FB_MAXFD; i++) {
        if (fb_yes[i] == fd + 1) {
            fb_yes[i] = 0;
        }
        if (fb_no[i] == fd + 1) {
            fb_no[i] = 0;
        }
        if (tty_yes[i] == fd + 1) {
            tty_yes[i] = 0;
        }
        if (tty_no[i] == fd + 1) {
            tty_no[i] = 0;
        }
    }
}

/* Bits per pixel the client talks about now: what it asked for, else the process default (playlogos1 32, rest 16). */
static int fb_depth(void)
{
    return fb_req_bpp ? fb_req_bpp : (fb_wide() ? 32 : FB_BPP);
}

/*
 * Host view number of a 32-bit layout. The channel offsets in fb_var_screeninfo are the client's own claim and
 * mean different things to different clients (minui's BGRA_8888 asks red.offset = 8, a kernel driver says 16), but
 * the first byte in memory is what the host view needs: red at offset 0 or 24 (R,G,B,A / R,G,B,X) -> 1, red at 8
 * or 16 (B,G,R,A) -> 2. No channel lengths at all (a client that only sets the depth) -> 1, the common case.
 */
static int fb_format_of(int bpp)
{
    if (bpp != 32) {
        return 0;
    }
    if (!fb_req_red.length) {
        return 1;
    }
    return (fb_req_red.offset == 8 || fb_req_red.offset == 16) ? 2 : 1;
}

static void fb_publish_format(void)
{
    uint32_t w[4];

    fb_geom_init();
    if (!fb_info_path) {
        return;
    }
    int bpp = fb_depth();
    w[0] = FB_INFO_MAGIC;
    w[1] = (uint32_t)bpp;
    w[2] = (uint32_t)fb_format_of(bpp);
    w[3] = (uint32_t)(FB_W * (bpp / 8));
    int f = open(fb_info_path, O_WRONLY | O_CREAT | O_CLOEXEC, 0644);
    if (f < 0) {
        return;                        /* the host app then keeps its own guess, as before */
    }
    if (pwrite(f, w, sizeof w, 0) != (ssize_t)sizeof w) {
        /* not written: same */
    }
    close(f);
}

/*
 * A client's FBIOPUT_VSCREENINFO: take the depth (and, for 32 bpp, the layout) it asks for, see the note above, and
 * tell the host app the first time and whenever it changes.
 */
static void fb_take_request(abi_ulong arg)
{
    struct fb_var_screeninfo q;
    int bpp, before = fb_depth(), fmt_before = fb_format_of(fb_depth());

    memcpy(&q, g2h_untagged(arg), sizeof q);
    if (q.bits_per_pixel == 16) {
        bpp = 16;
    } else if (q.bits_per_pixel == 32 || q.bits_per_pixel == 24) {
        bpp = 32;
    } else {
        return;                        /* 8 bpp, 1 bpp, garbage: not something the panel does */
    }
    fb_req_bpp = bpp;
    if (bpp == 32) {
        fb_req_red = q.red;
        fb_req_green = q.green;
        fb_req_blue = q.blue;
        fb_req_transp = q.transp;
    }
    if (!fb_info_done || before != bpp || fmt_before != fb_format_of(bpp)) {
        fb_info_done = 1;
        fb_publish_format();
    }
}

static void fill_var(struct fb_var_screeninfo *v)
{
    fb_geom_init();
    memset(v, 0, sizeof *v);
    v->xres = FB_W;
    v->yres = FB_H;
    v->xres_virtual = FB_W;
    /* Одна страница — без двойной буферизации; две — только по GUEST_FB_FLIP (Р-144, см. шапку). */
    v->yres_virtual = FB_H * (fb_legacy2 ? 2 : fb_pages);
    v->yoffset = (uint32_t)(fb_page * FB_H);
    if (fb_req_bpp == 32) {
        /* a client asked for 32 bpp (minui and its kin): give it back the layout it described */
        v->bits_per_pixel = 32;
        if (fb_req_red.length) {
            v->red = fb_req_red; v->green = fb_req_green;
            v->blue = fb_req_blue; v->transp = fb_req_transp;
        } else {                       /* depth only, no layout: bytes R,G,B,A */
            v->red.offset = 0; v->red.length = 8;
            v->green.offset = 8; v->green.length = 8;
            v->blue.offset = 16; v->blue.length = 8;
            v->transp.offset = 24; v->transp.length = 8;
        }
    } else if (!fb_req_bpp && fb_wide()) {
        /* playlogos1 (see FB_LOGO_PROGRAM): BGRA_8888, what libQmageDecoder writes. */
        v->bits_per_pixel = 32;
        v->red.offset = 16; v->red.length = 8;
        v->green.offset = 8; v->green.length = 8;
        v->blue.offset = 0; v->blue.length = 8;
        v->transp.offset = 24; v->transp.length = 8;
    } else {
        v->bits_per_pixel = FB_BPP;
        /* RGB565: синий в младших битах, красный в старших — как на живом экране. */
        v->red.offset = 11; v->red.length = 5;
        v->green.offset = 5; v->green.length = 6;
        v->blue.offset = 0; v->blue.length = 5;
        v->transp.offset = 0; v->transp.length = 0;
    }
    v->activate = FB_ACTIVATE_NOW;
    v->width = FB_MM_W;
    v->height = FB_MM_H;
    v->vmode = FB_VMODE_NONINTERLACED;
    /*
     * ★★★ Тайминги задают ЧАСТОТУ РАЗВЁРТКИ, а по ней SurfaceFlinger решает,
     * как часто складывать кадр. Считает он так (HWComposer 4.4):
     *   Гц = 1e12 / (полная_высота * полная_ширина * pixclock_пс)
     * Полная высота 8+960+8+8 = 984, полная ширина 8+540+8+8 = 564.
     *
     * ★★★★★ УМОЛЧАНИЕ 60 Гц. Это ровно то число, которое видит человек.
     *
     * ⚠️ Здесь дважды стоял неверный вывод, и оба раза он звучал убедительно.
     *
     * Заход 1 (старый конвейер): 60 Гц дали ТРИ кадра в секунду → «гость не
     * вывозит композицию». Неверно: тот стенд платил за кадр 29 кругов
     * ожидания в мосте и терял две трети готовых кадров на показе.
     *
     * Заход 2 (после починок моста, телефон с ядром 4.9): 43 Гц дали 40,1 и 45,9
     * кадр/с, 60 Гц — 37,6 и 46,2 → «разницы нет, упираемся в поток гостя
     * (86-92 % ядра)». Тоже неверно, и по двум причинам сразу: числа снимались
     * листанием вручную, вразнобой, а сама система в тот момент КРУГОМ
     * ПОДНИМАЛА ПАДАЮЩИЙ mediaserver (патч 0039) — вот откуда взялись
     * «86-92 % ядра» у гостя.
     *
     * Заход 3 (повторяемая мерка `cmd scroll:15`, mediaserver жив):
     *
     *     частота   кадр/с   процессор     лаунчер   кадры окна моста
     *      43 Гц     42,4    1,2 ядра        49 %    218 из 240 в 20-30 мс
     *      60 Гц     60,0    3,4 ядра        96 %    ВСЕ 240 быстрее 20 мс
     *     120 Гц    113,5    3,7 ядра       105 %    232 из 240 быстрее 20 мс
     *
     * Совпадение 42,4 с 43 не случайно: программная развёртка SurfaceFlinger
     * (VSyncThread у HWComposer, настоящего hwcomposer у нас нет) выдаёт такт
     * ровно этой частоты, и быстрее назначенного гость рисовать не станет,
     * сколько бы у него ни было запаса. Мы сами назначили себе 43 кадра.
     *
     * Умолчание 120 Гц: переход с 60 на 120 стоит почти ничего (3,4 → 3,7
     * ядра из восьми), а плавность растёт вдвое — подтверждено и мерками, и
     * глазами на живом телефоне. Показания моста сходятся с меркой: окна во
     * время листания дают 112, 117, 118, 91, 93 кадр/с.
     *
     * ⚠️ ЧТО ЗДЕСЬ СЧИТАЕТСЯ. И мерка, и «ЭКРАН … кадр/с» — это кадры ПОКАЗА,
     * то есть композиции SurfaceFlinger. Сколько раз перерисовался сам
     * лаунчер, они не говорят. Что 120 действительно плавнее, а не просто
     * чаще пересобирает то же самое, проверено глазами.
     *
     * ⚠️ На медленном хозяине частоту стоит понизить: `cmd hz:N` (GUEST_FB_HZ),
     * действует со следующего подъёма стека. На том телефоне умолчание 120 НЕ
     * проверялось.
     */
    /*
     * ★ Частоту можно задать снаружи: GUEST_FB_HZ=<герцы>. Так проверка «а если
     * быстрее» не требует пересборки трансляции — при прежнем устройстве
     * каждый заход стоил сборки и загрузки, и поэтому проверялся один раз.
     * Умолчание — 120 Гц (см. разбор выше).
     */
    {
        int hz = 0;
        const char *e = getenv("GUEST_FB_HZ");
        if (e) hz = atoi(e);
        if (hz < 10 || hz > 120) hz = 120;
        /*
         * ⚠️ Гц = 1e12 / (полная_высота * полная_ширина * pixclock_пс).
         * В шапке выше стояло 1e15 — опечатка, и она стоила захода: с ней
         * частота выходит в тысячу раз ниже (0,04 Гц), SurfaceFlinger считает
         * экран почти неподвижным, и кадров становится вдвое меньше. Сверка:
         * 554976 точек * 41667 пс = 23,1 мс = 43,2 Гц.
         */
        unsigned long total = (unsigned long)(FB_H + 24) * (unsigned long)(FB_W + 24);
        v->pixclock = (unsigned)(1000000000000ULL / (total * (unsigned long)hz));
    }
    v->left_margin = 8;
    v->right_margin = 8;
    v->upper_margin = 8;
    v->lower_margin = 8;
    v->hsync_len = 8;
    v->vsync_len = 8;
}

static void fill_fix(struct target_fb_fix_screeninfo *f)
{
    fb_geom_init();
    memset(f, 0, sizeof *f);
    snprintf(f->id, sizeof f->id, "guestfb");
    f->smem_start = 0;                 /* физического адреса у нас нет */
    int bytes = fb_depth() / 8;        /* playlogos1 and clients that asked for 32 bpp: 4, see fb_take_request */
    /*
     * GUEST_FB_PAGES=2 maps four screens of 16 bpp (as the former builds did). A client that negotiated 32 bpp
     * (fb_take_request) gets the same number of BYTES, i.e. two screens, which is what yres_virtual = 2 * yres
     * promises and what the stand's fb0 file holds; playlogos1's own 32 bpp answer is unchanged.
     */
    if (fb_legacy2) {
        f->smem_len = FB_W * FB_H * (fb_req_bpp == 32 ? 8 : bytes * 4);
    } else {
        f->smem_len = FB_W * FB_H * bytes * fb_pages;
    }
    f->ypanstep = fb_pages > 1 ? 1 : 0;   /* Р-144: листать можно только при двух страницах */
    f->type = FB_TYPE_PACKED_PIXELS;
    f->visual = FB_VISUAL_TRUECOLOR;
    f->line_length = FB_W * bytes;
    f->accel = FB_ACCEL_NONE;
}

int guest_fb_ioctl(int fd, unsigned long req, abi_ulong arg, abi_long *ret)
{
    if (req == GUEST_KDSETMODE || req == GUEST_KDGETMODE) {
        if (!is_tty_fd(fd)) {
            return 0;                  /* не наш описатель */
        }
        *ret = 0;
        if (req == GUEST_KDSETMODE) {
            tty_mode = (int)arg;       /* the mode is the argument itself, not a pointer */
        } else if (arg) {
            int mode = tty_mode;
            memcpy(g2h_untagged(arg), &mode, sizeof mode);
        }
        return 1;
    }
    switch (req) {
    case FBIOGET_VSCREENINFO:
    case FBIOPUT_VSCREENINFO:
    case FBIOGET_FSCREENINFO:
    case FBIOPAN_DISPLAY:
    case GUEST_FBIO_WAITFORVSYNC:
    case FBIOBLANK:
    case GUEST_S3CFB_OSD_START:
    case GUEST_S3CFB_WIN_SIZE:
    case GUEST_S3CFB_VS_START:
    case GUEST_S3CFB_SET_VSYNC_INT:
    case GUEST_S3CFB_OSD_STOP:
        break;
    default:
        return 0;                      /* не наш запрос */
    }
    if (!is_fb_fd(fd)) {
        return 0;                      /* не наш описатель */
    }

    *ret = 0;
    switch (req) {
    case FBIOGET_VSCREENINFO: {
        struct fb_var_screeninfo v;
        fill_var(&v);
        memcpy(g2h_untagged(arg), &v, sizeof v);
        return 1;
    }
    case FBIOGET_FSCREENINFO: {
        struct target_fb_fix_screeninfo f;
        fill_fix(&f);
        memcpy(g2h_untagged(arg), &f, sizeof f);
        return 1;
    }
    case FBIOPUT_VSCREENINFO: {
        /*
         * Гость сообщает, чего хочет. Мы ничего не меняем, но обязаны вернуть
         * ему ту геометрию, которая ДЕЙСТВИТЕЛЬНО есть: gralloc.default читает
         * структуру обратно и по ней считает line_length и смещение страницы.
         * Промолчать нельзя — он поверит своим числам и уедет за буфер.
         *
         * ★ Р-144: при двух страницах yoffset просьбы — страница к показу
         * (композитор 1.x листает именно этим вызовом, FB_ACTIVATE_VBL).
         */
        fb_geom_init();
        fb_take_request(arg);
        if (fb_pages == 2) {
            int page = fb_page_of(arg);
            if (page >= 0) {
                fb_show_page(page);
            }
        }
        struct fb_var_screeninfo v;
        fill_var(&v);
        memcpy(g2h_untagged(arg), &v, sizeof v);
        return 1;
    }
    case FBIOPAN_DISPLAY:
        /* Одна страница — переключать нечего. ★ Р-144: две — показать yoffset. */
        fb_geom_init();
        if (fb_pages == 2) {
            int page = fb_page_of(arg);
            if (page < 0) {
                errno = EINVAL;        /* соглашение шима: *ret = -1 и errno хозяина (патч 0006) */
                *ret = -1;
                return 1;
            }
            fb_show_page(page);
        }
        return 1;
    case GUEST_FBIO_WAITFORVSYNC:
        /*
         * Ждать нечего: настоящей развёртки нет. Возвращаемся сразу — гость
         * сам ограничит частоту, а мы не хотим спать в его потоке.
         */
        return 1;
    case FBIOBLANK:
        return 1;
    case GUEST_S3CFB_OSD_START:
    case GUEST_S3CFB_WIN_SIZE:
    case GUEST_S3CFB_VS_START:
    case GUEST_S3CFB_SET_VSYNC_INT:
    case GUEST_S3CFB_OSD_STOP:
        /* Samsung s3c-fb private calls of playlogos1 and of libui's EGLDisplaySurface (1.5); nothing to start, stop or size. */
        return 1;
    }
    return 0;
}
