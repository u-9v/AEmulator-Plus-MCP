# Wiring aemusel into an engine

One `aemusel` per boot, shared by every guest process. Engines that run each guest process as its own host process
(qemu-user, aemu64) need it in a place they all reach: a small daemon (`aemusel` linked into it, one unix socket,
requests = the calls below) or a shared-memory instance. The engine keeps the guest-pid -> host-pid mapping.

| Guest event | Call |
|---|---|
| process start (pid 1) / fork, clone | `aemusel_task_add(pid, parent)` |
| exit | `aemusel_task_del(pid)` |
| execve(path) | `aemusel_inode_label(path)` for the file's label, then `aemusel_task_exec(pid, label, flags, &newctx)`; deny -> `EACCES` |
| open/read/write/mmap/stat/readdir under `/sys/fs/selinux` | `aemusel_fs_*` (status page: give the engine's shared mapping with `aemusel_set_status_page`) |
| open of `/proc/{self,thread-self,<pid>,self/task/<t>}/attr/<name>` | `aemusel_task_get/set` |
| `statfs("/sys/fs/selinux")` | `f_type = 0xf97cff8c`; `statvfs` not read-only; `/proc/filesystems` lists `selinuxfs` |
| `(l/f)getxattr/(l/f)setxattr/listxattr/removexattr` with `security.*` | `aemusel_xattr_*`, `aemusel_inode_label/set_label` (dev/ino from a host `stat`) |
| creat/mkdir/symlink/mknod/bind(AF_UNIX path) | `aemusel_inode_create_label(pid, parent_label, mode, name)`, then store it with `aemusel_inode_set_label` as the kernel did |
| unlink of last link, rename over a file | `aemusel_inode_forget(dev, ino)` |
| `socket()` | `aemusel_socket_label` (keep it with the socket; `SO_PEERSEC` returns the peer's) |
| boot | `aemusel_load_file_contexts()` for `plat/vendor/odm/product_file_contexts` found in the image |

Once these are forwarded, the following workarounds can be deleted: `TreeFixer.selinuxOff`/`ElfPatch.returnZero` on
libselinux, `xattrshim`, the fixed label in `aemushim*.c`, the "everything allowed" answers in `guest_selinux.c` /
`run64.c`.
