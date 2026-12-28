package io.github.hyperpill.anim

import io.github.hyperpill.model.DeviceScreenMetrics
import io.github.hyperpill.model.PillPlacementResolver
import io.github.hyperpill.model.PlacementRect

/** The fixed geometry of v3.0.1, which the older morph tests assert against to the pixel. */
internal val V301_PLACEMENT = PillPlacementResolver
    .resolve(DeviceScreenMetrics.XIAOMI_14, 135, 456, 0f)
    .copy(targetBottomPx = 2224f, maxBottomPx = 2230f, cardSinkLimitPx = 2224f)

internal val ULTRASONIC = DeviceScreenMetrics(1440, 3200, 3.5f, PlacementRect(605, 2350, 835, 2580))
