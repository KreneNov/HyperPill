package io.github.hyperpill.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.view.animation.DecelerateInterpolator
import android.widget.Chronometer
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import io.github.hyperpill.anim.ColorOsSpring
import io.github.hyperpill.anim.EarBadgeMotion
import io.github.hyperpill.anim.MediaBox
import io.github.hyperpill.anim.MorphBounds
import io.github.hyperpill.anim.MorphShellHost
import io.github.hyperpill.anim.PillStackMorphController
import io.github.hyperpill.anim.Spring1D
import io.github.hyperpill.anim.SpringSpec
import io.github.hyperpill.config.HyperPillConfig
import io.github.hyperpill.model.MediaSnapshot
import io.github.hyperpill.model.PillCard
import io.github.hyperpill.model.PillConstants
import io.github.hyperpill.model.PillPlacementResolver
import io.github.hyperpill.model.PillPlacementResult
import io.github.hyperpill.util.HyperLogger
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

@SuppressLint("ViewConstructor")
class HyperPillView(
    context: Context,
    private val callbacks: Callbacks,
    initialConfig: HyperPillConfig = HyperPillConfig.DEFAULT,
    private var placement: PillPlacementResult = PillPlacementResolver.DEFAULT
) : FrameLayout(context), MorphShellHost {

    interface Callbacks {
        fun onMediaArtworkTap()
        fun onPlayPauseClicked()
        fun onFocusActionClicked(item: PillCard.FocusItem)
        fun onCardBodyTapped(card: PillCard)
        fun onSwipeUpExpand(card: PillCard)
        fun onPillPullUpMove(dyPx: Float)
        fun onPillPullUpRelease(dyPx: Float, vyPxPerSec: Float, commitExpand: Boolean, card: PillCard?)
        fun onSwipeCycleCard(forward: Boolean)
        fun onElasticDragChanged()
        fun onLayoutReadyForClamp()
        fun onDisplayConfigurationChanged()
        fun computeFastLiveAlpha(): Float
        fun onRequestCoalescedRender()
        fun hasShouldShowMismatch(viewShowing: Boolean, fastLiveAlpha: Float): Boolean
        fun isPreDrawAlphaWatchNeeded(viewVisible: Boolean, inDirectAlphaLock: Boolean): Boolean
    }

    /** Every size below is derived from this once: a new density needs a new view. */
    val density: Float = context.resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val swipeExpandThresholdPx = dp(24f)
    private val morphCollapseOffsetYPx = dp(50f)
    private val morphExpandOffsetYPx = dp(56f)
    private val glassBorderStrokePx = dp(0.85f)

    private var activeConfig: HyperPillConfig = initialConfig.sanitized()

    private var aodTargetAlpha: Float = activeConfig.aodTargetAlpha

    // ColorOS 17 short & thick capsule proportions (45dp by default)
    override var capsuleHeightPx: Int = computeCapsuleHeightPx(activeConfig, density)
        private set

    // External Container Morphing visual mode (driven by PillStackMorphController)
    var isMorphVisualActive: Boolean = false
        private set
    var isMorphCardFrozen: Boolean = false
        private set
    private var morphCornerOverridePx: Float = -1f
    private var clipOwner: ViewGroup? = null
    private var parentClippedChildren = false
    private var parentClippedPadding = false

    fun setMorphCardFrozen(frozen: Boolean) {
        isMorphCardFrozen = frozen
    }

    fun refreshLiveChronometersNow() {
        val widthChanged = activeSlot.refreshLiveChronometerNow()
        if (widthChanged && !isMorphVisualActive) {
            val targetW = activeSlot.desiredWidthPx.coerceIn(minPillWidthPx, maxPillWidthPx)
            targetCapsuleWidthPx = targetW
            if (isShowingState && visibility == View.VISIBLE && !isInAodAppearance && width > 0) {
                animateCapsuleWidthTo(targetW, animate = true, spec = ColorOsSpring.WIDTH_MORPH)
            } else {
                widthSpring.snapTo(targetW.toFloat())
                currentCapsuleWidthPx = targetW
                layoutCapsuleLocally()
            }
        }
    }

    private val effectiveVisualAlpha: Float
        get() = if (isMorphVisualActive) alpha * pillCapsule.alpha else alpha

    override val targetMorphPillWidthPx: Int
        get() = (if (currentCard != null) activeSlot.desiredWidthPx else targetCapsuleWidthPx)
            .coerceIn(minPillWidthPx, maxPillWidthPx)
    private var minPillWidthPx: Int = computeMinPillWidthPx(activeConfig)
    private var maxPillWidthPx: Int = computeMaxPillWidthPx(activeConfig, minPillWidthPx)
    private var widthMinBoundPx: Int = computeWidthMinBoundPx(minPillWidthPx)
    private var widthMaxBoundPx: Int = computeWidthMaxBoundPx(maxPillWidthPx)
    private var outerContainerWidthPx: Int = computeOuterContainerWidthPx(maxPillWidthPx)

    // External page indicator dots positioned 5dp below the capsule
    private val dotsGapPx = dp(5f).toInt().coerceAtLeast(1)
    private val dotHeightPx = dp(3f).toInt().coerceAtLeast(3)
    private val activeDotWidthPx = dp(10f).toInt().coerceAtLeast(10)
    private val dotGapPx = dp(3.5f).toInt().coerceAtLeast(3)
    private var totalHeightPx: Int = capsuleHeightPx + dotsGapPx + dotHeightPx

    // Shared layout geometry metrics
    private val fontScaleCap = context.resources.configuration.fontScale.coerceIn(0.85f, 1.10f)
    private val mediaPadHPx = dp(6.5f).roundToInt()
    private val mediaArtSizePx = dp(32f).roundToInt()
    private val mediaArtCornerPx = dp(8f)
    private val mediaGapPx = dp(8f).roundToInt()
    private val mediaTextToEqGapPx = dp(5f).roundToInt()
    private val mediaEqSizePx = dp(10f).roundToInt()
    private val mediaEqMarginEndPx = dp(6f).roundToInt()
    private val playPauseSizePx = dp(32f).roundToInt()
    private val playPausePadPx = dp(7f).roundToInt()
    private val mediaTitleTextPx = spScaled(13f)
    private val mediaSubtitleTextPx = spScaled(11.5f)
    private val mediaChromeBaseWidthPx = mediaPadHPx * 2 + mediaArtSizePx + playPauseSizePx + mediaGapPx + mediaTextToEqGapPx

    private val focusPadHPx = dp(8f).roundToInt()
    private val focusIconSizePx = dp(28f).roundToInt()
    private val focusIconCornerPx = dp(8f)
    private val focusIconPadPx = dp(5f).roundToInt()
    private val focusGapPx = dp(8f).roundToInt()
    private val focusStopSizePx = dp(30f).roundToInt()
    private val focusChronoTextPx = spScaled(13.5f)
    private val focusTitleTextPx = spScaled(13f)
    private val focusLabelTextPx = spScaled(11f)
    private val focusChromeWithStopPx = focusPadHPx * 2 + focusIconSizePx + focusStopSizePx + focusGapPx * 2
    private val focusChromeNoStopPx = focusPadHPx * 2 + focusIconSizePx + focusGapPx

    private val notifPadHPx = dp(10f).roundToInt()
    private val notifBadgeSizePx = dp(28f).roundToInt()
    private val notifBadgePadPx = dp(6f).roundToInt()
    private val notifGapPx = dp(8f).roundToInt()
    private val notifTextPx = spScaled(13f)
    private val zenSizePx = dp(6f).roundToInt()
    private val zenGapPx = dp(6f).roundToInt()

    private val appNotifPadHPx = dp(7.5f).roundToInt()
    private val appNotifIconSizePx = dp(30f).roundToInt()
    private val appNotifIconCornerPx = dp(8f)
    private val appNotifIconFallbackPadPx = dp(5f).roundToInt()
    private val appNotifGapPx = dp(8f).roundToInt()
    private val appNotifBadgeGapPx = dp(6f).roundToInt()
    private val appNotifBadgeMinSizePx = dp(20f).roundToInt()
    private val appNotifBadgePadHPx = dp(5.5f).roundToInt()
    private val earTravelPx = dp(12f)
    private var lastMorphContentAlpha = 1f
    private val appNotifTitleTextPx = spScaled(13f)
    private val appNotifPreviewTextPx = spScaled(11.5f)
    private val appNotifBadgeTextPx = spScaled(11f)

    private val titleTypeface: Typeface = Typeface.create(Typeface.DEFAULT, 600, false)
    private val dotsFadeInterpolator = DecelerateInterpolator()

    // Dedicated capsule child holds blur + glass so dots sit outside cleanly without LAYER_TYPE_HARDWARE
    private val pillCapsule: PillCapsuleContainer
    private val material: HyperGlassMaterial
    private var lightForeground = true
    private var isTransitionPerformanceSuspended: Boolean = false
    private val glassBg: GlassPillBackgroundDrawable

    // Single content root inside pillCapsule holding BOTH card slots (including Focus Stop buttons)
    private val contentRoot: FrameLayout
    // Two overlapping reusable card slots for zero-blank cross-slide transitions
    private val slotA: CardSlot
    private val slotB: CardSlot
    private var activeSlot: CardSlot
    private var inactiveSlot: CardSlot

    // Dedicated RenderNodes for inner-content Blur-Slide transitions (NEVER blurs glass shell or sheen)
    private val outgoingNode = RenderNode("HyperPillOutgoing")
    private val incomingNode = RenderNode("HyperPillIncoming")
    private val cachedBlurEffects = arrayOfNulls<RenderEffect>(MAX_NODE_BLUR_PX_INT + 1)
    private var outgoingRecordedWidthPx = 0
    private var outgoingNodeH = 0
    private var incomingRecordedWidthPx = 0
    private var incomingNodeH = 0
    private var outgoingSlideOffsetPx = 0f
    private var incomingSlideOffsetPx = 0f
    private var outgoingNodeScale = 1f
    private var incomingNodeScale = 1f
    private var outgoingBlurStep = 0
    private var incomingBlurStep = 0
    private var isRenderNodeTransitionActive = false
    private var outgoingNodeVisible = false
    private var incomingNodeVisible = false
    private var transitionFromRight = true
    private var transitionOutStartX = 0f
    private var transitionSlideDistPx = 0f
    private var pendingSwitchVelocityX: Float? = null
    private var pendingSwitchStartDragX = 0f

    // External page dots container
    private val dotsContainer: LinearLayout
    private val dotViews = ArrayList<View>(MAX_DOTS)
    private val activeDotDrawables = ArrayList<CapsuleChipBackgroundDrawable>(MAX_DOTS)
    private val inactiveDotDrawables = ArrayList<CapsuleChipBackgroundDrawable>(MAX_DOTS)

    // Capsule width state (spring-interpolated locally without relayouting legacy_window_root)
    private var currentCapsuleWidthPx = minPillWidthPx
    private var targetCapsuleWidthPx = minPillWidthPx
    private val verticalTouchPadPx = dp(VERTICAL_TOUCH_PAD_DP)
    private val maxBlurSlideOffsetPx = dp(MAX_BLUR_SLIDE_OFFSET_DP)
    private var pillVisualLeft = 0f
    private var pillVisualRight = 0f
    private var pillVisualTop = 0f
    private var pillVisualBottom = 0f

    // Unified 120Hz ColorOS 17 pure-Kotlin Spring1D engine (single postOnAnimation frame loop)
    private val pressScaleSpring = Spring1D(1.0f, ColorOsSpring.PRESS_ENTER, valueThreshold = 0.001f)
    private val shellDragXSpring = Spring1D(0f, ColorOsSpring.H_SCROLL, valueThreshold = 0.5f)
    private val dragOffsetSpring = Spring1D(0f, ColorOsSpring.H_SCROLL, valueThreshold = 0.5f)
    private val widthSpring = Spring1D(minPillWidthPx.toFloat(), ColorOsSpring.WIDTH_MORPH, valueThreshold = 0.5f)
    private val outgoingProgressSpring = Spring1D(1.0f, ColorOsSpring.CONTENT_OLD, valueThreshold = 0.002f)
    private val transitionProgressSpring = Spring1D(1.0f, ColorOsSpring.CONTENT_NEW, valueThreshold = 0.002f)
    /** `0f` = lockscreen, `1f` = Full AOD. Drives scrim, stroke and opacity. */
    private val aodProgressSpring = Spring1D(0f, ColorOsSpring.AOD_PROGRESS, valueThreshold = 0.002f).apply {
        minValue = 0f
        maxValue = 1f
    }
    private val aodScaleSpring = Spring1D(1f, ColorOsSpring.AOD_SCALE_WAKE, valueThreshold = 0.0005f).apply {
        minValue = ColorOsSpring.AOD_SCALE
        maxValue = 1f
    }
    private val transYSpring = Spring1D(0f, COLLAPSE_TRANS_Y_STIFFNESS, COLLAPSE_TRANS_Y_DAMPING, valueThreshold = 0.5f)
    private val morphScaleXSpring = Spring1D(1.0f, COLLAPSE_SCALE_STIFFNESS, COLLAPSE_SCALE_DAMPING, valueThreshold = 0.001f)
    private val morphScaleYSpring = Spring1D(1.0f, COLLAPSE_SCALE_STIFFNESS, COLLAPSE_SCALE_DAMPING, valueThreshold = 0.001f)
    private val shellAlphaSpring = Spring1D(0f, COLLAPSE_ALPHA_STIFFNESS, COLLAPSE_ALPHA_DAMPING, valueThreshold = 0.002f)
    private val shellContentBlurSpring = Spring1D(0f, BLUR_SETTLE_STIFFNESS, BLUR_SETTLE_DAMPING, valueThreshold = 0.1f)
    private val verticalDragSpring = Spring1D(0f, DRAG_RETURN_STIFFNESS, DRAG_RETURN_DAMPING, valueThreshold = 0.5f)
    private var dotsAlphaAnimator: ValueAnimator? = null

    private var isSpringLoopScheduled = false
    private var lastSpringFrameNs = 0L
    private val springFrameRunnable = object : Runnable {
        override fun run() {
            isSpringLoopScheduled = false
            if (!isAttachedToWindow || visibility != View.VISIBLE) {
                lastSpringFrameNs = 0L
                return
            }
            val nowNs = SystemClock.elapsedRealtimeNanos()
            val dtSeconds = if (lastSpringFrameNs == 0L) {
                DEFAULT_FRAME_DT_SECONDS
            } else {
                ((nowNs - lastSpringFrameNs) * 1e-9f).coerceIn(MIN_FRAME_DT_SECONDS, ColorOsSpring.MAX_DT_SECONDS)
            }
            lastSpringFrameNs = nowNs

            val stillActive = stepAllSprings(dtSeconds)
            if (stillActive && isAttachedToWindow && visibility == View.VISIBLE) {
                isSpringLoopScheduled = true
                postOnAnimation(this)
            } else {
                lastSpringFrameNs = 0L
            }
        }
    }

    private val dotsFadeOutRunnable = Runnable {
        animateDotsAlpha(0f, DOTS_FADE_OUT_MS)
    }

    private var restingTranslationY = 0f
    private var maxAllowedTranslationY = Float.MAX_VALUE
    private var minAllowedTranslationY = -Float.MAX_VALUE
    private var hasRestingY = false
    private var pendingCollapseMorph = false

    private var isShowingState = false
    private var isInDirectAlphaLock = false
    private var isInAodAppearance = false
    private var currentAodAlphaMultiplier = 1.0f
    private var isAodFxSuspended = false
    private var isAodBlurReleased = false
    private var lastAodExitAtMs = 0L
    private val isRestingInAod: Boolean
        get() = isInAodAppearance && aodProgressSpring.isSettled && aodScaleSpring.isSettled
    private var morphScaleX = 1f
    private var morphScaleY = 1f
    private var currentShellProgress = 0f
    private var lastLiveAlpha = 1.0f
    private var prevPreDrawLiveAlpha = 1.0f
    private var edgeRenderLatched = false

    val isCurrentlyShowing: Boolean
        get() = isShowingState

    val activeSlotAlpha: Float
        get() = activeSlot.alpha

    val isWakeBrighteningInProgress: Boolean
        get() = !isInAodAppearance && !aodProgressSpring.isSettled

    private var currentCard: PillCard? = null
    private var currentCardKey: String? = null
    private var currentCardCount = 0
    private var currentActiveIndex = -1
    private var lastAccentSignature: String? = null
    private var currentBrightAccentColor: Int = Color.rgb(168, 212, 255)

    // Cached dot state to skip redundant layout passes
    private var lastDotsCount = -1
    private var lastDotsActiveIdx = -1

    // Local elastic vertical drag offset (never forwards raw MotionEvents to Keyguard)
    var gestureDragOffsetY: Float = 0f
        private set

    // Ultra-lightweight pre-draw hook: 1:1 PIN Bouncer alpha lock + edge-triggered render sync.
    // ZERO reflection, ZERO requestLayout(), ZERO invalidate(), ZERO visibility flips in OnPreDraw.
    private var preDrawRegistered = false
    private val preDrawListener = ViewTreeObserver.OnPreDrawListener {
        if (!isAttachedToWindow ||
            !callbacks.isPreDrawAlphaWatchNeeded(visibility == View.VISIBLE, isInDirectAlphaLock)
        ) {
            return@OnPreDrawListener true
        }
        val live = callbacks.computeFastLiveAlpha()
        val prevLive = prevPreDrawLiveAlpha
        prevPreDrawLiveAlpha = live

        if (live < PillConstants.AWAKE_STABLE_ALPHA_THRESHOLD) {
            edgeRenderLatched = false
        }

        if ((isShowingState || isMorphVisualActive) && (visibility == View.VISIBLE || isInDirectAlphaLock)) {
            if (live < PillConstants.LIVE_ALPHA_DIRECT_THRESHOLD || isInDirectAlphaLock) {
                syncLiveAlpha(live, fromPreDraw = true)
            }
        }

        val risingEdge = prevLive < PillConstants.AWAKE_STABLE_ALPHA_THRESHOLD &&
            live >= PillConstants.AWAKE_STABLE_ALPHA_THRESHOLD
        val stateMismatch = live >= PillConstants.AWAKE_STABLE_ALPHA_THRESHOLD &&
            callbacks.hasShouldShowMismatch(isShowingState, live)

        if ((risingEdge || stateMismatch) && !edgeRenderLatched) {
            edgeRenderLatched = true
            callbacks.onRequestCoalescedRender()
        }
        true
    }

    // Touch gesture classification state (screen coordinates via rawX/rawY)
    private enum class GestureAxis { NONE, HORIZONTAL, VERTICAL_UP, PLAY_PAUSE, FOCUS_ACTION }

    private var isHandlingTouch = false
    private var downRawX = 0f
    private var downRawY = 0f
    private var downInArtwork = false
    private var immersiveActive = false
    private var downInPlayPause = false
    private var downInFocusAction = false
    private var activeGesture = GestureAxis.NONE
    private var velocityTracker: VelocityTracker? = null
    private val tempRect = Rect()
    private val tempLocation = IntArray(2)

    init {
        id = View.generateViewId()
        setWillNotDraw(false)
        background = null
        elevation = 0f
        translationZ = 0f
        isClickable = true
        isFocusable = false
        clipChildren = false
        clipToPadding = false
        clipToOutline = false
        setLayerType(View.LAYER_TYPE_NONE, null)
        alpha = 0f
        scaleX = 1.0f
        scaleY = 1.0f
        visibility = View.GONE

        outgoingNode.setClipToBounds(false)
        incomingNode.setClipToBounds(false)
        updateWidthBounds()

        // Capsule container with full pill rounding (cornerRadius = height / 2) and native HyperOS blur
        pillCapsule = PillCapsuleContainer(context).apply {
            elevation = 0f
            translationZ = 0f
            isClickable = false
            isFocusable = false
            clipChildren = false
            clipToPadding = false
            clipToOutline = true
            setLayerType(View.LAYER_TYPE_NONE, null)
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    val maxR = minOf(view.width, view.height) * 0.5f
                    val r = if (morphCornerOverridePx >= 0f) {
                        morphCornerOverridePx.coerceIn(0f, maxR)
                    } else {
                        view.height * 0.5f
                    }
                    outline.setRoundRect(0, 0, view.width, view.height, r)
                }
            }
        }
        material = HyperGlassMaterial(pillCapsule, glassBorderStrokePx)
        material.configure(activeConfig)
        glassBg = material.drawable
        updatePillVisualBounds()

        contentRoot = FrameLayout(context).apply {
            isClickable = false
            isFocusable = false
            clipChildren = false
            clipToPadding = false
            setLayerType(View.LAYER_TYPE_NONE, null)
        }
        slotA = CardSlot(context)
        slotB = CardSlot(context)
        updateTextContrast()
        slotA.visibility = View.VISIBLE
        slotB.visibility = View.GONE
        activeSlot = slotA
        inactiveSlot = slotB

        contentRoot.addView(slotA, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        contentRoot.addView(slotB, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        pillCapsule.addView(contentRoot, LayoutParams(minPillWidthPx, capsuleHeightPx, Gravity.CENTER))
        addView(pillCapsule, LayoutParams(minPillWidthPx, capsuleHeightPx, Gravity.TOP or Gravity.CENTER_HORIZONTAL))

        // External page indicator dots (3dp height, 5dp below capsule, auto-fades after 1.8s)
        dotsContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            isClickable = false
            isFocusable = false
            alpha = 0f
            visibility = View.GONE
        }
        for (i in 0 until MAX_DOTS) {
            val activeBg = CapsuleChipBackgroundDrawable(Color.argb(230, 255, 255, 255))
            val inactiveBg = CapsuleChipBackgroundDrawable(Color.argb(105, 255, 255, 255))
            activeDotDrawables.add(activeBg)
            inactiveDotDrawables.add(inactiveBg)
            val dot = View(context).apply {
                isClickable = false
                background = inactiveBg
                visibility = View.GONE
            }
            dotViews.add(dot)
            dotsContainer.addView(
                dot,
                LinearLayout.LayoutParams(dotHeightPx, dotHeightPx).apply {
                    if (i > 0) marginStart = dotGapPx
                }
            )
        }
        addView(
            dotsContainer,
            LayoutParams(LayoutParams.WRAP_CONTENT, dotHeightPx, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = capsuleHeightPx + dotsGapPx
            }
        )

        addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            if ((right - left) > 0 && (bottom - top) > 0) {
                callbacks.onLayoutReadyForClamp()
            }
        }
    }

    private fun hasAnyActiveSpring(): Boolean {
        return !pressScaleSpring.isSettled ||
            !shellDragXSpring.isSettled ||
            !dragOffsetSpring.isSettled ||
            !widthSpring.isSettled ||
            !outgoingProgressSpring.isSettled ||
            !transitionProgressSpring.isSettled ||
            !aodProgressSpring.isSettled ||
            !aodScaleSpring.isSettled ||
            !transYSpring.isSettled ||
            !morphScaleXSpring.isSettled ||
            !morphScaleYSpring.isSettled ||
            !shellAlphaSpring.isSettled ||
            !shellContentBlurSpring.isSettled ||
            !verticalDragSpring.isSettled ||
            isRenderNodeTransitionActive ||
            slotA.hasActiveSpring() ||
            slotB.hasActiveSpring()
    }

    private fun ensureSpringLoopRunning() {
        if (isSpringLoopScheduled || !isAttachedToWindow || visibility != View.VISIBLE) return
        if (!hasAnyActiveSpring()) return
        isSpringLoopScheduled = true
        lastSpringFrameNs = 0L
        postOnAnimation(springFrameRunnable)
    }

    private fun stopSpringLoop() {
        removeCallbacks(springFrameRunnable)
        isSpringLoopScheduled = false
        lastSpringFrameNs = 0L
    }

    private fun stepAllSprings(dtSeconds: Float): Boolean {
        var anyActive = false

        // 1. Tactile press feedback (0.92f <-> 1.0f via View scaleX/scaleY on pillCapsule)
        if (!pressScaleSpring.isSettled) {
            val running = pressScaleSpring.step(dtSeconds)
            if (!isMorphVisualActive) {
                applyPressScale(pressScaleSpring.value)
            }
            if (running) anyActive = true
        }

        // 2. Shell rubber-band horizontal offset
        if (!shellDragXSpring.isSettled) {
            val running = shellDragXSpring.step(dtSeconds)
            applyHorizontalDragPositions()
            if (running) anyActive = true
        }

        // 3. Dynamic capsule width morphing (paused while PillStackMorphController owns shell bounds)
        if (!isMorphVisualActive && !widthSpring.isSettled) {
            val running = widthSpring.step(dtSeconds)
            val clampedW = widthSpring.value.roundToInt().coerceIn(widthMinBoundPx, widthMaxBoundPx)
            if (clampedW != currentCapsuleWidthPx) {
                currentCapsuleWidthPx = clampedW
                layoutCapsuleLocally()
            }
            if (running) anyActive = true
        }

        // 4. Dedicated RenderNode Blur-Slide transition vs live inner-slot drag
        if (isRenderNodeTransitionActive) {
            val outRunning = outgoingProgressSpring.step(dtSeconds)
            val inRunning = transitionProgressSpring.step(dtSeconds)
            applyRenderNodeTransitionState()
            val outStillActive = outgoingNodeVisible && outRunning
            if (!outStillActive && !inRunning) {
                finishRenderNodeTransition()
            } else {
                anyActive = true
            }
        } else {
            if (!dragOffsetSpring.isSettled) {
                val running = dragOffsetSpring.step(dtSeconds)
                contentRoot.translationX = dragOffsetSpring.value
                if (running) anyActive = true
            }
            if (slotA.stepSprings(dtSeconds)) anyActive = true
            if (slotB.stepSprings(dtSeconds)) anyActive = true
        }

        // 5. Collapse / Expand shell morph translationY, scaleX, scaleY (paused while PillStackMorphController owns view)
        if (!isMorphVisualActive) {
            if (!transYSpring.isSettled) {
                val running = transYSpring.step(dtSeconds)
                translationY = transYSpring.value
                if (running) anyActive = true
            }
            if (!morphScaleXSpring.isSettled) {
                val running = morphScaleXSpring.step(dtSeconds)
                scaleX = morphScaleXSpring.value
                if (running) anyActive = true
            }
            if (!morphScaleYSpring.isSettled) {
                val running = morphScaleYSpring.step(dtSeconds)
                scaleY = morphScaleYSpring.value
                if (running) anyActive = true
            }

            // 6. Shell alpha morph
            if (!shellAlphaSpring.isSettled) {
                val running = shellAlphaSpring.step(dtSeconds)
                applyShellMorphAlpha(shellAlphaSpring.value)
                if (!running) {
                    if (!isShowingState && shellAlphaSpring.value <= 0.02f) {
                        finalizeHiddenAfterMorph()
                    } else if (isShowingState && shellAlphaSpring.value >= 0.98f) {
                        currentShellProgress = 1.0f
                        applyEffectiveViewAlpha()
                        activeSlot.setContentRevealAlpha(1.0f)
                        if (!isInDirectAlphaLock && !isInAodAppearance) {
                            updateChronometerRunningState()
                            updateEqualizerRunningState()
                        }
                    }
                } else {
                    anyActive = true
                }
            }
        }

        // 7. Inner-slot-only collapse/expand blur
        if (!shellContentBlurSpring.isSettled) {
            val running = shellContentBlurSpring.step(dtSeconds)
            val radius = shellContentBlurSpring.value.coerceIn(0f, MAX_SHELL_MORPH_BLUR_PX)
            if (!running) {
                if (radius < MIN_NODE_BLUR_PX || isShowingState) {
                    applyShellMorphBlurToSlots(0f)
                } else {
                    slotA.clearBlurImmediately()
                    slotB.clearBlurImmediately()
                }
            } else {
                applyShellMorphBlurToSlots(radius)
                anyActive = true
            }
        }

        // 8. Full AOD <-> lockscreen transition
        if (!aodProgressSpring.isSettled || !aodScaleSpring.isSettled) {
            val progressRunning = aodProgressSpring.step(dtSeconds)
            val scaleRunning = aodScaleSpring.step(dtSeconds)
            applyAodVisuals()
            if (progressRunning || scaleRunning) anyActive = true
        }

        // 9. Vertical elastic drag return
        if (!verticalDragSpring.isSettled) {
            val running = verticalDragSpring.step(dtSeconds)
            setGestureDragOffset(verticalDragSpring.value)
            if (running) anyActive = true
        }

        return anyActive
    }

    private fun applyPressScale(scale: Float) {
        val capW = if (pillCapsule.width > 0) pillCapsule.width else currentCapsuleWidthPx
        val capH = if (pillCapsule.height > 0) pillCapsule.height else capsuleHeightPx
        pillCapsule.pivotX = capW * 0.5f
        pillCapsule.pivotY = capH * 0.5f
        pillCapsule.scaleX = scale * aodScaleSpring.value
        pillCapsule.scaleY = scale * aodScaleSpring.value
    }

    private fun resetPressScaleImmediate() {
        pressScaleSpring.snapTo(1.0f)
        applyPressScale(1.0f)
    }

    private fun computeMinPillWidthPx(config: HyperPillConfig): Int {
        return minOf(computeMinWidthPx(config, density), (placement.screenWidthPx * 0.48f).toInt(), placement.maxPillWidthPx)
    }

    private fun computeMaxPillWidthPx(config: HyperPillConfig, minW: Int): Int {
        return maxOf(
            minW,
            minOf(dp(config.pillMaxWidthDp.toFloat()).roundToInt(), placement.maxPillWidthPx)
        )
    }

    private fun computeWidthMinBoundPx(minW: Int): Int {
        return (minW * APPEAR_WIDTH_MIN_RATIO).roundToInt().coerceAtLeast(1)
    }

    private fun computeWidthMaxBoundPx(maxW: Int): Int {
        return minOf(
            placement.maxPillWidthPx,
            (maxW * WIDTH_OVERSHOOT_ALLOWANCE_RATIO).roundToInt()
        ).coerceAtLeast(maxW)
    }

    private fun computeOuterContainerWidthPx(maxW: Int): Int {
        return minOf(
            placement.maxPillWidthPx,
            (maxW * OUTER_CONTAINER_HEADROOM_RATIO).roundToInt()
        ).coerceAtLeast(maxW)
    }

    private fun updateWidthBounds() {
        widthMinBoundPx = computeWidthMinBoundPx(minPillWidthPx)
        widthMaxBoundPx = computeWidthMaxBoundPx(maxPillWidthPx)
        outerContainerWidthPx = computeOuterContainerWidthPx(maxPillWidthPx)
        widthSpring.minValue = widthMinBoundPx.toFloat()
        widthSpring.maxValue = widthMaxBoundPx.toFloat()
    }

    private fun applyQuantizedBlur(node: RenderNode, rawBlurPx: Float, lastStep: Int): Int {
        if (isAodFxSuspended || rawBlurPx < MIN_NODE_BLUR_PX) {
            if (lastStep != 0) {
                node.setRenderEffect(null)
            }
            return 0
        }
        val step = rawBlurPx.roundToInt().coerceIn(1, MAX_NODE_BLUR_PX_INT)
        if (step != lastStep) {
            val effect = cachedBlurEffects[step]
                ?: RenderEffect.createBlurEffect(step.toFloat(), step.toFloat(), Shader.TileMode.CLAMP).also {
                    cachedBlurEffects[step] = it
                }
            node.setRenderEffect(effect)
        }
        return step
    }

    private fun applyQuantizedViewBlur(view: View, rawBlurPx: Float, lastStep: Int): Int {
        if (isAodFxSuspended || rawBlurPx < MIN_NODE_BLUR_PX) {
            if (lastStep != 0) {
                view.setRenderEffect(null)
            }
            return 0
        }
        val step = rawBlurPx.roundToInt().coerceIn(1, MAX_NODE_BLUR_PX_INT)
        if (step != lastStep) {
            val effect = cachedBlurEffects[step]
                ?: RenderEffect.createBlurEffect(step.toFloat(), step.toFloat(), Shader.TileMode.CLAMP).also {
                    cachedBlurEffects[step] = it
                }
            view.setRenderEffect(effect)
        }
        return step
    }

    /**
     * Updates native MIUI background blur on attach/detach, user config changes, and once per
     * AOD direction ([isAodBlurReleased]). The radius is never animated.
     */
    private fun applyBackgroundBlurState() {
        material.sync(isAttachedToWindow && isShown && windowVisibility == VISIBLE, isAodBlurReleased)
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        material.sync(isVisible && isAttachedToWindow, isAodBlurReleased)
    }

    private fun setLightForeground(light: Boolean) {
        // NotificationNumStateView.isColorLight refers to its foreground (white vs black).
        if (lightForeground == light) return
        lightForeground = light
        glassBg.setWallpaperLight(light)
        updateTextContrast()
    }

    private fun updateTextContrast() {
        val shadow = !lightForeground && activeConfig.useHyperGlass
        slotA.setTextShadow(shadow)
        slotB.setTextShadow(shadow)
    }

    /**
     * Pauses auxiliary CPU/GPU animators (MiniEqualizerDrawable, Edge Sheen, marquee) while asleep
     * without ever toggling setMiBackgroundBlurMode during sleep/wake transitions.
     */
    fun setTransitionPerformanceSuspended(suspended: Boolean) {
        if (isTransitionPerformanceSuspended == suspended) return
        isTransitionPerformanceSuspended = suspended
        if (suspended) {
            stopAllEqualizersImmediately()
            glassBg.stopSpecularSheen()
            activeSlot.setMarqueeSelected(false)
            inactiveSlot.setMarqueeSelected(false)
        } else {
            updateActiveMediaAndChrono(currentCard, isShowingState)
        }
    }

    fun applyConfig(config: HyperPillConfig) {
        val sanitized = config.sanitized()
        if (sanitized == activeConfig) return
        activeConfig = sanitized
        applyActiveConfig()
    }

    /** Takes over new screen geometry; the sizes only change when the width limit does. */
    fun applyPlacement(next: PillPlacementResult) {
        if (next == placement) return
        val resized = next.maxPillWidthPx != placement.maxPillWidthPx || next.screenWidthPx != placement.screenWidthPx
        placement = next
        if (resized) applyActiveConfig()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        material.configure(activeConfig)
        applyBackgroundBlurState()
        callbacks.onDisplayConfigurationChanged()
    }

    private fun applyActiveConfig() {
        val sanitized = activeConfig
        capsuleHeightPx = computeCapsuleHeightPx(sanitized, density)
        minPillWidthPx = computeMinPillWidthPx(sanitized)
        maxPillWidthPx = computeMaxPillWidthPx(sanitized, minPillWidthPx)
        updateWidthBounds()
        totalHeightPx = capsuleHeightPx + dotsGapPx + dotHeightPx
        aodTargetAlpha = sanitized.aodTargetAlpha

        pivotY = capsuleHeightPx * 0.5f

        (pillCapsule.layoutParams as? LayoutParams)?.let { lp ->
            lp.height = capsuleHeightPx
            lp.width = currentCapsuleWidthPx.coerceIn(widthMinBoundPx, widthMaxBoundPx)
            pillCapsule.layoutParams = lp
        }
        (contentRoot.layoutParams as? LayoutParams)?.let { lp ->
            lp.height = capsuleHeightPx
            contentRoot.layoutParams = lp
        }
        (dotsContainer.layoutParams as? LayoutParams)?.let { lp ->
            lp.topMargin = capsuleHeightPx + dotsGapPx
            dotsContainer.layoutParams = lp
        }

        slotA.updateMaxWidthConstraints()
        slotB.updateMaxWidthConstraints()

        material.configure(sanitized)
        applyBackgroundBlurState()
        updateTextContrast()

        if (!sanitized.effectiveMiniEqualizerEnabled) {
            stopAllEqualizersImmediately()
            slotA.setEqualizerVisible(false)
            slotB.setEqualizerVisible(false)
        }
        updateEqualizerRunningState()

        if (isInAodAppearance) applyAodVisuals()

        val activeCard = currentCard
        slotA.recomputeDesiredWidth(if (activeSlot === slotA) activeCard else null)
        slotB.recomputeDesiredWidth(if (activeSlot === slotB) activeCard else null)
        val desiredTarget = if (activeCard != null) activeSlot.desiredWidthPx else minPillWidthPx
        animateCapsuleWidthTo(
            targetWidthPx = desiredTarget,
            animate = isShowingState && !isRestingInAod && width > 0,
            spec = ColorOsSpring.WIDTH_MORPH
        )

        updatePillVisualBounds()
        requestLayout()
        pillCapsule.invalidateOutline()
        callbacks.onLayoutReadyForClamp()
        invalidate()
    }

    override fun setVisibility(visibility: Int) {
        val prev = this.visibility
        super.setVisibility(visibility)
        if (prev != visibility) {
            syncPreDrawRegistration()
            if (visibility != View.VISIBLE) {
                stopSpringLoop()
                settleAodImmediately()
            } else {
                ensureSpringLoopRunning()
            }
        }
    }

    private fun syncPreDrawRegistration() {
        val shouldRegister = isAttachedToWindow && visibility == View.VISIBLE
        if (shouldRegister) {
            if (!preDrawRegistered && viewTreeObserver.isAlive) {
                prevPreDrawLiveAlpha = lastLiveAlpha
                viewTreeObserver.addOnPreDrawListener(preDrawListener)
                preDrawRegistered = true
            }
        } else if (preDrawRegistered) {
            if (viewTreeObserver.isAlive) {
                viewTreeObserver.removeOnPreDrawListener(preDrawListener)
            }
            preDrawRegistered = false
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        applyBackgroundBlurState()
        syncPreDrawRegistration()
        updateChronometerRunningState()
        updateEqualizerRunningState()
        ensureSpringLoopRunning()
    }

    override fun onDetachedFromWindow() {
        if (preDrawRegistered && viewTreeObserver.isAlive) {
            viewTreeObserver.removeOnPreDrawListener(preDrawListener)
        }
        preDrawRegistered = false
        recycleVelocityTracker()
        material.sync(false)
        stopAllChronometersImmediately()
        stopAllEqualizersImmediately()
        glassBg.cancelAnimators()
        cancelAnimations()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        pivotX = w * 0.5f
        pivotY = capsuleHeightPx * 0.5f
        updatePillVisualBounds()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val measuredCapW = currentCapsuleWidthPx.coerceIn(widthMinBoundPx, widthMaxBoundPx)
        pillCapsule.measure(
            MeasureSpec.makeMeasureSpec(measuredCapW, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(capsuleHeightPx, MeasureSpec.EXACTLY)
        )
        dotsContainer.measure(
            MeasureSpec.makeMeasureSpec(maxPillWidthPx, MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec(dotHeightPx, MeasureSpec.EXACTLY)
        )
        setMeasuredDimension(outerContainerWidthPx, maxOf(totalHeightPx, dp(52f).roundToInt()))
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        layoutCapsuleLocally()
        layoutDotsLocally()
    }

    override fun scheduleMorphFrame(runnable: Runnable) = postOnAnimation(runnable)

    override fun cancelMorphFrame(runnable: Runnable) {
        removeCallbacks(runnable)
    }

    override fun readRestingPillScreenBounds(outBounds: MorphBounds): Boolean {
        if (!isAttachedToWindow || !hasRestingY || width <= 0 || height <= 0) return false
        getLocationOnScreen(tempLocation)
        val restingTop = (tempLocation[1] - translationY) + restingTranslationY
        val restingBottom = (restingTop + capsuleHeightPx).coerceAtMost(placement.maxBottomPx)
        val actualTop = restingBottom - capsuleHeightPx
        // A pill resting in the upper part of the screen means the layout is not ready yet.
        if (actualTop <= placement.screenHeightPx * MIN_RESTING_TOP_FRACTION) {
            return false
        }
        val pillW = targetMorphPillWidthPx.toFloat().coerceAtLeast(1f)
        val left = tempLocation[0] + (width - pillW) * 0.5f
        outBounds.set(left, actualTop, left + pillW, restingBottom)
        return true
    }

    /** Keep the real MiBlur surface and its content attached throughout the flight. */
    private fun beginCapsuleMorph() {
        isMorphVisualActive = true
        lastMorphContentAlpha = 1f
        pendingCollapseMorph = false
        finishRenderNodeTransition()
        cancelMorphAndDragAnimations()
        cancelCarouselAnimations()
        resetPressScaleImmediate()
        hideDotsImmediately()
        scaleX = 1f
        scaleY = 1f
        if (hasRestingY) {
            translationY = restingTranslationY
            transYSpring.snapTo(restingTranslationY)
        }
        activeSlot.clearBlurImmediately()
        activeSlot.alpha = 1f
        refreshLiveChronometersNow()
        currentCapsuleWidthPx = targetMorphPillWidthPx
        targetCapsuleWidthPx = currentCapsuleWidthPx
        widthSpring.snapTo(currentCapsuleWidthPx.toFloat())
        layoutCapsuleLocally()

        // The window's clipChildren also clips the small host's RenderNode. Borrow those
        // flags only during the flight, including the fallback keyguard parent.
        val owner = parent as? ViewGroup
        if (owner != null && (owner.clipChildren || owner.clipToPadding)) {
            clipOwner = owner
            parentClippedChildren = owner.clipChildren
            parentClippedPadding = owner.clipToPadding
            if (parentClippedChildren) owner.clipChildren = false
            if (parentClippedPadding) owner.clipToPadding = false
        }
        applyBackgroundBlurState()
        visibility = View.VISIBLE
        updateChronometerRunningState()
    }

    override fun applyCapsuleMorph(
        offsetX: Float,
        offsetY: Float,
        widthPx: Float,
        heightPx: Float,
        cornerRadiusPx: Float,
        shellAlpha: Float,
        contentAlpha: Float
    ) {
        if (!isMorphVisualActive) beginCapsuleMorph()
        val epsilon = PillStackMorphController.PROPERTY_EPSILON
        val sx = widthPx / currentCapsuleWidthPx
        val sy = heightPx / capsuleHeightPx
        applyMorphHostAlpha()
        if (abs(pillCapsule.translationX - offsetX) > epsilon) pillCapsule.translationX = offsetX
        if (abs(pillCapsule.translationY - offsetY) > epsilon) pillCapsule.translationY = offsetY
        morphScaleX = sx
        morphScaleY = sy
        applyMorphCapsuleScale()
        if (abs(pillCapsule.alpha - shellAlpha) > epsilon) pillCapsule.alpha = shellAlpha
        // Counter-scale the live text and action buttons about their common center.
        if (abs(contentRoot.scaleX - 1f / sx) > epsilon) contentRoot.scaleX = 1f / sx
        if (abs(contentRoot.scaleY - 1f / sy) > epsilon) contentRoot.scaleY = 1f / sy
        if (abs(contentRoot.alpha - contentAlpha) > epsilon) contentRoot.alpha = contentAlpha
        syncEarBadgeWithMorph(contentAlpha)
        val localCorner = cornerRadiusPx / maxOf(sx, sy)
        if (abs(morphCornerOverridePx - localCorner) > epsilon) {
            morphCornerOverridePx = localCorner
            glassBg.setCornerRadiusOverride(localCorner)
            pillCapsule.invalidateOutline()
        }
        updatePillVisualBounds()
    }

    /** The badge splits off as the capsule's content appears and merges back as it goes away. */
    private fun syncEarBadgeWithMorph(contentAlpha: Float) {
        val last = lastMorphContentAlpha
        if (contentAlpha <= 0f) {
            if (last > 0f || !activeSlot.isEarMerged) activeSlot.snapEarToMerged()
        } else if (abs(contentAlpha - last) <= PillStackMorphController.PROPERTY_EPSILON) {
            return
        } else {
            activeSlot.setEarMerged(merged = contentAlpha < last)
        }
        lastMorphContentAlpha = contentAlpha
    }

    /** The host's own alpha during a morph; the shell progress it normally follows is paused. */
    private fun applyMorphHostAlpha() {
        val hostAlpha = currentAodAlphaMultiplier * (if (isInDirectAlphaLock) lastLiveAlpha else 1f)
        if (abs(alpha - hostAlpha) > PillStackMorphController.PROPERTY_EPSILON) alpha = hostAlpha
    }

    private fun applyMorphCapsuleScale() {
        val epsilon = PillStackMorphController.PROPERTY_EPSILON
        val sx = morphScaleX * aodScaleSpring.value
        val sy = morphScaleY * aodScaleSpring.value
        if (abs(pillCapsule.scaleX - sx) > epsilon) pillCapsule.scaleX = sx
        if (abs(pillCapsule.scaleY - sy) > epsilon) pillCapsule.scaleY = sy
    }

    private fun resetCapsuleMorph() {
        clipOwner?.let { owner ->
            if (parentClippedChildren) owner.clipChildren = true
            if (parentClippedPadding) owner.clipToPadding = true
        }
        clipOwner = null
        isMorphVisualActive = false
        morphCornerOverridePx = -1f
        glassBg.setCornerRadiusOverride(-1f)
        pillCapsule.translationX = 0f
        pillCapsule.translationY = 0f
        pillCapsule.alpha = 1f
        contentRoot.translationX = 0f
        contentRoot.scaleX = 1f
        contentRoot.scaleY = 1f
        contentRoot.alpha = 1f
        resetPressScaleImmediate()
        pillCapsule.invalidateOutline()
        pillCapsule.updateInnerClipPath(currentCapsuleWidthPx, capsuleHeightPx)
        updatePillVisualBounds()
    }

    override fun clearMorphVisualState(settledVisible: Boolean) {
        isMorphCardFrozen = false
        if (!isMorphVisualActive) {
            if (!settledVisible && visibility == View.INVISIBLE) finalizeHiddenAfterMorph()
            return
        }
        resetCapsuleMorph()
        isShowingState = settledVisible
        if (settledVisible) {
            visibility = View.VISIBLE
            currentShellProgress = 1f
            shellAlphaSpring.snapTo(1f)
            applyEffectiveViewAlpha()
            activeSlot.setEarMerged(merged = false)
            updateActiveMediaAndChrono(currentCard, true)
            if (currentCardCount >= 2 && !isInAodAppearance) revealDotsTemporarily()
        } else {
            finalizeHiddenAfterMorph()
        }
    }

    private fun updatePillVisualBounds() {
        val outerW = if (width > 0) width else outerContainerWidthPx
        val curW = currentCapsuleWidthPx.coerceIn(widthMinBoundPx, widthMaxBoundPx)
        val capLeft = ((outerW - curW) / 2).toFloat()
        val dx = if (isMorphVisualActive) pillCapsule.translationX else shellDragXSpring.value
        val extraX = if (isMorphVisualActive) curW * (pillCapsule.scaleX - 1f) * 0.5f else 0f
        val extraY = if (isMorphVisualActive) capsuleHeightPx * (pillCapsule.scaleY - 1f) * 0.5f else 0f
        pillVisualLeft = capLeft + dx - extraX
        pillVisualRight = capLeft + dx + curW + extraX
        pillVisualTop = pillCapsule.translationY - extraY
        pillVisualBottom = capsuleHeightPx + pillCapsule.translationY + extraY
    }

    private fun layoutCapsuleLocally() {
        val outerW = if (width > 0) width else outerContainerWidthPx
        val curW = currentCapsuleWidthPx.coerceIn(widthMinBoundPx, widthMaxBoundPx)
        val capLeft = (outerW - curW) / 2
        val capRight = capLeft + curW
        val boundsChanged = pillCapsule.left != capLeft ||
            pillCapsule.right != capRight ||
            pillCapsule.top != 0 ||
            pillCapsule.bottom != capsuleHeightPx
        if (boundsChanged) {
            pillCapsule.layout(capLeft, 0, capRight, capsuleHeightPx)
            pillCapsule.updateInnerClipPath(curW, capsuleHeightPx)
            pillCapsule.invalidateOutline()
            pillCapsule.invalidate()
        }
        pillCapsule.pivotX = curW * 0.5f
        pillCapsule.pivotY = capsuleHeightPx * 0.5f
        updatePillVisualBounds()
        centerSlotsInCapsule(curW)
    }

    private fun layoutContentRootAndActiveSlot(slotW: Int, capsuleW: Int, forceLayout: Boolean = false) {
        val clampedW = slotW.coerceIn(minPillWidthPx, maxPillWidthPx)
        val rootLeft = (capsuleW - clampedW) / 2
        if (forceLayout ||
            contentRoot.isLayoutRequested ||
            contentRoot.width != clampedW ||
            contentRoot.height != capsuleHeightPx ||
            contentRoot.left != rootLeft ||
            contentRoot.top != 0
        ) {
            contentRoot.measure(
                MeasureSpec.makeMeasureSpec(clampedW, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(capsuleHeightPx, MeasureSpec.EXACTLY)
            )
            contentRoot.layout(rootLeft, 0, rootLeft + clampedW, capsuleHeightPx)
        }
        if (forceLayout ||
            activeSlot.isLayoutRequested ||
            activeSlot.width != clampedW ||
            activeSlot.height != capsuleHeightPx ||
            activeSlot.left != 0 ||
            activeSlot.top != 0
        ) {
            activeSlot.measure(
                MeasureSpec.makeMeasureSpec(clampedW, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(capsuleHeightPx, MeasureSpec.EXACTLY)
            )
            activeSlot.layout(0, 0, clampedW, capsuleHeightPx)
        }
    }

    private fun centerSlotsInCapsule(capsuleW: Int) {
        positionSlotCentered(activeSlot, capsuleW)
        if (inactiveSlot.visibility == View.VISIBLE) {
            val inW = inactiveSlot.desiredWidthPx.coerceIn(minPillWidthPx, maxPillWidthPx)
            inactiveSlot.measure(
                MeasureSpec.makeMeasureSpec(inW, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(capsuleHeightPx, MeasureSpec.EXACTLY)
            )
            inactiveSlot.layout(0, 0, inW, capsuleHeightPx)
        }
    }

    private fun positionSlotCentered(slot: CardSlot, capsuleW: Int, forceLayout: Boolean = false) {
        val slotW = slot.desiredWidthPx.coerceIn(minPillWidthPx, maxPillWidthPx)
        if (slot === activeSlot) {
            layoutContentRootAndActiveSlot(slotW, capsuleW, forceLayout)
        } else if (forceLayout ||
            slot.isLayoutRequested ||
            slot.width != slotW ||
            slot.height != capsuleHeightPx ||
            slot.left != 0 ||
            slot.top != 0
        ) {
            slot.measure(
                MeasureSpec.makeMeasureSpec(slotW, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(capsuleHeightPx, MeasureSpec.EXACTLY)
            )
            slot.layout(0, 0, slotW, capsuleHeightPx)
        }
    }

    private fun layoutDotsLocally() {
        val outerW = if (width > 0) width else outerContainerWidthPx
        dotsContainer.measure(
            MeasureSpec.makeMeasureSpec(maxPillWidthPx, MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec(dotHeightPx, MeasureSpec.EXACTLY)
        )
        val dw = dotsContainer.measuredWidth
        val dLeft = (outerW - dw) / 2
        val dTop = capsuleHeightPx + dotsGapPx
        dotsContainer.layout(dLeft, dTop, dLeft + dw, dTop + dotHeightPx)
    }

    private fun animateCapsuleWidthTo(
        targetWidthPx: Int,
        animate: Boolean,
        spec: SpringSpec = ColorOsSpring.WIDTH_MORPH
    ) {
        val clampedTarget = targetWidthPx.coerceIn(minPillWidthPx, maxPillWidthPx)
        targetCapsuleWidthPx = clampedTarget

        if (!animate || isRestingInAod || width <= 0) {
            widthSpring.snapTo(clampedTarget.toFloat())
            currentCapsuleWidthPx = clampedTarget
            layoutCapsuleLocally()
            return
        }

        if (abs(currentCapsuleWidthPx - clampedTarget) <= 1 && widthSpring.isSettled) {
            currentCapsuleWidthPx = clampedTarget
            widthSpring.snapTo(clampedTarget.toFloat())
            layoutCapsuleLocally()
            return
        }

        widthSpring.setTarget(clampedTarget.toFloat(), if (isInAodAppearance) ColorOsSpring.AOD_SCALE_SLEEP else spec)
        ensureSpringLoopRunning()
    }

    /**
     * Decouples resting anchor clamping from Spatial Morph translationY animations.
     * Always enforces [minAllowedY]..[maxAllowedY] on transYSpring so spring overshoot can never
     * enter the fingerprint sensor, whichever side of it the pill is on.
     */
    fun updateRestingTranslationY(restingY: Float, maxAllowedY: Float, minAllowedY: Float) {
        maxAllowedTranslationY = maxAllowedY
        minAllowedTranslationY = minAllowedY
        val clampedResting = minOf(restingY, maxAllowedY)
        val prevResting = restingTranslationY
        val hadResting = hasRestingY
        hasRestingY = true
        transYSpring.minValue = minAllowedY
        transYSpring.maxValue = maxAllowedY

        if (!hadResting || abs(clampedResting - prevResting) >= 2f) {
            restingTranslationY = clampedResting
        }
        val effectiveResting = restingTranslationY

        if (pendingCollapseMorph && isShowingState && lastLiveAlpha >= PillConstants.LIVE_ALPHA_DIRECT_THRESHOLD) {
            pendingCollapseMorph = false
            if (!isMorphVisualActive) {
                startCollapseMorph()
            }
            return
        }

        if (isMorphVisualActive) {
            if (!hadResting || abs(translationY - effectiveResting) >= 2f) {
                translationY = effectiveResting
                transYSpring.snapTo(effectiveResting)
            }
            return
        }

        if (!isShowingState && (!transYSpring.isSettled || !shellAlphaSpring.isSettled)) {
            return
        }
        if (!transYSpring.isSettled) {
            if (!hadResting || abs(effectiveResting - prevResting) >= 2f) {
                transYSpring.setTarget(effectiveResting)
                ensureSpringLoopRunning()
            }
        } else if (!hadResting || abs(translationY - effectiveResting) >= 2f) {
            translationY = effectiveResting
            transYSpring.snapTo(effectiveResting)
        }
    }

    fun render(
        shouldShow: Boolean,
        cards: List<PillCard>,
        activeIndex: Int,
        carouselFromRight: Boolean,
        isWallpaperLight: Boolean,
        liveAlpha: Float,
        inAod: Boolean,
        animateAod: Boolean = true,
        hideImmediately: Boolean = false,
        suspendBlurAndFx: Boolean = false
    ) {
        setLightForeground(isWallpaperLight)
        setAodVisualMode(inAod, animate = animateAod)
        setTransitionPerformanceSuspended(suspendBlurAndFx)

        if (isMorphCardFrozen && currentCard != null) {
            updateVisibilityState(shouldShow, liveAlpha, hideImmediately)
            return
        }

        val activeCard = if (activeIndex in cards.indices) cards[activeIndex] else null
        if (!shouldShow && !isShowingState && visibility == View.GONE) {
            currentCardCount = cards.size
            currentActiveIndex = activeIndex
            currentCard = activeCard
            currentCardKey = activeCard?.cardKey
            lastLiveAlpha = liveAlpha.coerceIn(0f, 1f)
            edgeRenderLatched = false
            return
        }
        val prevCardKey = currentCardKey
        val prevCardCount = currentCardCount
        val wasShowing = isShowingState

        currentCardCount = cards.size
        currentActiveIndex = activeIndex
        currentCard = activeCard
        currentCardKey = activeCard?.cardKey

        val cardSwitched = prevCardKey != null &&
            currentCardKey != null &&
            prevCardKey != currentCardKey
        val countChanged = prevCardCount != cards.size

        if (activeCard != null) {
            updateAmbientAccentForCard(
                card = activeCard,
                animate = wasShowing && shouldShow && !isInAodAppearance
            )
            if (!isInAodAppearance &&
                !isMorphVisualActive &&
                cardSwitched &&
                shouldShow &&
                wasShowing &&
                liveAlpha >= PillConstants.LIVE_ALPHA_DIRECT_THRESHOLD
            ) {
                performBlurSlideTransition(activeCard, fromRight = carouselFromRight)
            } else if (!cardSwitched && isRenderNodeTransitionActive && !isInAodAppearance && !isMorphVisualActive) {
                activeSlot.isOutgoingSlot = false
                activeSlot.bind(activeCard)
                activeSlot.setEqualizerColor(currentBrightAccentColor)
                positionSlotCentered(activeSlot, currentCapsuleWidthPx, forceLayout = true)
                if (activeSlot.width > 0 && activeSlot.height > 0 && isHardwareAccelerated) {
                    recordContentRootToRenderNode(incomingNode, isIncoming = true)
                    applyRenderNodeTransitionState()
                }
                animateCapsuleWidthTo(activeSlot.desiredWidthPx, animate = true, spec = ColorOsSpring.WIDTH_MORPH)
            } else {
                finishRenderNodeTransition()
                cancelCarouselAnimations()
                activeSlot.isOutgoingSlot = false
                activeSlot.bind(activeCard)
                activeSlot.setEqualizerColor(currentBrightAccentColor)
                if (!(isHandlingTouch && activeGesture == GestureAxis.HORIZONTAL)) {
                    activeSlot.translationX = 0f
                    shellDragXSpring.snapTo(0f)
                    dragOffsetSpring.snapTo(0f)
                    applyHorizontalDragPositions()
                }
                activeSlot.clearBlurImmediately()
                if (!isMorphVisualActive && shellAlphaSpring.isSettled) {
                    activeSlot.setContentRevealAlpha(1f)
                }
                activeSlot.visibility = View.VISIBLE
                inactiveSlot.isOutgoingSlot = false
                inactiveSlot.stopChronometer()
                inactiveSlot.setEqualizerRunning(false)
                inactiveSlot.setMarqueeSelected(false)
                inactiveSlot.clearBlurImmediately()
                inactiveSlot.visibility = View.GONE
                inactiveSlot.translationX = 0f
                inactiveSlot.alpha = 1f
                if (!isMorphVisualActive) {
                    val shouldAnimateWidth = !isRestingInAod &&
                        shouldShow &&
                        wasShowing &&
                        liveAlpha >= PillConstants.LIVE_ALPHA_DIRECT_THRESHOLD
                    animateCapsuleWidthTo(
                        targetWidthPx = activeSlot.desiredWidthPx,
                        animate = shouldAnimateWidth,
                        spec = ColorOsSpring.WIDTH_MORPH
                    )
                } else {
                    targetCapsuleWidthPx = activeSlot.desiredWidthPx.coerceIn(minPillWidthPx, maxPillWidthPx)
                }
            }
            updateDots(cards.size, activeIndex)
        } else {
            updateAmbientAccentForCard(card = null, animate = false)
            finishRenderNodeTransition()
            cancelCarouselAnimations()
            inactiveSlot.setEqualizerRunning(false)
            inactiveSlot.clearBlurImmediately()
            inactiveSlot.visibility = View.GONE
            updateDots(0, -1)
        }

        updateVisibilityState(shouldShow, liveAlpha, hideImmediately)
        if (!callbacks.hasShouldShowMismatch(isShowingState, liveAlpha)) {
            edgeRenderLatched = false
        }

        if (!isInAodAppearance &&
            shouldShow &&
            cards.size >= 2 &&
            liveAlpha >= PillConstants.LIVE_ALPHA_DIRECT_THRESHOLD
        ) {
            if (!wasShowing || cardSwitched || countChanged) {
                revealDotsTemporarily()
            }
        } else if (!shouldShow || cards.size < 2 || isInAodAppearance) {
            hideDotsImmediately()
        }

        updateActiveMediaAndChrono(activeCard, shouldShow)
    }

    /**
     * Moves the pill between the full awake look and the low-power Full AOD look
     * (dimmed, `0.90x`, no blur, marquee/chronometer paused, touch blocked).
     *
     * Reversing midway keeps the current position and velocity. Pass `animate = false` while the
     * panel is dark; a pill that is not on screen always snaps.
     */
    fun setAodVisualMode(inAod: Boolean, animate: Boolean) {
        if (isInAodAppearance == inAod) {
            if (!animate) settleAodImmediately()
            return
        }
        val onScreen = isAttachedToWindow &&
            visibility == View.VISIBLE &&
            (isShowingState || isMorphVisualActive)
        val animateNow = animate && onScreen
        isInAodAppearance = inAod
        isClickable = !inAod
        if (!inAod) lastAodExitAtMs = SystemClock.uptimeMillis()

        aodProgressSpring.setTarget(ColorOsSpring.aodProgressTarget(inAod), ColorOsSpring.AOD_PROGRESS)
        aodScaleSpring.setTarget(ColorOsSpring.aodScaleTarget(inAod), ColorOsSpring.aodScaleSpec(inAod))
        if (animateNow) {
            syncAodBlurAndFx()
            ensureSpringLoopRunning()
        } else {
            settleAodImmediately()
        }

        if (inAod) {
            hideDotsImmediately()
            slotA.snapEarToRest()
            slotB.snapEarToRest()
            finishRenderNodeTransition()
            recycleVelocityTracker()
            glassBg.stopSpecularSheen()
            if (animateNow) {
                pressScaleSpring.setTarget(1f, ColorOsSpring.PRESS_ENTER)
            } else {
                resetPressScaleImmediate()
            }
            shellDragXSpring.snapTo(0f)
            dragOffsetSpring.snapTo(0f)
            verticalDragSpring.snapTo(0f)
            setGestureDragOffset(0f)
            if (!animateNow) {
                widthSpring.snapTo(targetCapsuleWidthPx.toFloat())
                currentCapsuleWidthPx = targetCapsuleWidthPx
                layoutCapsuleLocally()
            }
            applyHorizontalDragPositions()
            slotA.clearBlurImmediately()
            slotB.clearBlurImmediately()
            activeSlot.setMarqueeSelected(false)
            inactiveSlot.setMarqueeSelected(false)
            stopAllChronometersImmediately()
            stopAllEqualizersImmediately()
            activeSlot.setEqualizerVisible(false)
            if (isHandlingTouch) {
                glassBg.setPressedOverlay(false)
                isHandlingTouch = false
                activeGesture = GestureAxis.NONE
                downInPlayPause = false
                downInFocusAction = false
                requestDisallowInterceptAllParents(false)
            }
            invalidate()
        } else {
            refreshLiveChronometersNow()
            updateActiveMediaAndChrono(currentCard, isShowingState)
        }
    }

    /** Ends the AOD transition at its target without animating. */
    private fun settleAodImmediately() {
        val progress = ColorOsSpring.aodProgressTarget(isInAodAppearance)
        val scale = ColorOsSpring.aodScaleTarget(isInAodAppearance)
        if (aodProgressSpring.value == progress && aodProgressSpring.isSettled &&
            aodScaleSpring.value == scale && aodScaleSpring.isSettled
        ) {
            return
        }
        aodProgressSpring.snapTo(progress)
        aodScaleSpring.snapTo(scale)
        applyAodVisuals()
    }

    private fun applyAodVisuals() {
        currentAodAlphaMultiplier = ColorOsSpring.aodTargetOpacity(aodProgressSpring.value, aodTargetAlpha)
        glassBg.setAodProgress(aodProgressSpring.value)
        if (isMorphVisualActive) {
            applyMorphCapsuleScale()
            applyMorphHostAlpha()
        } else {
            applyPressScale(pressScaleSpring.value)
            applyEffectiveViewAlpha()
        }
        syncAodBlurAndFx()
    }

    private fun syncAodBlurAndFx() {
        val progress = aodProgressSpring.value
        val released = ColorOsSpring.isAodBlurReleased(isInAodAppearance, progress, isAodBlurReleased)
        if (released != isAodBlurReleased) {
            isAodBlurReleased = released
            applyBackgroundBlurState()
        }
        val suspended = ColorOsSpring.isAodFxSuspended(isInAodAppearance, progress)
        if (suspended == isAodFxSuspended) return
        isAodFxSuspended = suspended
        if (!suspended) {
            updateActiveMediaAndChrono(currentCard, isShowingState)
            if (isShowingState &&
                visibility == View.VISIBLE &&
                !isMorphVisualActive &&
                !isTransitionPerformanceSuspended
            ) {
                glassBg.triggerSpecularSheen(forceRestart = false)
            }
        }
    }

    private fun applyEffectiveViewAlpha() {
        val baseAlpha = if (isInDirectAlphaLock) {
            if (isShowingState && lastLiveAlpha > PillConstants.ALPHA_VISIBLE_THRESHOLD) {
                lastLiveAlpha
            } else {
                0f
            }
        } else {
            currentShellProgress.coerceIn(0f, 1f)
        }
        val effective = (baseAlpha * currentAodAlphaMultiplier).coerceIn(0f, 1f)
        if (abs(alpha - effective) > 0.004f) {
            alpha = effective
        }
    }

    /** Bind live content and choose its resting width before exposing the capsule. */
    fun prepareCardForHiddenMorph(
        cards: List<PillCard>,
        activeIndex: Int,
        isWallpaperLight: Boolean
    ) {
        setLightForeground(isWallpaperLight)
        setAodVisualMode(inAod = false, animate = false)
        setTransitionPerformanceSuspended(false)

        val activeCard = if (activeIndex in cards.indices) cards[activeIndex] else null
        currentCardCount = cards.size
        currentActiveIndex = activeIndex
        currentCard = activeCard
        currentCardKey = activeCard?.cardKey
        lastLiveAlpha = 1.0f
        edgeRenderLatched = false

        if (activeCard != null) {
            updateAmbientAccentForCard(card = activeCard, animate = false)
            finishRenderNodeTransition()
            cancelCarouselAnimations()
            activeSlot.isOutgoingSlot = false
            activeSlot.bind(activeCard)
            activeSlot.refreshLiveChronometerNow()
            activeSlot.setEqualizerColor(currentBrightAccentColor)
            activeSlot.setEqualizerVisible(
                activeConfig.effectiveMiniEqualizerEnabled &&
                    activeCard is PillCard.Media &&
                    activeCard.snapshot.isPlaying
            )
            activeSlot.translationX = 0f
            activeSlot.clearBlurImmediately()
            activeSlot.setContentRevealAlpha(1f)
            activeSlot.visibility = View.VISIBLE
            inactiveSlot.isOutgoingSlot = false
            inactiveSlot.stopChronometer()
            inactiveSlot.setEqualizerRunning(false)
            inactiveSlot.setMarqueeSelected(false)
            inactiveSlot.clearBlurImmediately()
            inactiveSlot.visibility = View.GONE
            inactiveSlot.translationX = 0f
            inactiveSlot.alpha = 1f
            shellDragXSpring.snapTo(0f)
            dragOffsetSpring.snapTo(0f)
            applyHorizontalDragPositions()
            val targetW = activeSlot.desiredWidthPx.coerceIn(minPillWidthPx, maxPillWidthPx)
            targetCapsuleWidthPx = targetW
            currentCapsuleWidthPx = targetW
            widthSpring.snapTo(targetW.toFloat())
            layoutCapsuleLocally()
            updateDots(cards.size, activeIndex)
            hideDotsImmediately()
        } else {
            updateAmbientAccentForCard(card = null, animate = false)
            finishRenderNodeTransition()
            cancelCarouselAnimations()
            inactiveSlot.setEqualizerRunning(false)
            inactiveSlot.clearBlurImmediately()
            inactiveSlot.visibility = View.GONE
            updateDots(0, -1)
            hideDotsImmediately()
        }

        if (!isMorphVisualActive) {
            isShowingState = false
            pillCapsule.alpha = 0f
            if (visibility == View.GONE) {
                visibility = View.INVISIBLE
            }
        }
    }

    private fun recordContentRootToRenderNode(node: RenderNode, isIncoming: Boolean) {
        val w = contentRoot.width.coerceAtLeast(1)
        val h = contentRoot.height.coerceAtLeast(1)
        contentRoot.setRenderEffect(null)
        contentRoot.alpha = 1f
        contentRoot.translationX = 0f
        contentRoot.scaleX = 1f
        contentRoot.scaleY = 1f
        inactiveSlot.visibility = View.GONE
        activeSlot.visibility = View.VISIBLE
        activeSlot.clearBlurImmediately()
        node.setRenderEffect(null)
        node.alpha = 1f
        node.translationX = 0f
        node.translationY = 0f
        node.scaleX = 1f
        node.scaleY = 1f
        node.pivotX = w * 0.5f
        node.pivotY = h * 0.5f
        node.setPosition(0, 0, w, h)
        val canvas = node.beginRecording(w, h)
        try {
            contentRoot.draw(canvas)
        } finally {
            node.endRecording()
        }
        if (isIncoming) {
            incomingRecordedWidthPx = w
            incomingNodeH = h
        } else {
            outgoingRecordedWidthPx = w
            outgoingNodeH = h
        }
    }

    /** Capture each slot in isolation. A previous display list must never survive a rebind. */
    private fun performBlurSlideTransition(incomingCard: PillCard, fromRight: Boolean) {
        if (isRenderNodeTransitionActive || outgoingNode.hasDisplayList() || incomingNode.hasDisplayList()) {
            finishRenderNodeTransition()
        }
        val swipeVel = pendingSwitchVelocityX
        val swipeStartDragX = pendingSwitchStartDragX
        pendingSwitchVelocityX = null
        pendingSwitchStartDragX = 0f

        val outgoing = activeSlot
        val incoming = inactiveSlot

        // Single-axis handoff: clear live horizontal drag offset immediately so Blur-Slide never
        // stacks dragOffsetSpring on top of slideOffsetPx or inherits H_SCROLL overshoot.
        shellDragXSpring.snapTo(0f)
        dragOffsetSpring.snapTo(0f)
        pillCapsule.translationX = 0f
        contentRoot.translationX = 0f
        dotsContainer.translationX = 0f
        updatePillVisualBounds()

        outgoing.stopChronometer()
        outgoing.setEqualizerRunning(false)
        outgoing.setMarqueeSelected(false)
        outgoing.cancelCarouselSprings()
        outgoing.snapEarToRest()
        outgoing.clearBlurImmediately()
        outgoing.visibility = View.VISIBLE
        outgoing.translationX = 0f
        outgoing.translationY = 0f
        outgoing.scaleX = 1f
        outgoing.scaleY = 1f
        outgoing.alpha = 1f

        val canUseRenderNodes = isHardwareAccelerated &&
            !isInAodAppearance &&
            capsuleHeightPx > 0
        if (canUseRenderNodes) {
            inactiveSlot.visibility = View.GONE
            layoutContentRootAndActiveSlot(outgoing.desiredWidthPx, currentCapsuleWidthPx, forceLayout = true)
            if (contentRoot.width > 0 && contentRoot.height > 0) {
                recordContentRootToRenderNode(outgoingNode, isIncoming = false)
            }
        }

        outgoing.visibility = View.GONE
        outgoing.unbindActions()
        incoming.cancelCarouselSprings()
        incoming.clearBlurImmediately()
        incoming.bind(incomingCard)
        incoming.snapEarToRest()
        incoming.refreshLiveChronometerNow()
        incoming.setEqualizerColor(currentBrightAccentColor)
        incoming.setEqualizerVisible(
            activeConfig.effectiveMiniEqualizerEnabled &&
                !isInAodAppearance &&
                incomingCard is PillCard.Media &&
                incomingCard.snapshot.isPlaying
        )
        incoming.visibility = View.VISIBLE
        incoming.translationX = 0f
        incoming.translationY = 0f
        incoming.scaleX = 1f
        incoming.scaleY = 1f
        incoming.alpha = 1f
        val newTargetWidth = incoming.desiredWidthPx

        activeSlot = incoming
        inactiveSlot = outgoing

        animateCapsuleWidthTo(newTargetWidth, animate = true, spec = ColorOsSpring.WIDTH_MORPH)
        layoutContentRootAndActiveSlot(newTargetWidth, currentCapsuleWidthPx, forceLayout = true)

        if (!canUseRenderNodes ||
            !outgoingNode.hasDisplayList() ||
            contentRoot.width <= 0 ||
            contentRoot.height <= 0
        ) {
            finishRenderNodeTransition()
            return
        }

        recordContentRootToRenderNode(incomingNode, isIncoming = true)

        transitionFromRight = fromRight
        transitionOutStartX = if (swipeVel != null) {
            clampInitialOutgoingOffsetPx(swipeStartDragX, maxBlurSlideOffsetPx)
        } else {
            0f
        }
        transitionSlideDistPx = maxBlurSlideOffsetPx

        outgoingProgressSpring.snapTo(0f)
        outgoingProgressSpring.setTarget(1f, ColorOsSpring.CONTENT_OLD)

        transitionProgressSpring.snapTo(0f)
        transitionProgressSpring.setTarget(1f, ColorOsSpring.CONTENT_NEW)

        activeSlot.isOutgoingSlot = false
        activeSlot.visibility = View.VISIBLE
        activeSlot.alpha = 1f
        inactiveSlot.isOutgoingSlot = false
        inactiveSlot.visibility = View.GONE

        isRenderNodeTransitionActive = true
        outgoingNodeVisible = true
        incomingNodeVisible = true
        applyRenderNodeTransitionState()
        ensureSpringLoopRunning()
    }

    private fun applyRenderNodeTransitionState() {
        val pOut = outgoingProgressSpring.value.coerceIn(0f, 1f)
        val pIn = transitionProgressSpring.value.coerceIn(0f, 1f)

        // Outgoing: overlap crossfade out (1 -> 0 in p in [0, 0.50]), scale 1.0 -> 0.90, blur 0 -> 12px
        val outAlpha = computeOutgoingAlpha(pOut)
        if (outAlpha <= 0.005f) {
            outgoingNodeVisible = false
            outgoingSlideOffsetPx = 0f
            outgoingNodeScale = 1f
            outgoingBlurStep = applyQuantizedBlur(outgoingNode, 0f, outgoingBlurStep)
            if (outgoingNode.hasDisplayList()) outgoingNode.discardDisplayList()
            outgoingProgressSpring.snapTo(1f)
        } else {
            outgoingNodeVisible = true
            outgoingSlideOffsetPx = computeOutgoingSlideOffsetPx(
                startX = transitionOutStartX,
                fromRight = transitionFromRight,
                p = pOut,
                maxSlidePx = transitionSlideDistPx
            )
            outgoingNodeScale = computeOutgoingScale(pOut)
            outgoingNode.alpha = outAlpha
            outgoingBlurStep = applyQuantizedBlur(outgoingNode, computeOutgoingBlurPx(pOut), outgoingBlurStep)
        }

        // Incoming: overlap crossfade in (0 -> 1 in p in [0.12, 0.70]), scale 1.06 -> 1.0, blur 10 -> 0px
        val inAlpha = computeIncomingAlpha(pIn)
        if (inAlpha <= 0.005f) {
            incomingNodeVisible = false
            incomingSlideOffsetPx = 0f
            incomingNodeScale = 1f
            incomingBlurStep = applyQuantizedBlur(incomingNode, 0f, incomingBlurStep)
        } else {
            incomingNodeVisible = true
            incomingSlideOffsetPx = computeIncomingSlideOffsetPx(
                fromRight = transitionFromRight,
                p = pIn,
                maxSlidePx = transitionSlideDistPx
            )
            incomingNodeScale = computeIncomingScale(pIn)
            incomingNode.alpha = inAlpha
            incomingBlurStep = applyQuantizedBlur(incomingNode, computeIncomingBlurPx(pIn), incomingBlurStep)
        }

        pillCapsule.invalidate()
    }

    private fun finishRenderNodeTransition() {
        val hadActive = isRenderNodeTransitionActive || outgoingBlurStep != 0 || incomingBlurStep != 0
        outgoingNode.setRenderEffect(null)
        incomingNode.setRenderEffect(null)
        outgoingNode.alpha = 1f
        incomingNode.alpha = 1f
        outgoingBlurStep = 0
        incomingBlurStep = 0
        if (outgoingNode.hasDisplayList()) outgoingNode.discardDisplayList()
        if (incomingNode.hasDisplayList()) incomingNode.discardDisplayList()
        outgoingNodeVisible = false
        incomingNodeVisible = false
        outgoingSlideOffsetPx = 0f
        incomingSlideOffsetPx = 0f
        outgoingNodeScale = 1f
        incomingNodeScale = 1f
        outgoingRecordedWidthPx = 0
        incomingRecordedWidthPx = 0
        isRenderNodeTransitionActive = false

        outgoingProgressSpring.snapTo(1f)
        transitionProgressSpring.snapTo(1f)
        shellDragXSpring.snapTo(0f)
        dragOffsetSpring.snapTo(0f)
        pillCapsule.translationX = 0f
        contentRoot.setRenderEffect(null)
        contentRoot.alpha = 1f
        contentRoot.translationX = 0f
        contentRoot.scaleX = 1f
        contentRoot.scaleY = 1f
        dotsContainer.translationX = 0f
        updatePillVisualBounds()

        activeSlot.isOutgoingSlot = false
        activeSlot.clearBlurImmediately()
        activeSlot.visibility = View.VISIBLE
        activeSlot.translationX = 0f
        activeSlot.scaleX = 1f
        activeSlot.scaleY = 1f
        activeSlot.alpha = 1f
        positionSlotCentered(activeSlot, currentCapsuleWidthPx, forceLayout = true)
        inactiveSlot.isOutgoingSlot = false
        inactiveSlot.clearBlurImmediately()
        inactiveSlot.visibility = View.GONE
        inactiveSlot.translationX = 0f
        inactiveSlot.alpha = 1f
        if (hadActive) {
            pillCapsule.invalidate()
        }
    }

    private fun updateAmbientAccentForCard(card: PillCard?, animate: Boolean) {
        val signature = when (card) {
            null, is PillCard.CollapsedNotifications -> "none"
            is PillCard.Media -> {
                val s = card.snapshot
                val art = s.artwork
                "media:${s.packageName}:${art?.generationId ?: 0}:${art?.width ?: 0}x${art?.height ?: 0}"
            }
            is PillCard.FocusItem -> "focus:${card.packageName}:${card.shortLabel}"
            is PillCard.AppNotifGroup -> "app:${card.packageName}:${card.usedSmallIconFallback}"
        }
        if (signature == lastAccentSignature) return
        lastAccentSignature = signature
        val accent = AccentColorExtractor.resolveCardAccentColor(card)
        currentBrightAccentColor = AccentColorExtractor.toBrightEqualizerColor(accent)
        glassBg.setAmbientTintColor(accent, animate = animate && !isInAodAppearance)
        activeSlot.setEqualizerColor(currentBrightAccentColor)
    }

    private fun updateActiveMediaAndChrono(activeCard: PillCard?, shouldShow: Boolean) {
        val visibleNow = shouldShow && !immersiveActive &&
            !isAodFxSuspended &&
            !isTransitionPerformanceSuspended &&
            lastLiveAlpha > PillConstants.ALPHA_VISIBLE_THRESHOLD
        val mediaPlaying = (activeCard as? PillCard.Media)?.snapshot?.isPlaying == true
        activeSlot.setMarqueeSelected(visibleNow && activeCard is PillCard.Media && mediaPlaying)
        inactiveSlot.setMarqueeSelected(false)
        updateChronometerRunningState()
        updateEqualizerRunningState()
    }

    private fun updateEqualizerRunningState() {
        val activeCard = currentCard
        val showEq = activeConfig.effectiveMiniEqualizerEnabled &&
            !isInAodAppearance &&
            activeCard is PillCard.Media &&
            activeCard.snapshot.isPlaying
        activeSlot.setEqualizerColor(currentBrightAccentColor)
        activeSlot.setEqualizerVisible(showEq)
        val shouldRun = isAttachedToWindow && !immersiveActive &&
            isShowingState &&
            !isAodFxSuspended &&
            !isTransitionPerformanceSuspended &&
            visibility == View.VISIBLE &&
            lastLiveAlpha > PillConstants.ALPHA_VISIBLE_THRESHOLD &&
            showEq
        activeSlot.setEqualizerRunning(shouldRun)
        inactiveSlot.setEqualizerRunning(false)
    }

    private fun stopAllEqualizersImmediately() {
        slotA.setEqualizerRunning(false)
        slotB.setEqualizerRunning(false)
    }

    private fun updateDots(totalCount: Int, activeIndex: Int) {
        val cappedCount = totalCount.coerceAtMost(MAX_DOTS)
        val clampedActive = if (cappedCount > 0) activeIndex.coerceIn(0, cappedCount - 1) else -1
        if (lastDotsCount == cappedCount && lastDotsActiveIdx == clampedActive) return
        lastDotsCount = cappedCount
        lastDotsActiveIdx = clampedActive

        if (cappedCount < 2) {
            dotsContainer.visibility = View.GONE
            hideDotsImmediately()
            return
        }
        dotsContainer.visibility = View.VISIBLE
        for (i in 0 until MAX_DOTS) {
            val dot = dotViews[i]
            if (i < cappedCount) {
                val isActive = (i == clampedActive)
                dot.visibility = View.VISIBLE
                dot.background = if (isActive) activeDotDrawables[i] else inactiveDotDrawables[i]
                val lp = dot.layoutParams as LinearLayout.LayoutParams
                val targetW = if (isActive) activeDotWidthPx else dotHeightPx
                if (lp.width != targetW || lp.height != dotHeightPx) {
                    lp.width = targetW
                    lp.height = dotHeightPx
                    dot.layoutParams = lp
                }
            } else {
                dot.visibility = View.GONE
            }
        }
        layoutDotsLocally()
    }

    private fun revealDotsTemporarily() {
        if (isInAodAppearance ||
            currentCardCount < 2 ||
            !isShowingState ||
            lastLiveAlpha < PillConstants.LIVE_ALPHA_DIRECT_THRESHOLD
        ) {
            hideDotsImmediately()
            return
        }
        removeCallbacks(dotsFadeOutRunnable)
        dotsContainer.visibility = View.VISIBLE
        animateDotsAlpha(1f, DOTS_FADE_IN_MS)
        postDelayed(dotsFadeOutRunnable, DOTS_AUTO_HIDE_DELAY_MS)
    }

    private fun animateDotsAlpha(target: Float, durationMs: Long) {
        dotsAlphaAnimator?.cancel()
        dotsAlphaAnimator = null
        val start = dotsContainer.alpha
        if (abs(start - target) < 0.01f) {
            dotsContainer.alpha = target
            return
        }
        dotsAlphaAnimator = ValueAnimator.ofFloat(start, target).apply {
            duration = durationMs
            interpolator = dotsFadeInterpolator
            addUpdateListener { anim ->
                dotsContainer.alpha = anim.animatedValue as Float
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    dotsAlphaAnimator = null
                }
            })
            start()
        }
    }

    private fun hideDotsImmediately() {
        removeCallbacks(dotsFadeOutRunnable)
        dotsAlphaAnimator?.cancel()
        dotsAlphaAnimator = null
        if (dotsContainer.alpha != 0f) {
            dotsContainer.alpha = 0f
        }
    }

    private fun updateChronometerRunningState() {
        val activeCard = currentCard
        val shouldRun = isAttachedToWindow &&
            (isShowingState || isMorphVisualActive) &&
            !isInAodAppearance &&
            visibility == View.VISIBLE &&
            lastLiveAlpha > PillConstants.ALPHA_VISIBLE_THRESHOLD &&
            activeCard is PillCard.FocusItem &&
            activeCard.showChronometer &&
            activeCard.isChronometerRunning
        activeSlot.setChronometerRunning(shouldRun)
        inactiveSlot.stopChronometer()
    }

    private fun stopAllChronometersImmediately() {
        slotA.stopChronometer()
        slotB.stopChronometer()
    }

    fun triggerAutoPromoteSheen() {
        if (isShowingState &&
            visibility == View.VISIBLE &&
            !isAodFxSuspended &&
            !isTransitionPerformanceSuspended &&
            activeConfig.effectiveEdgeSheenEnabled
        ) {
            glassBg.triggerSpecularSheen(forceRestart = true)
        }
    }

    /**
     * Immediately hides the pill in 0ms using View.GONE so it drops completely out of
     * legacy_window_root layout passes and VRI-NotificationShade MIUI blur scans.
     */
    fun hideImmediately() {
        isMorphCardFrozen = false
        if (isMorphVisualActive) resetCapsuleMorph()
        isShowingState = false
        pendingCollapseMorph = false
        isInDirectAlphaLock = false
        lastLiveAlpha = 0f
        currentShellProgress = 0f
        pendingSwitchVelocityX = null
        pendingSwitchStartDragX = 0f
        recycleVelocityTracker()
        stopAllChronometersImmediately()
        stopAllEqualizersImmediately()
        glassBg.stopSpecularSheen()
        activeSlot.setMarqueeSelected(false)
        inactiveSlot.setMarqueeSelected(false)
        hideDotsImmediately()
        finishRenderNodeTransition()
        cancelMorphAndDragAnimations()
        cancelCarouselAnimations()
        stopSpringLoop()
        settleAodImmediately()
        resetPressScaleImmediate()
        shellDragXSpring.snapTo(0f)
        dragOffsetSpring.snapTo(0f)
        applyHorizontalDragPositions()
        slotA.clearBlurImmediately()
        slotB.clearBlurImmediately()
        slotA.setContentRevealAlpha(1.0f)
        slotB.setContentRevealAlpha(1.0f)
        slotA.snapEarToRest()
        slotB.snapEarToRest()
        shellAlphaSpring.snapTo(0f)
        shellContentBlurSpring.snapTo(0f)
        morphScaleXSpring.snapTo(1.0f)
        morphScaleYSpring.snapTo(1.0f)
        if (alpha != 0f) alpha = 0f
        scaleX = 1.0f
        scaleY = 1.0f
        if (hasRestingY) {
            translationY = restingTranslationY
            transYSpring.snapTo(restingTranslationY)
        }
        if (visibility != View.GONE) visibility = View.GONE
    }

    /**
     * Immediately restores pill shell + active slot visibility after waking from AOD when
     * Keyguard restores alpha late or a prior morph spring stalled mid-flight.
     */
    fun forceEnsureVisibleAfterWake(liveAlpha: Float) {
        val targetAlpha = liveAlpha.coerceIn(0f, 1f)
        if (targetAlpha <= PillConstants.ALPHA_VISIBLE_THRESHOLD) return

        isMorphCardFrozen = false
        if (isMorphVisualActive) resetCapsuleMorph()

        pendingSwitchVelocityX = null
        pendingSwitchStartDragX = 0f
        recycleVelocityTracker()
        finishRenderNodeTransition()
        cancelMorphAndDragAnimations()
        cancelCarouselAnimations()
        stopSpringLoop()

        isInAodAppearance = false
        settleAodImmediately()
        resetPressScaleImmediate()
        shellDragXSpring.snapTo(0f)
        dragOffsetSpring.snapTo(0f)
        widthSpring.snapTo(targetCapsuleWidthPx.toFloat())
        currentCapsuleWidthPx = targetCapsuleWidthPx
        isClickable = true

        isShowingState = true
        isInDirectAlphaLock = false
        pendingCollapseMorph = false
        lastLiveAlpha = targetAlpha
        currentShellProgress = targetAlpha

        visibility = View.VISIBLE
        layoutCapsuleLocally()
        applyHorizontalDragPositions()
        applyEffectiveViewAlpha()
        scaleX = 1.0f
        scaleY = 1.0f
        morphScaleXSpring.snapTo(1.0f)
        morphScaleYSpring.snapTo(1.0f)
        shellAlphaSpring.snapTo(targetAlpha)
        shellContentBlurSpring.snapTo(0f)

        activeSlot.isOutgoingSlot = false
        activeSlot.visibility = View.VISIBLE
        activeSlot.alpha = 1.0f
        activeSlot.translationX = 0f
        activeSlot.clearBlurImmediately()
        activeSlot.refreshChronometerBase()

        inactiveSlot.isOutgoingSlot = false
        inactiveSlot.visibility = View.GONE
        inactiveSlot.translationX = 0f
        inactiveSlot.clearBlurImmediately()

        if (hasRestingY) {
            val clamped = minOf(restingTranslationY, maxAllowedTranslationY)
            translationY = clamped
            transYSpring.snapTo(clamped)
        }
        edgeRenderLatched = false
        updateActiveMediaAndChrono(currentCard, true)
        if (!isTransitionPerformanceSuspended) {
            glassBg.triggerSpecularSheen(forceRestart = true)
        }
        invalidate()
    }

    private fun finalizeHiddenAfterMorph() {
        stopSpringLoop()
        slotA.snapEarToRest()
        slotB.snapEarToRest()
        finishRenderNodeTransition()
        if (visibility != View.GONE) visibility = View.GONE
        currentShellProgress = 0f
        alpha = 0f
        scaleX = 1.0f
        scaleY = 1.0f
        resetPressScaleImmediate()
        shellDragXSpring.snapTo(0f)
        dragOffsetSpring.snapTo(0f)
        verticalDragSpring.snapTo(0f)
        gestureDragOffsetY = 0f
        applyHorizontalDragPositions()
        morphScaleXSpring.snapTo(1.0f)
        morphScaleYSpring.snapTo(1.0f)
        shellAlphaSpring.snapTo(0f)
        shellContentBlurSpring.snapTo(0f)
        if (hasRestingY) {
            translationY = restingTranslationY
            transYSpring.snapTo(restingTranslationY)
        }
        activeSlot.setMarqueeSelected(false)
        inactiveSlot.setMarqueeSelected(false)
        slotA.clearBlurImmediately()
        slotB.clearBlurImmediately()
        slotA.setContentRevealAlpha(1.0f)
        slotB.setContentRevealAlpha(1.0f)
        stopAllChronometersImmediately()
        stopAllEqualizersImmediately()
    }

    private fun applyShellMorphAlpha(progress: Float) {
        val v = progress.coerceIn(0f, 1f)
        currentShellProgress = v
        if (isShowingState) {
            // Immediate shell visibility lets the user follow the entire jelly drop trajectory
            val contentReveal = ((v - 0.05f) / 0.95f).coerceIn(0f, 1f)
            applyEffectiveViewAlpha()
            activeSlot.setContentRevealAlpha(contentReveal)
        } else {
            applyEffectiveViewAlpha()
            activeSlot.setContentRevealAlpha(1.0f)
        }
    }

    private fun applyShellMorphBlurToSlots(radiusPx: Float) {
        val clamped = if (isAodFxSuspended || radiusPx < MIN_NODE_BLUR_PX) {
            0f
        } else {
            radiusPx.coerceIn(0f, MAX_SHELL_MORPH_BLUR_PX)
        }
        if (clamped == 0f || slotA.visibility == View.VISIBLE) {
            slotA.morphBlurPx = clamped
            slotA.syncSlotRenderBlur()
        }
        if (clamped == 0f || slotB.visibility == View.VISIBLE) {
            slotB.morphBlurPx = clamped
            slotB.syncSlotRenderBlur()
        }
    }

    private fun updateVisibilityState(show: Boolean, liveAlpha: Float, hideImmediately: Boolean) {
        val prevShowing = isShowingState
        val clampedLive = liveAlpha.coerceIn(0f, 1f)
        lastLiveAlpha = clampedLive

        if (!show && hideImmediately) {
            clearMorphVisualState()
            hideImmediately()
            return
        }

        if (isMorphVisualActive) {
            isShowingState = show
            pendingCollapseMorph = false
            if (clampedLive < PillConstants.LIVE_ALPHA_DIRECT_THRESHOLD) {
                isInDirectAlphaLock = true
            } else {
                isInDirectAlphaLock = false
            }
            return
        }

        if (clampedLive < PillConstants.LIVE_ALPHA_DIRECT_THRESHOLD) {
            isShowingState = show
            pendingCollapseMorph = false
            syncLiveAlpha(clampedLive)
            return
        }

        isInDirectAlphaLock = false

        if (show != prevShowing) {
            isShowingState = show
            if (show) {
                if (hasRestingY) {
                    pendingCollapseMorph = false
                    startCollapseMorph()
                } else {
                    pendingCollapseMorph = true
                    visibility = View.VISIBLE
                    currentShellProgress = 0f
                    applyEffectiveViewAlpha()
                    shellAlphaSpring.snapTo(0f)
                }
            } else {
                pendingCollapseMorph = false
                startExpandMorph()
            }
        } else if (show) {
            syncLiveAlpha(clampedLive)
        } else if (visibility != View.GONE && transYSpring.isSettled && shellAlphaSpring.isSettled) {
            finalizeHiddenAfterMorph()
        }
    }

    /**
     * Interruptible Elastic Jelly Collapse Morph (Cards -> Pill):
     * Drops from restingY - 50dp with squash-and-stretch (1.28x, 0.78y) while capsule width
     * bounces in using ColorOS 17 APPEAR_WIDTH spring and inner content unblurs.
     */
    private fun startCollapseMorph() {
        val targetY = restingTranslationY
        val wasMidFlight = visibility == View.VISIBLE &&
            (currentShellProgress > 0.03f || !transYSpring.isSettled || !shellAlphaSpring.isSettled)

        visibility = View.VISIBLE
        transYSpring.setParams(COLLAPSE_TRANS_Y_STIFFNESS, COLLAPSE_TRANS_Y_DAMPING)
        morphScaleXSpring.setParams(COLLAPSE_SCALE_STIFFNESS, COLLAPSE_SCALE_DAMPING)
        morphScaleYSpring.setParams(COLLAPSE_SCALE_STIFFNESS, COLLAPSE_SCALE_DAMPING)
        shellAlphaSpring.setParams(COLLAPSE_ALPHA_STIFFNESS, COLLAPSE_ALPHA_DAMPING)
        shellContentBlurSpring.setParams(BLUR_SETTLE_STIFFNESS, BLUR_SETTLE_DAMPING)

        if (!wasMidFlight) {
            val startY = (targetY - morphCollapseOffsetYPx).coerceIn(minAllowedTranslationY, maxAllowedTranslationY)
            translationY = startY
            transYSpring.snapTo(startY)
            scaleX = COLLAPSE_START_SCALE_X
            scaleY = COLLAPSE_START_SCALE_Y
            morphScaleXSpring.snapTo(COLLAPSE_START_SCALE_X)
            morphScaleYSpring.snapTo(COLLAPSE_START_SCALE_Y)
            currentShellProgress = 0f
            applyEffectiveViewAlpha()
            shellAlphaSpring.snapTo(0f)
            shellContentBlurSpring.snapTo(if (isAodFxSuspended) 0f else COLLAPSE_START_BLUR_PX)
            activeSlot.setContentRevealAlpha(0f)
            applyShellMorphBlurToSlots(if (isAodFxSuspended) 0f else COLLAPSE_START_BLUR_PX)

            val mayBounceWidth = ColorOsSpring.mayPlayAppearWidth(
                inAod = isInAodAppearance,
                aodProgress = aodProgressSpring.value,
                msSinceAodExit = SystemClock.uptimeMillis() - lastAodExitAtMs
            )
            if (mayBounceWidth) {
                val appearSeedW = (targetCapsuleWidthPx * APPEAR_WIDTH_START_RATIO)
                    .coerceAtLeast(widthMinBoundPx.toFloat())
                widthSpring.snapTo(appearSeedW)
                currentCapsuleWidthPx = appearSeedW.roundToInt().coerceIn(widthMinBoundPx, widthMaxBoundPx)
                layoutCapsuleLocally()
                widthSpring.setTarget(targetCapsuleWidthPx.toFloat(), ColorOsSpring.APPEAR_WIDTH)
            } else {
                widthSpring.snapTo(targetCapsuleWidthPx.toFloat())
                currentCapsuleWidthPx = targetCapsuleWidthPx
                layoutCapsuleLocally()
            }
        }

        transYSpring.maxValue = maxAllowedTranslationY
        transYSpring.setTarget(targetY)
        morphScaleXSpring.setTarget(1.0f)
        morphScaleYSpring.setTarget(1.0f)
        shellAlphaSpring.setTarget(1.0f)
        shellContentBlurSpring.setTarget(0f)
        ensureSpringLoopRunning()

        if (currentCardCount >= 2 && !isInAodAppearance) {
            revealDotsTemporarily()
        }
        if (!isAodFxSuspended && !isTransitionPerformanceSuspended) {
            glassBg.triggerSpecularSheen(forceRestart = false)
        }
    }

    /**
     * Interruptible Elastic Bloom Expand Morph (Pill -> Cards):
     * Launches upward (-56dp, 1.30x, 1.22y) while fading quickly (~190ms) and blurring
     * inner content to lead the eye into the cascading card wave.
     */
    private fun startExpandMorph() {
        stopAllChronometersImmediately()
        stopAllEqualizersImmediately()
        glassBg.stopSpecularSheen()
        activeSlot.setMarqueeSelected(false)
        inactiveSlot.setMarqueeSelected(false)
        hideDotsImmediately()
        finishRenderNodeTransition()
        verticalDragSpring.snapTo(0f)
        gestureDragOffsetY = 0f

        if (visibility != View.VISIBLE ||
            (currentShellProgress <= PillConstants.ALPHA_VISIBLE_THRESHOLD && shellAlphaSpring.isSettled)
        ) {
            finalizeHiddenAfterMorph()
            return
        }

        val anchorY = if (hasRestingY) restingTranslationY else translationY
        val targetExpandY = (anchorY - morphExpandOffsetYPx).coerceIn(minAllowedTranslationY, maxAllowedTranslationY)

        transYSpring.setParams(EXPAND_MOTION_STIFFNESS, EXPAND_MOTION_DAMPING)
        morphScaleXSpring.setParams(EXPAND_MOTION_STIFFNESS, EXPAND_MOTION_DAMPING)
        morphScaleYSpring.setParams(EXPAND_MOTION_STIFFNESS, EXPAND_MOTION_DAMPING)
        shellAlphaSpring.setParams(EXPAND_ALPHA_STIFFNESS, EXPAND_ALPHA_DAMPING)
        shellContentBlurSpring.setParams(EXPAND_MOTION_STIFFNESS, EXPAND_MOTION_DAMPING)

        if (shellAlphaSpring.isSettled) {
            shellAlphaSpring.snapTo(currentShellProgress)
        }
        if (shellContentBlurSpring.isSettled) {
            shellContentBlurSpring.snapTo(activeSlot.morphBlurPx)
        }

        transYSpring.maxValue = maxAllowedTranslationY
        transYSpring.setTarget(targetExpandY)
        morphScaleXSpring.setTarget(EXPAND_END_SCALE_X)
        morphScaleYSpring.setTarget(EXPAND_END_SCALE_Y)
        shellAlphaSpring.setTarget(0f)
        shellContentBlurSpring.setTarget(if (isAodFxSuspended) 0f else EXPAND_END_BLUR_PX)
        ensureSpringLoopRunning()
    }

    /**
     * Locks pill base alpha 1:1 with the real-time lockscreen fade factor whenever liveAlpha < 0.98f
     * (e.g., swiping up to PIN Bouncer), while keeping AOD alpha multiplier decoupled so Full AOD
     * transitions smoothly without flicker.
     */
    fun syncLiveAlpha(liveAlpha: Float, fromPreDraw: Boolean = false) {
        val clamped = liveAlpha.coerceIn(0f, 1f)
        lastLiveAlpha = clamped

        if (isMorphVisualActive) {
            isInDirectAlphaLock = clamped < PillConstants.LIVE_ALPHA_DIRECT_THRESHOLD
            return
        }

        if (clamped < PillConstants.LIVE_ALPHA_DIRECT_THRESHOLD) {
            isInDirectAlphaLock = true
            if (!fromPreDraw) {
                hideDotsImmediately()
            }
            val targetBaseAlpha = if (isShowingState && clamped > PillConstants.ALPHA_VISIBLE_THRESHOLD) {
                clamped
            } else {
                0f
            }
            currentShellProgress = targetBaseAlpha
            shellAlphaSpring.snapTo(targetBaseAlpha)
            if (targetBaseAlpha <= PillConstants.ALPHA_VISIBLE_THRESHOLD) {
                if (alpha != 0f) alpha = 0f
                if (fromPreDraw) {
                    if (visibility == View.VISIBLE && !edgeRenderLatched) {
                        edgeRenderLatched = true
                        callbacks.onRequestCoalescedRender()
                    }
                } else {
                    if (visibility != View.GONE) visibility = View.GONE
                    finishRenderNodeTransition()
                    slotA.clearBlurImmediately()
                    slotB.clearBlurImmediately()
                    activeSlot.setMarqueeSelected(false)
                    inactiveSlot.setMarqueeSelected(false)
                    stopAllChronometersImmediately()
                    stopAllEqualizersImmediately()
                }
            } else {
                if (!fromPreDraw && visibility != View.VISIBLE) {
                    visibility = View.VISIBLE
                } else if (fromPreDraw && visibility != View.VISIBLE) {
                    if (!edgeRenderLatched) {
                        edgeRenderLatched = true
                        callbacks.onRequestCoalescedRender()
                    }
                    return
                }
                activeSlot.setContentRevealAlpha(1.0f)
                if (morphScaleXSpring.isSettled && abs(scaleX - 1.0f) > 0.01f) scaleX = 1.0f
                if (morphScaleYSpring.isSettled && abs(scaleY - 1.0f) > 0.01f) scaleY = 1.0f
                applyEffectiveViewAlpha()
            }
        } else if (isShowingState) {
            isInDirectAlphaLock = false
            if (fromPreDraw) {
                if (visibility != View.VISIBLE) {
                    if (!edgeRenderLatched) {
                        edgeRenderLatched = true
                        callbacks.onRequestCoalescedRender()
                    }
                    return
                }
                applyEffectiveViewAlpha()
                return
            }
            if (visibility != View.VISIBLE) {
                visibility = View.VISIBLE
            }
            if (shellAlphaSpring.isSettled) {
                activeSlot.visibility = View.VISIBLE
                activeSlot.setContentRevealAlpha(1.0f)
                if (shellContentBlurSpring.isSettled) {
                    activeSlot.clearBlurImmediately()
                }
                if (currentShellProgress < 0.99f) {
                    morphScaleXSpring.setParams(COLLAPSE_SCALE_STIFFNESS, COLLAPSE_SCALE_DAMPING)
                    morphScaleYSpring.setParams(COLLAPSE_SCALE_STIFFNESS, COLLAPSE_SCALE_DAMPING)
                    shellAlphaSpring.setParams(COLLAPSE_ALPHA_STIFFNESS, COLLAPSE_ALPHA_DAMPING)
                    shellAlphaSpring.snapTo(currentShellProgress)
                    shellAlphaSpring.setTarget(1.0f)
                    morphScaleXSpring.setTarget(1.0f)
                    morphScaleYSpring.setTarget(1.0f)
                    shellContentBlurSpring.setTarget(0f)
                    ensureSpringLoopRunning()
                }
            }
            updateChronometerRunningState()
            updateEqualizerRunningState()
        } else {
            isInDirectAlphaLock = false
        }
    }

    fun getScreenBounds(outRect: Rect): Boolean {
        if (currentCapsuleWidthPx <= 0 || capsuleHeightPx <= 0 || !isAttachedToWindow) return false
        updatePillVisualBounds()
        getLocationOnScreen(tempLocation)
        val sx = scaleX
        val sy = scaleY
        val left = tempLocation[0] + pillVisualLeft * sx
        val right = tempLocation[0] + pillVisualRight * sx
        val top = tempLocation[1] + pillVisualTop * sy
        val bottom = tempLocation[1] + pillVisualBottom * sy
        outRect.set(left.roundToInt(), top.roundToInt(), right.roundToInt(), bottom.roundToInt())
        return !outRect.isEmpty
    }

    private fun isLocalPointInPillHitBounds(x: Float, y: Float): Boolean {
        if ((!isShowingState && !isMorphVisualActive) || visibility != View.VISIBLE || effectiveVisualAlpha < 0.05f) return false
        if (!isMorphVisualActive) {
            updatePillVisualBounds()
        }
        return isPointInPillVisualBounds(
            x = x,
            y = y,
            visualLeft = pillVisualLeft,
            visualRight = pillVisualRight,
            visualTop = pillVisualTop,
            visualBottom = pillVisualBottom,
            verticalPadPx = verticalTouchPadPx
        )
    }

    fun isScreenPointInside(rawX: Float, rawY: Float): Boolean {
        if (visibility != View.VISIBLE || effectiveVisualAlpha < 0.05f) return false
        if (!getScreenBounds(tempRect)) return false
        return rawX >= tempRect.left && rawX <= tempRect.right &&
            rawY >= tempRect.top && rawY <= tempRect.bottom
    }

    val capsuleScale get() = pillCapsule.scaleX

    fun mediaArtworkBounds(): MediaBox? {
        val art = activeSlot.artworkView
        if (currentCard !is PillCard.Media || art.width <= 0 || !art.isAttachedToWindow) return null
        art.getLocationOnScreen(tempLocation)
        val x = tempLocation[0].toFloat()
        val y = tempLocation[1].toFloat()
        val size = art.width * pillCapsule.scaleX * scaleX
        return MediaBox(x, y, x + size, y + size)
    }

    private fun isArtworkHit(event: MotionEvent): Boolean {
        if (!activeConfig.immersiveMediaEnabled || isMorphVisualActive || currentCard !is PillCard.Media) return false
        val art = activeSlot.artworkView
        if (art.width <= 0 || art.visibility != View.VISIBLE) return false
        art.getLocationOnScreen(tempLocation)
        val radius = maxOf(dp(26f), art.width * 0.5f)
        return abs(event.rawX - (tempLocation[0] + art.width * 0.5f)) <= radius &&
            event.y >= 0f && event.y <= radius * 2f
    }

    /** Keep liveAlpha, NUMBER, clamp and AOD ownership in their existing pipelines. */
    fun setImmersiveHandoff(active: Boolean, fraction: Float) {
        val opacityTarget = 1f - (fraction * 5f).coerceIn(0f, 1f)
        if (transitionAlpha != opacityTarget) transitionAlpha = opacityTarget
        if (immersiveActive == active) return
        immersiveActive = active
        val opacity = if (active) 0f else 1f
        slotA.artworkView.alpha = opacity
        slotB.artworkView.alpha = opacity
        updateActiveMediaAndChrono(currentCard, isShowingState)
    }

    private fun isPointInPlayPauseButton(rawX: Float, rawY: Float): Boolean {
        if (currentCard !is PillCard.Media) return false
        val btn = activeSlot.playPauseButton
        if (btn.visibility != View.VISIBLE || btn.width <= 0 || btn.height <= 0) return false
        btn.getLocationOnScreen(tempLocation)
        val pad = dp(8f)
        return rawX >= tempLocation[0] - pad &&
            rawX <= tempLocation[0] + btn.width + pad &&
            rawY >= tempLocation[1] - pad &&
            rawY <= tempLocation[1] + btn.height + pad
    }

    private fun isPointInFocusActionButton(rawX: Float, rawY: Float): Boolean {
        if (currentCard !is PillCard.FocusItem) return false
        val btn = activeSlot.focusStopButton
        if (btn.visibility != View.VISIBLE || btn.width <= 0 || btn.height <= 0) return false
        btn.getLocationOnScreen(tempLocation)
        val pad = dp(8f)
        return rawX >= tempLocation[0] - pad &&
            rawX <= tempLocation[0] + btn.width + pad &&
            rawY >= tempLocation[1] - pad &&
            rawY <= tempLocation[1] + btn.height + pad
    }

    private fun isProtectedUdfpsTouch(rawX: Float, rawY: Float): Boolean {
        return rawY > placement.maxBottomPx || placement.safeFodExclusionRect.contains(rawX, rawY)
    }

    private fun requestDisallowInterceptAllParents(disallow: Boolean) {
        var p = parent
        while (p != null) {
            p.requestDisallowInterceptTouchEvent(disallow)
            p = p.parent
        }
    }

    private fun setGestureDragOffset(offset: Float) {
        if (abs(gestureDragOffsetY - offset) <= 0.1f) return
        gestureDragOffsetY = offset
        callbacks.onElasticDragChanged()
    }

    private fun animateDragOffsetBackToZero() {
        if (abs(gestureDragOffsetY) < 0.5f && verticalDragSpring.isSettled) {
            verticalDragSpring.snapTo(0f)
            setGestureDragOffset(0f)
            return
        }
        if (verticalDragSpring.isSettled) {
            verticalDragSpring.snapTo(gestureDragOffsetY)
        }
        verticalDragSpring.setTarget(0f)
        ensureSpringLoopRunning()
    }

    private fun applyHorizontalDragPositions() {
        val shellX = shellDragXSpring.value
        pillCapsule.translationX = shellX
        dotsContainer.translationX = shellX
        updatePillVisualBounds()
        if (!isRenderNodeTransitionActive) {
            contentRoot.translationX = dragOffsetSpring.value
        }
    }

    private fun obtainVelocityTracker(): VelocityTracker {
        val existing = velocityTracker
        if (existing != null) {
            existing.clear()
            return existing
        }
        return VelocityTracker.obtain().also { velocityTracker = it }
    }

    private fun recycleVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (isInAodAppearance || immersiveActive) {
            return false
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            if ((!isShowingState && !isMorphVisualActive) ||
                visibility != View.VISIBLE ||
                effectiveVisualAlpha < 0.05f ||
                isProtectedUdfpsTouch(event.rawX, event.rawY) ||
                (!isLocalPointInPillHitBounds(event.x, event.y) && !isArtworkHit(event))
            ) {
                return false
            }
        } else if (!isHandlingTouch) {
            return false
        }
        return super.dispatchTouchEvent(event)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (isInAodAppearance || immersiveActive) return false
        return HyperLogger.safeRun("HyperPillView.onTouchEvent") {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if ((!isShowingState && !isMorphVisualActive) ||
                        visibility != View.VISIBLE ||
                        effectiveVisualAlpha < 0.05f ||
                        isProtectedUdfpsTouch(event.rawX, event.rawY) ||
                        (!isLocalPointInPillHitBounds(event.x, event.y) && !isArtworkHit(event))
                    ) {
                        return@safeRun false
                    }
                    isHandlingTouch = true
                    requestDisallowInterceptAllParents(true)
                    if (isRenderNodeTransitionActive) {
                        finishRenderNodeTransition()
                    }
                    downRawX = event.rawX
                    downRawY = event.rawY
                    val buttonsLive = areActionButtonsLive(isMorphVisualActive, contentRoot.alpha)
                    downInPlayPause = buttonsLive && isPointInPlayPauseButton(event.rawX, event.rawY)
                    downInArtwork = buttonsLive && !downInPlayPause && isArtworkHit(event)
                    downInFocusAction = buttonsLive && !downInPlayPause && isPointInFocusActionButton(event.rawX, event.rawY)
                    activeGesture = when {
                        downInPlayPause -> GestureAxis.PLAY_PAUSE
                        downInFocusAction -> GestureAxis.FOCUS_ACTION
                        else -> GestureAxis.NONE
                    }
                    obtainVelocityTracker().addMovement(event)
                    verticalDragSpring.snapTo(0f)
                    setGestureDragOffset(0f)
                    pendingSwitchVelocityX = null
                    pendingSwitchStartDragX = 0f
                    activeSlot.cancelDragReturnForTouch()
                    glassBg.setPressedOverlay(true)
                    animatePressDown()
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (!isHandlingTouch) return@safeRun false
                    // Keep intercept blocked for the whole gesture so Keyguard does not open PIN Bouncer
                    requestDisallowInterceptAllParents(true)
                    velocityTracker?.addMovement(event)
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (activeGesture == GestureAxis.NONE ||
                        activeGesture == GestureAxis.PLAY_PAUSE ||
                        activeGesture == GestureAxis.FOCUS_ACTION
                    ) {
                        if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                            when {
                                abs(dx) > touchSlop && abs(dx) > abs(dy) * 1.25f -> {
                                    activeGesture = GestureAxis.HORIZONTAL
                                    glassBg.setPressedOverlay(false)
                                    animatePressRelease()
                                    if (isRenderNodeTransitionActive) {
                                        finishRenderNodeTransition()
                                    }
                                    if (currentCardCount >= 2) {
                                        revealDotsTemporarily()
                                    }
                                }
                                dy < -touchSlop && abs(dy) > abs(dx) * 1.4f -> {
                                    activeGesture = GestureAxis.VERTICAL_UP
                                    glassBg.setPressedOverlay(false)
                                    animatePressRelease()
                                    if (isRenderNodeTransitionActive) {
                                        finishRenderNodeTransition()
                                    }
                                    hideDotsImmediately()
                                }
                            }
                        }
                    }
                    when (activeGesture) {
                        GestureAxis.HORIZONTAL -> {
                            val pillW = maxOf(pillCapsule.width, currentCapsuleWidthPx).coerceAtLeast(1).toFloat()
                            val atBoundary = currentCardCount < 2 ||
                                (dx > 0f && currentActiveIndex <= 0) ||
                                (dx < 0f && currentActiveIndex >= currentCardCount - 1)
                            if (atBoundary) {
                                // Two-layer ColorOS CapsuleMetaBallParams rubber-band resistance
                                val maxDist = pillW * RUBBER_BAND_MAX_DIST_RATIO
                                val shellDx = ColorOsSpring.rubberBand(
                                    offset = dx,
                                    ratio = ColorOsSpring.DEFAULT_RUBBER_BAND_RATIO,
                                    maxDist = maxDist
                                )
                                val innerDx = ColorOsSpring.rubberBand(
                                    offset = dx,
                                    ratio = INNER_RUBBER_BAND_RATIO,
                                    maxDist = dp(INNER_RUBBER_BAND_MAX_DP)
                                )
                                shellDragXSpring.snapTo(shellDx)
                                dragOffsetSpring.snapTo(innerDx)
                            } else {
                                // Smooth ColorOS rubber-band strictly bounded within ±12dp so text never clips off-edge
                                shellDragXSpring.snapTo(0f)
                                val contentDx = ColorOsSpring.rubberBand(
                                    offset = dx,
                                    ratio = ColorOsSpring.DEFAULT_RUBBER_BAND_RATIO,
                                    maxDist = maxBlurSlideOffsetPx
                                )
                                dragOffsetSpring.snapTo(contentDx)
                            }
                            applyHorizontalDragPositions()
                        }
                        GestureAxis.VERTICAL_UP -> {
                            callbacks.onPillPullUpMove(dy)
                        }
                        else -> Unit
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    velocityTracker?.addMovement(event)
                    velocityTracker?.computeCurrentVelocity(1000, MAX_TRACKED_VELOCITY_PX_S)
                    val vx = velocityTracker?.xVelocity ?: 0f
                    val vy = velocityTracker?.yVelocity ?: 0f
                    recycleVelocityTracker()

                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    val wasPlayPause = downInPlayPause
                    val wasFocusAction = downInFocusAction
                    val gesture = activeGesture
                    val tapSlop = touchSlop * 1.5f
                    val card = currentCard

                    if (gesture == GestureAxis.VERTICAL_UP) {
                        val commitExpand = abs(dy) >= dp(PULL_UP_COMMIT_DP) || vy <= PULL_UP_COMMIT_VEL_PX_S
                        glassBg.setPressedOverlay(false)
                        animatePressRelease()
                        isHandlingTouch = false
                        activeGesture = GestureAxis.NONE
                        downInPlayPause = false
                        downInFocusAction = false
                        requestDisallowInterceptAllParents(false)
                        callbacks.onPillPullUpRelease(dy, vy, commitExpand, card)
                        return@safeRun true
                    }
                    val pillW = maxOf(pillCapsule.width, currentCapsuleWidthPx).coerceAtLeast(1).toFloat()
                    val distThreshold = pillW * H_SWITCH_DIST_RATIO
                    val canGoNext = currentCardCount >= 2 && currentActiveIndex < currentCardCount - 1
                    val canGoPrev = currentCardCount >= 2 && currentActiveIndex > 0
                    val willCycleForward = gesture == GestureAxis.HORIZONTAL &&
                        canGoNext &&
                        ((dx < -distThreshold && vx <= H_SWITCH_OPPOSING_VEL_PX_S) || vx < -H_SWITCH_VEL_THRESHOLD_PX_S)
                    val willCycleBackward = gesture == GestureAxis.HORIZONTAL &&
                        canGoPrev &&
                        ((dx > distThreshold && vx >= -H_SWITCH_OPPOSING_VEL_PX_S) || vx > H_SWITCH_VEL_THRESHOLD_PX_S)
                    val willCycleHorizontal = willCycleForward || willCycleBackward

                    val willSwipeUpExpand = gesture != GestureAxis.HORIZONTAL &&
                        dy < -swipeExpandThresholdPx &&
                        abs(dy) > abs(dx)
                    val willTapPlayPause = !willCycleHorizontal &&
                        !willSwipeUpExpand &&
                        wasPlayPause &&
                        abs(dx) <= tapSlop &&
                        abs(dy) <= tapSlop
                    val willTapFocusAction = !willCycleHorizontal &&
                        !willSwipeUpExpand &&
                        wasFocusAction &&
                        abs(dx) <= tapSlop &&
                        abs(dy) <= tapSlop
                    val willTapBodyExpand = !willSwipeUpExpand &&
                        !willCycleHorizontal &&
                        !willTapPlayPause &&
                        !willTapFocusAction &&
                        abs(dx) <= tapSlop &&
                        abs(dy) <= tapSlop &&
                        card != null

                    val clampedVx = vx.coerceIn(-MAX_SPRING_VELOCITY_TRANSFER_PX_S, MAX_SPRING_VELOCITY_TRANSFER_PX_S)
                    glassBg.setPressedOverlay(false)
                    animatePressRelease()

                    isHandlingTouch = false
                    activeGesture = GestureAxis.NONE
                    downInPlayPause = false
                    downInFocusAction = false
                    requestDisallowInterceptAllParents(false)

                    if (willCycleHorizontal) {
                        pendingSwitchVelocityX = clampedVx
                        pendingSwitchStartDragX = dragOffsetSpring.value
                        if (abs(shellDragXSpring.value) > 0.5f || abs(shellDragXSpring.velocity) > 1f) {
                            shellDragXSpring.setTarget(0f, ColorOsSpring.H_SCROLL)
                        }
                        callbacks.onSwipeCycleCard(forward = willCycleForward)
                        // Safety fallback if card did not actually switch (e.g. concurrent removal)
                        if (pendingSwitchVelocityX != null) {
                            pendingSwitchVelocityX = null
                            pendingSwitchStartDragX = 0f
                            dragOffsetSpring.setTarget(0f, ColorOsSpring.CONTENT_NEW)
                        }
                    } else {
                        if (abs(shellDragXSpring.value) > 0.5f || abs(shellDragXSpring.velocity) > 1f) {
                            shellDragXSpring.setTargetWithVelocity(0f, clampedVx * 0.30f, ColorOsSpring.H_SCROLL)
                            dragOffsetSpring.setTargetWithVelocity(0f, clampedVx * 0.20f, ColorOsSpring.H_SCROLL)
                        } else if (abs(dragOffsetSpring.value) > 0.5f || abs(dragOffsetSpring.velocity) > 1f) {
                            dragOffsetSpring.setTargetWithVelocity(0f, clampedVx, ColorOsSpring.H_SCROLL)
                        }
                    }
                    animateDragOffsetBackToZero()
                    ensureSpringLoopRunning()

                    when {
                        willSwipeUpExpand -> {
                            if (card != null) callbacks.onSwipeUpExpand(card)
                        }
                        willTapPlayPause -> {
                            callbacks.onPlayPauseClicked()
                        }
                        willTapFocusAction -> {
                            (card as? PillCard.FocusItem)?.let { callbacks.onFocusActionClicked(it) }
                        }
                        willTapBodyExpand -> {
                            if (downInArtwork && card is PillCard.Media) callbacks.onMediaArtworkTap()
                            else callbacks.onCardBodyTapped(card)
                        }
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    val wasPullUp = activeGesture == GestureAxis.VERTICAL_UP
                    recycleVelocityTracker()
                    glassBg.setPressedOverlay(false)
                    animatePressRelease()
                    if (abs(shellDragXSpring.value) > 0.5f || abs(shellDragXSpring.velocity) > 1f) {
                        shellDragXSpring.setTarget(0f, ColorOsSpring.H_SCROLL)
                    }
                    if (abs(dragOffsetSpring.value) > 0.5f || abs(dragOffsetSpring.velocity) > 1f) {
                        dragOffsetSpring.setTarget(0f, ColorOsSpring.H_SCROLL)
                    }
                    verticalDragSpring.snapTo(0f)
                    setGestureDragOffset(0f)
                    ensureSpringLoopRunning()
                    isHandlingTouch = false
                    activeGesture = GestureAxis.NONE
                    downInPlayPause = false
                    downInFocusAction = false
                    requestDisallowInterceptAllParents(false)
                    if (wasPullUp) {
                        callbacks.onPillPullUpRelease(0f, 0f, commitExpand = false, card = null)
                    }
                    true
                }

                else -> isHandlingTouch
            }
        } ?: false
    }

    private fun animatePressDown() {
        if (!isShowingState || isInAodAppearance || isMorphVisualActive) return
        pressScaleSpring.setTarget(TOUCH_SCALE, ColorOsSpring.PRESS_ENTER)
        ensureSpringLoopRunning()
    }

    private fun animatePressRelease() {
        if (!isShowingState) return
        pressScaleSpring.setTarget(1.0f, ColorOsSpring.PRESS_EXIT)
        ensureSpringLoopRunning()
    }

    private fun cancelMorphAndDragAnimations() {
        transYSpring.snapTo(transYSpring.value)
        morphScaleXSpring.snapTo(morphScaleXSpring.value)
        morphScaleYSpring.snapTo(morphScaleYSpring.value)
        shellAlphaSpring.snapTo(shellAlphaSpring.value)
        shellContentBlurSpring.snapTo(shellContentBlurSpring.value)
        verticalDragSpring.snapTo(0f)
        gestureDragOffsetY = 0f
    }

    private fun cancelCarouselAnimations() {
        slotA.cancelCarouselSprings()
        slotB.cancelCarouselSprings()
        widthSpring.snapTo(widthSpring.value)
    }

    fun cancelAnimations() {
        stopSpringLoop()
        recycleVelocityTracker()
        if (isMorphVisualActive) resetCapsuleMorph()
        finishRenderNodeTransition()
        cancelMorphAndDragAnimations()
        cancelCarouselAnimations()
        settleAodImmediately()
        resetPressScaleImmediate()
        shellDragXSpring.snapTo(0f)
        dragOffsetSpring.snapTo(0f)
        applyHorizontalDragPositions()
        glassBg.cancelAnimators()
        stopAllEqualizersImmediately()
        hideDotsImmediately()
        invalidate()
    }

    private fun dp(value: Float): Float = value * density

    private fun spScaled(value: Float): Float = (dp(value) * fontScaleCap)

    /**
     * Capsule shell container holding the glass background and pre-allocated rounded inner
     * clip path used strictly during RenderNode Blur-Slide content transitions.
     */
    private inner class PillCapsuleContainer(context: Context) : FrameLayout(context) {
        private val innerClipPath = Path()
        private val innerClipRect = RectF()

        fun updateInnerClipPath(w: Int, h: Int) {
            if (w <= 0 || h <= 0) {
                innerClipPath.reset()
                return
            }
            val inset = glassBorderStrokePx
            innerClipRect.set(
                inset,
                inset,
                (w - inset).coerceAtLeast(inset),
                (h - inset).coerceAtLeast(inset)
            )
            val maxR = (minOf(innerClipRect.width(), innerClipRect.height()) * 0.5f).coerceAtLeast(0f)
            val innerRadius = if (morphCornerOverridePx >= 0f) {
                (morphCornerOverridePx - inset).coerceIn(0f, maxR)
            } else {
                (innerClipRect.height() * 0.5f).coerceAtLeast(0f)
            }
            innerClipPath.reset()
            innerClipPath.addRoundRect(innerClipRect, innerRadius, innerRadius, Path.Direction.CW)
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            pivotX = w * 0.5f
            pivotY = h * 0.5f
            updateInnerClipPath(w, h)
        }

        override fun dispatchDraw(canvas: Canvas) {
            if (isRenderNodeTransitionActive && canvas.isHardwareAccelerated && !isInAodAppearance) {
                if (innerClipPath.isEmpty && width > 0 && height > 0) {
                    updateInnerClipPath(width, height)
                }
                val saveCount = canvas.save()
                canvas.clipPath(innerClipPath)
                val liveCapW = (if (width > 0) width else currentCapsuleWidthPx).toFloat()
                val liveCapH = (if (height > 0) height else capsuleHeightPx).toFloat()
                // Blur extends beyond the original button bounds. Clip the final composites,
                // before applying either node's translation/scale, to complementary regions.
                val split = if (outgoingNodeVisible && incomingNodeVisible) {
                    slideBoundary(liveCapW, outgoingNode.alpha, incomingNode.alpha, transitionFromRight)
                } else Float.NaN
                if (outgoingNodeVisible && outgoingNode.hasDisplayList()) {
                    val drawX = computeCenteredNodeDrawX(
                        currentCapsuleWidthPx = liveCapW,
                        recordedWidthPx = outgoingRecordedWidthPx.toFloat(),
                        slideOffsetPx = outgoingSlideOffsetPx.coerceIn(-maxBlurSlideOffsetPx, maxBlurSlideOffsetPx)
                    )
                    val drawY = (liveCapH - outgoingNodeH) * 0.5f
                    val nodeSave = canvas.save()
                    if (split.isFinite()) {
                        if (transitionFromRight) canvas.clipRect(0f, 0f, split, liveCapH)
                        else canvas.clipRect(split, 0f, liveCapW, liveCapH)
                    }
                    canvas.translate(drawX, drawY)
                    if (outgoingNodeScale != 1f) {
                        canvas.scale(
                            outgoingNodeScale,
                            outgoingNodeScale,
                            outgoingRecordedWidthPx * 0.5f,
                            outgoingNodeH * 0.5f
                        )
                    }
                    canvas.drawRenderNode(outgoingNode)
                    canvas.restoreToCount(nodeSave)
                }
                if (incomingNodeVisible && incomingNode.hasDisplayList()) {
                    val drawX = computeCenteredNodeDrawX(
                        currentCapsuleWidthPx = liveCapW,
                        recordedWidthPx = incomingRecordedWidthPx.toFloat(),
                        slideOffsetPx = incomingSlideOffsetPx.coerceIn(-maxBlurSlideOffsetPx, maxBlurSlideOffsetPx)
                    )
                    val drawY = (liveCapH - incomingNodeH) * 0.5f
                    val nodeSave = canvas.save()
                    if (split.isFinite()) {
                        if (transitionFromRight) canvas.clipRect(split, 0f, liveCapW, liveCapH)
                        else canvas.clipRect(0f, 0f, split, liveCapH)
                    }
                    canvas.translate(drawX, drawY)
                    if (incomingNodeScale != 1f) {
                        canvas.scale(
                            incomingNodeScale,
                            incomingNodeScale,
                            incomingRecordedWidthPx * 0.5f,
                            incomingNodeH * 0.5f
                        )
                    }
                    canvas.drawRenderNode(incomingNode)
                    canvas.restoreToCount(nodeSave)
                }
                canvas.restoreToCount(saveCount)
                return
            }
            super.dispatchDraw(canvas)
        }
    }

    /**
     * Reusable card slot containing pre-inflated Media, Focus, and Notification rows.
     * Two overlapping slots enable simultaneous cross-slide transitions with zero blank frames.
     */
    private inner class CardSlot(context: Context) : FrameLayout(context) {
        val mediaRow: LinearLayout
        val focusRow: LinearLayout
        val appNotifRow: LinearLayout
        val notifRow: LinearLayout

        // Media widgets
        val artworkView: ImageView
        val mediaTitleView: TextView
        val mediaSubtitleView: TextView
        val mediaEqualizerDrawable = MiniEqualizerDrawable(currentBrightAccentColor)
        val mediaEqualizerView: View
        val playPauseButton: ImageView
        val playPauseIcon = PlayPauseIconDrawable(showingPause = false)

        // Focus widgets
        val focusIconView: ImageView
        val focusChronometerView: Chronometer
        val focusTitleView: TextView
        val focusLabelView: TextView
        val focusStopButton: ImageView
        val focusStopIcon = StopSquareIconDrawable(Color.WHITE)
        val focusPowerOffIcon = PowerOffIconDrawable(Color.WHITE)
        val focusStopBg = CircleBadgeBackgroundDrawable(
            fillColor = Color.argb(78, 255, 76, 76),
            strokeColor = Color.argb(96, 255, 138, 138),
            strokeWidthPx = dp(0.75f)
        )
        val focusFlashlightBg = CircleBadgeBackgroundDrawable(
            fillColor = Color.argb(92, 255, 118, 46),
            strokeColor = Color.argb(122, 255, 178, 108),
            strokeWidthPx = dp(0.75f)
        )
        private var focusButtonIsFlashlightStyle: Boolean? = null

        // Per-app notification group widgets (ColorOS 17 style)
        val appNotifIconView: ImageView
        val appNotifFallbackBg = RoundedRectBadgeDrawable(Color.argb(52, 255, 255, 255), appNotifIconCornerPx)
        val appNotifTitleView: TextView
        val appNotifPreviewView: TextView
        val appNotifCountBadge: TextView

        // Notification widgets (overflow "+X khác" / fallback)
        val notifBadgeView: ImageView
        val notifCountView: TextView
        val zenDotView: View

        var desiredWidthPx: Int = minPillWidthPx
            private set

        // Transient inner-slot-only RenderEffect blur state (NEVER applied to pillCapsule)
        var morphBlurPx: Float = 0f
        var carouselBlurPx: Float = 0f
        var isOutgoingSlot: Boolean = false
        private var lastAppliedRenderBlurStep: Int = 0

        val transXSpring = Spring1D(0f, ColorOsSpring.H_SCROLL, valueThreshold = 0.5f)
        val slotAlphaSpring = Spring1D(1f, ColorOsSpring.CONTENT_NEW, valueThreshold = 0.002f)
        val slotBlurSpring = Spring1D(0f, ColorOsSpring.CONTENT_NEW, valueThreshold = 0.1f)

        private val earMotion = EarBadgeMotion(earTravelPx)
        val isEarMerged: Boolean get() = earMotion.isMerged

        private var currentArtworkBitmap: Bitmap? = null
        private var currentFocusIcon: Drawable? = null
        private var currentFocusIconBitmap: Bitmap? = null
        private var currentAppNotifPkg: String? = null
        private var currentAppNotifIconRef: Drawable? = null
        private var currentAppNotifBitmapRef: Bitmap? = null
        private var currentAppNotifFallback = false
        private var lastBoundCard: PillCard? = null
        private var lastBoundHeightPx: Int = -1
        private var lastBoundEqEnabled: Boolean = false
        private var lastBoundInAod: Boolean = false
        private var boundChronoKey: String? = null
        private var boundChronoBaseElapsed: Long = 0L
        private var boundChronoIsCountDown: Boolean = false
        private var boundChronoShouldRun: Boolean = false
        private var boundPausedChronoText: String? = null
        private var hasChronometerBound: Boolean = false
        private var isChronoRunning: Boolean = false

        init {
            isClickable = false
            isFocusable = false
            clipChildren = false
            clipToPadding = false
            setLayerType(View.LAYER_TYPE_NONE, null)

            // --- 1. Media row (ColorOS 17: 32dp rounded-square art | 2-line text | 32dp circle button) ---
            mediaRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = false
                setPadding(mediaPadHPx, 0, mediaPadHPx, 0)
                visibility = View.GONE
            }

            artworkView = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                isClickable = false
                background = RoundedRectBadgeDrawable(Color.argb(54, 255, 255, 255), mediaArtCornerPx)
            }
            mediaRow.addView(
                artworkView,
                LinearLayout.LayoutParams(mediaArtSizePx, mediaArtSizePx).apply {
                    marginEnd = mediaGapPx
                }
            )

            val mediaTextCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = false
            }
            mediaTitleView = TextView(context).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, mediaTitleTextPx)
                typeface = titleTypeface
                includeFontPadding = false
                maxLines = 1
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.MARQUEE
                marqueeRepeatLimit = -1
                isClickable = false
                isHorizontalFadingEdgeEnabled = true
                setFadingEdgeLength(dp(8f).toInt())
            }
            mediaSubtitleView = TextView(context).apply {
                setTextColor(SUBTITLE_TEXT_COLOR)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, mediaSubtitleTextPx)
                includeFontPadding = false
                maxLines = 1
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                isClickable = false
                visibility = View.GONE
            }
            mediaTextCol.addView(
                mediaTitleView,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            )
            mediaTextCol.addView(
                mediaSubtitleView,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(1f).toInt()
                }
            )
            mediaRow.addView(
                mediaTextCol,
                LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = mediaTextToEqGapPx
                }
            )

            mediaEqualizerView = View(context).apply {
                background = mediaEqualizerDrawable
                isClickable = false
                visibility = View.GONE
            }
            mediaRow.addView(
                mediaEqualizerView,
                LinearLayout.LayoutParams(mediaEqSizePx, mediaEqSizePx).apply {
                    marginEnd = mediaEqMarginEndPx
                }
            )

            playPauseButton = ImageView(context).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                isClickable = false
                setImageDrawable(playPauseIcon)
                background = CircleBadgeBackgroundDrawable(
                    fillColor = Color.argb(46, 255, 255, 255),
                    strokeColor = Color.argb(52, 255, 255, 255),
                    strokeWidthPx = dp(0.75f)
                )
                setPadding(playPausePadPx, playPausePadPx, playPausePadPx, playPausePadPx)
                contentDescription = "Play/Pause"
            }
            mediaRow.addView(
                playPauseButton,
                LinearLayout.LayoutParams(playPauseSizePx, playPauseSizePx)
            )
            addView(mediaRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

            // --- 2. Focus row (28dp icon | Chrono/Title + short label | 30dp circular Stop ■ button) ---
            focusRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = false
                setPadding(focusPadHPx, 0, focusPadHPx, 0)
                visibility = View.GONE
            }

            focusIconView = ImageView(context).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                isClickable = false
                background = RoundedRectBadgeDrawable(Color.argb(52, 255, 255, 255), focusIconCornerPx)
                setPadding(focusIconPadPx, focusIconPadPx, focusIconPadPx, focusIconPadPx)
            }
            focusRow.addView(
                focusIconView,
                LinearLayout.LayoutParams(focusIconSizePx, focusIconSizePx).apply {
                    marginEnd = focusGapPx
                }
            )

            val focusTextCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = false
            }
            focusChronometerView = Chronometer(context).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, focusChronoTextPx)
                typeface = titleTypeface
                fontFeatureSettings = "tnum"
                includeFontPadding = false
                maxLines = 1
                isSingleLine = true
                isClickable = false
                visibility = View.GONE
            }
            focusTitleView = TextView(context).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, focusTitleTextPx)
                typeface = titleTypeface
                includeFontPadding = false
                maxLines = 1
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                isClickable = false
                visibility = View.GONE
            }
            focusLabelView = TextView(context).apply {
                setTextColor(SUBTITLE_TEXT_COLOR)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, focusLabelTextPx)
                includeFontPadding = false
                maxLines = 1
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                isClickable = false
                visibility = View.GONE
            }
            focusTextCol.addView(
                focusChronometerView,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            )
            focusTextCol.addView(
                focusTitleView,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            )
            focusTextCol.addView(
                focusLabelView,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(1f).toInt()
                }
            )
            focusRow.addView(
                focusTextCol,
                LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = focusGapPx
                }
            )

            focusStopButton = ImageView(context).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                isClickable = false
                setImageDrawable(focusStopIcon)
                background = focusStopBg
                contentDescription = "Stop"
                visibility = View.GONE
            }
            focusRow.addView(
                focusStopButton,
                LinearLayout.LayoutParams(focusStopSizePx, focusStopSizePx)
            )
            addView(focusRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

            // --- 3. Per-app notification row (30dp rounded icon | 2-line text | optional count badge) ---
            appNotifRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = false
                setPadding(appNotifPadHPx, 0, appNotifPadHPx, 0)
                visibility = View.GONE
            }

            appNotifIconView = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                isClickable = false
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, appNotifIconCornerPx)
                    }
                }
            }
            appNotifRow.addView(
                appNotifIconView,
                LinearLayout.LayoutParams(appNotifIconSizePx, appNotifIconSizePx).apply {
                    marginEnd = appNotifGapPx
                }
            )

            val appNotifTextCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = false
            }
            appNotifTitleView = TextView(context).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, appNotifTitleTextPx)
                typeface = titleTypeface
                includeFontPadding = false
                maxLines = 1
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                isClickable = false
            }
            appNotifPreviewView = TextView(context).apply {
                setTextColor(SUBTITLE_TEXT_COLOR)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, appNotifPreviewTextPx)
                includeFontPadding = false
                maxLines = 1
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                isClickable = false
            }
            appNotifTextCol.addView(
                appNotifTitleView,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            )
            appNotifTextCol.addView(
                appNotifPreviewView,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(1f).toInt()
                }
            )
            appNotifRow.addView(
                appNotifTextCol,
                LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            )

            appNotifCountBadge = TextView(context).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, appNotifBadgeTextPx)
                typeface = titleTypeface
                fontFeatureSettings = "tnum"
                includeFontPadding = false
                gravity = Gravity.CENTER
                maxLines = 1
                isSingleLine = true
                minWidth = appNotifBadgeMinSizePx
                setPadding(appNotifBadgePadHPx, 0, appNotifBadgePadHPx, 0)
                background = CapsuleChipBackgroundDrawable(
                    fillColor = Color.argb(62, 255, 255, 255),
                    strokeColor = Color.argb(46, 255, 255, 255),
                    strokeWidthPx = dp(0.75f)
                )
                isClickable = false
                visibility = View.GONE
            }
            appNotifRow.addView(
                appNotifCountBadge,
                LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, appNotifBadgeMinSizePx).apply {
                    marginStart = appNotifBadgeGapPx
                }
            )
            addView(appNotifRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

            // --- 4. Collapsed Notifications / Overflow row ---
            notifRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                isClickable = false
                setPadding(notifPadHPx, 0, notifPadHPx, 0)
                visibility = View.GONE
            }

            notifBadgeView = ImageView(context).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                isClickable = false
                setImageDrawable(NotificationBellIconDrawable(Color.WHITE))
                background = CircleBadgeBackgroundDrawable(Color.argb(52, 255, 255, 255))
                setPadding(notifBadgePadPx, notifBadgePadPx, notifBadgePadPx, notifBadgePadPx)
            }
            notifRow.addView(
                notifBadgeView,
                LinearLayout.LayoutParams(notifBadgeSizePx, notifBadgeSizePx).apply {
                    marginEnd = notifGapPx
                }
            )

            notifCountView = TextView(context).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, notifTextPx)
                typeface = titleTypeface
                includeFontPadding = false
                maxLines = 1
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                isClickable = false
                maxWidth = (maxPillWidthPx - notifPadHPx * 2 - notifBadgeSizePx - notifGapPx)
                    .coerceAtLeast(dp(64f).toInt())
            }
            notifRow.addView(
                notifCountView,
                LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
            )

            zenDotView = View(context).apply {
                background = CircleBadgeBackgroundDrawable(
                    fillColor = Color.rgb(155, 135, 245),
                    strokeColor = Color.TRANSPARENT,
                    strokeWidthPx = 0f
                )
                visibility = View.GONE
            }
            notifRow.addView(
                zenDotView,
                LinearLayout.LayoutParams(zenSizePx, zenSizePx).apply {
                    marginStart = zenGapPx
                }
            )
            addView(notifRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }

        fun unbindActions() {
            // Invalidate the bind shortcut as well. This slot may be reused for the same
            // notification immediately on a reverse flick.
            lastBoundCard = null
            focusStopButton.visibility = View.GONE
            focusStopButton.contentDescription = null
            focusStopButton.setImageDrawable(null)
            focusStopButton.background = null
            focusButtonIsFlashlightStyle = null
            playPauseButton.visibility = View.GONE
        }

        fun bind(card: PillCard) {
            val eqEnabled = activeConfig.effectiveMiniEqualizerEnabled
            if (lastBoundCard == card &&
                lastBoundHeightPx == capsuleHeightPx &&
                lastBoundEqEnabled == eqEnabled &&
                lastBoundInAod == isInAodAppearance &&
                width == desiredWidthPx &&
                height == capsuleHeightPx
            ) {
                refreshLiveChronometerNow()
                return
            }
            val showMedia = card is PillCard.Media
            val showFocus = card is PillCard.FocusItem
            val showAppNotif = card is PillCard.AppNotifGroup
            val showNotif = card is PillCard.CollapsedNotifications

            unbindActions()
            if (showMedia) playPauseButton.visibility = View.VISIBLE
            mediaRow.visibility = if (showMedia) View.VISIBLE else View.GONE
            focusRow.visibility = if (showFocus) View.VISIBLE else View.GONE
            appNotifRow.visibility = if (showAppNotif) View.VISIBLE else View.GONE
            notifRow.visibility = if (showNotif) View.VISIBLE else View.GONE

            when (card) {
                is PillCard.Media -> bindMedia(card.snapshot)
                is PillCard.FocusItem -> bindFocus(card)
                is PillCard.AppNotifGroup -> bindAppNotifGroup(card)
                is PillCard.CollapsedNotifications -> bindNotifications(card)
            }

            if (!showFocus) {
                stopChronometer()
                hasChronometerBound = false
                boundChronoShouldRun = false
                boundPausedChronoText = null
            }
            if (!showMedia) {
                setMarqueeSelected(false)
                setEqualizerRunning(false)
                mediaEqualizerView.visibility = View.GONE
            }

            desiredWidthPx = computeDesiredWidth(card)
            measure(
                MeasureSpec.makeMeasureSpec(desiredWidthPx, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(capsuleHeightPx, MeasureSpec.EXACTLY)
            )
            val capsuleW = currentCapsuleWidthPx.coerceIn(widthMinBoundPx, widthMaxBoundPx)
            val slotLeft = (capsuleW - desiredWidthPx) / 2
            layout(slotLeft, 0, slotLeft + desiredWidthPx, capsuleHeightPx)
            lastBoundCard = card
            lastBoundHeightPx = capsuleHeightPx
            lastBoundEqEnabled = eqEnabled
            lastBoundInAod = isInAodAppearance
        }

        private fun bindMedia(media: MediaSnapshot) {
            if (mediaTitleView.text?.toString() != media.displayTitle) {
                mediaTitleView.text = media.displayTitle
            }
            val subtitle = media.displaySubtitle
            if (subtitle.isNotBlank()) {
                if (mediaSubtitleView.text?.toString() != subtitle) {
                    mediaSubtitleView.text = subtitle
                }
                mediaSubtitleView.visibility = View.VISIBLE
            } else {
                mediaSubtitleView.visibility = View.GONE
            }
            if (media.artwork !== currentArtworkBitmap) {
                currentArtworkBitmap = media.artwork
                if (media.artwork != null && !media.artwork.isRecycled) {
                    artworkView.setImageDrawable(
                        RoundedRectBitmapDrawable(media.artwork, mediaArtCornerPx, dp(0.75f))
                    )
                } else {
                    artworkView.setImageDrawable(NotificationBellIconDrawable(Color.WHITE))
                }
            }
            playPauseIcon.setShowingPause(media.isPlaying)
            setEqualizerVisible(
                activeConfig.effectiveMiniEqualizerEnabled && media.isPlaying && !isInAodAppearance
            )
        }

        private fun bindFocus(item: PillCard.FocusItem) {
            val bmp = item.smallIconBitmap?.takeIf { !it.isRecycled }
            if (bmp != null) {
                if (bmp !== currentFocusIconBitmap) {
                    currentFocusIconBitmap = bmp
                    currentFocusIcon = null
                    focusIconView.setImageBitmap(bmp)
                }
            } else if (item.smallIcon !== currentFocusIcon || currentFocusIconBitmap != null) {
                currentFocusIconBitmap = null
                currentFocusIcon = item.smallIcon
                if (item.smallIcon != null) {
                    focusIconView.setImageDrawable(item.smallIcon)
                } else {
                    focusIconView.setImageDrawable(NotificationBellIconDrawable(Color.WHITE))
                }
            }

            if (item.showChronometer) {
                if (item.isChronometerRunning) {
                    val wasRunningMode = boundChronoShouldRun
                    hasChronometerBound = true
                    boundChronoShouldRun = true
                    boundPausedChronoText = null
                    val needsChronoReset = !wasRunningMode ||
                        boundChronoKey != item.key ||
                        boundChronoIsCountDown != item.isCountDown ||
                        abs(boundChronoBaseElapsed - item.chronometerBaseElapsed) > 500L
                    if (needsChronoReset) {
                        focusChronometerView.isCountDown = item.isCountDown
                        focusChronometerView.base = item.chronometerBaseElapsed
                        boundChronoKey = item.key
                        boundChronoBaseElapsed = item.chronometerBaseElapsed
                        boundChronoIsCountDown = item.isCountDown
                    }
                    val nowElapsed = SystemClock.elapsedRealtime()
                    val deltaMs = if (item.isCountDown) {
                        item.chronometerBaseElapsed - nowElapsed
                    } else {
                        nowElapsed - item.chronometerBaseElapsed
                    }
                    val liveText = formatChronometerDuration(deltaMs)
                    if (focusChronometerView.text?.toString() != liveText) {
                        focusChronometerView.text = liveText
                    }
                } else {
                    // Paused chronometer (e.g. Stopwatch at 00:01): stop live tick and NEVER set .base
                    stopChronometer()
                    hasChronometerBound = false
                    boundChronoShouldRun = false
                    boundChronoKey = null
                    boundChronoBaseElapsed = 0L
                    val staticText = item.pausedChronometerText
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() && !it.contains("--") && it.any { ch -> ch.isDigit() } }
                        ?: "00:00"
                    if (boundPausedChronoText != staticText || focusChronometerView.text?.toString() != staticText) {
                        focusChronometerView.text = staticText
                        boundPausedChronoText = staticText
                    }
                }
                focusChronometerView.visibility = View.VISIBLE
                focusTitleView.visibility = View.GONE

                val label = item.shortLabel
                if (label.isNotBlank()) {
                    if (focusLabelView.text?.toString() != label) {
                        focusLabelView.text = label
                    }
                    focusLabelView.visibility = View.VISIBLE
                } else {
                    focusLabelView.visibility = View.GONE
                }
            } else {
                stopChronometer()
                hasChronometerBound = false
                boundChronoShouldRun = false
                boundPausedChronoText = null
                boundChronoKey = null
                boundChronoBaseElapsed = 0L
                focusChronometerView.visibility = View.GONE

                val titleText = item.shortLabel.ifBlank { item.title }
                if (focusTitleView.text?.toString() != titleText) {
                    focusTitleView.text = titleText
                }
                focusTitleView.visibility = View.VISIBLE

                if (item.subtitle.isNotBlank()) {
                    if (focusLabelView.text?.toString() != item.subtitle) {
                        focusLabelView.text = item.subtitle
                    }
                    focusLabelView.visibility = View.VISIBLE
                } else {
                    focusLabelView.visibility = View.GONE
                }
            }

            val action = item.primaryAction?.takeIf { it.hasTarget }
            if (action != null) {
                val useFlashlightStyle = action.isFlashlightAction
                if (focusButtonIsFlashlightStyle != useFlashlightStyle) {
                    focusButtonIsFlashlightStyle = useFlashlightStyle
                    if (useFlashlightStyle) {
                        focusStopButton.setImageDrawable(focusPowerOffIcon)
                        focusStopButton.background = focusFlashlightBg
                    } else {
                        focusStopButton.setImageDrawable(focusStopIcon)
                        focusStopButton.background = focusStopBg
                    }
                }
                focusStopButton.contentDescription = action.title
                focusStopButton.visibility = View.VISIBLE
            } else {
                focusStopButton.visibility = View.GONE
            }
        }

        private fun bindAppNotifGroup(group: PillCard.AppNotifGroup) {
            if (appNotifTitleView.text?.toString() != group.latestTitle) {
                appNotifTitleView.text = group.latestTitle
            }
            if (group.latestPreview.isNotBlank()) {
                if (appNotifPreviewView.text?.toString() != group.latestPreview) {
                    appNotifPreviewView.text = group.latestPreview
                }
                appNotifPreviewView.visibility = View.VISIBLE
            } else {
                appNotifPreviewView.visibility = View.GONE
            }

            bindCountBadge(group)

            val bmp = group.appIconBitmap?.takeIf { !it.isRecycled }
            val iconChanged = currentAppNotifPkg != group.packageName ||
                currentAppNotifBitmapRef !== bmp ||
                currentAppNotifIconRef !== group.appIcon ||
                currentAppNotifFallback != group.usedSmallIconFallback
            if (iconChanged) {
                currentAppNotifPkg = group.packageName
                currentAppNotifBitmapRef = bmp
                currentAppNotifIconRef = group.appIcon
                currentAppNotifFallback = group.usedSmallIconFallback
                val rawIcon = group.appIcon
                if (bmp != null || rawIcon != null) {
                    if (group.usedSmallIconFallback) {
                        appNotifIconView.background = appNotifFallbackBg
                        appNotifIconView.setPadding(
                            appNotifIconFallbackPadPx,
                            appNotifIconFallbackPadPx,
                            appNotifIconFallbackPadPx,
                            appNotifIconFallbackPadPx
                        )
                        appNotifIconView.scaleType = ImageView.ScaleType.FIT_CENTER
                    } else {
                        appNotifIconView.background = null
                        appNotifIconView.setPadding(0, 0, 0, 0)
                        appNotifIconView.scaleType = ImageView.ScaleType.CENTER_CROP
                    }
                    if (bmp != null) {
                        appNotifIconView.setImageBitmap(bmp)
                    } else if (rawIcon != null) {
                        val cloned = rawIcon.constantState?.newDrawable(resources)?.mutate() ?: rawIcon
                        appNotifIconView.setImageDrawable(cloned)
                    }
                } else {
                    appNotifIconView.background = appNotifFallbackBg
                    appNotifIconView.setPadding(
                        appNotifIconFallbackPadPx,
                        appNotifIconFallbackPadPx,
                        appNotifIconFallbackPadPx,
                        appNotifIconFallbackPadPx
                    )
                    appNotifIconView.scaleType = ImageView.ScaleType.FIT_CENTER
                    appNotifIconView.setImageDrawable(NotificationBellIconDrawable(Color.WHITE))
                }
            }
        }

        /** The badge only moves when the number changes on the card the user is already looking at. */
        private fun bindCountBadge(group: PillCard.AppNotifGroup) {
            val hadBadge = appNotifCountBadge.visibility == View.VISIBLE && !earMotion.isMerged
            val animate = mayAnimateEar() &&
                !isMorphVisualActive &&
                isShowingState &&
                (lastBoundCard as? PillCard.AppNotifGroup)?.packageName == group.packageName
            if (group.count >= 2) {
                val badgeText = if (group.count > 99) "99+" else group.count.toString()
                val textChanged = appNotifCountBadge.text?.toString() != badgeText
                if (textChanged) appNotifCountBadge.text = badgeText
                setEarTakesSpace(true)
                val wasGone = appNotifCountBadge.visibility != View.VISIBLE
                appNotifCountBadge.visibility = View.VISIBLE
                when {
                    isMorphVisualActive -> Unit
                    !animate -> earMotion.snapToRest()
                    !hadBadge -> {
                        if (wasGone) earMotion.snapToMerged()
                        earMotion.split()
                    }
                    textChanged -> earMotion.pop()
                }
            } else if (hadBadge && animate) {
                // Give its space to the text right away; the badge fades out over the text's end.
                setEarTakesSpace(false)
                earMotion.merge()
            } else if (!earMotion.isMerged || !animate) {
                appNotifCountBadge.visibility = View.GONE
                if (!isMorphVisualActive) earMotion.snapToRest()
            }
            applyEarMotion()
            ensureSpringLoopRunning()
        }

        private fun setEarTakesSpace(takesSpace: Boolean) {
            val params = appNotifCountBadge.layoutParams as? LinearLayout.LayoutParams ?: return
            val margin = if (takesSpace) appNotifBadgeGapPx else -appNotifCountBadge.width
            if (params.marginStart == margin) return
            params.marginStart = margin
            appNotifCountBadge.layoutParams = params
        }

        private fun mayAnimateEar(): Boolean =
            this === activeSlot &&
                isAttachedToWindow &&
                !isRenderNodeTransitionActive &&
                !ColorOsSpring.isAodFxSuspended(isInAodAppearance, aodProgressSpring.value)

        fun setEarMerged(merged: Boolean) {
            if (earMotion.isMerged == merged) return
            if (!mayAnimateEar()) {
                snapEarToRest()
                return
            }
            if (merged) earMotion.merge() else earMotion.split()
            ensureSpringLoopRunning()
        }

        fun snapEarToMerged() {
            earMotion.snapToMerged()
            applyEarMotion()
        }

        fun snapEarToRest() {
            earMotion.snapToRest()
            if ((lastBoundCard as? PillCard.AppNotifGroup)?.let { it.count < 2 } == true) {
                appNotifCountBadge.visibility = View.GONE
            }
            applyEarMotion()
        }

        private fun applyEarMotion() {
            appNotifCountBadge.translationX = earMotion.translationX
            appNotifCountBadge.scaleX = earMotion.scale
            appNotifCountBadge.scaleY = earMotion.scale
            appNotifCountBadge.alpha = earMotion.alpha
        }

        private fun bindNotifications(notif: PillCard.CollapsedNotifications) {
            val targetText = notif.labelText.ifBlank { "${notif.count}" }
            if (notifCountView.text?.toString() != targetText) {
                notifCountView.text = targetText
            }
            zenDotView.visibility = if (notif.isZenMode) View.VISIBLE else View.GONE
        }

        private fun computeDesiredWidth(card: PillCard): Int {
            val rawWidth = when (card) {
                is PillCard.Media -> {
                    val tW = mediaTitleView.paint.measureText(card.snapshot.displayTitle)
                    val sW = if (card.snapshot.displaySubtitle.isNotBlank()) {
                        mediaSubtitleView.paint.measureText(card.snapshot.displaySubtitle)
                    } else {
                        0f
                    }
                    val showEq = mediaEqualizerView.visibility == View.VISIBLE
                    val chrome = mediaChromeBaseWidthPx + if (showEq) mediaEqSizePx + mediaEqMarginEndPx else 0
                    chrome + ceil(maxOf(tW, sW)).toInt() + dp(4f).toInt()
                }
                is PillCard.FocusItem -> {
                    val hasAction = card.primaryAction?.hasTarget == true
                    val chrome = if (hasAction) focusChromeWithStopPx else focusChromeNoStopPx
                    val primaryW = if (card.showChronometer) {
                        val curTxt = if (card.isChronometerRunning) {
                            focusChronometerView.text?.toString().orEmpty()
                        } else {
                            card.pausedChronometerText
                                ?.trim()
                                ?.takeIf { it.isNotEmpty() && !it.contains("--") && it.any { ch -> ch.isDigit() } }
                                ?: "00:00"
                        }
                        maxOf(
                            focusChronometerView.paint.measureText("00:00"),
                            focusChronometerView.paint.measureText(curTxt)
                        )
                    } else {
                        focusTitleView.paint.measureText(focusTitleView.text?.toString().orEmpty())
                    }
                    val labelW = if (focusLabelView.visibility == View.VISIBLE) {
                        focusLabelView.paint.measureText(focusLabelView.text?.toString().orEmpty())
                    } else {
                        0f
                    }
                    val extraRightMargin = if (!hasAction) focusGapPx else 0
                    chrome + ceil(maxOf(primaryW, labelW)).toInt() + extraRightMargin + dp(4f).toInt()
                }
                is PillCard.AppNotifGroup -> {
                    val tW = appNotifTitleView.paint.measureText(card.latestTitle)
                    val pW = if (card.latestPreview.isNotBlank()) {
                        appNotifPreviewView.paint.measureText(card.latestPreview)
                    } else {
                        0f
                    }
                    val badgeW = if (card.count >= 2) {
                        val badgeText = if (card.count > 99) "99+" else card.count.toString()
                        val textW = ceil(appNotifCountBadge.paint.measureText(badgeText)).toInt()
                        appNotifBadgeGapPx + maxOf(appNotifBadgeMinSizePx, textW + appNotifBadgePadHPx * 2)
                    } else {
                        0
                    }
                    appNotifPadHPx * 2 + appNotifIconSizePx + appNotifGapPx +
                        ceil(maxOf(tW, pW)).toInt() + badgeW + dp(4f).toInt()
                }
                is PillCard.CollapsedNotifications -> {
                    val txt = notifCountView.text?.toString().orEmpty()
                    val tW = notifCountView.paint.measureText(txt)
                    val zenW = if (zenDotView.visibility == View.VISIBLE) zenGapPx + zenSizePx else 0
                    notifPadHPx * 2 + notifBadgeSizePx + notifGapPx + ceil(tW).toInt() + zenW + dp(4f).toInt()
                }
            }
            return rawWidth.coerceIn(minPillWidthPx, maxPillWidthPx)
        }

        fun updateMaxWidthConstraints() {
            notifCountView.maxWidth = (maxPillWidthPx - notifPadHPx * 2 - notifBadgeSizePx - notifGapPx)
                .coerceAtLeast(dp(64f).toInt())
        }

        fun recomputeDesiredWidth(card: PillCard?) {
            desiredWidthPx = if (card != null) {
                computeDesiredWidth(card)
            } else {
                desiredWidthPx.coerceIn(minPillWidthPx, maxPillWidthPx)
            }
        }

        fun setMarqueeSelected(selected: Boolean) {
            if (mediaTitleView.isSelected != selected) {
                mediaTitleView.isSelected = selected
            }
        }

        fun setEqualizerColor(color: Int) {
            mediaEqualizerDrawable.setBarColor(color)
        }

        fun setEqualizerVisible(visible: Boolean) {
            val target = if (visible) View.VISIBLE else View.GONE
            if (mediaEqualizerView.visibility != target) {
                mediaEqualizerView.visibility = target
            }
        }

        fun setEqualizerRunning(running: Boolean) {
            mediaEqualizerDrawable.setRunning(running && mediaEqualizerView.visibility == View.VISIBLE)
        }

        fun setChronometerRunning(shouldRun: Boolean) {
            val allow = shouldRun &&
                hasChronometerBound &&
                boundChronoShouldRun &&
                focusChronometerView.visibility == View.VISIBLE
            if (allow && !isChronoRunning) {
                focusChronometerView.start()
                isChronoRunning = true
            } else if (!allow && isChronoRunning) {
                focusChronometerView.stop()
                isChronoRunning = false
            }
        }

        fun setContentRevealAlpha(value: Float) {
            if (isOutgoingSlot || !slotAlphaSpring.isSettled) return
            val clamped = value.coerceIn(0f, 1f)
            if (abs(alpha - clamped) > 0.005f) {
                alpha = clamped
            }
        }

        fun hasActiveSpring(): Boolean {
            return !transXSpring.isSettled || !slotAlphaSpring.isSettled || !slotBlurSpring.isSettled ||
                !earMotion.isSettled
        }

        fun stepSprings(dtSeconds: Float): Boolean {
            var anyActive = false
            if (!transXSpring.isSettled) {
                val running = transXSpring.step(dtSeconds)
                translationX = transXSpring.value
                if (running) anyActive = true
            }
            if (!slotAlphaSpring.isSettled) {
                val running = slotAlphaSpring.step(dtSeconds)
                alpha = slotAlphaSpring.value.coerceIn(0f, 1f)
                if (!running && isOutgoingSlot && this@CardSlot === inactiveSlot && slotAlphaSpring.value <= 0.03f) {
                    visibility = View.GONE
                    translationX = 0f
                    alpha = 1.0f
                    isOutgoingSlot = false
                    clearBlurImmediately()
                } else if (running) {
                    anyActive = true
                }
            }
            if (!slotBlurSpring.isSettled) {
                val running = slotBlurSpring.step(dtSeconds)
                carouselBlurPx = if (!running && slotBlurSpring.value < MIN_NODE_BLUR_PX) {
                    0f
                } else {
                    slotBlurSpring.value.coerceIn(0f, MAX_SHELL_MORPH_BLUR_PX)
                }
                syncSlotRenderBlur()
                if (running) anyActive = true
            }
            if (!earMotion.isSettled) {
                if (earMotion.step(dtSeconds)) {
                    anyActive = true
                    applyEarMotion()
                } else if (earMotion.isMerged && !isMorphVisualActive) {
                    snapEarToRest()
                } else {
                    applyEarMotion()
                }
            }
            return anyActive
        }

        fun syncSlotRenderBlur() {
            val effectiveBlur = maxOf(morphBlurPx, carouselBlurPx).coerceIn(0f, MAX_SHELL_MORPH_BLUR_PX)
            lastAppliedRenderBlurStep = applyQuantizedViewBlur(this, effectiveBlur, lastAppliedRenderBlurStep)
        }

        fun cancelDragReturnForTouch() {
            transXSpring.snapTo(translationX)
            slotBlurSpring.snapTo(carouselBlurPx)
        }

        fun cancelCarouselSprings() {
            transXSpring.snapTo(transXSpring.value)
            slotAlphaSpring.snapTo(slotAlphaSpring.value)
            slotBlurSpring.snapTo(slotBlurSpring.value)
        }

        fun clearBlurImmediately() {
            slotBlurSpring.snapTo(0f)
            morphBlurPx = 0f
            carouselBlurPx = 0f
            if (lastAppliedRenderBlurStep != 0) {
                lastAppliedRenderBlurStep = 0
                setRenderEffect(null)
            }
        }

        fun setTextShadow(enabled: Boolean) {
            val radius = if (enabled) dp(1.5f) else 0f
            val color = if (enabled) 0x99000000.toInt() else Color.TRANSPARENT
            val offset = dp(0.5f)
            mediaTitleView.setShadowLayer(radius, 0f, offset, color)
            mediaSubtitleView.setShadowLayer(radius, 0f, offset, color)
            focusChronometerView.setShadowLayer(radius, 0f, offset, color)
            focusTitleView.setShadowLayer(radius, 0f, offset, color)
            focusLabelView.setShadowLayer(radius, 0f, offset, color)
            appNotifTitleView.setShadowLayer(radius, 0f, offset, color)
            appNotifPreviewView.setShadowLayer(radius, 0f, offset, color)
            appNotifCountBadge.setShadowLayer(radius, 0f, offset, color)
            notifCountView.setShadowLayer(radius, 0f, offset, color)
        }

        fun stopChronometer() {
            if (isChronoRunning) {
                focusChronometerView.stop()
                isChronoRunning = false
            }
        }

        fun refreshChronometerBase() {
            if (hasChronometerBound && boundChronoShouldRun && focusChronometerView.visibility == View.VISIBLE) {
                focusChronometerView.base = boundChronoBaseElapsed
            }
        }

        fun refreshLiveChronometerNow(): Boolean {
            if (!hasChronometerBound || !boundChronoShouldRun || focusChronometerView.visibility != View.VISIBLE) {
                return false
            }
            focusChronometerView.isCountDown = boundChronoIsCountDown
            focusChronometerView.base = boundChronoBaseElapsed
            val nowElapsed = SystemClock.elapsedRealtime()
            val deltaMs = if (boundChronoIsCountDown) {
                boundChronoBaseElapsed - nowElapsed
            } else {
                nowElapsed - boundChronoBaseElapsed
            }
            val liveText = formatChronometerDuration(deltaMs)
            if (focusChronometerView.text?.toString() != liveText) {
                focusChronometerView.text = liveText
            }
            val boundCard = lastBoundCard ?: return false
            val newW = computeDesiredWidth(boundCard)
            if (newW != desiredWidthPx) {
                desiredWidthPx = newW
                measure(
                    MeasureSpec.makeMeasureSpec(newW, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(capsuleHeightPx, MeasureSpec.EXACTLY)
                )
                layout(0, 0, newW, capsuleHeightPx)
                return true
            }
            return false
        }
    }

    companion object {
        private val SUBTITLE_TEXT_COLOR = Color.argb(199, 255, 255, 255) // 78% white alpha

        // ColorOS 17 Tactile press scale (ExtStateAnimParams.CommonParams.TOUCH_SCALE)
        private const val TOUCH_SCALE = 0.92f
        private const val PULL_UP_COMMIT_DP = 44f
        private const val PULL_UP_COMMIT_VEL_PX_S = -1000f

        // Collapse morph (Cards -> Pill — Elastic Jelly Squash & Stretch)
        private const val COLLAPSE_START_SCALE_X = 1.28f
        private const val COLLAPSE_START_SCALE_Y = 0.78f
        private const val COLLAPSE_TRANS_Y_STIFFNESS = 175f
        private const val COLLAPSE_TRANS_Y_DAMPING = 0.62f
        private const val COLLAPSE_SCALE_STIFFNESS = 175f
        private const val COLLAPSE_SCALE_DAMPING = 0.62f
        private const val COLLAPSE_ALPHA_STIFFNESS = 320f
        private const val COLLAPSE_ALPHA_DAMPING = 0.92f

        // Expand morph (Pill -> Cards — Fast 190ms Wave Launch)
        private const val EXPAND_END_SCALE_X = 1.30f
        private const val EXPAND_END_SCALE_Y = 1.22f
        private const val EXPAND_MOTION_STIFFNESS = 320f
        private const val EXPAND_MOTION_DAMPING = 0.80f
        private const val EXPAND_ALPHA_STIFFNESS = 780f
        private const val EXPAND_ALPHA_DAMPING = 0.95f

        // Vertical drag return spring
        private const val DRAG_RETURN_STIFFNESS = 380f
        private const val DRAG_RETURN_DAMPING = 0.84f

        // Dynamic width morph bounds (never exceeds 86% screen width)

        fun computeCapsuleHeightPx(config: HyperPillConfig, density: Float): Int =
            (config.pillHeightDp * density).roundToInt()

        private const val MIN_RESTING_TOP_FRACTION = 0.375f

        fun computeMinWidthPx(config: HyperPillConfig, density: Float): Int =
            (config.pillMinWidthDp * density).roundToInt()

        private const val APPEAR_WIDTH_START_RATIO = 0.78f
        private const val APPEAR_WIDTH_MIN_RATIO = 0.72f
        private const val WIDTH_OVERSHOOT_ALLOWANCE_RATIO = 1.10f
        private const val OUTER_CONTAINER_HEADROOM_RATIO = 1.12f

        // Horizontal Carousel Drag + Rubber-Band + Velocity Transfer (ColorOS 17 HScroll / KEYGUARD)
        private const val RUBBER_BAND_MAX_DIST_RATIO = 0.16f
        private const val INNER_RUBBER_BAND_RATIO = 0.21f
        private const val INNER_RUBBER_BAND_MAX_DP = 15f
        private const val DRAG_LINEAR_CAP_RATIO = 0.45f
        private const val DRAG_TAIL_MAX_DIST_RATIO = 0.20f
        private const val H_SWITCH_DIST_RATIO = 0.28f
        private const val H_SWITCH_VEL_THRESHOLD_PX_S = 800f
        private const val H_SWITCH_OPPOSING_VEL_PX_S = 400f
        private const val MAX_TRACKED_VELOCITY_PX_S = 6000f
        private const val MAX_SPRING_VELOCITY_TRANSFER_PX_S = 2400f
        private const val MAX_INCOMING_VEL_TRANSFER_PX_S = 900f

        // Hit-test vertical padding only (strictly ZERO horizontal padding outside visible shell)
        /** Top of the layout from getLocationOnScreen, which includes the view's own translation and scale. */
        internal fun layoutScreenTop(locationY: Float, translationY: Float, pivotY: Float, scaleY: Float): Float =
            locationY - translationY - pivotY * (1f - scaleY)

        internal const val VERTICAL_TOUCH_PAD_DP = PillPlacementResolver.TOUCH_PAD_DP

        // 120Hz RenderNode blur-slide optimization (quantized 1.0px steps, cleared when < 0.8px)
        private const val BLUR_SETTLE_STIFFNESS = 360f
        private const val BLUR_SETTLE_DAMPING = 0.88f
        internal const val BLUR_SLIDE_DISTANCE_DP = 12f
        internal const val MAX_BLUR_SLIDE_OFFSET_DP = 12f
        internal const val MAX_INITIAL_OUTGOING_OFFSET_DP = 12f
        internal const val MAX_NODE_BLUR_PX_INT = 8
        internal const val OUTGOING_MAX_BLUR_PX = 8f
        internal const val INCOMING_MAX_BLUR_PX = 6f
        private const val MIN_NODE_BLUR_PX = 0.8f
        private const val MAX_SHELL_MORPH_BLUR_PX = 8f
        private const val COLLAPSE_START_BLUR_PX = 8f
        private const val EXPAND_END_BLUR_PX = 8f

        internal fun formatChronometerDuration(deltaMs: Long): String {
            val totalSeconds = (deltaMs / 1000L).coerceAtLeast(0L)
            val hours = totalSeconds / 3600L
            val minutes = (totalSeconds % 3600L) / 60L
            val seconds = totalSeconds % 60L
            return if (hours > 0L) {
                String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
            } else {
                String.format(Locale.US, "%02d:%02d", minutes, seconds)
            }
        }

        /** The capsule takes touches during a morph, so a button that can be seen must work as one. */
        internal fun areActionButtonsLive(isMorphing: Boolean, contentAlpha: Float): Boolean =
            !isMorphing || contentAlpha >= 0.5f

        internal fun isPointInPillVisualBounds(
            x: Float,
            y: Float,
            visualLeft: Float,
            visualRight: Float,
            visualTop: Float,
            visualBottom: Float,
            verticalPadPx: Float
        ): Boolean {
            if (visualRight <= visualLeft || visualBottom <= visualTop) return false
            val padY = verticalPadPx.coerceAtLeast(0f)
            return x >= visualLeft && x <= visualRight &&
                y >= (visualTop - padY) && y <= (visualBottom + padY)
        }

        internal fun lerp(start: Float, end: Float, fraction: Float): Float =
            start + (end - start) * fraction

        internal fun slideBoundary(width: Float, outgoing: Float, incoming: Float, fromRight: Boolean): Float {
            val sum = outgoing + incoming
            if (sum <= 0f) return 0f
            return width * (if (fromRight) outgoing else incoming) / sum
        }

        internal fun computeOutgoingAlpha(p: Float): Float =
            (1f - (p.coerceIn(0f, 1f) / 0.50f)).coerceIn(0f, 1f)

        internal fun computeIncomingAlpha(p: Float): Float =
            ((p.coerceIn(0f, 1f) - 0.12f) / 0.58f).coerceIn(0f, 1f)

        internal fun computeOutgoingScale(p: Float): Float =
            lerp(1.0f, 0.90f, p.coerceIn(0f, 1f))

        internal fun computeIncomingScale(p: Float): Float =
            lerp(1.06f, 1.0f, p.coerceIn(0f, 1f))

        internal fun computeOutgoingBlurPx(p: Float): Float =
            ((p.coerceIn(0f, 1f) / 0.50f).coerceIn(0f, 1f)) * OUTGOING_MAX_BLUR_PX

        internal fun computeIncomingBlurPx(p: Float): Float =
            (1f - p.coerceIn(0f, 1f)) * INCOMING_MAX_BLUR_PX

        internal fun clampInitialOutgoingOffsetPx(rawOffsetPx: Float, maxOffsetPx: Float): Float =
            rawOffsetPx.coerceIn(-maxOffsetPx, maxOffsetPx)

        internal fun computeOutgoingSlideOffsetPx(
            startX: Float,
            fromRight: Boolean,
            p: Float,
            maxSlidePx: Float
        ): Float {
            val safeMax = maxSlidePx.coerceAtLeast(0f)
            val clampedStart = startX.coerceIn(-safeMax, safeMax)
            val targetX = if (fromRight) -safeMax else safeMax
            return lerp(clampedStart, targetX, p.coerceIn(0f, 1f)).coerceIn(-safeMax, safeMax)
        }

        internal fun computeIncomingSlideOffsetPx(
            fromRight: Boolean,
            p: Float,
            maxSlidePx: Float
        ): Float {
            val safeMax = maxSlidePx.coerceAtLeast(0f)
            val startX = if (fromRight) safeMax else -safeMax
            return lerp(startX, 0f, p.coerceIn(0f, 1f)).coerceIn(-safeMax, safeMax)
        }

        internal fun computeCenteredNodeDrawX(
            currentCapsuleWidthPx: Float,
            recordedWidthPx: Float,
            slideOffsetPx: Float
        ): Float = (currentCapsuleWidthPx - recordedWidthPx) * 0.5f + slideOffsetPx

        // Unified postOnAnimation frame dt bounds
        private const val DEFAULT_FRAME_DT_SECONDS = 1f / 120f
        private const val MIN_FRAME_DT_SECONDS = 0.0005f

        private const val DOTS_FADE_IN_MS = 140L
        private const val DOTS_FADE_OUT_MS = 260L
        private const val DOTS_AUTO_HIDE_DELAY_MS = 1800L
        private const val MAX_DOTS = 8
    }
}
