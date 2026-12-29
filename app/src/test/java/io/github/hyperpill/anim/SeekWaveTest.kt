package io.github.hyperpill.anim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SeekWaveTest {
    private val frame = 1f / 60f

    private fun playing() = SeekWave().apply { repeat(180) { advance(frame, true) } }

    private fun SeekWave.sample(layer: SeekWave.Layer, width: Float = 220f) =
        (0..220).map { heightAt(layer, it * width / 220f, width) }

    @Test fun staysInsideTheGapAboveTheBar() {
        val wave = SeekWave()
        repeat(400) {
            wave.advance(frame, true)
            for (layer in SeekWave.Layer.entries) for (h in wave.sample(layer)) {
                assertTrue("$layer $h", h in 0f..layer.height)
            }
        }
    }

    @Test fun isFlatAtBothEndsForEveryPlayedWidth() {
        val wave = playing()
        for (layer in SeekWave.Layer.entries) for (width in listOf(0f, 1f, 30f, 116f, 328f)) {
            assertEquals(0f, wave.heightAt(layer, 0f, width), 0f)
            assertEquals(0f, wave.heightAt(layer, width, width), 0f)
            assertTrue(wave.heightAt(layer, width * 0.99f, width) < 0.3f)
        }
    }

    /** Highest point of any layer over one whole period. */
    private fun peak(width: Float): Float {
        val wave = playing()
        return (0 until 84).maxOf {
            wave.advance(frame, true)
            SeekWave.Layer.entries.maxOf { layer -> wave.sample(layer, width).max() }
        }
    }

    @Test fun waveIsAlreadyClearEarlyInTheSong() {
        // 12 s into a 4:18 song on a Xiaomi 14 is a bar of 15 units.
        assertTrue("${peak(15f)}", peak(15f) > 4f)
        assertTrue("${peak(40f)}", peak(40f) > 7.5f)
    }

    @Test fun waveGrowsFromNothingWithoutSteps() {
        assertTrue(peak(0.5f) < 1f)
        var before = 0f
        for (width in listOf(0.5f, 4f, 10f, 20f, 40f, 116f, 328f)) {
            val now = peak(width)
            assertTrue("$width: $before -> $now", now >= before - 0.3f)
            before = now
        }
    }

    @Test fun crestsRunTowardsTheThumb() {
        val wave = playing()
        val layer = SeekWave.Layer.BACK
        fun crest() = (60..160).maxBy { wave.heightAt(layer, it.toFloat(), 220f) }
        var before = crest()
        var forward = 0
        repeat(40) {
            wave.advance(frame, true)
            val now = crest()
            if (now > before) forward++
            // The only way back is a jump to the next crest entering from the left.
            else assertTrue("$before -> $now", now == before || before - now > 20)
            before = now
        }
        assertTrue("$forward", forward > 15)
    }

    @Test fun loopIsSeamless() {
        val wave = playing()
        val start = SeekWave.Layer.entries.map { wave.sample(it) }
        repeat(100) { wave.advance(SeekWave.PERIOD / 100f, true) }
        SeekWave.Layer.entries.forEachIndexed { i, layer ->
            wave.sample(layer).zip(start[i]).forEach { (a, b) -> assertEquals(b, a, 0.02f) }
        }
    }

    @Test fun pausingSinksSmoothlyAndThenStops() {
        val wave = playing()
        var before = wave.sample(SeekWave.Layer.BACK).max()
        var frames = 0
        while (wave.advance(frame, false)) {
            val now = wave.sample(SeekWave.Layer.BACK).max()
            assertTrue("jump $before -> $now", before - now < 1.5f)
            before = now
            assertTrue("must settle", ++frames < 120)
        }
        assertFalse(wave.visible)
        assertEquals(0f, wave.sample(SeekWave.Layer.BACK).max(), 0f)
        assertFalse("no more frames while paused", wave.advance(frame, false))
    }
}
