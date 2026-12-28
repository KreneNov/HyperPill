package io.github.hyperpill.ui

import io.github.hyperpill.anim.PillStackMorphController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HyperPillViewMathTest {

    @Test
    fun slideBoundary_assignsComplementaryRegionsInBothDirections() {
        val width = 528f
        var previous = width
        for (frame in 0..100) {
            val p = frame / 100f
            val outAlpha = HyperPillView.computeOutgoingAlpha(p)
            val inAlpha = HyperPillView.computeIncomingAlpha(p)
            val right = HyperPillView.slideBoundary(width, outAlpha, inAlpha, true)
            val left = HyperPillView.slideBoundary(width, outAlpha, inAlpha, false)
            assertEquals(width, left + right, 1e-4f)
            assertTrue(right in 0f..previous)
            previous = right
        }
        assertEquals(0f, previous, 0f)
    }

    /** What View#getLocationOnScreen reports for the top left corner of a scaled, translated view. */
    private fun locationOnScreenY(layoutTop: Float, translationY: Float, pivotY: Float, scaleY: Float) =
        layoutTop + translationY + pivotY - pivotY * scaleY

    @Test
    fun layoutTop_isTheSameInTheMiddleOfTheAppearSquash() {
        val layoutTop = 2490f
        for (scaleY in listOf(0.78f, 0.91f, 1f, 1.22f)) for (translationY in listOf(-419f, -299f, 0f)) {
            val seen = locationOnScreenY(layoutTop, translationY, pivotY = 78f, scaleY = scaleY)
            assertEquals(
                "scaleY=$scaleY translationY=$translationY",
                layoutTop, HyperPillView.layoutScreenTop(seen, translationY, pivotY = 78f, scaleY = scaleY), 0.01f
            )
        }
    }

    @Test
    fun constants_matchCarouselTuning() {
        assertEquals(4f, HyperPillView.VERTICAL_TOUCH_PAD_DP, 0f)
        assertEquals(12f, HyperPillView.BLUR_SLIDE_DISTANCE_DP, 0f)
        assertEquals(12f, HyperPillView.MAX_BLUR_SLIDE_OFFSET_DP, 0f)
        assertEquals(12f, HyperPillView.MAX_INITIAL_OUTGOING_OFFSET_DP, 0f)
        assertEquals(8, HyperPillView.MAX_NODE_BLUR_PX_INT)
        assertEquals(8f, HyperPillView.OUTGOING_MAX_BLUR_PX, 0f)
        assertEquals(6f, HyperPillView.INCOMING_MAX_BLUR_PX, 0f)
    }

    @Test
    fun isPointInPillVisualBounds_enforcesStrictHorizontalAnd4dpVerticalBounds() {
        val visualLeft = 180f
        val visualRight = 620f
        val visualTop = 0f
        val visualBottom = 135f
        val verticalPadPx = 12f // 4dp @ 3x density

        // Inside glass shell and exact horizontal edges
        assertTrue(HyperPillView.isPointInPillVisualBounds(180f, 67f, visualLeft, visualRight, visualTop, visualBottom, verticalPadPx))
        assertTrue(HyperPillView.isPointInPillVisualBounds(620f, 67f, visualLeft, visualRight, visualTop, visualBottom, verticalPadPx))
        assertTrue(HyperPillView.isPointInPillVisualBounds(400f, 0f, visualLeft, visualRight, visualTop, visualBottom, verticalPadPx))
        assertTrue(HyperPillView.isPointInPillVisualBounds(400f, 135f, visualLeft, visualRight, visualTop, visualBottom, verticalPadPx))

        // Vertical padding up to 4dp accepted, beyond rejected
        assertTrue(HyperPillView.isPointInPillVisualBounds(400f, -12f, visualLeft, visualRight, visualTop, visualBottom, verticalPadPx))
        assertTrue(HyperPillView.isPointInPillVisualBounds(400f, 147f, visualLeft, visualRight, visualTop, visualBottom, verticalPadPx))
        assertFalse(HyperPillView.isPointInPillVisualBounds(400f, -12.1f, visualLeft, visualRight, visualTop, visualBottom, verticalPadPx))
        assertFalse(HyperPillView.isPointInPillVisualBounds(400f, 147.1f, visualLeft, visualRight, visualTop, visualBottom, verticalPadPx))

        // Strictly ZERO horizontal padding in empty outerContainerWidthPx flanks
        assertFalse(HyperPillView.isPointInPillVisualBounds(179.9f, 67f, visualLeft, visualRight, visualTop, visualBottom, verticalPadPx))
        assertFalse(HyperPillView.isPointInPillVisualBounds(620.1f, 67f, visualLeft, visualRight, visualTop, visualBottom, verticalPadPx))
        assertFalse(HyperPillView.isPointInPillVisualBounds(10f, 67f, visualLeft, visualRight, visualTop, visualBottom, verticalPadPx))

        // Tracks rubber-band X shift accurately
        val shiftedLeft = visualLeft + 24f
        val shiftedRight = visualRight + 24f
        assertFalse(HyperPillView.isPointInPillVisualBounds(190f, 67f, shiftedLeft, shiftedRight, visualTop, visualBottom, verticalPadPx))
        assertTrue(HyperPillView.isPointInPillVisualBounds(635f, 67f, shiftedLeft, shiftedRight, visualTop, visualBottom, verticalPadPx))

        // Empty/invalid bounds always reject
        assertFalse(HyperPillView.isPointInPillVisualBounds(180f, 67f, 180f, 180f, visualTop, visualBottom, verticalPadPx))
        assertFalse(HyperPillView.isPointInPillVisualBounds(400f, 0f, visualLeft, visualRight, 10f, 10f, verticalPadPx))
    }

    @Test
    fun blurSlideCurves_overlapCrossfadeStaysDenseWithoutHollowMidpoint() {
        // Outgoing alpha boundaries: 1.0 at 0.0, 0.0 at 0.50 and beyond
        assertEquals(1.0f, HyperPillView.computeOutgoingAlpha(0f), 1e-4f)
        assertEquals(0.76f, HyperPillView.computeOutgoingAlpha(0.12f), 1e-4f)
        assertEquals(0.50f, HyperPillView.computeOutgoingAlpha(0.25f), 1e-4f)
        assertEquals(0.0f, HyperPillView.computeOutgoingAlpha(0.50f), 1e-4f)
        assertEquals(0.0f, HyperPillView.computeOutgoingAlpha(1.0f), 1e-4f)

        // Incoming alpha boundaries: 0.0 up to 0.12, 1.0 at 0.70 and beyond
        assertEquals(0.0f, HyperPillView.computeIncomingAlpha(0f), 1e-4f)
        assertEquals(0.0f, HyperPillView.computeIncomingAlpha(0.12f), 1e-4f)
        assertEquals((0.25f - 0.12f) / 0.58f, HyperPillView.computeIncomingAlpha(0.25f), 1e-4f)
        assertEquals((0.50f - 0.12f) / 0.58f, HyperPillView.computeIncomingAlpha(0.50f), 1e-4f)
        assertEquals(1.0f, HyperPillView.computeIncomingAlpha(0.70f), 1e-4f)
        assertEquals(1.0f, HyperPillView.computeIncomingAlpha(1.0f), 1e-4f)

        // Combined overlap density 1 - (1 - outA) * (1 - inA) hits analytical min ~0.5776 at p = 0.35
        var minCombinedAlpha = 1f
        for (i in 0..100) {
            val p = i / 100f
            val outA = HyperPillView.computeOutgoingAlpha(p)
            val inA = HyperPillView.computeIncomingAlpha(p)
            val combined = 1f - (1f - outA) * (1f - inA)
            if (combined < minCombinedAlpha) minCombinedAlpha = combined
        }
        assertEquals(1f - (0.70f * 0.35f / 0.58f), minCombinedAlpha, 0.005f)
        assertTrue("combined overlap density dropped to $minCombinedAlpha", minCombinedAlpha >= 0.57f)

        // Scales: outgoing 1.0 -> 0.90, incoming 1.06 -> 1.0
        assertEquals(1.0f, HyperPillView.computeOutgoingScale(0f), 1e-4f)
        assertEquals(0.95f, HyperPillView.computeOutgoingScale(0.5f), 1e-4f)
        assertEquals(0.90f, HyperPillView.computeOutgoingScale(1f), 1e-4f)
        assertEquals(1.06f, HyperPillView.computeIncomingScale(0f), 1e-4f)
        assertEquals(1.03f, HyperPillView.computeIncomingScale(0.5f), 1e-4f)
        assertEquals(1.0f, HyperPillView.computeIncomingScale(1f), 1e-4f)

        // Blur: outgoing 0 -> 8px (by p = 0.50), incoming 6px -> 0
        assertEquals(0f, HyperPillView.computeOutgoingBlurPx(0f), 1e-4f)
        assertEquals(4f, HyperPillView.computeOutgoingBlurPx(0.25f), 1e-4f)
        assertEquals(8f, HyperPillView.computeOutgoingBlurPx(0.50f), 1e-4f)
        assertEquals(8f, HyperPillView.computeOutgoingBlurPx(1f), 1e-4f)
        assertEquals(6f, HyperPillView.computeIncomingBlurPx(0f), 1e-4f)
        assertEquals(3f, HyperPillView.computeIncomingBlurPx(0.5f), 1e-4f)
        assertEquals(0f, HyperPillView.computeIncomingBlurPx(1f), 1e-4f)
    }

    @Test
    fun formatChronometerDuration_formatsMinutesAndHoursAccurately() {
        assertEquals("00:00", HyperPillView.formatChronometerDuration(0L))
        assertEquals("00:00", HyperPillView.formatChronometerDuration(-5_000L))
        assertEquals("02:17", HyperPillView.formatChronometerDuration(137_000L))
        assertEquals("1:01:05", HyperPillView.formatChronometerDuration(3_665_000L))
    }

    @Test
    fun clampInitialOutgoingOffsetPx_clampsStrictlyTo12dpRange() {
        val maxPx = 36f // 12dp @ 3x density
        assertEquals(0f, HyperPillView.clampInitialOutgoingOffsetPx(0f, maxPx), 0f)
        assertEquals(24f, HyperPillView.clampInitialOutgoingOffsetPx(24f, maxPx), 0f)
        assertEquals(-24f, HyperPillView.clampInitialOutgoingOffsetPx(-24f, maxPx), 0f)
        assertEquals(36f, HyperPillView.clampInitialOutgoingOffsetPx(140f, maxPx), 0f)
        assertEquals(-36f, HyperPillView.clampInitialOutgoingOffsetPx(-140f, maxPx), 0f)
    }

    @Test
    fun computeCenteredNodeDrawX_centersRecordedWidthInsideDynamicCapsule() {
        // Narrow recorded card inside wider live capsule, zero slide -> positive half delta
        assertEquals(
            100f,
            HyperPillView.computeCenteredNodeDrawX(
                currentCapsuleWidthPx = 600f,
                recordedWidthPx = 400f,
                slideOffsetPx = 0f
            ),
            1e-4f
        )
        // Wide recorded card inside narrower live capsule, zero slide -> symmetric negative half delta
        assertEquals(
            -100f,
            HyperPillView.computeCenteredNodeDrawX(
                currentCapsuleWidthPx = 400f,
                recordedWidthPx = 600f,
                slideOffsetPx = 0f
            ),
            1e-4f
        )
        // Adds slide offset cleanly without shifting center bias
        assertEquals(
            -124f,
            HyperPillView.computeCenteredNodeDrawX(
                currentCapsuleWidthPx = 400f,
                recordedWidthPx = 600f,
                slideOffsetPx = -24f
            ),
            1e-4f
        )
        assertEquals(
            142f,
            HyperPillView.computeCenteredNodeDrawX(
                currentCapsuleWidthPx = 600f,
                recordedWidthPx = 400f,
                slideOffsetPx = 42f
            ),
            1e-4f
        )
    }

    @Test
    fun blurSlideOffsets_stayStrictlyClampedWithin12dpAndConvergeToZero() {
        val maxSlidePx = 36f // 12dp @ 3x density

        // Incoming fromRight = true: starts at +36px, converges strictly to 0px
        assertEquals(maxSlidePx, HyperPillView.computeIncomingSlideOffsetPx(fromRight = true, p = 0f, maxSlidePx = maxSlidePx), 1e-4f)
        assertEquals(maxSlidePx * 0.5f, HyperPillView.computeIncomingSlideOffsetPx(fromRight = true, p = 0.5f, maxSlidePx = maxSlidePx), 1e-4f)
        assertEquals(0f, HyperPillView.computeIncomingSlideOffsetPx(fromRight = true, p = 1f, maxSlidePx = maxSlidePx), 1e-4f)

        // Incoming fromRight = false: starts at -36px, converges strictly to 0px
        assertEquals(-maxSlidePx, HyperPillView.computeIncomingSlideOffsetPx(fromRight = false, p = 0f, maxSlidePx = maxSlidePx), 1e-4f)
        assertEquals(-maxSlidePx * 0.5f, HyperPillView.computeIncomingSlideOffsetPx(fromRight = false, p = 0.5f, maxSlidePx = maxSlidePx), 1e-4f)
        assertEquals(0f, HyperPillView.computeIncomingSlideOffsetPx(fromRight = false, p = 1f, maxSlidePx = maxSlidePx), 1e-4f)

        // Outgoing with extreme initial offsets (+/-200px) stays strictly inside [-36, +36]
        for (startX in listOf(-200f, -36f, 0f, 36f, 200f)) {
            for (fromRight in booleanArrayOf(true, false)) {
                for (step in -5..15) {
                    val p = step / 10f
                    val outX = HyperPillView.computeOutgoingSlideOffsetPx(startX, fromRight, p, maxSlidePx)
                    val inX = HyperPillView.computeIncomingSlideOffsetPx(fromRight, p, maxSlidePx)
                    assertTrue("outX=$outX exceeded [-$maxSlidePx, $maxSlidePx]", outX in -maxSlidePx..maxSlidePx)
                    assertTrue("inX=$inX exceeded [-$maxSlidePx, $maxSlidePx]", inX in -maxSlidePx..maxSlidePx)
                }
            }
        }
        assertEquals(-maxSlidePx, HyperPillView.computeOutgoingSlideOffsetPx(200f, fromRight = true, p = 1f, maxSlidePx = maxSlidePx), 1e-4f)
        assertEquals(maxSlidePx, HyperPillView.computeOutgoingSlideOffsetPx(-200f, fromRight = false, p = 1f, maxSlidePx = maxSlidePx), 1e-4f)
    }

    @Test
    fun actionButtonsWorkOnceTheLandingPillShowsThem() {
        assertTrue(HyperPillView.areActionButtonsLive(isMorphing = false, contentAlpha = 1f))
        for (p in listOf(0f, 0.05f, 0.12f)) {
            val alpha = PillStackMorphController.computeContentAlpha(p, true)
            assertTrue("p=$p alpha=$alpha", HyperPillView.areActionButtonsLive(isMorphing = true, contentAlpha = alpha))
        }
        val stillAStack = PillStackMorphController.computeContentAlpha(0.45f, true)
        assertTrue(!HyperPillView.areActionButtonsLive(isMorphing = true, contentAlpha = stillAStack))
    }
}
