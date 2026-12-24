/* The shape of an RGB buffer, left by the engine's gralloc in the buffer's last bytes for the engine's hwcomposer:
 * the default gralloc's handle (fd, magic, flags, size, offset, base) has no room for it. */
struct rgb_note { uint32_t magic; int32_t w, h, stride, format; uint32_t pad[3]; };
#define RGB_NOTE 0x52474541u
struct rgb_note_handle { int version, num_fds, num_ints, fd, magic, flags, size, offset; uint64_t base; };
/* Only the engine's own gralloc leaves a note, and only two handle shapes lead to it. Any other gralloc's handle (the
 * firmware's Mali/Amlogic gralloc4 has two fds, the same 0x3141592 magic at byte 24, and numbers where base and size
 * would be) read this way gave "size" = that magic and a wild "base": SurfaceFlinger died on it.
 *  - The default gralloc's: 12, 1 fd, 8 ints, the magic right after the fd.
 *  - Samsung's layout, as 8.0's wrapper gives it out in front of the default gralloc (native/guest64/26/gralloc_exynos.c):
 *    12, 1 fd, 38 ints, two -1 where Samsung keeps more fds, the magic at byte 0x18, flags / size / offset after it.
 *    Samsung's layout has no place for the buffer's address. The wrapper keeps the default gralloc's handle behind it and
 *    its pointer at word 28, marked with SEC_NOTE_TAG and good only in the process SEC_W_PID (a handle that came over
 *    binder still carries the sender's); the address is read from that handle. The copy of the address the wrapper also
 *    puts at word 26 is NOT to be used: Samsung's libgui writes into the handle there. On a Galaxy S7 (8.0) the upper
 *    half (word 27, byte 0x6c) came back as zero (0x7b9abae000 read as 0x9abae000), no note was found and nothing
 *    reached the screen. */
#define SEC_NOTE_INTS 38
/* Exynos on Android 11 (Vivo V2047A): libgui's queueBuffer wants numFds + numInts = 83 and follows the pointer at byte
 * 0x130 if it is not null. Same word positions as above, only longer (native/guest64/30/gralloc_exynos.c). */
#define SEC11_NOTE_INTS 82
#define SEC_NOTE_TAG 0x424d4541     /* word 24 */
enum { SEC_W_MAGIC = 6, SEC_W_FLAGS = 7, SEC_W_SIZE = 8, SEC_W_OFFSET = 9, SEC_W_TAG = 24, SEC_W_BASE = 26 /* 8 bytes, not read: libgui writes here */, SEC_W_ROM = 28 /* 8 bytes */, SEC_W_PID = 30 };
/*  - Qualcomm's layout, as the engine's wrapper gives it out in front of the default gralloc (native/guest64/{23..29}/gralloc_qcom.c):
 *    12, 1 fd, 36 ints, -1 where Qualcomm keeps its metadata fd (word 4), the magic at word 5 (byte 0x14), flags at
 *    word 32. The buffer's size and offset sit at words 7/8 in 23..27 (where word 13 is 0) and at words 13/14 in 28..29
 *    and 27-alt (where word 13 is the buffer's size). Like Samsung's layout, it keeps the default gralloc's handle
 *    pointer at word 28 and the registering PID at word 30; words 36..39 (0x90..0x9c) lie past W_SELF (words 34..35)
 *    and are untouched by Qualcomm's code: 28/29 publish QCOM9_NOTE_TAG at word 36 and this process's mapping at
 *    words 38..39 (falling back to r->base when unset). */
#define QCOM_NOTE_INTS 36
#define QCOM_NOTE_TAG 0x514d4541u   /* word 36: 23..27 layout (size@7, offset@8) */
#define QCOM9_NOTE_TAG 0x51394541u  /* word 36: 28..29 layout (size@13, offset@14) */
enum {
    QCOM_W_FD_META = 4, QCOM_W_MAGIC = 5,
    QCOM7_W_SIZE = 7, QCOM7_W_OFFSET = 8,
    QCOM9_W_SIZE = 13, QCOM9_W_OFFSET = 14,
    QCOM_W_ROM = 28, QCOM_W_PID = 30, QCOM_W_FLAGS = 32,
    QCOM_W_TAG = 36, QCOM_W_BASE = 38 /* 8 bytes */
};
extern int getpid(void);
/* Is [p, p+len) mapped in this process? A handle carries the address of the buffer as the process that registered it saw
 * it, and a copy of the handle outlives the mapping (the registering copy was unregistered, or the handle was read in a
 * process it did not come from): SurfaceFlinger died in libGLES_aemu.so on the first frame reading a buffer's note
 * through such an address (SIGSEGV at 0xa3d56f60, a 32-bit mapping in a 64-bit process; Galaxy S7, 8.0). msync(MS_ASYNC) says
 * ENOMEM for an unmapped range and touches nothing. (Not mincore: under the engine's QEMU it answers ENOMEM from QEMU's own page table
 * for gralloc mappings that are there - every note was lost and nothing was drawn - while msync goes to the host with the address as it is.) Raw system call: the libraries that include this file are linked
 * against a fixed list of libc symbols (see build64-zig.sh) and must not grow imports. Only "unmapped" is believed:
 * any other answer (EINVAL for a host page size this does not know, an unknown architecture) leaves the address trusted
 * as before. */
#if defined(__aarch64__)
static inline long note_mincore(unsigned long a, unsigned long n, unsigned char *vec) {
    register long x0 __asm__("x0") = (long)a; register long x1 __asm__("x1") = (long)n; register long x2 __asm__("x2") = (long)vec;
    register long x8 __asm__("x8") = 227;   /* msync */
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x1), "r"(x2), "r"(x8) : "memory", "cc");
    return x0;
}
#elif defined(__arm__)
/* (r7 is the frame pointer in Thumb code and cannot be named as an operand: it goes through ip) */
static inline long note_mincore(unsigned long a, unsigned long n, unsigned char *vec) {
    register long r0 __asm__("r0") = (long)a; register long r1 __asm__("r1") = (long)n; register long r2 __asm__("r2") = (long)vec;
    __asm__ volatile("mov ip, r7\n\tmov r7, %3\n\tsvc #0\n\tmov r7, ip" : "+r"(r0) : "r"(r1), "r"(r2), "r"(144) : "ip", "memory", "cc");
    return r0;
}
#elif defined(__x86_64__)
static inline long note_mincore(unsigned long a, unsigned long n, unsigned char *vec) {
    long ret;
    __asm__ volatile("syscall" : "=a"(ret) : "0"(26L), "D"(a), "S"(n), "d"(vec) : "rcx", "r11", "memory", "cc");
    return ret;
}
#elif defined(__i386__)
static inline long note_mincore(unsigned long a, unsigned long n, unsigned char *vec) {
    long ret;
    __asm__ volatile("int $0x80" : "=a"(ret) : "0"(144), "b"(a), "c"(n), "d"(vec) : "memory", "cc");
    return ret;
}
#else
static inline long note_mincore(unsigned long a, unsigned long n, unsigned char *vec) { (void)a; (void)n; (void)vec; return 0; }
#endif
/* 0: the byte at p is in unmapped memory (or p is no address of this process); 1: mapped, or not known to be unmapped */
static inline int note_byte_mapped(uint64_t p) {
    unsigned long a = (unsigned long)p;
    unsigned char vec[1];
    if (!p || (uint64_t)a != p) return 0;
    (void)vec;
    return note_mincore(a & ~4095ul, 4096ul, (unsigned char *)1ul /* MS_ASYNC */) != -12 /* ENOMEM */;
}
/* the first and the last byte of a buffer of this size at this address: a stale address does not map either */
static inline int note_range_mapped(uint64_t base, int size) {
    return size > 0 && note_byte_mapped(base) && note_byte_mapped(base + (uint64_t)size - 1);
}

/* The buffer's address as the default gralloc's handle behind a Samsung-layout one has it; 0: no such handle here. The
 * pointer is followed only into mapped memory, and only to a handle of the same buffer (a stale copy may name freed memory). */
static inline uint64_t sec_base(const int *w) {
    if (w[SEC_W_TAG] != SEC_NOTE_TAG || w[SEC_W_PID] != getpid()) return 0;
    uint64_t at = *(const uint64_t *)&w[SEC_W_ROM];
    if (!at || (at & 7) || !note_byte_mapped(at) || !note_byte_mapped(at + sizeof(struct rgb_note_handle) - 1)) return 0;
    const struct rgb_note_handle *r = (const struct rgb_note_handle *)(uintptr_t)at;
    if (r->version != 12 || r->num_fds != 1 || r->magic != 0x3141592 || r->fd != w[3] || r->size != w[SEC_W_SIZE]) return 0;
    return r->base;
}

/* The buffer's address behind a Qualcomm-layout handle; 0: no such handle here. Same pointer/pid validation as sec_base,
 * preferring the VA published at QCOM_W_BASE (from lock()/alloc()) and falling back to r->base. */
static inline uint64_t qcom_base(const int *w, int size) {
    uint32_t tag = (uint32_t)w[QCOM_W_TAG];
    if ((tag != QCOM_NOTE_TAG && tag != QCOM9_NOTE_TAG) || w[QCOM_W_PID] != getpid()) return 0;
    uint64_t at = *(const uint64_t *)&w[QCOM_W_ROM];
    if (!at || (at & 7) || !note_byte_mapped(at) || !note_byte_mapped(at + sizeof(struct rgb_note_handle) - 1)) return 0;
    const struct rgb_note_handle *r = (const struct rgb_note_handle *)(uintptr_t)at;
    if (r->version != 12 || r->num_fds != 1 || r->magic != 0x3141592 || r->fd != w[3] || r->size != size) return 0;
    uint64_t b = *(const uint64_t *)&w[QCOM_W_BASE];
    return b ? b : r->base;
}

/* Fills *out with what the notes need from any engine gralloc shape (as the default gralloc's handle would say it; base 0:
 * not mapped here). 0: not a handle of the engine's gralloc. */
static inline int note_handle_read_raw(const void *handle, struct rgb_note_handle *out) {
    const struct rgb_note_handle *p = handle;
    if (!p || p->version != 12 || p->num_fds != 1) return 0;
    if (p->num_ints >= 6 && p->num_ints <= 16 && p->magic == 0x3141592) { *out = *p; return 1; }
    const int *w = handle;
    if ((p->num_ints == SEC_NOTE_INTS || p->num_ints == SEC11_NOTE_INTS) && w[SEC_W_MAGIC] == 0x3141592 && w[4] == -1 && w[5] == -1) {
        out->version = 12; out->num_fds = 1; out->num_ints = 8;
        out->fd = w[3]; out->magic = 0x3141592; out->flags = w[SEC_W_FLAGS]; out->size = w[SEC_W_SIZE]; out->offset = w[SEC_W_OFFSET];
        out->base = sec_base(w);
        return 1;
    }
    if (p->num_ints == QCOM_NOTE_INTS && w[QCOM_W_MAGIC] == 0x3141592 && w[QCOM_W_FD_META] == -1) {
        uint32_t tag = (uint32_t)w[QCOM_W_TAG];
        int q9 = tag == QCOM9_NOTE_TAG || (tag != QCOM_NOTE_TAG && w[QCOM9_W_SIZE] > 0);
        int size = q9 ? w[QCOM9_W_SIZE] : w[QCOM7_W_SIZE];
        int offset = q9 ? w[QCOM9_W_OFFSET] : w[QCOM7_W_OFFSET];
        out->version = 12; out->num_fds = 1; out->num_ints = 8;
        out->fd = w[3]; out->magic = 0x3141592; out->flags = w[QCOM_W_FLAGS]; out->size = size; out->offset = offset;
        out->base = qcom_base(w, size);
        return 1;
    }
    return 0;
}
/* note_handle_read_raw's answer with the buffer's address dropped (base 0: not mapped here) where it points into memory this
 * process does not have: every caller already takes base 0 to mean "no note, no pixels to read". */
static inline int note_handle_read(const void *handle, struct rgb_note_handle *out) {
    if (!note_handle_read_raw(handle, out)) return 0;
    if (out->base && !note_range_mapped(out->base, out->size)) out->base = 0;
    return 1;
}
static inline struct rgb_note *rgb_note_at(const void *handle) {
    struct rgb_note_handle p;
    if (!note_handle_read(handle, &p) || !p.base || p.size < 4096) return 0;
    return (struct rgb_note *)(uintptr_t)(p.base + (uint64_t)p.size - sizeof(struct rgb_note));
}
static inline const struct rgb_note *rgb_note_of(const void *handle) {
    const struct rgb_note *n = rgb_note_at(handle);
    return n && n->magic == RGB_NOTE && n->w > 0 && n->h > 0 && n->stride >= n->w ? n : 0;
}

/* What the engine's stable-C mapper (native/gralloc5, Android 17) answers about a buffer: kept in front of the 32
 * bytes of the notes above, in a gralloc built with AEMU_META. Shared by every process that maps the buffer, so a
 * dataspace set in one is read in another. */
/* (pad[0]: the count of writes: +1 when the buffer is locked for writing and +1 again when that lock is released; NOTE_LOCKED (bit 63)
 * is set while a write lock is open. Readers only compare it with the value they saw before.) */
#define NOTE_LOCKED (1ull << 63)
struct meta_note { uint32_t magic; int32_t w, h, format, stride, layers, dataspace, blend; uint64_t usage, id; char name[64]; uint64_t pad[2] __attribute__((aligned(8))); };
#define META_NOTE 0x4d454541u
#define META_ROOM (32 + sizeof(struct meta_note))
static inline struct meta_note *meta_note_at(const void *handle) {
    struct rgb_note_handle p;
    if (!note_handle_read(handle, &p) || !p.base || p.size < 4096) return 0;
    return (struct meta_note *)(uintptr_t)(p.base + (uint64_t)p.size - META_ROOM);
}
