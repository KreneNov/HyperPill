package io.github.hyperpill.anim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImmersiveClockTransformTest {
    private fun top(t: ImmersiveClockTransform, y: Float) = y * t.scale + t.translationY

    @Test fun tallClockIsScaledIntoTheFreeAreaBelowTheStatusBar() {
        for (height in listOf(420f, 700f, 1500f)) {
            val t = ImmersiveClockTransform()
            assertTrue(t.fit(237f, 237f + height, 120f, 467f))
            t.update(1f)
            assertEquals(347f / height, t.scale, 0.0001f)
            assertEquals(120f, top(t, 237f), 0.01f)
            assertEquals(467f, top(t, 237f + height), 0.01f)
        }
    }

    @Test fun shortClockOnlyMovesUp() {
        val t = ImmersiveClockTransform()
        assertTrue(t.fit(237f, 437f, 120f, 467f))
        t.update(1f)
        assertEquals(1f, t.scale, 0f)
        assertEquals(-117f, t.translationY, 0.01f)
    }

    @Test fun startsAndEndsExactlyAtTheNativeClock() {
        val t = ImmersiveClockTransform()
        t.fit(237f, 700f, 120f, 467f)
        var previous = 1f
        for (i in 1..100) {
            t.update(i / 100f)
            assertTrue(t.scale < previous)
            previous = t.scale
        }
        for (p in listOf(0f, -0.2f, Float.NaN)) {
            t.update(1f)
            t.update(p)
            assertEquals(1f, t.scale, 0f)
            assertEquals(0f, t.translationY, 0f)
        }
    }

    @Test fun forceDismissLeavesNoTransformBehind() {
        val t = ImmersiveClockTransform()
        t.fit(237f, 700f, 120f, 467f)
        t.update(0.7f)
        t.reset()
        assertEquals(1f, t.scale, 0f)
        assertEquals(0f, t.translationY, 0f)
        t.update(1f)
        assertEquals(1f, t.scale, 0f)
        assertEquals(0f, t.translationY, 0f)
    }

    @Test fun unknownMeasurementsAreRejected() {
        val t = ImmersiveClockTransform()
        assertFalse(t.fit(Float.NaN, 700f, 120f, 467f))
        assertFalse(t.fit(700f, 700f, 120f, 467f))
        assertFalse(t.fit(237f, 700f, 467f, 467f))
        t.update(1f)
        assertEquals(1f, t.scale, 0f)
        assertEquals(0f, t.translationY, 0f)
    }
}
