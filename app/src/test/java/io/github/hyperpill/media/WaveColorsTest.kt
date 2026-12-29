package io.github.hyperpill.media

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WaveColorsTest {
    private val red = 0xffc01020.toInt()
    private val blue = 0xff1030c0.toInt()
    private val black = 0xff050505.toInt()
    private fun cover(vararg parts: Pair<Int, Int>) =
        parts.flatMap { (color, count) -> List(count) { color } }.toIntArray()

    private fun r(c: Int) = c shr 16 and 0xff
    private fun g(c: Int) = c shr 8 and 0xff
    private fun b(c: Int) = c and 0xff

    @Test fun coverWithoutColourKeepsTheOneUiPair() {
        val expected = intArrayOf(WaveColors.BACK, WaveColors.MIDDLE)
        assertArrayEquals(expected, WaveColors.pick(cover(black to 400, 0xffe8e8e8.toInt() to 176)))
        assertArrayEquals(expected, WaveColors.pick(IntArray(576)))
        assertArrayEquals(expected, WaveColors.pick(IntArray(0)))
    }

    @Test fun strongestColourOfTheCoverLeads() {
        val (back, middle) = WaveColors.pick(cover(black to 300, red to 200, blue to 76))
        assertTrue(r(back) > g(back) + 60 && r(back) > b(back) + 60)
        assertTrue(b(middle) > r(middle) && b(middle) > g(middle))
        val (swapped) = WaveColors.pick(cover(black to 300, blue to 200, red to 76))
        assertTrue(b(swapped) > r(swapped) && b(swapped) > g(swapped))
    }

    @Test fun oneColourCoverStillHasTwoLayers() {
        val (back, middle) = WaveColors.pick(cover(0xff403080.toInt() to 576))
        assertTrue(b(back) > g(back) && b(middle) > g(middle))
        assertTrue(maxOf(kotlin.math.abs(r(back) - r(middle)), kotlin.math.abs(g(back) - g(middle))) > 20)
    }

    @Test fun redAcrossTheHueSeamStaysRed() {
        val (back) = WaveColors.pick(cover(0xffc01008.toInt() to 288, 0xffc00810.toInt() to 288))
        assertEquals(g(back).toFloat(), b(back).toFloat(), 12f)
        assertTrue(r(back) > g(back) + 60)
    }

    @Test fun everyHueIsBrightEnoughAndOpaque() {
        for (step in 0 until 36) {
            val h = step / 6f
            fun part(n: Float) = (((kotlin.math.abs((h + n) % 6f - 3f) - 1f).coerceIn(0f, 1f)) * 120f).toInt()
            val dark = (0xff shl 24) or (part(0f) shl 16) or (part(4f) shl 8) or part(2f)
            for (color in WaveColors.pick(cover(dark to 576))) {
                assertEquals(0xff, color ushr 24)
                assertTrue("$step ${WaveColors.luma(color)}", WaveColors.luma(color) in 0.55f..0.95f)
            }
        }
    }
}
