package io.github.hyperpill.hook

import io.github.hyperpill.model.PillRuntimeState

/**
 * Remembers which card the Pill showed when it was expanded, so collapsing brings it back.
 * A priority message that arrives afterwards wins over that older choice.
 */
internal class CollapseCardMemory {
    private var cardKey: String? = null
    private var atPostTimeMs: Long = 0L

    /** Null means the Pill shows the default priority card, not a manual choice. */
    fun remember(state: PillRuntimeState) {
        cardKey = state.userSelectedCardKey
        atPostTimeMs = state.lastNotifiedAppPostTimeMs
    }

    /** Returns true when [promoted], so the caller can play the promote glint. */
    fun onAppNotifsScanned(state: PillRuntimeState, promoted: Boolean): Boolean {
        if (promoted) {
            remember(state)
        } else if (state.lastNotifiedAppPostTimeMs > atPostTimeMs) {
            cardKey = null
            atPostTimeMs = state.lastNotifiedAppPostTimeMs
            // The expanded stack keeps the Pill's old selection, which would hide the new message.
            if (!state.preferredLockscreenCollapsed) state.userSelectedCardKey = null
        }
        return promoted
    }

    fun candidateKey(state: PillRuntimeState): String? = state.userSelectedCardKey ?: cardKey
}
