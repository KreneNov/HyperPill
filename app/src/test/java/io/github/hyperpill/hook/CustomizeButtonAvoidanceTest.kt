package io.github.hyperpill.hook

import io.github.hyperpill.anim.MorphBounds
import io.github.hyperpill.model.DeviceScreenMetrics
import io.github.hyperpill.model.PillPlacementMode
import io.github.hyperpill.model.PillPlacementResolver
import io.github.hyperpill.model.PlacementRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomizeButtonAvoidanceTest {
    private val xiaomi14 = DeviceScreenMetrics.XIAOMI_14
    private val ultrasonic = DeviceScreenMetrics(1440, 3200, 3.5f, PlacementRect(605, 2350, 835, 2580))

    /** custom_lockscreen_button in the uiautomator dump of the Xiaomi 14. */
    private val xiaomi14Button = MorphBounds(328f, 2176f, 872f, 2284f)

    private fun pill(m: DeviceScreenMetrics, lift: Float = 0f): MorphBounds {
        val height = 45f * m.density
        val bottom = PillPlacementResolver.resolve(m, height.toInt(), (152 * m.density).toInt(), lift).targetBottomPx
        val halfWidth = 100f * m.density
        return MorphBounds(m.screenWidthPx / 2f - halfWidth, bottom - height, m.screenWidthPx / 2f + halfWidth, bottom)
    }

    private fun button(m: DeviceScreenMetrics, bottom: Float) = MorphBounds(
        m.screenWidthPx / 2f - 90f * m.density, bottom - 36f * m.density,
        m.screenWidthPx / 2f + 90f * m.density, bottom
    )

    private fun deltaY(
        button: MorphBounds, pill: MorphBounds, gapPx: Float = 36f, pillShown: Boolean = true,
        stackExpanded: Boolean = false, immersiveShown: Boolean = false, inAod: Boolean = false
    ) = CustomizeButtonAvoidance.deltaY(button, pill, gapPx, pillShown, stackExpanded, immersiveShown, inAod)

    @Test fun xiaomi14ButtonMovesToExactly12dpAboveThePill() {
        val pill = pill(xiaomi14)
        val delta = deltaY(xiaomi14Button, pill)
        assertTrue("delta=$delta", delta < 0f)
        assertEquals(12f * xiaomi14.density, pill.top - (xiaomi14Button.bottom + delta), 0.01f)
    }

    @Test fun pillLiftedClearOfTheButtonLeavesItAlone() {
        assertEquals(0f, deltaY(xiaomi14Button, pill(xiaomi14, lift = 120f)), 0f)
    }

    @Test fun smallLiftThatStillOverlapsMovesTheButtonWithThePill() {
        val pill = pill(xiaomi14, lift = 30f)
        assertEquals(36f, pill.top - (xiaomi14Button.bottom + deltaY(xiaomi14Button, pill)), 0.01f)
    }

    @Test fun pillBelowTheSensorLeavesAButtonAboveTheSensorAlone() {
        val placement = PillPlacementResolver.resolve(ultrasonic, 158, 532, 0f)
        assertEquals(PillPlacementMode.BELOW_FOD, placement.resolvedMode)
        val aboveSensor = button(ultrasonic, bottom = 2350f - 7f * ultrasonic.density)
        assertEquals(0f, deltaY(aboveSensor, pill(ultrasonic), gapPx = 42f), 0f)
    }

    /** HyperOS puts the button into the shortcut row when gxzw position is not "low": a real overlap. */
    @Test fun pillBelowTheSensorPushesABottomRowButtonUpButNotOntoTheSensor() {
        val bottomRow = button(ultrasonic, bottom = 3200f - 36.5f * ultrasonic.density)
        val pill = pill(ultrasonic)
        val delta = deltaY(bottomRow, pill, gapPx = 42f)
        assertEquals(42f, pill.top - (bottomRow.bottom + delta), 0.01f)
        assertTrue(bottomRow.top + delta > PillPlacementResolver.resolve(ultrasonic, 158, 532, 0f).safeFodExclusionRect.bottom)
    }

    @Test fun sideBySideIsNotAnOverlap() {
        val pill = pill(xiaomi14)
        val beside = MorphBounds(pill.right, pill.top, pill.right + 200f, pill.bottom)
        assertEquals(0f, deltaY(beside, pill), 0f)
    }

    @Test fun onlyACollapsedVisiblePillMovesTheButton() {
        val pill = pill(xiaomi14)
        assertEquals(0f, deltaY(xiaomi14Button, pill, stackExpanded = true), 0f)
        assertEquals(0f, deltaY(xiaomi14Button, pill, immersiveShown = true), 0f)
        assertEquals(0f, deltaY(xiaomi14Button, pill, inAod = true), 0f)
        assertEquals(0f, deltaY(xiaomi14Button, pill, pillShown = false), 0f)
    }

    @Test fun brokenOrMissingBoundsNeverMoveTheButton() {
        val pill = pill(xiaomi14)
        val bad = listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)
        for (v in bad) {
            assertEquals(0f, deltaY(xiaomi14Button, pill.copy(top = v)), 0f)
            assertEquals(0f, deltaY(xiaomi14Button, pill.copy(bottom = v)), 0f)
            assertEquals(0f, deltaY(xiaomi14Button, pill.copy(left = v)), 0f)
            assertEquals(0f, deltaY(xiaomi14Button.copy(bottom = v), pill), 0f)
            assertEquals(0f, deltaY(xiaomi14Button.copy(right = v), pill), 0f)
            assertEquals(0f, deltaY(xiaomi14Button, pill, gapPx = v), 0f)
        }
        assertEquals(0f, deltaY(MorphBounds(600f, 2200f, 600f, 2200f), pill), 0f)
        assertEquals(0f, deltaY(xiaomi14Button, MorphBounds()), 0f)
    }

    @Test fun offsetIsAddedToHyperOsValueAndTakenBackCleanly() {
        val offset = TranslationOffset()
        var y = 5f
        y = offset.place(y, -100f)
        assertEquals(-95f, y, 0f)
        y = offset.place(y, -228f)
        assertEquals(-223f, y, 0f)
        y = offset.place(y, 0f)
        assertEquals(5f, y, 0f)
    }

    @Test fun aValueHyperOsWritesMeanwhileBecomesTheNewBase() {
        val offset = TranslationOffset()
        offset.place(0f, -228f)
        val y = offset.place(30f, -228f)
        assertEquals(-198f, y, 0f)
        assertEquals(30f, offset.place(y, 0f), 0f)
        offset.place(0f, -228f)
        assertEquals("HyperOS wrote last: keep its value", 12f, offset.place(12f, 0f), 0f)
    }
}
