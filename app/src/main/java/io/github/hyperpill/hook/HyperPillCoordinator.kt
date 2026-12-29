package io.github.hyperpill.hook

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.AbsSeekBar
import android.widget.FrameLayout
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import io.github.hyperpill.BuildConfig
import io.github.hyperpill.anim.ImmersiveLayoutSpec
import io.github.hyperpill.anim.ImmersiveMediaController
import io.github.hyperpill.anim.MediaBox
import io.github.hyperpill.anim.MorphBounds
import io.github.hyperpill.anim.MorphCardInput
import io.github.hyperpill.anim.PillStackMorphController
import io.github.hyperpill.config.HyperPillConfig
import io.github.hyperpill.config.HyperPillPrefs
import io.github.hyperpill.config.HyperPillXposedPrefs
import io.github.hyperpill.focus.AppNotificationExtractor
import io.github.hyperpill.focus.FocusNotificationExtractor
import io.github.hyperpill.media.MediaSessionTracker
import io.github.hyperpill.model.DeviceScreenMetrics
import io.github.hyperpill.model.MediaSnapshot
import io.github.hyperpill.model.PillCard
import io.github.hyperpill.model.PillConstants
import io.github.hyperpill.model.PillPlacementResolver
import io.github.hyperpill.model.PillPlacementResult
import io.github.hyperpill.model.PillRuntimeState
import io.github.hyperpill.ui.AccentColorExtractor
import io.github.hyperpill.ui.HyperPillView
import io.github.hyperpill.ui.ImmersiveMediaOverlayView
import io.github.hyperpill.util.HyperLogger
import io.github.hyperpill.util.PerfWatch
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap
import kotlin.math.abs

/**
 * Coordinates event-driven HyperOS SystemUI hooks (v3.2.1).
 *
 * Key invariants enforced:
 * 1. Zero hot-path hooks (ViewState.applyToView completely removed) and zero reflection /
 *    view-tree traversal / renderNow() in OnPreDrawListener (1:1 alpha lock + edge-triggered sync).
 * 2. 100% of Class/Field/Method/Constructor/Resource ID handles cached in SystemUiReflectionCache.
 * 3. Dynamic lockscreen clock stretch synced with shouldStretchLockscreenClock().
 * 4. Real Bouncer & WakefulnessLifecycle hooks eliminate 2–3s missing pill after Bouncer/AOD.
 * 5. Unified lockscreen card suppression (mi_media_controls + Focus rows) kept hidden behind CC.
 * 6. Attach HyperPillView in legacy_window_root strictly BEFORE control_center_container with
 *    elevation = 0f and translationZ <= control_center_container.translationZ.
 * 7. PillPlacementResolver decides where the capsule rests on this device; it is hard-clamped away
 *    from the fingerprint sensor (FodSensorLocator) and from the bottom shortcuts.
 * 8. Any core hook failure immediately disables replacement and restores all native views.
 */
class HyperPillCoordinator(private val classLoader: ClassLoader) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val refl = SystemUiReflectionCache(classLoader)
    private val fodLocator = FodSensorLocator(classLoader)
    private val focusExtractor = FocusNotificationExtractor(refl)
    private val appNotifExtractor = AppNotificationExtractor(refl)
    private val state = PillRuntimeState()
    private val xposedPrefs = HyperPillXposedPrefs()
    @Volatile private var activeConfig: HyperPillConfig = HyperPillConfig.DEFAULT
    private var configReceiverRegistered = false
    private var configReceiverContext: Context? = null
    private var lastClockDepthTargetAlpha = 1.0f

    private val configBroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != HyperPillPrefs.ACTION_CONFIG_CHANGED) return
            HyperLogger.safeRun("configBroadcastReceiver.onReceive") {
                val nextConfig = xposedPrefs.reloadWithFallback(intent)
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    applyLiveConfig(nextConfig, triggerRender = true)
                } else {
                    mainHandler.post { applyLiveConfig(nextConfig, triggerRender = true) }
                }
            }
        }
    }

    /** The Pill's own ticker is stopped on Full AOD, so live timers catch up once a minute. */
    private val minuteTickReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_TIME_TICK || !state.isInFullAod) return
            HyperLogger.safeRun("minuteTickReceiver.onReceive") {
                pillViewRef?.get()
                    ?.takeIf { it.visibility == View.VISIBLE }
                    ?.refreshLiveChronometersNow()
            }
        }
    }

    private var immersiveRef: WeakReference<ImmersiveMediaOverlayView>? = null
    private val immersiveClock = ImmersiveClockLayers()
    private var immersiveOwnsClockY = false
    private var immersiveClockFrom = Float.NaN
    private var immersiveClockTo = Float.NaN
    private val customizeButton = CustomizeButtonShift { syncCustomizeButton() }
    private val customizeButtonBounds = MorphBounds()
    private val restingPillBounds = MorphBounds()
    private var pillViewRef: WeakReference<HyperPillView>? = null
    private var keyguardRootRef: WeakReference<ViewGroup>? = null
    private var windowRootRef: WeakReference<ViewGroup>? = null
    private var sharedNotifContainerRef: WeakReference<View>? = null
    private var controlCenterContainerRef: WeakReference<ViewGroup>? = null
    private var controlCenterContentRef: WeakReference<ViewGroup>? = null
    private var controlCenterSecondaryRef: WeakReference<ViewGroup>? = null
    private var ccDelegateRef: WeakReference<Any>? = null
    private var notifContainerViewModelRef: WeakReference<Any>? = null
    private var aodRootViewRef: WeakReference<ViewGroup>? = null
    private var aodBlackBgViewRef: WeakReference<View>? = null
    private var powerManager: PowerManager? = null
    private var displayManager: DisplayManager? = null
    private var displayListenerRegistered = false
    private var lastObservedBarState: Int = PillConstants.BAR_STATE_KEYGUARD
    private var numStateViewRef: WeakReference<View>? = null
    private var viewModelRef: WeakReference<Any>? = null
    private var touchHandlerRef: WeakReference<Any>? = null
    private var nsslControllerRef: WeakReference<Any>? = null
    private var panelControllerRef: WeakReference<Any>? = null
    private var clockContainerRef: WeakReference<Any>? = null
    private var clockInteractorRef: WeakReference<Any>? = null
    private var mediaControlPanelRef: WeakReference<Any>? = null
    private var miMediaContainerRef: WeakReference<View>? = null
    private var lastLoggedMediaContainerRef: WeakReference<View>? = null

    // Dynamic lockscreen clock stretch & ColorOS 17 Depth Layer 3D state
    @Volatile private var isDispatchingClockStretch = false
    @Volatile private var isApplyingClockDepthAlpha = false
    @Volatile private var isDispatchingCollapseToNumber = false
    @Volatile private var isReleasingContainerToStack = false
    private val isDispatchingContainerState: Boolean
        get() = isDispatchingCollapseToNumber || isReleasingContainerToStack
    @Volatile private var isClockCurrentlyStretched = false
    @Volatile private var lastDispatchedClockY = Float.NaN
    private val stackClock = StackClockPosition()
    @Volatile private var lastSystemHasNotification = true
    private var isClockDispatchPending = false
    private var pendingClockTargetY: Float = Float.NaN
    private var pendingClockHasNotif: Boolean? = null
    private var pendingInteractorStateOnlyY: Float = Float.NaN
    private var isClockDepthRecessed = false
    private var clockDepthAlphaMultiplier = 1.0f
    private val clockDepthAlphaHolder = FloatValueHolder(1.0f)
    private val clockDepthAlphaSpring: SpringAnimation by lazy {
        SpringAnimation(clockDepthAlphaHolder).apply {
            minimumVisibleChange = DynamicAnimation.MIN_VISIBLE_CHANGE_ALPHA
            spring = SpringForce().apply {
                stiffness = CLOCK_DEPTH_SPRING_STIFFNESS
                dampingRatio = CLOCK_DEPTH_SPRING_DAMPING
            }
            addUpdateListener { _, value, _ ->
                clockDepthAlphaMultiplier = value.coerceIn(0f, 1f)
                applyClockDepthAlphaToCachedClock()
            }
        }
    }

    // Tracked & currently-suppressed media views (header + inner player / mi_media_controls)
    private val suppressedMediaViews: MutableSet<View> = Collections.newSetFromMap(WeakHashMap())
    private val visibilityHiddenMediaViews: MutableSet<View> = Collections.newSetFromMap(WeakHashMap())

    // Re-entrancy guard preventing setVisibility/updateClipping afterHookedMethod recursion
    private var isApplyingCardSuppression = false

    // Tracked & currently-suppressed Focus / Live Ongoing ExpandableNotificationRows
    private var trackedFocusRowRefs: List<WeakReference<View>> = emptyList()
    private val suppressedFocusRows: MutableSet<View> = Collections.newSetFromMap(WeakHashMap())
    @Volatile private var hasSuppressedFocusRows = false

    // Tracked & currently-suppressed non-Focus ExpandableNotificationRows (system/ongoing/fallback)
    private val suppressedNormalRows: MutableSet<View> = Collections.newSetFromMap(WeakHashMap())
    @Volatile private var hasSuppressedNormalRows = false

    // ColorOS 17 Interactive Swipe Scrubbing & Container Morphing (Pill ↔ Stack)
    @Volatile private var activeMorphClockScrubY = Float.NaN
    @Volatile private var morphClockStretchOverride: Boolean? = null
    private val clockHandoff = MorphClockHandoff()
    private var lastMorphScrubClockY = Float.NaN
    private var morphStackNotifY = Float.NaN
    private var morphStretchedNotifY = Float.NaN
    private var observedNsslMorphLayoutView: WeakReference<View>? = null
    private val nsslMorphLayoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        HyperLogger.safeRun("nsslMorphLayoutListener") {
            if (!morphController.isActive || morphController.currentProgress >= 0.99f) return@safeRun
            if (morphController.state == PillStackMorphController.MorphState.SCRUBBING_FROM_STACK &&
                morphController.currentProgress <= PillStackMorphController.COLLAPSE_HANDOFF_PROGRESS
            ) {
                enforceZeroAlphaOnAllNsslChildrenDuringScrub()
            } else if (morphController.shouldDeferCardSuppression) {
                morphController.reapplyCardTransformsNow()
            }
        }
    }
    private var pendingExpandFallbackToken: Long = 0L
    private val morphCardInputs = ArrayList<MorphCardInput>(PillStackMorphController.MAX_CARD_SLOTS)
    private var unlockHoldReason = ""
    private var unlockHoldResetsScroll = false
    private val unlockReleaseTick = Runnable {
        HyperLogger.safeRun("unlockReleaseTick") { onUnlockReleaseTick() }
    }
    private val morphSafetyWatchdogRunnable = Runnable {
        HyperLogger.safeRun("morphSafetyWatchdog") {
            val morphState = morphController.state
            if (morphState != PillStackMorphController.MorphState.SETTLING_TO_PILL &&
                morphState != PillStackMorphController.MorphState.SETTLING_TO_STACK
            ) {
                return@safeRun
            }
            abortMorphTransition(
                restoreCardTransforms = !state.preferredLockscreenCollapsed,
                reason = "watchdogSettleTimeout"
            )
            scheduleRender()
        }
    }
    private val morphListener: PillStackMorphController.Listener = object : PillStackMorphController.Listener {
        override fun onCommitCollapseBackend() {
            HyperLogger.safeRun("morph.onCommitCollapseBackend") {
                if (!state.hasAnyNormalNotifications || state.alertingAppCardCount == 0) {
                    collapseToPillForMediaOrFocusOnly()
                } else {
                    collapseToPillFromSwipeDown()
                }
            }
        }

        override fun onSettledToPill() {
            HyperLogger.safeRun("morph.onSettledToPill") {
                lastRenderInputs = null
                scheduleRender()
            }
        }

        override fun onSettledToStack() {
            HyperLogger.safeRun("morph.onSettledToStack") {
                lastRenderInputs = null
                restoreAllFocusRows(ignoreMorphGuard = true)
                restoreAllNormalRows(ignoreMorphGuard = true)
                restoreAllLiveNsslChildren()
                findOrGetMiMediaContainerView(forceScan = state.hasActiveMedia)?.let {
                    restoreMediaViewTree(it)
                }
                if (!state.preferredLockscreenCollapsed &&
                    state.barState == PillConstants.BAR_STATE_KEYGUARD &&
                    state.containerStackStateName == "NUMBER"
                ) {
                    releaseCollapsedNumStateIfNeeded(
                        reason = "morphSettledKeepStack",
                        allowClickShowList = false,
                        resetOwnScrollIfNeeded = false
                    )
                }
                scheduleRender()
            }
        }

        override fun onRequestUpdateClipping(outerRow: View) {
            refl.invokeExpandableUpdateClipping(outerRow)
        }

        override fun onRestoreMediaViewTree(mediaHeader: View) {
            HyperLogger.safeRun("morph.onRestoreMediaViewTree") {
                restoreMediaViewTree(mediaHeader)
            }
        }

        override fun onMorphStateChanged(active: Boolean, state: PillStackMorphController.MorphState) {
            if (state == PillStackMorphController.MorphState.SETTLING_TO_PILL ||
                state == PillStackMorphController.MorphState.SETTLING_TO_STACK
            ) {
                commitMorphClock(state == PillStackMorphController.MorphState.SETTLING_TO_PILL)
                scheduleMorphSafetyWatchdog()
            } else {
                clockHandoff.clear()
                mainHandler.removeCallbacks(morphSafetyWatchdogRunnable)
            }
            if (!active) {
                resetMorphClockScrubState()
            }
            syncCustomizeButton()
        }

        override fun onMorphProgressChanged(progress: Float) {
            HyperLogger.safeRun("morph.onMorphProgressChanged") {
                handleMorphClockScrubProgress(progress)
            }
        }

        override fun isMorphableStackChild(view: View): Boolean {
            if (!view.isAttachedToWindow || view.visibility == View.GONE) return false
            if (refl.isExpandableRow(view)) {
                return !refl.isRowRemoved(view)
            }
            return isMediaHeaderView(view) ||
                (refl.idMiMediaControls != 0 && view.id == refl.idMiMediaControls)
        }

        override fun isMediaHeaderView(view: View): Boolean {
            return refl.miuiMediaHeaderClass?.isInstance(view) == true ||
                view === miMediaContainerRef?.get()
        }
    }
    private val morphController = PillStackMorphController(morphListener)

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            HyperLogger.safeRun("DisplayListener.onDisplayChanged") {
                val now = SystemClock.uptimeMillis()
                val prevState = state.displayState
                val prevOff = state.isDisplayOff
                val nextState = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.state
                    ?: pillViewRef?.get()?.display?.state
                    ?: Display.STATE_UNKNOWN
                state.displayState = nextState
                val nextOff = (nextState == Display.STATE_OFF)
                state.isDisplayOff = nextOff
                when (nextState) {
                    Display.STATE_ON -> Unit
                    Display.STATE_DOZE -> collapseImmersiveForSleep()
                    else -> dismissImmersiveImmediately()
                }
                if (!nextOff) {
                    state.wakeDisplayGraceUntilMs = 0L
                    mainHandler.removeCallbacks(delayedWakeDisplayGraceExpiry)
                }
                if (!prevOff && nextOff) {
                    abortMorphTransition(
                        restoreCardTransforms = !state.preferredLockscreenCollapsed,
                        reason = "displayOff"
                    )
                    syncLockscreenCardsSuppression(now, forceMediaScan = state.hasActiveMedia)
                    val inWakeDisplayGrace = state.isDeviceInteractive && now < state.wakeDisplayGraceUntilMs
                    if (!inWakeDisplayGrace) {
                        state.wakeDisplayGraceUntilMs = 0L
                        mainHandler.removeCallbacks(delayedWakeDisplayGraceExpiry)
                        pillViewRef?.get()?.hideImmediately()
                    }
                    deferFocusScanAfterScreenTransition(PillConstants.SCREEN_TRANSITION_SCAN_DEFER_MS)
                    scheduleRender()
                } else if (prevState != nextState) {
                    if (nextState == Display.STATE_OFF ||
                        nextState == Display.STATE_DOZE ||
                        nextState == Display.STATE_DOZE_SUSPEND ||
                        prevOff
                    ) {
                        deferFocusScanAfterScreenTransition(PillConstants.SCREEN_TRANSITION_SCAN_DEFER_MS)
                    }
                    scheduleRender()
                }
                lastPowerDisplayPollAtMs = now
            }
        }
    }

    private var mediaTracker: MediaSessionTracker? = null
    private var hookedStateListenerClass: Class<*>? = null
    private var hookedNotificationCallbackClass: Class<*>? = null
    private var nsslDispatchHookInstalled = false
    private var nsslTouchHooksInstalled = false
    private var numStateLayoutListener: View.OnLayoutChangeListener? = null
    private var observedNumStateView: WeakReference<View>? = null

    private val installedHooks = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
    private var isBlockingNativeNumStateTouch = false
    private var isBlockingNsslTouchSession = false
    private var isForwardingTouch = false
    private var isMiMediaSuppressed = false
    private var pendingExpandFallbackRunnable: Runnable? = null

    // Generalized SHOW_STACK interactive swipe-down-to-collapse scrub state on NSSL
    private var isTrackingStackCollapseSwipe = false
    private var isHoldingStackTouchFromPanel = false
    private var isScrubbingStackCollapse = false
    private var isConsumingStackCollapseTouch = false
    private var stackCollapseDisqualified = false
    private var stackSwipeStartedOnSeekBar = false
    private var stackSwipeDownRawX = 0f
    private var stackSwipeDownRawY = 0f
    private var stackScrubStartRawY = 0f
    private var stackSwipeDownMaxScrollY = 0f
    private var stackCollapseVelocityTracker: VelocityTracker? = null

    // Active NSSL upward scroll-direction tracking (prevents self-latching clock floor release)
    @Volatile private var isNsslTouchActive = false
    @Volatile private var activeScrollDirectionUp = false
    private var nsslTouchDownRawX = 0f
    private var nsslTouchDownRawY = 0f
    private var nsslTouchInSeekBar = false
    private var lastCollapseAttemptWasInShade = false

    @Volatile private var pendingAutoPromoteSheen = false
    private val collapseCardMemory = CollapseCardMemory()

    private var wakeForcedAwakeUntilMs: Long = 0L
    private var bouncerDismissGraceUntilMs: Long = 0L
    private var ccDismissGraceUntilMs: Long = 0L
    private var relockGraceUntilMs: Long = 0L
    @Volatile private var lastNsslUserTouchMs: Long = 0L
    private var lastBouncerStackRestoreMs: Long = 0L
    private var wasCcVisibleLastRender = false

    // Event coalescing flags (collapse multi-hook bursts in one frame into 1 renderNow)
    private var isRenderPending = false
    private var isFocusScanPending = false
    private var screenTransitionScanDeferUntilMs: Long = 0L
    private var ccDelegateHooksInstalled = false
    private var ccDelegateInitialSynced = false
    private var wakeLifecycleHooksInstalled = false
    private var unlockedShadeReleasedClean = false
    private var lastPowerDisplayPollAtMs: Long = 0L
    private var pendingMissingNotifRescan = false

    // Cached render inputs & clamp inputs to eliminate redundant pill.render() and getLocationOnScreen()
    private data class LastRenderInputs(
        val shouldShow: Boolean,
        val cards: List<PillCard>,
        val activeIndex: Int,
        val carouselFromRight: Boolean,
        val isWallpaperLight: Boolean,
        val liveAlpha: Float,
        val inAod: Boolean,
        val hideImmediately: Boolean,
        val suspendBlurAndFx: Boolean
    )

    private var lastRenderInputs: LastRenderInputs? = null
    private var clampLayoutDirty = true
    private var lastClampDragTranY = Float.NaN
    private var lastClampGestureDragY = Float.NaN
    private var screenMetrics: DeviceScreenMetrics? = null
    private var metricsWidthPixels = 0
    private var metricsHeightPixels = 0
    private var placement: PillPlacementResult = PillPlacementResolver.DEFAULT
    private val displayConfigurationRunnable = Runnable {
        HyperLogger.safeRun("displayConfigurationChanged") { handleDisplayConfigurationChanged() }
    }

    // Diagnostic transition trackers (log only when state flips)
    private var lastLoggedShouldShow: Boolean? = null
    private var lastLoggedLiveAlphaVisible: Boolean? = null
    private var lastLoggedCcVisible: Boolean? = null
    private var lastLoggedSuppressMedia: Boolean? = null
    private var lastLoggedSuppressFocus: Boolean? = null
    private var lastLoggedSuppressNormal: Boolean? = null
    private var lastLoggedFocusCount: Int = -1
    private var lastLoggedPrefCollapsed: Boolean? = null
    private var lastLoggedInAod: Boolean? = null
    private var lastLoggedClockStretch: Boolean? = null
    private var lastLoggedClockDepth: Boolean? = null
    private var lastLoggedBarState: Int? = null

    private var lastWakeCollapseAttemptMs: Long = 0L
    private var wakeCollapseAttemptsForWake: Int = 0
    private var lastSleepEventHandledAtMs: Long = 0L
    private var lastWakeSyncAtMs: Long = 0L
    private var lastWakeSignalClearedDoze: Boolean = false
    private var hasDoneFocusScanForCurrentWake: Boolean = false
    private var wakeVerifyScheduledForCurrentWake: Boolean = false
    private var unboundChronoRetryCount: Int = 0
    private var hasDeferredHomeFocusScan: Boolean = false
    @Volatile private var promotedNonFocusCount: Int = 0

    private val coalescedRenderRunnable = Runnable {
        isRenderPending = false
        val doFocusScan = isFocusScanPending
        isFocusScanPending = false
        if (doFocusScan) {
            if (shouldSkipHomeFocusScan()) {
                hasDeferredHomeFocusScan = true
            } else {
                val now = SystemClock.uptimeMillis()
                if (now >= screenTransitionScanDeferUntilMs) {
                    scanFocusNotificationsNow()
                } else {
                    val remain = (screenTransitionScanDeferUntilMs - now).coerceAtLeast(16L)
                    mainHandler.removeCallbacks(deferredScreenTransitionScanRunnable)
                    mainHandler.postDelayed(deferredScreenTransitionScanRunnable, remain)
                }
            }
        }
        renderNow()
    }

    private val deferredScreenTransitionScanRunnable = Runnable {
        HyperLogger.safeRun("deferredScreenTransitionScan") {
            scheduleFocusScanAndRender()
        }
    }

    private val delayedWakeCollapseCheck = Runnable {
        HyperLogger.safeRun("delayedWakeCollapseCheck") {
            renderNow()
        }
    }
    private val delayedChronoRescan = Runnable {
        HyperLogger.safeRun("delayedChronoRescan") {
            scheduleFocusScanAndRender()
        }
    }

    private val postWakeExpiryRunnable = Runnable {
        HyperLogger.safeRun("postWakeExpiry") {
            renderNow()
        }
    }
    private val expandLatchExpiryRunnable = Runnable {
        HyperLogger.safeRun("expandLatchExpiry") {
            renderNow()
        }
    }
    private val delayedMediaScan1 = Runnable {
        HyperLogger.safeRun("delayedMediaScan1") {
            syncLockscreenCardsSuppression(SystemClock.uptimeMillis(), forceMediaScan = true)
        }
    }
    private val delayedMediaScan2 = Runnable {
        HyperLogger.safeRun("delayedMediaScan2") {
            syncLockscreenCardsSuppression(SystemClock.uptimeMillis(), forceMediaScan = true)
        }
    }
    private val delayedFocusScan1 = Runnable {
        HyperLogger.safeRun("delayedFocusScan1") {
            scheduleFocusScanAndRender()
        }
    }
    private val delayedFocusScan2 = Runnable {
        HyperLogger.safeRun("delayedFocusScan2") {
            scheduleFocusScanAndRender()
        }
    }
    private val delayedBouncerRender1 = Runnable {
        HyperLogger.safeRun("delayedBouncerRender1") {
            refreshLiveAlphaState()
            reconcileStateForBouncer("delayedBouncerRender1", state.isBouncerShowing)
            scheduleRender()
        }
    }
    private val delayedBouncerRender2 = Runnable {
        HyperLogger.safeRun("delayedBouncerRender2") {
            refreshLiveAlphaState()
            reconcileStateForBouncer("delayedBouncerRender2", state.isBouncerShowing)
            scheduleRender()
        }
    }
    private val delayedNotifEventRescan = Runnable {
        HyperLogger.safeRun("delayedNotifEventRescan") {
            scheduleFocusScanAndRender()
        }
    }
    private val delayedWakeDisplayGraceExpiry = Runnable {
        HyperLogger.safeRun("delayedWakeDisplayGraceExpiry") {
            renderNow()
        }
    }
    private val delayedWakeVerify1 = Runnable {
        performPostWakeVerification("+80ms")
    }
    private val delayedWakeVerify2 = Runnable {
        performPostWakeVerification("+250ms")
    }
    private val delayedAodHandoffCheck = Runnable {
        HyperLogger.safeRun("delayedAodHandoffCheck") {
            renderNow()
        }
    }
    private val delayedOrphanSafetyNetCheck = Runnable {
        HyperLogger.safeRun("delayedOrphanSafetyNetCheck") {
            renderNow()
        }
    }
    private val debouncedClockDispatchRunnable = Runnable {
        isClockDispatchPending = false
        val targetY = pendingClockTargetY
        val targetHasNotif = pendingClockHasNotif
        val stateOnlyY = pendingInteractorStateOnlyY
        pendingClockTargetY = Float.NaN
        pendingClockHasNotif = null
        pendingInteractorStateOnlyY = Float.NaN

        if (state.coreHooksFailed) return@Runnable
        HyperLogger.safeRun("debouncedClockDispatch") {
            val panelCtrl = panelControllerRef?.get()
            var clockContainer = clockContainerRef?.get()
            if (clockContainer == null && panelCtrl != null) {
                clockContainer = refl.getPanelClockContainer(panelCtrl)
                if (clockContainer != null) clockContainerRef = WeakReference(clockContainer)
            }
            var interactor = clockInteractorRef?.get()
            if (interactor == null) {
                interactor = refl.getPanelClockInteractor(panelCtrl, clockContainer)
                if (interactor != null) clockInteractorRef = WeakReference(interactor)
            }
            if (clockContainer == null && interactor != null) {
                clockContainer = refl.getClockContainerFromInteractor(interactor)
                if (clockContainer != null) clockContainerRef = WeakReference(clockContainer)
            }

            if (shouldStretchClockEffective()) {
                ensureCardsSuppressedBeforeClockStretch()
            }
            isDispatchingClockStretch = true
            try {
                val skipStaleFloorClamp = !shouldStretchClockEffective() &&
                    isUserScrollingOrScrolledAboveClockFloor(
                        interactor = interactor,
                        clockContainer = clockContainer
                    )
                if (!skipStaleFloorClamp) {
                    if (!targetY.isNaN()) {
                        refl.dispatchClockNotifY(interactor, clockContainer, targetY)
                    } else if (!stateOnlyY.isNaN() && interactor != null) {
                        val currentStateY = refl.getInteractorCurrentStateNotifY(interactor)
                        if (currentStateY == null || abs(currentStateY - stateOnlyY) > 0.5f) {
                            refl.setInteractorNotifYState(interactor, stateOnlyY)
                        }
                    }
                }
                if (targetHasNotif != null) {
                    refl.dispatchClockHasNotification(panelCtrl, clockContainer, targetHasNotif)
                }
            } finally {
                isDispatchingClockStretch = false
            }
        }
    }

    // Reusable buffers to avoid allocations
    private val numStateScreenLoc = IntArray(2)
    private val pillScreenLoc = IntArray(2)
    private val tempScreenLoc = IntArray(2)
    private val emptyClipRect = Rect(0, 0, 0, 0)
    private val tempTouchRect = Rect()

    private val pillCallbacks = object : HyperPillView.Callbacks {
        override fun onMediaArtworkTap() {
            HyperLogger.safeRun("openImmersive") { openImmersive() }
        }

        override fun onPlayPauseClicked() {
            HyperLogger.safeRun("onPlayPauseClicked") {
                val handled = mediaTracker?.togglePlayPause() ?: false
                if (!handled) {
                    HyperLogger.w("Play/Pause toggle had no active MediaController")
                }
            }
        }

        override fun onFocusActionClicked(item: PillCard.FocusItem) {
            HyperLogger.safeRun("onFocusActionClicked") {
                val action = item.primaryAction ?: return@safeRun
                var executed = action.actionIntent?.let { sendPendingIntentSafely(it) } == true
                if (!executed) {
                    val cachedView = action.targetViewRef?.get()
                    if (cachedView != null && cachedView.isAttachedToWindow && cachedView.isEnabled) {
                        executed = runCatching { cachedView.performClick() }.getOrDefault(false)
                    }
                }
                if (!executed) {
                    val matchingRow = trackedFocusRowRefs.firstNotNullOfOrNull { ref ->
                        val row = ref.get() ?: return@firstNotNullOfOrNull null
                        val sbn = refl.getSbnFromRow(row) ?: return@firstNotNullOfOrNull null
                        if (sbn.key == item.key) row else null
                    }
                    if (matchingRow != null) {
                        val refreshed = focusExtractor.findActionViewInRow(matchingRow, action.isFlashlightAction)
                        val refreshedView = refreshed?.targetViewRef?.get()
                        if (refreshedView != null && refreshedView.isAttachedToWindow && refreshedView.isEnabled) {
                            executed = runCatching { refreshedView.performClick() }.getOrDefault(false)
                        }
                    }
                }
                if (!executed) {
                    HyperLogger.w("Focus action '${action.title}' failed to fire for ${item.packageName}")
                }
                mainHandler.removeCallbacks(delayedFocusScan1)
                mainHandler.removeCallbacks(delayedFocusScan2)
                mainHandler.postDelayed(delayedFocusScan1, 120L)
                mainHandler.postDelayed(delayedFocusScan2, 400L)
            }
        }

        override fun onCardBodyTapped(card: PillCard) {
            HyperLogger.safeRun("onCardBodyTapped") {
                handleExpandInteraction(card, isTap = true, initialVelocityY = 0f)
            }
        }

        override fun onSwipeUpExpand(card: PillCard) {
            HyperLogger.safeRun("onSwipeUpExpand") {
                handleExpandInteraction(card, isTap = false, initialVelocityY = -1200f)
            }
        }

        override fun onPillPullUpMove(dyPx: Float) {
            HyperLogger.safeRun("onPillPullUpMove") {
                handlePillPullUpMove(dyPx)
            }
        }

        override fun onPillPullUpRelease(
            dyPx: Float,
            vyPxPerSec: Float,
            commitExpand: Boolean,
            card: PillCard?
        ) {
            HyperLogger.safeRun("onPillPullUpRelease") {
                handlePillPullUpRelease(dyPx, vyPxPerSec, commitExpand, card)
            }
        }

        override fun onSwipeCycleCard(forward: Boolean) {
            HyperLogger.safeRun("onSwipeCycleCard") {
                state.stepCarousel(forward)
                collapseCardMemory.remember(state)
                renderNow()
            }
        }

        override fun onElasticDragChanged() {
            syncPositionAndClamp()
        }

        override fun onLayoutReadyForClamp() {
            clampLayoutDirty = true
            syncPositionAndClamp()
        }

        override fun onDisplayConfigurationChanged() {
            // Posted: this arrives while the parent iterates over its children.
            mainHandler.removeCallbacks(displayConfigurationRunnable)
            mainHandler.post(displayConfigurationRunnable)
        }

        override fun computeFastLiveAlpha(): Float {
            // Zero reflection, zero view traversal, zero getLocationOnScreen()
            val numView = numStateViewRef?.get()
            val panelTransAlpha = numView?.transitionAlpha ?: state.panelTransitionAlpha
            val kgRoot = keyguardRootRef?.get()
            val kgAlpha = if (kgRoot != null) kgRoot.alpha * kgRoot.transitionAlpha else state.keyguardRootAlpha
            val hideFactor = if (state.isInFullAod && state.hideAmount < PillConstants.AOD_HIDE_THRESHOLD) {
                1.0f
            } else {
                1.0f - state.hideAmount
            }
            val dozeFactor = if (state.isInFullAod && state.dozeAmount < PillConstants.AOD_HIDE_THRESHOLD) {
                1.0f
            } else {
                1.0f - state.dozeAmount
            }
            return minOf(
                state.rawExternalAlpha,
                panelTransAlpha,
                kgAlpha,
                hideFactor,
                dozeFactor
            ).coerceIn(0f, 1f)
        }

        override fun onRequestCoalescedRender() {
            scheduleRender()
        }

        override fun hasShouldShowMismatch(viewShowing: Boolean, fastLiveAlpha: Float): Boolean {
            if (morphController.isActive) return false
            return state.shouldShowPillWithLiveAlpha(fastLiveAlpha) != viewShowing
        }

        override fun isPreDrawAlphaWatchNeeded(viewVisible: Boolean, inDirectAlphaLock: Boolean): Boolean {
            if (viewVisible || inDirectAlphaLock) return true
            if (state.coreHooksFailed ||
                state.barState != PillConstants.BAR_STATE_KEYGUARD ||
                !state.preferredLockscreenCollapsed ||
                state.goingToFullShade ||
                state.isControlCenterVisible ||
                state.isBouncerShowing
            ) {
                return false
            }
            return state.hasAnyLockscreenContent
        }
    }

    fun installAllHooks() {
        applyLiveConfig(xposedPrefs.loadInitialConfig(), triggerRender = false)
        var coreSuccess = true

        coreSuccess = installSectionHooks() && coreSuccess
        coreSuccess = installViewBinderHooks() && coreSuccess
        coreSuccess = installNumStateViewHooks() && coreSuccess

        if (!coreSuccess) {
            activateFallbackMode("One or more core NotificationNumState hooks failed")
            return
        }

        // Event-driven enhancement hooks (graceful degradation if any class/method differs)
        installTouchHandlerHooks()
        installNsslControllerHooks()
        installContainerViewModelHooks()
        installControlCenterHooks()
        installClockStretchHooks()
        installBouncerAndWakeHooks()
        installMediaSuppressionHooks()
        installFocusNotificationHooks()
        installOptionalMediaControlPanelHooks()
        installCustomizeButtonHook()

        HyperLogger.i("All HyperPill v${BuildConfig.VERSION_NAME} (versionCode ${BuildConfig.VERSION_CODE}) event-driven hooks installed successfully")
    }

    private fun ensureConfigReceiverRegistered(context: Context) {
        val appCtx = context.applicationContext ?: context
        if (configReceiverRegistered && configReceiverContext === appCtx) return
        if (configReceiverRegistered) {
            unregisterConfigReceiver()
        }
        val filter = IntentFilter(HyperPillPrefs.ACTION_CONFIG_CHANGED)
        runCatching {
            appCtx.registerReceiver(configBroadcastReceiver, filter, Context.RECEIVER_EXPORTED)
            appCtx.registerReceiver(
                minuteTickReceiver,
                IntentFilter(Intent.ACTION_TIME_TICK),
                Context.RECEIVER_NOT_EXPORTED
            )
            configReceiverContext = appCtx
            configReceiverRegistered = true
            HyperLogger.i("Registered hot-reload config BroadcastReceiver")
        }.onFailure {
            configReceiverContext = null
            configReceiverRegistered = false
            HyperLogger.w("Failed registering config BroadcastReceiver", it)
        }
    }

    private fun unregisterConfigReceiver() {
        if (!configReceiverRegistered) return
        runCatching {
            configReceiverContext?.unregisterReceiver(configBroadcastReceiver)
            configReceiverContext?.unregisterReceiver(minuteTickReceiver)
        }
        configReceiverContext = null
        configReceiverRegistered = false
        HyperLogger.i("Unregistered hot-reload config BroadcastReceiver")
    }

    private fun applyLiveConfig(config: HyperPillConfig, triggerRender: Boolean = true) {
        val safe = config.sanitized()
        if (!safe.immersiveMediaEnabled || safe.pillMaxWidthDp != activeConfig.pillMaxWidthDp ||
            safe.pillHeightDp != activeConfig.pillHeightDp || safe.verticalLiftPx != activeConfig.verticalLiftPx
        ) dismissImmersiveImmediately()
        activeConfig = safe
        state.showOnFullAod = safe.showOnFullAod
        state.clockDepthAlphaPercent = safe.clockDepthAlphaPercent
        state.alwaysCollapseOnLock = safe.alwaysCollapseOnLock

        (pillViewRef?.get() ?: keyguardRootRef?.get())?.let { refreshPlacement(it.context, it) }
        pillViewRef?.get()?.applyConfig(safe)
        immersiveRef?.get()?.applyConfig(safe)
        val spot = if (screenMetrics == null) "pending" else "${placement.resolvedMode.prefValue}@${placement.targetBottomPx}"

        HyperLogger.i(
            "config applied: h=${safe.pillHeightDp} w=${safe.pillMaxWidthDp} lift=${safe.verticalLiftPx} place=$spot " +
                "glass=${safe.liquidGlassEnabled} hyperGlass=${safe.useHyperGlass} sheen=${safe.edgeSheenEnabled} eq=${safe.miniEqualizerEnabled} " +
                "tint=${safe.ambientTintEnabled}/${safe.ambientTintStrengthPercent} " +
                "blur=${safe.backgroundBlurRadiusPx} depth=${safe.clockDepthAlphaPercent} " +
                "aod=${safe.showOnFullAod}/${safe.aodAlphaPercent} collapse=${safe.alwaysCollapseOnLock}"
        )

        if (triggerRender) {
            val now = SystemClock.uptimeMillis()
            lastRenderInputs = null
            clampLayoutDirty = true
            if (pillViewRef?.get()?.visibility == View.VISIBLE) {
                syncPositionAndClamp()
            }
            syncClockStretchState(now)
            syncClockDepthState(now)
            scheduleRender()
        }
    }

    private fun activateFallbackMode(reason: String) {
        dismissImmersiveImmediately()
        state.coreHooksFailed = true
        state.syntheticLowPriorityCollapseActive = false
        state.syntheticSwipeCollapseActive = false
        HyperLogger.e("Entering fallback mode (native views restored): $reason")
        mainHandler.post {
            HyperLogger.safeRun("activateFallbackMode") {
                cancelPendingRunnables()
                abortMorphTransition(restoreCardTransforms = true, reason = "activateFallbackMode")
                resetClockDepthImmediately()
                restoreMiMediaCard()
                restoreAllFocusRows()
                restoreAllNormalRows()
                numStateViewRef?.get()?.clipBounds = null
                customizeButton.detach()
                pillViewRef?.get()?.hideImmediately()
                pillViewRef?.get()?.visibility = View.GONE
            }
        }
    }

    // -------------------------------------------------------------------------
    // 1. NotificationNumStateSection (classes.dex) — Core hooks #1..#4
    // -------------------------------------------------------------------------
    private fun installSectionHooks(): Boolean {
        val sectionClass = refl.sectionClass ?: return false
        val constraintLayoutClass = refl.constraintLayoutClass ?: return false
        val constraintSetClass = refl.constraintSetClass ?: return false

        val addViewsOk = hookMethodSafe(
            sectionClass,
            "addViews",
            arrayOf(constraintLayoutClass),
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("Section.addViews.after") {
                        val root = param.args[0] as? ViewGroup ?: return@safeRun
                        val context = refl.getSectionContext(param.thisObject) ?: root.context
                        refl.ensureResourceIds(context)
                        ensureMediaTrackerStarted(context)
                        ensurePillAttached(root, context)
                        scheduleFocusScanAndRender()
                    }
                }
            }
        )

        val applyConstraintsOk = hookMethodSafe(
            sectionClass,
            "applyConstraints",
            arrayOf(constraintSetClass),
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("Section.applyConstraints.after") {
                        val pill = pillViewRef?.get() ?: return@safeRun
                        val keyguardRoot = keyguardRootRef?.get() ?: return@safeRun
                        if (pill.parent === keyguardRoot) {
                            val constraintSet = param.args[0] ?: return@safeRun
                            refl.applyPillConstraints(constraintSet, pill.id)
                        }
                    }
                }
            }
        )

        val bindDataOk = hookMethodSafe(
            sectionClass,
            "bindData",
            arrayOf(constraintLayoutClass),
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("Section.bindData.after") {
                        val root = param.args[0] as? ViewGroup ?: return@safeRun
                        keyguardRootRef = WeakReference(root)
                        refl.ensureResourceIds(root.context)
                        if (!configReceiverRegistered) {
                            applyLiveConfig(xposedPrefs.loadInitialConfig(), triggerRender = false)
                        }
                        ensureConfigReceiverRegistered(root.context)
                        val pill = pillViewRef?.get()
                        val windowParent = root.parent as? ViewGroup
                        val sharedNotif = windowParent?.let { findSharedNotifContainer(it) }
                        val controlCenter = windowParent?.let { findControlCenterContainer(it) }
                        val canMigrateUp = windowParent is FrameLayout &&
                            sharedNotif != null &&
                            sharedNotif.parent === windowParent

                        if (pill == null || (pill.parent === root && canMigrateUp)) {
                            ensurePillAttached(root, root.context)
                        } else if (pill.parent === root) {
                            applyPillZOrder(pill, null, null, attachedToWindowParent = false)
                            pill.bringToFront()
                        } else if (windowParent != null && pill.parent === windowParent) {
                            if (windowRootRef?.get() !== windowParent) detachImmersive()
                            windowRootRef = WeakReference(windowParent)
                            if (sharedNotif != null) sharedNotifContainerRef = WeakReference(sharedNotif)
                            if (controlCenter != null) controlCenterContainerRef = WeakReference(controlCenter)
                            ensurePillOrderBeforeControlCenter(windowParent, pill, root, sharedNotif, controlCenter)
                            applyPillZOrder(pill, sharedNotif, controlCenter, attachedToWindowParent = true)
                        }
                        findNumStateViewIn(root)?.let { bindNumStateViewRef(it) }
                        scheduleFocusScanAndRender()
                    }
                }
            }
        )

        val removeViewsOk = hookMethodSafe(
            sectionClass,
            "removeViews",
            arrayOf(constraintLayoutClass),
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("Section.removeViews.before") {
                        detachPill(param.args[0] as? ViewGroup)
                    }
                }
            }
        )

        return addViewsOk && applyConstraintsOk && bindDataOk && removeViewsOk
    }

    // -------------------------------------------------------------------------
    // 2. NotificationNumStateViewBinder (classes3.dex) — Core hooks #5..#6
    // -------------------------------------------------------------------------
    private fun installViewBinderHooks(): Boolean {
        val binderClass = refl.binderClass ?: return false
        val numStateViewClass = refl.numStateViewClass ?: return false
        val viewModelClass = refl.numStateVmClass ?: return false
        val constraintLayoutClass = refl.constraintLayoutClass ?: return false
        val sectionClass = refl.sectionClass ?: return false
        val touchHandlerClass = refl.touchHandlerClass ?: return false
        val animatorClass = refl.animatorClass ?: return false
        val panelControllerClass = refl.panelControllerClass ?: return false

        val bindOk = hookMethodSafe(
            binderClass,
            "bind",
            arrayOf(
                numStateViewClass,
                viewModelClass,
                constraintLayoutClass,
                sectionClass,
                touchHandlerClass,
                animatorClass,
                panelControllerClass,
                Context::class.java
            ),
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("ViewBinder.bind.after") {
                        val numView = param.args[0] as? View
                        val vm = param.args[1]
                        val root = param.args[2] as? ViewGroup
                        val touchHandler = param.args[4]
                        val panelCtrl = param.args.getOrNull(6)
                        val context = param.args[7] as? Context ?: numView?.context

                        if (numView != null) bindNumStateViewRef(numView)
                        if (vm != null) viewModelRef = WeakReference(vm)
                        if (touchHandler != null) touchHandlerRef = WeakReference(touchHandler)
                        if (panelCtrl != null && refl.panelControllerClass?.isInstance(panelCtrl) == true) {
                            panelControllerRef = WeakReference(panelCtrl)
                            refl.getPanelClockContainer(panelCtrl)?.let {
                                clockContainerRef = WeakReference(it)
                            }
                            refl.getPanelClockInteractor(panelCtrl, clockContainerRef?.get())?.let {
                                clockInteractorRef = WeakReference(it)
                            }
                        }
                        if (context != null) {
                            refl.ensureResourceIds(context)
                            if (!configReceiverRegistered) {
                                applyLiveConfig(xposedPrefs.loadInitialConfig(), triggerRender = false)
                            }
                            ensureConfigReceiverRegistered(context)
                            ensureMediaTrackerStarted(context)
                        }
                        if (root != null && context != null) {
                            ensurePillAttached(root, context)
                        }
                        readInitialViewModelState()
                        scheduleFocusScanAndRender()
                    }
                }
            }
        )

        hookMethodSafe(
            binderClass,
            "access\$updateBound",
            arrayOf(numStateViewClass, viewModelClass),
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("ViewBinder.access\$updateBound.after") {
                        val numView = param.args[0] as? View ?: return@safeRun
                        bindNumStateViewRef(numView)
                        readInitialViewModelState()
                        clampLayoutDirty = true
                        if (pillViewRef?.get()?.visibility == View.VISIBLE) {
                            syncPositionAndClamp()
                        }
                        scheduleRender()
                    }
                }
            }
        )

        return bindOk
    }

    // -------------------------------------------------------------------------
    // 3. NotificationNumStateView (classes3.dex) — Core hooks #7..#14
    // -------------------------------------------------------------------------
    private fun installNumStateViewHooks(): Boolean {
        val viewClass = refl.numStateViewClass ?: return false

        val extTranOk = hookMethodSafe(
            viewClass,
            "setExtTranY",
            arrayOf(Float::class.javaPrimitiveType!!),
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("NumStateView.setExtTranY.after") {
                        val view = param.thisObject as? View ?: return@safeRun
                        bindNumStateViewRef(view)
                        state.extTranY = param.args[0] as Float
                        if (pillViewRef?.get()?.visibility == View.VISIBLE) {
                            syncPositionAndClamp()
                        }
                    }
                }
            }
        )

        val dragTranOk = hookMethodSafe(
            viewClass,
            "setDragTranY",
            arrayOf(Float::class.javaPrimitiveType!!),
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("NumStateView.setDragTranY.after") {
                        val view = param.thisObject as? View ?: return@safeRun
                        bindNumStateViewRef(view)
                        state.dragTranY = param.args[0] as Float
                        if (pillViewRef?.get()?.visibility == View.VISIBLE) {
                            syncPositionAndClamp()
                        }
                    }
                }
            }
        )

        // READ ONLY in afterHookedMethod; NEVER call setAlpha(0f) inside hook!
        val setAlphaOk = hookMethodSafe(
            viewClass,
            "setAlpha",
            arrayOf(Float::class.javaPrimitiveType!!),
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("NumStateView.setAlpha.after") {
                        val view = param.thisObject as? View ?: return@safeRun
                        bindNumStateViewRef(view)
                        state.rawExternalAlpha = refl.getNumExternalAlpha(view, state.rawExternalAlpha)
                        if (Looper.myLooper() == Looper.getMainLooper()) {
                            state.panelTransitionAlpha = view.transitionAlpha
                            pillViewRef?.get()?.syncLiveAlpha(pillCallbacks.computeFastLiveAlpha())
                        }
                        applyNativeViewSuppression(view)
                        scheduleRender()
                    }
                }
            }
        )

        // READ ONLY; NEVER used to hide Media or Focus cards when notificationCount == 0
        val setNumStateAlphaOk = hookMethodSafe(
            viewClass,
            "setNumStateAlpha",
            arrayOf(Float::class.javaPrimitiveType!!),
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("NumStateView.setNumStateAlpha.after") {
                        val view = param.thisObject as? View ?: return@safeRun
                        bindNumStateViewRef(view)
                        state.rawNumStateAlpha = refl.getNumStateAlpha(view, state.rawNumStateAlpha)
                        applyNativeViewSuppression(view)
                    }
                }
            }
        )

        val updateCountOk = hookMethodSafe(
            viewClass,
            "updateNotificationCountView",
            emptyArray(),
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("NumStateView.updateNotificationCountView.after") {
                        val view = param.thisObject as? View ?: return@safeRun
                        bindNumStateViewRef(view)
                        syncNotificationStateFromView(view)
                        scheduleFocusScanAndRender()
                    }
                }
            }
        )

        hookMethodSafe(
            viewClass,
            "updateZenViewText",
            emptyArray(),
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("NumStateView.updateZenViewText.after") {
                        val view = param.thisObject as? View ?: return@safeRun
                        state.isZenModeEnabled = refl.isNumZenEnabled(view, false)
                        scheduleRender()
                    }
                }
            }
        )

        hookMethodSafe(
            viewClass,
            "setColorLight",
            arrayOf(Boolean::class.javaPrimitiveType!!),
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("NumStateView.setColorLight.after") {
                        state.isColorLight = param.args[0] as Boolean
                        scheduleRender()
                    }
                }
            }
        )

        hookMethodSafe(
            viewClass,
            "onDetachedFromWindow",
            emptyArray(),
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("NumStateView.onDetachedFromWindow.after") {
                        val view = param.thisObject as? View ?: return@safeRun
                        if (numStateViewRef?.get() === view) {
                            pillViewRef?.get()?.cancelAnimations()
                        }
                    }
                }
            }
        )

        return extTranOk && dragTranOk && setAlphaOk && setNumStateAlphaOk && updateCountOk
    }

    // -------------------------------------------------------------------------
    // 4. NotificationNumStateAreaTouchHandler (classes3.dex)
    // -------------------------------------------------------------------------
    private fun installTouchHandlerHooks() {
        val touchClass = refl.touchHandlerClass ?: return

        hookMethodSafe(
            touchClass,
            "initOnDown",
            arrayOf(MotionEvent::class.java),
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("TouchHandler.initOnDown.before") {
                        touchHandlerRef = WeakReference(param.thisObject)
                        if (isForwardingTouch || state.coreHooksFailed) return@safeRun
                        val event = param.args[0] as? MotionEvent ?: return@safeRun
                        if (shouldBlockNativeNumStateTouch(event)) {
                            refl.resetTouchHandlerState(param.thisObject)
                            param.result = null
                        }
                    }
                }
            }
        )

        hookMethodSafe(
            touchClass,
            "onInterceptTouchEvent",
            arrayOf(MotionEvent::class.java),
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("TouchHandler.onInterceptTouchEvent.before") {
                        touchHandlerRef = WeakReference(param.thisObject)
                        if (isForwardingTouch || state.coreHooksFailed) return@safeRun
                        val event = param.args[0] as? MotionEvent ?: return@safeRun
                        if (shouldBlockNativeNumStateTouch(event)) {
                            refl.resetTouchHandlerState(param.thisObject)
                            param.result = null
                        }
                    }
                }
            }
        )

        hookMethodSafe(
            touchClass,
            "onTouchEvent",
            arrayOf(MotionEvent::class.java),
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("TouchHandler.onTouchEvent.before") {
                        touchHandlerRef = WeakReference(param.thisObject)
                        if (isForwardingTouch || state.coreHooksFailed) return@safeRun
                        val event = param.args[0] as? MotionEvent ?: return@safeRun
                        if (shouldBlockNativeNumStateTouch(event)) {
                            refl.resetTouchHandlerState(param.thisObject)
                            param.result = null
                        }
                    }
                }
            }
        )
    }

    // -------------------------------------------------------------------------
    // 5. NotificationStackScrollLayoutController & NotificationContainerViewModel
    // -------------------------------------------------------------------------
    private fun installNsslControllerHooks() {
        val controllerClass = refl.nsslControllerClass ?: return

        hookMethodSafe(
            controllerClass,
            "setUpView",
            emptyArray(),
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("NSSLC.setUpView.after") {
                        val controller = param.thisObject
                        nsslControllerRef = WeakReference(controller)
                        syncControllerState(controller)
                        hookStateListenerRuntimeClass(controller)
                        hookNotificationCallbackRuntimeClass(controller)
                        scheduleFocusScanAndRender()
                    }
                }
            }
        )

        hookMethodSafe(
            controllerClass,
            "setHideAmount",
            arrayOf(Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!),
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("NSSLC.setHideAmount.after") {
                        nsslControllerRef = WeakReference(param.thisObject)
                        val prevHide = state.hideAmount
                        val nextHide = param.args[1] as Float
                        state.hideAmount = nextHide
                        syncDozeAmount(param.thisObject)
                        val interactive = powerManager?.isInteractive ?: true
                        if (nextHide <= 0.001f &&
                            interactive &&
                            (prevHide > 0.001f || state.isInFullAod || !state.isDeviceInteractive)
                        ) {
                            handleWakeSignal(
                                reason = "setHideAmount(0)",
                                clearDoze = state.dozeAmount < PillConstants.DOZE_HIDDEN_THRESHOLD,
                                schedulePostWakeChecks = true
                            )
                        } else {
                            scheduleRender()
                        }
                    }
                }
            }
        )

        hookMethodSafe(
            controllerClass,
            "updateNotificationsContainerVisibility",
            arrayOf(Boolean::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!),
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("NSSLC.updateNotificationsContainerVisibility.after") {
                        nsslControllerRef = WeakReference(param.thisObject)
                        syncControllerState(param.thisObject)
                        val visible = param.args[0] as? Boolean ?: false
                        if (visible && state.barState == PillConstants.BAR_STATE_SHADE) {
                            ensureUnlockedShadeReleased("NSSLC.updateNotifVis(true)", allowScrollResetOnStuck = true)
                        }
                        scheduleRender()
                    }
                }
            }
        )

        hookMethodSafe(
            controllerClass,
            "updateAlpha",
            emptyArray(),
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("NSSLC.updateAlpha.after") {
                        nsslControllerRef = WeakReference(param.thisObject)
                        syncMagazineAndBarState(param.thisObject)
                        scheduleRender()
                    }
                }
            }
        )
    }

    private fun installContainerViewModelHooks() {
        val containerVmClass = refl.containerVmClass ?: return

        hookMethodSafe(
            containerVmClass,
            "enterNumState",
            arrayOf(Boolean::class.javaPrimitiveType!!),
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("ContainerVM.enterNumState.after") {
                        notifContainerViewModelRef = WeakReference(param.thisObject)
                        val prevPrefCol = state.preferredLockscreenCollapsed
                        val prevCollapseExhausted = state.collapseRestoreExhausted
                        state.containerStackStateName = "NUMBER"
                        state.syntheticLowPriorityCollapseActive = false
                        state.syntheticSwipeCollapseActive = false
                        state.stuckExpandedSinceMs = 0L
                        state.suddenNumberToStackAtMs = 0L
                        unlockedShadeReleasedClean = false
                        val now = SystemClock.uptimeMillis()
                        if (isUserInitiatedCollapseAllowed(param.thisObject, now)) {
                            state.preferredLockscreenCollapsed = true
                            state.prefCollapsedChangedAtMs = now
                            state.stuckExpandedSinceMs = 0L
                            state.suddenNumberToStackAtMs = 0L
                            if (!prevPrefCol || prevCollapseExhausted) {
                                state.hasRetriedSuddenBounceInCycle = false
                            }
                            state.userExpandingStackUntilMs = 0L
                            state.collapseRestoreExhausted = false
                            mainHandler.removeCallbacks(delayedOrphanSafetyNetCheck)
                        } else if (!isDispatchingContainerState && !morphController.isActive &&
                            !state.preferredLockscreenCollapsed &&
                            !hasRecentNsslUserTouch(now) &&
                            state.barState == PillConstants.BAR_STATE_KEYGUARD &&
                            !state.goingToFullShade &&
                            !state.isControlCenterVisible &&
                            !state.isBouncerShowing &&
                            !state.isInDozeOrAod &&
                            state.isDeviceInteractive &&
                            !state.isGoingToSleep &&
                            (now - lastBouncerStackRestoreMs) >= 120L
                        ) {
                            lastBouncerStackRestoreMs = now
                            releaseCollapsedNumStateIfNeeded(
                                reason = "keepStack.enterNumState",
                                allowClickShowList = true,
                                resetOwnScrollIfNeeded = false
                            )
                        }
                        syncNativeNumberCommit(now)
                        if (state.barState == PillConstants.BAR_STATE_KEYGUARD) {
                            scheduleFocusScanAndRender()
                            if (refl.getContainerNumStateAlpha(param.thisObject)?.let { it > 0.5f } == true) {
                                mainHandler.removeCallbacks(delayedNotifEventRescan)
                                mainHandler.postDelayed(delayedNotifEventRescan, 260L)
                            }
                        } else {
                            scheduleRender()
                        }
                    }
                }
            }
        )

        hookMethodSafe(
            containerVmClass,
            "exitNumState",
            arrayOf(Boolean::class.javaPrimitiveType!!),
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("ContainerVM.exitNumState.before") {
                        val containerVm = param.thisObject ?: return@safeRun
                        notifContainerViewModelRef = WeakReference(containerVm)
                        if (state.coreHooksFailed || isReleasingContainerToStack) return@safeRun
                        val liveBarState = resolveLiveBarState(containerVm)
                        val interactiveNow = powerManager?.isInteractive ?: state.isDeviceInteractive
                        val liveFullAod = if (liveBarState == PillConstants.BAR_STATE_SHADE &&
                            interactiveNow &&
                            !state.isGoingToSleep
                        ) {
                            false
                        } else {
                            refl.getContainerIsShowingFullAod(containerVm) ?: state.isInFullAod
                        }
                        // Layer 1 protection: always allow exitNumState when unlocked Shade / goingToFullShade
                        if ((liveBarState == PillConstants.BAR_STATE_SHADE &&
                                interactiveNow &&
                                !state.isGoingToSleep &&
                                !liveFullAod) ||
                            liveBarState == PillConstants.BAR_STATE_SHADE_LOCKED ||
                            state.goingToFullShade
                        ) {
                            return@safeRun
                        }
                        val now = SystemClock.uptimeMillis()
                        val isUserExpandingFromPill = now < state.userExpandingStackUntilMs
                        val onKeyguardOrSleepOrAod =
                            liveBarState == PillConstants.BAR_STATE_KEYGUARD ||
                                state.isGoingToSleep ||
                                liveFullAod ||
                                !interactiveNow
                        if (state.preferredLockscreenCollapsed &&
                            onKeyguardOrSleepOrAod &&
                            !isUserExpandingFromPill &&
                            !state.isBouncerShowing &&
                            !state.isControlCenterVisible
                        ) {
                            param.result = null
                            HyperLogger.d {
                                "Blocked ContainerVM.exitNumState (prefCol=true, bar=$liveBarState, " +
                                    "sleep=${state.isGoingToSleep}, fullAod=$liveFullAod, interactive=$interactiveNow)"
                            }
                        }
                    }
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("ContainerVM.exitNumState.after") {
                        notifContainerViewModelRef = WeakReference(param.thisObject)
                        refreshContainerAndPowerState()
                        // Never mutate preferredLockscreenCollapsed on exitNumState (CC / Shade / unlock emit it internally).
                        scheduleRender()
                    }
                }
            }
        )

        val keyguardNotifStateClass = refl.keyguardNotifStateClass
        val showNumberEvent = refl.enumEventShowNumber
        val showStackEvent = refl.enumEventShowStack
        if (keyguardNotifStateClass != null && showNumberEvent != null) {
            hookMethodSafe(
                containerVmClass,
                "notifStackStateToEvent",
                arrayOf(keyguardNotifStateClass),
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        HyperLogger.safeRun("ContainerVM.notifStackStateToEvent.after") {
                            val containerVm = param.thisObject ?: return@safeRun
                            notifContainerViewModelRef = WeakReference(containerVm)
                            if (state.coreHooksFailed || isReleasingContainerToStack) return@safeRun
                            val liveBarState = resolveLiveBarState(containerVm)
                            val interactiveNow = powerManager?.isInteractive ?: state.isDeviceInteractive
                            val liveFullAod = if (liveBarState == PillConstants.BAR_STATE_SHADE &&
                                interactiveNow &&
                                !state.isGoingToSleep
                            ) {
                                false
                            } else {
                                refl.getContainerIsShowingFullAod(containerVm) ?: state.isInFullAod
                            }
                            // Layer 1 protection: NEVER return SHOW_NUMBER when unlocked on Home / inside apps or games
                            if (liveBarState == PillConstants.BAR_STATE_SHADE &&
                                interactiveNow &&
                                !state.isGoingToSleep &&
                                !liveFullAod
                            ) {
                                return@safeRun
                            }
                            val now = SystemClock.uptimeMillis()
                            val onLockscreenOrSleepOrAod =
                                (liveBarState == PillConstants.BAR_STATE_KEYGUARD && !state.goingToFullShade) ||
                                    state.isGoingToSleep ||
                                    liveFullAod ||
                                    !interactiveNow
                            if (!onLockscreenOrSleepOrAod) {
                                return@safeRun
                            }
                            if (state.preferredLockscreenCollapsed) {
                                if (now >= state.userExpandingStackUntilMs &&
                                    hasAnyPillContentForCollapse(containerVm) &&
                                    param.result !== showNumberEvent
                                ) {
                                    param.result = showNumberEvent
                                    HyperLogger.d { "Preserved collapsed pill on lockscreen/AOD/sleep (notifStackStateToEvent -> SHOW_NUMBER)" }
                                }
                            } else if (param.result === showNumberEvent && showStackEvent != null) {
                                param.result = showStackEvent
                                HyperLogger.d { "Preserved expanded stack on lockscreen/AOD/sleep (notifStackStateToEvent -> SHOW_STACK)" }
                            }
                        }
                    }
                }
            )
        }

        val statusInfoClass = refl.stackStatusInfoClass
        if (statusInfoClass != null) {
            hookMethodSafe(
                containerVmClass,
                "switchStackStatus",
                arrayOf(statusInfoClass),
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        HyperLogger.safeRun("ContainerVM.switchStackStatus.before") {
                            val containerVm = param.thisObject ?: return@safeRun
                            notifContainerViewModelRef = WeakReference(containerVm)
                            if (state.coreHooksFailed) return@safeRun
                            val statusInfo = param.args[0] ?: return@safeRun
                            if (!refl.isStatusInfoStackOrListEvent(statusInfo)) return@safeRun
                            val liveBarState = resolveLiveBarState(containerVm)
                            val interactiveNow = powerManager?.isInteractive ?: state.isDeviceInteractive
                            val liveFullAod = if (liveBarState == PillConstants.BAR_STATE_SHADE &&
                                interactiveNow &&
                                !state.isGoingToSleep
                            ) {
                                false
                            } else {
                                refl.getContainerIsShowingFullAod(containerVm) ?: state.isInFullAod
                            }
                            // Layer 1 protection: always allow STACK/LIST when unlocked Shade / goingToFullShade
                            if ((liveBarState == PillConstants.BAR_STATE_SHADE &&
                                    interactiveNow &&
                                    !state.isGoingToSleep &&
                                    !liveFullAod) ||
                                liveBarState == PillConstants.BAR_STATE_SHADE_LOCKED ||
                                state.goingToFullShade
                            ) {
                                return@safeRun
                            }
                            val now = SystemClock.uptimeMillis()
                            val isUserExpandingFromPill = now < state.userExpandingStackUntilMs
                            val onKeyguardOrSleepOrAod =
                                liveBarState == PillConstants.BAR_STATE_KEYGUARD ||
                                    state.isGoingToSleep ||
                                    liveFullAod ||
                                    !interactiveNow
                            if (!isReleasingContainerToStack &&
                                state.preferredLockscreenCollapsed &&
                                onKeyguardOrSleepOrAod &&
                                !isUserExpandingFromPill &&
                                !state.isBouncerShowing &&
                                !state.isControlCenterVisible &&
                                hasAnyPillContentForCollapse(containerVm)
                            ) {
                                val numberTargetY = refl.calculateNumberStateTargetY(containerVm, statusInfo)
                                if (numberTargetY != null) {
                                    param.result = numberTargetY
                                    HyperLogger.d {
                                        "Redirected ContainerVM.switchStackStatus(STACK/LIST -> NUMBER) " +
                                            "targetY=$numberTargetY (bar=$liveBarState, sleep=${state.isGoingToSleep}, " +
                                            "fullAod=$liveFullAod, interactive=$interactiveNow)"
                                    }
                                }
                                return@safeRun
                            }

                            // Choose STACK for Pill expansion and leave the native target calculation intact.
                            if (liveBarState == PillConstants.BAR_STATE_KEYGUARD &&
                                !liveFullAod &&
                                (!state.preferredLockscreenCollapsed || isUserExpandingFromPill)
                            ) {
                                val inExpandFromPill = isUserExpandingFromPill ||
                                    now < state.expandClampWindowUntilMs ||
                                    state.containerStackStateName == "NUMBER"
                                if (refl.isStatusInfoListOrClickToListEvent(statusInfo) &&
                                    (inExpandFromPill || !isUserScrollingOrScrolledAboveClockFloor(now))
                                ) {
                                    refl.setStatusInfoStackShowEvent(statusInfo, refl.enumEventShowStack)
                                }
                            }
                        }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        HyperLogger.safeRun("ContainerVM.switchStackStatus.after") {
                            val containerVm = param.thisObject
                            notifContainerViewModelRef = WeakReference(containerVm)
                            val now = SystemClock.uptimeMillis()
                            val prevStackState = state.containerStackStateName
                            val info = param.args[0]
                            if (!param.hasThrowable() && !state.coreHooksFailed &&
                                !state.preferredLockscreenCollapsed &&
                                state.barState == PillConstants.BAR_STATE_KEYGUARD && !state.goingToFullShade &&
                                refl.enumEventShowStack != null &&
                                refl.getStatusInfoStackShowEvent(info) === refl.enumEventShowStack
                            ) {
                                val rawY = (param.result as? Number)?.toFloat() ?: Float.NaN
                                val floor = maxOf(refl.getStatusInfoClockMinHeight(info) ?: 0f,
                                    resolveShrunkClockMinNotifY(clockInteractorRef?.get(), clockContainerRef?.get()))
                                val target = StackClockPosition.constrain(rawY, floor, shouldClampShrunkClockFloor(now))
                                if (target != rawY && rawY.isFinite()) param.result = target
                                stackClock.record(target)
                            }
                            refreshContainerAndPowerState()
                            if (state.containerStackStateName == "NUMBER") {
                                state.syntheticLowPriorityCollapseActive = false
                                state.syntheticSwipeCollapseActive = false
                            }
                            if (!state.coreHooksFailed &&
                                state.barState == PillConstants.BAR_STATE_KEYGUARD &&
                                !state.goingToFullShade &&
                                now < state.expandClampWindowUntilMs &&
                                state.containerStackStateName == "LIST"
                            ) {
                                if (refl.setContainerStackStateToStack(containerVm)) {
                                    state.containerStackStateName = "STACK"
                                }
                            }
                            if (prevStackState != null &&
                                prevStackState != "NUMBER" &&
                                state.containerStackStateName == "NUMBER" &&
                                (!state.preferredLockscreenCollapsed || state.collapseRestoreExhausted) &&
                                isUserInitiatedCollapseAllowed(containerVm, now)
                            ) {
                                state.preferredLockscreenCollapsed = true
                                state.prefCollapsedChangedAtMs = now
                                state.stuckExpandedSinceMs = 0L
                                state.suddenNumberToStackAtMs = 0L
                                state.hasRetriedSuddenBounceInCycle = false
                                state.userExpandingStackUntilMs = 0L
                                state.expandClampWindowUntilMs = 0L
                                state.collapseRestoreExhausted = false
                                mainHandler.removeCallbacks(delayedOrphanSafetyNetCheck)
                            }
                            if (prevStackState != "NUMBER" && state.containerStackStateName == "NUMBER") {
                                syncNativeNumberCommit(now)
                            }
                            if (state.barState == PillConstants.BAR_STATE_KEYGUARD) {
                                scheduleFocusScanAndRender()
                            } else {
                                scheduleRender()
                            }
                        }
                    }
                }
            )
        }

        refl.containerRefactorClass?.let { refactorClass ->
            val scrollClampHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("ContainerRefactor.scrollClamp.before") {
                        clampContainerScrollTargetYIfNeeded(param)
                    }
                }
            }
            val okScrollY = hookMethodSafe(
                refactorClass,
                "updateStackNotificationScrollY",
                arrayOf(Float::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!),
                scrollClampHook
            )
            val okNotifTop = hookMethodSafe(
                refactorClass,
                "updateStackNotifTopWithAnimation",
                arrayOf(Float::class.javaPrimitiveType!!),
                scrollClampHook
            )
            HyperLogger.i("ContainerRefactor clamp hooks installed (scrollY=$okScrollY, notifTop=$okNotifTop)")
        }
    }

    private fun clampContainerScrollTargetYIfNeeded(param: XC_MethodHook.MethodHookParam) {
        if (state.coreHooksFailed) return
        val containerVm = resolveContainerViewModel()
        val liveBarState = resolveLiveBarState(containerVm)
        if (liveBarState != PillConstants.BAR_STATE_KEYGUARD || state.goingToFullShade) return
        val now = SystemClock.uptimeMillis()
        val inPillExpandClamp = now < state.expandClampWindowUntilMs || now < state.userExpandingStackUntilMs
        val inUnscrolledStack = !state.preferredLockscreenCollapsed &&
            !isUserScrollingOrScrolledAboveClockFloor(now)
        if (!inPillExpandClamp && !inUnscrolledStack) return
        val incomingY = (param.args[0] as? Number)?.toFloat() ?: return
        val floorY = resolveShrunkClockMinNotifY(clockInteractorRef?.get(), clockContainerRef?.get())
        if (!incomingY.isNaN() && floorY > 0f && incomingY < floorY) {
            param.args[0] = floorY
            HyperLogger.d {
                "Clamped ${param.method.name} targetY=$incomingY -> $floorY (pillExpand=$inPillExpandClamp)"
            }
        }
    }

    private fun hookStateListenerRuntimeClass(controller: Any) {
        val listener = refl.getNsslStateListener(controller) ?: return
        val listenerClass = listener.javaClass
        if (hookedStateListenerClass === listenerClass) return
        hookedStateListenerClass = listenerClass

        hookMethodSafe(
            listenerClass,
            "onStateChanged",
            arrayOf(Int::class.javaPrimitiveType!!),
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("NSSLC.mStateListener.onStateChanged.after") {
                        val prevBarState = lastObservedBarState
                        val nextState = param.args[0] as Int
                        lastObservedBarState = nextState
                        if (nextState != PillConstants.BAR_STATE_KEYGUARD) dismissImmersiveImmediately()
                        state.barState = nextState
                        if (nextState != PillConstants.BAR_STATE_SHADE) {
                            cancelUnlockReleaseHold("barState=$nextState")
                            unlockedShadeReleasedClean = false
                        }
                        if (nextState == PillConstants.BAR_STATE_SHADE) {
                            if (prevBarState != PillConstants.BAR_STATE_SHADE) {
                                handleEnterUnlockedShade(
                                    "barState $prevBarState->0",
                                    fromBarState = prevBarState,
                                    resetOwnScrollIfNeeded = true
                                )
                            } else {
                                ensureUnlockedShadeReleased("barState=0", allowScrollResetOnStuck = true)
                                scheduleRender()
                            }
                        } else if (nextState == PillConstants.BAR_STATE_SHADE_LOCKED) {
                            ensureUnlockedShadeReleased("barState=2")
                            if (hasDeferredHomeFocusScan) {
                                scheduleFocusScanAndRender()
                            } else {
                                scheduleRender()
                            }
                        } else if (prevBarState == PillConstants.BAR_STATE_SHADE &&
                            nextState == PillConstants.BAR_STATE_KEYGUARD
                        ) {
                            handleEnterLockscreenOrSleep("barState 0->1", isSleepEvent = false)
                        } else if (nextState == PillConstants.BAR_STATE_KEYGUARD) {
                            scheduleFocusScanAndRender()
                        } else {
                            scheduleRender()
                        }
                    }
                }
            }
        )

        hookMethodSafe(
            listenerClass,
            "onStatePostChange",
            emptyArray(),
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    PerfWatch.measure("onStatePostChange") {
                        HyperLogger.safeRun("NSSLC.mStateListener.onStatePostChange.after") {
                            nsslControllerRef?.get()?.let { syncControllerState(it) }
                            if (state.barState == PillConstants.BAR_STATE_KEYGUARD ||
                                (state.barState == PillConstants.BAR_STATE_SHADE_LOCKED && hasDeferredHomeFocusScan)
                            ) {
                                scheduleFocusScanAndRender()
                            } else {
                                scheduleRender()
                            }
                        }
                    }
                }
            }
        )
        HyperLogger.i("Hooked runtime mStateListener class: ${listenerClass.name}")
    }

    private fun hookNotificationCallbackRuntimeClass(controller: Any) {
        val callback = refl.getNsslNotificationCallback(controller) ?: return
        val callbackClass = callback.javaClass
        if (hookedNotificationCallbackClass === callbackClass) return
        hookedNotificationCallbackClass = callbackClass

        hookMethodSafe(
            callbackClass,
            "getChildAtPosition",
            arrayOf(MotionEvent::class.java),
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("NSSLC.mNotificationCallback.getChildAtPosition.after") {
                        val result = param.result as? View ?: return@safeRun
                        if (!state.shouldSuppressLockscreenCards()) return@safeRun
                        if (result === miMediaContainerRef?.get() || suppressedMediaViews.contains(result)) {
                            param.result = null
                        } else if (hasSuppressedFocusRows && suppressedFocusRows.contains(result)) {
                            param.result = null
                        } else if (hasSuppressedNormalRows && suppressedNormalRows.contains(result)) {
                            param.result = null
                        }
                    }
                }
            }
        )
        HyperLogger.i("Hooked runtime mNotificationCallback class: ${callbackClass.name}")
    }

    // -------------------------------------------------------------------------
    // 6. Control Center delegate hooks (event-driven, zero preDraw scan)
    // -------------------------------------------------------------------------
    private fun installControlCenterHooks() {
        val delegateClass = refl.ccDelegateClass ?: run {
            HyperLogger.w("ControlCenterExpandControllerDelegate not found; relying on view-tree check only")
            return
        }

        val visibleOk = hookMethodSafe(
            delegateClass,
            "onVisibleChanged",
            arrayOf(Boolean::class.javaPrimitiveType!!),
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("CCDelegate.onVisibleChanged.after") {
                        ccDelegateRef = WeakReference(param.thisObject)
                        val visible = param.args[0] as Boolean
                        state.ccDelegateVisible = visible
                        if (state.isControlCenterVisible) dismissImmersiveImmediately()
                        if (visible) {
                            lastNsslUserTouchMs = 0L
                            isNsslTouchActive = false
                            activeScrollDirectionUp = false
                            nsslTouchInSeekBar = false
                            abortMorphTransition(
                                restoreCardTransforms = !state.preferredLockscreenCollapsed,
                                reason = "ccVisible"
                            )
                            if (Looper.myLooper() == Looper.getMainLooper()) {
                                pillViewRef?.get()?.hideImmediately()
                            }
                        } else {
                            ccDismissGraceUntilMs = maxOf(ccDismissGraceUntilMs, SystemClock.uptimeMillis() + 450L)
                        }
                        scheduleRender()
                    }
                }
            }
        )

        val appearOk = hookMethodSafe(
            delegateClass,
            "onAppearanceChanged",
            arrayOf(Boolean::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!),
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("CCDelegate.onAppearanceChanged.after") {
                        ccDelegateRef = WeakReference(param.thisObject)
                        val appear = param.args[0] as Boolean
                        state.ccDelegateAppear = appear
                        if (state.isControlCenterVisible) dismissImmersiveImmediately()
                        if (appear) {
                            lastNsslUserTouchMs = 0L
                            isNsslTouchActive = false
                            activeScrollDirectionUp = false
                            nsslTouchInSeekBar = false
                            abortMorphTransition(
                                restoreCardTransforms = !state.preferredLockscreenCollapsed,
                                reason = "ccAppear"
                            )
                            if (Looper.myLooper() == Looper.getMainLooper()) {
                                pillViewRef?.get()?.hideImmediately()
                            }
                        } else {
                            ccDismissGraceUntilMs = maxOf(ccDismissGraceUntilMs, SystemClock.uptimeMillis() + 450L)
                        }
                        scheduleRender()
                    }
                }
            }
        )

        val expansionOk = hookMethodSafe(
            delegateClass,
            "onExpansionChanged",
            arrayOf(Float::class.javaPrimitiveType!!),
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("CCDelegate.onExpansionChanged.after") {
                        ccDelegateRef = WeakReference(param.thisObject)
                        val expansion = param.args[0] as Float
                        state.ccDelegateExpansion = expansion
                        if (state.isControlCenterVisible) dismissImmersiveImmediately()
                        if (expansion > PillConstants.CC_OPEN_THRESHOLD && Looper.myLooper() == Looper.getMainLooper()) {
                            abortMorphTransition(
                                restoreCardTransforms = !state.preferredLockscreenCollapsed,
                                reason = "ccExpansion"
                            )
                            pillViewRef?.get()?.hideImmediately()
                        }
                        scheduleRender()
                    }
                }
            }
        )

        val blurOk = hookMethodSafe(
            delegateClass,
            "onBlurRatioChanged",
            arrayOf(Float::class.javaPrimitiveType!!),
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("CCDelegate.onBlurRatioChanged.after") {
                        ccDelegateRef = WeakReference(param.thisObject)
                        val ratio = param.args[0] as Float
                        state.ccDelegateBlurRatio = ratio
                        if (state.isControlCenterVisible) dismissImmersiveImmediately()
                        if (ratio > PillConstants.CC_OPEN_THRESHOLD && Looper.myLooper() == Looper.getMainLooper()) {
                            abortMorphTransition(
                                restoreCardTransforms = !state.preferredLockscreenCollapsed,
                                reason = "ccBlurRatio"
                            )
                            pillViewRef?.get()?.hideImmediately()
                        }
                        scheduleRender()
                    }
                }
            }
        )

        ccDelegateHooksInstalled = visibleOk && appearOk && expansionOk && blurOk
        HyperLogger.i(
            "ControlCenter delegate hooks installed (visible=$visibleOk, appear=$appearOk, expansion=$expansionOk, blur=$blurOk)"
        )
    }

    // -------------------------------------------------------------------------
    // 6b. Dynamic Lockscreen Clock Stretch Hooks (verified from MiuiSystemUI.apk)
    // -------------------------------------------------------------------------
    private fun installClockStretchHooks() {
        val interactorClass = refl.clockNotifInteractorClass
        val clockContainerClass = refl.clockContainerClass
        val panelCtrlClass = refl.panelControllerClass
        val animHelperClass = refl.clockAnimHelperClass
        val topChangeTypeClass = refl.notifTopChangeTypeClass

        val okCorrectY = if (interactorClass != null) {
            hookMethodSafe(
                interactorClass,
                "access\$correctYValue",
                arrayOf(interactorClass, Float::class.javaPrimitiveType!!),
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        HyperLogger.safeRun("ClockNotifInteractor.correctYValue.after") {
                            val interactor = param.args[0] ?: return@safeRun
                            if (clockInteractorRef?.get() !== interactor) clockInteractorRef = WeakReference(interactor)
                            if (isDispatchingClockStretch) return@safeRun
                            val originalY = (param.result as? Number)?.toFloat() ?: return@safeRun
                            val rawInput = (param.args[1] as? Number)?.toFloat() ?: return@safeRun
                            // On release the native strategy may synchronously publish a new
                            // stack target before the first morph tick. Remember it, but do not
                            // draw that endpoint early or replace a live scrub with a callback.
                            if (!state.preferredLockscreenCollapsed &&
                                state.barState == PillConstants.BAR_STATE_KEYGUARD &&
                                state.containerStackStateName != "LIST" && !state.goingToFullShade &&
                                (!morphController.isActive ||
                                    morphController.state == PillStackMorphController.MorphState.SCRUBBING_FROM_PILL)
                            ) {
                                stackClock.record(rawInput)
                            }
                            if (activeMorphClockScrubY.isFinite()) {
                                param.result = clockHandoff.nativeStateY(activeMorphClockScrubY)
                                return@safeRun
                            }
                            if (shouldStretchClockEffective()) {
                                ensureCardsSuppressedBeforeClockStretch(forceWhenFlipping = !isClockCurrentlyStretched)
                                val stretchedY = computeStretchedClockNotifY(interactor)
                                lastDispatchedClockY = stretchedY
                                param.result = stretchedY
                            } else if (!originalY.isNaN() && shouldClampShrunkClockFloor(interactor = interactor)) {
                                val shrunkMinY = resolveShrunkClockMinNotifY(interactor, clockContainerRef?.get())
                                if (originalY < shrunkMinY) {
                                    param.result = shrunkMinY
                                }
                            }
                        }
                    }
                }
            )
        } else false

        val okNotifY = if (clockContainerClass != null && topChangeTypeClass != null) {
            hookMethodSafe(
                clockContainerClass,
                "notifStateChange",
                arrayOf(
                    Float::class.javaPrimitiveType!!,
                    Boolean::class.javaPrimitiveType!!,
                    topChangeTypeClass
                ),
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        HyperLogger.safeRun("KeyguardClockContainer.notifStateChange.before") {
                            val container = param.thisObject ?: return@safeRun
                            if (clockContainerRef?.get() !== container) clockContainerRef = WeakReference(container)
                            val interactor = clockInteractorRef?.get()
                                ?: refl.getPanelClockInteractor(panelControllerRef?.get(), container)?.also {
                                    clockInteractorRef = WeakReference(it)
                                }
                            val incomingY = (param.args[0] as? Number)?.toFloat() ?: return@safeRun
                            if (isDispatchingClockStretch) return@safeRun
                            if (activeMorphClockScrubY.isFinite()) {
                                param.args[0] = activeMorphClockScrubY
                                param.args[1] = true
                                return@safeRun
                            }

                            if (shouldStretchClockEffective() && interactor != null) {
                                ensureCardsSuppressedBeforeClockStretch(forceWhenFlipping = !isClockCurrentlyStretched)
                                val stretchedY = computeStretchedClockNotifY(interactor)
                                lastDispatchedClockY = stretchedY
                                val currentStateY = refl.getInteractorCurrentStateNotifY(interactor)
                                if (currentStateY == null || abs(currentStateY - stretchedY) > 0.5f) {
                                    scheduleDebouncedInteractorStateSync(stretchedY)
                                }
                                param.args[0] = stretchedY
                                param.args[1] = false
                            } else if (shouldClampShrunkClockFloor(interactor = interactor, clockContainer = container)) {
                                val shrunkMinY = resolveShrunkClockMinNotifY(interactor, container)
                                if (incomingY < shrunkMinY) {
                                    val currentStateY = interactor?.let { refl.getInteractorCurrentStateNotifY(it) }
                                    if (interactor != null && (currentStateY == null || currentStateY < shrunkMinY - 0.5f)) {
                                        scheduleDebouncedInteractorStateSync(shrunkMinY)
                                    }
                                    param.args[0] = shrunkMinY
                                }
                            }
                        }
                    }
                }
            )
        } else false

        val okPanelNotif = if (panelCtrlClass != null) {
            hookMethodSafe(
                panelCtrlClass,
                "access\$updateNotificationState",
                arrayOf(panelCtrlClass, Boolean::class.javaPrimitiveType!!),
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        HyperLogger.safeRun("KPVC.updateNotificationState.before") {
                            val panelCtrl = param.args[0] ?: return@safeRun
                            if (panelControllerRef?.get() !== panelCtrl) panelControllerRef = WeakReference(panelCtrl)
                            if (isDispatchingClockStretch) return@safeRun
                            if (immersiveHoldsClock()) {
                                param.args[1] = true
                                return@safeRun
                            }
                            if (morphClockStretchOverride != null) {
                                param.args[1] = if (morphClockStretchOverride == true) false else state.hasAnyLockscreenContent
                                return@safeRun
                            }
                            lastSystemHasNotification = param.args[1] as? Boolean ?: true
                            if (shouldStretchClockEffective()) {
                                param.args[1] = false
                            }
                        }
                    }
                }
            )
        } else false

        val okAnimHelper = if (animHelperClass != null) {
            hookMethodSafe(
                animHelperClass,
                "doAnimationToNotification",
                arrayOf(Boolean::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!),
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        HyperLogger.safeRun("AnimationHelper.doAnimationToNotification.before") {
                            if (isDispatchingClockStretch) return@safeRun
                            if (immersiveHoldsClock()) {
                                param.args[0] = true
                                return@safeRun
                            }
                            if (morphClockStretchOverride != null) {
                                param.args[0] = if (morphClockStretchOverride == true) false else state.hasAnyLockscreenContent
                                return@safeRun
                            }
                            lastSystemHasNotification = param.args[0] as? Boolean ?: true
                            if (shouldStretchClockEffective()) {
                                param.args[0] = false
                            }
                        }
                    }
                }
            )
        } else false

        val okSetNotifY = if (interactorClass != null) {
            hookMethodSafe(
                interactorClass,
                "setNotifY",
                arrayOf(Float::class.javaPrimitiveType!!),
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        HyperLogger.safeRun("ClockNotifInteractor.setNotifY.before") {
                            val interactor = param.thisObject ?: return@safeRun
                            if (clockInteractorRef?.get() !== interactor) clockInteractorRef = WeakReference(interactor)
                            if (isDispatchingClockStretch) return@safeRun
                            if (activeMorphClockScrubY.isFinite()) {
                                param.args[0] = activeMorphClockScrubY
                                return@safeRun
                            }
                            val incomingY = (param.args[0] as? Number)?.toFloat() ?: return@safeRun
                            if (shouldStretchClockEffective()) {
                                ensureCardsSuppressedBeforeClockStretch(forceWhenFlipping = !isClockCurrentlyStretched)
                                val stretchedY = computeStretchedClockNotifY(interactor)
                                lastDispatchedClockY = stretchedY
                                param.args[0] = stretchedY
                            } else if (shouldClampShrunkClockFloor(interactor = interactor)) {
                                val shrunkMinY = resolveShrunkClockMinNotifY(interactor, clockContainerRef?.get())
                                if (incomingY < shrunkMinY) {
                                    param.args[0] = shrunkMinY
                                }
                            }
                        }
                    }
                }
            )
        } else false

        val okClockAlpha = if (clockContainerClass != null) {
            val hSetAlpha = hookMethodSafe(
                clockContainerClass,
                "setAlpha",
                arrayOf(Float::class.javaPrimitiveType!!),
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (isApplyingClockDepthAlpha) return
                        HyperLogger.safeRun("KeyguardClockContainer.setAlpha.before") {
                            val container = param.thisObject ?: return@safeRun
                            clockContainerRef = WeakReference(container)
                            val incoming = (param.args[0] as? Number)?.toFloat() ?: return@safeRun
                            if (state.shouldApplyClockDepth() &&
                                state.liveAlpha >= PillConstants.AWAKE_STABLE_ALPHA_THRESHOLD &&
                                !isUserScrollingOrScrolledAboveClockFloor() &&
                                incoming < 0.05f
                            ) {
                                param.args[0] = 1.0f
                            }
                        }
                    }
                }
            )
            val hUpdateAlpha = hookMethodSafe(
                clockContainerClass,
                "updateAlpha",
                emptyArray(),
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (isApplyingClockDepthAlpha) return
                        HyperLogger.safeRun("KeyguardClockContainer.updateAlpha.after") {
                            val clockView = param.thisObject as? View ?: return@safeRun
                            clockContainerRef = WeakReference(clockView)
                            if (clockDepthAlphaMultiplier < 0.999f || state.shouldApplyClockDepth()) {
                                applyClockDepthAlpha(clockView)
                            }
                        }
                    }
                }
            )
            val hSetVis = hookMethodSafe(
                clockContainerClass,
                "setVisibility",
                arrayOf(Int::class.javaPrimitiveType!!),
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        HyperLogger.safeRun("KeyguardClockContainer.setVisibility.before") {
                            clockContainerRef = WeakReference(param.thisObject)
                            val incomingVis = param.args[0] as? Int ?: return@safeRun
                            if (state.shouldApplyClockDepth() &&
                                state.liveAlpha >= PillConstants.AWAKE_STABLE_ALPHA_THRESHOLD &&
                                !isUserScrollingOrScrolledAboveClockFloor() &&
                                incomingVis != View.VISIBLE
                            ) {
                                param.args[0] = View.VISIBLE
                            }
                        }
                    }
                }
            )
            hSetAlpha && hUpdateAlpha && hSetVis
        } else false

        HyperLogger.i(
            "clock stretch hook: KeyguardClockNotifInteractor#access\$correctYValue($okCorrectY) + " +
                "setNotifY($okSetNotifY) + " +
                "KeyguardClockContainer#notifStateChange($okNotifY) + " +
                "clockDepthAlpha($okClockAlpha) + " +
                "KeyguardPanelViewController#access\$updateNotificationState($okPanelNotif) + " +
                "AnimationHelper#doAnimationToNotification($okAnimHelper)"
        )
    }

    private fun computeStretchedClockNotifY(interactor: Any): Float {
        val noCardY = refl.computeNoCardClockNotifY(interactor, placement.screenHeightPx.toFloat())
        val pillSafeY = state.lastPillScreenTop.takeIf { StackClockPosition.isPosition(it) }
            ?: noCardY
        return minOf(noCardY, pillSafeY, placement.clockLimitPx)
    }

    private fun resolveShrunkClockMinNotifY(interactor: Any?, clockContainer: Any?): Float {
        return refl.computeShrunkClockMinNotifY(interactor, clockContainer, placement.screenHeightPx)
    }

    private fun computeNsslRestMaxScrollY(stackView: View, shrunkMinY: Float): Float {
        val topPadding = refl.getNsslTopPadding(stackView)
        return if (topPadding > 0) {
            (topPadding.toFloat() - shrunkMinY).coerceAtLeast(0f)
        } else {
            0f
        }
    }

    private fun isUserScrollingOrScrolledAboveClockFloor(
        nowMs: Long = SystemClock.uptimeMillis(),
        interactor: Any? = null,
        clockContainer: Any? = null
    ): Boolean {
        if (state.preferredLockscreenCollapsed) return false
        if (nowMs < state.expandClampWindowUntilMs || nowMs < state.userExpandingStackUntilMs) {
            return false
        }
        val containerVm = resolveContainerViewModel()
        val liveStackState = containerVm?.let { refl.getContainerStackStateName(it) }
            ?: state.containerStackStateName
        if (liveStackState == "LIST") return true
        if (activeScrollDirectionUp) return true

        val activeInteractor = interactor ?: clockInteractorRef?.get()
        val activeClock = clockContainer ?: clockContainerRef?.get()
        val shrunkMinY = resolveShrunkClockMinNotifY(activeInteractor, activeClock)

        val stackView = getStackView()
        if (stackView != null) {
            val ownScrollY = refl.getNsslOwnScrollY(stackView)
            val restMaxScrollY = computeNsslRestMaxScrollY(stackView, shrunkMinY)
            if (ownScrollY > restMaxScrollY + 6f) {
                return true
            }
        }
        return false
    }

    private fun shouldClampShrunkClockFloor(
        nowMs: Long = SystemClock.uptimeMillis(),
        interactor: Any? = null,
        clockContainer: Any? = null
    ): Boolean {
        if (!state.shouldClampShrunkClockTop(nowMs)) return false
        return !isUserScrollingOrScrolledAboveClockFloor(nowMs, interactor, clockContainer)
    }

    private fun measureFirstVisibleStackCardTopY(): Float? {
        val stack = getStackView() ?: return null
        if (!stack.isAttachedToWindow) return null
        var minTop = Float.MAX_VALUE
        val childCount = stack.childCount
        for (i in 0 until childCount) {
            val child = stack.getChildAt(i) ?: continue
            if (child.visibility != View.VISIBLE || child.height <= 0 || child.alpha <= 0.05f) continue
            val isCard = refl.isExpandableRow(child) ||
                refl.miuiMediaHeaderClass?.isInstance(child) == true ||
                (refl.idMiMediaControls != 0 && (child.id == refl.idMiMediaControls || child === miMediaContainerRef?.get()))
            if (!isCard) continue
            child.getLocationOnScreen(tempScreenLoc)
            val topY = tempScreenLoc[1].toFloat() - morphController.currentNsslSinkOffsetPx
            if (topY > 0f && topY < minTop) {
                minTop = topY
            }
        }
        return if (minTop < Float.MAX_VALUE) minTop else null
    }

    private fun resolveRestoredSystemClockNotifY(
        interactor: Any,
        clockContainer: Any?,
        expectNotifications: Boolean
    ): Float {
        val noCard = refl.computeNoCardClockNotifY(interactor, placement.screenHeightPx.toFloat())
        if (!expectNotifications) return noCard
        val measured = if (!morphController.isActive && !state.isContainerInNumberState) {
            measureFirstVisibleStackCardTopY() ?: Float.NaN
        } else Float.NaN
        return stackClock.resolve(
            raw = refl.getInteractorRawNotifY(interactor),
            measured = measured,
            noCard = noCard,
            floor = resolveShrunkClockMinNotifY(interactor, clockContainer),
            clamp = shouldClampShrunkClockFloor(interactor = interactor, clockContainer = clockContainer)
        )
    }

    private fun scheduleDebouncedInteractorStateSync(targetY: Float) {
        pendingInteractorStateOnlyY = targetY
        if (!isClockDispatchPending) {
            isClockDispatchPending = true
            mainHandler.post(debouncedClockDispatchRunnable)
        }
    }

    private fun scheduleDebouncedClockDispatch(targetY: Float, targetHasNotif: Boolean?) {
        if (!targetY.isNaN()) {
            pendingClockTargetY = targetY
        }
        if (targetHasNotif != null) {
            pendingClockHasNotif = targetHasNotif
        }
        if (!isClockDispatchPending) {
            isClockDispatchPending = true
            mainHandler.post(debouncedClockDispatchRunnable)
        }
    }

    private fun immersiveHoldsClock() = !immersiveClock.attached && immersiveRef?.get()?.let {
        ImmersiveMediaController.holdsNativeClock(it.active, it.fallingAsleep, it.coversClock)
    } == true

    private fun shouldStretchClockEffective(nowMs: Long = SystemClock.uptimeMillis()): Boolean =
        !immersiveHoldsClock() &&
            (morphClockStretchOverride ?: state.shouldStretchLockscreenClock(nowMs))

    private fun resetMorphClockScrubState() {
        clockHandoff.clear()
        activeMorphClockScrubY = Float.NaN
        lastMorphScrubClockY = Float.NaN
        morphStackNotifY = Float.NaN
        morphStretchedNotifY = Float.NaN
        morphClockStretchOverride = null
    }

    private fun cancelPendingClockDispatch() {
        if (isClockDispatchPending ||
            !pendingClockTargetY.isNaN() ||
            pendingClockHasNotif != null ||
            !pendingInteractorStateOnlyY.isNaN()
        ) {
            mainHandler.removeCallbacks(debouncedClockDispatchRunnable)
            isClockDispatchPending = false
            pendingClockTargetY = Float.NaN
            pendingClockHasNotif = null
            pendingInteractorStateOnlyY = Float.NaN
        }
    }

    private fun syncNativeNumberCommit(now: Long) {
        if (!state.preferredLockscreenCollapsed || isDispatchingContainerState ||
            morphController.isActive || Looper.myLooper() != Looper.getMainLooper() ||
            !state.shouldSuppressLockscreenCards(now)
        ) return
        syncLockscreenCardsSuppression(now, forceMediaScan = false)
        if (!isClockCurrentlyStretched || isClockDispatchPending) syncClockStretchState(now, immediate = true)
    }

    /** hasNotification changes at the gesture boundary. Y continues along the same path. */
    private fun commitMorphClock(stretched: Boolean) {
        cancelPendingClockDispatch()
        morphClockStretchOverride = stretched
        handleMorphClockScrubProgress(morphController.currentProgress, commit = true)
    }

    private fun handleMorphClockScrubProgress(progress: Float, commit: Boolean = false) {
        if (state.coreHooksFailed ||
            state.barState != PillConstants.BAR_STATE_KEYGUARD ||
            state.isInAodVisualMode ||
            state.isGoingToSleep ||
            state.goingToFullShade ||
            state.isControlCenterVisible ||
            state.isBouncerShowing
        ) {
            return
        }
        val morphState = morphController.state
        val panelCtrl = panelControllerRef?.get()
        var clockContainer = clockContainerRef?.get()
        if (clockContainer == null && panelCtrl != null) {
            clockContainer = refl.getPanelClockContainer(panelCtrl)
            if (clockContainer != null) clockContainerRef = WeakReference(clockContainer)
        }
        var interactor = clockInteractorRef?.get()
        if (interactor == null) {
            interactor = refl.getPanelClockInteractor(panelCtrl, clockContainer)
            if (interactor != null) clockInteractorRef = WeakReference(interactor)
        }
        if (clockContainer == null && interactor != null) {
            clockContainer = refl.getClockContainerFromInteractor(interactor)
            if (clockContainer != null) clockContainerRef = WeakReference(clockContainer)
        }
        if (interactor == null && clockContainer == null) return

        if (!morphStackNotifY.isFinite()) {
            if (interactor == null) return
            val measured = if (morphState == PillStackMorphController.MorphState.SCRUBBING_FROM_STACK) {
                measureFirstVisibleStackCardTopY() ?: Float.NaN
            } else Float.NaN
            val current = if (morphState == PillStackMorphController.MorphState.SCRUBBING_FROM_STACK) {
                refl.getInteractorCurrentStateNotifY(interactor) ?: Float.NaN
            } else Float.NaN
            morphStretchedNotifY = computeStretchedClockNotifY(interactor)
            // While previewing a pull, rawNotifY still describes NUMBER.
            val raw = if (morphState == PillStackMorphController.MorphState.SCRUBBING_FROM_PILL) {
                Float.NaN
            } else refl.getInteractorRawNotifY(interactor)
            morphStackNotifY = stackClock.resolve(
                raw = raw,
                measured = measured,
                noCard = morphStretchedNotifY,
                current = current,
                floor = resolveShrunkClockMinNotifY(interactor, clockContainer),
                clamp = shouldClampShrunkClockFloor(interactor = interactor, clockContainer = clockContainer)
            )
            if (morphState == PillStackMorphController.MorphState.SCRUBBING_FROM_STACK) {
                stackClock.record(morphStackNotifY)
            }
            cancelPendingClockDispatch()
        }
        val p = progress.coerceIn(0f, 1f)
        val finalFrame = !commit && morphController.progressSpring.isSettled && (
            morphState == PillStackMorphController.MorphState.SETTLING_TO_STACK && p == 1f ||
                morphState == PillStackMorphController.MorphState.SETTLING_TO_PILL && p == 0f
            )
        val scrubY = PillStackMorphController.computeMorphClockNotifY(morphStretchedNotifY, morphStackNotifY, p)
        val stretch = when (morphState) {
            PillStackMorphController.MorphState.SETTLING_TO_STACK -> false
            PillStackMorphController.MorphState.SETTLING_TO_PILL -> true
            else -> when {
                p <= CLOCK_EARLY_STRETCH_ENTER_PROGRESS -> true
                p >= CLOCK_EARLY_STRETCH_EXIT_PROGRESS -> false
                else -> morphClockStretchOverride ?: isClockCurrentlyStretched
            }
        }
        val needDiscrete = commit || stretch != morphClockStretchOverride
        val needY = finalFrame || lastMorphScrubClockY.isNaN() ||
            abs(scrubY - lastMorphScrubClockY) >= CLOCK_SCRUB_MIN_DELTA_PX
        if (!needY && !needDiscrete) return
        activeMorphClockScrubY = scrubY
        // Outside the dispatch guard: a collector that resumes inline must still see the scrub lock.
        if (commit) {
            clockHandoff.beginSettle(
                if (stretch) morphStretchedNotifY else morphStackNotifY,
                nativeClock(interactor, clockContainer)
            )
        }
        isDispatchingClockStretch = true
        try {
            if (needDiscrete) {
                morphClockStretchOverride = stretch
                isClockCurrentlyStretched = stretch
                refl.dispatchClockHasNotification(panelCtrl, clockContainer, !stretch && state.hasAnyLockscreenContent)
            }
            if (needY) {
                lastMorphScrubClockY = scrubY
                lastDispatchedClockY = scrubY
                if (finalFrame) {
                    clockHandoff.finishSettle(scrubY, nativeClock(interactor, clockContainer))
                } else {
                    refl.dispatchClockNotifYScrub(interactor, clockContainer, scrubY)
                }
            }
        } finally {
            isDispatchingClockStretch = false
        }
    }

    private fun nativeClock(interactor: Any?, clockContainer: Any?) = object : MorphClockHandoff.NativeClock {
        override fun stateY() = interactor?.let { refl.getInteractorCurrentStateNotifY(it) }
        override fun publishState(y: Float) {
            interactor?.let { refl.setInteractorNotifYState(it, y, dragging = true) }
        }
        override fun draw(y: Float) {
            refl.dispatchClockNotifYScrub(interactor, clockContainer, y)
        }
    }

    private fun syncClockStretchState(nowMs: Long, immediate: Boolean = false) {
        if (isDispatchingClockStretch || activeMorphClockScrubY.isFinite()) return
        HyperLogger.safeRun("syncClockStretchState") {
            val panelCtrl = panelControllerRef?.get()
            var clockContainer = clockContainerRef?.get()
            if (clockContainer == null && panelCtrl != null) {
                clockContainer = refl.getPanelClockContainer(panelCtrl)
                if (clockContainer != null) clockContainerRef = WeakReference(clockContainer)
            }
            var interactor = clockInteractorRef?.get()
            if (interactor == null) {
                interactor = refl.getPanelClockInteractor(panelCtrl, clockContainer)
                if (interactor != null) clockInteractorRef = WeakReference(interactor)
            }
            if (clockContainer == null && interactor != null) {
                clockContainer = refl.getClockContainerFromInteractor(interactor)
                if (clockContainer != null) clockContainerRef = WeakReference(clockContainer)
            }
            if (interactor == null && clockContainer == null) return@safeRun

            val wantStretch = shouldStretchClockEffective(nowMs)
            if (wantStretch && !stackClock.naturalStackNotifY.isFinite() && !isClockCurrentlyStretched &&
                interactor != null && !state.isContainerInNumberState
            ) {
                stackClock.record(refl.getInteractorRawNotifY(interactor))
            }

            val targetStretchedY = if (wantStretch && interactor != null) {
                computeStretchedClockNotifY(interactor)
            } else {
                Float.NaN
            }

            val stateFlipped = wantStretch != isClockCurrentlyStretched
            val needClampedStackEnforcement = !wantStretch &&
                shouldClampShrunkClockFloor(nowMs, interactor, clockContainer) &&
                interactor != null &&
                (refl.getInteractorCurrentStateNotifY(interactor)?.let {
                    it < resolveShrunkClockMinNotifY(interactor, clockContainer) - 1f
                } == true)
            val needYUpdate = immediate || stateFlipped || needClampedStackEnforcement || (
                wantStretch &&
                    !targetStretchedY.isNaN() &&
                    (lastDispatchedClockY.isNaN() || abs(targetStretchedY - lastDispatchedClockY) > 12f)
                )
            if (!needYUpdate) return@safeRun

            if (stateFlipped && !wantStretch && state.barState == PillConstants.BAR_STATE_SHADE) {
                isClockCurrentlyStretched = false
                lastDispatchedClockY = Float.NaN
                return@safeRun
            }

            if (wantStretch) {
                ensureCardsSuppressedBeforeClockStretch(nowMs, forceWhenFlipping = stateFlipped)
            }
            isClockCurrentlyStretched = wantStretch
            val liveRaw = interactor?.let { refl.getInteractorRawNotifY(it) } ?: Float.MAX_VALUE
            val targetHasNotif = if (wantStretch) {
                false
            } else {
                state.hasAnyLockscreenContent ||
                    (liveRaw != Float.MAX_VALUE && lastSystemHasNotification)
            }
            val targetY = if (interactor != null) {
                val resolved = if (wantStretch) {
                    targetStretchedY
                } else {
                    resolveRestoredSystemClockNotifY(
                        interactor = interactor,
                        clockContainer = clockContainer,
                        expectNotifications = targetHasNotif
                    )
                }
                lastDispatchedClockY = if (wantStretch) resolved else Float.NaN
                resolved
            } else {
                Float.NaN
            }
            val dispatchedHasNotif = if (stateFlipped || immediate) targetHasNotif else null
            if ((immediate || stateFlipped) && Looper.myLooper() == Looper.getMainLooper()) {
                cancelPendingClockDispatch()
                if (!targetY.isNaN()) {
                    pendingClockTargetY = targetY
                }
                if (dispatchedHasNotif != null) {
                    pendingClockHasNotif = dispatchedHasNotif
                }
                debouncedClockDispatchRunnable.run()
            } else {
                scheduleDebouncedClockDispatch(
                    targetY = targetY,
                    targetHasNotif = dispatchedHasNotif
                )
            }
        }
    }

    private fun resolveClockContainerView(): View? {
        (clockContainerRef?.get() as? View)?.let { return it }
        (refl.getPanelClockContainer(panelControllerRef?.get()) as? View)?.let {
            clockContainerRef = WeakReference(it)
            return it
        }
        (refl.getClockContainerFromInteractor(clockInteractorRef?.get()) as? View)?.let {
            clockContainerRef = WeakReference(it)
            return it
        }
        val clockId = refl.idKeyguardClockContainer
        if (clockId != 0) {
            windowRootRef?.get()?.findViewById<View>(clockId)?.let {
                clockContainerRef = WeakReference(it)
                return it
            }
        }
        return null
    }

    private fun applyClockDepthAlphaToCachedClock() {
        val clockView = resolveClockContainerView() ?: return
        applyClockDepthAlpha(clockView)
    }

    private fun applyClockDepthAlpha(clockView: View) {
        if (isApplyingClockDepthAlpha) return
        isApplyingClockDepthAlpha = true
        try {
            var origMAlpha = refl.getClockContainerAlpha(clockView)
            if (state.shouldApplyClockDepth() &&
                state.liveAlpha >= PillConstants.AWAKE_STABLE_ALPHA_THRESHOLD &&
                !isUserScrollingOrScrolledAboveClockFloor() &&
                origMAlpha < 0.05f
            ) {
                origMAlpha = 1.0f
            }
            val origMagAlpha = refl.getClockContainerMagazineAlpha(clockView).coerceIn(0f, 1f)
            val effectiveAlpha = (origMAlpha * origMagAlpha * clockDepthAlphaMultiplier).coerceIn(0f, 1f)
            clockView.alpha = effectiveAlpha
            refl.setClockContainerAlphaField(clockView, origMAlpha)
        } finally {
            isApplyingClockDepthAlpha = false
        }
    }

    private fun resetClockDepthImmediately() {
        clockDepthAlphaSpring.cancel()
        isClockDepthRecessed = false
        lastClockDepthTargetAlpha = 1.0f
        clockDepthAlphaMultiplier = 1.0f
        clockDepthAlphaHolder.value = 1.0f
        val primary = resolveClockContainerView() ?: return
        if (primary.visibility != View.VISIBLE &&
            state.barState == PillConstants.BAR_STATE_KEYGUARD &&
            !state.isBouncerShowing &&
            !state.isControlCenterVisible &&
            !state.goingToFullShade &&
            !state.isInDozeOrAod
        ) {
            primary.visibility = View.VISIBLE
        }
        if (!isApplyingClockDepthAlpha) {
            isApplyingClockDepthAlpha = true
            try {
                if (!refl.invokeClockUpdateAlpha(primary)) {
                    primary.alpha = refl.getClockContainerAlpha(primary) *
                        refl.getClockContainerMagazineAlpha(primary)
                }
            } finally {
                isApplyingClockDepthAlpha = false
            }
        }
    }

    private fun syncClockDepthState(nowMs: Long) {
        HyperLogger.safeRun("syncClockDepthState") {
            if (state.coreHooksFailed ||
                state.isCustomButtonShowing ||
                state.barState != PillConstants.BAR_STATE_KEYGUARD ||
                state.isBouncerShowing ||
                state.isControlCenterVisible ||
                state.goingToFullShade ||
                state.isInDozeOrAod
            ) {
                if (isClockDepthRecessed ||
                    clockDepthAlphaSpring.isRunning ||
                    abs(clockDepthAlphaMultiplier - 1.0f) > 0.002f
                ) {
                    resetClockDepthImmediately()
                }
                return@safeRun
            }

            val wantDepth = state.shouldApplyClockDepth(nowMs)
            val targetAlpha = if (wantDepth) activeConfig.clockDepthAlpha else 1.0f
            if (wantDepth == isClockDepthRecessed &&
                abs(targetAlpha - lastClockDepthTargetAlpha) <= 0.002f
            ) {
                if (wantDepth) {
                    val clockView = resolveClockContainerView()
                    if (clockView != null && clockView.visibility != View.VISIBLE &&
                        state.liveAlpha >= PillConstants.AWAKE_STABLE_ALPHA_THRESHOLD &&
                        !isUserScrollingOrScrolledAboveClockFloor(nowMs)
                    ) {
                        clockView.visibility = View.VISIBLE
                    }
                }
                return@safeRun
            }

            isClockDepthRecessed = wantDepth
            lastClockDepthTargetAlpha = targetAlpha

            if (!clockDepthAlphaSpring.isRunning) {
                clockDepthAlphaHolder.value = clockDepthAlphaMultiplier
                clockDepthAlphaSpring.setStartValue(clockDepthAlphaMultiplier)
            }
            clockDepthAlphaSpring.animateToFinalPosition(targetAlpha)
        }
    }

    // -------------------------------------------------------------------------
    // 6c. Bouncer & Wakefulness Recovery Hooks (verified from MiuiSystemUI.apk)
    // -------------------------------------------------------------------------
    private fun installBouncerAndWakeHooks() {
        val okKpvc = refl.panelControllerClass?.let { panelClass ->
            val expOk = hookMethodSafe(
                panelClass,
                "updateKeyguardElementsExpansionInternal",
                arrayOf(Float::class.javaPrimitiveType!!),
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        HyperLogger.safeRun("KPVC.updateKeyguardElementsExpansionInternal.after") {
                            val panelCtrl = param.thisObject ?: return@safeRun
                            panelControllerRef = WeakReference(panelCtrl)
                            val wasBouncer = state.isBouncerShowing
                            val prevPanelAlpha = state.panelTransitionAlpha
                            refl.getPanelScaleAndAlphaSecond(panelCtrl)?.let {
                                state.panelTransitionAlpha = it.coerceIn(0f, 1f)
                            }
                            refl.isPanelBouncerShowing(panelCtrl)?.let {
                                state.isBouncerShowing = it
                            }
                            state.keyguardRootAlpha = keyguardRootRef?.get()?.let { root ->
                                (root.alpha * root.transitionAlpha).coerceIn(0f, 1f)
                            } ?: state.keyguardRootAlpha
                            if (wasBouncer != state.isBouncerShowing || state.isBouncerShowing) {
                                reconcileStateForBouncer("KPVC.expansion", state.isBouncerShowing)
                            }
                            if (Looper.myLooper() == Looper.getMainLooper()) {
                                pillViewRef?.get()?.syncLiveAlpha(pillCallbacks.computeFastLiveAlpha())
                            }
                            val fraction = (param.args[0] as? Number)?.toFloat() ?: 0f
                            if (fraction >= PillConstants.AWAKE_STABLE_ALPHA_THRESHOLD ||
                                wasBouncer != state.isBouncerShowing ||
                                (prevPanelAlpha < PillConstants.LIVE_ALPHA_DIRECT_THRESHOLD &&
                                    state.panelTransitionAlpha >= PillConstants.LIVE_ALPHA_DIRECT_THRESHOLD)
                            ) {
                                scheduleRender()
                            }
                        }
                    }
                }
            )
            val resetOk = hookMethodSafe(
                panelClass,
                "resetAnimationState",
                emptyArray(),
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        HyperLogger.safeRun("KPVC.resetAnimationState.after") {
                            val panelCtrl = param.thisObject ?: return@safeRun
                            panelControllerRef = WeakReference(panelCtrl)
                            val wasBouncer = state.isBouncerShowing
                            refl.isPanelBouncerShowing(panelCtrl)?.let { state.isBouncerShowing = it }
                            refl.getPanelScaleAndAlphaSecond(panelCtrl)?.let {
                                state.panelTransitionAlpha = it.coerceIn(0f, 1f)
                            }
                            state.keyguardRootAlpha = keyguardRootRef?.get()?.let { root ->
                                (root.alpha * root.transitionAlpha).coerceIn(0f, 1f)
                            } ?: state.keyguardRootAlpha
                            if (wasBouncer != state.isBouncerShowing || state.isBouncerShowing) {
                                reconcileStateForBouncer("KPVC.resetAnimationState", state.isBouncerShowing)
                            }
                            if (Looper.myLooper() == Looper.getMainLooper()) {
                                pillViewRef?.get()?.syncLiveAlpha(pillCallbacks.computeFastLiveAlpha())
                            }
                            scheduleRender()
                        }
                    }
                }
            )
            expOk && resetOk
        } ?: false

        val okKum = refl.panelKumCallbackClass?.let { kumCbClass ->
            hookMethodSafe(
                kumCbClass,
                "onKeyguardBouncerStateChanged",
                arrayOf(Boolean::class.javaPrimitiveType!!),
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        HyperLogger.safeRun("KPVC.kumCb.onKeyguardBouncerStateChanged.after") {
                            val showing = param.args[0] as? Boolean ?: false
                            state.isBouncerShowing = showing
                            refreshLiveAlphaState()
                            reconcileStateForBouncer("onKeyguardBouncerStateChanged($showing)", showing)
                            if (Looper.myLooper() == Looper.getMainLooper()) {
                                pillViewRef?.get()?.syncLiveAlpha(pillCallbacks.computeFastLiveAlpha())
                            }
                            scheduleRender()
                            if (!showing) {
                                scheduleBouncerRecoveryFollowUps()
                            }
                        }
                    }
                }
            )
        } ?: false

        val okSbkvm = refl.sbkvmClass?.let { sbkvmClass ->
            val h1 = hookMethodSafe(
                sbkvmClass,
                "hideBouncer",
                arrayOf(Boolean::class.javaPrimitiveType!!),
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        HyperLogger.safeRun("SBKVM.hideBouncer.after") {
                            state.isBouncerShowing = false
                            refreshLiveAlphaState()
                            reconcileStateForBouncer("SBKVM.hideBouncer", false)
                            scheduleRender()
                            scheduleBouncerRecoveryFollowUps()
                        }
                    }
                }
            )
            val h2 = hookMethodSafe(
                sbkvmClass,
                "reset",
                arrayOf(Boolean::class.javaPrimitiveType!!),
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        HyperLogger.safeRun("SBKVM.reset.after") {
                            refreshLiveAlphaState()
                            scheduleRender()
                        }
                    }
                }
            )
            val h3 = hookMethodSafe(
                sbkvmClass,
                "onDozingChanged",
                arrayOf(Boolean::class.javaPrimitiveType!!),
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        HyperLogger.safeRun("SBKVM.onDozingChanged.after") {
                            val dozing = param.args[0] as? Boolean ?: false
                            if (dozing) collapseImmersiveForSleep()
                            if (!dozing) {
                                handleWakeSignal(
                                    reason = "onDozingChanged(false)",
                                    clearDoze = true,
                                    schedulePostWakeChecks = true
                                )
                            } else {
                                refreshLiveAlphaState()
                                scheduleRender()
                            }
                        }
                    }
                }
            )
            h1 && h2 && h3
        } ?: false

        val okSbkvmCb = refl.sbkvmBouncerCallbackClass?.let { cbClass ->
            val c1 = hookMethodSafe(
                cbClass,
                "onStartingToHide",
                emptyArray(),
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        HyperLogger.safeRun("SBKVM\$1.onStartingToHide.after") {
                            state.isBouncerShowing = false
                            refreshLiveAlphaState()
                            reconcileStateForBouncer("SBKVM.onStartingToHide", false)
                            scheduleRender()
                        }
                    }
                }
            )
            val c2 = hookMethodSafe(
                cbClass,
                "onFullyHidden",
                emptyArray(),
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        HyperLogger.safeRun("SBKVM\$1.onFullyHidden.after") {
                            state.isBouncerShowing = false
                            refreshLiveAlphaState()
                            reconcileStateForBouncer("SBKVM.onFullyHidden", false)
                            scheduleRender()
                            scheduleBouncerRecoveryFollowUps()
                        }
                    }
                }
            )
            val c3 = hookMethodSafe(
                cbClass,
                "onVisibilityChanged",
                arrayOf(Boolean::class.javaPrimitiveType!!),
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        HyperLogger.safeRun("SBKVM\$1.onVisibilityChanged.after") {
                            val visible = param.args[0] as? Boolean ?: false
                            state.isBouncerShowing = visible
                            refreshLiveAlphaState()
                            reconcileStateForBouncer("SBKVM.onVisibilityChanged($visible)", visible)
                            scheduleRender()
                            if (!visible) {
                                scheduleBouncerRecoveryFollowUps()
                            }
                        }
                    }
                }
            )
            c1 && c2 && c3
        } ?: false

        val sleepHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                HyperLogger.safeRun("Wake.onStartedGoingToSleep.after") {
                    handleEnterLockscreenOrSleep("onStartedGoingToSleep", isSleepEvent = true)
                }
            }
        }
        val wakeStartHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                HyperLogger.safeRun("Wake.onStartedWakingUp.after") {
                    wakeCollapseAttemptsForWake = 0
                    handleWakeSignal(
                        reason = "onStartedWakingUp",
                        clearDoze = false,
                        schedulePostWakeChecks = true
                    )
                }
            }
        }
        val wakeFinishHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                HyperLogger.safeRun("Wake.onFinishedWakingUp.after") {
                    handleWakeSignal(
                        reason = "onFinishedWakingUp",
                        clearDoze = true,
                        schedulePostWakeChecks = true
                    )
                }
            }
        }

        val okPanelWake = refl.panelWakeObserverClass?.let { cls ->
            val w1 = hookMethodSafe(cls, "onStartedGoingToSleep", emptyArray(), sleepHook)
            val w2 = hookMethodSafe(cls, "onStartedWakingUp", emptyArray(), wakeStartHook)
            w1 && w2
        } ?: false

        val okWakeDelegate = refl.wakeLifecycleObserverDelegateClass?.let { cls ->
            val d1 = hookMethodSafe(cls, "onStartedGoingToSleep", emptyArray(), sleepHook)
            val d2 = hookMethodSafe(cls, "onStartedWakingUp", emptyArray(), wakeStartHook)
            val d3 = hookMethodSafe(cls, "onFinishedWakingUp", emptyArray(), wakeFinishHook)
            val d4 = hookMethodSafe(cls, "onPostFinishedWakingUp", emptyArray(), wakeFinishHook)
            d1 && d2 && d3 && d4
        } ?: false

        wakeLifecycleHooksInstalled = okPanelWake || okWakeDelegate
        HyperLogger.i(
            "Bouncer/wake hooks installed (kpvc=$okKpvc, kum=$okKum, sbkvm=$okSbkvm, sbkvmCb=$okSbkvmCb, panelWake=$okPanelWake, wakeDelegate=$okWakeDelegate)"
        )
    }

    private fun scheduleBouncerRecoveryFollowUps() {
        mainHandler.removeCallbacks(delayedBouncerRender1)
        mainHandler.removeCallbacks(delayedBouncerRender2)
        if (state.barState == PillConstants.BAR_STATE_SHADE ||
            resolveLiveBarState(resolveContainerViewModel()) == PillConstants.BAR_STATE_SHADE
        ) {
            return
        }
        mainHandler.postDelayed(delayedBouncerRender1, 60L)
        mainHandler.postDelayed(delayedBouncerRender2, 180L)
    }

    private fun reconcileStateForBouncer(reason: String, bouncerShowing: Boolean) {
        if (bouncerShowing) dismissImmersiveImmediately()
        if (state.coreHooksFailed) return
        val now = SystemClock.uptimeMillis()
        bouncerDismissGraceUntilMs = maxOf(
            bouncerDismissGraceUntilMs,
            now + if (bouncerShowing) 500L else 450L
        )
        if (bouncerShowing) {
            lastNsslUserTouchMs = 0L
            isNsslTouchActive = false
            activeScrollDirectionUp = false
            nsslTouchInSeekBar = false
            abortMorphTransition(
                restoreCardTransforms = !state.preferredLockscreenCollapsed,
                reason = "bouncerShowing:$reason"
            )
        }
        val containerVm = resolveContainerViewModel()
        val liveBarState = resolveLiveBarState(containerVm)
        if (liveBarState == PillConstants.BAR_STATE_SHADE) {
            if (state.isGoingToSleep || state.isInFullAod || !state.isDeviceInteractive) {
                return
            }
            if (!bouncerShowing) {
                mainHandler.removeCallbacks(delayedBouncerRender1)
                mainHandler.removeCallbacks(delayedBouncerRender2)
                if (lastObservedBarState == PillConstants.BAR_STATE_SHADE) {
                    ensureUnlockedShadeReleased("bouncerUnlock:$reason")
                } else {
                    handleEnterUnlockedShade(
                        "bouncerUnlock:$reason",
                        fromBarState = lastObservedBarState,
                        resetOwnScrollIfNeeded = true
                    )
                }
            }
            return
        }
        if (liveBarState != PillConstants.BAR_STATE_KEYGUARD || state.goingToFullShade) {
            return
        }

        refreshContainerAndPowerState()
        if (state.preferredLockscreenCollapsed) {
            val collapsedAction = Runnable {
                HyperLogger.safeRun("bouncer.reconcileCollapsed") {
                    if (!state.preferredLockscreenCollapsed) return@safeRun
                    val curNow = SystemClock.uptimeMillis()
                    if (bouncerShowing) {
                        pillViewRef?.get()?.hideImmediately()
                    } else if (state.isNotificationStackExpanded &&
                        containerVm != null &&
                        hasAnyPillContentForCollapse(containerVm) &&
                        (curNow - lastWakeCollapseAttemptMs) >= 120L
                    ) {
                        lastWakeCollapseAttemptMs = curNow
                        val res = dispatchCollapseToNumber(containerVm)
                        HyperLogger.d {
                            "Bouncer cancel collapse ($reason, prefCol=true): before=${res.beforeState} " +
                                "after=${res.afterState} inNum=${res.inNum} alpha=${res.numAlpha} " +
                                "triggered=${res.triggered} already=${res.alreadyCollapsed}"
                        }
                        if (res.afterState == "NUMBER") {
                            state.collapseRestoreExhausted = false
                            state.syntheticLowPriorityCollapseActive = false
                            state.syntheticSwipeCollapseActive = false
                        }
                        refreshContainerAndPowerState()
                    }
                    syncLockscreenCardsSuppression(curNow, forceMediaScan = state.hasActiveMedia)
                    syncClockStretchState(curNow)
                    syncClockDepthState(curNow)
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                collapsedAction.run()
            } else {
                mainHandler.post(collapsedAction)
            }
            return
        }

        // Stack mode (preferredLockscreenCollapsed == false): NEVER force back to Pill on Bouncer cancel
        if (bouncerShowing) return
        val isInNum = containerVm?.let { refl.getContainerIsInNumState(it) }
        val numAlpha = containerVm?.let { refl.getContainerNumStateAlpha(it) }
        val hyperOsCollapsedToNumber = state.isContainerInNumberState ||
            isInNum == true ||
            (numAlpha != null && numAlpha < 0.99f) ||
            hasAnyHiddenNormalRow(getStackView()) ||
            (state.isNotificationCountViewVisible && (state.containerStackStateName == null || isInNum == null))
        if (!hyperOsCollapsedToNumber || (now - lastBouncerStackRestoreMs) < 90L) {
            return
        }
        lastBouncerStackRestoreMs = now
        val restoreAction = Runnable {
            HyperLogger.safeRun("bouncerCancel.restoreStack") {
                if (state.preferredLockscreenCollapsed) return@safeRun
                val stackBefore = state.containerStackStateName
                releaseCollapsedNumStateIfNeeded(
                    reason = "bouncerCancel:$reason",
                    allowClickShowList = true,
                    resetOwnScrollIfNeeded = false
                )
                HyperLogger.d {
                    "Restored full Stack after Bouncer cancel ($reason, stackBefore=$stackBefore, " +
                        "stackAfter=${state.containerStackStateName}, numVisible=${state.isNotificationCountViewVisible}, prefCol=false)"
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            restoreAction.run()
        } else {
            mainHandler.post(restoreAction)
        }
    }

    // -------------------------------------------------------------------------
    // 7. Sealed AOD / Lifecycle Media Suppression (ZERO ViewState.applyToView hook)
    // -------------------------------------------------------------------------
    private fun installMediaSuppressionHooks() {
        val headerClass = refl.miuiMediaHeaderClass
        if (headerClass != null) {
            val reEnforceHook = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (isApplyingCardSuppression) return
                    if (morphController.isActive &&
                        morphController.currentProgress < 0.99f &&
                        morphController.shouldDeferCardSuppression
                    ) {
                        HyperLogger.safeRun("MiuiMediaHeaderView.lifecycle.morphGuard") {
                            val view = param.thisObject as? View ?: return@safeRun
                            if (morphController.state == PillStackMorphController.MorphState.SCRUBBING_FROM_STACK &&
                                morphController.currentProgress <= PillStackMorphController.COLLAPSE_HANDOFF_PROGRESS
                            ) {
                                withCardSuppressionGuard {
                                    if (view.alpha != 0f) view.alpha = 0f
                                    if (view.transitionAlpha != 0f) view.transitionAlpha = 0f
                                }
                            } else {
                                morphController.reapplyCardTransformsNow(view)
                            }
                        }
                        return
                    }
                    if (morphController.shouldDeferCardSuppression) return
                    HyperLogger.safeRun("MiuiMediaHeaderView.lifecycle.after") {
                        val view = param.thisObject as? View ?: return@safeRun
                        cacheMiMediaViewIfNeeded(view)
                        if (view === miMediaContainerRef?.get() &&
                            state.hasActiveMedia &&
                            state.shouldSuppressLockscreenCards() &&
                            !morphController.isManagingView(view)
                        ) {
                            enforceMiMediaSuppressed(view)
                        }
                    }
                }
            }
            hookMethodSafe(headerClass, "updateClipping", emptyArray(), reEnforceHook)
            hookMethodSafe(headerClass, "setSuperVisibility", arrayOf(Int::class.javaPrimitiveType!!), reEnforceHook)
            hookMethodSafe(headerClass, "setVisibility", arrayOf(Int::class.javaPrimitiveType!!), reEnforceHook)
            hookMethodSafe(headerClass, "setAnimateHeight", arrayOf(Int::class.javaPrimitiveType!!), reEnforceHook)
            hookMethodSafe(headerClass, "onAttachedToWindow", emptyArray(), reEnforceHook)
        }

        refl.miuiMediaNotifCtrlClass?.let { mediaCtrlClass ->
            refl.mediaDataClass?.let { dataClass ->
                hookMethodSafe(
                    mediaCtrlClass, "access\$setTopMediaData", arrayOf(mediaCtrlClass, dataClass),
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            HyperLogger.safeRun("MiuiMedia.clearTop") {
                                val data = param.args[1]
                                if (data == null || !refl.mediaActive(data)) mediaTracker?.bindHeader(null, null)
                            }
                        }
                    }
                )
            }
            hookMethodSafe(
                mediaCtrlClass,
                "setVisibility",
                arrayOf(Boolean::class.javaPrimitiveType!!),
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (isApplyingCardSuppression) return
                        HyperLogger.safeRun("MiuiMediaNotifCtrl.setVisibility.after") {
                            refl.getMiuiMediaCtrlContainer(param.thisObject)?.let { cacheMiMediaViewIfNeeded(it) }
                            syncLockscreenCardsSuppression(SystemClock.uptimeMillis(), forceMediaScan = false)
                        }
                    }
                }
            )
        }

        refl.miuiMediaViewCtrlClass?.let { mediaViewCtrlClass ->
            hookMethodSafe(
                mediaViewCtrlClass,
                "onFullAodStateChanged",
                arrayOf(Boolean::class.javaPrimitiveType!!),
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        HyperLogger.safeRun("MiuiMediaViewCtrl.onFullAodStateChanged.after") {
                            val nextFullAod = param.args[0] as Boolean
                            val now = SystemClock.uptimeMillis()
                            if (nextFullAod && state.isDeviceInteractive && now < wakeForcedAwakeUntilMs) {
                                return@safeRun
                            }
                            state.isInFullAod = nextFullAod
                            if (nextFullAod) {
                                collapseImmersiveForSleep()
                                mainHandler.removeCallbacks(delayedAodHandoffCheck)
                                abortMorphTransition(
                                    restoreCardTransforms = !state.preferredLockscreenCollapsed,
                                    reason = "fullAodChanged"
                                )
                                syncLockscreenCardsSuppression(now, forceMediaScan = state.hasActiveMedia)
                            }
                            syncPillAodVisualMode(now)
                            if (!isApplyingCardSuppression) {
                                syncLockscreenCardsSuppression(now, forceMediaScan = false)
                            }
                            scheduleRender()
                        }
                    }
                }
            )
            refl.mediaDataClass?.let { mediaDataClass ->
                hookMethodSafe(
                    mediaViewCtrlClass,
                    "bindMediaData",
                    arrayOf(mediaDataClass),
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (isApplyingCardSuppression) return
                            HyperLogger.safeRun("MiuiMediaViewCtrl.bindMediaData.after") {
                                bindNativeMedia(param.thisObject, param.args[0])
                                syncLockscreenCardsSuppression(SystemClock.uptimeMillis(), forceMediaScan = false)
                            }
                        }
                    }
                )
            }
        }

        refl.fullAodCtrlClass?.let { fullAodClass ->
            val aodMediaHook = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (isApplyingCardSuppression) return
                    HyperLogger.safeRun("FullAodCtrl.mediaTransition.after") {
                        syncLockscreenCardsSuppression(SystemClock.uptimeMillis(), forceMediaScan = false)
                        scheduleRender()
                    }
                }
            }
            hookMethodSafe(fullAodClass, "updateMediaNotificationStyle", emptyArray(), aodMediaHook)
            hookMethodSafe(fullAodClass, "finishForMediaNotificationAnim", emptyArray(), aodMediaHook)
            hookMethodSafe(fullAodClass, "completeFullAodAnim", emptyArray(), aodMediaHook)
        }
    }

    // -------------------------------------------------------------------------
    // 8. Event-Driven Focus / Live Ongoing Notification Hooks
    // -------------------------------------------------------------------------
    private fun installFocusNotificationHooks() {
        refl.nsslClass?.let { nsslClass ->
            hookMethodSafe(
                nsslClass,
                "onViewAdded",
                arrayOf(View::class.java),
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        HyperLogger.safeRun("NSSL.onViewAdded.after") {
                            (param.thisObject as? View)?.let { ensureNsslMorphLayoutListenerInstalled(it) }
                            val child = param.args[0] as? View ?: return@safeRun
                            if (refl.isExpandableRow(child)) {
                                if (Looper.myLooper() == Looper.getMainLooper()) {
                                    if (morphController.state == PillStackMorphController.MorphState.SCRUBBING_FROM_STACK &&
                                        morphController.currentProgress <= PillStackMorphController.COLLAPSE_HANDOFF_PROGRESS
                                    ) {
                                        withCardSuppressionGuard {
                                            if (child.alpha != 0f) child.alpha = 0f
                                            if (child.transitionAlpha != 0f) child.transitionAlpha = 0f
                                        }
                                        enforceZeroAlphaOnAllNsslChildrenDuringScrub()
                                    } else if (morphController.isActive &&
                                        morphController.currentProgress < 0.99f &&
                                        morphController.shouldDeferCardSuppression
                                    ) {
                                        morphController.reapplyCardTransformsNow()
                                    } else if (!morphController.shouldDeferCardSuppression &&
                                        shouldSuppressNonFocusNormalRows() &&
                                        state.mustHideNormalRow(refl.isRowNumStateAlphaHidden(child), alreadyHeld = false)
                                    ) {
                                        enforceNormalRowSuppressed(child)
                                        suppressedNormalRows.add(child)
                                        hasSuppressedNormalRows = true
                                        unlockedShadeReleasedClean = false
                                    }
                                }
                                scheduleFocusScanAndRender()
                            }
                        }
                    }
                }
            )
            hookMethodSafe(
                nsslClass,
                "onViewRemoved",
                arrayOf(View::class.java),
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        HyperLogger.safeRun("NSSL.onViewRemoved.after") {
                            val child = param.args[0] as? View ?: return@safeRun
                            morphController.onCardViewRemoved(child)
                            if (suppressedFocusRows.remove(child)) {
                                restoreSingleFocusRow(child)
                                hasSuppressedFocusRows = suppressedFocusRows.isNotEmpty()
                            }
                            if (suppressedNormalRows.remove(child)) {
                                restoreSingleNormalRow(child)
                                hasSuppressedNormalRows = suppressedNormalRows.isNotEmpty()
                            }
                            if (refl.isExpandableRow(child)) {
                                scheduleFocusScanAndRender()
                            }
                        }
                    }
                }
            )
            installNsslDispatchTouchHook(nsslClass)
            installNsslTouchAndDozeHooks(nsslClass)
        }

        refl.expandableRowClass?.let { rowClass ->
            hookMethodSafe(
                rowClass,
                "onNotificationUpdated",
                emptyArray(),
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        HyperLogger.safeRun("Row.onNotificationUpdated.after") {
                            if (Looper.myLooper() == Looper.getMainLooper()) {
                                if (morphController.state == PillStackMorphController.MorphState.SCRUBBING_FROM_STACK &&
                                    morphController.currentProgress <= PillStackMorphController.COLLAPSE_HANDOFF_PROGRESS
                                ) {
                                    enforceZeroAlphaOnAllNsslChildrenDuringScrub()
                                } else if (morphController.isActive &&
                                    morphController.currentProgress < 0.99f &&
                                    morphController.shouldDeferCardSuppression
                                ) {
                                    morphController.reapplyCardTransformsNow()
                                }
                            }
                            scheduleFocusScanAndRender()
                        }
                    }
                }
            )
            hookMethodSafe(
                rowClass,
                "setRemoved",
                emptyArray(),
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        HyperLogger.safeRun("Row.setRemoved.after") {
                            val row = param.thisObject as? View
                            if (row != null) {
                                morphController.onCardViewRemoved(row)
                                if (suppressedFocusRows.remove(row)) {
                                    restoreSingleFocusRow(row)
                                    hasSuppressedFocusRows = suppressedFocusRows.isNotEmpty()
                                }
                                if (suppressedNormalRows.remove(row)) {
                                    restoreSingleNormalRow(row)
                                    hasSuppressedNormalRows = suppressedNormalRows.isNotEmpty()
                                }
                            }
                            scheduleFocusScanAndRender()
                        }
                    }
                }
            )
            hookMethodSafe(
                rowClass,
                "updateClipping",
                emptyArray(),
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (isApplyingCardSuppression) return
                        if (morphController.isActive &&
                            morphController.currentProgress < 0.99f &&
                            morphController.shouldDeferCardSuppression
                        ) {
                            HyperLogger.safeRun("Row.updateClipping.morphGuard") {
                                val row = param.thisObject as? View ?: return@safeRun
                                if (morphController.state == PillStackMorphController.MorphState.SCRUBBING_FROM_STACK &&
                                    morphController.currentProgress <= PillStackMorphController.COLLAPSE_HANDOFF_PROGRESS
                                ) {
                                    withCardSuppressionGuard {
                                        if (row.alpha != 0f) row.alpha = 0f
                                        if (row.transitionAlpha != 0f) row.transitionAlpha = 0f
                                    }
                                } else {
                                    morphController.reapplyCardTransformsNow(row)
                                }
                            }
                            return
                        }
                        if (morphController.shouldDeferCardSuppression ||
                            (!hasSuppressedFocusRows && !hasSuppressedNormalRows)
                        ) return
                        HyperLogger.safeRun("Row.updateClipping.after") {
                            val row = param.thisObject as? View ?: return@safeRun
                            if (morphController.isManagingView(row)) return@safeRun
                            if (!state.shouldSuppressLockscreenCards()) return@safeRun
                            if (hasSuppressedFocusRows && suppressedFocusRows.contains(row) && state.hasActiveFocusItems) {
                                enforceFocusRowSuppressed(row)
                            } else if (hasSuppressedNormalRows && suppressedNormalRows.contains(row)) {
                                enforceNormalRowSuppressed(row)
                            }
                        }
                    }
                }
            )
            val touchBlockHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!hasSuppressedFocusRows && !hasSuppressedNormalRows) return
                    val row = param.thisObject as? View ?: return
                    if (!state.shouldSuppressLockscreenCards()) return
                    if ((hasSuppressedFocusRows && suppressedFocusRows.contains(row) && state.hasActiveFocusItems) ||
                        (hasSuppressedNormalRows && suppressedNormalRows.contains(row))
                    ) {
                        param.result = false
                    }
                }
            }
            hookMethodSafe(rowClass, "onInterceptTouchEvent", arrayOf(MotionEvent::class.java), touchBlockHook)
            hookMethodSafe(rowClass, "onTouchEvent", arrayOf(MotionEvent::class.java), touchBlockHook)
        }

        refl.miuiNotificationListenerClass?.let { listenerClass ->
            val postRescan = {
                mainHandler.post {
                    if (shouldSkipHomeFocusScan()) {
                        hasDeferredHomeFocusScan = true
                        return@post
                    }
                    scheduleFocusScanAndRender()
                    mainHandler.removeCallbacks(delayedNotifEventRescan)
                    mainHandler.postDelayed(delayedNotifEventRescan, 150L)
                }
            }
            val postedOk = hookMethodSafe(
                listenerClass,
                "onNotificationPosted",
                arrayOf(StatusBarNotification::class.java, NotificationListenerService.RankingMap::class.java),
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        HyperLogger.safeRun("NotifListener.onNotificationPosted.after") {
                            postRescan()
                        }
                    }
                }
            )
            val removedOk = hookMethodSafe(
                listenerClass,
                "onNotificationRemoved",
                arrayOf(
                    StatusBarNotification::class.java,
                    NotificationListenerService.RankingMap::class.java,
                    Int::class.javaPrimitiveType!!
                ),
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        HyperLogger.safeRun("NotifListener.onNotificationRemoved.after") {
                            val removedKey = (param.args[0] as? StatusBarNotification)?.key
                            mainHandler.post {
                                if (removedKey != null) {
                                    focusExtractor.onNotificationRemoved(removedKey)
                                }
                                if (shouldSkipHomeFocusScan()) {
                                    hasDeferredHomeFocusScan = true
                                    return@post
                                }
                                scheduleFocusScanAndRender()
                                mainHandler.removeCallbacks(delayedNotifEventRescan)
                                mainHandler.postDelayed(delayedNotifEventRescan, 150L)
                            }
                        }
                    }
                }
            )
            HyperLogger.i("NotificationListener hooks installed (cls=${listenerClass.simpleName}, posted=$postedOk, removed=$removedOk)")
        }
    }

    private fun installNsslDispatchTouchHook(nsslClass: Class<*>) {
        if (nsslDispatchHookInstalled) return
        val dispatchMethod = refl.getDeclaredDispatchTouchEvent(nsslClass) ?: return
        if (!installedHooks.add(dispatchMethod)) return
        nsslDispatchHookInstalled = true

        XposedBridge.hookMethod(
            dispatchMethod,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (state.coreHooksFailed) return
                    val event = param.args[0] as? MotionEvent ?: return
                    val action = event.actionMasked

                    // Block empty-space / collapsed stack drags so HyperOS cannot peek normal rows over the pill
                    if (action == MotionEvent.ACTION_DOWN) {
                        isHoldingStackTouchFromPanel = false
                        isTrackingStackCollapseSwipe = false
                        isScrubbingStackCollapse = false
                        isConsumingStackCollapseTouch = false
                        stackCollapseDisqualified = false
                        recycleStackCollapseVelocityTracker()
                        if (shouldBlockCollapsedKeyguardTouch()) {
                            isBlockingNsslTouchSession = true
                            isNsslTouchActive = false
                            activeScrollDirectionUp = false
                            nsslTouchInSeekBar = false
                            (param.thisObject as? View)?.let { refl.setNsslTouchDiscardedByNumState(it, true) }
                            param.result = false
                            return
                        }
                        isBlockingNsslTouchSession = false
                    } else if (isBlockingNsslTouchSession) {
                        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                            isBlockingNsslTouchSession = false
                            isNsslTouchActive = false
                            activeScrollDirectionUp = false
                            nsslTouchInSeekBar = false
                        }
                        param.result = false
                        return
                    } else if (isScrubbingStackCollapse) {
                        val touchStack = param.thisObject as? ViewGroup
                        if (touchStack != null && handleStackSwipeDownCollapseTouch(touchStack, event, param)) {
                            return
                        }
                    } else if (isConsumingStackCollapseTouch) {
                        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                            isConsumingStackCollapseTouch = false
                            isTrackingStackCollapseSwipe = false
                            stackCollapseDisqualified = false
                        }
                        param.result = true
                        return
                    }

                    // Universal interactive swipe-down scrub / collapse on NSSL (and mid-air reversal during SETTLING_TO_STACK)
                    val touchStack = param.thisObject as? ViewGroup
                    val allowScrub = isStackSwipeDownCollapseEligible() ||
                        (morphController.state == PillStackMorphController.MorphState.SETTLING_TO_STACK &&
                            state.barState == PillConstants.BAR_STATE_KEYGUARD &&
                            !state.isControlCenterVisible &&
                            !state.isBouncerShowing &&
                            !state.goingToFullShade &&
                            state.isDeviceInteractive &&
                            !state.isInAodVisualMode)
                    if (allowScrub) {
                        if (touchStack != null && handleStackSwipeDownCollapseTouch(touchStack, event, param)) {
                            return
                        }
                    } else if (isTrackingStackCollapseSwipe) {
                        isTrackingStackCollapseSwipe = false
                        stackCollapseDisqualified = true
                        recycleStackCollapseVelocityTracker()
                    }

                    // Not a collapse after all: let the panel see the rest of it (swipe up to unlock).
                    if (isHoldingStackTouchFromPanel && !isTrackingStackCollapseSwipe) {
                        isHoldingStackTouchFromPanel = false
                        touchStack?.parent?.requestDisallowInterceptTouchEvent(false)
                    }

                    if (touchStack != null) {
                        updateNsslScrollDirectionTracking(touchStack, event)
                    }

                    if (!isForwardingTouch &&
                        (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE) &&
                        state.barState == PillConstants.BAR_STATE_KEYGUARD &&
                        !state.goingToFullShade &&
                        state.isDeviceInteractive &&
                        !state.isBouncerShowing &&
                        !state.isControlCenterVisible
                    ) {
                        val touchNow = SystemClock.uptimeMillis()
                        lastNsslUserTouchMs = touchNow
                        if (!state.preferredLockscreenCollapsed && activeScrollDirectionUp) {
                            pendingInteractorStateOnlyY = Float.NaN
                        }
                        if (action == MotionEvent.ACTION_DOWN && !state.preferredLockscreenCollapsed) {
                            if (touchNow >= state.userExpandingStackUntilMs) {
                                state.expandClampWindowUntilMs = 0L
                            }
                            if (state.userExpandingStackUntilMs > 0L) {
                                state.userExpandingStackUntilMs = 0L
                                mainHandler.removeCallbacks(expandLatchExpiryRunnable)
                            }
                        }
                    }

                    val suppressAll = state.shouldSuppressLockscreenCards()
                    val suppressMedia = suppressAll && state.hasActiveMedia
                    val suppressFocus = suppressAll && hasSuppressedFocusRows
                    val suppressNormal = suppressAll && hasSuppressedNormalRows
                    if (!suppressMedia && !suppressFocus && !suppressNormal) return
                    if (action != MotionEvent.ACTION_DOWN) return

                    HyperLogger.safeRun("NSSL.dispatchTouchEvent.before") {
                        val stack = param.thisObject as? ViewGroup ?: return@safeRun
                        val targetMedia = if (suppressMedia) miMediaContainerRef?.get() else null
                        val rawX = event.rawX
                        val rawY = event.rawY

                        var hitSuppressed = targetMedia != null && isRawPointInView(targetMedia, rawX, rawY)
                        if (!hitSuppressed && suppressFocus) {
                            for (row in suppressedFocusRows) {
                                if (isRawPointInView(row, rawX, rawY)) {
                                    hitSuppressed = true
                                    break
                                }
                            }
                        }
                        if (!hitSuppressed && suppressNormal) {
                            for (row in suppressedNormalRows) {
                                if (isRawPointInView(row, rawX, rawY)) {
                                    hitSuppressed = true
                                    break
                                }
                            }
                        }
                        if (!hitSuppressed) return@safeRun

                        var hitsOtherVisibleChild = false
                        val childCount = stack.childCount
                        for (i in 0 until childCount) {
                            val child = stack.getChildAt(i) ?: continue
                            val isSuppressedChild = (child === targetMedia) ||
                                (suppressFocus && suppressedFocusRows.contains(child)) ||
                                (suppressNormal && suppressedNormalRows.contains(child))
                            if (!isSuppressedChild &&
                                child.visibility == View.VISIBLE &&
                                child.alpha > 0.05f &&
                                isRawPointInView(child, rawX, rawY)
                            ) {
                                hitsOtherVisibleChild = true
                                break
                            }
                        }
                        if (!hitsOtherVisibleChild) {
                            param.result = false
                        }
                    }
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!isTrackingStackCollapseSwipe || !morphController.isSettling ||
                        param.hasThrowable() || state.coreHooksFailed
                    ) return
                    val event = param.args[0] as? MotionEvent ?: return
                    if (event.actionMasked != MotionEvent.ACTION_DOWN) return
                    // The translated rows can temporarily miss a DOWN inside the stack.
                    // Retain this eligible stream until the direction is known, otherwise
                    // the panel intercepts MOVE before the spring can be caught.
                    val stack = param.thisObject as? ViewGroup ?: return
                    stack.parent?.requestDisallowInterceptTouchEvent(true)
                    isHoldingStackTouchFromPanel = true
                    param.result = true
                }
            }
        )
    }

    private fun isStackSwipeDownCollapseEligible(): Boolean {
        if (state.coreHooksFailed ||
            state.barState != PillConstants.BAR_STATE_KEYGUARD ||
            state.goingToFullShade ||
            !state.isDeviceInteractive ||
            state.isGoingToSleep ||
            state.isInDozeOrAod ||
            state.isBouncerShowing ||
            state.isControlCenterVisible ||
            !state.hasAnyLockscreenContent
        ) {
            return false
        }
        val isReversingExpand = morphController.state == PillStackMorphController.MorphState.SETTLING_TO_STACK
        if (!isReversingExpand &&
            (state.preferredLockscreenCollapsed ||
                state.isSyntheticPillCollapse() ||
                state.shouldShowPill())
        ) {
            return false
        }
        val liveStackState = resolveContainerViewModel()?.let {
            refl.getContainerStackStateName(it)
        } ?: state.containerStackStateName
        if (liveStackState == "LIST") return false
        val isShowingPill = pillViewRef?.get()?.let {
            it.isCurrentlyShowing && it.visibility == View.VISIBLE && !it.isMorphVisualActive
        } == true
        return !isShowingPill || isReversingExpand
    }

    private fun updateNsslScrollDirectionTracking(stack: ViewGroup, event: MotionEvent) {
        if (isForwardingTouch ||
            state.barState != PillConstants.BAR_STATE_KEYGUARD ||
            state.goingToFullShade ||
            !state.isDeviceInteractive ||
            state.isBouncerShowing ||
            state.isControlCenterVisible ||
            state.preferredLockscreenCollapsed
        ) {
            isNsslTouchActive = false
            activeScrollDirectionUp = false
            nsslTouchInSeekBar = false
            return
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isNsslTouchActive = true
                activeScrollDirectionUp = false
                nsslTouchDownRawX = event.rawX
                nsslTouchDownRawY = event.rawY
                nsslTouchInSeekBar = isRawPointInMediaSeekBar(event.rawX, event.rawY)
            }
            MotionEvent.ACTION_MOVE -> {
                if (isNsslTouchActive && !nsslTouchInSeekBar) {
                    val dx = event.rawX - nsslTouchDownRawX
                    val dy = event.rawY - nsslTouchDownRawY
                    val touchSlop = ViewConfiguration.get(stack.context).scaledTouchSlop.toFloat()
                    if (dy < -touchSlop && abs(dy) > abs(dx) * 1.2f) {
                        activeScrollDirectionUp = true
                    } else if (dy > touchSlop * 0.5f && abs(dy) > abs(dx)) {
                        activeScrollDirectionUp = false
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val wasUp = activeScrollDirectionUp
                isNsslTouchActive = false
                activeScrollDirectionUp = false
                nsslTouchInSeekBar = false
                if (wasUp) {
                    scheduleRender()
                }
            }
        }
    }

    private fun isRawPointInMediaSeekBar(rawX: Float, rawY: Float): Boolean {
        val mediaRoot = miMediaContainerRef?.get() ?: return false
        if (!mediaRoot.isAttachedToWindow || mediaRoot.visibility != View.VISIBLE) return false
        val density = mediaRoot.resources.displayMetrics.density
        val padY = 12f * density

        if (refl.idMediaProgressBar != 0) {
            val seekView = mediaRoot.findViewById<View>(refl.idMediaProgressBar)
            if (seekView != null && seekView.isShown && seekView.width > 0 && seekView.height > 0) {
                seekView.getLocationOnScreen(tempScreenLoc)
                if (rawX >= tempScreenLoc[0] &&
                    rawX <= tempScreenLoc[0] + seekView.width &&
                    rawY >= tempScreenLoc[1] - padY &&
                    rawY <= tempScreenLoc[1] + seekView.height + padY
                ) {
                    return true
                }
            }
        }
        return containsHitAbsSeekBar(mediaRoot, rawX, rawY, padY)
    }

    private fun containsHitAbsSeekBar(view: View, rawX: Float, rawY: Float, padY: Float): Boolean {
        if (view.visibility != View.VISIBLE) return false
        if (view is AbsSeekBar && view.width > 0 && view.height > 0) {
            view.getLocationOnScreen(tempScreenLoc)
            return rawX >= tempScreenLoc[0] &&
                rawX <= tempScreenLoc[0] + view.width &&
                rawY >= tempScreenLoc[1] - padY &&
                rawY <= tempScreenLoc[1] + view.height + padY
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val child = view.getChildAt(i) ?: continue
                if (containsHitAbsSeekBar(child, rawX, rawY, padY)) return true
            }
        }
        return false
    }

    private fun obtainStackCollapseVelocityTracker(): VelocityTracker {
        val existing = stackCollapseVelocityTracker
        if (existing != null) {
            existing.clear()
            return existing
        }
        return VelocityTracker.obtain().also { stackCollapseVelocityTracker = it }
    }

    private fun recycleStackCollapseVelocityTracker() {
        stackCollapseVelocityTracker?.recycle()
        stackCollapseVelocityTracker = null
    }

    private fun ensureNsslMorphLayoutListenerInstalled(nsslView: View) {
        val prev = observedNsslMorphLayoutView?.get()
        if (prev === nsslView) return
        prev?.removeOnLayoutChangeListener(nsslMorphLayoutListener)
        nsslView.addOnLayoutChangeListener(nsslMorphLayoutListener)
        observedNsslMorphLayoutView = WeakReference(nsslView)
    }

    private fun enforceZeroAlphaOnAllNsslChildrenDuringScrub() {
        val stackView = getStackView() ?: return
        withCardSuppressionGuard {
            val childCount = stackView.childCount
            for (i in 0 until childCount) {
                val child = stackView.getChildAt(i) ?: continue
                if (child.visibility == View.GONE) continue
                val isMorphable = (refl.isExpandableRow(child) && !refl.isRowRemoved(child)) ||
                    refl.miuiMediaHeaderClass?.isInstance(child) == true ||
                    child === miMediaContainerRef?.get() ||
                    (refl.idMiMediaControls != 0 && child.id == refl.idMiMediaControls)
                if (!isMorphable) continue
                if (child.alpha != 0f) child.alpha = 0f
                if (child.transitionAlpha != 0f) child.transitionAlpha = 0f
            }
        }
    }

    private fun scheduleMorphSafetyWatchdog() {
        mainHandler.removeCallbacks(morphSafetyWatchdogRunnable)
        val morphState = morphController.state
        if (morphState == PillStackMorphController.MorphState.SETTLING_TO_PILL ||
            morphState == PillStackMorphController.MorphState.SETTLING_TO_STACK
        ) {
            mainHandler.postDelayed(morphSafetyWatchdogRunnable, MORPH_SAFETY_WATCHDOG_MS)
        }
    }

    private fun abortMorphTransition(restoreCardTransforms: Boolean, reason: String) {
        mainHandler.removeCallbacks(morphSafetyWatchdogRunnable)
        cancelExpandFallback()
        resetMorphClockScrubState()
        isTrackingStackCollapseSwipe = false
        isScrubbingStackCollapse = false
        isConsumingStackCollapseTouch = false
        stackCollapseDisqualified = false
        recycleStackCollapseVelocityTracker()
        pillViewRef?.get()?.setMorphCardFrozen(false)
        morphController.abortAndReset(
            restoreCardTransforms = restoreCardTransforms,
            currentlyCollapsed = state.preferredLockscreenCollapsed,
            reason = reason
        )
        if (restoreCardTransforms) {
            restoreAllMiMediaViews(miMediaContainerRef?.get())
            restoreAllFocusRows(ignoreMorphGuard = true)
            restoreAllNormalRows(ignoreMorphGuard = true)
            restoreAllLiveNsslChildren()
            findOrGetMiMediaContainerView(forceScan = state.hasActiveMedia)?.let {
                restoreMediaViewTree(it)
            }
        }
        lastRenderInputs = null
    }

    /**
     * Starts the Pill's AOD <-> lockscreen transition ahead of the next render. A morph in flight
     * must be aborted first, so it can put its rows back before the Pill changes look.
     */
    private fun syncPillAodVisualMode(nowMs: Long) {
        if (state.isInAodVisualMode) collapseImmersiveForSleep()
        if (morphController.isActive) return
        val apply = {
            pillViewRef?.get()?.setAodVisualMode(
                inAod = state.isInAodVisualMode,
                animate = shouldAnimatePillAod(nowMs)
            )
            Unit
        }
        if (Looper.myLooper() == Looper.getMainLooper()) apply() else mainHandler.post(apply)
    }

    /**
     * The device stops being interactive a moment before HyperOS reports Full AOD. That gap still
     * animates; only a panel that is really dark snaps.
     */
    private fun shouldAnimatePillAod(nowMs: Long): Boolean = !state.isScreenCompletelyOffOrBlackAod(nowMs)

    private fun restoreAllLiveNsslChildren() {
        val stackView = getStackView() ?: return
        withCardSuppressionGuard {
            val childCount = stackView.childCount
            for (i in 0 until childCount) {
                val child = stackView.getChildAt(i) ?: continue
                if (child.visibility == View.GONE) continue
                val isMedia = refl.miuiMediaHeaderClass?.isInstance(child) == true ||
                    child === miMediaContainerRef?.get() ||
                    (refl.idMiMediaControls != 0 && child.id == refl.idMiMediaControls)
                if (isMedia) {
                    restoreMediaViewTree(child)
                } else if (refl.isExpandableRow(child) && !refl.isRowRemoved(child)) {
                    // Never zero outer row.translationY (owned by HyperOS SSAInj.updateChild2)
                    // and never touch inner children inside ExpandableNotificationRow.
                    if (child.clipBounds != null) child.clipBounds = null
                    if (child.visibility == View.INVISIBLE) child.visibility = View.VISIBLE
                    if (child.alpha != 1.0f) child.alpha = 1.0f
                    if (child.transitionAlpha != 1.0f) child.transitionAlpha = 1.0f
                    if (child.scaleX != 1.0f) child.scaleX = 1.0f
                    if (child.scaleY != 1.0f) child.scaleY = 1.0f
                    refl.restoreRowNumStateAlphaIfHidden(child)
                    refl.invokeExpandableUpdateClipping(child)
                    child.invalidate()
                }
            }
        }
    }

    /**
     * Builds the exact 4-tier Pill Carousel order with `includeCollapsed = true` without mutating
     * `state.userSelectedCardKey` while still in SHOW_STACK, so Collapse pre-binds the exact final
     * priority card before Frame 0 of the shell morph.
     */
    private fun buildCollapsedPreviewCarouselCards(): List<PillCard> {
        val allGroups = state.appNotifGroups
        val focusList = state.focusItems
        val result = ArrayList<PillCard>(2 + focusList.size + PillConstants.MAX_INDIVIDUAL_APP_CARDS)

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
        if (allGroups.isEmpty() && state.notificationCount > 0) {
            result.add(
                PillCard.CollapsedNotifications(
                    count = state.notificationCount,
                    labelText = state.notificationLabelText,
                    isZenMode = state.isZenModeEnabled
                )
            )
        }

        // Tier 2: Focus / Live Activities
        if (focusList.isNotEmpty()) {
            result.addAll(focusList)
        }

        // Tier 3: Media
        state.media?.let { result.add(PillCard.Media(it)) }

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
                    isZenMode = state.isZenModeEnabled
                )
            )
        }

        return result
    }

    private fun preparePillForCollapseMorph(pill: HyperPillView, keepHidden: Boolean = false) {
        val cards = buildCollapsedPreviewCarouselCards()
        if (cards.isEmpty()) return
        val candidateKey = collapseCardMemory.candidateKey(state)
        val matchedIdx = if (candidateKey != null) {
            cards.indexOfFirst { it.cardKey == candidateKey }
        } else {
            -1
        }
        val activeIdx = if (matchedIdx >= 0) {
            state.userSelectedCardKey = candidateKey
            matchedIdx
        } else {
            if (state.userSelectedCardKey != null) state.userSelectedCardKey = null
            0
        }
        pill.setMorphCardFrozen(false)
        if (keepHidden) {
            pill.prepareCardForHiddenMorph(
                cards = cards,
                activeIndex = activeIdx,
                isWallpaperLight = state.isColorLight
            )
        } else {
            pill.render(
                shouldShow = true,
                cards = cards,
                activeIndex = activeIdx,
                carouselFromRight = state.lastCarouselFromRight,
                isWallpaperLight = state.isColorLight,
                liveAlpha = state.liveAlpha.coerceAtLeast(1.0f),
                inAod = false,
                hideImmediately = false,
                suspendBlurAndFx = false
            )
        }
        pill.refreshLiveChronometersNow()
        pill.setMorphCardFrozen(true)
        clampLayoutDirty = true
        syncPositionAndClamp()
        lastRenderInputs = null
    }

    private fun isDescendantOf(view: View, ancestor: View): Boolean {
        var cur = view.parent
        var depth = 0
        while (cur is View && depth < 6) {
            if (cur === ancestor) return true
            cur = cur.parent
            depth++
        }
        return false
    }

    private fun collectVisibleStackMorphCards(
        shrunkMinY: Float,
        includeSuppressed: Boolean
    ): Triple<List<MorphCardInput>, Float, ViewGroup?> {
        morphCardInputs.clear()
        val stackView = getStackView() ?: return Triple(morphCardInputs, shrunkMinY, null)
        if (!stackView.isAttachedToWindow) return Triple(morphCardInputs, shrunkMinY, null)
        stackView.getLocationOnScreen(tempScreenLoc)
        val nsslTop = tempScreenLoc[1].toFloat() - morphController.currentNsslSinkOffsetPx

        val usedRows = HashSet<View>(8)
        var mediaInput: MorphCardInput? = null

        // 1. Media header (always pinned at index 0 when active media is attached on NSSL)
        val mediaHeader = findOrGetMiMediaContainerView(forceScan = state.hasActiveMedia)
        if (mediaHeader != null &&
            mediaHeader.isAttachedToWindow &&
            isDescendantOf(mediaHeader, stackView) &&
            (
                (includeSuppressed && state.hasActiveMedia && mediaHeader.visibility != View.GONE) ||
                    (mediaHeader.visibility == View.VISIBLE && mediaHeader.width > 0 && mediaHeader.height > 0)
                )
        ) {
            if (includeSuppressed) {
                restoreMediaViewTree(mediaHeader)
            }
            val visibleW = if (mediaHeader.width > 0) mediaHeader.width else stackView.width
            val visibleH = if (mediaHeader.height > 0) {
                mediaHeader.height
            } else {
                (164f * stackView.resources.displayMetrics.density).toInt()
            }
            mediaInput = MorphCardInput(
                outerRow = mediaHeader,
                cardView = mediaHeader,
                translationTargets = emptyList(),
                scaleCompensatedTranslation = false,
                visibleWidthPx = visibleW,
                visibleHeightPx = visibleH,
                screenTopPx = nsslTop + mediaHeader.top + mediaHeader.translationY,
                isMediaHeader = true
            )
            usedRows.add(mediaHeader)
        }

        var slotCount = if (mediaInput != null) 1 else 0

        // 2. Up to 3 Focus ExpandableNotificationRows (uniform row transform, zero per-child translationY)
        var focusAdded = 0
        for (ref in trackedFocusRowRefs) {
            if (focusAdded >= 3 || slotCount >= PillStackMorphController.MAX_CARD_SLOTS) break
            val row = ref.get() ?: continue
            if (!row.isAttachedToWindow || row.visibility != View.VISIBLE || row.height <= 0 || row.width <= 0) continue
            if (usedRows.contains(row)) continue
            if (!includeSuppressed && row.alpha <= 0.05f && !morphController.isManagingView(row)) continue
            val visibleH = refl.getExpandableViewActualHeight(row).coerceAtLeast(1)
            morphCardInputs.add(
                MorphCardInput(
                    outerRow = row,
                    cardView = row,
                    translationTargets = emptyList(),
                    scaleCompensatedTranslation = false,
                    visibleWidthPx = row.width,
                    visibleHeightPx = visibleH,
                    screenTopPx = nsslTop + row.top + row.translationY,
                    isMediaHeader = false
                )
            )
            usedRows.add(row)
            focusAdded++
            slotCount++
        }

        // 3. Top visible normal ExpandableNotificationRows (fill pool up to MAX_CARD_SLOTS)
        for (i in 0 until stackView.childCount) {
            if (slotCount >= PillStackMorphController.MAX_CARD_SLOTS) break
            val child = stackView.getChildAt(i) ?: continue
            if (!refl.isExpandableRow(child)) continue
            if (refl.isRowRemoved(child) || child.visibility != View.VISIBLE || !child.isAttachedToWindow) continue
            if (child.height <= 0 || child.width <= 0 || usedRows.contains(child)) continue
            if (!includeSuppressed && child.alpha <= 0.05f && !morphController.isManagingView(child)) continue
            val visibleH = refl.getExpandableViewActualHeight(child).coerceAtLeast(1)
            morphCardInputs.add(
                MorphCardInput(
                    outerRow = child,
                    cardView = child,
                    translationTargets = emptyList(),
                    scaleCompensatedTranslation = false,
                    visibleWidthPx = child.width,
                    visibleHeightPx = visibleH,
                    screenTopPx = nsslTop + child.top + child.translationY,
                    isMediaHeader = false
                )
            )
            usedRows.add(child)
            slotCount++
        }

        if (morphCardInputs.size > 1) {
            morphCardInputs.sortBy { it.screenTopPx }
        }
        if (mediaInput != null) {
            morphCardInputs.add(0, mediaInput)
        }
        return Triple(morphCardInputs, nsslTop, stackView)
    }

    private fun handlePillPullUpMove(dyPx: Float) {
        // A second gesture on a settling capsule may reverse it on release. Do not
        // replace the live stack slots with the empty pull-up preview.
        if (morphController.isSettling) return
        val pill = pillViewRef?.get() ?: return
        if (state.coreHooksFailed ||
            state.barState != PillConstants.BAR_STATE_KEYGUARD ||
            state.goingToFullShade ||
            state.isControlCenterVisible ||
            state.isBouncerShowing ||
            state.isInAodVisualMode ||
            !state.hasAnyLockscreenContent
        ) {
            return
        }
        pill.setMorphCardFrozen(true)
        if (morphController.state == PillStackMorphController.MorphState.SCRUBBING_FROM_PILL) {
            morphController.updatePillPullUp(dyPx)
            return
        }
        val shrunkMinY = resolveShrunkClockMinNotifY(clockInteractorRef?.get(), clockContainerRef?.get())
        morphController.onPillPullUpMove(
            host = pill,
            dyPx = dyPx,
            screenWidthPx = pill.context.resources.displayMetrics.widthPixels,
            density = pill.context.resources.displayMetrics.density,
            shrunkMinY = shrunkMinY
        )
    }

    private fun handlePillPullUpRelease(
        @Suppress("UNUSED_PARAMETER") dyPx: Float,
        vyPxPerSec: Float,
        commitExpand: Boolean,
        card: PillCard?
    ) {
        if (commitExpand && card != null) {
            handleExpandInteraction(card, isTap = false, initialVelocityY = vyPxPerSec)
        } else {
            morphController.cancelPillPullUpBackToRest(vyPxPerSec)
            if (!morphController.isActive) {
                pillViewRef?.get()?.setMorphCardFrozen(false)
            }
        }
    }

    private fun commitCollapseWithMorph(vyPxPerSec: Float) {
        cancelExpandFallback()
        mainHandler.removeCallbacks(expandLatchExpiryRunnable)
        mainHandler.removeCallbacks(delayedOrphanSafetyNetCheck)
        morphController.commitCollapseToPill(vyPxPerSec)
    }

    /**
     * Tracks an interactive downward collapse scrub (`dy > 0`, matching native HyperOS NSSL
     * Stack -> NUMBER direction) and mid-air upward reversal during `SETTLING_TO_PILL`.
     */
    private fun handleStackSwipeDownCollapseTouch(
        stack: ViewGroup,
        event: MotionEvent,
        param: XC_MethodHook.MethodHookParam
    ): Boolean {
        val isReversingExpand = morphController.state == PillStackMorphController.MorphState.SETTLING_TO_STACK
        if (!isReversingExpand &&
            (state.preferredLockscreenCollapsed ||
                state.isSyntheticPillCollapse() ||
                state.shouldShowPill())
        ) {
            if (isTrackingStackCollapseSwipe || isScrubbingStackCollapse || isConsumingStackCollapseTouch) {
                isTrackingStackCollapseSwipe = false
                isScrubbingStackCollapse = false
                isConsumingStackCollapseTouch = false
                stackCollapseDisqualified = true
                recycleStackCollapseVelocityTracker()
            }
            return false
        }
        val density = stack.resources.displayMetrics.density
        val touchSlop = ViewConfiguration.get(stack.context).scaledTouchSlop.toFloat()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val rawX = event.rawX
                val rawY = event.rawY
                val shrunkMinY = resolveShrunkClockMinNotifY(
                    clockInteractorRef?.get(),
                    clockContainerRef?.get()
                )
                val liveStackState = resolveContainerViewModel()?.let {
                    refl.getContainerStackStateName(it)
                } ?: state.containerStackStateName
                val catchingCollapseMidAir = morphController.state == PillStackMorphController.MorphState.SETTLING_TO_PILL
                val isShowingPill = pillViewRef?.get()?.let {
                    it.isCurrentlyShowing && it.visibility == View.VISIBLE && !it.isMorphVisualActive
                } == true
                val stuckInNumberWithVisibleStack = liveStackState == "NUMBER" &&
                    !state.preferredLockscreenCollapsed &&
                    state.hasAnyLockscreenContent &&
                    !isShowingPill
                val isInRestStack = liveStackState == "STACK" ||
                    (liveStackState == null && !state.isContainerInNumberState) ||
                    catchingCollapseMidAir ||
                    isReversingExpand ||
                    stuckInNumberWithVisibleStack
                val topPadding = refl.getNsslTopPadding(stack)
                val restMaxScrollY = (topPadding.toFloat() - shrunkMinY).coerceAtLeast(0f)
                val maxAllowedDownScrollY = if (topPadding.toFloat() <= shrunkMinY) {
                    24f
                } else {
                    restMaxScrollY + 48f
                }
                val downOwnScrollY = refl.getNsslOwnScrollY(stack).toFloat()
                if (!isInRestStack ||
                    (!catchingCollapseMidAir && !isReversingExpand && downOwnScrollY > maxAllowedDownScrollY) ||
                    rawY < shrunkMinY - 40f ||
                    placement.safeFodExclusionRect.contains(rawX, rawY)
                ) {
                    isTrackingStackCollapseSwipe = false
                    stackCollapseDisqualified = true
                    recycleStackCollapseVelocityTracker()
                    return false
                }
                isTrackingStackCollapseSwipe = true
                stackSwipeStartedOnSeekBar = isRawPointInMediaSeekBar(rawX, rawY)
                isScrubbingStackCollapse = false
                stackCollapseDisqualified = false
                stackSwipeDownRawX = rawX
                stackSwipeDownRawY = rawY
                stackScrubStartRawY = rawY
                stackSwipeDownMaxScrollY = maxAllowedDownScrollY
                obtainStackCollapseVelocityTracker().addMovement(event)
                return false
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                if (isScrubbingStackCollapse) {
                    val vy = stackCollapseVelocityTracker?.let {
                        it.computeCurrentVelocity(1000, MAX_SCRUB_VELOCITY_PX_S)
                        it.yVelocity
                    } ?: 0f
                    isScrubbingStackCollapse = false
                    isConsumingStackCollapseTouch = false
                    morphController.cancelScrubBackToStack(vy)
                }
                isTrackingStackCollapseSwipe = false
                stackCollapseDisqualified = true
                recycleStackCollapseVelocityTracker()
                return false
            }

            MotionEvent.ACTION_MOVE -> {
                if (!isTrackingStackCollapseSwipe || stackCollapseDisqualified) {
                    return false
                }
                stackCollapseVelocityTracker?.addMovement(event)
                val dx = event.rawX - stackSwipeDownRawX
                val dy = event.rawY - stackSwipeDownRawY

                if (isScrubbingStackCollapse) {
                    morphController.onStackScrubMove(event.rawY - stackScrubStartRawY)
                    param.result = true
                    return true
                }

                val liveStackState = resolveContainerViewModel()?.let {
                    refl.getContainerStackStateName(it)
                } ?: state.containerStackStateName
                val catchingCollapseMidAir = morphController.state == PillStackMorphController.MorphState.SETTLING_TO_PILL
                val isShowingPill = pillViewRef?.get()?.let {
                    it.isCurrentlyShowing && it.visibility == View.VISIBLE && !it.isMorphVisualActive
                } == true
                val stuckInNumberWithVisibleStack = liveStackState == "NUMBER" &&
                    !state.preferredLockscreenCollapsed &&
                    state.hasAnyLockscreenContent &&
                    !isShowingPill
                if (state.isControlCenterVisible ||
                    state.isBouncerShowing ||
                    state.goingToFullShade ||
                    liveStackState == "LIST" ||
                    (liveStackState == "NUMBER" && !catchingCollapseMidAir && !isReversingExpand && !stuckInNumberWithVisibleStack) ||
                    (!catchingCollapseMidAir && !isReversingExpand && refl.getNsslOwnScrollY(stack).toFloat() > stackSwipeDownMaxScrollY)
                ) {
                    isTrackingStackCollapseSwipe = false
                    stackCollapseDisqualified = true
                    recycleStackCollapseVelocityTracker()
                    return false
                }

                if (StackCollapseGesture.horizontalWins(dx, dy, touchSlop, stackSwipeStartedOnSeekBar)) {
                    isTrackingStackCollapseSwipe = false
                    stackCollapseDisqualified = true
                    recycleStackCollapseVelocityTracker()
                    return false
                }

                // Mid-air swipe-up reversal while SETTLING_TO_PILL
                if (catchingCollapseMidAir && dy < -touchSlop && abs(dy) > abs(dx) * 1.4f) {
                    stackCollapseVelocityTracker?.computeCurrentVelocity(1000, MAX_SCRUB_VELOCITY_PX_S)
                    val vy = stackCollapseVelocityTracker?.yVelocity ?: -1200f
                    isTrackingStackCollapseSwipe = false
                    isConsumingStackCollapseTouch = true
                    recycleStackCollapseVelocityTracker()
                    val cancelEvent = MotionEvent.obtain(event).apply {
                        action = MotionEvent.ACTION_CANCEL
                    }
                    runCatching { XposedBridge.invokeOriginalMethod(param.method, stack, arrayOf(cancelEvent)) }
                    cancelEvent.recycle()
                    if (morphController.canReverseToStack && liveStackState != "NUMBER") {
                        morphController.reverseToStack()
                    } else {
                        val card = state.buildCarouselCards().firstOrNull()
                            ?: buildCollapsedPreviewCarouselCards().firstOrNull()
                        if (card != null) handleExpandInteraction(card, isTap = false, initialVelocityY = vy)
                    }
                    param.result = true
                    return true
                }

                if (dy < -touchSlop * 2f) {
                    isTrackingStackCollapseSwipe = false
                    stackCollapseDisqualified = true
                    recycleStackCollapseVelocityTracker()
                    return false
                }

                // Begin interactive 120Hz Scrub immediately past touchSlop (never re-enter from SETTLING_TO_PILL)
                if (!catchingCollapseMidAir && dy > touchSlop && abs(dy) > abs(dx) * 1.4f) {
                    val pill = pillViewRef?.get() ?: return false
                    isScrubbingStackCollapse = true
                    isConsumingStackCollapseTouch = true
                    isNsslTouchActive = false
                    activeScrollDirectionUp = false
                    nsslTouchInSeekBar = false
                    stackScrubStartRawY = event.rawY

                    // Dispatch ACTION_CANCEL BEFORE morphing so NSSL clears its internal drag state
                    val cancelEvent = MotionEvent.obtain(event).apply {
                        action = MotionEvent.ACTION_CANCEL
                    }
                    runCatching { XposedBridge.invokeOriginalMethod(param.method, stack, arrayOf(cancelEvent)) }
                    cancelEvent.recycle()

                    cancelExpandFallback()
                    if (isReversingExpand) {
                        pill.refreshLiveChronometersNow()
                        morphController.catchExpandingStack()
                        param.result = true
                        return true
                    }
                    val shrunkMinY = resolveShrunkClockMinNotifY(clockInteractorRef?.get(), clockContainerRef?.get())
                    preparePillForCollapseMorph(pill, keepHidden = true)
                    val (cards, nsslTop, nsslView) = collectVisibleStackMorphCards(
                        shrunkMinY = shrunkMinY,
                        includeSuppressed = stuckInNumberWithVisibleStack
                    )
                    nsslView?.let { ensureNsslMorphLayoutListenerInstalled(it) }
                    morphController.beginStackScrub(
                        host = pill,
                        cards = cards,
                        nsslScreenTop = nsslTop,
                        screenWidthPx = stack.resources.displayMetrics.widthPixels,
                        density = density,
                        shrunkMinY = shrunkMinY,
                        nsslView = nsslView
                    )
                    morphController.onStackScrubMove(0f)
                    param.result = true
                    return true
                }
                return false
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val wasScrubbing = isScrubbingStackCollapse
                stackCollapseVelocityTracker?.addMovement(event)
                stackCollapseVelocityTracker?.computeCurrentVelocity(1000, MAX_SCRUB_VELOCITY_PX_S)
                val vy = stackCollapseVelocityTracker?.yVelocity ?: 0f
                val totalDy = event.rawY - stackSwipeDownRawY
                recycleStackCollapseVelocityTracker()
                isTrackingStackCollapseSwipe = false
                isScrubbingStackCollapse = false
                stackCollapseDisqualified = false

                if (!wasScrubbing) {
                    return false
                }
                isConsumingStackCollapseTouch = false
                val commitThresholdPx = STACK_SCRUB_COMMIT_DP * density
                if (event.actionMasked == MotionEvent.ACTION_UP &&
                    (totalDy >= commitThresholdPx || vy >= STACK_SCRUB_COMMIT_VEL_PX_S)
                ) {
                    commitCollapseWithMorph(vy)
                } else {
                    morphController.cancelScrubBackToStack(vy)
                }
                param.result = true
                return true
            }
        }
        return false
    }

    private fun collapseToPillForMediaOrFocusOnly() {
        HyperLogger.safeRun("collapseToPillForMediaOrFocusOnly") {
            val now = SystemClock.uptimeMillis()
            state.preferredLockscreenCollapsed = true
            state.prefCollapsedChangedAtMs = now
            state.userExpandingStackUntilMs = 0L
            state.expandClampWindowUntilMs = 0L
            state.collapseRestoreExhausted = false
            state.stuckExpandedSinceMs = 0L
            state.hasAttemptedCollapseInCurrentLockCycle = false
            state.suddenNumberToStackAtMs = 0L
            state.hasRetriedSuddenBounceInCycle = false
            state.syntheticSwipeCollapseActive = false
            isNsslTouchActive = false
            activeScrollDirectionUp = false
            mainHandler.removeCallbacks(expandLatchExpiryRunnable)
            mainHandler.removeCallbacks(delayedOrphanSafetyNetCheck)
            if (state.hasAnyNormalNotifications) {
                state.syntheticLowPriorityCollapseActive = true
                resolveContainerViewModel()?.let { containerVm ->
                    lastWakeCollapseAttemptMs = now
                    dispatchCollapseToNumber(containerVm, "swipeDownLowPriorityCollapse")
                    refreshContainerAndPowerState()
                    if (state.containerStackStateName == "NUMBER") {
                        state.syntheticLowPriorityCollapseActive = false
                    }
                }
            }
            syncLockscreenCardsSuppression(now, forceMediaScan = state.hasActiveMedia)
            syncClockDepthState(now)
            HyperLogger.d {
                "Collapsed Media/Focus-only stack to Pill (hasMedia=${state.hasActiveMedia}, " +
                    "focusCount=${state.focusItems.size}, synth=${state.syntheticLowPriorityCollapseActive})"
            }
        }
    }

    private fun collapseToPillFromSwipeDown() {
        HyperLogger.safeRun("collapseToPillFromSwipeDown") {
            val now = SystemClock.uptimeMillis()
            state.preferredLockscreenCollapsed = true
            state.prefCollapsedChangedAtMs = now
            state.userExpandingStackUntilMs = 0L
            state.expandClampWindowUntilMs = 0L
            state.collapseRestoreExhausted = false
            state.stuckExpandedSinceMs = 0L
            state.suddenNumberToStackAtMs = 0L
            state.hasRetriedSuddenBounceInCycle = false
            state.syntheticLowPriorityCollapseActive = false
            state.syntheticSwipeCollapseActive = false
            mainHandler.removeCallbacks(expandLatchExpiryRunnable)
            mainHandler.removeCallbacks(delayedOrphanSafetyNetCheck)
            val containerVm = resolveContainerViewModel()
            if (containerVm != null) {
                lastWakeCollapseAttemptMs = now
                val res = dispatchCollapseToNumber(containerVm, "swipeDownStackCollapse")
                refreshContainerAndPowerState()
                val afterStack = state.containerStackStateName ?: res.afterState
                if (afterStack == "NUMBER") {
                    state.syntheticSwipeCollapseActive = false
                } else {
                    state.syntheticSwipeCollapseActive = true
                    state.stuckExpandedSinceMs = 0L
                    wakeCollapseAttemptsForWake = 0
                    state.wakeRestoreWindowUntilMs = maxOf(state.wakeRestoreWindowUntilMs, now + 600L)
                    mainHandler.removeCallbacks(delayedWakeCollapseCheck)
                    mainHandler.postDelayed(delayedWakeCollapseCheck, 140L)
                }
                HyperLogger.d {
                    "Swipe-down stack collapse (swipeDownStackCollapse, prefCol=true): " +
                        "before=${res.beforeState} after=$afterStack inNum=${res.inNum} " +
                        "alpha=${res.numAlpha} triggered=${res.triggered} already=${res.alreadyCollapsed} " +
                        "synthSwipe=${state.syntheticSwipeCollapseActive}"
                }
            } else if (state.containerStackStateName != "NUMBER") {
                state.syntheticSwipeCollapseActive = true
                state.stuckExpandedSinceMs = 0L
            }
            syncLockscreenCardsSuppression(now, forceMediaScan = state.hasActiveMedia)
            syncClockDepthState(now)
        }
    }

    private fun installNsslTouchAndDozeHooks(nsslClass: Class<*>) {
        if (nsslTouchHooksInstalled) return
        nsslTouchHooksInstalled = true

        val blockTouchWhileCollapsed = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (state.coreHooksFailed) return
                if (isBlockingNsslTouchSession || shouldBlockCollapsedKeyguardTouch()) {
                    param.result = false
                }
            }
        }
        hookMethodSafe(nsslClass, "onInterceptTouchEvent", arrayOf(MotionEvent::class.java), blockTouchWhileCollapsed)
        hookMethodSafe(nsslClass, "onTouchEvent", arrayOf(MotionEvent::class.java), blockTouchWhileCollapsed)
        hookMethodSafe(nsslClass, "onInterceptTouchEventScroll", arrayOf(MotionEvent::class.java), blockTouchWhileCollapsed)

        hookMethodSafe(
            nsslClass,
            "setDozeAmount",
            arrayOf(Float::class.javaPrimitiveType!!),
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val prevDoze = state.dozeAmount
                    val nextDoze = (param.args[0] as? Number)?.toFloat() ?: return
                    state.dozeAmount = nextDoze
                    val interactive = powerManager?.isInteractive ?: true
                    if (prevDoze > PillConstants.DOZE_HIDDEN_THRESHOLD &&
                        nextDoze <= 0.001f &&
                        interactive
                    ) {
                        HyperLogger.safeRun("NSSL.setDozeAmount.wake") {
                            handleWakeSignal(
                                reason = "NSSL.setDozeAmount(0)",
                                clearDoze = true,
                                schedulePostWakeChecks = true
                            )
                        }
                    } else if (prevDoze <= PillConstants.DOZE_HIDDEN_THRESHOLD &&
                        nextDoze > PillConstants.DOZE_HIDDEN_THRESHOLD
                    ) {
                        scheduleRender()
                    }
                }
            }
        )
    }

    private fun cacheMiMediaViewIfNeeded(view: View) {
        val headerView = refl.findMiuiMediaHeaderAncestor(view)
        val current = miMediaContainerRef?.get()
        if (current !== headerView) {
            miMediaContainerRef = WeakReference(headerView)
            ensureMiMediaTouchHooksInstalled(headerView, getStackView())
            if (lastLoggedMediaContainerRef?.get() !== headerView) {
                lastLoggedMediaContainerRef = WeakReference(headerView)
                HyperLogger.d { "Located native media container via hook: ${headerView.javaClass.name} (id=${headerView.id})" }
            }
        }
    }

    // -------------------------------------------------------------------------
    // 9. Optional MediaControlPanel hooks (secondary fallback only)
    // -------------------------------------------------------------------------
    private fun installOptionalMediaControlPanelHooks() {
        val panelClass = refl.mediaControlPanelClass ?: return
        val mediaDataClass = refl.mediaDataClass ?: return

        hookMethodSafe(
            panelClass,
            "bindPlayer",
            arrayOf(mediaDataClass, String::class.java),
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("MediaControlPanel.bindPlayer.after") {
                        val panel = param.thisObject
                        mediaControlPanelRef = WeakReference(panel)
                        val context = refl.getPanelContext(panel)
                        if (context != null) {
                            refl.ensureResourceIds(context)
                            if (!configReceiverRegistered) {
                                applyLiveConfig(xposedPrefs.loadInitialConfig(), triggerRender = false)
                            }
                            ensureConfigReceiverRegistered(context)
                            ensureMediaTrackerStarted(context)
                        }
                        val mediaData = param.args[0]
                        if (!refl.isMediaDataResumption(mediaData)) {
                            val title = refl.getMediaDataSong(mediaData)
                            val subtitle = refl.getMediaDataArtist(mediaData) ?: refl.getMediaDataApp(mediaData)
                            val artwork = extractOptionalMediaPanelArtwork(panel, mediaData, context)
                            val openAction: () -> Boolean = {
                                runCatching {
                                    refl.getPanelHolderPlayer(panel)?.performClick() ?: false
                                }.getOrDefault(false)
                            }
                            mediaTracker?.setOptionalPanelFallback(title, subtitle, artwork, openAction)
                            mediaTracker?.refreshSessions()
                            scheduleDelayedMediaSuppressionScans()
                        }
                    }
                }
            }
        )

        hookMethodSafe(
            panelClass,
            "onDestroy",
            emptyArray(),
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("MediaControlPanel.onDestroy.before") {
                        if (mediaControlPanelRef?.get() === param.thisObject) {
                            mediaControlPanelRef = null
                            mediaTracker?.clearOptionalPanelFallback()
                            mediaTracker?.refreshSessions()
                        }
                    }
                }
            }
        )
    }

    private fun extractOptionalMediaPanelArtwork(
        panel: Any,
        mediaData: Any?,
        context: Context?
    ): Bitmap? {
        return runCatching {
            val drawable = refl.getPanelHolderAlbumView(panel)?.drawable
            if (drawable is BitmapDrawable && drawable.bitmap != null && !drawable.bitmap.isRecycled) {
                return@runCatching drawable.bitmap
            }
            if (mediaData != null && context != null) {
                val loaded = refl.getMediaDataArtworkIcon(mediaData)?.loadDrawable(context)
                if (loaded is BitmapDrawable && loaded.bitmap != null && !loaded.bitmap.isRecycled) {
                    return@runCatching loaded.bitmap
                }
            }
            null
        }.getOrNull()
    }

    // -------------------------------------------------------------------------
    // View Attachment, Z-order strictly BEFORE control_center_container & Clamp
    // -------------------------------------------------------------------------
    /**
     * Re-reads the screen and the sensor when either could have changed and moves the pill, the
     * morph and the touch exclusion to the new spot. Cheap when nothing changed.
     */
    private fun refreshPlacement(context: Context, windowView: View?) {
        val dm = context.resources.displayMetrics
        val bottomInset = windowView?.rootWindowInsets
            ?.getInsetsIgnoringVisibility(WindowInsets.Type.tappableElement())?.bottom ?: screenMetrics?.bottomInsetPx ?: 0
        val known = screenMetrics
        val screenChanged = known == null ||
            metricsWidthPixels != dm.widthPixels || metricsHeightPixels != dm.heightPixels || known.density != dm.density
        if (screenChanged) {
            val (width, height) = readRealScreenSize(context)
            screenMetrics = DeviceScreenMetrics(
                screenWidthPx = width,
                screenHeightPx = height,
                density = dm.density,
                fodRect = fodLocator.locate(context, width, height),
                bottomInsetPx = bottomInset,
                shortcutWidthPx = refl.getDimensionPixelSize(context, "keyguard_affordance_fixed_width"),
                shortcutHeightPx = refl.getDimensionPixelSize(context, "keyguard_affordance_fixed_height")
            )
            metricsWidthPixels = dm.widthPixels
            metricsHeightPixels = dm.heightPixels
        } else if (known.bottomInsetPx != bottomInset) {
            screenMetrics = known.copy(bottomInsetPx = bottomInset)
        }
        val metrics = screenMetrics ?: return
        val next = PillPlacementResolver.resolve(
            metrics = metrics,
            pillHeightPx = HyperPillView.computeCapsuleHeightPx(activeConfig, metrics.density),
            minPillWidthPx = HyperPillView.computeMinWidthPx(activeConfig, metrics.density),
            userLiftPx = activeConfig.verticalLiftPx.toFloat()
        )
        if (next == placement) return
        dismissImmersiveImmediately()
        placement = next
        morphController.placement = next
        // The clock and the diagnostics must not keep using the old spot until the next clamp.
        state.lastPillScreenTop = 0f
        state.lastPillScreenBottom = 0f
        clampLayoutDirty = true
        HyperLogger.i("Pill placement (${next.resolvedMode.prefValue}): $next")
        pillViewRef?.get()?.applyPlacement(next)
    }

    /** The whole panel, as MiuiGxzwUtils measures it: displayMetrics may leave out system bars. */
    @Suppress("DEPRECATION")
    private fun readRealScreenSize(context: Context): Pair<Int, Int> {
        val real = DisplayMetrics()
        runCatching {
            context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(real)
        }
        val dm = context.resources.displayMetrics
        return if (real.widthPixels > 0 && real.heightPixels > 0) {
            real.widthPixels to real.heightPixels
        } else {
            dm.widthPixels to dm.heightPixels
        }
    }

    private fun handleDisplayConfigurationChanged() {
        val pill = pillViewRef?.get() ?: return
        val keyguardRoot = keyguardRootRef?.get() ?: return
        val context = pill.context
        val densityChanged = context.resources.displayMetrics.density != pill.density
        val before = placement
        if (!densityChanged) refreshPlacement(context, pill)
        if (!densityChanged && placement == before) return
        HyperLogger.i("Display configuration changed (densityChanged=$densityChanged)")
        if (morphController.isActive) {
            abortMorphTransition(restoreCardTransforms = true, reason = "displayConfigurationChanged")
        }
        if (densityChanged) {
            detachImmersive()
            pill.cancelAnimations()
            (pill.parent as? ViewGroup)?.removeView(pill)
            pillViewRef = null
            ensurePillAttached(keyguardRoot, context)
        }
        clampLayoutDirty = true
        if (pillViewRef?.get()?.visibility == View.VISIBLE) syncPositionAndClamp()
        lastRenderInputs = null
        syncClockStretchState(SystemClock.uptimeMillis())
        scheduleRender()
    }

    private fun ensurePillAttached(keyguardRoot: ViewGroup, context: Context) {
        if (state.coreHooksFailed) return
        refl.ensureResourceIds(context)
        if (!configReceiverRegistered) {
            applyLiveConfig(xposedPrefs.loadInitialConfig(), triggerRender = false)
        }
        ensureConfigReceiverRegistered(context)
        keyguardRootRef = WeakReference(keyguardRoot)

        refreshPlacement(context, keyguardRoot)

        val windowParent = keyguardRoot.parent as? ViewGroup
        if (windowParent != null) {
            if (windowRootRef?.get() !== windowParent) detachImmersive()
            windowRootRef = WeakReference(windowParent)
            cacheAodViews(windowParent)
        }
        val sharedNotifView = windowParent?.let { findSharedNotifContainer(it) }
        if (sharedNotifView != null) {
            sharedNotifContainerRef = WeakReference(sharedNotifView)
        }
        val controlCenterView = windowParent?.let { findControlCenterContainer(it) }
        if (controlCenterView != null) {
            controlCenterContainerRef = WeakReference(controlCenterView)
        }

        val attachToWindowParent = windowParent is FrameLayout &&
            sharedNotifView != null &&
            sharedNotifView.parent === windowParent
        val targetParent: ViewGroup = if (attachToWindowParent) windowParent else keyguardRoot

        val existing = pillViewRef?.get()
        if (existing != null && existing.parent === targetParent) {
            if (attachToWindowParent) {
                ensurePillOrderBeforeControlCenter(windowParent, existing, keyguardRoot, sharedNotifView, controlCenterView)
            }
            applyPillZOrder(existing, sharedNotifView, controlCenterView, attachToWindowParent)
            findNumStateViewIn(keyguardRoot)?.let { bindNumStateViewRef(it) }
            clampLayoutDirty = true
            if (existing.visibility == View.VISIBLE) {
                syncPositionAndClamp()
            }
            return
        }

        val pill = if (existing != null) {
            runCatching { (existing.parent as? ViewGroup)?.removeView(existing) }
            existing.applyConfig(activeConfig)
            existing
        } else {
            HyperPillView(context, pillCallbacks, activeConfig, placement)
        }
        pillViewRef = WeakReference(pill)
        pill.clipChildren = false
        pill.clipToPadding = false
        pill.clipToOutline = false

        if (attachToWindowParent) {
            val sharedIdx = windowParent.indexOfChild(sharedNotifView)
            val afterSharedIndex = maxOf(
                windowParent.indexOfChild(keyguardRoot),
                sharedIdx
            ) + 1
            val ccIndex = controlCenterView?.takeIf { it.parent === windowParent }?.let {
                windowParent.indexOfChild(it)
            } ?: -1
            val targetIndex = if (ccIndex >= 0) {
                minOf(afterSharedIndex, ccIndex).coerceIn(0, windowParent.childCount)
            } else {
                afterSharedIndex.coerceAtMost(windowParent.childCount)
            }
            val lp = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            )
            windowParent.addView(pill, targetIndex, lp)
            applyPillZOrder(pill, sharedNotifView, controlCenterView, attachedToWindowParent = true)
            val aodRoot = aodRootViewRef?.get()
            val aodIdx = aodRoot?.takeIf { it.parent === windowParent }?.let { windowParent.indexOfChild(it) } ?: -1
            HyperLogger.i(
                "Attached HyperPillView (id=${pill.id}) in legacy_window_root (index=$targetIndex, sharedIdx=$sharedIdx, ccIdx=$ccIndex, aodIdx=$aodIdx, transZ=${pill.translationZ})"
            )
        } else {
            keyguardRoot.addView(
                pill,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            applyPillZOrder(pill, null, null, attachedToWindowParent = false)
            refl.createConstraintSetAndApplyBottomCenter(keyguardRoot, pill.id)
            HyperLogger.i("Attached HyperPillView (id=${pill.id}) as fallback sibling in keyguard_root_view")
        }

        findNumStateViewIn(keyguardRoot)?.let { bindNumStateViewRef(it) }
        clampLayoutDirty = true
        if (pill.visibility == View.VISIBLE) {
            syncPositionAndClamp()
        }
    }

    private fun ensurePillOrderBeforeControlCenter(
        windowParent: ViewGroup,
        pill: HyperPillView,
        keyguardRoot: ViewGroup,
        sharedNotifView: View?,
        controlCenterView: ViewGroup?
    ) {
        if (pill.parent !== windowParent || controlCenterView == null || controlCenterView.parent !== windowParent) {
            return
        }
        val pillIdx = windowParent.indexOfChild(pill)
        val ccIdx = windowParent.indexOfChild(controlCenterView)
        if (ccIdx >= 0 && pillIdx > ccIdx) {
            val afterSharedIdx = maxOf(
                windowParent.indexOfChild(keyguardRoot),
                sharedNotifView?.takeIf { it.parent === windowParent }?.let { windowParent.indexOfChild(it) } ?: -1
            ) + 1
            val targetIdx = minOf(afterSharedIdx, ccIdx).coerceIn(0, (windowParent.childCount - 1).coerceAtLeast(0))
            val lp = pill.layoutParams
            windowParent.removeView(pill)
            windowParent.addView(pill, targetIdx, lp)
            HyperLogger.d { "Reordered HyperPillView before control_center_container ($pillIdx -> $targetIdx, ccIdx=$ccIdx)" }
        }
    }

    private fun applyPillZOrder(
        pill: HyperPillView,
        sharedNotifView: View?,
        controlCenterView: ViewGroup?,
        attachedToWindowParent: Boolean
    ) {
        pill.elevation = 0f
        val targetZ = if (attachedToWindowParent && sharedNotifView != null) {
            val sharedZ = sharedNotifView.translationZ
            val ccZ = controlCenterView?.translationZ ?: sharedZ
            minOf(sharedZ, ccZ).coerceAtLeast(0f)
        } else {
            PillConstants.PILL_TRANSLATION_Z
        }
        if (abs(pill.translationZ - targetZ) > 0.05f) {
            pill.translationZ = targetZ
        }
    }

    private fun findSharedNotifContainer(windowParent: ViewGroup): View? {
        val id = refl.idSharedNotifContainer
        if (id != 0) {
            for (i in 0 until windowParent.childCount) {
                val child = windowParent.getChildAt(i)
                if (child.id == id) return child
            }
        }
        return null
    }

    private fun findControlCenterContainer(windowParent: ViewGroup): ViewGroup? {
        val id = refl.idControlCenterContainer
        if (id != 0) {
            for (i in 0 until windowParent.childCount) {
                val child = windowParent.getChildAt(i)
                if (child.id == id && child is ViewGroup) {
                    cacheControlCenterChildren(child)
                    return child
                }
            }
        }
        return null
    }

    private fun cacheControlCenterChildren(ccContainer: ViewGroup) {
        if (refl.idCcContentContainer != 0) {
            (ccContainer.findViewById<View>(refl.idCcContentContainer) as? ViewGroup)?.let {
                controlCenterContentRef = WeakReference(it)
            }
        }
        if (refl.idCcSecondaryParent != 0) {
            (ccContainer.findViewById<View>(refl.idCcSecondaryParent) as? ViewGroup)?.let {
                controlCenterSecondaryRef = WeakReference(it)
            }
        }
    }

    private fun cacheAodViews(windowParent: ViewGroup) {
        val aodRootId = refl.idAodRootView
        if (aodRootId != 0) {
            var aodRoot = aodRootViewRef?.get()
            if (aodRoot == null || aodRoot.parent !== windowParent) {
                aodRoot = null
                for (i in 0 until windowParent.childCount) {
                    val child = windowParent.getChildAt(i)
                    if (child.id == aodRootId && child is ViewGroup) {
                        aodRoot = child
                        break
                    }
                }
                if (aodRoot != null) {
                    aodRootViewRef = WeakReference(aodRoot)
                }
            }
            if (aodRoot != null && refl.idAodBlackBgView != 0) {
                val blackBg = aodBlackBgViewRef?.get()
                if (blackBg == null || !blackBg.isAttachedToWindow) {
                    aodRoot.findViewById<View>(refl.idAodBlackBgView)?.let {
                        aodBlackBgViewRef = WeakReference(it)
                    }
                }
            }
        }
    }

    private fun detachPill(root: ViewGroup?) {
        HyperLogger.safeRun("detachPill") {
            val currentKgRoot = keyguardRootRef?.get()
            if (root != null && currentKgRoot != null && currentKgRoot !== root) {
                HyperLogger.i("Skipping detachPill for stale root (current keyguardRoot already active)")
                return@safeRun
            }
            detachImmersive()
            customizeButton.detach()
            unregisterConfigReceiver()
            cancelPendingRunnables()
            abortMorphTransition(restoreCardTransforms = true, reason = "detachPill")
            resetClockDepthImmediately()
            AccentColorExtractor.clearCache()
            restoreMiMediaCard()
            restoreAllFocusRows()
            restoreAllNormalRows()
            focusExtractor.clearCaches()
            appNotifExtractor.clearCaches()
            state.focusItems = emptyList()
            state.appNotifGroups = emptyList()
            state.resetAutoPromoteTracking()
            pendingAutoPromoteSheen = false
            state.containerNumAlpha = Float.NaN
            trackedFocusRowRefs = emptyList()
            isBlockingNativeNumStateTouch = false
            isBlockingNsslTouchSession = false
            isTrackingStackCollapseSwipe = false
            isScrubbingStackCollapse = false
            isConsumingStackCollapseTouch = false
            stackCollapseDisqualified = false
            recycleStackCollapseVelocityTracker()
            isNsslTouchActive = false
            activeScrollDirectionUp = false
            nsslTouchInSeekBar = false
            lastCollapseAttemptWasInShade = false
            wakeForcedAwakeUntilMs = 0L
            bouncerDismissGraceUntilMs = 0L
            ccDismissGraceUntilMs = 0L
            relockGraceUntilMs = 0L
            lastNsslUserTouchMs = 0L
            lastBouncerStackRestoreMs = 0L
            state.wakeDisplayGraceUntilMs = 0L
            state.collapseRestoreExhausted = false
            state.stuckExpandedSinceMs = 0L
            state.hasAttemptedCollapseInCurrentLockCycle = false
            state.suddenNumberToStackAtMs = 0L
            state.hasRetriedSuddenBounceInCycle = false
            state.syntheticLowPriorityCollapseActive = false
            state.syntheticSwipeCollapseActive = false
            state.prefCollapsedChangedAtMs = 0L
            state.lastCollapseDispatchAtMs = 0L
            promotedNonFocusCount = 0
            wasCcVisibleLastRender = false

            numStateViewRef?.get()?.clipBounds = null
            val pill = pillViewRef?.get()
            if (pill != null) {
                pill.cancelAnimations()
                if (root != null && pill.parent === root) {
                    root.removeView(pill)
                } else {
                    (pill.parent as? ViewGroup)?.removeView(pill)
                }
            }
            pillViewRef = null
            observedNumStateView?.get()?.let { oldView ->
                numStateLayoutListener?.let { oldView.removeOnLayoutChangeListener(it) }
            }
            observedNumStateView = null
            sharedNotifContainerRef = null
            controlCenterContainerRef = null
            controlCenterContentRef = null
            controlCenterSecondaryRef = null
            aodRootViewRef = null
            aodBlackBgViewRef = null
            ccDelegateRef = null
            ccDelegateInitialSynced = false
            notifContainerViewModelRef = null
            lastRenderInputs = null
            screenTransitionScanDeferUntilMs = 0L
            unlockedShadeReleasedClean = false
            lastPowerDisplayPollAtMs = 0L
            pendingMissingNotifRescan = false
            clampLayoutDirty = true
            lastClampDragTranY = Float.NaN
            lastClampGestureDragY = Float.NaN
            panelControllerRef = null
            clockContainerRef = null
            clockInteractorRef = null
            isClockCurrentlyStretched = false
            lastDispatchedClockY = Float.NaN
            stackClock.clear()
            miMediaContainerRef = null
            suppressedMediaViews.clear()
            visibilityHiddenMediaViews.clear()
            keyguardRootRef = null
            windowRootRef = null
            lastLoggedShouldShow = null
            lastLoggedLiveAlphaVisible = null
            lastLoggedCcVisible = null
            lastLoggedSuppressMedia = null
            lastLoggedSuppressFocus = null
            lastLoggedSuppressNormal = null
            lastLoggedFocusCount = -1
            lastLoggedPrefCollapsed = null
            lastLoggedInAod = null
            lastLoggedClockStretch = null
            lastLoggedClockDepth = null
            lastLoggedBarState = null
            wakeCollapseAttemptsForWake = 0
            lastSleepEventHandledAtMs = 0L
            lastWakeSyncAtMs = 0L
            lastWakeSignalClearedDoze = false
            hasDoneFocusScanForCurrentWake = false
            wakeVerifyScheduledForCurrentWake = false
            unboundChronoRetryCount = 0
        }
    }

    private fun cancelPendingRunnables() {
        isRenderPending = false
        isFocusScanPending = false
        hasDeferredHomeFocusScan = false
        pillViewRef?.get()?.removeCallbacks(coalescedRenderRunnable)
        mainHandler.removeCallbacks(coalescedRenderRunnable)
        mainHandler.removeCallbacks(deferredScreenTransitionScanRunnable)
        mainHandler.removeCallbacks(displayConfigurationRunnable)
        pendingExpandFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingExpandFallbackRunnable = null
        mainHandler.removeCallbacks(morphSafetyWatchdogRunnable)
        cancelUnlockReleaseHold("cancelPendingRunnables")
        mainHandler.removeCallbacks(delayedMediaScan1)
        mainHandler.removeCallbacks(delayedMediaScan2)
        mainHandler.removeCallbacks(delayedFocusScan1)
        mainHandler.removeCallbacks(delayedFocusScan2)
        mainHandler.removeCallbacks(postWakeExpiryRunnable)
        mainHandler.removeCallbacks(expandLatchExpiryRunnable)
        mainHandler.removeCallbacks(delayedWakeCollapseCheck)
        mainHandler.removeCallbacks(delayedChronoRescan)
        mainHandler.removeCallbacks(delayedBouncerRender1)
        mainHandler.removeCallbacks(delayedBouncerRender2)
        mainHandler.removeCallbacks(delayedNotifEventRescan)
        mainHandler.removeCallbacks(delayedWakeVerify1)
        mainHandler.removeCallbacks(delayedWakeVerify2)
        mainHandler.removeCallbacks(delayedWakeDisplayGraceExpiry)
        mainHandler.removeCallbacks(delayedAodHandoffCheck)
        mainHandler.removeCallbacks(delayedOrphanSafetyNetCheck)
        isClockDispatchPending = false
        pendingClockTargetY = Float.NaN
        pendingClockHasNotif = null
        pendingInteractorStateOnlyY = Float.NaN
        mainHandler.removeCallbacks(debouncedClockDispatchRunnable)
    }

    private fun bindNumStateViewRef(view: View) {
        numStateViewRef = WeakReference(view)
        if (observedNumStateView?.get() !== view) {
            observedNumStateView?.get()?.let { old ->
                numStateLayoutListener?.let { old.removeOnLayoutChangeListener(it) }
            }
            val listener = View.OnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
                if ((right - left) > 0 && (bottom - top) > 0) {
                    clampLayoutDirty = true
                    if (pillViewRef?.get()?.visibility == View.VISIBLE) {
                        syncPositionAndClamp()
                    }
                }
            }
            numStateLayoutListener = listener
            view.addOnLayoutChangeListener(listener)
            observedNumStateView = WeakReference(view)
        }
        applyNativeViewSuppression(view)
    }

    private fun findNumStateViewIn(root: ViewGroup): View? {
        val targetClass = refl.numStateViewClass ?: return null
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i)
            if (targetClass.isInstance(child)) {
                return child
            }
        }
        return null
    }

    private fun applyNativeViewSuppression(numView: View) {
        HyperLogger.safeRun("applyNativeViewSuppression") {
            if (state.coreHooksFailed) {
                if (numView.clipBounds != null) {
                    numView.clipBounds = null
                }
            } else {
                val current = numView.clipBounds
                if (current == null || !current.isEmpty) {
                    numView.clipBounds = emptyClipRect
                }
            }
        }
    }

    /**
     * Decoupled anchor clamping: feeds restingTranslationY + maxAllowedTranslationY ceiling
     * into HyperPillView so GPU Spatial Morph animations are never overwritten while the bottom
     * strictly stays within placement.minBottomPx..maxBottomPx, clear of the fingerprint sensor.
     */
    private fun syncPositionAndClamp() {
        val pill = pillViewRef?.get() ?: return
        if (pill.visibility == View.GONE) return
        if (pill.capsuleHeightPx <= 0 || !pill.isAttachedToWindow) return
        if (clampLayoutDirty) refreshPlacement(pill.context, pill)

        val curDragY = state.dragTranY
        val curGestureDragY = pill.gestureDragOffsetY
        if (!clampLayoutDirty &&
            lastClampDragTranY == curDragY &&
            lastClampGestureDragY == curGestureDragY
        ) {
            return
        }

        HyperLogger.safeRun("syncPositionAndClamp") {
            pill.getLocationOnScreen(pillScreenLoc)
            val untranslatedScreenTop = HyperPillView.layoutScreenTop(
                pillScreenLoc[1].toFloat(), pill.translationY, pill.pivotY, pill.scaleY
            )
            val untranslatedScreenBottom = untranslatedScreenTop + pill.capsuleHeightPx

            val isDragging = abs(curDragY) > 0.5f || abs(curGestureDragY) > 0.5f
            val draggedBottom = placement.targetBottomPx +
                curDragY.coerceAtMost(0f) +
                curGestureDragY.coerceAtMost(0f)
            val clampedScreenBottom = draggedBottom.coerceIn(placement.minBottomPx, placement.maxBottomPx)

            val targetTranslationY = clampedScreenBottom - untranslatedScreenBottom
            pill.updateRestingTranslationY(
                restingY = targetTranslationY,
                maxAllowedY = placement.maxBottomPx - untranslatedScreenBottom,
                minAllowedY = placement.minBottomPx - untranslatedScreenBottom
            )

            clampLayoutDirty = false
            lastClampDragTranY = curDragY
            lastClampGestureDragY = curGestureDragY

            if (state.lastPillScreenBottom <= 0f ||
                isDragging ||
                abs(clampedScreenBottom - state.lastPillScreenBottom) >= 2f
            ) {
                state.lastPillScreenBottom = clampedScreenBottom
                state.lastPillScreenTop = clampedScreenBottom - pill.capsuleHeightPx
            }

            val sharedNotif = sharedNotifContainerRef?.get()
            val ccView = controlCenterContainerRef?.get()
            val windowParent = windowRootRef?.get()
            if (sharedNotif != null && windowParent != null && pill.parent === windowParent) {
                val targetZ = minOf(
                    sharedNotif.translationZ,
                    ccView?.translationZ ?: sharedNotif.translationZ
                ).coerceAtLeast(0f)
                if (pill.elevation != 0f) pill.elevation = 0f
                if (abs(pill.translationZ - targetZ) > 0.05f) {
                    pill.translationZ = targetZ
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // "Customize Lock screen" button (KeyguardBottomAreaView)
    // -------------------------------------------------------------------------
    private fun installCustomizeButtonHook() {
        hookMethodSafe(
            refl.customizeButtonClass ?: return,
            "setVisibility",
            arrayOf(Int::class.javaPrimitiveType!!),
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    HyperLogger.safeRun("CustomizeButton.setVisibility.after") {
                        val host = param.thisObject as? View ?: return@safeRun
                        if (host !== customizeButton.view) {
                            // KeyguardBottomAreaView, the full-screen parent, has the same base class.
                            val button = findCustomizeButton(host) ?: return@safeRun
                            if (button === customizeButton.view) return@safeRun
                            customizeButton.attach(button)
                            HyperLogger.i("Customize button container: ${button.resources.getResourceEntryName(button.id)}")
                        }
                        // HyperOS fades the button in from alpha 0, so it can start at its final place.
                        // No render here: HyperOS reports the button as showing, which would hide the Pill.
                        syncCustomizeButton(animate = false)
                    }
                }
            }
        )
    }

    /** The label's closest ancestor that is the button itself, never the container that fills the screen. */
    private fun findCustomizeButton(host: View): View? {
        refl.ensureResourceIds(host.context)
        var view = host.findViewById<View>(refl.idCustomizeText)?.parent as? View
        while (view != null && view.id != refl.idCustomizeButton) {
            if (view === host) return null
            view = view.parent as? View
        }
        return view
    }

    private fun syncCustomizeButton(animate: Boolean = true) {
        val button = customizeButton.view ?: return
        HyperLogger.safeRun("syncCustomizeButton") {
            val pill = pillViewRef?.get()
            if (pill == null || button.visibility != View.VISIBLE) {
                customizeButton.moveTo(0f, animate = false)
                return@safeRun
            }
            // The resting place, not the animated one: the button must not follow every spring of the Pill.
            val halfWidth = pill.width * 0.5f
            val centerX = placement.screenWidthPx * 0.5f
            restingPillBounds.set(
                centerX - halfWidth, placement.targetBottomPx - pill.capsuleHeightPx,
                centerX + halfWidth, placement.targetBottomPx
            )
            customizeButton.readUnshiftedBounds(customizeButtonBounds)
            val deltaY = CustomizeButtonAvoidance.deltaY(
                button = customizeButtonBounds,
                pill = restingPillBounds,
                gapPx = CustomizeButtonAvoidance.GAP_DP * pill.density,
                pillShown = !state.coreHooksFailed && pill.visibility == View.VISIBLE && pill.isCurrentlyShowing,
                stackExpanded = morphController.isActive || !state.preferredLockscreenCollapsed,
                immersiveShown = immersiveRef?.get()?.active == true,
                inAod = state.isInAodVisualMode
            )
            customizeButton.moveTo(deltaY, animate && !state.isInAnimatorSuspendWindow())
        }
    }

    // -------------------------------------------------------------------------
    // Media & Focus Row Suppression + Instant Restoration
    // -------------------------------------------------------------------------
    private fun getStackView(): ViewGroup? {
        nsslControllerRef?.get()?.let { controller ->
            refl.getNsslView(controller)?.let { return it }
        }
        val stackId = refl.idNotifStackScroller
        if (stackId != 0) {
            windowRootRef?.get()?.findViewById<ViewGroup>(stackId)?.let { return it }
            sharedNotifContainerRef?.get()?.findViewById<ViewGroup>(stackId)?.let { return it }
        }
        return null
    }

    private fun scanFocusNotificationsNow(): Unit = PerfWatch.measure("scanFocusNotificationsNow") {
        pendingMissingNotifRescan = false
        HyperLogger.safeRun("scanFocusNotificationsNow") {
            if (shouldSkipHomeFocusScan()) {
                hasDeferredHomeFocusScan = true
                return@safeRun
            }
            hasDeferredHomeFocusScan = false
            val stackView = getStackView() ?: return@safeRun
            val ctx = pillViewRef?.get()?.context
                ?: keyguardRootRef?.get()?.context
                ?: numStateViewRef?.get()?.context
                ?: stackView.context
                ?: return@safeRun

            val containerVm = resolveContainerViewModel()
            val containerInNum = containerVm?.let { refl.getContainerIsInNumState(it) }
            val containerNumAlpha = containerVm?.let { refl.getContainerNumStateAlpha(it) }
            val isSettledNumberState = state.barState == PillConstants.BAR_STATE_KEYGUARD &&
                state.containerStackStateName == "NUMBER" &&
                containerInNum == true &&
                containerNumAlpha != null &&
                containerNumAlpha <= 0.5f
            val result = focusExtractor.extractFromStack(
                stackView = stackView,
                sysuiContext = ctx,
                isSettledNumberState = isSettledNumberState
            )
            promotedNonFocusCount = result.promotedNonFocusCount
            state.focusItems = result.items
            trackedFocusRowRefs = result.matchedRows
            val prevAlertingCount = state.alertingAppCardCount
            state.appNotifGroups = appNotifExtractor.extractFromStack(
                stackView = stackView,
                sysuiContext = ctx,
                excludedFocusKeys = result.matchedKeys
            ) { sbn -> focusExtractor.matchesFocusOrLiveOngoing(sbn) }
            if (state.alertingAppCardCount > 0) {
                state.syntheticLowPriorityCollapseActive = false
                if (prevAlertingCount == 0 &&
                    state.preferredLockscreenCollapsed &&
                    state.barState == PillConstants.BAR_STATE_KEYGUARD &&
                    !state.isContainerInNumberState &&
                    !state.syntheticSwipeCollapseActive
                ) {
                    state.hasAttemptedCollapseInCurrentLockCycle = false
                    state.collapseRestoreExhausted = false
                    state.stuckExpandedSinceMs = 0L
                    state.prefCollapsedChangedAtMs = SystemClock.uptimeMillis()
                }
            }
            if (collapseCardMemory.onAppNotifsScanned(state, promoted = state.onAppNotifGroupsUpdated())) {
                pendingAutoPromoteSheen = true
            }
            val totalExtractedNormal = state.appNotifGroups.sumOf { it.count }
            val rawContainerNormalCount = containerVm?.let { refl.getContainerNormalNotifCount(it) }
            val containerNormalCount = rawContainerNormalCount?.let {
                (it - promotedNonFocusCount).coerceAtLeast(0)
            }
            state.notificationCount = when {
                totalExtractedNormal > 0 -> totalExtractedNormal
                containerNormalCount != null && containerNormalCount > 0 -> containerNormalCount
                containerNormalCount == 0 -> 0
                !state.isNotificationCountViewVisible -> 0
                else -> state.notificationCount
            }
            if (!state.hasAnyNormalNotifications) {
                state.collapseRestoreExhausted = false
                state.stuckExpandedSinceMs = 0L
                state.hasAttemptedCollapseInCurrentLockCycle = false
                state.suddenNumberToStackAtMs = 0L
                state.hasRetriedSuddenBounceInCycle = false
                mainHandler.removeCallbacks(delayedOrphanSafetyNetCheck)
            }
            if (result.hasUnboundChronometer || result.hasPendingActionBind) {
                if (unboundChronoRetryCount < 2) {
                    unboundChronoRetryCount++
                    mainHandler.removeCallbacks(delayedChronoRescan)
                    mainHandler.postDelayed(delayedChronoRescan, 250L)
                }
            } else {
                unboundChronoRetryCount = 0
            }
            state.clearStaleUserSelection(morphController.isActive)
        }
    }

    private inline fun withCardSuppressionGuard(block: () -> Unit) {
        val wasApplying = isApplyingCardSuppression
        isApplyingCardSuppression = true
        try {
            block()
        } finally {
            isApplyingCardSuppression = wasApplying
        }
    }

    private fun syncLockscreenCardsSuppression(nowMs: Long, forceMediaScan: Boolean) {
        if (isApplyingCardSuppression) return
        withCardSuppressionGuard {
            if (morphController.shouldDeferCardSuppression) return@withCardSuppressionGuard
            val suppressAll = state.shouldSuppressLockscreenCards(nowMs)
            val suppressMedia = suppressAll && state.hasActiveMedia
            var suppressFocus = suppressAll && state.hasActiveFocusItems

            if (suppressAll) {
                HyperLogger.safeRun("syncLockscreenCardsSuppression.media") {
                    val needRestoreScan = !suppressMedia && (isMiMediaSuppressed || suppressedMediaViews.isNotEmpty())
                    val mediaHeader = findOrGetMiMediaContainerView(forceScan = forceMediaScan || needRestoreScan)
                    if (suppressMedia && mediaHeader != null) {
                        enforceMiMediaSuppressed(mediaHeader)
                    } else {
                        restoreAllMiMediaViews(mediaHeader)
                        if (mediaHeader != null && !morphController.isActive) {
                            restoreMediaViewTree(mediaHeader)
                        }
                    }
                }

                if (suppressFocus) {
                    var attachedCount = 0
                    for (ref in trackedFocusRowRefs) {
                        if (ref.get()?.isAttachedToWindow == true) attachedCount++
                    }
                    if (attachedCount == 0 &&
                        !state.isGoingToSleep &&
                        nowMs >= screenTransitionScanDeferUntilMs
                    ) {
                        scanFocusNotificationsNow()
                        suppressFocus = state.shouldSuppressLockscreenCards(nowMs) && state.hasActiveFocusItems
                    }
                }

                val wantSuppressNormalRows = shouldSuppressNonFocusNormalRows(nowMs)
                val activeFocusRows = HashSet<View>(trackedFocusRowRefs.size)
                if (!suppressFocus) {
                    if (hasSuppressedFocusRows || suppressedFocusRows.isNotEmpty()) {
                        if (wantSuppressNormalRows) {
                            for (row in suppressedFocusRows) {
                                if (row.isAttachedToWindow && !refl.isRowRemoved(row) && row.visibility != View.GONE) {
                                    suppressedNormalRows.add(row)
                                } else {
                                    restoreSingleFocusRow(row)
                                }
                            }
                            suppressedFocusRows.clear()
                            hasSuppressedFocusRows = false
                            hasSuppressedNormalRows = suppressedNormalRows.isNotEmpty()
                        } else {
                            restoreAllFocusRows()
                        }
                    }
                } else {
                    for (ref in trackedFocusRowRefs) {
                        val row = ref.get() ?: continue
                        if (!row.isAttachedToWindow) continue
                        activeFocusRows.add(row)
                        enforceFocusRowSuppressed(row)
                        suppressedFocusRows.add(row)
                    }
                    val it = suppressedFocusRows.iterator()
                    while (it.hasNext()) {
                        val row = it.next()
                        if (!activeFocusRows.contains(row)) {
                            val keepForNormalSuppress = wantSuppressNormalRows &&
                                row.isAttachedToWindow &&
                                !refl.isRowRemoved(row) &&
                                row.visibility != View.GONE
                            if (!keepForNormalSuppress) {
                                restoreSingleFocusRow(row)
                            }
                            it.remove()
                        }
                    }
                    hasSuppressedFocusRows = suppressedFocusRows.isNotEmpty()
                    if (hasSuppressedFocusRows) {
                        unlockedShadeReleasedClean = false
                    }
                }

                if (wantSuppressNormalRows) {
                    val stackView = getStackView()
                    val activeNormalRows = HashSet<View>()
                    if (stackView != null) {
                        val childCount = stackView.childCount
                        for (i in 0 until childCount) {
                            val child = stackView.getChildAt(i) ?: continue
                            if (!refl.isExpandableRow(child)) continue
                            if (!child.isAttachedToWindow || refl.isRowRemoved(child) || child.visibility == View.GONE) {
                                continue
                            }
                            if (activeFocusRows.contains(child)) continue
                            if (!state.mustHideNormalRow(
                                    hiddenByHyperOs = refl.isRowNumStateAlphaHidden(child),
                                    alreadyHeld = suppressedNormalRows.contains(child)
                                )
                            ) continue
                            activeNormalRows.add(child)
                            enforceNormalRowSuppressed(child)
                            suppressedNormalRows.add(child)
                        }
                    }
                    val normIt = suppressedNormalRows.iterator()
                    while (normIt.hasNext()) {
                        val row = normIt.next()
                        if (!activeNormalRows.contains(row)) {
                            if (!activeFocusRows.contains(row)) {
                                restoreSingleNormalRow(row)
                            }
                            normIt.remove()
                        }
                    }
                    hasSuppressedNormalRows = suppressedNormalRows.isNotEmpty()
                    if (hasSuppressedNormalRows) {
                        unlockedShadeReleasedClean = false
                    }
                } else if (hasSuppressedNormalRows || suppressedNormalRows.isNotEmpty()) {
                    // Stay suppressed while suppressAll == true (e.g. settled in NUMBER);
                    // only drop detached/removed rows or rows promoted into activeFocusRows.
                    val normIt = suppressedNormalRows.iterator()
                    while (normIt.hasNext()) {
                        val row = normIt.next()
                        val detachedOrRemoved = !row.isAttachedToWindow ||
                            refl.isRowRemoved(row) ||
                            row.visibility == View.GONE
                        if (detachedOrRemoved) {
                            restoreSingleNormalRow(row)
                            normIt.remove()
                        } else if (activeFocusRows.contains(row)) {
                            normIt.remove()
                        }
                    }
                    hasSuppressedNormalRows = suppressedNormalRows.isNotEmpty()
                }
                return@withCardSuppressionGuard
            }

            if (state.barState != PillConstants.BAR_STATE_KEYGUARD ||
                state.isControlCenterVisible ||
                state.goingToFullShade ||
                state.isBouncerShowing ||
                state.coreHooksFailed
            ) {
                abortMorphTransition(
                    restoreCardTransforms = state.barState == PillConstants.BAR_STATE_SHADE || !state.preferredLockscreenCollapsed,
                    reason = "syncSuppressionExit"
                )
            }

            if (morphController.isActive && morphController.currentProgress < 0.99f) {
                return@withCardSuppressionGuard
            }

            HyperLogger.safeRun("syncLockscreenCardsSuppression.media") {
                val needRestoreScan = isMiMediaSuppressed || suppressedMediaViews.isNotEmpty()
                val mediaHeader = findOrGetMiMediaContainerView(
                    forceScan = forceMediaScan || needRestoreScan || state.hasActiveMedia
                )
                restoreAllMiMediaViews(mediaHeader)
                if (mediaHeader != null && !morphController.isActive) {
                    restoreMediaViewTree(mediaHeader)
                }
            }

            if (hasSuppressedFocusRows || suppressedFocusRows.isNotEmpty()) {
                restoreAllFocusRows()
            }
            if (hasSuppressedNormalRows || suppressedNormalRows.isNotEmpty()) {
                restoreAllNormalRows()
            }
        }
    }

    /** Whether rows may be hidden at all. [PillRuntimeState.mustHideNormalRow] then decides per row. */
    private fun shouldSuppressNonFocusNormalRows(nowMs: Long = SystemClock.uptimeMillis()): Boolean {
        if (!state.shouldSuppressLockscreenCards(nowMs)) return false
        return state.barState == PillConstants.BAR_STATE_KEYGUARD ||
            state.unlockReleaseGate.isHeldAt(nowMs) ||
            state.isInFullAod ||
            state.isGoingToSleep ||
            !state.isDeviceInteractive
    }

    private fun areAllNonFocusNormalRowsSuppressed(): Boolean {
        val stackView = getStackView() ?: return true
        val childCount = stackView.childCount
        for (i in 0 until childCount) {
            val child = stackView.getChildAt(i) ?: continue
            if (!refl.isExpandableRow(child)) continue
            if (!child.isAttachedToWindow || refl.isRowRemoved(child) || child.visibility == View.GONE) {
                continue
            }
            if (suppressedFocusRows.contains(child)) continue
            if (refl.isRowNumStateAlphaHidden(child)) continue
            val clipEmpty = child.clipBounds?.isEmpty == true
            if (!suppressedNormalRows.contains(child) || child.alpha > 0.01f || !clipEmpty) {
                return false
            }
        }
        return true
    }

    private fun hasAnyUnsuppressedTrackedFocusRow(): Boolean {
        if (!state.hasActiveFocusItems) return false
        if (!hasSuppressedFocusRows || suppressedFocusRows.isEmpty()) return true
        for (ref in trackedFocusRowRefs) {
            val row = ref.get() ?: continue
            if (row.isAttachedToWindow &&
                (!suppressedFocusRows.contains(row) || row.alpha > 0f || row.transitionAlpha > 0f)
            ) {
                return true
            }
        }
        return false
    }

    private fun ensureCardsSuppressedBeforeClockStretch(
        nowMs: Long = SystemClock.uptimeMillis(),
        forceWhenFlipping: Boolean = false
    ) {
        if (morphController.isActive || Looper.myLooper() != Looper.getMainLooper()) return
        if (!state.shouldSuppressLockscreenCards(nowMs)) return
        val needFocus = hasAnyUnsuppressedTrackedFocusRow()
        val needMedia = state.hasActiveMedia && !isMiMediaSuppressed
        val needNormal = shouldSuppressNonFocusNormalRows(nowMs) && !areAllNonFocusNormalRowsSuppressed()
        if (forceWhenFlipping || needFocus || needMedia || needNormal) {
            val needMediaScan = state.hasActiveMedia &&
                (miMediaContainerRef?.get()?.isAttachedToWindow != true)
            syncLockscreenCardsSuppression(nowMs, forceMediaScan = needMediaScan)
        }
    }

    private fun collectFocusRowsToRestore(): Set<View> {
        val result = LinkedHashSet<View>()
        result.addAll(suppressedFocusRows)
        for (ref in trackedFocusRowRefs) {
            val row = ref.get() ?: continue
            if (row.isAttachedToWindow) {
                result.add(row)
            }
        }
        return result
    }

    private fun enforceFocusRowSuppressed(row: View) {
        withCardSuppressionGuard {
            var changed = false
            if (row.alpha != 0f) {
                row.alpha = 0f
                changed = true
            }
            if (row.transitionAlpha != 0f) {
                row.transitionAlpha = 0f
                changed = true
            }
            val curClip = row.clipBounds
            if (curClip == null || !curClip.isEmpty) {
                row.clipBounds = emptyClipRect
                changed = true
            }
            if (changed) {
                row.invalidate()
            }
        }
    }

    private fun restoreSingleFocusRow(row: View, ignoreMorphGuard: Boolean = false) {
        withCardSuppressionGuard {
            HyperLogger.safeRun("restoreSingleFocusRow") {
                if (!ignoreMorphGuard && morphController.isManagingView(row)) return@safeRun
                val curClip = row.clipBounds
                val needsRestore = curClip != null ||
                    row.visibility == View.INVISIBLE ||
                    row.alpha != 1.0f ||
                    row.transitionAlpha != 1.0f ||
                    row.scaleX != 1.0f ||
                    row.scaleY != 1.0f
                if (!needsRestore) return@safeRun
                if (curClip != null) row.clipBounds = null
                if (row.visibility == View.INVISIBLE) row.visibility = View.VISIBLE
                if (row.alpha != 1.0f) row.alpha = 1.0f
                if (row.transitionAlpha != 1.0f) row.transitionAlpha = 1.0f
                if (row.scaleX != 1.0f) row.scaleX = 1.0f
                if (row.scaleY != 1.0f) row.scaleY = 1.0f
                refl.restoreRowNumStateAlphaIfHidden(row)
                refl.invokeExpandableUpdateClipping(row)
                row.invalidate()
            }
        }
    }

    private fun restoreAllFocusRows(ignoreMorphGuard: Boolean = false) {
        withCardSuppressionGuard {
            val toRestore = HashSet<View>()
            toRestore.addAll(suppressedFocusRows)
            for (ref in trackedFocusRowRefs) {
                ref.get()?.let { toRestore.add(it) }
            }
            suppressedFocusRows.clear()
            hasSuppressedFocusRows = false
            for (row in toRestore) {
                restoreSingleFocusRow(row, ignoreMorphGuard = ignoreMorphGuard)
            }
        }
    }

    private fun enforceNormalRowSuppressed(row: View) {
        withCardSuppressionGuard {
            var changed = false
            if (row.alpha != 0f) {
                row.alpha = 0f
                changed = true
            }
            if (row.transitionAlpha != 0f) {
                row.transitionAlpha = 0f
                changed = true
            }
            val curClip = row.clipBounds
            if (curClip == null || !curClip.isEmpty) {
                row.clipBounds = emptyClipRect
                changed = true
            }
            if (changed) {
                row.invalidate()
            }
        }
    }

    private fun restoreSingleNormalRow(row: View, ignoreMorphGuard: Boolean = false) {
        withCardSuppressionGuard {
            HyperLogger.safeRun("restoreSingleNormalRow") {
                if (!ignoreMorphGuard && morphController.isManagingView(row)) return@safeRun
                val curClip = row.clipBounds
                val needsRestore = curClip != null ||
                    row.visibility == View.INVISIBLE ||
                    row.alpha != 1.0f ||
                    row.transitionAlpha != 1.0f ||
                    row.scaleX != 1.0f ||
                    row.scaleY != 1.0f
                if (!needsRestore) return@safeRun
                if (curClip != null) row.clipBounds = null
                if (row.visibility == View.INVISIBLE) row.visibility = View.VISIBLE
                if (row.alpha != 1.0f) row.alpha = 1.0f
                if (row.transitionAlpha != 1.0f) row.transitionAlpha = 1.0f
                if (row.scaleX != 1.0f) row.scaleX = 1.0f
                if (row.scaleY != 1.0f) row.scaleY = 1.0f
                refl.restoreRowNumStateAlphaIfHidden(row)
                refl.invokeExpandableUpdateClipping(row)
                row.invalidate()
            }
        }
    }

    private fun restoreAllNormalRows(ignoreMorphGuard: Boolean = false) {
        withCardSuppressionGuard {
            val toRestore = HashSet<View>(suppressedNormalRows)
            suppressedNormalRows.clear()
            hasSuppressedNormalRows = false
            if (!state.shouldSuppressLockscreenCards()) {
                val stackView = getStackView()
                if (stackView != null) {
                    val childCount = stackView.childCount
                    for (i in 0 until childCount) {
                        val child = stackView.getChildAt(i) ?: continue
                        if (!refl.isExpandableRow(child) || refl.isRowRemoved(child) || child.visibility == View.GONE) {
                            continue
                        }
                        toRestore.add(child)
                    }
                }
            }
            for (row in toRestore) {
                restoreSingleNormalRow(row, ignoreMorphGuard = ignoreMorphGuard)
            }
        }
    }

    private fun findOrGetMiMediaContainerView(forceScan: Boolean): View? {
        val cached = miMediaContainerRef?.get()
        if (cached != null && cached.isAttachedToWindow) {
            val normalized = refl.findMiuiMediaHeaderAncestor(cached)
            if (normalized !== cached) {
                miMediaContainerRef = WeakReference(normalized)
            }
            return normalized
        }
        if (!forceScan) return null

        val miMediaId = refl.idMiMediaControls
        val stackView = getStackView()
        val headerClass = refl.miuiMediaHeaderClass

        var found: View? = null
        if (stackView != null) {
            for (i in 0 until stackView.childCount) {
                val child = stackView.getChildAt(i) ?: continue
                val isHeaderClass = headerClass?.isInstance(child) == true
                val matchesId = miMediaId != 0 &&
                    (child.id == miMediaId || child.findViewById<View>(miMediaId) != null)
                if (isHeaderClass || matchesId) {
                    found = refl.findMiuiMediaHeaderAncestor(child)
                    break
                }
            }
        }
        if (found == null && miMediaId != 0) {
            windowRootRef?.get()?.findViewById<View>(miMediaId)?.let {
                found = refl.findMiuiMediaHeaderAncestor(it)
            }
        }

        if (found != null) {
            miMediaContainerRef = WeakReference(found)
            ensureMiMediaTouchHooksInstalled(found, stackView)
            if (lastLoggedMediaContainerRef?.get() !== found) {
                lastLoggedMediaContainerRef = WeakReference(found)
                HyperLogger.d { "Located native media container: ${found.javaClass.name} (id=${found.id})" }
            }
        }
        return found
    }

    private fun ensureMiMediaTouchHooksInstalled(mediaView: View, stackView: ViewGroup?) {
        HyperLogger.safeRun("ensureMiMediaTouchHooksInstalled") {
            var cls: Class<*>? = mediaView.javaClass
            while (cls != null && !cls.name.startsWith("android.")) {
                val declared = refl.getDeclaredDispatchTouchEvent(cls)
                if (declared != null && installedHooks.add(declared)) {
                    XposedBridge.hookMethod(
                        declared,
                        object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                if ((param.thisObject === miMediaContainerRef?.get() ||
                                        suppressedMediaViews.contains(param.thisObject)) &&
                                    state.hasActiveMedia &&
                                    state.shouldSuppressLockscreenCards()
                                ) {
                                    param.result = false
                                }
                            }
                        }
                    )
                }
                cls = cls.superclass
            }

            if (stackView != null) {
                installNsslDispatchTouchHook(stackView.javaClass)
            }
            nsslControllerRef?.get()?.let { hookNotificationCallbackRuntimeClass(it) }
        }
    }

    private fun isRawPointInView(view: View, rawX: Float, rawY: Float): Boolean {
        if (!view.isAttachedToWindow || view.width <= 0 || view.height <= 0) return false
        view.getLocationOnScreen(tempScreenLoc)
        return rawX >= tempScreenLoc[0] &&
            rawX <= tempScreenLoc[0] + view.width &&
            rawY >= tempScreenLoc[1] &&
            rawY <= tempScreenLoc[1] + view.height
    }

    /**
     * Seals mi_media_controls across collapsed Keyguard, CC & Full AOD without ViewState.applyToView:
     * hides outer MiuiMediaHeaderView, inner mediaViewHolder.player, and any mi_media_controls child.
     */
    private fun enforceMiMediaSuppressed(mediaView: View) {
        withCardSuppressionGuard {
            isMiMediaSuppressed = true
            unlockedShadeReleasedClean = false
            val header = refl.findMiuiMediaHeaderAncestor(mediaView)
            suppressSingleMediaView(header, hideVisibility = false)
            refl.getMiuiMediaInnerPlayer(header)?.let { player ->
                suppressSingleMediaView(player, hideVisibility = true)
            }
            if (refl.idMiMediaControls != 0) {
                header.findViewById<View>(refl.idMiMediaControls)?.let { innerById ->
                    if (innerById !== header) {
                        suppressSingleMediaView(innerById, hideVisibility = true)
                    }
                }
            }
        }
    }

    private fun suppressSingleMediaView(view: View, hideVisibility: Boolean) {
        suppressedMediaViews.add(view)
        if (view.alpha != 0f) view.alpha = 0f
        if (view.transitionAlpha != 0f) view.transitionAlpha = 0f
        val curClip = view.clipBounds
        if (curClip == null || !curClip.isEmpty) {
            view.clipBounds = emptyClipRect
        }
        if (hideVisibility && view.visibility == View.VISIBLE) {
            visibilityHiddenMediaViews.add(view)
            view.visibility = View.INVISIBLE
        }
    }

    private fun restoreMiMediaCard() {
        restoreAllMiMediaViews(miMediaContainerRef?.get())
    }

    /**
     * Synchronously restores both the outer `MiuiMediaHeaderView` and every direct child /
     * inner player (`innerMedia`, `mi_media_controls`) so neither layer can remain stranded at
     * `alpha = 0f` or offset after scrub cancel, mid-air reversal, or expand from NUMBER/synthSwipe.
     *
     * CRITICAL: Never zeros outer `header.translationY` (managed by HyperOS NSSL `SSAInj.updateChild2`).
     */
    private fun restoreMediaViewTree(mediaHeader: View) {
        withCardSuppressionGuard {
            HyperLogger.safeRun("restoreMediaViewTree") {
                val header = refl.findMiuiMediaHeaderAncestor(mediaHeader)
                suppressedMediaViews.remove(header)
                visibilityHiddenMediaViews.remove(header)

                if (header.clipBounds != null) header.clipBounds = null
                if (header.visibility == View.INVISIBLE) header.visibility = View.VISIBLE
                if (header.scaleX != 1.0f) header.scaleX = 1.0f
                if (header.scaleY != 1.0f) header.scaleY = 1.0f
                if (header.alpha != 1.0f) header.alpha = 1.0f
                if (header.transitionAlpha != 1.0f) header.transitionAlpha = 1.0f
                refl.invokeExpandableUpdateClipping(header)
                header.invalidate()

                val innerViews = LinkedHashSet<View>()
                if (header is ViewGroup) {
                    for (i in 0 until header.childCount) {
                        val child = header.getChildAt(i) ?: continue
                        if (child !== header) innerViews.add(child)
                    }
                }
                refl.getMiuiMediaInnerPlayer(header)?.let { player ->
                    if (player !== header) innerViews.add(player)
                }
                if (refl.idMiMediaControls != 0) {
                    header.findViewById<View>(refl.idMiMediaControls)?.let { innerById ->
                        if (innerById !== header) innerViews.add(innerById)
                    }
                }
                for (inner in innerViews) {
                    suppressedMediaViews.remove(inner)
                    visibilityHiddenMediaViews.remove(inner)
                    if (inner.clipBounds != null) inner.clipBounds = null
                    if (inner.visibility == View.INVISIBLE) inner.visibility = View.VISIBLE
                    if (inner.scaleX != 1.0f) inner.scaleX = 1.0f
                    if (inner.scaleY != 1.0f) inner.scaleY = 1.0f
                    if (inner.translationY != 0f) inner.translationY = 0f
                    if (inner.alpha != 1.0f) inner.alpha = 1.0f
                    if (inner.transitionAlpha != 1.0f) inner.transitionAlpha = 1.0f
                    inner.invalidate()
                }
                if (suppressedMediaViews.isEmpty() && visibilityHiddenMediaViews.isEmpty()) {
                    isMiMediaSuppressed = false
                }
            }
        }
    }

    private fun restoreAllMiMediaViews(mediaHeader: View?) {
        val suppressedSnapshot = HashSet(suppressedMediaViews)
        val hiddenVisSnapshot = HashSet(visibilityHiddenMediaViews)
        if (suppressedSnapshot.isEmpty() && hiddenVisSnapshot.isEmpty() && !isMiMediaSuppressed) {
            if (mediaHeader != null && !morphController.isActive) {
                restoreMediaViewTree(mediaHeader)
            }
            return
        }
        withCardSuppressionGuard {
            HyperLogger.safeRun("restoreAllMiMediaViews") {
                val toRestore = HashSet<View>()
                toRestore.addAll(suppressedSnapshot)
                toRestore.addAll(hiddenVisSnapshot)
                if (mediaHeader != null) {
                    toRestore.add(mediaHeader)
                    refl.getMiuiMediaInnerPlayer(mediaHeader)?.let { toRestore.add(it) }
                    if (refl.idMiMediaControls != 0) {
                        mediaHeader.findViewById<View>(refl.idMiMediaControls)?.let { toRestore.add(it) }
                    }
                }
                suppressedMediaViews.clear()
                visibilityHiddenMediaViews.clear()
                isMiMediaSuppressed = false
                for (view in toRestore) {
                    if (morphController.isManagingView(view)) continue
                    val curClip = view.clipBounds
                    val shouldRestoreVis = hiddenVisSnapshot.contains(view) ||
                        (view !== mediaHeader && suppressedSnapshot.contains(view) && view.visibility == View.INVISIBLE)
                    val needsVisRestore = shouldRestoreVis && view.visibility != View.VISIBLE
                    val needsClipRestore = curClip != null && curClip.isEmpty
                    val needsTransformRestore = view.scaleX != 1.0f ||
                        view.scaleY != 1.0f ||
                        (view !== mediaHeader && view.translationY != 0f)
                    val needsAlphaRestore = view.alpha != 1.0f || view.transitionAlpha != 1.0f
                    if (needsVisRestore || needsClipRestore || needsTransformRestore || needsAlphaRestore) {
                        if (needsClipRestore) view.clipBounds = null
                        if (needsVisRestore) view.visibility = View.VISIBLE
                        if (view.scaleX != 1.0f) view.scaleX = 1.0f
                        if (view.scaleY != 1.0f) view.scaleY = 1.0f
                        if (view !== mediaHeader && view.translationY != 0f) view.translationY = 0f
                        if (view.alpha != 1.0f) view.alpha = 1.0f
                        if (view.transitionAlpha != 1.0f) view.transitionAlpha = 1.0f
                        view.invalidate()
                    }
                }
                if (mediaHeader != null && !morphController.isActive) {
                    restoreMediaViewTree(mediaHeader)
                }
            }
        }
    }

    private fun scheduleDelayedMediaSuppressionScans() {
        mainHandler.removeCallbacks(delayedMediaScan1)
        mainHandler.removeCallbacks(delayedMediaScan2)
        mainHandler.postDelayed(delayedMediaScan1, 120L)
        mainHandler.postDelayed(delayedMediaScan2, 400L)
    }

    // -------------------------------------------------------------------------
    // State Synchronization & Coalesced Event-Driven Rendering
    // -------------------------------------------------------------------------
    private fun bindNativeMedia(owner: Any, data: Any?) {
        val ctx = windowRootRef?.get()?.context ?: keyguardRootRef?.get()?.context ?: return
        ensureMediaTrackerStarted(ctx)
        if (data == null || !refl.mediaActive(data)) {
            mediaTracker?.bindHeader(null, null)
            return
        }
        // A resumption card outlives its session, so the old controller has nothing left to report.
        val controller = if (refl.isMediaDataResumption(data)) null else refl.headerController(owner, data, ctx)
        if (controller != null) {
            mediaTracker?.bindHeader(controller, null)
            return
        }
        val title = refl.getMediaDataSong(data).orEmpty()
        val pkg = refl.mediaPackage(data).orEmpty()
        val artwork = (refl.getMediaDataArtworkIcon(data)?.loadDrawable(ctx) as? BitmapDrawable)
            ?.bitmap?.takeUnless { it.isRecycled }
        val snapshot = if (title.isBlank() || pkg.isBlank()) null else MediaSnapshot(
            pkg, title, refl.getMediaDataArtist(data).orEmpty(), artwork, refl.mediaPlaying(data)
        )
        mediaTracker?.bindHeader(null, snapshot, refl.mediaDuration(data))
    }

    /** [asleep] ignores the sleep signals themselves: the overlay is on its way out because of them. */
    private fun immersiveAllowed(asleep: Boolean) = !ImmersiveMediaController.mustDismiss(
        onKeyguard = state.barState == PillConstants.BAR_STATE_KEYGUARD && !state.goingToFullShade &&
            state.preferredLockscreenCollapsed && !morphController.isActive,
        screenOn = !state.isDisplayOff && if (asleep) {
            ImmersiveMediaController.collapsesOnSleep(activeConfig.showOnFullAod, state.displayState)
        } else {
            state.isDeviceInteractive && !state.isGoingToSleep &&
                state.displayState != Display.STATE_DOZE && state.displayState != Display.STATE_DOZE_SUSPEND
        },
        inAod = !asleep && state.isInAodVisualMode,
        bouncer = state.isBouncerShowing,
        controlCenter = state.isControlCenterVisible,
        hasActiveMedia = state.hasActiveMedia,
        enabled = activeConfig.immersiveMediaEnabled && !state.coreHooksFailed
    )

    /** Takes the native clock over for the player. Returns the view its backdrop must go under, or null. */
    private fun attachImmersiveClock(layout: ImmersiveLayoutSpec): View? {
        val container = resolveClockContainerView() ?: return null
        if (container.parent !is FrameLayout || !container.isAttachedToWindow ||
            container.visibility != View.VISIBLE || container.z < 0f || morphController.isActive
        ) return null
        val interactor = clockInteractorRef?.get()
            ?: refl.getPanelClockInteractor(panelControllerRef?.get(), container)?.also {
                clockInteractorRef = WeakReference(it)
            } ?: return null
        val from = if (state.shouldStretchLockscreenClock()) computeStretchedClockNotifY(interactor)
            else refl.getInteractorCurrentStateNotifY(interactor) ?: return null
        val to = resolveShrunkClockMinNotifY(interactor, container)
        if (!StackClockPosition.isPosition(from) || !StackClockPosition.isPosition(to)) return null
        val below = immersiveClock.attach(
            container, refl.getClockSecondaryLayerView(container),
            refl.getClockContentTop(interactor), to - refl.getClockNotifMargin(interactor), layout
        ) ?: return null
        cancelPendingClockDispatch()
        resetMorphClockScrubState()
        immersiveClockFrom = from
        immersiveClockTo = to
        morphClockStretchOverride = isClockCurrentlyStretched
        activeMorphClockScrubY = from
        immersiveOwnsClockY = true
        return below
    }

    /** The same lock and handoff as the Pill/Stack morph, which can never run at the same time. */
    private fun driveImmersiveClock(motion: ImmersiveMediaController) {
        if (!immersiveClock.attached) return
        immersiveClock.apply(motion)
        if (!immersiveOwnsClockY) return
        if (motion.fallingAsleep || morphController.isActive) {
            // HyperOS starts its AOD clock animation now and needs its own height back.
            releaseImmersiveClockY()
            return
        }
        val interactor = clockInteractorRef?.get()
        val container = clockContainerRef?.get()
        val p = motion.flight
        val y = immersiveClockFrom + (immersiveClockTo - immersiveClockFrom) * p
        val stretch = when {
            p <= CLOCK_EARLY_STRETCH_ENTER_PROGRESS -> true
            p >= CLOCK_EARLY_STRETCH_EXIT_PROGRESS -> false
            else -> morphClockStretchOverride ?: isClockCurrentlyStretched
        }
        val flip = stretch != morphClockStretchOverride
        val move = lastMorphScrubClockY.isNaN() || abs(y - lastMorphScrubClockY) >= CLOCK_SCRUB_MIN_DELTA_PX
        val settling = motion.state == ImmersiveMediaController.State.COLLAPSING
        if (move || flip) activeMorphClockScrubY = y
        if (settling && !clockHandoff.settleTargetY.isFinite()) {
            clockHandoff.beginSettle(immersiveClockFrom, nativeClock(interactor, container))
        } else if (!settling) {
            clockHandoff.clear()
        }
        if (!move && !flip) return
        isDispatchingClockStretch = true
        try {
            if (flip) {
                morphClockStretchOverride = stretch
                isClockCurrentlyStretched = stretch
                refl.dispatchClockHasNotification(
                    panelControllerRef?.get(), container, !stretch && state.hasAnyLockscreenContent
                )
            }
            if (move) {
                lastMorphScrubClockY = y
                lastDispatchedClockY = y
                refl.dispatchClockNotifYScrub(interactor, container, y)
            }
        } finally {
            isDispatchingClockStretch = false
        }
    }

    /** Gives the clock's height back to HyperOS, at the place the lockscreen needs right now. */
    private fun releaseImmersiveClockY() {
        if (!immersiveOwnsClockY) return
        immersiveOwnsClockY = false
        // A morph that has just started owns the same lock already.
        if (morphController.isActive) return
        val now = SystemClock.uptimeMillis()
        val interactor = clockInteractorRef?.get()
        val container = clockContainerRef?.get()
        if (interactor == null || !state.shouldStretchLockscreenClock(now)) {
            resetMorphClockScrubState()
            syncClockStretchState(now, immediate = true)
            return
        }
        val y = computeStretchedClockNotifY(interactor)
        activeMorphClockScrubY = y
        isDispatchingClockStretch = true
        try {
            if (morphClockStretchOverride != true) {
                morphClockStretchOverride = true
                refl.dispatchClockHasNotification(panelControllerRef?.get(), container, false)
            }
            clockHandoff.finishSettle(y, nativeClock(interactor, container))
            isClockCurrentlyStretched = true
            lastDispatchedClockY = y
        } finally {
            isDispatchingClockStretch = false
            resetMorphClockScrubState()
        }
    }

    private fun releaseImmersiveClock() {
        immersiveClock.release()
        HyperLogger.safeRun("releaseImmersiveClock") { releaseImmersiveClockY() }
    }

    private fun openImmersive() {
        if (!immersiveAllowed(asleep = false) || !state.shouldShowPill()) return
        val pill = pillViewRef?.get() ?: return
        val root = windowRootRef?.get() ?: return
        val metrics = screenMetrics ?: return
        val track = mediaTracker?.currentTrack ?: return
        val art = pill.mediaArtworkBounds() ?: return
        if (!pill.getScreenBounds(tempTouchRect)) return
        val bounds = with(tempTouchRect) { MediaBox(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat()) }
        val shortcuts = metrics.shortcutHeightPx.takeIf { it > 0 }?.toFloat()
            ?: PillPlacementResolver.SHORTCUT_AREA_DP * metrics.density
        val layout = ImmersiveLayoutSpec(
            metrics.screenWidthPx, metrics.screenHeightPx, metrics.density, bounds, art,
            placement.safeFodExclusionRect,
            metrics.screenHeightPx - maxOf(shortcuts, metrics.bottomInsetPx + 48f * metrics.density),
            root.rootWindowInsets?.displayCutout?.safeInsetTop?.toFloat() ?: 0f
        )
        if (layout.unit <= 0f) return
        val overlay = immersiveRef?.get() ?: ImmersiveMediaOverlayView(
            root.context, ::immersiveAllowed, ::retireImmersive,
            onFrame = { HyperLogger.safeRun("driveImmersiveClock") { driveImmersiveClock(it) } },
            onCollapsed = {
                releaseImmersiveClock()
                scheduleRender()
            }
        ) { cmd, ms ->
            mediaTracker?.perform(cmd, ms) == true
        }.also { immersiveRef = WeakReference(it) }
        if (overlay.active) return
        fun systemView(name: String): View? {
            val id = root.resources.getIdentifier(name, "id", PillConstants.TARGET_PACKAGE)
            return if (id == 0) null else root.findViewById(id)
        }
        // legacy_window_root on houji: keyguard_root (clock + bottom area),
        // shared_notification_container (NSSL), pill, ... bouncer, CC, AOD.
        // Gxzw has its own window. Keep equal-Z sibling order, including after reinflation.
        val shared = sharedNotifContainerRef?.get()
        val index = maxOf(root.indexOfChild(pill), root.indexOfChild(shared)) + 1
        if (index == 0) return
        val ceiling = listOfNotNull(
            systemView("keyguard_bouncer_container"), controlCenterContainerRef?.get(),
            aodRootViewRef?.get(), systemView("keyguard_bottom_area"), systemView("keyguard_shortcut_container")
        ).filter { it.parent === root }
        val z = maxOf(if (pill.parent === root) pill.z else 0f, shared?.z ?: 0f)
        if (ceiling.any { it.z < z || (it.z == z && root.indexOfChild(it) < index) }) return
        if (overlay.parent !== root || root.indexOfChild(overlay) != index) {
            (overlay.parent as? ViewGroup)?.removeView(overlay)
            val match = ViewGroup.LayoutParams.MATCH_PARENT
            val params = if (root is FrameLayout) FrameLayout.LayoutParams(match, match)
                else ViewGroup.LayoutParams(match, match)
            root.addView(overlay, maxOf(root.indexOfChild(pill), root.indexOfChild(shared)) + 1, params)
        }
        overlay.translationZ = z
        fun covered(view: View?): Boolean {
            var parent = view ?: return true
            while (parent.parent !== root) parent = parent.parent as? View ?: return true
            return parent.z < z || (parent.z == z && root.indexOfChild(parent) < root.indexOfChild(overlay))
        }
        val nativeClock = HyperLogger.safeRun("attachImmersiveClock") { attachImmersiveClock(layout) }
        // Above the clock's layer HyperOS keeps drawing its own shortcuts.
        val shortcut = if (nativeClock != null) null
            else systemView("keyguard_shortcut_container")?.takeIf { covered(it) }
        val node = shortcut?.let {
            runCatching { XposedHelpers.getObjectField(it, "mRenderNode") as? android.graphics.RenderNode }.getOrNull()
        }
        if (HyperLogger.safeRun("ImmersiveMedia.show") {
                overlay.applyConfig(activeConfig)
                overlay.show(pill, layout, track,
                    nativeClock == null && covered(resolveClockContainerView()), shortcut, node, nativeClock)
            } == null
        ) {
            overlay.dismissImmediately()
            releaseImmersiveClock()
        } else if (immersiveHoldsClock()) {
            syncClockStretchState(SystemClock.uptimeMillis(), immediate = true)
        }
        syncCustomizeButton()
    }

    /** Called by every sleep signal, in whatever order HyperOS sends them. Only the first one counts. */
    private fun collapseImmersiveForSleep() {
        val overlay = immersiveRef?.get() ?: return
        val collapse = {
            if (overlay.active && !overlay.fallingAsleep) {
                if (immersiveAllowed(asleep = true) && refl.isFullAodEnabled(overlay.context)) {
                    overlay.collapseImmersive(fast = true)
                } else {
                    overlay.dismissImmediately()
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) collapse()
        else mainHandler.post { HyperLogger.safeRun("collapseImmersiveForSleep") { collapse() } }
    }

    /** The overlay may not stay. A sleep noticed by polling still gets the animated exit. */
    private fun retireImmersive() {
        val asleep = immersiveRef?.get()?.fallingAsleep == true
        if (state.isInAodVisualMode && !asleep) collapseImmersiveForSleep() else dismissImmersiveImmediately()
    }

    private fun dismissImmersiveImmediately() {
        val overlay = immersiveRef?.get() ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) overlay.dismissImmediately()
        else mainHandler.post { overlay.dismissImmediately() }
    }

    private fun detachImmersive() {
        val overlay = immersiveRef?.get() ?: return
        overlay.dismissImmediately()
        overlay.detachScene()
        (overlay.parent as? ViewGroup)?.removeView(overlay)
        immersiveRef = null
    }

    private fun ensureMediaTrackerStarted(context: Context) {
        val appCtx = context.applicationContext ?: context
        if (powerManager == null) {
            powerManager = runCatching { appCtx.getSystemService(PowerManager::class.java) }.getOrNull()
        }
        if (displayManager == null) {
            displayManager = runCatching { appCtx.getSystemService(DisplayManager::class.java) }.getOrNull()
        }
        if (!displayListenerRegistered) {
            displayManager?.let { dm ->
                runCatching {
                    dm.registerDisplayListener(displayListener, mainHandler)
                    displayListenerRegistered = true
                }
            }
        }
        if (mediaTracker != null) return
        mediaTracker = MediaSessionTracker(context, onTrackChanged = { track ->
            if (track == null) dismissImmersiveImmediately() else immersiveRef?.get()?.bind(track)
        }, clickHeader = { command ->
            val header = findOrGetMiMediaContainerView(forceScan = true)
            header != null && refl.clickHeaderAction(header, command)
        }) { snapshot ->
            state.media = snapshot
            state.clearStaleUserSelection(morphController.isActive)
            scheduleRender()
            if (snapshot != null) {
                scheduleDelayedMediaSuppressionScans()
            }
        }.also { it.start() }
    }

    private fun refreshControlCenterState() {
        ccDelegateRef?.get()?.let { delegate ->
            if (!ccDelegateHooksInstalled || !ccDelegateInitialSynced) {
                refl.getCcVisibleState(delegate)?.let { state.ccDelegateVisible = it }
                refl.getCcAppearState(delegate)?.let { state.ccDelegateAppear = it }
                refl.getCcExpansionState(delegate)?.let { state.ccDelegateExpansion = it }
                refl.getCcBlurRatioState(delegate)?.let { state.ccDelegateBlurRatio = it }
                ccDelegateInitialSynced = true
            }
        }

        val windowRoot = windowRootRef?.get()
        var ccContainer = controlCenterContainerRef?.get()
        if ((ccContainer == null || !ccContainer.isAttachedToWindow) && windowRoot != null) {
            ccContainer = findControlCenterContainer(windowRoot)
            if (ccContainer != null) {
                controlCenterContainerRef = WeakReference(ccContainer)
            }
        }
        if (ccContainer == null ||
            !ccContainer.isAttachedToWindow ||
            ccContainer.visibility != View.VISIBLE ||
            ccContainer.alpha <= PillConstants.ALPHA_VISIBLE_THRESHOLD
        ) {
            state.isControlCenterViewVisible = false
            return
        }

        var contentContainer = controlCenterContentRef?.get()
        if (contentContainer == null || !contentContainer.isAttachedToWindow) {
            cacheControlCenterChildren(ccContainer)
            contentContainer = controlCenterContentRef?.get()
        }

        var viewVisible = false
        if (contentContainer != null &&
            contentContainer.visibility == View.VISIBLE &&
            contentContainer.alpha > PillConstants.ALPHA_VISIBLE_THRESHOLD
        ) {
            for (i in 0 until contentContainer.childCount) {
                val child = contentContainer.getChildAt(i)
                if (child.visibility == View.VISIBLE && child.alpha > PillConstants.ALPHA_VISIBLE_THRESHOLD) {
                    viewVisible = true
                    break
                }
            }
        }

        if (!viewVisible) {
            val secondaryParent = controlCenterSecondaryRef?.get()
            if (secondaryParent != null &&
                secondaryParent.visibility == View.VISIBLE &&
                secondaryParent.alpha > PillConstants.ALPHA_VISIBLE_THRESHOLD
            ) {
                viewVisible = true
            }
        }

        state.isControlCenterViewVisible = viewVisible
    }

    private fun refreshDisplayAndAodViewState() {
        val dm = displayManager ?: (pillViewRef?.get()?.context ?: keyguardRootRef?.get()?.context)?.let { ctx ->
            runCatching { (ctx.applicationContext ?: ctx).getSystemService(DisplayManager::class.java) }.getOrNull()
                ?.also { displayManager = it }
        }
        val dispState = pillViewRef?.get()?.display?.state
            ?: dm?.getDisplay(Display.DEFAULT_DISPLAY)?.state
            ?: state.displayState
        state.displayState = dispState
        state.isDisplayOff = (dispState == Display.STATE_OFF)

        windowRootRef?.get()?.let { cacheAodViews(it) }
        val aodRoot = aodRootViewRef?.get()
        val blackBg = aodBlackBgViewRef?.get()
        state.isAodBlackBgOpaque = aodRoot != null &&
            aodRoot.visibility == View.VISIBLE &&
            aodRoot.alpha > 0.5f &&
            blackBg != null &&
            blackBg.visibility == View.VISIBLE &&
            blackBg.alpha > 0.5f
    }

    private fun refreshContainerAndPowerState() {
        val now = SystemClock.uptimeMillis()
        val shouldPollPowerDisplay = !wakeLifecycleHooksInstalled ||
            !displayListenerRegistered ||
            lastPowerDisplayPollAtMs == 0L ||
            (now - lastPowerDisplayPollAtMs) >= 250L
        if (shouldPollPowerDisplay) {
            val pm = powerManager ?: (pillViewRef?.get()?.context ?: keyguardRootRef?.get()?.context)?.let { ctx ->
                runCatching { (ctx.applicationContext ?: ctx).getSystemService(PowerManager::class.java) }.getOrNull()
                    ?.also { powerManager = it }
            }
            val pmInteractive = pm?.isInteractive ?: true
            state.isDeviceInteractive = !state.isGoingToSleep &&
                (pmInteractive || now < state.wakeDisplayGraceUntilMs)
            refreshDisplayAndAodViewState()
            lastPowerDisplayPollAtMs = now
        } else {
            state.isDeviceInteractive = !state.isGoingToSleep &&
                (state.isDeviceInteractive || now < state.wakeDisplayGraceUntilMs)
        }

        var containerVm = notifContainerViewModelRef?.get()
        if (containerVm == null) {
            val vm = viewModelRef?.get() ?: return
            containerVm = refl.getVmNotifContainerVm(vm)
            if (containerVm != null) {
                notifContainerViewModelRef = WeakReference(containerVm)
            }
        }
        val activeContainerVm = containerVm ?: return

        val prevStackState = state.containerStackStateName
        val nextStackState = refl.getContainerStackStateName(activeContainerVm)?.also {
            state.containerStackStateName = it
        }
        refl.getContainerNumStateAlpha(activeContainerVm)?.let {
            state.containerNumAlpha = it
        }
        refl.getContainerIsShowingFullAod(activeContainerVm)?.let { fullAod ->
            val now = SystemClock.uptimeMillis()
            if (!(fullAod && state.isDeviceInteractive && now < wakeForcedAwakeUntilMs)) {
                state.isInFullAod = fullAod
                if (fullAod) {
                    mainHandler.removeCallbacks(delayedAodHandoffCheck)
                }
            }
        }
        if (nextStackState == "NUMBER") {
            state.stuckExpandedSinceMs = 0L
            state.suddenNumberToStackAtMs = 0L
            state.syntheticLowPriorityCollapseActive = false
            state.syntheticSwipeCollapseActive = false
        } else if (nextStackState != null &&
            !isReleasingContainerToStack &&
            state.preferredLockscreenCollapsed &&
            state.hasAnyNormalNotifications &&
            state.barState == PillConstants.BAR_STATE_KEYGUARD &&
            !state.goingToFullShade &&
            state.isDeviceInteractive &&
            !state.isGoingToSleep &&
            !state.isInDozeOrAod &&
            !state.isControlCenterVisible &&
            !state.isBouncerShowing &&
            now >= state.userExpandingStackUntilMs &&
            !state.collapseRestoreExhausted
        ) {
            if (prevStackState == "NUMBER" && nextStackState == "STACK") {
                state.suddenNumberToStackAtMs = now
            }
            if (state.stuckExpandedSinceMs == 0L) {
                state.stuckExpandedSinceMs = now
            }
        }
        if (state.isDefaultLockscreenStateNumber == null) {
            refl.getContainerDefaultStateIsNumber(activeContainerVm)?.let {
                state.isDefaultLockscreenStateNumber = it
            }
        }
    }

    private fun resolveContainerViewModel(): Any? {
        notifContainerViewModelRef?.get()?.let { return it }
        val vm = viewModelRef?.get() ?: return null
        return refl.getVmNotifContainerVm(vm)?.also {
            notifContainerViewModelRef = WeakReference(it)
        }
    }

    private fun resolveLiveBarState(containerVm: Any?): Int {
        val sbscState = nsslControllerRef?.get()?.let { refl.getLiveStatusBarState(it) }
        val nsslBar = nsslControllerRef?.get()?.let { refl.getNsslBarState(it, state.barState) }
        if (sbscState == PillConstants.BAR_STATE_SHADE || nsslBar == PillConstants.BAR_STATE_SHADE) {
            return PillConstants.BAR_STATE_SHADE
        }
        return sbscState ?: nsslBar ?: containerVm?.let { refl.getContainerStatusBarState(it) } ?: state.barState
    }

    private fun dispatchCollapseToNumber(
        containerVm: Any,
        reason: String = ""
    ): SystemUiReflectionCache.CollapseResult =
        PerfWatch.measure("dispatchCollapseToNumber") {
            val now = SystemClock.uptimeMillis()
            state.lastCollapseDispatchAtMs = now
            state.hasAttemptedCollapseInCurrentLockCycle = true
            lastCollapseAttemptWasInShade = (state.barState == PillConstants.BAR_STATE_SHADE)
            val prev = isDispatchingCollapseToNumber
            isDispatchingCollapseToNumber = true
            try {
                refl.triggerContainerCollapseToNumber(containerVm).also { res ->
                    res.numAlpha?.let { state.containerNumAlpha = it }
                }
            } finally {
                isDispatchingCollapseToNumber = prev
            }
        }

    private fun hasRecentNsslUserTouch(nowMs: Long): Boolean {
        val lastTouch = lastNsslUserTouchMs
        return lastTouch > 0L && (nowMs - lastTouch) in 0L..PillConstants.NSSL_USER_TOUCH_COLLAPSE_WINDOW_MS
    }

    private fun isUserInitiatedCollapseAllowed(containerVm: Any, nowMs: Long): Boolean {
        if (isDispatchingContainerState || morphController.isActive ||
            state.barState != PillConstants.BAR_STATE_KEYGUARD ||
            state.goingToFullShade ||
            state.isControlCenterVisible ||
            state.isBouncerShowing ||
            state.isInDozeOrAod ||
            !state.isDeviceInteractive ||
            state.isGoingToSleep
        ) {
            return false
        }
        val outsideCcAndRelockGrace = nowMs >= ccDismissGraceUntilMs && nowMs >= relockGraceUntilMs
        if (hasRecentNsslUserTouch(nowMs) && outsideCcAndRelockGrace) {
            return true
        }
        if (nowMs < state.userExpandingStackUntilMs) {
            return false
        }
        if (refl.getContainerIsBeingDraggedOrAnimating(containerVm)) {
            return true
        }
        return outsideCcAndRelockGrace &&
            nowMs >= bouncerDismissGraceUntilMs &&
            nowMs >= wakeForcedAwakeUntilMs
    }

    private fun hasAnyHiddenNormalRow(stackView: ViewGroup?): Boolean {
        if (stackView == null) return false
        val childCount = stackView.childCount
        for (i in 0 until childCount) {
            val child = stackView.getChildAt(i) ?: continue
            if (refl.isExpandableRow(child) && refl.isRowNumStateAlphaHidden(child)) {
                return true
            }
        }
        return false
    }

    private fun resolveEffectiveNotificationCount(numView: View?): Int {
        val extractedCount = state.appNotifGroups.sumOf { it.count }
        val promoted = promotedNonFocusCount
        val containerNormalCount = resolveContainerViewModel()?.let { refl.getContainerNormalNotifCount(it) }
            ?.let { (it - promoted).coerceAtLeast(0) }
        val viewCount = ((numView?.let { refl.getNumCount(it, 0) } ?: 0) - promoted).coerceAtLeast(0)
        val viewVis = numView?.let { refl.isNumCountViewVisible(it, false) }
            ?: state.isNotificationCountViewVisible
        return when {
            extractedCount > 0 -> maxOf(extractedCount, containerNormalCount ?: 0, if (viewVis) viewCount else 0)
            containerNormalCount != null && containerNormalCount > 0 -> maxOf(containerNormalCount, if (viewVis) viewCount else 0)
            viewVis && viewCount > 0 -> viewCount
            else -> 0
        }
    }

    private fun hasAnyPillContentForCollapse(containerVm: Any?): Boolean {
        if (state.hasActiveMedia ||
            state.focusItems.isNotEmpty() ||
            state.appNotifGroups.isNotEmpty() ||
            state.notificationCount > 0
        ) {
            return true
        }
        if (containerVm != null) {
            val normalCount = refl.getContainerNormalNotifCount(containerVm) ?: 0
            val focusCount = refl.getContainerFocusNotifCount(containerVm) ?: 0
            if (normalCount > 0 && state.notificationCount <= 0) {
                state.notificationCount = normalCount
            }
            return normalCount > 0 || focusCount > 0
        }
        return false
    }

    private fun releaseCollapsedNumStateIfNeeded(
        reason: String,
        allowClickShowList: Boolean,
        resetOwnScrollIfNeeded: Boolean
    ) {
        if (isDispatchingContainerState) return
        val runRelease = {
            PerfWatch.measure("releaseCollapsedNumStateIfNeeded") {
                HyperLogger.safeRun("releaseCollapsedNumStateIfNeeded:$reason") {
                if (isDispatchingContainerState) return@safeRun
                state.syntheticLowPriorityCollapseActive = false
                state.syntheticSwipeCollapseActive = false
                val now = SystemClock.uptimeMillis()
                val containerVm = resolveContainerViewModel()
                val stackView = getStackView()
                val beforeStack = containerVm?.let { refl.getContainerStackStateName(it) } ?: state.containerStackStateName
                val beforeInNum = containerVm?.let { refl.getContainerIsInNumState(it) }
                val beforeAlpha = containerVm?.let { refl.getContainerNumStateAlpha(it) }
                val hadSuppressedCards = isMiMediaSuppressed ||
                    suppressedMediaViews.isNotEmpty() ||
                    hasSuppressedFocusRows ||
                    suppressedFocusRows.isNotEmpty() ||
                    hasSuppressedNormalRows ||
                    suppressedNormalRows.isNotEmpty() ||
                    morphController.isActive
                if (beforeStack == "STACK" &&
                    beforeInNum == false &&
                    beforeAlpha != null &&
                    beforeAlpha >= 0.99f &&
                    !hadSuppressedCards &&
                    !hasAnyHiddenNormalRow(stackView)
                ) {
                    isBlockingNsslTouchSession = false
                    isBlockingNativeNumStateTouch = false
                    return@safeRun
                }

                restoreAllMiMediaViews(miMediaContainerRef?.get())
                restoreAllFocusRows()
                restoreAllNormalRows()
                isBlockingNsslTouchSession = false
                isBlockingNativeNumStateTouch = false
                stackView?.let { refl.setNsslTouchDiscardedByNumState(it, false) }

                var exitedNum = false
                var resetStackState = false
                var resetScroll = false
                var clickedToList = false
                var restoredRows = 0

                isReleasingContainerToStack = true
                try {
                    if (containerVm != null) {
                        exitedNum = refl.triggerContainerExitNumState(containerVm, animate = false)
                        if (!allowClickShowList) {
                            if (beforeStack == "NUMBER") {
                                resetStackState = refl.setContainerStackStateToStack(containerVm)
                                refl.getContainerStackStateName(containerVm)?.let {
                                    state.containerStackStateName = it
                                } ?: run {
                                    if (resetStackState) state.containerStackStateName = "STACK"
                                }
                            }
                            val wasCollapsed = beforeStack == "NUMBER" ||
                                beforeInNum == true ||
                                (beforeAlpha != null && beforeAlpha < 0.99f)
                            if (resetOwnScrollIfNeeded && stackView != null && wasCollapsed &&
                                refl.getNsslOwnScrollY(stackView) > 0
                            ) {
                                resetScroll = refl.setNsslOwnScrollY(stackView, 0)
                            }
                        } else {
                            state.expandClampWindowUntilMs = now + PillConstants.EXPAND_CLAMP_WINDOW_MS
                            isReleasingContainerToStack = false
                            clickedToList = refl.triggerContainerExpandToStack(containerVm)
                            isReleasingContainerToStack = true
                            state.userExpandingStackUntilMs = now + PillConstants.EXPANDING_STACK_LATCH_MS
                            mainHandler.removeCallbacks(expandLatchExpiryRunnable)
                            mainHandler.postDelayed(
                                expandLatchExpiryRunnable,
                                PillConstants.EXPANDING_STACK_LATCH_MS + 30L
                            )
                        }
                    }
                    if (allowClickShowList && !clickedToList) {
                        clickNativeNumberFallback()
                    }
                    if (allowClickShowList && containerVm != null && beforeStack == "NUMBER" &&
                        refl.getContainerStackStateName(containerVm) == "NUMBER"
                    ) {
                        resetStackState = refl.setContainerStackStateToStack(containerVm)
                    }
                    if (stackView != null) {
                        val childCount = stackView.childCount
                        for (i in 0 until childCount) {
                            val child = stackView.getChildAt(i) ?: continue
                            if (!refl.isExpandableRow(child)) continue
                            if (refl.restoreRowNumStateAlphaIfHidden(child)) {
                                restoredRows++
                            }
                            if (!suppressedFocusRows.contains(child)) {
                                val clip = child.clipBounds
                                if (clip != null && clip.isEmpty) {
                                    child.clipBounds = null
                                }
                            }
                        }
                    }
                } finally {
                    isReleasingContainerToStack = false
                }

                if (containerVm != null) {
                    refl.getContainerStackStateName(containerVm)?.let {
                        state.containerStackStateName = it
                    }
                }
                val afterStack = state.containerStackStateName ?: "null"
                val didMeaningfulRelease = beforeStack == "NUMBER" ||
                    beforeInNum == true ||
                    (beforeAlpha != null && beforeAlpha < 0.99f) ||
                    resetStackState ||
                    resetScroll ||
                    clickedToList ||
                    restoredRows > 0 ||
                    hadSuppressedCards
                if (didMeaningfulRelease) {
                    HyperLogger.d {
                        "Released NUMBER state ($reason): before=$beforeStack after=$afterStack " +
                            "inNum=$beforeInNum alpha=$beforeAlpha exit=$exitedNum setStack=$resetStackState " +
                            "resetScroll=$resetScroll clickList=$clickedToList restoredRows=$restoredRows " +
                            "prefCol=${state.preferredLockscreenCollapsed}"
                    }
                } else {
                    HyperLogger.d {
                        "Released NUMBER state no-op ($reason): before=$beforeStack after=$afterStack " +
                            "inNum=$beforeInNum alpha=$beforeAlpha exit=$exitedNum prefCol=${state.preferredLockscreenCollapsed}"
                    }
                }
                if (state.barState == PillConstants.BAR_STATE_SHADE &&
                    !isMiMediaSuppressed &&
                    !hasSuppressedFocusRows &&
                    !hasSuppressedNormalRows
                ) {
                    unlockedShadeReleasedClean = true
                }
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runRelease()
        } else {
            mainHandler.post { runRelease() }
        }
    }

    private fun isAwakeInteractiveForShadeRelease(): Boolean {
        return state.isDeviceInteractive &&
            !state.isGoingToSleep &&
            !state.isInFullAod &&
            (powerManager?.isInteractive != false)
    }

    /**
     * How much of the lockscreen is still on screen. HyperOS freezes its own panel alpha during an
     * unlock animation and fades the root instead, so both have to be read live.
     */
    private fun readLiveLockscreenAlpha(): Float {
        if (windowRootRef?.get()?.isShown != true) return 0f
        val root = keyguardRootRef?.get() ?: return 0f
        if (!root.isShown) return 0f
        val panelAlpha = panelControllerRef?.get()?.let { refl.getPanelScaleAndAlphaSecond(it) } ?: 1f
        return minOf(panelAlpha, root.alpha * root.transitionAlpha).coerceIn(0f, 1f)
    }

    private fun beginUnlockReleaseHold(reason: String, fromBarState: Int, inPill: Boolean, resetScroll: Boolean): Boolean {
        if (state.coreHooksFailed || state.goingToFullShade || Looper.myLooper() != Looper.getMainLooper()) return false
        val gate = state.unlockReleaseGate
        if (gate.isHeld) return true
        val alpha = readLiveLockscreenAlpha()
        if (!gate.begin(
                nowMs = SystemClock.uptimeMillis(),
                leavingKeyguard = fromBarState == PillConstants.BAR_STATE_KEYGUARD,
                inPill = inPill,
                lockscreenAlpha = alpha
            )
        ) {
            return false
        }
        unlockHoldReason = reason
        unlockHoldResetsScroll = resetScroll
        unlockedShadeReleasedClean = false
        mainHandler.removeCallbacks(unlockReleaseTick)
        mainHandler.postDelayed(unlockReleaseTick, UNLOCK_HOLD_POLL_MS)
        HyperLogger.d { "Unlock from pill ($reason): stack stays hidden, lockscreen alpha=$alpha" }
        return true
    }

    private fun onUnlockReleaseTick() {
        val gate = state.unlockReleaseGate
        if (!gate.isHeld) return
        val liveBarState = resolveLiveBarState(resolveContainerViewModel())
        if (liveBarState != PillConstants.BAR_STATE_SHADE) {
            cancelUnlockReleaseHold("tick:barState=$liveBarState")
            scheduleRender()
            return
        }
        val now = SystemClock.uptimeMillis()
        val exitRunning = panelControllerRef?.get()?.let { refl.isKeyguardExitRunning(it) }
        if (gate.shouldRelease(now, readLiveLockscreenAlpha(), exitRunning)) {
            finishUnlockReleaseHold()
            return
        }
        // HyperOS leaves NUMBER on its own during the unlock and can bring rows back.
        refreshContainerAndPowerState()
        ensureCardsSuppressedBeforeClockStretch(now)
        mainHandler.postDelayed(unlockReleaseTick, UNLOCK_HOLD_POLL_MS)
    }

    private fun finishUnlockReleaseHold() {
        cancelUnlockReleaseHold("lockscreenGone")
        releaseCollapsedNumStateIfNeeded(
            reason = unlockHoldReason,
            allowClickShowList = false,
            resetOwnScrollIfNeeded = unlockHoldResetsScroll
        )
        restoreAllMiMediaViews(miMediaContainerRef?.get())
        restoreAllFocusRows(ignoreMorphGuard = true)
        restoreAllNormalRows(ignoreMorphGuard = true)
        restoreAllLiveNsslChildren()
        scheduleRender()
    }

    /** Drops the hold without touching any row; whoever cancels decides what the rows do next. */
    private fun cancelUnlockReleaseHold(reason: String) {
        mainHandler.removeCallbacks(unlockReleaseTick)
        if (!state.unlockReleaseGate.isHeld) return
        state.unlockReleaseGate.clear()
        HyperLogger.d { "Unlock hold ended ($reason)" }
    }

    private fun ensureUnlockedShadeReleased(reason: String, allowScrollResetOnStuck: Boolean = false) {
        if (!isAwakeInteractiveForShadeRelease()) return
        if (state.unlockReleaseGate.isHeld) {
            val stillLeaving = state.unlockReleaseGate.isHeldAt(SystemClock.uptimeMillis())
            if (stillLeaving && state.barState != PillConstants.BAR_STATE_SHADE_LOCKED && !state.goingToFullShade) return
            cancelUnlockReleaseHold(reason)
        }
        if (morphController.isActive) {
            abortMorphTransition(restoreCardTransforms = true, reason = "shadeRelease:$reason")
        }
        state.syntheticLowPriorityCollapseActive = false
        state.syntheticSwipeCollapseActive = false
        isBlockingNsslTouchSession = false
        isBlockingNativeNumStateTouch = false
        val containerVm = resolveContainerViewModel()
        val stackState = containerVm?.let { refl.getContainerStackStateName(it) } ?: state.containerStackStateName
        if (stackState != null) {
            state.containerStackStateName = stackState
        }
        val inNum = containerVm?.let { refl.getContainerIsInNumState(it) }
        val numAlpha = containerVm?.let { refl.getContainerNumStateAlpha(it) }
        val stackStuckInNum = stackState == "NUMBER" ||
            inNum == true ||
            (numAlpha != null && numAlpha < 0.99f)
        val anyRowHidden = hasAnyHiddenNormalRow(getStackView())
        val hasHiddenCards = isMiMediaSuppressed ||
            suppressedMediaViews.isNotEmpty() ||
            hasSuppressedFocusRows ||
            suppressedFocusRows.isNotEmpty() ||
            hasSuppressedNormalRows ||
            suppressedNormalRows.isNotEmpty()
        if (stackStuckInNum ||
            anyRowHidden ||
            hasHiddenCards ||
            (state.isNotificationCountViewVisible && (stackState == null || inNum == null))
        ) {
            unlockedShadeReleasedClean = false
            releaseCollapsedNumStateIfNeeded(
                reason = reason,
                allowClickShowList = false,
                resetOwnScrollIfNeeded = allowScrollResetOnStuck && stackStuckInNum
            )
        } else if (state.barState == PillConstants.BAR_STATE_SHADE) {
            if (hasSuppressedNormalRows || suppressedNormalRows.isNotEmpty()) {
                restoreAllNormalRows()
            }
            unlockedShadeReleasedClean = true
        }
    }

    private fun handleEnterUnlockedShade(reason: String, fromBarState: Int, resetOwnScrollIfNeeded: Boolean) {
        dismissImmersiveImmediately()
        // Read before the flags below are reset: this is what the user was looking at.
        val wasInPill = state.preferredLockscreenCollapsed && (
            state.isContainerInNumberState ||
                state.syntheticLowPriorityCollapseActive ||
                state.syntheticSwipeCollapseActive ||
                isMiMediaSuppressed ||
                hasSuppressedFocusRows ||
                hasSuppressedNormalRows
            )
        wakeForcedAwakeUntilMs = 0L
        bouncerDismissGraceUntilMs = 0L
        ccDismissGraceUntilMs = 0L
        relockGraceUntilMs = 0L
        lastNsslUserTouchMs = 0L
        isNsslTouchActive = false
        activeScrollDirectionUp = false
        nsslTouchInSeekBar = false
        state.wakeDisplayGraceUntilMs = 0L
        state.collapseRestoreExhausted = false
        state.stuckExpandedSinceMs = 0L
        state.hasAttemptedCollapseInCurrentLockCycle = false
        state.suddenNumberToStackAtMs = 0L
        state.hasRetriedSuddenBounceInCycle = false
        state.syntheticLowPriorityCollapseActive = false
        state.syntheticSwipeCollapseActive = false
        state.prefCollapsedChangedAtMs = 0L
        state.lastCollapseDispatchAtMs = 0L
        mainHandler.removeCallbacks(delayedOrphanSafetyNetCheck)
        mainHandler.removeCallbacks(delayedBouncerRender1)
        mainHandler.removeCallbacks(delayedBouncerRender2)
        mainHandler.removeCallbacks(delayedWakeVerify1)
        mainHandler.removeCallbacks(delayedWakeVerify2)
        if (isFocusScanPending) {
            hasDeferredHomeFocusScan = true
        }
        isFocusScanPending = false
        mainHandler.removeCallbacks(deferredScreenTransitionScanRunnable)
        mainHandler.removeCallbacks(delayedChronoRescan)
        mainHandler.removeCallbacks(delayedFocusScan1)
        mainHandler.removeCallbacks(delayedFocusScan2)
        mainHandler.removeCallbacks(delayedNotifEventRescan)
        lastSleepEventHandledAtMs = 0L
        lastWakeSyncAtMs = 0L
        lastWakeSignalClearedDoze = false
        hasDoneFocusScanForCurrentWake = false
        wakeVerifyScheduledForCurrentWake = false
        state.isGoingToSleep = false
        state.isBouncerShowing = false
        state.isInFullAod = false
        state.isDisplayOff = false
        state.isDeviceInteractive = powerManager?.isInteractive ?: true
        state.dozeAmount = 0f
        state.sleepStartedAtMs = 0L
        state.postWakeCollapseHoldUntilMs = 0L
        state.wakeRestoreWindowUntilMs = 0L
        state.postCcReturnHoldUntilMs = 0L
        state.userExpandingStackUntilMs = 0L
        mainHandler.removeCallbacks(delayedWakeDisplayGraceExpiry)
        mainHandler.removeCallbacks(delayedAodHandoffCheck)
        if (beginUnlockReleaseHold(reason, fromBarState, wasInPill, resetOwnScrollIfNeeded)) {
            abortMorphTransition(restoreCardTransforms = false, reason = "enterUnlockedShade:$reason")
            pillViewRef?.get()?.hideImmediately()
            syncLockscreenCardsSuppression(SystemClock.uptimeMillis(), forceMediaScan = false)
            scheduleRender()
            return
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            abortMorphTransition(restoreCardTransforms = true, reason = "enterUnlockedShade:$reason")
            pillViewRef?.get()?.hideImmediately()
        } else {
            mainHandler.post {
                abortMorphTransition(restoreCardTransforms = true, reason = "enterUnlockedShade:$reason")
            }
        }
        // Layer 2 protection: release NUMBER state cleanly while keeping preferredLockscreenCollapsed untouched!
        releaseCollapsedNumStateIfNeeded(
            reason = reason,
            allowClickShowList = false,
            resetOwnScrollIfNeeded = resetOwnScrollIfNeeded
        )
        if (hasSuppressedNormalRows || suppressedNormalRows.isNotEmpty()) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                restoreAllNormalRows()
            } else {
                mainHandler.post { restoreAllNormalRows() }
            }
        }
        scheduleRender()
    }

    private fun handleEnterLockscreenOrSleep(reason: String, isSleepEvent: Boolean) {
        if (isSleepEvent) collapseImmersiveForSleep()
        cancelUnlockReleaseHold(reason)
        val now = SystemClock.uptimeMillis()
        if (isSleepEvent &&
            state.isGoingToSleep &&
            (now - lastSleepEventHandledAtMs) < PillConstants.WAKE_SYNC_COALESCE_WINDOW_MS
        ) {
            return
        }
        relockGraceUntilMs = maxOf(relockGraceUntilMs, now + 500L)
        lastNsslUserTouchMs = 0L
        isNsslTouchActive = false
        activeScrollDirectionUp = false
        nsslTouchInSeekBar = false
        state.collapseRestoreExhausted = false
        state.stuckExpandedSinceMs = 0L
        state.suddenNumberToStackAtMs = 0L
        state.hasRetriedSuddenBounceInCycle = false
        mainHandler.removeCallbacks(delayedOrphanSafetyNetCheck)
        state.onEnteringLockscreenOrSleep(now, isSleepEvent = isSleepEvent)
        if (isSleepEvent) {
            lastSleepEventHandledAtMs = now
            lastWakeSyncAtMs = 0L
            lastWakeSignalClearedDoze = false
            hasDoneFocusScanForCurrentWake = false
            wakeVerifyScheduledForCurrentWake = false
            wakeForcedAwakeUntilMs = 0L
            state.wakeDisplayGraceUntilMs = 0L
            mainHandler.removeCallbacks(delayedBouncerRender1)
            mainHandler.removeCallbacks(delayedBouncerRender2)
            mainHandler.removeCallbacks(delayedWakeDisplayGraceExpiry)
            mainHandler.removeCallbacks(delayedWakeVerify1)
            mainHandler.removeCallbacks(delayedWakeVerify2)
            state.isDeviceInteractive = false
            state.sleepStartedAtMs = now
            val suspendNow = { pillViewRef?.get()?.setTransitionPerformanceSuspended(true) }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                suspendNow()
            } else {
                mainHandler.post { suspendNow() }
            }
            mainHandler.removeCallbacks(delayedAodHandoffCheck)
            mainHandler.postDelayed(delayedAodHandoffCheck, PillConstants.FULL_AOD_HANDOFF_GRACE_MS + 20L)
        }
        wakeCollapseAttemptsForWake = 0
        if (isSleepEvent && morphController.isActive) {
            val abortNow = {
                abortMorphTransition(
                    restoreCardTransforms = !state.preferredLockscreenCollapsed,
                    reason = "sleep:$reason"
                )
                val sleepNow = SystemClock.uptimeMillis()
                syncLockscreenCardsSuppression(sleepNow, forceMediaScan = state.hasActiveMedia)
                syncClockStretchState(sleepNow)
                scheduleRender()
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                abortNow()
            } else {
                mainHandler.post { abortNow() }
            }
        }
        if (isSleepEvent) syncPillAodVisualMode(now)

        if (state.preferredLockscreenCollapsed) {
            // Never run heavy NSSL view-tree extraction synchronously during sleep / SCREEN_OFF
            val isBarStateLockTransition = !isSleepEvent && state.barState == PillConstants.BAR_STATE_KEYGUARD
            val containerVm = resolveContainerViewModel()
            val beforeStack = containerVm?.let { refl.getContainerStackStateName(it) } ?: state.containerStackStateName
            if (beforeStack != null) {
                state.containerStackStateName = beforeStack
            }
            val allowAttempt = (now - lastWakeCollapseAttemptMs) >= 80L ||
                (isBarStateLockTransition && lastCollapseAttemptWasInShade)
            if (beforeStack == "NUMBER") {
                state.syntheticLowPriorityCollapseActive = false
                state.syntheticSwipeCollapseActive = false
                HyperLogger.d { "Persistent pill lock collapse ($reason, prefCol=true): skipped (already NUMBER)" }
            } else if (containerVm != null &&
                hasAnyPillContentForCollapse(containerVm) &&
                allowAttempt
            ) {
                lastWakeCollapseAttemptMs = now
                val res = dispatchCollapseToNumber(containerVm, reason)
                val afterStack = res.afterState ?: state.containerStackStateName
                state.containerStackStateName = afterStack
                HyperLogger.d {
                    "Persistent pill lock collapse ($reason, prefCol=true): before=${res.beforeState} " +
                        "after=$afterStack inNum=${res.inNum} alpha=${res.numAlpha} " +
                        "triggered=${res.triggered} already=${res.alreadyCollapsed}"
                }
                if (afterStack == "NUMBER") {
                    state.syntheticLowPriorityCollapseActive = false
                    state.syntheticSwipeCollapseActive = false
                } else {
                    if (state.alertingAppCardCount == 0 && afterStack == "STACK") {
                        state.syntheticLowPriorityCollapseActive = true
                        mainHandler.removeCallbacks(delayedWakeCollapseCheck)
                    } else if (state.syntheticSwipeCollapseActive) {
                        mainHandler.removeCallbacks(delayedWakeCollapseCheck)
                    } else if (!(state.isInFullAod && state.isContainerNumAlphaHidden)) {
                        mainHandler.removeCallbacks(delayedWakeCollapseCheck)
                        mainHandler.postDelayed(delayedWakeCollapseCheck, 180L)
                    }
                }
            }
            if (!isSleepEvent) {
                mainHandler.removeCallbacks(delayedNotifEventRescan)
                mainHandler.postDelayed(delayedNotifEventRescan, 120L)
            }
            val suppressAndSync = Runnable {
                val syncNow = SystemClock.uptimeMillis()
                syncLockscreenCardsSuppression(syncNow, forceMediaScan = state.hasActiveMedia)
                syncClockStretchState(syncNow)
                syncClockDepthState(syncNow)
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                suppressAndSync.run()
            } else {
                mainHandler.post(suppressAndSync)
            }
        } else {
            // Stack mode: keep notifications, Media, Focus rows intact across sleep / AOD / re-lock
            if (!isSleepEvent && state.barState == PillConstants.BAR_STATE_KEYGUARD) {
                val containerVm = resolveContainerViewModel()
                if (containerVm != null && (
                        state.isContainerInNumberState ||
                            refl.getContainerIsInNumState(containerVm) == true ||
                            (refl.getContainerNumStateAlpha(containerVm)?.let { it < 0.99f } == true)
                        )
                ) {
                    releaseCollapsedNumStateIfNeeded(
                        reason = "relockKeepStack:$reason",
                        allowClickShowList = false,
                        resetOwnScrollIfNeeded = false
                    )
                }
            }
            syncLockscreenCardsSuppression(now, forceMediaScan = false)
            syncClockStretchState(now)
            syncClockDepthState(now)
        }
        val inSleepTransition = isSleepEvent ||
            state.isGoingToSleep ||
            !state.isDeviceInteractive ||
            state.isDisplayOff ||
            (powerManager?.isInteractive == false)
        if (inSleepTransition) {
            deferFocusScanAfterScreenTransition(PillConstants.SCREEN_TRANSITION_SCAN_DEFER_MS)
            scheduleRender()
        } else {
            scheduleFocusScanAndRender()
        }
    }

    private fun refreshLiveAlphaState() {
        val numView = numStateViewRef?.get()
        if (numView != null) {
            state.panelTransitionAlpha = numView.transitionAlpha
            state.rawExternalAlpha = refl.getNumExternalAlpha(numView, state.rawExternalAlpha)
            state.isNumStateViewVisible = numView.visibility == View.VISIBLE
            state.isNotificationCountViewVisible = refl.isNumCountViewVisible(
                numView,
                state.isNotificationCountViewVisible
            )
            state.notificationCount = resolveEffectiveNotificationCount(numView)
        }
        viewModelRef?.get()?.let { vm ->
            refl.getVmIsNumStateVisible(vm)?.let { state.isVmNumStateVisible = it }
            refl.getVmIsCustomButtonShowing(vm)?.let { state.isCustomButtonShowing = it }
        }
        nsslControllerRef?.get()?.let { controller ->
            val prevBar = lastObservedBarState
            val nextBar = refl.getNsslBarState(controller, state.barState)
            lastObservedBarState = nextBar
            state.barState = nextBar
            state.goingToFullShade = refl.getNsslGoingToFullShade(controller)
            if (prevBar == PillConstants.BAR_STATE_SHADE && nextBar == PillConstants.BAR_STATE_KEYGUARD) {
                handleEnterLockscreenOrSleep("refreshLiveAlphaState 0->1", isSleepEvent = false)
            }
        }
        state.keyguardRootAlpha = keyguardRootRef?.get()?.let { root ->
            (root.alpha * root.transitionAlpha).coerceIn(0f, 1f)
        } ?: 1.0f
    }

    private fun syncNotificationStateFromView(view: View) {
        val viewVis = refl.isNumCountViewVisible(view, false)
        state.isNotificationCountViewVisible = viewVis
        state.notificationCount = resolveEffectiveNotificationCount(view)
        state.isZenModeEnabled = refl.isNumZenEnabled(view, false)
        state.isColorLight = refl.isNumColorLight(view, true)
        state.rawExternalAlpha = refl.getNumExternalAlpha(view, 1.0f)
        state.rawNumStateAlpha = refl.getNumStateAlpha(view, 1.0f)
        state.panelTransitionAlpha = view.transitionAlpha
        state.notificationLabelText = refl.getNumCountLabelText(view)
        state.clearStaleUserSelection(morphController.isActive)
    }

    private fun readInitialViewModelState() {
        val vm = viewModelRef?.get() ?: return
        refl.getVmIsNumStateVisible(vm)?.let { state.isVmNumStateVisible = it }
        refl.getVmIsCustomButtonShowing(vm)?.let { state.isCustomButtonShowing = it }
        refl.getVmPanelTransitionAlpha(vm)?.let { state.panelTransitionAlpha = it }
        numStateViewRef?.get()?.let { numView ->
            state.isNumStateViewVisible = numView.visibility == View.VISIBLE
            syncNotificationStateFromView(numView)
        }
    }

    private fun syncControllerState(controller: Any) {
        val prevBar = lastObservedBarState
        val nextBar = refl.getNsslBarState(controller, state.barState)
        lastObservedBarState = nextBar
        state.barState = nextBar
        state.goingToFullShade = refl.getNsslGoingToFullShade(controller)
        syncDozeAmount(controller)
        syncMagazineAndBarState(controller)
        if (nextBar == PillConstants.BAR_STATE_SHADE) {
            if (prevBar != PillConstants.BAR_STATE_SHADE) {
                handleEnterUnlockedShade(
                    "syncControllerState $prevBar->0",
                    fromBarState = prevBar,
                    resetOwnScrollIfNeeded = true
                )
            } else {
                ensureUnlockedShadeReleased("syncControllerState(0)")
            }
        } else if (prevBar == PillConstants.BAR_STATE_SHADE && nextBar == PillConstants.BAR_STATE_KEYGUARD) {
            handleEnterLockscreenOrSleep("syncControllerState 0->1", isSleepEvent = false)
        }
    }

    private fun syncDozeAmount(controller: Any) {
        state.dozeAmount = refl.getNsslDozeAmount(controller, state.dozeAmount)
    }

    private fun syncMagazineAndBarState(controller: Any) {
        state.barState = refl.getNsslBarState(controller, state.barState)
        state.magazineAlpha = refl.getNsslMagazineAlpha(controller, state.magazineAlpha)
    }

    private fun scheduleRender() {
        if (isRenderPending) return
        isRenderPending = true
        val host = pillViewRef?.get()
        if (morphController.isActive && host?.isAttachedToWindow == true) {
            host.postOnAnimation(coalescedRenderRunnable)
        } else {
            mainHandler.post(coalescedRenderRunnable)
        }
    }

    private fun deferFocusScanAfterScreenTransition(
        delayMs: Long = PillConstants.SCREEN_TRANSITION_SCAN_DEFER_MS
    ) {
        val now = SystemClock.uptimeMillis()
        screenTransitionScanDeferUntilMs = maxOf(screenTransitionScanDeferUntilMs, now + delayMs)
        isFocusScanPending = false
        mainHandler.removeCallbacks(deferredScreenTransitionScanRunnable)
        mainHandler.postDelayed(deferredScreenTransitionScanRunnable, delayMs)
    }

    private fun shouldSkipHomeFocusScan(): Boolean =
        state.barState == PillConstants.BAR_STATE_SHADE &&
            pillViewRef?.get()?.visibility != View.VISIBLE

    private fun scheduleFocusScanAndRender(): Unit = PerfWatch.measure("scheduleFocusScanAndRender") {
        if (shouldSkipHomeFocusScan()) {
            hasDeferredHomeFocusScan = true
            isFocusScanPending = false
            if (!unlockedShadeReleasedClean || isMiMediaSuppressed || hasSuppressedFocusRows || hasSuppressedNormalRows) {
                scheduleRender()
            }
            return@measure
        }
        val now = SystemClock.uptimeMillis()
        if (now < screenTransitionScanDeferUntilMs) {
            val remain = (screenTransitionScanDeferUntilMs - now).coerceAtLeast(16L)
            mainHandler.removeCallbacks(deferredScreenTransitionScanRunnable)
            mainHandler.postDelayed(deferredScreenTransitionScanRunnable, remain)
            scheduleRender()
            return@measure
        }
        isFocusScanPending = true
        scheduleRender()
    }

    private fun handleWakeSignal(
        reason: String,
        clearDoze: Boolean,
        schedulePostWakeChecks: Boolean
    ) {
        val now = SystemClock.uptimeMillis()
        val wasAsleepOrAod = state.isGoingToSleep || state.isInFullAod || !state.isDeviceInteractive
        if (wasAsleepOrAod) {
            hasDoneFocusScanForCurrentWake = false
            wakeVerifyScheduledForCurrentWake = false
            wakeCollapseAttemptsForWake = 0
            state.collapseRestoreExhausted = false
            state.stuckExpandedSinceMs = 0L
            state.suddenNumberToStackAtMs = 0L
            state.hasRetriedSuddenBounceInCycle = false
            mainHandler.removeCallbacks(delayedOrphanSafetyNetCheck)
        } else if (reason == "onStartedWakingUp") {
            wakeCollapseAttemptsForWake = 0
            state.collapseRestoreExhausted = false
            state.stuckExpandedSinceMs = 0L
            state.suddenNumberToStackAtMs = 0L
            state.hasRetriedSuddenBounceInCycle = false
            mainHandler.removeCallbacks(delayedOrphanSafetyNetCheck)
        }
        lastSleepEventHandledAtMs = 0L
        state.isInFullAod = false
        state.isDeviceInteractive = true
        state.isGoingToSleep = false
        state.sleepStartedAtMs = 0L
        state.isDisplayOff = false
        mainHandler.removeCallbacks(delayedAodHandoffCheck)
        wakeForcedAwakeUntilMs = now + PillConstants.WAKE_FORCE_AWAKE_WINDOW_MS

        if (reason == "onStartedWakingUp" || wasAsleepOrAod) {
            val resumeNow = { pillViewRef?.get()?.setTransitionPerformanceSuspended(false) }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                resumeNow()
            } else {
                mainHandler.post { resumeNow() }
            }
        }

        if (clearDoze || state.dozeAmount < PillConstants.DOZE_HIDDEN_THRESHOLD) {
            state.dozeAmount = 0f
        }
        if (wasAsleepOrAod) syncPillAodVisualMode(now)

        val withinCoalesceWindow = lastWakeSyncAtMs > 0L &&
            (now - lastWakeSyncAtMs) < PillConstants.WAKE_SYNC_COALESCE_WINDOW_MS
        if (withinCoalesceWindow && (!clearDoze || lastWakeSignalClearedDoze)) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                pillViewRef?.get()?.syncLiveAlpha(pillCallbacks.computeFastLiveAlpha())
            }
            scheduleRender()
            return
        }
        lastWakeSyncAtMs = now
        lastWakeSignalClearedDoze = clearDoze

        if (reason == "onStartedWakingUp" &&
            state.barState == PillConstants.BAR_STATE_KEYGUARD &&
            state.preferredLockscreenCollapsed
        ) {
            state.wakeDisplayGraceUntilMs = maxOf(
                state.wakeDisplayGraceUntilMs,
                now + PillConstants.WAKE_DISPLAY_GRACE_MS
            )
            mainHandler.removeCallbacks(delayedWakeDisplayGraceExpiry)
            mainHandler.postDelayed(
                delayedWakeDisplayGraceExpiry,
                PillConstants.WAKE_DISPLAY_GRACE_MS + 20L
            )
        }
        nsslControllerRef?.get()?.let { controller ->
            if (!clearDoze) {
                syncDozeAmount(controller)
            }
            state.barState = refl.getNsslBarState(controller, state.barState)
            state.goingToFullShade = refl.getNsslGoingToFullShade(controller)
        }
        if (clearDoze) {
            state.dozeAmount = 0f
        }
        if (state.preferredLockscreenCollapsed && state.barState != PillConstants.BAR_STATE_SHADE) {
            state.postWakeCollapseHoldUntilMs = maxOf(
                state.postWakeCollapseHoldUntilMs,
                now + PillConstants.POST_WAKE_COLLAPSE_HOLD_MS
            )
            state.wakeRestoreWindowUntilMs = maxOf(
                state.wakeRestoreWindowUntilMs,
                now + PillConstants.WAKE_RESTORE_WINDOW_MS
            )
        }
        refreshLiveAlphaState()
        if (reason == "onStartedWakingUp" &&
            state.barState == PillConstants.BAR_STATE_KEYGUARD &&
            state.preferredLockscreenCollapsed &&
            state.wakeDisplayGraceUntilMs < now + PillConstants.WAKE_DISPLAY_GRACE_MS
        ) {
            state.wakeDisplayGraceUntilMs = now + PillConstants.WAKE_DISPLAY_GRACE_MS
            mainHandler.removeCallbacks(delayedWakeDisplayGraceExpiry)
            mainHandler.postDelayed(
                delayedWakeDisplayGraceExpiry,
                PillConstants.WAKE_DISPLAY_GRACE_MS + 20L
            )
        }
        refreshContainerAndPowerState()
        enforceCollapsedNumberStateIfNeeded(now, reason)
        if (reason == "onStartedWakingUp" &&
            Looper.myLooper() == Looper.getMainLooper() &&
            state.shouldShowPill(now) &&
            pillViewRef?.get()?.let { it.visibility != View.VISIBLE } == true
        ) {
            renderNow()
        }
        logWakeSync(reason)
        if (!hasDoneFocusScanForCurrentWake && state.barState == PillConstants.BAR_STATE_KEYGUARD) {
            hasDoneFocusScanForCurrentWake = true
            deferFocusScanAfterScreenTransition(PillConstants.SCREEN_TRANSITION_SCAN_DEFER_MS)
        }
        scheduleRender()

        if (schedulePostWakeChecks &&
            (!wakeVerifyScheduledForCurrentWake || reason == "onStartedWakingUp") &&
            state.barState == PillConstants.BAR_STATE_KEYGUARD
        ) {
            wakeVerifyScheduledForCurrentWake = true
            mainHandler.removeCallbacks(delayedWakeVerify1)
            mainHandler.removeCallbacks(delayedWakeVerify2)
            mainHandler.postDelayed(delayedWakeVerify1, PillConstants.WAKE_VERIFY_DELAY_1_MS)
            mainHandler.postDelayed(delayedWakeVerify2, PillConstants.WAKE_VERIFY_DELAY_2_MS)
        }
    }

    private fun performPostWakeVerification(tag: String) {
        HyperLogger.safeRun("wakeVerify:$tag") {
            if (powerManager?.isInteractive == false ||
                state.isGoingToSleep ||
                state.barState != PillConstants.BAR_STATE_KEYGUARD
            ) {
                return@safeRun
            }
            val prevBar = state.barState
            val prevStack = state.containerStackStateName
            val prevCc = state.isControlCenterVisible
            val prevBouncer = state.isBouncerShowing
            val prevPrefCol = state.preferredLockscreenCollapsed
            val prevInAod = state.isInAodVisualMode
            val prevLiveAlpha = state.liveAlpha

            state.isInFullAod = false
            state.isDeviceInteractive = true
            state.isDisplayOff = false
            state.sleepStartedAtMs = 0L
            refreshLiveAlphaState()
            refreshContainerAndPowerState()
            refreshControlCenterState()

            if (morphController.isActive && (
                    state.barState == PillConstants.BAR_STATE_SHADE ||
                        state.isControlCenterVisible ||
                        state.isBouncerShowing ||
                        state.goingToFullShade ||
                        state.isInAodVisualMode ||
                        !state.isDeviceInteractive
                    )
            ) {
                abortMorphTransition(
                    restoreCardTransforms = state.barState == PillConstants.BAR_STATE_SHADE ||
                        !state.preferredLockscreenCollapsed,
                    reason = "renderNowGuard"
                )
            }

            if (state.barState != PillConstants.BAR_STATE_KEYGUARD) return@safeRun

            val kgRoot = keyguardRootRef?.get()
            val pillBefore = pillViewRef?.get()
            val needsAttach = kgRoot != null && (pillBefore == null || !pillBefore.isAttachedToWindow)
            if (needsAttach) {
                ensurePillAttached(kgRoot!!, kgRoot.context)
            }

            val now = SystemClock.uptimeMillis()
            val shouldShow = state.shouldShowPill(now)
            val pillNow = pillViewRef?.get()
            val visMatches = if (shouldShow) {
                pillNow != null && pillNow.visibility == View.VISIBLE &&
                    pillNow.alpha >= 0.95f && pillNow.activeSlotAlpha >= 0.95f
            } else {
                pillNow == null || pillNow.visibility != View.VISIBLE
            }
            val stateChanged = prevBar != state.barState ||
                prevStack != state.containerStackStateName ||
                prevCc != state.isControlCenterVisible ||
                prevBouncer != state.isBouncerShowing ||
                prevPrefCol != state.preferredLockscreenCollapsed ||
                prevInAod != state.isInAodVisualMode ||
                abs(prevLiveAlpha - state.liveAlpha) > 0.05f
            val stuckExpanded = state.preferredLockscreenCollapsed &&
                state.isNotificationStackExpanded &&
                !state.isSyntheticPillCollapse(now)

            if (!needsAttach && !stateChanged && visMatches && !stuckExpanded) {
                logWakeSync("verify $tag (noop)")
                return@safeRun
            }

            renderNow()

            val shouldShowAfter = state.shouldShowPill(SystemClock.uptimeMillis())
            val pill = pillViewRef?.get()
            if (shouldShowAfter && pill != null &&
                !(pill.visibility == View.VISIBLE && pill.activeSlotAlpha >= 0.95f && pill.isWakeBrighteningInProgress) &&
                (pill.visibility != View.VISIBLE || pill.alpha < 0.95f || pill.activeSlotAlpha < 0.95f)
            ) {
                pill.forceEnsureVisibleAfterWake(state.liveAlpha)
                syncPositionAndClamp()
            }
            logWakeSync("verify $tag")
        }
    }

    private fun logWakeSync(reason: String) {
        if (!HyperLogger.VERBOSE_DIAGNOSTIC_LOG) return
        val pill = pillViewRef?.get()
        val pillVis = when (pill?.visibility) {
            View.VISIBLE -> "VISIBLE"
            View.INVISIBLE -> "INVISIBLE"
            View.GONE -> "GONE"
            else -> "null"
        }
        val msg = String.format(
            Locale.US,
            "wake sync (%s): doze=%.2f hide=%.2f fullAod=%s disp=%d prefCol=%s liveAlpha=%.2f(ext=%.2f,panel=%.2f,kg=%.2f) shouldShow=%s pillVis=%s pillAlpha=%.2f slotAlpha=%.2f",
            reason,
            state.dozeAmount,
            state.hideAmount,
            state.isInFullAod,
            state.displayState,
            state.preferredLockscreenCollapsed,
            state.liveAlpha,
            state.rawExternalAlpha,
            state.panelTransitionAlpha,
            state.keyguardRootAlpha,
            state.shouldShowPill(),
            pillVis,
            pill?.alpha ?: -1f,
            pill?.activeSlotAlpha ?: -1f
        )
        HyperLogger.i(msg)
    }

    private fun triggerOrphanRowsSafetyNetIfNeeded(nowMs: Long, reason: String) {
        if (morphController.isActive) return
        if (state.coreHooksFailed ||
            !state.preferredLockscreenCollapsed ||
            !state.hasAnyNormalNotifications ||
            state.barState != PillConstants.BAR_STATE_KEYGUARD ||
            state.goingToFullShade ||
            !state.isDeviceInteractive ||
            state.isGoingToSleep ||
            state.isInDozeOrAod ||
            state.isControlCenterVisible ||
            state.isBouncerShowing ||
            nowMs < state.userExpandingStackUntilMs ||
            !state.isNotificationStackExpanded ||
            state.collapseRestoreExhausted
        ) {
            return
        }
        if (state.isSyntheticPillCollapse(nowMs) && areAllNonFocusNormalRowsSuppressed()) {
            state.stuckExpandedSinceMs = 0L
            mainHandler.removeCallbacks(delayedOrphanSafetyNetCheck)
            return
        }
        if (state.stuckExpandedSinceMs == 0L) {
            state.stuckExpandedSinceMs = nowMs
        }
        val gateBaseMs = maxOf(
            state.stuckExpandedSinceMs,
            state.prefCollapsedChangedAtMs,
            state.lastCollapseDispatchAtMs
        )
        val elapsedMs = nowMs - gateBaseMs
        if (elapsedMs < PillConstants.ORPHAN_STUCK_THRESHOLD_MS) {
            val remainingMs = (PillConstants.ORPHAN_STUCK_THRESHOLD_MS - elapsedMs).coerceAtLeast(20L)
            mainHandler.removeCallbacks(delayedOrphanSafetyNetCheck)
            mainHandler.postDelayed(delayedOrphanSafetyNetCheck, remainingMs + 20L)
            return
        }
        state.collapseRestoreExhausted = true
        state.suddenNumberToStackAtMs = 0L
        state.postWakeCollapseHoldUntilMs = 0L
        state.wakeRestoreWindowUntilMs = 0L
        state.postCcReturnHoldUntilMs = 0L
        mainHandler.removeCallbacks(delayedOrphanSafetyNetCheck)
        HyperLogger.w(
            "Orphan rows safety net ($reason, stuckMs=$elapsedMs): stackState=${state.containerStackStateName ?: "null"} " +
                "stuck expanded while awake with prefCol=true; releasing card suppression & clock depth"
        )
    }

    private fun enforceCollapsedNumberStateIfNeeded(nowMs: Long, reason: String) {
        if (morphController.isActive) return
        val inRestoreWindow = nowMs < state.wakeRestoreWindowUntilMs || nowMs < state.postCcReturnHoldUntilMs
        val inWakeDisplayGrace = state.isDeviceInteractive && nowMs < state.wakeDisplayGraceUntilMs
        if (!inRestoreWindow ||
            !state.hasAnyNormalNotifications ||
            (!inWakeDisplayGrace && (state.isDisplayOff || state.displayState == Display.STATE_OFF)) ||
            state.barState != PillConstants.BAR_STATE_KEYGUARD ||
            state.goingToFullShade ||
            state.isControlCenterVisible ||
            state.isBouncerShowing ||
            !state.preferredLockscreenCollapsed ||
            !state.isNotificationStackExpanded ||
            nowMs < state.userExpandingStackUntilMs ||
            (nowMs - lastWakeCollapseAttemptMs) < 120L
        ) {
            return
        }
        if (state.isInFullAod) {
            val containerVmAod = resolveContainerViewModel()
            val liveNumAlpha = containerVmAod?.let { refl.getContainerNumStateAlpha(it) }
                ?.also { state.containerNumAlpha = it }
                ?: state.containerNumAlpha
            if (!liveNumAlpha.isNaN() && liveNumAlpha <= PillConstants.DOZE_HIDDEN_THRESHOLD) {
                mainHandler.removeCallbacks(delayedWakeCollapseCheck)
                return
            }
        }
        if (state.isSyntheticPillCollapse(nowMs) && wakeCollapseAttemptsForWake >= 1) {
            mainHandler.removeCallbacks(delayedWakeCollapseCheck)
            if (!areAllNonFocusNormalRowsSuppressed()) {
                syncLockscreenCardsSuppression(nowMs, forceMediaScan = state.hasActiveMedia)
            }
            return
        }
        val inWakeWindow = nowMs < state.wakeRestoreWindowUntilMs
        if (inWakeWindow && wakeCollapseAttemptsForWake >= 3) {
            triggerOrphanRowsSafetyNetIfNeeded(nowMs, "retriesExhausted:$reason")
            return
        }
        val containerVm = resolveContainerViewModel() ?: return
        if (!hasAnyPillContentForCollapse(containerVm)) return
        lastWakeCollapseAttemptMs = nowMs
        if (inWakeWindow) wakeCollapseAttemptsForWake++
        val res = dispatchCollapseToNumber(containerVm, reason)
        refreshContainerAndPowerState()
        val afterStack = state.containerStackStateName ?: res.afterState
        HyperLogger.d {
            "Collapsed NUMBER restore ($reason, wakeAttempt=$wakeCollapseAttemptsForWake, prefCol=true): " +
                "before=${res.beforeState} after=$afterStack inNum=${res.inNum} alpha=${res.numAlpha} " +
                "triggered=${res.triggered} already=${res.alreadyCollapsed}"
        }
        if (afterStack == "NUMBER") {
            state.collapseRestoreExhausted = false
            state.syntheticLowPriorityCollapseActive = false
            state.syntheticSwipeCollapseActive = false
            mainHandler.removeCallbacks(delayedWakeCollapseCheck)
        } else if (state.alertingAppCardCount == 0) {
            state.syntheticLowPriorityCollapseActive = true
            mainHandler.removeCallbacks(delayedWakeCollapseCheck)
            syncLockscreenCardsSuppression(nowMs, forceMediaScan = state.hasActiveMedia)
            HyperLogger.d { "Synthetic Pill Collapse active ($reason): alertingAppCardCount=0, stackState=$afterStack" }
        } else if (state.syntheticSwipeCollapseActive) {
            state.stuckExpandedSinceMs = 0L
            mainHandler.removeCallbacks(delayedWakeCollapseCheck)
            syncLockscreenCardsSuppression(nowMs, forceMediaScan = state.hasActiveMedia)
            HyperLogger.d {
                "Synthetic Swipe Pill Collapse held ($reason): alertCards=${state.alertingAppCardCount}, stackState=$afterStack"
            }
        } else if (state.isInFullAod && state.isContainerNumAlphaHidden) {
            mainHandler.removeCallbacks(delayedWakeCollapseCheck)
        } else if (inWakeWindow && wakeCollapseAttemptsForWake >= 3) {
            mainHandler.removeCallbacks(delayedWakeCollapseCheck)
            triggerOrphanRowsSafetyNetIfNeeded(nowMs, "afterAttempt3:$reason")
        } else {
            mainHandler.removeCallbacks(delayedWakeCollapseCheck)
            mainHandler.postDelayed(delayedWakeCollapseCheck, 180L)
        }
    }

    private fun renderNow(): Unit = PerfWatch.measure("renderNow") {
        HyperLogger.safeRun("renderNow") {
            val now = SystemClock.uptimeMillis()
            val numView = numStateViewRef?.get()
            if (numView != null) {
                applyNativeViewSuppression(numView)
            }
            refreshLiveAlphaState()
            refreshContainerAndPowerState()
            if (hasDeferredHomeFocusScan &&
                !shouldSkipHomeFocusScan() &&
                now >= screenTransitionScanDeferUntilMs
            ) {
                hasDeferredHomeFocusScan = false
                scheduleFocusScanAndRender()
            }
            if (state.barState == PillConstants.BAR_STATE_KEYGUARD &&
                state.preferredLockscreenCollapsed &&
                state.appNotifGroups.isEmpty() &&
                !pendingMissingNotifRescan &&
                now >= screenTransitionScanDeferUntilMs
            ) {
                val rawContainerNormal = resolveContainerViewModel()?.let { refl.getContainerNormalNotifCount(it) } ?: 0
                val containerNormal = (rawContainerNormal - promotedNonFocusCount).coerceAtLeast(0)
                if (containerNormal > 0 || state.notificationCount > 0) {
                    pendingMissingNotifRescan = true
                    scheduleFocusScanAndRender()
                }
            }
            if (!state.hasAnyNormalNotifications) {
                state.collapseRestoreExhausted = false
                state.stuckExpandedSinceMs = 0L
                state.hasAttemptedCollapseInCurrentLockCycle = false
                state.suddenNumberToStackAtMs = 0L
                state.hasRetriedSuddenBounceInCycle = false
                mainHandler.removeCallbacks(delayedOrphanSafetyNetCheck)
            }
            refreshControlCenterState()

            if (morphController.isActive && (
                    state.barState == PillConstants.BAR_STATE_SHADE ||
                        state.isControlCenterVisible ||
                        state.isBouncerShowing ||
                        state.goingToFullShade ||
                        state.isInAodVisualMode ||
                        !state.isDeviceInteractive
                    )
            ) {
                abortMorphTransition(
                    restoreCardTransforms = state.barState == PillConstants.BAR_STATE_SHADE ||
                        !state.preferredLockscreenCollapsed,
                    reason = "renderNowGuard"
                )
            }

            if (isAwakeInteractiveForShadeRelease() && (
                    state.barState == PillConstants.BAR_STATE_SHADE ||
                        ((state.barState == PillConstants.BAR_STATE_SHADE_LOCKED || state.goingToFullShade) &&
                            !state.isControlCenterVisible)
                    )
            ) {
                if (state.barState != PillConstants.BAR_STATE_SHADE ||
                    !unlockedShadeReleasedClean ||
                    state.syntheticSwipeCollapseActive ||
                    state.syntheticLowPriorityCollapseActive ||
                    isMiMediaSuppressed ||
                    hasSuppressedFocusRows ||
                    hasSuppressedNormalRows
                ) {
                    ensureUnlockedShadeReleased("renderNow")
                }
            }

            if (wasCcVisibleLastRender && !state.isControlCenterVisible) {
                ccDismissGraceUntilMs = maxOf(ccDismissGraceUntilMs, now + 450L)
                if (state.preferredLockscreenCollapsed) {
                    state.postCcReturnHoldUntilMs = now + PillConstants.POST_CC_RETURN_HOLD_MS
                } else if (state.barState == PillConstants.BAR_STATE_KEYGUARD &&
                    !state.goingToFullShade &&
                    !state.isBouncerShowing &&
                    !state.isInDozeOrAod &&
                    state.isDeviceInteractive &&
                    state.hasAnyLockscreenContent
                ) {
                    val containerVm = resolveContainerViewModel()
                    val liveStack = containerVm?.let { refl.getContainerStackStateName(it) } ?: state.containerStackStateName
                    val inNum = containerVm?.let { refl.getContainerIsInNumState(it) }
                    val numAlpha = containerVm?.let { refl.getContainerNumStateAlpha(it) }
                    if (liveStack == "NUMBER" || inNum == true || (numAlpha != null && numAlpha < 0.99f)) {
                        releaseCollapsedNumStateIfNeeded(
                            reason = "ccClosedKeepStack",
                            allowClickShowList = false,
                            resetOwnScrollIfNeeded = false
                        )
                        refreshContainerAndPowerState()
                    }
                }
            }
            wasCcVisibleLastRender = state.isControlCenterVisible

            val prevHold = state.postWakeCollapseHoldUntilMs
            val wasInDozeBefore = state.wasInDozeOrAod
            state.updateDozeAndWakeTracking(now)
            if (state.isInDozeOrAod && !wasInDozeBefore) {
                wakeCollapseAttemptsForWake = 0
                state.collapseRestoreExhausted = false
            }
            if (!state.isNotificationStackExpanded) {
                state.collapseRestoreExhausted = false
            }
            if (state.postWakeCollapseHoldUntilMs > prevHold) {
                mainHandler.removeCallbacks(postWakeExpiryRunnable)
                mainHandler.postDelayed(
                    postWakeExpiryRunnable,
                    PillConstants.POST_WAKE_COLLAPSE_HOLD_MS + 50L
                )
            }

            enforceCollapsedNumberStateIfNeeded(now, "renderNow")
            if (state.isSyntheticPillCollapse(now) && !areAllNonFocusNormalRowsSuppressed()) {
                syncLockscreenCardsSuppression(now, forceMediaScan = state.hasActiveMedia)
            }
            val stuckAwakeExpanded = !morphController.isActive &&
                !state.coreHooksFailed &&
                state.preferredLockscreenCollapsed &&
                state.hasAnyNormalNotifications &&
                state.isNotificationStackExpanded &&
                !(state.isSyntheticPillCollapse(now) && areAllNonFocusNormalRowsSuppressed()) &&
                state.barState == PillConstants.BAR_STATE_KEYGUARD &&
                !state.goingToFullShade &&
                state.isDeviceInteractive &&
                !state.isGoingToSleep &&
                !state.isInDozeOrAod &&
                !state.isControlCenterVisible &&
                !state.isBouncerShowing &&
                now >= state.userExpandingStackUntilMs
            if (!stuckAwakeExpanded) {
                state.stuckExpandedSinceMs = 0L
                state.suddenNumberToStackAtMs = 0L
                mainHandler.removeCallbacks(delayedOrphanSafetyNetCheck)
            } else {
                if (state.stuckExpandedSinceMs == 0L) {
                    state.stuckExpandedSinceMs = now
                }
                val outsideRestoreWindows = now >= state.wakeRestoreWindowUntilMs &&
                    now >= state.postCcReturnHoldUntilMs
                if (!state.hasAttemptedCollapseInCurrentLockCycle &&
                    outsideRestoreWindows &&
                    state.suddenNumberToStackAtMs == 0L
                ) {
                    val containerVm = resolveContainerViewModel()
                    if ((now - lastWakeCollapseAttemptMs) >= 120L &&
                        containerVm != null &&
                        hasAnyPillContentForCollapse(containerVm)
                    ) {
                        lastWakeCollapseAttemptMs = now
                        val res = dispatchCollapseToNumber(containerVm, "firstCycle")
                        refreshContainerAndPowerState()
                        val afterStack = state.containerStackStateName ?: res.afterState
                        HyperLogger.d {
                            "Proactive lock collapse (firstCycle, prefCol=true): before=${res.beforeState} " +
                                "after=$afterStack inNum=${res.inNum} alpha=${res.numAlpha} " +
                                "triggered=${res.triggered} already=${res.alreadyCollapsed}"
                        }
                        if (afterStack == "NUMBER" || !state.isNotificationStackExpanded) {
                            state.stuckExpandedSinceMs = 0L
                            state.suddenNumberToStackAtMs = 0L
                            state.collapseRestoreExhausted = false
                            state.syntheticLowPriorityCollapseActive = false
                            mainHandler.removeCallbacks(delayedOrphanSafetyNetCheck)
                        } else if (state.alertingAppCardCount == 0) {
                            state.syntheticLowPriorityCollapseActive = true
                            state.stuckExpandedSinceMs = 0L
                            mainHandler.removeCallbacks(delayedOrphanSafetyNetCheck)
                            syncLockscreenCardsSuppression(now, forceMediaScan = state.hasActiveMedia)
                            HyperLogger.d { "Synthetic Pill Collapse active (firstCycle): alertingAppCardCount=0, stackState=$afterStack" }
                        } else {
                            state.stuckExpandedSinceMs = now
                            mainHandler.removeCallbacks(delayedOrphanSafetyNetCheck)
                            mainHandler.postDelayed(
                                delayedOrphanSafetyNetCheck,
                                PillConstants.ORPHAN_STUCK_THRESHOLD_MS + 20L
                            )
                        }
                    } else {
                        mainHandler.removeCallbacks(delayedOrphanSafetyNetCheck)
                        mainHandler.postDelayed(delayedOrphanSafetyNetCheck, 140L)
                    }
                } else if (outsideRestoreWindows &&
                    !state.collapseRestoreExhausted &&
                    !state.hasRetriedSuddenBounceInCycle &&
                    state.containerStackStateName == "STACK" &&
                    state.suddenNumberToStackAtMs > 0L
                ) {
                    val bounceElapsedMs = now - state.suddenNumberToStackAtMs
                    if (bounceElapsedMs < PillConstants.ORPHAN_SPRING_RETRY_MIN_DELAY_MS) {
                        val waitMs = (PillConstants.ORPHAN_SPRING_RETRY_MIN_DELAY_MS - bounceElapsedMs)
                            .coerceAtLeast(16L)
                        mainHandler.removeCallbacks(delayedOrphanSafetyNetCheck)
                        mainHandler.postDelayed(delayedOrphanSafetyNetCheck, waitMs + 10L)
                    } else if (bounceElapsedMs <= PillConstants.ORPHAN_SPRING_RETRY_MAX_WINDOW_MS) {
                        val containerVm = resolveContainerViewModel()
                        if ((now - lastWakeCollapseAttemptMs) < 120L) {
                            val cooldownWaitMs = (120L - (now - lastWakeCollapseAttemptMs)).coerceAtLeast(16L)
                            mainHandler.removeCallbacks(delayedOrphanSafetyNetCheck)
                            mainHandler.postDelayed(delayedOrphanSafetyNetCheck, cooldownWaitMs + 10L)
                        } else if (containerVm != null && hasAnyPillContentForCollapse(containerVm)) {
                            state.hasRetriedSuddenBounceInCycle = true
                            lastWakeCollapseAttemptMs = now
                            val res = dispatchCollapseToNumber(containerVm, "bounceRetry")
                            refreshContainerAndPowerState()
                            val afterStack = state.containerStackStateName ?: res.afterState
                            HyperLogger.d {
                                "Bounce re-collapse retry (NUMBER->STACK, bounceMs=$bounceElapsedMs, prefCol=true): " +
                                    "before=${res.beforeState} after=$afterStack inNum=${res.inNum} alpha=${res.numAlpha} " +
                                    "triggered=${res.triggered} already=${res.alreadyCollapsed}"
                            }
                            if (afterStack == "NUMBER" || !state.isNotificationStackExpanded) {
                                state.stuckExpandedSinceMs = 0L
                                state.suddenNumberToStackAtMs = 0L
                                state.collapseRestoreExhausted = false
                                mainHandler.removeCallbacks(delayedOrphanSafetyNetCheck)
                            } else {
                                state.suddenNumberToStackAtMs = 0L
                                mainHandler.removeCallbacks(delayedOrphanSafetyNetCheck)
                                mainHandler.postDelayed(
                                    delayedOrphanSafetyNetCheck,
                                    PillConstants.ORPHAN_STUCK_THRESHOLD_MS + 20L
                                )
                            }
                        } else {
                            triggerOrphanRowsSafetyNetIfNeeded(now, "renderNow")
                        }
                    } else {
                        state.suddenNumberToStackAtMs = 0L
                        triggerOrphanRowsSafetyNetIfNeeded(now, "renderNow")
                    }
                } else if (wakeCollapseAttemptsForWake >= 3 || outsideRestoreWindows) {
                    triggerOrphanRowsSafetyNetIfNeeded(now, "renderNow")
                }
            }

            val shouldShow = state.shouldShowPill(now)
            immersiveRef?.get()?.takeIf { it.active }?.let {
                if (!shouldShow) dismissImmersiveImmediately()
                else if (!immersiveAllowed(it.fallingAsleep)) retireImmersive()
            }
            val hideImmediately = !shouldShow && state.shouldHideImmediately(now)

            val pill = pillViewRef?.get()
            val triggerPromoteSheen = pendingAutoPromoteSheen
            pendingAutoPromoteSheen = false
            val morphOwnsPill = morphController.isActive
            if (pill != null) {
                if (morphOwnsPill && !hideImmediately) {
                    lastRenderInputs = null
                } else if (!shouldShow && pill.visibility == View.GONE && !pill.isCurrentlyShowing) {
                    lastRenderInputs = null
                } else {
                    state.clearStaleUserSelection(morphController.isActive)
                    val cards = state.buildCarouselCards()
                    // Keep the return slot on media. A notification promoted during fullscreen
                    // retains its selection and is rendered normally once the handoff finishes.
                    val (selectedIdx, _) = state.resolveActiveCard(cards)
                    val activeIdx = if (immersiveRef?.get()?.active == true) {
                        cards.indexOfFirst { it is PillCard.Media }.takeIf { it >= 0 } ?: selectedIdx
                    } else selectedIdx
                    val carouselFromRight = state.lastCarouselFromRight
                    val isWallpaperLight = state.isColorLight
                    val liveAlpha = state.liveAlpha
                    val inAod = state.isInAodVisualMode
                    val suspendBlurAndFx = state.isInAnimatorSuspendWindow()
                    val prevInputs = lastRenderInputs
                    val sameInputs = prevInputs != null &&
                        prevInputs.shouldShow == shouldShow &&
                        prevInputs.activeIndex == activeIdx &&
                        prevInputs.carouselFromRight == carouselFromRight &&
                        prevInputs.isWallpaperLight == isWallpaperLight &&
                        prevInputs.inAod == inAod &&
                        prevInputs.hideImmediately == hideImmediately &&
                        prevInputs.suspendBlurAndFx == suspendBlurAndFx &&
                        abs(prevInputs.liveAlpha - liveAlpha) <= 0.004f &&
                        prevInputs.cards == cards
                    if (!sameInputs) {
                        lastRenderInputs = LastRenderInputs(
                            shouldShow = shouldShow,
                            cards = cards,
                            activeIndex = activeIdx,
                            carouselFromRight = carouselFromRight,
                            isWallpaperLight = isWallpaperLight,
                            liveAlpha = liveAlpha,
                            inAod = inAod,
                            hideImmediately = hideImmediately,
                            suspendBlurAndFx = suspendBlurAndFx
                        )
                        pill.render(
                            shouldShow = shouldShow,
                            cards = cards,
                            activeIndex = activeIdx,
                            carouselFromRight = carouselFromRight,
                            isWallpaperLight = isWallpaperLight,
                            liveAlpha = liveAlpha,
                            inAod = inAod,
                            animateAod = shouldAnimatePillAod(now),
                            hideImmediately = hideImmediately,
                            suspendBlurAndFx = suspendBlurAndFx
                        )
                    }
                    if (triggerPromoteSheen && shouldShow) {
                        pill.triggerAutoPromoteSheen()
                    }
                    if (pill.visibility == View.VISIBLE && !morphController.isActive) {
                        syncPositionAndClamp()
                    }
                }
            }

            val needMediaScan = state.hasActiveMedia &&
                (miMediaContainerRef?.get()?.isAttachedToWindow != true)
            if (!morphController.isActive) syncLockscreenCardsSuppression(now, forceMediaScan = needMediaScan)

            syncClockStretchState(now)
            syncClockDepthState(now)
            syncCustomizeButton()
            logStateTransitionIfChanged(shouldShow, now)
        }
    }

    private fun logStateTransitionIfChanged(shouldShow: Boolean, nowMs: Long) {
        if (!HyperLogger.VERBOSE_DIAGNOSTIC_LOG) return
        val liveAlphaVisible = state.barState != PillConstants.BAR_STATE_SHADE &&
            state.liveAlpha > PillConstants.ALPHA_VISIBLE_THRESHOLD
        val ccVisible = state.isControlCenterVisible
        val suppressCards = state.shouldSuppressLockscreenCards(nowMs)
        val suppressFocus = hasSuppressedFocusRows
        val suppressNormal = hasSuppressedNormalRows
        val focusCount = state.focusItems.size
        val prefCol = state.preferredLockscreenCollapsed
        val inAod = state.isInAodVisualMode
        val clockStretch = isClockCurrentlyStretched
        val clockDepth = isClockDepthRecessed
        val barState = state.barState

        if (lastLoggedShouldShow == shouldShow &&
            lastLoggedLiveAlphaVisible == liveAlphaVisible &&
            lastLoggedCcVisible == ccVisible &&
            lastLoggedSuppressMedia == suppressCards &&
            lastLoggedSuppressFocus == suppressFocus &&
            lastLoggedSuppressNormal == suppressNormal &&
            lastLoggedFocusCount == focusCount &&
            lastLoggedPrefCollapsed == prefCol &&
            lastLoggedInAod == inAod &&
            lastLoggedClockStretch == clockStretch &&
            lastLoggedClockDepth == clockDepth &&
            lastLoggedBarState == barState
        ) {
            return
        }

        lastLoggedShouldShow = shouldShow
        lastLoggedLiveAlphaVisible = liveAlphaVisible
        lastLoggedCcVisible = ccVisible
        lastLoggedSuppressMedia = suppressCards
        lastLoggedSuppressFocus = suppressFocus
        lastLoggedSuppressNormal = suppressNormal
        lastLoggedFocusCount = focusCount
        lastLoggedPrefCollapsed = prefCol
        lastLoggedInAod = inAod
        lastLoggedClockStretch = clockStretch
        lastLoggedClockDepth = clockDepth
        lastLoggedBarState = barState

        val aodRoot = aodRootViewRef?.get()
        val windowParent = windowRootRef?.get()
        val aodIdx = if (aodRoot != null && windowParent != null && aodRoot.parent === windowParent) {
            windowParent.indexOfChild(aodRoot)
        } else {
            -1
        }
        val aodVis = aodRoot?.visibility ?: -1
        val aodAlpha = aodRoot?.alpha ?: -1f
        val blackBgVis = aodBlackBgViewRef?.get()?.visibility ?: -1

        val msg = String.format(
            Locale.US,
            "state change: show=%s clockStretch=%s clockDepth=%s barState=%d bouncer=%s notifCount=%d focusCount=%d appCards=%d alertCards=%d synth=%s prefCol=%s numVisible=%s numViewVis=%s vmVis=%s stackState=%s cAlpha=%.2f hasMedia=%s ccVisible=%s(v=%s,dv=%s,da=%s,de=%.2f,db=%.2f) suppressCards=%s suppressFocus=%s suppressNorm=%s doze=%.2f hide=%.2f fullAod=%s inAod=%s interactive=%s disp=%d aodRoot(idx=%d,vis=%d,a=%.2f,blk=%d) fullShade=%s liveAlpha=%.2f(ext=%.2f,panel=%.2f,kg=%.2f) bounds=%.0f..%.0f",
            shouldShow,
            isClockCurrentlyStretched,
            isClockDepthRecessed,
            state.barState,
            state.isBouncerShowing,
            state.notificationCount,
            focusCount,
            state.appNotifGroups.size,
            state.alertingAppCardCount,
            state.isSyntheticPillCollapse(nowMs),
            prefCol,
            state.isNotificationCountViewVisible,
            state.isNumStateViewVisible,
            state.isVmNumStateVisible,
            state.containerStackStateName ?: "null",
            if (state.containerNumAlpha.isNaN()) -1f else state.containerNumAlpha,
            state.hasActiveMedia,
            ccVisible,
            state.isControlCenterViewVisible,
            state.ccDelegateVisible,
            state.ccDelegateAppear,
            state.ccDelegateExpansion,
            state.ccDelegateBlurRatio,
            suppressCards,
            hasSuppressedFocusRows,
            hasSuppressedNormalRows,
            state.dozeAmount,
            state.hideAmount,
            state.isInFullAod,
            inAod,
            state.isDeviceInteractive,
            state.displayState,
            aodIdx,
            aodVis,
            aodAlpha,
            blackBgVis,
            state.goingToFullShade,
            state.liveAlpha,
            state.rawExternalAlpha,
            state.panelTransitionAlpha,
            state.keyguardRootAlpha,
            state.lastPillScreenTop,
            state.lastPillScreenBottom
        )
        HyperLogger.i(msg)
    }

    // -------------------------------------------------------------------------
    // Touch Coordination & Spatial Morph Expansion
    // -------------------------------------------------------------------------
    private fun shouldBlockCollapsedKeyguardTouch(): Boolean {
        if (!state.isDeviceInteractive || state.isInFullAod) return false
        return state.shouldShowPill() || (
            state.barState == PillConstants.BAR_STATE_KEYGUARD &&
                !state.goingToFullShade &&
                !state.isControlCenterVisible &&
                !state.isInDozeOrAod &&
                (state.isContainerInNumberState || state.isSyntheticPillCollapse()) &&
                state.shouldSuppressLockscreenCards()
            )
    }

    private fun shouldBlockNativeNumStateTouch(event: MotionEvent): Boolean {
        return when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val block = shouldBlockCollapsedKeyguardTouch()
                isBlockingNativeNumStateTouch = block
                block
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val wasBlocked = isBlockingNativeNumStateTouch || shouldBlockCollapsedKeyguardTouch()
                isBlockingNativeNumStateTouch = false
                wasBlocked
            }
            else -> isBlockingNativeNumStateTouch || shouldBlockCollapsedKeyguardTouch()
        }
    }

    private fun cancelExpandFallback() {
        pendingExpandFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingExpandFallbackRunnable = null
        pendingExpandFallbackToken++
    }

    private fun handleExpandInteraction(
        card: PillCard,
        isTap: Boolean,
        initialVelocityY: Float = 0f
    ) {
        if (morphController.state == PillStackMorphController.MorphState.SETTLING_TO_STACK) return
        if (morphController.canReverseToStack && !state.isContainerInNumberState) {
            morphController.reverseToStack()
            return
        }
        collapseCardMemory.remember(state)
        pillViewRef?.get()?.setMorphCardFrozen(true)
        cancelExpandFallback()
        val fallbackToken = pendingExpandFallbackToken
        // User explicitly switched Pill -> Stack; persists across sleep / AOD / unlock-lock until user collapses again
        val wasSyntheticCollapse = state.syntheticSwipeCollapseActive || state.syntheticLowPriorityCollapseActive
        val hadSuppressedNormal = hasSuppressedNormalRows || suppressedNormalRows.isNotEmpty()
        val wasMidCollapseMorph = morphController.state == PillStackMorphController.MorphState.SETTLING_TO_PILL
        state.preferredLockscreenCollapsed = false
        state.syntheticLowPriorityCollapseActive = false
        state.syntheticSwipeCollapseActive = false
        state.collapseRestoreExhausted = false
        state.stuckExpandedSinceMs = 0L
        state.suddenNumberToStackAtMs = 0L
        state.hasRetriedSuddenBounceInCycle = false
        mainHandler.removeCallbacks(delayedOrphanSafetyNetCheck)
        state.wakeRestoreWindowUntilMs = 0L
        state.postWakeCollapseHoldUntilMs = 0L
        state.postCcReturnHoldUntilMs = 0L

        // Protect synchronous native callbacks during release. The morph listener owns
        // both clock channels from the first frame, including mid-air retargets.
        cancelPendingClockDispatch()
        morphClockStretchOverride = false
        if (!wasMidCollapseMorph) {
            if (!activeMorphClockScrubY.isFinite()) {
                activeMorphClockScrubY = clockInteractorRef?.get()?.let { computeStretchedClockNotifY(it) } ?: Float.NaN
            }
            // The preview may have been started before the native strategy ran.
            morphStackNotifY = Float.NaN
        }

        val canMorphCards = state.barState == PillConstants.BAR_STATE_KEYGUARD &&
            !state.isControlCenterVisible &&
            !state.goingToFullShade &&
            !state.isBouncerShowing &&
            !state.isInAodVisualMode

        val launchExpandMorphIfReady: (Long) -> Boolean = { now ->
            val pill = pillViewRef?.get()
            if (!canMorphCards || pill == null) {
                false
            } else {
                findOrGetMiMediaContainerView(forceScan = state.hasActiveMedia)?.let {
                    restoreMediaViewTree(it)
                }
                val shrunkMinY = resolveShrunkClockMinNotifY(clockInteractorRef?.get(), clockContainerRef?.get())
                val (morphCards, nsslTop, nsslView) = collectVisibleStackMorphCards(
                    shrunkMinY = shrunkMinY,
                    includeSuppressed = true
                )
                // A pull preview already owns the capsule. Finish that spring even
                // when the native rows have not been laid out yet.
                if (morphCards.isEmpty() && !morphController.isActive) {
                    false
                } else {
                    if (pill.visibility != View.VISIBLE) {
                        preparePillForCollapseMorph(pill)
                    }
                    cancelPendingClockDispatch()
                    syncClockDepthState(now)
                    nsslView?.let { ensureNsslMorphLayoutListenerInstalled(it) }
                    morphController.startExpandFromPill(
                        host = pill,
                        cards = morphCards,
                        nsslScreenTop = nsslTop,
                        screenWidthPx = pill.context.resources.displayMetrics.widthPixels,
                        density = pill.context.resources.displayMetrics.density,
                        shrunkMinY = shrunkMinY,
                        initialVelocityY = initialVelocityY,
                        nsslView = nsslView
                    )
                    lastRenderInputs = null
                    true
                }
            }
        }

        if (state.hasCollapsedNotifications) {
            val now = SystemClock.uptimeMillis()
            // Release collapsed NUMBER state & suppression immediately, then mask Frame 0 via morphController
            releaseCollapsedNumStateIfNeeded(
                reason = "expandWithMorph",
                allowClickShowList = true,
                resetOwnScrollIfNeeded = false
            )
            val startedMorph = launchExpandMorphIfReady(now)
            if (!startedMorph) {
                resetMorphClockScrubState()
                pillViewRef?.get()?.setMorphCardFrozen(false)
                syncClockStretchState(now, immediate = true)
                scheduleRender()
            }

            if (card is PillCard.Media && state.hasActiveMedia) {
                val fallback = Runnable {
                    HyperLogger.safeRun("expandFallbackCheck.media") {
                        if (fallbackToken != pendingExpandFallbackToken || state.preferredLockscreenCollapsed) {
                            return@safeRun
                        }
                        if (!state.isNotificationStackExpanded &&
                            state.hasActiveMedia &&
                            !state.isControlCenterVisible &&
                            state.barState == PillConstants.BAR_STATE_KEYGUARD
                        ) {
                            expandNativeMediaCardOrOpenApp(isTap)
                        }
                    }
                }
                pendingExpandFallbackRunnable = fallback
                mainHandler.postDelayed(fallback, 240L)
            } else if (card is PillCard.FocusItem && isTap) {
                val fallback = Runnable {
                    HyperLogger.safeRun("expandFallbackCheck.focus") {
                        if (fallbackToken != pendingExpandFallbackToken || state.preferredLockscreenCollapsed) {
                            return@safeRun
                        }
                        if (!state.isNotificationStackExpanded &&
                            !state.isControlCenterVisible &&
                            state.barState == PillConstants.BAR_STATE_KEYGUARD
                        ) {
                            openFocusItemTarget(card)
                        }
                    }
                }
                pendingExpandFallbackRunnable = fallback
                mainHandler.postDelayed(fallback, 240L)
            }
        } else {
            // normalNotifCount == 0 (Media and/or Focus only): restore Media + Focus + in-place shrunk clock
            val mediaView = if (state.hasActiveMedia) findOrGetMiMediaContainerView(forceScan = true) else null
            val hasLockscreenCardsToRestore = mediaView != null ||
                state.hasActiveFocusItems ||
                wasSyntheticCollapse ||
                hadSuppressedNormal ||
                wasMidCollapseMorph ||
                isMiMediaSuppressed ||
                suppressedMediaViews.isNotEmpty() ||
                hasSuppressedFocusRows ||
                suppressedFocusRows.isNotEmpty() ||
                hasSuppressedNormalRows ||
                suppressedNormalRows.isNotEmpty()

            if (hasLockscreenCardsToRestore) {
                val now = SystemClock.uptimeMillis()
                state.expandClampWindowUntilMs = now + PillConstants.EXPAND_CLAMP_WINDOW_MS
                if (state.isContainerInNumberState) {
                    releaseCollapsedNumStateIfNeeded(
                        reason = "expandMediaOrFocusOnly",
                        allowClickShowList = false,
                        resetOwnScrollIfNeeded = false
                    )
                }
                restoreAllMiMediaViews(mediaView ?: miMediaContainerRef?.get())
                restoreAllFocusRows(ignoreMorphGuard = true)
                restoreAllNormalRows(ignoreMorphGuard = true)
                val startedMorph = launchExpandMorphIfReady(now)
                if (!startedMorph) {
                    resetMorphClockScrubState()
                    pillViewRef?.get()?.setMorphCardFrozen(false)
                    syncClockStretchState(now, immediate = true)
                    scheduleRender()
                }
            } else if (isTap) {
                resetMorphClockScrubState()
                pillViewRef?.get()?.setMorphCardFrozen(false)
                when (card) {
                    is PillCard.Media -> {
                        val opened = mediaTracker?.openSessionActivity() ?: false
                        if (!opened) {
                            HyperLogger.w("Media card tap had no sessionActivity to launch")
                        }
                        renderNow()
                    }
                    is PillCard.FocusItem -> openFocusItemTarget(card)
                    is PillCard.AppNotifGroup, is PillCard.CollapsedNotifications -> {
                        triggerNativeNotificationExpand()
                    }
                }
            } else {
                resetMorphClockScrubState()
                pillViewRef?.get()?.setMorphCardFrozen(false)
                renderNow()
            }
        }
    }

    private fun openFocusItemTarget(item: PillCard.FocusItem) {
        val matchingRow = trackedFocusRowRefs.firstNotNullOfOrNull { ref ->
            val row = ref.get() ?: return@firstNotNullOfOrNull null
            val sbn = refl.getSbnFromRow(row) ?: return@firstNotNullOfOrNull null
            if (sbn.key == item.key) row else null
        }
        if (matchingRow != null) {
            morphController.onCardViewRemoved(matchingRow)
            restoreSingleFocusRow(matchingRow)
            val clicked = HyperLogger.safeRun("focusRow.performClick") {
                matchingRow.performClick()
            } ?: false
            if (clicked) return
        }
        if (sendPendingIntentSafely(item.contentIntent)) {
            return
        }
        renderNow()
    }

    private fun expandNativeMediaCardOrOpenApp(allowOpenAppFallback: Boolean) {
        val mediaView = findOrGetMiMediaContainerView(forceScan = true)
        if (mediaView != null) {
            triggerGoingToListOnTouchHandler()
            renderNow()
        } else if (allowOpenAppFallback) {
            val opened = mediaTracker?.openSessionActivity() ?: false
            if (!opened) {
                HyperLogger.w("Media card tap had no sessionActivity to launch")
            }
        }
    }

    private fun sendPendingIntentSafely(intent: PendingIntent?): Boolean {
        if (intent == null) return false
        return HyperLogger.safeRun("sendPendingIntentSafely") {
            if (Build.VERSION.SDK_INT >= 34) {
                val bundle = runCatching {
                    ActivityOptions.makeBasic().apply {
                        pendingIntentBackgroundActivityStartMode =
                            ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                    }.toBundle()
                }.getOrNull()
                if (bundle != null) {
                    val sent = runCatching {
                        intent.send(null, 0, null, null, null, null, bundle)
                        true
                    }.getOrDefault(false)
                    if (sent) return@safeRun true
                }
            }
            intent.send()
            true
        } ?: false
    }

    private fun triggerNativeNotificationExpand() {
        // Do NOT set isReleasingContainerToStack=true here so notifStackStateToEvent.after
        // can synchronously convert SHOW_NUMBER -> SHOW_STACK during switchDefault.tryEmit(Unit).
        val container = resolveContainerViewModel()
        if (container != null) {
            if (refl.getContainerIsInNumState(container) == true ||
                refl.getContainerStackStateName(container) == "NUMBER"
            ) {
                refl.triggerContainerExitNumState(container, animate = false)
            }
            if (refl.triggerContainerExpandToStack(container)) return
        }
        clickNativeNumberFallback()
    }

    private fun clickNativeNumberFallback() {
        // The VM already tried both switchDefault and onClicked. Only the view
        // and touch handler remain, each of which must receive at most one click.
        val numView = numStateViewRef?.get()
        val clicked = if (numView != null && numView.isClickable && numView.hasOnClickListeners()) {
            HyperLogger.safeRun("numStateView.performClick") {
                numView.performClick()
            } ?: false
        } else {
            false
        }
        if (!clicked) triggerGoingToListOnTouchHandler()
    }

    private fun triggerGoingToListOnTouchHandler() {
        val handler = touchHandlerRef?.get() ?: return
        val anchor = computeForwardAnchor()
        val now = SystemClock.uptimeMillis()
        val downEv = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, anchor.first, anchor.second, 0)
        val upEv = MotionEvent.obtain(now, now + 16L, MotionEvent.ACTION_UP, anchor.first, anchor.second, 0)
        isForwardingTouch = true
        try {
            HyperLogger.safeRun("touchHandler.down") {
                refl.callTouchHandlerOnIntercept(handler, downEv)
            }
            if (!refl.isTouchHandlerDownInArea(handler)) {
                refl.forceTouchHandlerPendingClick(handler)
            }
            HyperLogger.safeRun("touchHandler.up") {
                refl.callTouchHandlerOnIntercept(handler, upEv)
            }
        } finally {
            isForwardingTouch = false
            downEv.recycle()
            upEv.recycle()
        }
    }

    private fun computeForwardAnchor(): Pair<Float, Float> {
        viewModelRef?.get()?.let { vm ->
            val rect = refl.getVmTouchableRegion(vm)
            if (rect != null && !rect.isEmpty) {
                return Pair(rect.exactCenterX(), rect.exactCenterY())
            }
        }
        val numView = numStateViewRef?.get()
        if (numView != null && numView.isAttachedToWindow && numView.width > 0 && numView.height > 0) {
            numView.getLocationOnScreen(numStateScreenLoc)
            tempTouchRect.set(
                numStateScreenLoc[0],
                numStateScreenLoc[1],
                numStateScreenLoc[0] + numView.width,
                numStateScreenLoc[1] + numView.height
            )
            return Pair(tempTouchRect.exactCenterX(), tempTouchRect.exactCenterY())
        }
        return Pair(600f, 2168f)
    }

    // -------------------------------------------------------------------------
    // Safe Hook Registration Helper (init-time only)
    // -------------------------------------------------------------------------
    private fun hookMethodSafe(
        clazz: Class<*>,
        methodName: String,
        parameterTypes: Array<Class<*>>,
        callback: XC_MethodHook
    ): Boolean {
        return HyperLogger.safeRun("hook ${clazz.simpleName}#$methodName") {
            val method = XposedHelpers.findMethodExact(clazz, methodName, *parameterTypes)
            if (installedHooks.add(method)) {
                XposedBridge.hookMethod(method, callback)
            }
            true
        } ?: false
    }

    private companion object {
        // Depth Layer clock spring parameters (alpha target comes from activeConfig.clockDepthAlpha)
        const val CLOCK_DEPTH_SPRING_STIFFNESS = 220f
        const val CLOCK_DEPTH_SPRING_DAMPING = 0.86f

        // Interactive Scrubbing & Container Morphing thresholds (ColorOS 17)
        const val STACK_SCRUB_COMMIT_DP = 50f
        const val STACK_SCRUB_COMMIT_VEL_PX_S = 1200f
        const val MAX_SCRUB_VELOCITY_PX_S = 6000f
        const val MORPH_SAFETY_WATCHDOG_MS = 850L
        const val UNLOCK_HOLD_POLL_MS = 16L
        const val CLOCK_EARLY_STRETCH_ENTER_PROGRESS = 0.65f
        const val CLOCK_EARLY_STRETCH_EXIT_PROGRESS = 0.72f
        const val CLOCK_SCRUB_MIN_DELTA_PX = 0.75f
    }
}
