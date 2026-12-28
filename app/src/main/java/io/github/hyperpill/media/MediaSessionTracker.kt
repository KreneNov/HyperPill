package io.github.hyperpill.media

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import io.github.hyperpill.model.MediaSnapshot
import io.github.hyperpill.ui.renderDrawableToScaledBitmap
import io.github.hyperpill.util.HyperLogger
import java.lang.ref.WeakReference

/**
 * Primary media data source powered directly by Android SDK MediaSessionManager
 * inside com.android.systemui. Handles HyperOS custom mi_media_controls flows
 * that may bypass AOSP MediaControlPanel#bindPlayer.
 */
class MediaSessionTracker(
    context: Context,
    private val onMediaChanged: (MediaSnapshot?) -> Unit
) {
    private val appContext: Context = context.applicationContext ?: context
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mediaSessionManager: MediaSessionManager? =
        HyperLogger.safeRun("getMediaSessionManager") {
            appContext.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
        }

    private val trackedControllers = linkedMapOf<MediaSession.Token, TrackedEntry>()
    private var selectedToken: MediaSession.Token? = null
    private var selectedControllerRef: WeakReference<MediaController>? = null
    private var fallbackPlayerAction: (() -> Boolean)? = null
    private var fallbackTitle: String? = null
    private var fallbackSubtitle: String? = null
    private var fallbackArtwork: Bitmap? = null
    private var isStarted = false
    private var lastDispatchedSnapshot: MediaSnapshot? = null
    private val artworkScaleCache = LruCache<String, Bitmap>(16)
    private val appIconBitmapCache = LruCache<String, Bitmap>(16)
    private val appLabelCache = LruCache<String, String>(32)
    private val scalePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val scaleDestRect = Rect()

    private val activeSessionsListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            HyperLogger.safeRun("onActiveSessionsChanged") {
                updateControllers(controllers.orEmpty())
            }
        }

    private class TrackedEntry(
        val controller: MediaController,
        val callback: MediaController.Callback
    )

    @SuppressLint("MissingPermission")
    fun start() {
        if (isStarted) return
        val manager = mediaSessionManager ?: run {
            HyperLogger.w("MediaSessionManager unavailable; relying on fallback media hooks only")
            return
        }
        isStarted = true
        HyperLogger.safeRun("MediaSessionTracker.start") {
            manager.addOnActiveSessionsChangedListener(activeSessionsListener, null, mainHandler)
        }
        refreshSessions()
    }

    @SuppressLint("MissingPermission")
    fun refreshSessions() {
        val manager = mediaSessionManager ?: return
        HyperLogger.safeRun("MediaSessionTracker.refreshSessions") {
            val controllers = manager.getActiveSessions(null)
            mainHandler.post {
                HyperLogger.safeRun("refreshSessions.post") {
                    updateControllers(controllers)
                }
            }
        }
    }

    fun setOptionalPanelFallback(
        title: String?,
        subtitle: String?,
        artwork: Bitmap?,
        openPlayerAction: (() -> Boolean)?
    ) {
        if (!title.isNullOrBlank()) fallbackTitle = title
        if (!subtitle.isNullOrBlank()) fallbackSubtitle = subtitle
        if (artwork != null && !artwork.isRecycled) fallbackArtwork = downscaleBitmap(artwork)
        fallbackPlayerAction = openPlayerAction
        mainHandler.post {
            HyperLogger.safeRun("setOptionalPanelFallback") {
                publishBestSnapshot()
            }
        }
    }

    fun clearOptionalPanelFallback() {
        fallbackTitle = null
        fallbackSubtitle = null
        fallbackArtwork = null
        fallbackPlayerAction = null
        mainHandler.post {
            HyperLogger.safeRun("clearOptionalPanelFallback") {
                publishBestSnapshot()
            }
        }
    }

    fun togglePlayPause(): Boolean {
        val controller = selectedControllerRef?.get() ?: return false
        return HyperLogger.safeRun("MediaSessionTracker.togglePlayPause") {
            val state = controller.playbackState?.state ?: PlaybackState.STATE_NONE
            val controls = controller.transportControls
            if (state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING) {
                controls.pause()
            } else {
                controls.play()
            }
            true
        } ?: false
    }

    fun openSessionActivity(): Boolean {
        val controller = selectedControllerRef?.get()
        if (controller != null) {
            val launched = HyperLogger.safeRun("MediaSessionTracker.openSessionActivity") {
                val intent: PendingIntent? = controller.sessionActivity
                if (intent != null) {
                    intent.send()
                    true
                } else {
                    false
                }
            } ?: false
            if (launched) return true
        }
        return HyperLogger.safeRun("MediaSessionTracker.fallbackOpenPlayer") {
            fallbackPlayerAction?.invoke() ?: false
        } ?: false
    }

    fun release() {
        isStarted = false
        HyperLogger.safeRun("MediaSessionTracker.release") {
            mediaSessionManager?.removeOnActiveSessionsChangedListener(activeSessionsListener)
        }
        mainHandler.post {
            HyperLogger.safeRun("MediaSessionTracker.releaseCallbacks") {
                trackedControllers.values.forEach { entry ->
                    runCatching { entry.controller.unregisterCallback(entry.callback) }
                }
                trackedControllers.clear()
                selectedToken = null
                selectedControllerRef = null
            }
        }
    }

    private fun updateControllers(controllers: List<MediaController>) {
        val incomingTokens = LinkedHashSet<MediaSession.Token>()
        for (controller in controllers) {
            val token = controller.sessionToken ?: continue
            incomingTokens.add(token)
            if (!trackedControllers.containsKey(token)) {
                val callback = object : MediaController.Callback() {
                    override fun onPlaybackStateChanged(state: PlaybackState?) {
                        HyperLogger.safeRun("MediaCallback.onPlaybackStateChanged") {
                            publishBestSnapshot()
                        }
                    }

                    override fun onMetadataChanged(metadata: MediaMetadata?) {
                        HyperLogger.safeRun("MediaCallback.onMetadataChanged") {
                            publishBestSnapshot()
                        }
                    }

                    override fun onSessionDestroyed() {
                        HyperLogger.safeRun("MediaCallback.onSessionDestroyed") {
                            trackedControllers.remove(token)?.let { removed ->
                                runCatching { removed.controller.unregisterCallback(removed.callback) }
                            }
                            if (selectedToken == token) {
                                selectedToken = null
                                selectedControllerRef = null
                            }
                            publishBestSnapshot()
                        }
                    }
                }
                val registered = HyperLogger.safeRun("registerMediaCallback") {
                    controller.registerCallback(callback, mainHandler)
                    true
                } ?: false
                if (registered) {
                    trackedControllers[token] = TrackedEntry(controller, callback)
                }
            }
        }

        val iterator = trackedControllers.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (!incomingTokens.contains(entry.key)) {
                runCatching { entry.value.controller.unregisterCallback(entry.value.callback) }
                iterator.remove()
            }
        }

        publishBestSnapshot()
    }

    private fun publishBestSnapshot() {
        val chosen = selectBestController()
        if (chosen == null) {
            selectedToken = null
            selectedControllerRef = null
            dispatchIfChanged(null)
            return
        }

        selectedToken = chosen.sessionToken
        selectedControllerRef = WeakReference(chosen)

        val pkg = chosen.packageName.orEmpty()
        val appLabel = resolveAppLabel(pkg)
        val metadata = runCatching { chosen.metadata }.getOrNull()
        val state = runCatching { chosen.playbackState?.state ?: PlaybackState.STATE_NONE }
            .getOrDefault(PlaybackState.STATE_NONE)

        val rawTitle = metadata?.let {
            it.getText(MediaMetadata.METADATA_KEY_TITLE)
                ?: it.getText(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
        }?.toString()?.trim().orEmpty()
        val title = rawTitle.ifBlank { fallbackTitle.orEmpty() }.ifBlank { appLabel }

        val rawArtist = metadata?.let {
            it.getText(MediaMetadata.METADATA_KEY_ARTIST)
                ?: it.getText(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                ?: it.getText(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
        }?.toString()?.trim().orEmpty()
        val subtitle = rawArtist.ifBlank { fallbackSubtitle.orEmpty() }.ifBlank { appLabel }

        val rawArtwork = extractArtwork(metadata, pkg)
        val isPlaying = state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING

        dispatchIfChanged(
            MediaSnapshot(
                packageName = pkg,
                title = title,
                subtitle = subtitle,
                artwork = rawArtwork,
                isPlaying = isPlaying
            )
        )
    }

    private fun selectBestController(): MediaController? {
        var pausedCandidate: MediaController? = null
        var pausedScore = -1

        for (entry in trackedControllers.values) {
            val controller = entry.controller
            val state = runCatching { controller.playbackState?.state ?: PlaybackState.STATE_NONE }
                .getOrDefault(PlaybackState.STATE_NONE)
            when (state) {
                PlaybackState.STATE_PLAYING, PlaybackState.STATE_BUFFERING -> return controller
                PlaybackState.STATE_PAUSED -> {
                    val hasTitle = runCatching {
                        val md = controller.metadata
                        !md?.getText(MediaMetadata.METADATA_KEY_TITLE).isNullOrBlank() ||
                            !md?.getText(MediaMetadata.METADATA_KEY_DISPLAY_TITLE).isNullOrBlank()
                    }.getOrDefault(false)
                    val score = if (hasTitle) 2 else 1
                    val isPreviouslySelected = controller.sessionToken == selectedToken
                    val effectiveScore = score + if (isPreviouslySelected) 1 else 0
                    if (effectiveScore > pausedScore) {
                        pausedScore = effectiveScore
                        pausedCandidate = controller
                    }
                }
            }
        }
        return pausedCandidate
    }

    private fun extractArtwork(metadata: MediaMetadata?, packageName: String): Bitmap? {
        val fromMeta = runCatching {
            metadata?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_ART)
                ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        }.getOrNull()

        if (fromMeta != null && !fromMeta.isRecycled) {
            return downscaleBitmap(fromMeta)
        }

        val fb = fallbackArtwork
        if (fb != null && !fb.isRecycled) {
            return fb
        }

        if (packageName.isBlank()) return null
        appIconBitmapCache.get(packageName)?.takeIf { !it.isRecycled }?.let { return it }
        val loaded = runCatching {
            val icon = appContext.packageManager.getApplicationIcon(packageName)
            renderDrawableToScaledBitmap(icon, MAX_ARTWORK_PX, tintWhite = false)
                ?: drawableToBitmap(icon, MAX_ARTWORK_PX)
        }.getOrNull()
        if (loaded != null && !loaded.isRecycled) {
            appIconBitmapCache.put(packageName, loaded)
        }
        return loaded
    }

    private fun resolveAppLabel(packageName: String): String {
        if (packageName.isBlank()) return ""
        appLabelCache.get(packageName)?.let { return it }
        val label = runCatching {
            val pm = appContext.packageManager
            val info = pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))
            pm.getApplicationLabel(info)?.toString().orEmpty()
        }.getOrDefault("")
        appLabelCache.put(packageName, label)
        return label
    }

    private fun downscaleBitmap(source: Bitmap): Bitmap {
        val w = source.width
        val h = source.height
        if (w <= 0 || h <= 0) return source
        if (w <= MAX_ARTWORK_PX && h <= MAX_ARTWORK_PX) return source
        val key = "${source.generationId}:${w}x${h}"
        artworkScaleCache.get(key)?.takeIf { !it.isRecycled }?.let { return it }
        val scale = MAX_ARTWORK_PX.toFloat() / maxOf(w, h).toFloat()
        val dstW = (w * scale).toInt().coerceAtLeast(1)
        val dstH = (h * scale).toInt().coerceAtLeast(1)
        val scaled = runCatching {
            val out = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            scaleDestRect.set(0, 0, dstW, dstH)
            canvas.drawBitmap(source, null, scaleDestRect, scalePaint)
            out
        }.getOrDefault(source)
        if (scaled !== source && !scaled.isRecycled) {
            artworkScaleCache.put(key, scaled)
        }
        return scaled
    }

    private fun drawableToBitmap(drawable: Drawable, maxSize: Int): Bitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null && !drawable.bitmap.isRecycled) {
            return downscaleBitmap(drawable.bitmap)
        }
        val width = drawable.intrinsicWidth.takeIf { it > 0 }?.coerceAtMost(maxSize) ?: maxSize
        val height = drawable.intrinsicHeight.takeIf { it > 0 }?.coerceAtMost(maxSize) ?: maxSize
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, width, height)
        drawable.draw(canvas)
        return bitmap
    }

    private fun dispatchIfChanged(next: MediaSnapshot?) {
        val prev = lastDispatchedSnapshot
        val unchanged = if (prev == null && next == null) {
            true
        } else if (prev != null && next != null) {
            prev.packageName == next.packageName &&
                prev.title == next.title &&
                prev.subtitle == next.subtitle &&
                prev.isPlaying == next.isPlaying &&
                prev.artwork === next.artwork
        } else {
            false
        }
        if (unchanged) return
        lastDispatchedSnapshot = next
        onMediaChanged(next)
    }

    companion object {
        private const val MAX_ARTWORK_PX = 128
    }
}
