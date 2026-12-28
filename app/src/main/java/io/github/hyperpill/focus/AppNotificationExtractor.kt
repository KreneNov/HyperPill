package io.github.hyperpill.focus

import android.app.Notification
import android.app.Person
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.service.notification.StatusBarNotification
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import io.github.hyperpill.hook.SystemUiReflectionCache
import io.github.hyperpill.model.PillCard
import io.github.hyperpill.ui.renderDrawableToScaledBitmap
import io.github.hyperpill.util.PerfWatch
import kotlin.math.roundToInt

/**
 * Event-driven extractor that groups normal lockscreen ExpandableNotificationRow items by
 * packageName into ColorOS 17 style PillCard.AppNotifGroup cards.
 *
 * Never called per-frame: invoked only on notification add/remove/update or stack/keyguard flips.
 */
class AppNotificationExtractor(
    private val refl: SystemUiReflectionCache
) {
    private data class CandidateNotif(
        val row: View,
        val sbn: StatusBarNotification,
        val pkg: String,
        val effectiveTime: Long,
        val isLowPrioritySystem: Boolean,
        val isRedacted: Boolean,
        val stackOrder: Int
    )

    private class PackageAccumulator(
        val packageName: String,
        var count: Int = 0,
        var latest: CandidateNotif,
        var allLowPrioritySystem: Boolean
    )

    private data class CachedAppMeta(
        val label: String,
        val iconResId: Int,
        val iconMissing: Boolean = false
    )

    private val appMetaCache = LruCache<String, CachedAppMeta>(64)
    private val iconBitmapCache = LruCache<String, Bitmap>(64)
    private val iconDrawableCache = LruCache<String, BitmapDrawable>(64)
    private val packageContexts = HashMap<String, Context>()

    private var lastStackSignature: Long = 0L
    private var hasValidSignature: Boolean = false
    private var lastCachedGroups: List<PillCard.AppNotifGroup> = emptyList()

    fun extractFromStack(
        stackView: ViewGroup,
        sysuiContext: Context,
        excludedFocusKeys: Set<String>,
        isFocusSbn: (StatusBarNotification) -> Boolean
    ): List<PillCard.AppNotifGroup> = PerfWatch.measure("AppExtractor.extractFromStack") {
        val collectStartNs = PerfWatch.startStep()
        val childCount = stackView.childCount
        val signature = computeStackSignature(stackView, childCount, excludedFocusKeys)
        if (hasValidSignature && signature == lastStackSignature) {
            PerfWatch.finishCollectRows(collectStartNs)
            return@measure lastCachedGroups
        }

        val seenKeys = HashSet<String>()
        val byPackage = HashMap<String, PackageAccumulator>()
        var orderCounter = 0

        for (i in 0 until childCount) {
            val child = stackView.getChildAt(i) ?: continue
            if (!refl.isExpandableRow(child)) continue
            if (refl.isRowRemoved(child) || child.visibility == View.GONE) continue

            val parentSbn = refl.getSbnFromRow(child)
            val parentFlags = parentSbn?.notification?.flags ?: 0
            val parentIsSummary = (parentFlags and Notification.FLAG_GROUP_SUMMARY) != 0 ||
                refl.isRowSummaryWithChildren(child)
            val parentRedacted = refl.isRowContentRedactedOnLockscreen(child)

            if (parentIsSummary) {
                val attachedChildren = refl.getRowAttachedChildren(child)
                if (attachedChildren.isNotEmpty()) {
                    var addedAnyChild = false
                    for (subRow in attachedChildren) {
                        if (!refl.isExpandableRow(subRow)) continue
                        if (refl.isRowRemoved(subRow) || subRow.visibility == View.GONE) continue
                        val subSbn = refl.getSbnFromRow(subRow) ?: continue
                        val added = considerCandidate(
                            row = subRow,
                            sbn = subSbn,
                            parentRedacted = parentRedacted,
                            stackOrder = orderCounter,
                            excludedFocusKeys = excludedFocusKeys,
                            isFocusSbn = isFocusSbn,
                            seenKeys = seenKeys,
                            byPackage = byPackage
                        )
                        if (added) {
                            orderCounter++
                            addedAnyChild = true
                        }
                    }
                    if (addedAnyChild) continue
                }
                // Empty group summary without attached children: skip unless it carries real non-auto content
                if (parentSbn == null) continue
                if ((parentFlags and Notification.FLAG_GROUP_SUMMARY) != 0 && !hasMeaningfulSummaryContent(parentSbn)) {
                    continue
                }
            }

            val sbn = parentSbn ?: continue
            val added = considerCandidate(
                row = child,
                sbn = sbn,
                parentRedacted = false,
                stackOrder = orderCounter,
                excludedFocusKeys = excludedFocusKeys,
                isFocusSbn = isFocusSbn,
                seenKeys = seenKeys,
                byPackage = byPackage
            )
            if (added) orderCounter++
        }
        PerfWatch.finishCollectRows(collectStartNs)

        if (byPackage.isEmpty()) {
            lastStackSignature = signature
            hasValidSignature = true
            lastCachedGroups = emptyList()
            return@measure emptyList()
        }

        val density = sysuiContext.resources.displayMetrics.density
        val appIconTargetPx = (30f * density).roundToInt().coerceIn(48, 120)
        val smallIconTargetPx = (22f * density).roundToInt().coerceIn(36, 96)

        val groups = ArrayList<PillCard.AppNotifGroup>(byPackage.size)
        for (acc in byPackage.values) {
            val latest = acc.latest
            val pkg = acc.packageName
            val notif = latest.sbn.notification
            val meta = resolveAppMeta(sysuiContext, pkg)
            val appName = meta.label.ifBlank { pkg }

            val (title, preview) = if (latest.isRedacted || notif == null) {
                appName to formatCountLabel(acc.count)
            } else {
                extractTitleAndPreview(notif, appName, acc.count)
            }

            var usedSmallIconFallback = false
            val iconPair = PerfWatch.measureLoadIcon {
                var loaded = loadAppIconCached(sysuiContext, pkg, meta, appIconTargetPx)
                if (loaded == null && notif?.smallIcon != null) {
                    loaded = loadSmallIconCached(sysuiContext, pkg, notif.smallIcon, smallIconTargetPx)
                    if (loaded != null) {
                        usedSmallIconFallback = true
                    }
                }
                loaded
            }

            groups.add(
                PillCard.AppNotifGroup(
                    packageName = pkg,
                    appIcon = iconPair?.second,
                    usedSmallIconFallback = usedSmallIconFallback,
                    appName = appName,
                    latestTitle = title,
                    latestPreview = preview,
                    count = acc.count,
                    latestPostTime = latest.effectiveTime,
                    latestSbnKey = latest.sbn.key.orEmpty(),
                    isLowPrioritySystem = acc.allLowPrioritySystem,
                    appIconBitmap = iconPair?.first
                )
            )
        }

        groups.sortWith { a, b ->
            if (a.isLowPrioritySystem != b.isLowPrioritySystem) {
                return@sortWith if (a.isLowPrioritySystem) 1 else -1
            }
            val timeCmp = b.latestPostTime.compareTo(a.latestPostTime)
            if (timeCmp != 0) return@sortWith timeCmp
            a.packageName.compareTo(b.packageName)
        }
        lastStackSignature = signature
        hasValidSignature = true
        lastCachedGroups = groups
        groups
    }

    fun clearCaches() {
        iconBitmapCache.evictAll()
        iconDrawableCache.evictAll()
        appMetaCache.evictAll()
        packageContexts.clear()
        lastStackSignature = 0L
        hasValidSignature = false
        lastCachedGroups = emptyList()
    }

    private fun computeStackSignature(
        stackView: ViewGroup,
        childCount: Int,
        excludedFocusKeys: Set<String>
    ): Long {
        var h = FNV_OFFSET
        h = (h xor childCount.toLong()) * FNV_PRIME
        h = (h xor excludedFocusKeys.size.toLong()) * FNV_PRIME
        h = (h xor excludedFocusKeys.hashCode().toLong()) * FNV_PRIME
        for (i in 0 until childCount) {
            val child = stackView.getChildAt(i) ?: continue
            h = (h xor i.toLong()) * FNV_PRIME
            h = (h xor child.visibility.toLong()) * FNV_PRIME
            if (!refl.isExpandableRow(child)) continue
            if (refl.isRowRemoved(child) || child.visibility == View.GONE) continue
            h = (h xor System.identityHashCode(child).toLong()) * FNV_PRIME
            h = (h xor if (refl.isRowContentRedactedOnLockscreen(child)) 1L else 0L) * FNV_PRIME
            val sbn = refl.getSbnFromRow(child)
            val notif = sbn?.notification
            if (sbn != null) {
                h = (h xor (sbn.key?.hashCode() ?: 0).toLong()) * FNV_PRIME
                h = (h xor sbn.postTime) * FNV_PRIME
                h = (h xor if (refl.isNativeExpandedFocusNotification(sbn)) 1L else 0L) * FNV_PRIME
            }
            if (notif != null) {
                val flags = notif.flags
                h = (h xor notif.`when`) * FNV_PRIME
                h = (h xor flags.toLong()) * FNV_PRIME
                h = (h xor System.identityHashCode(notif).toLong()) * FNV_PRIME
                h = (h xor (notif.actions?.size ?: 0).toLong()) * FNV_PRIME
                val extras = notif.extras
                if (extras != null) {
                    h = (h xor (extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.hashCode() ?: 0).toLong()) * FNV_PRIME
                    h = (h xor (extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.hashCode() ?: 0).toLong()) * FNV_PRIME
                    h = (h xor (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.hashCode() ?: 0).toLong()) * FNV_PRIME
                }
                if ((flags and Notification.FLAG_GROUP_SUMMARY) != 0 || refl.isRowSummaryWithChildren(child)) {
                    h = refl.foldAttachedChildrenSignature(child, h)
                }
            } else if (refl.isRowSummaryWithChildren(child)) {
                h = refl.foldAttachedChildrenSignature(child, h)
            }
        }
        return h
    }

    private fun considerCandidate(
        row: View,
        sbn: StatusBarNotification,
        parentRedacted: Boolean,
        stackOrder: Int,
        excludedFocusKeys: Set<String>,
        isFocusSbn: (StatusBarNotification) -> Boolean,
        seenKeys: MutableSet<String>,
        byPackage: MutableMap<String, PackageAccumulator>
    ): Boolean {
        val key = sbn.key ?: return false
        val pkg = sbn.packageName.orEmpty()
        if (pkg.isBlank() || pkg == SELF_PACKAGE) return false
        val notif = sbn.notification ?: return false
        if (excludedFocusKeys.contains(key)) return false
        if (isMediaNotification(sbn, notif)) return false
        if (isFocusSbn(sbn)) return false
        if (notif.visibility == Notification.VISIBILITY_SECRET) return false

        val flags = notif.flags
        if ((flags and Notification.FLAG_GROUP_SUMMARY) != 0 && !hasMeaningfulSummaryContent(sbn)) {
            return false
        }
        if (!seenKeys.add(key)) return false

        val effectiveTime = maxOf(sbn.postTime, notif.`when`)
        val isOngoing = (flags and Notification.FLAG_ONGOING_EVENT) != 0 || sbn.isOngoing
        val isNoClear = (flags and Notification.FLAG_NO_CLEAR) != 0
        val isLowPrioritySystem = pkg == "android" ||
            pkg == "com.android.systemui" ||
            isOngoing ||
            isNoClear ||
            notif.category == Notification.CATEGORY_SYSTEM
        val isRedacted = parentRedacted ||
            refl.isRowContentRedactedOnLockscreen(row) ||
            isPublicVersionOnly(notif)

        val candidate = CandidateNotif(
            row = row,
            sbn = sbn,
            pkg = pkg,
            effectiveTime = effectiveTime,
            isLowPrioritySystem = isLowPrioritySystem,
            isRedacted = isRedacted,
            stackOrder = stackOrder
        )

        val existing = byPackage[pkg]
        if (existing == null) {
            byPackage[pkg] = PackageAccumulator(
                packageName = pkg,
                count = 1,
                latest = candidate,
                allLowPrioritySystem = isLowPrioritySystem
            )
        } else {
            existing.count++
            existing.allLowPrioritySystem = existing.allLowPrioritySystem && isLowPrioritySystem
            val curLatest = existing.latest
            val candidateBeatsCurrent = when {
                !candidate.isLowPrioritySystem && curLatest.isLowPrioritySystem -> true
                candidate.isLowPrioritySystem && !curLatest.isLowPrioritySystem -> false
                candidate.effectiveTime > curLatest.effectiveTime -> true
                candidate.effectiveTime == curLatest.effectiveTime && candidate.stackOrder < curLatest.stackOrder -> true
                else -> false
            }
            if (candidateBeatsCurrent) {
                existing.latest = candidate
            }
        }
        return true
    }

    private fun isMediaNotification(sbn: StatusBarNotification, notif: Notification): Boolean {
        if (refl.isExpandedNotifMedia(sbn)) return true
        if (notif.category == Notification.CATEGORY_TRANSPORT) return true
        val extras = notif.extras ?: return false
        return extras.containsKey(Notification.EXTRA_MEDIA_SESSION) ||
            extras.containsKey("miui.focus.param.media")
    }

    private fun hasMeaningfulSummaryContent(sbn: StatusBarNotification): Boolean {
        val key = sbn.key.orEmpty()
        val tag = sbn.tag.orEmpty()
        if (key.contains("Aggregate_") || tag.contains("Aggregate_") ||
            key.contains("ranker_group") || tag.contains("ranker_group")
        ) {
            return false
        }
        val extras = sbn.notification?.extras ?: return false
        val title = sanitizeLine(extras.getCharSequence(Notification.EXTRA_TITLE))
        val text = sanitizeLine(extras.getCharSequence(Notification.EXTRA_TEXT))
        return title.isNotBlank() || text.isNotBlank()
    }

    private fun isPublicVersionOnly(notif: Notification): Boolean {
        val extras = notif.extras ?: return false
        val title = sanitizeLine(extras.getCharSequence(Notification.EXTRA_TITLE))
        val text = sanitizeLine(extras.getCharSequence(Notification.EXTRA_TEXT))
        val bigText = sanitizeLine(extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
        val messages = readParcelableArray(extras, Notification.EXTRA_MESSAGES)
        return title.isBlank() && text.isBlank() && bigText.isBlank() && messages.isNullOrEmpty() &&
            notif.publicVersion != null
    }

    private fun extractTitleAndPreview(
        notif: Notification,
        appName: String,
        count: Int
    ): Pair<String, String> {
        val extras = notif.extras
        var extractedTitle = ""
        var extractedPreview = ""

        if (extras != null) {
            val messages = readParcelableArray(extras, Notification.EXTRA_MESSAGES)
            if (!messages.isNullOrEmpty()) {
                val lastBundle = messages.lastOrNull() as? Bundle
                if (lastBundle != null) {
                    val msgText = sanitizeLine(lastBundle.getCharSequence("text"))
                    val senderName = extractSenderName(lastBundle)
                    val convTitle = sanitizeLine(extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE))
                    if (convTitle.isNotBlank()) {
                        extractedTitle = convTitle
                        extractedPreview = when {
                            senderName.isNotBlank() && msgText.isNotBlank() -> "$senderName: $msgText"
                            msgText.isNotBlank() -> msgText
                            else -> ""
                        }
                    } else {
                        if (senderName.isNotBlank()) extractedTitle = senderName
                        if (msgText.isNotBlank()) extractedPreview = msgText
                    }
                }
            }

            if (extractedTitle.isBlank()) {
                extractedTitle = sanitizeLine(extras.getCharSequence(Notification.EXTRA_TITLE))
                    .ifBlank { sanitizeLine(extras.getCharSequence(Notification.EXTRA_TITLE_BIG)) }
            }
            if (extractedPreview.isBlank()) {
                extractedPreview = sanitizeLine(extras.getCharSequence(Notification.EXTRA_TEXT))
                    .ifBlank { sanitizeLine(extras.getCharSequence(Notification.EXTRA_BIG_TEXT)) }
                    .ifBlank { sanitizeLine(extras.getCharSequence(Notification.EXTRA_SUB_TEXT)) }
            }
        }

        val finalTitle = extractedTitle.ifBlank { appName }
        val finalPreview = when {
            extractedPreview.isNotBlank() -> extractedPreview
            finalTitle != appName -> appName
            else -> formatCountLabel(count)
        }
        return finalTitle to finalPreview
    }

    @Suppress("DEPRECATION")
    private fun readParcelableArray(extras: Bundle, key: String): Array<Parcelable>? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                extras.getParcelableArray(key, Parcelable::class.java)
            } else {
                extras.getParcelableArray(key)
            }
        }.getOrNull()
    }

    @Suppress("DEPRECATION")
    private fun extractSenderName(messageBundle: Bundle): String {
        val person = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                messageBundle.getParcelable("sender_person", Person::class.java)
            } else {
                messageBundle.getParcelable("sender_person") as? Person
            }
        }.getOrNull()
        val fromPerson = sanitizeLine(person?.name)
        if (fromPerson.isNotBlank()) return fromPerson
        return sanitizeLine(messageBundle.getCharSequence("sender"))
    }

    private fun sanitizeLine(raw: CharSequence?): String {
        if (raw.isNullOrEmpty()) return ""
        return WHITESPACE_REGEX.replace(raw.toString(), " ").trim()
    }

    private fun formatCountLabel(count: Int): String =
        if (count >= 2) "$count thông báo mới" else "1 thông báo"

    private fun loadAppIconCached(
        sysuiContext: Context,
        pkg: String,
        meta: CachedAppMeta,
        targetPx: Int
    ): Pair<Bitmap, BitmapDrawable>? {
        if (pkg.isBlank() || meta.iconMissing) return null
        val cacheKey = "app:$pkg"
        val cachedBmp = iconBitmapCache.get(cacheKey)?.takeIf { !it.isRecycled }
        val cachedDrawable = iconDrawableCache.get(cacheKey)
        if (cachedBmp != null && cachedDrawable != null) {
            return cachedBmp to cachedDrawable
        }
        val raw = runCatching {
            sysuiContext.packageManager.getApplicationIcon(pkg)
        }.getOrNull()
        if (raw == null) {
            appMetaCache.put(pkg, meta.copy(iconMissing = true))
            return null
        }
        val bmp = renderDrawableToScaledBitmap(raw, targetPx, tintWhite = false) ?: return null
        val drawable = BitmapDrawable(sysuiContext.resources, bmp)
        iconBitmapCache.put(cacheKey, bmp)
        iconDrawableCache.put(cacheKey, drawable)
        return bmp to drawable
    }

    private fun loadSmallIconCached(
        sysuiContext: Context,
        pkg: String,
        icon: Icon,
        targetPx: Int
    ): Pair<Bitmap, BitmapDrawable>? {
        val cacheKey = "small:${buildSmallIconKey(pkg, icon)}"
        val cachedBmp = iconBitmapCache.get(cacheKey)?.takeIf { !it.isRecycled }
        val cachedDrawable = iconDrawableCache.get(cacheKey)
        if (cachedBmp != null && cachedDrawable != null) {
            return cachedBmp to cachedDrawable
        }
        val targetCtx = if (icon.type == Icon.TYPE_RESOURCE) {
            resolvePackageContext(sysuiContext, pkg) ?: sysuiContext
        } else {
            sysuiContext
        }
        val raw = runCatching {
            icon.loadDrawable(targetCtx)
        }.getOrNull() ?: return null
        val bmp = renderDrawableToScaledBitmap(
            raw,
            targetPx,
            tintWhite = (icon.type == Icon.TYPE_RESOURCE)
        ) ?: return null
        val drawable = BitmapDrawable(sysuiContext.resources, bmp)
        iconBitmapCache.put(cacheKey, bmp)
        iconDrawableCache.put(cacheKey, drawable)
        return bmp to drawable
    }

    private fun buildSmallIconKey(pkg: String, icon: Icon): String {
        return when (icon.type) {
            Icon.TYPE_RESOURCE -> "$pkg:${runCatching { icon.resId }.getOrDefault(0)}"
            Icon.TYPE_URI, Icon.TYPE_URI_ADAPTIVE_BITMAP -> {
                val uri = runCatching { icon.uri?.toString() }.getOrNull().orEmpty()
                if (uri.isNotBlank()) "$pkg:uri:$uri" else "$pkg:type${icon.type}"
            }
            else -> "$pkg:type${icon.type}"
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

    private fun resolveAppMeta(sysuiContext: Context, pkg: String): CachedAppMeta {
        if (pkg.isBlank()) return CachedAppMeta("", 0, iconMissing = true)
        appMetaCache.get(pkg)?.let { return it }
        val meta = runCatching {
            val pm = sysuiContext.packageManager
            val info = pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
            val label = pm.getApplicationLabel(info)?.toString().orEmpty()
            CachedAppMeta(label = label, iconResId = info.icon)
        }.getOrDefault(CachedAppMeta(label = "", iconResId = 0))
        appMetaCache.put(pkg, meta)
        return meta
    }

    private companion object {
        const val SELF_PACKAGE = "io.github.hyperpill"
        const val FNV_OFFSET = -3750763034362895579L
        const val FNV_PRIME = 1099511628211L
        val WHITESPACE_REGEX = Regex("\\s+")
    }
}
