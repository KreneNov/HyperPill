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
import io.github.hyperpill.anim.PlaybackTimeline
import io.github.hyperpill.model.MediaSnapshot
import io.github.hyperpill.ui.renderDrawableToScaledBitmap
import io.github.hyperpill.util.HyperLogger
import java.lang.ref.WeakReference

enum class MediaCommand { PREVIOUS, TOGGLE, NEXT, SEEK }

/** Keep large covers and position-only callbacks out of carousel equality and card memory. */
data class ImmersiveTrack(
    val snapshot: MediaSnapshot,
    val cover: Bitmap?,
    val timeline: PlaybackTimeline,
    val mediaKey: String,
    val trackKey: String = "${snapshot.packageName}:${snapshot.title}:${snapshot.subtitle}"
)

/**
 * Primary media data source powered directly by Android SDK MediaSessionManager
 * inside com.android.systemui. Handles HyperOS custom mi_media_controls flows
 * that may bypass AOSP MediaControlPanel#bindPlayer.
 */
class MediaSessionTracker(
    context: Context,
    private val onTrackChanged: (ImmersiveTrack?) -> Unit,
    private val clickHeader: (MediaCommand) -> Boolean,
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
    var currentTrack: ImmersiveTrack? = null
        private set
    private var headerFallback: ImmersiveTrack? = null
    private var headerController: MediaController? = null
    private var activeSessions = emptyList<MediaController>()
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
    ) {
        // Never re-fetch a large Binder bitmap for a position-only callback.
        var playback = runCatching { controller.playbackState }.getOrNull()
        var metadata = runCatching { controller.metadata }.getOrNull()
    }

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
        if (artwork != null && !artwork.isRecycled) fallbackArtwork = artwork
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

    /** Called for an active MiuiMediaHeaderView bind, and cleared on top-media removal. */
    fun bindHeader(controller: MediaController?, media: MediaSnapshot?, durationMs: Long = 0L) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { HyperLogger.safeRun("bindHeader") { bindHeader(controller, media, durationMs) } }
            return
        }
        headerController = controller
        headerFallback = if (controller == null && media != null) {
            val small = media.copy(artwork = media.artwork?.let(::downscaleBitmap))
            // A header drawable can be the application icon. Only MediaMetadata
            // ALBUM_ART / ART is eligible for a full-screen cover.
            ImmersiveTrack(small, null, PlaybackTimeline(durationMs), keyFor(small, null))
        } else null
        updateControllers(activeSessions)
    }

    fun togglePlayPause() = perform(MediaCommand.TOGGLE)

    fun perform(command: MediaCommand, positionMs: Long = 0L): Boolean {
        val controller = selectedControllerRef?.get()
        if (controller == null) {
            return command != MediaCommand.SEEK && headerFallback != null &&
                HyperLogger.safeRun("MiuiMediaHeader.click") { clickHeader(command) } == true
        }
        return HyperLogger.safeRun("MediaSessionTracker.perform") {
            val controls = controller.transportControls
            when (command) {
                MediaCommand.PREVIOUS -> controls.skipToPrevious()
                MediaCommand.NEXT -> controls.skipToNext()
                MediaCommand.TOGGLE -> {
                    val state = controller.playbackState?.state
                    if (state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING) {
                        controls.pause()
                    } else controls.play()
                }
                MediaCommand.SEEK -> {
                    val line = currentTrack?.timeline ?: return@safeRun false
                    if (!line.canSeek) return@safeRun false
                    controls.seekTo(positionMs.coerceIn(0L, line.durationMs))
                }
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
                headerController = null
                headerFallback = null
                activeSessions = emptyList()
                currentTrack = null
                selectedToken = null
                selectedControllerRef = null
            }
        }
    }

    private fun updateControllers(controllers: List<MediaController>) {
        val incomingTokens = LinkedHashSet<MediaSession.Token>()
        activeSessions = controllers
        // Once the manager knows this token, its removal must win over a stale header.
        if (headerController != null && controllers.any { it.sessionToken == headerController?.sessionToken }) {
            headerController = null
        }
        val candidates = headerController?.let { controllers + it } ?: controllers
        for (controller in candidates) {
            val token = controller.sessionToken ?: continue
            incomingTokens.add(token)
            if (!trackedControllers.containsKey(token)) {
                val callback = object : MediaController.Callback() {
                    override fun onPlaybackStateChanged(state: PlaybackState?) {
                        HyperLogger.safeRun("MediaCallback.onPlaybackStateChanged") {
                            trackedControllers[token]?.takeIf { it.callback === this }?.playback = state
                            publishBestSnapshot()
                        }
                    }

                    override fun onMetadataChanged(metadata: MediaMetadata?) {
                        HyperLogger.safeRun("MediaCallback.onMetadataChanged") {
                            trackedControllers[token]?.takeIf { it.callback === this }?.metadata = metadata
                            publishBestSnapshot()
                        }
                    }

                    override fun onSessionDestroyed() {
                        HyperLogger.safeRun("MediaCallback.onSessionDestroyed") {
                            if (headerController?.sessionToken == token) headerController = null
                            activeSessions = activeSessions.filterNot { it.sessionToken == token }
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
            dispatchTrack(headerFallback)
            return
        }

        selectedToken = chosen.sessionToken
        selectedControllerRef = WeakReference(chosen)

        val pkg = chosen.packageName.orEmpty()
        val appLabel = resolveAppLabel(pkg)
        val entry = trackedControllers[chosen.sessionToken] ?: return
        val metadata = entry.metadata
        val playback = entry.playback
        val state = playback?.state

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

        val album = albumCover(metadata)
        val rawArtwork = extractArtwork(metadata, pkg, album)
        val isPlaying = state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING

        val snapshot = MediaSnapshot(pkg, title, subtitle, rawArtwork?.let(::downscaleBitmap), isPlaying)
        val duration = (metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L).coerceAtLeast(0L)
        val line = PlaybackTimeline(
            durationMs = duration,
            positionMs = (playback?.position ?: 0L).coerceAtLeast(0L),
            updatedAtMs = playback?.lastPositionUpdateTime ?: 0L,
            speed = if (state == PlaybackState.STATE_PLAYING) playback.playbackSpeed else 0f,
            canSeek = duration > 0L && ((playback?.actions ?: 0L) and PlaybackState.ACTION_SEEK_TO) != 0L
        )
        val id = metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID).orEmpty()
        val trackKey = "$pkg:$id:$title:$subtitle"
        dispatchTrack(ImmersiveTrack(snapshot, album, line, "$trackKey:${album?.generationId}", trackKey))
    }

    private fun keyFor(s: MediaSnapshot, art: Bitmap?) =
        "${s.packageName}:${s.title}:${s.subtitle}:${art?.generationId}"

    private fun dispatchTrack(track: ImmersiveTrack?) {
        if (currentTrack == track) return
        currentTrack = track
        dispatchIfChanged(track?.snapshot)
        onTrackChanged(track)
    }

    private fun selectBestController(): MediaController? {
        var pausedCandidate: MediaController? = null
        var pausedScore = -1

        for (entry in trackedControllers.values) {
            val controller = entry.controller
            when (entry.playback?.state) {
                PlaybackState.STATE_PLAYING, PlaybackState.STATE_BUFFERING -> return controller
                PlaybackState.STATE_PAUSED -> {
                    val hasTitle = runCatching {
                        val md = entry.metadata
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

    private fun albumCover(metadata: MediaMetadata?): Bitmap? {
        metadata ?: return null
        val album = metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)?.takeUnless { it.isRecycled }
        val art = metadata.getBitmap(MediaMetadata.METADATA_KEY_ART)?.takeUnless { it.isRecycled }
        if (album == null) return art
        if (art == null) return album
        return if (minOf(album.width, album.height) >= minOf(art.width, art.height)) album else art
    }

    // The compact pill still accepts display and package icons.
    private fun extractArtwork(metadata: MediaMetadata?, packageName: String, album: Bitmap?): Bitmap? {
        val displayIcon = metadata?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)?.takeUnless { it.isRecycled }
        if (album != null && (displayIcon == null ||
                minOf(album.width, album.height) >= minOf(displayIcon.width, displayIcon.height))) {
            return album
        }
        if (displayIcon != null) return displayIcon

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
