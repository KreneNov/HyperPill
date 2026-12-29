package io.github.hyperpill.hook

import android.graphics.Matrix
import android.view.View
import android.view.ViewGroup
import io.github.hyperpill.anim.ImmersiveClockTransform
import io.github.hyperpill.anim.ImmersiveLayoutSpec
import io.github.hyperpill.anim.ImmersiveMediaController

/**
 * Moves the native clock into the free area above the full-screen cover.
 *
 * HyperOS splits the clock into two sibling containers (hours behind the wallpaper subject, minutes in
 * front of it), so both get the same matrix. The animation matrix is separate from scale and
 * translation, which HyperOS animates for AOD: nothing of its state is overwritten, and null restores it.
 */
internal class ImmersiveClockLayers {
    private val transform = ImmersiveClockTransform()
    private val matrix = Matrix()
    private var hours: View? = null
    private var minutes: View? = null
    private var between = emptyList<View>()
    private var spec: ImmersiveLayoutSpec? = null
    private var lastFlight = Float.NaN
    private var lastPull = Float.NaN

    val attached get() = hours != null

    /** Returns the lowest clock layer, which the player's backdrop must go under, or null. */
    fun attach(
        clock: View, secondary: View?, contentTop: Float, contentBottom: Float, layout: ImmersiveLayoutSpec
    ): View? {
        release()
        val parent = clock.parent as? ViewGroup ?: return null
        if (secondary != null && secondary.parent !== parent) return null
        val region = layout.clockRegion
        if (!transform.fit(contentTop, contentBottom, region.top, region.bottom)) return null
        val a = parent.indexOfChild(clock)
        val b = if (secondary == null) a else parent.indexOfChild(secondary)
        // The cut-out wallpaper subject would otherwise stand in front of the player.
        between = (minOf(a, b) + 1 until maxOf(a, b)).map(parent::getChildAt)
        hours = clock
        minutes = secondary
        spec = layout
        return if (b < a) secondary else clock
    }

    fun apply(motion: ImmersiveMediaController) {
        val clock = hours ?: return
        val layout = spec ?: return
        val flight = motion.flight
        val pull = motion.pullFraction
        if (flight == lastFlight && pull == lastPull) return
        lastFlight = flight
        lastPull = pull
        transform.update(flight)
        matrix.setScale(transform.scale, transform.scale, clock.width * 0.5f, 0f)
        matrix.postTranslate(0f, transform.translationY)
        if (pull > 0f) {
            val shrink = motion.pullScale
            matrix.postScale(shrink, shrink, layout.backdropRect.cx, layout.safeBottom)
        }
        clock.setAnimationMatrix(matrix)
        minutes?.setAnimationMatrix(matrix)
        val visible = 1f - motion.backdropAlpha
        for (i in between.indices) between[i].transitionAlpha = visible
    }

    fun release() {
        hours?.setAnimationMatrix(null)
        minutes?.setAnimationMatrix(null)
        for (view in between) view.transitionAlpha = 1f
        hours = null
        minutes = null
        between = emptyList()
        spec = null
        lastFlight = Float.NaN
        lastPull = Float.NaN
        transform.reset()
    }
}
