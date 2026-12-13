// SPDX-License-Identifier: GPL-3.0-or-later
// selinuxfs transaction files as the kernel answers them (one write per open, EBUSY after; class 0 is a six-field reply).

#define _GNU_SOURCE
#include "../include/aemusel.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <errno.h>
#include <unistd.h>
static int fails;
#define CHECK(c) do { if (!(c)) { printf("FAIL line %d: %s\n", __LINE__, #c); fails++; } else printf("ok   %s\n", #c);} while (0)
static char *slurp(const char *p, size_t *n){FILE*f=fopen(p,"rb");fseek(f,0,SEEK_END);long l=ftell(f);rewind(f);char*b=malloc(l);fread(b,1,l,f);fclose(f);*n=l;return b;}
int main(int argc, char **argv){
  size_t n; char *pol = slurp(argc > 1 ? argv[1] : "tests/policy/mini_aosp_init.bin", &n);
  aemusel_cfg cfg = { .mode = AEMUSEL_ENFORCING };
  aemusel *s = aemusel_new(&cfg);
  aemusel_task_add(s, 1, 0);
  aemusel_fh *h; CHECK(aemusel_fs_open(s,1,"load",1,&h)==0); CHECK(aemusel_fs_write(h,pol,n,0)==(ssize_t)n); aemusel_fs_close(h);
  char b[512]; const char *c="u:r:zygote:s0";
  // context: valid, size returned (no NUL), second write EBUSY, read = canonical + NUL
  CHECK(aemusel_fs_open(s,1,"context",1,&h)==0);
  CHECK(aemusel_fs_read(h,b,sizeof b,0)==0);               /* read before write: empty */
  CHECK(aemusel_fs_write(h,c,strlen(c),0)==(ssize_t)strlen(c));
  CHECK(aemusel_fs_write(h,c,strlen(c),0)==-EBUSY);
  CHECK(aemusel_fs_read(h,b,sizeof b,0)==(ssize_t)strlen(c)+1 && !strcmp(b,c));
  aemusel_fs_close(h);
  // invalid context: EINVAL then EBUSY
  CHECK(aemusel_fs_open(s,1,"context",1,&h)==0);
  CHECK(aemusel_fs_write(h,"u:r:nonesuch:s0",15,0)==-EINVAL);
  CHECK(aemusel_fs_write(h,"u:r:nonesuch:s0",15,0)==-EBUSY);
  CHECK(aemusel_fs_read(h,b,sizeof b,0)==0);
  aemusel_fs_close(h);
  // access, class 0: six fields, nothing allowed; unknown context EINVAL
  CHECK(aemusel_fs_open(s,1,"access",1,&h)==0);
  const char *q="u:r:zygote:s0 u:r:zygote:s0 0";
  CHECK(aemusel_fs_write(h,q,strlen(q),0)==(ssize_t)strlen(q));
  ssize_t r=aemusel_fs_read(h,b,sizeof b-1,0); b[r>0?r:0]=0; printf("reply: %s\n",b);
  unsigned a,dd,aa,ad,sq,fl; CHECK(sscanf(b,"%x %x %x %x %u %x",&a,&dd,&aa,&ad,&sq,&fl)==6 && a==0 && ad==0xffffffffu);
  aemusel_fs_close(h);
  CHECK(aemusel_fs_open(s,1,"access",1,&h)==0);
  q="u:r:nonesuch:s0 u:r:zygote:s0 0";
  CHECK(aemusel_fs_write(h,q,strlen(q),0)==-EINVAL);
  aemusel_fs_close(h);
  printf(fails?"FAILED %d\n":"ALL OK\n",fails); return fails!=0;
}
