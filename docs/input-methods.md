# Input methods (VM settings › Controls)

Optional input methods, all off by default, set per VM (and as defaults in App settings).

## Mouse and keyboard
* The guest gets an emulated **touchpad** (`AEmulator Touchpad`) and **keyboard** (`AEmulator Keyboard`); its
  touch screen (`/dev/input/event0`) is removed. The guest screen is the touchpad: tap = click, two fingers = scroll
  (the guest's own gesture code, Android 3.2+; older builds show no pointer).
* A **keyboard** button appears in the navigation bar. It opens a floating, half-transparent keyboard (opacity slider,
  drag by the title bar). Shift/Ctrl/Alt latch for the next key. While this mode is on, *every* key (navigation bar,
  volume, power, a connected hardware keyboard) is sent through the keyboard device.
* Applies at the next full VM boot. Works on every engine and firmware architecture: the qemu engines (ARM and x86-32
  guests, nodes from `libaemushim`) and the native arm64 engine (nodes from the runner `libaemu64_<api>`, sockets
  `AEMU64_PAD` / `AEMU64_KBD`). Not available in recovery or framework-less boots (the toggle is ignored there).
* Implementation: `native/guestshim/vinput.h` (same technique as `trackball.h`: an empty node in `/dev/input`, `open()`
  returns a socket to the app, `EVIOC*` answered in the shim), `core/InputService.kt` (servers `dev/aemu_touchpad`,
  `dev/aemu_keyboard`), `core/VirtualInput.kt` (protocol, layout, latch). **`libaemushim.so` must be rebuilt**
  (`native/guestshim/build.sh`) and copied to `app/src/main/assets/engines/common/`.

## Keypad
* A **keypad** button in the navigation bar opens a floating window: soft keys (Menu/Back), arrows + OK, Call/End,
  0–9 * #, like a feature phone. The keys go through the ordinary key device, so **touch stays on** and the method can
  be combined with mouse and keyboard. Works on every engine.
* Digits, Call, End, * and # are added to the emulator's key layout (`dhd-touch.kl`, `TreeFixer.keyLayout`).

## Xperia Play slider and gamepad (R800 models only)
* The toggle **Input: Xperia Play slider and gamepad** is shown in VM settings only when the image's `ro.product.model` is an R800
  model (`R800i`, `R800a`, `R800at`, `R800x` ...; `VirtualInputPolicy.isXperiaPlayModel`). Needs Android 2.3+, a qemu
  engine (ARM or x86-32 guest) and a full VM restart. Not on the native arm64 engine (its runners have no slider node), not in
  recovery or framework-less boots.
* The guest gets a switch-only evdev device, **`AEmulator Slider`** (`EV_SW`, `SW_LID`), from `native/guestshim/vinput.h`. A phone
  with a slider reports it as its lid: `SW_LID` 0 = open (slider out), 1 = shut. The VM always boots shut (EVIOCGSW says so);
  `InputService` sends the real state as the first event of every connection. In the stock firmware's framework-res an open
  slider bypasses the keyguard (`config_bypass_keyguard_if_slider_open`) and makes the D-pad reachable
  (`config_lidNavigationAccessibility` = 1); closing it does not sleep the device.
* An **Xperia Play** button in the navigation bar slides the keypad out/in. While it is out a floating **gamepad** shows: D-pad,
  Cross (DPAD_CENTER), Circle (BACK), Square (BUTTON_X), Triangle (BUTTON_Y), L / R (BUTTON_L1 / R1), Select, Start, Menu, Play
  (BUTTON_MODE). Its keys go through the ordinary key device, so **touch stays on**; the extra scan codes (307, 308, 310, 311,
  314, 315, 316) are added to `dhd-touch.kl` (`TreeFixer.keyLayout`, only for an R800 image). Closing the window slides it shut.
* Not emulated: the two analog touchpads. The firmware's input stack (Sony's `libui`) reads the gamepad through its own joystick
  path (`/dev/input/js*`, layout `gamepad.gl`), which the shim does not provide. The keycodes above are the documented Xperia
  Play ones from memory, not read from the ROM's `gamepad.gl`: compare them with it if a game reads a button wrongly.
* **`libaemushim.so` must be rebuilt** for both qemu shims (`native/guestshim/build-zig.sh`, `build-x86.sh`) and copied to
  `app/src/main/assets/engines/common/` and `common-x86/`. Host test: `native/guestshim/tests/vinput-slider-ioctl.c`.

## Gamepad (generic controller)
* The toggle **Input: Gamepad** is shown for every machine. It gives the guest an extra **external game controller**, as if a pad were
  plugged into the phone: an evdev device named **`AEmulator Gamepad`** with BTN_A/B/X/Y, BTN_TL/TR (L1/R1), BTN_TL2/TR2 (L2/R2),
  BTN_SELECT/START/MODE, BTN_THUMBL/THUMBR (L3/R3), two analog sticks (`ABS_X`/`ABS_Y` left, `ABS_Z`/`ABS_RZ` right, -32768..32767,
  flat 1024), two analog triggers (`ABS_BRAKE` left / `ABS_GAS` right, 0..255) and a hat (`ABS_HAT0X`/`ABS_HAT0Y`, the D-pad). It is
  the layout of Android's `Generic.kl`; the triggers also press BTN_TL2/BTN_TR2, as many real pads do. It is a device of its own:
  touch and the keys keep working, and it combines with every other input method (also with the Xperia Play pad, which is a different
  thing: the keys of one phone model).
* Needs Android 3.1 (API 12; the first with joystick support) or newer and a full VM restart; works on every engine (the qemu
  engines through the guest shim, the native arm64 engine through the runner), not in recovery or framework-less boots.
* Two ways to drive it: a **Gamepad** button in the navigation bar opens a floating on-screen controller (D-pad, A/B/X/Y, L1/R1, L2/R2
  as analog triggers pressed all the way, L3/R3, Select/Mode/Start, two sticks you drag), and **a physical controller connected to the
  host phone** (USB or Bluetooth) is forwarded while the VM window is in front: its buttons and D-pad keys, sticks, triggers and hat go
  to the guest pad instead of the host (`VmActivity.dispatchKeyEvent` / `dispatchGenericMotionEvent`; the right stick is read from
  Z/RZ, or RX/RY on a pad that has no Z/RZ). Everything held is released when the window closes or the app goes to the background.
* The guest's key layout and device configuration are written next to the other emulated ones (`system/usr/keylayout/AEmulator_Gamepad.kl`
  and `system/usr/idc/AEmulator_Gamepad.idc`, `device.internal = 0`: an external pad). The layout names every button and axis itself so a
  3.x/4.0 firmware, whose `Generic.kl` has no pad entries, labels them too; before API 12 the `axis` lines are left out (that parser
  rejects the whole file at the first one).
* Implementation: `native/guestshim/vinput.h` (`VI_GAMEPAD`, node `/dev/input/aemu-gamepad`, socket `/dev/aemu_gamepad`; same technique
  as the S-Pen), `native/guest64/<api>/run64.c` (`gamepad_ioctl()`, node `aemu-gamepad`, env `AEMU64_GAMEPAD`), `core/InputService.kt`
  (`serveGamepad`, `gamepadButton`, `padAxes`, `padDpad`, `padTrigger`, `padRelease`), `core/VirtualInput.kt` (`GamepadProtocol`,
  `HostGamepad`), `ui/VirtualInputUi.kt` (`GamepadWindow`). **`libaemushim.so` (ARM and x86-32) and `libaemu64_<api>.so` must be rebuilt**
  (`native/guestshim/build-zig.sh`, `build-x86.sh`, `native/guest64/build-zig.sh <api>`). Host tests:
  `native/guestshim/tests/vinput-gamepad-ioctl.c`, `app/src/test/java/app/aemu/core/GamepadTest.kt`.
