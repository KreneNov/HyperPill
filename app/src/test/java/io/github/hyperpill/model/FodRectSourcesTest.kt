package io.github.hyperpill.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FodRectSourcesTest {
    private val placeholder = PlacementRect(453, 1640, 626, 1813)
    private val xiaomi14 = PlacementRect(491, 2282, 709, 2500)

    private fun FodRectSources.on(w: Int, h: Int) = resolve(w, h)

    @Test fun stockRectWinsWhenTheDeviceDeclaresItsSensor() {
        val s = FodRectSources(true, "491,2282", "218,218", stockRect = xiaomi14)
        assertEquals(xiaomi14, s.on(1200, 2670))
    }

    @Test fun stockPlaceholderIsNotASensor() {
        assertNull(FodRectSources(false, "", "", stockRect = placeholder).on(1080, 2400))
        // MIUI returns the placeholder without telling when the properties are missing.
        assertNull(FodRectSources(null, null, null, stockRect = placeholder).on(1080, 2340))
    }

    @Test fun propertiesReplaceAMissingStockMethodAndScaleWithTheResolution() {
        val s = FodRectSources(true, "605,2350", "230,230", physicalWidthPx = 1440, physicalHeightPx = 3200)
        assertEquals(PlacementRect(605, 2350, 835, 2580), s.on(1440, 3200))
        assertEquals(PlacementRect(453, 1762, 625, 1934), s.on(1080, 2400))
    }

    @Test fun malformedPropertiesFallThroughToAosp() {
        val aosp = PlacementRect(450, 2020, 630, 2200)
        for (bad in listOf("", "12", "a,b", "99999,99999", "-4,10")) {
            assertEquals(bad, aosp, FodRectSources(true, bad, "180,180", aospRect = aosp).on(1080, 2400))
        }
    }

    @Test fun noSensorFlagMeansNoRect() {
        assertNull(FodRectSources(false, "", "").on(1200, 2670))
        assertNull(FodRectSources(false, null, null).on(1200, 2670))
    }

    @Test fun xiaomi14IsOnlyTheLastResort() {
        assertEquals(xiaomi14, FodRectSources(null, null, null).on(1200, 2670))
        // Nothing is known and the panel has another shape: do not invent a sensor.
        assertNull(FodRectSources(null, null, null).on(1440, 3088))
        // A sensor certainly exists, so an estimate is safer than covering it.
        assertEquals(PlacementRect(589, 2639, 850, 2891), FodRectSources(true, null, null).on(1440, 3088))
    }

    @Test fun landscapeHasNoUsableRect() {
        assertNull(FodRectSources(true, "491,2282", "218,218", stockRect = xiaomi14).on(2670, 1200))
    }
}
