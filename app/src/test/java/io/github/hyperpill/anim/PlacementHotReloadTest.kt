package io.github.hyperpill.anim

import android.view.View
import io.github.hyperpill.anim.PillStackMorphController.MorphState
import io.github.hyperpill.model.DeviceScreenMetrics
import io.github.hyperpill.model.PillPlacementResolver
import org.junit.Assert.assertEquals
import org.junit.Test

/** A new lift or screen must reach the next morph without a restart. */
class PlacementHotReloadTest : MorphShellHost, PillStackMorphController.Listener {
    private var now = 1_000_000_000L
    private val controller = PillStackMorphController(this) { now }
    private var pending: Runnable? = null
    override val capsuleHeightPx = 135
    override val targetMorphPillWidthPx = 528

    override fun scheduleMorphFrame(runnable: Runnable) { pending = runnable }
    override fun cancelMorphFrame(runnable: Runnable) { pending = null }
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

    private fun collapseWith(screen: DeviceScreenMetrics, lift: Float): Pair<Float, Float> {
        val placement = PillPlacementResolver.resolve(screen, capsuleHeightPx, 456, lift)
        controller.placement = placement
        controller.beginStackScrub(this, emptyList(), 749f, 1200, 3f, 749f)
        controller.commitCollapseToPill(0f)
        val deadline = now + 2_000_000_000L
        while (controller.isActive && now < deadline) {
            val frame = pending ?: break
            pending = null
            now += 8_333_333L
            frame.run()
        }
        assertEquals(MorphState.IDLE_PILL, controller.state)
        return placement.targetBottomPx to controller.morphYSpring.value + capsuleHeightPx * 0.5f
    }

    @Test fun theNextCollapseLandsOnTheNewSpot() {
        val (rest, landed) = collapseWith(DeviceScreenMetrics.XIAOMI_14, 0f)
        assertEquals(rest, landed, 0.01f)
        val (liftedRest, liftedLanded) = collapseWith(DeviceScreenMetrics.XIAOMI_14, 120f)
        assertEquals(liftedRest, liftedLanded, 0.01f)
        assertEquals(120f, landed - liftedLanded, 0.01f)
        val (belowRest, belowLanded) = collapseWith(ULTRASONIC, 0f)
        assertEquals(belowRest, belowLanded, 0.01f)
    }
}
