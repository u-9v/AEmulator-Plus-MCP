/*
 * The PMEM driver's ioctls for the files that stand in for /dev/pmem*.
 *
 * Android 1.x-2.x SurfaceFlinger serves GPU surfaces from /dev/pmem_gpu0|1: a master heap, and sub-heaps made by opening
 * the device again and PMEM_CONNECT-ing the new descriptor to the master. Here the node is a regular file, so every open
 * of it already maps the same pages and only the ioctls are missing ("PMEM_CONNECT failed (Not a typewriter)",
 * "MemoryDealer: couldn't map", then "Out of memory" for the surface).
 *
 * No state is kept: the file behind the descriptor says everything, so dup, fork and descriptors received over binder
 * work without tracking. Not emulated: PMEM_MAP / PMEM_UNMAP do not hide anything, and the "physical" address is made
 * up, good only for code that hands it back to software.
 */
#include "qemu/osdep.h"
#include "qemu.h"
#include "user-internals.h"
#include "guest_pmem.h"

#define PMEM_GET_PHYS       0x40047001u
#define PMEM_MAP            0x40047002u
#define PMEM_GET_SIZE       0x40047003u
#define PMEM_UNMAP          0x40047004u
#define PMEM_ALLOCATE       0x40047005u
#define PMEM_CONNECT        0x40047006u
#define PMEM_GET_TOTAL_SIZE 0x40047007u

/*
 * A stand-in is any regular file. Its path is not checked: a name read back from /proc/self/fd can differ from the one
 * the guest opened (a linked node), and no filesystem gives these request numbers a meaning on a regular file.
 */
static bool pmem_node(int fd, struct stat *st)
{
    return fstat(fd, st) == 0 && S_ISREG(st->st_mode);
}

/* struct pmem_region { unsigned long offset, len; } of the 32-bit guest */
static abi_long put_region(abi_long arg, uint32_t offset, uint32_t len)
{
    if (put_user_u32(offset, arg) || put_user_u32(len, arg + 4)) {
        return -TARGET_EFAULT;
    }
    return 0;
}

bool guest_pmem_ioctl(int fd, uint32_t cmd, abi_long arg, abi_long *ret)
{
    struct stat st, master;
    uint32_t size;

    if (cmd < PMEM_GET_PHYS || cmd > PMEM_GET_TOTAL_SIZE) {
        return false;
    }
    if (!pmem_node(fd, &st)) {
        /* the RTC shares these numbers, so leave the request alone, but say so in the service's log */
        fprintf(stderr, "qemu: pmem request 0x%x on fd %d, which is not a regular file\n", cmd, fd);
        return false;
    }
    size = st.st_size;
    switch (cmd) {
    case PMEM_CONNECT:  /* the argument is the master's descriptor, not a pointer */
        *ret = pmem_node((int)arg, &master) && master.st_dev == st.st_dev && master.st_ino == st.st_ino
               ? 0 : -TARGET_EINVAL;
        break;
    case PMEM_MAP:
    case PMEM_UNMAP: {
        uint32_t offset, len;
        if (get_user_u32(offset, arg) || get_user_u32(len, arg + 4)) {
            *ret = -TARGET_EFAULT;
        } else {
            *ret = offset <= size && len <= size - offset ? 0 : -TARGET_EINVAL;
        }
        break;
    }
    case PMEM_GET_PHYS:  /* one fixed range per node, so that offsets into it stay consistent */
        *ret = put_region(arg, 0x30000000u + ((uint32_t)(st.st_ino & 0x3f) << 24), size);
        break;
    case PMEM_GET_SIZE:
    case PMEM_GET_TOTAL_SIZE:
        *ret = put_region(arg, 0, size);
        break;
    case PMEM_ALLOCATE:  /* the file already has its size */
        *ret = 0;
        break;
    default:  /* unreachable: the range was checked above */
        *ret = -TARGET_ENOTTY;
        break;
    }
    return true;
}
