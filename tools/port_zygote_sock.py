#!/usr/bin/env python3
# Added for AEmulator Plus (2026-12-16): ports the API 28 runner's zygote fix (native/guest64/28: run64.c + bclient.c, "unnamed AF_UNIX
# sockets of the engine are /dev/null to zygote") to the other API levels. The text is taken from API 28's own sources, so there is one
# copy to maintain; each block goes in by an exact anchor, and the script stops with an error if an anchor is missing or not unique.
# Usage: port_zygote_sock.py [<tag>...]   (no tag: every level except 28). Idempotent.
#
# Why: zygote (8.0+) fstat()s every descriptor before it forks system_server and aborts on an unnamed AF_UNIX socket ("Unsupported AF_UNIX
# socket (fd=N) with empty path"); the engine's own client sockets (binder threads, GL / camera bridges, logd) are such sockets. For zygote's
# own process only, they now look like /dev/null (fstat, readlink of /proc/self/fd/N). Levels before 8.0 get it too: nothing there asks,
# and the hooks only act in a process started with --zygote.
import os, re, sys
HERE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "native", "guest64")

def rd(p): return open(p, encoding="utf-8").read()
def wr(p, s): open(p, "w", encoding="utf-8").write(s)

def between(s, start, end, what, include_end=False):
    i = s.find(start)
    if i < 0 or s.count(start) != 1: raise SystemExit(f"28: start of '{what}' not found once")
    j = s.find(end, i)
    if j < 0: raise SystemExit(f"28: end of '{what}' not found")
    return s[i:(j + len(end)) if include_end else j]

def insert(s, anchor, block, what, tag, after=False):
    n = s.count(anchor)
    if n != 1: raise SystemExit(f"{tag}: anchor '{what}' matched {n} times (need 1)")
    i = s.index(anchor) + (len(anchor) if after else 0)
    return s[:i] + block + s[i:]

def blocks():
    r = rd(os.path.join(HERE, "28", "run64.c")); b = rd(os.path.join(HERE, "28", "bclient.c"))
    return dict(
        decl=between(r, "static int g_zygote_pid;", "\n", "decl", True),
        funcs=between(r, "// Added for AEmulator Plus (2026-12-15): zygote (8.0+) fstat()s", "static long trap(long nr, long *a, void *uc) {", "functions"),
        fstat=between(r, "            // 2026-12-15: an unnamed socket of the engine in zygote's descriptor table", "\n            }\n", "fstat hook", True),
        readlink=between(r, "        // 2026-12-15: zygote asks what each descriptor is", "\n        }\n", "readlink hook", True),
        main=between(r, "    // Added for AEmulator Plus (2026-12-15): which process is the zygote", "break; }\n\n", "main", True),
        bclient=between(b, "// Added for AEmulator Plus (2026-12-15): a per-thread connection to the daemon", "static const char *sock_for_fd(int fd) {", "bclient"),
    )

FSTAT_ANCHOR = ("            if (g_logpipe && (st->st_mode & 0170000) == 0010000 && (st->st_ino == g_logino || st->st_ino == g_inino) && st->st_dev == g_logdev) {\n"
                "                st->st_mode = 0020666; st->st_rdev = 0x103;\n            }\n")
READLINK_ANCHOR = '        if (g_logpipe && pre(P(1), "/proc/") && pre(t, "pipe:")) { memcpy(t, "/dev/null", 10); r = 9; }\n'

def port(tag, B):
    rp = os.path.join(HERE, tag, "run64.c"); bp = os.path.join(HERE, tag, "bclient.c")
    r = rd(rp); b = rd(bp)
    if "g_zygote_pid" in r: print(tag, "already ported"); return
    ms = list(re.finditer(r"(?m)^static int g_logpipe;[^\n]*\n", r))                  # the declaration goes after this line
    if len(ms) != 1: raise SystemExit(f"{tag}: anchor 'g_logpipe' matched {len(ms)} times (need 1)")
    r = r[:ms[0].end()] + B["decl"] + r[ms[0].end():]
    r = insert(r, "static long trap(long nr, long *a, void *uc) {", B["funcs"], "trap()", tag)
    r = insert(r, FSTAT_ANCHOR, B["fstat"], "fstat hook", tag, after=True)
    r = insert(r, READLINK_ANCHOR, B["readlink"], "readlink hook", tag, after=True)
    r = insert(r, "    vm_exe_put();", B["main"], "vm_exe_put()", tag)
    b = insert(b, "static const char *sock_for_fd(int fd) {", B["bclient"], "sock_for_fd()", tag)
    wr(rp, r); wr(bp, b)
    print(tag, "ported")

B = blocks()
tags = sys.argv[1:] or sorted(d for d in os.listdir(HERE) if d.isdigit() and d != "28")
for t in tags:
    if t == "28": continue
    port(t, B)
