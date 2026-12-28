package io.github.hyperpill.anim

import android.view.View
import android.view.ViewGroup
import io.github.hyperpill.anim.PillStackMorphController.MorphState
import io.github.hyperpill.model.PillPlacementMode
import io.github.hyperpill.model.PillPlacementResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** A card that already rests next to the pill must be squeezed into it, not dragged past it. */
class NearPillMorphTest : MorphShellHost, PillStackMorphController.Listener {
    private class Row(private var ty: Float, val h: Int) : View(null) {
        private var a = 1f
        private var sx = 1f
        private var sy = 1f
        private var px = 0f
        private var py = 0f
        override fun getTranslationY() = ty
        override fun setTranslationY(translationY: Float) { ty = translationY }
        override fun getAlpha() = a
        override fun setAlpha(alpha: Float) { a = alpha }
        override fun getScaleX() = sx
        override fun setScaleX(scaleX: Float) { sx = scaleX }
        override fun getScaleY() = sy
        override fun setScaleY(scaleY: Float) { sy = scaleY }
        override fun getPivotX() = px
        override fun setPivotX(pivotX: Float) { px = pivotX }
        override fun getPivotY() = py
        override fun setPivotY(pivotY: Float) { py = pivotY }

        fun drawnTop() = ty + py - py * sy
        fun drawnBottom() = ty + py + (h - py) * sy
    }

    private class Stack(val rows: List<Row>) : ViewGroup(null) {
        private var ty = 0f
        override fun getTranslationY() = ty
        override fun setTranslationY(translationY: Float) { ty = translationY }
        override fun getChildCount() = rows.size
        override fun getChildAt(index: Int): View? = rows.getOrNull(index)
        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) = Unit
    }

    private var now = 1_000_000_000L
    private val controller = PillStackMorphController(this) { now }.also { it.placement = V301_PLACEMENT }
    private var pending: Runnable? = null
    private var shellOffsetY = 0f
    private var shellAlpha = 0f
    private var shellWidth = 0f
    private var shellHeight = 0f
    private var onFrame: () -> Unit = {}
    override val capsuleHeightPx = 156
    override val targetMorphPillWidthPx = 528

    override fun scheduleMorphFrame(runnable: Runnable) { pending = runnable }
    override fun cancelMorphFrame(runnable: Runnable) { if (pending === runnable) pending = null }
    override fun applyCapsuleMorph(
        offsetX: Float, offsetY: Float, widthPx: Float, heightPx: Float, cornerRadiusPx: Float,
        shellAlpha: Float, contentAlpha: Float
    ) {
        shellOffsetY = offsetY
        this.shellAlpha = shellAlpha
        shellWidth = widthPx
        shellHeight = heightPx
    }
    override fun clearMorphVisualState(settledVisible: Boolean) = Unit
    override fun onCommitCollapseBackend() = Unit
    override fun onSettledToPill() = Unit
    override fun onSettledToStack() = Unit
    override fun onRequestUpdateClipping(outerRow: View) = Unit
    override fun onMorphStateChanged(active: Boolean, state: MorphState) = Unit
    override fun isMorphableStackChild(view: View) = true

    private fun inputs(rows: List<Row>) = rows.map {
        MorphCardInput(
            outerRow = it, cardView = it, visibleWidthPx = CARD_WIDTH, visibleHeightPx = it.h,
            screenTopPx = it.translationY
        )
    }

    private fun run() {
        val start = now
        while (pending != null && now - start < 1_500_000_000L) {
            val callback = checkNotNull(pending)
            pending = null
            now += 8_333_333L
            callback.run()
            onFrame()
        }
    }

    private fun collapse(stack: Stack) {
        controller.beginStackScrub(this, inputs(stack.rows), 0f, 1200, 3f, 749f, stack)
        controller.commitCollapseToPill(0f)
        run()
        assertEquals(MorphState.IDLE_PILL, controller.state)
    }

    private fun expand(stack: Stack) {
        controller.startExpandFromPill(this, inputs(stack.rows), 0f, 1200, 3f, 749f, 0f, stack)
        run()
        assertEquals(MorphState.IDLE_STACK, controller.state)
    }

    @Test fun effectiveSinkNeverPassesThePill() {
        val base = PillStackMorphController.computeCardMorphSinkY(0, 0f, 3f)
        var top = 700f
        while (top <= 2300f) {
            for (height in listOf(120f, 201f, 360f, 600f)) {
                val bottom = top + height
                val sink = PillStackMorphController.computeEffectiveSinkY(
                    base, top + height / 2f, bottom, PILL_CENTER, PILL_BOTTOM
                )
                assertTrue("sink=$sink", sink in 0f..base)
                assertTrue("top=$top h=$height", sink == 0f || bottom + sink <= PILL_BOTTOM + 0.01f)
                assertTrue(sink == 0f || top + height / 2f + sink <= PILL_CENTER + 0.01f)
            }
            top += 10f
        }
        // Far from the pill nothing changes.
        assertEquals(base, PillStackMorphController.computeEffectiveSinkY(base, 900f, 1100f, PILL_CENTER, PILL_BOTTOM), 0f)
        assertEquals(0f, PillStackMorphController.computeEffectiveSinkY(Float.NaN, 900f, 1100f, PILL_CENTER, PILL_BOTTOM), 0f)
    }

    @Test fun nearPillCardIsSqueezedTowardsThePillWidth() {
        val density = 3f
        val near = PillStackMorphController.computeCardMinScaleX(45f, 528f, 1116f, density)
        val far = PillStackMorphController.computeCardMinScaleX(80f * density, 528f, 1116f, density)
        assertEquals(0.62f, near, 1e-4f)
        assertEquals(PillStackMorphController.MIN_SCALE_X, far, 1e-4f)
        // A wide pill is the target itself, and never makes the card wider than the usual squeeze.
        assertEquals(0.70f, PillStackMorphController.computeCardMinScaleX(0f, 700f, 1000f, density), 1e-4f)
        assertEquals(PillStackMorphController.MIN_SCALE_X,
            PillStackMorphController.computeCardMinScaleX(0f, 990f, 1000f, density), 1e-4f)
        var previous = 0f
        for (dp in 0..100) {
            val scale = PillStackMorphController.computeCardMinScaleX(dp * density, 528f, 1116f, density)
            assertTrue("must relax smoothly at $dp dp", scale >= previous && (dp == 0 || scale - previous < 0.02f))
            previous = scale
        }
        assertEquals(1f, PillStackMorphController.computeCardMorphScaleX(1f, near), 1e-4f)
    }

    @Test fun lonelyNearPillCardStaysAboveTheRingBothWays() {
        for (expanding in listOf(false, true)) {
            val row = Row(ty = NEAR_TOP, h = 201)
            val stack = Stack(listOf(row))
            var narrowest = 1f
            onFrame = {
                assertTrue("card bottom ${row.drawnBottom() + stack.translationY}",
                    row.alpha == 0f || row.drawnBottom() + stack.translationY <= PILL_BOTTOM + 0.5f)
                if (row.alpha > 0f) narrowest = minOf(narrowest, row.scaleX)
            }
            if (expanding) expand(stack) else collapse(stack)
            assertTrue("expanding=$expanding narrowest visible scaleX=$narrowest", narrowest < 0.80f)
            assertEquals(1f, row.scaleX, 0f)
            assertEquals(1f, row.scaleY, 0f)
            assertEquals(0f, stack.translationY, 0f)
            assertEquals("HyperOS owns the row's translationY", NEAR_TOP, row.translationY, 0f)
        }
    }

    @Test fun shellStartsFromTheNearPillCardNotFromAnEmptySpot() {
        val cardOffset = NEAR_TOP + 201 / 2f - PILL_CENTER
        for (expanding in listOf(false, true)) {
            val stack = Stack(listOf(Row(ty = NEAR_TOP, h = 201)))
            onFrame = {
                assertTrue("expanding=$expanding: shell flew to $shellOffsetY, the card is at $cardOffset",
                    shellAlpha == 0f || shellOffsetY >= cardOffset - 6f)
            }
            if (expanding) expand(stack) else collapse(stack)
        }
    }

    @Test fun lowerCardsAreHeldBackWhenTheFirstOneHasRoomToSink() {
        for (expanding in listOf(false, true)) {
            val rows = listOf(Row(800f, 420), Row(1250f, 420), Row(1700f, 201), Row(1931f, 201))
            val stack = Stack(rows)
            var deepest = 0f
            onFrame = {
                deepest = maxOf(deepest, stack.translationY)
                for ((i, row) in rows.withIndex()) {
                    val bottom = row.drawnBottom() + stack.translationY
                    assertTrue("expanding=$expanding row $i bottom=$bottom alpha=${row.alpha}",
                        row.alpha == 0f || bottom <= PILL_BOTTOM + 0.5f)
                }
            }
            if (expanding) expand(stack) else collapse(stack)
            assertTrue("the first card still sinks: $deepest", deepest > 200f)
            for (row in rows) assertEquals("pivot must be centred again", row.h / 2f, row.pivotY, 0f)
        }
    }

    @Test fun farStackKeepsItsAnchorAndTravel() {
        val row = Row(ty = 800f, h = 420)
        val stack = Stack(listOf(row))
        controller.beginStackScrub(this, inputs(stack.rows), 0f, 1200, 3f, 749f, stack)
        assertEquals(800f, controller.anchorBounds.top, 0f)
        controller.onStackScrubMove(277f)
        repeat(60) { pending?.let { pending = null; now += 8_333_333L; it.run() } }
        val p = controller.currentProgress
        assertEquals(PillStackMorphController.computeCardMorphSinkY(0, p, 3f), stack.translationY, 1f)
        assertTrue(abs(row.scaleX - PillStackMorphController.computeCardMorphScaleX(p)) < 0.005f)
    }

    /** The pill under a high ultrasonic sensor: neither the cards nor the shell may cross the ring. */
    private fun assertRingStaysClear(rows: List<Row>, stack: Stack, step: String) {
        val fod = checkNotNull(ULTRASONIC.fodRect)
        val centerY = controller.pillBounds.centerY + shellOffsetY
        val top = centerY - shellHeight / 2f
        if (shellAlpha > 0f) {
            assertTrue("$step: shell top $top is over the ring", top >= fod.bottom)
            assertTrue("$step: shell bottom", centerY + shellHeight / 2f <= controller.placement.maxBottomPx + 0.5f)
            assertTrue("$step: shell $shellWidth px wide reaches the shortcuts",
                shellWidth <= ULTRASONIC.screenWidthPx - 2 * 109f * 3.5f + 1f)
        }
        for (row in rows) {
            val bottom = row.drawnBottom() + stack.translationY
            assertTrue("$step: card bottom $bottom alpha=${row.alpha}", row.alpha == 0f || bottom <= fod.top - 27f)
        }
    }

    private fun placeBelowTheRing() {
        controller.placement = PillPlacementResolver.resolve(ULTRASONIC, capsuleHeightPx, 532, 0f)
        assertEquals(PillPlacementMode.BELOW_FOD, controller.placement.resolvedMode)
    }

    @Test fun pillBelowTheRing_scrubCommitAndExpandNeverCrossIt() {
        placeBelowTheRing()
        for (expanding in listOf(false, true)) {
            val rows = listOf(Row(900f, 420), Row(1400f, 420), Row(2050f, 240))
            val stack = Stack(rows)
            onFrame = { assertRingStaysClear(rows, stack, "expanding=$expanding") }
            if (expanding) {
                controller.startExpandFromPill(this, inputs(rows), 0f, 1440, 3.5f, 875f, 0f, stack)
                run()
                assertEquals(MorphState.IDLE_STACK, controller.state)
            } else {
                controller.beginStackScrub(this, inputs(rows), 0f, 1440, 3.5f, 875f, stack)
                for (dy in 0..1000 step 25) {
                    controller.onStackScrubMove(dy.toFloat())
                    pending?.let { pending = null; now += 8_333_333L; it.run() }
                    assertRingStaysClear(rows, stack, "scrub $dy")
                }
                controller.commitCollapseToPill(6000f)
                run()
                assertEquals(MorphState.IDLE_PILL, controller.state)
            }
            for (row in rows) assertEquals(1f, row.scaleX, 0f)
        }
    }

    @Test fun pillBelowTheRing_pullUpStopsUnderTheRing() {
        placeBelowTheRing()
        for (dy in 0..3000 step 60) {
            controller.onPillPullUpMove(this, -dy.toFloat(), 1440, 3.5f, 875f)
            pending?.let { pending = null; now += 8_333_333L; it.run() }
            assertRingStaysClear(emptyList(), Stack(emptyList()), "pull $dy")
        }
        controller.cancelPillPullUpBackToRest(0f)
        run()
        assertEquals(MorphState.IDLE_PILL, controller.state)
        assertEquals(controller.placement.targetBottomPx, controller.pillBounds.bottom, 0f)
    }

    private companion object {
        const val CARD_WIDTH = 1116
        val PILL_BOTTOM = V301_PLACEMENT.targetBottomPx
        val PILL_CENTER = PILL_BOTTOM - 78f
        const val NEAR_TOP = 2000f
    }
}
