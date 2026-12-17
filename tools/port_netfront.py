#!/usr/bin/env python3
# Added for AEmulator Plus (2026-12-15): lets the HTTP debugger / SOCKS5 proxy (host-side "front" doors, AEMU64_NETFRONT=1) work
# together with the emulated VPN. Four edits to every native/guest64/<api>/run64.c, by anchor lines. Usage: port_netfront.py [<tag>...]
# (no tag: all). Idempotent; stops with an error if an anchor is missing or not unique.
#
# Before: with the VPN hub configured (AEMU64_TUNFLAG set) a connect()/sendto() went to the hub's doors while a tunnel was up and
# STRAIGHT OUT otherwise, so the debugger's / proxy's doors (the same AEMU64_NETDBG / AEMU64_NETDNS) were never used.
# After, with AEMU64_NETFRONT=1: tunnel up -> the hub path as before (tunemu.h calls nh_connect, whose doors are now the front's,
# which hands the connection to the hub); tunnel down -> nh_connect (the front's doors, which dial out directly or through SOCKS5).
# Without AEMU64_NETFRONT nothing changes.
import re, sys, os
HERE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "native", "guest64")
MARK = "Added for AEmulator Plus (2026-12-15)"

def once(s, pat, what):
    n = len(re.findall(pat, s))
    if n != 1: raise SystemExit(f"anchor '{what}' matched {n} times (need 1)")

def port(tag):
    path = os.path.join(HERE, tag, "run64.c")
    s = open(path, encoding="utf-8").read()
    if "g_netfront" in s: print(tag, "already ported"); return
    # 1. declaration
    pat = r"(?m)^static char g_tunflag\[300\];[^\n]*\n"; once(s, pat, "g_tunflag decl")
    s = re.sub(pat, lambda m: m.group(0) + f"static int g_netfront;          // {MARK}: AEMU64_NETFRONT=1: AEMU64_NETDBG / AEMU64_NETDNS are the host's front doors (they hand a connection to the hub themselves while a tunnel is up)\n", s, 1)
    # 2. handed on to children
    pat = r"(?m)^    if \(g_tunflag\[0\]\) \{ memcpy\(e_tunflag[^\n]*\n"; once(s, pat, "exec env tunflag")
    s = re.sub(pat, lambda m: m.group(0) + '    { static char e_nf[] = "AEMU64_NETFRONT=1"; if (g_netfront) *a++ = e_nf; }\n', s, 1)
    # 3. read at start-up
    pat = r'(?m)^    if \(\(r = env_get\(envp, "AEMU64_TUNFLAG"\)\)[^\n]*\n'; once(s, pat, "env_get TUNFLAG")
    s = re.sub(pat, lambda m: m.group(0) + '    if ((r = env_get(envp, "AEMU64_NETFRONT"))) g_netfront = r[0] == \'1\';\n', s, 1)
    # 4. connect / sendto
    old = "long hr = g_tunflag[0] ? tun_connect(a[0], (const void *)a[1], (u64)a[2]) : nh_connect(a[0], (const void *)a[1], (u64)a[2]);"
    once(s, re.escape(old), "connect")
    s = s.replace(old, "long hr = tun_capture_active() ? tun_connect(a[0], (const void *)a[1], (u64)a[2]) : (g_tunflag[0] && !g_netfront) ? NH_PASS : nh_connect(a[0], (const void *)a[1], (u64)a[2]);", 1)
    old = "long hr = g_tunflag[0] ? tun_sendto(a) : nh_sendto(a);"
    once(s, re.escape(old), "sendto")
    s = s.replace(old, "long hr = tun_capture_active() ? tun_sendto(a) : (g_tunflag[0] && !g_netfront) ? NH_PASS : nh_sendto(a);", 1)
    open(path, "w", encoding="utf-8").write(s)
    print(tag, "ported")

tags = sys.argv[1:] or sorted(d for d in os.listdir(HERE) if d.isdigit())
for t in tags: port(t)
