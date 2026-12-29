package io.github.hyperpill.anim

import android.view.animation.PathInterpolator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * ColorOS 17 (`COUISpringForce`) spring specification parameterized by `(bounce, response)`.
 *
 * Conversion matches `COUISpringForce` & AndroidX `SpringForce` 1:1:
 * - `stiffness = (2π / max(0.01f, response))²`
 * - `dampingRatio = max(0.01f, 1.0f - bounce)`
 */
data class SpringSpec(
    val bounce: Float,
    val response: Float
) {
    val safeResponse: Float = max(0.01f, response)
    val stiffness: Float = ((2.0 * PI / safeResponse.toDouble()).let { it * it }).toFloat()
    val dampingRatio: Float = max(0.01f, 1.0f - bounce)

    companion object {
        /** For springs the spec lists as raw physics, including overdamped ones (`ζ > 1`). */
        fun ofStiffness(stiffness: Float, dampingRatio: Float): SpringSpec = SpringSpec(
            bounce = 1.0f - dampingRatio,
            response = (2.0 * PI / sqrt(stiffness.toDouble())).toFloat()
        )
    }
}

/**
 * Pure-Kotlin analytical 1D damped harmonic oscillator with zero dependency on
 * `androidx.dynamicanimation` or Android `Looper`.
 *
 * Supports all 3 damping regimes (underdamped, critically damped, overdamped),
 * frame-lag clamping (`MAX_DT_SECONDS = 0.032f`), and interruptible retargeting
 * that preserves current `value` and `velocity`.
 */
class Spring1D(
    initialValue: Float = 0f,
    stiffness: Float = ColorOsSpring.PRESS_ENTER.stiffness,
    dampingRatio: Float = ColorOsSpring.PRESS_ENTER.dampingRatio,
    valueThreshold: Float = DEFAULT_VALUE_THRESHOLD
) {
    constructor(
        initialValue: Float = 0f,
        spec: SpringSpec,
        valueThreshold: Float = DEFAULT_VALUE_THRESHOLD
    ) : this(
        initialValue = initialValue,
        stiffness = spec.stiffness,
        dampingRatio = spec.dampingRatio,
        valueThreshold = valueThreshold
    )

    var value: Float = initialValue
    var velocity: Float = 0f
    var target: Float = initialValue
        private set
    var stiffness: Float = max(MIN_STIFFNESS, stiffness)
    var dampingRatio: Float = max(MIN_DAMPING_RATIO, dampingRatio)
    var valueThreshold: Float = max(MIN_VALUE_THRESHOLD, valueThreshold)
    var minValue: Float = -Float.MAX_VALUE
    var maxValue: Float = Float.MAX_VALUE

    /** Matches `COUISpringForce`: `velocityThreshold = valueThreshold * 62.5f`. */
    val velocityThreshold: Float
        get() = valueThreshold * ColorOsSpring.VELOCITY_THRESHOLD_MULTIPLIER

    val isSettled: Boolean
        get() = abs(value - target) <= valueThreshold && abs(velocity) <= velocityThreshold

    fun setSpec(spec: SpringSpec) {
        stiffness = max(MIN_STIFFNESS, spec.stiffness)
        dampingRatio = max(MIN_DAMPING_RATIO, spec.dampingRatio)
    }

    fun setParams(stiffness: Float, dampingRatio: Float) {
        this.stiffness = max(MIN_STIFFNESS, stiffness)
        this.dampingRatio = max(MIN_DAMPING_RATIO, dampingRatio)
    }

    fun setTarget(newTarget: Float) {
        target = newTarget.coerceIn(minValue, maxValue)
    }

    fun setTarget(newTarget: Float, spec: SpringSpec) {
        setSpec(spec)
        target = newTarget.coerceIn(minValue, maxValue)
    }

    fun setTargetWithVelocity(newTarget: Float, vel: Float) {
        target = newTarget.coerceIn(minValue, maxValue)
        velocity = if (vel.isFinite()) vel else 0f
    }

    fun setTargetWithVelocity(newTarget: Float, vel: Float, spec: SpringSpec) {
        setSpec(spec)
        target = newTarget.coerceIn(minValue, maxValue)
        velocity = if (vel.isFinite()) vel else 0f
    }

    fun snapTo(newValue: Float) {
        val clamped = newValue.coerceIn(minValue, maxValue)
        value = clamped
        target = clamped
        velocity = 0f
    }

    /**
     * Advances the spring analytically by `dtSeconds` (clamped to `0.032f`).
     *
     * @return `true` if the spring is still moving, `false` once settled and snapped to target.
     */
    fun step(dtSeconds: Float): Boolean {
        val clampedTarget = target.coerceIn(minValue, maxValue)
        target = clampedTarget

        if (isSettled) {
            value = clampedTarget
            velocity = 0f
            return false
        }
        if (!dtSeconds.isFinite() || dtSeconds <= 0f) {
            return true
        }

        val dt = min(dtSeconds, ColorOsSpring.MAX_DT_SECONDS).toDouble()
        val x0 = value.toDouble() - clampedTarget.toDouble()
        val v0 = velocity.toDouble()
        val w0 = sqrt(max(1e-6, stiffness.toDouble()))
        val zeta = max(0.01, dampingRatio.toDouble())

        val newX: Double
        val newV: Double

        when {
            abs(zeta - 1.0) < CRITICAL_EPSILON -> {
                val expTerm = exp(-w0 * dt)
                val c = v0 + w0 * x0
                newX = expTerm * (x0 + c * dt)
                newV = expTerm * (v0 - w0 * c * dt)
            }
            zeta < 1.0 -> {
                val gamma = zeta * w0
                val wd = w0 * sqrt(1.0 - zeta * zeta)
                val a = x0
                val b = (v0 + gamma * x0) / wd
                val expTerm = exp(-gamma * dt)
                val cosT = cos(wd * dt)
                val sinT = sin(wd * dt)
                newX = expTerm * (a * cosT + b * sinT)
                newV = expTerm * ((b * wd - a * gamma) * cosT - (a * wd + b * gamma) * sinT)
            }
            else -> {
                val gd = w0 * sqrt(zeta * zeta - 1.0)
                val r1 = -zeta * w0 + gd
                val r2 = -zeta * w0 - gd
                val c1 = (v0 - r2 * x0) / (2.0 * gd)
                val c2 = x0 - c1
                val e1 = exp(r1 * dt)
                val e2 = exp(r2 * dt)
                newX = c1 * e1 + c2 * e2
                newV = c1 * r1 * e1 + c2 * r2 * e2
            }
        }

        var nextVal = (clampedTarget.toDouble() + newX).toFloat()
        var nextVel = newV.toFloat()

        if (!nextVal.isFinite() || !nextVel.isFinite()) {
            value = clampedTarget
            velocity = 0f
            return false
        }

        if (nextVal > maxValue) {
            nextVal = maxValue
            if (nextVel > 0f) nextVel = 0f
        } else if (nextVal < minValue) {
            nextVal = minValue
            if (nextVel < 0f) nextVel = 0f
        }

        if (abs(nextVal - clampedTarget) <= valueThreshold && abs(nextVel) <= velocityThreshold) {
            value = clampedTarget
            velocity = 0f
            return false
        }

        value = nextVal
        velocity = nextVel
        return true
    }

    companion object {
        const val DEFAULT_VALUE_THRESHOLD: Float = 0.001f
        private const val MIN_STIFFNESS: Float = 1e-4f
        private const val MIN_DAMPING_RATIO: Float = 0.01f
        private const val MIN_VALUE_THRESHOLD: Float = 1e-6f
        private const val CRITICAL_EPSILON: Double = 1e-4
    }
}

/**
 * ColorOS 17 spring presets, easing curve, and rubber-band resistance extracted from
 * `COLOROS17_ANIMATION_SPEC.md`.
 */
object ColorOsSpring {
    const val MAX_DT_SECONDS: Float = 0.032f
    const val VELOCITY_THRESHOLD_MULTIPLIER: Float = 62.5f
    const val DEFAULT_RUBBER_BAND_RATIO: Float = 0.55f

    /** `k = 322.27, ζ = 1.00` — Tactile press down (`TOUCH_SCALE = 0.92f`). */
    val PRESS_ENTER: SpringSpec = SpringSpec(bounce = 0.0f, response = 0.35f)

    /** `k = 438.65, ζ = 0.82` — Firm press release with slight lively rebound. */
    val PRESS_EXIT: SpringSpec = SpringSpec(bounce = 0.18f, response = 0.30f)

    /** `k = 438.65, ζ = 0.60` — `CapsuleScrollParams.HScroll`. */
    val H_SCROLL: SpringSpec = SpringSpec(bounce = 0.40f, response = 0.30f)

    /** `k = 322.27, ζ = 0.72` — Snappy glass capsule dynamic width morph. */
    val WIDTH_MORPH: SpringSpec = SpringSpec(bounce = 0.28f, response = 0.35f)

    /** `k = 157.91, ζ = 0.60` — Horizontal bounce when pill first appears. */
    val APPEAR_WIDTH: SpringSpec = SpringSpec(bounce = 0.40f, response = 0.50f)

    /** `k = 171.35, ζ = 0.70` — `EarTransX`: count badge splitting from / merging into the capsule. */
    val EAR_TRANS_X: SpringSpec = SpringSpec(bounce = 0.30f, response = 0.48f)

    /** `k = 171.35, ζ = 0.55` — `topRightBadge` pop scale. */
    val EAR_BADGE_SCALE: SpringSpec = SpringSpec(bounce = 0.45f, response = 0.48f)

    /** `k = 322.27, ζ = 1.00` — Outgoing card blur-slide exit. */
    val CONTENT_OLD: SpringSpec = SpringSpec(bounce = 0.0f, response = 0.35f)

    /** `k = 503.55, ζ = 1.00` — Incoming card blur-slide enter. */
    val CONTENT_NEW: SpringSpec = SpringSpec(bounce = 0.0f, response = 0.28f)

    /** `k = 438.65, ζ = 1.00` — Panoramic AOD transition driver (`aodProgress`). */
    val AOD_PROGRESS: SpringSpec = SpringSpec(bounce = 0.0f, response = 0.30f)

    /** `k = 363.64, ζ = 1.15` — Panoramic AOD → Lockscreen scale (`550ms`, no overshoot). */
    val AOD_SCALE_WAKE: SpringSpec = SpringSpec.ofStiffness(stiffness = 363.64f, dampingRatio = 1.15f)

    /** `k = 154.32, ζ = 1.15` — Lockscreen → Panoramic AOD scale (`720ms`, no overshoot). */
    val AOD_SCALE_SLEEP: SpringSpec = SpringSpec.ofStiffness(stiffness = 154.32f, dampingRatio = 1.15f)

    /** Pill scale at rest on Full AOD. */
    const val AOD_SCALE: Float = 0.90f
    private const val AOD_SCRIM_MAX_ALPHA = 40f / 255f
    private const val MIN_AOD_OPACITY = 0.25f
    private const val AOD_FX_SUSPEND_PROGRESS = 0.05f
    private const val AOD_BLUR_RELEASE_PROGRESS = 0.85f
    private const val AOD_EXIT_SETTLE_MS = 600L

    fun aodProgressTarget(inAod: Boolean): Float = if (inAod) 1f else 0f

    fun aodScaleTarget(inAod: Boolean): Float = if (inAod) AOD_SCALE else 1f

    fun aodScaleSpec(inAod: Boolean): SpringSpec = if (inAod) AOD_SCALE_SLEEP else AOD_SCALE_WAKE

    fun aodStrokeFactor(aodProgress: Float): Float = 1f - aodProgress.coerceIn(0f, 1f)

    fun aodScrimAlpha(aodProgress: Float): Float = aodProgress.coerceIn(0f, 1f) * AOD_SCRIM_MAX_ALPHA

    fun aodTargetOpacity(aodProgress: Float, configuredAodAlpha: Float): Float {
        val dimmed = configuredAodAlpha.coerceIn(MIN_AOD_OPACITY, 1f)
        return 1f + (dimmed - 1f) * aodProgress.coerceIn(0f, 1f)
    }

    /** Sheen, equalizer and Blur-Slide blur wait until the wake transition is almost done. */
    fun isAodFxSuspended(inAod: Boolean, aodProgress: Float): Boolean =
        inAod || aodProgress > AOD_FX_SUSPEND_PROGRESS

    /** Drops background blur once near Full AOD and restores it as soon as a wake begins. */
    fun isAodBlurReleased(inAod: Boolean, aodProgress: Float, released: Boolean): Boolean =
        inAod && (released || aodProgress >= AOD_BLUR_RELEASE_PROGRESS)

    /**
     * The appear bounce (`0.78x` width) belongs to a Pill that was not there before. One coming out
     * of AOD was, even if it is hidden and shown again while HyperOS finishes waking.
     */
    fun mayPlayAppearWidth(inAod: Boolean, aodProgress: Float, msSinceAodExit: Long): Boolean =
        !isAodFxSuspended(inAod, aodProgress) && msSinceAodExit > AOD_EXIT_SETTLE_MS

    // CapsuleToImmer / ImmerToCapsule, shortened for direct manipulation.
    val IMMER_ENTER_PROGRESS = SpringSpec(bounce = 0.16f, response = 0.42f)
    val IMMER_EXIT_PROGRESS = SpringSpec(bounce = 0.10f, response = 0.36f)
    /** Critically damped: the panel is already dimming into Full AOD, so nothing may bounce. */
    val IMMER_SLEEP_EXIT = SpringSpec(bounce = 0.0f, response = 0.26f)
    val IMMER_ART_HERO = SpringSpec(bounce = 0.22f, response = 0.44f)
    val IMMER_ART_PLAY_SCALE = SpringSpec(bounce = 0.24f, response = 0.36f)
    val IMMER_SCRUB_FOLLOW = SpringSpec(bounce = 0.00f, response = 0.14f)

    // ColorOS 17 Container Morphing Presets (`ExtStateAnimParams`)
    /** `k = 194.96, ζ = 0.70` — Pill ↔ Stack container width morph. */
    val MORPH_WIDTH: SpringSpec = SpringSpec(bounce = 0.30f, response = 0.45f)

    /** `k = 194.96, ζ = 1.00` — Pill ↔ Stack container height morph (no overshoot). */
    val MORPH_HEIGHT: SpringSpec = SpringSpec(bounce = 0.00f, response = 0.45f)

    /** `k = 322.27, ζ = 1.00` — Pill ↔ Stack corner radius morph (`24dp ↔ 16dp`). */
    val MORPH_CORNER: SpringSpec = SpringSpec(bounce = 0.00f, response = 0.35f)

    /** `k = 322.27, ζ = 0.75` — Pill ↔ Stack vertical translation morph. */
    val MORPH_TRANSLATION_Y: SpringSpec = SpringSpec(bounce = 0.25f, response = 0.35f)

    // Use the translation response for the progress driver in both directions.
    val MORPH_EXPAND_PROGRESS = SpringSpec(bounce = 0.15f, response = MORPH_TRANSLATION_Y.response)
    val MORPH_COLLAPSE_PROGRESS = SpringSpec(bounce = 0.12f, response = MORPH_TRANSLATION_Y.response)

    /** `DraggerParams` finger-follow spring smoothing micro-jitter during slow scrubs. */
    val DRAG_SCRUB_FOLLOW: SpringSpec = SpringSpec(bounce = 0.00f, response = 0.16f)

    /**
     * ColorOS 17 `ExtStateAnimSinkingParams`: creates a natural staggered cascade
     * with `0ms startDelay` by linearly interpolating `(bounce, response)` across cards.
     * - Expand (`!collapsing`, top → bottom): `(0.16, 0.35) → (0.16, 0.45)`.
     * - Collapse (`collapsing`, bottom → top): `(0.15, 0.35) → (0.25, 0.45)`.
     */
    fun sinkingCardSpec(index: Int, totalCount: Int, collapsing: Boolean): SpringSpec {
        val safeTotal = max(1, totalCount)
        val safeIndex = index.coerceIn(0, safeTotal - 1)
        val denom = max(1, safeTotal - 1).toFloat()
        return if (!collapsing) {
            val t = (safeIndex.toFloat() / denom).coerceIn(0f, 1f)
            SpringSpec(
                bounce = 0.16f,
                response = 0.35f + (0.45f - 0.35f) * t
            )
        } else {
            val t = ((safeTotal - 1 - safeIndex).toFloat() / denom).coerceIn(0f, 1f)
            SpringSpec(
                bounce = 0.15f + (0.25f - 0.15f) * t,
                response = 0.35f + (0.45f - 0.35f) * t
            )
        }
    }

    /** Lazy so pure JVM unit tests never instantiate Android framework classes. */
    val COUI_EASE: PathInterpolator by lazy {
        PathInterpolator(0.33f, 0.0f, 0.67f, 1.0f)
    }

    /**
     * ColorOS 17 `TouchMotionRubberBand.apply(offset, ratio, maxDist)`:
     * `sign(offset) * (1 - 1 / (abs(offset) * ratio / maxDist + 1)) * maxDist`.
     */
    fun rubberBand(
        offset: Float,
        ratio: Float = DEFAULT_RUBBER_BAND_RATIO,
        maxDist: Float
    ): Float {
        if (offset == 0f || maxDist <= 0f || ratio <= 0f) return 0f
        val mag = (1f - 1f / (abs(offset) * ratio / maxDist + 1f)) * maxDist
        return if (offset < 0f) -mag else mag
    }
}
