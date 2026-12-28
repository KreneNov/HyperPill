package io.github.hyperpill.hook

import io.github.hyperpill.model.PillCard
import io.github.hyperpill.model.PillRuntimeState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CollapseCardMemoryTest {
    private val stopwatchKey = "focus:stopwatch"

    private fun message(postTime: Long) = PillCard.AppNotifGroup(
        packageName = "com.example.chat",
        appIcon = null,
        usedSmallIconFallback = false,
        appName = "Chat",
        latestTitle = "Lan",
        latestPreview = "Hi",
        count = 1,
        latestPostTime = postTime,
        latestSbnKey = "chat|$postTime",
        isLowPrioritySystem = false
    )

    private fun stateWithOldMessage() = PillRuntimeState().apply {
        preferredLockscreenCollapsed = true
        appNotifGroups = listOf(message(1_000L))
        onAppNotifGroupsUpdated()
        userSelectedCardKey = stopwatchKey
    }

    private fun CollapseCardMemory.scan(state: PillRuntimeState): Boolean =
        onAppNotifsScanned(state, promoted = state.onAppNotifGroupsUpdated())

    @Test
    fun newMessageWhileStacked_beatsAnOlderStopwatchChoice() {
        val state = stateWithOldMessage()
        val memory = CollapseCardMemory().apply { remember(state) }

        state.preferredLockscreenCollapsed = false
        val message = message(2_000L)
        state.appNotifGroups = listOf(message)
        memory.scan(state)

        assertEquals(null, memory.candidateKey(state))
    }

    @Test
    fun stopwatchChoiceSurvivesWhileNothingNewArrives() {
        val state = stateWithOldMessage()
        val memory = CollapseCardMemory().apply { remember(state) }

        state.preferredLockscreenCollapsed = false
        memory.scan(state)
        state.userSelectedCardKey = null

        assertEquals(stopwatchKey, memory.candidateKey(state))
    }

    @Test
    fun newMessageInPillMode_isPromotedAndRemembered() {
        val state = stateWithOldMessage()
        val memory = CollapseCardMemory().apply { remember(state) }

        val message = message(2_000L)
        state.appNotifGroups = listOf(message)
        assertTrue(memory.scan(state))

        assertEquals(message.cardKey, state.userSelectedCardKey)
        assertEquals(message.cardKey, memory.candidateKey(state))
    }
}
