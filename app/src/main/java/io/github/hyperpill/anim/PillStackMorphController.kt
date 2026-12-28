package io.github.hyperpill.anim

import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import io.github.hyperpill.model.PillConstants
import io.github.hyperpill.model.PillPlacementResolver
import io.github.hyperpill.model.PillPlacementResult
import io.github.hyperpill.util.HyperLogger
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-Kotlin rectangle avoiding `android.graphics.RectF` stubs under JVM unit tests.
 */
data class MorphBounds(
    var left: Float = 0f,
    var top: Float = 0f,
    var right: Float = 0f,
    var bottom: Float = 0f
) {
    val width: Float get() = max(0f, right - left)
    val height: Float get() = max(0f, bottom - top)
    val centerX: Float get() = (left + right) * 0.5f
    val centerY: Float get() = (top + bottom) * 0.5f

    fun set(l: Float, t: Float, r: Float, b: Float) {
        left = l
        top = t
        right = r
        bottom = b
    }

    fun copyFrom(other: MorphBounds) {
        left = other.left
        top = other.top
        right = other.right
        bottom = other.bottom
    }
}

/**
 * Lightweight interface decoupling [PillStackMorphController] from `HyperPillView` internals.
 */
interface MorphShellHost {
    val capsuleHeightPx: Int
    val targetMorphPillWidthPx: Int
    fun readRestingPillScreenBounds(outBounds: MorphBounds): Boolean = false
    fun applyCapsuleMorph(
        offsetX: Float,
        offsetY: Float,
        widthPx: Float,
        heightPx: Float,
        cornerRadiusPx: Float,
        shellAlpha: Float,
        contentAlpha: Float
    )
    fun clearMorphVisualState(settledVisible: Boolean = false)
    fun scheduleMorphFrame(runnable: Runnable)
    fun cancelMorphFrame(runnable: Runnable)
}

/**
 * Descriptor passed once at morph/scrub start to populate pre-allocated [MorphCardSlot]s.
 */
class MorphCardInput(
    val outerRow: View,
    val cardView: View,
    val translationTargets: List<View> = emptyList(),
    val scaleCompensatedTranslation: Boolean = false,
    val visibleWidthPx: Int,
    val visibleHeightPx: Int,
    val screenTopPx: Float,
    val isMediaHeader: Boolean = false
)

/**
 * Interactive 2-way Swipe Scrubbing & ColorOS 17 Container Morphing coordinator (Pill ↔ Stack).
 *
 * Performance & HyperOS safety invariants:
 * - Zero `RenderEffect.createBlurEffect` on NSSL cards or `MiuiMediaHeaderView`.
 * - Zero `View.draw(Canvas)` bitmap captures.
 * - Never modifies `outerRow.translationY` (managed by HyperOS `SSAInj.updateChild2`).
 *   The NSSL container sinks as a whole; a row that must sink less is held back by its `pivotY`.
 * - Zero heap allocations and zero `getLocationOnScreen()` calls inside the 120Hz tick.
 */
class PillStackMorphController(
    private val listener: Listener,
    private val timeProviderNs: NanoClock = NanoClock { SystemClock.elapsedRealtimeNanos() }
) {
    fun interface NanoClock {
        operator fun invoke(): Long
    }

    enum class MorphState {
        IDLE_PILL,
        IDLE_STACK,
        SCRUBBING_FROM_STACK,
        SCRUBBING_FROM_PILL,
        SETTLING_TO_PILL,
        SETTLING_TO_STACK
    }

    interface Listener {
        fun onCommitCollapseBackend()
        fun onSettledToPill()
        fun onSettledToStack()
        fun onRequestUpdateClipping(outerRow: View)
        fun onRestoreMediaViewTree(mediaHeader: View) {}
        fun onMorphStateChanged(active: Boolean, state: MorphState)
        fun onMorphProgressChanged(progress: Float) {}
        fun isMorphableStackChild(view: View): Boolean = false
        fun isMediaHeaderView(view: View): Boolean = false
    }

    private class MorphCardSlot {
        var outerRowRef: WeakReference<View>? = null
        var cardViewRef: WeakReference<View>? = null
        val translationTargetRefs = ArrayList<WeakReference<View>>(6)
        var scaleCompensatedTranslation: Boolean = false
        var isMediaHeader: Boolean = false
        var outerClipOwnerRef: WeakReference<ViewGroup>? = null
        var savedClipChildren: Boolean = true
        var savedClipToPadding: Boolean = true
        var hasSavedClipFlags: Boolean = false
        var visibleWidthPx: Int = 0
        var visibleHeightPx: Int = 0

        fun clear() {
            outerRowRef = null
            cardViewRef = null
            translationTargetRefs.clear()
            scaleCompensatedTranslation = false
            isMediaHeader = false
            outerClipOwnerRef = null
            savedClipChildren = true
            savedClipToPadding = true
            hasSavedClipFlags = false
            visibleWidthPx = 0
            visibleHeightPx = 0
        }
    }

    var state: MorphState = MorphState.IDLE_PILL
        private set

    /** Unified morph progress: `0f = Pill`, `1f = Stack`. */
    var morphProgress: Float = 0f
        private set

    val currentProgress: Float
        get() = morphProgress

    val isActive: Boolean
        get() = state != MorphState.IDLE_PILL && state != MorphState.IDLE_STACK

    val isSettling: Boolean
        get() = state == MorphState.SETTLING_TO_PILL || state == MorphState.SETTLING_TO_STACK

    val canReverseToStack: Boolean
        get() = state == MorphState.SETTLING_TO_PILL && !collapseBackendCommitted

    val shouldDeferCardSuppression: Boolean
        get() = isActive && !(state == MorphState.SETTLING_TO_PILL && collapseBackendCommitted)

    // Unified physics springs (pure Kotlin, 120Hz analytical solver)
    val progressSpring = Spring1D(0f, ColorOsSpring.MORPH_COLLAPSE_PROGRESS, valueThreshold = 0.002f)
    val morphWidthSpring = Spring1D(0f, ColorOsSpring.MORPH_WIDTH, valueThreshold = 0.5f)
    val morphHeightSpring = Spring1D(0f, ColorOsSpring.MORPH_HEIGHT, valueThreshold = 0.5f)
    val morphCornerSpring = Spring1D(0f, ColorOsSpring.MORPH_CORNER, valueThreshold = 0.25f)
    val morphYSpring = Spring1D(0f, ColorOsSpring.MORPH_TRANSLATION_Y, valueThreshold = 0.5f)
    val cardSprings: Array<Spring1D> = Array(MAX_INDEPENDENT_CARDS) {
        Spring1D(1f, ColorOsSpring.MORPH_EXPAND_PROGRESS, valueThreshold = 0.002f)
    }

    // Geometry bounds (pure Kotlin primitives, zero RectF stubs on JVM tests)
    val pillBounds = MorphBounds()
    val anchorBounds = MorphBounds()
    val shellTargetBounds = MorphBounds()
    private val capsuleBounds = MorphBounds()
    /** Progress at which a landing starts pulling the capsule onto the pill. See [landingWeight]. */
    private var landingBlendStart = COLLAPSE_CONTENT_FULL_AT
    private var wasNearRestingStack = false
    private val clipScratch = android.graphics.Rect()
    private var pillCornerPx: Float = 78f
    private var anchorCornerPx: Float = 72f
    private var usingFallbackAnchor: Boolean = false

    // Runtime view references (WeakReference only, never leak SystemUI views)
    private var hostRef: WeakReference<MorphShellHost>? = null
    private var nsslViewRef: WeakReference<View>? = null
    private var savedNsslTranslationY: Float = 0f
    private var hasSavedNsslTranslationY: Boolean = false
    var currentNsslSinkOffsetPx: Float = 0f
        private set
    private val cardSlots = Array(MAX_CARD_SLOTS) { MorphCardSlot() }
    private val touchedCardViews: MutableSet<View> = Collections.newSetFromMap(WeakHashMap())
    private var activeCardCount: Int = 0
    private var nsslScreenTopPx: Float = 0f
    private var currentDensity: Float = 3.0f
    private var currentScreenWidthPx: Int = PillPlacementResolver.DEFAULT.screenWidthPx
    /** Where the pill rests on this device and what it must keep clear of. */
    var placement: PillPlacementResult = PillPlacementResolver.DEFAULT
    private var currentShrunkMinY: Float = PillConstants.SHRUNK_CLOCK_MIN_NOTIF_Y_DEFAULT

    // Scrub & commit bookkeeping
    private var scrubStartProgress: Float = 1f
    private var stackOverDragRubberX: Float = 0f
    private var stackOverDragRubberY: Float = 0f
    private var collapseBackendCommitted: Boolean = false
    private var useCollapseCurves: Boolean = true
    private var hasNotifiedActive: Boolean = false

    // Single postOnAnimation frame loop
    private var frameLoopScheduled: Boolean = false
    private var lastFrameNs: Long = 0L
    private val frameRunnable = object : Runnable {
        override fun run() {
            frameLoopScheduled = false
            if (!isActive) {
                lastFrameNs = 0L
                return
            }
            val nowNs = timeProviderNs()
            val dt = if (lastFrameNs == 0L) {
                DEFAULT_FRAME_DT_SECONDS
            } else {
                ((nowNs - lastFrameNs) * 1e-9f).coerceIn(MIN_FRAME_DT_SECONDS, ColorOsSpring.MAX_DT_SECONDS)
            }
            lastFrameNs = nowNs
            onAnimationTick(dt)
        }
    }

    // -------------------------------------------------------------------------
    // Pure Physics API (shared directly between 120Hz runtime and JVM unit tests)
    // -------------------------------------------------------------------------
    fun configureGeometry(
        pill: MorphBounds,
        anchor: MorphBounds,
        pillCorner: Float,
        anchorCorner: Float,
        cardCount: Int,
        initialProgress: Float,
        density: Float = currentDensity
    ) {
        currentDensity = density.coerceAtLeast(1f)
        pillBounds.copyFrom(pill)
        anchorBounds.copyFrom(anchor)
        pillCornerPx = max(0f, pillCorner)
        anchorCornerPx = max(0f, anchorCorner)
        activeCardCount = cardCount.coerceIn(0, MAX_CARD_SLOTS)
        updateShellTargetBounds()

        val p = initialProgress.coerceIn(0f, 1f)
        morphProgress = p
        progressSpring.snapTo(p)
        morphWidthSpring.snapTo(lerp(pillBounds.width, shellTargetBounds.width, p))
        morphHeightSpring.snapTo(lerp(pillBounds.height, shellTargetBounds.height, p))
        morphCornerSpring.snapTo(lerp(pillCornerPx, anchorCornerPx, p))
        morphYSpring.snapTo(lerp(pillBounds.centerY, shellTargetBounds.centerY, p))
        for (i in 0 until MAX_INDEPENDENT_CARDS) {
            cardSprings[i].snapTo(p)
        }
        state = if (p >= 0.5f) MorphState.IDLE_STACK else MorphState.IDLE_PILL
        useCollapseCurves = p >= 0.5f
    }

    fun animateToStack(initialVelocityProgress: Float = 0f, keepCollapseCurves: Boolean = false) {
        val velP = if (initialVelocityProgress.isFinite()) initialVelocityProgress else 0f
        val preserveVelocity = isSettling
        val wasActive = isActive
        stackOverDragRubberX = 0f
        stackOverDragRubberY = 0f
        collapseBackendCommitted = false
        if (!preserveVelocity) useCollapseCurves = keepCollapseCurves
        updateShellTargetBounds()
        setState(MorphState.SETTLING_TO_STACK)

        if (preserveVelocity) progressSpring.setTarget(1f, ColorOsSpring.MORPH_EXPAND_PROGRESS)
        else progressSpring.setTargetWithVelocity(1f, velP, ColorOsSpring.MORPH_EXPAND_PROGRESS)
        if (!wasActive) {
            morphWidthSpring.setTargetWithVelocity(
                shellTargetBounds.width,
                velP * (shellTargetBounds.width - pillBounds.width),
                ColorOsSpring.MORPH_WIDTH
            )
            morphHeightSpring.setTargetWithVelocity(
                shellTargetBounds.height,
                velP * (shellTargetBounds.height - pillBounds.height),
                ColorOsSpring.MORPH_HEIGHT
            )
            morphCornerSpring.setTargetWithVelocity(
                anchorCornerPx,
                velP * (anchorCornerPx - pillCornerPx),
                ColorOsSpring.MORPH_CORNER
            )
            morphYSpring.setTargetWithVelocity(
                shellTargetBounds.centerY,
                velP * (shellTargetBounds.centerY - pillBounds.centerY),
                ColorOsSpring.MORPH_TRANSLATION_Y
            )
        } else {
            // Interruptible retarget: preserve exact current values & velocities
            morphWidthSpring.setTarget(shellTargetBounds.width, ColorOsSpring.MORPH_WIDTH)
            morphHeightSpring.setTarget(shellTargetBounds.height, ColorOsSpring.MORPH_HEIGHT)
            morphCornerSpring.setTarget(anchorCornerPx, ColorOsSpring.MORPH_CORNER)
            morphYSpring.setTarget(shellTargetBounds.centerY, ColorOsSpring.MORPH_TRANSLATION_Y)
        }

        val independentCount = min(max(1, activeCardCount), MAX_INDEPENDENT_CARDS)
        for (i in 0 until MAX_INDEPENDENT_CARDS) {
            val spec = ColorOsSpring.sinkingCardSpec(
                index = min(i, independentCount - 1),
                totalCount = independentCount,
                collapsing = false
            )
            if (preserveVelocity) cardSprings[i].setTarget(1f, spec)
            else cardSprings[i].setTargetWithVelocity(1f, velP, spec)
        }
    }

    fun animateToPill(initialVelocityProgress: Float = 0f, usePullCancelSpring: Boolean = false) {
        val velP = if (initialVelocityProgress.isFinite()) initialVelocityProgress else 0f
        val preserveVelocity = isSettling
        val wasActive = isActive
        stackOverDragRubberX = 0f
        stackOverDragRubberY = 0f
        if (!preserveVelocity && state != MorphState.SCRUBBING_FROM_STACK) useCollapseCurves = true
        updateShellTargetBounds()
        setState(MorphState.SETTLING_TO_PILL)

        val progressSpec = if (usePullCancelSpring) {
            ColorOsSpring.H_SCROLL
        } else {
            ColorOsSpring.MORPH_COLLAPSE_PROGRESS
        }
        val widthSpec = if (usePullCancelSpring) ColorOsSpring.H_SCROLL else ColorOsSpring.MORPH_WIDTH
        val heightSpec = if (usePullCancelSpring) ColorOsSpring.H_SCROLL else ColorOsSpring.MORPH_HEIGHT
        val cornerSpec = if (usePullCancelSpring) ColorOsSpring.H_SCROLL else ColorOsSpring.MORPH_CORNER
        val ySpec = if (usePullCancelSpring) ColorOsSpring.H_SCROLL else ColorOsSpring.MORPH_TRANSLATION_Y

        if (preserveVelocity) progressSpring.setTarget(0f, progressSpec)
        else progressSpring.setTargetWithVelocity(0f, velP, progressSpec)
        if (!wasActive) {
            morphWidthSpring.setTargetWithVelocity(
                pillBounds.width,
                velP * (shellTargetBounds.width - pillBounds.width),
                widthSpec
            )
            morphHeightSpring.setTargetWithVelocity(
                pillBounds.height,
                velP * (shellTargetBounds.height - pillBounds.height),
                heightSpec
            )
            morphCornerSpring.setTargetWithVelocity(
                pillCornerPx,
                velP * (anchorCornerPx - pillCornerPx),
                cornerSpec
            )
            morphYSpring.setTargetWithVelocity(
                pillBounds.centerY,
                velP * (shellTargetBounds.centerY - pillBounds.centerY),
                ySpec
            )
        } else {
            // Interruptible retarget: preserve exact current values & velocities
            morphWidthSpring.setTarget(pillBounds.width, widthSpec)
            morphHeightSpring.setTarget(pillBounds.height, heightSpec)
            morphCornerSpring.setTarget(pillCornerPx, cornerSpec)
            morphYSpring.setTarget(pillBounds.centerY, ySpec)
        }

        val independentCount = min(max(1, activeCardCount), MAX_INDEPENDENT_CARDS)
        for (i in 0 until MAX_INDEPENDENT_CARDS) {
            val spec = ColorOsSpring.sinkingCardSpec(
                index = min(i, independentCount - 1),
                totalCount = independentCount,
                collapsing = true
            )
            if (preserveVelocity) cardSprings[i].setTarget(0f, spec)
            else cardSprings[i].setTargetWithVelocity(0f, velP, spec)
        }
    }

    /**
     * Advances all morph springs by `dtSeconds`. Returns `true` if any spring is still moving.
     */
    fun stepPhysics(dtSeconds: Float): Boolean {
        val rProg = progressSpring.step(dtSeconds)
        val rW = morphWidthSpring.step(dtSeconds)
        val rH = morphHeightSpring.step(dtSeconds)
        val rC = morphCornerSpring.step(dtSeconds)
        val rY = morphYSpring.step(dtSeconds)
        var rCards = false
        val cardCount = min(activeCardCount, MAX_INDEPENDENT_CARDS)
        for (i in 0 until cardCount) {
            if (cardSprings[i].step(dtSeconds)) rCards = true
        }
        morphProgress = progressSpring.value.coerceIn(0f, 1f)
        return rProg || rW || rH || rC || rY || rCards
    }

    // -------------------------------------------------------------------------
    // Interactive Runtime Scrubbing & Morph Entry Points
    // -------------------------------------------------------------------------
    /** A direction change before NUMBER commits must not release or recapture the stack. */
    fun reverseToStack() {
        if (!canReverseToStack) return
        animateToStack()
        startFrameLoop()
    }

    fun catchExpandingStack() {
        if (state != MorphState.SETTLING_TO_STACK) return
        scrubStartProgress = morphProgress
        setState(MorphState.SCRUBBING_FROM_STACK)
        onStackScrubMove(0f)
    }

    fun beginStackScrub(
        host: MorphShellHost,
        cards: List<MorphCardInput>,
        nsslScreenTop: Float,
        screenWidthPx: Int,
        density: Float,
        shrunkMinY: Float,
        nsslView: View? = null
    ) {
        hostRef = WeakReference(host)
        currentDensity = density.coerceAtLeast(1f)
        currentScreenWidthPx = screenWidthPx.coerceAtLeast(1)
        currentShrunkMinY = shrunkMinY
        nsslScreenTopPx = nsslScreenTop

        val catchingMidFlight = isActive
        scrubStartProgress = if (catchingMidFlight) morphProgress else 1f
        collapseBackendCommitted = false
        useCollapseCurves = true
        stackOverDragRubberX = 0f
        stackOverDragRubberY = 0f

        captureNsslView(nsslView, catchingMidFlight)
        computePillBounds(host)
        replaceCardSlots(cards)
        resolveAnchorBounds(cards, expanding = false)
        adoptLiveNsslChildrenIfNeeded()

        if (!catchingMidFlight) {
            morphProgress = 1f
            progressSpring.snapTo(1f)
            morphWidthSpring.snapTo(shellTargetBounds.width)
            morphHeightSpring.snapTo(shellTargetBounds.height)
            morphCornerSpring.snapTo(anchorCornerPx)
            morphYSpring.snapTo(shellTargetBounds.centerY)
            for (i in 0 until MAX_INDEPENDENT_CARDS) {
                cardSprings[i].snapTo(1f)
            }
        }
        setState(MorphState.SCRUBBING_FROM_STACK)
        applyMorphFrameToViews()
        listener.onMorphProgressChanged(morphProgress)
        startFrameLoop()
    }

    fun onStackScrubMove(dyPx: Float) {
        if (state != MorphState.SCRUBBING_FROM_STACK) return
        val fullRangePx = STACK_SCRUB_FULL_RANGE_DP * currentDensity
        val rawProgress = scrubStartProgress - (dyPx / fullRangePx)
        val targetP = rawProgress.coerceIn(0f, 1f)

        val overDrag = dyPx - fullRangePx * scrubStartProgress
        if (overDrag > 0f) {
            val rubber = ColorOsSpring.rubberBand(
                offset = overDrag,
                ratio = 0.45f,
                maxDist = 14f * currentDensity
            )
            stackOverDragRubberX = rubber * 0.90f
            stackOverDragRubberY = -rubber * 0.35f
        } else {
            stackOverDragRubberX = 0f
            stackOverDragRubberY = 0f
        }

        val targetW = (lerp(pillBounds.width, shellTargetBounds.width, targetP) + stackOverDragRubberX)
            .coerceIn(1f, max(currentScreenWidthPx.toFloat(), max(pillBounds.width, shellTargetBounds.width)))
        val targetH = (lerp(pillBounds.height, shellTargetBounds.height, targetP) + stackOverDragRubberY)
            .coerceIn(pillBounds.height * 0.72f, max(pillBounds.height, shellTargetBounds.height) * 1.15f)
        val targetCorner = lerp(pillCornerPx, anchorCornerPx, targetP)
            .coerceIn(0f, min(targetW, targetH) * 0.5f)
        val rawCenterY = lerp(pillBounds.centerY, shellTargetBounds.centerY, targetP)
        val targetCenterY = clampShellCenterY(rawCenterY, targetH)

        progressSpring.setTarget(targetP, ColorOsSpring.DRAG_SCRUB_FOLLOW)
        morphWidthSpring.setTarget(targetW, ColorOsSpring.DRAG_SCRUB_FOLLOW)
        morphHeightSpring.setTarget(targetH, ColorOsSpring.DRAG_SCRUB_FOLLOW)
        morphCornerSpring.setTarget(targetCorner, ColorOsSpring.DRAG_SCRUB_FOLLOW)
        morphYSpring.setTarget(targetCenterY, ColorOsSpring.DRAG_SCRUB_FOLLOW)
        for (i in 0 until MAX_INDEPENDENT_CARDS) {
            cardSprings[i].setTarget(targetP, ColorOsSpring.DRAG_SCRUB_FOLLOW)
        }
        startFrameLoop()
    }

    fun commitCollapseToPill(vyPxPerSec: Float) {
        if (state == MorphState.IDLE_PILL) return
        if (state == MorphState.SETTLING_TO_PILL) {
            if (morphProgress <= NEAR_PILL_COMMIT_PROGRESS) commitCollapseBackendNow()
            return
        }
        val fullRangePx = (STACK_SCRUB_FULL_RANGE_DP * currentDensity).coerceAtLeast(1f)
        val velP = -(vyPxPerSec / fullRangePx).coerceIn(-10f, 12f)
        animateToPill(velP, usePullCancelSpring = false)
        if (morphProgress <= NEAR_PILL_COMMIT_PROGRESS && !collapseBackendCommitted) {
            commitCollapseBackendNow()
        }
        startFrameLoop()
    }

    fun cancelScrubBackToStack(vyPxPerSec: Float) {
        if (state == MorphState.IDLE_STACK || state == MorphState.SETTLING_TO_STACK) return
        val fullRangePx = (STACK_SCRUB_FULL_RANGE_DP * currentDensity).coerceAtLeast(1f)
        val velP = -(vyPxPerSec / fullRangePx).coerceIn(-8f, 8f)
        animateToStack(velP, keepCollapseCurves = useCollapseCurves)
        startFrameLoop()
    }

    fun onPillPullUpMove(
        host: MorphShellHost,
        dyPx: Float,
        screenWidthPx: Int,
        density: Float,
        shrunkMinY: Float
    ) {
        if (state != MorphState.SCRUBBING_FROM_PILL) {
            hostRef = WeakReference(host)
            currentDensity = density.coerceAtLeast(1f)
            currentScreenWidthPx = screenWidthPx.coerceAtLeast(1)
            currentShrunkMinY = shrunkMinY
            val catchingMidFlight = isActive
            scrubStartProgress = if (catchingMidFlight) morphProgress else 0f
            collapseBackendCommitted = false
            useCollapseCurves = false
            computePillBounds(host)
            if (!catchingMidFlight) {
                morphProgress = 0f
                progressSpring.snapTo(0f)
                morphWidthSpring.snapTo(pillBounds.width)
                morphHeightSpring.snapTo(pillBounds.height)
                morphCornerSpring.snapTo(pillCornerPx)
                morphYSpring.snapTo(pillBounds.centerY)
                val marginH = FALLBACK_MARGIN_H_DP * currentDensity
                val fallbackTop = shrunkMinY
                anchorBounds.set(
                    marginH,
                    fallbackTop,
                    currentScreenWidthPx - marginH,
                    fallbackTop + FALLBACK_CARD_HEIGHT_DP * currentDensity
                )
                anchorCornerPx = STACK_CARD_CORNER_DP * currentDensity
                updateShellTargetBounds()
                for (i in 0 until MAX_INDEPENDENT_CARDS) {
                    cardSprings[i].snapTo(0f)
                }
            }
            setState(MorphState.SCRUBBING_FROM_PILL)
            listener.onMorphProgressChanged(morphProgress)
        }

        updatePillPullUp(dyPx)
    }

    fun updatePillPullUp(dyPx: Float) {
        if (state != MorphState.SCRUBBING_FROM_PILL) return
        val pullPx = (-dyPx).coerceAtLeast(0f)
        val maxLiftPx = PILL_PULL_UP_MAX_LIFT_DP * currentDensity
        val liftPx = ColorOsSpring.rubberBand(
            offset = pullPx,
            ratio = ColorOsSpring.DEFAULT_RUBBER_BAND_RATIO,
            maxDist = maxLiftPx
        )
        val preProgress = (scrubStartProgress + (liftPx / maxLiftPx) * 0.14f).coerceIn(0f, 1f)
        val targetW = lerp(pillBounds.width, shellTargetBounds.width, preProgress)
        val targetH = lerp(pillBounds.height, shellTargetBounds.height, preProgress)
        val targetCorner = lerp(pillCornerPx, anchorCornerPx, preProgress)
        val targetCenterY = clampShellCenterY(pillBounds.centerY - liftPx, targetH)

        progressSpring.setTarget(preProgress, ColorOsSpring.DRAG_SCRUB_FOLLOW)
        morphWidthSpring.setTarget(targetW, ColorOsSpring.DRAG_SCRUB_FOLLOW)
        morphHeightSpring.setTarget(targetH, ColorOsSpring.DRAG_SCRUB_FOLLOW)
        morphCornerSpring.setTarget(targetCorner, ColorOsSpring.DRAG_SCRUB_FOLLOW)
        morphYSpring.setTarget(targetCenterY, ColorOsSpring.DRAG_SCRUB_FOLLOW)
        startFrameLoop()
    }

    fun cancelPillPullUpBackToRest(vyPxPerSec: Float) {
        if (state != MorphState.SCRUBBING_FROM_PILL) return
        // A cancelled preview never left NUMBER.
        collapseBackendCommitted = true
        val maxLiftPx = (PILL_PULL_UP_MAX_LIFT_DP * currentDensity).coerceAtLeast(1f)
        val velP = -(vyPxPerSec / (maxLiftPx * 5f)).coerceIn(-6f, 6f)
        animateToPill(velP, usePullCancelSpring = true)
        startFrameLoop()
    }

    fun startExpandFromPill(
        host: MorphShellHost,
        cards: List<MorphCardInput>,
        nsslScreenTop: Float,
        screenWidthPx: Int,
        density: Float,
        shrunkMinY: Float,
        initialVelocityY: Float,
        nsslView: View? = null
    ) {
        hostRef = WeakReference(host)
        currentDensity = density.coerceAtLeast(1f)
        currentScreenWidthPx = screenWidthPx.coerceAtLeast(1)
        currentShrunkMinY = shrunkMinY
        nsslScreenTopPx = nsslScreenTop

        val catchingMidFlight = isActive
        collapseBackendCommitted = false
        captureNsslView(nsslView, catchingMidFlight)
        computePillBounds(host)
        replaceCardSlots(cards)
        resolveAnchorBounds(cards, expanding = true)
        adoptLiveNsslChildrenIfNeeded()

        if (!catchingMidFlight) {
            morphProgress = 0f
            progressSpring.snapTo(0f)
            morphWidthSpring.snapTo(pillBounds.width)
            morphHeightSpring.snapTo(pillBounds.height)
            morphCornerSpring.snapTo(pillCornerPx)
            morphYSpring.snapTo(pillBounds.centerY)
            for (i in 0 until MAX_INDEPENDENT_CARDS) {
                cardSprings[i].snapTo(0f)
            }
        }

        val velP = (-initialVelocityY / (220f * currentDensity)).coerceIn(0f, 10f)
        animateToStack(velP, keepCollapseCurves = false)

        // Apply Frame 0 synchronously so restored cards NEVER flash alpha=1f before the first tick
        applyMorphFrameToViews()
        listener.onMorphProgressChanged(morphProgress)
        startFrameLoop()
    }

    fun isManagingView(view: View): Boolean {
        if (!isActive) return false
        for (i in 0 until activeCardCount) {
            val slot = cardSlots[i]
            if (slot.outerRowRef?.get() === view || slot.cardViewRef?.get() === view) {
                return true
            }
        }
        return false
    }

    fun onCardViewRemoved(view: View) {
        for (i in 0 until activeCardCount) {
            val slot = cardSlots[i]
            if (slot.outerRowRef?.get() === view || slot.cardViewRef?.get() === view) {
                restoreSingleSlot(slot, restoreAlphaAndClipping = true)
                slot.clear()
            }
        }
    }

    fun abortAndReset(
        restoreCardTransforms: Boolean,
        currentlyCollapsed: Boolean,
        reason: String
    ) {
        val hadActive = isActive || frameLoopScheduled || activeCardCount > 0 || touchedCardViews.isNotEmpty()
        stopFrameLoop()
        collapseBackendCommitted = false
        stackOverDragRubberX = 0f
        stackOverDragRubberY = 0f
        usingFallbackAnchor = false

        val nsslGroup = nsslViewRef?.get() as? ViewGroup
        hostRef?.get()?.clearMorphVisualState(settledVisible = currentlyCollapsed)
        restoreNsslTranslationY()
        for (i in 0 until MAX_CARD_SLOTS) {
            val slot = cardSlots[i]
            if (slot.outerRowRef != null || slot.cardViewRef != null) {
                restoreSingleSlot(slot, restoreAlphaAndClipping = restoreCardTransforms)
                slot.clear()
            }
        }
        activeCardCount = 0
        if (restoreCardTransforms) {
            restoreTouchedAndLiveNsslViews(nsslGroup)
        }
        touchedCardViews.clear()

        val snappedP = if (currentlyCollapsed) 0f else 1f
        morphProgress = snappedP
        progressSpring.snapTo(snappedP)
        for (i in 0 until MAX_INDEPENDENT_CARDS) {
            cardSprings[i].snapTo(snappedP)
        }
        setState(if (currentlyCollapsed) MorphState.IDLE_PILL else MorphState.IDLE_STACK)
        if (hadActive) {
            HyperLogger.d { "Morph abortAndReset ($reason): restoreCards=$restoreCardTransforms collapsed=$currentlyCollapsed" }
        }
    }

    private fun commitCollapseBackendNow() {
        if (collapseBackendCommitted) return
        restoreNsslTranslationY()
        for (i in 0 until activeCardCount) {
            val slot = cardSlots[i]
            slot.cardViewRef?.get()?.let { card ->
                if (card.alpha != 0f) card.alpha = 0f
            }
            restoreSingleSlot(slot, restoreAlphaAndClipping = false)
            slot.clear()
        }
        activeCardCount = 0
        collapseBackendCommitted = true
        touchedCardViews.clear()
        listener.onCommitCollapseBackend()
    }

    // -------------------------------------------------------------------------
    // Frame Tick & View Transforms
    // -------------------------------------------------------------------------
    private fun onAnimationTick(dtSeconds: Float) {
        if (!isActive) return

        // Refine fallback anchor smoothly if NSSL finishes layout mid-expand
        if (state == MorphState.SETTLING_TO_STACK && usingFallbackAnchor) {
            maybeRefineAnchorBoundsFromLiveSlots()
        }

        val moving = stepPhysics(dtSeconds)

        if (state == MorphState.SETTLING_TO_PILL &&
            !collapseBackendCommitted &&
            morphProgress <= NEAR_PILL_COMMIT_PROGRESS
        ) {
            commitCollapseBackendNow()
        }

        val scrubbing = state == MorphState.SCRUBBING_FROM_STACK || state == MorphState.SCRUBBING_FROM_PILL
        if (scrubbing || (moving && !readyToHandOff())) {
            applyMorphFrameToViews()
            listener.onMorphProgressChanged(morphProgress)
            scheduleNextFrame()
            return
        }

        val end = if (state == MorphState.SETTLING_TO_PILL) 0f else 1f
        progressSpring.snapTo(end)
        morphProgress = end
        for (spring in cardSprings) spring.snapTo(end)
        morphWidthSpring.snapTo(morphWidthSpring.target)
        morphHeightSpring.snapTo(morphHeightSpring.target)
        morphYSpring.snapTo(morphYSpring.target)
        morphCornerSpring.snapTo(morphCornerSpring.target)
        listener.onMorphProgressChanged(end)
        when (state) {
            MorphState.SETTLING_TO_PILL -> {
                if (!collapseBackendCommitted) {
                    commitCollapseBackendNow()
                }
                restoreNsslTranslationY()
                for (i in 0 until activeCardCount) {
                    restoreSingleSlot(cardSlots[i], restoreAlphaAndClipping = false)
                    cardSlots[i].clear()
                }
                activeCardCount = 0
                touchedCardViews.clear()
                usingFallbackAnchor = false
                hostRef?.get()?.clearMorphVisualState(settledVisible = true)
                setState(MorphState.IDLE_PILL)
                listener.onSettledToPill()
            }
            MorphState.SETTLING_TO_STACK -> {
                val nsslGroup = nsslViewRef?.get() as? ViewGroup
                restoreNsslTranslationY()
                for (i in 0 until activeCardCount) {
                    restoreSingleSlot(cardSlots[i], restoreAlphaAndClipping = true)
                    cardSlots[i].clear()
                }
                activeCardCount = 0
                restoreTouchedAndLiveNsslViews(nsslGroup)
                touchedCardViews.clear()
                usingFallbackAnchor = false
                hostRef?.get()?.clearMorphVisualState(settledVisible = false)
                setState(MorphState.IDLE_STACK)
                listener.onSettledToStack()
            }
            else -> Unit
        }
    }

    /** Discover new children on hierarchy events only. Row clipping hooks are per-row. */
    fun reapplyCardTransformsNow(changedRow: View? = null) {
        if (!shouldDeferCardSuppression) return
        if (changedRow == null) adoptLiveNsslChildrenIfNeeded()
        applyCardTransformsOnly(changedRow)
    }

    private fun isScrubbing(s: MorphState) =
        s == MorphState.SCRUBBING_FROM_STACK || s == MorphState.SCRUBBING_FROM_PILL

    /** Blend residual spring displacement to zero as the live capsule lands. */
    private fun landingWeight(): Float =
        if (isScrubbing(state)) 1f else (morphProgress / landingBlendStart).coerceIn(0f, 1f)

    /**
     * Keep the drawn capsule where it is when a finger takes over or lets go: a scrub always draws
     * the springs at full weight, while a landing near the pill draws them at a fraction of it.
     */
    private fun carryLandingWeight(next: MorphState) {
        if (isScrubbing(next)) {
            val weight = landingWeight()
            if (isSettling && weight < 1f) {
                morphWidthSpring.value = lerp(pillBounds.width, morphWidthSpring.value, weight)
                morphHeightSpring.value = lerp(pillBounds.height, morphHeightSpring.value, weight)
                morphYSpring.value = lerp(pillBounds.centerY, morphYSpring.value, weight)
                morphCornerSpring.value = lerp(pillCornerPx, morphCornerSpring.value, weight)
            }
        } else if (isScrubbing(state)) {
            landingBlendStart = morphProgress.coerceIn(MIN_LANDING_BLEND_START, COLLAPSE_CONTENT_FULL_AT)
        } else if (!isSettling || morphProgress >= COLLAPSE_CONTENT_FULL_AT) {
            landingBlendStart = COLLAPSE_CONTENT_FULL_AT
        }
    }

    private fun readyToHandOff(): Boolean {
        // A short pull is released inside the hand-off distance while still visibly lifted.
        if (state == MorphState.SETTLING_TO_PILL &&
            abs(morphYSpring.value - pillBounds.centerY) * landingWeight() > HANDOFF_OFFSET_PX
        ) return false
        // Only the visible end of the transition owns input. Independent geometry springs
        // can be moving long after the shell has faded or the live content is fully opaque.
        return abs(progressSpring.value - progressSpring.target) <= HANDOFF_DISTANCE &&
            abs(progressSpring.velocity) <= HANDOFF_VELOCITY
    }

    private fun applyMorphFrameToViews() {
        val host = hostRef?.get()
        if (host != null) {
            val p = morphProgress
            val pulling = state == MorphState.SCRUBBING_FROM_PILL
            val weight = landingWeight()
            val corner = computeCapsuleRect(
                widthPx = lerp(pillBounds.width, morphWidthSpring.value, weight),
                heightPx = lerp(pillBounds.height, morphHeightSpring.value, weight),
                centerYPx = lerp(pillBounds.centerY, morphYSpring.value, weight),
                cornerPx = lerp(pillCornerPx, morphCornerSpring.value, weight),
                pillBounds = pillBounds,
                anchorBounds = shellTargetBounds,
                progress = p,
                screenWidthPx = currentScreenWidthPx,
                placement = placement,
                outBounds = capsuleBounds
            )
            host.applyCapsuleMorph(
                offsetX = capsuleBounds.centerX - pillBounds.centerX,
                offsetY = capsuleBounds.centerY - pillBounds.centerY,
                widthPx = capsuleBounds.width,
                heightPx = capsuleBounds.height,
                cornerRadiusPx = corner,
                shellAlpha = if (pulling) 1f else computeShellAlpha(p, useCollapseCurves),
                contentAlpha = if (pulling) 1f else computeContentAlpha(p, useCollapseCurves)
            )
        }
        // The hierarchy hooks ignore rows that arrive while the stack is still at rest.
        val nearRestingStack = morphProgress >= RESTING_STACK_PROGRESS
        if (wasNearRestingStack && !nearRestingStack) adoptLiveNsslChildrenIfNeeded()
        wasNearRestingStack = nearRestingStack
        applyCardTransformsOnly()
    }

    private fun applyCardTransformsOnly(changedRow: View? = null) {
        if (state == MorphState.SCRUBBING_FROM_PILL ||
            (state == MorphState.SETTLING_TO_PILL && collapseBackendCommitted)
        ) {
            return
        }
        if (activeCardCount <= 0) {
            return
        }
        val collapsing = useCollapseCurves
        val lastIdx = MAX_INDEPENDENT_CARDS - 1
        val pBase = cardSprings[0].value.coerceIn(0f, 1f)
        val stackSinkY = fullSinkOf(cardSlots[0])
        val nsslSinkY = (1f - pBase) * stackSinkY
        val minScaleX = stackMinScaleX(cardSlots[0])
        currentNsslSinkOffsetPx = nsslSinkY
        if (changedRow == null && hasSavedNsslTranslationY) {
            nsslViewRef?.get()?.let { nssl ->
                val targetNsslY = savedNsslTranslationY + nsslSinkY
                if (abs(nssl.translationY - targetNsslY) > PROPERTY_EPSILON) {
                    nssl.translationY = targetNsslY
                }
            }
        }
        for (i in 0 until activeCardCount) {
            val slot = cardSlots[i]
            val outer = slot.outerRowRef?.get() ?: continue
            val card = slot.cardViewRef?.get() ?: continue
            if (changedRow != null && outer !== changedRow && card !== changedRow) continue
            val p = cardSprings[min(i, lastIdx)].value.coerceIn(0f, 1.05f)
            val pClamped = p.coerceIn(0f, 1f)

            val scaleX = computeCardMorphScaleX(p, minScaleX)
            val scaleY = computeCardMorphScaleY(p)
            val alpha = computeCardMorphAlpha(pClamped, collapsing = collapsing)

            val pivotX = (if (slot.visibleWidthPx > 0) slot.visibleWidthPx else card.width) * 0.5f
            val heldBackY = (1f - pBase) * min(0f, fullSinkOf(slot) - stackSinkY)
            val pivotY = (if (slot.visibleHeightPx > 0) slot.visibleHeightPx else card.height) * 0.5f +
                computePivotOffsetForShift(heldBackY, scaleY)
            if (card.pivotX != pivotX) card.pivotX = pivotX
            if (card.pivotY != pivotY) card.pivotY = pivotY
            if (abs(card.scaleX - scaleX) > PROPERTY_EPSILON) card.scaleX = scaleX
            // An off-centre pivot magnifies any scale error, so it needs the exact value.
            if (abs(card.scaleY - scaleY) > PROPERTY_EPSILON || (heldBackY != 0f && card.scaleY != scaleY)) {
                card.scaleY = scaleY
            }
            if (abs(card.alpha - alpha) > PROPERTY_EPSILON) card.alpha = alpha
            if (card.transitionAlpha != 1f) card.transitionAlpha = 1f
            if (outer.getClipBounds(clipScratch) && clipScratch.isEmpty) {
                outer.clipBounds = null
            }

            // Never shift individual child views inside ExpandableNotificationRow (avoids separating
            // mBackgroundNormal from text via Row.updateClipping()); only apply when targets are provided.
            val tCount = slot.translationTargetRefs.size
            if (tCount > 0) {
                val extraSinkY = computeCardMorphSinkY(i, p, currentDensity) -
                    computeCardMorphSinkY(0, pBase, currentDensity)
                val appliedDeltaY = if (slot.scaleCompensatedTranslation) {
                    extraSinkY / max(MIN_SCALE_X, scaleX)
                } else {
                    extraSinkY
                }
                for (t in 0 until tCount) {
                    val target = slot.translationTargetRefs[t].get() ?: continue
                    if (abs(target.translationY - appliedDeltaY) > PROPERTY_EPSILON) {
                        target.translationY = appliedDeltaY
                    }
                }
            }
        }
    }

    /** Where the row rests on screen, without the morph's own sink. */
    private fun restingScreenTop(outer: View): Float = nsslScreenTopPx + outer.top + outer.translationY

    /** How far [slot] may sink by the time it has become the pill (progress 0). */
    private fun fullSinkOf(slot: MorphCardSlot): Float {
        val base = computeCardMorphSinkY(0, 0f, currentDensity)
        val outer = slot.outerRowRef?.get() ?: return base
        val height = if (slot.visibleHeightPx > 0) slot.visibleHeightPx else outer.height
        if (height <= 0) return base
        val top = restingScreenTop(outer)
        return computeEffectiveSinkY(
            baseSinkY = base,
            cardCenterY = top + height * 0.5f,
            cardBottom = top + height,
            pillCenterY = pillBounds.centerY,
            pillBottom = min(pillBounds.bottom, placement.cardSinkLimitPx)
        )
    }

    private fun stackMinScaleX(firstSlot: MorphCardSlot): Float {
        val outer = firstSlot.outerRowRef?.get() ?: return MIN_SCALE_X
        if (firstSlot.visibleHeightPx <= 0 || firstSlot.visibleWidthPx <= 0) return MIN_SCALE_X
        val cardCenterY = restingScreenTop(outer) + firstSlot.visibleHeightPx * 0.5f
        return computeCardMinScaleX(
            distanceToPillPx = pillBounds.centerY - cardCenterY,
            pillWidthPx = pillBounds.width,
            cardWidthPx = firstSlot.visibleWidthPx.toFloat(),
            density = currentDensity
        )
    }

    private fun adoptLiveNsslChildrenIfNeeded() {
        if (state == MorphState.SCRUBBING_FROM_PILL ||
            (state == MorphState.SETTLING_TO_PILL && collapseBackendCommitted)
        ) {
            return
        }
        val nssl = nsslViewRef?.get() as? ViewGroup ?: return
        val childCount = nssl.childCount
        for (i in 0 until childCount) {
            val child = nssl.getChildAt(i) ?: continue
            if (child.visibility != View.VISIBLE || !listener.isMorphableStackChild(child)) continue
            var alreadyTracked = false
            for (s in 0 until activeCardCount) {
                val existing = cardSlots[s]
                if (existing.outerRowRef?.get() === child || existing.cardViewRef?.get() === child) {
                    alreadyTracked = true
                    break
                }
            }
            if (alreadyTracked) continue
            val tailIdx = min(max(0, activeCardCount - 1), MAX_INDEPENDENT_CARDS - 1)
            val refSpring = if (activeCardCount > 0) cardSprings[tailIdx] else progressSpring
            if (activeCardCount < MAX_CARD_SLOTS) {
                val slotIdx = activeCardCount
                val slot = cardSlots[slotIdx]
                slot.outerRowRef = WeakReference(child)
                slot.cardViewRef = WeakReference(child)
                slot.translationTargetRefs.clear()
                slot.scaleCompensatedTranslation = false
                slot.isMediaHeader = listener.isMediaHeaderView(child)
                slot.hasSavedClipFlags = false
                slot.outerClipOwnerRef = null
                slot.visibleWidthPx = child.width
                slot.visibleHeightPx = child.height
                touchedCardViews.add(child)
                if (slotIdx < MAX_INDEPENDENT_CARDS) {
                    val newSpring = cardSprings[slotIdx]
                    newSpring.snapTo(refSpring.value)
                    newSpring.setParams(refSpring.stiffness, refSpring.dampingRatio)
                    newSpring.setTargetWithVelocity(refSpring.target, refSpring.velocity)
                }
                activeCardCount++
            } else {
                touchedCardViews.add(child)
                val pClamped = refSpring.value.coerceIn(0f, 1f)
                val alpha = computeCardMorphAlpha(pClamped, collapsing = useCollapseCurves)
                if (child.alpha != alpha) child.alpha = alpha
                if (child.transitionAlpha != 1f) child.transitionAlpha = 1f
            }
        }
    }

    private fun clampShellCenterY(centerY: Float, height: Float): Float {
        val lowest = placement.maxBottomPx - height * 0.5f
        return centerY.coerceIn(min(placement.shellMinTopPx + height * 0.5f, lowest), lowest)
    }

    private fun computePillBounds(host: MorphShellHost) {
        if (host.readRestingPillScreenBounds(pillBounds) &&
            pillBounds.width > 1f &&
            pillBounds.height > 1f
        ) {
            pillCornerPx = pillBounds.height * 0.5f
            return
        }
        val pillW = host.targetMorphPillWidthPx.toFloat().coerceAtLeast(1f)
        val pillH = host.capsuleHeightPx.toFloat().coerceAtLeast(1f)
        val bottom = placement.targetBottomPx
        val left = (currentScreenWidthPx - pillW) * 0.5f
        pillBounds.set(left, bottom - pillH, left + pillW, bottom)
        pillCornerPx = pillH * 0.5f
    }

    private fun updateShellTargetBounds() {
        // Under the sensor the shell grows in place between the ring and the shortcuts; only the
        // cards move on the other side.
        val targetW = min(anchorBounds.width, maxShellWidth(placement, Float.MAX_VALUE, pillBounds.width))
            .coerceAtLeast(1f)
        val maxAllowedBottom = placement.maxBottomPx
        val minAllowedTop = placement.shellMinTopPx
        val targetH = anchorBounds.height.coerceIn(1f, maxAllowedBottom - minAllowedTop)
        // Keep the live blur within the same vertical travel budget as the first row.
        val sink = computeCardMorphSinkY(0, 0f, currentDensity)
        val nearestCenter = max(anchorBounds.centerY, pillBounds.centerY - sink)
        val targetTop = (min(nearestCenter, pillBounds.centerY) - targetH * 0.5f)
            .coerceAtMost(maxAllowedBottom - targetH).coerceAtLeast(minAllowedTop)
        val cx = anchorBounds.centerX
        shellTargetBounds.set(
            cx - targetW * 0.5f,
            targetTop,
            cx + targetW * 0.5f,
            targetTop + targetH
        )
    }

    private fun captureNsslView(nsslView: View?, catchingMidFlight: Boolean) {
        if (nsslView == null) return
        val prev = nsslViewRef?.get()
        if (!catchingMidFlight || !hasSavedNsslTranslationY || prev !== nsslView) {
            if (prev != null && prev !== nsslView && hasSavedNsslTranslationY && prev.translationY != savedNsslTranslationY) {
                prev.translationY = savedNsslTranslationY
            }
            nsslViewRef = WeakReference(nsslView)
            savedNsslTranslationY = nsslView.translationY
            hasSavedNsslTranslationY = true
            if (!catchingMidFlight) {
                currentNsslSinkOffsetPx = 0f
            }
        }
    }

    private fun restoreNsslTranslationY() {
        val nssl = nsslViewRef?.get()
        if (nssl != null && hasSavedNsslTranslationY && nssl.translationY != savedNsslTranslationY) {
            nssl.translationY = savedNsslTranslationY
        }
        nsslViewRef = null
        savedNsslTranslationY = 0f
        hasSavedNsslTranslationY = false
        currentNsslSinkOffsetPx = 0f
    }

    private fun replaceCardSlots(inputs: List<MorphCardInput>) {
        // Restore any previously managed slot not present in the new input set
        for (i in 0 until activeCardCount) {
            val oldSlot = cardSlots[i]
            val oldOuter = oldSlot.outerRowRef?.get()
            var stillPresent = false
            if (oldOuter != null) {
                for (j in inputs.indices) {
                    if (inputs[j].outerRow === oldOuter) {
                        stillPresent = true
                        break
                    }
                }
            }
            if (!stillPresent) {
                restoreSingleSlot(oldSlot, restoreAlphaAndClipping = false)
            }
            oldSlot.clear()
        }

        val count = min(inputs.size, MAX_CARD_SLOTS)
        activeCardCount = count
        for (i in 0 until count) {
            val input = inputs[i]
            val slot = cardSlots[i]
            slot.outerRowRef = WeakReference(input.outerRow)
            slot.cardViewRef = WeakReference(input.cardView)
            touchedCardViews.add(input.outerRow)
            if (input.cardView !== input.outerRow) {
                touchedCardViews.add(input.cardView)
            }
            slot.scaleCompensatedTranslation = input.scaleCompensatedTranslation
            slot.isMediaHeader = input.isMediaHeader
            slot.visibleWidthPx = input.visibleWidthPx
            slot.visibleHeightPx = input.visibleHeightPx
            for (t in input.translationTargets.indices) {
                slot.translationTargetRefs.add(WeakReference(input.translationTargets[t]))
            }
            if (input.translationTargets.isNotEmpty()) {
                val vg = input.outerRow as? ViewGroup
                if (vg != null) {
                    slot.outerClipOwnerRef = WeakReference(vg)
                    slot.savedClipChildren = vg.clipChildren
                    slot.savedClipToPadding = vg.clipToPadding
                    slot.hasSavedClipFlags = true
                    vg.clipChildren = false
                    vg.clipToPadding = false
                }
            }
            val curClip = input.outerRow.clipBounds
            if (curClip != null && curClip.isEmpty) {
                input.outerRow.clipBounds = null
            }
        }
    }

    private fun isAnchorTop(top: Float, nearPillAllowed: Boolean): Boolean {
        if (top < currentShrunkMinY - ANCHOR_TOP_TOLERANCE_DP * currentDensity) return false
        return if (nearPillAllowed) {
            top < pillBounds.bottom
        } else {
            top <= pillBounds.top - ANCHOR_MIN_GAP_ABOVE_PILL_DP * currentDensity
        }
    }

    private fun setCardAnchor(top: Float, widthPx: Int, heightPx: Int) {
        val left = (currentScreenWidthPx - widthPx) * 0.5f
        anchorBounds.set(left, top, left + widthPx, top + heightPx)
        anchorCornerPx = STACK_CARD_CORNER_DP * currentDensity
        updateShellTargetBounds()
    }

    /**
     * A short stack can rest right above the pill, so its card is a valid anchor there too. While
     * expanding ([expanding]) that spot may also be a stale NUMBER layout: use it, but keep refining.
     */
    private fun resolveAnchorBounds(inputs: List<MorphCardInput>, expanding: Boolean) {
        var nearPill: MorphCardInput? = null
        for (i in inputs.indices) {
            val input = inputs[i]
            if (input.visibleWidthPx <= 0 || input.visibleHeightPx <= 0) continue
            if (isAnchorTop(input.screenTopPx, nearPillAllowed = !expanding)) {
                usingFallbackAnchor = false
                setCardAnchor(input.screenTopPx, input.visibleWidthPx, input.visibleHeightPx)
                return
            }
            if (nearPill == null && isAnchorTop(input.screenTopPx, nearPillAllowed = true)) nearPill = input
        }
        usingFallbackAnchor = true
        if (nearPill != null) {
            setCardAnchor(nearPill.screenTopPx, nearPill.visibleWidthPx, nearPill.visibleHeightPx)
            return
        }
        val marginH = FALLBACK_MARGIN_H_DP * currentDensity
        val fallbackTop = currentShrunkMinY
        anchorBounds.set(
            marginH,
            fallbackTop,
            currentScreenWidthPx - marginH,
            fallbackTop + FALLBACK_CARD_HEIGHT_DP * currentDensity
        )
        anchorCornerPx = STACK_CARD_CORNER_DP * currentDensity
        updateShellTargetBounds()
    }

    private fun maybeRefineAnchorBoundsFromLiveSlots() {
        var nearPill: MorphCardSlot? = null
        var nearPillTop = 0f
        for (i in 0 until activeCardCount) {
            val slot = cardSlots[i]
            val outer = slot.outerRowRef?.get() ?: continue
            if (slot.visibleWidthPx <= 0 || slot.visibleHeightPx <= 0) continue
            val liveTop = restingScreenTop(outer)
            if (isAnchorTop(liveTop, nearPillAllowed = false)) {
                usingFallbackAnchor = false
                retargetShellToCard(liveTop, slot)
                return
            }
            if (nearPill == null && isAnchorTop(liveTop, nearPillAllowed = true)) {
                nearPill = slot
                nearPillTop = liveTop
            }
        }
        if (nearPill != null && abs(nearPillTop - anchorBounds.top) > ANCHOR_RETARGET_PX) {
            retargetShellToCard(nearPillTop, nearPill)
        }
    }

    private fun retargetShellToCard(top: Float, slot: MorphCardSlot) {
        setCardAnchor(top, slot.visibleWidthPx, slot.visibleHeightPx)
        morphWidthSpring.setTarget(shellTargetBounds.width, ColorOsSpring.MORPH_WIDTH)
        morphHeightSpring.setTarget(shellTargetBounds.height, ColorOsSpring.MORPH_HEIGHT)
        morphCornerSpring.setTarget(anchorCornerPx, ColorOsSpring.MORPH_CORNER)
        morphYSpring.setTarget(shellTargetBounds.centerY, ColorOsSpring.MORPH_TRANSLATION_Y)
    }

    private fun restoreSingleSlot(slot: MorphCardSlot, restoreAlphaAndClipping: Boolean) {
        val tCount = slot.translationTargetRefs.size
        for (t in 0 until tCount) {
            val target = slot.translationTargetRefs[t].get() ?: continue
            if (target.translationY != 0f) {
                target.translationY = 0f
            }
        }
        slot.cardViewRef?.get()?.let { card ->
            if (card.scaleX != 1f) card.scaleX = 1f
            if (card.scaleY != 1f) card.scaleY = 1f
            val centerY = (if (slot.visibleHeightPx > 0) slot.visibleHeightPx else card.height) * 0.5f
            if (card.pivotY != centerY) card.pivotY = centerY
            if (restoreAlphaAndClipping) {
                if (card.alpha != 1f) card.alpha = 1f
                if (card.transitionAlpha != 1f) card.transitionAlpha = 1f
            }
        }
        if (slot.hasSavedClipFlags) {
            slot.outerClipOwnerRef?.get()?.let { vg ->
                vg.clipChildren = slot.savedClipChildren
                vg.clipToPadding = slot.savedClipToPadding
            }
        }
        if (restoreAlphaAndClipping) {
            if (slot.isMediaHeader) {
                slot.outerRowRef?.get()?.let { listener.onRestoreMediaViewTree(it) }
            } else {
                slot.outerRowRef?.get()?.let { outer ->
                    restoreSingleOuterCardView(outer)
                }
            }
        }
    }

    private fun restoreSingleOuterCardView(view: View) {
        if (listener.isMediaHeaderView(view)) {
            listener.onRestoreMediaViewTree(view)
            return
        }
        if (view.clipBounds != null) {
            view.clipBounds = null
        }
        if (view.visibility == View.INVISIBLE) {
            view.visibility = View.VISIBLE
        }
        if (view.alpha != 1f) view.alpha = 1f
        if (view.transitionAlpha != 1f) view.transitionAlpha = 1f
        if (view.scaleX != 1f) view.scaleX = 1f
        if (view.scaleY != 1f) view.scaleY = 1f
        listener.onRequestUpdateClipping(view)
    }

    private fun restoreTouchedAndLiveNsslViews(nsslGroup: ViewGroup?) {
        for (view in touchedCardViews) {
            restoreSingleOuterCardView(view)
        }
        if (nsslGroup != null) {
            val childCount = nsslGroup.childCount
            for (i in 0 until childCount) {
                val child = nsslGroup.getChildAt(i) ?: continue
                if (child.visibility == View.GONE) continue
                if (listener.isMediaHeaderView(child) || listener.isMorphableStackChild(child)) {
                    restoreSingleOuterCardView(child)
                }
            }
        }
    }

    private fun startFrameLoop() {
        val host = hostRef?.get() ?: return
        if (frameLoopScheduled) return
        frameLoopScheduled = true
        lastFrameNs = 0L
        host.scheduleMorphFrame(frameRunnable)
    }

    private fun scheduleNextFrame() {
        val host = hostRef?.get() ?: return
        if (frameLoopScheduled) return
        frameLoopScheduled = true
        host.scheduleMorphFrame(frameRunnable)
    }

    private fun stopFrameLoop() {
        hostRef?.get()?.cancelMorphFrame(frameRunnable)
        frameLoopScheduled = false
        lastFrameNs = 0L
    }

    private fun setState(next: MorphState) {
        val prev = state
        carryLandingWeight(next)
        state = next
        val nowActive = isActive
        if (next != prev || nowActive != hasNotifiedActive) {
            hasNotifiedActive = nowActive
            listener.onMorphStateChanged(nowActive, next)
        }
    }

    companion object {
        const val MAX_INDEPENDENT_CARDS: Int = 6
        const val MAX_CARD_SLOTS: Int = 24

        const val UNIFORM_SINK_BASE_DP: Float = 170f
        const val UNIFORM_SINK_STEP_DP: Float = 10f

        const val MIN_SCALE_X: Float = 0.82f
        const val MIN_SCALE_Y: Float = 0.86f
        const val MIN_CLAMPED_SCALE_X: Float = 0.80f
        /** Narrowest a card gets when it is squeezed straight into the pill next to it. */
        const val NEAR_PILL_MIN_SCALE_X: Float = 0.62f
        const val NEAR_PILL_DISTANCE_DP: Float = 80f
        private const val NEAR_PILL_FULL_SQUEEZE_DP = 40f
        const val MIN_CLAMPED_SCALE_Y: Float = 0.84f

        const val PROPERTY_EPSILON = 0.001f
        private const val MAX_PIVOT_OFFSET_PX = 100_000f
        private const val ANCHOR_TOP_TOLERANCE_DP = 12f
        private const val ANCHOR_MIN_GAP_ABOVE_PILL_DP = 48f
        private const val ANCHOR_RETARGET_PX = 1f
        private const val HANDOFF_DISTANCE = 0.015f
        private const val HANDOFF_VELOCITY = 0.15f
        private const val HANDOFF_OFFSET_PX = 2f
        /** At or above this the coordinator's row hooks leave the stack alone. */
        private const val RESTING_STACK_PROGRESS = 0.99f
        private const val MIN_LANDING_BLEND_START = 0.001f
        const val COLLAPSE_CARD_ALPHA_ZERO_AT: Float = 0.35f
        const val COLLAPSE_HANDOFF_PROGRESS = COLLAPSE_CARD_ALPHA_ZERO_AT
        const val COLLAPSE_CARD_ALPHA_SPAN: Float = 0.55f
        const val COLLAPSE_SHELL_START_AT: Float = 0.92f
        const val COLLAPSE_SHELL_FULL_AT: Float = 0.62f
        const val COLLAPSE_CONTENT_START_AT: Float = 0.45f
        const val COLLAPSE_CONTENT_FULL_AT: Float = 0.12f
        // Until the capsule is readable a reversal can reuse the original stack.
        const val NEAR_PILL_COMMIT_PROGRESS = COLLAPSE_CONTENT_FULL_AT
        const val EXPAND_CONTENT_ZERO_AT: Float = 0.28f
        const val EXPAND_SHELL_FADE_START_AT: Float = 0.55f
        const val EXPAND_SHELL_FADE_SPAN: Float = 0.35f
        const val EXPAND_CARD_ALPHA_ZERO_AT: Float = 0.25f
        const val EXPAND_CARD_ALPHA_SPAN: Float = 0.50f


        const val STACK_SCRUB_FULL_RANGE_DP: Float = 185f
        const val PILL_PULL_UP_MAX_LIFT_DP: Float = 56f
        const val FALLBACK_CARD_HEIGHT_DP: Float = 120f
        const val FALLBACK_MARGIN_H_DP: Float = 14f
        const val STACK_CARD_CORNER_DP: Float = 24f

        private const val DEFAULT_FRAME_DT_SECONDS: Float = 1f / 120f
        private const val MIN_FRAME_DT_SECONDS: Float = 0.0005f

        fun lerp(start: Float, end: Float, fraction: Float): Float =
            start + (end - start) * fraction

        fun computeMorphClockNotifY(
            stretchedNotifY: Float,
            stackNotifY: Float,
            progress: Float
        ): Float {
            return lerp(stretchedNotifY, stackNotifY, progress.coerceIn(0f, 1f))
        }

        /**
         * Computes the live capsule rect in screen coordinates with strict
         * bottom safety (`bottom <= placement.maxBottomPx`) and clear of a sensor above it, returning the
         * clamped corner radius. Zero heap allocations.
         */
        fun computeCapsuleRect(
            widthPx: Float,
            heightPx: Float,
            centerYPx: Float,
            cornerPx: Float,
            pillBounds: MorphBounds,
            anchorBounds: MorphBounds,
            progress: Float,
            screenWidthPx: Int,
            placement: PillPlacementResult,
            outBounds: MorphBounds
        ): Float {
            val maxW = maxShellWidth(
                placement, max(screenWidthPx.toFloat(), max(pillBounds.width, anchorBounds.width)), pillBounds.width
            )
            val maxH = min(
                placement.maxBottomPx - placement.shellMinTopPx,
                max(pillBounds.height, anchorBounds.height) * 1.25f
            )
            val w = widthPx.coerceIn(1f, max(1f, maxW))
            val h = heightPx.coerceIn(1f, max(1f, maxH))
            val maxCenterY = placement.maxBottomPx - h * 0.5f
            val minCenterY = max(placement.shellMinTopPx + h * 0.5f, min(pillBounds.centerY, anchorBounds.centerY))
            val cy = if (minCenterY <= maxCenterY) {
                centerYPx.coerceIn(minCenterY, maxCenterY)
            } else {
                maxCenterY
            }
            val cx = lerp(pillBounds.centerX, anchorBounds.centerX, progress.coerceIn(0f, 1f))
            outBounds.set(
                cx - w * 0.5f,
                cy - h * 0.5f,
                cx + w * 0.5f,
                cy + h * 0.5f
            )
            return cornerPx.coerceIn(0f, min(w, h) * 0.5f)
        }

        /** [usual] unless the shell is confined under the sensor, level with the shortcuts. */
        private fun maxShellWidth(placement: PillPlacementResult, usual: Float, pillWidth: Float): Float =
            if (placement.shellMinTopPx > 0f) max(placement.maxPillWidthPx.toFloat(), pillWidth) else usual

        fun computeCardMorphScaleX(p: Float, minScaleX: Float = MIN_SCALE_X): Float =
            lerp(minScaleX, 1.0f, p).coerceIn(minScaleX - (MIN_SCALE_X - MIN_CLAMPED_SCALE_X), 1.02f)

        /**
         * [baseSinkY] limited so that the card's centre stops at the pill's centre and its bottom
         * never drops below the pill (the fingerprint ring sits right under it).
         */
        fun computeEffectiveSinkY(
            baseSinkY: Float,
            cardCenterY: Float,
            cardBottom: Float,
            pillCenterY: Float,
            pillBottom: Float
        ): Float {
            val sink = min(baseSinkY, min(pillCenterY - cardCenterY, pillBottom - cardBottom))
            return if (sink > 0f) sink else 0f
        }

        /** Scale a card ends at: the usual one, or close to the pill's own width when it is next to it. */
        fun computeCardMinScaleX(
            distanceToPillPx: Float,
            pillWidthPx: Float,
            cardWidthPx: Float,
            density: Float
        ): Float {
            if (cardWidthPx <= 0f || density <= 0f) return MIN_SCALE_X
            val nearness = ((NEAR_PILL_DISTANCE_DP - distanceToPillPx / density) /
                (NEAR_PILL_DISTANCE_DP - NEAR_PILL_FULL_SQUEEZE_DP)).coerceIn(0f, 1f)
            val squeezed = max(NEAR_PILL_MIN_SCALE_X, pillWidthPx / cardWidthPx).coerceAtMost(MIN_SCALE_X)
            return lerp(MIN_SCALE_X, squeezed, nearness)
        }

        /** Pivot offset that makes a view scaled by [scaleY] appear shifted by [shiftY]. */
        fun computePivotOffsetForShift(shiftY: Float, scaleY: Float): Float {
            val shrink = 1f - scaleY
            if (shiftY == 0f || shrink <= 0f) return 0f
            return (shiftY / shrink).coerceIn(-MAX_PIVOT_OFFSET_PX, MAX_PIVOT_OFFSET_PX)
        }

        fun computeCardMorphScaleY(p: Float): Float =
            lerp(MIN_SCALE_Y, 1.0f, p).coerceIn(MIN_CLAMPED_SCALE_Y, 1.02f)

        fun computeCardMorphAlpha(p: Float, collapsing: Boolean): Float {
            return if (collapsing) {
                ((p - COLLAPSE_CARD_ALPHA_ZERO_AT) / COLLAPSE_CARD_ALPHA_SPAN)
                    .coerceIn(0f, 1f)
            } else {
                ((p - EXPAND_CARD_ALPHA_ZERO_AT) / EXPAND_CARD_ALPHA_SPAN)
                    .coerceIn(0f, 1f)
            }
        }

        fun computeCardMorphSinkY(index: Int, p: Float, density: Float): Float {
            val safeDensity = max(0f, density)
            val safeIndex = index.coerceAtLeast(0)
            return (1f - p) * ((UNIFORM_SINK_BASE_DP + safeIndex * UNIFORM_SINK_STEP_DP) * safeDensity)
        }

        fun computeShellAlpha(p: Float, collapsing: Boolean): Float {
            return if (collapsing) {
                val span = COLLAPSE_SHELL_START_AT - COLLAPSE_SHELL_FULL_AT
                val t = ((COLLAPSE_SHELL_START_AT - p) / span).coerceIn(0f, 1f)
                1f - (1f - t) * (1f - t)
            } else {
                (1f - ((p - EXPAND_SHELL_FADE_START_AT) / EXPAND_SHELL_FADE_SPAN))
                    .coerceIn(0f, 1f)
            }
        }

        fun computeContentAlpha(p: Float, collapsing: Boolean): Float {
            // A reversal retains its incoming curves for continuity. Both paths
            // must have readable live content by the time NUMBER takes ownership.
            val start = if (collapsing) COLLAPSE_CONTENT_START_AT else EXPAND_CONTENT_ZERO_AT
            if (p <= COLLAPSE_CONTENT_FULL_AT) return 1f
            // Smoothstep: a linear ramp leaves the text half transparent for most of the landing.
            val t = ((start - p) / (start - COLLAPSE_CONTENT_FULL_AT)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }
    }
}
