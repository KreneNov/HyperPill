package io.github.hyperpill.ui

import android.content.res.Configuration
import android.view.View
import io.github.hyperpill.config.HyperPillConfig
import kotlin.math.roundToInt

/** The key describes a phase, never a frame. Failed vendor calls are latched too. */
internal class GlassBlurState {
    private var radius = 0
    private var liquid = false
    private var night = false

    fun update(
        config: HyperPillConfig, visible: Boolean, inAod: Boolean,
        progress: Float, nightMode: Boolean
    ): Boolean {
        val next = if (visible && !inAod && progress > 0.01f) config.backgroundBlurRadiusPx else 0
        val useLiquid = next > 0 && config.useHyperGlass
        val useNight = useLiquid && nightMode
        if (next == radius && liquid == useLiquid && night == useNight) return false
        radius = next
        liquid = useLiquid
        night = useNight
        return true
    }

    val active get() = radius > 0
}

/** Only attached to module-owned views. Never changes the SystemUI window or notification rows. */
internal class HyperGlassMaterial(private val view: View, strokePx: Float) {
    val drawable = GlassPillBackgroundDrawable(strokePx, blurEnabled = false)
    private val state = GlassBlurState()
    private var config = HyperPillConfig.DEFAULT
    private var night = isNight()
    private var native = false
    private var regular = false
    private var blended = false
    private var glass = false
    private lateinit var miRadius: GlassCall
    private lateinit var standardRadius: GlassCall
    private lateinit var glassRadii: GlassCall

    init {
        view.background = drawable
        configure(config)
    }

    private fun isNight() = (view.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
        Configuration.UI_MODE_NIGHT_YES

    fun configure(value: HyperPillConfig) {
        config = value
        night = isNight()
        val radius = value.backgroundBlurRadiusPx
        miRadius = GlassCall(Api.radius, radius)
        standardRadius = GlassCall(Api.standard, radius)
        // Stock glass maxima at the default slider position, reduced for lighter settings.
        val factor = view.resources.displayMetrics.density *
            (radius.toFloat() / HyperPillConfig.DEFAULT_BACKGROUND_BLUR_RADIUS_PX).coerceAtMost(1f)
        glassRadii = GlassCall(Api.glassRadius, (14.55f * factor).roundToInt(), (181.82f * factor).roundToInt())
        drawable.applyGlassConfig(
            value.liquidGlassEnabled, value.edgeSheenEnabled, value.ambientTintEnabled,
            value.tintMaxAlpha, native || regular, value.useHyperGlass
        )
    }

    fun sync(visible: Boolean, inAod: Boolean = false, progress: Float = 1f) {
        if (!state.update(config, visible, inAod, progress, night)) return
        if (!state.active) {
            clearNative()
            if (regular) Api.standardOff.apply(view)
            regular = false
        } else {
            if (!native && !regular && Api.radius != null) native = Api.start.apply(view)
            if (native && !miRadius.apply(view)) clearNative()
            if (native) {
                if (config.useHyperGlass) {
                    Api.scaleGlass.apply(view)
                    applyMediaEffect()
                } else {
                    clearMediaEffect()
                    Api.scaleClassic.apply(view)
                }
            } else {
                regular = standardRadius.apply(view)
            }
        }
        drawable.setBlurEnabled(native || regular)
        drawable.setNativeGlass(glass)
        view.invalidate()
    }

    // MediaViewGlassOnKeyguardEffect (also LightWallPaper) delegates to MediaViewBlurEffect,
    // which uses SHADE colors. Only MediaViewBlurOnKeyguardEffect uses KEYGUARD colors.
    private fun applyMediaEffect() {
        clearMediaEffect()
        if (!Api.canBlend) return
        if (Api.canGlass && blend(if (night) Api.shadeNight else Api.shadeDay)) {
            glass = true
            if (Api.materialOn.apply(view) && Api.glassOn.apply(view)) {
                glassRadii.apply(view)
                return
            }
            clearMediaEffect()
        }
        blend(if (night) Api.keyguardNight else Api.keyguardDay)
    }

    private fun blend(colors: Array<GlassCall>): Boolean {
        if (!Api.viewOn.apply(view)) return false
        blended = true
        if (Api.clearColors.apply(view) && colors[0].apply(view) &&
            colors[1].apply(view) && colors[2].apply(view)
        ) return true
        clearMediaEffect()
        return false
    }

    private fun clearMediaEffect() {
        if (blended) {
            Api.viewOff.apply(view)
            Api.clearColors.apply(view)
            blended = false
        }
        if (glass) {
            Api.glassOff.apply(view)
            Api.glassRadiiOff.apply(view)
            Api.materialOff.apply(view)
            glass = false
        }
    }

    private fun clearNative() {
        if (!native) return
        clearMediaEffect()
        Api.radiusOff.apply(view)
        Api.scaleOff.apply(view)
        Api.stop.apply(view)
        native = false
    }

    private object Api {
        private fun lookup(name: String, vararg types: Class<*>) =
            runCatching { View::class.java.getMethod(name, *types) }.getOrNull()
        val mode = lookup("setMiBackgroundBlurMode", Integer.TYPE)
        val radius = lookup("setMiBackgroundBlurRadius", Integer.TYPE)
        val scale = lookup("setMiBackgroundBlurScaleRatio", java.lang.Float.TYPE)
        val viewMode = lookup("setMiViewBlurMode", Integer.TYPE)
        val clear = lookup("clearMiBackgroundBlendColor")
        val add = lookup("addMiBackgroundBlendColor", Integer.TYPE, Integer.TYPE)
        val material = lookup("setMiViewMaterialType", Integer.TYPE)
        val glass = lookup("setMiGlass", FloatArray::class.java)
        val glassRadius = lookup("setMiGlassBlurRadius", Integer.TYPE, Integer.TYPE)
        val standard = lookup("setBackgroundBlurRadius", Integer.TYPE)

        val start = GlassCall(mode, 1)
        val stop = GlassCall(mode, 0)
        val radiusOff = GlassCall(radius, 0)
        val standardOff = GlassCall(standard, 0)
        val scaleGlass = GlassCall(scale, 0.075f)
        val scaleClassic = GlassCall(scale, 0.5f)
        val scaleOff = GlassCall(scale, 0f)
        val canBlend = clear != null && add != null && viewMode != null
        val viewOn = GlassCall(viewMode, 1)
        val viewOff = GlassCall(viewMode, 0)
        val clearColors = GlassCall(clear)
        val canGlass = glass != null && material != null
        val materialOn = GlassCall(material, 1)
        val materialOff = GlassCall(material, 0)
        val glassRadiiOff = GlassCall(glassRadius, 0, 0)

        private fun colors(linear: Int, lab: Int, pure: Int) = arrayOf(
            GlassCall(add, linear, 100), GlassCall(add, lab, 106), GlassCall(add, pure, 3)
        )
        val shadeDay = colors(0xff999999.toInt(), 0xffccff00.toInt(), 0x61ffffff)
        val shadeNight = colors(0xff7a7a7a.toInt(), 0xff127300.toInt(), 0x7a000000)
        val keyguardDay = colors(0xffa0a0a0.toInt(), 0xffccf200.toInt(), 0x6effffff)
        val keyguardNight = colors(0x757a7a7a, 0xff4f6100.toInt(), 0x99000000.toInt())

        // MiuiSystemUI 17.03.260226.r, array/notification_glass_params_on_keyguard.
        val KEYGUARD_GLASS = floatArrayOf(
            0f, 2f, 0.3f, 0.4f, 0.15f, 1.4f, 0.08f, 0.2f, 0.6f, 1f, 0.03f, 1f,
            1f, 1f, 0.15f, 0.15f, 0.4f, 1.2f, 1f, 72f, 3.8f, 80f, 1000f, 1f,
            0.8f, -0.4f, 0.6f, -0.8f, 1.3f, 0.6f, 0.8f, 1.15f, 3f, 2.4f,
            0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f
        )
        val glassOn = GlassCall(glass, KEYGUARD_GLASS)
        val glassOff = GlassCall(glass, FloatArray(KEYGUARD_GLASS.size))
    }
}
