// SPDX-License-Identifier: GPL-2.0-or-later
// socket(2) arguments -> SELinux class name (policy without extended_socket_class). Shared by core and client.
#include "../include/aemusel.h"
#include <sys/socket.h>
#include <linux/netlink.h>

const char *aemusel_socket_class(aemusel *s, int domain, int type, int protocol)
{
    int t = type & 0xf;
    (void)s; (void)protocol;
    switch (domain) {
    case AF_UNIX:
        return t == SOCK_STREAM ? "unix_stream_socket" : t == SOCK_DGRAM || t == SOCK_SEQPACKET ? "unix_dgram_socket" : "socket";
    case AF_INET: case AF_INET6:
        if (t == SOCK_STREAM) return "tcp_socket";
        if (t == SOCK_DGRAM) return "udp_socket";
        if (t == SOCK_RAW) return "rawip_socket";
        return "socket";
    case AF_NETLINK:
        switch (protocol) {
        case 0: return "netlink_route_socket";
        case 6: return "netlink_firewall_socket";
        case 9: return "netlink_audit_socket";
        case 10: return "netlink_nflog_socket";
        case 11: return "netlink_xfrm_socket";
        case 12: return "netlink_selinux_socket";
        case 15: return "netlink_kobject_uevent_socket";
        default: return "netlink_socket";
        }
    case AF_PACKET: return "packet_socket";
    default: return "socket";
    }
}

