package io.github.hyperpill.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import io.github.hyperpill.config.HyperPillConfig
import kotlin.math.roundToInt

/**
 * Interactive dark lockscreen preview stage reusing the exact production drawables
 * from HyperPillDrawables.kt (GlassPillBackgroundDrawable, MiniEqualizerDrawable,
 * RoundedRectBitmapDrawable, PlayPauseIconDrawable, CircleBadgeBackgroundDrawable).
 */
class PillPreviewView(context: Context) : FrameLayout(context) {

    private val density = context.resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density
    private fun dpInt(v: Float): Int = (v * density).roundToInt()

    private val titleTypeface = Typeface.create(Typeface.DEFAULT, 600, false)
    private val sampleArtwork: Bitmap = createSampleArtwork()
    private val sampleAccentColor: Int = AccentColorExtractor.extractAccentColor(
        cacheKey = "preview:midnight_city",
        bitmap = sampleArtwork
    ).takeIf { it != Color.TRANSPARENT } ?: Color.rgb(102, 126, 255)
    private val sampleEqColor: Int = AccentColorExtractor.toBrightEqualizerColor(sampleAccentColor)

    private var currentConfig: HyperPillConfig = HyperPillConfig.DEFAULT
    private var isAodPreview: Boolean = false
    private var isAttached: Boolean = false
    private var isActivityResumed: Boolean = true

    // Simulated lockscreen backdrop elements
    private val clockView: TextView
    private val aodHiddenHintView: TextView

    // Authentic pill capsule preview built with production drawables
    private val pillCapsule: FrameLayout
    private val glassBg: GlassPillBackgroundDrawable
    private val artworkView: ImageView
    private val titleView: TextView
    private val subtitleView: TextView
    private val eqDrawable = MiniEqualizerDrawable(sampleEqColor)
    private val eqView: View
    private val playPauseButton: ImageView
    private val playPauseDrawable = PlayPauseIconDrawable(showingPause = true)

    // Paints for ambient lockscreen stage + UDFPS safety boundary + fingerprint ring
    private val stageRect = RectF()
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val haloBluePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val haloVioletPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val safetyLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = Color.argb(68, 91, 155, 255)
        pathEffect = DashPathEffect(floatArrayOf(dp(5f), dp(4f)), 0f)
    }
    private val udfpsOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.4f)
        color = Color.argb(122, 255, 255, 255)
    }
    private val udfpsInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = Color.argb(72, 160, 195, 255)
    }
    private val udfpsGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val udfpsLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(105, 200, 212, 235)
        textSize = dp(9.5f)
        textAlign = Paint.Align.CENTER
        letterSpacing = 0.08f
    }

    init {
        setWillNotDraw(false)
        clipChildren = true
        clipToPadding = true
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, dp(16f))
            }
        }
        background = GradientDrawable().apply {
            cornerRadius = dp(16f)
            setColor(Color.parseColor("#0F131C"))
            setStroke(dpInt(1f).coerceAtLeast(1), Color.argb(26, 255, 255, 255))
        }

        // Subtle lockscreen clock preview at top (reflects clockDepthAlphaPercent)
        clockView = TextView(context).apply {
            text = "09:41"
            setTextColor(Color.argb(220, 240, 245, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 32f)
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            letterSpacing = 0.02f
            includeFontPadding = false
            gravity = Gravity.CENTER
        }
        addView(
            clockView,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = dpInt(14f)
            }
        )

        // Hint shown when previewing Full AOD while showOnFullAod == false
        aodHiddenHintView = TextView(context).apply {
            text = "Đã ẩn trên Full AOD"
            setTextColor(Color.argb(150, 175, 188, 214))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        addView(
            aodHiddenHintView,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = dpInt(82f)
            }
        )

        // Authentic Pill Capsule reusing HyperPillDrawables.kt
        pillCapsule = FrameLayout(context).apply {
            clipChildren = true
            clipToPadding = true
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, view.height * 0.5f)
                }
            }
        }
        glassBg = GlassPillBackgroundDrawable(dp(0.85f), blurEnabled = true)
        glassBg.setAmbientTintColor(sampleAccentColor, animate = false)
        pillCapsule.background = glassBg

        val contentRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpInt(6.5f), 0, dpInt(6.5f), 0)
        }

        artworkView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setImageDrawable(RoundedRectBitmapDrawable(sampleArtwork, dp(9f), dp(0.75f)))
        }
        contentRow.addView(
            artworkView,
            LinearLayout.LayoutParams(dpInt(32f), dpInt(32f)).apply {
                marginEnd = dpInt(8f)
            }
        )

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleView = TextView(context).apply {
            text = "Midnight City"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            typeface = titleTypeface
            includeFontPadding = false
            maxLines = 1
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        subtitleView = TextView(context).apply {
            text = "M83 • Hurry Up"
            setTextColor(Color.argb(199, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.2f)
            includeFontPadding = false
            maxLines = 1
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        textCol.addView(
            titleView,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        )
        textCol.addView(
            subtitleView,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dpInt(1f)
            }
        )
        contentRow.addView(
            textCol,
            LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dpInt(5f)
            }
        )

        eqView = View(context).apply {
            background = eqDrawable
        }
        contentRow.addView(
            eqView,
            LinearLayout.LayoutParams(dpInt(10f), dpInt(10f)).apply {
                marginEnd = dpInt(6f)
            }
        )

        playPauseButton = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageDrawable(playPauseDrawable)
            background = CircleBadgeBackgroundDrawable(
                fillColor = Color.argb(46, 255, 255, 255),
                strokeColor = Color.argb(52, 255, 255, 255),
                strokeWidthPx = dp(0.75f)
            )
            setPadding(dpInt(7f), dpInt(7f), dpInt(7f), dpInt(7f))
        }
        contentRow.addView(
            playPauseButton,
            LinearLayout.LayoutParams(dpInt(32f), dpInt(32f))
        )

        pillCapsule.addView(
            contentRow,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
        addView(
            pillCapsule,
            LayoutParams(dpInt(196f), dpInt(45f), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = dpInt(68f)
            }
        )

        applyPreviewState(HyperPillConfig.DEFAULT, inAod = false)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        stageRect.set(0f, 0f, w.toFloat(), h.toFloat())
        updateBackdropShaders(w.toFloat(), h.toFloat())
        updateCapsuleWidthConstraint(w)
    }

    private fun updateBackdropShaders(w: Float, h: Float) {
        bgPaint.shader = LinearGradient(
            0f, 0f, w * 0.4f, h,
            intArrayOf(
                Color.parseColor("#131A2D"),
                Color.parseColor("#0D111C"),
                Color.parseColor("#161229")
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        val blurRatio = (currentConfig.backgroundBlurRadiusPx / HyperPillConfig.MAX_BACKGROUND_BLUR_RADIUS_PX.toFloat())
            .coerceIn(0f, 1f)
        val blueAlpha = (42 + blurRatio * 48).roundToInt().coerceIn(0, 110)
        val violetAlpha = (32 + blurRatio * 42).roundToInt().coerceIn(0, 96)
        haloBluePaint.shader = RadialGradient(
            w * 0.30f, h * 0.58f, maxOf(w * 0.48f, h * 0.62f),
            intArrayOf(Color.argb(blueAlpha, 91, 155, 255), Color.TRANSPARENT),
            null,
            Shader.TileMode.CLAMP
        )
        haloVioletPaint.shader = RadialGradient(
            w * 0.72f, h * 0.46f, maxOf(w * 0.42f, h * 0.55f),
            intArrayOf(Color.argb(violetAlpha, 142, 123, 255), Color.TRANSPARENT),
            null,
            Shader.TileMode.CLAMP
        )
        val udfpsCx = w * 0.5f
        val udfpsCy = h - dp(29f)
        udfpsGlowPaint.shader = RadialGradient(
            udfpsCx, udfpsCy, dp(28f),
            intArrayOf(Color.argb(38, 130, 175, 255), Color.TRANSPARENT),
            null,
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val corner = dp(16f)
        if (isAodPreview) {
            bgPaint.shader = null
            bgPaint.color = Color.parseColor("#050608")
            canvas.drawRoundRect(stageRect, corner, corner, bgPaint)
        } else {
            if (bgPaint.shader == null) {
                updateBackdropShaders(w, h)
            }
            canvas.drawRoundRect(stageRect, corner, corner, bgPaint)
            canvas.drawRoundRect(stageRect, corner, corner, haloBluePaint)
            canvas.drawRoundRect(stageRect, corner, corner, haloVioletPaint)
        }

        // Hard safety line representing MAX_PILL_SCREEN_BOTTOM (2230px)
        val safetyY = h - dp(61f)
        canvas.drawLine(dp(24f), safetyY, w - dp(24f), safetyY, safetyLinePaint)

        // Simulated UDFPS fingerprint sensor ring
        val cx = w * 0.5f
        val cy = h - dp(29f)
        if (!isAodPreview) {
            canvas.drawCircle(cx, cy, dp(26f), udfpsGlowPaint)
        }
        canvas.drawCircle(cx, cy, dp(16.5f), udfpsOuterPaint)
        canvas.drawCircle(cx, cy, dp(10.5f), udfpsInnerPaint)
        canvas.drawCircle(cx, cy, dp(4.5f), udfpsInnerPaint)
        canvas.drawText("UDFPS", cx, h - dp(5f), udfpsLabelPaint)

        super.onDraw(canvas)
    }

    private fun updateCapsuleWidthConstraint(stageWidthPx: Int) {
        val lp = pillCapsule.layoutParams as? LayoutParams ?: return
        val maxAllowed = (stageWidthPx - dpInt(28f)).coerceAtLeast(dpInt(140f))
        val targetW = dpInt(currentConfig.pillMaxWidthDp.toFloat()).coerceAtMost(maxAllowed)
        val targetH = dpInt(currentConfig.pillHeightDp.toFloat())
        if (lp.width != targetW || lp.height != targetH) {
            lp.width = targetW
            lp.height = targetH
            pillCapsule.layoutParams = lp
            pillCapsule.invalidateOutline()
        }
    }

    fun applyPreviewState(config: HyperPillConfig, inAod: Boolean) {
        val safe = config.sanitized()
        currentConfig = safe
        isAodPreview = inAod

        val effectiveBlurActive = safe.backgroundBlurRadiusPx > 0 && !inAod
        glassBg.applyGlassConfig(
            liquidGlassEnabled = safe.liquidGlassEnabled,
            edgeSheenEnabled = safe.edgeSheenEnabled,
            ambientTintEnabled = safe.ambientTintEnabled,
            tintMaxAlpha = safe.tintMaxAlpha,
            blurEnabled = effectiveBlurActive
        )
        glassBg.setAodProgress(if (inAod) 1f else 0f)

        val scale = (safe.pillHeightDp / 45f).coerceIn(0.84f, 1.12f)
        val artSize = dpInt(32f * scale)
        (artworkView.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            if (lp.width != artSize || lp.height != artSize) {
                lp.width = artSize
                lp.height = artSize
                artworkView.layoutParams = lp
            }
        }
        val btnSize = dpInt(32f * scale)
        (playPauseButton.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            if (lp.width != btnSize || lp.height != btnSize) {
                lp.width = btnSize
                lp.height = btnSize
                playPauseButton.layoutParams = lp
            }
        }

        if (width > 0) {
            updateCapsuleWidthConstraint(width)
            updateBackdropShaders(width.toFloat(), height.toFloat())
        } else {
            val lp = pillCapsule.layoutParams as? LayoutParams
            if (lp != null) {
                lp.width = dpInt(safe.pillMaxWidthDp.toFloat())
                lp.height = dpInt(safe.pillHeightDp.toFloat())
                pillCapsule.layoutParams = lp
            }
        }

        applyCapsuleVerticalLift(safe)

        clockView.alpha = if (inAod) 0.55f else safe.clockDepthAlpha

        val hiddenOnAod = inAod && !safe.showOnFullAod
        pillCapsule.visibility = if (hiddenOnAod) View.INVISIBLE else View.VISIBLE
        pillCapsule.alpha = if (hiddenOnAod) 0f else if (inAod) safe.aodTargetAlpha else 1.0f
        aodHiddenHintView.visibility = if (hiddenOnAod) View.VISIBLE else View.GONE

        val showEq = safe.effectiveMiniEqualizerEnabled && !inAod && !hiddenOnAod
        eqView.visibility = if (showEq) View.VISIBLE else View.GONE
        eqDrawable.setBarColor(sampleEqColor)
        updateEqualizerAnimation()

        pillCapsule.invalidateOutline()
        pillCapsule.invalidate()
        invalidate()
    }

    fun triggerSheenPreview(): Boolean {
        if (isAodPreview || !currentConfig.effectiveEdgeSheenEnabled) {
            return false
        }
        glassBg.triggerSpecularSheen()
        return true
    }

    fun pauseAnimations() {
        isActivityResumed = false
        eqDrawable.setRunning(false)
        glassBg.stopSpecularSheen()
    }

    fun resumeAnimations() {
        isActivityResumed = true
        updateEqualizerAnimation()
    }

    private fun updateEqualizerAnimation() {
        val shouldRun = isAttached &&
            isActivityResumed &&
            !isAodPreview &&
            currentConfig.effectiveMiniEqualizerEnabled &&
            eqView.visibility == View.VISIBLE
        eqDrawable.setRunning(shouldRun)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        isAttached = true
        updateEqualizerAnimation()
    }

    override fun onDetachedFromWindow() {
        isAttached = false
        eqDrawable.setRunning(false)
        glassBg.cancelAnimators()
        super.onDetachedFromWindow()
    }

    private fun applyCapsuleVerticalLift(config: HyperPillConfig) {
        val previewH = height.takeIf { it > 0 }?.toFloat() ?: dp(DEFAULT_PREVIEW_HEIGHT_DP)
        val scaleFactor = (previewH / REFERENCE_SCREEN_HEIGHT_PX).coerceIn(0.18f, 0.30f)
        val desiredLiftPx = config.verticalLiftPx * scaleFactor

        val clockBottomPx = if (clockView.height > 0) {
            clockView.bottom.toFloat()
        } else {
            dp(14f) + dp(38f)
        }
        val minCapsuleTopPx = clockBottomPx + dp(MIN_CLOCK_CLEARANCE_DP)

        val capsuleLp = pillCapsule.layoutParams as? LayoutParams
        val targetCapsuleHeightPx = capsuleLp?.height?.takeIf { it > 0 }?.toFloat()
            ?: dp(config.pillHeightDp.toFloat())
        val bottomMarginPx = capsuleLp?.bottomMargin?.toFloat() ?: dp(68f)
        val restingTopPx = previewH - bottomMarginPx - targetCapsuleHeightPx

        val maxAllowedLiftPx = (restingTopPx - minCapsuleTopPx).coerceAtLeast(0f)
        val clampedLiftPx = desiredLiftPx.coerceIn(0f, maxAllowedLiftPx)
        pillCapsule.translationY = -clampedLiftPx
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        applyCapsuleVerticalLift(currentConfig)
    }

    private fun createSampleArtwork(): Bitmap {
        val size = 96
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader = LinearGradient(
            0f, 0f, size.toFloat(), size.toFloat(),
            intArrayOf(
                Color.rgb(66, 134, 244),
                Color.rgb(122, 92, 255),
                Color.rgb(255, 102, 163)
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        c.drawRect(0f, 0f, size.toFloat(), size.toFloat(), p)

        p.shader = RadialGradient(
            size * 0.3f, size * 0.25f, size * 0.55f,
            intArrayOf(Color.argb(145, 255, 255, 255), Color.TRANSPARENT),
            null,
            Shader.TileMode.CLAMP
        )
        c.drawCircle(size * 0.3f, size * 0.25f, size * 0.55f, p)

        p.shader = null
        p.color = Color.argb(95, 255, 255, 255)
        p.style = Paint.Style.STROKE
        p.strokeWidth = 3f
        c.drawCircle(size * 0.5f, size * 0.5f, size * 0.26f, p)
        return bmp
    }

    private companion object {
        const val REFERENCE_SCREEN_HEIGHT_PX = 2670f
        const val MIN_CLOCK_CLEARANCE_DP = 10f
        const val DEFAULT_PREVIEW_HEIGHT_DP = 186f
    }
}
