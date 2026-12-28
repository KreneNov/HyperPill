package io.github.hyperpill.hook

/**
 * Only HyperOS inputs belong here. notifStateChange and setNotifY are downstream
 * consumers and can echo a value injected by the module.
 */
internal class StackClockPosition {
    @Volatile var naturalStackNotifY = Float.NaN
        private set

    fun record(y: Float) {
        if (isPosition(y)) naturalStackNotifY = y
    }

    fun clear() {
        naturalStackNotifY = Float.NaN
    }

    fun resolve(
        raw: Float, measured: Float, noCard: Float, floor: Float, clamp: Boolean,
        current: Float = Float.NaN
    ): Float {
        val y = when {
            // The rendered clock can be above the first row by HyperOS's own margin.
            // Prefer that Y unless the state still holds the previous Pill/no-card value.
            isPosition(current) && current < noCard &&
                !(current <= floor && measured > floor) -> current
            isPosition(measured) -> measured
            isPosition(naturalStackNotifY) -> naturalStackNotifY
            isPosition(raw) -> raw
            else -> noCard
        }
        return constrain(y, floor, clamp)
    }

    companion object {
        fun isPosition(y: Float) = y > 0f && y < Float.MAX_VALUE

        fun constrain(y: Float, floor: Float, clamp: Boolean): Float =
            if (clamp && y < floor) floor else y
    }
}
