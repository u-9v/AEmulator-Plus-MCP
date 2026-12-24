#!/bin/sh
# Runs the x86 / x86-64 translators on a PC (qemu-aarch64-static, gcc with -m32) and checks the guest's num_threads in
# /proc/self/stat: alone, with 11 more threads, in a fork child and after thread churn. From the checkout root.
set -e
J=$PWD/app/src/main/jniLibs/arm64-v8a
W=$(mktemp -d); trap 'rm -rf "$W"' EXIT
cat > "$W/t.c" <<'EOT'
#include <stdio.h>
#include <pthread.h>
#include <unistd.h>
#include <string.h>
#include <sys/wait.h>
static volatile int stop;
static int threads(void){char b[1024]={0};FILE*f=fopen("/proc/self/stat","r");fread(b,1,1023,f);fclose(f);
 char*p=strrchr(b,')')+1;int v=-1;for(int i=3;i<=20;i++){while(*p==' ')p++; if(i==20)sscanf(p,"%d",&v); while(*p&&*p!=' ')p++;}return v;}
static void*w(void*a){while(!stop)usleep(1000);return 0;}
static void*s(void*a){return 0;}
int main(void){pthread_t t[11];int ok=1;
#define C(x) do{int g=threads();printf("%d(want %d) ",g,x);if(g!=x)ok=0;}while(0)
 C(1);for(int i=0;i<11;i++)pthread_create(&t[i],0,w,0);C(12);
 if(!fork()){C(1);fflush(stdout);_exit(!ok);}int st;wait(&st);if(st)ok=0;
 stop=1;for(int i=0;i<11;i++)pthread_join(t[i],0);usleep(100000);C(1);
 for(int i=0;i<300;i++){pthread_t q;pthread_create(&q,0,s,0);pthread_detach(q);threads();}usleep(300000);C(1);
 puts(ok?"PASS":"FAIL");return !ok;}
EOT
for p in x86_64:-m64 i386:-m32; do
    n=libqemu_${p%:*}.so
    gcc ${p#*:} -static -O1 -pthread "$W/t.c" -o "$W/t"
    cp "$J/$n" "$W/$n"; chmod +x "$W/$n"
    printf '%s: ' "$n"; qemu-aarch64-static "$W/$n" "$W/t"
done
