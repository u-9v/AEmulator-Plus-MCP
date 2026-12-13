// SPDX-License-Identifier: GPL-2.0-or-later
// Added for AEmulator Plus (2026-12-10): the state of selinux64.h, declared early because do_exec passes it on to the children.
#ifndef SELINUX64_STATE_H
#define SELINUX64_STATE_H
static struct {
    int on;                         /* daemon mode */
    int mode;                       /* 0 permissive, 1 enforcing (informational) */
    char sock[108];
    int fd, cpid;                   /* the connection and the process it was opened in */
    int pid;                        /* the process this image's task was registered for (0: not yet) */
    int lock;
    int sfd;                        /* the daemon's status page */
} g_se = { 0, 0, { 0 }, -1, 0, 0, 0, -1 };
#endif
