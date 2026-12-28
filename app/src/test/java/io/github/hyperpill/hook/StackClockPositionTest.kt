package io.github.hyperpill.hook

import io.github.hyperpill.anim.PillStackMorphController
import org.junit.Assert.assertEquals
import org.junit.Test

class StackClockPositionTest {
    @Test fun floorOnlyRaisesTargetsAtRest() {
        for (top in listOf(749f, 1400f, 1550f, 1600f, 2020f)) {
            assertEquals(top, StackClockPosition.constrain(top, 749f, true), 0f)
        }
        assertEquals(749f, StackClockPosition.constrain(520f, 749f, true), 0f)
        assertEquals(520f, StackClockPosition.constrain(520f, 749f, false), 0f)
    }

    @Test fun visibleCardOverridesStaleFloorAndScrubStartsAtTheVisiblePosition() {
        val clock = StackClockPosition()
        clock.record(749f)
        val top = clock.resolve(749f, 1550f, 2068f, 749f, true)
        assertEquals(1550f, top, 0f)
        var previous = top
        for (i in 100 downTo 0) {
            val y = PillStackMorphController.computeMorphClockNotifY(2068f, top, i / 100f)
            if (i == 100) assertEquals(top, y, 0f)
            org.junit.Assert.assertTrue(y >= previous)
            previous = y
        }
        assertEquals(2068f, previous, 0f)
    }

    @Test fun currentClockTakesPrecedenceOverRowMarginButNotStalePillOrFloor() {
        val clock = StackClockPosition()
        fun start(current: Float) = clock.resolve(749f, 1778f, 2068f, 749f, true, current)
        assertEquals(1691.7921f, start(1691.7921f), 0f)
        assertEquals(1778f, start(749f), 0f)
        assertEquals(1778f, start(2068f), 0f)
        assertEquals(1778f, start(Float.MAX_VALUE), 0f)
    }

    @Test fun noCardAndInvalidSamplesCannotOverwriteStackHistory() {
        val clock = StackClockPosition()
        clock.record(1460f)
        for (invalid in listOf(Float.NaN, Float.MAX_VALUE, Float.POSITIVE_INFINITY, -1f, 0f)) {
            clock.record(invalid)
            assertEquals(1460f, clock.resolve(2068f, invalid, 2100f, 749f, true), 0f)
        }
        clock.clear()
        assertEquals(2100f, clock.resolve(Float.MAX_VALUE, Float.NaN, 2100f, 749f, true), 0f)
        assertEquals(1600f, clock.resolve(1600f, Float.NaN, 2100f, 749f, true), 0f)
    }
}
