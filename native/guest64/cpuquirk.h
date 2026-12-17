// Added for AEmulator Plus (2026-12-16). GPL-3.0; see LICENSE and NOTICE.md.
//
// Exynos 9810 (Galaxy S9 / S9+ / Note9, international): the Cortex-A55 cores are ARMv8.2, the Mongoose M3 cores are
// ARMv8.0, and Samsung's kernel advertises the A55 features for all of them. Code that trusts AT_HWCAP (the compiler's
// outline atomics in libqemu_arm.so) takes SIGILL as soon as it runs on an M3 core: every 32-bit program dies with 132.
// The runner builds the auxv of what it starts, so it takes those bits out on this chip and nowhere else.
//
// Needs u64, S3, S4, NR_openat, NR_read, NR_close from the including file.

#ifndef AEMU_CPUQUIRK_H
#define AEMU_CPUQUIRK_H

#define QUIRK_AT_HWCAP 16
#define QUIRK_M3_MISSING ((1UL << 8) /* atomics */ | (1UL << 9) /* fphp */ | (1UL << 10) /* asimdhp */)

static long quirk_read(const char *path, char *buf, long max) {
    long fd = S4(NR_openat, -100 /*AT_FDCWD*/, path, 02000000 /*O_CLOEXEC*/, 0), have = 0, n;
    if (fd < 0) return 0;
    while (have < max - 1 && (n = S3(NR_read, fd, buf + have, max - 1 - have)) > 0) have += n;
    S3(NR_close, fd, 0, 0);
    buf[have] = 0;
    return have;
}

static int quirk_has(const char *s, const char *k) {
    for (; *s; s++) { long i = 0; while (k[i] && s[i] == k[i]) i++; if (!k[i]) return 1; }
    return 0;
}

// 1 when any core is a Mongoose M3 (MIDR implementer 0x53, part 0x002)
static int quirk_exynos_m3(void) {
    static char buf[8192];
    for (int cpu = 0; cpu < 8; cpu++) {
        char path[] = "/sys/devices/system/cpu/cpu0/regs/identification/midr_el1";
        path[27] = (char)('0' + cpu);
        if (quirk_read(path, buf, sizeof buf) <= 0) continue;          // offline, or not readable
        u64 midr = 0;
        for (const char *p = buf + 2; *p; p++) {                        // "0x00000000531f0020\n"
            if (*p >= '0' && *p <= '9') midr = midr * 16 + (u64)(*p - '0');
            else if (*p >= 'a' && *p <= 'f') midr = midr * 16 + (u64)(*p - 'a' + 10);
            else break;
        }
        if ((midr >> 24 & 0xff) == 0x53 && (midr >> 4 & 0xfff) == 0x002) return 1;
    }
    // the same from /proc/cpuinfo, for a kernel without the sysfs registers
    if (quirk_read("/proc/cpuinfo", buf, sizeof buf) <= 0) return 0;
    return quirk_has(buf, "CPU implementer\t: 0x53") && quirk_has(buf, "CPU part\t: 0x002");
}

static u64 quirk_hwcap(u64 v) { return (v & QUIRK_M3_MISSING) && quirk_exynos_m3() ? v & ~QUIRK_M3_MISSING : v; }

#endif
