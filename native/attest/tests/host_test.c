/* Host test: builds a certificate with a software-only KeyDescription and signs it through the preloaded hook. */
#include <stdio.h>
#include <stdlib.h>
typedef struct X509 X509; typedef struct KEY KEY;
extern X509 *X509_new(void); extern int X509_set_pubkey(X509 *, KEY *); extern int X509_sign(X509 *, KEY *, const void *);
extern KEY *EVP_PKEY_Q_keygen(void *, const char *, const char *, ...); extern const void *EVP_sha256(void);
extern void *OBJ_txt2obj(const char *, int); extern void *ASN1_OCTET_STRING_new(void);
extern int ASN1_STRING_set(void *, const void *, int); extern void *X509_EXTENSION_create_by_OBJ(void **, void *, int, void *);
extern int X509_add_ext(X509 *, void *, int); extern int X509_verify(X509 *, KEY *); extern int i2d_X509(X509 *, unsigned char **);
extern void *X509_get_subject_name(X509 *); extern int X509_set_issuer_name(X509 *, void *); extern void *X509_getm_notBefore(X509 *);
extern void *X509_getm_notAfter(X509 *); extern void *X509_gmtime_adj(void *, long);
int main(int argc, char **argv) {
    /* version 3, software, km 4, software, challenge, id, sw{[701]}, tee{[702] 0, [705] 1} */
    static const unsigned char d[] = { 0x30,0x2a, 2,1,3, 10,1,0, 2,1,4, 10,1,0, 4,1,'c', 4,0,
        0x30,0x07, 0xbf,0x85,0x3d,0x03,2,1,9,
        0x30,0x0e, 0xbf,0x85,0x3e,0x03,2,1,0, 0xbf,0x85,0x41,0x03,2,1,1 };
    KEY *k = EVP_PKEY_Q_keygen(0, 0, "EC", "P-256");
    X509 *x = X509_new(); X509_set_pubkey(x, k); X509_set_issuer_name(x, X509_get_subject_name(x));
    X509_gmtime_adj(X509_getm_notBefore(x), 0); X509_gmtime_adj(X509_getm_notAfter(x), 100000);
    void *os = ASN1_OCTET_STRING_new(); ASN1_STRING_set(os, d, sizeof d);
    X509_add_ext(x, X509_EXTENSION_create_by_OBJ(0, OBJ_txt2obj("1.3.6.1.4.1.11129.2.1.17", 1), 0, os), -1);
    if (X509_sign(x, k, EVP_sha256()) <= 0 || X509_verify(x, k) != 1) return 1;
    unsigned char *der = 0; int n = i2d_X509(x, &der);
    fwrite(der, 1, n, stdout); return 0;
}
