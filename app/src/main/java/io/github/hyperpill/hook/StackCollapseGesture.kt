package io.github.hyperpill.hook

import kotlin.math.abs

/** Decides when a touch on the stack stops being a candidate for swipe-down collapse. */
internal object StackCollapseGesture {
    private const val SEEK_BAR_STEEPNESS = 2f

    /**
     * A SeekBar starts seeking as soon as the finger moves sideways past the slop, whatever its
     * vertical travel. Past that point only a clearly vertical swipe may still collapse the stack.
     */
    fun horizontalWins(dx: Float, dy: Float, touchSlop: Float, startedOnSeekBar: Boolean): Boolean {
        if (abs(dx) <= touchSlop) return false
        return if (startedOnSeekBar) dy <= abs(dx) * SEEK_BAR_STEEPNESS else abs(dx) >= abs(dy)
    }
}
