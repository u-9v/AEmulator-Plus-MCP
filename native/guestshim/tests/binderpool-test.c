/* Host test of binderpool.h: cc -o /tmp/bp binderpool-test.c && /tmp/bp */
#include <assert.h>
#include <stdio.h>
#include <string.h>
#include "../binderpool.h"

int main(void) {
    bp_command(1, BC_ENTER_LOOPER_);
    assert(!bp_want_thread(1));          /* no thread maximum set (servicemanager): never asked */
    bp_set_max(15);
    bp_command(2, BC_REGISTER_LOOPER_);
    bp_idle(2, 1);
    assert(!bp_want_thread(1));          /* thread 2 is still free */
    bp_idle(2, 0);
    assert(!bp_want_thread(9));          /* not a pool thread */
    assert(bp_want_thread(1));           /* the last free one takes work */
    assert(!bp_want_thread(2));          /* already asked */
    bp_command(3, BC_REGISTER_LOOPER_);  /* it arrived */
    assert(bp_want_thread(3));
    for (int t = 4; t <= BP_MAX_THREADS; t++) bp_command(t, BC_REGISTER_LOOPER_);
    assert(!bp_want_thread(4));          /* the limit */
    bp_command(4, BC_EXIT_LOOPER_);
    assert(bp_want_thread(5));

    unsigned char rb[16] = {0};
    unsigned a = 0x11111111, c = 0x22222222, v;
    memcpy(rb + 4, &a, 4); memcpy(rb + 8, &c, 4);
    assert(bp_insert(rb, 4, 12, 16) == 16);
    memcpy(&v, rb + 4, 4); assert(v == BR_SPAWN_LOOPER_);
    memcpy(&v, rb + 8, 4); assert(v == a);
    memcpy(&v, rb + 12, 4); assert(v == c);
    assert(bp_insert(rb, 0, 16, 16) == 16 && !g_bp_asked);   /* no room: ask again later */
    g_bp_asked = 0;
    bp_set_max(0);
    assert(!bp_want_thread(5));
    puts("ok");
    return 0;
}
