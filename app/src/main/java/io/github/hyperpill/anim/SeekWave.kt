package io.github.hyperpill.anim

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/**
 * The One UI style wave on the played part of the seek bar: three overlapping crests that run towards
 * the thumb and lie flat at both ends. Lengths are in layout units, measured from the start of the bar.
 */
class SeekWave {
    enum class Layer(val height: Float, val length: Float, val offset: Float) {
        BACK(9f, 116f, 0.08f),
        MIDDLE(6f, 58f, 0.88f),
        FRONT(5.5f, 58f, 0.40f)
    }

    private val level = Spring1D(0f, LEVEL, valueThreshold = 0.004f)
    private var phase = 0f

    val visible get() = level.value > 0f

    fun reset() {
        level.snapTo(0f)
        phase = 0f
    }

    /** Returns true while the wave rises or sinks. The crests keep running until it is flat. */
    fun advance(dt: Float, playing: Boolean): Boolean {
        level.setTarget(if (playing) 1f else 0f)
        val moving = level.step(dt)
        // Every layer shifts by whole crests in one period, so wrapping here never shows.
        if (visible) phase = (phase + dt / PERIOD) % 1f
        return moving
    }

    fun heightAt(layer: Layer, x: Float, playedWidth: Float): Float {
        if (!visible || x <= 0f || x >= playedWidth) return 0f
        // Near the start of a song the crests are shorter instead of flat, so the wave still reads.
        val grown = (playedWidth / FULL_WIDTH).coerceAtMost(1f)
        val length = layer.length * grown.coerceAtLeast(SHORTEST)
        val room = (playedWidth / FULL_HEIGHT_WIDTH).coerceAtMost(1f).pow(0.6f)
        val taper = sin(PI.toFloat() * x / playedWidth).coerceAtLeast(0f).pow(1f + grown)
        val crest = 0.5f + 0.5f * cos(2f * PI.toFloat() * (x / length - layer.offset - phase))
        return layer.height * level.value * room * taper * crest
    }

    companion object {
        const val PERIOD = 1.4f
        private const val FULL_WIDTH = 116f
        private const val FULL_HEIGHT_WIDTH = 40f
        private const val SHORTEST = 0.45f
        private val LEVEL = SpringSpec(bounce = 0f, response = 0.5f)
    }
}
