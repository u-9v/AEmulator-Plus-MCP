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
// Changed: 2026-08-29 … 2026-10-11

// guest_input.c — поддельный сенсорный экран гостя: /dev/input/event0.
//
// ★ Форк glue_input.c из более ранней нашей работы, где ввод уже
// отработан на этом же телефоне. Отличий ровно три, и все — от того, что здесь
// гость 2.3 и 32-битный, а шим живёт ВНУТРИ qemu, а не в гостевом процессе:
//
//   1. запись `struct input_event` у 32-битного гостя — 16 БАЙТ (две 32-битные
//      половины времени, u16 тип, u16 код, s32 значение), а не 24;
//   2. протокол мультитача — «A» (пакет пальца завершается SYN_MT_REPORT), а не
//      «B» (слоты). ABS_MT_SLOT в 2.3 не знает НИКТО: слоты появились в ядре
//      2.6.38 и в Android 4.0. Объявив слот, мы получили бы устройство, все
//      события которого InputReader молча выбрасывает;
//   3. ioctl приходит с ГОСТЕВЫМ адресом (abi_ulong), его надо переводить.
//
// Устройство. У гостя в /dev/input лежит пустой файл event0 — он нужен только
// затем, чтобы EventHub нашёл устройство при обходе каталога (scan_dir). Само
// открытие перехватываем здесь: гостю отдаётся конец пары сокетов, а второй
// конец кормит поток-переносчик, читающий сокет приложения (путь в GUEST_INPUT).
// Всё, что приложение туда напишет, гость читает как поток событий с экрана.
//
// ★ Сеансы и переносчики — guest_input_pump.h (Р-119): переносчик живёт, пока жив
// гостевой конец пары (закрытие любым путём, а не только close), и сразу после
// подключения шлёт приложению приветствие со знаком сеанса — приложение различает
// клиентов по сеансу, а не по процессу.
//
// ⚠️ Пара сокетов нужна именно ради ГРАНИЦ записей, и здесь это важнее, чем у
// донора: EventHub 2.3 читает по ОДНОМУ событию за раз (`read(fd, &iev,
// sizeof(iev))`). Отдай мы гостю прямое соединение с приложением — любое
// дробление потока привело бы к чтению неполного события, а «лишние» байты
// EventHub выбрасывает вместе с жалобой «could not get event (wrong size)».
// Поток сдвинулся бы на несколько байт НАВСЕГДА. Переносчик копит байты и
// отдаёт гостю только целые события.
//
// ⚠️ BTN_TOUCH в наборе возможностей объявлен, но НЕ ШЛЁТСЯ. В 2.3
// MultiTouchInputMapper::process разбирает только EV_ABS и EV_SYN, а EV_KEY на
// том же устройстве достаётся KeyboardInputMapper — и BTN_TOUCH (код 0x14a) ни
// в одном .kl прошивки не описан, так что каждое касание превращалось бы в
// пару «неизвестных клавиш».
//
// ★ Клавиши идут ТЕМ ЖЕ устройством: коды из раскладки прошивки (BACK 158,
// HOME 172, MENU 139, SEARCH 217, громкость 114/115, питание 116). Устройство
// от этого становится в глазах EventHub ещё и клавиатурой — это нормально и
// так устроены настоящие телефоны. ⚠️ Букв в наборе НЕТ намеренно: EventHub
// проверяет наличие скан-кода клавиши «Q» и, найдя его, объявляет устройство
// АЛФАВИТНОЙ клавиатурой — а тогда framework считает, что у телефона есть
// физическая клавиатура, и не показывает экранную.

#include "qemu/osdep.h"
#include "qemu.h"
#include "user-internals.h"
#include "qemu/path.h"

#include <pthread.h>
#include <poll.h>
#include <linux/input.h>
#include <sys/stat.h>

#include "guest_input.h"
#include "guest_input_pump.h"

/*
 * ⚠️ Разбор номера ioctl — свой.
 *
 * <linux/input.h> у musl даёт САМИ номера (EVIOCG*), но не даёт макросов,
 * которыми их разбирают: _IOC_NR и _IOC_SIZE живут в <asm/ioctl.h>, а он сюда
 * не попадает. Компилятор считает их обычными функциями и молчит до самой
 * сборки, а падает ЛИНКОВЩИК:
 *
 *   guest_input.c:339: undefined reference to `_IOC_NR'
 *
 * Раскладка одна и та же на arm, arm64 и во всей asm-generic: номер — младшие
 * восемь бит, размер — четырнадцать бит начиная с шестнадцатого.
 */
#ifndef _IOC_NR
#define _IOC_NR(n)   (((n) >> 0) & 0xff)
#endif
#ifndef _IOC_SIZE
#define _IOC_SIZE(n) (((n) >> 16) & 0x3fff)
#endif

#ifndef BUS_VIRTUAL
#define BUS_VIRTUAL 0x06
#endif
#ifndef INPUT_PROP_DIRECT
#define INPUT_PROP_DIRECT 0x01
#endif

/*
 * Экран гостя. ⚠️ Те же числа, что в guest_fb.c и в Vm.FB_*: пределы осей
 * объявляются ровно по экрану, и InputReader кладёт координаты на дисплей один
 * к одному, без масштабирования. Разойдутся — палец поедет.
 *
 * ★ Числа берутся из окружения — из тех же GUEST_FB_W/GUEST_FB_H, что и кадр
 * (см. шапку guest_fb.c). Один двоичный файл qemu обслуживает любую прошивку,
 * а экраны у них разные: 480x800, 540x960 и другие. Отдельно
 * переопределить можно через GUEST_IN_W/GUEST_IN_H, но по умолчанию сенсор обязан
 * совпадать с экраном: InputReader кладёт координаты на дисплей один к одному.
 */
static int in_geom_done;
static int in_w = 480, in_h = 800;

static int in_env(const char *a, const char *b, int dflt)
{
    const char *s = getenv(a);
    if (!s || !*s) {
        s = getenv(b);
    }
    if (!s || !*s) {
        return dflt;
    }
    int v = atoi(s);
    return v > 0 ? v : dflt;
}

static void in_geom_init(void)
{
    if (in_geom_done) {
        return;
    }
    in_geom_done = 1;
    in_w = in_env("GUEST_IN_W", "GUEST_FB_W", in_w);
    in_h = in_env("GUEST_IN_H", "GUEST_FB_H", in_h);
}

#define IN_W (in_geom_init(), in_w)
#define IN_H (in_geom_init(), in_h)

/* Запись событий у 32-битного гостя. Проверено размером: ровно 16 байт. */
struct guest_ev32 {
    int32_t sec;
    int32_t usec;
    uint16_t type;
    uint16_t code;
    int32_t value;
};
QEMU_BUILD_BUG_ON(sizeof(struct guest_ev32) != 16);

/* Переносчик берёт размер события из своего заголовка — он обязан совпасть. */
QEMU_BUILD_BUG_ON(GI_EVSZ != sizeof(struct guest_ev32));

static void in_path_init(void)
{
    static int done;

    if (done) {
        return;
    }
    done = 1;
    const char *e = getenv("GUEST_INPUT");
    if (e && *e) {
        gi_set_path(e);
    }
}

/*
 * Однопальцевый режим (GUEST_INPUT_ST=1).
 *
 * Зачем он есть. Мультитач «A» — правильный путь, но framework здесь не
 * чистый AOSP: оболочка изготовителя на 2.3 несёт свой InputReader, и если он
 * по какой-то причине не принимает наши пакеты, старый однопальцевый протокол
 * (ABS_X/ABS_Y + BTN_TOUCH) обходит весь MT-разбор целиком. Для локскрина и
 * рабочего стола одного пальца достаточно.
 *
 * ⚠️ Переключается ТОЛЬКО до запуска системы: EventHub опрашивает устройство
 * один раз, при обходе /dev/input.
 *
 * ★ Р-145: сам он нужен не только руками. Android 1.5/1.6 мультитача не знают:
 * их EventHub (libui) считает экраном устройство с ABS_X и ABS_Y, а устройство с
 * одними ABS_MT_* — клавиатурой (`classes=0x1` в журнале гостя), и касания до
 * гостя не доходят. Переменную ставит стенд (Vm.guestTouchEnv) по УЛИКЕ в
 * прошивке — в ней нет разбора мультитача, — а не по номеру поколения;
 * `cmd st:1|0` перекрывает улику, `cmd st:auto` возвращает её.
 */
static int in_single(void)
{
    static int val = -1;

    if (val < 0) {
        const char *e = getenv("GUEST_INPUT_ST");
        val = (e && *e && *e != '0') ? 1 : 0;
    }
    return val;
}

/*
 * Сеансы и переносчики — в guest_input_pump.h (Р-119): без qemu, его гоняет Мак
 * (native/test/test_input.c). Там же — почему переносчик следит за своим концом пары
 * (закрытие гостевого описателя ЛЮБЫМ путём, не только close) и что за приветствие он
 * шлёт стенду сразу после подключения.
 */
/* Is there a FIFO at the guest path [gpath] in the guest's tree? (path() maps it, as guest_fs.c does) */
static int in_tree_has_fifo(const char *gpath)
{
    struct stat st;
    const char *host = path(gpath);

    return host && stat(host, &st) == 0 && S_ISFIFO(st.st_mode);
}

int guest_input_try_open(const char *path, int *fd)
{
    if (!path || strcmp(path, "/dev/input/event0") != 0) {
        return 0;
    }
    in_path_init();
    if (!g_gi_path[0] && in_tree_has_fifo(path)) {
        /*
         * Recovery (AEmulator Plus, 2026-12-13): no framework device was asked for, but the tree holds a FIFO at this
         * very path, which the host app feeds with input events. It is the recovery's own node, not ours to refuse:
         * an absolute open("/dev/input/event0") used to get ENOENT here and only a minui that goes through
         * openat(dirfd) (the exact-string match above misses it) ever reached the FIFO. Its EVIOC* answers come
         * from guest_input_fifo_ioctl().
         */
        return 0;
    }
    if (!g_gi_path[0]) {
        /* Приложение путь не задало — устройства нет. Честный отказ лучше
         * немого устройства: в гостевом логе будет видно, чего не хватает. */
        errno = ENOENT;
        *fd = -1;
        return 1;
    }
    /* ⚠️ Пара — с CLOEXEC: описатель поддельного экрана не должен переживать
     * execve — иначе он утёк бы в каждый порождённый прошивкой процесс. */
    if (gi_open(fd) < 0) {
        *fd = -1;
    }
    return 1;
}

static void bit_set(uint8_t *b, size_t cap, unsigned n)
{
    if (n / 8 < cap) {
        b[n / 8] |= (uint8_t)(1u << (n % 8));
    }
}

/*
 * Клавиши, которые объявляет устройство. Коды — из qwerty.kl прошивки; там же
 * у HOME и громкости стоит WAKE, поэтому они будят экран.
 *
 * ⚠️ Букв здесь нет намеренно (см. шапку): EventHub ищет скан-код «Q» и по
 * нему объявляет устройство алфавитной клавиатурой.
 */
static const unsigned in_keys[] = {
    KEY_BACK,          /* 158 */
    /*
     * ★★★ «Домой» — это 172 (KEY_HOMEPAGE), а НЕ 102.
     *
     * В Generic.kl прошивки стоит `key 102 MOVE_HOME` — это «в начало строки»
     * из текстового редактирования, и снаружи нажатие выглядело как выделение
     * объекта на рабочем столе вместо возврата домой. Домой ведёт `key 172
     * HOME`. Объявляем ОБА: 102 стоит копейки, а на другой прошивке раскладка
     * может оказаться иной.
     */
    KEY_HOME,          /* 102 — MOVE_HOME в Generic.kl */
    KEY_HOMEPAGE,      /* 172 — вот это и есть «Домой» */
    KEY_MENU,          /* 139 */
    KEY_SEARCH,        /* 217 */
    KEY_VOLUMEDOWN,    /* 114 */
    KEY_VOLUMEUP,      /* 115 */
    KEY_POWER,         /* 116 */
};

/*
 * ★★ Recovery input probes (AEmulator Plus, 2026-12-13).
 *
 * A recovery has no Android framework: its minui opens /dev/input/event<N> itself. The host app puts a FIFO there and
 * writes `struct input_event` records into it (InputService.openRecoveryFifo). A FIFO answers no EVIOC* ioctl
 * (ENOTTY), and the vendor minui builds that probe the device before using it close it when they get no sensible
 * answer: LG's ev_add_device wants EVIOCGBIT(EV_ABS) to show ABS_MT_POSITION_X/Y, the ev_init of LG, Samsung ICS and
 * CyanogenMod 10 wants EVIOCGBIT(0) to show EV_KEY or EV_REL (or EV_ABS). The app used to find those Thumb-2 checks in
 * the recovery binary by byte signature and turn the conditional branch into an unconditional one. Here the FIFO is
 * simply given the answers of a touch screen with keys, the same ones the framework's device gives
 * (input_answer(), kind IN_RECOVERY) -- whatever code does the probing.
 *
 * Recognised by what the descriptor is, not by who opened it: a FIFO whose path ends in dev/input/event<digits>.
 * The verdict is cached per descriptor (like is_fb_fd in guest_fb.c) and dropped on close.
 *
 * Multitouch protocol B: some recoveries only recognise a swipe with ABS_MT_SLOT and TRACKING_ID = -1 on release. The
 * host app sends protocol B when it is told to. GUEST_INPUT_PROTO=B advertises ABS_MT_SLOT in EVIOCGBIT(EV_ABS) (a
 * client that does not know it ignores the bit); a client that then reads its range (EVIOCGABS(ABS_MT_SLOT)) is
 * proven to speak protocol B, and GUEST_INPUT_INFO=<host path> receives {IN_INFO_MAGIC, 1} so the host switches its
 * stream. Without GUEST_INPUT_PROTO the host stays on its default stream.
 */
#define IN_INFO_MAGIC 0x4e494e49u      /* "ININ" little-endian */
#define IN_MAXFD 16
static int in_fifo_yes[IN_MAXFD], in_fifo_no[IN_MAXFD];

static int in_tbl_has(const int *t, int fd)
{
    for (int i = 0; i < IN_MAXFD; i++) {
        if (t[i] == fd + 1) {
            return 1;
        }
    }
    return 0;
}

static void in_tbl_add(int *t, int fd)
{
    for (int i = 0; i < IN_MAXFD; i++) {
        if (!t[i]) {
            t[i] = fd + 1;
            return;
        }
    }
    t[fd % IN_MAXFD] = fd + 1;         /* full: the oldest slot of this number goes */
}

static void in_tbl_del(int *t, int fd)
{
    for (int i = 0; i < IN_MAXFD; i++) {
        if (t[i] == fd + 1) {
            t[i] = 0;
        }
    }
}

/* "…/dev/input/event<digits>" */
static int in_is_event_path(const char *p)
{
    static const char dir[] = "dev/input/event";
    size_t n = strlen(p), d = sizeof dir - 1, i;

    for (i = n; i > 0 && g_ascii_isdigit(p[i - 1]); i--) {
    }
    if (i == n || i < d || memcmp(p + i - d, dir, d) != 0) {
        return 0;
    }
    return i == d || p[i - d - 1] == '/';
}

static int in_is_recovery_fifo(int fd)
{
    char link[64], target[PATH_MAX];
    struct stat st;

    if (fd < 0) {
        return 0;
    }
    if (in_tbl_has(in_fifo_yes, fd)) {
        return 1;
    }
    if (in_tbl_has(in_fifo_no, fd)) {
        return 0;
    }
    if (fstat(fd, &st) < 0) {
        return 0;                      /* not cached: the descriptor may be going away */
    }
    int ours = 0;
    if (S_ISFIFO(st.st_mode)) {
        snprintf(link, sizeof link, "/proc/self/fd/%d", fd);
        ssize_t n = readlink(link, target, sizeof target - 1);
        if (n > 0) {
            target[n] = 0;
            ours = in_is_event_path(target);
        }
    }
    in_tbl_add(ours ? in_fifo_yes : in_fifo_no, fd);
    return ours;
}

static int in_proto_b(void)
{
    const char *e = getenv("GUEST_INPUT_PROTO");

    return e && (e[0] == 'B' || e[0] == 'b');
}

static void in_note_asked_slot(void)
{
    static int told;
    const char *path = getenv("GUEST_INPUT_INFO");
    uint32_t w[2] = { IN_INFO_MAGIC, 1 };

    if (told || !path || path[0] != '/') {
        return;
    }
    told = 1;
    int f = open(path, O_WRONLY | O_CREAT | O_CLOEXEC, 0644);
    if (f >= 0) {
        if (pwrite(f, w, sizeof w, 0) != (ssize_t)sizeof w) {
            told = 0;                  /* try again on the next ask */
        }
        close(f);
    }
}

/*
 * Which kind of device answers. The Android framework's touch screen (the socket pair above) speaks multitouch
 * protocol A and has ABS_MT_TRACKING_ID; the FIFO a recovery reads (guest_input_fifo_ioctl) is read by minui-like
 * code that wants EV_KEY or EV_REL to be present and ABS_MT_POSITION_X/Y to show up, and may speak protocol B.
 */
enum { IN_FRAMEWORK, IN_RECOVERY };

static int input_answer(int kind, unsigned long req, abi_ulong arg, abi_long *ret)
{
    unsigned nr = _IOC_NR(req);
    size_t sz = _IOC_SIZE(req);
    void *host = arg ? g2h_untagged(arg) : NULL;

    *ret = 0;

    /* Версия протокола. ⚠️ Обязательна: EventHub 2.3 на отказе бросает
     * устройство целиком («could not get driver version»). */
    if (nr == _IOC_NR(EVIOCGVERSION)) {
        if (host) {
            int v = EV_VERSION;
            memcpy(host, &v, sizeof v < sz ? sizeof v : sz);
        }
        return 1;
    }
    /* Кто мы такие. Тоже обязательно — отказ бросает устройство. */
    if (nr == _IOC_NR(EVIOCGID)) {
        if (host) {
            struct input_id id = { .bustype = BUS_VIRTUAL, .vendor = 0x0bb4,
                                   .product = 0x0c02, .version = 1 };
            memcpy(host, &id, sizeof id < sz ? sizeof id : sz);
        }
        return 1;
    }
    /*
     * Имя. По нему EventHub ищет раскладку «<имя>.kl» в /system/usr/keylayout;
     * такого файла нет, и берётся qwerty.kl — а в ней описаны ровно те коды,
     * которые мы объявляем.
     *
     * ⚠️ Без пробелов: EventHub заменяет их подчёркиваниями, и имя файла
     * разошлось бы с тем, что видно в логе.
     */
    if (nr == _IOC_NR(EVIOCGNAME(0))) {
        const char *nm = "guest-touch";
        size_t n = strlen(nm) + 1;

        if (host && sz) {
            if (n > sz) {
                n = sz;
            }
            memcpy(host, nm, n);
        }
        *ret = (abi_long)n;
        return 1;
    }
    if (nr == _IOC_NR(EVIOCGPHYS(0))) {
        const char *nm = "guestvm/input0";
        size_t n = strlen(nm) + 1;

        if (host && sz) {
            if (n > sz) {
                n = sz;
            }
            memcpy(host, nm, n);
        }
        *ret = (abi_long)n;
        return 1;
    }
    /* Серийного номера у нас нет — так отвечает и большинство настоящих. */
    if (nr == _IOC_NR(EVIOCGUNIQ(0))) {
        errno = ENOENT;
        *ret = -1;
        return 1;
    }
    /*
     * Свойства устройства. В 2.3 их не спрашивают вовсе (EVIOCGPROP появился
     * в ядре 2.6.36), но ответ безвреден: DIRECT значит «палец касается самого
     * экрана», а не тачпада.
     */
    if (nr == _IOC_NR(EVIOCGPROP(0))) {
        if (host && sz) {
            memset(host, 0, sz);
            bit_set((uint8_t *)host, sz, INPUT_PROP_DIRECT);
        }
        *ret = (abi_long)sz;
        return 1;
    }
    /* Наборы возможностей: по ним EventHub и решает, что это мультитач. */
    if (nr >= _IOC_NR(EVIOCGBIT(0, 0)) && nr <= _IOC_NR(EVIOCGBIT(EV_MAX, 0))) {
        unsigned ev = nr - _IOC_NR(EVIOCGBIT(0, 0));

        /*
         * ⚠️★ Возвращаем ДЛИНУ МАСКИ, а не запрошенный размер.
         *
         * Так делает настоящее ядро, и на этом построен обход у getevent: он
         * зовёт EVIOCGBIT с растущим размером, пока ответ не окажется МЕНЬШЕ
         * запрошенного, — так он узнаёт настоящую длину. Отвечая «сколько
         * просили», мы отправляли его в цикл, который заканчивался только
         * переполнением четырнадцатибитного поля размера в номере ioctl, и
         * `getevent -p` печатал пустой список возможностей при полностью
         * исправном устройстве.
         *
         * EventHub 2.3 на возврат не смотрит вовсе — поэтому опознание
         * устройства работало и с неверным ответом.
         */
        size_t len;
        switch (ev) {
        case 0:       len = (EV_MAX + 8) / 8;  break;
        case EV_KEY:  len = (KEY_MAX + 8) / 8; break;
        case EV_REL:  len = (REL_MAX + 8) / 8; break;
        case EV_ABS:  len = (ABS_MAX + 8) / 8; break;
        case EV_MSC:  len = (MSC_MAX + 8) / 8; break;
        case EV_SW:   len = (SW_MAX + 8) / 8;  break;
        case EV_LED:  len = (LED_MAX + 8) / 8; break;
        case EV_SND:  len = (SND_MAX + 8) / 8; break;
        case EV_REP:  len = (REP_MAX + 8) / 8; break;
        default:      len = 0;                 break;
        }
        if (sz > len) {
            sz = len;
        }
        if (host && sz) {
            uint8_t *b = (uint8_t *)host;

            memset(b, 0, sz);
            if (ev == 0) {                    /* какие типы событий бывают */
                bit_set(b, sz, EV_SYN);
                bit_set(b, sz, EV_KEY);
                bit_set(b, sz, EV_ABS);
            } else if (ev == EV_KEY) {
                bit_set(b, sz, BTN_TOUCH);    /* объявлен, но не шлётся */
                for (unsigned i = 0; i < ARRAY_SIZE(in_keys); i++) {
                    bit_set(b, sz, in_keys[i]);
                }
                /* a recovery may ask for any key (KEY_END, vendor codes); Android
                 * does not get these, KEY_Q would make it an alphabetic keyboard */
                if (kind == IN_RECOVERY) {
                    for (unsigned k = 1; k < BTN_MISC; k++) {
                        bit_set(b, sz, k);
                    }
                }
            } else if (ev == EV_ABS && in_single()) {
                /* Однопальцевый: EventHub увидит ABS_X/ABS_Y и BTN_TOUCH и
                 * заведёт SingleTouchInputMapper вместо мультитачевого. */
                bit_set(b, sz, ABS_X);
                bit_set(b, sz, ABS_Y);
                bit_set(b, sz, ABS_PRESSURE);
            } else if (ev == EV_ABS) {
                /* ⚠️ Только оси протокола «A». ABS_MT_SLOT здесь был бы ядом:
                 * 2.3 его не понимает, а некоторые проверки на него смотрят. */
                bit_set(b, sz, ABS_MT_POSITION_X);
                bit_set(b, sz, ABS_MT_POSITION_Y);
                bit_set(b, sz, ABS_MT_TOUCH_MAJOR);
                /* ★ WIDTH_MAJOR объявляют и настоящие драйверы сенсоров тех
                 * лет (контроллеры сенсорных панелей и родня): TOUCH_MAJOR они шлют как силу
                 * нажатия, WIDTH_MAJOR как размер пятна. Держим набор осей ровно
                 * таким, каким его видел бы framework на живом телефоне. */
                bit_set(b, sz, ABS_MT_WIDTH_MAJOR);
                bit_set(b, sz, ABS_MT_PRESSURE);
                bit_set(b, sz, ABS_MT_TRACKING_ID);
                if (kind == IN_RECOVERY && in_proto_b()) {
                    bit_set(b, sz, ABS_MT_SLOT);
                }
            }
        }
        *ret = (abi_long)sz;
        return 1;
    }
    /*
     * Пределы осей. Ставим ровно экран гостя — тогда
     * TouchInputMapper::configureSurface получает масштаб 1.0 и переносит
     * координаты на дисплей без искажения.
     *
     * ⚠️ Незаявленные оси отдаём НУЛЯМИ и успехом, а не отказом: 2.3 считает
     * ось несуществующей по признаку minimum == maximum, а на отказ ioctl
     * пишет предупреждение в лог для каждой из полудюжины осей, которые
     * спрашивает MultiTouchInputMapper::configureRawAxes.
     *
     * ⚠️ Размер берём из самого номера: у гостя 2.3 в struct input_absinfo
     * может не быть поля resolution (оно появилось в ядре 2.6.31), и структура
     * там короче нашей.
     */
    if (nr >= _IOC_NR(EVIOCGABS(0)) && nr <= _IOC_NR(EVIOCGABS(ABS_MAX))) {
        unsigned ax = nr - _IOC_NR(EVIOCGABS(0));
        struct input_absinfo ai;

        memset(&ai, 0, sizeof ai);
        switch (ax) {
        case ABS_X:
        case ABS_MT_POSITION_X:
            ai.maximum = IN_W - 1;
            break;
        case ABS_Y:
        case ABS_MT_POSITION_Y:
            ai.maximum = IN_H - 1;
            break;
        case ABS_PRESSURE:
            ai.maximum = 255;
            break;
        case ABS_MT_TOUCH_MAJOR:
        case ABS_MT_WIDTH_MAJOR:
        case ABS_MT_PRESSURE:
            ai.maximum = 255;
            break;
        case ABS_MT_TRACKING_ID:
            ai.maximum = 31;      /* MAX_POINTER_ID в 2.3 равен 31 */
            break;
        case ABS_MT_SLOT:
            /* only a protocol B client asks (the framework of 2.3 never does); one finger, see InputService */
            if (kind == IN_RECOVERY) {
                ai.maximum = 0;
                in_note_asked_slot();
            }
            break;
        default:
            break;                /* нули: ось «не существует» */
        }
        if (host) {
            memcpy(host, &ai, sizeof ai < sz ? sizeof ai : sz);
        }
        return 1;
    }
    /* Текущее состояние клавиш, переключателей и светодиодов — всё по нулям.
     * ⚠️ Особенно переключателей: единица в SW_LID означала бы «крышка
     * закрыта», и PowerManager погасил бы экран сразу после загрузки. */
    if (nr == _IOC_NR(EVIOCGKEY(0)) || nr == _IOC_NR(EVIOCGSW(0)) ||
        nr == _IOC_NR(EVIOCGLED(0))) {
        if (host && sz) {
            memset(host, 0, sz);
        }
        *ret = (abi_long)sz;
        return 1;
    }
    /* Согласия: захват устройства и выбор часов. 2.3 их не просит, но пусть. */
    if (nr == _IOC_NR(EVIOCGRAB)) {
        return 1;
    }
    /* Остальное честно отклоняем: EventHub такие отказы переносит спокойно. */
    errno = EINVAL;
    *ret = -1;
    return 1;
}

/* Ответ на EVIOCG* — 1, если обработали. arg — ГОСТЕВОЙ адрес. */
int guest_input_ioctl(int fd, unsigned long req, abi_ulong arg, abi_long *ret)
{
    /* ★ Номер признаётся, только если за ним ТОТ ЖЕ сокет (Р-119): номер, закрытый мимо
     * перехвата, ядро отдаёт другому файлу, и его ioctl — не наши. */
    if (!gi_owns(fd)) {
        return 0;
    }
    return input_answer(IN_FRAMEWORK, req, arg, ret);
}

int guest_input_fifo_ioctl(int fd, unsigned long req, abi_ulong arg, abi_long *ret)
{
    /* only evdev requests: ('E' << 8) in the type field; everything else is not ours, whatever the descriptor is */
    if (((req >> 8) & 0xff) != 'E' || !in_is_recovery_fifo(fd)) {
        return 0;
    }
    return input_answer(IN_RECOVERY, req, arg, ret);
}

void guest_input_close(int fd)
{
    in_tbl_del(in_fifo_yes, fd);
    in_tbl_del(in_fifo_no, fd);
    /* Номер больше не наш. Переносчик уйдёт сам, как только закроется последняя копия
     * гостевого конца (Р-119, guest_input_pump.h). */
    gi_close(fd);
}
