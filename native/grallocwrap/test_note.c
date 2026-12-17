/* host test of note.h's address check: gcc -std=gnu11 -O2 -Wall test_note.c -o /tmp/test_note && /tmp/test_note
 * A handle in Samsung's layout whose published address is no longer mapped (the registering copy was unregistered, or the
 * address came from another process) used to make meta_note_at() hand out a pointer into nothing: SurfaceFlinger died on
 * the first frame reading the note's magic through it. */
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>
#include <sys/mman.h>
#include "note.h"

static int fails;
#define CHECK(c) do { if (!(c)) { printf("FAIL line %d: %s\n", __LINE__, #c); fails++; } } while (0)

/* a handle as native/guest64/26/gralloc_exynos.c gives it out */
static struct rgb_note_handle rom;
static void sec_handle(int *w, uint64_t base, int size, int pid) {
    rom = (struct rgb_note_handle){ 12, 1, 8, 7, 0x3141592, 0, size, 0, base };
    memset(w, 0, 42 * sizeof(int));
    w[0] = 12; w[1] = 1; w[2] = SEC_NOTE_INTS;
    w[3] = 7; w[4] = w[5] = -1;
    w[SEC_W_MAGIC] = 0x3141592; w[SEC_W_SIZE] = size;
    w[SEC_W_TAG] = SEC_NOTE_TAG; *(uint64_t *)&w[SEC_W_BASE] = base; *(uint64_t *)&w[SEC_W_ROM] = (uintptr_t)&rom; w[SEC_W_PID] = pid;
}

int main(void) {
    long pg = 4096;
    int size = 4 * pg;
    uint8_t *m = mmap(0, size, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    CHECK(m != MAP_FAILED);
    struct meta_note *n = (struct meta_note *)(m + size - META_ROOM);
    n->magic = META_NOTE;

    int w[42];
    sec_handle(w, (uint64_t)(uintptr_t)m, size, getpid());
    CHECK(meta_note_at(w) == n);                        /* mapped: found, as before */
    CHECK(meta_note_at(w)->magic == META_NOTE);

    w[27] = 0;                                          /* what Samsung's libgui leaves behind (Galaxy S7, 8.0) */
    CHECK(meta_note_at(w) == n);
    w[26] = w[27] = -1;
    CHECK(meta_note_at(w) == n);

    rom.fd = 8;                                         /* the memory behind the pointer is another buffer's handle now */
    CHECK(meta_note_at(w) == 0);
    sec_handle(w, (uint64_t)(uintptr_t)m, size, getpid());
    *(uint64_t *)&w[SEC_W_ROM] = 0xa3d00000ull;         /* ... or is gone */
    CHECK(meta_note_at(w) == 0);

    sec_handle(w, (uint64_t)(uintptr_t)m, size, getpid() + 1);
    CHECK(meta_note_at(w) == 0);                        /* another process's address: still refused by the pid */

    sec_handle(w, (uint64_t)(uintptr_t)m, size, getpid());
    CHECK(munmap(m, size) == 0);
    CHECK(meta_note_at(w) == 0);                        /* stale: no pointer into nothing */
    CHECK(rgb_note_at(w) == 0);
    struct rgb_note_handle p;
    CHECK(note_handle_read(w, &p) == 1 && p.base == 0 && p.size == size);   /* still a handle of the engine's gralloc, just no address */

    sec_handle(w, 0xa3d57000ull - 0x1000, size, getpid());                 /* the address of the crash (nothing mapped there) */
    CHECK(meta_note_at(w) == 0);

    /* one end mapped, the other not: refused */
    uint8_t *two = mmap(0, 2 * pg, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    CHECK(two != MAP_FAILED && munmap(two + pg, pg) == 0);
    sec_handle(w, (uint64_t)(uintptr_t)two, 2 * (int)pg, getpid());
    CHECK(meta_note_at(w) == 0);
    munmap(two, pg);

    /* the default gralloc's handle (no pid in it) is held to the same */
    struct { int version, num_fds, num_ints, fd, magic, flags, size, offset; uint64_t base; } d = { 12, 1, 8, 5, 0x3141592, 0, 4 * 4096, 0, 0xa3d00000ull };
    CHECK(meta_note_at(&d) == 0);
    uint8_t *k = mmap(0, size, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    CHECK(k != MAP_FAILED);
    d.base = (uint64_t)(uintptr_t)k; d.size = size;
    struct meta_note *kn = (struct meta_note *)(k + size - META_ROOM);
    kn->magic = META_NOTE;
    CHECK(meta_note_at(&d) == kn);

    /* Qualcomm 28/29 layout (size@13, offset@14, width/height@7/8, QCOM9_NOTE_TAG, QCOM_W_BASE) */
    int q[40];
    rom = (struct rgb_note_handle){ 12, 1, 8, 9, 0x3141592, 0x22, size, 64, 0 }; /* r->base == 0: QCOM_W_BASE supplies VA */
    memset(q, 0, sizeof(q));
    q[0] = 12; q[1] = 1; q[2] = QCOM_NOTE_INTS;
    q[3] = 9; q[QCOM_W_FD_META] = -1; q[QCOM_W_MAGIC] = 0x3141592;
    q[7] = 1080; q[8] = 2400; /* width/height (non-zero, must not be confused with 23..27 size/offset) */
    q[QCOM9_W_SIZE] = size; q[QCOM9_W_OFFSET] = 64; q[QCOM_W_FLAGS] = 0x22;
    *(uint64_t *)&q[QCOM_W_ROM] = (uintptr_t)&rom; q[QCOM_W_PID] = getpid();
    q[QCOM_W_TAG] = (int)QCOM9_NOTE_TAG; *(uint64_t *)&q[QCOM_W_BASE] = (uint64_t)(uintptr_t)k;
    CHECK(meta_note_at(q) == kn);
    CHECK(note_handle_read(q, &p) == 1 && p.size == size && p.offset == 64 && p.flags == 0x22 && p.base == (uint64_t)(uintptr_t)k);

    /* stale/cleared tag after unregister preserves size/offset/flags with base=0 */
    q[QCOM_W_TAG] = 0; *(uint64_t *)&q[QCOM_W_BASE] = 0; q[QCOM_W_PID] = 0;
    CHECK(meta_note_at(q) == 0);
    CHECK(note_handle_read(q, &p) == 1 && p.size == size && p.offset == 64 && p.flags == 0x22 && p.base == 0);

    /* wrong PID or mutated rom->fd or unmapped rom is refused */
    q[QCOM_W_TAG] = (int)QCOM9_NOTE_TAG; *(uint64_t *)&q[QCOM_W_BASE] = (uint64_t)(uintptr_t)k;
    q[QCOM_W_PID] = getpid() + 1;
    CHECK(meta_note_at(q) == 0);
    q[QCOM_W_PID] = getpid();
    rom.fd = 10;
    CHECK(meta_note_at(q) == 0);
    rom.fd = 9;
    *(uint64_t *)&q[QCOM_W_ROM] = 0xa3d00000ull;
    CHECK(meta_note_at(q) == 0);

    /* Qualcomm 23..27 layout (size@7, offset@8, word 13 == 0, QCOM_NOTE_TAG, fallback to r->base) */
    rom.base = (uint64_t)(uintptr_t)k;
    memset(q, 0, sizeof(q));
    q[0] = 12; q[1] = 1; q[2] = QCOM_NOTE_INTS;
    q[3] = 9; q[QCOM_W_FD_META] = -1; q[QCOM_W_MAGIC] = 0x3141592;
    q[QCOM7_W_SIZE] = size; q[QCOM7_W_OFFSET] = 32; q[QCOM_W_FLAGS] = 0x11;
    *(uint64_t *)&q[QCOM_W_ROM] = (uintptr_t)&rom; q[QCOM_W_PID] = getpid();
    q[QCOM_W_TAG] = (int)QCOM_NOTE_TAG;
    CHECK(meta_note_at(q) == kn);
    CHECK(note_handle_read(q, &p) == 1 && p.size == size && p.offset == 32 && p.flags == 0x11 && p.base == (uint64_t)(uintptr_t)k);

    /* real Qualcomm private_handle_t ('gmsm') is rejected */
    q[QCOM_W_MAGIC] = 0x676d736d;
    CHECK(note_handle_read(q, &p) == 0);

    munmap(k, size);

    puts(fails ? "FAILED" : "ok");
    return fails != 0;
}
