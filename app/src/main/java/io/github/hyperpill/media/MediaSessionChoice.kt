package io.github.hyperpill.media

import android.media.session.PlaybackState

/**
 * Ranks sessions for the Pill. HyperOS keeps its lockscreen card for a session that is stopped or
 * inactive, so the Pill must keep it too: otherwise the native card shows up behind the Pill.
 */
internal object MediaSessionChoice {
    /** Zero means the session has nothing to show. */
    fun score(state: Int?, hasTitle: Boolean, wasSelected: Boolean, hasNativeCard: Boolean): Int = when {
        state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING -> 16
        state == PlaybackState.STATE_PAUSED || hasNativeCard ->
            1 + (if (hasTitle) 4 else 0) + (if (wasSelected) 2 else 0) + (if (hasNativeCard) 1 else 0)
        else -> 0
    }
}
