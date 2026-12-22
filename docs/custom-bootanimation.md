# Custom boot animation (2026-12-19)

VM settings -> Screen section (last row): **Boot animation** -> *Import bootanimation.zip...*. Any zip with `desc.txt` at its top level
(first line `width height fps`) and at least one picture is taken; anything else is refused with the reason. The zip is kept as
`bootanim-<time>.zip` in the machine's folder (`VmSettings.bootAnim`), so cancelling the sheet changes nothing and *Firmware default*
goes back.

At every start (`TreeFixer`, before `BootAnimationSource`) `CustomBootAnimation.sync` puts it, as `bootanimation.zip`, into `/data/local`,
`/oem/media`, `/product/media` (when the firmware has a product partition) and `/system/media`, which wins whichever order the release
reads them in (`bootanimation-dark.zip` too where the firmware has one). The firmware's own file is moved to `bootanimation.zip.aemu-orig`
(a link stays a link) with a `bootanimation.zip.aemu-custom` marker beside it; choosing the firmware's animation again puts everything back.

While a custom zip is in force the tree has `/.aemu-custom-bootanim`, and `BootMediaServices` then:

* resolves `bootanim` / `bootanimation` / `samsungani` to `/system/bin/bootanimation` whatever init.rc names (the rc entry still gives the sockets);
* does not run `playlogos1` (also dropped from an older saved plan).

Not forced (the firmware keeps its own program, the zip is still installed): below API 16, whose standard animation never quits by itself
here and is not started by `GuestVm.onCtl`; and a firmware without `/system/bin/bootanimation`. Both are said in the start log.
