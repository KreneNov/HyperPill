package io.github.hyperpill.anim

import android.view.Display
import io.github.hyperpill.model.PillPlacementResolver
import io.github.hyperpill.model.PlacementRect
import kotlin.math.abs
import kotlin.math.min

/** Driven by the overlay's frame clock. Retargeting never restarts a spring. */
class ImmersiveMediaController(private val density: Float) {
    enum class State { HIDDEN, SCRUBBING_CLOSE, EXPANDING, SHOWN, COLLAPSING }

    private val travel = Spring1D(0f, ColorOsSpring.IMMER_ENTER_PROGRESS).apply {
        minValue = 0f
        maxValue = 1f
    }
    private val hero = Spring1D(0f, ColorOsSpring.IMMER_ART_HERO).apply {
        minValue = 0f
        maxValue = 1.03f
    }
    private val breath = Spring1D(1f, ColorOsSpring.IMMER_ART_PLAY_SCALE)
    private val pull = Spring1D(0f, ColorOsSpring.IMMER_SCRUB_FOLLOW)
    private val dragDistance = 200f * density
    private var dragStart = 0f
    var state = State.HIDDEN
        private set

    /** The panel is going to sleep. Only [dismissImmediately] or the dock itself ends this exit. */
    var fallingAsleep = false
        private set
    val progress get() = travel.value
    val velocity get() = travel.velocity
    val artProgress get() = hero.value
    val artVelocity get() = hero.velocity
    val playScale get() = breath.value

    // One flight coordinate for the glass, cover and handoff. The hero spring can
    // settle later than travel, so neither may independently turn off the backdrop.
    val flight: Float get() {
        val raw = 0.5f * (progress + artProgress)
        if (!fallingAsleep || sleepFrom <= SLEEP_DOCKED) return raw.coerceIn(0f, 1f)
        // This exit stops at SLEEP_DOCKED: arrive on the pill there, without a jump on the first frame.
        val travelled = ((sleepFrom - raw) / (sleepFrom - SLEEP_DOCKED)).coerceIn(0f, 1f)
        return (raw - SLEEP_DOCKED * travelled).coerceIn(0f, 1f)
    }
    private var sleepFrom = 0f
    // Release the screen transform before entering the side lane next to FOD.
    val pullFraction get() = pull.value.coerceIn(0f, 1f) * ((flight - 0.5f) * 2.5f).coerceIn(0f, 1f)
    /** Applied around the bottom centre of the safe area to everything that follows the finger. */
    val pullScale get() = 1f - 0.14f * pullFraction
    val backdropAlpha: Float get() {
        val p = (flight / 0.45f).coerceAtMost(1f)
        return p * (2f - p) * (1f - 0.36f * pullFraction)
    }
    val clockAlpha get() = ((flight - 0.46f) / 0.54f).coerceIn(0f, 1f)
    // Use the same envelope on reversals. Fade labels, scrubber and transport
    // before the cover docks, even when the outgoing track is still fading.
    val cardContentAlpha get() = ((flight - 0.52f) / 0.48f).coerceIn(0f, 1f)
    /** Opacity of the cover copy drawn above the glass, which would otherwise hide the shrinking cover. */
    val coverOverGlass get() = ((0.5f - flight) / 0.16f).coerceIn(0f, 1f)
    val moving get() = !travel.isSettled || !hero.isSettled || !breath.isSettled || !pull.isSettled

    fun expand() {
        fallingAsleep = false
        pull.setTarget(0f)
        state = State.EXPANDING
        travel.setTarget(1f, ColorOsSpring.IMMER_ENTER_PROGRESS)
        hero.setTarget(1f, ColorOsSpring.IMMER_ART_HERO)
    }

    /** [fast] docks both springs together, without bounce, while HyperOS dims into Full AOD. */
    fun collapse(fast: Boolean = false) {
        if (state == State.HIDDEN || fallingAsleep) return
        sleepFrom = flight
        fallingAsleep = fast
        pull.setTarget(0f)
        state = State.COLLAPSING
        travel.setTarget(0f, if (fast) ColorOsSpring.IMMER_SLEEP_EXIT else ColorOsSpring.IMMER_EXIT_PROGRESS)
        hero.setTarget(0f, if (fast) ColorOsSpring.IMMER_SLEEP_EXIT else ColorOsSpring.IMMER_ART_HERO)
    }

    fun setPlaying(playing: Boolean) {
        breath.setTarget(if (playing) 1f else 0.86f)
    }

    fun scrubClose(dyPx: Float) {
        if (state == State.HIDDEN || fallingAsleep) return
        if (state != State.SCRUBBING_CLOSE) dragStart = flight
        state = State.SCRUBBING_CLOSE
        val limit = dragDistance * 0.6f
        val amount = ColorOsSpring.rubberBand(dyPx.coerceAtLeast(0f), ratio = 1f, maxDist = limit) / limit
        pull.setTarget(amount)
        val target = (dragStart - 0.12f * amount).coerceIn(0f, 1f)
        travel.setTarget(target, ColorOsSpring.IMMER_SCRUB_FOLLOW)
        hero.setTarget(target, ColorOsSpring.IMMER_SCRUB_FOLLOW)
    }

    fun release(dyPx: Float, vyPxPerSec: Float, cancelled: Boolean = false) {
        if (state != State.SCRUBBING_CLOSE) return
        if (!cancelled && (dyPx >= 68f * density || vyPxPerSec >= 1000f)) {
            collapse()
            val v = (-vyPxPerSec / dragDistance).coerceIn(-10f, 10f)
            travel.setTargetWithVelocity(0f, v)
            hero.setTargetWithVelocity(0f, v)
        } else {
            expand()
        }
    }

    fun dismissImmediately() {
        state = State.HIDDEN
        fallingAsleep = false
        travel.snapTo(0f)
        hero.snapTo(0f)
        breath.snapTo(1f)
        pull.snapTo(0f)
    }

    fun step(elapsed: Float) {
        if (state == State.HIDDEN) return
        // SystemUI drops frames as it starts to doze. Continue from there instead of skipping ahead.
        val seconds = if (fallingAsleep) elapsed.coerceAtMost(SLEEP_MAX_FRAME) else elapsed
        pull.step(seconds)
        breath.step(seconds)
        val moving = travel.step(seconds) or hero.step(seconds)
        // The long tail of the spring is invisible; end it so no frame runs once AOD has settled.
        if (fallingAsleep && progress <= SLEEP_DOCKED && artProgress <= SLEEP_DOCKED) {
            dismissImmediately()
            return
        }
        if (!moving) {
            if (state == State.COLLAPSING) dismissImmediately()
            if (state == State.EXPANDING) state = State.SHOWN
        }
    }

    companion object {
        private const val SLEEP_DOCKED = 0.01f
        private const val SLEEP_MAX_FRAME = 0.02f

        /** Nobody sees a dark panel, and DOZE_SUSPEND may never present the last frames. */
        fun collapsesOnSleep(fullAodEnabled: Boolean, displayState: Int) = fullAodEnabled &&
            displayState != Display.STATE_OFF && displayState != Display.STATE_DOZE_SUSPEND

        /**
         * Only for a clock that the player cannot drive itself. It shrinks only when it is drawn above the
         * player: behind it, any resize shows through the translucent backdrop. Asleep, the clock already
         * stretches for AOD.
         */
        fun holdsNativeClock(active: Boolean, fallingAsleep: Boolean, coversClock: Boolean) =
            active && !fallingAsleep && !coversClock

        fun startsClose(dx: Float, dy: Float, slop: Float) = dy > slop && dy > abs(dx) * 1.35f

        fun mustDismiss(
            onKeyguard: Boolean, screenOn: Boolean, inAod: Boolean, bouncer: Boolean,
            controlCenter: Boolean, hasActiveMedia: Boolean, enabled: Boolean
        ) = !onKeyguard || !screenOn || inAod || bouncer || controlCenter || !hasActiveMedia || !enabled
    }
}

/** All coordinates including touches are in screen pixels. */
data class MediaBox(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width get() = right - left
    val height get() = bottom - top
    val cx get() = (left + right) * 0.5f
    val cy get() = (top + bottom) * 0.5f
    fun contains(x: Float, y: Float) = x in left..right && y in top..bottom
}

class HeroFrame {
    var left = 0f
    var top = 0f
    var size = 0f
    var cornerRadius = 0f
    var feather = 0f
    var shadow = 0f
    var docked = true
}

class CardFrame {
    var left = 0f
    var top = 0f
    var right = 0f
    var bottom = 0f
    var radius = 0f
}

class ImmersiveLayoutSpec(
    val screenWidthPx: Int,
    val screenHeightPx: Int,
    val density: Float,
    val pillBounds: MediaBox,
    val pillArtBounds: MediaBox,
    val safeFodExclusionRect: PlacementRect,
    private val bottomSafeY: Float = screenHeightPx - PillPlacementResolver.SHORTCUT_AREA_DP * density,
    topInset: Float = 0f
) {
    private val fod = safeFodExclusionRect
    val safeBottom = min(bottomSafeY, if (fod.isEmpty) screenHeightPx.toFloat() else fod.top - 24f * density)
    private val top = maxOf(40f * density, topInset).coerceAtMost(safeBottom * 0.2f)
    private val available = (safeBottom - top).coerceAtLeast(0f)
    val backdropRect = MediaBox(0f, 0f, screenWidthPx.toFloat(), screenHeightPx.toFloat())
    private val cx = screenWidthPx * 0.5f
    private val margin = 18f * density
    private val width = screenWidthPx - 2f * margin
    // Compress vertical rhythm on high sensors before borrowing space from
    // the feathered parts of the square on unusually short displays.
    val unit = minOf(density, width / 284f, available / 410f,
        maxOf(available / 740f, (available - screenWidthPx) / 222f))
    private val art = screenWidthPx.toFloat()
    private val slack = (available - art - 222f * unit).coerceAtLeast(0f)
    private fun row(y: Float, w: Float, h: Float) = MediaBox(cx - w / 2, y, cx + w / 2, y + h)

    val clock = row(top + slack * 0.48f, width, 62f * unit)
    val heroArtRect = row(clock.bottom + slack * 0.24f, art, art)
    /** Between the status bar and the cover: where the native lockscreen clock has to fit. */
    val clockRegion = MediaBox(0f, top, screenWidthPx.toFloat(), heroArtRect.top)
    val controlCardRect = row(safeBottom - slack * 0.28f - 174f * unit, width, 174f * unit)
    private val inner = width - 36f * unit
    val text = row(controlCardRect.top + 15f * unit, inner, 48f * unit)
    val seek = row(text.bottom, inner, 40f * unit)
    val controls = row(seek.bottom, min(inner, 268f * unit), 62f * unit)

    fun passesThrough(x: Float, y: Float) = fod.contains(x, y) || y >= bottomSafeY

    var returnPillBounds: MediaBox = pillBounds
    var returnArtBounds: MediaBox = pillArtBounds
    private val scratchCard = CardFrame()
    private val below = !fod.isEmpty && pillArtBounds.top >= fod.bottom

    private val liftFromShortcuts get() = !below && returnPillBounds.bottom > bottomSafeY

    // When the pill is below FOD, tuck the shell around its artwork first,
    // lift both through the side lane, then expand above the sensor.
    private fun growth(p: Float) = when {
        below -> ((p - LANE_END) / (1f - LANE_END)).coerceIn(0f, 1f)
        liftFromShortcuts -> ((p - 0.18f) / 0.82f).coerceIn(0f, 1f)
        else -> p
    }

    // Do not widen between the two shortcut hit areas. Move the whole capsule
    // into clear space first, including on a side-mounted fingerprint device.
    private fun lift(p: Float) = if (liftFromShortcuts) {
        (returnPillBounds.bottom - bottomSafeY + density) * (p / 0.18f).coerceAtMost(1f)
    } else 0f

    private fun laneLeft(p: Float): Float {
        val from = returnArtBounds
        val lane = (fod.left - from.width - 4f * density).coerceAtLeast(0f)
        return from.left + (min(from.left, lane) - from.left) * (p / 0.10f).coerceAtMost(1f)
    }

    private fun laneTop(p: Float): Float {
        val from = returnArtBounds
        val above = fod.top - from.height - 8f * density
        return from.top + (above - from.top) * ((p - 0.10f) / (LANE_END - 0.10f)).coerceIn(0f, 1f)
    }

    // Finish the vertical detour before crossing the sensor. A single reversible
    // path also keeps the center continuous on a mid-flight gesture reversal.
    private fun centerProgress(p: Float): Float {
        if (!below) {
            // Keep the cover out of the live pill labels until the handoff ends.
            val t = ((p - 0.20f) / 0.15f).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }
        val remaining = 1f - ((p - LANE_END) / (0.35f - LANE_END)).coerceIn(0f, 1f)
        return 1f - remaining * remaining * remaining
    }

    private companion object {
        const val LANE_END = 0.22f
        const val DOCK_END = 0.25f
    }

    fun interpolateCard(out: CardFrame, progress: Float) {
        val p = progress.coerceIn(0f, 1f)
        val from = returnPillBounds
        val to = controlCardRect
        val tuck = if (below) (p / 0.10f).coerceAtMost(1f) else 0f
        val size = returnArtBounds.width
        val x = from.left + (laneLeft(p) - from.left) * tuck
        val y = from.top + (laneTop(p) - from.top) * tuck - lift(p)
        val w = from.width + (size - from.width) * tuck
        val h = from.height + (size - from.height) * tuck
        val t = growth(p)
        val shift = if (below) (cx - x - w * 0.5f) * (centerProgress(p) - t) else 0f
        out.left = x + (to.left - x) * t + shift
        out.top = y + (to.top - y) * t
        out.right = x + w + (to.right - x - w) * t + shift
        out.bottom = y + h + (to.bottom - y - h) * t
        out.radius = (h * 0.5f) * (1f - t) + 28f * density * t
    }

    fun interpolateHero(out: HeroFrame, progress: Float, playScale: Float) {
        interpolateCard(scratchCard, progress)
        interpolateHero(out, progress, playScale, scratchCard)
    }

    fun interpolateHero(out: HeroFrame, progress: Float, playScale: Float, shell: CardFrame) {
        val p = progress.coerceIn(0f, 1f)
        val from = returnArtBounds
        // Dock in the moving shell, including the detour around a high sensor.
        // As it tucks down to a square, release the original pill padding.
        val h = shell.bottom - shell.top
        val pad = (returnPillBounds.height - from.width).coerceAtLeast(0f)
        val dockSize = (h - pad).coerceAtLeast(from.width).coerceAtMost(h)
        val topGap = (from.top - returnPillBounds.top).coerceIn(0f, h - dockSize)
        val dockTop = shell.top + topGap
        // Match the shell velocity at release, then ease into the free flight.
        val free = ((p - DOCK_END) / (1f - DOCK_END)).coerceIn(0f, 1f)
        val ramp = (free * 8f).coerceAtMost(1f)
        val t = free * ramp * (2f - ramp)
        out.docked = p <= DOCK_END
        val base = dockSize + (art - dockSize) * t
        val scale = 1f + (playScale.coerceIn(0.86f, 1f) - 1f) * t
        out.size = base * scale
        val inset = (base - out.size) * 0.5f
        val origin = if (below) laneLeft(p) + from.width * 0.5f
            else shell.left + (from.left - returnPillBounds.left) + dockSize * 0.5f
        val center = origin + (cx - origin) * centerProgress(p)
        val left = center - out.size * 0.5f
        out.left = if (out.docked) {
            left.coerceIn(shell.left, (shell.right - out.size).coerceAtLeast(shell.left))
        } else left.coerceIn(0f, (art - out.size).coerceAtLeast(0f))
        out.top = dockTop + (heroArtRect.top - dockTop) * t + inset
        val paused = ((1f - playScale) / (1f - 0.86f)).coerceIn(0f, 1f)
        out.feather = t * (1f - paused)
        out.shadow = (1f - out.feather) * t
        out.cornerRadius = density * (8f * (1f - t) + 28f * t * paused)
    }
}

/** A playback callback must never restart the deadline for the same title. */
internal class ArtworkGate {
    enum class Decision { HOLD, ACCEPT, CLEAR }
    private var key: String? = null
    private var displayed: Int? = null
    private var deadline = 0L
    private var pending = false

    fun decide(trackKey: String, validCoverId: Int?, nowMs: Long): Decision {
        if (key != trackKey) {
            key = trackKey
            pending = displayed != null
            deadline = nowMs + TIMEOUT_MS
        }
        if (validCoverId != null && (!pending || displayed != validCoverId)) {
            displayed = validCoverId
            pending = false
            return Decision.ACCEPT
        }
        if (pending && nowMs >= deadline) {
            pending = false
            displayed = validCoverId
            return if (displayed == null) Decision.CLEAR else Decision.ACCEPT
        }
        return if (pending || displayed != null) Decision.HOLD else Decision.CLEAR
    }

    companion object {
        const val TIMEOUT_MS = 900L
        const val MIN_SIDE = 96
        fun usable(shortSide: Int, colorRange: Int) = shortSide >= MIN_SIDE && colorRange >= 8
    }
}

/** PlaybackState.lastPositionUpdateTime uses elapsedRealtime, including deep sleep. */
data class PlaybackTimeline(
    val durationMs: Long = 0L,
    val positionMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val speed: Float = 0f,
    val canSeek: Boolean = false
) {
    fun positionAt(nowMs: Long): Long {
        val elapsed = if (updatedAtMs > 0L) (nowMs - updatedAtMs).coerceAtLeast(0L) else 0L
        val rate = if (speed.isFinite()) speed.toDouble() else 0.0
        return (positionMs + elapsed * rate).toLong().coerceIn(0L, durationMs.coerceAtLeast(0L))
    }
}
