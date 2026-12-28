package io.github.hyperpill.anim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class AodMorphTest {
    private val dt = 1f / 120f

    private fun scaleSpring(initial: Float, spec: SpringSpec) =
        Spring1D(initial, spec, valueThreshold = 0.0005f)

    /** Steps to rest and returns the seconds it took, checking every frame on the way. */
    private fun settle(spring: Spring1D, onFrame: (Float) -> Unit): Float {
        var frames = 0
        while (spring.step(dt)) {
            onFrame(spring.value)
            frames++
            assertTrue("spring never settled", frames < 600)
        }
        onFrame(spring.value)
        return frames * dt
    }

    @Test
    fun scalePresets_matchThePanoramicAodSpec() {
        assertEquals(363.64f, ColorOsSpring.AOD_SCALE_WAKE.stiffness, 0.01f)
        assertEquals(1.15f, ColorOsSpring.AOD_SCALE_WAKE.dampingRatio, 1e-4f)
        assertEquals(154.32f, ColorOsSpring.AOD_SCALE_SLEEP.stiffness, 0.01f)
        assertEquals(1.15f, ColorOsSpring.AOD_SCALE_SLEEP.dampingRatio, 1e-4f)
        assertEquals(438.65f, ColorOsSpring.AOD_PROGRESS.stiffness, 0.05f)
        assertEquals(1f, ColorOsSpring.AOD_PROGRESS.dampingRatio, 0f)
    }

    @Test
    fun wakeScale_risesWithoutOvershoot() {
        val spring = scaleSpring(ColorOsSpring.AOD_SCALE, ColorOsSpring.AOD_SCALE_WAKE)
        spring.setTarget(1f)
        var last = spring.value
        settle(spring) {
            assertTrue("scale=$it", it.isFinite() && it in 0.90f..1.00f)
            assertTrue("moved backwards: $last -> $it", it >= last)
            last = it
        }
        assertEquals(1f, spring.value, 0f)
    }

    @Test
    fun sleepScale_fallsWithoutOvershoot() {
        val spring = scaleSpring(1f, ColorOsSpring.AOD_SCALE_SLEEP)
        spring.setTarget(ColorOsSpring.AOD_SCALE)
        var last = spring.value
        settle(spring) {
            assertTrue("scale=$it", it.isFinite() && it in 0.90f..1.00f)
            assertTrue("moved backwards: $last -> $it", it <= last)
            last = it
        }
        assertEquals(0.90f, spring.value, 0f)
    }

    @Test
    fun reversingMidway_keepsPositionAndVelocity() {
        val progress = Spring1D(1f, ColorOsSpring.AOD_PROGRESS, valueThreshold = 0.002f)
        val scale = scaleSpring(ColorOsSpring.AOD_SCALE, ColorOsSpring.AOD_SCALE_WAKE)

        fun retarget(inAod: Boolean) {
            val p = progress.value
            val pv = progress.velocity
            val s = scale.value
            val sv = scale.velocity
            progress.setTarget(ColorOsSpring.aodProgressTarget(inAod), ColorOsSpring.AOD_PROGRESS)
            scale.setTarget(ColorOsSpring.aodScaleTarget(inAod), ColorOsSpring.aodScaleSpec(inAod))
            assertEquals(p, progress.value, 0f)
            assertEquals(pv, progress.velocity, 0f)
            assertEquals(s, scale.value, 0f)
            assertEquals(sv, scale.velocity, 0f)
        }

        // One 120 Hz frame must never look like a jump, including the frame of a reversal.
        fun stepSmoothly() {
            val p = progress.value
            val s = scale.value
            progress.step(dt)
            scale.step(dt)
            assertTrue("progress jumped $p -> ${progress.value}", abs(progress.value - p) < 0.09f)
            assertTrue("scale jumped $s -> ${scale.value}", abs(scale.value - s) < 0.009f)
            assertTrue(scale.value in 0.90f..1.00f)
            assertTrue(progress.value in 0f..1f)
        }

        retarget(inAod = false)
        while (progress.value > 0.45f) stepSmoothly()
        assertTrue(progress.velocity < 0f)
        assertTrue(scale.velocity > 0f)

        retarget(inAod = true)
        repeat(8) { stepSmoothly() }
        assertTrue(progress.value > 0f && progress.value < 1f)

        retarget(inAod = false)
        repeat(240) { stepSmoothly() }
        assertEquals(0f, progress.value, 0f)
        assertEquals(1f, scale.value, 0f)
        assertTrue(progress.isSettled && scale.isSettled)
    }

    @Test
    fun strokeFactor_fadesOutAndClamps() {
        assertEquals(1f, ColorOsSpring.aodStrokeFactor(0f), 0f)
        assertEquals(0.5f, ColorOsSpring.aodStrokeFactor(0.5f), 1e-6f)
        assertEquals(0f, ColorOsSpring.aodStrokeFactor(1f), 0f)
        assertEquals(1f, ColorOsSpring.aodStrokeFactor(-2f), 0f)
        assertEquals(0f, ColorOsSpring.aodStrokeFactor(3f), 0f)
    }

    @Test
    fun scrimAlpha_reachesFortyOver255AndClamps() {
        assertEquals(0f, ColorOsSpring.aodScrimAlpha(0f), 0f)
        assertEquals(20f / 255f, ColorOsSpring.aodScrimAlpha(0.5f), 1e-6f)
        assertEquals(40f / 255f, ColorOsSpring.aodScrimAlpha(1f), 1e-6f)
        assertEquals(0f, ColorOsSpring.aodScrimAlpha(-1f), 0f)
        assertEquals(40f / 255f, ColorOsSpring.aodScrimAlpha(9f), 1e-6f)
    }

    @Test
    fun targetOpacity_honoursTheConfiguredAodBrightness() {
        assertEquals(1f, ColorOsSpring.aodTargetOpacity(0f, 0.72f), 0f)
        assertEquals(0.86f, ColorOsSpring.aodTargetOpacity(0.5f, 0.72f), 1e-6f)
        assertEquals(0.72f, ColorOsSpring.aodTargetOpacity(1f, 0.72f), 1e-6f)
        assertEquals(1f, ColorOsSpring.aodTargetOpacity(-1f, 0.72f), 0f)
        assertEquals(0.72f, ColorOsSpring.aodTargetOpacity(5f, 0.72f), 1e-6f)
        assertEquals(0.25f, ColorOsSpring.aodTargetOpacity(1f, 0.05f), 1e-6f)
        assertEquals(1f, ColorOsSpring.aodTargetOpacity(1f, 1.4f), 1e-6f)
    }

    @Test
    fun effectsStayOffInAodAndUntilTheWakeIsNearlyDone() {
        assertTrue(ColorOsSpring.isAodFxSuspended(inAod = true, aodProgress = 0f))
        assertTrue(ColorOsSpring.isAodFxSuspended(inAod = false, aodProgress = 0.06f))
        assertFalse(ColorOsSpring.isAodFxSuspended(inAod = false, aodProgress = 0.05f))
        assertFalse(ColorOsSpring.isAodFxSuspended(inAod = false, aodProgress = 0f))
    }

    @Test
    fun blurTogglesAtMostOncePerDirection() {
        val progress = Spring1D(0f, ColorOsSpring.AOD_PROGRESS, valueThreshold = 0.002f)
        var released = false
        var toggles = 0
        fun run(inAod: Boolean) {
            progress.setTarget(ColorOsSpring.aodProgressTarget(inAod))
            do {
                val moving = progress.step(dt)
                val next = ColorOsSpring.isAodBlurReleased(inAod, progress.value, released)
                if (next != released) toggles++
                released = next
            } while (moving)
        }
        run(inAod = true)
        assertTrue(released)
        assertEquals(1, toggles)
        run(inAod = false)
        assertFalse(released)
        assertEquals(2, toggles)
        assertFalse(ColorOsSpring.isAodBlurReleased(true, 0.84f, released = false))
        assertTrue(ColorOsSpring.isAodBlurReleased(true, 0.85f, released = false))
    }

    @Test
    fun appearWidthNeverFiresOnTheWayOutOfAod() {
        assertFalse(ColorOsSpring.mayPlayAppearWidth(inAod = true, aodProgress = 1f, msSinceAodExit = 5_000L))
        assertFalse(ColorOsSpring.mayPlayAppearWidth(inAod = false, aodProgress = 0.4f, msSinceAodExit = 5_000L))
        // The Pill was hidden for a frame and its springs snapped, but the wake is still going on.
        assertFalse(ColorOsSpring.mayPlayAppearWidth(inAod = false, aodProgress = 0f, msSinceAodExit = 300L))
        assertTrue(ColorOsSpring.mayPlayAppearWidth(inAod = false, aodProgress = 0f, msSinceAodExit = 5_000L))
    }
}
