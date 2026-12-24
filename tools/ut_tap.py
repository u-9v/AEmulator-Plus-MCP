#!/usr/bin/env python3
"""PC test helper (Added for AEmulator Plus, 2026-12-19): writes touch events into the FIFO of native/ubuntutouch/pc/utinput.c.
   ut_tap.py tap X Y | swipe X1 Y1 X2 Y2 [ms]   (32-bit ARM struct input_event: sec, usec, type, code, value)"""
import os, struct, sys, time
FIFO = os.environ.get("UTINPUT_FIFO", "/tmp/ut-touch.fifo")
EV_SYN, EV_KEY, EV_ABS = 0, 1, 3
SLOT, TID, PX, PY, BTN_TOUCH = 0x2f, 0x39, 0x35, 0x36, 0x14a
def ev(f, t, c, v):
    now = time.monotonic(); f.write(struct.pack("<IIHHi", int(now), int((now % 1) * 1e6), t, c, v))   # CLOCK_MONOTONIC, the clock libinput uses
def frame(f, evs):
    for t, c, v in evs: ev(f, t, c, v)
    ev(f, EV_SYN, 0, 0); f.flush()
def main():
    try:
        f = os.fdopen(os.open(FIFO, os.O_WRONLY | os.O_NONBLOCK), "wb", buffering=0)   # ENXIO: nobody reads (Unity8 has not opened the device)
    except OSError as e:
        sys.exit("ut_tap: " + FIFO + ": " + str(e))
    if sys.argv[1] == "tap":
        x, y = int(sys.argv[2]), int(sys.argv[3])
        frame(f, [(EV_ABS, SLOT, 0), (EV_ABS, TID, 1), (EV_ABS, PX, x), (EV_ABS, PY, y), (EV_KEY, BTN_TOUCH, 1)])
        time.sleep(0.12)
        frame(f, [(EV_ABS, SLOT, 0), (EV_ABS, TID, -1), (EV_KEY, BTN_TOUCH, 0)])
    elif sys.argv[1] == "swipe":
        x1, y1, x2, y2 = map(int, sys.argv[2:6]); ms = int(sys.argv[6]) if len(sys.argv) > 6 else 400; n = 12
        frame(f, [(EV_ABS, SLOT, 0), (EV_ABS, TID, 1), (EV_ABS, PX, x1), (EV_ABS, PY, y1), (EV_KEY, BTN_TOUCH, 1)])
        for i in range(1, n + 1):
            time.sleep(ms / 1000 / n)
            frame(f, [(EV_ABS, PX, x1 + (x2 - x1) * i // n), (EV_ABS, PY, y1 + (y2 - y1) * i // n)])
        frame(f, [(EV_ABS, SLOT, 0), (EV_ABS, TID, -1), (EV_KEY, BTN_TOUCH, 0)])
main()
