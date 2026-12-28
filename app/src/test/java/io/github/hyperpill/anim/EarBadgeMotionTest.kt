package io.github.hyperpill.anim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs

/** ColorOS `EarTransX`: the count badge splits off the capsule and merges back into it. */
class EarBadgeMotionTest {
    private val travel = 36f

    private fun EarBadgeMotion.assertSane() {
        assertTrue(translationX.isFinite() && scale.isFinite() && alpha.isFinite())
        assertTrue("alpha=$alpha", alpha in 0f..1f)
        assertTrue("scale=$scale", scale in 0f..1.3f)
        assertTrue("x=$translationX", translationX in -travel * 1.2f..travel * 0.3f)
    }

    private fun settle(motion: EarBadgeMotion, dt: Float): Float {
        var seconds = 0f
        while (motion.step(dt)) {
            motion.assertSane()
            seconds += minOf(dt, ColorOsSpring.MAX_DT_SECONDS)
            assertTrue("did not converge", seconds < 2f)
        }
        motion.assertSane()
        assertTrue(motion.isSettled)
        return seconds
    }

    @Test fun usesTheColorOsParameters() {
        assertEquals(0.30f, ColorOsSpring.EAR_TRANS_X.bounce, 0f)
        assertEquals(0.48f, ColorOsSpring.EAR_TRANS_X.response, 0f)
        assertEquals(0.70f, ColorOsSpring.EAR_TRANS_X.dampingRatio, 1e-4f)
        val w = (2.0 * PI / 0.48).toFloat()
        assertEquals(w * w, ColorOsSpring.EAR_TRANS_X.stiffness, 0.05f)
        assertEquals(0.45f, ColorOsSpring.EAR_BADGE_SCALE.bounce, 0f)
        assertEquals(0.48f, ColorOsSpring.EAR_BADGE_SCALE.response, 0f)
    }

    @Test fun splitAndMergeConvergeAtEveryFrameRate() {
        for (hz in listOf(30, 60, 90, 120, 144)) {
            val motion = EarBadgeMotion(travel)
            motion.snapToMerged()
            assertEquals(-travel, motion.translationX, 0f)
            assertEquals(0f, motion.alpha, 0f)

            motion.split()
            settle(motion, 1f / hz)
            assertEquals(0f, motion.translationX, 0f)
            assertEquals(1f, motion.scale, 0f)
            assertEquals(1f, motion.alpha, 0f)

            motion.merge()
            settle(motion, 1f / hz)
            assertEquals(-travel, motion.translationX, 0f)
            assertEquals(0f, motion.alpha, 0f)
        }
    }

    @Test fun reversingMidwayIsContinuous() {
        val motion = EarBadgeMotion(travel)
        motion.snapToMerged()
        motion.split()
        repeat(8) { motion.step(1f / 120f) }
        val x = motion.translationX
        val scale = motion.scale
        motion.merge()
        assertEquals(x, motion.translationX, 0f)
        assertEquals(scale, motion.scale, 0f)
        motion.step(1f / 120f)
        assertTrue(abs(motion.translationX - x) < travel * 0.15f)
        motion.split()
        settle(motion, 1f / 120f)
        assertEquals(0f, motion.translationX, 0f)
    }

    @Test fun popKeepsTheBadgeInPlaceAndReturnsToRest() {
        val motion = EarBadgeMotion(travel)
        assertTrue(motion.isSettled)
        motion.pop()
        assertFalse(motion.isSettled)
        assertEquals("no jump on the first frame", 1f, motion.scale, 0f)
        var peak = 1f
        while (motion.step(1f / 120f)) {
            motion.assertSane()
            peak = maxOf(peak, motion.scale)
            assertEquals(1f, motion.alpha, 0f)
        }
        assertTrue("peak=$peak", peak in 1.05f..1.25f)
        assertEquals(1f, motion.scale, 0f)
    }

    @Test fun badFrameTimesNeverProduceNaN() {
        val motion = EarBadgeMotion(travel)
        motion.snapToMerged()
        motion.split()
        for (dt in listOf(Float.NaN, Float.POSITIVE_INFINITY, -1f, 0f, 5f, 1e-7f)) {
            motion.step(dt)
            motion.assertSane()
        }
        settle(motion, 1f / 120f)
        assertEquals(0f, motion.translationX, 0f)
    }

    @Test fun snappingToRestEndsAnyMotion() {
        val motion = EarBadgeMotion(travel)
        motion.snapToMerged()
        motion.split()
        motion.step(1f / 120f)
        motion.snapToRest()
        assertTrue(motion.isSettled)
        assertFalse(motion.step(1f / 120f))
        assertEquals(0f, motion.translationX, 0f)
        assertEquals(1f, motion.scale, 0f)
    }
}
