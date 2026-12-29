package io.github.hyperpill.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ComposeShader
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RadialGradient
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import androidx.core.graphics.ColorUtils
import io.github.hyperpill.anim.ArtworkGate
import io.github.hyperpill.anim.ImmersiveLayoutSpec
import io.github.hyperpill.media.ImmersiveTrack
import io.github.hyperpill.media.WaveColors
import java.util.concurrent.Executors

/** Palette work runs once per cover, never on the SystemUI render path. */
internal class ImmersiveBackdrop {
    // MediaSession may re-parcel the same cover under a fresh Bitmap generation ID.
    class Palette(val fingerprint: Int, val colors: IntArray)

    private val handler = Handler(Looper.getMainLooper())
    private val paint = Paint(Paint.DITHER_FLAG)
    private var shader: RuntimeShader? = null
    private var failed = false
    private var request = 0
    private var mix = 1f
    val changing get() = fraction < 1f
    val breathing get() = shader != null
    private var spec: ImmersiveLayoutSpec? = null
    private val colors = DEFAULT.copyOf()
    private val from = DEFAULT.copyOf()
    private var to = DEFAULT
    private var fraction = 1f
    private var paletteDirty = false
    private var time = 0f
    private var radial: Shader? = null
    private var previous: Shader? = null

    fun start(layout: ImmersiveLayoutSpec) {
        spec = layout
        DEFAULT.copyInto(colors)
        paletteDirty = true
        fraction = 1f
        mix = 1f
        time = 0f
        if (!failed) {
            shader = runCatching {
                RuntimeShader(MESH).apply {
                    setFloatUniform("screen", layout.backdropRect.width, layout.backdropRect.height)
                }
            }.getOrNull()
            failed = shader == null
        }
        radial = gradient(colors, layout)
    }

    fun stop() {
        request++
        paint.shader = null
        shader = null
        spec = null
        radial = null
        previous = null
        fraction = 1f
    }

    // Reject placeholders before publishing either the image or its palette.
    // Stale results cannot revive the overlay after a skip or detach.
    fun prepare(track: ImmersiveTrack, ready: (Palette?) -> Unit) {
        val id = ++request
        val bitmap = track.cover
        if (bitmap == null || bitmap.isRecycled || minOf(bitmap.width, bitmap.height) < ArtworkGate.MIN_SIDE) {
            ready(null)
            return
        }
        val cacheKey = track.mediaKey
        val cached = palettes.get(cacheKey)
        if (cached != null) {
            ready(cached)
            return
        }
        worker.execute {
            val palette = runCatching { sample(bitmap) }.getOrNull()
            if (palette != null) palettes.put(cacheKey, palette)
            handler.post { if (request == id) ready(palette) }
        }
    }

    fun transition(palette: IntArray?) {
        val layout = spec ?: return
        val next = palette ?: DEFAULT
        colors.copyInto(from)
        to = next
        fraction = 0f
        mix = 0f
        previous = gradient(from, layout)
        radial = gradient(next, layout)
    }

    private fun gradient(c: IntArray, layout: ImmersiveLayoutSpec): Shader {
        val field = LinearGradient(0f, 0f, 0f, layout.backdropRect.height, c[0], c[2], Shader.TileMode.CLAMP)
        val glow = RadialGradient(
            layout.heroArtRect.cx, layout.heroArtRect.cy, layout.backdropRect.height * 0.57f,
            ColorUtils.setAlphaComponent(c[1], 138), ColorUtils.setAlphaComponent(c[1], 0), Shader.TileMode.CLAMP
        )
        return ComposeShader(field, glow, PorterDuff.Mode.SRC_OVER)
    }

    val accent get() = colors[1]
    val waveBack get() = colors[3]
    val waveMiddle get() = colors[4]

    fun advance(dt: Float, animate: Boolean) {
        if (animate) time += dt
        if (fraction < 1f) {
            fraction = (fraction + dt / 0.55f).coerceAtMost(1f)
            paletteDirty = true
            mix = fraction * fraction * (3f - 2f * fraction)
            for (i in colors.indices) colors[i] = ColorUtils.blendARGB(from[i], to[i], mix)
            if (fraction == 1f) previous = null
        }
        val runtime = shader ?: return
        try {
            runtime.setFloatUniform("seconds", time)
            if (paletteDirty) {
                runtime.setColorUniform("base", colors[0])
                runtime.setColorUniform("vivid", colors[1])
                runtime.setColorUniform("muted", colors[2])
                paletteDirty = false
            }
        } catch (_: RuntimeException) {
            failed = true
            shader = null
        }
    }

    fun draw(canvas: Canvas, progress: Float) {
        if (spec == null) return
        if (progress <= 0f) return
        val alpha = (progress * 255f).toInt().coerceIn(1, 255)
        if (shader != null && canvas.isHardwareAccelerated) {
            paint.shader = shader
            paint.alpha = alpha
            canvas.drawPaint(paint)
        } else {
            val old = previous
            if (old != null) {
                paint.shader = old
                paint.alpha = alpha
                canvas.drawPaint(paint)
            }
            paint.shader = radial
            paint.alpha = (alpha * mix).toInt()
            canvas.drawPaint(paint)
        }
        paint.shader = null
    }

    companion object {
        /** Top, glow and bottom of the backdrop, then the two colours of the seek bar wave. */
        private val DEFAULT = intArrayOf(0xff111321.toInt(), 0xff634262.toInt(), 0xff293954.toInt(),
            WaveColors.BACK, WaveColors.MIDDLE)
        private val palettes = LruCache<String, Palette>(16)
        private val worker = Executors.newSingleThreadExecutor { task ->
            Thread(task, "HyperPill-Palette").apply { isDaemon = true }
        }

        private fun sample(source: Bitmap): Palette? {
            val tiny = Bitmap.createScaledBitmap(source, 24, 24, true)
            val cpu = if (tiny.config == Bitmap.Config.HARDWARE) tiny.copy(Bitmap.Config.ARGB_8888, false) else tiny
            val pixels = IntArray(24 * 24)
            cpu.getPixels(pixels, 0, 24, 0, 0, 24, 24)
            val hsv = FloatArray(3)
            var vibrant = DEFAULT[1]
            var score = -1f
            var range = 0
            var first = 0
            for (pixel in pixels) {
                if (Color.alpha(pixel) < 128) continue
                if (first == 0) first = pixel
                range = maxOf(range, kotlin.math.abs(Color.red(first) - Color.red(pixel)),
                    kotlin.math.abs(Color.green(first) - Color.green(pixel)),
                    kotlin.math.abs(Color.blue(first) - Color.blue(pixel)))
                Color.colorToHSV(pixel, hsv)
                val weight = hsv[2] * (0.25f + hsv[1])
                if (weight > score) {
                    score = weight
                    vibrant = ColorUtils.setAlphaComponent(pixel, 255)
                }
            }
            if (!ArtworkGate.usable(minOf(source.width, source.height), range)) return null
            fun edge(start: Int, darken: Float): Int {
                var red = 0
                var green = 0
                var blue = 0
                var count = 0
                for (i in start until start + 24 * 4) {
                    val pixel = pixels[i]
                    if (Color.alpha(pixel) < 128) continue
                    red += Color.red(pixel)
                    green += Color.green(pixel)
                    blue += Color.blue(pixel)
                    count++
                }
                val average = if (count == 0) vibrant else Color.rgb(red / count, green / count, blue / count)
                return ColorUtils.blendARGB(average, 0xff0a0b15.toInt(), darken)
            }
            return Palette(pixels.contentHashCode(), intArrayOf(
                edge(0, 0.43f),
                ColorUtils.blendARGB(vibrant, 0xff181524.toInt(), 0.38f),
                edge(20 * 24, 0.34f)
            ) + WaveColors.pick(pixels))
        }

        private const val MESH = """
            uniform float2 screen;
            uniform float seconds;
            layout(color) uniform half4 base;
            layout(color) uniform half4 vivid;
            layout(color) uniform half4 muted;
            half4 main(float2 point) {
                float2 uv = point / screen;
                float t = seconds * 0.17;
                float2 a = uv - float2(0.37 + 0.24*sin(t), 0.28 + 0.14*cos(t*0.79));
                float2 b = uv - float2(0.73 + 0.20*cos(t*0.91), 0.57 + 0.18*sin(t*0.63));
                half3 rgb = mix(base.rgb, muted.rgb, half(smoothstep(0.08, 0.89, uv.y)));
                float glow = 0.40*exp(-6.0*dot(a,a)) + 0.19*exp(-7.0*dot(b,b));
                rgb = mix(rgb, vivid.rgb, half(glow * (0.93 + 0.07*sin(2.0*t))));
                return half4(rgb, 1.0);
            }
        """
    }
}
