/* Added for AEmulator Plus, 2026-12-09. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import android.os.Build
import android.os.FileObserver
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.io.File

/**
 * Watches a running guest VM for mid-use display resolution / density changes and reconciles:
 * - active logical width/height (session-only; never mutates [VmSettings]),
 * - equivalent logical density (PPI) via `wm density` (and `ro.aemu.dpi_x`/`ro.aemu.dpi_y` when physical diagonal is set),
 * - framebuffer/GL surface crop rect (so stale pixels from the previous resolution are never shown),
 * - evdev touch mapping rect (so touch input stays aligned with TouchInputMapper).
 */
class DisplayResolutionMonitor(
    private val root: File,
    private val bootWidth: Int,
    private val bootHeight: Int,
    private val bootDensity: Int,
    private val screenDiagonal10: Int,
    private val isBooted: () -> Boolean,
    private val isStopping: () -> Boolean,
    private val guestShell: (String, Long) -> String,
    private val setProp: (String, String) -> Unit,
    private val glActiveRect: () -> IntArray? = { GlHost.activeDisplayRect() },
    private val setGlCrop: (Int, Int, Int, Int) -> Unit = { l, t, w, h -> GlHost.setDisplayCrop(l, t, w, h) },
    private val log: (String) -> Unit,
    private val onChange: (ActiveDisplayState) -> Unit,
) {
    @Volatile
    var currentState: ActiveDisplayState = DisplayResolutionPolicy.bootDefault(bootWidth, bootHeight, bootDensity)
        private set

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var sysObserver: FileObserver? = null
    private var userSettingsObserver: FileObserver? = null
    @Volatile private var stopped = false

    private var pendingTask: Runnable? = null
    private var lastAutoAppliedDensity: Int? = null
    private var lastPhysicalDpiMilli: Int? = null
    private var lastGlCrop: DisplayRectPx? = null
    private var suppressFileTriggerUntilMs = 0L

    private companion object {
        const val DEBOUNCE_FILE_MS = 180L
        const val DEBOUNCE_GL_MS = 120L
        const val DEBOUNCE_PROP_MS = 180L
        const val SHELL_TIMEOUT_MS = 6_000L
        const val SELF_SUPPRESS_MS = 1_500L
        const val WATCH_MASK = FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO or FileObserver.CREATE or FileObserver.DELETE

        val WATCHED_PROPS = setOf(
            "sys.display-size",
            "persist.sys.display_size",
            "persist.sys.display.size",
            "persist.sys.rog.configmode",
            "persist.sys.rog.width",
            "persist.sys.rog.height",
        )
    }

    @Synchronized
    fun start() {
        if (thread != null) return
        stopped = false
        val ht = HandlerThread("aemu-display-mon").apply { isDaemon = true; start() }
        thread = ht
        handler = Handler(ht.looper)
        attachObservers()
        // Check persisted display_settings.xml immediately (fast file-only pass, no guest shell yet)
        scheduleReconcile(50L, queryShell = false)
    }

    @Synchronized
    fun stop() {
        stopped = true
        pendingTask?.let { handler?.removeCallbacks(it) }
        pendingTask = null
        runCatching { sysObserver?.stopWatching() }
        runCatching { userSettingsObserver?.stopWatching() }
        sysObserver = null
        userSettingsObserver = null
        handler = null
        thread?.quitSafely()
        thread = null
        runCatching { setGlCrop(0, 0, 0, 0) }
        lastGlCrop = null
    }

    fun onProp(key: String) {
        if (stopped || isStopping()) return
        if (key in WATCHED_PROPS || key.startsWith("persist.sys.rog.")) {
            scheduleReconcile(DEBOUNCE_PROP_MS, queryShell = true)
        }
    }

    fun onGlViewportChanged() {
        if (stopped || isStopping()) return
        scheduleReconcile(DEBOUNCE_GL_MS, queryShell = true)
    }

    fun onBootCompleted() {
        if (stopped || isStopping()) return
        attachObservers()
        scheduleReconcile(500L, queryShell = true)
    }

    @Synchronized
    private fun attachObservers() {
        if (stopped) return
        val sysDir = File(root, "data/system")
        if (sysObserver == null && sysDir.isDirectory) {
            sysObserver = makeDirObserver(sysDir) { path ->
                if (path == "display_settings.xml" && SystemClock.elapsedRealtime() >= suppressFileTriggerUntilMs) {
                    scheduleReconcile(DEBOUNCE_FILE_MS, queryShell = true)
                }
            }
        }
        val userDir = File(root, "data/system/users/0")
        if (userSettingsObserver == null && userDir.isDirectory) {
            userSettingsObserver = makeDirObserver(userDir) { path ->
                if ((path == "settings_global.xml" || path == "settings_secure.xml") &&
                    SystemClock.elapsedRealtime() >= suppressFileTriggerUntilMs
                ) {
                    scheduleReconcile(DEBOUNCE_FILE_MS, queryShell = true)
                }
            }
        }
    }

    private fun makeDirObserver(dir: File, onPath: (String) -> Unit): FileObserver? = runCatching {
        val observer = if (Build.VERSION.SDK_INT >= 29) {
            object : FileObserver(dir, WATCH_MASK) {
                override fun onEvent(event: Int, path: String?) {
                    if (path != null) onPath(path)
                }
            }
        } else {
            @Suppress("DEPRECATION")
            object : FileObserver(dir.absolutePath, WATCH_MASK) {
                override fun onEvent(event: Int, path: String?) {
                    if (path != null) onPath(path)
                }
            }
        }
        observer.startWatching()
        observer
    }.getOrNull()

    @Synchronized
    private fun scheduleReconcile(delayMs: Long, queryShell: Boolean) {
        val h = handler ?: return
        if (stopped) return
        pendingTask?.let { h.removeCallbacks(it) }
        val task = Runnable { reconcileNow(queryShell) }
        pendingTask = task
        h.postDelayed(task, delayMs)
    }

    private fun reconcileNow(allowShell: Boolean) {
        if (stopped || isStopping()) return
        val glRaw = runCatching { glActiveRect() }.getOrNull()
        val glVp = glRaw?.takeIf { it.size >= 7 }?.let {
            GlActiveViewport(
                generation = it[0],
                surfaceWidth = it[1],
                surfaceHeight = it[2],
                rect = DisplayRectPx(it[3], it[4], it[5], it[6]),
            )
        }

        val xmlSettings = readTextOrNull(File(root, "data/system/display_settings.xml"))
            ?.let(DisplayResolutionPolicy::parseDisplaySettingsXml)
        val globalSize = readTextOrNull(File(root, "data/system/users/0/settings_global.xml"))
            ?.let { DisplayResolutionPolicy.parseSettingsXml(it, "display_size_forced") }
            ?.let(DisplayResolutionPolicy::parseSizePair)
        val secureDensity = readTextOrNull(File(root, "data/system/users/0/settings_secure.xml"))
            ?.let { DisplayResolutionPolicy.parseSettingsXml(it, "display_density_forced") }
            ?.toIntOrNull()

        var wm: ParsedWmDisplay? = null
        var dumpsysDisplayRect: DisplayRectPx? = null
        var inputFrame: ParsedInputFrame? = null

        val booted = isBooted()
        if (allowShell && booted && !stopped && !isStopping()) {
            val needFullDump = currentState.isOverride ||
                xmlSettings?.forcedWidth != null ||
                globalSize != null ||
                (glVp != null && !glVp.rect.isFull(glVp.surfaceWidth, glVp.surfaceHeight))
            val cmd = if (needFullDump) {
                "wm size 2>/dev/null; wm density 2>/dev/null; echo ===AEMU_DISP===; dumpsys display 2>/dev/null; echo ===AEMU_INP===; dumpsys input 2>/dev/null"
            } else {
                "wm size 2>/dev/null; wm density 2>/dev/null"
            }
            val out = runCatching { guestShell(cmd, SHELL_TIMEOUT_MS) }.getOrNull()
            if (!out.isNullOrBlank()) {
                val dispSplit = out.split("===AEMU_DISP===", limit = 2)
                wm = DisplayResolutionPolicy.parseWmOutput(dispSplit[0])
                if (dispSplit.size == 2) {
                    val inpSplit = dispSplit[1].split("===AEMU_INP===", limit = 2)
                    val physW = wm.physicalWidth ?: bootWidth
                    val physH = wm.physicalHeight ?: bootHeight
                    dumpsysDisplayRect = DisplayResolutionPolicy.parseDumpsysDisplayRect(inpSplit[0], physW, physH)
                    if (inpSplit.size == 2) {
                        inputFrame = DisplayResolutionPolicy.parseDumpsysInput(inpSplit[1])
                    }
                } else if (wm.overrideWidth != null && wm.overrideHeight != null && !stopped && !isStopping()) {
                    // Initial lightweight wm query discovered an override — fetch display & input geometry too
                    val extra = runCatching {
                        guestShell("dumpsys display 2>/dev/null; echo ===AEMU_INP===; dumpsys input 2>/dev/null", SHELL_TIMEOUT_MS)
                    }.getOrNull()
                    if (!extra.isNullOrBlank()) {
                        val inpSplit = extra.split("===AEMU_INP===", limit = 2)
                        val physW = wm.physicalWidth ?: bootWidth
                        val physH = wm.physicalHeight ?: bootHeight
                        dumpsysDisplayRect = DisplayResolutionPolicy.parseDumpsysDisplayRect(inpSplit[0], physW, physH)
                        if (inpSplit.size == 2) {
                            inputFrame = DisplayResolutionPolicy.parseDumpsysInput(inpSplit[1])
                        }
                    }
                }
            }
        }

        if (stopped || isStopping()) return

        val reconciled = DisplayResolutionPolicy.reconcile(
            bootW = bootWidth,
            bootH = bootHeight,
            bootDensity = bootDensity,
            screenDiagonal10 = screenDiagonal10,
            glViewport = glVp,
            xmlSettings = xmlSettings,
            globalSizeForced = globalSize,
            secureDensityForced = secureDensity,
            wm = wm,
            dumpsysDisplayRect = dumpsysDisplayRect,
            inputFrame = inputFrame,
            previousState = currentState,
            lastAutoAppliedDensity = lastAutoAppliedDensity,
        )

        // Apply equivalent density in guest when needed
        if (booted && !stopped && !isStopping()) {
            when (val act = reconciled.densityAction) {
                is DensityAction.Apply -> {
                    suppressFileTriggerUntilMs = SystemClock.elapsedRealtime() + SELF_SUPPRESS_MS
                    val ok = runCatching { guestShell("wm density ${act.dpi}", SHELL_TIMEOUT_MS) }.isSuccess
                    if (ok) {
                        lastAutoAppliedDensity = act.dpi
                        log("display: auto-set density to ${act.dpi} dpi for ${reconciled.state.logicalWidth}x${reconciled.state.logicalHeight} (boot ${bootWidth}x${bootHeight}@${bootDensity})")
                    }
                }
                DensityAction.Reset -> {
                    suppressFileTriggerUntilMs = SystemClock.elapsedRealtime() + SELF_SUPPRESS_MS
                    val ok = runCatching { guestShell("wm density reset", SHELL_TIMEOUT_MS) }.isSuccess
                    if (ok) {
                        lastAutoAppliedDensity = null
                        log("display: reset auto-set density to boot ${bootDensity} dpi for ${reconciled.state.logicalWidth}x${reconciled.state.logicalHeight}")
                    }
                }
                DensityAction.None -> {}
            }
        }

        // Keep physical PPI properties aligned when a physical screen diagonal is configured
        val physDpi = reconciled.physicalDpiMilli
        if (physDpi != null && physDpi != lastPhysicalDpiMilli) {
            val v = physDpi.toString()
            setProp("ro.aemu.dpi_x", v)
            setProp("ro.aemu.dpi_y", v)
            lastPhysicalDpiMilli = physDpi
        }

        // Synchronize explicit GL crop (0,0,0,0 clears explicit override when full-frame)
        val backingW = glVp?.surfaceWidth?.takeIf { it > 0 } ?: bootWidth
        val backingH = glVp?.surfaceHeight?.takeIf { it > 0 } ?: bootHeight
        val desiredCrop = if (reconciled.state.cropRect.isFull(backingW, backingH)) {
            DisplayRectPx(0, 0, 0, 0)
        } else {
            reconciled.state.cropRect
        }
        if (desiredCrop != lastGlCrop) {
            lastGlCrop = desiredCrop
            runCatching { setGlCrop(desiredCrop.left, desiredCrop.top, desiredCrop.width, desiredCrop.height) }
        }

        // Notify UI / VM listeners if geometry or density changed
        val next = reconciled.state
        if (next != currentState) {
            currentState = next
            log(
                "display: active ${next.logicalWidth}x${next.logicalHeight} @ ${next.densityDpi} dpi " +
                    "(crop=${next.cropRect.left},${next.cropRect.top} ${next.cropRect.width}x${next.cropRect.height}, " +
                    "touch=${next.touchRect.left},${next.touchRect.top} ${next.touchRect.width}x${next.touchRect.height}, " +
                    "override=${next.isOverride})"
            )
            onChange(next)
        }
    }

    private fun readTextOrNull(f: File): String? =
        if (f.isFile) runCatching { f.readText() }.getOrNull() else null
}
