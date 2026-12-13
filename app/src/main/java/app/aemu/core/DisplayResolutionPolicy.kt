/* Added for AEmulator Plus, 2026-12-09. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import kotlin.math.abs
import kotlin.math.roundToInt

/** Pixel rectangle in Android top-left display coordinates. */
data class DisplayRectPx(val left: Int, val top: Int, val width: Int, val height: Int) {
    val right: Int get() = left + width
    val bottom: Int get() = top + height

    fun isFull(w: Int, h: Int): Boolean = left == 0 && top == 0 && width == w && height == h

    fun clampedTo(maxW: Int, maxH: Int): DisplayRectPx {
        if (maxW <= 0 || maxH <= 0) return DisplayRectPx(0, 0, 0, 0)
        val l = left.coerceIn(0, maxW - 1)
        val t = top.coerceIn(0, maxH - 1)
        val w = width.coerceIn(1, maxW - l)
        val h = height.coerceIn(1, maxH - t)
        return DisplayRectPx(l, t, w, h)
    }
}

/** Current runtime display geometry of a running VM (session-only; never overwrites VmSettings). */
data class ActiveDisplayState(
    val logicalWidth: Int,
    val logicalHeight: Int,
    val densityDpi: Int,
    /** Region inside the backing framebuffer/surface that holds the active image. */
    val cropRect: DisplayRectPx,
    /** Region inside raw evdev touch space ([0, bootW) x [0, bootH)) that maps to the active image. */
    val touchRect: DisplayRectPx,
    val isOverride: Boolean,
    val guestDensityForced: Boolean = false,
)

data class ParsedDisplaySettings(
    val forcedWidth: Int?,
    val forcedHeight: Int?,
    val forcedDensity: Int?,
)

data class ParsedWmDisplay(
    val physicalWidth: Int? = null,
    val physicalHeight: Int? = null,
    val overrideWidth: Int? = null,
    val overrideHeight: Int? = null,
    val physicalDensity: Int? = null,
    val overrideDensity: Int? = null,
)

data class ParsedInputFrame(
    val physicalFrame: DisplayRectPx?,
    val deviceWidth: Int?,
    val deviceHeight: Int?,
)

/** Snapshot of an active GL viewport reported by [GlHost.activeDisplayRect]. */
data class GlActiveViewport(
    val generation: Int,
    val surfaceWidth: Int,
    val surfaceHeight: Int,
    val rect: DisplayRectPx,
)

sealed class DensityAction {
    data object None : DensityAction()
    data object Reset : DensityAction()
    data class Apply(val dpi: Int) : DensityAction()
}

data class ReconciledDisplay(
    val state: ActiveDisplayState,
    val densityAction: DensityAction,
    /** Non-null when physical DPI properties (ro.aemu.dpi_x / ro.aemu.dpi_y) should be updated. */
    val physicalDpiMilli: Int? = null,
)

/**
 * Pure resolution-change parsing, proportional PPI/density calculation, and crop/touch geometry policy.
 *
 * When a guest changes its resolution mid-use (e.g. Samsung Multi-Resolution, `wm size`, or Settings -> Display),
 * the backing fb0/surface may stay at the boot dimensions while SurfaceFlinger renders into a smaller viewport or
 * letterboxed projection. This object computes:
 * - the active logical dimensions the host window should resize to,
 * - the exact crop rect to eliminate stale old-resolution frames around the new viewport,
 * - the raw evdev touch rect so input remains aligned with TouchInputMapper's physicalFrame,
 * - an equivalent logical density (PPI) that preserves UI proportions like a real device switching resolution.
 */
object DisplayResolutionPolicy {
    const val MIN_DIMENSION = 160
    const val MAX_DIMENSION = 8192
    const val MIN_DENSITY = 120
    const val MAX_DENSITY = 640

    private val DISPLAY_TAG_RE = Regex("""<display\b([^>]*)/?>""")
    private val SETTING_TAG_RE = Regex("""<setting\b([^>]*)/?>""")
    private val ATTR_RE = Regex("""(\w+)\s*=\s*"([^"]*)"""")
    private val WM_PHYSICAL_SIZE_RE = Regex("""Physical\s+size:\s*(\d+)\s*x\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val WM_OVERRIDE_SIZE_RE = Regex("""Override\s+size:\s*(\d+)\s*x\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val WM_PHYSICAL_DENSITY_RE = Regex("""Physical\s+density:\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val WM_OVERRIDE_DENSITY_RE = Regex("""Override\s+density:\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val DISPLAY_RECT_RE = Regex(
        """(?:mCurrentDisplayRect|mDisplayRect|physicalFrame)\s*=\s*(?:Rect\(\s*(\d+)\s*,\s*(\d+)\s*-\s*(\d+)\s*,\s*(\d+)\s*\)|\[\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)\s*])"""
    )
    private val DEVICE_SIZE_RE = Regex("""deviceSize\s*=\s*\[\s*(\d+)\s*,\s*(\d+)\s*]""")
    private val SURFACE_LEFT_RE = Regex("""SurfaceLeft:\s*(\d+)""")
    private val SURFACE_TOP_RE = Regex("""SurfaceTop:\s*(\d+)""")
    private val SURFACE_WIDTH_RE = Regex("""SurfaceWidth:\s*(\d+)(?:\.\d+)?(?:px)?""")
    private val SURFACE_HEIGHT_RE = Regex("""SurfaceHeight:\s*(\d+)(?:\.\d+)?(?:px)?""")
    private val SIZE_PAIR_RE = Regex("""^\s*(\d+)\s*[,xX]\s*(\d+)\s*$""")

    fun isValidSize(w: Int, h: Int): Boolean = w in MIN_DIMENSION..MAX_DIMENSION && h in MIN_DIMENSION..MAX_DIMENSION

    fun bootDefault(bootW: Int, bootH: Int, bootDensity: Int): ActiveDisplayState {
        val full = DisplayRectPx(0, 0, bootW, bootH)
        return ActiveDisplayState(
            logicalWidth = bootW,
            logicalHeight = bootH,
            densityDpi = bootDensity,
            cropRect = full,
            touchRect = full,
            isOverride = false,
            guestDensityForced = false,
        )
    }

    /**
     * Converts a GLES bottom-left viewport (vx, vy, vw, vh) on a surface of size (surfW, surfH)
     * into Android top-left coordinates.
     */
    fun glViewportToTopLeft(surfW: Int, surfH: Int, vx: Int, vy: Int, vw: Int, vh: Int): DisplayRectPx? {
        if (surfW <= 0 || surfH <= 0 || !isValidSize(vw, vh)) return null
        val top = surfH - (vy + vh)
        if (vx < 0 || top < 0 || vx + vw > surfW || top + vh > surfH) return null
        return DisplayRectPx(vx, top, vw, vh)
    }

    /** Parses `<root>/data/system/display_settings.xml` for the built-in primary display entry. */
    fun parseDisplaySettingsXml(xml: String): ParsedDisplaySettings? {
        var best: ParsedDisplaySettings? = null
        var bestScore = Int.MIN_VALUE
        for (m in DISPLAY_TAG_RE.findAll(xml)) {
            val attrs = parseAttrs(m.groupValues[1])
            val name = attrs["name"].orEmpty()
            val score = when {
                name.equals("local:0", ignoreCase = true) -> 4
                name.startsWith("local:", ignoreCase = true) -> 3
                name.contains("built-in", ignoreCase = true) -> 3
                name.startsWith("overlay:", ignoreCase = true) || name.startsWith("virtual:", ignoreCase = true) -> -10
                else -> 1
            }
            if (score < 0) continue
            val fw = attrs["forcedWidth"]?.toIntOrNull()?.takeIf { it in MIN_DIMENSION..MAX_DIMENSION }
            val fh = attrs["forcedHeight"]?.toIntOrNull()?.takeIf { it in MIN_DIMENSION..MAX_DIMENSION }
            val fd = attrs["forcedDensity"]?.toIntOrNull()?.takeIf { it in 72..1200 }
            val hasData = (fw != null && fh != null) || fd != null
            val totalScore = score * 10 + if (hasData) 5 else 0
            if (totalScore > bestScore) {
                bestScore = totalScore
                best = ParsedDisplaySettings(
                    forcedWidth = if (fw != null && fh != null) fw else null,
                    forcedHeight = if (fw != null && fh != null) fh else null,
                    forcedDensity = fd,
                )
            }
        }
        return best
    }

    /** Extracts the `value` attribute of `<setting name="[key]" value="..."/>` from settings_*.xml. */
    fun parseSettingsXml(xml: String, key: String): String? {
        for (m in SETTING_TAG_RE.findAll(xml)) {
            val attrs = parseAttrs(m.groupValues[1])
            if (attrs["name"] == key) {
                val v = attrs["value"]?.trim()
                if (!v.isNullOrEmpty() && !v.equals("null", ignoreCase = true)) return v
                return null
            }
        }
        return null
    }

    /** Parses "1080,1920" or "1080x1920" into (width, height). */
    fun parseSizePair(raw: String?): Pair<Int, Int>? {
        if (raw.isNullOrBlank()) return null
        val m = SIZE_PAIR_RE.matchEntire(raw) ?: return null
        val w = m.groupValues[1].toIntOrNull() ?: return null
        val h = m.groupValues[2].toIntOrNull() ?: return null
        return if (isValidSize(w, h)) w to h else null
    }

    /** Parses combined output of `wm size` and `wm density`. */
    fun parseWmOutput(text: String): ParsedWmDisplay {
        val ps = WM_PHYSICAL_SIZE_RE.find(text)
        val os = WM_OVERRIDE_SIZE_RE.find(text)
        val pd = WM_PHYSICAL_DENSITY_RE.find(text)
        val od = WM_OVERRIDE_DENSITY_RE.find(text)
        val pw = ps?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in MIN_DIMENSION..MAX_DIMENSION }
        val ph = ps?.groupValues?.get(2)?.toIntOrNull()?.takeIf { it in MIN_DIMENSION..MAX_DIMENSION }
        val ow = os?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in MIN_DIMENSION..MAX_DIMENSION }
        val oh = os?.groupValues?.get(2)?.toIntOrNull()?.takeIf { it in MIN_DIMENSION..MAX_DIMENSION }
        return ParsedWmDisplay(
            physicalWidth = if (pw != null && ph != null) pw else null,
            physicalHeight = if (pw != null && ph != null) ph else null,
            overrideWidth = if (ow != null && oh != null) ow else null,
            overrideHeight = if (ow != null && oh != null) oh else null,
            physicalDensity = pd?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 72..1200 },
            overrideDensity = od?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 72..1200 },
        )
    }

    /** Parses the active display projection rectangle from `dumpsys display`. */
    fun parseDumpsysDisplayRect(text: String, physicalW: Int, physicalH: Int): DisplayRectPx? {
        if (physicalW <= 0 || physicalH <= 0) return null
        for (m in DISPLAY_RECT_RE.findAll(text)) {
            val rect = matchToRect(m) ?: continue
            if (rect.left >= 0 && rect.top >= 0 && rect.right <= physicalW && rect.bottom <= physicalH &&
                isValidSize(rect.width, rect.height)
            ) {
                return rect
            }
        }
        return null
    }

    /** Parses TouchInputMapper viewport / surface geometry from `dumpsys input`. */
    fun parseDumpsysInput(text: String): ParsedInputFrame? {
        // Focus on the TouchInputMapper / built-in touch section when present to avoid matching mouse/external viewports
        val section = extractTouchSection(text)
        val pfMatch = Regex(
            """physicalFrame\s*=\s*(?:Rect\(\s*(\d+)\s*,\s*(\d+)\s*-\s*(\d+)\s*,\s*(\d+)\s*\)|\[\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)\s*])"""
        ).find(section)
        val dsMatch = DEVICE_SIZE_RE.find(section)
        if (pfMatch != null) {
            val pf = matchToRect(pfMatch)
            val dw = dsMatch?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }
            val dh = dsMatch?.groupValues?.get(2)?.toIntOrNull()?.takeIf { it > 0 }
            if (pf != null && pf.width > 0 && pf.height > 0) return ParsedInputFrame(pf, dw, dh)
        }
        // Android 5-9 TouchInputMapper format: SurfaceLeft / SurfaceTop / SurfaceWidth / SurfaceHeight
        val sw = SURFACE_WIDTH_RE.find(section)?.groupValues?.get(1)?.toIntOrNull()
        val sh = SURFACE_HEIGHT_RE.find(section)?.groupValues?.get(1)?.toIntOrNull()
        if (sw != null && sh != null && sw > 0 && sh > 0) {
            val sl = SURFACE_LEFT_RE.find(section)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val st = SURFACE_TOP_RE.find(section)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            return ParsedInputFrame(DisplayRectPx(sl, st, sw, sh), null, null)
        }
        return null
    }

    /**
     * Computes an equivalent logical density (dpi) for a new resolution so UI elements keep the same
     * physical proportions (dp width), matching how real Android phones scale density across HD/FHD/WQHD.
     *
     * Examples:
     * - 1440x2560 @ 640 -> 1080x1920 = 480, 720x1280 = 320
     * - 1440x2560 @ 560 -> 1080x1920 = 420, 720x1280 = 280
     * - Orientation-only swap (720x1280 -> 1280x720) preserves baseDensity unchanged.
     */
    fun equivalentDensityDpi(
        bootWidth: Int,
        bootHeight: Int,
        bootDensity: Int,
        newWidth: Int,
        newHeight: Int,
    ): Int {
        if (bootWidth <= 0 || bootHeight <= 0 || newWidth <= 0 || newHeight <= 0 || bootDensity <= 0) {
            return bootDensity.coerceIn(MIN_DENSITY, MAX_DENSITY)
        }
        val bootShort = minOf(bootWidth, bootHeight).toDouble()
        val newShort = minOf(newWidth, newHeight).toDouble()
        if (abs(newShort - bootShort) < 0.5) return bootDensity.coerceIn(MIN_DENSITY, MAX_DENSITY)
        val scaled = (bootDensity * newShort / bootShort).roundToInt()
        return scaled.coerceIn(MIN_DENSITY, MAX_DENSITY)
    }

    /**
     * Computes the centered aspect-fitted projection rect that SurfaceFlinger uses when projecting
     * a logical display of (logicalW, logicalH) onto a physical framebuffer of (fbW, fbH).
     */
    fun aspectFittedRect(fbW: Int, fbH: Int, logicalW: Int, logicalH: Int): DisplayRectPx {
        if (fbW <= 0 || fbH <= 0 || logicalW <= 0 || logicalH <= 0) return DisplayRectPx(0, 0, fbW.coerceAtLeast(0), fbH.coerceAtLeast(0))
        // Treat same aspect ratio (within 0.5%) as full-frame to avoid 1px rounding borders
        val fbAspect = fbW.toDouble() / fbH
        val logAspect = logicalW.toDouble() / logicalH
        if (abs(fbAspect - logAspect) / maxOf(fbAspect, logAspect) < 0.005) {
            return DisplayRectPx(0, 0, fbW, fbH)
        }
        val scale = minOf(fbW.toDouble() / logicalW, fbH.toDouble() / logicalH)
        val w = (logicalW * scale).roundToInt().coerceIn(1, fbW)
        val h = (logicalH * scale).roundToInt().coerceIn(1, fbH)
        return DisplayRectPx((fbW - w) / 2, (fbH - h) / 2, w, h)
    }

    /**
     * Computes the raw evdev touch rect inside [0, bootW) x [0, bootH) that maps host screen touches
     * accurately onto the guest's active logical display.
     */
    fun computeTouchRect(
        bootW: Int,
        bootH: Int,
        logicalW: Int,
        logicalH: Int,
        cropRect: DisplayRectPx,
        inputFrame: ParsedInputFrame?,
    ): DisplayRectPx {
        if (bootW <= 0 || bootH <= 0) return DisplayRectPx(0, 0, 0, 0)
        val full = DisplayRectPx(0, 0, bootW, bootH)
        if (inputFrame?.physicalFrame != null) {
            val pf = inputFrame.physicalFrame
            val dw = inputFrame.deviceWidth ?: bootW
            val dh = inputFrame.deviceHeight ?: bootH
            if (dw > 0 && dh > 0 && pf.width > 0 && pf.height > 0 && pf.right <= dw && pf.bottom <= dh) {
                if (pf.left == 0 && pf.top == 0 && pf.width == dw && pf.height == dh) return full
                val l = (pf.left.toDouble() * bootW / dw).roundToInt()
                val t = (pf.top.toDouble() * bootH / dh).roundToInt()
                val w = (pf.width.toDouble() * bootW / dw).roundToInt()
                val h = (pf.height.toDouble() * bootH / dh).roundToInt()
                return DisplayRectPx(l, t, w, h).clampedTo(bootW, bootH)
            }
        }
        // Fallback when dumpsys input is unavailable: if aspect ratio changed, Android letterboxes TouchInputMapper
        // into the same aspect-fitted physicalFrame; if a sub-rect crop has the same aspect (e.g. Samsung event=10
        // before WindowManager finishes), Android still scales raw evdev [0..bootW-1] across the logical display.
        val fitted = aspectFittedRect(bootW, bootH, logicalW, logicalH)
        if (!fitted.isFull(bootW, bootH)) return fitted
        if (!cropRect.isFull(bootW, bootH) &&
            abs(cropRect.width.toDouble() / cropRect.height - bootW.toDouble() / bootH) > 0.01
        ) {
            return cropRect.clampedTo(bootW, bootH)
        }
        return full
    }

    /**
     * Reconciles all available signals (GL active viewport, display_settings.xml, settings_global/secure,
     * `wm size`/`wm density`, `dumpsys display`, `dumpsys input`) into a single consistent [ReconciledDisplay].
     */
    fun reconcile(
        bootW: Int,
        bootH: Int,
        bootDensity: Int,
        screenDiagonal10: Int,
        glViewport: GlActiveViewport?,
        xmlSettings: ParsedDisplaySettings?,
        globalSizeForced: Pair<Int, Int>?,
        secureDensityForced: Int?,
        wm: ParsedWmDisplay?,
        dumpsysDisplayRect: DisplayRectPx?,
        inputFrame: ParsedInputFrame?,
        previousState: ActiveDisplayState,
        lastAutoAppliedDensity: Int?,
    ): ReconciledDisplay {
        val physW = wm?.physicalWidth ?: bootW
        val physH = wm?.physicalHeight ?: bootH
        val baseDensity = wm?.physicalDensity ?: bootDensity

        // 1. Determine the active logical size (priority: wm override -> display_settings.xml -> global setting -> GL sub-viewport -> boot)
        val xmlSize = if (xmlSettings?.forcedWidth != null && xmlSettings.forcedHeight != null) {
            xmlSettings.forcedWidth to xmlSettings.forcedHeight
        } else null
        val glSubRect = glViewport?.takeIf {
            it.surfaceWidth > 0 && it.surfaceHeight > 0 &&
                !it.rect.isFull(it.surfaceWidth, it.surfaceHeight) &&
                isValidSize(it.rect.width, it.rect.height)
        }
        val glResizedSurface = glViewport?.takeIf {
            isValidSize(it.surfaceWidth, it.surfaceHeight) &&
                (it.surfaceWidth != bootW || it.surfaceHeight != bootH)
        }

        val (logicalW, logicalH, isOverride) = when {
            wm?.overrideWidth != null && wm.overrideHeight != null ->
                Triple(wm.overrideWidth, wm.overrideHeight, wm.overrideWidth != physW || wm.overrideHeight != physH)
            xmlSize != null ->
                Triple(xmlSize.first, xmlSize.second, xmlSize.first != bootW || xmlSize.second != bootH)
            globalSizeForced != null ->
                Triple(globalSizeForced.first, globalSizeForced.second, globalSizeForced.first != bootW || globalSizeForced.second != bootH)
            glSubRect != null ->
                Triple(glSubRect.rect.width, glSubRect.rect.height, true)
            glResizedSurface != null ->
                Triple(glResizedSurface.rect.width, glResizedSurface.rect.height, true)
            else ->
                Triple(bootW, bootH, false)
        }

        // 2. Determine crop rect in backing framebuffer coordinates (bootW x bootH, or glViewport's surface size)
        val backingW = glViewport?.surfaceWidth?.takeIf { it > 0 } ?: bootW
        val backingH = glViewport?.surfaceHeight?.takeIf { it > 0 } ?: bootH
        val cropRect = when {
            glSubRect != null -> glSubRect.rect.clampedTo(backingW, backingH)
            dumpsysDisplayRect != null && !dumpsysDisplayRect.isFull(backingW, backingH) ->
                dumpsysDisplayRect.clampedTo(backingW, backingH)
            isOverride -> aspectFittedRect(backingW, backingH, logicalW, logicalH)
            else -> DisplayRectPx(0, 0, backingW, backingH)
        }

        // 3. Determine logical density and whether the host should auto-adjust it via `wm density`
        val guestForcedDensity = wm?.overrideDensity ?: xmlSettings?.forcedDensity ?: secureDensityForced
        val equivalentDpi = equivalentDensityDpi(bootW, bootH, baseDensity, logicalW, logicalH)
        val sizeChangedFromPrev = logicalW != previousState.logicalWidth || logicalH != previousState.logicalHeight

        val densityAction: DensityAction
        val effectiveDensity: Int
        val guestOwnsDensity: Boolean

        if (!isOverride) {
            if (guestForcedDensity != null && lastAutoAppliedDensity != null && guestForcedDensity == lastAutoAppliedDensity) {
                densityAction = DensityAction.Reset
                effectiveDensity = baseDensity
                guestOwnsDensity = false
            } else {
                densityAction = DensityAction.None
                effectiveDensity = guestForcedDensity ?: baseDensity
                guestOwnsDensity = guestForcedDensity != null
            }
        } else {
            val guestAlreadyAdjusted = guestForcedDensity != null &&
                guestForcedDensity != lastAutoAppliedDensity &&
                guestForcedDensity != baseDensity &&
                (!sizeChangedFromPrev || guestForcedDensity != previousState.densityDpi)

            if (guestAlreadyAdjusted) {
                densityAction = DensityAction.None
                effectiveDensity = guestForcedDensity
                guestOwnsDensity = true
            } else if (equivalentDpi != baseDensity && guestForcedDensity != equivalentDpi) {
                densityAction = DensityAction.Apply(equivalentDpi)
                effectiveDensity = equivalentDpi
                guestOwnsDensity = false
            } else if (equivalentDpi == baseDensity && guestForcedDensity != null &&
                lastAutoAppliedDensity != null && guestForcedDensity == lastAutoAppliedDensity
            ) {
                densityAction = DensityAction.Reset
                effectiveDensity = baseDensity
                guestOwnsDensity = false
            } else {
                densityAction = DensityAction.None
                effectiveDensity = guestForcedDensity ?: equivalentDpi
                guestOwnsDensity = guestForcedDensity != null && guestForcedDensity != lastAutoAppliedDensity
            }
        }

        // 4. Touch mapping rect
        val touchRect = computeTouchRect(bootW, bootH, logicalW, logicalH, cropRect, inputFrame)

        // 5. Physical PPI (ro.aemu.dpi_x / ro.aemu.dpi_y) when a physical screen diagonal is configured
        val physicalDpiMilli = if (screenDiagonal10 > 0) {
            DisplaySpoof.dpiMilli(logicalW, logicalH, screenDiagonal10).takeIf { it > 0 }
        } else null

        return ReconciledDisplay(
            state = ActiveDisplayState(
                logicalWidth = logicalW,
                logicalHeight = logicalH,
                densityDpi = effectiveDensity,
                cropRect = cropRect,
                touchRect = touchRect,
                isOverride = isOverride,
                guestDensityForced = guestOwnsDensity,
            ),
            densityAction = densityAction,
            physicalDpiMilli = physicalDpiMilli,
        )
    }

    private fun parseAttrs(raw: String): Map<String, String> {
        val out = HashMap<String, String>()
        for (m in ATTR_RE.findAll(raw)) out[m.groupValues[1]] = m.groupValues[2]
        return out
    }

    private fun matchToRect(m: MatchResult): DisplayRectPx? {
        val l = (m.groupValues[1].ifEmpty { m.groupValues[5] }).toIntOrNull() ?: return null
        val t = (m.groupValues[2].ifEmpty { m.groupValues[6] }).toIntOrNull() ?: return null
        val r = (m.groupValues[3].ifEmpty { m.groupValues[7] }).toIntOrNull() ?: return null
        val b = (m.groupValues[4].ifEmpty { m.groupValues[8] }).toIntOrNull() ?: return null
        if (r <= l || b <= t) return null
        return DisplayRectPx(l, t, r - l, b - t)
    }

    private fun extractTouchSection(text: String): String {
        val idx = text.indexOf("Touch Input Mapper")
        if (idx < 0) return text
        val nextDevice = text.indexOf("\n    Device ", idx + 1)
        return if (nextDevice > idx) text.substring(idx, nextDevice) else text.substring(idx)
    }
}
