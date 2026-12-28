package io.github.hyperpill.anim

import android.view.View
import android.view.ViewGroup
import io.github.hyperpill.anim.PillStackMorphController.MorphState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A row can join the stack while the finger rests just past touch slop, before anything has moved. */
class MorphRowAdoptionTest : MorphShellHost, PillStackMorphController.Listener {
    private class Row : View(null) {
        private var a = 1f
        override fun getAlpha() = a
        override fun setAlpha(alpha: Float) { a = alpha }
    }

    private class Stack : ViewGroup(null) {
        val rows = ArrayList<View>()
        override fun getChildCount() = rows.size
        override fun getChildAt(index: Int): View? = rows.getOrNull(index)
        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) = Unit
    }

    private var now = 1_000_000_000L
    private val controller = PillStackMorphController(this) { now }.also { it.placement = V301_PLACEMENT }
    private var pending: Runnable? = null
    override val capsuleHeightPx = 156
    override val targetMorphPillWidthPx = 528

    override fun scheduleMorphFrame(runnable: Runnable) { pending = runnable }
    override fun cancelMorphFrame(runnable: Runnable) { if (pending === runnable) pending = null }
    override fun applyCapsuleMorph(
        offsetX: Float, offsetY: Float, widthPx: Float, heightPx: Float, cornerRadiusPx: Float,
        shellAlpha: Float, contentAlpha: Float
    ) = Unit
    override fun clearMorphVisualState(settledVisible: Boolean) = Unit
    override fun onCommitCollapseBackend() = Unit
    override fun onSettledToPill() = Unit
    override fun onSettledToStack() = Unit
    override fun onRequestUpdateClipping(outerRow: View) = Unit
    override fun onMorphStateChanged(active: Boolean, state: MorphState) = Unit
    override fun isMorphableStackChild(view: View) = true

    private fun scrubTo(dy: Float) {
        controller.onStackScrubMove(dy)
        repeat(40) {
            pending?.let { pending = null; now += 8_333_333L; it.run() }
        }
    }

    @Test fun aRowThatArrivesBeforeTheDragMovesFadesWithTheOthers() {
        val stack = Stack().apply { rows += Row(); rows += Row() }
        controller.beginStackScrub(this, emptyList(), 1760f, 1200, 3f, 749f, stack)
        scrubTo(2f)
        assertTrue("p=${controller.currentProgress}", controller.currentProgress >= 0.99f)
        val late = Row()
        stack.rows += late

        scrubTo(110f)
        assertTrue("p=${controller.currentProgress}", controller.currentProgress in 0.7f..0.9f)
        assertTrue("tracked rows must be fading: ${stack.rows[0].alpha}", stack.rows[0].alpha < 0.95f)
        assertEquals("the late row must match the others", stack.rows[0].alpha, late.alpha, 0.01f)

        scrubTo(400f)
        assertEquals(0f, stack.rows[0].alpha, 0f)
        assertEquals("the late row must be gone with the others", 0f, late.alpha, 0f)
    }
}
