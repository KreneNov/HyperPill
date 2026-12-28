package io.github.hyperpill.focus

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.Chronometer
import android.widget.TextView
import io.github.hyperpill.hook.SystemUiReflectionCache
import io.github.hyperpill.model.FocusAction
import io.github.hyperpill.model.PillCard
import io.github.hyperpill.ui.renderDrawableToScaledBitmap
import io.github.hyperpill.util.HyperLogger
import io.github.hyperpill.util.PerfWatch
import org.json.JSONArray
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Event-driven extractor for HyperOS Focus Notifications & Live Ongoing items
 * (Stopwatch, Screen Recorder, Timer, etc.) grounded on real Xiaomi 14 dumpsys output.
 *
 * Never called per-frame: invoked only on notification add/remove/update or stack/keyguard flips.
 */
class FocusNotificationExtractor(
    private val refl: SystemUiReflectionCache
) {
    class ExtractionResult(
        val items: List<PillCard.FocusItem>,
        val matchedRows: List<WeakReference<View>>,
        val hasUnboundChronometer: Boolean = false,
        val matchedKeys: Set<String> = emptySet(),
        val promotedNonFocusCount: Int = 0,
        val hasPendingActionBind: Boolean = false
    )

    private data class AppMeta(val label: String, val iconResId: Int)
    private data class BuiltFocusItem(
        val item: PillCard.FocusItem,
        val unboundChrono: Boolean,
        val pendingActionBind: Boolean
    )
    private data class CandidateIntentAction(
        val title: String,
        val keyHint: String,
        val actionIntent: PendingIntent,
        val source: String
    )
    private enum class ActionTimerSignal {
        RUNNING, // Explicit Pause / Tạm dừng action detected
        PAUSED,  // Explicit Resume / Continue / Start / Tiếp tục / Bắt đầu / Play action detected
        UNKNOWN
    }

    private data class ChronoReading(
        val base: Long,
        val displayedMs: Long,
        val isCountDown: Boolean,
        val lastProgressedAtElapsedMs: Long
    )

    private data class ChronoInfo(
        val valid: Boolean,
        val baseElapsed: Long,
        val isCountDown: Boolean,
        val fromView: Boolean,
        val source: String,
        val unboundChrono: Boolean,
        val isRunning: Boolean = true,
        val pausedText: String? = null
    )

    private val appMetaCache = LruCache<String, AppMeta>(64)
    private val packageContexts = HashMap<String, Context>()
    private val iconBitmapCache = LruCache<String, Bitmap>(64)
    private val iconDrawableCache = LruCache<String, BitmapDrawable>(64)
    private val resEntryNameCache = HashMap<Int, String>()
    private val actionIconResNameCache = LruCache<String, String>(64)
    private val rowChronometerCache = WeakHashMap<View, WeakReference<Chronometer>>()
    private val lastLoggedChronoByKey = HashMap<String, Pair<String, Long>>()
    private val lastLoggedActionByKey = HashMap<String, String>()
    private val lastValidStaticTimeByKey = HashMap<String, String>()
    private val lastChronoReadingByKey = HashMap<String, ChronoReading>()
    private val lastSyncedLiveBaseByKey: MutableMap<String, Pair<Long, Long>> = HashMap()
    private val runtimeExemptFocusKeys = HashSet<String>()
    private var previousItemsByKey = HashMap<String, PillCard.FocusItem>()

    private var lastStackSignature: Long = 0L
    private var hasValidSignature: Boolean = false
    private var lastExtractionResult: ExtractionResult? = null

    fun extractFromStack(
        stackView: ViewGroup,
        sysuiContext: Context,
        isSettledNumberState: Boolean = false
    ): ExtractionResult = PerfWatch.measure("FocusExtractor.extractFromStack") {
        val collectStartNs = PerfWatch.startStep()
        val iconStartNs = PerfWatch.currentLoadIconNs()
        val childCount = stackView.childCount
        val signature = computeStackSignature(stackView, childCount, isSettledNumberState)
        val cached = lastExtractionResult
        if (hasValidSignature &&
            signature == lastStackSignature &&
            cached != null &&
            !cached.hasUnboundChronometer &&
            !cached.hasPendingActionBind &&
            cached.matchedRows.all { it.get()?.isAttachedToWindow == true } &&
            cached.items.all { item ->
                val bmp = item.smallIconBitmap
                bmp == null || !bmp.isRecycled
            }
        ) {
            PerfWatch.finishCollectRows(collectStartNs, iconStartNs)
            return@measure cached
        }

        val items = ArrayList<PillCard.FocusItem>()
        val rows = ArrayList<WeakReference<View>>()
        val nextByKey = HashMap<String, PillCard.FocusItem>()
        val activeKeys = HashSet<String>()
        val seenStackKeys = HashSet<String>()
        var hasUnboundChrono = false
        var promotedNonFocusCount = 0
        var hasPendingActionBind = false

        for (i in 0 until childCount) {
            val child = stackView.getChildAt(i) ?: continue
            if (!refl.isExpandableRow(child)) continue
            if (refl.isRowRemoved(child) || child.visibility == View.GONE) continue

            val sbn = refl.getSbnFromRow(child) ?: continue
            val key = sbn.key ?: continue
            seenStackKeys.add(key)

            if (!matchesFocusOrLiveOngoing(sbn, row = child, isSettledNumberState = isSettledNumberState)) continue
            if (activeKeys.contains(key)) continue

            val built = buildFocusItem(child, sbn, key, sysuiContext) ?: continue
            activeKeys.add(key)
            items.add(built.item)
            rows.add(WeakReference(child))
            nextByKey[key] = built.item
            if (!runCatching { refl.isNativeExpandedFocusNotification(sbn) }.getOrDefault(false)) {
                promotedNonFocusCount++
            }
            if (built.unboundChrono) {
                hasUnboundChrono = true
            }
            if (built.pendingActionBind) {
                hasPendingActionBind = true
            }
        }
        PerfWatch.finishCollectRows(collectStartNs, iconStartNs)

        previousItemsByKey = nextByKey
        if (runtimeExemptFocusKeys.isNotEmpty()) {
            val it = runtimeExemptFocusKeys.iterator()
            while (it.hasNext()) {
                if (!seenStackKeys.contains(it.next())) {
                    it.remove()
                }
            }
        }
        if (lastValidStaticTimeByKey.isNotEmpty()) {
            val it = lastValidStaticTimeByKey.keys.iterator()
            while (it.hasNext()) {
                if (!seenStackKeys.contains(it.next())) {
                    it.remove()
                }
            }
        }
        if (lastChronoReadingByKey.isNotEmpty()) {
            val it = lastChronoReadingByKey.keys.iterator()
            while (it.hasNext()) {
                if (!seenStackKeys.contains(it.next())) {
                    it.remove()
                }
            }
        }
        // Trim stale chronometer/action log cache entries; keep pre-scaled icon LruCache warm
        if (lastLoggedChronoByKey.isNotEmpty()) {
            val it = lastLoggedChronoByKey.keys.iterator()
            while (it.hasNext()) {
                if (!activeKeys.contains(it.next())) {
                    it.remove()
                }
            }
        }
        if (lastLoggedActionByKey.isNotEmpty()) {
            val it = lastLoggedActionByKey.keys.iterator()
            while (it.hasNext()) {
                if (!activeKeys.contains(it.next())) {
                    it.remove()
                }
            }
        }
        val result = ExtractionResult(items, rows, hasUnboundChrono, activeKeys, promotedNonFocusCount, hasPendingActionBind)
        lastStackSignature = signature
        hasValidSignature = true
        lastExtractionResult = result
        result
    }

    fun onNotificationRemoved(key: String) {
        lastSyncedLiveBaseByKey.remove(key)
    }

    fun clearCaches() {
        previousItemsByKey.clear()
        iconBitmapCache.evictAll()
        iconDrawableCache.evictAll()
        appMetaCache.evictAll()
        resEntryNameCache.clear()
        actionIconResNameCache.evictAll()
        rowChronometerCache.clear()
        lastLoggedChronoByKey.clear()
        lastLoggedActionByKey.clear()
        lastValidStaticTimeByKey.clear()
        lastChronoReadingByKey.clear()
        lastSyncedLiveBaseByKey.clear()
        runtimeExemptFocusKeys.clear()
        lastStackSignature = 0L
        hasValidSignature = false
        lastExtractionResult = null
    }

    private fun computeStackSignature(
        stackView: ViewGroup,
        childCount: Int,
        isSettledNumberState: Boolean
    ): Long {
        var h = FNV_OFFSET
        h = (h xor childCount.toLong()) * FNV_PRIME
        h = (h xor if (isSettledNumberState) 1L else 0L) * FNV_PRIME
        for (i in 0 until childCount) {
            val child = stackView.getChildAt(i) ?: continue
            h = (h xor i.toLong()) * FNV_PRIME
            h = (h xor child.visibility.toLong()) * FNV_PRIME
            if (!refl.isExpandableRow(child)) continue
            if (refl.isRowRemoved(child) || child.visibility == View.GONE) continue
            val sbn = refl.getSbnFromRow(child) ?: continue
            val notif = sbn.notification ?: continue
            val flags = notif.flags
            h = (h xor System.identityHashCode(child).toLong()) * FNV_PRIME
            h = (h xor (sbn.key?.hashCode() ?: 0).toLong()) * FNV_PRIME
            h = (h xor sbn.postTime) * FNV_PRIME
            h = (h xor notif.`when`) * FNV_PRIME
            h = (h xor flags.toLong()) * FNV_PRIME
            h = (h xor System.identityHashCode(notif).toLong()) * FNV_PRIME
            h = (h xor if (refl.isNativeExpandedFocusNotification(sbn)) 1L else 0L) * FNV_PRIME
            if (isSettledNumberState) {
                h = (h xor if (refl.isRowNumStateAlphaHidden(child)) 1L else 0L) * FNV_PRIME
            }
            val actions = notif.actions
            if (actions != null) {
                h = (h xor actions.size.toLong()) * FNV_PRIME
                for (a in actions) {
                    if (a == null) continue
                    h = (h xor (a.title?.toString()?.hashCode() ?: 0).toLong()) * FNV_PRIME
                    val aIcon = a.getIcon()
                    val aIconId = if (aIcon != null && aIcon.type == Icon.TYPE_RESOURCE) {
                        runCatching { aIcon.resId }.getOrDefault(0)
                    } else {
                        0
                    }
                    h = (h xor aIconId.toLong()) * FNV_PRIME
                }
            }
            val extras = notif.extras
            if (extras != null) {
                h = (h xor (extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.hashCode() ?: 0).toLong()) * FNV_PRIME
                h = (h xor (extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.hashCode() ?: 0).toLong()) * FNV_PRIME
                h = (h xor (extras.getCharSequence("miui.focus.ticker")?.toString()?.hashCode() ?: 0).toLong()) * FNV_PRIME
                h = (h xor if (extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false)) 1L else 0L) * FNV_PRIME
                h = (h xor if (extras.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN, false)) 1L else 0L) * FNV_PRIME
            }
            val cachedChrono = rowChronometerCache[child]?.get()
            if (cachedChrono != null && cachedChrono.isAttachedToWindow) {
                h = (h xor when (refl.isChronometerStarted(cachedChrono)) {
                    true -> 2L
                    false -> 1L
                    null -> 0L
                }) * FNV_PRIME
                h = (h xor cachedChrono.base) * FNV_PRIME
                h = (h xor (cachedChrono.text?.toString()?.hashCode() ?: 0).toLong()) * FNV_PRIME
            }
        }
        return h
    }

    internal fun matchesFocusOrLiveOngoing(sbn: StatusBarNotification): Boolean =
        matchesFocusOrLiveOngoing(sbn, row = null, isSettledNumberState = false)

    internal fun matchesFocusOrLiveOngoing(
        sbn: StatusBarNotification,
        row: View?,
        isSettledNumberState: Boolean
    ): Boolean {
        val notif = sbn.notification ?: return false
        val pkg = sbn.packageName.orEmpty()
        if (pkg.isBlank() || pkg == SELF_PACKAGE) return false
        val flags = notif.flags
        val extras = notif.extras

        // Exclude media playback notifications (handled by MediaSessionTracker card)
        if (refl.isExpandedNotifMedia(sbn)) return false
        if (notif.category == Notification.CATEGORY_TRANSPORT) return false
        if (extras != null &&
            (extras.containsKey(Notification.EXTRA_MEDIA_SESSION) ||
                extras.containsKey("miui.focus.param.media"))
        ) {
            return false
        }

        // Ground truth requirement: MUST NOT be group summary
        if ((flags and Notification.FLAG_GROUP_SUMMARY) != 0) return false

        val isNativeFocus = runCatching { refl.isNativeExpandedFocusNotification(sbn) }.getOrDefault(false)
        val hasFocusField = isNativeFocus || runCatching { refl.hasExpandedFocusState(sbn) }.getOrDefault(false)
        val hasMiuiFocusKey = extras != null && runCatching {
            val keys = extras.keySet()
            var matched = false
            if (keys != null) {
                for (k in keys) {
                    if (k != null && k.startsWith("miui.focus")) {
                        matched = true
                        break
                    }
                }
            }
            matched
        }.getOrDefault(false)

        val isOngoing = (flags and Notification.FLAG_ONGOING_EVENT) != 0
        val isAutoCancel = (flags and Notification.FLAG_AUTO_CANCEL) != 0

        // Native HyperOS Focus / Promoted Ongoing (captures Flashlight etc. even when FLAG_ONGOING_EVENT == 0)
        if (isNativeFocus) return true
        if ((hasMiuiFocusKey || hasFocusField) && (isOngoing || !isAutoCancel)) return true

        // Remaining rules require ongoing non-auto-cancel notifications
        if (!isOngoing || isAutoCancel) return false

        if (extras?.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false) == true) return true
        if (isSystemHardwareOrLiveOngoing(sbn, notif, extras)) return true

        // Dynamically detect any ongoing row that HyperOS exempts from SHOW_NUMBER collapse
        if (row != null &&
            isSettledNumberState &&
            row.isAttachedToWindow &&
            row.visibility == View.VISIBLE &&
            !refl.isRowNumStateAlphaHidden(row)
        ) {
            sbn.key?.let { runtimeExemptFocusKeys.add(it) }
            return true
        }
        val key = sbn.key
        if (key != null && runtimeExemptFocusKeys.contains(key)) {
            return true
        }
        return false
    }

    private fun isSystemHardwareOrLiveOngoing(
        sbn: StatusBarNotification,
        notif: Notification,
        extras: Bundle?
    ): Boolean {
        val pkg = sbn.packageName.orEmpty().lowercase(Locale.ROOT)
        val title = (
            extras?.getCharSequence(Notification.EXTRA_TITLE)
                ?: extras?.getCharSequence(Notification.EXTRA_TITLE_BIG)
                ?: extras?.getCharSequence("miui.focus.ticker")
            )?.toString().orEmpty().lowercase(Locale.ROOT)
        val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty().lowercase(Locale.ROOT)
        val channelId = notif.channelId.orEmpty().lowercase(Locale.ROOT)
        val tag = sbn.tag.orEmpty().lowercase(Locale.ROOT)
        val combined = "$title $channelId $tag"

        val looksLikeUsbOrNoise = combined.contains("usb") ||
            text.contains("usb") ||
            combined.contains("adb") ||
            combined.contains("debug") ||
            combined.contains("gỡ lỗi") ||
            combined.contains("charging") ||
            combined.contains("file transfer") ||
            combined.contains("input method") ||
            combined.contains("keyboard")

        if (notif.category == Notification.CATEGORY_CALL) return true

        if (combined.contains("flashlight") ||
            combined.contains("torch") ||
            combined.contains("đèn pin") ||
            combined.contains("hotspot") ||
            combined.contains("điểm phát sóng") ||
            combined.contains("tether") ||
            combined.contains("screenrecord") ||
            combined.contains("screen_record") ||
            combined.contains("screen record") ||
            combined.contains("ghi màn hình") ||
            combined.contains("quay màn hình") ||
            combined.contains("screen cast") ||
            combined.contains("wireless display") ||
            combined.contains("truyền màn hình") ||
            combined.contains("screen sharing") ||
            combined.contains("chia sẻ màn hình") ||
            combined.contains("casting")
        ) {
            return true
        }

        if (combined.contains("cast") &&
            !combined.contains("podcast") &&
            !combined.contains("forecast") &&
            !combined.contains("broadcast") &&
            !looksLikeUsbOrNoise
        ) {
            return true
        }

        if (isSystemLivePkg(pkg) &&
            !looksLikeUsbOrNoise &&
            (combined.contains("call") || combined.contains("cuộc gọi"))
        ) {
            return true
        }

        val isCoreSystemPkg = pkg == "com.android.systemui" ||
            pkg == "android" ||
            pkg == "miui.systemui.plugin"
        if (isCoreSystemPkg && !looksLikeUsbOrNoise) {
            val actions = collectCandidateIntentActions(notif, extras)
            val hasToggleOffAction = actions.any { action ->
                isStopOrTurnOffLabel(action.title) || isStopOrTurnOffLabel(action.keyHint)
            }
            if (hasToggleOffAction) return true
        }
        return false
    }

    private fun isSystemLivePkg(pkg: String): Boolean =
        pkg == "com.android.systemui" ||
            pkg == "android" ||
            pkg == "miui.systemui.plugin" ||
            pkg == "com.android.incallui" ||
            pkg == "com.android.phone" ||
            pkg == "com.android.server.telecom"

    private fun buildFocusItem(
        row: View,
        sbn: StatusBarNotification,
        key: String,
        sysuiContext: Context
    ): BuiltFocusItem? {
        val notif = sbn.notification ?: return null
        val extras = notif.extras
        val pkg = sbn.packageName.orEmpty()
        val meta = resolveAppMeta(sysuiContext, pkg)
        val appLabel = meta.label

        val rawTitle = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()
        val rawTicker = extras?.getCharSequence("miui.focus.ticker")?.toString()?.trim()
        val title = when {
            !rawTitle.isNullOrBlank() -> rawTitle
            !rawTicker.isNullOrBlank() -> rawTicker
            appLabel.isNotBlank() -> appLabel
            else -> pkg
        }
        val shortLabel = resolveShortFocusLabel(pkg, rawTitle ?: rawTicker, appLabel)

        // Blank whitespace text (e.g. DeskClock " ") collapses to "" and hides subtitle
        val subtitle = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()

        val whenMs = notif.`when`
        val wantsChrono = extras?.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false) == true
        val prev = previousItemsByKey[key]
        val chrono = resolveChronometer(row, pkg, key, notif, extras, wantsChrono, whenMs, prev, sysuiContext)

        val isFlashlight = isFlashlightNotification(pkg, title, subtitle, shortLabel, notif, sbn)
        val smallIconPair = loadSmallIconPairCached(sysuiContext, pkg, notif.smallIcon, meta.iconResId)
        val intentChoice = selectPrimaryFocusAction(notif, extras, isFlashlight)
        val primaryAction: FocusAction?
        val resolvedSource: String
        if (intentChoice != null) {
            primaryAction = intentChoice.first
            resolvedSource = intentChoice.second
        } else {
            val viewAction = findActionViewInRow(row, isFlashlight)
            primaryAction = viewAction
            resolvedSource = if (viewAction != null) "rowView" else "none"
        }

        if (isFlashlight || primaryAction != null) {
            logActionIfChanged(key, pkg, isFlashlight, notif, extras, resolvedSource, primaryAction)
        }

        val item = PillCard.FocusItem(
            key = key,
            packageName = pkg,
            smallIcon = smallIconPair?.second,
            title = title,
            subtitle = subtitle,
            shortLabel = shortLabel,
            showChronometer = chrono.valid,
            chronometerBaseElapsed = chrono.baseElapsed,
            whenMs = whenMs,
            isCountDown = chrono.isCountDown,
            chronometerFromView = chrono.fromView,
            contentIntent = notif.contentIntent,
            primaryAction = primaryAction,
            smallIconBitmap = smallIconPair?.first,
            isChronometerRunning = chrono.isRunning,
            pausedChronometerText = chrono.pausedText
        )
        return BuiltFocusItem(
            item = item,
            unboundChrono = chrono.unboundChrono,
            pendingActionBind = isFlashlight && primaryAction == null
        )
    }

    private fun resolveChronometer(
        row: View,
        pkg: String,
        key: String,
        notif: Notification,
        extras: Bundle?,
        wantsChrono: Boolean,
        whenMs: Long,
        prev: PillCard.FocusItem?,
        sysuiContext: Context
    ): ChronoInfo {
        val checkView = wantsChrono ||
            pkg == "com.android.deskclock" ||
            pkg == "com.miui.screenrecorder" ||
            pkg == "com.android.soundrecorder"
        if (!checkView) {
            return ChronoInfo(
                valid = false,
                baseElapsed = 0L,
                isCountDown = false,
                fromView = false,
                source = "none",
                unboundChrono = false
            )
        }

        val actionSignal = detectActionTimerSignal(row, notif, extras, sysuiContext, pkg)
        val hasPauseAction = actionSignal == ActionTimerSignal.RUNNING
        val hasResumeAction = actionSignal == ActionTimerSignal.PAUSED

        val foundChrono = findChronometerInRow(row)
        if (foundChrono != null) {
            val rawBase = foundChrono.base
            val countDown = foundChrono.isCountDown
            val rawText = foundChrono.text?.toString()?.trim().orEmpty()
            val isRawPlaceholder = isPlaceholderTimeText(rawText)
            val displayedMs = if (!isRawPlaceholder) parseChronometerTextToMs(rawText) else null
            val started = refl.isChronometerStarted(foundChrono) // strictly mStarted, never mRunning
            val nowElapsed = SystemClock.elapsedRealtime()
            val isRecorder = isRecorderNotification(pkg, extras)

            val prevReading = lastChronoReadingByKey[key]
            val sameBaseAndDir = prevReading != null &&
                prevReading.base == rawBase &&
                prevReading.isCountDown == countDown
            val progressedNow = sameBaseAndDir && displayedMs != null && (
                if (countDown) displayedMs < prevReading!!.displayedMs
                else displayedMs > prevReading!!.displayedMs
            )
            val recentlyProgressed = sameBaseAndDir &&
                displayedMs != null &&
                displayedMs == prevReading!!.displayedMs &&
                prevReading.lastProgressedAtElapsedMs > 0L &&
                (nowElapsed - prevReading.lastProgressedAtElapsedMs) <= 1800L
            val hasTimeProgressed = progressedNow || recentlyProgressed

            if (displayedMs != null) {
                val nextLastProgressedAt = when {
                    hasResumeAction -> 0L
                    progressedNow -> nowElapsed
                    sameBaseAndDir && displayedMs == prevReading!!.displayedMs -> prevReading.lastProgressedAtElapsedMs
                    else -> 0L
                }
                lastChronoReadingByKey[key] = ChronoReading(
                    base = rawBase,
                    displayedMs = displayedMs,
                    isCountDown = countDown,
                    lastProgressedAtElapsedMs = nextLastProgressedAt
                )
            }

            val isRunning = when {
                // Priority 1: Definitive RUNNING signals
                isRecorder && !hasResumeAction -> true
                hasPauseAction -> true
                !hasResumeAction && hasTimeProgressed -> true
                started == true && !hasResumeAction -> true

                // Priority 2: Definitive PAUSED signals
                hasResumeAction -> false
                started == false -> false

                // Safe fallback when mStarted reflection failed (null) & no explicit pause signal
                else -> wantsChrono || prev?.isChronometerRunning != false
            }

            if (!isRunning) {
                val (staticText, hasValidTime) = resolvePausedStaticTimeText(key, rawText, extras, prev)
                logChronoIfChanged(key, pkg, "view:paused[$staticText]", rawBase, countDown)
                return ChronoInfo(
                    valid = true,
                    baseElapsed = rawBase,
                    isCountDown = countDown,
                    fromView = true,
                    source = "view:paused",
                    unboundChrono = isRawPlaceholder || !hasValidTime,
                    isRunning = false,
                    pausedText = staticText
                )
            }

            val liveReason = when {
                isRecorder && !hasResumeAction -> "recorder"
                hasPauseAction -> "action"
                !hasResumeAction && hasTimeProgressed -> "progressed"
                started == true && !hasResumeAction -> "started"
                else -> "fallback"
            }

            val effectiveBase: Long
            val sourceTag: String
            if (!isRawPlaceholder && displayedMs != null) {
                extractTimerToken(rawText)?.takeIf { isValidStaticTimeText(it) }?.let {
                    lastValidStaticTimeByKey[key] = it
                }
                val rawDurationMs = if (countDown) (rawBase - nowElapsed) else (nowElapsed - rawBase)
                val correctedBase = if (abs(rawDurationMs - displayedMs) > 2000L) {
                    val anchorBase = if (prev != null &&
                        prev.showChronometer &&
                        prev.isChronometerRunning &&
                        prev.isCountDown == countDown
                    ) {
                        prev.chronometerBaseElapsed
                    } else {
                        lastSyncedLiveBaseByKey[key]?.takeIf { it.first == rawBase }?.second
                    }
                    val anchorDelta = if (anchorBase != null) {
                        val anchorDurationMs = if (countDown) (anchorBase - nowElapsed) else (nowElapsed - anchorBase)
                        abs(anchorDurationMs - displayedMs)
                    } else {
                        Long.MAX_VALUE
                    }
                    if (anchorBase != null && anchorDelta <= 1500L) {
                        anchorBase
                    } else if (countDown) {
                        nowElapsed + displayedMs
                    } else {
                        nowElapsed - displayedMs
                    }
                } else {
                    rawBase
                }
                if (lastSyncedLiveBaseByKey.size > 64 && !lastSyncedLiveBaseByKey.containsKey(key)) {
                    val it = lastSyncedLiveBaseByKey.keys.iterator()
                    if (it.hasNext()) {
                        it.next()
                        it.remove()
                    }
                }
                lastSyncedLiveBaseByKey[key] = rawBase to correctedBase
                effectiveBase = correctedBase
                sourceTag = if (effectiveBase != rawBase) {
                    "view:live[$liveReason:synced]"
                } else {
                    "view:live[$liveReason]"
                }
            } else {
                val cachedPair = lastSyncedLiveBaseByKey[key]
                if (cachedPair != null && cachedPair.first == rawBase) {
                    effectiveBase = cachedPair.second
                    sourceTag = "view:live[$liveReason:cached]"
                } else {
                    effectiveBase = rawBase
                    sourceTag = "view:live[$liveReason]"
                }
            }
            logChronoIfChanged(key, pkg, sourceTag, effectiveBase, countDown)
            return ChronoInfo(
                valid = true,
                baseElapsed = effectiveBase,
                isCountDown = countDown,
                fromView = true,
                source = sourceTag,
                unboundChrono = isRawPlaceholder,
                isRunning = true,
                pausedText = null
            )
        }

        if (!wantsChrono) {
            return ChronoInfo(
                valid = false,
                baseElapsed = 0L,
                isCountDown = false,
                fromView = false,
                source = "none",
                unboundChrono = false
            )
        }

        val defaultCountDown = extras?.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN, false) == true
        val focusChrono = extractChronometerFromMiuiFocus(extras, defaultCountDown)
        if (focusChrono != null) {
            if (hasResumeAction) {
                val (staticText, _) = resolvePausedStaticTimeText(key, null, extras, prev)
                logChronoIfChanged(key, pkg, "miui.focus:paused[$staticText]", focusChrono.first, focusChrono.second)
                return ChronoInfo(
                    valid = true,
                    baseElapsed = focusChrono.first,
                    isCountDown = focusChrono.second,
                    fromView = false,
                    source = "miui.focus:paused",
                    unboundChrono = true,
                    isRunning = false,
                    pausedText = staticText
                )
            }
            logChronoIfChanged(key, pkg, "miui.focus", focusChrono.first, focusChrono.second)
            return ChronoInfo(
                valid = true,
                baseElapsed = focusChrono.first,
                isCountDown = focusChrono.second,
                fromView = false,
                source = "miui.focus",
                unboundChrono = true,
                isRunning = true
            )
        }

        if (whenMs > 0L) {
            val base = if (prev != null &&
                prev.showChronometer &&
                !prev.chronometerFromView &&
                abs(prev.whenMs - whenMs) <= 500L
            ) {
                prev.chronometerBaseElapsed
            } else {
                SystemClock.elapsedRealtime() - (System.currentTimeMillis() - whenMs)
            }
            if (hasResumeAction) {
                val (staticText, _) = resolvePausedStaticTimeText(key, null, extras, prev)
                logChronoIfChanged(key, pkg, "when:paused[$staticText]", base, defaultCountDown)
                return ChronoInfo(
                    valid = true,
                    baseElapsed = base,
                    isCountDown = defaultCountDown,
                    fromView = false,
                    source = "when:paused",
                    unboundChrono = true,
                    isRunning = false,
                    pausedText = staticText
                )
            }
            logChronoIfChanged(key, pkg, "when", base, defaultCountDown)
            return ChronoInfo(
                valid = true,
                baseElapsed = base,
                isCountDown = defaultCountDown,
                fromView = false,
                source = "when",
                unboundChrono = true,
                isRunning = true
            )
        }

        return ChronoInfo(
            valid = false,
            baseElapsed = 0L,
            isCountDown = false,
            fromView = false,
            source = "none",
            unboundChrono = true
        )
    }

    /**
     * Bounded iterative BFS inside an ExpandableNotificationRow (cached per row in a WeakHashMap,
     * NEVER called per-frame) to read the real Chronometer widget bound by the app.
     */
    private fun findChronometerInRow(row: View): Chronometer? {
        val cached = rowChronometerCache[row]?.get()
        if (cached != null &&
            cached.isAttachedToWindow &&
            cached.visibility != View.GONE &&
            isDescendantOf(cached, row)
        ) {
            return cached
        }
        val found = runCatching {
            val queue = ArrayDeque<View>()
            queue.addLast(row)
            var visited = 0
            val maxVisited = 128

            var bestVisibleWithColon: Chronometer? = null
            var bestVisibleAny: Chronometer? = null
            var bestAny: Chronometer? = null

            while (queue.isNotEmpty() && visited < maxVisited) {
                val cur = queue.removeFirst()
                visited++
                if (cur is Chronometer && cur.base >= 0L) {
                    val visibleChain = isVisibleUpToRoot(cur, row)
                    val hasColon = cur.text?.contains(':') == true
                    if (visibleChain && hasColon) {
                        if (bestVisibleWithColon == null || cur.base > bestVisibleWithColon.base) {
                            bestVisibleWithColon = cur
                        }
                    } else if (visibleChain) {
                        if (bestVisibleAny == null || cur.base > bestVisibleAny.base) {
                            bestVisibleAny = cur
                        }
                    } else if (bestAny == null || cur.base > bestAny.base) {
                        bestAny = cur
                    }
                }
                if (cur is ViewGroup) {
                    val count = cur.childCount
                    for (i in 0 until count) {
                        val child = cur.getChildAt(i) ?: continue
                        if (child.visibility == View.GONE) continue
                        queue.addLast(child)
                    }
                }
            }
            bestVisibleWithColon ?: bestVisibleAny ?: bestAny
        }.getOrNull()
        if (found != null) {
            rowChronometerCache[row] = WeakReference(found)
        }
        return found
    }

    private fun isDescendantOf(view: View, root: View): Boolean {
        var cur: View? = view
        while (cur != null) {
            if (cur === root) return true
            cur = cur.parent as? View
        }
        return false
    }

    private fun isVisibleUpToRoot(view: View, root: View): Boolean {
        var cur: View? = view
        while (cur != null) {
            if (cur.visibility != View.VISIBLE) return false
            if (cur === root) return true
            cur = cur.parent as? View
        }
        return false
    }

    private fun extractChronometerFromMiuiFocus(
        extras: Bundle?,
        defaultCountDown: Boolean
    ): Pair<Long, Boolean>? {
        if (extras == null) return null
        return runCatching {
            val directBase = extras.getLong("miui.focus.chronometerBase", 0L)
            if (directBase > 0L) {
                return@runCatching directBase to defaultCountDown
            }
            val directTimerWhen = extras.getLong("miui.focus.timerWhen", 0L)
            if (directTimerWhen > 1_000_000_000_000L) {
                val base = SystemClock.elapsedRealtime() - (System.currentTimeMillis() - directTimerWhen)
                return@runCatching base to defaultCountDown
            }
            val paramStr = extras.getString("miui.focus.param") ?: return@runCatching null
            if (!paramStr.contains("timerWhen")) return@runCatching null
            val root = JSONObject(paramStr)
            findTimerWhenInJson(root, 0, defaultCountDown)
        }.getOrNull()
    }

    private fun findTimerWhenInJson(
        node: Any?,
        depth: Int,
        defaultCountDown: Boolean
    ): Pair<Long, Boolean>? {
        if (node == null || depth > 4) return null
        when (node) {
            is JSONObject -> {
                if (node.has("timerWhen")) {
                    val timerWhen = node.optLong("timerWhen", 0L)
                    if (timerWhen > 1_000_000_000_000L) {
                        val timerType = if (node.has("timerType")) node.optInt("timerType", Int.MIN_VALUE) else Int.MIN_VALUE
                        val countDown = if (timerType != Int.MIN_VALUE) {
                            timerType == -1 || timerType == 2
                        } else {
                            defaultCountDown
                        }
                        val base = SystemClock.elapsedRealtime() - (System.currentTimeMillis() - timerWhen)
                        return base to countDown
                    }
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val k = keys.next() ?: continue
                    val found = findTimerWhenInJson(node.opt(k), depth + 1, defaultCountDown)
                    if (found != null) return found
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    val found = findTimerWhenInJson(node.opt(i), depth + 1, defaultCountDown)
                    if (found != null) return found
                }
            }
        }
        return null
    }

    private fun logChronoIfChanged(
        key: String,
        pkg: String,
        source: String,
        baseElapsed: Long,
        isCountDown: Boolean
    ) {
        if (!HyperLogger.VERBOSE_DIAGNOSTIC_LOG) return
        val prev = lastLoggedChronoByKey[key]
        if (prev == null || prev.first != source || abs(prev.second - baseElapsed) > 2000L) {
            lastLoggedChronoByKey[key] = source to baseElapsed
            HyperLogger.i("Focus chrono [$pkg]: source=$source base=$baseElapsed countDown=$isCountDown")
        }
    }

    private fun resolveShortFocusLabel(pkg: String, rawTitle: String?, appLabel: String): String {
        val title = rawTitle?.trim().orEmpty()
        val lower = title.lowercase(Locale.ROOT)
        if (pkg == "com.miui.screenrecorder" ||
            lower.contains("screen record") ||
            lower.contains("recording screen") ||
            lower.contains("ghi màn hình") ||
            lower.contains("quay màn hình")
        ) {
            return "Recording"
        }
        if (pkg == "com.android.deskclock") {
            return when {
                lower.contains("timer") || lower.contains("hẹn giờ") || lower.contains("đếm ngược") -> "Timer"
                lower.contains("stopwatch") || lower.contains("bấm giờ") -> "Stopwatch"
                title.isNotBlank() && title.length <= 12 -> title
                else -> "Stopwatch"
            }
        }
        if (pkg == "com.android.soundrecorder") {
            return "Recorder"
        }
        when {
            lower.contains("đèn pin") -> return "Đèn pin"
            lower.contains("flashlight") || lower.contains("torch") -> return "Flashlight"
            lower.contains("điểm phát sóng") -> return "Phát sóng"
            lower.contains("hotspot") -> return "Hotspot"
            lower.contains("truyền màn hình") -> return "Truyền MH"
            lower.contains("screen cast") || lower.contains("wireless display") || lower.contains("casting") -> return "Cast"
        }
        val isCoreSystemPkg = pkg == "com.android.systemui" ||
            pkg == "android" ||
            pkg == "miui.systemui.plugin"
        if (isCoreSystemPkg && title.isNotBlank()) {
            return if (title.length <= 14) title else title.take(14)
        }
        return when {
            title.isNotBlank() && title.length <= 14 -> title
            appLabel.isNotBlank() && appLabel.length <= 14 -> appLabel
            title.isNotBlank() -> title.take(14)
            appLabel.isNotBlank() -> appLabel.take(14)
            else -> pkg
        }
    }

    private fun isFlashlightNotification(
        pkg: String,
        title: String,
        subtitle: String,
        shortLabel: String,
        notif: Notification,
        sbn: StatusBarNotification
    ): Boolean {
        val combined = buildString {
            append(title.lowercase(Locale.ROOT)).append(' ')
            append(subtitle.lowercase(Locale.ROOT)).append(' ')
            append(shortLabel.lowercase(Locale.ROOT)).append(' ')
            append(notif.channelId.orEmpty().lowercase(Locale.ROOT)).append(' ')
            append(sbn.tag.orEmpty().lowercase(Locale.ROOT)).append(' ')
            append(sbn.key.orEmpty().lowercase(Locale.ROOT))
        }
        return combined.contains("flashlight") ||
            combined.contains("torch") ||
            combined.contains("đèn pin") ||
            (pkg == "com.android.systemui" && combined.contains("đèn"))
    }

    private fun isStopOrTurnOffLabel(raw: String): Boolean {
        val t = raw.lowercase(Locale.ROOT).trim()
        if (t.isEmpty()) return false
        return t.contains("turn off") || t.contains("tắt") ||
            t.contains("stop") || t.contains("dừng") ||
            t.contains("kết thúc") || t.contains("cancel") || t.contains("hủy") ||
            t.contains("disconnect") || t.contains("ngắt") ||
            t.contains("close") || t.contains("đóng") ||
            OFF_OR_END_WORD_REGEX.containsMatchIn(t)
    }

    private fun isPauseLabel(raw: String): Boolean {
        val t = raw.lowercase(Locale.ROOT).trim()
        if (t.isEmpty()) return false
        if (t.contains("đã tạm dừng") || t.contains("đang tạm dừng")) return false
        return t.contains("tạm dừng") || PAUSE_WORD_REGEX.containsMatchIn(t)
    }

    private fun isPauseIconOrHint(raw: String): Boolean {
        val t = raw.lowercase(Locale.ROOT).trim()
        if (t.isEmpty()) return false
        return PAUSE_WORD_REGEX.containsMatchIn(t)
    }

    private fun isResumeIconOrHint(raw: String): Boolean {
        val t = raw.lowercase(Locale.ROOT).trim()
        if (t.isEmpty()) return false
        if (t.contains("restart")) return false
        return RESUME_OR_PLAY_ICON_REGEX.containsMatchIn(t)
    }

    private fun isRecorderNotification(pkg: String, extras: Bundle?): Boolean {
        val p = pkg.lowercase(Locale.ROOT)
        if (p == "com.miui.screenrecorder" ||
            p == "com.android.soundrecorder" ||
            p == "com.miui.soundrecorder" ||
            p.contains("screenrecord") ||
            p.contains("soundrecord")
        ) {
            return true
        }
        val title = (
            extras?.getCharSequence(Notification.EXTRA_TITLE)
                ?: extras?.getCharSequence("miui.focus.ticker")
            )?.toString().orEmpty().lowercase(Locale.ROOT)
        return title.contains("screen record") ||
            title.contains("recording screen") ||
            title.contains("ghi màn hình") ||
            title.contains("quay màn hình")
    }

    private fun isResumeOrStartLabel(raw: String): Boolean {
        val t = raw.lowercase(Locale.ROOT).trim()
        if (t.isEmpty()) return false
        if (t.contains("restart") || t.contains("khởi động lại")) return false
        return t.contains("resume") ||
            t.contains("continue") ||
            t.contains("tiếp tục") ||
            t.contains("bắt đầu") ||
            t.contains("chạy tiếp") ||
            t.contains("▶") ||
            START_OR_PLAY_WORD_REGEX.containsMatchIn(t)
    }

    private fun detectActionTimerSignal(
        row: View,
        notif: Notification,
        extras: Bundle?,
        sysuiContext: Context,
        pkg: String
    ): ActionTimerSignal {
        val tier1 = inspectNotificationActions(notif.actions, sysuiContext, pkg)
        if (tier1 != ActionTimerSignal.UNKNOWN) return tier1

        val tier2 = inspectRowActionTimerSignal(row)
        if (tier2 != ActionTimerSignal.UNKNOWN) return tier2

        return inspectMiuiFocusActions(extras, sysuiContext, pkg)
    }

    private fun inspectNotificationActions(
        actions: Array<out Notification.Action?>?,
        sysuiContext: Context,
        pkg: String
    ): ActionTimerSignal {
        if (actions.isNullOrEmpty()) return ActionTimerSignal.UNKNOWN
        var hasPause = false
        var hasResume = false
        for (action in actions) {
            if (action == null) continue
            val title = action.title?.toString()?.trim().orEmpty()
            when {
                isPauseLabel(title) -> hasPause = true
                isStopOrTurnOffLabel(title) -> continue
                isResumeOrStartLabel(title) -> hasResume = true
                else -> {
                    val icon = action.getIcon() ?: continue
                    if (icon.type != Icon.TYPE_RESOURCE) continue
                    val resId = runCatching { icon.resId }.getOrDefault(0)
                    if (resId == 0) continue
                    val iconName = resolveActionIconResName(sysuiContext, pkg, resId)
                    if (isPauseIconOrHint(iconName)) {
                        hasPause = true
                    } else if (isResumeIconOrHint(iconName)) {
                        hasResume = true
                    }
                }
            }
        }
        return when {
            hasPause && !hasResume -> ActionTimerSignal.RUNNING
            hasResume && !hasPause -> ActionTimerSignal.PAUSED
            else -> ActionTimerSignal.UNKNOWN
        }
    }

    private fun inspectRowActionTimerSignal(row: View): ActionTimerSignal {
        if (row !is ViewGroup) return ActionTimerSignal.UNKNOWN
        return runCatching {
            val queue = ArrayDeque<View>()
            val startCount = row.childCount
            for (i in 0 until startCount) {
                val child = row.getChildAt(i) ?: continue
                if (child.visibility == View.GONE) continue
                queue.addLast(child)
            }

            var visited = 0
            val maxVisited = 128
            var visPause = false
            var visResume = false
            var invisPause = false
            var invisResume = false

            while (queue.isNotEmpty() && visited < maxVisited) {
                val cur = queue.removeFirst()
                visited++
                if (cur.visibility == View.GONE) continue
                val simpleName = cur.javaClass.simpleName
                if (simpleName.contains("NotificationGuts") || simpleName.contains("NotificationMenuRow")) {
                    continue
                }

                if (cur is ViewGroup) {
                    val count = cur.childCount
                    for (i in 0 until count) {
                        val child = cur.getChildAt(i) ?: continue
                        if (child.visibility == View.GONE) continue
                        queue.addLast(child)
                    }
                }

                if (cur is Chronometer ||
                    simpleName.contains("ExpandableNotificationRow") ||
                    simpleName.contains("NotificationContentView") ||
                    simpleName.contains("NotificationHeaderView") ||
                    simpleName.contains("HybridNotificationView") ||
                    simpleName.contains("NotificationChildrenContainer")
                ) {
                    continue
                }

                val resName = resolveResourceEntryName(cur)
                if (resName.contains("expand_button") ||
                    resName.contains("header_expand") ||
                    resName.contains("expand_icon") ||
                    resName.contains("snooze") ||
                    resName.contains("settings") ||
                    resName.contains("guts") ||
                    resName.contains("app_name") ||
                    resName == "title" ||
                    resName == "text" ||
                    resName == "time" ||
                    resName.contains("chronometer")
                ) {
                    continue
                }

                val text = (cur as? TextView)?.text?.toString()?.trim().orEmpty()
                val desc = cur.contentDescription?.toString()?.trim().orEmpty()
                if (text.isEmpty() && desc.isEmpty()) continue
                if (isStopOrTurnOffLabel(text) || isStopOrTurnOffLabel(desc)) continue

                val matchedPause = isPauseLabel(text) || isPauseLabel(desc)
                val matchedResume = isResumeOrStartLabel(text) || isResumeOrStartLabel(desc)
                if (!matchedPause && !matchedResume) continue

                if (resolveClickableActionTarget(cur, row) == null) continue

                if (isVisibleUpToRoot(cur, row)) {
                    if (matchedPause) visPause = true
                    if (matchedResume) visResume = true
                } else {
                    if (matchedPause) invisPause = true
                    if (matchedResume) invisResume = true
                }
            }

            when {
                visPause && visResume -> ActionTimerSignal.UNKNOWN
                visPause -> ActionTimerSignal.RUNNING
                visResume -> ActionTimerSignal.PAUSED
                invisPause && !invisResume -> ActionTimerSignal.RUNNING
                invisResume && !invisPause -> ActionTimerSignal.PAUSED
                else -> ActionTimerSignal.UNKNOWN
            }
        }.getOrDefault(ActionTimerSignal.UNKNOWN)
    }

    @Suppress("DEPRECATION")
    private fun inspectMiuiFocusActions(
        extras: Bundle?,
        sysuiContext: Context,
        pkg: String
    ): ActionTimerSignal {
        val actionsBundle = extras?.getBundle("miui.focus.actions") ?: return ActionTimerSignal.UNKNOWN
        val keys = actionsBundle.keySet() ?: return ActionTimerSignal.UNKNOWN
        if (keys.isEmpty()) return ActionTimerSignal.UNKNOWN

        var hasPause = false
        var hasResume = false
        for (k in keys) {
            if (k == null) continue
            val action = runCatching {
                if (Build.VERSION.SDK_INT >= 33) {
                    actionsBundle.getParcelable(k, Notification.Action::class.java)
                } else {
                    actionsBundle.getParcelable(k) as? Notification.Action
                }
            }.getOrNull()
            if (action != null) {
                val title = action.title?.toString()?.trim().orEmpty()
                when {
                    isPauseLabel(title) || isPauseIconOrHint(k) -> hasPause = true
                    isStopOrTurnOffLabel(title) -> continue
                    isResumeOrStartLabel(title) || isResumeIconOrHint(k) -> hasResume = true
                    else -> {
                        val icon = action.getIcon() ?: continue
                        if (icon.type != Icon.TYPE_RESOURCE) continue
                        val resId = runCatching { icon.resId }.getOrDefault(0)
                        if (resId == 0) continue
                        val iconName = resolveActionIconResName(sysuiContext, pkg, resId)
                        if (isPauseIconOrHint(iconName)) {
                            hasPause = true
                        } else if (isResumeIconOrHint(iconName)) {
                            hasResume = true
                        }
                    }
                }
            } else {
                if (isPauseIconOrHint(k)) {
                    hasPause = true
                } else if (isResumeIconOrHint(k)) {
                    hasResume = true
                }
            }
        }
        return when {
            hasPause && !hasResume -> ActionTimerSignal.RUNNING
            hasResume && !hasPause -> ActionTimerSignal.PAUSED
            else -> ActionTimerSignal.UNKNOWN
        }
    }

    private fun resolveActionIconResName(sysuiContext: Context, pkg: String, resId: Int): String {
        val cacheKey = "$pkg:$resId"
        actionIconResNameCache.get(cacheKey)?.let { return it }
        val ctx = resolvePackageContext(sysuiContext, pkg) ?: sysuiContext
        val name = runCatching {
            ctx.resources.getResourceEntryName(resId).lowercase(Locale.ROOT)
        }.getOrDefault("")
        actionIconResNameCache.put(cacheKey, name)
        return name
    }

    private fun isPlaceholderTimeText(raw: CharSequence?): Boolean {
        if (raw.isNullOrBlank()) return true
        val trimmed = raw.toString().trim()
        return trimmed.isEmpty() || trimmed.contains("--") || !trimmed.any { it.isDigit() }
    }

    private fun isValidStaticTimeText(raw: CharSequence?): Boolean = !isPlaceholderTimeText(raw)

    private fun resolvePausedStaticTimeText(
        key: String,
        chronoText: CharSequence?,
        extras: Bundle?,
        prev: PillCard.FocusItem?
    ): Pair<String, Boolean> {
        if (isValidStaticTimeText(chronoText)) {
            val extracted = extractTimerToken(chronoText) ?: chronoText!!.toString().trim()
            if (isValidStaticTimeText(extracted)) {
                lastValidStaticTimeByKey[key] = extracted
                return extracted to true
            }
        }
        val fromExtra = extractTimerToken(extras?.getCharSequence(Notification.EXTRA_TEXT))
            ?.takeIf { isValidStaticTimeText(it) }
            ?: extractTimerToken(extras?.getCharSequence(Notification.EXTRA_TITLE))
                ?.takeIf { isValidStaticTimeText(it) }
        if (fromExtra != null) {
            lastValidStaticTimeByKey[key] = fromExtra
            return fromExtra to true
        }
        val cached = lastValidStaticTimeByKey[key]?.takeIf { isValidStaticTimeText(it) }
            ?: prev?.pausedChronometerText?.takeIf { isValidStaticTimeText(it) }
        if (cached != null) {
            lastValidStaticTimeByKey[key] = cached
            return cached to true
        }
        return "00:00" to false
    }

    private fun extractTimerToken(raw: CharSequence?): String? {
        if (raw.isNullOrBlank()) return null
        return CHRONO_TIME_REGEX.find(raw.toString())?.value
    }

    private fun parseChronometerTextToMs(raw: CharSequence?): Long? {
        if (raw.isNullOrBlank()) return null
        val match = CHRONO_TIME_REGEX.find(raw.toString()) ?: return null
        val g1 = match.groupValues[1].toLongOrNull() ?: return null
        val g2 = match.groupValues[2].toLongOrNull() ?: return null
        val g3Str = match.groupValues[3]
        return if (g3Str.isNotEmpty()) {
            val g3 = g3Str.toLongOrNull() ?: return null
            ((g1 * 3600L) + (g2 * 60L) + g3) * 1000L
        } else {
            ((g1 * 60L) + g2) * 1000L
        }
    }

    private fun formatDurationMs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }

    @Suppress("DEPRECATION")
    private fun collectCandidateIntentActions(
        notif: Notification,
        extras: Bundle?
    ): List<CandidateIntentAction> {
        val out = ArrayList<CandidateIntentAction>()

        // Priority 1: sbn.notification.actions (keep blank titles if actionIntent != null)
        val direct = notif.actions
        if (!direct.isNullOrEmpty()) {
            for (i in direct.indices) {
                val action = direct[i] ?: continue
                val pi = action.actionIntent ?: continue
                out.add(
                    CandidateIntentAction(
                        title = action.title?.toString()?.trim().orEmpty(),
                        keyHint = "action_$i",
                        actionIntent = pi,
                        source = "notif.actions"
                    )
                )
            }
        }

        // Priority 2: extras["miui.focus.actions"] (always inspect as fallback)
        val actionsBundle = extras?.getBundle("miui.focus.actions")
        val keys = actionsBundle?.keySet()
        if (actionsBundle != null && !keys.isNullOrEmpty()) {
            for (k in keys) {
                if (k == null) continue
                val action = runCatching {
                    if (Build.VERSION.SDK_INT >= 33) {
                        actionsBundle.getParcelable(k, Notification.Action::class.java)
                    } else {
                        actionsBundle.getParcelable(k) as? Notification.Action
                    }
                }.getOrNull()
                if (action?.actionIntent != null) {
                    out.add(
                        CandidateIntentAction(
                            title = action.title?.toString()?.trim().orEmpty(),
                            keyHint = k,
                            actionIntent = action.actionIntent,
                            source = "miui.focus.actions:Action"
                        )
                    )
                    continue
                }
                val pi = runCatching {
                    if (Build.VERSION.SDK_INT >= 33) {
                        actionsBundle.getParcelable(k, PendingIntent::class.java)
                    } else {
                        actionsBundle.getParcelable(k) as? PendingIntent
                    }
                }.getOrNull()
                if (pi != null) {
                    out.add(
                        CandidateIntentAction(
                            title = "",
                            keyHint = k,
                            actionIntent = pi,
                            source = "miui.focus.actions:PI"
                        )
                    )
                }
            }
        }
        return out
    }

    private fun selectPrimaryFocusAction(
        notif: Notification,
        extras: Bundle?,
        isFlashlight: Boolean
    ): Pair<FocusAction, String>? {
        val candidates = collectCandidateIntentActions(notif, extras)
        if (candidates.isEmpty()) return null

        var best: CandidateIntentAction? = null
        var bestScore = -1
        for (c in candidates) {
            val baseScore = when {
                isStopOrTurnOffLabel(c.title) || isStopOrTurnOffLabel(c.keyHint) -> 3
                isPauseLabel(c.title) || isPauseLabel(c.keyHint) -> 2
                c.title.isNotBlank() -> 1
                isFlashlight || c.source.startsWith("miui.focus.actions") -> 0
                else -> -1
            }
            if (baseScore < 0) continue
            // Strictly prefer notif.actions over miui.focus.actions on ties
            if (best == null ||
                baseScore > bestScore ||
                (baseScore == bestScore && c.source == "notif.actions" && best.source != "notif.actions")
            ) {
                best = c
                bestScore = baseScore
            }
        }
        val chosen = best ?: return null
        val displayTitle = chosen.title.ifBlank {
            if (isFlashlight) "Turn off" else "Stop"
        }
        return FocusAction(
            title = displayTitle,
            actionIntent = chosen.actionIntent,
            targetViewRef = null,
            isFlashlightAction = isFlashlight
        ) to chosen.source
    }

    /**
     * Event-driven bounded BFS inside an ExpandableNotificationRow (never called per-frame)
     * to locate RemoteViews action buttons such as HyperOS Flashlight's "Turn off".
     */
    internal fun findActionViewInRow(row: View, isFlashlight: Boolean): FocusAction? {
        if (row !is ViewGroup) return null
        return runCatching {
            val queue = ArrayDeque<View>()
            val startCount = row.childCount
            for (i in 0 until startCount) {
                row.getChildAt(i)?.let { queue.addLast(it) }
            }

            var visited = 0
            val maxVisited = 200
            var bestTarget: View? = null
            var bestTitle = ""
            var bestScore = -1

            while (queue.isNotEmpty() && visited < maxVisited) {
                val cur = queue.removeFirst()
                visited++
                val simpleName = cur.javaClass.simpleName
                if (simpleName.contains("NotificationGuts") || simpleName.contains("NotificationMenuRow")) {
                    continue
                }

                if (cur is ViewGroup) {
                    val count = cur.childCount
                    for (i in 0 until count) {
                        cur.getChildAt(i)?.let { queue.addLast(it) }
                    }
                }

                if (simpleName.contains("ExpandableNotificationRow") ||
                    simpleName.contains("NotificationContentView") ||
                    simpleName.contains("NotificationHeaderView") ||
                    simpleName.contains("HybridNotificationView") ||
                    simpleName.contains("NotificationChildrenContainer")
                ) {
                    continue
                }

                val resName = resolveResourceEntryName(cur)
                if (resName.contains("expand_button") ||
                    resName.contains("header_expand") ||
                    resName.contains("expand_icon") ||
                    resName.contains("snooze") ||
                    resName.contains("settings") ||
                    resName.contains("guts") ||
                    resName.contains("app_name")
                ) {
                    continue
                }

                val text = (cur as? TextView)?.text?.toString()?.trim().orEmpty()
                val desc = cur.contentDescription?.toString()?.trim().orEmpty()

                val isStopText = isStopOrTurnOffLabel(text)
                val isStopDesc = isStopOrTurnOffLabel(desc)
                val isPauseText = isPauseLabel(text)
                val isPauseDesc = isPauseLabel(desc)

                if (isStopText || isStopDesc || isPauseText || isPauseDesc) {
                    val target = resolveClickableActionTarget(cur, row)
                    if (target != null) {
                        var score = when {
                            isStopText -> 100
                            isStopDesc -> 90
                            else -> 60
                        }
                        if (target.hasOnClickListeners()) score += 20
                        if (isVisibleUpToRoot(target, row)) score += 10
                        if (target is Button || cur is Button) score += 5
                        if (score > bestScore) {
                            bestScore = score
                            bestTarget = target
                            bestTitle = text.ifBlank { desc.ifBlank { if (isFlashlight) "Turn off" else "Stop" } }
                        }
                    }
                    continue
                }

                if (isFlashlight && cur.isEnabled && cur.hasOnClickListeners()) {
                    val matchesActionRes = (resName.startsWith("action") && !resName.startsWith("actions")) ||
                        resName.contains("btn") ||
                        resName.contains("button") ||
                        resName.contains("off") ||
                        resName.contains("close") ||
                        resName.contains("stop") ||
                        resName.contains("toggle") ||
                        resName.contains("switch") ||
                        resName.contains("torch") ||
                        resName.contains("flashlight")
                    if (cur is Button || matchesActionRes) {
                        val score = if (isVisibleUpToRoot(cur, row)) 45 else 35
                        if (score > bestScore) {
                            bestScore = score
                            bestTarget = cur
                            bestTitle = text.ifBlank { desc.ifBlank { "Turn off" } }
                        }
                    }
                }
            }

            val target = bestTarget ?: return@runCatching null
            FocusAction(
                title = bestTitle.ifBlank { if (isFlashlight) "Turn off" else "Stop" },
                actionIntent = null,
                targetViewRef = WeakReference(target),
                isFlashlightAction = isFlashlight
            )
        }.getOrNull()
    }

    private fun resolveClickableActionTarget(cur: View, row: View): View? {
        if (cur.isEnabled && (cur.hasOnClickListeners() || cur.isClickable)) {
            return cur
        }
        var parent = cur.parent
        var steps = 0
        while (parent is ViewGroup && parent !== row && steps < 3) {
            steps++
            val pName = parent.javaClass.simpleName
            if (pName.contains("ExpandableNotificationRow") ||
                pName.contains("NotificationContentView") ||
                pName.contains("NotificationHeaderView") ||
                pName.contains("HybridNotificationView") ||
                pName.contains("NotificationChildrenContainer")
            ) {
                break
            }
            if (parent.isEnabled && parent.isClickable && parent.hasOnClickListeners()) {
                return parent
            }
            parent = parent.parent
        }
        return null
    }

    private fun resolveResourceEntryName(view: View): String {
        val id = view.id
        if (id == View.NO_ID || id == 0) return ""
        resEntryNameCache[id]?.let { return it }
        if (resEntryNameCache.size > 256) resEntryNameCache.clear()
        val name = runCatching {
            view.resources.getResourceEntryName(id).lowercase(Locale.ROOT)
        }.getOrDefault("")
        resEntryNameCache[id] = name
        return name
    }

    private fun logActionIfChanged(
        key: String,
        pkg: String,
        isFlashlight: Boolean,
        notif: Notification,
        extras: Bundle?,
        source: String,
        action: FocusAction?
    ) {
        if (!HyperLogger.VERBOSE_DIAGNOSTIC_LOG) return
        val notifActionsCount = notif.actions?.size ?: 0
        val hasFocusBundle = extras?.getBundle("miui.focus.actions") != null
        val signature = if (action != null) {
            "$source|${action.title}|pi=${action.actionIntent != null}|v=${action.targetViewRef?.get() != null}|fl=$isFlashlight"
        } else {
            "none|notifActions=$notifActionsCount|focusBundle=$hasFocusBundle|fl=$isFlashlight"
        }
        if (lastLoggedActionByKey[key] == signature) return
        lastLoggedActionByKey[key] = signature
        HyperLogger.i("Focus action [$pkg]: $signature")
    }

    private fun loadSmallIconPairCached(
        sysuiContext: Context,
        pkg: String,
        icon: Icon?,
        appIconResId: Int
    ): Pair<Bitmap, BitmapDrawable>? = PerfWatch.measureLoadIcon {
        val cacheKey = buildIconSignature(pkg, icon, appIconResId)
        val cachedBmp = iconBitmapCache.get(cacheKey)?.takeIf { !it.isRecycled }
        val cachedDrawable = iconDrawableCache.get(cacheKey)
        if (cachedBmp != null && cachedDrawable != null) {
            return@measureLoadIcon cachedBmp to cachedDrawable
        }

        val targetPx = (22f * sysuiContext.resources.displayMetrics.density).roundToInt().coerceIn(36, 96)
        var bmp: Bitmap? = null
        if (icon != null) {
            val targetCtx = if (icon.type == Icon.TYPE_RESOURCE) {
                resolvePackageContext(sysuiContext, pkg) ?: sysuiContext
            } else {
                sysuiContext
            }
            val raw = runCatching { icon.loadDrawable(targetCtx) }.getOrNull()
            if (raw != null) {
                bmp = renderDrawableToScaledBitmap(
                    raw,
                    targetPx,
                    tintWhite = (icon.type == Icon.TYPE_RESOURCE)
                )
            }
        }

        if (bmp == null && pkg.isNotBlank()) {
            val appFallbackKey = "app:$pkg"
            val fbBmp = iconBitmapCache.get(appFallbackKey)?.takeIf { !it.isRecycled }
            val fbDrawable = iconDrawableCache.get(appFallbackKey)
            if (fbBmp != null && fbDrawable != null) {
                iconBitmapCache.put(cacheKey, fbBmp)
                iconDrawableCache.put(cacheKey, fbDrawable)
                return@measureLoadIcon fbBmp to fbDrawable
            }
            val rawApp = runCatching { sysuiContext.packageManager.getApplicationIcon(pkg) }.getOrNull()
            if (rawApp != null) {
                bmp = renderDrawableToScaledBitmap(rawApp, targetPx, tintWhite = false)
                if (bmp != null) {
                    val fbD = BitmapDrawable(sysuiContext.resources, bmp)
                    iconBitmapCache.put(appFallbackKey, bmp)
                    iconDrawableCache.put(appFallbackKey, fbD)
                    iconBitmapCache.put(cacheKey, bmp)
                    iconDrawableCache.put(cacheKey, fbD)
                    return@measureLoadIcon bmp to fbD
                }
            }
        }

        if (bmp == null) return@measureLoadIcon null
        val drawable = BitmapDrawable(sysuiContext.resources, bmp)
        iconBitmapCache.put(cacheKey, bmp)
        iconDrawableCache.put(cacheKey, drawable)
        bmp to drawable
    }

    private fun buildIconSignature(pkg: String, icon: Icon?, appIconResId: Int): String {
        if (icon == null) return "app:$pkg"
        return when (icon.type) {
            Icon.TYPE_RESOURCE -> "res:$pkg:${runCatching { icon.resId }.getOrDefault(0)}"
            Icon.TYPE_URI, Icon.TYPE_URI_ADAPTIVE_BITMAP -> {
                val uri = runCatching { icon.uri?.toString() }.getOrNull().orEmpty()
                if (uri.isNotBlank()) "uri:$pkg:$uri" else "icon:$pkg:type${icon.type}:$appIconResId"
            }
            else -> "icon:$pkg:type${icon.type}:$appIconResId"
        }
    }

    private fun resolvePackageContext(sysuiContext: Context, pkg: String): Context? {
        if (pkg.isBlank()) return null
        packageContexts[pkg]?.let { return it }
        if (packageContexts.size > 64) packageContexts.clear()
        val ctx = runCatching {
            sysuiContext.createPackageContext(pkg, Context.CONTEXT_IGNORE_SECURITY)
        }.getOrNull()
        if (ctx != null) {
            packageContexts[pkg] = ctx
        }
        return ctx
    }

    private fun resolveAppMeta(sysuiContext: Context, pkg: String): AppMeta {
        if (pkg.isBlank()) return AppMeta("", 0)
        appMetaCache.get(pkg)?.let { return it }
        val meta = runCatching {
            val pm = sysuiContext.packageManager
            val info = pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
            val label = pm.getApplicationLabel(info)?.toString().orEmpty()
            AppMeta(label = label, iconResId = info.icon)
        }.getOrDefault(AppMeta(label = "", iconResId = 0))
        appMetaCache.put(pkg, meta)
        return meta
    }

    private companion object {
        const val SELF_PACKAGE = "io.github.hyperpill"
        const val FNV_OFFSET = -3750763034362895579L
        const val FNV_PRIME = 1099511628211L
        val OFF_OR_END_WORD_REGEX = Regex("\\b(?:turn\\s*off|switch\\s*off|power\\s*off|off|end)\\b")
        val PAUSE_WORD_REGEX = Regex("(?:^|[^a-z])pause(?:$|[^a-z])")
        val START_OR_PLAY_WORD_REGEX = Regex("(?:^|[^a-z])(?:start|play)(?:$|[^a-z])")
        val RESUME_OR_PLAY_ICON_REGEX = Regex("(?:^|[^a-z])(?:resume|continue|play|start)(?:$|[^a-z])")
        val CHRONO_TIME_REGEX = Regex("(?<!-)(\\d{1,3}):([0-5]\\d)(?::([0-5]\\d))?")
    }
}
