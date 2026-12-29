package io.github.hyperpill.media

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Two colours of the cover for the seek bar wave. Hues are voted for by how colourful each pixel is,
 * because an average turns a red and blue cover into grey.
 */
internal object WaveColors {
    /** One UI's own pair. It also shows these for a cover without colour. */
    const val BACK = 0xff8095e6.toInt()
    const val MIDDLE = 0xfff2dcc0.toInt()

    private const val BINS = 24
    private const val GREY = 0.08f
    private const val MIN_COLOUR = 0.004f
    private const val MIN_SHARE = 0.06f
    private const val MIN_LUMA = 0.56f

    /** Returns the back and the middle colour, both opaque. */
    fun pick(pixels: IntArray): IntArray {
        val weight = FloatArray(BINS)
        val x = FloatArray(BINS)
        val y = FloatArray(BINS)
        var total = 0f
        for (pixel in pixels) {
            if (pixel ushr 24 < 128) continue
            val r = pixel shr 16 and 0xff
            val g = pixel shr 8 and 0xff
            val b = pixel and 0xff
            val high = maxOf(r, g, b)
            val chroma = (high - minOf(r, g, b)) / 255f
            if (chroma < GREY) continue
            val range = chroma * 255f
            val sector = when (high) {
                r -> ((g - b) / range + 6f) % 6f
                g -> (b - r) / range + 2f
                else -> (r - g) / range + 4f
            }
            val hue = sector / 6f
            val vote = chroma * chroma
            val bin = (hue * BINS).toInt() % BINS
            weight[bin] += vote
            x[bin] += vote * cos(2f * PI.toFloat() * hue)
            y[bin] += vote * sin(2f * PI.toFloat() * hue)
            total += vote
        }
        if (pixels.isEmpty() || total / pixels.size < MIN_COLOUR) return intArrayOf(BACK, MIDDLE)

        fun near(i: Int, step: Int) = (i + step + BINS) % BINS
        val smooth = FloatArray(BINS) { 0.5f * weight[near(it, -1)] + weight[it] + 0.5f * weight[near(it, 1)] }
        fun hue(i: Int): Float {
            var sumX = 0f
            var sumY = 0f
            for (step in -1..1) {
                sumX += x[near(i, step)]
                sumY += y[near(i, step)]
            }
            return (atan2(sumY, sumX) / (2f * PI.toFloat()) + 1f) % 1f
        }
        val first = smooth.indices.maxBy { smooth[it] }
        val second = smooth.indices.filter { abs(it - first).let { gap -> min(gap, BINS - gap) } >= 3 }
            .maxBy { smooth[it] }
        val back = hue(first)
        // A cover of one colour gets a neighbouring hue, so that the layers stay apart.
        val middle = if (smooth[second] >= MIN_SHARE * smooth[first]) hue(second) else (back + 1f / 12f) % 1f
        return intArrayOf(tone(back, 0.80f, 0.66f), tone(middle, 0.70f, 0.78f))
    }

    /** Same lightness is not same brightness: blue and violet need more to show on a dark card. */
    private fun tone(hue: Float, saturation: Float, lightness: Float): Int {
        var light = lightness
        while (true) {
            val color = hsl(hue, saturation, light)
            if (luma(color) >= MIN_LUMA || light >= 0.9f) return color
            light += 0.02f
        }
    }

    fun luma(color: Int) =
        (0.299f * (color shr 16 and 0xff) + 0.587f * (color shr 8 and 0xff) + 0.114f * (color and 0xff)) / 255f

    private fun hsl(hue: Float, saturation: Float, lightness: Float): Int {
        val spread = saturation * min(lightness, 1f - lightness)
        fun channel(n: Int): Int {
            val k = (n + hue * 12f) % 12f
            return ((lightness - spread * maxOf(-1f, minOf(k - 3f, 9f - k, 1f))) * 255f + 0.5f).toInt()
        }
        return (0xff shl 24) or (channel(0) shl 16) or (channel(8) shl 8) or channel(4)
    }
}
