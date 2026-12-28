package io.github.hyperpill.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Leaving the lockscreen from the pill: the stack may only come back once the lockscreen is gone. */
class UnlockReleaseGateTest {
    private val gate = UnlockReleaseGate()
    private val t0 = 50_000L

    private fun begin(fromKeyguard: Boolean = true, inPill: Boolean = true, alpha: Float = 1f) =
        gate.begin(t0, leavingKeyguard = fromKeyguard, inPill = inPill, lockscreenAlpha = alpha)

    @Test fun staysClosedUntilTheLockscreenHasFadedOut() {
        assertTrue(begin())
        var t = t0
        for (alpha in listOf(1f, 0.8f, 0.5f, 0.2f, 0.02f)) {
            t += 16L
            assertFalse("alpha=$alpha", gate.shouldRelease(t, alpha, exitRunning = true))
            assertTrue(gate.isHeld)
        }
        assertTrue(gate.shouldRelease(t + 16L, 0.01f, exitRunning = true))
    }

    @Test fun opensWhenTheExitTransitionEndsEvenIfAlphaNeverMoved() {
        begin()
        // HyperOS shields its own panel alpha while the unlock animation runs.
        assertFalse(gate.shouldRelease(t0 + 16L, 1f, exitRunning = true))
        assertFalse(gate.shouldRelease(t0 + 300L, 1f, exitRunning = true))
        assertTrue(gate.shouldRelease(t0 + 316L, 1f, exitRunning = false))
    }

    @Test fun waitsBrieflyForAnExitThatHasNotStartedYet() {
        begin()
        assertFalse(gate.shouldRelease(t0 + 16L, 1f, exitRunning = false))
        assertFalse(gate.shouldRelease(t0 + 32L, 1f, exitRunning = true))
        assertTrue(gate.shouldRelease(t0 + 48L, 1f, exitRunning = false))

        gate.clear()
        begin()
        assertTrue(gate.shouldRelease(t0 + UnlockReleaseGate.EXIT_START_GRACE_MS, 1f, exitRunning = false))
    }

    @Test fun neverHoldsForeverAndSurvivesBadReadings() {
        begin()
        assertFalse(gate.shouldRelease(t0 + UnlockReleaseGate.MAX_HOLD_MS - 1L, 1f, exitRunning = null))
        assertTrue(gate.shouldRelease(t0 + UnlockReleaseGate.MAX_HOLD_MS, 1f, exitRunning = null))
        // An unreadable alpha says nothing about the lockscreen; the timeout still applies.
        assertFalse(gate.shouldRelease(t0 + 16L, Float.NaN, exitRunning = null))
        assertTrue(gate.shouldRelease(t0 + UnlockReleaseGate.MAX_HOLD_MS, Float.NaN, exitRunning = true))
        // A clock that jumped back must not extend the hold.
        assertTrue(gate.shouldRelease(t0 - 5_000L, 1f, exitRunning = true))
    }

    @Test fun onlyGuardsAnUnlockFromTheVisiblePill() {
        assertFalse("from Stack", begin(inPill = false))
        assertFalse("shade pulled from Home", begin(fromKeyguard = false))
        assertFalse("lockscreen already gone", begin(alpha = 0.01f))
        assertFalse(gate.isHeld)
        assertTrue("an open gate releases at once", gate.shouldRelease(t0, 1f, exitRunning = true))
    }

    @Test fun aSecondUnlockSignalDoesNotRestartTheHold() {
        begin()
        assertTrue(gate.begin(t0 + 400L, leavingKeyguard = false, inPill = false, lockscreenAlpha = 1f))
        assertTrue(gate.shouldRelease(t0 + UnlockReleaseGate.MAX_HOLD_MS, 1f, exitRunning = true))
    }

    @Test fun cardsStaySuppressedInTheShadeStateOnlyWhileHeld() {
        val state = PillRuntimeState().apply {
            preferredLockscreenCollapsed = true
            isDeviceInteractive = true
            barState = PillConstants.BAR_STATE_SHADE
        }
        assertFalse("Home shade shows every card", state.shouldSuppressLockscreenCards(t0))

        state.unlockReleaseGate.begin(t0, leavingKeyguard = true, inPill = true, lockscreenAlpha = 1f)
        assertTrue(state.shouldSuppressLockscreenCards(t0 + 16L))
        assertFalse("the pill itself is gone", state.shouldShowPill(t0 + 16L))

        state.unlockReleaseGate.clear()
        assertFalse("restored for the Home shade", state.shouldSuppressLockscreenCards(t0 + 32L))

        state.unlockReleaseGate.begin(t0, leavingKeyguard = true, inPill = true, lockscreenAlpha = 1f)
        state.coreHooksFailed = true
        assertFalse("fallback mode never hides cards", state.shouldSuppressLockscreenCards(t0 + 16L))
    }

    @Test fun aForgottenHoldCannotEmptyTheHomeShade() {
        val state = PillRuntimeState().apply {
            preferredLockscreenCollapsed = true
            barState = PillConstants.BAR_STATE_SHADE
        }
        state.unlockReleaseGate.begin(t0, leavingKeyguard = true, inPill = true, lockscreenAlpha = 1f)
        assertTrue(state.shouldSuppressLockscreenCards(t0 + UnlockReleaseGate.MAX_HOLD_MS - 1L))
        assertFalse(state.shouldSuppressLockscreenCards(t0 + UnlockReleaseGate.MAX_HOLD_MS))
        assertFalse(state.shouldSuppressLockscreenCards(t0 + 60_000L))
    }
}
