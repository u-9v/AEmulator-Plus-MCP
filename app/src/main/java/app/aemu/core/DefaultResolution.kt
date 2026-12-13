package app.aemu.core

import android.content.Context

/**
 * Added for AEmulator Plus (2026-12-09): the screen size a newly imported firmware starts with, by Android version.
 *
 * One size for every release (540x960) was too small for a 12+ guest on a 1272x2800 phone and too big for a 1.x one, and a
 * guest whose screen is much larger than its heap (SystemUI: OutOfMemoryError in the lock screen's wallpaper bitmap) breaks.
 *
 *     pre-1.0              320x240
 *     1.0 1.1 1.5 1.6      320x480
 *     2.0 .. 2.3           480x800
 *     3.x                  1280x800
 *     4.0 .. 4.4           720x1280
 *     5.x 6.x 7.x          1080x1920
 *     8.x 9 10 11          1080x2160
 *     12+                  the host's size, 100 px less in height
 *
 * A size is only taken when its height is at least [MARGIN] px below the host display's; otherwise the previous tier is
 * taken, and so on down to the first one (the 3.x tablet size is skipped on the way down, it only belongs to 3.x). Only new imports get this: the settings of an image already in the library are kept.
 */
internal object DefaultResolution {
    const val MARGIN = 100

    class Size(val width: Int, val height: Int, val density: Int)

    private class Tier(val width: Int, val height: Int, val density: Int)

    /** in release order: "previous tier" is the one before in this list */
    private val TIERS = listOf(
        Tier(320, 240, 160),    // 0 pre-1.0
        Tier(320, 480, 160),    // 1 1.0 - 1.6
        Tier(480, 800, 240),    // 2 2.x
        Tier(1280, 800, 160),   // 3 3.x
        Tier(720, 1280, 320),   // 4 4.x
        Tier(1080, 1920, 480),  // 5 5.x - 7.x
        Tier(1080, 2160, 420),  // 6 8.x - 11
    )
    private const val TABLET_TIER = 3
    private const val HOST_TIER = 7

    /** the tier of an Android API level; [legacy] is the pre-1.0 build */
    fun tierOf(api: Int, legacy: Boolean): Int = when {
        legacy -> 0
        api <= 4 -> 1
        api <= 10 -> 2
        api <= 13 -> 3
        api <= 20 -> 4
        api <= 25 -> 5
        api <= 30 -> 6
        else -> HOST_TIER
    }

    /** [hostWidth] x [hostHeight]: the phone's screen in portrait, in pixels; [hostDpi] its density */
    fun pick(api: Int, legacy: Boolean, hostWidth: Int, hostHeight: Int, hostDpi: Int): Size {
        val limit = hostHeight - MARGIN
        val own = tierOf(api, legacy)
        var t = own
        if (t == HOST_TIER) return Size(hostWidth.coerceAtLeast(2) and -2, limit.coerceAtLeast(2) and -2, hostDpi)
        while (t > 0 && TIERS[t].height > limit) {
            t--
            // 1280x800 is the 3.x tablet size (landscape, wider than a phone's screen): only 3.x itself uses it
            if (t == TABLET_TIER && own != TABLET_TIER) t--
        }
        return TIERS[t].let { Size(it.width, it.height, it.density) }
    }

    /** the phone's natural (portrait) screen size and density */
    fun hostPortrait(ctx: Context): Triple<Int, Int, Int> {
        val point = android.graphics.Point()
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
        @Suppress("DEPRECATION") wm.defaultDisplay.getRealSize(point)
        return Triple(minOf(point.x, point.y), maxOf(point.x, point.y), ctx.resources.displayMetrics.densityDpi)
    }
}
