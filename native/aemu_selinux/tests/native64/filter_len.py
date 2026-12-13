#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-2.0-or-later
# The seccomp filter of every run64.c must stay under what its jump offsets (u8) and its array allow. This extracts
# install_filter() of each version, builds it for the host with the SELinux daemon on (the longest filter) and prints the
# number of instructions the program would install.
import glob, os, re, subprocess, sys
root = os.path.join(os.path.dirname(os.path.abspath(__file__)), '../../../guest64')
bad = 0
for p in sorted(glob.glob(root + '/[0-9]*/run64.c'), key=lambda x: int(x.split('/')[-2])):
    v = p.split('/')[-2]
    s = open(p, errors='replace').read()
    nr = re.search(r'^enum \{\n    NR_setxattr.*?^\};', s, re.M | re.S).group(0)
    a = s.index('struct bpf {')
    b = s.index('// ----', s.index('static void install_filter'))
    body = s[a:b]
    arr = int(re.search(r'static struct bpf f\[(\d+)\]', body).group(1))
    pre = '''typedef unsigned long u64; typedef long i64; typedef unsigned int u32; typedef unsigned short u16; typedef unsigned char u8;
#include <stdio.h>
#include <stdlib.h>
''' + nr + '''
#define IMAGE_HI 0x20u
#define IMAGE_SPAN 0x00100000u
#define GUESTFS_FCHDIR 128
static int g_vm = 1, g_trace = 2; static struct { int on; } g_se = { 1 };
#define SE64_FD_BASE 3000
#define SE64_NFD 256
static int kf_missing(int x) { return 1; } static int kf_trap_mmap_w(void) { return 1; }
static void die(const char *a, const char *b) { printf("DIE %s\\n", a); exit(1); }
static long sc(long nr, long a, long b, long c, long d, long e, long f) { if (nr == NR_prctl && a == 22) { struct { u16 len; void *f; } *p = (void *)c; printf("%d", p->len); } return 0; }
#define S3(n,a,b,c) sc(n,(long)(a),(long)(b),(long)(c),0,0,0)
#define S5(n,a,b,c,d,e) sc(n,(long)(a),(long)(b),(long)(c),(long)(d),(long)(e),0)
'''
    extra = ''
    for name in set(re.findall(r'\bKF_[A-Z_0-9]+\b', body)): extra += '#define %s 0\n' % name
    for name in set(re.findall(r'\b(GUESTFS_[A-Z_0-9]+|NR_[a-z0-9_]+)\b', body)):
        if name not in nr and name != 'GUESTFS_FCHDIR': extra += '#ifndef %s\n#define %s 999\n#endif\n' % (name, name)
    src = pre + extra + body + '\nint main(){install_filter();return 0;}\n'
    open('/tmp/_filt.c', 'w').write(src)
    r = subprocess.run(['gcc', '-w', '-o', '/tmp/_filt', '/tmp/_filt.c'], capture_output=True, text=True)
    if r.returncode: print(v, 'does not build:', r.stderr[:160]); bad = 1; continue
    n = int(subprocess.run(['/tmp/_filt'], capture_output=True, text=True).stdout.strip() or -1)
    ok = 0 < n <= 250 and n < arr
    print('%s: %d instructions (array %d)%s' % (v, n, arr, '' if ok else '  TOO LONG'))
    bad |= not ok
sys.exit(bad)
