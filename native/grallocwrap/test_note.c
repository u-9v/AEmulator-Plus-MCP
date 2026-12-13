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
    d.base = (uint64_t)(uintptr_t)k; d.size = size;
    CHECK(meta_note_at(&d) == (struct meta_note *)(k + size - META_ROOM));
    munmap(k, size);

    puts(fails ? "FAILED" : "ok");
    return fails != 0;
}
