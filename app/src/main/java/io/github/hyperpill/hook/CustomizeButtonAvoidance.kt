package io.github.hyperpill.hook

import io.github.hyperpill.anim.MorphBounds
import kotlin.math.min

/** Decides how far HyperOS's "Customize Lock screen" button must move up to clear the collapsed Pill. */
internal object CustomizeButtonAvoidance {
    const val GAP_DP = 12f

    /** [button] is where HyperOS lays the button out, without our own shift. Screen pixels; 0 = leave it there. */
    fun deltaY(
        button: MorphBounds, pill: MorphBounds, gapPx: Float,
        pillShown: Boolean, stackExpanded: Boolean, immersiveShown: Boolean, inAod: Boolean
    ): Float {
        if (!pillShown || stackExpanded || immersiveShown || inAod) return 0f
        if (!isUsable(button) || !isUsable(pill) || !gapPx.isFinite()) return 0f
        val overlaps = button.left < pill.right && button.right > pill.left &&
            button.top < pill.bottom + gapPx && button.bottom > pill.top - gapPx
        return if (overlaps) min(0f, pill.top - gapPx - button.bottom) else 0f
    }

    private fun isUsable(b: MorphBounds) = b.left.isFinite() && b.top.isFinite() && b.right.isFinite() &&
        b.bottom.isFinite() && b.width > 0f && b.height > 0f
}

/** Adds an offset to a translation that HyperOS owns, and gives its own value back afterwards. */
internal class TranslationOffset {
    private var base = 0f
    private var written = Float.NaN

    /** Returns what to write now. A [current] we did not write came from HyperOS and is the new base. */
    fun place(current: Float, offset: Float): Float {
        if (current != written) base = current
        val y = base + offset
        written = if (offset == 0f) Float.NaN else y
        return y
    }
}
