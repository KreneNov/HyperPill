package io.github.hyperpill.hook

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StackCollapseGestureTest {
    private val slop = 24f

    private fun wins(dx: Float, dy: Float, seekBar: Boolean) =
        StackCollapseGesture.horizontalWins(dx, dy, slop, seekBar)

    @Test fun seekingKeepsTheTouch() {
        assertTrue(wins(30f, 0f, true))
        assertTrue(wins(-30f, 5f, true))
        assertTrue("diagonal drag has already started seeking", wins(30f, 45f, true))
        assertTrue(wins(30f, -200f, true))
    }

    @Test fun verticalSwipeFromTheSeekBarCanCollapse() {
        assertFalse(wins(10f, 60f, true))
        assertFalse("fast flick crossing both slops in one event", wins(30f, 120f, true))
    }

    @Test fun otherCardsKeepTheExistingRule() {
        assertTrue(wins(30f, 30f, false))
        assertFalse(wins(30f, 45f, false))
        assertFalse(wins(24f, 0f, false))
    }
}
