package io.github.hyperpill.config

import io.github.hyperpill.model.PillPlacementMode
import kotlin.math.roundToInt

data class HyperPillConfig(
    val pillHeightDp: Int = DEFAULT_PILL_HEIGHT_DP,
    val pillMaxWidthDp: Int = DEFAULT_PILL_MAX_WIDTH_DP,
    val verticalLiftPx: Int = DEFAULT_VERTICAL_LIFT_PX,
    /** Always [PillPlacementMode.AUTO]; the key stays so that a side stored by an older build is reset. */
    val placementMode: PillPlacementMode = PillPlacementMode.AUTO,
    val liquidGlassEnabled: Boolean = DEFAULT_LIQUID_GLASS_ENABLED,
    val edgeSheenEnabled: Boolean = DEFAULT_EDGE_SHEEN_ENABLED,
    val ambientTintEnabled: Boolean = DEFAULT_AMBIENT_TINT_ENABLED,
    val ambientTintStrengthPercent: Int = DEFAULT_AMBIENT_TINT_STRENGTH_PERCENT,
    val miniEqualizerEnabled: Boolean = DEFAULT_MINI_EQUALIZER_ENABLED,
    val backgroundBlurRadiusPx: Int = DEFAULT_BACKGROUND_BLUR_RADIUS_PX,
    val clockDepthAlphaPercent: Int = DEFAULT_CLOCK_DEPTH_ALPHA_PERCENT,
    val showOnFullAod: Boolean = DEFAULT_SHOW_ON_FULL_AOD,
    val aodAlphaPercent: Int = DEFAULT_AOD_ALPHA_PERCENT,
    val immersiveMediaEnabled: Boolean = true,
    val alwaysCollapseOnLock: Boolean = DEFAULT_ALWAYS_COLLAPSE_ON_LOCK,
    val liquidGlass: Boolean = true
) {
    val pillMinWidthDp: Int
        get() {
            val safeMax = pillMaxWidthDp.coerceIn(MIN_PILL_MAX_WIDTH_DP, MAX_PILL_MAX_WIDTH_DP)
            return (safeMax - 44).coerceIn(136, safeMax - 20)
        }

    val useHyperGlass: Boolean
        get() = liquidGlassEnabled && liquidGlass

    val effectiveEdgeSheenEnabled: Boolean
        get() = liquidGlassEnabled && edgeSheenEnabled

    val effectiveAmbientTintEnabled: Boolean
        get() = liquidGlassEnabled && ambientTintEnabled && ambientTintStrengthPercent > 0

    val effectiveMiniEqualizerEnabled: Boolean
        get() = liquidGlassEnabled && miniEqualizerEnabled

    val tintMaxAlpha: Int
        get() = if (effectiveAmbientTintEnabled) {
            ((ambientTintStrengthPercent.coerceIn(MIN_AMBIENT_TINT_STRENGTH_PERCENT, MAX_AMBIENT_TINT_STRENGTH_PERCENT) / 100f) * 255f)
                .roundToInt()
                .coerceIn(0, 255)
        } else {
            0
        }

    val aodTargetAlpha: Float
        get() = aodAlphaPercent.coerceIn(MIN_AOD_ALPHA_PERCENT, MAX_AOD_ALPHA_PERCENT) / 100f

    val clockDepthAlpha: Float
        get() = clockDepthAlphaPercent.coerceIn(MIN_CLOCK_DEPTH_ALPHA_PERCENT, MAX_CLOCK_DEPTH_ALPHA_PERCENT) / 100f

    fun sanitized(): HyperPillConfig = copy(
        pillHeightDp = pillHeightDp.coerceIn(MIN_PILL_HEIGHT_DP, MAX_PILL_HEIGHT_DP),
        pillMaxWidthDp = pillMaxWidthDp.coerceIn(MIN_PILL_MAX_WIDTH_DP, MAX_PILL_MAX_WIDTH_DP),
        verticalLiftPx = verticalLiftPx.coerceIn(MIN_VERTICAL_LIFT_PX, MAX_VERTICAL_LIFT_PX),
        placementMode = PillPlacementMode.AUTO,
        ambientTintStrengthPercent = ambientTintStrengthPercent.coerceIn(
            MIN_AMBIENT_TINT_STRENGTH_PERCENT,
            MAX_AMBIENT_TINT_STRENGTH_PERCENT
        ),
        backgroundBlurRadiusPx = backgroundBlurRadiusPx.coerceIn(
            MIN_BACKGROUND_BLUR_RADIUS_PX,
            MAX_BACKGROUND_BLUR_RADIUS_PX
        ),
        clockDepthAlphaPercent = clockDepthAlphaPercent.coerceIn(
            MIN_CLOCK_DEPTH_ALPHA_PERCENT,
            MAX_CLOCK_DEPTH_ALPHA_PERCENT
        ),
        aodAlphaPercent = aodAlphaPercent.coerceIn(MIN_AOD_ALPHA_PERCENT, MAX_AOD_ALPHA_PERCENT)
    )

    companion object {
        const val MIN_PILL_HEIGHT_DP = 38
        const val MAX_PILL_HEIGHT_DP = 52
        const val DEFAULT_PILL_HEIGHT_DP = 45

        const val MIN_PILL_MAX_WIDTH_DP = 168
        const val MAX_PILL_MAX_WIDTH_DP = 230
        const val DEFAULT_PILL_MAX_WIDTH_DP = 196

        const val MIN_VERTICAL_LIFT_PX = 0
        const val MAX_VERTICAL_LIFT_PX = 120
        const val DEFAULT_VERTICAL_LIFT_PX = 0

        const val DEFAULT_LIQUID_GLASS_ENABLED = true
        const val DEFAULT_EDGE_SHEEN_ENABLED = true
        const val DEFAULT_AMBIENT_TINT_ENABLED = true

        const val MIN_AMBIENT_TINT_STRENGTH_PERCENT = 0
        const val MAX_AMBIENT_TINT_STRENGTH_PERCENT = 35
        const val DEFAULT_AMBIENT_TINT_STRENGTH_PERCENT = 20

        const val DEFAULT_MINI_EQUALIZER_ENABLED = true

        const val MIN_BACKGROUND_BLUR_RADIUS_PX = 0
        const val MAX_BACKGROUND_BLUR_RADIUS_PX = 84
        const val DEFAULT_BACKGROUND_BLUR_RADIUS_PX = 64

        const val MIN_CLOCK_DEPTH_ALPHA_PERCENT = 40
        const val MAX_CLOCK_DEPTH_ALPHA_PERCENT = 100
        const val DEFAULT_CLOCK_DEPTH_ALPHA_PERCENT = 100

        const val DEFAULT_SHOW_ON_FULL_AOD = true

        const val MIN_AOD_ALPHA_PERCENT = 40
        const val MAX_AOD_ALPHA_PERCENT = 90
        const val DEFAULT_AOD_ALPHA_PERCENT = 72

        const val DEFAULT_ALWAYS_COLLAPSE_ON_LOCK = false

        val DEFAULT = HyperPillConfig()
    }
}
