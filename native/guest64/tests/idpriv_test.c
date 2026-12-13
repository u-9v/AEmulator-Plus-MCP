// Host test of idpriv.h (who may change ids, the SELinux context an app shows):  gcc -w -o /tmp/idpriv_test tests/idpriv_test.c && /tmp/idpriv_test
#include <stdio.h>
#include <string.h>
#include <stdlib.h>
typedef unsigned long long u64;
#define NR_getpid 172
#define S0(n) 4242L
int g_uid = 10592, g_gid = 10592;
#include "../idpriv.h"

#define CHECK(c) do { if (!(c)) { printf("FAIL line %d: %s\n", __LINE__, #c); exit(1); } } while (0)

int main(void) {
    char b[96];
    // the label the detector saw on the app's own pty: c80,c258,c512,c768 for uid 10592
    CHECK(idp_context(b, 10592, 0) && !strcmp(b, "u:r:untrusted_app:s0:c80,c258,c512,c768\n"));
    CHECK(idp_context(b, 10592, 1) && !strcmp(b, "u:r:app_zygote:s0:c512,c768\n"));
    CHECK(idp_context(b, 90001, 0) && !strcmp(b, "u:r:isolated_app:s0:c512,c768\n"));
    CHECK(idp_context(b, 1010100, 0) && !strcmp(b, "u:r:untrusted_app:s0:c100,c256,c522,c768\n"));
    CHECK(idp_context(b, 1000, 0) == 0 && idp_context(b, 0, 0) == 0);          // not an app: the legacy context stays
    // own context through every spelling of the path
    g_uid = 10592;
    CHECK(idp_attr_line(b, "/proc/self/attr/current") == 40 && strstr(b, "untrusted_app"));
    CHECK(idp_attr_line(b, "/proc/thread-self/attr/current") == 40 && strstr(b, "untrusted_app"));
    CHECK(idp_attr_line(b, "/proc/4242/attr/current") == 40 && strstr(b, "untrusted_app"));
    g_uid = 0;
    CHECK(idp_attr_line(b, "/proc/self/attr/current") == 10 && !strcmp(b, "u:r:su:s0\n"));
    CHECK(idp_attr_line(b, "/proc/1/attr/current") == 10 && !strcmp(b, "u:r:su:s0\n"));     // another process, ids not known

    // a zygote child (still root): may set anything; then its capset() asks for no capabilities (a plain app)
    g_uid = 0;
    CHECK(idp_ok3(0, 0, 0, 10100, 10100, 10100));
    unsigned none[6] = { 0 };
    idp_capset(0, none);
    g_uid = 10100;
    CHECK(!idp_priv(10100));
    CHECK(!idp_ok3(10100, 10100, 10100, 10000, -1, -1));            // setresuid(10000): EPERM
    CHECK(!idp_ok3(10100, 10100, 10100, -1, 10000, -1));
    CHECK(!idp_ok3(10100, 10100, 10100, 0, 0, 0));
    CHECK(idp_ok3(10100, 10100, 10100, 10100, 10100, 10100));       // its own ids: fine
    CHECK(idp_ok3(10100, 10100, 10100, -1, -1, -1));
    // and it can never take the capability back
    unsigned want[6] = { 0xc0, 0xc0, 0xc0, 0, 0, 0 };               // CAP_SETUID | CAP_SETGID
    idp_capset(10100, want);
    CHECK(!idp_priv(10100));

    // an app zygote: root child -> setresuid(app) -> capset(SETUID|SETGID): may start its isolated children
    g_idp_perm = -1; g_idp_setid_cap = 0;
    CHECK(idp_ok3(0, 0, 0, 10200, 10200, 10200));
    idp_capset(0, want);
    CHECK(idp_priv(10200) && idp_ok3(10200, 10200, 10200, 90001, 90001, 90001));
    CHECK(idp_context(b, 10200, g_idp_setid_cap) && strstr(b, "app_zygote"));
    // system services (uid < 10000) are not restricted
    g_idp_perm = -1; g_idp_setid_cap = 0;
    CHECK(idp_ok3(1000, 1000, 1000, 1013, 1013, 1013));
    printf("idpriv ok\n");
    return 0;
}
