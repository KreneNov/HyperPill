package io.github.hyperpill.anim

import android.view.View
import io.github.hyperpill.anim.PillStackMorphController.MorphState
import io.github.hyperpill.model.PillConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MorphHandoffTest : MorphShellHost, PillStackMorphController.Listener {
    private var now = 1_000_000_000L
    private val controller = PillStackMorphController(this) { now }
    private var pending: Runnable? = null
    private var commits = 0
    private var clears = 0
    private var landed = false
    private var lastAlpha = 0f
    override val capsuleHeightPx = 156
    override val targetMorphPillWidthPx = 528

    override fun scheduleMorphFrame(runnable: Runnable) {
        check(pending == null) { "Two callbacks for the same frame" }
        pending = runnable
    }

    override fun cancelMorphFrame(runnable: Runnable) {
        if (pending === runnable) pending = null
    }

    override fun applyCapsuleMorph(
        offsetX: Float, offsetY: Float, widthPx: Float, heightPx: Float, cornerRadiusPx: Float,
        shellAlpha: Float, contentAlpha: Float
    ) {
        val bottom = PillConstants.TARGET_PILL_SCREEN_BOTTOM + offsetY + (heightPx - capsuleHeightPx) / 2f
        assertTrue(bottom <= PillConstants.MAX_PILL_SCREEN_BOTTOM + 0.001f)
        assertTrue(widthPx > 0f && heightPx > 0f)
        assertTrue(cornerRadiusPx in 0f..minOf(widthPx, heightPx) / 2f)
        lastAlpha = shellAlpha * contentAlpha
    }

    override fun clearMorphVisualState(settledVisible: Boolean) {
        landed = settledVisible
        clears++
    }

    override fun onCommitCollapseBackend() { commits++ }
    override fun onSettledToPill() = Unit
    override fun onSettledToStack() = Unit
    override fun onRequestUpdateClipping(outerRow: View) = Unit
    override fun onMorphStateChanged(active: Boolean, state: MorphState) = Unit

    private fun frame() {
        val callback = checkNotNull(pending)
        pending = null
        now += 8_333_333L
        callback.run()
    }

    private fun finish() {
        val start = now
        while (pending != null && now - start < 1_000_000_000L) frame()
        assertTrue("handoff exceeded one response period", (now - start) * 1e-9f <=
            ColorOsSpring.MORPH_COLLAPSE_PROGRESS.response)
        assertFalse(controller.isActive)
        assertEquals(1, clears)
    }

    @Test fun collapseHasLiveContentAndCommitsExactlyOnce() {
        controller.beginStackScrub(this, emptyList(), 749f, 1200, 3f, 749f, 0)
        controller.commitCollapseToPill(0f)
        finish()
        assertEquals(1, commits)
        assertTrue(landed)
        assertEquals(1f, lastAlpha, 0f)
    }

    @Test fun interruptedCollapseReusesSpringsWithoutCommittingNumber() {
        controller.beginStackScrub(this, emptyList(), 749f, 1200, 3f, 749f, 0)
        controller.commitCollapseToPill(0f)
        repeat(9) { frame() }
        val before = controller.progressSpring.value
        val speed = controller.progressSpring.velocity
        assertTrue(controller.canReverseToStack)
        controller.reverseToStack()
        assertEquals(before, controller.progressSpring.value, 0f)
        assertEquals(speed, controller.progressSpring.velocity, 0f)
        repeat(4) { frame() }
        controller.catchExpandingStack()
        assertEquals(MorphState.SCRUBBING_FROM_STACK, controller.state)
        controller.onStackScrubMove(80f)
        repeat(4) { frame() }
        controller.cancelScrubBackToStack(0f)
        finish()
        assertEquals(0, commits)
        assertFalse(landed)
        assertEquals(MorphState.IDLE_STACK, controller.state)
    }

    @Test fun catchingAnExpansionKeepsVelocityAndRestoresFullContentAtHandoff() {
        controller.startExpandFromPill(this, emptyList(), 749f, 1200, 3f, 749f, 0, 0f)
        repeat(9) { frame() }
        val before = controller.currentProgress
        val speed = controller.progressSpring.velocity
        controller.catchExpandingStack()
        assertEquals(before, controller.currentProgress, 0f)
        assertEquals(speed, controller.progressSpring.velocity, 0f)
        controller.commitCollapseToPill(0f)
        while (commits == 0 && controller.isActive && now < 2_000_000_000L) frame()
        assertEquals(1, commits)
        assertEquals(1f, lastAlpha, 0f)
        finish()
        assertTrue(landed)
        assertEquals(1, commits)
    }

    @Test fun cancelPullUpDoesNotEnterNumberTwice() {
        controller.onPillPullUpMove(this, -100f, 1200, 3f, 749f, 0)
        repeat(8) { frame() }
        controller.cancelPillPullUpBackToRest(0f)
        finish()
        assertTrue(landed)
        assertEquals(0, commits)
    }
}
