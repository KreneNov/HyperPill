package io.github.hyperpill.hook

import android.app.Notification
import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.media.session.MediaController
import android.media.session.MediaSession
import android.provider.Settings
import android.service.notification.StatusBarNotification
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Chronometer
import android.widget.ImageView
import android.widget.TextView
import io.github.hyperpill.media.MediaCommand
import io.github.hyperpill.model.DeviceScreenMetrics
import io.github.hyperpill.model.PillConstants
import io.github.hyperpill.util.HyperLogger
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * Resolves and caches 100% of SystemUI Class, Field, Method, Constructor, and resource ID handles
 * once so hot/event paths never perform string-based reflection lookups.
 */
class SystemUiReflectionCache(private val classLoader: ClassLoader) {

    data class CollapseResult(
        val triggered: Boolean,
        val alreadyCollapsed: Boolean,
        val beforeState: String?,
        val afterState: String?,
        val inNum: Boolean?,
        val numAlpha: Float?,
        val usedSwitchDefault: Boolean,
        val usedStatusRefresh: Boolean
    )

    // -------------------------------------------------------------------------
    // Cached Classes
    // -------------------------------------------------------------------------
    val sectionClass: Class<*>? = findClassOrNull("com.android.keyguard.blueprint.NotificationNumStateSection")
    val constraintLayoutClass: Class<*>? = findClassOrNull("androidx.constraintlayout.widget.ConstraintLayout")
    val constraintSetClass: Class<*>? = findClassOrNull("androidx.constraintlayout.widget.ConstraintSet")
    val binderClass: Class<*>? = findClassOrNull("com.miui.systemui.notification.view.viewbinder.NotificationNumStateViewBinder")
    val numStateViewClass: Class<*>? = findClassOrNull("com.miui.systemui.notification.view.NotificationNumStateView")
    val customizeButtonClass: Class<*>? = findClassOrNull("com.android.keyguard.view.EffectivelyVisibleFlowLayout")
    val numStateVmClass: Class<*>? = findClassOrNull("com.miui.systemui.notification.view.viewmodel.NotificationNumStateViewModel")
    val touchHandlerClass: Class<*>? = findClassOrNull("com.miui.systemui.notification.view.NotificationNumStateAreaTouchHandler")
    val animatorClass: Class<*>? = findClassOrNull("com.miui.systemui.notification.view.animator.NotificationNumStateAreaAnimator")
    val panelControllerClass: Class<*>? = findClassOrNull("com.android.keyguard.panel.KeyguardPanelViewController")
    val containerVmClass: Class<*>? = findClassOrNull("com.miui.systemui.notification.view.viewmodel.NotificationContainerViewModel")
    val containerRefactorClass: Class<*>? = findClassOrNull("com.miui.systemui.notification.view.NotificationContainerRefactorImpl")
    val keyguardNotifStateClass: Class<*>? = findClassOrNull("com.miui.systemui.notification.data.KeyguardNotificationState")
    val stackStateChangeEventClass: Class<*>? = findClassOrNull("com.miui.systemui.notification.view.strategy.KeyguardStackStateChangeEvent")
    val stackStatusInfoClass: Class<*>? = findClassOrNull("com.miui.systemui.notification.view.KeyguardNotifStackStatusInfo")
    val stackCalculatorClass: Class<*>? = findClassOrNull("com.miui.systemui.notification.view.KeyguardNotificationStackCalculator")
    val strategyFactoryClass: Class<*>? = findClassOrNull("com.miui.systemui.notification.view.strategy.NotificationStackStrategyFactoryImpl")
    val stackChangeCalcClass: Class<*>? = findClassOrNull("com.miui.systemui.notification.view.strategy.KeyguardNotificationStackChangeCalculator")
    val nsslControllerClass: Class<*>? = findClassOrNull("com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayoutController")
    val nsslClass: Class<*>? = findClassOrNull("com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout")
    val expandableRowClass: Class<*>? = findClassOrNull("com.android.systemui.statusbar.notification.row.ExpandableNotificationRow")
    val notifEntryClass: Class<*>? = findClassOrNull("com.android.systemui.statusbar.notification.collection.NotificationEntry")
    val entryAdapterClass: Class<*>? = findClassOrNull("com.android.systemui.statusbar.notification.collection.EntryAdapter")
    val expandedNotifClass: Class<*>? = findClassOrNull("com.android.systemui.statusbar.notification.ExpandedNotification")
    val ccDelegateClass: Class<*>? = findClassOrNull("com.miui.systemui.controlcenter.container.ControlCenterExpandControllerDelegate")
    val miuiMediaHeaderClass: Class<*>? = findClassOrNull("com.android.systemui.statusbar.notification.mediacontrol.MiuiMediaHeaderView")
    val miuiMediaHolderClass: Class<*>? = findClassOrNull("com.android.systemui.statusbar.notification.mediacontrol.MiuiMediaViewHolder")
    val miuiMediaNotifCtrlClass: Class<*>? = findClassOrNull("com.android.systemui.statusbar.notification.mediacontrol.MiuiMediaNotificationControllerImpl")
    val miuiMediaViewCtrlClass: Class<*>? = findClassOrNull("com.android.systemui.statusbar.notification.mediacontrol.MiuiMediaViewControllerImpl")
    val fullAodCtrlClass: Class<*>? = findClassOrNull("com.android.systemui.statusbar.notification.fullaod.NotifiFullAodController")
    val mediaControlPanelClass: Class<*>? = findClassOrNull("com.android.systemui.media.controls.ui.controller.MediaControlPanel")
    val mediaDataClass: Class<*>? = findClassOrNull("com.android.systemui.media.controls.shared.model.MediaData")
    val normalVisibleAnimatorImplClass: Class<*>? = findClassOrNull("com.miui.systemui.notification.view.animator.NormalNotificationsVisibleAnimatorImpl")
    val layoutStackInfoClass: Class<*>? = findClassOrNull("com.miui.systemui.notification.view.NotificationLayoutStackInfo")
    val readonlySyncStateFlowClass: Class<*>? = findClassOrNull("com.miui.coroutines.syncflow.ReadonlySynchronousStateFlow")
    val syncStateFlowImplClass: Class<*>? = findClassOrNull("com.miui.coroutines.syncflow.SynchronousStateFlowImpl")
    val expandableViewClass: Class<*>? = findClassOrNull("com.android.systemui.statusbar.notification.row.ExpandableView")
    val expandableViewBaseClass: Class<*>? = findClassOrNull("com.miui.systemui.notification.row.ExpandableViewBase")
    val expandableViewInjectorClass: Class<*>? = findClassOrNull("com.android.systemui.statusbar.notification.row.ExpandableViewInjector")
    val miuiNotificationListenerClass: Class<*>? =
        findClassOrNull("com.android.systemui.statusbar.notification.MiuiNotificationListener")
            ?: findClassOrNull("com.android.systemui.statusbar.NotificationListener")

    // Dynamic lockscreen clock stretch classes (verified from MiuiSystemUI.apk)
    val clockContainerClass: Class<*>? = findClassOrNull("com.android.keyguard.clock.KeyguardClockContainer")
    val clockNotifInteractorClass: Class<*>? = findClassOrNull("com.android.keyguard.interactor.KeyguardClockNotifInteractor")
    val clockNotifRepoClass: Class<*>? = findClassOrNull("com.android.keyguard.data.repository.KeyguardClockNotifRepositoryImpl")
    val clockInjectorClass: Class<*>? = findClassOrNull("com.android.keyguard.injector.KeyguardClockInjector")
    val clockAnimHelperClass: Class<*>? = findClassOrNull("com.android.keyguard.clock.animation.AnimationHelper")
    val notifTopChangeTypeClass: Class<*>? = findClassOrNull("com.miui.systemui.notification.data.repository.NotificationTopChangeType")

    // Bouncer & wakefulness classes (verified from MiuiSystemUI.apk)
    val panelKumCallbackClass: Class<*>? = findClassOrNull("com.android.keyguard.panel.KeyguardPanelViewController\$keyguardUpdateMonitorCallback\$1")
    val panelWakeObserverClass: Class<*>? = findClassOrNull("com.android.keyguard.panel.KeyguardPanelViewController\$wakeObserver\$1")
    val sbkvmClass: Class<*>? = findClassOrNull("com.android.systemui.statusbar.phone.StatusBarKeyguardViewManager")
    val sbkvmBouncerCallbackClass: Class<*>? = findClassOrNull("com.android.systemui.statusbar.phone.StatusBarKeyguardViewManager\$1")
    val wakeLifecycleObserverDelegateClass: Class<*>? = findClassOrNull("com.miui.keyguard.WakefulnessLifecycleDelegate\$observerDelegate\$1")

    // Interfaces for zero-lookup Flow/Lazy/Pair/Triple calls
    private val stateFlowClass: Class<*>? = findClassOrNull("kotlinx.coroutines.flow.StateFlow")
    private val mutableStateFlowClass: Class<*>? = findClassOrNull("kotlinx.coroutines.flow.MutableStateFlow")
    private val stateFlowImplClass: Class<*>? = findClassOrNull("kotlinx.coroutines.flow.StateFlowImpl")
    private val syncStateFlowClass: Class<*>? = findClassOrNull("com.miui.coroutines.syncflow.SynchronousStateFlow")
    private val daggerLazyClass: Class<*>? = findClassOrNull("dagger.Lazy")
    private val kotlinLazyClass: Class<*>? = findClassOrNull("kotlin.Lazy")
    private val kotlinPairClass: Class<*>? = findClassOrNull("kotlin.Pair")
    private val kotlinTripleClass: Class<*>? = findClassOrNull("kotlin.Triple")

    // -------------------------------------------------------------------------
    // Cached Core Fields & Methods
    // -------------------------------------------------------------------------
    private val fieldSectionContext: Field? = findFieldOrNull(sectionClass, "context")

    private val ctorConstraintSet: Constructor<*>? = runCatching {
        constraintSetClass?.getDeclaredConstructor()?.apply { isAccessible = true }
    }.getOrNull()
    private val methodCsClone: Method? = findMethodOrNull(constraintSetClass, "clone", constraintLayoutClass)
    private val methodCsApplyTo: Method? = findMethodOrNull(constraintSetClass, "applyTo", constraintLayoutClass)
    private val methodCsConstrainWidth: Method? = findMethodOrNull(
        constraintSetClass,
        "constrainWidth",
        Int::class.javaPrimitiveType!!,
        Int::class.javaPrimitiveType!!
    )
    private val methodCsConstrainHeight: Method? = findMethodOrNull(
        constraintSetClass,
        "constrainHeight",
        Int::class.javaPrimitiveType!!,
        Int::class.javaPrimitiveType!!
    )
    private val methodCsConnect: Method? = findMethodOrNull(
        constraintSetClass,
        "connect",
        Int::class.javaPrimitiveType!!,
        Int::class.javaPrimitiveType!!,
        Int::class.javaPrimitiveType!!,
        Int::class.javaPrimitiveType!!
    )

    // NotificationNumStateView
    private val fieldNumExternalAlpha: Field? = findFieldOrNull(numStateViewClass, "externalAlpha")
    private val fieldNumStateAlpha: Field? = findFieldOrNull(numStateViewClass, "numStateAlpha")
    private val fieldNumCount: Field? = findFieldOrNull(numStateViewClass, "notificationCount")
    private val fieldNumCountVisible: Field? = findFieldOrNull(numStateViewClass, "isNotificationCountViewVisible")
    private val fieldNumZenEnabled: Field? = findFieldOrNull(numStateViewClass, "isZenModeEnabled")
    private val fieldNumColorLight: Field? = findFieldOrNull(numStateViewClass, "isColorLight")
    private val fieldNumCountTextView: Field? = findFieldOrNull(numStateViewClass, "notificationCountView")

    // NotificationNumStateViewModel
    private val fieldVmNumVisible: Field? = findFieldOrNull(numStateVmClass, "isNumStateViewVisible")
    private val fieldVmCustomButton: Field? = findFieldOrNull(numStateVmClass, "customButtonShowFlow")
    private val fieldVmScaleAndAlpha: Field? = findFieldOrNull(numStateVmClass, "scaleAndAlpha")
    private val fieldVmTouchableRegion: Field? = findFieldOrNull(numStateVmClass, "touchableRegion")
    private val fieldVmNotifContainerVm: Field? = findFieldOrNull(numStateVmClass, "notifContainerViewModel")

    // NotificationNumStateAreaTouchHandler
    private val fieldThIsDownInArea: Field? = findFieldOrNull(touchHandlerClass, "isDownInNumStateArea")
    private val fieldThPendingClick: Field? = findFieldOrNull(touchHandlerClass, "pendingClick")
    private val fieldThHandledByNumState: Field? = findFieldOrNull(touchHandlerClass, "handledByNumState")
    private val fieldThSwiped: Field? = findFieldOrNull(touchHandlerClass, "swiped")
    private val methodThOnIntercept: Method? = findMethodOrNull(touchHandlerClass, "onInterceptTouchEvent", MotionEvent::class.java)

    // MiuiFullAodManager combines device support, the AOD switch, the full-screen style and the template.
    private val fullAodManagerClass: Class<*>? = findClassOrNull("com.miui.interfaces.keyguard.IMiuiFullAodManager")
    private val methodFullAodEnable: Method? = findMethodOrNull(fullAodManagerClass, "fullAodEnable")
    private val methodGetImpl: Method? = findMethodOrNull(
        findClassOrNull("com.miui.systemui.interfacesmanager.InterfacesImplManager"), "getImpl", Class::class.java
    )

    // NotificationContainerViewModel
    private val fieldContainerStatusBarState: Field? = findFieldOrNull(containerVmClass, "statusBarState")
    private val methodContainerGetStackState: Method? = findMethodOrNull(containerVmClass, "getCurrentsStackState")
    private val methodContainerIsInNumState: Method? = findMethodOrNull(containerVmClass, "isInNumState")
    private val methodContainerGetSampleStackInfo: Method? = findMethodOrNull(containerVmClass, "getOnUpdateChildSampleStackInfo")
    private val methodContainerIsFullAod: Method? = findMethodOrNull(containerVmClass, "isShowingFullAodNotif")
    private val fieldContainerFullAodDelegate: Field? = findFieldOrNull(containerVmClass, "isInFullAodSync\$delegate")
    private val fieldContainerSettingsRepo: Field? = findFieldOrNull(containerVmClass, "settingsRepository")
    private val fieldContainerSwitchDefault: Field? = findFieldOrNull(containerVmClass, "switchDefault")
    private val fieldContainerUpdateCurrentStackStatus: Field? = findFieldOrNull(containerVmClass, "_updateCurrentStackStatus")
    private val fieldContainerStackCalculator: Field? = findFieldOrNull(containerVmClass, "\$\$delegate_0")
    private val fieldContainerOnClicked: Field? = findFieldOrNull(containerVmClass, "_onClicked")
    private val fieldContainerVisibleAnimator: Field? = findFieldOrNull(containerVmClass, "\$\$delegate_1")
    private val fieldContainerIsBeingDraggedOrAnimating: Field? = findFieldOrNull(containerVmClass, "isBeingDraggedOrAnimating")
    private val fieldContainerIsFlingAnimatingDelegate: Field? = findFieldOrNull(containerVmClass, "isFlingAnimating\$delegate")
    private val fieldContainerNotificationTopDelegate: Field? = findFieldOrNull(containerVmClass, "notificationTop\$delegate")
    private val methodContainerEnterNumState: Method? = findMethodOrNull(containerVmClass, "enterNumState", Boolean::class.javaPrimitiveType!!)
    private val methodContainerExitNumState: Method? = findMethodOrNull(containerVmClass, "exitNumState", Boolean::class.javaPrimitiveType!!)
    private val fieldStackCalcFactory: Field? = findFieldOrNull(stackCalculatorClass, "strategyFactory")
    private val fieldStrategyFactoryNumber: Field? = findFieldOrNull(strategyFactoryClass, "numberStrategy")
    private val methodStrategyCalcTargetY: Method? = findMethodOrNull(stackChangeCalcClass, "calculateTargetYPosition", stackStatusInfoClass)
    private val fieldStatusInfoStackShowEvent: Field? = findFieldOrNull(stackStatusInfoClass, "stackShowEvent")
    private val fieldStatusInfoClockMinHeight: Field? = findFieldOrNull(stackStatusInfoClass, "keyguardClockMinHeight")
    private val fieldAnimatorNumStateAlpha: Field? = findFieldOrNull(normalVisibleAnimatorImplClass, "numStateAlpha")
    private val fieldLayoutInfoNormalCount: Field? = findFieldOrNull(layoutStackInfoClass, "normalNotifCount")
    private val fieldLayoutInfoFocusCount: Field? = findFieldOrNull(layoutStackInfoClass, "focusNotifCount")
    private val fieldReadonlySyncFlow: Field? = findFieldOrNull(readonlySyncStateFlowClass, "flow")
    private val methodSyncStateFlowSetValue: Method? = findMethodOrNull(syncStateFlowImplClass, "setValue", Any::class.java)
    private val methodSharedFlowTryEmit: Method? = findMethodOrNull(
        findClassOrNull("com.miui.coroutines.syncflow.SynchronousSharedFlowImpl"),
        "tryEmit",
        Any::class.java
    )
    val enumEventShowNumber: Any? = runCatching {
        stackStateChangeEventClass?.getField("SHOW_NUMBER")?.get(null)
    }.getOrNull()
    val enumEventShowStack: Any? = runCatching {
        stackStateChangeEventClass?.getField("SHOW_STACK")?.get(null)
    }.getOrNull()
    val enumEventShowList: Any? = runCatching {
        stackStateChangeEventClass?.getField("SHOW_LIST")?.get(null)
    }.getOrNull()
    val enumEventClickShowList: Any? = runCatching {
        stackStateChangeEventClass?.getField("CLICK_SHOW_LIST")?.get(null)
    }.getOrNull()
    val enumNotifStateStack: Any? = runCatching {
        keyguardNotifStateClass?.getField("STACK")?.get(null)
    }.getOrNull()
    private val kotlinUnitInstance: Any? = runCatching {
        findClassOrNull("kotlin.Unit")?.getField("INSTANCE")?.get(null)
    }.getOrNull()

    // NotificationStackScrollLayoutController & NSSL
    private val fieldNsslCtrlView: Field? = findFieldOrNull(nsslControllerClass, "mView")
    private val fieldNsslCtrlBarState: Field? = findFieldOrNull(nsslControllerClass, "mBarState")
    private val fieldNsslCtrlSbsc: Field? = findFieldOrNull(nsslControllerClass, "mStatusBarStateController")
    private val fieldNsslCtrlStateListener: Field? = findFieldOrNull(nsslControllerClass, "mStateListener")
    private val fieldNsslCtrlNotifCallback: Field? = findFieldOrNull(nsslControllerClass, "mNotificationCallback")
    private val fieldNsslCtrlInjector: Field? = findFieldOrNull(nsslControllerClass, "mNsslControllerInjector")
    private val fieldNsslAmbientState: Field? = findFieldOrNull(nsslClass, "mAmbientState")
    private val fieldNsslIsExpanded: Field? = findFieldOrNull(nsslClass, "mIsExpanded")
    private val fieldNsslTouchDiscardedByNumState: Field? = findFieldOrNull(nsslClass, "mTouchDiscardedByNumState")
    private val methodNsslGetOwnScrollY: Method? = findMethodOrNull(nsslClass, "getOwnScrollY")
    private val methodNsslSetOwnScrollY: Method? = findMethodOrNull(nsslClass, "setOwnScrollY", Int::class.javaPrimitiveType!!)
    private val methodNsslGetTopPadding: Method? = findMethodOrNull(nsslClass, "getTopPadding")

    // ControlCenterExpandControllerDelegate
    private val fieldCcVisibleState: Field? = findFieldOrNull(ccDelegateClass, "visibleState")
    private val fieldCcAppearState: Field? = findFieldOrNull(ccDelegateClass, "appearState")
    private val fieldCcExpansionState: Field? = findFieldOrNull(ccDelegateClass, "expansionState")
    private val fieldCcBlurRatioState: Field? = findFieldOrNull(ccDelegateClass, "blurRatioState")

    // MiuiMediaHeaderView / MiuiMediaViewHolder / MiuiMediaNotificationControllerImpl
    private val fieldMiuiMediaHolder: Field? = findFieldOrNull(miuiMediaHeaderClass, "mediaViewHolder")
    private val fieldMiuiMediaPlayer: Field? = findFieldOrNull(miuiMediaHolderClass, "player")
    private val fieldMiuiMediaCtrlContainer: Field? = findFieldOrNull(miuiMediaNotifCtrlClass, "mediaContainerView")

    // MediaControlPanel / MediaData (optional fallback)
    private val fieldPanelContext: Field? = findFieldOrNull(mediaControlPanelClass, "mContext")
    private val fieldPanelHolder: Field? = findFieldOrNull(mediaControlPanelClass, "mMediaViewHolder")
    private val fieldMediaResumption: Field? = findFieldOrNull(mediaDataClass, "resumption")
    private val fieldMediaSong: Field? = findFieldOrNull(mediaDataClass, "song")
    private val fieldMediaArtist: Field? = findFieldOrNull(mediaDataClass, "artist")
    private val fieldMediaApp: Field? = findFieldOrNull(mediaDataClass, "app")
    private val fieldHeaderController = findFieldOrNull(miuiMediaViewCtrlClass, "mediaController")
    private val fieldMediaToken = findFieldOrNull(mediaDataClass, "token")
    private val fieldMediaPackage = findFieldOrNull(mediaDataClass, "packageName")
    private val fieldMediaActive = findFieldOrNull(mediaDataClass, "active")
    private val fieldMediaPlaying = findFieldOrNull(mediaDataClass, "isPlaying")
    private val fieldMediaDuration = findFieldOrNull(mediaDataClass, "mediaDuration")
    private val fieldMediaArtwork: Field? = findFieldOrNull(mediaDataClass, "artwork")

    // ExpandableNotificationRow / NotificationEntry / EntryAdapter / ExpandedNotification
    private val methodRowGetEntry: Method? = findMethodOrNull(expandableRowClass, "getEntry")
    private val methodRowGetEntryAdapter: Method? = findMethodOrNull(expandableRowClass, "getEntryAdapter")
    private val fieldRowRemoved: Field? = findFieldOrNull(expandableRowClass, "mRemoved")
    private val fieldRowIsSummaryWithChildren: Field? = findFieldOrNull(expandableRowClass, "mIsSummaryWithChildren")
    private val methodRowIsSummaryWithChildren: Method? = findMethodOrNull(expandableRowClass, "isSummaryWithChildren")
    private val methodRowGetAttachedChildren: Method? = findMethodOrNull(expandableRowClass, "getAttachedChildren")
    private val fieldRowShowingPublic: Field? = findFieldOrNull(expandableRowClass, "mShowingPublic")
    private val methodRowShouldShowPublic: Method? = findMethodOrNull(expandableRowClass, "shouldShowPublic")
    private val fieldRowSensitive: Field? = findFieldOrNull(expandableRowClass, "mSensitive")
    private val fieldRowSensitiveHiddenInGeneral: Field? = findFieldOrNull(expandableRowClass, "mSensitiveHiddenInGeneral")
    private val methodExpandableGetActualHeight: Method? = findMethodOrNull(expandableViewClass, "getActualHeight")
    private val methodExpandableUpdateClipping: Method? = findMethodOrNull(expandableViewClass, "updateClipping")
    private val methodRowGetInjector: Method? = findMethodOrNull(expandableViewBaseClass, "getInjector")
    private val fieldInjectorNumStateAlpha: Field? = findFieldOrNull(expandableViewInjectorClass, "numStateAlpha")
    private val methodInjectorScheduleUpdateProps: Method? = findMethodOrNull(expandableViewInjectorClass, "scheduleUpdateProperties")
    private val methodEntryAdapterGetSbn: Method? = findMethodOrNull(entryAdapterClass, "getSbn")
    private val fieldEntrySbn: Field? = findFieldOrNull(notifEntryClass, "mSbn")
    private val fieldExpandedIsFocus: Field? = findFieldOrNull(expandedNotifClass, "mIsFocusNotification")
    private val fieldExpandedIsPromotedOngoing: Field? = findFieldOrNull(expandedNotifClass, "mIsPromotedOngoing")
    private val fieldExpandedFocusContent: Field? = findFieldOrNull(expandedNotifClass, "focusContent")
    private val fieldExpandedIsMedia: Field? = findFieldOrNull(expandedNotifClass, "isMediaNotification")
    private val fieldSbnFocusType: Field? =
        findFieldOrNull(expandedNotifClass, "focusType")
            ?: findFieldOrNull(StatusBarNotification::class.java, "focusType")
    private val fieldNotifFocusType: Field? = findFieldOrNull(Notification::class.java, "focusType")

    // Flow / Lazy / Pair / Triple methods
    private val methodStateFlowGetValue: Method? = findMethodOrNull(stateFlowClass, "getValue")
    private val methodMutableStateFlowSetValue: Method? =
        findMethodOrNull(mutableStateFlowClass, "setValue", Any::class.java)
            ?: findMethodOrNull(stateFlowImplClass, "setValue", Any::class.java)
    private val methodSyncStateFlowGetValue: Method? = findMethodOrNull(syncStateFlowClass, "getValue")
    private val methodDaggerLazyGet: Method? = findMethodOrNull(daggerLazyClass, "get")
    private val methodKotlinLazyGetValue: Method? = findMethodOrNull(kotlinLazyClass, "getValue")
    private val methodPairGetSecond: Method? = findMethodOrNull(kotlinPairClass, "getSecond")
    private val ctorTriple: Constructor<*>? = runCatching {
        kotlinTripleClass?.getDeclaredConstructor(Any::class.java, Any::class.java, Any::class.java)
            ?.apply { isAccessible = true }
    }.getOrNull()
    private val methodTripleGetFirst: Method? = findMethodOrNull(kotlinTripleClass, "getFirst")

    // Dynamic clock stretch fields & methods (verified from MiuiSystemUI.apk)
    private val methodClockNotifStateChange: Method? = findMethodOrNull(
        clockContainerClass,
        "notifStateChange",
        Float::class.javaPrimitiveType!!,
        Boolean::class.javaPrimitiveType!!,
        notifTopChangeTypeClass
    )
    // The hot scrub path passes primitive Y and drag mode without a reflection vararg array.
    private var scrubClockHandle = methodClockNotifStateChange?.let { method ->
        runCatching { ClockScrubInvoker(method) }.getOrNull()
    }
    private val fieldClockHasNotification: Field? = findFieldOrNull(clockContainerClass, "mHasNotification")
    private val fieldClockAnimHelper: Field? = findFieldOrNull(clockContainerClass, "mAnimationHelper")
    private val fieldClockInteractor: Field? = findFieldOrNull(clockContainerClass, "keyguardClockNotifInteractor")
    private val fieldClockSecondaryContainer: Field? = findFieldOrNull(clockContainerClass, "mKeyguardSecondaryClockContainer")
    private val fieldClockAlpha: Field? = findFieldOrNull(clockContainerClass, "mAlpha")
    private val fieldClockMagazineAlpha: Field? = findFieldOrNull(clockContainerClass, "mMagazineAlpha")
    private val methodClockUpdateAlpha: Method? = findMethodOrNull(clockContainerClass, "updateAlpha")
    private val methodClockGetClockBottom: Method? = findMethodOrNull(clockContainerClass, "getClockBottom")

    private val fieldInteractorNotifYState: Field? = findFieldOrNull(clockNotifInteractorClass, "_notificationYState")
    private val fieldInteractorRawNotifY: Field? = findFieldOrNull(clockNotifInteractorClass, "rawNotifY")
    private val fieldInteractorMaxEditRect: Field? = findFieldOrNull(clockNotifInteractorClass, "maxEditRect")
    private val fieldInteractorBaseClockMinHeight: Field? = findFieldOrNull(clockNotifInteractorClass, "baseClockMinHeight")
    private val fieldInteractorClockNotifMargin: Field? = findFieldOrNull(clockNotifInteractorClass, "clockNotificationMargin")
    private val fieldInteractorClockInjector: Field? = findFieldOrNull(clockNotifInteractorClass, "clockInjector")
    private val fieldInteractorRepository: Field? = findFieldOrNull(clockNotifInteractorClass, "repository")
    private val fieldClockRepoMinClockBottom: Field? =
        findFieldOrNull(clockNotifRepoClass, "minClockBottom")
            ?: findFieldOrNull(clockNotifRepoClass, "_allInOneMinClockBottom")
    private val fieldClockRepoMagazineHeight: Field? = findFieldOrNull(clockNotifRepoClass, "magazineHeight")
    private val methodInteractorSetNotifY: Method? = findMethodOrNull(
        clockNotifInteractorClass,
        "setNotifY",
        Float::class.javaPrimitiveType!!
    )

    private val fieldInjectorClockView: Field? = findFieldOrNull(clockInjectorClass, "keyguardClockView")

    private val methodAnimHelperDoNotif: Method? = findMethodOrNull(
        clockAnimHelperClass,
        "doAnimationToNotification",
        Boolean::class.javaPrimitiveType!!,
        Boolean::class.javaPrimitiveType!!
    )
    private val fieldAnimHelperHasNotif: Field? = findFieldOrNull(clockAnimHelperClass, "mHasNotification")

    val enumTopChangeStateChanged: Any? = runCatching {
        notifTopChangeTypeClass?.getField("STATE_CHANGED")?.get(null)
    }.getOrNull()

    private val methodPanelGetClockInteractor: Method? = findMethodOrNull(panelControllerClass, "getKeyguardClockNotifInteractor")
    private val methodPanelUpdateNotifState: Method? = findMethodOrNull(
        panelControllerClass,
        "access\$updateNotificationState",
        panelControllerClass,
        Boolean::class.javaPrimitiveType!!
    )
    private val fieldPanelClockInjector: Field? = findFieldOrNull(panelControllerClass, "keyguardClockInjector")
    private val fieldPanelBouncerShowing: Field? = findFieldOrNull(panelControllerClass, "keyguardBouncerShowing")
    private val fieldPanelScaleAndAlpha: Field? = findFieldOrNull(panelControllerClass, "_scaleAndAlpha")
    private val fieldPanelKeyguardState: Field? = findFieldOrNull(panelControllerClass, "keyguardStateController")

    // Chronometer internal started state (for accurate Pause detection; never use mRunning)
    private val fieldChronometerStarted: Field? = findFieldOrNull(Chronometer::class.java, "mStarted")

    // Lazy runtime-type caches (populated once per concrete class, never re-searched)
    private val keyguardGoingAwayCache = ConcurrentHashMap<Class<*>, Any>()
    private val keyguardFadingAwayCache = ConcurrentHashMap<Class<*>, Any>()
    private val miKeyguardFadingAwayCache = ConcurrentHashMap<Class<*>, Any>()
    private val delegateFieldCache = ConcurrentHashMap<Class<*>, Any>()
    private val getValueMethodCache = ConcurrentHashMap<Class<*>, Any>()
    private val goingToFullShadeCache = ConcurrentHashMap<Class<*>, Any>()
    private val sbscGetStateCache = ConcurrentHashMap<Class<*>, Any>()
    private val ambientDozeFieldCache = ConcurrentHashMap<Class<*>, Any>()
    private val injectorMagAlphaFieldCache = ConcurrentHashMap<Class<*>, Any>()
    private val repoDefaultStateFieldCache = ConcurrentHashMap<Class<*>, Any>()
    private val panelHolderPlayerFieldCache = ConcurrentHashMap<Class<*>, Any>()
    private val panelHolderAlbumFieldCache = ConcurrentHashMap<Class<*>, Any>()
    private val dynamicDispatchTouchCache = ConcurrentHashMap<Class<*>, Any>()

    // -------------------------------------------------------------------------
    // Cached Resource IDs (resolved once)
    // -------------------------------------------------------------------------
    @Volatile private var resourceIdsResolved = false
    var idSharedNotifContainer: Int = 0
        private set
    var idControlCenterContainer: Int = 0
        private set
    var idCcContentContainer: Int = 0
        private set
    var idCcSecondaryParent: Int = 0
        private set
    var idNotifStackScroller: Int = 0
        private set
    private val mediaActions = IntArray(5)
    var idMiMediaControls: Int = 0
        private set
    var idAodRootView: Int = 0
        private set
    var idAodBlackBgView: Int = 0
        private set
    var idKeyguardClockContainer: Int = 0
        private set
    var idMediaProgressBar: Int = 0
        private set
    var idCustomizeButton: Int = 0
        private set
    var idCustomizeText: Int = 0
        private set

    fun ensureResourceIds(context: Context) {
        if (resourceIdsResolved) return
        val res = context.resources
        idSharedNotifContainer = res.getIdentifier("shared_notification_container", "id", PillConstants.TARGET_PACKAGE)
        idControlCenterContainer = res.getIdentifier("control_center_container", "id", PillConstants.TARGET_PACKAGE)
        idCcContentContainer = res.getIdentifier("content_container", "id", PillConstants.TARGET_PACKAGE)
        idCcSecondaryParent = res.getIdentifier("secondary_container_parent", "id", PillConstants.TARGET_PACKAGE)
        idNotifStackScroller = res.getIdentifier("notification_stack_scroller", "id", PillConstants.TARGET_PACKAGE)
        for (i in mediaActions.indices) {
            mediaActions[i] = res.getIdentifier("action$i", "id", PillConstants.TARGET_PACKAGE)
        }
        idMiMediaControls = res.getIdentifier("mi_media_controls", "id", PillConstants.TARGET_PACKAGE)
        idAodRootView = res.getIdentifier("aod_root_view", "id", PillConstants.TARGET_PACKAGE)
        idAodBlackBgView = res.getIdentifier("black_bg_view", "id", PillConstants.TARGET_PACKAGE)
        idKeyguardClockContainer = res.getIdentifier("miui_keyguard_clock_container", "id", PillConstants.TARGET_PACKAGE)
        idMediaProgressBar = res.getIdentifier("media_progress_bar", "id", PillConstants.TARGET_PACKAGE)
        idCustomizeButton = res.getIdentifier("custom_lockscreen_button", "id", PillConstants.TARGET_PACKAGE)
        idCustomizeText = res.getIdentifier("custom_lockscreen_text", "id", PillConstants.TARGET_PACKAGE)
        resourceIdsResolved = true
    }

    /** 0 when this ROM has no such dimension. */
    fun getDimensionPixelSize(context: Context, name: String): Int = runCatching {
        val id = context.resources.getIdentifier(name, "dimen", PillConstants.TARGET_PACKAGE)
        if (id != 0) context.resources.getDimensionPixelSize(id) else 0
    }.getOrDefault(0)

    // -------------------------------------------------------------------------
    // Section & ConstraintSet Helpers
    // -------------------------------------------------------------------------
    fun getSectionContext(section: Any): Context? =
        safeGet(fieldSectionContext, section) as? Context

    fun createConstraintSetAndApplyBottomCenter(root: ViewGroup, pillId: Int): Boolean {
        val ctor = ctorConstraintSet ?: return false
        val cloneM = methodCsClone ?: return false
        val applyM = methodCsApplyTo ?: return false
        return HyperLogger.safeRun("createConstraintSetAndApplyBottomCenter") {
            val set = ctor.newInstance()
            cloneM.invoke(set, root)
            if (!applyPillConstraints(set, pillId)) return@safeRun false
            applyM.invoke(set, root)
            true
        } ?: false
    }

    fun applyPillConstraints(constraintSet: Any, pillId: Int): Boolean {
        val cw = methodCsConstrainWidth ?: return false
        val ch = methodCsConstrainHeight ?: return false
        val cn = methodCsConnect ?: return false
        return HyperLogger.safeRun("applyPillConstraints") {
            // Mandatory order: constrainWidth/constrainHeight BEFORE connect(...)
            cw.invoke(constraintSet, pillId, ViewGroup.LayoutParams.WRAP_CONTENT)
            ch.invoke(constraintSet, pillId, ViewGroup.LayoutParams.WRAP_CONTENT)
            cn.invoke(constraintSet, pillId, 4, 0, 4) // BOTTOM -> parent BOTTOM
            cn.invoke(constraintSet, pillId, 6, 0, 6) // START -> parent START
            cn.invoke(constraintSet, pillId, 7, 0, 7) // END -> parent END
            true
        } ?: false
    }

    // -------------------------------------------------------------------------
    // NotificationNumStateView & ViewModel Helpers
    // -------------------------------------------------------------------------
    fun getNumExternalAlpha(view: View, fallback: Float): Float =
        safeGetFloat(fieldNumExternalAlpha, view, fallback)

    fun getNumStateAlpha(view: View, fallback: Float): Float =
        safeGetFloat(fieldNumStateAlpha, view, fallback)

    fun getNumCount(view: View, fallback: Int): Int =
        safeGetInt(fieldNumCount, view, fallback)

    fun isNumCountViewVisible(view: View, fallback: Boolean): Boolean =
        safeGetBoolean(fieldNumCountVisible, view, fallback)

    fun isNumZenEnabled(view: View, fallback: Boolean): Boolean =
        safeGetBoolean(fieldNumZenEnabled, view, fallback)

    fun isNumColorLight(view: View, fallback: Boolean): Boolean =
        safeGetBoolean(fieldNumColorLight, view, fallback)

    fun getNumCountLabelText(view: View): String =
        (safeGet(fieldNumCountTextView, view) as? TextView)?.text?.toString().orEmpty()

    fun getVmIsNumStateVisible(vm: Any): Boolean? =
        readFlowValue(safeGet(fieldVmNumVisible, vm)) as? Boolean

    fun getVmIsCustomButtonShowing(vm: Any): Boolean? =
        readFlowValue(safeGet(fieldVmCustomButton, vm)) as? Boolean

    fun getVmPanelTransitionAlpha(vm: Any): Float? {
        val pair = readFlowValue(safeGet(fieldVmScaleAndAlpha, vm)) ?: return null
        val m = methodPairGetSecond ?: return null
        return runCatching { (m.invoke(pair) as? Number)?.toFloat() }.getOrNull()
    }

    fun getVmTouchableRegion(vm: Any): android.graphics.Rect? =
        readFlowValue(safeGet(fieldVmTouchableRegion, vm)) as? android.graphics.Rect

    fun getVmNotifContainerVm(vm: Any): Any? {
        val lazy = safeGet(fieldVmNotifContainerVm, vm) ?: return null
        return unwrapLazy(lazy)
    }

    // -------------------------------------------------------------------------
    // TouchHandler Helpers
    // -------------------------------------------------------------------------
    fun isTouchHandlerDownInArea(handler: Any): Boolean =
        safeGetBoolean(fieldThIsDownInArea, handler, false)

    fun forceTouchHandlerPendingClick(handler: Any) {
        runCatching {
            fieldThIsDownInArea?.setBoolean(handler, true)
            fieldThPendingClick?.setBoolean(handler, true)
        }
    }

    fun resetTouchHandlerState(handler: Any) {
        runCatching {
            fieldThIsDownInArea?.setBoolean(handler, false)
            fieldThHandledByNumState?.set(handler, null)
            fieldThPendingClick?.setBoolean(handler, false)
            fieldThSwiped?.setBoolean(handler, false)
        }
    }

    fun callTouchHandlerOnIntercept(handler: Any, event: MotionEvent): Any? =
        runCatching { methodThOnIntercept?.invoke(handler, event) }.getOrNull()

    // -------------------------------------------------------------------------
    // NotificationContainerViewModel Helpers
    // -------------------------------------------------------------------------
    fun getContainerStatusBarState(containerVm: Any): Int? {
        val flow = safeGet(fieldContainerStatusBarState, containerVm) ?: return null
        return (readFlowValue(flow) as? Number)?.toInt()
    }

    fun getContainerStackStateName(containerVm: Any): String? {
        val flow = runCatching { methodContainerGetStackState?.invoke(containerVm) }.getOrNull() ?: return null
        val enumVal = readFlowValue(flow) as? Enum<*> ?: return null
        return enumVal.name
    }

    fun getContainerIsInNumState(containerVm: Any): Boolean? {
        val flow = runCatching { methodContainerIsInNumState?.invoke(containerVm) }.getOrNull() ?: return null
        return readFlowValue(flow) as? Boolean
    }

    fun getContainerIsBeingDraggedOrAnimating(containerVm: Any): Boolean {
        if (readFlowValue(safeGet(fieldContainerIsBeingDraggedOrAnimating, containerVm)) == true) {
            return true
        }
        val lazy = safeGet(fieldContainerIsFlingAnimatingDelegate, containerVm) ?: return false
        val flow = unwrapLazy(lazy) ?: return false
        return readFlowValue(flow) == true
    }

    fun getContainerNumStateAlpha(containerVm: Any): Float? {
        val animator = safeGet(fieldContainerVisibleAnimator, containerVm) ?: return null
        val flow = safeGet(fieldAnimatorNumStateAlpha, animator) ?: return null
        return (readFlowValue(flow) as? Number)?.toFloat()
    }

    fun getContainerNotificationTop(containerVm: Any): Float? {
        val lazy = safeGet(fieldContainerNotificationTopDelegate, containerVm) ?: return null
        val flow = unwrapLazy(lazy) ?: return null
        return (readFlowValue(flow) as? Number)?.toFloat()
    }

    fun getContainerNormalNotifCount(containerVm: Any): Int? {
        val flow = runCatching { methodContainerGetSampleStackInfo?.invoke(containerVm) }.getOrNull() ?: return null
        val info = readFlowValue(flow) ?: return null
        val field = fieldLayoutInfoNormalCount ?: return null
        return runCatching { field.getInt(info) }.getOrNull()
    }

    fun getContainerFocusNotifCount(containerVm: Any): Int? {
        val flow = runCatching { methodContainerGetSampleStackInfo?.invoke(containerVm) }.getOrNull() ?: return null
        val info = readFlowValue(flow) ?: return null
        val field = fieldLayoutInfoFocusCount ?: return null
        return runCatching { field.getInt(info) }.getOrNull()
    }

    fun getContainerIsShowingFullAod(containerVm: Any): Boolean? {
        methodContainerIsFullAod?.let { m ->
            val direct = runCatching { m.invoke(containerVm) as? Boolean }.getOrNull()
            if (direct != null) return direct
        }
        val lazy = safeGet(fieldContainerFullAodDelegate, containerVm) ?: return null
        val flow = unwrapLazy(lazy) ?: return null
        return readFlowValue(flow) as? Boolean
    }

    /**
     * Whether the coming sleep can end in Full AOD. Known before [getContainerIsShowingFullAod], which
     * only turns true once the transition runs. ROMs without the manager fall back to its settings keys.
     */
    fun isFullAodEnabled(context: Context): Boolean {
        runCatching {
            methodFullAodEnable?.invoke(methodGetImpl?.invoke(null, fullAodManagerClass)) as? Boolean
        }.getOrNull()?.let { return it }
        return runCatching {
            val resolver = context.contentResolver
            Settings.Secure.getInt(resolver, "doze_always_on", 0) != 0 &&
                Settings.Secure.getInt(resolver, "full_screen_aod_on", 0) != 0 &&
                Settings.Secure.getInt(resolver, "full_screen_aod_support", 1) == 1
        }.getOrDefault(false)
    }

    fun getContainerDefaultStateIsNumber(containerVm: Any): Boolean? {
        val repo = safeGet(fieldContainerSettingsRepo, containerVm) ?: return null
        val field = getCachedField(repoDefaultStateFieldCache, repo.javaClass, "defaultState") ?: return null
        val flow = safeGet(field, repo) ?: return null
        val enumVal = readFlowValue(flow) as? Enum<*> ?: return null
        return enumVal.name == "NUMBER"
    }

    fun getStatusInfoStackShowEvent(statusInfo: Any?): Any? =
        statusInfo?.let { safeGet(fieldStatusInfoStackShowEvent, it) }

    fun setStatusInfoStackShowEvent(statusInfo: Any?, event: Any?): Boolean {
        val field = fieldStatusInfoStackShowEvent ?: return false
        if (statusInfo == null || event == null) return false
        return runCatching {
            field.set(statusInfo, event)
            true
        }.getOrDefault(false)
    }

    fun getStatusInfoClockMinHeight(statusInfo: Any?): Float? =
        statusInfo?.let { safeGetFloat(fieldStatusInfoClockMinHeight, it, Float.NaN) }
            ?.takeIf { !it.isNaN() && it > 0f }

    fun isStatusInfoStackOrListEvent(statusInfo: Any?): Boolean {
        val ev = getStatusInfoStackShowEvent(statusInfo) ?: return false
        return (enumEventShowStack != null && ev === enumEventShowStack) ||
            (enumEventShowList != null && ev === enumEventShowList) ||
            (enumEventClickShowList != null && ev === enumEventClickShowList)
    }

    fun isStatusInfoListOrClickToListEvent(statusInfo: Any?): Boolean {
        val ev = getStatusInfoStackShowEvent(statusInfo) ?: return false
        return (enumEventShowList != null && ev === enumEventShowList) ||
            (enumEventClickShowList != null && ev === enumEventClickShowList)
    }

    fun calculateNumberStateTargetY(containerVm: Any, statusInfo: Any): Float? {
        val calc = safeGet(fieldContainerStackCalculator, containerVm) ?: return null
        val factory = safeGet(fieldStackCalcFactory, calc) ?: return null
        val lazyStrategy = safeGet(fieldStrategyFactoryNumber, factory) ?: return null
        val numberStrategy = unwrapLazy(lazyStrategy) ?: return null
        val method = methodStrategyCalcTargetY ?: return null
        return runCatching { (method.invoke(numberStrategy, statusInfo) as? Number)?.toFloat() }.getOrNull()
    }

    /**
     * Strictly idempotent collapse into NUMBER state.
     * Caller must NOT suppress notifStackStateToEvent while emitting switchDefault, because
     * switchDefault dispatches synchronously through defaultState -> notifStackStateToEvent ->
     * switchStackStatus -> updateStackNotificationScrollY.
     */
    fun triggerContainerCollapseToNumber(containerVm: Any): CollapseResult {
        val before = getContainerStackStateName(containerVm)
        if (before == "NUMBER") {
            return CollapseResult(
                triggered = false,
                alreadyCollapsed = true,
                beforeState = before,
                afterState = before,
                inNum = getContainerIsInNumState(containerVm),
                numAlpha = getContainerNumStateAlpha(containerVm),
                usedSwitchDefault = false,
                usedStatusRefresh = false
            )
        }

        val tryEmit = methodSharedFlowTryEmit
        val unit = kotlinUnitInstance
        var usedSwitchDefault = false
        var usedStatusRefresh = false
        var usedEnterFallback = false

        val switchDefault = safeGet(fieldContainerSwitchDefault, containerVm)
        if (switchDefault != null && tryEmit != null && unit != null) {
            usedSwitchDefault = runCatching { tryEmit.invoke(switchDefault, unit) }.isSuccess
        }

        val mid = getContainerStackStateName(containerVm)
        if (mid != "NUMBER") {
            val updateStatus = safeGet(fieldContainerUpdateCurrentStackStatus, containerVm)
            if (updateStatus != null && tryEmit != null && unit != null) {
                usedStatusRefresh = runCatching { tryEmit.invoke(updateStatus, unit) }.isSuccess
            }
        }

        var after = getContainerStackStateName(containerVm)
        var afterInNum = getContainerIsInNumState(containerVm)
        var afterAlpha = getContainerNumStateAlpha(containerVm)

        val enterNum = methodContainerEnterNumState
        if (after == "NUMBER" && afterInNum == true && afterAlpha != null && afterAlpha > 0.05f && enterNum != null) {
            runCatching { enterNum.invoke(containerVm, false) }
            afterAlpha = getContainerNumStateAlpha(containerVm)
        } else if (!usedSwitchDefault && enterNum != null) {
            usedEnterFallback = runCatching {
                enterNum.invoke(containerVm, false)
                true
            }.getOrDefault(false)
            after = getContainerStackStateName(containerVm)
            afterInNum = getContainerIsInNumState(containerVm)
            afterAlpha = getContainerNumStateAlpha(containerVm)
        }

        return CollapseResult(
            triggered = usedSwitchDefault || usedStatusRefresh || usedEnterFallback,
            alreadyCollapsed = false,
            beforeState = before,
            afterState = after,
            inNum = afterInNum,
            numAlpha = afterAlpha,
            usedSwitchDefault = usedSwitchDefault,
            usedStatusRefresh = usedStatusRefresh
        )
    }

    fun triggerContainerExitNumState(containerVm: Any, animate: Boolean = false): Boolean {
        val exitNum = methodContainerExitNumState ?: return false
        return runCatching {
            exitNum.invoke(containerVm, animate)
            true
        }.getOrDefault(false)
    }

    // The caller exits NUMBER once before requesting the native stack strategy.
    // A still-animating alpha is not a second request to exit NUMBER.
    fun triggerContainerExpandToStack(containerVm: Any): Boolean {
        val tryEmit = methodSharedFlowTryEmit
        val unit = kotlinUnitInstance
        var triggered = false

        val switchDefault = safeGet(fieldContainerSwitchDefault, containerVm)
        if (switchDefault != null && tryEmit != null && unit != null) {
            triggered = runCatching { tryEmit.invoke(switchDefault, unit) == true }.getOrDefault(false)
        }

        val afterFirst = getContainerStackStateName(containerVm)
        if (afterFirst == "NUMBER") {
            val updateStatus = safeGet(fieldContainerUpdateCurrentStackStatus, containerVm)
            if (updateStatus != null && tryEmit != null && unit != null) {
                runCatching { tryEmit.invoke(updateStatus, unit) }
            }
            if (setContainerStackStateToStack(containerVm)) {
                triggered = true
            }
        }

        if (!triggered) {
            if (triggerContainerExpandToList(containerVm)) {
                triggered = true
            }
            setContainerStackStateToStack(containerVm)
        } else if (getContainerStackStateName(containerVm) == "LIST") {
            setContainerStackStateToStack(containerVm)
        }
        return triggered
    }

    fun triggerContainerExpandToList(containerVm: Any): Boolean {
        val onClicked = safeGet(fieldContainerOnClicked, containerVm) ?: return false
        val tryEmit = methodSharedFlowTryEmit ?: return false
        val unit = kotlinUnitInstance ?: return false
        return runCatching {
            tryEmit.invoke(onClicked, unit) == true
        }.getOrDefault(false)
    }

    fun setContainerStackStateToStack(containerVm: Any): Boolean {
        val stackEnum = enumNotifStateStack ?: return false
        val setValue = methodSyncStateFlowSetValue ?: return false
        val flow = runCatching { methodContainerGetStackState?.invoke(containerVm) }.getOrNull() ?: return false
        val impl = if (readonlySyncStateFlowClass?.isInstance(flow) == true) {
            safeGet(fieldReadonlySyncFlow, flow)
        } else {
            flow
        } ?: return false
        if (syncStateFlowImplClass?.isInstance(impl) != true) return false
        return runCatching {
            setValue.invoke(impl, stackEnum)
            true
        }.getOrDefault(false)
    }

    // -------------------------------------------------------------------------
    // NSSL Controller & NSSL Helpers
    // -------------------------------------------------------------------------
    fun getNsslView(controller: Any): ViewGroup? =
        safeGet(fieldNsslCtrlView, controller) as? ViewGroup

    fun getNsslBarState(controller: Any, fallback: Int): Int =
        safeGetInt(fieldNsslCtrlBarState, controller, fallback)

    fun getNsslStateListener(controller: Any): Any? =
        safeGet(fieldNsslCtrlStateListener, controller)

    fun getNsslNotificationCallback(controller: Any): Any? =
        safeGet(fieldNsslCtrlNotifCallback, controller)

    fun getNsslGoingToFullShade(controller: Any): Boolean {
        val sbsc = safeGet(fieldNsslCtrlSbsc, controller) ?: return false
        val method = getCachedMethod(goingToFullShadeCache, sbsc.javaClass, "goingToFullShade") ?: return false
        return runCatching { method.invoke(sbsc) as? Boolean }.getOrNull() ?: false
    }

    fun getLiveStatusBarState(controller: Any): Int? {
        val sbsc = safeGet(fieldNsslCtrlSbsc, controller) ?: return null
        val method = getCachedMethod(sbscGetStateCache, sbsc.javaClass, "getState") ?: return null
        return runCatching { (method.invoke(sbsc) as? Number)?.toInt() }.getOrNull()
    }

    fun getNsslDozeAmount(controller: Any, fallback: Float): Float {
        val view = safeGet(fieldNsslCtrlView, controller) ?: return fallback
        val ambient = safeGet(fieldNsslAmbientState, view) ?: return fallback
        val field = getCachedField(ambientDozeFieldCache, ambient.javaClass, "mDozeAmount") ?: return fallback
        return safeGetFloat(field, ambient, fallback)
    }

    fun getNsslMagazineAlpha(controller: Any, fallback: Float): Float {
        val injector = safeGet(fieldNsslCtrlInjector, controller) ?: return fallback
        val field = getCachedField(injectorMagAlphaFieldCache, injector.javaClass, "magazineAlpha") ?: return fallback
        return safeGetFloat(field, injector, fallback)
    }

    fun isNsslExpanded(stackView: ViewGroup): Boolean =
        safeGetBoolean(fieldNsslIsExpanded, stackView, false)

    fun setNsslTouchDiscardedByNumState(stackView: View, discarded: Boolean) {
        runCatching {
            fieldNsslTouchDiscardedByNumState?.setBoolean(stackView, discarded)
        }
    }

    fun getNsslOwnScrollY(stackView: View): Int {
        val m = methodNsslGetOwnScrollY ?: return 0
        return runCatching { (m.invoke(stackView) as? Number)?.toInt() ?: 0 }.getOrDefault(0)
    }

    fun getNsslTopPadding(stackView: View): Int {
        val m = methodNsslGetTopPadding ?: return 0
        return runCatching { (m.invoke(stackView) as? Number)?.toInt() ?: 0 }.getOrDefault(0)
    }

    fun setNsslOwnScrollY(stackView: View, scrollY: Int): Boolean {
        val m = methodNsslSetOwnScrollY ?: return false
        return runCatching {
            m.invoke(stackView, scrollY)
            true
        }.getOrDefault(false)
    }

    fun isRowNumStateAlphaHidden(row: View): Boolean {
        val getInj = methodRowGetInjector ?: return false
        val alphaField = fieldInjectorNumStateAlpha ?: return false
        val injCls = expandableViewInjectorClass ?: return false
        val inj = runCatching { getInj.invoke(row) }.getOrNull() ?: return false
        if (!injCls.isInstance(inj)) return false
        return safeGetFloat(alphaField, inj, 1.0f) < 0.99f
    }

    fun restoreRowNumStateAlphaIfHidden(row: View): Boolean {
        val getInj = methodRowGetInjector ?: return false
        val alphaField = fieldInjectorNumStateAlpha ?: return false
        val injCls = expandableViewInjectorClass ?: return false
        val inj = runCatching { getInj.invoke(row) }.getOrNull() ?: return false
        if (!injCls.isInstance(inj)) return false
        val curAlpha = safeGetFloat(alphaField, inj, 1.0f)
        if (curAlpha >= 0.99f) return false
        val ok = runCatching {
            alphaField.setFloat(inj, 1.0f)
            if (row.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS) {
                row.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            }
            methodInjectorScheduleUpdateProps?.invoke(inj)
            true
        }.getOrDefault(false)
        return ok
    }

    // -------------------------------------------------------------------------
    // ControlCenterExpandControllerDelegate Helpers
    // -------------------------------------------------------------------------
    fun getCcVisibleState(delegate: Any): Boolean? =
        readFlowValue(safeGet(fieldCcVisibleState, delegate)) as? Boolean

    fun getCcAppearState(delegate: Any): Boolean? =
        readFlowValue(safeGet(fieldCcAppearState, delegate)) as? Boolean

    fun getCcExpansionState(delegate: Any): Float? =
        (readFlowValue(safeGet(fieldCcExpansionState, delegate)) as? Number)?.toFloat()

    fun getCcBlurRatioState(delegate: Any): Float? =
        (readFlowValue(safeGet(fieldCcBlurRatioState, delegate)) as? Number)?.toFloat()

    // -------------------------------------------------------------------------
    // MiuiMedia & MediaControlPanel Helpers
    // -------------------------------------------------------------------------
    fun getMiuiMediaCtrlContainer(ctrl: Any): View? =
        safeGet(fieldMiuiMediaCtrlContainer, ctrl) as? View

    fun getMiuiMediaInnerPlayer(mediaHeaderView: View): View? {
        if (miuiMediaHeaderClass != null && !miuiMediaHeaderClass.isInstance(mediaHeaderView)) {
            return null
        }
        val holder = safeGet(fieldMiuiMediaHolder, mediaHeaderView) ?: return null
        return safeGet(fieldMiuiMediaPlayer, holder) as? View
    }

    fun findMiuiMediaHeaderAncestor(view: View): View {
        val headerCls = miuiMediaHeaderClass ?: return view
        if (headerCls.isInstance(view)) return view
        var curParent = view.parent
        var depth = 0
        while (curParent is View && depth < 4) {
            if (headerCls.isInstance(curParent)) return curParent
            curParent = curParent.parent
            depth++
        }
        return view
    }

    // -------------------------------------------------------------------------
    // Dynamic Lockscreen Clock Stretch & KeyguardPanelViewController Helpers
    // -------------------------------------------------------------------------
    fun getPanelClockContainer(panelCtrl: Any?): Any? {
        if (panelCtrl == null) return null
        val injector = safeGet(fieldPanelClockInjector, panelCtrl) ?: return null
        return safeGet(fieldInjectorClockView, injector)
    }

    fun getPanelClockInteractor(panelCtrl: Any?, clockContainer: Any?): Any? {
        if (panelCtrl != null) {
            val fromPanel = runCatching { methodPanelGetClockInteractor?.invoke(panelCtrl) }.getOrNull()
            if (fromPanel != null) return fromPanel
        }
        if (clockContainer != null) {
            return safeGet(fieldClockInteractor, clockContainer)
        }
        return null
    }

    fun getClockContainerFromInteractor(interactor: Any?): Any? {
        if (interactor == null) return null
        val injector = safeGet(fieldInteractorClockInjector, interactor) ?: return null
        return safeGet(fieldInjectorClockView, injector)
    }

    fun getClockSecondaryLayerView(clockContainer: Any?): View? =
        clockContainer?.let { safeGet(fieldClockSecondaryContainer, it) as? View }

    fun getClockContainerAlpha(clockContainer: Any): Float =
        safeGetFloat(fieldClockAlpha, clockContainer, 1.0f)

    fun setClockContainerAlphaField(clockContainer: Any, alpha: Float) {
        runCatching { fieldClockAlpha?.setFloat(clockContainer, alpha) }
    }

    fun getClockContainerMagazineAlpha(clockContainer: Any): Float =
        safeGetFloat(fieldClockMagazineAlpha, clockContainer, 1.0f)

    fun invokeClockUpdateAlpha(clockContainer: Any): Boolean =
        methodClockUpdateAlpha?.let { m ->
            runCatching {
                m.invoke(clockContainer)
                true
            }.getOrDefault(false)
        } ?: false

    /** Where the clock's date line starts. HyperOS keeps it in place while the clock changes height. */
    fun getClockContentTop(interactor: Any): Float {
        val rect = safeGet(fieldInteractorMaxEditRect, interactor) as? android.graphics.Rect
        return if (rect != null && rect.top > 0) rect.top.toFloat() else Float.NaN
    }

    fun getClockNotifMargin(interactor: Any): Int = safeGetInt(fieldInteractorClockNotifMargin, interactor, 0)

    fun computeNoCardClockNotifY(interactor: Any, screenHeightFallback: Float): Float {
        val rect = safeGet(fieldInteractorMaxEditRect, interactor) as? android.graphics.Rect
        val margin = safeGetInt(fieldInteractorClockNotifMargin, interactor, 0)
        return if (rect != null && rect.bottom > 0) {
            (rect.bottom + margin).toFloat()
        } else {
            screenHeightFallback
        }
    }

    /**
     * Exact notifY floor (SHRUNK_CLOCK_MIN_NOTIF_Y) from KeyguardClockNotifInteractor /
     * KeyguardClockNotifRepositoryImpl.minClockBottom (= maxEditRect.top + baseClockMinHeight +
     * magazineHeight + clockNotificationMargin, 749.0px on Xiaomi 14) where the clock finishes
     * shrinking height to timeMinHeight without translating its top (date line) upward.
     */
    fun computeShrunkClockMinNotifY(
        interactor: Any?,
        clockContainer: Any?,
        screenHeightPx: Int
    ): Float {
        if (interactor != null) {
            val repo = safeGet(fieldInteractorRepository, interactor)
            if (repo != null) {
                val repoMin = (readFlowValue(safeGet(fieldClockRepoMinClockBottom, repo)) as? Number)?.toFloat()
                if (repoMin != null && !repoMin.isNaN() && repoMin > 100f) {
                    return repoMin
                }
            }
            val rect = safeGet(fieldInteractorMaxEditRect, interactor) as? android.graphics.Rect
            val baseMin = safeGetInt(fieldInteractorBaseClockMinHeight, interactor, 0)
            if (rect != null && rect.top > 0 && baseMin > 0) {
                val margin = safeGetInt(fieldInteractorClockNotifMargin, interactor, 0)
                val magH = repo?.let {
                    (readFlowValue(safeGet(fieldClockRepoMagazineHeight, it)) as? Number)?.toInt()
                } ?: 0
                val computed = (rect.top + baseMin + magH + margin).toFloat()
                if (computed > 100f) return computed
            }
        }
        val targetContainer = clockContainer ?: getClockContainerFromInteractor(interactor)
        val getBottom = methodClockGetClockBottom
        if (targetContainer != null && getBottom != null) {
            val bottom = runCatching { (getBottom.invoke(targetContainer) as? Number)?.toFloat() }.getOrNull()
            if (bottom != null && !bottom.isNaN() && bottom > 100f) {
                return bottom
            }
        }
        return PillConstants.SHRUNK_CLOCK_MIN_NOTIF_Y_DEFAULT * 
            (screenHeightPx.coerceAtLeast(1) / DeviceScreenMetrics.XIAOMI_14.screenHeightPx.toFloat())
    }

    fun getInteractorRawNotifY(interactor: Any): Float =
        safeGetFloat(fieldInteractorRawNotifY, interactor, Float.MAX_VALUE)

    fun getInteractorCurrentStateNotifY(interactor: Any): Float? {
        val triple = readFlowValue(safeGet(fieldInteractorNotifYState, interactor)) ?: return null
        val first = runCatching { methodTripleGetFirst?.invoke(triple) }.getOrNull()
        return (first as? Number)?.toFloat()
    }

    fun setInteractorNotifYState(interactor: Any, targetY: Float, dragging: Boolean = false): Boolean {
        val stateFlow = safeGet(fieldInteractorNotifYState, interactor) ?: return false
        val setVal = methodMutableStateFlowSetValue ?: return false
        val tripleCtor = ctorTriple ?: return false
        val changeType = enumTopChangeStateChanged ?: return false
        return runCatching {
            val triple = tripleCtor.newInstance(targetY, dragging, changeType)
            setVal.invoke(stateFlow, triple)
            true
        }.getOrDefault(false)
    }

    fun dispatchClockNotifYScrub(interactor: Any?, clockContainer: Any?, targetY: Float): Boolean {
        val changeType = enumTopChangeStateChanged ?: return false
        val targetContainer = clockContainer ?: getClockContainerFromInteractor(interactor)
        val notifChange = methodClockNotifStateChange
        if (targetContainer != null && notifChange != null) {
            val handle = scrubClockHandle
            if (handle != null) {
                try {
                    handle.dispatch(targetContainer, targetY, changeType)
                    return true
                } catch (failure: Throwable) {
                    scrubClockHandle = null
                    HyperLogger.w("Using reflection for clock scrub after ${failure.javaClass.simpleName}")
                }
            }
            val invoked = runCatching {
                notifChange.invoke(targetContainer, targetY, true, changeType)
                true
            }.getOrDefault(false)
            if (invoked) return true
        }
        if (interactor != null) {
            return runCatching {
                val setter = methodInteractorSetNotifY ?: return false
                setter.invoke(interactor, targetY)
                true
            }.getOrDefault(false)
        }
        return false
    }

    fun dispatchClockNotifY(interactor: Any?, clockContainer: Any?, targetY: Float): Boolean {
        val changeType = enumTopChangeStateChanged ?: return false
        var updatedState = false
        if (interactor != null) {
            updatedState = setInteractorNotifYState(interactor, targetY)
            runCatching { methodInteractorSetNotifY?.invoke(interactor, targetY) }
        }
        val targetContainer = clockContainer ?: getClockContainerFromInteractor(interactor)
        val notifChange = methodClockNotifStateChange
        if (targetContainer != null && notifChange != null) {
            val invoked = runCatching {
                notifChange.invoke(targetContainer, targetY, false, changeType)
                true
            }.getOrDefault(false)
            if (invoked) return true
        }
        return updatedState
    }

    fun dispatchClockHasNotification(panelCtrl: Any?, clockContainer: Any?, hasNotif: Boolean): Boolean {
        var dispatched = false
        val updateNotif = methodPanelUpdateNotifState
        if (panelCtrl != null && updateNotif != null) {
            dispatched = runCatching {
                updateNotif.invoke(null, panelCtrl, hasNotif)
                true
            }.getOrDefault(false)
        }
        val container = clockContainer ?: getPanelClockContainer(panelCtrl)
        if (container != null) {
            runCatching { fieldClockHasNotification?.setBoolean(container, hasNotif) }
            val animHelper = safeGet(fieldClockAnimHelper, container)
            if (animHelper != null) {
                val curHasNotif = safeGetBoolean(fieldAnimHelperHasNotif, animHelper, !hasNotif)
                if (!dispatched || curHasNotif != hasNotif) {
                    val ok = runCatching {
                        methodAnimHelperDoNotif?.invoke(animHelper, hasNotif, true)
                        true
                    }.getOrDefault(false)
                    if (ok) dispatched = true
                }
            }
        }
        return dispatched
    }

    fun getPanelScaleAndAlphaSecond(panelCtrl: Any): Float? {
        val pair = readFlowValue(safeGet(fieldPanelScaleAndAlpha, panelCtrl)) ?: return null
        val m = methodPairGetSecond ?: return null
        return runCatching { (m.invoke(pair) as? Number)?.toFloat() }.getOrNull()
    }

    /** Whether the keyguard exit transition is still running, or `null` if this ROM hides the flags. */
    fun isKeyguardExitRunning(panelCtrl: Any): Boolean? {
        val keyguardState = safeGet(fieldPanelKeyguardState, panelCtrl) ?: return null
        val clazz = keyguardState.javaClass
        val goingAway = getCachedField(keyguardGoingAwayCache, clazz, "mKeyguardGoingAway") ?: return null
        return safeGetBoolean(goingAway, keyguardState, false) ||
            safeGetBoolean(getCachedField(keyguardFadingAwayCache, clazz, "mKeyguardFadingAway"), keyguardState, false) ||
            safeGetBoolean(
                getCachedField(miKeyguardFadingAwayCache, clazz, "mMiKeyguardFadingAway"), keyguardState, false
            )
    }

    fun isPanelBouncerShowing(panelCtrl: Any): Boolean? {
        val field = fieldPanelBouncerShowing ?: return null
        return runCatching { field.getBoolean(panelCtrl) }.getOrNull()
    }

    fun getPanelContext(panel: Any): Context? =
        safeGet(fieldPanelContext, panel) as? Context

    fun getPanelHolderPlayer(panel: Any): View? {
        val holder = safeGet(fieldPanelHolder, panel) ?: return null
        val field = getCachedField(panelHolderPlayerFieldCache, holder.javaClass, "player") ?: return null
        return safeGet(field, holder) as? View
    }

    fun getPanelHolderAlbumView(panel: Any): ImageView? {
        val holder = safeGet(fieldPanelHolder, panel) ?: return null
        val field = getCachedField(panelHolderAlbumFieldCache, holder.javaClass, "albumView") ?: return null
        return safeGet(field, holder) as? ImageView
    }

    fun headerController(owner: Any, data: Any, context: Context): MediaController? {
        val controller = safeGet(fieldHeaderController, owner) as? MediaController
        val token = safeGet(fieldMediaToken, data) as? MediaSession.Token
        if (controller != null && controller.packageName == mediaPackage(data) &&
            (token == null || token == controller.sessionToken)
        ) return controller
        return token?.let { runCatching { MediaController(context, it) }.getOrNull() }
    }

    fun mediaPackage(data: Any) = safeGet(fieldMediaPackage, data) as? String
    /** The only condition HyperOS checks before it shows this media as the lockscreen card. */
    fun mediaActive(data: Any) = safeGetBoolean(fieldMediaActive, data, false)
    fun mediaPlaying(data: Any) = safeGet(fieldMediaPlaying, data) as? Boolean == true
    fun mediaDuration(data: Any) = (safeGet(fieldMediaDuration, data) as? Long ?: 0L).coerceAtLeast(0L)

    fun clickHeaderAction(header: View, command: MediaCommand): Boolean {
        // The Xiaomi 14 has action1/2/3, but other players may move them among action0..4.
        for (i in mediaActions.indices) {
            if (mediaActions[i] == 0) continue
            val button = header.findViewById<View>(mediaActions[i]) ?: continue
            if (!button.isEnabled || !button.isClickable || button.visibility != View.VISIBLE) continue
            val name = button.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
            val action = when (name) {
                "previous", "previous track", "previous song", "bài trước", "bản nhạc trước", "上一首" -> MediaCommand.PREVIOUS
                "play", "pause", "play/pause", "phát", "tạm dừng", "播放", "暂停" -> MediaCommand.TOGGLE
                "next", "next track", "next song", "bài tiếp theo", "bản nhạc tiếp theo", "下一首" -> MediaCommand.NEXT
                else -> null
            }
            if (action == command) return button.performClick()
        }
        return false
    }

    fun isMediaDataResumption(mediaData: Any?): Boolean =
        mediaData != null && safeGetBoolean(fieldMediaResumption, mediaData, false)

    fun getMediaDataSong(mediaData: Any?): String? =
        mediaData?.let { safeGet(fieldMediaSong, it)?.toString() }

    fun getMediaDataArtist(mediaData: Any?): String? =
        mediaData?.let { safeGet(fieldMediaArtist, it)?.toString() }

    fun getMediaDataApp(mediaData: Any?): String? =
        mediaData?.let { safeGet(fieldMediaApp, it)?.toString() }

    fun getMediaDataArtworkIcon(mediaData: Any?): Icon? =
        mediaData?.let { safeGet(fieldMediaArtwork, it) as? Icon }

    fun getDeclaredDispatchTouchEvent(cls: Class<*>): Method? {
        val cached = dynamicDispatchTouchCache[cls]
        if (cached != null) {
            return cached as? Method
        }
        val resolved = runCatching {
            cls.getDeclaredMethod("dispatchTouchEvent", MotionEvent::class.java)
        }.getOrNull()
        dynamicDispatchTouchCache[cls] = resolved ?: MISSING
        return resolved
    }

    // -------------------------------------------------------------------------
    // ExpandableNotificationRow / ExpandedNotification Helpers (Focus Items)
    // -------------------------------------------------------------------------
    fun isExpandableRow(view: View): Boolean =
        expandableRowClass?.isInstance(view) == true

    fun getExpandableViewActualHeight(view: View): Int {
        if (expandableViewClass?.isInstance(view) == true) {
            val actual = runCatching { (methodExpandableGetActualHeight?.invoke(view) as? Number)?.toInt() }
                .getOrNull()
            if (actual != null && actual > 0) return actual
        }
        return view.clipBounds?.height()?.takeIf { it > 0 } ?: view.height
    }

    fun invokeExpandableUpdateClipping(view: View) {
        if (expandableViewClass?.isInstance(view) == true) {
            runCatching { methodExpandableUpdateClipping?.invoke(view) }
        }
    }

    fun isRowRemoved(row: View): Boolean =
        safeGetBoolean(fieldRowRemoved, row, false)

    fun isRowSummaryWithChildren(row: View): Boolean {
        methodRowIsSummaryWithChildren?.let { m ->
            val result = runCatching { m.invoke(row) as? Boolean }.getOrNull()
            if (result != null) return result
        }
        return safeGetBoolean(fieldRowIsSummaryWithChildren, row, false)
    }

    fun isChronometerStarted(chrono: Chronometer): Boolean? {
        val field = fieldChronometerStarted ?: return null
        return runCatching { field.getBoolean(chrono) }.getOrNull()
    }

    fun foldAttachedChildrenSignature(row: View, seed: Long): Long {
        val raw = runCatching { methodRowGetAttachedChildren?.invoke(row) as? List<*> }.getOrNull()
            ?: return seed
        var h = (seed xor raw.size.toLong()) * 1099511628211L
        for (i in raw.indices) {
            val sub = raw[i] as? View ?: continue
            h = (h xor i.toLong()) * 1099511628211L
            h = (h xor sub.visibility.toLong()) * 1099511628211L
            h = (h xor if (isRowRemoved(sub)) 1L else 0L) * 1099511628211L
            h = (h xor if (isRowContentRedactedOnLockscreen(sub)) 1L else 0L) * 1099511628211L
            val subSbn = getSbnFromRow(sub)
            if (subSbn != null) {
                val subNotif = subSbn.notification
                h = (h xor (subSbn.key?.hashCode() ?: 0).toLong()) * 1099511628211L
                h = (h xor subSbn.postTime) * 1099511628211L
                h = (h xor (subNotif?.flags ?: 0).toLong()) * 1099511628211L
                h = (h xor System.identityHashCode(subNotif).toLong()) * 1099511628211L
            }
        }
        return h
    }

    fun getRowAttachedChildren(row: View): List<View> {
        val raw = runCatching { methodRowGetAttachedChildren?.invoke(row) as? List<*> }.getOrNull()
            ?: return emptyList()
        if (raw.isEmpty()) return emptyList()
        val result = ArrayList<View>(raw.size)
        for (item in raw) {
            if (item is View) {
                result.add(item)
            }
        }
        return result
    }

    fun isRowContentRedactedOnLockscreen(row: View): Boolean {
        if (safeGetBoolean(fieldRowShowingPublic, row, false)) return true
        val shouldPublic = runCatching { methodRowShouldShowPublic?.invoke(row) as? Boolean }.getOrNull()
        if (shouldPublic == true) return true
        return safeGetBoolean(fieldRowSensitive, row, false) &&
            safeGetBoolean(fieldRowSensitiveHiddenInGeneral, row, false)
    }

    fun getSbnFromRow(row: View): StatusBarNotification? {
        methodRowGetEntry?.let { getEntry ->
            val entry = runCatching { getEntry.invoke(row) }.getOrNull()
            if (entry != null) {
                val sbn = safeGet(fieldEntrySbn, entry) as? StatusBarNotification
                if (sbn != null) return sbn
            }
        }
        val adapter = runCatching { methodRowGetEntryAdapter?.invoke(row) }.getOrNull() ?: return null
        return runCatching { methodEntryAdapterGetSbn?.invoke(adapter) as? StatusBarNotification }.getOrNull()
    }

    fun isExpandedNotifMedia(sbn: StatusBarNotification): Boolean {
        if (expandedNotifClass?.isInstance(sbn) != true) return false
        return safeGetBoolean(fieldExpandedIsMedia, sbn, false)
    }

    fun isNativeExpandedFocusNotification(sbn: StatusBarNotification): Boolean {
        if (expandedNotifClass?.isInstance(sbn) != true) return false
        if (safeGetBoolean(fieldExpandedIsFocus, sbn, false)) return true
        if (safeGetBoolean(fieldExpandedIsPromotedOngoing, sbn, false)) return true
        return safeGet(fieldExpandedFocusContent, sbn) != null
    }

    fun hasExpandedFocusState(sbn: StatusBarNotification): Boolean {
        if (isNativeExpandedFocusNotification(sbn)) return true
        if (fieldSbnFocusType != null && safeGet(fieldSbnFocusType, sbn) != null) return true
        val notif = sbn.notification
        if (notif != null && fieldNotifFocusType != null && safeGet(fieldNotifFocusType, notif) != null) return true
        return false
    }

    // -------------------------------------------------------------------------
    // Flow / Lazy Internal Helpers
    // -------------------------------------------------------------------------
    private fun unwrapLazy(lazy: Any): Any? {
        if (daggerLazyClass?.isInstance(lazy) == true) {
            return runCatching { methodDaggerLazyGet?.invoke(lazy) }.getOrNull()
        }
        if (kotlinLazyClass?.isInstance(lazy) == true) {
            return runCatching { methodKotlinLazyGetValue?.invoke(lazy) }.getOrNull()
        }
        return null
    }

    private fun readFlowValue(flow: Any?): Any? {
        if (flow == null) return null
        val sfGet = methodStateFlowGetValue
        if (sfGet != null && stateFlowClass?.isInstance(flow) == true) {
            return runCatching { sfGet.invoke(flow) }.getOrNull()
        }
        val syncGet = methodSyncStateFlowGetValue
        if (syncGet != null && syncStateFlowClass?.isInstance(flow) == true) {
            return runCatching { syncGet.invoke(flow) }.getOrNull()
        }
        val delegateField = getCachedField(delegateFieldCache, flow.javaClass, "\$\$delegate_0")
        val target = delegateField?.let { safeGet(it, flow) } ?: flow
        if (sfGet != null && stateFlowClass?.isInstance(target) == true) {
            return runCatching { sfGet.invoke(target) }.getOrNull()
        }
        if (syncGet != null && syncStateFlowClass?.isInstance(target) == true) {
            return runCatching { syncGet.invoke(target) }.getOrNull()
        }
        val fallbackGetValue = getCachedMethod(getValueMethodCache, target.javaClass, "getValue") ?: return null
        return runCatching { fallbackGetValue.invoke(target) }.getOrNull()
    }

    private fun getCachedField(cache: ConcurrentHashMap<Class<*>, Any>, clazz: Class<*>, name: String): Field? {
        val cached = cache[clazz]
        if (cached != null) return cached as? Field
        val field = findFieldOrNull(clazz, name)
        cache[clazz] = field ?: MISSING
        return field
    }

    private fun getCachedMethod(cache: ConcurrentHashMap<Class<*>, Any>, clazz: Class<*>, name: String): Method? {
        val cached = cache[clazz]
        if (cached != null) return cached as? Method
        val method = findMethodOrNull(clazz, name)
        cache[clazz] = method ?: MISSING
        return method
    }

    private fun safeGet(field: Field?, target: Any): Any? =
        if (field == null) null else runCatching { field.get(target) }.getOrNull()

    private fun safeGetFloat(field: Field?, target: Any, fallback: Float): Float =
        if (field == null) fallback else runCatching { field.getFloat(target) }.getOrDefault(fallback)

    private fun safeGetInt(field: Field?, target: Any, fallback: Int): Int =
        if (field == null) fallback else runCatching { field.getInt(target) }.getOrDefault(fallback)

    private fun safeGetBoolean(field: Field?, target: Any, fallback: Boolean): Boolean =
        if (field == null) fallback else runCatching { field.getBoolean(target) }.getOrDefault(fallback)

    private fun findClassOrNull(name: String): Class<*>? =
        runCatching { Class.forName(name, false, classLoader) }.getOrNull()

    private fun findFieldOrNull(clazz: Class<*>?, name: String): Field? {
        var cur = clazz
        while (cur != null && cur != Any::class.java) {
            val found = runCatching { cur.getDeclaredField(name) }.getOrNull()
            if (found != null) {
                found.isAccessible = true
                return found
            }
            cur = cur.superclass
        }
        return null
    }

    private fun findMethodOrNull(clazz: Class<*>?, name: String, vararg params: Class<*>?): Method? {
        if (clazz == null || params.any { it == null }) return null
        val nonNullParams = Array<Class<*>>(params.size) { params[it]!! }
        var cur: Class<*>? = clazz
        while (cur != null && cur != Any::class.java) {
            val found = runCatching { cur.getDeclaredMethod(name, *nonNullParams) }.getOrNull()
            if (found != null) {
                found.isAccessible = true
                return found
            }
            cur = cur.superclass
        }
        return runCatching { clazz.getMethod(name, *nonNullParams) }.getOrNull()
    }

    private companion object {
        val MISSING = Any()
    }
}
