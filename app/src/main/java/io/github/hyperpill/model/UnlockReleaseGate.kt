package io.github.hyperpill.model

/**
 * Keeps the notification stack hidden while the lockscreen is still on its way out after an unlock
 * from the pill. The bar state flips to SHADE at the start of that transition, so restoring the
 * rows right away would show them over the fading lockscreen for a few frames.
 */
class UnlockReleaseGate {
    @Volatile
    var isHeld: Boolean = false
        private set
    @Volatile
    private var heldSinceMs = 0L
    private var sawExitRunning = false

    /**
     * What decides whether rows stay hidden. It expires by itself, so rows can never stay hidden
     * in the Home shade even if nobody gets to call [clear].
     */
    fun isHeldAt(nowMs: Long): Boolean = isHeld && (nowMs - heldSinceMs) in 0L until MAX_HOLD_MS

    /** Starts the hold if this unlock needs one. An ongoing hold is kept as it is. */
    fun begin(nowMs: Long, leavingKeyguard: Boolean, inPill: Boolean, lockscreenAlpha: Float): Boolean {
        if (isHeld) return true
        if (!leavingKeyguard || !inPill || lockscreenAlpha <= GONE_ALPHA) return false
        heldSinceMs = nowMs
        sawExitRunning = false
        isHeld = true
        return true
    }

    /**
     * [exitRunning] is the keyguard going-away state, or `null` when it cannot be read. The hold is
     * always bounded: an empty notification shade would be worse than an early card.
     */
    fun shouldRelease(nowMs: Long, lockscreenAlpha: Float, exitRunning: Boolean?): Boolean {
        if (!isHeldAt(nowMs) || lockscreenAlpha <= GONE_ALPHA) return true
        if (exitRunning == true) sawExitRunning = true
        return exitRunning == false && (sawExitRunning || nowMs - heldSinceMs >= EXIT_START_GRACE_MS)
    }

    fun clear() {
        isHeld = false
        sawExitRunning = false
    }

    companion object {
        const val GONE_ALPHA = 0.01f
        const val MAX_HOLD_MS = 700L
        /** The bar state can change slightly before the going-away flag does. */
        const val EXIT_START_GRACE_MS = 120L
    }
}
