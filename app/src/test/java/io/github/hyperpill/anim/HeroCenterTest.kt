package io.github.hyperpill.anim

import io.github.hyperpill.model.DeviceScreenMetrics
import io.github.hyperpill.model.PillPlacementResolver
import io.github.hyperpill.model.PlacementRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt

class HeroCenterTest {
    @Test fun centersEarlyInBothDirectionsWithoutCrossingFodOrScreenEdges() {
        for (m in listOf(
            DeviceScreenMetrics.XIAOMI_14,
            DeviceScreenMetrics(1440, 3200, 3.5f, PlacementRect(605, 2350, 835, 2580)),
            DeviceScreenMetrics(1080, 2400, 2.75f, fodRect = null)
        )) {
            val d = m.density
            val placement = PillPlacementResolver.resolve(m, (45*d).roundToInt(), (152*d).roundToInt(), 0f)
            val f = placement.safeFodExclusionRect
            val x = m.screenWidthPx / 2f
            val y = placement.targetBottomPx
            val shell = MediaBox(x - 76*d, y - 45*d, x + 76*d, y)
            val art = MediaBox(shell.left + 6*d, y - 38*d, shell.left + 38*d, y - 6*d)
            val spec = ImmersiveLayoutSpec(m.screenWidthPx, m.screenHeightPx, d, shell, art, f)
            for (scale in listOf(1f, 0.86f)) {
                val frame = HeroFrame()
                var lastX = art.cx
                for (step in 0..2000) {
                    val p = (1000 - abs(1000 - step)) / 1000f
                    spec.interpolateHero(frame, p, scale)
                    val center = frame.left + frame.size / 2
                    assertTrue(frame.size.isFinite() && center.isFinite() && frame.top.isFinite())
                    assertTrue(frame.left >= 0 && frame.left + frame.size <= m.screenWidthPx)
                    assertTrue(frame.top >= 0 && frame.top + frame.size <= m.screenHeightPx)
                    assertTrue(f.isEmpty || frame.left + frame.size <= f.left || frame.top >= f.bottom ||
                        frame.top + frame.size <= f.top)
                    assertTrue(abs(center - lastX) < 4 * d)
                    if (p >= 0.35f) assertEquals("progress $p", x, center, 0.01f)
                    if (p == 0f) assertEquals(art.cx, center, 0.01f)
                    lastX = center
                }
            }
        }
    }
}
