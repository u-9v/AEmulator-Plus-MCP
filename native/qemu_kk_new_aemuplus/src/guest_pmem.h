#ifndef GUEST_PMEM_H
#define GUEST_PMEM_H

/* true when fd is a /dev/pmem* stand-in and cmd a PMEM request: *ret is then the syscall result */
bool guest_pmem_ioctl(int fd, uint32_t cmd, abi_long arg, abi_long *ret);

#endif
