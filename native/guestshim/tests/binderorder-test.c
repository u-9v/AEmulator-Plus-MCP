/* see run-binderorder.sh */
#include <assert.h>
#include <stdio.h>
#include <string.h>
typedef unsigned long ulong;
#include "defs.h"

static unsigned script[8][32]; static int slen[8], step;
static long bwr_raw(int fd, struct bwr *b) {
    b->write_consumed = b->write_size;
    if (b->read_size > b->read_consumed) {
        memcpy((char *)b->read_buffer + b->read_consumed, script[step], slen[step]);
        b->read_consumed += slen[step]; step++;
    }
    return 0;
}
#include "order.h"

static unsigned char rb[512], wb[64];
static long put_txn(unsigned *p, unsigned code, unsigned flags) { memset(p, 0, 44); p[0] = BR_TRANSACTION_; p[3] = code; p[4] = flags; return 44; }
static struct bwr io(int tid, unsigned cmd, unsigned flags) {
    struct bwr b = {0, 0, (ulong)wb, sizeof rb, 0, (ulong)rb};
    if (cmd) { memset(wb, 0, sizeof wb); memcpy(wb, &cmd, 4); memcpy(wb + 16, &flags, 4); b.write_size = 4 + ((cmd >> 16) & 0x3fff); }
    assert(!bwr_ordered(0, &b, tid));
    return b;
}
static unsigned word(long off) { unsigned v; memcpy(&v, rb + off, 4); return v; }
static void reply(int k) { script[k][0] = BR_TRANSACTION_COMPLETE_; slen[k] = 4; }

int main(void) {
    bp_command(7, BC_ENTER_LOOPER_);
    /* oneway send, a two-way call overtakes the completion */
    step = 0; slen[0] = put_txn(script[0], 99, 0); script[0][11] = BR_TRANSACTION_COMPLETE_; slen[0] += 4;
    struct bwr b = io(7, BC_TRANSACTION_, TF_ONE_WAY_);
    assert(b.read_consumed == 4 && word(0) == BR_TRANSACTION_COMPLETE_);
    b = io(7, 0, 0);                                     /* idle: now it arrives */
    assert(b.read_consumed == 44 && word(0) == BR_TRANSACTION_ && word(12) == 99 && step == 1);
    reply(1); io(7, BC_REPLY_, 0);

    /* a callback inside a synchronous call stays nested */
    step = 0; slen[0] = put_txn(script[0], 5, 0);
    b = io(7, BC_TRANSACTION_, 0);
    assert(b.read_consumed == 44 && word(0) == BR_TRANSACTION_);

    /* a thread outside the pool never reads idle: nothing is held back for it */
    step = 0; slen[0] = put_txn(script[0], 6, 0);
    b = io(8, BC_TRANSACTION_, TF_ONE_WAY_);
    assert(b.read_consumed == 44);
    /* a reply sent with no read (servicemanager's binder_send_reply): no completion ever comes for it, so the next
     * two-way call must be delivered at once */
    bp_command(9, BC_ENTER_LOOPER_);
    memset(wb, 0, sizeof wb); { unsigned c = BC_REPLY_; memcpy(wb, &c, 4); }
    struct bwr w = {4 + ((BC_REPLY_ >> 16) & 0x3fff), 0, (ulong)wb, 0, 0, (ulong)rb};
    assert(!bwr_ordered(0, &w, 9));
    step = 0; slen[0] = put_txn(script[0], 7, 0);
    b = io(9, 0, 0);
    assert(b.read_consumed == 44 && word(0) == BR_TRANSACTION_ && word(12) == 7);
    puts("ok");
    return 0;
}
