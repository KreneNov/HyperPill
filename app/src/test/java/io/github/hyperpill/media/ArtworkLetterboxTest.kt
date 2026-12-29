package io.github.hyperpill.media

import org.junit.Assert.assertEquals
import org.junit.Test

class ArtworkLetterboxTest {
    private val black = 0xff040206.toInt()
    private val purple = 0xff4e005a.toInt()

    private fun image(w: Int, h: Int, color: (Int, Int) -> Int) = IntArray(w * h) { color(it % w, it / w) }

    @Test fun youtubeThumbnailLosesItsBakedInBars() {
        // 480x360 with a 16:9 picture: a dark cover in the middle, flat colour on both sides.
        val pixels = image(48, 360) { x, y ->
            if (y < 45 || y >= 315) black else if (x < 11 || x >= 37 || (x + y) % 5 == 0) purple else black
        }
        assertEquals(45, ArtworkLetterbox.barRows(pixels, 48, 360))
    }

    @Test fun ordinaryCoversStayWhole() {
        assertEquals(0, ArtworkLetterbox.barRows(image(48, 300) { _, _ -> purple }, 48, 300))
        assertEquals(0, ArtworkLetterbox.barRows(image(48, 300) { _, _ -> black }, 48, 300))
        // A small logo on black is the design of the cover, not a letterbox.
        val logo = image(48, 300) { x, y -> if (x in 21..26 && y in 60..239) purple else black }
        assertEquals(0, ArtworkLetterbox.barRows(logo, 48, 300))
        val thin = image(48, 300) { _, y -> if (y < 4 || y >= 296) black else purple }
        assertEquals(0, ArtworkLetterbox.barRows(thin, 48, 300))
        val uneven = image(48, 300) { _, y -> if (y < 60 || y >= 280) black else purple }
        assertEquals(0, ArtworkLetterbox.barRows(uneven, 48, 300))
        val whiteBars = image(48, 300) { _, y -> if (y < 40 || y >= 260) -1 else purple }
        assertEquals(0, ArtworkLetterbox.barRows(whiteBars, 48, 300))
    }
}
