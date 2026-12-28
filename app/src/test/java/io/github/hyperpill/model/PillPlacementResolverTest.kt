package io.github.hyperpill.model

import io.github.hyperpill.config.HyperPillConfig
import io.github.hyperpill.ui.HyperPillView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

class PillPlacementResolverTest {
    private val xiaomi14 = DeviceScreenMetrics(1200, 2670, 3f, PlacementRect(491, 2282, 709, 2500))
    private val xiaomi13 = DeviceScreenMetrics(1080, 2400, 2.75f, PlacementRect(450, 2020, 630, 2200))
    private val ultrasonic = DeviceScreenMetrics(1440, 3200, 3.5f, PlacementRect(605, 2350, 835, 2580))
    private val sideFingerprint = DeviceScreenMetrics(1080, 2400, 2.75f, fodRect = null)

    private fun pillHeight(m: DeviceScreenMetrics, dp: Int = HyperPillConfig.DEFAULT_PILL_HEIGHT_DP) =
        (dp * m.density).roundToInt()

    private fun resolve(
        m: DeviceScreenMetrics,
        lift: Float = 0f,
        heightDp: Int = HyperPillConfig.DEFAULT_PILL_HEIGHT_DP,
        minWidthDp: Int = HyperPillConfig.DEFAULT.pillMinWidthDp
    ) = PillPlacementResolver.resolve(m, pillHeight(m, heightDp), (minWidthDp * m.density).roundToInt(), lift)

    private fun pillRect(m: DeviceScreenMetrics, bottom: Float, widthPx: Int, heightPx: Int): FloatArray {
        val left = (m.screenWidthPx - widthPx) / 2f
        return floatArrayOf(left, bottom - heightPx, left + widthPx, bottom)
    }

    private fun bottomSafeY(m: DeviceScreenMetrics) = m.screenHeightPx - 48f * m.density

    private fun overlaps(a: FloatArray, l: Float, t: Float, r: Float, b: Float) =
        a[0] < r && a[2] > l && a[1] < b && a[3] > t

    private fun assertSafe(label: String, m: DeviceScreenMetrics, r: PillPlacementResult, heightPx: Int) {
        for (v in listOf(r.targetBottomPx, r.maxBottomPx, r.minBottomPx, r.shellMinTopPx, r.cardSinkLimitPx)) {
            assertTrue("$label: not finite in $r", v.isFinite())
        }
        assertTrue("$label: $r", r.minBottomPx <= r.targetBottomPx && r.targetBottomPx <= r.maxBottomPx)
        assertTrue("$label: width $r", r.maxPillWidthPx in 1..(m.screenWidthPx * 0.86f).toInt())
        assertTrue("$label: rests under the safe line in $r", r.targetBottomPx <= bottomSafeY(m))
        // "Charging xx%" (HyperOS: 12dp margin + one 18.4dp line), with the page dots (5dp + 3dp) under the pill.
        val chargingTextTop = m.screenHeightPx - 31f * m.density
        assertTrue("$label: dots reach the charging text in $r", r.maxBottomPx + 8f * m.density <= chargingTextTop)
        // Every bottom a spring or a finger can reach, not only the resting one.
        for (bottom in listOf(r.minBottomPx, r.targetBottomPx, r.maxBottomPx)) {
            val pill = pillRect(m, bottom, r.maxPillWidthPx, heightPx)
            assertTrue("$label: off screen at $bottom", pill[1] >= 0f && pill[3] <= m.screenHeightPx)
            m.fodRect?.let {
                assertFalse("$label: covers the sensor at $bottom",
                    overlaps(pill, it.left.toFloat(), it.top.toFloat(), it.right.toFloat(), it.bottom.toFloat()))
            }
            val shortcut = 109f * m.density
            val top = m.screenHeightPx - shortcut
            assertFalse("$label: covers a shortcut at $bottom",
                overlaps(pill, 0f, top, shortcut - 1f, m.screenHeightPx.toFloat()) ||
                    overlaps(pill, m.screenWidthPx - shortcut + 1f, top, m.screenWidthPx.toFloat(), m.screenHeightPx.toFloat()))
        }
    }

    @Test fun xiaomi14_restsAboveTheSensorAndItsTouchRegion() {
        val r = resolve(xiaomi14)
        assertEquals(PillPlacementMode.ABOVE_FOD, r.resolvedMode)
        // 2239 (stock touch region) - 4dp touch padding; more than the 16dp ColorOS asks for.
        assertEquals(2227f, r.targetBottomPx, 0f)
        assertTrue(2282f - r.targetBottomPx >= 16f * 3f)
        assertEquals(2258f, r.maxBottomPx, 0f)
        // Same generous width as v3.0.1: the pill is far above the shortcuts.
        assertEquals(1032, r.maxPillWidthPx)
        assertSafe("xiaomi14", xiaomi14, r, pillHeight(xiaomi14))
    }

    @Test fun exclusionRectMatchesTheStockTouchRegion() {
        // MiuiGxzwIconView#caculateRegion grows the icon by 20% on every side.
        val r = resolve(xiaomi14)
        assertEquals(PlacementRect(448, 2239, 752, 2543), r.safeFodExclusionRect)
        for ((name, m) in mapOf("x14" to xiaomi14, "x13" to xiaomi13, "ultra" to ultrasonic))
            for (heightDp in listOf(38, 45, 52)) for (lift in listOf(0f, 60f, 120f, 1e6f)) {
                val p = resolve(m, lift, heightDp)
                val pad = HyperPillView.VERTICAL_TOUCH_PAD_DP * m.density
                val top = p.targetBottomPx - pillHeight(m, heightDp) - pad
                assertTrue("$name h=$heightDp lift=$lift gives touches to ${p.safeFodExclusionRect}: $p",
                    p.targetBottomPx + pad <= p.safeFodExclusionRect.top || top >= p.safeFodExclusionRect.bottom)
            }
    }

    @Test fun xiaomi13_lowOpticalSensor_goesAbove() {
        val r = resolve(xiaomi13)
        assertEquals(PillPlacementMode.ABOVE_FOD, r.resolvedMode)
        // Touch region starts 20% of 180px above the ring; the 4dp touch padding ends there.
        assertEquals(2020f - 36f - 11f, r.targetBottomPx, 0f)
        assertSafe("xiaomi13", xiaomi13, r, pillHeight(xiaomi13))
    }

    @Test fun ultrasonicHighSensor_goesBelowBetweenTheShortcuts() {
        val r = resolve(ultrasonic)
        val h = pillHeight(ultrasonic)
        assertEquals(PillPlacementMode.BELOW_FOD, r.resolvedMode)
        assertEquals(3200f - 48f * 3.5f, r.targetBottomPx, 0f)
        assertTrue(r.targetBottomPx - h >= ultrasonic.fodRect!!.bottom + 16f * 3.5f)
        assertTrue("still a usable pill: $r", r.maxPillWidthPx >= 152f * 3.5f)
        assertSafe("ultrasonic", ultrasonic, r, h)
    }

    @Test fun sideFingerprint_restsAboveTheChargingText() {
        val r = resolve(sideFingerprint)
        assertEquals(PillPlacementMode.AUTO, r.resolvedMode)
        assertEquals(2400f - 48f * 2.75f, r.targetBottomPx, 0f)
        assertTrue(r.safeFodExclusionRect.isEmpty)
        assertSafe("side", sideFingerprint, r, pillHeight(sideFingerprint))
    }

    @Test fun threeButtonNavigationPushesTheBottomPillUp() {
        val r = resolve(sideFingerprint.copy(bottomInsetPx = 150))
        assertEquals(2400f - 150f, r.targetBottomPx, 0f)
        assertTrue(r.maxBottomPx <= 2400f - 150f)
    }

    @Test fun narrowGapMovesThePillAboveTheShortcutRow() {
        // Large display size: 1080 px at 3.3 leaves 109 dp between the shortcuts.
        val m = sideFingerprint.copy(density = 3.3f)
        val r = resolve(m)
        assertEquals(2400f - 109f * 3.3f, r.targetBottomPx, 1f)
        assertTrue(r.maxPillWidthPx >= (152 * 3.3f).toInt())
        assertSafe("narrow", m, r, pillHeight(m))
    }

    @Test fun liftMovesThePillUpAndIsClamped() {
        assertEquals(2227f - 60f, resolve(xiaomi14, lift = 60f).targetBottomPx, 0f)
        val high = resolve(ultrasonic, lift = 100_000f)
        assertEquals(high.minBottomPx, high.targetBottomPx, 0f)
        assertTrue(high.targetBottomPx - pillHeight(ultrasonic) >= ultrasonic.fodRect!!.bottom + 16f * 3.5f)
        for (m in listOf(xiaomi14, ultrasonic, sideFingerprint)) {
            val rest = resolve(m).targetBottomPx
            for (lift in 0..HyperPillConfig.MAX_VERTICAL_LIFT_PX)
                assertEquals("every step of the slider moves the pill", rest - lift, resolve(m, lift.toFloat()).targetBottomPx, 0f)
            assertEquals("never lower than the resting spot", rest, resolve(m, -100_000f).targetBottomPx, 0f)
        }
    }

    @Test fun goesBelowOnlyWithRoomForThePillAndEightDp() {
        // 2670 - 48dp = 2526 is the safe line; 16dp + 45dp + 8dp under the ring need 207 px of it.
        fun withFodBottom(y: Int) = xiaomi14.copy(fodRect = PlacementRect(491, y - 218, 709, y))
        assertEquals(PillPlacementMode.BELOW_FOD, resolve(withFodBottom(2526 - 207)).resolvedMode)
        assertEquals(PillPlacementMode.ABOVE_FOD, resolve(withFodBottom(2526 - 206)).resolvedMode)
        for (m in listOf(xiaomi13, xiaomi14))
            for (heightDp in HyperPillConfig.MIN_PILL_HEIGHT_DP..HyperPillConfig.MAX_PILL_HEIGHT_DP)
                assertEquals("low sensor, h=$heightDp", PillPlacementMode.ABOVE_FOD, resolve(m, heightDp = heightDp).resolvedMode)
    }

    @Test fun changingLiftLiveMovesThePillWithoutTouchingTheSensor() {
        // The user's phone: 52dp pill, lift dragged from 0 to 120.
        val resting = resolve(xiaomi14, 0f, 52)
        val lifted = resolve(xiaomi14, 120f, 52)
        assertSafe("lifted", xiaomi14, lifted, pillHeight(xiaomi14, 52))
        assertEquals(2227f, resting.targetBottomPx, 0f)
        assertEquals(2107f, lifted.targetBottomPx, 0f)
        assertEquals("the clock makes room too", 120f, resting.clockLimitPx - lifted.clockLimitPx, 0f)
        assertNotEquals("an unchanged result would be skipped by the coordinator", resting, lifted)
        assertEquals("and back", resting, resolve(xiaomi14, 0f, 52))
    }

    @Test fun belowTheSensorCardsAndShellEachKeepToTheirOwnSide() {
        val r = resolve(ultrasonic)
        val fod = ultrasonic.fodRect!!
        assertTrue("cards stop above the ring", r.cardSinkLimitPx <= fod.top - 8f * 3.5f)
        assertTrue("the shell stays under the ring", r.shellMinTopPx >= fod.bottom)
        assertTrue(r.shellMinTopPx <= r.targetBottomPx - pillHeight(ultrasonic))
        assertTrue("the clock stops above the ring", r.clockLimitPx <= fod.top - 16f * 3.5f)
        val above = resolve(xiaomi14)
        assertEquals(0f, above.shellMinTopPx, 0f)
        assertEquals(above.targetBottomPx, above.cardSinkLimitPx, 0f)
    }

    @Test fun everySizeLiftAndDensityStaysSafe() {
        val densities = listOf(0.8f, 0.9f, 1f, 1.1f, 1.25f)
        var checked = 0
        for ((name, base) in mapOf("x14" to xiaomi14, "x13" to xiaomi13, "ultra" to ultrasonic, "side" to sideFingerprint)) {
            for (scale in densities)
                for (heightDp in listOf(38, 45, 52)) for (minWidthDp in listOf(136, 152, 186))
                    for (lift in listOf(-1e6f, 0f, 37f, 120f, 1e6f, Float.NaN, Float.POSITIVE_INFINITY)) {
                        val m = base.copy(density = base.density * scale)
                        val r = resolve(m, lift, heightDp, minWidthDp)
                        assertSafe("$name x$scale h=$heightDp w=$minWidthDp lift=$lift", m, r, pillHeight(m, heightDp))
                        checked++
                    }
        }
        assertEquals(4 * 5 * 3 * 3 * 7, checked)
    }

    @Test fun resolutionSwitchKeepsTheSamePlace() {
        // WQHD+ -> FHD+ on the same panel scales every coordinate by 0.75.
        val low = DeviceScreenMetrics(1080, 2400, 2.625f, PlacementRect(454, 1763, 626, 1935))
        val a = resolve(ultrasonic)
        val b = resolve(low)
        assertEquals(a.resolvedMode, b.resolvedMode)
        assertEquals(a.targetBottomPx * 0.75f, b.targetBottomPx, 1.5f)
    }

    @Test fun brokenMetricsNeverThrowOrProduceNaN() {
        for (m in listOf(
            DeviceScreenMetrics(0, 0, 0f, null),
            DeviceScreenMetrics(-5, 2670, Float.NaN, xiaomi14.fodRect),
            DeviceScreenMetrics(1200, 2670, Float.POSITIVE_INFINITY, PlacementRect(0, 0, 1200, 2670)),
            DeviceScreenMetrics(1200, 2670, 3f, PlacementRect(700, 2500, 400, 2200))
        )) {
            val r = PillPlacementResolver.resolve(m, 0, 0, Float.NaN)
            assertTrue("$m -> $r", r.targetBottomPx.isFinite() && r.maxBottomPx.isFinite() && r.targetBottomPx > 0f)
        }
    }

    @Test fun modeRoundTripsAndUnknownValuesMeanAuto() {
        assertEquals(listOf("auto", "above_fod", "below_fod"), PillPlacementMode.entries.map { it.prefValue })
        for (mode in PillPlacementMode.entries) assertEquals(mode, PillPlacementMode.fromPref(mode.prefValue))
        for (raw in listOf(null, "", "sideways")) assertEquals(PillPlacementMode.AUTO, PillPlacementMode.fromPref(raw))
    }
}
