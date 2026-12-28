package io.github.hyperpill.anim

/**
 * ColorOS 17 "ear": the count badge slides out of the capsule's content and settles beside it, or
 * slides back and disappears into it. Pure Kotlin; the caller applies the values to its view.
 */
class EarBadgeMotion(private val travelPx: Float) {
    private val transXSpring = Spring1D(0f, ColorOsSpring.EAR_TRANS_X, valueThreshold = 0.25f)
    private val scaleSpring = Spring1D(1f, ColorOsSpring.EAR_BADGE_SCALE, valueThreshold = 0.002f)

    var isMerged: Boolean = false
        private set

    val translationX: Float get() = transXSpring.value
    val scale: Float get() = scaleSpring.value.coerceAtLeast(0f)
    val alpha: Float get() = ((scaleSpring.value - MERGED_SCALE) / FADE_SCALE_SPAN).coerceIn(0f, 1f)
    val isSettled: Boolean get() = transXSpring.isSettled && scaleSpring.isSettled

    fun split() {
        isMerged = false
        transXSpring.setTarget(0f, ColorOsSpring.EAR_TRANS_X)
        scaleSpring.setTarget(1f, ColorOsSpring.EAR_BADGE_SCALE)
    }

    fun merge() {
        isMerged = true
        transXSpring.setTarget(-travelPx, ColorOsSpring.EAR_TRANS_X)
        scaleSpring.setTarget(MERGED_SCALE, ColorOsSpring.EAR_BADGE_SCALE)
    }

    /** A new number bumps the badge where it stands. */
    fun pop() {
        split()
        scaleSpring.setTargetWithVelocity(1f, POP_VELOCITY, ColorOsSpring.EAR_BADGE_SCALE)
    }

    fun snapToRest() {
        isMerged = false
        transXSpring.snapTo(0f)
        scaleSpring.snapTo(1f)
    }

    fun snapToMerged() {
        isMerged = true
        transXSpring.snapTo(-travelPx)
        scaleSpring.snapTo(MERGED_SCALE)
    }

    fun step(dtSeconds: Float): Boolean {
        val moving = transXSpring.step(dtSeconds)
        return scaleSpring.step(dtSeconds) || moving
    }

    private companion object {
        const val MERGED_SCALE = 0.4f
        const val FADE_SCALE_SPAN = 0.35f
        const val POP_VELOCITY = 3.5f
    }
}
