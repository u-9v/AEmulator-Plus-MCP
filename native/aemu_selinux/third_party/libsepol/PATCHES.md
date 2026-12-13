# Changes to the vendored libsepol (3.5, LGPL-2.1-or-later)

- `src/services.c`: `sepol_compute_sid()` takes the name of the new object and applies `filename_trans`
  rules (`type_transition ... "name"`) the way the kernel's security server does;
  new `sepol_transition_sid_name()` (declared in `include/sepol/policydb/services.h`).

- `cil/` (added 2026-12-11): the CIL compiler of the same release, unchanged, to compile a split policy. `cil_lexer.c` is
  generated from `cil_lexer.l` with `flex -t`.

Nothing else is changed.

- 2026-12-12: libsepol is now upstream 3.9 (was 3.5, whose policy range ends at version 33). Android 17's policy declares
  `netlink_xperm` (policy version 34+) and `functionfs_seclabel`, so 3.5 could not read it ("the policy cannot be read") and the
  guest ran with no policy. `src/services.c` / `services.h`: the same filename_trans patch as above, rebased.
  `polcaps.h` / `polcaps.c`: the policy capability `functionfs_seclabel` (kernel bit 12), which 3.9 does not know yet.
  `cil/src/cil_lexer.c` is the 3.5 output of flex: `cil_lexer.l` is identical in 3.9.
