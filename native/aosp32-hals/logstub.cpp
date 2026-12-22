#include <cstdio>
#include <cstdlib>
extern "C" {
int __android_log_bwrite(int,const void*,size_t){return 0;}
int __android_log_security_bwrite(int,const void*,size_t){return 0;}
int __android_log_stats_bwrite(int,const void*,size_t){return 0;}
int __android_log_get_minimum_priority(){return 3;}
int __android_log_buf_print(int,int,const char*,const char*,...){return 0;}
void __android_log_assert(const char*c,const char*,const char*f,...){fprintf(stderr,"assert %s %s\n",c?c:"",f?f:"");abort();}
}
