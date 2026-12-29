package io.github.hyperpill.media

import android.media.session.PlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaSessionChoiceTest {
    private fun score(
        state: Int?, hasTitle: Boolean = true, wasSelected: Boolean = false, hasNativeCard: Boolean = false
    ) = MediaSessionChoice.score(state, hasTitle, wasSelected, hasNativeCard)

    @Test fun stoppedSessionStaysWhileHyperOsStillShowsItsCard() {
        // YouTube reports STOPPED and Mochy NONE some time after a pause; the lockscreen card stays.
        for (state in listOf(PlaybackState.STATE_STOPPED, PlaybackState.STATE_NONE, null)) {
            assertTrue("state $state", score(state, hasNativeCard = true) > 0)
            assertTrue("state $state", score(state, hasTitle = false, hasNativeCard = true) > 0)
        }
    }

    @Test fun stoppedSessionWithoutACardIsIgnored() {
        for (state in listOf(PlaybackState.STATE_STOPPED, PlaybackState.STATE_NONE, PlaybackState.STATE_ERROR, null)) {
            assertEquals(0, score(state, wasSelected = true))
        }
    }

    @Test fun playingAlwaysWins() {
        val best = score(PlaybackState.STATE_PAUSED, wasSelected = true, hasNativeCard = true)
        assertTrue(score(PlaybackState.STATE_PLAYING, hasTitle = false) > best)
        assertTrue(score(PlaybackState.STATE_BUFFERING, hasTitle = false) > best)
    }

    @Test fun pillKeepsTheSameSongWhenItStops() {
        val stopped = score(PlaybackState.STATE_STOPPED, wasSelected = true, hasNativeCard = true)
        assertTrue(stopped > score(PlaybackState.STATE_PAUSED))
        // Nothing selected yet, for example after SystemUI restarts: agree with the card.
        assertTrue(score(PlaybackState.STATE_STOPPED, hasNativeCard = true) > score(PlaybackState.STATE_PAUSED))
    }
}
