package io.github.hyperpill.model

import kotlin.math.abs

/**
 * Everything the device says about its under-display fingerprint sensor. Any part may be missing on
 * another ROM; [resolve] picks the most trustworthy one.
 *
 * @property hasFod `ro.hardware.fp.fod`, or null when it cannot be read.
 * @property locationProp `persist.vendor.sys.fp.fod.location.X_Y` ("x,y" in physical pixels).
 * @property sizeProp `persist.vendor.sys.fp.fod.size.width_height`.
 * @property stockRect result of `MiuiGxzwUtils.getFodPosition(Context)`.
 * @property aospRect location from AOSP's FingerprintSensorPropertiesInternal.
 */
data class FodRectSources(
    val hasFod: Boolean?,
    val locationProp: String?,
    val sizeProp: String?,
    val stockRect: PlacementRect? = null,
    val aospRect: PlacementRect? = null,
    val physicalWidthPx: Int = 0,
    val physicalHeightPx: Int = 0
) {
    fun resolve(screenWidthPx: Int, screenHeightPx: Int): PlacementRect? {
        if (screenWidthPx <= 0 || screenHeightPx < screenWidthPx) return null
        fun PlacementRect?.ifPlausible() =
            this?.takeIf { PillPlacementResolver.isPlausibleFod(it, screenWidthPx, screenHeightPx) }

        if (hasFod != false) {
            val declared = parseProps(screenWidthPx, screenHeightPx).ifPlausible()
            // MiuiGxzwUtils silently answers with a placeholder when the properties are missing or broken.
            val stock = stockRect?.takeIf { it != STOCK_PLACEHOLDER || declared != null }.ifPlausible()
            val propsUnreadable = locationProp == null || sizeProp == null
            if (stock != null && (declared != null || propsUnreadable)) return stock
            if (declared != null) return declared
        }
        aospRect.ifPlausible()?.let { return it }
        return when (hasFod) {
            false -> null
            true -> scaledXiaomi14(screenWidthPx, screenHeightPx)
            null -> scaledXiaomi14(screenWidthPx, screenHeightPx).takeIf { hasXiaomi14Shape(screenWidthPx, screenHeightPx) }
        }
    }

    private fun parseProps(screenWidthPx: Int, screenHeightPx: Int): PlacementRect? {
        val (x, y) = parsePair(locationProp) ?: return null
        val (w, h) = parsePair(sizeProp) ?: return null
        val sx = if (physicalWidthPx > 0) screenWidthPx / physicalWidthPx.toFloat() else 1f
        val sy = if (physicalHeightPx > 0) screenHeightPx / physicalHeightPx.toFloat() else 1f
        val left = (x * sx).toInt()
        val top = (y * sy).toInt()
        return PlacementRect(left, top, left + (w * sx).toInt(), top + (h * sy).toInt())
    }

    private fun parsePair(value: String?): Pair<Int, Int>? {
        val parts = value?.split(',') ?: return null
        if (parts.size < 2) return null
        val a = parts[0].trim().toIntOrNull() ?: return null
        val b = parts[1].trim().toIntOrNull() ?: return null
        return a to b
    }

    private companion object {
        val STOCK_PLACEHOLDER = PlacementRect(453, 1640, 626, 1813)
        const val SHAPE_TOLERANCE = 0.01f

        fun hasXiaomi14Shape(w: Int, h: Int): Boolean {
            val ref = DeviceScreenMetrics.XIAOMI_14
            return abs(h / w.toFloat() - ref.screenHeightPx / ref.screenWidthPx.toFloat()) <= SHAPE_TOLERANCE
        }

        fun scaledXiaomi14(w: Int, h: Int): PlacementRect {
            val ref = DeviceScreenMetrics.XIAOMI_14
            val fod = checkNotNull(ref.fodRect)
            val sx = w / ref.screenWidthPx.toFloat()
            val sy = h / ref.screenHeightPx.toFloat()
            return PlacementRect(
                (fod.left * sx).toInt(), (fod.top * sy).toInt(), (fod.right * sx).toInt(), (fod.bottom * sy).toInt()
            )
        }
    }
}
