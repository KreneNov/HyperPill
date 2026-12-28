package io.github.hyperpill.model

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Side of the sensor the pill rests on, always chosen by [PillPlacementResolver]; [AUTO] = no sensor.
 * [prefValue] is also what older builds stored for a side picked by hand, which is now ignored.
 */
enum class PillPlacementMode(val prefValue: String) {
    AUTO("auto"),
    ABOVE_FOD("above_fod"),
    BELOW_FOD("below_fod");

    companion object {
        fun fromPref(value: String?): PillPlacementMode = entries.firstOrNull { it.prefValue == value } ?: AUTO
    }
}

/** Screen rectangle without android.graphics, whose stub has no behaviour in JVM tests. */
data class PlacementRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val isEmpty: Boolean get() = width <= 0 || height <= 0

    fun contains(x: Float, y: Float): Boolean =
        !isEmpty && x >= left && x < right && y >= top && y < bottom

    companion object {
        val EMPTY = PlacementRect(0, 0, 0, 0)
    }
}

/**
 * @property fodRect the under-display sensor in screen pixels, or null when there is none.
 * @property bottomInsetPx height of tappable system bars (three-button navigation); 0 with gestures.
 * @property shortcutWidthPx one bottom corner reserved for the torch / camera shortcut; 0 = the
 *   HyperOS default for [density].
 */
data class DeviceScreenMetrics(
    val screenWidthPx: Int,
    val screenHeightPx: Int,
    val density: Float,
    val fodRect: PlacementRect?,
    val bottomInsetPx: Int = 0,
    val shortcutWidthPx: Int = 0,
    val shortcutHeightPx: Int = 0
) {
    companion object {
        /** Used only until real metrics are available, or when they cannot be read. */
        val XIAOMI_14 = DeviceScreenMetrics(1200, 2670, 3f, PlacementRect(491, 2282, 709, 2500))
    }
}

/**
 * All values are screen pixels.
 *
 * @property targetBottomPx resting bottom of the pill, the user's lift included.
 * @property maxBottomPx lowest bottom any spring may reach.
 * @property minBottomPx highest bottom any spring may reach.
 * @property safeFodExclusionRect touches in here belong to the sensor; empty without a sensor.
 * @property resolvedMode side of the sensor in use; [PillPlacementMode.AUTO] without a sensor.
 * @property shellMinTopPx the morphing capsule stays below this (the sensor, if the pill is under it).
 * @property cardSinkLimitPx no stack card may be drawn lower than this while it sinks.
 * @property clockLimitPx the stretched clock ends here at the latest.
 */
data class PillPlacementResult(
    val targetBottomPx: Float,
    val maxBottomPx: Float,
    val safeFodExclusionRect: PlacementRect,
    val resolvedMode: PillPlacementMode,
    val minBottomPx: Float,
    val maxPillWidthPx: Int,
    val shellMinTopPx: Float,
    val cardSinkLimitPx: Float,
    val clockLimitPx: Float,
    val screenWidthPx: Int,
    val screenHeightPx: Int
)

/** Decides where the pill rests from the device's own geometry (ColorOS 17 spacing rules). */
object PillPlacementResolver {
    /**
     * The pill rests at least this far above the edge: level with the shortcuts, and with room for the page
     * dots (8dp) over the "Charging xx%" line, whose top HyperOS puts about 31dp above the edge.
     */
    const val BOTTOM_SAFE_DP = 48f
    const val FOD_INTERVAL_DP = 16f
    const val FOD_MIN_INTERVAL_DP = 8f
    /** HyperOS keyguard_affordance_fixed_width / _height. */
    const val SHORTCUT_AREA_DP = 109f
    const val MAX_WIDTH_FRACTION = 0.86f
    /** The pill also takes touches this far above and below itself. */
    const val TOUCH_PAD_DP = 4f
    private const val BELOW_FOD_SPARE_DP = 8f
    private const val OVERSHOOT_DP = 8f
    /** MiuiGxzwIconView#caculateRegion takes touches this far (of the icon size) around the icon. */
    private const val FOD_TOUCH_GROWTH = 0.2f

    /** Stands in until the first real metrics arrive. */
    val DEFAULT: PillPlacementResult = resolve(DeviceScreenMetrics.XIAOMI_14, 135, 0, 0f)

    /** A spot below everything else on the lock screen: [limit] is the pill's resting bottom there. */
    private class BottomSpot(val limit: Float, val max: Float, val widthPx: Int)

    fun resolve(
        metrics: DeviceScreenMetrics,
        pillHeightPx: Int,
        minPillWidthPx: Int,
        userLiftPx: Float
    ): PillPlacementResult = Geometry(sanitize(metrics), pillHeightPx, minPillWidthPx, userLiftPx).resolve()

    private fun sanitize(m: DeviceScreenMetrics): DeviceScreenMetrics {
        if (m.screenWidthPx <= 0 || m.screenHeightPx <= 0) return DeviceScreenMetrics.XIAOMI_14
        val density = if (m.density.isFinite() && m.density > 0f) m.density else m.screenWidthPx / 400f
        val shortcut = (SHORTCUT_AREA_DP * density).roundToInt()
        return m.copy(
            density = density,
            fodRect = m.fodRect?.takeIf { isPlausibleFod(it, m.screenWidthPx, m.screenHeightPx) },
            bottomInsetPx = m.bottomInsetPx.coerceIn(0, m.screenHeightPx / 4),
            shortcutWidthPx = if (m.shortcutWidthPx in 1..m.screenWidthPx / 2) m.shortcutWidthPx else shortcut,
            shortcutHeightPx = if (m.shortcutHeightPx in 1..m.screenHeightPx / 2) m.shortcutHeightPx else shortcut
        )
    }

    /** Wide enough for any real sensor, tight enough that one side of it always has room for the pill. */
    fun isPlausibleFod(rect: PlacementRect, screenWidthPx: Int, screenHeightPx: Int): Boolean =
        !rect.isEmpty && rect.left >= 0 && rect.top >= 0 &&
            rect.right <= screenWidthPx && rect.bottom <= screenHeightPx &&
            rect.width <= screenWidthPx / 2 && rect.height <= screenHeightPx / 4

    private class Geometry(
        private val m: DeviceScreenMetrics,
        pillHeightPx: Int,
        minPillWidthPx: Int,
        userLiftPx: Float
    ) {
        private val screenH = m.screenHeightPx.toFloat()
        private val pillH = pillHeightPx.toFloat().coerceIn(1f, screenH / 4f)
        private val fullWidth = (m.screenWidthPx * MAX_WIDTH_FRACTION).toInt().coerceAtLeast(1)
        private val gapWidth = min(fullWidth, m.screenWidthPx - 2 * m.shortcutWidthPx)
        private val pillFitsBetweenShortcuts = gapWidth >= max(1, min(minPillWidthPx, fullWidth))
        private val lift = if (userLiftPx.isFinite()) userLiftPx else 0f

        private fun dp(value: Float) = value * m.density

        fun resolve(): PillPlacementResult {
            val fod = m.fodRect ?: return atBottom(bottomSpots().first(), PlacementRect.EMPTY)
            return below(fod) ?: above(fod) ?: atBottom(bottomSpots().first(), PlacementRect.EMPTY)
        }

        /** Between the shortcuts if the pill fits there, and right above their row. */
        private fun bottomSpots(): List<BottomSpot> {
            val floor = screenH - max(dp(BOTTOM_SAFE_DP), m.bottomInsetPx.toFloat())
            val aboveRow = min(floor, screenH - m.shortcutHeightPx)
            return listOfNotNull(
                BottomSpot(floor, min(floor + dp(OVERSHOOT_DP), screenH - m.bottomInsetPx), gapWidth)
                    .takeIf { pillFitsBetweenShortcuts },
                BottomSpot(aboveRow, aboveRow, fullWidth)
            )
        }

        private fun atBottom(spot: BottomSpot, exclusion: PlacementRect): PillPlacementResult {
            val target = (spot.limit - lift).coerceIn(pillH, spot.limit)
            return result(
                target = target, max = spot.max, minBottom = pillH, width = spot.widthPx,
                exclusion = exclusion, mode = PillPlacementMode.AUTO,
                shellMinTop = 0f, cardSinkLimit = target, clockLimit = target - pillH
            )
        }

        private fun above(fod: PlacementRect): PillPlacementResult? {
            val max = fod.top - dp(FOD_MIN_INTERVAL_DP)
            if (max < pillH) return null
            val exclusion = touchRegion(fod)
            // Clear of the sensor's touch region too, or the lower edge of the pill would lose touches.
            val rest = min(fod.top - dp(FOD_INTERVAL_DP), exclusion.top - dp(TOUCH_PAD_DP))
            val target = (rest - lift).coerceIn(min(pillH, rest), rest)
            return result(
                target = target, max = max, minBottom = min(pillH, target), width = widthAt(max),
                exclusion = exclusion, mode = PillPlacementMode.ABOVE_FOD,
                shellMinTop = 0f, cardSinkLimit = target, clockLimit = target - pillH
            )
        }

        /** Only where the pill, its gaps and the charging text all fit under the sensor. */
        private fun below(fod: PlacementRect): PillPlacementResult? {
            val highestTop = fod.bottom + dp(FOD_INTERVAL_DP)
            val spot = bottomSpots().firstOrNull {
                it.limit - highestTop >= pillH + dp(BELOW_FOD_SPARE_DP)
            } ?: return null
            val exclusion = touchRegion(fod)
            val minBottom = min(spot.limit, max(highestTop, exclusion.bottom + dp(TOUCH_PAD_DP)) + pillH)
            return result(
                target = (spot.limit - lift).coerceIn(minBottom, spot.limit), max = spot.max, minBottom = minBottom,
                width = spot.widthPx, exclusion = exclusion, mode = PillPlacementMode.BELOW_FOD,
                shellMinTop = fod.bottom + dp(FOD_MIN_INTERVAL_DP),
                cardSinkLimit = fod.top - dp(FOD_MIN_INTERVAL_DP),
                clockLimit = fod.top - dp(FOD_INTERVAL_DP)
            )
        }

        private fun widthAt(bottom: Float) =
            if (bottom > screenH - m.shortcutHeightPx) gapWidth.coerceAtLeast(1) else fullWidth

        private fun touchRegion(fod: PlacementRect): PlacementRect {
            val dx = (fod.width * FOD_TOUCH_GROWTH).toInt()
            val dy = (fod.height * FOD_TOUCH_GROWTH).toInt()
            return PlacementRect(fod.left - dx, fod.top - dy, fod.right + dx, fod.bottom + dy)
        }

        private fun result(
            target: Float, max: Float, minBottom: Float, width: Int, exclusion: PlacementRect,
            mode: PillPlacementMode, shellMinTop: Float, cardSinkLimit: Float, clockLimit: Float
        ) = PillPlacementResult(
            targetBottomPx = target, maxBottomPx = max, safeFodExclusionRect = exclusion, resolvedMode = mode,
            minBottomPx = minBottom, maxPillWidthPx = width, shellMinTopPx = shellMinTop,
            cardSinkLimitPx = cardSinkLimit, clockLimitPx = clockLimit,
            screenWidthPx = m.screenWidthPx, screenHeightPx = m.screenHeightPx
        )
    }
}
