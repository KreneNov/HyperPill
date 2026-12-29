package io.github.hyperpill.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PillRuntimeStateTest {

    private val now = 10_000L

    private fun mediaSnapshot() = MediaSnapshot(
        packageName = "com.example.music",
        title = "Tie Me Down",
        subtitle = "Artist",
        artwork = null,
        isPlaying = true
    )

    private fun focusItem(id: Int = 1) = PillCard.FocusItem(
        key = "focus:$id",
        packageName = "com.android.systemui",
        smallIcon = null,
        title = if (id == 1) "Flashlight" else "Focus $id",
        subtitle = "On",
        shortLabel = if (id == 1) "Flashlight" else "Focus $id",
        showChronometer = false,
        chronometerBaseElapsed = 0L,
        whenMs = 0L,
        isCountDown = false,
        contentIntent = null,
        primaryAction = null
    )

    private fun usbGroup(count: Int = 2) = PillCard.AppNotifGroup(
        packageName = "android",
        appIcon = null,
        usedSmallIconFallback = false,
        appName = "Android System",
        latestTitle = "USB debugging connected",
        latestPreview = "Charging via USB",
        count = count,
        latestPostTime = 1_000L,
        latestSbnKey = "0|android|1|null|1000",
        isLowPrioritySystem = true
    )

    private fun chatGroup(count: Int = 2) = PillCard.AppNotifGroup(
        packageName = "com.example.chat",
        appIcon = null,
        usedSmallIconFallback = false,
        appName = "Chat",
        latestTitle = "Alice",
        latestPreview = "Hey there",
        count = count,
        latestPostTime = 2_000L,
        latestSbnKey = "0|com.example.chat|1|null|10001",
        isLowPrioritySystem = false
    )

    /**
     * Exercises every getter/method involved in pill visibility, suppression, clock stretch,
     * and carousel building (both default-arg and explicit nowMs overloads) to ensure no
     * cyclic recursion or unmocked Android crash occurs in any state.
     */
    private fun exerciseAllGetters(state: PillRuntimeState): List<PillCard> {
        state.hasRawLockscreenContent
        state.hasAnyLockscreenContent
        state.hasCollapsedNotifications
        state.hasCollapsedNotificationsAt(now)
        state.isSyntheticPillCollapse()
        state.isSyntheticPillCollapse(now)
        state.isSystemContextAllowed
        state.isSystemContextAllowedAt(1.0f, now)
        state.canHoldPillOnFullAod(1.0f, now)
        state.shouldShowPill()
        state.shouldShowPill(now)
        state.shouldShowPillWithLiveAlpha(1.0f)
        state.shouldShowPillWithLiveAlpha(1.0f, now)
        state.shouldSuppressLockscreenCards()
        state.shouldSuppressLockscreenCards(now)
        state.shouldStretchLockscreenClock()
        state.shouldStretchLockscreenClock(now)
        state.shouldClampShrunkClockTop(now)
        state.shouldApplyClockDepth(now)
        return state.buildCarouselCards()
    }

    @Test
    fun startupEmptyLockscreen_doesNotStackOverflowAndHidesPill() {
        for (stackState in listOf<String?>(null, "STACK")) {
            val state = PillRuntimeState().apply {
                preferredLockscreenCollapsed = true
                barState = PillConstants.BAR_STATE_KEYGUARD
                containerStackStateName = stackState
            }

            val cards = exerciseAllGetters(state)

            assertFalse("hasRawLockscreenContent ($stackState)", state.hasRawLockscreenContent)
            assertFalse("hasAnyLockscreenContent ($stackState)", state.hasAnyLockscreenContent)
            assertFalse("hasCollapsedNotifications ($stackState)", state.hasCollapsedNotifications)
            assertFalse("hasCollapsedNotificationsAt ($stackState)", state.hasCollapsedNotificationsAt(now))
            assertFalse("isSyntheticPillCollapse ($stackState)", state.isSyntheticPillCollapse(now))
            assertFalse("shouldShowPill ($stackState)", state.shouldShowPill(now))
            assertFalse("shouldShowPillWithLiveAlpha ($stackState)", state.shouldShowPillWithLiveAlpha(1.0f, now))
            assertFalse("shouldSuppressLockscreenCards ($stackState)", state.shouldSuppressLockscreenCards(now))
            assertFalse("shouldStretchLockscreenClock ($stackState)", state.shouldStretchLockscreenClock(now))
            assertTrue("buildCarouselCards empty ($stackState)", cards.isEmpty())
        }
    }

    @Test
    fun mediaAndFocusOnly_zeroNormalNotifs_usesSyntheticCollapseWhenCollapsed() {
        val collapsed = PillRuntimeState().apply {
            preferredLockscreenCollapsed = true
            barState = PillConstants.BAR_STATE_KEYGUARD
            notificationCount = 0
            appNotifGroups = emptyList()
            media = mediaSnapshot()
            focusItems = listOf(focusItem())
            containerStackStateName = "STACK"
            isNumStateViewVisible = false
            isVmNumStateVisible = false
        }

        val collapsedCards = exerciseAllGetters(collapsed)

        assertTrue(collapsed.hasRawLockscreenContent)
        assertTrue(collapsed.hasAnyLockscreenContent)
        assertFalse(collapsed.hasCollapsedNotifications)
        assertTrue(collapsed.isSyntheticPillCollapse(now))
        assertTrue(collapsed.shouldShowPill(now))
        assertTrue(collapsed.shouldShowPillWithLiveAlpha(1.0f, now))
        assertTrue(collapsed.shouldSuppressLockscreenCards(now))
        assertTrue(collapsed.shouldStretchLockscreenClock(now))
        assertEquals(2, collapsedCards.size)
        assertTrue(collapsedCards.any { it is PillCard.FocusItem })
        assertTrue(collapsedCards.any { it is PillCard.Media })
        assertTrue(collapsedCards.none { it is PillCard.CollapsedNotifications })

        val expanded = PillRuntimeState().apply {
            preferredLockscreenCollapsed = false
            barState = PillConstants.BAR_STATE_KEYGUARD
            notificationCount = 0
            appNotifGroups = emptyList()
            media = mediaSnapshot()
            focusItems = listOf(focusItem())
            containerStackStateName = "STACK"
            isNumStateViewVisible = false
            isVmNumStateVisible = false
        }

        exerciseAllGetters(expanded)

        assertFalse(expanded.isSyntheticPillCollapse(now))
        assertFalse(expanded.shouldShowPill(now))
        assertFalse(expanded.shouldSuppressLockscreenCards(now))
        assertFalse(expanded.shouldStretchLockscreenClock(now))
        assertTrue(expanded.shouldClampShrunkClockTop(now))
    }

    @Test
    fun lowPrioritySystemUsbOnly_inStackAndAodAndHome() {
        // 1. Awake before collapse attempt
        val beforeAttempt = PillRuntimeState().apply {
            preferredLockscreenCollapsed = true
            barState = PillConstants.BAR_STATE_KEYGUARD
            appNotifGroups = listOf(usbGroup(count = 2))
            notificationCount = 2
            containerStackStateName = "STACK"
            hasAttemptedCollapseInCurrentLockCycle = false
            syntheticLowPriorityCollapseActive = false
            isNotificationCountViewVisible = false
        }

        exerciseAllGetters(beforeAttempt)

        assertEquals(0, beforeAttempt.alertingAppCardCount)
        assertTrue(beforeAttempt.hasRawLockscreenContent)
        assertFalse(beforeAttempt.isSyntheticPillCollapse(now))
        assertFalse(beforeAttempt.hasCollapsedNotifications)
        assertFalse(beforeAttempt.shouldShowPill(now))

        // 2. Awake after collapse attempt (both flags true)
        val afterAttempt = PillRuntimeState().apply {
            preferredLockscreenCollapsed = true
            barState = PillConstants.BAR_STATE_KEYGUARD
            appNotifGroups = listOf(usbGroup(count = 2))
            notificationCount = 2
            containerStackStateName = "STACK"
            hasAttemptedCollapseInCurrentLockCycle = true
            syntheticLowPriorityCollapseActive = true
            isNotificationCountViewVisible = false
        }

        val afterAttemptCards = exerciseAllGetters(afterAttempt)

        assertEquals(0, afterAttempt.alertingAppCardCount)
        assertTrue(afterAttempt.isSyntheticPillCollapse(now))
        assertTrue(afterAttempt.hasCollapsedNotifications)
        assertTrue(afterAttempt.shouldShowPill(now))
        assertTrue(afterAttempt.shouldShowPillWithLiveAlpha(1.0f, now))
        assertTrue(afterAttempt.shouldSuppressLockscreenCards(now))
        assertTrue(afterAttempt.shouldStretchLockscreenClock(now))
        assertTrue(afterAttemptCards.any { it is PillCard.AppNotifGroup && it.isLowPrioritySystem })

        // 3. Full AOD
        val fullAod = PillRuntimeState().apply {
            preferredLockscreenCollapsed = true
            barState = PillConstants.BAR_STATE_KEYGUARD
            appNotifGroups = listOf(usbGroup(count = 2))
            notificationCount = 2
            containerStackStateName = "STACK"
            isInFullAod = true
            isDeviceInteractive = false
            showOnFullAod = true
            dozeAmount = 0f
            hideAmount = 0f
        }

        exerciseAllGetters(fullAod)

        assertTrue(fullAod.isSyntheticPillCollapse(now))
        assertTrue(fullAod.hasCollapsedNotifications)
        assertTrue(fullAod.canHoldPillOnFullAod(1.0f, now))
        assertTrue(fullAod.shouldShowPill(now))
        assertTrue(fullAod.shouldSuppressLockscreenCards(now))
        assertTrue(fullAod.shouldStretchLockscreenClock(now))

        // 4. Unlocked Home
        val unlockedHome = PillRuntimeState().apply {
            preferredLockscreenCollapsed = true
            barState = PillConstants.BAR_STATE_SHADE
            appNotifGroups = listOf(usbGroup(count = 2))
            notificationCount = 2
            containerStackStateName = "STACK"
            isDeviceInteractive = true
            isGoingToSleep = false
            isInFullAod = false
            syntheticLowPriorityCollapseActive = true
        }

        exerciseAllGetters(unlockedHome)

        assertFalse(unlockedHome.isSyntheticPillCollapse(now))
        assertFalse(unlockedHome.shouldShowPill(now))
        assertFalse(unlockedHome.shouldSuppressLockscreenCards(now))
        assertFalse(unlockedHome.shouldStretchLockscreenClock(now))
    }

    @Test
    fun normalAlertingAppNotifications_inStackVsNumber() {
        // 1. STACK while collapsed, awake, outside grace windows
        val stackCollapsed = PillRuntimeState().apply {
            preferredLockscreenCollapsed = true
            barState = PillConstants.BAR_STATE_KEYGUARD
            appNotifGroups = listOf(chatGroup(count = 2))
            notificationCount = 2
            containerStackStateName = "STACK"
            hasAttemptedCollapseInCurrentLockCycle = true
            isNotificationCountViewVisible = false
        }

        exerciseAllGetters(stackCollapsed)

        assertEquals(1, stackCollapsed.alertingAppCardCount)
        assertFalse(stackCollapsed.isSyntheticPillCollapse(now))
        assertFalse(stackCollapsed.hasCollapsedNotifications)
        assertFalse(stackCollapsed.shouldShowPill(now))
        assertFalse(stackCollapsed.shouldSuppressLockscreenCards(now))
        assertFalse(stackCollapsed.shouldStretchLockscreenClock(now))

        // 2. NUMBER while collapsed, awake
        val numberCollapsed = PillRuntimeState().apply {
            preferredLockscreenCollapsed = true
            barState = PillConstants.BAR_STATE_KEYGUARD
            appNotifGroups = listOf(chatGroup(count = 2))
            notificationCount = 2
            containerStackStateName = "NUMBER"
            isNotificationCountViewVisible = true
        }

        val numberCards = exerciseAllGetters(numberCollapsed)

        assertEquals(1, numberCollapsed.alertingAppCardCount)
        assertFalse(numberCollapsed.isSyntheticPillCollapse(now))
        assertTrue(numberCollapsed.hasCollapsedNotifications)
        assertTrue(numberCollapsed.shouldShowPill(now))
        assertTrue(numberCollapsed.shouldShowPillWithLiveAlpha(1.0f, now))
        assertTrue(numberCollapsed.shouldSuppressLockscreenCards(now))
        assertTrue(numberCollapsed.shouldStretchLockscreenClock(now))
        assertTrue(numberCards.firstOrNull() is PillCard.AppNotifGroup)
        assertFalse((numberCards.first() as PillCard.AppNotifGroup).isLowPrioritySystem)

        // 3. STACK while user prefers expanded
        val stackExpanded = PillRuntimeState().apply {
            preferredLockscreenCollapsed = false
            barState = PillConstants.BAR_STATE_KEYGUARD
            appNotifGroups = listOf(chatGroup(count = 2))
            notificationCount = 2
            containerStackStateName = "STACK"
        }

        exerciseAllGetters(stackExpanded)

        assertFalse(stackExpanded.isSyntheticPillCollapse(now))
        assertFalse(stackExpanded.shouldShowPill(now))
        assertFalse(stackExpanded.shouldSuppressLockscreenCards(now))
        assertFalse(stackExpanded.shouldStretchLockscreenClock(now))
        assertTrue(stackExpanded.shouldClampShrunkClockTop(now))
    }

    @Test
    fun swipeCollapseWithThreeFocusAndAlertingNotif_showsPillAndResetsCleanly() {
        fun activeSwipeState() = PillRuntimeState().apply {
            preferredLockscreenCollapsed = true
            barState = PillConstants.BAR_STATE_KEYGUARD
            media = mediaSnapshot()
            focusItems = listOf(focusItem(1), focusItem(2), focusItem(3))
            appNotifGroups = listOf(chatGroup(count = 1), usbGroup(count = 2))
            notificationCount = 3
            containerStackStateName = "STACK"
            syntheticSwipeCollapseActive = true
            isNotificationCountViewVisible = false
            isNumStateViewVisible = false
            isVmNumStateVisible = false
        }

        // 1. Active synthetic swipe collapse on awake Keyguard (4 cards + hidden alerting notif)
        val state = activeSwipeState()
        val cards = exerciseAllGetters(state)

        assertEquals(3, state.focusItems.size)
        assertEquals(3, state.notificationCount)
        assertEquals(1, state.alertingAppCardCount)
        assertTrue(state.isSyntheticPillCollapse(now))
        assertTrue(state.hasCollapsedNotifications)
        assertTrue(state.shouldShowPill(now))
        assertTrue(state.shouldShowPillWithLiveAlpha(1.0f, now))
        assertTrue(state.shouldSuppressLockscreenCards(now))
        assertTrue(state.shouldStretchLockscreenClock(now))
        assertTrue(cards.any { it is PillCard.AppNotifGroup && !it.isLowPrioritySystem })
        assertTrue(cards.any { it is PillCard.FocusItem })
        assertTrue(cards.any { it is PillCard.Media })

        // 2. Full AOD preserves syntheticSwipeCollapseActive when staying collapsed in STACK
        state.onEnteringLockscreenOrSleep(now, isSleepEvent = true)
        assertTrue(state.syntheticSwipeCollapseActive)
        state.isInFullAod = true
        state.isDeviceInteractive = false
        state.isGoingToSleep = false
        state.showOnFullAod = true
        state.dozeAmount = 0f
        state.hideAmount = 0f
        state.containerNumAlpha = 1.0f

        exerciseAllGetters(state)

        assertTrue(state.isSyntheticPillCollapse(now))
        assertTrue(state.hasCollapsedNotifications)
        assertTrue(state.canHoldPillOnFullAod(1.0f, now))
        assertTrue(state.shouldShowPill(now))
        assertTrue(state.shouldStretchLockscreenClock(now))

        // 3. Reset when preferredLockscreenCollapsed = false
        val expanded = activeSwipeState().apply {
            preferredLockscreenCollapsed = false
        }
        expanded.updateDozeAndWakeTracking(now)
        exerciseAllGetters(expanded)

        assertFalse(expanded.syntheticSwipeCollapseActive)
        assertFalse(expanded.isSyntheticPillCollapse(now))
        assertFalse(expanded.shouldShowPill(now))
        assertFalse(expanded.shouldSuppressLockscreenCards(now))
        assertFalse(expanded.shouldStretchLockscreenClock(now))

        // 4. Reset when entering unlocked Home / Shade (barState = 0)
        val unlockedHome = activeSwipeState().apply {
            barState = PillConstants.BAR_STATE_SHADE
            isDeviceInteractive = true
            isGoingToSleep = false
            isInFullAod = false
        }
        unlockedHome.updateDozeAndWakeTracking(now)
        exerciseAllGetters(unlockedHome)

        assertFalse(unlockedHome.syntheticSwipeCollapseActive)
        assertFalse(unlockedHome.isSyntheticPillCollapse(now))
        assertFalse(unlockedHome.shouldShowPill(now))
        assertFalse(unlockedHome.shouldSuppressLockscreenCards(now))
        assertFalse(unlockedHome.shouldStretchLockscreenClock(now))

        // 5. Reset when containerStackStateName reaches NUMBER naturally
        val nativeNumber = activeSwipeState().apply {
            containerStackStateName = "NUMBER"
        }
        nativeNumber.updateDozeAndWakeTracking(now)
        exerciseAllGetters(nativeNumber)

        assertFalse(nativeNumber.syntheticSwipeCollapseActive)
        assertFalse(nativeNumber.isSyntheticPillCollapse(now))
        assertTrue(nativeNumber.shouldShowPill(now))
        assertTrue(nativeNumber.shouldStretchLockscreenClock(now))
    }

    @Test
    fun collapseKeepsTheBoundCardWhileTheContainerStillReportsStack() {
        val state = PillRuntimeState().apply {
            appNotifGroups = listOf(chatGroup())
            focusItems = listOf(focusItem())
            notificationCount = 2
            containerStackStateName = "STACK"
            isNotificationCountViewVisible = false
        }
        val bound = focusItem().cardKey
        state.userSelectedCardKey = bound
        // Native callbacks during the collapse, before the container switches to NUMBER.
        state.clearStaleUserSelection(morphActive = true)
        state.containerStackStateName = "NUMBER"
        state.clearStaleUserSelection()
        val (_, shown) = state.resolveActiveCard(state.buildCarouselCards())
        assertEquals(bound, shown?.cardKey)
    }

    @Test
    fun selectionIsStillClearedAtRestOnStack() {
        val state = PillRuntimeState().apply {
            appNotifGroups = listOf(chatGroup())
            focusItems = listOf(focusItem())
            notificationCount = 2
            containerStackStateName = "STACK"
            isNotificationCountViewVisible = false
        }
        state.userSelectedCardKey = focusItem().cardKey
        state.clearStaleUserSelection()
        assertEquals(null, state.userSelectedCardKey)
    }

    @Test
    fun rowThatHyperOsForgotToHideIsHiddenEvenWhenTheContainerSaysNumber() {
        val state = PillRuntimeState().apply {
            containerStackStateName = "NUMBER"
            containerNumAlpha = 0f
        }
        // USB debugging row without AOD: the container is collapsed but this row still draws.
        assertTrue(state.mustHideNormalRow(hiddenByHyperOs = false, alreadyHeld = false))
        // Properly hidden rows stay native, and a row we already hold is not let go halfway.
        assertFalse(state.mustHideNormalRow(hiddenByHyperOs = true, alreadyHeld = false))
        assertTrue(state.mustHideNormalRow(hiddenByHyperOs = true, alreadyHeld = true))
    }

    @Test
    fun everyRowIsHiddenUntilTheContainerItselfIsHidden() {
        val state = PillRuntimeState()
        for ((stack, alpha) in listOf("STACK" to 0f, "NUMBER" to Float.NaN, "NUMBER" to 0.4f)) {
            state.containerStackStateName = stack
            state.containerNumAlpha = alpha
            assertTrue(state.mustHideNormalRow(hiddenByHyperOs = true, alreadyHeld = false))
        }
    }
}
