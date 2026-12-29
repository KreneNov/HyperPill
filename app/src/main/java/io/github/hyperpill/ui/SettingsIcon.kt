package io.github.hyperpill.ui

import android.graphics.Paint
import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.shapes.PathShape
import androidx.core.graphics.PathParser

/** Settings only. Paths share a 24-unit viewport and the same rounded stroke. */
internal enum class SettingsIcon(private val data: String) {
    HEIGHT("M5 3H19 M5 21H19 M12 6V18 M9 9L12 6L15 9 M9 15L12 18L15 15"),
    WIDTH("M3 5V19 M21 5V19 M6 12H18 M9 9L6 12L9 15 M15 9L18 12L15 15"),
    LIFT("M3 19H21 M12 15V4 M6 10L12 4L18 10"),
    LAYERS("M12 3L22 8L12 13L2 8Z M2 12L12 17L22 12 M2 16L12 21L22 16"),
    GLASS("M8 6H16A6 6 0 0 1 16 18H8A6 6 0 0 1 8 6Z M6 11Q7 9 9 9"),
    SHEEN("M10 4Q11 12 18 13Q11 14 10 21Q9 14 2 13Q9 12 10 4Z M19 3V9 M16 6H22"),
    TINT("M12 2C10 5 5 10 5 14A7 7 0 0 0 19 14C19 10 14 5 12 2Z M9 14Q9 17 12 17"),
    STRENGTH("M3 8H6 M10 8H21 M3 16H14 M18 16H21 M6 8A2 2 0 1 0 10 8A2 2 0 1 0 6 8 M14 16A2 2 0 1 0 18 16A2 2 0 1 0 14 16"),
    EQ("M4 10V14 M8 5V19 M12 8V16 M16 3V21 M20 9V15"),
    BLUR("M12 3A9 9 0 1 0 12 21A9 9 0 1 0 12 3 M12 3V21 M15 8V16 M18 11V13"),
    CLOCK("M12 3A9 9 0 1 0 12 21A9 9 0 1 0 12 3 M12 7V12L15 14"),
    AOD("M8 2H16Q19 2 19 5V19Q19 22 16 22H8Q5 22 5 19V5Q5 2 8 2Z M10 18H14 M12 7V10L14 11"),
    SUN("M8 12A4 4 0 1 0 16 12A4 4 0 1 0 8 12 M12 2V4 M12 20V22 M2 12H4 M20 12H22 M5 5L6 6 M18 18L19 19 M5 19L6 18 M18 6L19 5"),
    EXPAND("M4 9V4H9 M15 4H20V9 M4 15V20H9 M15 20H20V15 M10 9L15 12L10 15Z"),
    LOCK("M7 10V7A5 5 0 0 1 17 7V10 M6 10H18Q20 10 20 12V19Q20 21 18 21H6Q4 21 4 19V12Q4 10 6 10Z M12 14V17"),
    AUTHOR("M8 7A4 4 0 1 0 16 7A4 4 0 1 0 8 7 M4 21Q4 14 12 14Q20 14 20 21"),
    INFO("M12 3A9 9 0 1 0 12 21A9 9 0 1 0 12 3 M12 8V8.1 M12 11V16"),
    GITHUB("M9 19C4 20.5 4 16.5 2 16 M16 22V18.1A3.4 3.4 0 0 0 15.1 15.5C18.2 15.2 21.5 14 21.5 8.5A5.4 5.4 0 0 0 20 4.8A5.1 5.1 0 0 0 19.9 1S18.7 0.7 16 2.5A13.4 13.4 0 0 0 9 2.5C6.3 0.7 5.1 1 5.1 1A5.1 5.1 0 0 0 5 4.8A5.4 5.4 0 0 0 3.5 8.5C3.5 14 6.8 15.2 9.9 15.5A3.4 3.4 0 0 0 9 18.1V22"),
    TELEGRAM("M22 2L11 13 M22 2L15 22L11 13L2 9Z"),
    CHEVRON("M9 5L16 12L9 19");

    fun drawable(size: Int, tint: Int): ShapeDrawable {
        val path = PathParser.createPathFromPathData(data)
        return ShapeDrawable(PathShape(path, 24f, 24f)).apply {
            setBounds(0, 0, size, size)
            // ImageView draws nothing for a drawable without an intrinsic size.
            intrinsicWidth = size
            intrinsicHeight = size
            paint.color = tint
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.8f
            paint.strokeCap = Paint.Cap.ROUND
            paint.strokeJoin = Paint.Join.ROUND
        }
    }
}
