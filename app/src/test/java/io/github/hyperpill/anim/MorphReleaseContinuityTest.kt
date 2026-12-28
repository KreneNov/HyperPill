package io.github.hyperpill.anim

import android.view.View
import io.github.hyperpill.anim.PillStackMorphController.MorphState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Letting go of (or grabbing) the capsule must not teleport it. With no finger velocity a spring
 * moves only a few px in the first 120Hz frame, so a larger step is a discontinuity.
 */
class MorphReleaseContinuityTest : MorphShellHost, PillStackMorphController.Listener {
    private var now = 1_000_000_000L
    private val controller = PillStackMorphController(this) { now }.also { it.placement = V301_PLACEMENT }
    private var pending: Runnable? = null
    private var offsetY = 0f
    private var width = 0f
    private var height = 0f
    private var lastStep = 0f
    private var landingJump = Float.NaN
    override val capsuleHeightPx = 156
    override val targetMorphPillWidthPx = 528

    override fun scheduleMorphFrame(runnable: Runnable) { pending = runnable }
    override fun cancelMorphFrame(runnable: Runnable) { if (pending === runnable) pending = null }
    override fun applyCapsuleMorph(
        offsetX: Float, offsetY: Float, widthPx: Float, heightPx: Float, cornerRadiusPx: Float,
        shellAlpha: Float, contentAlpha: Float
    ) {
        lastStep = abs(offsetY - this.offsetY)
        this.offsetY = offsetY
        width = widthPx
        height = heightPx
    }

    override fun clearMorphVisualState(settledVisible: Boolean) {
        // The live pill is drawn at offset 0 from here on; only travel beyond the last frame's is a jump.
        if (settledVisible) landingJump = abs(offsetY) - lastStep
    }
    override fun onCommitCollapseBackend() = Unit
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

    private fun pull(dy: Float) {
        controller.onPillPullUpMove(this, dy, 1200, 3f, 749f)
        repeat(40) { if (pending != null) frame() }
    }

    /** [natural] is how far the capsule was already travelling per frame before [change]. */
    private fun assertContinuous(label: String, natural: Float = 0f, change: () -> Unit) {
        val y = offsetY
        val w = width
        val h = height
        change()
        if (pending != null) frame()
        val step = maxOf(abs(offsetY - y), abs(width - w) / 2f, abs(height - h) / 2f)
        assertTrue(
            "$label at p=${controller.currentProgress}: offsetY $y -> $offsetY, " +
                "width $w -> $width, height $h -> $height",
            step <= natural + MAX_FIRST_FRAME_STEP_PX
        )
    }

    @Test fun cancellingAPullUpStartsFromTheHeldPosition() {
        pull(-60f)
        assertTrue("the pull must have lifted the capsule: $offsetY", offsetY < -15f)
        assertContinuous("cancel") { controller.cancelPillPullUpBackToRest(0f) }
    }

    @Test fun cancellingALongPullUpStartsFromTheHeldPosition() {
        pull(-150f)
        assertContinuous("cancel") { controller.cancelPillPullUpBackToRest(0f) }
    }

    @Test fun committingAPullUpExpandsFromTheHeldPosition() {
        pull(-150f)
        assertContinuous("expand") {
            controller.startExpandFromPill(this, emptyList(), 749f, 1200, 3f, 749f, 0f)
        }
    }

    @Test fun releasingAStackScrubNearThePillStartsFromTheHeldPosition() {
        controller.beginStackScrub(this, emptyList(), 1760f, 1200, 3f, 749f)
        var dy = 0f
        while (controller.currentProgress > 0.08f && dy < 2000f) {
            dy += 10f
            controller.onStackScrubMove(dy)
            repeat(40) { if (pending != null) frame() }
        }
        assertTrue("p=${controller.currentProgress}", controller.currentProgress in 0.04f..0.08f)
        assertContinuous("commit") { controller.commitCollapseToPill(0f) }
    }

    @Test fun grabbingALandingCapsuleKeepsItWhereItIs() {
        pull(-150f)
        controller.cancelPillPullUpBackToRest(0f)
        repeat(2) { frame() }
        val before = offsetY
        frame()
        assertTrue("p=${controller.currentProgress}", controller.currentProgress > 0f && controller.isActive)
        assertContinuous("grab", abs(offsetY - before)) { controller.onPillPullUpMove(this, -1f, 1200, 3f, 749f) }
    }

    @Test fun grabbingAnExpansionThatJustStartedKeepsItWhereItIs() {
        controller.startExpandFromPill(this, emptyList(), 1760f, 1200, 3f, 749f, 0f)
        var before = offsetY
        while (controller.currentProgress < 0.04f) {
            before = offsetY
            frame()
        }
        assertTrue("p=${controller.currentProgress}", controller.currentProgress < 0.11f)
        assertContinuous("catch", abs(offsetY - before)) { controller.catchExpandingStack() }
    }

    @Test fun aCancelledPullLandsWithoutAJumpWhateverItsLength() {
        for (dy in listOf(-20f, -40f, -60f, -100f, -150f, -300f)) {
            landingJump = Float.NaN
            pull(dy)
            controller.cancelPillPullUpBackToRest(0f)
            val start = now
            while (pending != null && now - start < 1_000_000_000L) frame()
            assertEquals(MorphState.IDLE_PILL, controller.state)
            assertTrue("pull $dy jumped $landingJump px on landing", landingJump <= MAX_LANDING_JUMP_PX)
        }
    }

    private companion object {
        const val MAX_FIRST_FRAME_STEP_PX = 6f
        const val MAX_LANDING_JUMP_PX = 2f
    }
}
