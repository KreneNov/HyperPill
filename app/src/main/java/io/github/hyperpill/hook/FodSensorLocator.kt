package io.github.hyperpill.hook

import android.content.Context
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.view.Display
import io.github.hyperpill.model.FodRectSources
import io.github.hyperpill.model.PlacementRect
import io.github.hyperpill.util.HyperLogger

/**
 * Asks SystemUI, the vendor properties and AOSP where the under-display sensor is. Every source is
 * optional: a missing class or method leaves its part null and [FodRectSources] decides.
 */
class FodSensorLocator(private val classLoader: ClassLoader) {

    private val getFodPosition by lazy {
        runCatching {
            Class.forName("com.miui.keyguard.biometrics.fod.MiuiGxzwUtils", false, classLoader)
                .getDeclaredMethod("getFodPosition", Context::class.java)
                .apply { isAccessible = true }
        }.getOrNull()
    }

    private val getSystemProperty by lazy {
        runCatching {
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
        }.getOrNull()
    }

    fun locate(context: Context, screenWidthPx: Int, screenHeightPx: Int): PlacementRect? {
        val mode = runCatching {
            context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).mode
        }.getOrNull()
        val physicalWidth = mode?.physicalWidth ?: 0
        val physicalHeight = mode?.physicalHeight ?: 0
        // MiuiGxzwUtils scales from this resolution when the ROM declares one.
        val nominal = property("persist.sys.miui_default_resolution")?.split('x')?.mapNotNull { it.trim().toIntOrNull() }
        val sources = FodRectSources(
            hasFod = property("ro.hardware.fp.fod")?.let { it in TRUE_VALUES },
            locationProp = property("persist.vendor.sys.fp.fod.location.X_Y"),
            sizeProp = property("persist.vendor.sys.fp.fod.size.width_height"),
            stockRect = readStockRect(context),
            aospRect = readAospRect(context, screenWidthPx, screenHeightPx, physicalWidth, physicalHeight),
            physicalWidthPx = nominal?.getOrNull(0) ?: physicalWidth,
            physicalHeightPx = nominal?.getOrNull(1) ?: physicalHeight
        )
        val rect = sources.resolve(screenWidthPx, screenHeightPx)
        HyperLogger.i("Fingerprint sensor on ${screenWidthPx}x$screenHeightPx: $rect from $sources")
        return rect
    }

    /** "" when the property is not set, null when properties cannot be read at all. */
    private fun property(name: String): String? =
        getSystemProperty?.let { get -> runCatching { get.invoke(null, name) as? String }.getOrNull() }

    private fun readStockRect(context: Context): PlacementRect? {
        val rect = getFodPosition?.let { m -> runCatching { m.invoke(null, context) as? Rect }.getOrNull() } ?: return null
        return PlacementRect(rect.left, rect.top, rect.right, rect.bottom)
    }

    /** AOSP FingerprintManager#getSensorPropertiesInternal, in physical pixels of the panel. */
    private fun readAospRect(
        context: Context, screenWidthPx: Int, screenHeightPx: Int, physicalWidthPx: Int, physicalHeightPx: Int
    ): PlacementRect? = runCatching {
        val manager = context.getSystemService("fingerprint") ?: return null
        val sensors = manager.javaClass.getMethod("getSensorPropertiesInternal").invoke(manager) as? List<*> ?: return null
        val sensor = sensors.filterNotNull().firstOrNull {
            it.javaClass.getMethod("isAnyUdfpsType").invoke(it) == true
        } ?: return null
        val location = sensor.javaClass.getMethod("getLocation").invoke(sensor) ?: return null
        fun read(name: String) = location.javaClass.getField(name).getInt(location)
        val radius = read("sensorRadius")
        if (radius <= 0) return null
        val sx = if (physicalWidthPx > 0) screenWidthPx / physicalWidthPx.toFloat() else 1f
        val sy = if (physicalHeightPx > 0) screenHeightPx / physicalHeightPx.toFloat() else 1f
        val x = read("sensorLocationX")
        val y = read("sensorLocationY")
        PlacementRect(
            ((x - radius) * sx).toInt(), ((y - radius) * sy).toInt(),
            ((x + radius) * sx).toInt(), ((y + radius) * sy).toInt()
        )
    }.getOrNull()

    private companion object {
        /** What SystemProperties.getBoolean, used by MiuiConfigs.GXZW_SENSOR, accepts as true. */
        val TRUE_VALUES = setOf("1", "y", "yes", "on", "true")
    }
}
