# Screenshot destination

**VM settings → Screen → Screenshots** (per VM) says where the pictures of a running guest are written.

## The places

| Choice | The screenshots go to |
|---|---|
| **As in the app settings** (the default) | the app-wide screenshot location (Phone / machine card `Pictures/AEmulator` / custom folder) |
| **The machine’s own folder** | `AEmulator/<name> (<id>)/Pictures` in the phone’s storage — the card folder of the machine, the one the guest sees as its own `Pictures` |
| **Phone’s Pictures** | `Pictures/AEmulator` in the phone’s storage (where the screenshots went before this setting existed) |
| **Inside the app** | the machine’s own folder in the app’s data directory; it needs no permission and goes away with the machine |
| **Choose a folder…** | a folder of your own under the phone’s `Pictures`, e.g. `Pictures/AEmulator/Galaxy S3` |
| **Do not save** | nowhere; the screenshot entry of the ⋮ menu is greyed out |

The default keeps the app-wide choice. “The machine’s own folder” is the folder of issue #217: the guest’s gallery
sees the file, and on the phone it sits next to the card of that machine, under `AEmulator`.

## The rules

* The setting belongs to the machine and is kept in its `image.json` (`screenshotDir`).
* A folder of your own is a path **under** `Pictures`. It may not leave that folder: `..`, an
  absolute path (`/etc/passwd`), a Windows drive (`C:\`) and names the phone would not take (`:`,
  `*`, `?`, control characters) are refused; the setting falls back to the default then.
* A path that is longer than 120 characters is shortened.
* The screenshots are written as files (`<timestamp>-<VM id>.png`, 320 dpi). When the folder cannot be
  written directly, the phone’s `MediaStore` is asked to create the file, so the picture still lands
  in `Pictures/…` and is seen by the gallery.
* The temporary raw framebuffer that is pulled out of the guest is deleted right after the picture is
  written.

## How it works

`ScreenshotDest.kt` holds the stored value and the cleaning of a path; `CaptureLocation.resolveScreenshot` turns it
into a folder, and `Screenshot.kt` writes the file.
