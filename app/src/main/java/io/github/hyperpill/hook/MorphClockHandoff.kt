package io.github.hyperpill.hook

import kotlin.math.abs

/**
 * Hands the lockscreen clock back to HyperOS when a Pill/Stack morph settles.
 *
 * While the morph runs, the clock is drawn directly and HyperOS's own notificationY state is left
 * behind. The clock animation copies that state into its Folme values, so it must already hold the
 * settle target before the morph releases the clock. Publishing it on the last frame is too late:
 * the state collector runs a frame later, unlocked, and animates from the previous endpoint.
 */
internal class MorphClockHandoff {
    interface NativeClock {
        fun stateY(): Float?
        /** Publishes as a drag, so a late collector snaps to [y] instead of animating to it. */
        fun publishState(y: Float)
        fun draw(y: Float)
    }

    /** Endpoint of the running settle, or NaN while a finger owns the morph. */
    @Volatile var settleTargetY = Float.NaN
        private set

    /** Must be called with the morph's clock lock already held. */
    fun beginSettle(targetY: Float, clock: NativeClock) {
        settleTargetY = targetY
        publishIfNeeded(targetY, clock)
    }

    /** What HyperOS may store for itself while the morph still draws [scrubY]. */
    fun nativeStateY(scrubY: Float): Float = if (settleTargetY.isFinite()) settleTargetY else scrubY

    /** Always draws synchronously, so the lock can be released right after. */
    fun finishSettle(finalY: Float, clock: NativeClock) {
        publishIfNeeded(finalY, clock)
        clock.draw(finalY)
    }

    fun clear() {
        settleTargetY = Float.NaN
    }

    private fun publishIfNeeded(y: Float, clock: NativeClock) {
        val current = clock.stateY()
        if (current == null || abs(current - y) > STATE_TOLERANCE_PX) clock.publishState(y)
    }

    private companion object {
        const val STATE_TOLERANCE_PX = 0.5f
    }
}
