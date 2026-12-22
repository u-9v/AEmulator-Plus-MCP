/* Added for AEmulator Plus, 2026-12-17: splash screens (a static picture shown until the guest draws). GPL-3.0; see LICENSE and NOTICE.md.
   Modified for AEmulator Plus (2026-12-18): MediaTek logo.bin and any-size framebuffer dumps (SplashRaw); the splash and the logo of a firmware are both kept. */
package app.aemu.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream

/**
 * Where splash screens live and how a firmware's splash file is read.
 *
 * [VmSettings.splash]: "" = the default of the app settings (none until one is picked), [NONE] = no splash for this machine,
 * otherwise the name of a PNG in the machine's folder: [FIRMWARE_SPLASH] / [FIRMWARE_LOGO] came with the firmware (its splash.* and
 * its logo.* files are both kept, so either can be chosen), [IMPORTED] is the one picture older imports kept, "splash-<n>.png" was picked by hand.
 */
object SplashScreens {
    const val NONE = "none"
    const val IMPORTED = "splash.png"
    const val FIRMWARE_SPLASH = "splash-fw-splash.png"
    const val FIRMWARE_LOGO = "splash-fw-logo.png"
    /** The largest splash file or partition read. */
    const val MAX_BYTES = 64 shl 20
    private const val MAX_SIDE = 4096

    private const val PICTURES = "png|bmp|jpe?g|webp|gif|heic|heif|avif"
    /** splash / logo (Qualcomm and MediaTek name the boot picture's partition or file either way), slot "_a" or "_b", optional .img / .bin or a picture suffix, optional .lz4. */
    private val NAME = Regex("(?i)(splash|logo)(_[ab])?(\\.(img|bin|$PICTURES))?(\\.lz4)?")
    private val OWN_FILE = Regex("splash(-\\d+|-fw-(splash|logo))?\\.png")

    fun isSplashName(base: String) = NAME.matches(base)

    /**
     * How sure a name is to be the firmware's boot picture: 3 splash.*, 2 logo / logo.img / logo.bin (a partition dump), 1 logo.png and the other
     * picture files (could be any artwork shipped in a package), 0 no splash. A better-ranked file replaces an earlier, worse one.
     */
    fun rank(base: String): Int {
        val m = NAME.matchEntire(base) ?: return 0
        if (m.groupValues[1].equals("splash", true)) return 3
        val ext = m.groupValues[3].removePrefix(".").lowercase()
        return if (ext.isEmpty() || ext == "img" || ext == "bin") 2 else 1
    }
    fun isOwnFile(name: String) = OWN_FILE.matches(name)

    /** "splash" or "logo" for a name [isSplashName] accepts: a firmware may carry both, and each is kept. */
    fun family(base: String): String? = NAME.matchEntire(base)?.groupValues?.get(1)?.lowercase()

    /** The file in the machine's folder that holds the firmware's [family] picture. */
    fun firmwareFile(family: String) = if (family == "splash") FIRMWARE_SPLASH else FIRMWARE_LOGO

    /** A picture that came with the firmware (not one the person chose): never cleaned up when another is picked. */
    fun isFirmwareFile(name: String) = name == IMPORTED || name == FIRMWARE_SPLASH || name == FIRMWARE_LOGO

    /** Of the pictures an import took ([family] -> [rank]), the file the machine starts with: the best ranked, splash before logo on a tie; null for none. */
    fun firmwareChoice(taken: Map<String, Int>): String? =
        taken.entries.maxWithOrNull(compareBy<Map.Entry<String, Int>>({ it.value }, { it.key == "splash" }))?.let { firmwareFile(it.key) }

    fun appDefault(ctx: Context) = File(File(ctx.filesDir, "splash"), "default.png")

    /** The picture a machine shows while it starts, or null for none. */
    fun resolve(ctx: Context, id: String, s: VmSettings): File? = when {
        s.splash == NONE -> null
        isOwnFile(s.splash) -> File(VmPaths(ctx, id).dir, s.splash).takeIf { it.isFile } ?: appDefault(ctx).takeIf { it.isFile }
        else -> appDefault(ctx).takeIf { it.isFile }
    }

    /** Decodes [data] and stores it as a PNG at [dest]; false when it is no picture this can read. */
    fun save(data: ByteArray, dest: File): Boolean {
        val bitmap = runCatching { decode(data) }.getOrNull() ?: return false
        return runCatching {
            dest.parentFile?.mkdirs()
            val part = File(dest.parentFile, dest.name + ".tmp")
            val written = part.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            written && part.renameTo(dest)
        }.getOrDefault(false).also { bitmap.recycle() }
    }

    /** At most [MAX_BYTES] of [input]; null when there is more. */
    fun read(input: InputStream): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(1 shl 16)
        while (true) {
            val n = input.read(buf)
            if (n < 0) return out.toByteArray()
            if (out.size() + n > MAX_BYTES) return null
            out.write(buf, 0, n)
        }
    }

    /**
     * A picture file, or a splash / logo partition: MediaTek's logo.bin (see [SplashRaw]), Qualcomm's "SPLASH!!" header (BGR888, plain
     * or RLE), pictures packed behind a vendor header (gzip'ed or not, the first one is the boot picture), or a headerless framebuffer dump.
     */
    fun decode(data: ByteArray): Bitmap? {
        picture(data, 0)?.let { return it }
        runCatching { SplashRaw.mtkLogo(data) }.getOrNull()?.let { return bitmap(it) }
        // headers and packed pictures start on a 512 byte boundary
        for (at in 0 until minOf(data.size - 24, 4 shl 20) step 512) {
            if (matches(data, at, "SPLASH!!")) qualcomm(data, at)?.let { return it }
            if (data[at] == 0x1f.toByte() && data[at + 1] == 0x8b.toByte() && data[at + 2] == 8.toByte()) {
                val inner = runCatching { read(GZIPInputStream(ByteArrayInputStream(data, at, data.size - at))) }.getOrNull()
                if (inner != null) picture(inner, 0)?.let { return it }
            }
            if (at > 0) picture(data, at)?.let { return it }
        }
        return runCatching { SplashRaw.framebuffer(data) }.getOrNull()?.let { bitmap(it) }
    }

    private fun bitmap(p: RawPicture): Bitmap = Bitmap.createBitmap(p.argb, p.width, p.height, Bitmap.Config.ARGB_8888)

    private fun matches(d: ByteArray, at: Int, s: String) = at + s.length <= d.size && s.indices.all { d[at + it] == s[it].code.toByte() }

    private fun picture(d: ByteArray, at: Int): Bitmap? {
        if (d.size - at < 16) return null
        fun b(i: Int) = d[at + i].toInt() and 255
        val known = (b(0) == 0x89 && matches(d, at + 1, "PNG")) || (b(0) == 0xff && b(1) == 0xd8 && b(2) == 0xff) ||
            (matches(d, at, "BM") && b(6) == 0 && b(7) == 0 && b(8) == 0 && b(9) == 0) || matches(d, at, "GIF8") ||
            (matches(d, at, "RIFF") && matches(d, at + 8, "WEBP")) || matches(d, at + 4, "ftyp")
        if (!known) return null
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(d, at, d.size - at, o)
        if (o.outWidth <= 0 || o.outHeight <= 0) return null
        var sample = 1
        while (maxOf(o.outWidth, o.outHeight) / sample > MAX_SIDE) sample *= 2
        return BitmapFactory.decodeByteArray(d, at, d.size - at, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    private fun qualcomm(d: ByteArray, at: Int): Bitmap? {
        if (at + 512 >= d.size) return null
        val h = ByteBuffer.wrap(d, at + 8, 12).order(ByteOrder.LITTLE_ENDIAN)
        val width = h.int
        val height = h.int
        val type = h.int
        if (width !in 1..MAX_SIDE || height !in 1..MAX_SIDE || type !in 0..1) return null
        val px = IntArray(width * height)
        var i = at + 512
        var n = 0
        fun pixel() {
            px[n++] = -0x1000000 or ((d[i + 2].toInt() and 255) shl 16) or ((d[i + 1].toInt() and 255) shl 8) or (d[i].toInt() and 255)
        }
        if (type == 0) {
            while (n < px.size && i + 3 <= d.size) { pixel(); i += 3 }
        } else {
            while (n < px.size && i < d.size) {
                val c = d[i++].toInt() and 255
                var count = (c and 127) + 1
                if (c >= 128) {
                    if (i + 3 > d.size) break
                    while (count-- > 0 && n < px.size) pixel()
                    i += 3
                } else while (count-- > 0 && n < px.size && i + 3 <= d.size) { pixel(); i += 3 }
            }
        }
        if (n < px.size) return null
        return Bitmap.createBitmap(px, width, height, Bitmap.Config.ARGB_8888)
    }

    /** The rule that ends the splash: at least [MIN_PIXELS] pixels of the frame about to be shown are not black. */
    private const val MIN_PIXELS = 10
    fun hasContent(b: Bitmap, left: Int = 0, top: Int = 0, width: Int = b.width, height: Int = b.height): Boolean {
        val row = IntArray(width)
        var seen = 0
        for (y in top until top + height) {
            b.getPixels(row, 0, width, left, y, width, 1)
            for (c in row) if (c and 0xffffff != 0 && ++seen >= MIN_PIXELS) return true
        }
        return false
    }
}
