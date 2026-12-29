package io.github.hyperpill.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ComposeShader
import android.graphics.PorterDuff
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.text.format.DateFormat
import android.text.TextPaint
import android.text.TextUtils
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import io.github.hyperpill.config.HyperPillConfig
import io.github.hyperpill.anim.ArtworkGate
import io.github.hyperpill.anim.CardFrame
import io.github.hyperpill.anim.ColorOsSpring
import io.github.hyperpill.anim.HeroFrame
import io.github.hyperpill.anim.ImmersiveLayoutSpec
import io.github.hyperpill.anim.ImmersiveMediaController
import io.github.hyperpill.anim.ImmersiveMediaController.State
import io.github.hyperpill.anim.MediaBox
import io.github.hyperpill.anim.SeekWave
import io.github.hyperpill.anim.Spring1D
import io.github.hyperpill.media.ImmersiveTrack
import io.github.hyperpill.media.MediaCommand
import java.text.SimpleDateFormat
import java.util.Date
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

@SuppressLint("ViewConstructor")
class ImmersiveMediaOverlayView(
    context: Context,
    /** The argument is [fallingAsleep]: that exit may outlive the usual screen-on conditions. */
    private val allowed: (Boolean) -> Boolean,
    /** Must hide the overlay or start its sleep exit. */
    private val onBlocked: () -> Unit,
    /** Runs on every animation frame, before drawing, to move the native clock with the player. */
    private val onFrame: (ImmersiveMediaController) -> Unit,
    private val onCollapsed: () -> Unit,
    private val transport: (MediaCommand, Long) -> Boolean
) : FrameLayout(context), Runnable {
    private var pill: HyperPillView? = null
    private lateinit var spec: ImmersiveLayoutSpec
    private lateinit var motion: ImmersiveMediaController
    private var track: ImmersiveTrack? = null
    private val backdrop = ImmersiveBackdrop()
    private val hero = HeroFrame()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val title = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD }
    private val artist = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val time = Paint(Paint.ANTI_ALIAS_FLAG).apply { fontFeatureSettings = "tnum" }
    private val location = IntArray(2)
    private val sceneLocation = IntArray(2)
    private val glyphs = MediaGlyphs()
    private val presses = Array(3) { Spring1D(1f, ColorOsSpring.PRESS_EXIT) }
    private val thickness = Spring1D(0f, ColorOsSpring.PRESS_EXIT)
    private val wave = SeekWave()
    private val wavePath = Path()
    private var sceneSkipped = false
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var gate = ArtworkGate()
    private var candidatePalette: ImmersiveBackdrop.Palette? = null
    private var displayedId: Int? = null
    private var displayedKey: String? = null
    private val timeout = Runnable { publishCover() }
    private val card = CardFrame()
    private val clip = Path()
    private val bounds = Rect()
    private val clockPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        color = Color.WHITE
    }
    private var clockText = ""
    private var dateText = ""
    private var showClock = true
    private val minute = object : Runnable {
        override fun run() {
            if (!active || !showClock) return
            val now = Date()
            val locale = resources.configuration.locales[0]
            clockText = DateFormat.getTimeFormat(context).format(now)
            dateText = SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, "EEEdMMM"), locale).format(now)
            sceneView.invalidate()
            postDelayed(this, 60000L - now.time % 60000L)
        }
    }

    // Keep the stock bottom area in its original parent for touch/accessibility.
    // Replay only its live shortcut display list, never snapshot any SystemUI view.
    private var shortcuts: RenderNode? = null
    private val shortcutOrigin = IntArray(2)

    private val incomingArtNode = RenderNode("ImmersiveArtIn")
    private val outgoingArtNode = RenderNode("ImmersiveArtOut")
    private val incomingText = RenderNode("ImmersiveTextIn")
    private val outgoingText = RenderNode("ImmersiveTextOut")
    private val blurSteps = IntArray(4)
    private val blur = Array<RenderEffect?>(9) { step ->
        val px = step * 2f
        if (step == 0) null else RenderEffect.createBlurEffect(px, px, Shader.TileMode.CLAMP)
    }
    private var cover: Cover? = null
    private var outgoing: Cover? = null
    private var switchFraction = 1f
    private var direction = 1
    private var nextDirection = 1
    private var lastFrame = 0L
    private var scheduled = false
    private var ambientFrame = false
    private var marquee = 0f
    private var titleWidth = 0f
    private var song = ""
    private var subtitle = ""
    private var total = ""
    private val elapsed = CharArray(16)
    private var timeStart = 0
    private var second = -1L
    private var position = 0L
    private var downX = 0f
    private var downY = 0f
    private var tracker: VelocityTracker? = null
    private var pressedIndex = -1
    private var seeking = false
    private var emptyTap = false
    private var moved = false
    private var optimisticUntil = 0L
    private var canDrag = false
    val active get() = visibility == VISIBLE
    val fallingAsleep get() = active && motion.fallingAsleep
    /** The native clock is behind this view, which draws its own small clock instead. */
    val coversClock get() = showClock
    private var coverAlpha = 1f

    // Frames may stop arriving while the panel changes power state. Never outstay the transition.
    private val sleepDeadline = Runnable { dismissImmediately() }

    private lateinit var mask: LinearGradient
    private lateinit var titleEdges: LinearGradient
    private var bleed = 0f
    private var config = HyperPillConfig.DEFAULT
    private lateinit var sheen: LinearGradient
    private val glow = RadialGradient(0f, 0f, 11f, 0x99ffffff.toInt(), 0x00ffffff, Shader.TileMode.CLAMP)

    /** Center crop once at panel resolution. No per-frame shader matrix or bitmap resampling on CPU. */
    private class Cover(val bitmap: Bitmap, side: Float, mask: Shader) {
        val plain = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.MIRROR)
        val soft: Shader
        init {
            val scale = side / min(bitmap.width, bitmap.height)
            plain.setLocalMatrix(Matrix().apply {
                setScale(scale, scale)
                postTranslate((side - bitmap.width * scale) / 2f, (side - bitmap.height * scale) / 2f)
            })
            soft = ComposeShader(plain, mask, PorterDuff.Mode.DST_IN)
        }
    }

    private val sceneView = ImmersiveBackdropCanvasView(context)
    private val controlsView = ImmersiveControlCardView(context)
    private val dockingCoverView = DockingCoverView(context)

    init {
        visibility = GONE
        addView(sceneView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(controlsView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(dockingCoverView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun applyConfig(value: HyperPillConfig) {
        config = value
        controlsView.material.configure(value)
        if (active) controlsView.syncBlur()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyConfig(config)
    }

    private inner class ImmersiveBackdropCanvasView(context: Context) : View(context) {
        override fun onDraw(canvas: Canvas) {
            // Under the native clock this view is outside dispatchDraw() below and its own check.
            if (!active || hero.size <= 0f || motion.flight <= 0f || !allowed(fallingAsleep)) return
            val save = canvas.save()
            getLocationOnScreen(sceneLocation)
            canvas.translate(-sceneLocation[0].toFloat(), -sceneLocation[1].toFloat())
            val pull = motion.pullFraction
            val screen = spec.backdropRect
            if (pull > 0f) {
                val scale = motion.pullScale
                canvas.scale(scale, scale, screen.cx, spec.safeBottom)
                clipRound(canvas, screen.width, screen.height, 64f * spec.density * pull)
            }
            backdrop.draw(canvas, motion.backdropAlpha)
            drawArtwork(canvas, 1f, aboveGlass = false)
            if (showClock && motion.clockAlpha > 0f) drawClock(canvas, motion.clockAlpha)
            canvas.restoreToCount(save)
        }
    }

    /** Keeps the cover in sight while it shrinks into the glass; the scene below it is behind the card. */
    private inner class DockingCoverView(context: Context) : View(context) {
        init {
            visibility = INVISIBLE
        }

        fun sync() {
            val shown = active && motion.coverOverGlass > 0f
            visibility = if (shown) VISIBLE else INVISIBLE
            if (shown) invalidate()
        }

        // coverOverGlass starts only after the pull transform has ended, so none is needed here.
        override fun onDraw(canvas: Canvas) {
            val opacity = motion.coverOverGlass
            if (hero.size <= 0f || motion.flight <= 0f || opacity <= 0f) return
            val save = canvas.save()
            canvas.translate(-location[0].toFloat(), -location[1].toFloat())
            drawArtwork(canvas, opacity, aboveGlass = true)
            canvas.restoreToCount(save)
        }
    }

    private inner class ImmersiveControlCardView(context: Context) : View(context) {
        val material = HyperGlassMaterial(this, 0.85f * resources.displayMetrics.density)
        private var radius = 0f

        init {
            alpha = 0f
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, radius)
                }
            }
        }

        fun syncBlur() {
            material.sync(active && isAttachedToWindow && motion.state != State.HIDDEN,
                progress = motion.flight)
        }

        // This leaf has no children or layout requests. Its actual native outline changes
        // with the shell, without remeasuring the SystemUI root or scaling the blur radius.
        fun place() {
            val scale = motion.pullScale
            val cx = spec.backdropRect.cx
            val bottom = spec.safeBottom
            val x = cx + (card.left - cx) * scale - location[0]
            val y = bottom + (card.top - bottom) * scale - location[1]
            val w = ((card.right - card.left) * scale).roundToInt().coerceAtLeast(1)
            val h = ((card.bottom - card.top) * scale).roundToInt().coerceAtLeast(1)
            if (width != w || height != h || isLayoutRequested) layout(0, 0, w, h)
            translationX = x
            translationY = y
            if (radius != card.radius * scale) {
                radius = card.radius * scale
                material.drawable.setCornerRadiusOverride(radius)
                invalidateOutline()
            }
            alpha = (motion.flight * 5f).coerceAtMost(1f)
            syncBlur()
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val media = track ?: return
            val opacity = motion.cardContentAlpha
            if (opacity <= 0f) return
            val box = spec.controlCardRect
            val save = canvas.save()
            // The existing playback spring brings up a soft white wash on pause.
            val paused = ((1f - motion.playScale) / 0.14f).coerceIn(0f, 1f)
            if (paused > 0f) {
                paint.color = Color.WHITE
                paint.alpha = (16f * paused * opacity).roundToInt()
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
            }
            canvas.scale(width / box.width, height / box.height)
            if (config.effectiveEdgeSheenEnabled && switchFraction < 1f) {
                val edge = 0.55f * box.height + 32f * spec.unit
                val sweep = (box.width + 2f * edge) * switchFraction - edge
                canvas.translate(sweep, 0f)
                paint.shader = sheen
                paint.alpha = (opacity * 255).toInt()
                canvas.drawRect(-sweep, 0f, box.width - sweep, box.height, paint)
                paint.shader = null
                canvas.translate(-sweep, 0f)
            }
            canvas.translate(-box.left, -box.top)
            drawInfo(canvas, opacity)
            drawTransport(canvas, opacity, media.snapshot.isPlaying)
            canvas.restoreToCount(save)
        }
    }

    fun show(
        host: HyperPillView, layout: ImmersiveLayoutSpec, media: ImmersiveTrack,
        useFallbackClock: Boolean, shortcutView: View?, shortcutNode: RenderNode?, nativeClock: View? = null
    ) {
        if (active) return
        placeScene(nativeClock)
        pill = host
        spec = layout
        motion = ImmersiveMediaController(layout.density)
        motion.expand()
        hero.size = 0f
        wave.reset()
        backdrop.start(layout)
        val d = layout.unit
        title.textSize = 19f * d
        artist.textSize = 14f * d
        time.textSize = 11f * d
        // Keep the hero square for layout and touch. Extend only the masked color tail.
        val side = layout.heroArtRect.height
        bleed = (layout.controlCardRect.top - layout.heroArtRect.bottom + 58f * d)
            .coerceIn(0f, side * 0.24f)
        val end = side + bleed
        val fraction = side / end
        mask = LinearGradient(0f, 0f, 0f, end,
            intArrayOf(0, 0x80000000.toInt(), Color.BLACK, Color.BLACK, 0x93000000.toInt(), 0),
            floatArrayOf(0f, 0.09f * fraction, 0.18f * fraction, 0.78f * fraction, 0.96f * fraction, 1f),
            Shader.TileMode.CLAMP)
        clockPaint.shader = LinearGradient(0f, layout.clock.top, 0f, layout.clock.bottom,
            intArrayOf(0xffe4eeff.toInt(), Color.WHITE, 0xffdce7f6.toInt(), Color.WHITE),
            floatArrayOf(0f, 0.43f, 0.85f, 1f), Shader.TileMode.CLAMP)
        clockPaint.setShadowLayer(3f * d, 0f, 1.25f * d, 0xa6000816.toInt())
        title.setShadowLayer(1.5f * d, 0f, 0.5f * d, 0x99000000.toInt())
        artist.setShadowLayer(1.5f * d, 0f, 0.5f * d, 0x99000000.toInt())
        time.setShadowLayer(1.5f * d, 0f, 0.5f * d, 0x99000000.toInt())
        val edge = 16f * d / layout.text.width
        titleEdges = LinearGradient(0f, 0f, layout.text.width, 0f,
            intArrayOf(0x00ffffff, Color.WHITE, Color.WHITE, 0x00ffffff),
            floatArrayOf(0f, edge, 1f - edge, 1f), Shader.TileMode.CLAMP)
        sheen = LinearGradient(-24f * d, 0f, 24f * d, 14f * d,
            intArrayOf(0x00ffffff, 0x40ffffff, 0x00ffffff), null, Shader.TileMode.CLAMP)
        gate = ArtworkGate()
        showClock = useFallbackClock
        shortcuts = shortcutNode
        (shortcutView?.parent as? View)?.getLocationOnScreen(shortcutOrigin)
        visibility = VISIBLE
        sceneView.visibility = VISIBLE
        minute.run()
        lastFrame = System.nanoTime()
        bind(media)
    }

    /**
     * Only the backdrop and the cover go under the native clock. Touch, the glass card and the docking
     * cover stay in this view, above the pill. The scene stays attached there while hidden, so that
     * closing never costs a layout pass.
     */
    private fun placeScene(clock: View?) {
        val host = clock?.parent as? ViewGroup ?: this
        fun target() = if (clock == null) 0 else host.indexOfChild(clock)
        if (sceneView.parent === host && (clock == null || host.indexOfChild(sceneView) == target() - 1)) return
        (sceneView.parent as? ViewGroup)?.removeView(sceneView)
        host.addView(sceneView, target(), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    /** Takes back the view that [placeScene] put into the keyguard. */
    fun detachScene() {
        if (sceneView.parent !== this) (sceneView.parent as? ViewGroup)?.removeView(sceneView)
    }

    fun bind(media: ImmersiveTrack) {
        if (!active) return
        val old = track
        track = media
        motion.setPlaying(media.snapshot.isPlaying)
        optimisticUntil = 0L
        second = -1L
        if (old?.timeline?.durationMs != media.timeline.durationMs) {
            val seconds = media.timeline.durationMs / 1000L
            total = "${seconds / 60}:" + (if (seconds % 60 < 10) "0" else "") + seconds % 60
        }
        wake()
        if (old?.mediaKey == media.mediaKey) return
        if (seeking) resetTouch()
        if (old?.trackKey != media.trackKey) {
            removeCallbacks(timeout)
            if (gate.decide(media.trackKey, null, SystemClock.uptimeMillis()) == ArtworkGate.Decision.HOLD) {
                postDelayed(timeout, ArtworkGate.TIMEOUT_MS)
            }
        }
        candidatePalette = null
        backdrop.prepare(media) { palette ->
            candidatePalette = palette
            publishCover()
        }
    }

    private fun publishCover() {
        val media = track ?: return
        val bitmap = media.cover?.takeIf { candidatePalette != null && !it.isRecycled }
        val id = if (bitmap == null) null else candidatePalette?.fingerprint
        val decision = gate.decide(media.trackKey, id, SystemClock.uptimeMillis())
        if (decision == ArtworkGate.Decision.HOLD) return
        removeCallbacks(timeout)
        if (displayedKey == media.trackKey && displayedId == id && cover?.bitmap?.isRecycled != true) return
        val change = displayedKey != null
        if (change) {
            recordLabels(outgoingText)
            recordArt(outgoingArtNode, cover)
            outgoing = cover
            direction = nextDirection
            nextDirection = 1
        }
        displayedId = id
        displayedKey = media.trackKey
        song = media.snapshot.displayTitle
        subtitle = TextUtils.ellipsize(media.snapshot.displaySubtitle, artist, spec.text.width, TextUtils.TruncateAt.END).toString()
        titleWidth = title.measureText(song)
        marquee = -26f * spec.unit
        cover = bitmap?.let { Cover(it, spec.heroArtRect.width, mask) }
        if (change) {
            recordLabels(incomingText)
            recordArt(incomingArtNode, cover)
            switchFraction = 0f
        }
        backdrop.transition(candidatePalette?.colors)
        wake()
    }

    private fun recordArt(node: RenderNode, layer: Cover?) {
        if (layer == null || layer.bitmap.isRecycled) {
            node.discardDisplayList()
            return
        }
        val size = spec.screenWidthPx
        node.setPosition(0, 0, size, size + bleed.roundToInt())
        val canvas = node.beginRecording()
        try {
            drawBitmapLayer(canvas, layer, hero.feather, 1f)
        } finally {
            node.endRecording()
        }
    }

    private fun recordLabels(node: RenderNode) {
        node.setPosition(0, 0, spec.text.width.toInt(), spec.text.height.toInt())
        val canvas = node.beginRecording()
        try {
            drawLabels(canvas, 1f)
        } finally {
            node.endRecording()
        }
    }

    private fun clearSwitch() {
        switchFraction = 1f
        outgoing = null
        outgoingArtNode.discardDisplayList()
        incomingArtNode.discardDisplayList()
        incomingText.discardDisplayList()
        outgoingText.discardDisplayList()
    }

    fun collapseImmersive(fast: Boolean = false) {
        if (!active || motion.fallingAsleep) return
        if (fast) {
            resetTouch()
            // A paused player has no running loop, so its last frame can be seconds old.
            lastFrame = System.nanoTime()
            postDelayed(sleepDeadline, SLEEP_LIMIT_MS)
        }
        motion.collapse(fast)
        wake()
    }

    /** The Pill shrinks and dims for AOD during the same frames; land where it really is. */
    private fun followPill() {
        val host = pill ?: return
        host.mediaArtworkBounds()?.let { spec.returnArtBounds = it }
        if (host.getScreenBounds(bounds)) {
            // getScreenBounds() leaves out the AOD scale because touch and the clock need the full capsule.
            val scale = if (fallingAsleep) host.capsuleScale else 1f
            val halfWidth = bounds.width() * 0.5f * scale
            val halfHeight = bounds.height() * 0.5f * scale
            val cx = bounds.exactCenterX()
            val cy = bounds.exactCenterY()
            spec.returnPillBounds = MediaBox(cx - halfWidth, cy - halfHeight, cx + halfWidth, cy + halfHeight)
        }
    }

    fun dismissImmediately() {
        if (!active) return
        removeCallbacks(this)
        removeCallbacks(sleepDeadline)
        removeCallbacks(minute)
        removeCallbacks(timeout)
        scheduled = false
        ambientFrame = false
        motion.dismissImmediately()
        controlsView.material.sync(false)
        controlsView.alpha = 0f
        dockingCoverView.visibility = INVISIBLE
        resetTouch()
        thickness.snapTo(0f)
        for (press in presses) press.snapTo(1f)
        visibility = GONE
        sceneView.visibility = INVISIBLE
        backdrop.stop()
        pill?.setImmersiveHandoff(false, 0f)
        pill = null
        cover = null
        shortcuts = null
        clearSwitch()
        coverAlpha = 1f
        track = null
        candidatePalette = null
        displayedKey = null
        displayedId = null
        nextDirection = 1
        paint.shader = null
        onCollapsed()
    }

    override fun onDetachedFromWindow() {
        dismissImmediately()
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != VISIBLE) dismissImmediately()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        getLocationOnScreen(location)
        if (sceneView.parent === this) sceneView.layout(0, 0, right - left, bottom - top)
        dockingCoverView.layout(0, 0, right - left, bottom - top)
        if (active && hero.size > 0f) controlsView.place()
    }

    private fun wake() {
        if (!active || scheduled) return
        if (ambientFrame) {
            removeCallbacks(this)
            ambientFrame = false
        }
        scheduled = true
        postOnAnimation(this)
    }

    override fun run() {
        val ambient = ambientFrame
        scheduled = false
        ambientFrame = false
        if (!active) return
        if (!isAttachedToWindow || pill?.isAttachedToWindow != true) {
            dismissImmediately()
            return
        }
        if (!allowed(fallingAsleep)) {
            onBlocked()
            if (!active) return
        }
        val media = track ?: return
        val now = System.nanoTime()
        val dt = ((now - lastFrame) * 1e-9f).coerceIn(0f, 0.05f)
        lastFrame = now
        motion.step(dt)
        if (motion.state == State.HIDDEN) {
            dismissImmediately()
            return
        }
        val p = motion.flight
        onFrame(motion)
        if (p > 0f) backdrop.advance(dt, media.snapshot.isPlaying && !fallingAsleep)
        pill?.setImmersiveHandoff(true, p)
        if (fallingAsleep) {
            followPill()
            coverAlpha = 1f - (1f - (pill?.alpha ?: 1f)) * (1f - p / 0.25f).coerceIn(0f, 1f)
        }
        spec.interpolateCard(card, p)
        spec.interpolateHero(hero, p, motion.playScale, card)
        var moving = thickness.step(dt)
        moving = wave.advance(dt, media.snapshot.isPlaying && !seeking && !fallingAsleep) || moving
        for (press in presses) moving = press.step(dt) || moving
        if (switchFraction < 1f) {
            switchFraction = (switchFraction + dt / 0.42f).coerceAtMost(1f)
            if (switchFraction == 1f) clearSwitch()
        }
        val scrolling = titleWidth > spec.text.width && motion.state == State.SHOWN && switchFraction == 1f
        if (scrolling) {
            marquee += dt * spec.unit * 26f
            if (marquee > titleWidth + 36f * spec.unit) marquee = -26f * spec.unit
        }
        val line = media.timeline
        if (!seeking && (line.speed != 0f || second < 0L || optimisticUntil != 0L)) {
            val clock = SystemClock.elapsedRealtime()
            if (clock >= optimisticUntil) {
                position = line.positionAt(clock)
                optimisticUntil = 0L
            }
        }
        if (position / 1000L != second) {
            second = position / 1000L
            timeStart = elapsed.size
            elapsed[--timeStart] = '0' + (second % 10).toInt()
            elapsed[--timeStart] = '0' + (second / 10 % 6).toInt()
            elapsed[--timeStart] = ':'
            var minutes = second / 60
            do {
                elapsed[--timeStart] = '0' + (minutes % 10).toInt()
                minutes /= 10
            } while (minutes > 0)
        }
        val busy = moving || motion.moving || motion.state == State.EXPANDING || motion.state == State.COLLAPSING ||
            scrolling || switchFraction < 1f || backdrop.changing || seeking
        // The wave needs twice the frames of the slow light, but only on the card.
        sceneSkipped = ambient && !busy && wave.visible && !sceneSkipped
        if (!sceneSkipped) sceneView.invalidate()
        controlsView.place()
        dockingCoverView.sync()
        if (busy) {
            wake()
        } else if (optimisticUntil != 0L || line.speed != 0f || (backdrop.breathing && media.snapshot.isPlaying)) {
            // No 120 Hz polling while only the slow light or playback position changes.
            ambientFrame = true
            postOnAnimationDelayed(this, if (wave.visible) 8L else 24L)
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (!active || !allowed(fallingAsleep)) return
        super.dispatchDraw(canvas)
        val save = canvas.save()
        canvas.translate(-location[0].toFloat(), -location[1].toFloat())
        val node = shortcuts
        if (canvas.isHardwareAccelerated && node != null && node.hasDisplayList()) {
            // HyperOS fades the real shortcuts underneath; hand them back with the backdrop.
            if (fallingAsleep) {
                canvas.saveLayerAlpha(0f, spec.safeBottom, spec.backdropRect.right, spec.backdropRect.bottom,
                    (motion.backdropAlpha * 255f).roundToInt())
            }
            canvas.translate(shortcutOrigin[0].toFloat(), shortcutOrigin[1].toFloat())
            canvas.drawRenderNode(node)
        }
        canvas.restoreToCount(save)
    }

    private fun clipRound(canvas: Canvas, w: Float, h: Float, r: Float) {
        clip.rewind()
        clip.addRoundRect(0f, 0f, w, h, r, r, Path.Direction.CW)
        canvas.clipPath(clip)
    }

    private fun drawClock(canvas: Canvas, alpha: Float) {
        val box = spec.clock
        val d = spec.unit
        clockPaint.textSize = 15f * d
        clockPaint.alpha = (alpha * 216).toInt()
        canvas.drawText(dateText, box.cx, box.top + 15f * d, clockPaint)
        clockPaint.textSize = 40f * d
        clockPaint.alpha = (alpha * 255).toInt()
        canvas.drawText(clockText, box.cx, box.bottom - 6f * d, clockPaint)
    }

    private val mix get() = switchFraction * switchFraction * (3f - 2f * switchFraction)

    private fun drawArtwork(canvas: Canvas, opacity: Float, aboveGlass: Boolean) {
        if (cover == null && outgoing == null) return
        val save = canvas.save()
        val fod = spec.safeFodExclusionRect
        if (!fod.isEmpty) canvas.clipOutRect(fod.left, fod.top, fod.right, fod.bottom)
        if (hero.docked) {
            // The high-FOD detour can tuck the capsule into a circle. Also
            // contain the corners of a cached, blurred cover during a skip.
            clip.rewind()
            clip.addRoundRect(card.left, card.top, card.right, card.bottom, card.radius, card.radius, Path.Direction.CW)
            canvas.clipPath(clip)
        }
        val size = hero.size
        val radius = hero.cornerRadius
        canvas.translate(hero.left, hero.top)
        val shadow = if (aboveGlass) 0f else hero.shadow
        if (shadow > 0f) {
            paint.color = backdrop.accent
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = spec.unit * 3.5f
            val offset = 6f * spec.unit * motion.flight
            for (i in 1..10) {
                val spread = i * spec.unit * 1.65f
                paint.alpha = ((11 - i) * 4.2f * shadow).toInt()
                canvas.drawRoundRect(-spread, offset - spread, size + spread, offset + size + spread,
                    radius + spread, radius + spread, paint)
            }
            paint.style = Paint.Style.FILL
        }
        val tail = bleed * hero.feather * size / spec.heroArtRect.width
        if (radius > 0f) clipRound(canvas, size, size + tail, radius)
        else canvas.clipRect(0f, 0f, size, size + tail)
        val scale = size / spec.heroArtRect.width
        canvas.scale(scale, scale)
        val t = mix
        val alpha = coverAlpha * opacity
        if (outgoing != null) drawCover(canvas, outgoing, outgoingArtNode, 1f + 0.06f * t, (1f - t) * alpha, aboveGlass)
        drawCover(canvas, cover, incomingArtNode, 0.95f + 0.05f * t, t * alpha, aboveGlass)
        canvas.restoreToCount(save)
    }

    private fun drawCover(
        canvas: Canvas, layer: Cover?, node: RenderNode, scale: Float, alpha: Float, aboveGlass: Boolean
    ) {
        if (layer == null || layer.bitmap.isRecycled || alpha <= 0f) return
        val save = canvas.save()
        val cx = spec.heroArtRect.cx
        canvas.scale(scale, scale, cx, cx)
        // A node has one alpha per frame, and the scene already uses it for the layer below the glass.
        if (!aboveGlass && switchFraction < 1f && canvas.isHardwareAccelerated && node.hasDisplayList()) {
            drawNode(canvas, node, alpha, 8)
        } else {
            drawBitmapLayer(canvas, layer, hero.feather, alpha)
        }
        canvas.restoreToCount(save)
    }

    private fun drawBitmapLayer(canvas: Canvas, layer: Cover, feather: Float, alpha: Float) {
        val side = spec.heroArtRect.width
        if (feather > 0f) {
            paint.shader = layer.soft
            paint.alpha = (255 * alpha).toInt()
            if (feather == 1f) {
                canvas.drawRect(0f, 0f, side, side + bleed, paint)
            } else {
                // Fold the tail into the square instead of cutting it off at a moving edge.
                canvas.drawRect(0f, 0f, side, side, paint)
                val save = canvas.save()
                canvas.scale(1f, feather, 0f, side)
                paint.alpha = (255 * alpha * feather).toInt()
                canvas.drawRect(0f, side, side, side + bleed, paint)
                canvas.restoreToCount(save)
            }
        }
        // Draw over the mask so the center stays opaque throughout the pause spring.
        if (feather < 1f) {
            paint.shader = layer.plain
            paint.alpha = (255 * alpha * (1f - feather)).toInt()
            canvas.drawRect(0f, 0f, side, side, paint)
        }
        paint.shader = null
    }

    private fun drawNode(canvas: Canvas, node: RenderNode, alpha: Float, steps: Int) {
        node.alpha = alpha
        val index = when (node) {
            incomingArtNode -> 0
            outgoingArtNode -> 1
            incomingText -> 2
            else -> 3
        }
        val step = ((1f - alpha) * steps + 0.5f).toInt()
        if (blurSteps[index] != step) {
            node.setRenderEffect(blur[step])
            blurSteps[index] = step
        }
        canvas.drawRenderNode(node)
    }

    private fun drawLabels(canvas: Canvas, alpha: Float) {
        val d = spec.unit
        val width = spec.text.width
        title.color = Color.WHITE
        title.alpha = (255 * alpha).toInt()
        val scrolling = titleWidth > width
        title.shader = if (scrolling) titleEdges else null
        val x = if (scrolling) -marquee.coerceAtLeast(0f) else (width - titleWidth) * 0.5f
        canvas.drawText(song, x, 18f * d, title)
        if (scrolling) canvas.drawText(song, x + titleWidth + 36f * d, 18f * d, title)
        artist.color = Color.WHITE
        artist.alpha = (191 * alpha).toInt()
        artist.textAlign = Paint.Align.CENTER
        canvas.drawText(subtitle, width * 0.5f, 39f * d, artist)
    }

    private fun drawInfo(canvas: Canvas, alpha: Float) {
        val d = spec.unit
        val box = spec.text
        val seek = spec.seek
        val save = canvas.save()
        canvas.translate(box.left, box.top)
        canvas.clipRect(0f, 0f, box.width, box.height)
        if (switchFraction < 1f && canvas.isHardwareAccelerated && incomingText.hasDisplayList()) {
            val t = mix
            val slide = 16f * d * direction
            canvas.translate(-slide * t, 0f)
            drawNode(canvas, outgoingText, alpha * (1f - t), 4)
            canvas.translate(slide, 0f)
            drawNode(canvas, incomingText, alpha * t, 4)
        } else drawLabels(canvas, alpha)
        canvas.restoreToCount(save)

        val line = track?.timeline ?: return
        val y = seek.top + 11f * d
        val r = 1.75f * (1f + thickness.value.coerceIn(0f, 1f)) * d
        val end = seek.left + seek.width * (position.toFloat() / line.durationMs.coerceAtLeast(1L)).coerceIn(0f, 1f)
        paint.color = Color.WHITE
        paint.alpha = (alpha * 70).toInt()
        canvas.drawRoundRect(seek.left, y - r, seek.right, y + r, r, r, paint)
        if (wave.visible) {
            drawWave(canvas, SeekWave.Layer.BACK, backdrop.waveBack, seek.left, end, y, 0.72f * alpha)
            drawWave(canvas, SeekWave.Layer.MIDDLE, backdrop.waveMiddle, seek.left, end, y, 0.6f * alpha)
            drawWave(canvas, SeekWave.Layer.FRONT, WAVE_FRONT, seek.left, end, y, 0.85f * alpha)
            paint.color = Color.WHITE
        }
        paint.alpha = (alpha * 238).toInt()
        canvas.drawRoundRect(seek.left, y - r, end, y + r, r, r, paint)
        val light = canvas.save()
        canvas.translate(end, y)
        canvas.scale(d, d)
        paint.shader = glow
        canvas.drawCircle(0f, 0f, 11f, paint)
        paint.shader = null
        canvas.restoreToCount(light)
        if (line.canSeek) canvas.drawCircle(end, y, r * 1.45f, paint)
        time.color = Color.WHITE
        time.alpha = ((if (seeking) 255 else 190) * alpha).toInt()
        time.textAlign = Paint.Align.LEFT
        canvas.drawText(elapsed, timeStart, elapsed.size - timeStart, seek.left, seek.bottom - 8f * d, time)
        time.textAlign = Paint.Align.RIGHT
        canvas.drawText(total, seek.right, seek.bottom - 8f * d, time)
    }

    /** Rises from the middle of the bar, which is drawn over its base. */
    private fun drawWave(
        canvas: Canvas, layer: SeekWave.Layer, color: Int, start: Float, end: Float, y: Float, alpha: Float
    ) {
        val d = spec.unit
        val width = (end - start) / d
        if (width <= 0f) return
        val step = min(WAVE_STEP, width / 16f)
        wavePath.rewind()
        wavePath.moveTo(start, y)
        var x = step
        while (x < width) {
            // Start at the top edge of the bar, so that a low crest is not hidden behind it.
            val height = wave.heightAt(layer, x, width)
            wavePath.lineTo(start + x * d, y - (height + 1.75f * (height * 2f).coerceAtMost(1f)) * d)
            x += step
        }
        wavePath.lineTo(end, y)
        wavePath.close()
        paint.color = color
        paint.alpha = (255f * alpha).toInt()
        canvas.drawPath(wavePath, paint)
    }

    private fun buttonX(i: Int) = spec.controls.cx + (i - 1) * (spec.controls.width / 2 - 30f * spec.unit)

    private fun drawTransport(canvas: Canvas, alpha: Float, playing: Boolean) {
        for (i in 0..2) {
            val save = canvas.save()
            canvas.translate(buttonX(i), spec.controls.cy)
            val s = presses[i].value * spec.unit
            canvas.scale(s, s)
            paint.color = Color.WHITE
            if (pressedIndex == i) {
                val pressed = ((1f - presses[i].value) / 0.08f).coerceIn(0f, 1f)
                paint.alpha = (255f * 0.16f * alpha * pressed).roundToInt()
                canvas.drawCircle(0f, 0f, if (i == 1) 30f else 26f, paint)
            }
            paint.alpha = (alpha * 255).roundToInt()
            if (i == 1) {
                canvas.scale(1.22f, 1.22f)
                glyphs.drawPlayPause(canvas, paint, playing)
            } else {
                glyphs.drawSkip(canvas, paint, previous = i == 0)
            }
            canvas.restoreToCount(save)
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (!active || fallingAsleep || !allowed(false)) return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN && spec.passesThrough(event.rawX, event.rawY)) return false
        return super.dispatchTouchEvent(event)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!active) return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN && spec.passesThrough(event.rawX, event.rawY)) return false
        wake()
        val x = event.rawX
        val y = event.rawY
        val dx = x - downX
        val dy = y - downY
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                resetTouch()
                if (motion.state == State.SHOWN) followPill()
                downX = x
                downY = y
                moved = false
                parent?.requestDisallowInterceptTouchEvent(true)
                tracker = VelocityTracker.obtain().also { it.addMovement(event) }
                val onSeek = spec.seek.contains(x, y)
                seeking = onSeek && track?.timeline?.canSeek == true
                if (seeking) {
                    thickness.setTarget(1f, ColorOsSpring.PRESS_ENTER)
                    seekPreview(x)
                } else if (spec.controls.contains(x, y)) {
                    for (i in 0..2) {
                        if (abs(x - buttonX(i)) <= 34f * spec.unit) {
                            pressedIndex = i
                            presses[i].setTarget(0.92f, ColorOsSpring.PRESS_ENTER)
                            break
                        }
                    }
                }
                canDrag = !onSeek
                emptyTap = !spec.heroArtRect.contains(x, y) && !spec.controlCardRect.contains(x, y)
            }
            MotionEvent.ACTION_MOVE -> {
                if (tracker == null) return false
                tracker?.addMovement(event)
                if (abs(dx) > slop || abs(dy) > slop) moved = true
                if (seeking) seekPreview(x)
                else if (canDrag && (motion.state == State.SCRUBBING_CLOSE || ImmersiveMediaController.startsClose(dx, dy, slop))) {
                    releaseButton()
                    motion.scrubClose(dy)
                }
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                motion.release(dy, 0f, cancelled = true)
                if (seeking) second = -1
                resetTouch()
            }
            MotionEvent.ACTION_UP -> {
                val velocity = tracker ?: return false
                velocity.addMovement(event)
                velocity.computeCurrentVelocity(1000)
                when {
                    seeking -> {
                        seekPreview(x)
                        if (transport(MediaCommand.SEEK, position)) optimisticUntil = SystemClock.elapsedRealtime() + 800L
                        else second = -1L
                    }
                    motion.state == State.SCRUBBING_CLOSE -> motion.release(dy, velocity.yVelocity)
                    !moved && abs(dx) <= slop && abs(dy) <= slop -> when (pressedIndex) {
                        0, 2 -> {
                            nextDirection = pressedIndex - 1
                            val action = if (pressedIndex == 0) MediaCommand.PREVIOUS else MediaCommand.NEXT
                            if (!transport(action, 0L)) nextDirection = 1
                        }
                        1 -> transport(MediaCommand.TOGGLE, 0L)
                        else -> if (emptyTap) collapseImmersive()
                    }
                }
                resetTouch()
            }
        }
        return true
    }

    private fun seekPreview(x: Float) {
        val fraction = ((x - spec.seek.left) / spec.seek.width).coerceIn(0f, 1f)
        position = ((track?.timeline?.durationMs ?: 0L) * fraction.toDouble()).toLong()
    }

    private fun releaseButton() {
        if (pressedIndex >= 0) presses[pressedIndex].setTarget(1f, ColorOsSpring.PRESS_EXIT)
        pressedIndex = -1
    }

    private fun resetTouch() {
        if (tracker != null) parent?.requestDisallowInterceptTouchEvent(false)
        tracker?.recycle()
        tracker = null
        releaseButton()
        thickness.setTarget(0f, ColorOsSpring.PRESS_EXIT)
        seeking = false
    }

    private companion object {
        const val SLEEP_LIMIT_MS = 600L
        const val WAVE_STEP = 3f
        const val WAVE_FRONT = 0xfff0f0fa.toInt()
    }
}
