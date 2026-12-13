# aemu_selinux: a policy-driven SELinux "kernel" for every engine

Real SELinux lives in the kernel and cannot run on the phone. Android's userspace does not care *who* answers, only
*what* is answered. This library answers it from the firmware's own binary policy, so nothing has to be patched out of
`libselinux`, `init`, `servicemanager`, `installd` or the xattr calls.

Decisions come from **libsepol** (LGPL-2.1+, vendored in `third_party/libsepol`, see its `PATCHES.md`): the same
policydb reader and security-server logic (type enforcement, conditionals, MLS, constraints, validatetrans, bounds,
role/user rules, `type_transition`, genfs/fs_use). The one addition is `filename_trans` (name based transitions).

## What exists

| Kernel surface | Here |
|---|---|
| `/sys/fs/selinux/*` | `aemusel_fs_*`: `load enforce context access create relabel user member validatetrans checkreqprot policyvers mls deny_unknown reject_unknown status policy booleans/ commit_pending_bools class/ policy_capabilities/ initial_contexts/ avc/ ss/ null`, kernel formats, `security:*` permission checks by the calling task |
| `/proc/<pid>/attr/{current,exec,fscreate,keycreate,sockcreate,prev}` | `aemusel_task_get/set` incl. `process:setcurrent/dyntransition/setexec/...` checks |
| fork / execve | `aemusel_task_add`, `aemusel_task_exec`: `setexeccon` or `type_transition`, `process:transition`, `file:entrypoint`, `execute_no_trans` |
| `security.selinux` xattr (+ other `security.*`/`user.*`) | `aemusel_inode_label/set_label/xattr_*`: stored per inode (persistent), else `file_contexts`, else `fs_use`/`genfscon`, else `unlabeled`; `relabelfrom/relabelto` checks |
| labels of new files | `aemusel_inode_create_label`: fscreate or `type_transition` (with name), `dir:add_name/search`, `create` |
| `SO_PEERSEC` contexts | `aemusel_socket_label` (+ `aemusel_socket_class`) |
| ioctl xperms | `aemusel_ioctl_allowed` |
| `avc:  denied  { ... } for ...` | `cfg.log` callback; permissive types and `enforce` honoured |

`enforce` reads back what the guest wrote. `cfg.force_permissive` makes every decision carry
`SELINUX_AVD_FLAGS_PERMISSIVE`, exactly how the kernel tells userspace "this domain is permissive", so userspace AVCs
(`property_service`, `servicemanager`, ...) log denials but allow, while the guest still believes it is enforcing.

## The daemon

`build/aemuseld --sock PATH --mode permissive|enforcing|disabled [--policy F] [--label-store F] [--file-contexts F]...`
owns one instance for the whole boot; every engine/guest process talks to it over the unix socket
(`aemusel_client_open(PATH)` from `libaemusel_client.a`, which has the **same API** as `aemusel.h` and needs no libsepol).
A forked process opens its own connection. The status page is one shared file mapped by every client, so
`selinux_status_*` sees `setenforce`/policy loads live. `aemusel_serve_thread()` runs the same server inside an app
process if a separate executable cannot be started. Wire format: `src/aemusel_wire.h`.

## Modes (VM setting "SELinux", OS behavior)

`AEMUSEL_PERMISSIVE` (default; the policy is loaded and consulted, nothing is ever denied, the guest may even
`setenforce 1` and reads it back), `AEMUSEL_ENFORCING` (real denials), `AEMUSEL_DISABLED` (no selinuxfs, no labels,
policy loads refused: a kernel without SELinux). The engine also passes `androidboot.selinux=<mode>` on the guest's
command line (`SelinuxMode.bootArg`; none for disabled).

## Tests (`tests/run.sh`; `QEMU=... tests/qemu/run.sh` and `tests/native64/run.sh` for the engines; `DAEMON="qemu-aarch64 libaemuseld"` runs them against the arm64 build)

* `test_core.c`: the API directly, against `tests/policy/mini.conf` (an Android-shaped policy compiled with checkpolicy).
* `test_rpc.c`: the daemon with several processes, forking, the shared status page and the three modes; and the
  libselinux test below is run a second time with every call going through the daemon.
* `tests/qemu/run.sh`: the patched `qemu-arm` (built from QEMU 8.2.4 with the fork's patches, `--disable-attr`) runs a static
  32-bit ARM guest program against the daemon in both modes: classes/booleans directories, the status page, decisions,
  file labels from file_contexts, xattr relabel denied/allowed, SO_PEERSEC, setcon, fork inheritance, and the domain
  transition (and the 126 on a denied exec) of each program's file label.
* `tests/native64/run.sh`: `guest64/selinux64.h` (the freestanding client of the native engine) built for the host with its
  aarch64 system call numbers mapped, against the daemon in both modes: attr files, selinuxfs files, the status page
  passed as a descriptor, xattrs by path and by descriptor, SO_PEERSEC, setcon, fork, the reserved descriptor range.
* `test_libselinux.c` + `preload.c`: **the stock libselinux** (`getcon/setcon`, `security_compute_*`, `selinux_status_*`,
  booleans, `lsetfilecon`, ...) talking to this library through an `LD_PRELOAD` glue that does what an engine's syscall
  layer does. `preload.c` is the reference for which guest operations an engine has to forward.

## What an engine has to forward (see INTEGRATION.md)

Done: the qemu-user engines (patch `0113-selinux-daemon.patch`, `src/guest_selinux.c` of the qemu fork: the 32-bit ARM
and the x86 targets share it), and `GuestVm` starts `aemuseld` with the VM's `selinuxMode` (`SelinuxDaemon.kt`).
With the daemon the firmware's own libselinux runs unpatched (`TreeFixer.selinuxOff` puts the stock one back); the
`libaemuxattr.so` shim already tries the real call first and only emulates on ENOSYS, so it is transparent.

The native arm64 engine too (`guest64/selinux64.h`, hooked into all sixteen `guest64/*/run64.c`; the daemon's `--tree DIR`
keeps the placeholders of selinuxfs' directories in the image). Its trap handler answers selinuxfs files, `/proc/<pid>/attr/*`,
the security.* xattrs (path and descriptor calls), SO_PEERSEC and statfs of selinuxfs from the daemon, and applies the domain
transition of a program at its start. The descriptors of those files are memfds in a reserved range
(`SE64_FD_BASE`..+256) that the seccomp filter traps for read/write only; `tests/native64/filter_len.py` checks that the filter
of every version stays within its limits. **A 32-bit program on the native engine runs in qemu without the daemon** (its
libselinux keeps reporting "disabled"); giving that qemu the daemon needs its socket path to be translated by the runner.

Not done: labels at file creation (files nobody labelled get the restorecon label), the kernel's per-syscall checks, and
Android 8 - 9's split CIL policy (only a binary policy is read: `sepol`, `precompiled_sepolicy`).

`libaemuseld.so` is a static musl executable (`build-zig.sh`), so it needs nothing from the phone; `build-android.sh` builds it
with the NDK instead.

## Licence

GPL-3.0-or-later for the code here; `third_party/libsepol` is LGPL-2.1-or-later (its own `LICENSE`).
The Linux kernel's own security-server sources are GPL-2.0-only and are **not** used (they cannot be combined with
GPL-3.0); only the documented binary policy and selinuxfs formats were taken from them as a reference.
