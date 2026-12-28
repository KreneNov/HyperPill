package io.github.hyperpill.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ClockScrubInvokerTest {
    enum class Change { STATE_CHANGED }

    class Clock {
        var calls = 0
        var lastY = Float.NaN

        fun notifStateChange(y: Float, dragging: Boolean, change: Change) {
            assertTrue(dragging)
            assertEquals(Change.STATE_CHANGED, change)
            calls++
            lastY = y
        }
    }

    @Test fun dispatchesEverySampleWithTheNativeSignature() {
        val clock = Clock()
        val invoker = ClockScrubInvoker(Clock::class.java.getDeclaredMethod(
            "notifStateChange", Float::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
            Change::class.java
        ))
        for (sample in floatArrayOf(2068f, 1900.5f, 1691.7921f)) {
            invoker.dispatch(clock, sample, Change.STATE_CHANGED)
            assertEquals(sample, clock.lastY, 0f)
        }
        assertEquals(3, clock.calls)
    }
}
