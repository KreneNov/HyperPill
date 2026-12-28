package io.github.hyperpill.model

import android.app.PendingIntent
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.Display
import android.view.View
import io.github.hyperpill.config.HyperPillConfig
import java.lang.ref.WeakReference

object PillConstants {
    const val TARGET_PACKAGE = "com.android.systemui"

    // Ground truth for Xiaomi 14 (houji, 1200 x 2670)
    val UDFPS_BOUNDS: Rect = Rect(491, 2282, 709, 2500)
    // Minimum resting pill bottom prevents HyperOS extTranY from sliding pill behind Focus Notifications
    const val MIN_RESTING_PILL_SCREEN_BOTTOM: Float = 2196f
    // Target resting bottom (58px clear above UDFPS top=2282px; hard clamp <= 2230px)
    const val TARGET_PILL_SCREEN_BOTTOM: Float = 2224f
    const val MAX_PILL_SCREEN_BOTTOM: Float = 2230f

    // ONLY used for the fallback attachment inside keyguard_root_view (never inside legacy_window_root)
    const val PILL_TRANSLATION_Z: Float = 202f

    // StatusBarState constants matching AOSP/HyperOS
    const val BAR_STATE_SHADE = 0
    const val BAR_STATE_KEYGUARD = 1
    const val BAR_STATE_SHADE_LOCKED = 2

    const val ALPHA_VISIBLE_THRESHOLD = 0.02f
    const val LIVE_ALPHA_DIRECT_THRESHOLD = 0.98f
    const val AWAKE_STABLE_ALPHA_THRESHOLD = 0.90f
    const val DOZE_HIDDEN_THRESHOLD = 0.05f
    const val AOD_HIDE_THRESHOLD = 0.85f
    const val FULL_AOD_HANDOFF_GRACE_MS = 280L
    const val MAGAZINE_VISIBLE_THRESHOLD = 0.85f
    const val CC_OPEN_THRESHOLD = 0.01f

    // Hold mi_media_controls & Focus rows suppressed briefly while HyperOS auto-collapses stack after waking from AOD
    const val POST_WAKE_COLLAPSE_HOLD_MS = 1500L
    // Window after waking from AOD during which we actively restore collapsed NUMBER state if user left it collapsed
    const val WAKE_RESTORE_WINDOW_MS = 1200L
    // Latch when the user taps/swipes up on the pill to expand the notification stack
    const val EXPANDING_STACK_LATCH_MS = 180L
    // Window recognizing a real user touch on NSSL as an intentional collapse back to Pill
    const val NSSL_USER_TOUCH_COLLAPSE_WINDOW_MS = 650L
    // Minimum continuous dwell in STACK while prefCol=true before orphan rows safety net may release suppression
    const val ORPHAN_STUCK_THRESHOLD_MS = 550L
    const val ORPHAN_SAFETY_NET_DWELL_MS = ORPHAN_STUCK_THRESHOLD_MS
    // Bounded 1x re-collapse window after a sudden NUMBER -> STACK spring bounce while prefCol=true
    const val ORPHAN_SPRING_RETRY_MIN_DELAY_MS = 150L
    const val ORPHAN_SPRING_RETRY_MAX_WINDOW_MS = 350L
    // Post-wake verification ticks to recover if Keyguard restores alpha/visibility late from AOD
    const val WAKE_VERIFY_DELAY_1_MS = 80L
    const val WAKE_VERIFY_DELAY_2_MS = 250L
    const val WAKE_FORCE_AWAKE_WINDOW_MS = 350L
    const val WAKE_DISPLAY_GRACE_MS = 300L
    const val WAKE_SYNC_COALESCE_WINDOW_MS = 40L
    const val POST_CC_RETURN_HOLD_MS = 400L
    // Max individual app notification cards (when >=5 apps exist, show 3 + 1 "+X khác" overflow card)
    const val MAX_INDIVIDUAL_APP_CARDS = 4
    // Shrunk-clock floor on Xiaomi 14 (1200x2670): minClockBottom = 237 + 457 + 55 = 749px
    const val SHRUNK_CLOCK_MIN_NOTIF_Y_DEFAULT: Float = 749f
    // Vertical swipe-down threshold on NSSL to collapse Media/Focus-only stack back to Pill
    const val MEDIA_FOCUS_SWIPE_COLLAPSE_DP: Float = 56f
    // Window after expanding from Pill during which stack top is clamped >= minClockBottom
    const val EXPAND_CLAMP_WINDOW_MS: Long = 520L
    // Defer heavy NSSL view-tree scans during SCREEN_OFF / sleep / wake transitions
    const val SCREEN_TRANSITION_SCAN_DEFER_MS: Long = 180L
}

data class MediaSnapshot(
    val packageName: String,
    val title: String,
    val subtitle: String,
    val artwork: Bitmap?,
    val isPlaying: Boolean
) {
    val displayTitle: String
        get() = title.ifBlank { subtitle.ifBlank { packageName } }

    val displaySubtitle: String
        get() = if (title.isBlank()) "" else subtitle
}

data class FocusAction(
    val title: String,
    val actionIntent: PendingIntent? = null,
    val targetViewRef: WeakReference<View>? = null,
    val isFlashlightAction: Boolean = false
) {
    val hasTarget: Boolean
        get() = actionIntent != null || targetViewRef?.get() != null
}

sealed class PillCard(val cardKey: String) {
    data class Media(val snapshot: MediaSnapshot) : PillCard("media")

    data class FocusItem(
        val key: String,
        val packageName: String,
        val smallIcon: Drawable?,
        val title: String,
        val subtitle: String,
        val shortLabel: String,
        val showChronometer: Boolean,
        val chronometerBaseElapsed: Long,
        val whenMs: Long,
        val isCountDown: Boolean,
        val chronometerFromView: Boolean = false,
        val contentIntent: PendingIntent?,
        val primaryAction: FocusAction?,
        val smallIconBitmap: Bitmap? = null,
        val isChronometerRunning: Boolean = true,
        val pausedChronometerText: String? = null
    ) : PillCard("focus:$key")

    data class AppNotifGroup(
        val packageName: String,
        val appIcon: Drawable?,
        val usedSmallIconFallback: Boolean,
        val appName: String,
        val latestTitle: String,
        val latestPreview: String,
        val count: Int,
        val latestPostTime: Long,
        val latestSbnKey: String,
        val isLowPrioritySystem: Boolean,
        val appIconBitmap: Bitmap? = null
    ) : PillCard("app:$packageName")

    data class CollapsedNotifications(
        val count: Int,
        val labelText: String,
        val isZenMode: Boolean
    ) : PillCard("notifications")
}

class PillRuntimeState {
    // Raw alpha mirrors read strictly after NotificationNumStateView setters (never mutated back)
    @Volatile var rawExternalAlpha: Float = 1.0f
    @Volatile var rawNumStateAlpha: Float = 1.0f
    @Volatile var panelTransitionAlpha: Float = 1.0f
    @Volatile var keyguardRootAlpha: Float = 1.0f

    // Position deltas from NotificationNumStateView
    @Volatile var extTranY: Float = 0f
    @Volatile var dragTranY: Float = 0f

    // Notification state from NotificationNumStateView
    @Volatile var notificationCount: Int = 0
    @Volatile var isNotificationCountViewVisible: Boolean = false
    @Volatile var notificationLabelText: String = ""
    @Volatile var isZenModeEnabled: Boolean = false
    @Volatile var isColorLight: Boolean = true

    // Separated Keyguard ViewModel visibility vs native NotificationNumStateView visibility
    @Volatile var isVmNumStateVisible: Boolean = true
    @Volatile var isNumStateViewVisible: Boolean = true

    // Container stack state & Full AOD / Power / Display state
    @Volatile var containerStackStateName: String? = null
    @Volatile var containerNumAlpha: Float = Float.NaN
    @Volatile var isDefaultLockscreenStateNumber: Boolean? = null
    @Volatile var isInFullAod: Boolean = false
    @Volatile var isDeviceInteractive: Boolean = true
    @Volatile var isGoingToSleep: Boolean = false
    @Volatile var displayState: Int = Display.STATE_UNKNOWN
    @Volatile var isDisplayOff: Boolean = false
    @Volatile var isAodBlackBgOpaque: Boolean = false
    @Volatile var sleepStartedAtMs: Long = 0L
    @Volatile var wakeDisplayGraceUntilMs: Long = 0L

    // Control Center state (dual-source: ControlCenterExpandControllerDelegate + view-tree check)
    @Volatile var ccDelegateVisible: Boolean = false
    @Volatile var ccDelegateAppear: Boolean = false
    @Volatile var ccDelegateExpansion: Float = 0f
    @Volatile var ccDelegateBlurRatio: Float = 0f
    @Volatile var isControlCenterViewVisible: Boolean = false

    // Keyguard / SystemUI context state
    @Volatile var barState: Int = PillConstants.BAR_STATE_KEYGUARD
    @Volatile var goingToFullShade: Boolean = false
    /** Held between an unlock from the pill and the lockscreen being really gone. */
    val unlockReleaseGate = UnlockReleaseGate()
    @Volatile var isBouncerShowing: Boolean = false
    @Volatile var hideAmount: Float = 0f
    @Volatile var dozeAmount: Float = 0f
    @Volatile var isCustomButtonShowing: Boolean = false
    @Volatile var magazineAlpha: Float = 1.0f

    // Single persistent source of truth for user's latest lockscreen choice ("Pill stays Pill, Stack stays Stack")
    @Volatile var preferredLockscreenCollapsed: Boolean = true
    @Volatile var wasInDozeOrAod: Boolean = false
    @Volatile var wakeRestoreWindowUntilMs: Long = 0L
    @Volatile var postWakeCollapseHoldUntilMs: Long = 0L
    @Volatile var postCcReturnHoldUntilMs: Long = 0L
    @Volatile var userExpandingStackUntilMs: Long = 0L
    @Volatile var expandClampWindowUntilMs: Long = 0L
    @Volatile var collapseRestoreExhausted: Boolean = false
    @Volatile var prefCollapsedChangedAtMs: Long = 0L
    @Volatile var lastCollapseDispatchAtMs: Long = 0L
    @Volatile var stuckExpandedSinceMs: Long = 0L
    @Volatile var hasAttemptedCollapseInCurrentLockCycle: Boolean = false
    @Volatile var suddenNumberToStackAtMs: Long = 0L
    @Volatile var hasRetriedSuddenBounceInCycle: Boolean = false
    @Volatile var syntheticLowPriorityCollapseActive: Boolean = false
    @Volatile var syntheticSwipeCollapseActive: Boolean = false

    // Last clamped pill bounds in screen coordinates (for diagnostic logging)
    @Volatile var lastPillScreenTop: Float = 0f
    @Volatile var lastPillScreenBottom: Float = 0f

    // Active cards: Media (primary) + Focus/Live Ongoing items + grouped normal app notifications
    @Volatile var media: MediaSnapshot? = null
    @Volatile var focusItems: List<PillCard.FocusItem> = emptyList()
    @Volatile var appNotifGroups: List<PillCard.AppNotifGroup> = emptyList()

    // Carousel selection override (persists across updates while cardKey remains active)
    @Volatile var userSelectedCardKey: String? = null
    @Volatile var lastCarouselFromRight: Boolean = true

    // Auto-Promote tracking for new normal app notifications (!isLowPrioritySystem)
    @Volatile var lastNotifiedAppPostTimeMs: Long = 0L
    @Volatile var lastNotifiedAppKey: String? = null
    @Volatile var hasInitializedAppNotifBaseline: Boolean = false

    // Safety fallback flag: when true, restore original NotificationNumStateView, mi_media_controls & Focus rows
    @Volatile var coreHooksFailed: Boolean = false

    // Runtime configuration mirrors (updated solely on config apply / init, never in hot draw loops)
    @Volatile var showOnFullAod: Boolean = HyperPillConfig.DEFAULT_SHOW_ON_FULL_AOD
    @Volatile var clockDepthAlphaPercent: Int = HyperPillConfig.DEFAULT_CLOCK_DEPTH_ALPHA_PERCENT
    @Volatile var alwaysCollapseOnLock: Boolean = HyperPillConfig.DEFAULT_ALWAYS_COLLAPSE_ON_LOCK

    val hasActiveMedia: Boolean
        get() = media != null

    val hasActiveFocusItems: Boolean
        get() = focusItems.isNotEmpty()

    val isControlCenterVisible: Boolean
        get() = isControlCenterViewVisible ||
            ccDelegateVisible ||
            ccDelegateAppear ||
            ccDelegateExpansion > PillConstants.CC_OPEN_THRESHOLD ||
            ccDelegateBlurRatio > PillConstants.CC_OPEN_THRESHOLD

    val isInDozeOrAod: Boolean
        get() = dozeAmount > 0.001f ||
            hideAmount > 0.001f ||
            isInFullAod ||
            !isDeviceInteractive

    val isInAodVisualMode: Boolean
        get() = isInFullAod || !isDeviceInteractive

    fun isInAnimatorSuspendWindow(): Boolean {
        return isGoingToSleep || isInFullAod || !isDeviceInteractive
    }

    fun isScreenCompletelyOffOrBlackAod(nowMs: Long = SystemClock.uptimeMillis()): Boolean {
        val inWakeDisplayGrace = isDeviceInteractive && nowMs < wakeDisplayGraceUntilMs
        if (!inWakeDisplayGrace && (isDisplayOff || displayState == Display.STATE_OFF)) return true
        if (hideAmount >= PillConstants.AOD_HIDE_THRESHOLD || dozeAmount >= PillConstants.AOD_HIDE_THRESHOLD) {
            return true
        }
        if (isAodBlackBgOpaque && !isDeviceInteractive) return true
        if (!isDeviceInteractive && !isInFullAod) {
            val inHandoffGrace = sleepStartedAtMs > 0L &&
                (nowMs - sleepStartedAtMs) < PillConstants.FULL_AOD_HANDOFF_GRACE_MS
            if (!inHandoffGrace) return true
        }
        return false
    }

    val isContainerInNumberState: Boolean
        get() = containerStackStateName == "NUMBER"

    val hasAnyNormalNotifications: Boolean
        get() = notificationCount > 0 || appNotifGroups.isNotEmpty()

    val alertingAppCardCount: Int
        get() {
            var count = 0
            for (g in appNotifGroups) {
                if (!g.isLowPrioritySystem) count++
            }
            return count
        }

    val hasOnlyMediaOrFocusContent: Boolean
        get() = !hasAnyNormalNotifications && (hasActiveMedia || hasActiveFocusItems)

    val hasNormalCollapsedInNumberState: Boolean
        get() = isContainerInNumberState && hasAnyNormalNotifications

    val hasRawLockscreenContent: Boolean
        get() = media != null ||
            focusItems.isNotEmpty() ||
            appNotifGroups.isNotEmpty() ||
            notificationCount > 0

    val hasAnyLockscreenContent: Boolean
        get() = hasRawLockscreenContent

    val isContainerNumAlphaHidden: Boolean
        get() = !containerNumAlpha.isNaN() && containerNumAlpha <= PillConstants.DOZE_HIDDEN_THRESHOLD

    fun hasCollapsedNotificationsAt(nowMs: Long = SystemClock.uptimeMillis()): Boolean {
        if (!hasAnyNormalNotifications) return false
        return isNotificationCountViewVisible ||
            isContainerInNumberState ||
            (isInFullAod && preferredLockscreenCollapsed && isContainerNumAlphaHidden) ||
            isSyntheticPillCollapse(nowMs)
    }

    val hasCollapsedNotifications: Boolean
        get() = hasCollapsedNotificationsAt()

    val liveAlpha: Float
        get() {
            val hideFactor = if (isInFullAod && hideAmount < PillConstants.AOD_HIDE_THRESHOLD) {
                1.0f
            } else {
                1.0f - hideAmount
            }
            val dozeFactor = if (isInFullAod && dozeAmount < PillConstants.AOD_HIDE_THRESHOLD) {
                1.0f
            } else {
                1.0f - dozeAmount
            }
            return minOf(
                rawExternalAlpha,
                panelTransitionAlpha,
                keyguardRootAlpha,
                hideFactor,
                dozeFactor
            ).coerceIn(0f, 1f)
        }

    /**
     * System-level suppression contexts (must hide even if media or Focus items are active).
     * Allows active Media or Focus cards even when HyperOS hides NotificationNumStateView
     * due to tight space under 2 Focus cards, and stays visible seamlessly on Full-Screen AOD.
     */
    fun isSystemContextAllowedAt(
        effectiveAlpha: Float,
        nowMs: Long = SystemClock.uptimeMillis()
    ): Boolean {
        val synthetic = isSyntheticPillCollapse(nowMs)
        return barState == PillConstants.BAR_STATE_KEYGUARD &&
            !goingToFullShade &&
            !isControlCenterVisible &&
            !isBouncerShowing &&
            (isVmNumStateVisible || hasNormalCollapsedInNumberState || hasOnlyMediaOrFocusContent || synthetic) &&
            (isNumStateViewVisible || hasActiveMedia || hasActiveFocusItems || hasNormalCollapsedInNumberState || synthetic) &&
            effectiveAlpha > PillConstants.ALPHA_VISIBLE_THRESHOLD &&
            !isScreenCompletelyOffOrBlackAod(nowMs) &&
            !isCustomButtonShowing &&
            magazineAlpha >= PillConstants.MAGAZINE_VISIBLE_THRESHOLD
    }

    val isSystemContextAllowed: Boolean
        get() = isSystemContextAllowedAt(liveAlpha)

    /**
     * Only treat the stack as expanded when normal notifications actually exist.
     * Prefer NotificationContainerViewModel.currentsStackState (zero-debounce) over the
     * 100ms-debounced NotificationNumStateView.isNotificationCountViewVisible flag.
     */
    val isNotificationStackExpanded: Boolean
        get() {
            if (notificationCount <= 0 && appNotifGroups.isEmpty()) return false
            val stackState = containerStackStateName
            if (stackState != null) {
                return stackState != "NUMBER"
            }
            return !isNotificationCountViewVisible
        }

    /**
     * Builds Pill Carousel cards in 4 priority tiers:
     *   1. Normal App notifications (!isLowPrioritySystem), newest postTime first
     *   2. Active Focus / Live Ongoing items (Recording, Stopwatch, Flashlight)
     *   3. Active Media (playing/paused music)
     *   4. Low-priority system / USB / ongoing notifications (isLowPrioritySystem == true) & overflow
     */
    fun buildCarouselCards(): List<PillCard> {
        val result = ArrayList<PillCard>(2 + focusItems.size + PillConstants.MAX_INDIVIDUAL_APP_CARDS)
        val includeCollapsed = hasCollapsedNotifications
        val allGroups = if (includeCollapsed) appNotifGroups else emptyList()

        val normalGroups = ArrayList<PillCard.AppNotifGroup>(allGroups.size)
        val lowPriorityGroups = ArrayList<PillCard.AppNotifGroup>(allGroups.size)
        for (g in allGroups) {
            if (g.isLowPrioritySystem) {
                lowPriorityGroups.add(g)
            } else {
                normalGroups.add(g)
            }
        }

        val totalGroups = normalGroups.size + lowPriorityGroups.size
        val needOverflowCard = totalGroups > PillConstants.MAX_INDIVIDUAL_APP_CARDS
        val maxIndividualBudget = if (needOverflowCard) {
            PillConstants.MAX_INDIVIDUAL_APP_CARDS - 1
        } else {
            PillConstants.MAX_INDIVIDUAL_APP_CARDS
        }

        var overflowApps = 0
        var overflowNotifs = 0

        // Tier 1: Normal App notifications (!isLowPrioritySystem)
        val normalVisibleCount = minOf(normalGroups.size, maxIndividualBudget)
        for (i in 0 until normalVisibleCount) {
            result.add(normalGroups[i])
        }
        for (i in normalVisibleCount until normalGroups.size) {
            overflowApps++
            overflowNotifs += normalGroups[i].count
        }
        if (includeCollapsed && allGroups.isEmpty() && notificationCount > 0) {
            result.add(
                PillCard.CollapsedNotifications(
                    count = notificationCount,
                    labelText = notificationLabelText,
                    isZenMode = isZenModeEnabled
                )
            )
        }

        // Tier 2: Focus / Live Activities
        if (focusItems.isNotEmpty()) {
            result.addAll(focusItems)
        }

        // Tier 3: Media
        media?.let { result.add(PillCard.Media(it)) }

        // Tier 4: Low-priority system / USB / ongoing notifications + overflow summary
        val remainingBudget = (maxIndividualBudget - normalVisibleCount).coerceAtLeast(0)
        val lowVisibleCount = minOf(lowPriorityGroups.size, remainingBudget)
        for (i in 0 until lowVisibleCount) {
            result.add(lowPriorityGroups[i])
        }
        for (i in lowVisibleCount until lowPriorityGroups.size) {
            overflowApps++
            overflowNotifs += lowPriorityGroups[i].count
        }
        if (overflowApps > 0) {
            result.add(
                PillCard.CollapsedNotifications(
                    count = overflowNotifs,
                    labelText = "+$overflowApps khác",
                    isZenMode = isZenModeEnabled
                )
            )
        }

        return result
    }

    /**
     * Evaluates whether a newly posted or updated normal App notification (!isLowPrioritySystem)
     * arrived and auto-promotes it to the active front Carousel slot while in Pill mode,
     * respecting any manual swipe selection until a strictly newer normal App notification appears.
     */
    fun onAppNotifGroupsUpdated(): Boolean {
        val newestNormal = appNotifGroups.firstOrNull { !it.isLowPrioritySystem }
        if (newestNormal == null) {
            hasInitializedAppNotifBaseline = true
            lastNotifiedAppPostTimeMs = 0L
            lastNotifiedAppKey = null
            return false
        }

        if (!hasInitializedAppNotifBaseline) {
            hasInitializedAppNotifBaseline = true
            lastNotifiedAppPostTimeMs = newestNormal.latestPostTime
            lastNotifiedAppKey = newestNormal.latestSbnKey
            return false
        }

        val isStrictlyNewer = newestNormal.latestPostTime > lastNotifiedAppPostTimeMs ||
            (newestNormal.latestPostTime == lastNotifiedAppPostTimeMs &&
                newestNormal.latestPostTime > 0L &&
                newestNormal.latestSbnKey.isNotEmpty() &&
                newestNormal.latestSbnKey != lastNotifiedAppKey)

        if (!isStrictlyNewer) {
            return false
        }

        lastNotifiedAppPostTimeMs = newestNormal.latestPostTime
        lastNotifiedAppKey = newestNormal.latestSbnKey

        if (preferredLockscreenCollapsed) {
            lastCarouselFromRight = false
            userSelectedCardKey = newestNormal.cardKey
            return true
        }
        return false
    }

    fun resetAutoPromoteTracking() {
        lastNotifiedAppPostTimeMs = 0L
        lastNotifiedAppKey = null
        hasInitializedAppNotifBaseline = false
    }

    fun resolveActiveCard(cards: List<PillCard>): Pair<Int, PillCard?> {
        if (cards.isEmpty()) {
            userSelectedCardKey = null
            return -1 to null
        }
        val selected = userSelectedCardKey
        if (selected != null) {
            val idx = cards.indexOfFirst { it.cardKey == selected }
            if (idx >= 0) return idx to cards[idx]
            userSelectedCardKey = null
        }
        return 0 to cards[0]
    }

    fun stepCarousel(forward: Boolean) {
        val cards = buildCarouselCards()
        if (cards.size < 2) {
            userSelectedCardKey = null
            return
        }
        val (currentIdx, _) = resolveActiveCard(cards)
        val delta = if (forward) 1 else -1
        val nextIdx = (currentIdx + delta + cards.size) % cards.size
        lastCarouselFromRight = forward
        userSelectedCardKey = cards[nextIdx].cardKey
    }

    /**
     * While a morph is active the Pill already shows its final card, but the container still reports
     * STACK, so app cards are missing from [buildCarouselCards] and a valid selection looks stale.
     */
    fun clearStaleUserSelection(morphActive: Boolean = false) {
        if (morphActive) return
        val selected = userSelectedCardKey ?: return
        val cards = buildCarouselCards()
        if (cards.size < 2 || cards.none { it.cardKey == selected }) {
            userSelectedCardKey = null
        }
    }

    /**
     * Clears transient latches when locking or going to sleep without ever mutating
     * preferredLockscreenCollapsed ("Pill stays Pill, Stack stays Stack").
     */
    fun onEnteringLockscreenOrSleep(
        nowMs: Long = SystemClock.uptimeMillis(),
        isSleepEvent: Boolean = false
    ) {
        if (alwaysCollapseOnLock) {
            preferredLockscreenCollapsed = true
        }
        userExpandingStackUntilMs = 0L
        expandClampWindowUntilMs = 0L
        collapseRestoreExhausted = false
        stuckExpandedSinceMs = 0L
        hasAttemptedCollapseInCurrentLockCycle = false
        suddenNumberToStackAtMs = 0L
        hasRetriedSuddenBounceInCycle = false
        syntheticLowPriorityCollapseActive = false
        if (!isSleepEvent || !preferredLockscreenCollapsed || isContainerInNumberState) {
            syntheticSwipeCollapseActive = false
        }
        isBouncerShowing = false
        wakeDisplayGraceUntilMs = 0L
        if (isSleepEvent) {
            isGoingToSleep = true
            isDeviceInteractive = false
            sleepStartedAtMs = nowMs
        }
        if (preferredLockscreenCollapsed) {
            prefCollapsedChangedAtMs = maxOf(prefCollapsedChangedAtMs, nowMs)
            postWakeCollapseHoldUntilMs = maxOf(
                postWakeCollapseHoldUntilMs,
                nowMs + PillConstants.POST_WAKE_COLLAPSE_HOLD_MS
            )
            wakeRestoreWindowUntilMs = maxOf(
                wakeRestoreWindowUntilMs,
                nowMs + PillConstants.WAKE_RESTORE_WINDOW_MS
            )
        } else {
            postWakeCollapseHoldUntilMs = 0L
            wakeRestoreWindowUntilMs = 0L
            postCcReturnHoldUntilMs = 0L
        }
    }

    /**
     * Tracks transient Doze/Full AOD/CC/Home timers without ever altering
     * preferredLockscreenCollapsed.
     */
    fun updateDozeAndWakeTracking(nowMs: Long = SystemClock.uptimeMillis()) {
        if (barState == PillConstants.BAR_STATE_SHADE && !isInDozeOrAod) {
            postWakeCollapseHoldUntilMs = 0L
            wakeRestoreWindowUntilMs = 0L
            postCcReturnHoldUntilMs = 0L
            userExpandingStackUntilMs = 0L
            expandClampWindowUntilMs = 0L
            collapseRestoreExhausted = false
            stuckExpandedSinceMs = 0L
            hasAttemptedCollapseInCurrentLockCycle = false
            suddenNumberToStackAtMs = 0L
            hasRetriedSuddenBounceInCycle = false
            syntheticLowPriorityCollapseActive = false
            syntheticSwipeCollapseActive = false
            isBouncerShowing = false
            sleepStartedAtMs = 0L
            wakeDisplayGraceUntilMs = 0L
            isGoingToSleep = false
            wasInDozeOrAod = false
            return
        }

        if (!preferredLockscreenCollapsed) {
            syntheticLowPriorityCollapseActive = false
            syntheticSwipeCollapseActive = false
        }
        if (isContainerInNumberState) {
            syntheticLowPriorityCollapseActive = false
            syntheticSwipeCollapseActive = false
        }

        if (barState != PillConstants.BAR_STATE_KEYGUARD || goingToFullShade || isControlCenterVisible) {
            userExpandingStackUntilMs = 0L
            expandClampWindowUntilMs = 0L
            wasInDozeOrAod = isInDozeOrAod
            return
        }

        val nowInDoze = isInDozeOrAod
        val fullyAwakeOnKeyguard = !nowInDoze &&
            isDeviceInteractive &&
            !isInFullAod &&
            dozeAmount == 0f &&
            hideAmount == 0f &&
            liveAlpha >= PillConstants.AWAKE_STABLE_ALPHA_THRESHOLD

        if (!nowInDoze) {
            if (!preferredLockscreenCollapsed) {
                postWakeCollapseHoldUntilMs = 0L
                wakeRestoreWindowUntilMs = 0L
                postCcReturnHoldUntilMs = 0L
                suddenNumberToStackAtMs = 0L
                hasRetriedSuddenBounceInCycle = false
                syntheticLowPriorityCollapseActive = false
            } else {
                if (wasInDozeOrAod) {
                    postWakeCollapseHoldUntilMs = nowMs + PillConstants.POST_WAKE_COLLAPSE_HOLD_MS
                    wakeRestoreWindowUntilMs = nowMs + PillConstants.WAKE_RESTORE_WINDOW_MS
                }
                if (!isNotificationStackExpanded) {
                    postWakeCollapseHoldUntilMs = 0L
                    collapseRestoreExhausted = false
                    stuckExpandedSinceMs = 0L
                    suddenNumberToStackAtMs = 0L
                    if (isContainerInNumberState) {
                        syntheticLowPriorityCollapseActive = false
                    }
                    if (fullyAwakeOnKeyguard &&
                        nowMs >= userExpandingStackUntilMs &&
                        isContainerInNumberState
                    ) {
                        wakeRestoreWindowUntilMs = 0L
                    }
                }
            }
        }
        wasInDozeOrAod = nowInDoze
    }

    /**
     * Keeps the pill visible on Full-Screen AOD when collapsed mode is preferred and native
     * cards/rows are already cleanly hidden (shouldSuppressLockscreenCards() or containerNumAlpha <= 0.05f),
     * even if HyperOS transiently pushes currentsStackState to STACK while asleep.
     */
    fun canHoldPillOnFullAod(
        effectiveAlpha: Float = liveAlpha,
        nowMs: Long = SystemClock.uptimeMillis()
    ): Boolean {
        if (coreHooksFailed) return false
        if (barState != PillConstants.BAR_STATE_KEYGUARD) return false
        if (!isInFullAod || !showOnFullAod || !preferredLockscreenCollapsed) return false
        if (goingToFullShade || isControlCenterVisible || isBouncerShowing || isCustomButtonShowing) return false
        if (nowMs < userExpandingStackUntilMs) return false
        if (effectiveAlpha <= PillConstants.ALPHA_VISIBLE_THRESHOLD) return false
        if (magazineAlpha < PillConstants.MAGAZINE_VISIBLE_THRESHOLD) return false
        if (isScreenCompletelyOffOrBlackAod(nowMs)) return false
        if (!hasAnyLockscreenContent) return false
        return shouldSuppressLockscreenCards(nowMs) || isContainerNumAlphaHidden
    }

    fun isSyntheticPillCollapse(nowMs: Long = SystemClock.uptimeMillis()): Boolean {
        if (coreHooksFailed || !preferredLockscreenCollapsed) return false
        if (nowMs < userExpandingStackUntilMs) return false
        if (barState == PillConstants.BAR_STATE_SHADE &&
            isDeviceInteractive &&
            !isGoingToSleep &&
            !isInFullAod
        ) {
            return false
        }
        if ((barState == PillConstants.BAR_STATE_SHADE_LOCKED || goingToFullShade) && !isControlCenterVisible) {
            return false
        }
        if (!hasRawLockscreenContent) return false
        if (!hasAnyNormalNotifications) return true
        if (syntheticSwipeCollapseActive && containerStackStateName != "NUMBER") return true
        return alertingAppCardCount == 0 &&
            containerStackStateName == "STACK" &&
            (hasAttemptedCollapseInCurrentLockCycle ||
                syntheticLowPriorityCollapseActive ||
                isInDozeOrAod)
    }

    fun shouldShowPill(nowMs: Long = SystemClock.uptimeMillis()): Boolean {
        if (coreHooksFailed || !preferredLockscreenCollapsed) return false
        if (!showOnFullAod && isInAodVisualMode) return false
        if (canHoldPillOnFullAod(liveAlpha, nowMs)) return true
        if (!isSystemContextAllowedAt(liveAlpha, nowMs)) return false
        val synthetic = isSyntheticPillCollapse(nowMs)
        if (isNotificationStackExpanded && !synthetic) return false
        if (nowMs < userExpandingStackUntilMs) return false
        return hasActiveMedia || hasActiveFocusItems || hasCollapsedNotificationsAt(nowMs) || synthetic
    }

    /**
     * Zero-reflection check used by HyperPillView.preDrawListener to detect rising-edge or
     * post-transition visibility mismatches against the latest live alpha value.
     */
    fun shouldShowPillWithLiveAlpha(
        fastLiveAlpha: Float,
        nowMs: Long = SystemClock.uptimeMillis()
    ): Boolean {
        if (coreHooksFailed || !preferredLockscreenCollapsed) return false
        if (!showOnFullAod && isInAodVisualMode) return false
        if (canHoldPillOnFullAod(fastLiveAlpha, nowMs)) return true
        if (!isSystemContextAllowedAt(fastLiveAlpha, nowMs)) return false
        val synthetic = isSyntheticPillCollapse(nowMs)
        if (isNotificationStackExpanded && !synthetic) return false
        if (nowMs < userExpandingStackUntilMs) return false
        return hasActiveMedia || hasActiveFocusItems || hasCollapsedNotificationsAt(nowMs) || synthetic
    }

    /**
     * When true, HyperPillView cancels animations and snaps alpha=0f / INVISIBLE in 0ms.
     * Keeps pill visible on Full-Screen AOD unless showOnFullAod is disabled.
     */
    fun shouldHideImmediately(nowMs: Long = SystemClock.uptimeMillis()): Boolean {
        return isControlCenterVisible ||
            barState != PillConstants.BAR_STATE_KEYGUARD ||
            goingToFullShade ||
            isBouncerShowing ||
            (!showOnFullAod && isInAodVisualMode) ||
            isScreenCompletelyOffOrBlackAod(nowMs)
    }

    fun isInOrphanDwellGrace(nowMs: Long = SystemClock.uptimeMillis()): Boolean {
        if (coreHooksFailed || !preferredLockscreenCollapsed || !hasAnyNormalNotifications || collapseRestoreExhausted) {
            return false
        }
        if (barState != PillConstants.BAR_STATE_KEYGUARD ||
            goingToFullShade ||
            !isDeviceInteractive ||
            isGoingToSleep ||
            isInDozeOrAod ||
            isControlCenterVisible ||
            isBouncerShowing ||
            nowMs < userExpandingStackUntilMs
        ) {
            return false
        }
        val gateBase = maxOf(stuckExpandedSinceMs, prefCollapsedChangedAtMs, lastCollapseDispatchAtMs)
        return gateBase > 0L && (nowMs - gateBase) < PillConstants.ORPHAN_STUCK_THRESHOLD_MS
    }

    /**
     * Single unified suppression condition for BOTH native mi_media_controls and Focus rows.
     * Only active when preferredLockscreenCollapsed == true; guarantees Stack mode never hides cards.
     */
    fun shouldSuppressLockscreenCards(nowMs: Long = SystemClock.uptimeMillis()): Boolean {
        if (coreHooksFailed || !preferredLockscreenCollapsed) return false
        if (unlockReleaseGate.isHeldAt(nowMs)) return true
        if (!hasAnyLockscreenContent) return false
        if (barState == PillConstants.BAR_STATE_SHADE) return false
        if ((barState == PillConstants.BAR_STATE_SHADE_LOCKED || goingToFullShade) && !isControlCenterVisible) {
            return false
        }
        if (nowMs < userExpandingStackUntilMs) return false
        if (isControlCenterVisible) return true
        if (isInDozeOrAod) return true
        if (isSyntheticPillCollapse(nowMs)) return true
        // Orphan rows safety net: NEVER fires when normalNotifCount == 0 (no normal rows can be exposed).
        if (hasAnyNormalNotifications &&
            collapseRestoreExhausted &&
            barState == PillConstants.BAR_STATE_KEYGUARD &&
            isDeviceInteractive &&
            !isGoingToSleep &&
            !isBouncerShowing &&
            isNotificationStackExpanded
        ) {
            return false
        }
        if (nowMs < postWakeCollapseHoldUntilMs) return true
        if (nowMs < wakeRestoreWindowUntilMs) return true
        if (nowMs < postCcReturnHoldUntilMs) return true
        if (isInOrphanDwellGrace(nowMs)) return true
        // Safety net: if NSSL ever truly expands normal rows while awake outside CC/AOD/hold, restore atomically
        if (hasAnyNormalNotifications && isNotificationStackExpanded) return false
        return true
    }

    /**
     * Tells HyperOS's dynamic lockscreen clock pipeline to stay stretched ONLY while in Pill mode
     * (preferredLockscreenCollapsed == true) across both awake Keyguard and Full-Screen AOD so the
     * clock never jumps on sleep/wake. In Stack mode, HyperOS shrinks the clock height in-place
     * while shouldClampShrunkClockTop() prevents notifY from pushing the clock top up into status bar.
     */
    fun shouldStretchLockscreenClock(nowMs: Long = SystemClock.uptimeMillis()): Boolean {
        if (coreHooksFailed || isCustomButtonShowing) return false
        if (!preferredLockscreenCollapsed) return false
        if (nowMs < userExpandingStackUntilMs) return false
        if (barState == PillConstants.BAR_STATE_SHADE &&
            isDeviceInteractive &&
            !isGoingToSleep &&
            !isInFullAod
        ) {
            return false
        }
        if ((barState == PillConstants.BAR_STATE_SHADE_LOCKED || goingToFullShade) && !isControlCenterVisible) {
            return false
        }
        if (!hasAnyLockscreenContent) return false
        if (hasAnyNormalNotifications &&
            !isSyntheticPillCollapse(nowMs) &&
            barState == PillConstants.BAR_STATE_KEYGUARD &&
            isDeviceInteractive &&
            !isGoingToSleep &&
            !isInDozeOrAod &&
            !isControlCenterVisible &&
            !isBouncerShowing &&
            isNotificationStackExpanded
        ) {
            if (collapseRestoreExhausted) return false
            val inCollapseGrace = nowMs < postWakeCollapseHoldUntilMs ||
                nowMs < wakeRestoreWindowUntilMs ||
                nowMs < postCcReturnHoldUntilMs ||
                isInOrphanDwellGrace(nowMs)
            if (!inCollapseGrace) return false
        }
        return true
    }

    /**
     * True in Stack mode on Keyguard so the clock shrinks height in-place to minClockBottom
     * without ever translating its top (date line) upward into the status bar / camera punch-hole.
     */
    fun shouldClampShrunkClockTop(nowMs: Long = SystemClock.uptimeMillis()): Boolean {
        if (coreHooksFailed || isCustomButtonShowing) return false
        if (barState != PillConstants.BAR_STATE_KEYGUARD || goingToFullShade) return false
        return !shouldStretchLockscreenClock(nowMs)
    }

    /**
     * True while the notification stack is expanded on awake Keyguard so the
     * lockscreen clock smoothly recedes via alpha-only Depth Layer fade.
     */
    fun shouldApplyClockDepth(nowMs: Long = SystemClock.uptimeMillis()): Boolean {
        if (coreHooksFailed || isCustomButtonShowing || clockDepthAlphaPercent >= 100) return false
        if (barState != PillConstants.BAR_STATE_KEYGUARD) return false
        if (goingToFullShade || isControlCenterVisible || isBouncerShowing || isInDozeOrAod) return false
        if (!hasAnyLockscreenContent) return false
        if (shouldSuppressLockscreenCards(nowMs)) return false
        return !preferredLockscreenCollapsed ||
            isNotificationStackExpanded ||
            nowMs < userExpandingStackUntilMs
    }
}
