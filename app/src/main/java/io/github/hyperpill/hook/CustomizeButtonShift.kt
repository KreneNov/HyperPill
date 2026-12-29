package io.github.hyperpill.hook

import android.animation.ValueAnimator
import android.view.View
import android.view.animation.DecelerateInterpolator
import io.github.hyperpill.anim.MorphBounds
import java.lang.ref.WeakReference

/**
 * Moves HyperOS's "Customize Lock screen" button with translationY, so its background and its touch area
 * stay together. HyperOS itself animates only alpha and scale on this view.
 */
internal class CustomizeButtonShift(onLayoutChanged: () -> Unit) {
    private var ref: WeakReference<View>? = null
    private val offset = TranslationOffset()
    private var shown = 0f
    private var target = 0f
    private var animator: ValueAnimator? = null
    private val location = IntArray(2)
    private val layoutListener = View.OnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
        if (l != ol || t != ot || r != or || b != ob) onLayoutChanged()
    }

    val view: View? get() = ref?.get()

    fun attach(button: View) {
        detach()
        ref = WeakReference(button)
        button.addOnLayoutChangeListener(layoutListener)
    }

    /** Gives the button back exactly as HyperOS placed it. */
    fun detach() {
        moveTo(0f, animate = false)
        view?.removeOnLayoutChangeListener(layoutListener)
        ref = null
    }

    /** From the layout, because the button's own location includes our shift and HyperOS's scale animation. */
    fun readUnshiftedBounds(out: MorphBounds) {
        val button = view
        val parent = button?.parent as? View
        if (button == null || parent == null) return out.set(0f, 0f, 0f, 0f)
        parent.getLocationOnScreen(location)
        val left = (location[0] + button.left).toFloat()
        val top = (location[1] + button.top).toFloat()
        out.set(left, top, left + button.width, top + button.height)
    }

    fun moveTo(deltaY: Float, animate: Boolean) {
        if (deltaY == target && (animate || shown == target)) return
        target = deltaY
        animator?.cancel()
        animator = null
        if (!animate) return apply(deltaY)
        animator = ValueAnimator.ofFloat(shown, deltaY).apply {
            duration = MOVE_MS
            interpolator = DecelerateInterpolator(2f)
            addUpdateListener { apply(it.animatedValue as Float) }
            start()
        }
    }

    private fun apply(deltaY: Float) {
        shown = deltaY
        view?.let { it.translationY = offset.place(it.translationY, deltaY) }
    }

    private companion object {
        const val MOVE_MS = 220L
    }
}
