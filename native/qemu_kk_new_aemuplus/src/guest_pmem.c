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

/* The stand-in node behind fd: a regular file named dev/pmem*. RTC ioctls use the same magic 'p', hence the check. */
static bool pmem_node(int fd, struct stat *st)
{
    char link[64], path[PATH_MAX];
    const char *name;
    ssize_t n;

    if (fstat(fd, st) != 0 || !S_ISREG(st->st_mode)) {
        return false;
    }
    snprintf(link, sizeof(link), "/proc/self/fd/%d", fd);
    n = readlink(link, path, sizeof(path) - 1);
    if (n <= 0) {
        return false;
    }
    path[n] = 0;
    name = strrchr(path, '/');
    return name && name - path >= 4 && !strncmp(name - 4, "/dev/pmem", 9);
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

    if ((cmd >> 8) != 0x400470u || !pmem_node(fd, &st)) {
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
    default:
        *ret = -TARGET_ENOTTY;
        break;
    }
    return true;
}
