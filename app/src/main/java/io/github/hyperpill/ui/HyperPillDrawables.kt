package io.github.hyperpill.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.LruCache
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import io.github.hyperpill.anim.ColorOsSpring
import io.github.hyperpill.model.PillCard
import io.github.hyperpill.util.HyperLogger
import io.github.hyperpill.util.PerfWatch
import java.lang.reflect.Method
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

private object MiuiBlurMethods {
    val radiusMethod: Method? by lazy {
        runCatching { View::class.java.getMethod("setMiBackgroundBlurRadius", Int::class.javaPrimitiveType) }.getOrNull()
    }
    val modeMethod: Method? by lazy {
        runCatching { View::class.java.getMethod("setMiBackgroundBlurMode", Int::class.javaPrimitiveType) }.getOrNull()
            ?: runCatching { View::class.java.getMethod("setMiViewBlurMode", Int::class.javaPrimitiveType) }.getOrNull()
    }
    val scaleMethod: Method? by lazy {
        runCatching { View::class.java.getMethod("setMiBackgroundBlurScaleRatio", Float::class.javaPrimitiveType) }.getOrNull()
    }
}

fun isMiuiBackgroundBlurSupported(): Boolean {
    return MiuiBlurMethods.radiusMethod != null && MiuiBlurMethods.modeMethod != null
}

/**
 * Attempts to enable HyperOS native background blur behind the view without blurring
 * the view's own text/artwork children. Never uses View.setRenderEffect(createBlurEffect).
 */
fun tryEnableMiuiBackgroundBlur(view: View, blurRadiusPx: Int): Boolean {
    return runCatching {
        val radiusMethod = MiuiBlurMethods.radiusMethod ?: return false
        val modeMethod = MiuiBlurMethods.modeMethod ?: return false
        modeMethod.invoke(view, 1)
        radiusMethod.invoke(view, blurRadiusPx)
        runCatching { MiuiBlurMethods.scaleMethod?.invoke(view, 0.5f) }
        HyperLogger.d { "Enabled native HyperOS background blur (radius=${blurRadiusPx}px)" }
        true
    }.getOrDefault(false)
}

fun setMiuiBackgroundBlurEnabled(view: View, enabled: Boolean, blurRadiusPx: Int): Boolean {
    return runCatching {
        val radiusMethod = MiuiBlurMethods.radiusMethod ?: return false
        val modeMethod = MiuiBlurMethods.modeMethod ?: return false
        if (enabled) {
            modeMethod.invoke(view, 1)
            radiusMethod.invoke(view, blurRadiusPx)
            runCatching { MiuiBlurMethods.scaleMethod?.invoke(view, 0.5f) }
        } else {
            radiusMethod.invoke(view, 0)
            modeMethod.invoke(view, 0)
        }
        view.invalidate()
        true
    }.getOrDefault(false)
}

/**
 * Renders a Drawable into a pre-scaled square Bitmap once on cache miss so UI slots never
 * re-decode PackageManager/Icon drawables or invoke Bitmap.createScaledBitmap repeatedly.
 */
fun renderDrawableToScaledBitmap(
    drawable: Drawable,
    targetPx: Int,
    tintWhite: Boolean = false
): Bitmap? {
    val size = targetPx.coerceAtLeast(1)
    if (!tintWhite && drawable is BitmapDrawable) {
        val existing = drawable.bitmap
        if (existing != null && !existing.isRecycled && existing.width in 1..size && existing.height in 1..size) {
            return existing
        }
    }
    return runCatching {
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val savedBounds = Rect(drawable.bounds)
        val savedFilter = drawable.colorFilter
        val iw = drawable.intrinsicWidth
        val ih = drawable.intrinsicHeight
        val drawW: Int
        val drawH: Int
        if (iw > 0 && ih > 0 && iw != ih) {
            val scale = size.toFloat() / maxOf(iw, ih).toFloat()
            drawW = (iw * scale).roundToInt().coerceIn(1, size)
            drawH = (ih * scale).roundToInt().coerceIn(1, size)
        } else {
            drawW = size
            drawH = size
        }
        val left = (size - drawW) / 2
        val top = (size - drawH) / 2
        try {
            if (tintWhite) {
                drawable.colorFilter = PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
            }
            drawable.setBounds(left, top, left + drawW, top + drawH)
            drawable.draw(canvas)
        } finally {
            drawable.bounds = savedBounds
            if (tintWhite) {
                drawable.colorFilter = savedFilter
            }
        }
        out
    }.getOrNull()
}

/**
 * Samples a downscaled 16x16 bitmap/drawable once per song or packageName and caches the
 * vibrant accent color in an LruCache so Liquid Glass tinting never allocates during draw().
 */
object AccentColorExtractor {
    private const val SAMPLE_SIZE = 16
    private const val BUCKET_COUNT = 18
    private const val MIN_TOTAL_WEIGHT = 0.35f

    private val DEFAULT_EQ_COLOR = Color.rgb(168, 212, 255)
    private val FOCUS_RECORDING_RED = Color.rgb(255, 77, 90)
    private val FOCUS_TIMER_AMBER = Color.rgb(255, 146, 51)
    private val FOCUS_STOPWATCH_BLUE = Color.rgb(61, 168, 255)
    private val FOCUS_FALLBACK_BLUE = Color.rgb(76, 154, 255)

    private val cache = LruCache<String, Int>(64)
    private val brightEqCache = LruCache<Int, Int>(64)
    private val sampleBitmap: Bitmap = Bitmap.createBitmap(SAMPLE_SIZE, SAMPLE_SIZE, Bitmap.Config.ARGB_8888)
    private val sampleCanvas = Canvas(sampleBitmap)
    private val samplePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val sampleDestRect = Rect(0, 0, SAMPLE_SIZE, SAMPLE_SIZE)
    private val savedBounds = Rect()
    private val pixels = IntArray(SAMPLE_SIZE * SAMPLE_SIZE)
    private val hsv = FloatArray(3)
    private val bucketWeights = FloatArray(BUCKET_COUNT)
    private val bucketR = FloatArray(BUCKET_COUNT)
    private val bucketG = FloatArray(BUCKET_COUNT)
    private val bucketB = FloatArray(BUCKET_COUNT)

    fun extractAccentColor(
        cacheKey: String,
        bitmap: Bitmap? = null,
        drawable: Drawable? = null
    ): Int {
        cache.get(cacheKey)?.let { return it }
        val extracted = sampleAccentColor(bitmap, drawable)
        cache.put(cacheKey, extracted)
        return extracted
    }

    fun resolveCardAccentColor(card: PillCard?): Int {
        return PerfWatch.measureExtractColor {
            when (card) {
                null, is PillCard.CollapsedNotifications -> Color.TRANSPARENT
                is PillCard.Media -> {
                    val s = card.snapshot
                    val art = s.artwork
                    if (art == null || art.isRecycled) {
                        Color.TRANSPARENT
                    } else {
                        val key = "media:${s.packageName}:${art.generationId}:${art.width}x${art.height}"
                        extractAccentColor(cacheKey = key, bitmap = art)
                    }
                }
                is PillCard.FocusItem -> {
                    val key = "focus:${card.packageName}:${card.shortLabel}"
                    cache.get(key)?.let { return@measureExtractColor it }
                    val color = when {
                        card.packageName == "com.miui.screenrecorder" ||
                            card.packageName == "com.android.soundrecorder" ||
                            card.shortLabel == "Recording" -> FOCUS_RECORDING_RED
                        card.packageName == "com.android.deskclock" -> {
                            if (card.shortLabel == "Timer") FOCUS_TIMER_AMBER else FOCUS_STOPWATCH_BLUE
                        }
                        else -> {
                            val sampled = sampleAccentColor(
                                bitmap = card.smallIconBitmap,
                                drawable = if (card.smallIconBitmap == null) card.smallIcon else null
                            )
                            if (sampled != Color.TRANSPARENT) sampled else FOCUS_FALLBACK_BLUE
                        }
                    }
                    cache.put(key, color)
                    color
                }
                is PillCard.AppNotifGroup -> {
                    if (card.usedSmallIconFallback || (card.appIconBitmap == null && card.appIcon == null)) {
                        Color.TRANSPARENT
                    } else {
                        extractAccentColor(
                            cacheKey = "app:${card.packageName}",
                            bitmap = card.appIconBitmap,
                            drawable = if (card.appIconBitmap == null) card.appIcon else null
                        )
                    }
                }
            }
        }
    }

    fun toBrightEqualizerColor(accentColor: Int): Int {
        if (accentColor == Color.TRANSPARENT) return DEFAULT_EQ_COLOR
        brightEqCache.get(accentColor)?.let { return it }
        Color.colorToHSV(accentColor, hsv)
        hsv[1] = hsv[1].coerceIn(0.48f, 0.85f)
        hsv[2] = hsv[2].coerceAtLeast(0.88f)
        val bright = Color.HSVToColor(hsv)
        brightEqCache.put(accentColor, bright)
        return bright
    }

    fun clearCache() {
        cache.evictAll()
        brightEqCache.evictAll()
    }

    private fun sampleAccentColor(bitmap: Bitmap?, drawable: Drawable?): Int {
        val drewSomething = when {
            bitmap != null && !bitmap.isRecycled && bitmap.width > 0 && bitmap.height > 0 -> {
                sampleBitmap.eraseColor(Color.TRANSPARENT)
                runCatching {
                    sampleCanvas.drawBitmap(bitmap, null, sampleDestRect, samplePaint)
                    true
                }.getOrDefault(false)
            }
            drawable != null -> {
                sampleBitmap.eraseColor(Color.TRANSPARENT)
                savedBounds.set(drawable.bounds)
                val ok = runCatching {
                    drawable.setBounds(0, 0, SAMPLE_SIZE, SAMPLE_SIZE)
                    drawable.draw(sampleCanvas)
                    true
                }.getOrDefault(false)
                drawable.bounds = savedBounds
                ok
            }
            else -> false
        }
        if (!drewSomething) return Color.TRANSPARENT

        sampleBitmap.getPixels(pixels, 0, SAMPLE_SIZE, 0, 0, SAMPLE_SIZE, SAMPLE_SIZE)
        bucketWeights.fill(0f)
        bucketR.fill(0f)
        bucketG.fill(0f)
        bucketB.fill(0f)

        for (pixel in pixels) {
            val a = Color.alpha(pixel)
            if (a < 128) continue
            Color.colorToHSV(pixel, hsv)
            val s = hsv[1]
            val v = hsv[2]
            if (v < 0.18f || s < 0.18f || (v > 0.96f && s < 0.12f)) continue

            val weight = (s * s) * (0.4f + 0.6f * v) * (a / 255f)
            val bucket = ((hsv[0] / 20f).toInt()).coerceIn(0, BUCKET_COUNT - 1)
            bucketWeights[bucket] += weight
            bucketR[bucket] += Color.red(pixel) * weight
            bucketG[bucket] += Color.green(pixel) * weight
            bucketB[bucket] += Color.blue(pixel) * weight
        }

        var bestIdx = -1
        var bestWeight = 0f
        for (i in 0 until BUCKET_COUNT) {
            if (bucketWeights[i] > bestWeight) {
                bestWeight = bucketWeights[i]
                bestIdx = i
            }
        }
        if (bestIdx < 0 || bestWeight < MIN_TOTAL_WEIGHT) return Color.TRANSPARENT

        val avgR = (bucketR[bestIdx] / bestWeight).toInt().coerceIn(0, 255)
        val avgG = (bucketG[bestIdx] / bestWeight).toInt().coerceIn(0, 255)
        val avgB = (bucketB[bestIdx] / bestWeight).toInt().coerceIn(0, 255)
        Color.RGBToHSV(avgR, avgG, avgB, hsv)
        hsv[1] = (hsv[1] * 1.18f).coerceIn(0.42f, 0.92f)
        hsv[2] = hsv[2].coerceIn(0.62f, 0.96f)
        return Color.HSVToColor(hsv)
    }
}

/**
 * Sharp dark Liquid Glass pill background with full capsule rounding (radius = height / 2),
 * soft top sheen, ambient radial color tint (260ms smooth crossfade), crisp 1dp border, and
 * one-shot 480ms specular edge sheen glint. Zero allocations inside draw().
 */
class GlassPillBackgroundDrawable(
    private val strokeWidthPx: Float,
    private var blurEnabled: Boolean
) : Drawable() {
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val prevAmbientTintPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val currAmbientTintPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokeWidthPx
    }
    private val specularBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = maxOf(strokeWidthPx * 1.45f, strokeWidthPx + 0.6f)
    }
    private val sheenMatrix = Matrix()
    private val borderMatrix = Matrix()
    private val prevTintMatrix = Matrix()
    private val currTintMatrix = Matrix()
    private val specularMatrix = Matrix()
    private var sheenShader: LinearGradient? = null
    private var borderShader: LinearGradient? = null
    private var prevTintShader: RadialGradient? = null
    private var currTintShader: RadialGradient? = null
    private var specularShader: LinearGradient? = null
    private var specularBandWidth: Float = 0f
    private var specularProgress: Float = -1f
    private var cornerRadiusOverridePx: Float = -1f

    private val argbEvaluator = ArgbEvaluator()
    private var prevTintColor: Int = Color.TRANSPARENT
    private var currTintColor: Int = Color.TRANSPARENT
    private var tintBlendProgress: Float = 1f

    private val tintAnimator: ValueAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = AMBIENT_TINT_DURATION_MS
        interpolator = DecelerateInterpolator()
        addUpdateListener { anim ->
            tintBlendProgress = anim.animatedValue as Float
            invalidateSelf()
        }
        addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (tintBlendProgress >= 0.99f) {
                    tintBlendProgress = 1f
                    prevTintColor = currTintColor
                    prevTintShader = null
                    prevAmbientTintPaint.shader = null
                    invalidateSelf()
                }
            }
        })
    }

    private val specularAnimator: ValueAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = SPECULAR_SHEEN_DURATION_MS
        interpolator = ColorOsSpring.COUI_EASE
        repeatCount = 0
        addUpdateListener { anim ->
            specularProgress = anim.animatedValue as Float
            invalidateSelf()
        }
        addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                specularProgress = -1f
                invalidateSelf()
            }

            override fun onAnimationCancel(animation: Animator) {
                specularProgress = -1f
            }
        })
    }

    private val fillRect = RectF()
    private val borderRect = RectF()

    private var isColorLight: Boolean = true
    private var isPressedState: Boolean = false
    private var aodProgress: Float = 0f
    private var awakeFillColor: Int = Color.TRANSPARENT
    private var aodBorderAlpha: Int = 255
    private var customAlpha: Int = 255
    private var liquidGlassEnabled: Boolean = true
    private var edgeSheenEnabled: Boolean = true
    private var ambientTintEnabled: Boolean = true
    private var tintMaxAlpha: Int = 52

    init {
        updatePalette()
    }

    fun setCornerRadiusOverride(radiusPx: Float) {
        val next = if (radiusPx >= 0f) radiusPx else -1f
        val changed = if (next < 0f || cornerRadiusOverridePx < 0f) {
            next != cornerRadiusOverridePx
        } else {
            abs(next - cornerRadiusOverridePx) > 0.2f
        }
        if (!changed) return
        cornerRadiusOverridePx = next
        invalidateSelf()
    }

    fun setBlurEnabled(enabled: Boolean) {
        if (blurEnabled == enabled) return
        blurEnabled = enabled
        prevTintShader = if (tintBlendProgress < 0.999f) buildAmbientTintShader(prevTintColor) else null
        currTintShader = buildAmbientTintShader(currTintColor)
        prevAmbientTintPaint.shader = prevTintShader
        currAmbientTintPaint.shader = currTintShader
        updatePalette()
        invalidateSelf()
    }

    fun applyGlassConfig(
        liquidGlassEnabled: Boolean,
        edgeSheenEnabled: Boolean,
        ambientTintEnabled: Boolean,
        tintMaxAlpha: Int,
        blurEnabled: Boolean
    ) {
        val clampedTintAlpha = tintMaxAlpha.coerceIn(0, 255)
        val changed = this.liquidGlassEnabled != liquidGlassEnabled ||
            this.edgeSheenEnabled != edgeSheenEnabled ||
            this.ambientTintEnabled != ambientTintEnabled ||
            this.tintMaxAlpha != clampedTintAlpha ||
            this.blurEnabled != blurEnabled
        if (!changed) return

        this.liquidGlassEnabled = liquidGlassEnabled
        this.edgeSheenEnabled = edgeSheenEnabled
        this.ambientTintEnabled = ambientTintEnabled
        this.tintMaxAlpha = clampedTintAlpha
        this.blurEnabled = blurEnabled

        if (!liquidGlassEnabled || !edgeSheenEnabled) {
            stopSpecularSheen()
        }
        if (!liquidGlassEnabled || !ambientTintEnabled || clampedTintAlpha <= 0) {
            tintAnimator.cancel()
            tintBlendProgress = 1f
            prevTintColor = currTintColor
            prevTintShader = null
            currTintShader = null
            prevAmbientTintPaint.shader = null
            currAmbientTintPaint.shader = null
        } else {
            prevTintShader = if (tintBlendProgress < 0.999f) buildAmbientTintShader(prevTintColor) else null
            currTintShader = buildAmbientTintShader(currTintColor)
            prevAmbientTintPaint.shader = prevTintShader
            currAmbientTintPaint.shader = currTintShader
        }
        updatePalette()
        invalidateSelf()
    }

    fun setWallpaperLight(light: Boolean) {
        if (isColorLight == light) return
        isColorLight = light
        updatePalette()
        invalidateSelf()
    }

    fun setPressedOverlay(pressed: Boolean) {
        if (isPressedState == pressed) return
        isPressedState = pressed
        updatePalette()
        invalidateSelf()
    }

    /**
     * Blends the glass from its lockscreen look (`0`) to the flat dark AOD look (`1`).
     * Only paint values change, so this is safe to call on every frame.
     */
    fun setAodProgress(progress: Float) {
        val next = progress.coerceIn(0f, 1f)
        if (next == aodProgress) return
        val wasSuspended = isAodFxSuspended
        aodProgress = next
        if (isAodFxSuspended && !wasSuspended) cancelAnimators()
        invalidateSelf()
    }

    private val isAodFxSuspended: Boolean
        get() = ColorOsSpring.isAodFxSuspended(inAod = false, aodProgress = aodProgress)

    fun setAmbientTintColor(color: Int, animate: Boolean) {
        val normalized = if (color == Color.TRANSPARENT) Color.TRANSPARENT else (color or -0x1000000)
        if (normalized == currTintColor) return

        val effectiveCurrent = if (tintBlendProgress >= 0.999f || prevTintColor == currTintColor) {
            currTintColor
        } else if (prevTintColor == Color.TRANSPARENT || currTintColor == Color.TRANSPARENT) {
            if (tintBlendProgress >= 0.5f) currTintColor else prevTintColor
        } else {
            argbEvaluator.evaluate(tintBlendProgress, prevTintColor, currTintColor) as Int
        }

        if (!animate || isAodFxSuspended || bounds.isEmpty) {
            tintAnimator.cancel()
            prevTintColor = normalized
            currTintColor = normalized
            tintBlendProgress = 1f
            prevTintShader = null
            currTintShader = buildAmbientTintShader(normalized)
            prevAmbientTintPaint.shader = null
            currAmbientTintPaint.shader = currTintShader
            applyShaderMatrices()
            invalidateSelf()
            return
        }

        tintAnimator.cancel()
        prevTintColor = effectiveCurrent
        currTintColor = normalized
        prevTintShader = buildAmbientTintShader(prevTintColor)
        currTintShader = buildAmbientTintShader(currTintColor)
        prevAmbientTintPaint.shader = prevTintShader
        currAmbientTintPaint.shader = currTintShader
        applyShaderMatrices()
        tintBlendProgress = 0f
        tintAnimator.start()
    }

    fun triggerSpecularSheen(forceRestart: Boolean = true) {
        if (isAodFxSuspended || !liquidGlassEnabled || !edgeSheenEnabled) return
        if (!forceRestart && specularAnimator.isRunning) return
        specularAnimator.cancel()
        specularProgress = 0f
        specularAnimator.start()
    }

    fun stopSpecularSheen() {
        specularAnimator.cancel()
        if (specularProgress != -1f) {
            specularProgress = -1f
            invalidateSelf()
        }
    }

    fun cancelAnimators() {
        stopSpecularSheen()
        tintAnimator.cancel()
        tintBlendProgress = 1f
        prevTintColor = currTintColor
        prevTintShader = null
        prevAmbientTintPaint.shader = null
    }

    private fun buildAmbientTintShader(rgbColor: Int): RadialGradient? {
        if (!liquidGlassEnabled || !ambientTintEnabled || tintMaxAlpha <= 0) return null
        if (rgbColor == Color.TRANSPARENT) return null
        val r = Color.red(rgbColor)
        val g = Color.green(rgbColor)
        val b = Color.blue(rgbColor)
        val peakAlpha = if (blurEnabled) tintMaxAlpha else (tintMaxAlpha * 0.88f).roundToInt().coerceAtLeast(1)
        val midAlpha = (peakAlpha * 0.42f).roundToInt().coerceAtLeast(1)
        // Unit-space radial gradient scaled via pre-allocated Matrix in applyShaderMatrices()
        return RadialGradient(
            0f,
            0f,
            1f,
            intArrayOf(
                Color.argb(peakAlpha, r, g, b),
                Color.argb(midAlpha, r, g, b),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.50f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    private fun updatePalette() {
        awakeFillColor = when {
            blurEnabled && isPressedState -> Color.argb(156, 62, 68, 84)
            blurEnabled && !isColorLight -> Color.argb(136, 36, 40, 52)
            blurEnabled -> Color.argb(118, 44, 48, 62)
            isPressedState -> Color.argb(214, 52, 57, 70)
            else -> Color.argb(188, 34, 38, 48)
        }
        rebuildPaletteShaders()
        applyShaderMatrices()
    }

    private fun white(alpha: Int): Int = Color.argb(alpha, 255, 255, 255)

    /** Allocates unit-space shaders only on palette/config changes, never during 120Hz bounds morphing. */
    private fun rebuildPaletteShaders() {
        sheenShader = LinearGradient(
            0f,
            0f,
            0f,
            1f,
            // CapsuleInnerShadowGroup: a white glow hugging the inner edge, pushed down from the top.
            intArrayOf(
                white(if (blurEnabled) 76 else 58),
                white(if (blurEnabled) 40 else 30),
                white(10),
                white(3),
                white(if (blurEnabled) 18 else 13)
            ),
            floatArrayOf(0f, 0.10f, 0.45f, 0.86f, 1f),
            Shader.TileMode.CLAMP
        )
        sheenPaint.shader = sheenShader

        // CapsuleStrokeLineGroup: solid at both edges, falling off fast in between, which reads as
        // a crisp rim instead of an evenly faded outline.
        aodBorderAlpha = if (isColorLight) 88 else 112
        val nearEdge = white(if (isColorLight) 84 else 100)
        val between = white(if (isColorLight) 22 else 28)
        val farEdge = white(if (isColorLight) 48 else 58)
        borderShader = LinearGradient(
            0f,
            0f,
            0f,
            1f,
            intArrayOf(nearEdge, nearEdge, between, between, farEdge, farEdge),
            floatArrayOf(0f, 0.04f, 0.16f, 0.90f, 0.96f, 1f),
            Shader.TileMode.CLAMP
        )
        borderPaint.shader = borderShader

        if (specularShader == null) {
            specularShader = LinearGradient(
                0f,
                0f,
                1f,
                0f,
                intArrayOf(
                    Color.argb(0, 255, 255, 255),
                    Color.argb(64, 255, 255, 255),
                    Color.argb(228, 255, 255, 255),
                    Color.argb(64, 255, 255, 255),
                    Color.argb(0, 255, 255, 255)
                ),
                floatArrayOf(0f, 0.25f, 0.50f, 0.75f, 1f),
                Shader.TileMode.CLAMP
            )
            specularBorderPaint.shader = specularShader
        }
    }

    /** Zero-allocation matrix transform applied on every bounds change during 120Hz morphing. */
    private fun applyShaderMatrices() {
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        if (w <= 0f || h <= 0f) return
        val top = bounds.top.toFloat()

        sheenShader?.let {
            sheenMatrix.setScale(1f, h)
            sheenMatrix.postTranslate(0f, top)
            it.setLocalMatrix(sheenMatrix)
        }
        borderShader?.let {
            borderMatrix.setScale(1f, h)
            borderMatrix.postTranslate(0f, top)
            it.setLocalMatrix(borderMatrix)
        }

        specularBandWidth = maxOf(w * 0.48f, h * 1.4f)

        val cx = bounds.left + h * 0.62f
        val cy = bounds.exactCenterY()
        val radius = maxOf(w * 0.72f, h * 1.6f)
        prevTintShader?.let {
            prevTintMatrix.setScale(radius, radius)
            prevTintMatrix.postTranslate(cx, cy)
            it.setLocalMatrix(prevTintMatrix)
        }
        currTintShader?.let {
            currTintMatrix.setScale(radius, radius)
            currTintMatrix.postTranslate(cx, cy)
            it.setLocalMatrix(currTintMatrix)
        }
    }

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        fillRect.set(bounds)
        val halfStroke = strokeWidthPx * 0.5f
        borderRect.set(
            bounds.left + halfStroke,
            bounds.top + halfStroke,
            bounds.right - halfStroke,
            bounds.bottom - halfStroke
        )
        applyShaderMatrices()
    }

    override fun draw(canvas: Canvas) {
        if (fillRect.isEmpty) return
        val maxFillR = minOf(fillRect.width(), fillRect.height()) * 0.5f
        val fillRadius = if (cornerRadiusOverridePx >= 0f) {
            cornerRadiusOverridePx.coerceIn(0f, maxFillR)
        } else {
            fillRect.height() * 0.5f
        }
        val borderRadius = (fillRadius - strokeWidthPx * 0.5f).coerceAtLeast(0f)

        val opacity = customAlpha / 255f
        val stroke = ColorOsSpring.aodStrokeFactor(aodProgress)
        val restingAodStroke = if (liquidGlassEnabled) AOD_STROKE_RESIDUAL * (1f - stroke) else 0f
        fillPaint.color = blendArgb(awakeFillColor, AOD_FILL_COLOR, aodProgress)
        fillPaint.alpha = (fillPaint.alpha * customAlpha) / 255
        sheenPaint.alpha = (255f * stroke * opacity).roundToInt()
        borderPaint.alpha = ((255f * stroke + aodBorderAlpha * restingAodStroke) * opacity).roundToInt()

        canvas.drawRoundRect(fillRect, fillRadius, fillRadius, fillPaint)

        if (stroke > 0f && liquidGlassEnabled && ambientTintEnabled && tintMaxAlpha > 0) {
            if (prevAmbientTintPaint.shader != null && tintBlendProgress < 0.999f) {
                prevAmbientTintPaint.alpha = ((1f - tintBlendProgress) * stroke * customAlpha).toInt().coerceIn(0, 255)
                canvas.drawRoundRect(fillRect, fillRadius, fillRadius, prevAmbientTintPaint)
            }
            if (currAmbientTintPaint.shader != null && tintBlendProgress > 0.001f) {
                currAmbientTintPaint.alpha = (tintBlendProgress * stroke * customAlpha).toInt().coerceIn(0, 255)
                canvas.drawRoundRect(fillRect, fillRadius, fillRadius, currAmbientTintPaint)
            }
        }

        if (liquidGlassEnabled && stroke > 0f) {
            canvas.drawRoundRect(fillRect, fillRadius, fillRadius, sheenPaint)
        }
        if (aodProgress > 0f) {
            scrimPaint.alpha = (255f * ColorOsSpring.aodScrimAlpha(aodProgress) * opacity).roundToInt()
            canvas.drawRoundRect(fillRect, fillRadius, fillRadius, scrimPaint)
        }
        canvas.drawRoundRect(borderRect, borderRadius, borderRadius, borderPaint)

        val shader = specularShader
        if (!isAodFxSuspended && liquidGlassEnabled && edgeSheenEnabled && specularProgress in 0f..1f && shader != null) {
            val h = bounds.height().toFloat()
            val tx = bounds.left - specularBandWidth + (bounds.width() + specularBandWidth * 2f) * specularProgress
            val endY = h * 0.55f
            val len = hypot(specularBandWidth.toDouble(), endY.toDouble()).toFloat().coerceAtLeast(1f)
            val angleDeg = Math.toDegrees(atan2(endY.toDouble(), specularBandWidth.toDouble())).toFloat()
            specularMatrix.setScale(len, len)
            specularMatrix.postRotate(angleDeg)
            specularMatrix.postTranslate(tx, bounds.top.toFloat())
            shader.setLocalMatrix(specularMatrix)
            val envelope = sin(PI * specularProgress).toFloat().coerceIn(0f, 1f)
            specularBorderPaint.alpha = (255f * envelope * (customAlpha / 255f)).toInt().coerceIn(0, 255)
            canvas.drawRoundRect(borderRect, borderRadius, borderRadius, specularBorderPaint)
        }
    }

    /** Per-channel blend without the boxing of [ArgbEvaluator]; runs inside draw(). */
    private fun blendArgb(from: Int, to: Int, fraction: Float): Int {
        if (fraction <= 0f) return from
        if (fraction >= 1f) return to
        fun channel(shift: Int): Int {
            val a = (from ushr shift) and 0xFF
            val b = (to ushr shift) and 0xFF
            return (a + (b - a) * fraction).roundToInt() shl shift
        }
        return channel(24) or channel(16) or channel(8) or channel(0)
    }

    override fun setAlpha(alpha: Int) {
        if (customAlpha == alpha) return
        customAlpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        borderPaint.colorFilter = colorFilter
        specularBorderPaint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    private companion object {
        const val AMBIENT_TINT_DURATION_MS = 260L
        const val SPECULAR_SHEEN_DURATION_MS = 1200L

        /**
         * Panoramic AOD `notification_panoramic_aod_bg` (#1F1F1F). Nearly opaque, so switching the
         * background blur off behind it at the end of the transition is not visible.
         */
        const val AOD_FILL_COLOR: Int = 0xE01F1F1F.toInt()
        const val AOD_STROKE_RESIDUAL = 0.30f
    }
}

/**
 * 3-bar harmonic live audio equalizer (10dp x 10dp) with zero allocations in draw().
 * Animator runs strictly while media is actively playing on awake Keyguard.
 */
class MiniEqualizerDrawable(
    initialColor: Int = Color.rgb(168, 212, 255)
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = initialColor
    }
    private val barRect = RectF()
    private var phase: Float = 0f
    private var isRunningState: Boolean = false
    private var customAlpha: Int = 255

    private val animator: ValueAnimator = ValueAnimator.ofFloat(0f, (PI * 2.0).toFloat()).apply {
        duration = 1050L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { anim ->
            phase = anim.animatedValue as Float
            invalidateSelf()
        }
    }

    fun setBarColor(color: Int) {
        if (paint.color == color) return
        paint.color = color
        invalidateSelf()
    }

    fun setRunning(running: Boolean) {
        if (isRunningState == running) return
        isRunningState = running
        if (running) {
            if (!animator.isStarted) {
                animator.start()
            }
        } else {
            animator.cancel()
            phase = 0f
            invalidateSelf()
        }
    }

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty) return
        val l = bounds.left.toFloat()
        val t = bounds.top.toFloat()
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        val bottom = t + h

        val barW = w * 0.22f
        val gap = w * 0.17f
        val totalW = barW * 3f + gap * 2f
        val startX = l + (w - totalW) * 0.5f
        val corner = barW * 0.5f

        val p = phase
        val h0 = if (isRunningState) {
            0.24f + 0.72f * (0.5f + 0.5f * sin(p.toDouble()).toFloat())
        } else {
            0.36f
        }
        val h1 = if (isRunningState) {
            0.28f + 0.72f * (0.5f + 0.5f * sin((p * 2f + 1.35f).toDouble()).toFloat())
        } else {
            0.62f
        }
        val h2 = if (isRunningState) {
            0.24f + 0.70f * (0.5f + 0.5f * sin((p + 2.45f).toDouble()).toFloat())
        } else {
            0.44f
        }

        val savedAlpha = paint.alpha
        paint.alpha = (savedAlpha * customAlpha) / 255

        barRect.set(startX, bottom - h * h0, startX + barW, bottom)
        canvas.drawRoundRect(barRect, corner, corner, paint)

        val x1 = startX + barW + gap
        barRect.set(x1, bottom - h * h1, x1 + barW, bottom)
        canvas.drawRoundRect(barRect, corner, corner, paint)

        val x2 = x1 + barW + gap
        barRect.set(x2, bottom - h * h2, x2 + barW, bottom)
        canvas.drawRoundRect(barRect, corner, corner, paint)

        paint.alpha = savedAlpha
    }

    override fun setAlpha(alpha: Int) {
        if (customAlpha == alpha) return
        customAlpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

class CircularBitmapDrawable(private val bitmap: Bitmap) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val shader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
    private val matrix = Matrix()
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(46, 255, 255, 255)
    }

    init {
        paint.shader = shader
    }

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        val bw = bitmap.width.toFloat()
        val bh = bitmap.height.toFloat()
        val vw = bounds.width().toFloat()
        val vh = bounds.height().toFloat()
        if (bw <= 0f || bh <= 0f || vw <= 0f || vh <= 0f) return

        val scale = maxOf(vw / bw, vh / bh)
        val dx = bounds.left + (vw - bw * scale) * 0.5f
        val dy = bounds.top + (vh - bh * scale) * 0.5f
        matrix.setScale(scale, scale)
        matrix.postTranslate(dx, dy)
        shader.setLocalMatrix(matrix)
        rimPaint.strokeWidth = maxOf(1f, minOf(vw, vh) * 0.03f)
    }

    override fun draw(canvas: Canvas) {
        if (bitmap.isRecycled || bounds.isEmpty) return
        val cx = bounds.exactCenterX()
        val cy = bounds.exactCenterY()
        val r = minOf(bounds.width(), bounds.height()) * 0.5f
        canvas.drawCircle(cx, cy, r, paint)
        canvas.drawCircle(cx, cy, r - rimPaint.strokeWidth * 0.5f, rimPaint)
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        rimPaint.alpha = (46 * alpha) / 255
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

class PlayPauseIconDrawable(
    private var showingPause: Boolean,
    color: Int = Color.WHITE
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.FILL
    }
    private val path = Path()
    private val barRect = RectF()

    fun setShowingPause(pause: Boolean) {
        if (showingPause == pause) return
        showingPause = pause
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty) return
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        val l = bounds.left.toFloat()
        val t = bounds.top.toFloat()

        if (showingPause) {
            val barW = w * 0.16f
            val gap = w * 0.18f
            val top = t + h * 0.22f
            val bottom = t + h * 0.78f
            val cx = l + w * 0.5f
            val corner = barW * 0.4f

            barRect.set(cx - gap * 0.5f - barW, top, cx - gap * 0.5f, bottom)
            canvas.drawRoundRect(barRect, corner, corner, paint)
            barRect.set(cx + gap * 0.5f, top, cx + gap * 0.5f + barW, bottom)
            canvas.drawRoundRect(barRect, corner, corner, paint)
        } else {
            path.reset()
            path.moveTo(l + w * 0.34f, t + h * 0.21f)
            path.lineTo(l + w * 0.79f, t + h * 0.50f)
            path.lineTo(l + w * 0.34f, t + h * 0.79f)
            path.close()
            canvas.drawPath(path, paint)
        }
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

class NotificationBellIconDrawable(color: Int = Color.WHITE) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.FILL
    }
    private val path = Path()

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty) return
        val l = bounds.left.toFloat()
        val t = bounds.top.toFloat()
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        val cx = l + w * 0.5f

        path.reset()
        // Small crown
        canvas.drawCircle(cx, t + h * 0.16f, w * 0.065f, paint)
        // Bell dome
        path.moveTo(cx, t + h * 0.19f)
        path.cubicTo(
            l + w * 0.29f, t + h * 0.19f,
            l + w * 0.24f, t + h * 0.40f,
            l + w * 0.24f, t + h * 0.56f
        )
        path.lineTo(l + w * 0.16f, t + h * 0.72f)
        path.lineTo(l + w * 0.84f, t + h * 0.72f)
        path.lineTo(l + w * 0.76f, t + h * 0.56f)
        path.cubicTo(
            l + w * 0.76f, t + h * 0.40f,
            l + w * 0.71f, t + h * 0.19f,
            cx, t + h * 0.19f
        )
        path.close()
        canvas.drawPath(path, paint)
        // Clapper
        canvas.drawCircle(cx, t + h * 0.80f, w * 0.085f, paint)
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

class CircleBadgeBackgroundDrawable(
    fillColor: Int,
    strokeColor: Int = Color.argb(38, 255, 255, 255),
    private val strokeWidthPx: Float = 1f
) : Drawable() {
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = fillColor
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = strokeColor
        style = Paint.Style.STROKE
        strokeWidth = strokeWidthPx
    }

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty) return
        val r = minOf(bounds.width(), bounds.height()) * 0.5f
        canvas.drawCircle(bounds.exactCenterX(), bounds.exactCenterY(), r, fillPaint)
        canvas.drawCircle(
            bounds.exactCenterX(),
            bounds.exactCenterY(),
            r - strokeWidthPx * 0.5f,
            strokePaint
        )
    }

    override fun setAlpha(alpha: Int) {
        fillPaint.alpha = alpha
        strokePaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        strokePaint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

class CapsuleChipBackgroundDrawable(
    fillColor: Int,
    strokeColor: Int = Color.TRANSPARENT,
    private val strokeWidthPx: Float = 0f
) : Drawable() {
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = fillColor
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = strokeColor
        style = Paint.Style.STROKE
        strokeWidth = strokeWidthPx
    }
    private val rect = RectF()
    private val borderRect = RectF()

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        rect.set(bounds)
        val half = strokeWidthPx * 0.5f
        borderRect.set(
            bounds.left + half,
            bounds.top + half,
            bounds.right - half,
            bounds.bottom - half
        )
    }

    override fun draw(canvas: Canvas) {
        if (rect.isEmpty) return
        val r = rect.height() * 0.5f
        canvas.drawRoundRect(rect, r, r, fillPaint)
        if (strokeWidthPx > 0f && strokePaint.color != Color.TRANSPARENT) {
            val br = borderRect.height() * 0.5f
            canvas.drawRoundRect(borderRect, br, br, strokePaint)
        }
    }

    override fun setAlpha(alpha: Int) {
        fillPaint.alpha = alpha
        strokePaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        strokePaint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

class RoundedRectBitmapDrawable(
    private val bitmap: Bitmap,
    private val cornerRadiusPx: Float,
    rimStrokePx: Float = 1.5f
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val shader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
    private val matrix = Matrix()
    private val drawRect = RectF()
    private val rimRect = RectF()
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = rimStrokePx
        color = Color.argb(42, 255, 255, 255)
    }

    init {
        paint.shader = shader
    }

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        val bw = bitmap.width.toFloat()
        val bh = bitmap.height.toFloat()
        val vw = bounds.width().toFloat()
        val vh = bounds.height().toFloat()
        if (bw <= 0f || bh <= 0f || vw <= 0f || vh <= 0f) return

        drawRect.set(bounds)
        val half = rimPaint.strokeWidth * 0.5f
        rimRect.set(bounds.left + half, bounds.top + half, bounds.right - half, bounds.bottom - half)

        val scale = maxOf(vw / bw, vh / bh)
        val dx = bounds.left + (vw - bw * scale) * 0.5f
        val dy = bounds.top + (vh - bh * scale) * 0.5f
        matrix.setScale(scale, scale)
        matrix.postTranslate(dx, dy)
        shader.setLocalMatrix(matrix)
    }

    override fun draw(canvas: Canvas) {
        if (bitmap.isRecycled || drawRect.isEmpty) return
        canvas.drawRoundRect(drawRect, cornerRadiusPx, cornerRadiusPx, paint)
        canvas.drawRoundRect(rimRect, cornerRadiusPx, cornerRadiusPx, rimPaint)
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        rimPaint.alpha = (42 * alpha) / 255
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

class RoundedRectBadgeDrawable(
    fillColor: Int,
    private val cornerRadiusPx: Float,
    strokeColor: Int = Color.argb(42, 255, 255, 255),
    private val strokeWidthPx: Float = 1f
) : Drawable() {
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = fillColor
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = strokeColor
        style = Paint.Style.STROKE
        strokeWidth = strokeWidthPx
    }
    private val rect = RectF()
    private val borderRect = RectF()

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        rect.set(bounds)
        val half = strokeWidthPx * 0.5f
        borderRect.set(
            bounds.left + half,
            bounds.top + half,
            bounds.right - half,
            bounds.bottom - half
        )
    }

    override fun draw(canvas: Canvas) {
        if (rect.isEmpty) return
        canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, fillPaint)
        if (strokeWidthPx > 0f && strokePaint.color != Color.TRANSPARENT) {
            canvas.drawRoundRect(borderRect, cornerRadiusPx, cornerRadiusPx, strokePaint)
        }
    }

    override fun setAlpha(alpha: Int) {
        fillPaint.alpha = alpha
        strokePaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        strokePaint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

class StopSquareIconDrawable(color: Int = Color.WHITE) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.FILL
    }
    private val squareRect = RectF()

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty) return
        val size = minOf(bounds.width(), bounds.height()) * 0.42f
        val cx = bounds.exactCenterX()
        val cy = bounds.exactCenterY()
        val half = size * 0.5f
        squareRect.set(cx - half, cy - half, cx + half, cy + half)
        val corner = size * 0.22f
        canvas.drawRoundRect(squareRect, corner, corner, paint)
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

class PowerOffIconDrawable(color: Int = Color.WHITE) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val arcRect = RectF()

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty) return
        val size = minOf(bounds.width(), bounds.height()).toFloat()
        val stroke = (size * 0.105f).coerceAtLeast(1.5f)
        paint.strokeWidth = stroke
        val cx = bounds.exactCenterX()
        val cy = bounds.exactCenterY() + size * 0.02f
        val radius = size * 0.27f
        arcRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
        canvas.drawArc(arcRect, -52f, 284f, false, paint)
        val stemTop = cy - radius - size * 0.06f
        val stemBottom = cy - radius * 0.08f
        canvas.drawLine(cx, stemTop, cx, stemBottom, paint)
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
