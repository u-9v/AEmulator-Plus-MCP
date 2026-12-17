/* AEmulator Plus, 2026-12-15: the interface ioctls of CastOS's guest0, preloaded with caststubs.c. GPL-3.0.
 *
 * The translator answers netlink for the guest's one interface (guest0, 10.0.2.15) but passes ioctl to the phone, which has
 * no such interface: cast_shell asks for the address / MAC / flags of its primary netif that way (net_util.cc: "Could not get
 * IP address for netif: guest0", MAC 00:00:00:00:00:00) and then never leaves the setup state. Answered here, for this one
 * name, the same values as the netlink side. Everything else, SIOCGIWNAME included (guest0 is not wireless), goes on. */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <dlfcn.h>
#include <errno.h>
#include <netinet/in.h>
#include <stdarg.h>
#include <string.h>
#include <sys/socket.h>

#define EXPORT __attribute__((visibility("default")))
#define NAME "guest0"

/* (ARM 32-bit struct ifreq: name[16] and a 16-byte union) */
struct req { char name[16]; union { struct sockaddr sa; short flags; int ival; char raw[16]; } u; };

static void inet(struct sockaddr *sa, uint32_t addr_be)
{
    struct sockaddr_in *in = (struct sockaddr_in *)sa;
    memset(sa, 0, sizeof(*sa));
    in->sin_family = AF_INET;
    in->sin_addr.s_addr = addr_be;
}

/* if_nametoindex / if_indextoname ask the kernel through ioctl INSIDE libc (not through the PLT, so the ioctl above never sees them):
 * the firmware got index 0 for guest0 ("Matching guest0 ifindex 0") and its SSDP / mDNS multicast joins failed with "No such device" */
EXPORT unsigned int if_nametoindex(const char *name)
{
    static unsigned int (*real)(const char *);
    if (name && !strcmp(name, NAME)) return 1;
    if (!real) real = dlsym(RTLD_NEXT, "if_nametoindex");
    return real(name);
}
EXPORT char *if_indextoname(unsigned int index, char *name)
{
    static char *(*real)(unsigned int, char *);
    if (index == 1) { strcpy(name, NAME); return name; }
    if (!real) real = dlsym(RTLD_NEXT, "if_indextoname");
    return real(index, name);
}

EXPORT int ioctl(int fd, unsigned long request, ...)
{
    static int (*real)(int, unsigned long, ...);
    va_list ap; va_start(ap, request); void *arg = va_arg(ap, void *); va_end(ap);
    if (!real) real = dlsym(RTLD_NEXT, "ioctl");
    struct req *r = arg;
    if (r && request >= 0x8910 && request <= 0x8940 && !strncmp(r->name, NAME, sizeof(NAME))) {
        switch (request) {
        case 0x8915: inet(&r->u.sa, htonl(0x0a00020f)); return 0;           /* SIOCGIFADDR     10.0.2.15 */
        case 0x891b: inet(&r->u.sa, htonl(0xffffff00)); return 0;           /* SIOCGIFNETMASK  255.255.255.0 */
        case 0x8919: inet(&r->u.sa, htonl(0x0a0002ff)); return 0;           /* SIOCGIFBRDADDR  10.0.2.255 */
        case 0x8927: {                                                      /* SIOCGIFHWADDR   (qemu's default OUI) */
            static const unsigned char mac[6] = { 0x52, 0x54, 0x00, 0x12, 0x34, 0x56 };
            memset(&r->u, 0, sizeof(r->u)); r->u.sa.sa_family = 1;          /* ARPHRD_ETHER */
            memcpy(r->u.sa.sa_data, mac, 6);
            return 0;
        }
        case 0x8913: r->u.flags = 0x1 | 0x2 | 0x40 | 0x1000; return 0;      /* SIOCGIFFLAGS UP|BROADCAST|RUNNING|MULTICAST */
        case 0x8933: r->u.ival = 1; return 0;                               /* SIOCGIFINDEX */
        case 0x8921: r->u.ival = 1500; return 0;                            /* SIOCGIFMTU */
        default: break;
        }
    }
    return real(fd, request, arg);
}
