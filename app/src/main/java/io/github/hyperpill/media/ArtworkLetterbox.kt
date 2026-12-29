package io.github.hyperpill.media

import android.graphics.Bitmap
import android.util.LruCache
import kotlin.math.abs

/**
 * YouTube often publishes a 4:3 thumbnail with black bars baked in above and below the picture.
 * A centre crop keeps the bars, so the picture ends up shorter and its own side padding shows.
 */
internal object ArtworkLetterbox {
    private const val COLUMNS = 48
    private const val MAX_ROWS = 360
    private const val BLACK = 28

    private val knownBars = LruCache<Int, Float>(16)
    private val crops = LruCache<Int, Bitmap>(4)

    /** The same cropped instance for the same source, so that callers can keep comparing by identity. */
    fun trim(source: Bitmap): Bitmap {
        val id = source.generationId
        crops.get(id)?.takeUnless { it.isRecycled }?.let { return it }
        val bar = knownBars.get(id) ?: runCatching { measure(source) }.getOrDefault(0f).also { knownBars.put(id, it) }
        if (bar <= 0f) return source
        val cut = (bar * source.height).toInt()
        return runCatching {
            Bitmap.createBitmap(source, 0, cut, source.width, source.height - 2 * cut)
        }.getOrNull()?.also { crops.put(id, it) } ?: source
    }

    private fun measure(source: Bitmap): Float {
        val rows = source.height.coerceAtMost(MAX_ROWS)
        if (rows < 24) return 0f
        val scaled = Bitmap.createScaledBitmap(source, COLUMNS, rows, true)
        val cpu = if (scaled.config == Bitmap.Config.HARDWARE) scaled.copy(Bitmap.Config.ARGB_8888, false) else scaled
        val pixels = IntArray(COLUMNS * rows)
        cpu.getPixels(pixels, 0, COLUMNS, 0, 0, COLUMNS, rows)
        val bar = barRows(pixels, COLUMNS, rows)
        // One more row: scaling and JPEG blend the first line of the picture into the bar.
        return if (bar == 0) 0f else (bar + 1f) / rows
    }

    /** Rows to cut from the top and from the bottom. Zero unless both bars are certain. */
    fun barRows(pixels: IntArray, width: Int, height: Int): Int {
        fun lit(row: Int): Int {
            var count = 0
            for (i in row * width until (row + 1) * width) {
                val c = pixels[i]
                if (maxOf(c shr 16 and 0xff, c shr 8 and 0xff, c and 0xff) > BLACK) count++
            }
            return count
        }
        val noise = width / 24
        var top = 0
        while (top < height && lit(top) <= noise) top++
        if (top == height) return 0
        var bottom = 0
        while (lit(height - 1 - bottom) <= noise) bottom++
        val bar = minOf(top, bottom)
        if (abs(top - bottom) > maxOf(2, height / 64) || bar < height / 25 || bar > height / 4) return 0
        // The picture starts across the width at once. A logo or a vignette on black does not.
        val wide = width / 5
        val inside = maxOf(top, bottom) + 2
        return if (lit(inside) >= wide && lit(height - 1 - inside) >= wide) bar else 0
    }
}
