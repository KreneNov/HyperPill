package io.github.hyperpill.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import io.github.hyperpill.R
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
    private val sampleArtwork: Bitmap = loadPreviewArtwork() ?: createSampleArtwork()
    private val sampleAccentColor = Color.LTGRAY
    private val sampleEqColor = Color.WHITE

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

    // Neutral lockscreen and UDFPS ring
    private val stageRect = RectF()
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val aodPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
    private val udfpsOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.4f)
        color = Color.argb(122, 255, 255, 255)
    }
    private val udfpsInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = Color.argb(90, 255, 255, 255)
    }
    private val udfpsLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(140, 255, 255, 255)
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
        // Subtle lockscreen clock preview at top (reflects clockDepthAlphaPercent)
        clockView = TextView(context).apply {
            text = "09:41"
            setTextColor(Color.argb(235, 255, 255, 255))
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
            text = context.getString(R.string.preview_aod_hidden)
            setTextColor(Color.argb(175, 255, 255, 255))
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
        glassBg.colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
        glassBg.setAmbientTintColor(sampleAccentColor, animate = false)
        pillCapsule.background = glassBg

        val contentRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpInt(6.5f), 0, dpInt(6.5f), 0)
        }

        artworkView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setImageDrawable(RoundedRectBitmapDrawable(sampleArtwork, dp(8f), dp(0.75f)))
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
            text = "HyperPill"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            typeface = titleTypeface
            includeFontPadding = false
            maxLines = 1
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        subtitleView = TextView(context).apply {
            text = "Krene • by Khánh"
            setTextColor(Color.argb(199, 255, 255, 255))
            includeFontPadding = false
            maxLines = 1
            setAutoSizeTextTypeUniformWithConfiguration(8, 11, 1, TypedValue.COMPLEX_UNIT_DIP)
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
        updateBackdrop()
        updateCapsuleWidthConstraint(w)
    }

    private fun updateBackdrop() {
        val blur = currentConfig.backgroundBlurRadiusPx.toFloat() / HyperPillConfig.MAX_BACKGROUND_BLUR_RADIUS_PX
        val light = 112 - (blur * 32f).roundToInt()
        bgPaint.shader = LinearGradient(
            0f, 0f, width * 0.45f, height.toFloat(),
            Color.rgb(light, light, light), Color.rgb(28, 28, 28), Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val corner = dp(16f)
        canvas.drawRoundRect(stageRect, corner, corner, if (isAodPreview) aodPaint else bgPaint)
        val cx = width * 0.5f
        val h = height.toFloat()
        val cy = h - dp(29f)
        canvas.drawCircle(cx, cy, dp(16.5f), udfpsOuterPaint)
        canvas.drawCircle(cx, cy, dp(10.5f), udfpsInnerPaint)
        canvas.drawCircle(cx, cy, dp(4.5f), udfpsInnerPaint)
        canvas.drawText("UDFPS", cx, h - dp(5f), udfpsLabelPaint)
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
        val blurChanged = currentConfig.backgroundBlurRadiusPx != safe.backgroundBlurRadiusPx
        currentConfig = safe
        isAodPreview = inAod

        val effectiveBlurActive = safe.backgroundBlurRadiusPx > 0 && !inAod
        glassBg.applyGlassConfig(
            liquidGlassEnabled = safe.liquidGlassEnabled,
            edgeSheenEnabled = safe.edgeSheenEnabled,
            ambientTintEnabled = safe.ambientTintEnabled,
            tintMaxAlpha = safe.tintMaxAlpha,
            blurEnabled = effectiveBlurActive,
            hyperGlass = safe.useHyperGlass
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
            if (blurChanged) updateBackdrop()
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

    /** Crops once at thumbnail size, so the full-resolution source never stays in memory. */
    private fun loadPreviewArtwork(): Bitmap? = runCatching {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeResource(resources, R.drawable.preview_album_art, options)
        val target = dpInt(MAX_ARTWORK_DP)
        val side = artworkCropSide(options.outWidth, options.outHeight)
        options.inJustDecodeBounds = false
        options.inScaled = false
        while (side / (options.inSampleSize.coerceAtLeast(1) * 2) >= target) {
            options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
        }
        val source = BitmapFactory.decodeResource(resources, R.drawable.preview_album_art, options)
        val crop = artworkCropSide(source.width, source.height)
        val left = ((source.width - crop) * ARTWORK_FOCUS_X).roundToInt()
        val top = ((source.height - crop) * ARTWORK_FOCUS_Y).roundToInt()
        Bitmap.createBitmap(target, target, Bitmap.Config.ARGB_8888).also {
            Canvas(it).drawBitmap(
                source, Rect(left, top, left + crop, top + crop), Rect(0, 0, target, target),
                Paint(Paint.FILTER_BITMAP_FLAG)
            )
            source.recycle()
        }
    }.getOrNull()

    private fun artworkCropSide(width: Int, height: Int) = (minOf(width, height) * ARTWORK_ZOOM).roundToInt()

    private fun createSampleArtwork(): Bitmap {
        val size = 96
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        c.drawColor(Color.rgb(220, 220, 220))
        p.color = Color.rgb(22, 22, 22)
        c.drawCircle(48f, 48f, 40f, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = 1.5f
        p.color = Color.DKGRAY
        for (i in 0..4) c.drawCircle(48f, 48f, 20f + i * 4f, p)
        p.style = Paint.Style.FILL
        p.color = Color.WHITE
        c.drawCircle(48f, 48f, 13f, p)
        p.color = Color.BLACK
        c.drawCircle(48f, 48f, 4f, p)
        return bmp
    }

    private companion object {
        const val REFERENCE_SCREEN_HEIGHT_PX = 2670f
        const val MIN_CLOCK_CLEARANCE_DP = 10f
        const val DEFAULT_PREVIEW_HEIGHT_DP = 186f

        // Tuned to keep the face, the hand and the camera island readable at 32dp.
        const val MAX_ARTWORK_DP = 36f
        const val ARTWORK_ZOOM = 0.85f
        const val ARTWORK_FOCUS_X = 0.88f
        const val ARTWORK_FOCUS_Y = 0.12f
    }
}
