/* Added for AEmulator-Plus-MCP, 2026-12-07: the tool table. Every tool is a thin wrapper over what the app already
 * does (ImageStore, Importer, VmArchiveStorage, McpBridge); nothing here invents a second way to boot or to save a
 * machine. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.mcp

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.net.Uri
import app.aemu.BuildConfig
import app.aemu.core.GuestImage
import app.aemu.core.ImageStore
import app.aemu.core.Keeper
import app.aemu.core.MagiskCore
import app.aemu.core.MagiskModules
import app.aemu.core.MagiskSupport
import app.aemu.core.McpBridgeClient
import app.aemu.core.Sdcard
import app.aemu.core.VmArchive
import app.aemu.core.VmArchiveStorage
import app.aemu.core.VmPaths
import app.aemu.core.VmSlots
import app.aemu.importer.Importer
import app.aemu.ui.VmActivity
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object McpTools {
    private val ctx: Context get() = McpHost.ctx

    private val table: List<McpTool> by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { create() }

    fun build(): List<McpTool> = table

    private fun create(): List<McpTool> = listOf(
        // ------------------------------------------------------------------ about
        tool(
            "aemu_info", "About this emulator",
            "Version, package, MCP endpoint and the machines on this phone. Start here.",
            schema(emptyMap())
        ) {
            val settings = McpConfig.load(ctx)
            McpOut(
                "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}), ${ImageStore.list(ctx).size} machine(s), " +
                    "server on ${if (settings.lan) "all interfaces" else "127.0.0.1"}:${McpHost.port}",
                JSONObject()
                    .put("package", ctx.packageName)
                    .put("versionName", BuildConfig.VERSION_NAME)
                    .put("versionCode", BuildConfig.VERSION_CODE)
                    .put("protocolVersion", McpProtocol.VERSION)
                    .put("endpoint", "/mcp")
                    .put("port", McpHost.port)
                    .put("lan", settings.lan)
                    .put("authRequired", settings.auth)
                    .put("machines", vmArray())
                    .put("mediaDir", mediaDir()?.path ?: "")
                    .put("jobs", McpJobs.array())
            )
        },

        // ------------------------------------------------------------------ library
        tool(
            "vm_list", "List machines",
            "Every emulated Android on this phone: id, name, Android version, state (STOPPED/BOOTING/RUNNING).",
            schema(emptyMap())
        ) {
            val arr = vmArray()
            val text = if (arr.length() == 0) "No machines yet: import a firmware with firmware_import."
            else (0 until arr.length()).joinToString("\n") { i ->
                val o = arr.getJSONObject(i)
                "${o.getString("id")}  ${o.getString("name")}  Android ${o.getString("android")} (API ${o.getInt("api")})  ${o.getString("state")}"
            }
            McpOut(text, JSONObject().put("machines", arr))
        },

        tool(
            "vm_get", "Machine details",
            "One machine: settings, size, boot count, whether it runs now.",
            schema(mapOf("id" to s("Machine id")), listOf("id"))
        ) { a ->
            val img = image(a.getString("id"))
            val json = JSONObject()
                .put("id", img.id).put("name", img.name)
                .put("android", img.release).put("api", img.api)
                .put("brand", img.brand).put("model", img.model).put("skin", img.skin)
                .put("engine", img.engine.name).put("arch", img.arch.id)
                .put("abi", img.abi).put("sdcardPath", img.sdcardPath)
                .put("sizeBytes", img.sizeBytes).put("createdAt", img.createdAt)
                .put("bootCount", img.bootCount).put("lastBootMs", img.lastBootMs)
                .put("state", stateOf(img.id))
                .put("settings", JSONObject()
                    .put("width", img.settings.width).put("height", img.settings.height)
                    .put("density", img.settings.density).put("gpu", img.settings.gpu)
                    .put("jit", img.settings.jit).put("netProxy", img.settings.netProxy)
                    .put("adbNet", img.settings.adbNet).put("lowRam", img.settings.lowRam)
                    .put("memoryMode", img.settings.memoryMode))
            McpOut("${img.name}: Android ${img.release} (API ${img.api}), ${stateOf(img.id).lowercase()}, " +
                "${img.settings.width}x${img.settings.height} @${img.settings.density}dpi", json)
        },

        tool(
            "vm_start", "Start a machine",
            "Boots a machine. wait_seconds > 0 waits until it finishes booting (a first boot can take minutes). " +
                "display_id puts the window on that display (a virtual display keeps it off the owner's screen).",
            schema(
                mapOf(
                    "id" to s("Machine id"),
                    "recovery" to b("Boot the recovery instead of Android", false),
                    "low_power" to b("Boot the factory test / charging program", false),
                    "display_id" to i("Display to open the window on (0 = the phone's own screen)", 0),
                    "wait_seconds" to i("Wait up to this many seconds for the boot to finish", 0),
                ), listOf("id")
            )
        ) { a ->
            val id = a.getString("id")
            val text = startVm(id, a.optBoolean("recovery", false), a.optBoolean("low_power", false),
                a.optInt("display_id", 0), a.optInt("wait_seconds", 0))
            McpOut(text, JSONObject().put("id", id).put("state", stateOf(id)))
        },

        tool(
            "vm_stop", "Stop a machine",
            "Shuts the machine down and frees its process slot.",
            schema(mapOf("id" to s("Machine id"), "wait_seconds" to i("Wait for the shutdown", 30)), listOf("id"))
        ) { a ->
            val id = a.getString("id")
            val text = stopVm(id, a.optInt("wait_seconds", 30))
            McpOut(text, JSONObject().put("id", id).put("state", stateOf(id)))
        },

        tool(
            "vm_restart", "Restart a machine",
            "Stop, then boot again (with the recovery if asked).",
            schema(mapOf("id" to s("Machine id"), "recovery" to b("Boot the recovery", false), "wait_seconds" to i("Wait for the new boot", 0)), listOf("id"))
        ) { a ->
            val id = a.getString("id")
            stopVm(id, 40)
            val text = startVm(id, a.optBoolean("recovery", false), false, 0, a.optInt("wait_seconds", 0))
            McpOut(text, JSONObject().put("id", id).put("state", stateOf(id)))
        },

        tool(
            "vm_delete", "Delete a machine",
            "Deletes the machine, its system and everything inside it. The shared memory card folder stays.",
            schema(mapOf("id" to s("Machine id")), listOf("id"))
        ) { a ->
            val id = a.getString("id")
            if (stateOf(id) == "RUNNING" || stateOf(id) == "BOOTING") throw McpError("stop machine $id first")
            val img = image(id)
            ImageStore.delete(ctx, id)
            McpConfig.clearVmState(ctx, id)
            McpOut("deleted ${img.name} (${img.id})", JSONObject().put("id", id).put("deleted", true))
        },

        tool(
            "vm_clone", "Clone a machine",
            "A new machine from an existing one, optionally with its data (apps and their files). Runs as a job.",
            schema(
                mapOf("id" to s("Machine id"), "name" to s("Name of the copy"), "copy_data" to b("Copy /data too", false)),
                listOf("id")
            )
        ) { a ->
            val src = image(a.getString("id"))
            val name = a.optString("name").ifBlank { src.name + " copy" }
            val job = McpJobs.submit("clone", "clone ${src.name}") { j ->
                val img = ImageStore.clone(ctx, src, name, a.optBoolean("copy_data", false), null, { false }) { m -> j.message = m }
                JSONObject().put("id", img.id).put("name", img.name)
            }
            McpOut("cloning ${src.name}: job ${job.id}", job.json())
        },

        tool(
            "vm_update_settings", "Change machine settings",
            "Screen size, density, GPU, JIT, network proxy, RAM mode and so on. Takes effect at the next boot.",
            schema(
                mapOf(
                    "id" to s("Machine id"),
                    "width" to i("Screen width in guest pixels"),
                    "height" to i("Screen height in guest pixels"),
                    "density" to i("Screen density (dpi)"),
                    "gpu" to b("Hardware rendering through the phone's GPU"),
                    "jit" to b("Dalvik JIT"),
                    "full_dexopt" to b("Compile apps fully at install (slower first boot, faster apps)"),
                    "fb_hz" to i("Guest refresh rate"),
                    "touch_hz" to i("Touch events per second"),
                    "net_proxy" to b("HTTP/HTTPS proxy with modern TLS"),
                    "low_ram" to b("Tell the guest it has little RAM"),
                    "show_nav_bar" to b("Draw the navigation bar"),
                    "memory_mode" to s("light | medium | aggressive"),
                    "adb_net" to b("ADB over the network for this machine"),
                ), listOf("id")
            )
        ) { a ->
            val id = a.getString("id")
            val img = image(id)
            val s = img.settings
            val n = s.copy(
                width = a.optInt("width", s.width),
                height = a.optInt("height", s.height),
                density = a.optInt("density", s.density),
                gpu = a.optBoolean("gpu", s.gpu),
                jit = a.optBoolean("jit", s.jit),
                fullDexopt = a.optBoolean("full_dexopt", s.fullDexopt),
                fbHz = a.optInt("fb_hz", s.fbHz),
                touchHz = a.optInt("touch_hz", s.touchHz),
                netProxy = a.optBoolean("net_proxy", s.netProxy),
                lowRam = a.optBoolean("low_ram", s.lowRam),
                showNavBar = a.optBoolean("show_nav_bar", s.showNavBar),
                memoryMode = a.optString("memory_mode", s.memoryMode),
                adbNet = a.optBoolean("adb_net", s.adbNet),
            )
            ImageStore.update(ctx, id) { it.copy(settings = n) }
            McpOut("settings of ${img.name} saved; they apply at the next boot",
                JSONObject().put("id", id).put("width", n.width).put("height", n.height).put("density", n.density))
        },

        // ------------------------------------------------------------------ firmware and archives
        tool(
            "firmware_import", "Import a firmware",
            "Imports a firmware file that is already on the phone (zip/tar/system.img/…): a new machine appears. " +
                "Runs as a job; a 2 GB image takes several minutes.",
            schema(mapOf("path" to s("Path on the phone, e.g. /storage/emulated/0/Download/system.zip"), "name" to s("Name for the new machine")), listOf("path"))
        ) { a ->
            val file = resolveInput(a.getString("path"))
            requireReadable(file)
            val name = a.optString("name").ifBlank { file.name.substringBeforeLast('.') }
            val job = McpJobs.submit("import", "import ${file.name}") { j ->
                val imp = Importer(ctx, onProgress = { step, p ->
                    j.message = step
                    j.progress = p
                }, log = { line -> j.message = line.take(300) })
                val img = imp.import(Uri.fromFile(file), name)
                JSONObject().put("id", img.id).put("name", img.name)
                    .put("android", img.release).put("api", img.api)
                    .put("sizeBytes", img.sizeBytes)
            }
            McpOut("importing ${file.name} as \"$name\": job ${job.id} (poll job_get)", job.json())
        },

        tool(
            "system_export", "Export a whole system",
            "Writes the machine to a .aessvm file: system, settings and — with include_data — every app and all of its " +
                "data. The machine must be stopped. Runs as a job.",
            schema(
                mapOf(
                    "id" to s("Machine id"),
                    "path" to s("Destination file on the phone, e.g. /storage/emulated/0/Download/backup.aessvm"),
                    "include_data" to b("Include /data: apps, accounts, files (default true)", true),
                    "include_system" to b("Include the system partition (default true)", true),
                    "include_settings" to b("Include the machine's settings (default true)", true),
                ), listOf("id", "path")
            )
        ) { a ->
            val id = a.getString("id")
            val dest = ensureWritable(a.getString("path"))
            val img = image(id)
            if (stateOf(id) == "RUNNING" || stateOf(id) == "BOOTING") throw McpError("stop machine $id before exporting it")
            dest.parentFile?.mkdirs()
            val sel = VmArchive.Selection(
                system = a.optBoolean("include_system", true),
                config = a.optBoolean("include_settings", true),
                data = a.optBoolean("include_data", true),
            )
            if (!sel.valid) throw McpError("select at least one component")
            val job = McpJobs.submit("export", "export ${img.name}") { j ->
                VmArchiveStorage.export(ctx, img, sel, Uri.fromFile(dest)) { m ->
                    j.message = m
                    j.progress = -1f
                }
                JSONObject().put("path", dest.path).put("bytes", dest.length())
            }
            McpOut("exporting ${img.name} to ${dest.path}: job ${job.id} (poll job_get)", job.json())
        },

        tool(
            "system_import", "Import a system archive",
            "Restores a .aessvm written by system_export as a new machine with all of its apps and data. Runs as a job.",
            schema(mapOf("path" to s("The .aessvm file on the phone"), "name" to s("Name for the restored machine")), listOf("path"))
        ) { a ->
            val file = resolveInput(a.getString("path"))
            requireReadable(file)
            val job = McpJobs.submit("restore", "restore ${file.name}") { j ->
                val img = VmArchiveStorage.restore(ctx, Uri.fromFile(file)) { m -> j.message = m }
                val named = a.optString("name").ifBlank { img.name }
                if (named != img.name) ImageStore.update(ctx, img.id) { it.copy(name = named) }
                JSONObject().put("id", img.id).put("name", named)
                    .put("android", img.release).put("api", img.api)
            }
            McpOut("restoring ${file.name}: job ${job.id} (poll job_get)", job.json())
        },

        tool(
            "job_get", "Check a job",
            "State and progress of a long operation. Without an id: the last operations.",
            schema(mapOf("id" to s("Job id (omit for the list)")))
        ) { a ->
            val id = a.optString("id")
            if (id.isEmpty()) {
                McpOut("${McpJobs.list().size} job(s)", JSONObject().put("jobs", McpJobs.array()))
            } else {
                val job = McpJobs.get(id) ?: throw McpError("no such job: $id")
                McpOut("${job.kind}: ${job.state}${if (job.state == "error") " — ${job.error}" else ""} ${job.message}".trim(), job.json())
            }
        },

        // ------------------------------------------------------------------ device
        tool(
            "device_state", "State of the running machine",
            "Boot state, guest screen size, API level, slot, ADB port.",
            schema(mapOf("vm" to s("Machine id (default: the only running one)")))
        ) { a ->
            val r = device(a, "state")
            McpOut("${r.optString("name")} is ${r.optString("state")}, ${r.optJSONObject("display")?.optInt("width")}x" +
                "${r.optJSONObject("display")?.optInt("height")}", r)
        },

        tool(
            "device_screenshot", "Look at the screen",
            "PNG of the guest screen. Coordinates for device_tap are guest pixels of this image.",
            schema(mapOf("vm" to s("Machine id (default: the only running one)")))
        ) { a ->
            val r = device(a, "screenshot", JSONObject(), 45_000)
            val b64 = r.optString("png")
            if (b64.isEmpty()) throw McpError("no screenshot")
            val bytes = android.util.Base64.decode(b64, android.util.Base64.NO_WRAP)
            McpOut("${r.optInt("width")}x${r.optInt("height")} PNG, ${bytes.size / 1024} KB", JSONObject()
                .put("width", r.optInt("width")).put("height", r.optInt("height")).put("bytes", bytes.size), png = bytes)
        },

        tool(
            "device_ui_dump", "Element tree",
            "The accessibility tree of the screen as compact rows with the centre of each element — easier to tap than " +
                "guessing from the picture. Pass raw=true for the uiautomator XML.",
            schema(mapOf("vm" to s("Machine id"), "raw" to b("Return the raw uiautomator XML", false)))
        ) { a ->
            val r = device(a, "ui", JSONObject(), 90_000)
            val xml = r.optString("xml")
            if (xml.isEmpty()) {
                // uiautomator was killed inside the guest (too little free RAM): the window list still names the activity
                val windows = r.optString("windows")
                val top = windows.lines().filter { it.contains("mCurrentFocus") || it.contains("mFocusedApp") }.take(4)
                    .joinToString("\n")
                return@tool McpOut("the element tree is unavailable (${r.optString("reason")})\n$top",
                    JSONObject().put("windows", windows.take(200_000)).put("unavailable", true))
            }
            if (a.optBoolean("raw", false)) McpOut(xml.take(200_000), JSONObject().put("xml", xml))
            else {
                val nodes = compactUi(xml)
                val text = (0 until minOf(nodes.length(), 120)).joinToString("\n") { i ->
                    val o = nodes.getJSONObject(i)
                    val c = o.optJSONArray("center")
                    val where = if (c != null) "(${c.optInt(0)},${c.optInt(1)})" else "-"
                    "${o.optString("class")} $where ${o.optString("text").ifEmpty { o.optString("desc") }}".trim()
                }
                McpOut("${nodes.length()} element(s)\n$text", JSONObject().put("elements", nodes))
            }
        },

        tool(
            "device_tap", "Tap",
            "A tap at guest pixel (x, y).",
            schema(mapOf("x" to i("x"), "y" to i("y"), "vm" to s("Machine id")), listOf("x", "y"))
        ) { a ->
            val r = device(a, "tap", JSONObject().put("x", a.getInt("x")).put("y", a.getInt("y")), 30_000)
            McpOut("tapped (${r.optInt("x")}, ${r.optInt("y")})", r)
        },

        tool(
            "device_long_press", "Long press",
            "Press and hold at (x, y) for ms milliseconds.",
            schema(mapOf("x" to i("x"), "y" to i("y"), "ms" to i("Hold time", 700), "vm" to s("Machine id")), listOf("x", "y"))
        ) { a ->
            val r = device(a, "longpress", JSONObject().put("x", a.getInt("x")).put("y", a.getInt("y"))
                .put("ms", a.optInt("ms", 700)), 30_000)
            McpOut("long-pressed (${r.optInt("x")}, ${r.optInt("y")})", r)
        },

        tool(
            "device_swipe", "Swipe",
            "Drag one finger from (x1, y1) to (x2, y2) over ms milliseconds.",
            schema(
                mapOf("x1" to i("From x"), "y1" to i("From y"), "x2" to i("To x"), "y2" to i("To y"),
                    "ms" to i("Duration", 300), "vm" to s("Machine id")),
                listOf("x1", "y1", "x2", "y2")
            )
        ) { a ->
            val r = device(a, "swipe", JSONObject()
                .put("x1", a.getInt("x1")).put("y1", a.getInt("y1"))
                .put("x2", a.getInt("x2")).put("y2", a.getInt("y2"))
                .put("ms", a.optInt("ms", 300)), 30_000)
            McpOut("swiped (${a.getInt("x1")},${a.getInt("y1")}) → (${a.getInt("x2")},${a.getInt("y2")})", r)
        },

        tool(
            "device_text", "Type text",
            "Types into the focused field. ASCII goes in as key events (works everywhere); anything else is passed to the " +
                "guest's own input command and may need an IME that accepts it.",
            schema(mapOf("text" to s("The text"), "vm" to s("Machine id")), listOf("text"))
        ) { a ->
            val text = a.getString("text")
            val r = device(a, "text", JSONObject().put("text", text), 120_000)
            McpOut("typed ${r.optInt("typed")} of ${text.length} characters", r)
        },

        tool(
            "device_key", "Press a key",
            "Named keys: back, home, recents, menu, power, volume_up, volume_down, enter, delete, tab, space, escape, " +
                "up, down, left, right, camera, search, wakeup, sleep, screenshot, media_play_pause. Or a raw key code.",
            schema(mapOf("key" to s("Key name or numeric code"), "times" to i("How many times", 1), "vm" to s("Machine id")), listOf("key"))
        ) { a ->
            val key = a.getString("key")
            val times = a.optInt("times", 1).coerceIn(1, 100)
            val vmid = vmId(a)
            var last = JSONObject()
            for (i in 0 until times) {
                last = when (key.lowercase()) {
                    "home" -> McpBridgeClient.call(ctx, vmid, "home")
                    "recents", "app_switch", "overview" -> McpBridgeClient.call(ctx, vmid, "recents")
                    "back" -> McpBridgeClient.call(ctx, vmid, "key", JSONObject().put("code", 4))
                    else -> {
                        val code = KEYCODES[key.lowercase()] ?: key.toIntOrNull()
                        ?: throw McpError("unknown key \"$key\"")
                        McpBridgeClient.call(ctx, vmid, "key", JSONObject().put("code", code))
                    }
                }
                if (i + 1 < times) Thread.sleep(80)
            }
            McpOut("pressed $key ×$times", last.put("key", key).put("times", times))
        },

        tool(
            "device_shell", "Shell inside Android",
            "Runs a command in the emulated Android (sh, pm, am, settings, logcat, content…). Returns output and exit code.",
            schema(mapOf("cmd" to s("Command line"), "timeout_ms" to i("Timeout", 60000), "vm" to s("Machine id")), listOf("cmd"))
        ) { a ->
            val r = device(a, "shell", JSONObject().put("cmd", a.getString("cmd"))
                .put("timeoutMs", a.optInt("timeout_ms", 60_000)), 900_000)
            McpOut("exit ${r.optInt("exitCode")} (${r.optInt("ms")} ms)\n${r.optString("output")}".trim(), r)
        },

        tool(
            "device_wait_boot", "Wait until Android is up",
            "Blocks until the machine reports RUNNING, or the timeout runs out.",
            schema(mapOf("vm" to s("Machine id"), "timeout_seconds" to i("How long to wait", 180)))
        ) { a ->
            val id = vmId(a)
            val deadline = System.currentTimeMillis() + a.optInt("timeout_seconds", 180).coerceIn(5, 1800) * 1000L
            var booted = false
            var state = stateOf(id)
            while (System.currentTimeMillis() < deadline) {
                state = stateOf(id)
                val r = runCatching { McpBridgeClient.call(ctx, id, "state", JSONObject(), 20_000) }.getOrNull()
                booted = r?.optBoolean("booted") ?: false
                if (booted || state == "FAILED" || state == "STOPPED") break
                Thread.sleep(2000)
            }
            McpOut("$id: state $state, Android ${if (booted) "booted" else "not booted yet"}",
                JSONObject().put("id", id).put("state", state).put("booted", booted))
        },

        tool(
            "device_install_apk", "Install an APK",
            "Installs an APK that is on the phone into the emulated Android (pm install, with the machine's dexopt flags).",
            schema(mapOf("path" to s("APK path on the phone"), "vm" to s("Machine id")), listOf("path"))
        ) { a ->
            val file = resolveInput(a.getString("path"))
            requireReadable(file)
            val path = file.path
            val r = device(a, "install", JSONObject().put("path", path), 900_000)
            McpOut(if (r.optBoolean("success")) "installed $path\n${r.optString("output")}"
                   else "install failed\n${r.optString("output")}", r)
        },

        tool(
            "device_uninstall_app", "Uninstall an app",
            "pm uninstall from the emulated Android.",
            schema(mapOf("package" to s("Package name"), "keep_data" to b("Keep the app's data", false), "vm" to s("Machine id")), listOf("package"))
        ) { a ->
            val pkg = a.getString("package")
            val cmd = "pm uninstall " + (if (a.optBoolean("keep_data", false)) "-k " else "") + pkg
            val r = device(a, "shell", JSONObject().put("cmd", cmd), 120_000)
            McpOut(r.optString("output").trim().ifEmpty { "exit ${r.optInt("exitCode")}" }, r)
        },

        tool(
            "device_list_packages", "List installed apps",
            "pm list packages, optionally filtered.",
            schema(mapOf("filter" to s("Substring to look for"), "vm" to s("Machine id")))
        ) { a ->
            // no pipe into grep: under the translator a second guest binary in a pipeline crashes (aemu64 signal 6)
            val filter = a.optString("filter")
            val r = device(a, "shell", JSONObject().put("cmd", "pm list packages"), 120_000)
            val names = r.optString("output").lines().map { it.trim().removePrefix("package:") }
                .filter { it.isNotEmpty() && (filter.isBlank() || it.contains(filter, true)) }
            McpOut("${names.size} package(s)\n" + names.joinToString("\n"),
                JSONObject().put("packages", JSONArray(names)))
        },

        tool(
            "device_start_app", "Open an app",
            "am start, by package (the launcher activity is found for you) or by explicit component.",
            schema(mapOf("package" to s("Package name"), "activity" to s("Explicit activity, e.g. .Settings"), "vm" to s("Machine id")), listOf("package"))
        ) { a ->
            val pkg = a.getString("package")
            val act = a.optString("activity")
            val cmd = if (act.isNotEmpty()) {
                val component = "$pkg/${if (act.startsWith(".")) pkg + act else act}"
                "am start -n $component"
            } else {
                // let the guest's own package manager find the launcher activity
                "monkey -p $pkg -c android.intent.category.LAUNCHER 1"
            }
            val r = device(a, "shell", JSONObject().put("cmd", cmd), 120_000)
            McpOut(r.optString("output").trim(), r)
        },

        tool(
            "device_stop_app", "Force-stop an app",
            "am force-stop.",
            schema(mapOf("package" to s("Package name"), "vm" to s("Machine id")), listOf("package"))
        ) { a ->
            val r = device(a, "shell", JSONObject().put("cmd", "am force-stop " + a.getString("package")), 120_000)
            McpOut(r.optString("output").trim().ifEmpty { "stopped" }, r)
        },

        tool(
            "device_push", "Copy a file in",
            "Copies a file from the phone into the machine's file system (e.g. /data/local/tmp/app.apk).",
            schema(mapOf("local_path" to s("Path on the phone"), "guest_path" to s("Path inside the machine"), "vm" to s("Machine id")),
                listOf("local_path", "guest_path"))
        ) { a ->
            val id = vmId(a)
            val src = File(a.getString("local_path"))
            if (!src.isFile) throw McpError("no such file: ${src.path}")
            val dst = McpGuestPaths.host(ctx, id, a.getString("guest_path"))
            dst.parentFile?.mkdirs()
            src.inputStream().use { i -> dst.outputStream().use { o -> i.copyTo(o, 65536) } }
            runCatching { android.system.Os.chmod(dst.path, 0x1a4) }
            McpOut("copied ${src.length()} bytes to ${a.getString("guest_path")}",
                JSONObject().put("bytes", dst.length()).put("path", a.getString("guest_path")))
        },

        tool(
            "device_pull", "Copy a file out",
            "Copies a file out of the machine to the phone.",
            schema(mapOf("guest_path" to s("Path inside the machine"), "local_path" to s("Destination on the phone"), "vm" to s("Machine id")),
                listOf("guest_path", "local_path"))
        ) { a ->
            val id = vmId(a)
            val src = McpGuestPaths.host(ctx, id, a.getString("guest_path"))
            if (!src.isFile) throw McpError("no such file: ${a.getString("guest_path")}")
            val dst = File(a.getString("local_path"))
            dst.parentFile?.mkdirs()
            src.inputStream().use { i -> dst.outputStream().use { o -> i.copyTo(o, 65536) } }
            McpOut("copied ${dst.length()} bytes to ${dst.path}",
                JSONObject().put("bytes", dst.length()).put("path", dst.path))
        },

        tool(
            "device_ls", "List a folder",
            "Lists a folder inside the machine.",
            schema(mapOf("path" to s("Folder inside the machine (default: /)"), "vm" to s("Machine id")))
        ) { a ->
            val id = vmId(a)
            val dir = McpGuestPaths.host(ctx, id, a.optString("path").ifBlank { "/" })
            if (!dir.isDirectory) throw McpError("not a directory: ${a.getString("path")}")
            val arr = JSONArray()
            dir.listFiles()?.sortedBy { it.name }?.forEach { f ->
                arr.put(JSONObject().put("name", f.name).put("dir", f.isDirectory)
                    .put("size", if (f.isFile) f.length() else 0L))
            }
            val text = (0 until minOf(arr.length(), 300)).joinToString("\n") { i ->
                val o = arr.getJSONObject(i)
                (if (o.getBoolean("dir")) "d " else "f ") + o.getLong("size").toString().padStart(10) + "  " + o.getString("name")
            }
            McpOut("${arr.length()} entr(y/ies) in ${a.optString("path").ifBlank { "/" }}\n$text",
                JSONObject().put("entries", arr))
        },

        tool(
            "device_read", "Read a text file",
            "Up to max_bytes of a file inside the machine, as text.",
            schema(mapOf("path" to s("File inside the machine"), "max_bytes" to i("Limit", 65536), "vm" to s("Machine id")), listOf("path"))
        ) { a ->
            val id = vmId(a)
            val f = McpGuestPaths.host(ctx, id, a.getString("path"))
            if (!f.isFile) throw McpError("no such file: ${a.getString("path")}")
            val max = a.optInt("max_bytes", 65536).coerceIn(1, 4 * 1024 * 1024)
            val len = minOf(f.length(), max.toLong()).toInt()
            val bytes = ByteArray(len)
            f.inputStream().use { it.read(bytes) }
            McpOut(String(bytes, Charsets.UTF_8), JSONObject().put("bytes", len).put("truncated", f.length() > len))
        },

        tool(
            "device_write", "Write a text file",
            "Writes (or appends) text to a file inside the machine.",
            schema(mapOf("path" to s("File inside the machine"), "text" to s("Content"), "append" to b("Append", false), "vm" to s("Machine id")),
                listOf("path", "text"))
        ) { a ->
            val id = vmId(a)
            val f = McpGuestPaths.host(ctx, id, a.getString("path"))
            f.parentFile?.mkdirs()
            java.io.FileOutputStream(f, a.optBoolean("append", false)).use { it.write(a.getString("text").toByteArray()) }
            runCatching { android.system.Os.chmod(f.path, 0x1a4) }
            McpOut("wrote ${f.length()} bytes to ${a.getString("path")}", JSONObject().put("bytes", f.length()))
        },

        tool(
            "device_rm", "Delete inside the machine",
            "Deletes a file or a folder (never a link's target) inside the machine.",
            schema(mapOf("path" to s("Path inside the machine"), "vm" to s("Machine id")), listOf("path"))
        ) { a ->
            val id = vmId(a)
            val f = McpGuestPaths.host(ctx, id, a.getString("path"))
            ImageStore.wipe(f)
            McpOut("removed ${a.getString("path")}", JSONObject().put("removed", true))
        },

        tool(
            "device_props", "Android properties",
            "getprop values. Without keys: the machine's build properties.",
            schema(mapOf("keys" to JSONObject().put("type", "array").put("items", JSONObject().put("type", "string"))
                .put("description", "Property names"), "vm" to s("Machine id")))
        ) { a ->
            val keys = a.optJSONArray("keys") ?: JSONArray()
            val r = device(a, "props", JSONObject().put("keys", keys), 30_000)
            val props = r.optJSONObject("props") ?: JSONObject()
            val text = props.keys().asSequence().sorted().joinToString("\n") { "$it=${props.optString(it)}" }
            McpOut(text, props)
        },

        tool(
            "device_log", "Emulator log",
            "The app's own log for this machine (boot, GPU, errors) — not the guest's logcat.",
            schema(mapOf("lines" to i("How many lines", 150), "vm" to s("Machine id")))
        ) { a ->
            val r = device(a, "log", JSONObject().put("lines", a.optInt("lines", 150)), 30_000)
            val arr = r.optJSONArray("lines") ?: JSONArray()
            McpOut((0 until arr.length()).joinToString("\n") { arr.optString(it) }, r)
        },

        tool(
            "device_logcat", "Guest logcat",
            "logcat -d from inside the emulated Android.",
            schema(mapOf("lines" to i("How many lines", 200), "filter" to s("grep -i pattern"), "vm" to s("Machine id")))
        ) { a ->
            val lines = a.optInt("lines", 200)
            val filter = a.optString("filter")
            val r = device(a, "logcat", JSONObject().put("lines", lines), 120_000)
            val out = if (filter.isBlank()) r.optString("output")
            else r.optString("output").lines().filter { it.contains(filter, true) }.joinToString("\n")
            McpOut(out, JSONObject().put("output", out))
        },

        tool(
            "device_battery", "Battery of the machine",
            "Sets the level the guest sees, or resets it to follow the phone.",
            schema(mapOf("percent" to i("0–100"), "charging" to b("Charging", true), "reset" to b("Follow the phone again", false), "vm" to s("Machine id")))
        ) { a ->
            val args = JSONObject()
            if (a.optBoolean("reset", false)) args.put("reset", true)
            else {
                args.put("percent", a.optInt("percent", 80).coerceIn(0, 100))
                args.put("charging", a.optBoolean("charging", true))
            }
            val r = device(a, "battery", args, 30_000)
            McpOut("battery ${r.optInt("percent")}% charging=${r.optBoolean("charging")}", r)
        },

        // ------------------------------------------------------------------ Magisk
        tool(
            "magisk_status", "Magisk state",
            "Whether Magisk (root) is installed in a machine, which modules are in /data/adb/modules, and whether the " +
                "modules_update folder the app's installer stages into is present.",
            schema(mapOf("id" to s("Machine id")), listOf("id"))
        ) { a ->
            val img = image(a.getString("id"))
            val root = VmPaths(ctx, img.id).root
            val info = MagiskCore.info(root)
            val modules = File(root, "data/adb/modules").listFiles()?.filter { it.isDirectory }
                ?.map { it.name }?.sorted() ?: emptyList()
            val updateDir = File(root, "data/adb/modules_update").isDirectory
            val text = if (info == null) "Magisk is not installed in ${img.name}"
            else "Magisk ${info.version} (${info.code}) in ${img.name}: ${modules.size} module(s); modules_update " +
                (if (updateDir) "present" else "MISSING — the app's module installer would report success and install nothing")
            McpOut(text, JSONObject().put("installed", info != null)
                .put("version", info?.version ?: "").put("code", info?.code ?: 0)
                .put("rootEnabled", img.settings.magisk)
                .put("modules", JSONArray(modules))
                .put("modulesUpdate", updateDir))
        },

        tool(
            "magisk_install", "Install Magisk",
            "Installs a Magisk APK into a stopped machine and turns Root on (active at the next boot). Modules are then " +
                "installed inside the guest: magisk --install-module /sdcard/module.zip, then reboot.",
            schema(mapOf("id" to s("Machine id"), "path" to s("The Magisk APK on the phone")), listOf("id", "path"))
        ) { a ->
            val id = a.getString("id")
            if (stateOf(id) == "RUNNING" || stateOf(id) == "BOOTING") throw McpError("stop machine $id first")
            val f = resolveInput(a.getString("path"))
            requireReadable(f)
            val info = MagiskSupport.install(ctx, id, Uri.fromFile(f))
            ImageStore.update(ctx, id) { it.copy(settings = it.settings.copy(magisk = true)) }
            McpOut("Magisk ${info.version} (${info.code}) installed in $id; Root is on from the next boot",
                JSONObject().put("version", info.version).put("code", info.code))
        },

        tool(
            "magisk_modules", "List Magisk modules",
            "The modules in a machine's /data/adb/modules with their version and whether they are disabled.",
            schema(mapOf("id" to s("Machine id")), listOf("id"))
        ) { a ->
            val id = a.getString("id")
            val modules = MagiskModules.list(ctx, id)
            val text = if (modules.length() == 0) "no modules in $id"
            else (0 until modules.length()).joinToString("\n") { i ->
                val o = modules.getJSONObject(i)
                "${o.getString("id")}  ${o.optString("version")}  ${o.optString("name")}" +
                    (if (o.optBoolean("disabled")) "  (disabled)" else "")
            }
            McpOut(text, JSONObject().put("modules", modules))
        },

        tool(
            "magisk_module_install", "Install a Magisk module",
            "Unpacks a module zip into /data/adb/modules of a stopped machine (the app does the unpacking itself, because " +
                "the guest's own magisk --install-module reports success and installs nothing under this emulator). Its " +
                "system/ files appear in the guest at the next boot.",
            schema(mapOf("id" to s("Machine id"), "path" to s("The module .zip on the phone")), listOf("id", "path"))
        ) { a ->
            val id = a.getString("id")
            if (stateOf(id) == "RUNNING" || stateOf(id) == "BOOTING") throw McpError("stop machine $id first")
            val f = resolveInput(a.getString("path"))
            requireReadable(f)
            val e = MagiskModules.install(ctx, id, f)
            val text = "installed ${e.id} (${e.name} ${e.version}), ${e.files} file(s)" +
                (if (e.script != null) "; it ships ${e.script}, run it inside the guest if the module needs it" else "") +
                "; visible in the guest after the next boot"
            McpOut(text, JSONObject().put("id", e.id).put("name", e.name).put("version", e.version)
                .put("files", e.files).put("script", e.script ?: ""))
        },

        tool(
            "magisk_module_remove", "Remove a Magisk module",
            "Deletes a module folder from a stopped machine.",
            schema(mapOf("id" to s("Machine id"), "module" to s("Module id (the folder name)")), listOf("id", "module"))
        ) { a ->
            val id = a.getString("id")
            if (stateOf(id) == "RUNNING" || stateOf(id) == "BOOTING") throw McpError("stop machine $id first")
            val module = a.getString("module")
            McpOut("removed $module", JSONObject().put("removed", MagiskModules.remove(ctx, id, module)))
        },

        tool(
            "magisk_remove", "Remove Magisk",
            "Takes Magisk out of a stopped machine. Modules and magisk.db stay.",
            schema(mapOf("id" to s("Machine id")), listOf("id"))
        ) { a ->
            val id = a.getString("id")
            if (stateOf(id) == "RUNNING" || stateOf(id) == "BOOTING") throw McpError("stop machine $id first")
            MagiskSupport.remove(ctx, id)
            McpOut("Magisk removed from $id", JSONObject().put("removed", true))
        },

        // ------------------------------------------------------------------ hot update
        tool(
            "hotpatch_status", "Hot patch state",
            "Which engine files and libraries are overridden from files/hotpatch (applied without reinstalling the app).",
            schema(emptyMap())
        ) { McpHot.status() },

        tool(
            "hotpatch_apply", "Apply a hot patch",
            "Unpacks a .zip with assets/… (engine files) and lib/… (native libraries) into files/hotpatch. The next boot " +
                "uses them; no APK install. Use it to fix an engine or a guest library in the field.",
            schema(mapOf("path" to s("Zip on the phone"), "clear" to b("Remove the previous patch first", true)), listOf("path"))
        ) { a -> McpHot.apply(File(a.getString("path")), a.optBoolean("clear", true)) },

        tool(
            "hotpatch_clear", "Remove the hot patch",
            "Back to the files the APK ships.",
            schema(emptyMap())
        ) { McpHot.clear() },

        tool(
            "app_update_check", "Check for a new build",
            "Asks this fork's GitHub releases (u-9v/AEmulator-Plus-MCP) for a newer APK.",
            schema(emptyMap())
        ) {
            val r = runBlocking { app.aemu.update.AppUpdateManager.checkLatestRelease() }
            val release = r.getOrElse { throw McpError("check failed: ${it.message}") }
                ?: throw McpError("no release with an APK")
            val newer = app.aemu.update.AppUpdateManager.isNewerVersion(release.tagName, BuildConfig.VERSION_NAME)
            McpOut("latest ${release.tagName} (${release.versionName}), installed ${BuildConfig.VERSION_NAME}: " +
                if (newer) "update available" else "up to date",
                JSONObject().put("tag", release.tagName).put("version", release.versionName)
                    .put("newer", newer).put("fileName", release.fileName)
                    .put("downloadUrl", release.downloadUrl).put("sizeBytes", release.sizeBytes))
        },

        tool(
            "app_update_download", "Download a new build",
            "Downloads the APK of the latest release into the app's external files dir and opens the system installer.",
            schema(emptyMap())
        ) {
            val r = runBlocking { app.aemu.update.AppUpdateManager.checkLatestRelease() }
            val release = r.getOrElse { throw McpError("check failed: ${it.message}") }
                ?: throw McpError("no release with an APK")
            val file = runBlocking {
                app.aemu.update.AppUpdateManager.downloadApk(ctx, release) { _, _, _ -> }
            }
            val started = app.aemu.update.AppUpdateManager.installApk(ctx, file)
            McpOut((if (started) "installer opened for " else "could not open the installer for ") + file.name,
                JSONObject().put("path", file.path).put("started", started))
        },
    )

    // ------------------------------------------------------------------ helpers

    private val KEYCODES = mapOf(
        "back" to 4, "home" to 3, "recents" to 187, "menu" to 82, "power" to 26,
        "volume_up" to 24, "volume_down" to 25, "enter" to 66, "delete" to 67, "tab" to 61, "space" to 62,
        "escape" to 111, "up" to 19, "down" to 20, "left" to 21, "right" to 22, "camera" to 27, "search" to 84,
        "wakeup" to 224, "sleep" to 223, "screenshot" to 120, "media_play_pause" to 85, "notification" to 83,
        "page_up" to 92, "page_down" to 93, "move_home" to 122, "move_end" to 123, "call" to 5, "endcall" to 6,
    )

    private fun tool(name: String, title: String, description: String, input: JSONObject, run: (JSONObject) -> McpOut) =
        McpTool(name, title, description, input, run)

    private fun s(desc: String) = JSONObject().put("type", "string").put("description", desc)
    private fun i(desc: String, default: Int? = null) =
        JSONObject().put("type", "integer").put("description", desc).also { if (default != null) it.put("default", default) }
    private fun b(desc: String, default: Boolean? = null) =
        JSONObject().put("type", "boolean").put("description", desc).also { if (default != null) it.put("default", default) }

    private fun schema(props: Map<String, JSONObject>, required: List<String> = emptyList()): JSONObject {
        val properties = JSONObject()
        for ((k, v) in props) properties.put(k, v)
        return JSONObject().put("type", "object").put("properties", properties)
            .put("required", JSONArray(required)).put("additionalProperties", false)
    }

    private fun image(id: String): GuestImage = ImageStore.get(ctx, id) ?: throw McpError("no machine with id $id")

    /**
     * The state the machine's own process published, checked against the process table: an app that was reinstalled or
     * killed leaves RUNNING behind, and then nothing can start that machine again.
     */
    private fun stateOf(id: String): String {
        val reported = McpConfig.states(ctx)[id] ?: "STOPPED"
        if (reported == "RUNNING" || reported == "BOOTING") {
            if (!VmSlots.snapshot(ctx).owner.containsValue(id)) {
                McpConfig.writeVmState(ctx, id, "STOPPED", 0)
                return "STOPPED"
            }
        }
        return reported
    }

    private fun vmArray(): JSONArray {
        val snapshot = VmSlots.snapshot(ctx)
        val states = McpConfig.states(ctx)
        val arr = JSONArray()
        for (img in ImageStore.list(ctx)) {
            val slot = snapshot.owner.entries.firstOrNull { it.value == img.id }?.key
            arr.put(JSONObject()
                .put("id", img.id).put("name", img.name)
                .put("android", img.release).put("api", img.api)
                .put("brand", img.brand).put("model", img.model)
                .put("engine", img.engine.name).put("arch", img.arch.id)
                .put("sizeBytes", img.sizeBytes).put("bootCount", img.bootCount)
                .put("state", states[img.id] ?: "STOPPED")
                .put("running", slot != null)
                .put("slot", slot ?: JSONObject.NULL))
        }
        return arr
    }

    private fun startVm(id: String, recovery: Boolean, lowPower: Boolean, displayId: Int, waitSeconds: Int): String {
        val img = ImageStore.get(ctx, id) ?: throw McpError("no machine with id $id")
        if (stateOf(id) == "RUNNING") return "${img.name} is already running"
        val slot = VmSlots.allocate(ctx, id)
        if (slot < 0) throw McpError("all ${VmSlots.COUNT} machine slots are in use; stop one first")
        val intent = VmActivity.intentFor(ctx, slot, id, recovery, lowPower).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (displayId > 0) {
            val options = ActivityOptions.makeBasic()
            options.setLaunchDisplayId(displayId)
            ctx.startActivity(intent, options.toBundle())
        } else {
            ctx.startActivity(intent)
        }
        if (waitSeconds <= 0) return "starting ${img.name} in slot $slot"
        val deadline = System.currentTimeMillis() + waitSeconds * 1000L
        var state = stateOf(id)
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(1200)
            state = stateOf(id)
            if (state == "RUNNING" || state == "FAILED") break
        }
        return "${img.name}: $state (slot $slot)"
    }

    private fun stopVm(id: String, waitSeconds: Int): String {
        val slot = VmSlots.snapshot(ctx).owner.entries.firstOrNull { it.value == id }?.key
            ?: run {
                McpConfig.writeVmState(ctx, id, "STOPPED", 0)   // stale: the process died without saying so
                return "$id is not running (its process was already gone)"
            }
        Keeper.requestShutdown(ctx, slot)
        val deadline = System.currentTimeMillis() + waitSeconds * 1000L
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(600)
            if (VmSlots.snapshot(ctx).owner.entries.none { it.value == id && it.key == slot }) break
        }
        return "$id stopped (slot $slot)"
    }

    private fun device(a: JSONObject, cmd: String, args: JSONObject = JSONObject(), timeoutMs: Int = 60_000): JSONObject =
        McpBridgeClient.call(ctx, vmId(a), cmd, args, timeoutMs)

    private fun vmId(a: JSONObject): String {
        val given = a.optString("vm")
        if (given.isNotEmpty()) return given
        val running = McpConfig.states(ctx).filter { it.value == "RUNNING" || it.value == "BOOTING" }.keys
        if (running.size == 1) return running.first()
        if (running.isEmpty()) throw McpError("no machine is running: vm_start one first")
        throw McpError("several machines are running (${running.joinToString()}); pass vm=<id>")
    }

    private fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"

    /**
     * The one place on the phone this app can always read and write, whatever the ROM's storage rules are: its own
     * media folder (`/storage/emulated/0/Android/media/<package>`). On Android 13+ an app targeting API 28 has neither
     * legacy external storage nor the "All files access" app-op, so Download/ is out of reach; adb can push here and
     * the app owns it.
     */
    private fun mediaDir(): File? = ctx.getExternalMediaDirs()?.firstOrNull { it != null }

    /** An absolute path, else the same name inside the media folder. */
    private fun resolveInput(path: String): File {
        val direct = File(path)
        if (direct.isFile) return direct
        val media = mediaDir()
        val alt = media?.let { File(it, path) }
        if (alt != null && alt.isFile) return alt
        val where = media?.path ?: "/storage/emulated/0/Android/media/${ctx.packageName}"
        throw McpError("no file at $path. On Android 13+ the app cannot read Download/; put it in $where " +
            "(adb push FILE $where/) and pass either its full path or just its file name.")
    }

    private fun requireReadable(f: File) {
        if (!f.isFile) throw McpError("no such file: ${f.path}")
        val reason = runCatching { f.inputStream().use { it.read() } }.exceptionOrNull()
        if (reason != null)
            throw McpError("cannot read ${f.path} (${reason.javaClass.simpleName}). Copy it to " +
                "${mediaDir()?.path ?: "the app's media folder"}, which this app always owns.")
    }

    /** Creates the parent folders and proves they are writable, so an export fails at once instead of after minutes. */
    private fun ensureWritable(path: String): File {
        val named = File(path)
        val f = if (named.isAbsolute) named else File(mediaDir() ?: throw McpError("this app has no media folder"), path)
        val dir = f.parentFile ?: throw McpError("bad path: $path")
        if (!dir.isDirectory && !dir.mkdirs()) throw McpError("cannot create ${dir.path}")
        val probe = File(dir, ".aemu-mcp-write-probe")
        val ok = runCatching { probe.writeText("x"); probe.delete() }.isSuccess
        if (!ok) throw McpError("cannot write to ${dir.path}; use ${mediaDir()?.path ?: "the app's media folder"}")
        return f
    }

    /** The accessibility tree as rows a model can read: text/description, class, and where to tap. */
    private fun compactUi(xml: String): JSONArray {
        val out = JSONArray()
        val nodeRe = Regex("<node\\b([^>]*)>")
        val attrRe = Regex("([A-Za-z0-9_:-]+)=\"([^\"]*)\"")
        for (m in nodeRe.findAll(xml)) {
            val attrs = HashMap<String, String>()
            for (x in attrRe.findAll(m.groupValues[1])) attrs[x.groupValues[1]] = x.groupValues[2]
            val text = attrs["text"].orEmpty()
            val desc = attrs["content-desc"].orEmpty()
            val clickable = attrs["clickable"] == "true"
            if (text.isEmpty() && desc.isEmpty() && !clickable) continue
            val bounds = attrs["bounds"].orEmpty()
            val center = centerOf(bounds)
            out.put(JSONObject()
                .put("text", text.take(300))
                .put("desc", desc.take(300))
                .put("class", attrs["class"].orEmpty().substringAfterLast('.'))
                .put("id", attrs["resource-id"].orEmpty())
                .put("clickable", clickable)
                .put("focused", attrs["focused"] == "true")
                .put("bounds", bounds)
                .put("center", center))
        }
        return out
    }

    private fun centerOf(bounds: String): Any {
        val m = Regex("\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]").find(bounds) ?: return JSONObject.NULL
        val v = m.groupValues
        val cx = (v[1].toInt() + v[3].toInt()) / 2
        val cy = (v[2].toInt() + v[4].toInt()) / 2
        return JSONArray().put(cx).put(cy)
    }
}

/** A guest path to the host file that holds it — the same mapping the control bridge uses. */
internal object McpGuestPaths {
    fun host(c: Context, id: String, guestPath: String): File {
        val paths = VmPaths(c, id)
        val p = guestPath.trim().ifEmpty { "/" }
        val card = Sdcard.hostDir(paths)
        if (card != null) {
            for (root in listOf("/sdcard", "/storage/emulated/0", "/storage/self/primary")) {
                if (p == root) return card
                if (p.startsWith("$root/")) return File(card, p.removePrefix("$root/"))
            }
        }
        val f = File(paths.root, p.trimStart('/'))
        val root = paths.root.canonicalFile
        if (!f.canonicalFile.path.startsWith(root.path)) throw McpError("path escapes the machine: $guestPath")
        return f
    }
}
