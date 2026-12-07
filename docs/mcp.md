# MCP: driving AEmulator Plus from an AI assistant

This fork (`app.aemu.plus.mcp`, "AEmulator MCP") is AEmulator Plus with a
[Model Context Protocol](https://modelcontextprotocol.io) server inside it. An
assistant can boot a machine, look at its screen, tap and type, install APKs,
run shell commands in the guest, and export or restore whole systems — without
anyone touching the phone.

It is a separate install: it lives next to AEmulator Plus (`app.aemu.plus`) and
AEmulator (`app.aemu`) on the same phone, and the three never update each other.

## Endpoint

| | |
|---|---|
| Transport | Streamable HTTP (JSON-RPC 2.0, `POST /mcp`; answers as JSON, or as one SSE event when the client only accepts `text/event-stream`) |
| Default address | `http://127.0.0.1:8642/mcp` — loopback only |
| Auth | `Authorization: Bearer <token>` (or `X-AEmulator-Token`) |
| Token | `files/mcp/config.json` in the app's data dir; the server also prints it to logcat (`adb logcat -s AEmulatorMCP`) at start-up |
| Probe | `GET /health` (no token needed) |
| Protocol versions | 2025-06-18, 2025-03-26, 2024-11-05 |

Loopback means the phone itself and `adb forward`. To reach it from another
machine, set `"lan": true` in `files/mcp/config.json` and restart the app — the
server then binds every interface and the token becomes mandatory. Keep
`"auth": false` out of a LAN setup.

From a computer with adb:

```sh
adb forward tcp:8642 tcp:8642
curl -s localhost:8642/health
```

### Client configuration

Claude Desktop / Cursor / any client that speaks MCP over HTTP:

```json
{
  "mcpServers": {
    "aemulator": {
      "type": "http",
      "url": "http://127.0.0.1:8642/mcp",
      "headers": { "Authorization": "Bearer <token>" }
    }
  }
}
```

On the phone itself (an MCP client app), the same URL with no `adb forward`.

## Tools

`aemu_info` is the place to start: version, endpoint, machines, jobs.

**Library** — `vm_list`, `vm_get`, `vm_start`, `vm_stop`, `vm_restart`,
`vm_delete`, `vm_clone`, `vm_update_settings`

`vm_start` takes `wait_seconds` (block until Android is up) and `display_id`.
Passing a virtual display id keeps the machine's window off the owner's screen;
the guest screen is still readable through `device_screenshot`.

**Firmware and archives** — `firmware_import`, `system_export`, `system_import`,
`job_get`

`system_export` with `include_data: true` writes a `.aessvm` that holds the
system partition, the settings and the whole of `/data`: every installed app,
its databases, accounts and files. `system_import` restores it as a new machine
with a new id. Both take minutes and answer at once with a job id — poll
`job_get`.

**Device** — `device_state`, `device_screenshot`, `device_ui_dump`,
`device_tap`, `device_long_press`, `device_swipe`, `device_text`, `device_key`,
`device_shell`, `device_wait_boot`, `device_install_apk`, `device_uninstall_app`,
`device_list_packages`, `device_start_app`, `device_stop_app`, `device_push`,
`device_pull`, `device_ls`, `device_read`, `device_write`, `device_rm`,
`device_props`, `device_log`, `device_logcat`, `device_battery`

Coordinates are guest pixels — the same space as the screenshot. `device_ui_dump`
returns the accessibility tree with the centre of every element, which is more
reliable than guessing from a picture. `device` tools without a `vm` argument
pick the only running machine.

**Hot update** — `hotpatch_status`, `hotpatch_apply`, `hotpatch_clear`,
`app_update_check`, `app_update_download`

## Hot patches

A hot patch replaces engine files or native libraries without reinstalling the
APK. Build a zip:

```
assets/engines/n64-34/system/lib/libbinder.so   -> files/hotpatch/assets/engines/…
lib/libqemu64.so                                 -> files/hotpatch/lib/libqemu64.so
```

Then call `hotpatch_apply` with its path (entries may also be given without the
`assets/`/`lib/` prefix; `engines/…` is treated as engine assets and a bare
`*.so` as a library). The next boot uses them: `EngineAssets` and
`VmPaths.nativeBin` prefer the patched copy, and `hotpatch_clear` goes back to
what the APK ships. Nothing else changes — the guest tree, the images and the
settings are untouched.

App updates are the other half: `app_update_check` asks this fork's GitHub
releases, `app_update_download` fetches the APK and opens the system installer.

## How it is built

`app/aemu/mcp`:

| file | what |
|---|---|
| `McpServer.kt` | HTTP + JSON-RPC + tool table plumbing (no dependencies) |
| `McpTools.kt` | the 43 tools |
| `McpHost.kt` | server lifecycle, foreground service, boot receiver |
| `McpConfig.kt` | settings, token, per-machine state files |
| `McpJobs.kt` | long operations with progress |
| `McpHot.kt` | hot patch layer |
| `core/McpBridge.kt` | control channel inside the machine's own process |

A machine lives in a process of its own (`VmSlots`): its touch device, its
framebuffer and its guest shell only exist there. The server therefore runs in
the app process (where the library, the importer and the file system are) and
talks to each machine over a loopback TCP socket with one JSON object per line,
authenticated with the same token. `McpBridge` is that side.

## Magisk modules

A module is installed **by the app**, not by the guest:

```
magisk_module_install { id, path }     # unpack into /data/adb/modules/<id>, active at the next boot
magisk_modules { id }                  # what is installed
magisk_module_remove { id, module }
```

A module that ships its own daemon needs two things a plain unzip does not do, and the tool does both of them:
`daemon`, `cli`, everything under `bin/` and every `*.sh` are made 0755, and the LSPosed/Vector layout
`bin/<abi>/dex2oat` + `bin/<abi>/liboat_hook.so` is moved to `bin/dex2oat32|64` and
`bin/liboat_hook32|64.so` for the machine's own ABI. Without the first, Vector installs, shows up in the
Modules page and never starts (`can't execute: Permission denied`).

This is deliberate. Inside the emulated Android `magisk --install-module` prints its banner, exits 0 and
installs nothing: the installer stages through `/data/adb/modules_update` (which the daemon deletes at every
boot) and its helpers abort under the translator (`aemu64: fatal signal 6 in /system/bin/grep`). The forum
workaround — create `/data/adb/modules_update` first — is now done at every boot, but the extraction path in
the app needs no guest shell at all and is what the tool above uses.

### Vector (LSPosed fork) and the modules inside it

Vector v2.2 works: the manager says **Vector Active · 2.2 (3080) · API 102**, and Xposed modules run inside
other apps. Two emulator gaps had to be closed first, both now handled by the app:

1. **`logd` was never started.** The engine served the write half of the log socket only (`/dev/socket/logdw`),
   so `/dev/socket/logd` did not exist and even `logcat` said "logd not running?". LSPosed/Vector connects to
   that control socket in its daemon and in every injected process and, when it is missing, retries
   "Logd maybe crashed" for ever instead of finishing its start-up — the framework said Active, the module was
   enabled and scoped, and the module's code was never called. `GuestVm.startLogd()` now spawns
   `/system/bin/logd` before the Magisk stage.
2. **Zygisk companions.** A module's `zygisk/<abi>.so` is what Magisk injects; Vector ships it as
   `lib/<abi>/libzygisk.so` and its customize.sh renames it. `magisk_module_install` does that too.

With both in place, [DouMCP](https://github.com/Xposed-Modules-Repo/io.github.yfishyon.doumcp) (Douyin's MCP
module) runs for real: install the APK, `vector-cli modules enable io.github.yfishyon.doumcp`,
`vector-cli scope add io.github.yfishyon.doumcp com.ss.android.ugc.aweme/0`, install Douyin 40.6.0
(versionCode 400601 — the version the module is written against), open Douyin, and the module's server is
on `http://127.0.0.1:19320/mcp` (`initialize` → `doumcp 1.1`, 36 tools; `ping`, `getCurrentTime`, `search`
answer without an account). The guest's loopback **is** the phone's loopback, so `adb forward tcp:19320 tcp:19320`
reaches it from a computer as well.

The tools that act on an account (messages, comments, publishing) need a logged-in Douyin; the module stores
its port and Bearer token under "我 → 设置 → 抖M设置", which is also where a token should be set — by default
the server answers any local request.

## Limits worth knowing

- `device_text`: everything goes through the guest's own `input text` (what
  `adb shell input text` does). ASCII works; characters beyond it need an IME
  that accepts them.
- Files for `firmware_import`, `system_import`, `device_install_apk` and
  `magisk_*` must be reachable by the app. On Android 13+ that means its media
  folder, `/storage/emulated/0/Android/media/app.aemu.plus.mcp/` — `adb push
  file.zip` there and pass either the full path or just the file name.
  `system_export` writes there too.
- `system_export` / `system_import` need the machine to be stopped: they take
  the same storage lease the UI export uses.
- Reading and writing files under `/storage/emulated/0` needs "All files
  access" for the app (Android 11+).
- Only one long job runs at a time, so an import and an export of the same
  machine can never overlap.
