package io.github.hyperpill.hook

import io.github.hyperpill.anim.PillStackMorphController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Replays the HyperOS side of the clock (AllInOneClockAnimation + KeyguardClockNotifInteractor)
 * around SETTLING_TO_STACK -> IDLE_STACK, with the collector running one frame after setValue.
 */
class MorphClockHandoffTest {
    private val stretched = 2068f
    private val stack = 1030f

    private inner class Native(var state: Float, var running: Boolean = false) :
        MorphClockHandoff.NativeClock {
        var lock = Float.NaN
        var lastLockedDraw = Float.NaN
        var folmeTop = state
        var folmeTarget = state
        val drawn = ArrayList<Float>()
        val animatedStarts = ArrayList<Float>()
        private var pendingDrag: Boolean? = null

        override fun stateY() = state

        override fun publishState(y: Float) {
            state = y
            pendingDrag = true
        }

        override fun draw(y: Float) = notifStateChange(y, true)

        /** A native event goes through the correctYValue hook before it reaches the state. */
        fun nativeEvent(y: Float, handoff: MorphClockHandoff) {
            val corrected = if (lock.isFinite()) handoff.nativeStateY(lock) else y
            if (corrected == state) return
            state = corrected
            pendingDrag = false
        }

        fun vsync() {
            pendingDrag?.let { drag ->
                pendingDrag = null
                notifStateChange(state, drag)
            }
            if (running) {
                folmeTop += (folmeTarget - folmeTop) * 0.35f
                if (kotlin.math.abs(folmeTop - folmeTarget) < 1f) {
                    folmeTop = folmeTarget
                    running = false
                }
                drawn += if (lock.isFinite()) lock else folmeTop
            }
        }

        private fun notifStateChange(y: Float, dragging: Boolean) {
            val locked = lock.isFinite()
            val withAnim = !(dragging || locked)
            folmeTarget = state
            if (!withAnim && !running) {
                folmeTop = state
                drawn += if (locked) lock else y
            } else {
                if (withAnim) animatedStarts += folmeTop
                running = true
            }
        }
    }

    private fun settle(
        native: Native, handoff: MorphClockHandoff, from: Float, to: Float, startProgress: Float = 0f,
        endProgress: Float = 1f, eventAt: Int = -1, eventY: Float = to
    ) {
        fun y(i: Int) = PillStackMorphController.computeMorphClockNotifY(
            stretched, stack, startProgress + (endProgress - startProgress) * i / 35f
        )
        native.lock = from
        handoff.beginSettle(to, native)
        for (i in 1 until 35) {
            if (i == eventAt) native.nativeEvent(eventY, handoff)
            native.vsync()
            native.lock = y(i)
            native.draw(native.lock)
        }
        native.vsync()
        native.lock = to
        handoff.finishSettle(to, native)
        native.lastLockedDraw = native.drawn.last()
        handoff.clear()
        native.lock = Float.NaN
        native.drawn.clear()
        repeat(40) { native.vsync() }
    }

    private fun assertQuiet(native: Native, y: Float) {
        native.drawn.forEach { assertEquals("clock moved after the hand-off", y, it, 1f) }
        assertTrue("HyperOS animated the clock from ${native.animatedStarts}", native.animatedStarts.isEmpty())
        assertEquals(y, native.lastLockedDraw, 0.5f)
        assertEquals(y, native.state, 0.5f)
        assertEquals(y, native.folmeTop, 1f)
    }

    @Test fun expandNeverReplaysTheStretchedClockAfterIdleStack() {
        val native = Native(stretched)
        settle(native, MorphClockHandoff(), stretched, stack)
        assertQuiet(native, stack)
    }

    @Test fun expandStaysQuietWhenFolmeWasAlreadyRunning() {
        val native = Native(stretched, running = true)
        settle(native, MorphClockHandoff(), stretched, stack)
        assertQuiet(native, stack)
    }

    @Test fun nativeCallbackDuringSettleCannotRestoreTheStretchedState() {
        for (frame in listOf(1, 15, 34)) {
            val native = Native(stretched)
            settle(native, MorphClockHandoff(), stretched, stack, eventAt = frame, eventY = stretched)
            assertQuiet(native, stack)
        }
    }

    @Test fun notificationArrivingOnStackAnimatesFromTheStackPosition() {
        val native = Native(stretched)
        val handoff = MorphClockHandoff()
        settle(native, handoff, stretched, stack)
        native.nativeEvent(900f, handoff)
        repeat(40) { native.vsync() }
        assertEquals(listOf(stack), native.animatedStarts)
        assertTrue(native.drawn.all { it <= stack })
    }

    @Test fun collapseEndsStretched() {
        val native = Native(stack)
        settle(native, MorphClockHandoff(), stack, stretched, startProgress = 1f, endProgress = 0f)
        assertQuiet(native, stretched)
    }

    @Test fun reversingRetargetsAndScrubbingReleasesTheTarget() {
        val native = Native(stretched)
        val handoff = MorphClockHandoff()
        native.lock = 1500f
        handoff.beginSettle(stack, native)
        assertEquals(stack, handoff.nativeStateY(1500f), 0f)
        handoff.beginSettle(stretched, native)
        assertEquals(stretched, handoff.nativeStateY(1500f), 0f)
        assertEquals(stretched, native.state, 0f)
        handoff.clear()
        assertEquals(1500f, handoff.nativeStateY(1500f), 0f)
    }
}
