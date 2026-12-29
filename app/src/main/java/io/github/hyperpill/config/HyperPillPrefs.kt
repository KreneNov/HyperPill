package io.github.hyperpill.config

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import de.robv.android.xposed.XSharedPreferences
import io.github.hyperpill.model.PillPlacementMode
import io.github.hyperpill.util.HyperLogger

/**
 * Pure Android preferences + broadcast contract shared by MainActivity and SystemUI.
 * Contains zero Xposed references so MainActivity can load it safely without XposedBridge.
 */
object HyperPillPrefs {
    const val MODULE_PACKAGE = "io.github.hyperpill"
    const val PREFS_NAME = "hyperpill_prefs"
    const val ACTION_CONFIG_CHANGED = "io.github.hyperpill.ACTION_CONFIG_CHANGED"
    const val TARGET_SYSTEMUI_PACKAGE = "com.android.systemui"

    const val KEY_PILL_HEIGHT_DP = "pill_height_dp"
    const val KEY_PILL_MAX_WIDTH_DP = "pill_max_width_dp"
    const val KEY_VERTICAL_LIFT_PX = "vertical_lift_px"
    const val KEY_PLACEMENT_MODE = "placement_mode"
    const val KEY_LIQUID_GLASS = "hyperos_liquid_glass"
    const val KEY_LIQUID_GLASS_ENABLED = "liquid_glass_enabled"
    const val KEY_EDGE_SHEEN_ENABLED = "edge_sheen_enabled"
    const val KEY_AMBIENT_TINT_ENABLED = "ambient_tint_enabled"
    const val KEY_AMBIENT_TINT_STRENGTH_PERCENT = "ambient_tint_strength_percent"
    const val KEY_IMMERSIVE_MEDIA_ENABLED = "immersive_media_enabled"
    const val KEY_MINI_EQUALIZER_ENABLED = "mini_equalizer_enabled"
    const val KEY_BACKGROUND_BLUR_RADIUS_PX = "background_blur_radius_px"
    const val KEY_CLOCK_DEPTH_ALPHA_PERCENT = "clock_depth_alpha_percent"
    const val KEY_SHOW_ON_FULL_AOD = "show_on_full_aod"
    const val KEY_AOD_ALPHA_PERCENT = "aod_alpha_percent"
    const val KEY_ALWAYS_COLLAPSE_ON_LOCK = "always_collapse_on_lock"
    /** Settings app only. SystemUI never reads it and a reset keeps it. */
    const val KEY_APP_LANGUAGE = "app_language"
    const val KEY_CONFIG_UPDATED_AT_MS = "config_updated_at_ms"
    const val KEY_CONFIG_SCHEMA_VERSION = "config_schema_version"
    const val CURRENT_CONFIG_SCHEMA_VERSION = 4

    data class AppPrefsHandle(
        val prefs: SharedPreferences,
        val isWorldReadableActive: Boolean
    )

    @Suppress("DEPRECATION")
    @SuppressLint("WorldReadableFiles")
    fun openAppPrefs(context: Context): AppPrefsHandle {
        return try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_WORLD_READABLE)
            AppPrefsHandle(prefs = prefs, isWorldReadableActive = true)
        } catch (e: SecurityException) {
            HyperLogger.w("MODE_WORLD_READABLE unavailable; falling back to MODE_PRIVATE", e)
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            AppPrefsHandle(prefs = prefs, isWorldReadableActive = false)
        }
    }

    fun readFromSharedPreferences(prefs: SharedPreferences): HyperPillConfig {
        val d = HyperPillConfig.DEFAULT
        val schemaVersion = prefs.getInt(KEY_CONFIG_SCHEMA_VERSION, 1)
        val rawClockDepth = prefs.getInt(KEY_CLOCK_DEPTH_ALPHA_PERCENT, d.clockDepthAlphaPercent)
        val migratedClockDepth = if (schemaVersion < 2 && rawClockDepth == 56) {
            HyperPillConfig.DEFAULT_CLOCK_DEPTH_ALPHA_PERCENT
        } else {
            rawClockDepth
        }
        val rawBlurRadius = prefs.getInt(KEY_BACKGROUND_BLUR_RADIUS_PX, d.backgroundBlurRadiusPx)
        val migratedBlurRadius = if (rawBlurRadius > HyperPillConfig.MAX_BACKGROUND_BLUR_RADIUS_PX) {
            HyperPillConfig.MAX_BACKGROUND_BLUR_RADIUS_PX
        } else {
            rawBlurRadius
        }
        return HyperPillConfig(
            pillHeightDp = prefs.getInt(KEY_PILL_HEIGHT_DP, d.pillHeightDp),
            pillMaxWidthDp = prefs.getInt(KEY_PILL_MAX_WIDTH_DP, d.pillMaxWidthDp),
            verticalLiftPx = prefs.getInt(KEY_VERTICAL_LIFT_PX, d.verticalLiftPx),
            placementMode = PillPlacementMode.fromPref(prefs.getString(KEY_PLACEMENT_MODE, null)),
            liquidGlassEnabled = prefs.getBoolean(KEY_LIQUID_GLASS_ENABLED, d.liquidGlassEnabled),
            liquidGlass = prefs.getBoolean(KEY_LIQUID_GLASS, d.liquidGlass),
            edgeSheenEnabled = prefs.getBoolean(KEY_EDGE_SHEEN_ENABLED, d.edgeSheenEnabled),
            ambientTintEnabled = prefs.getBoolean(KEY_AMBIENT_TINT_ENABLED, d.ambientTintEnabled),
            ambientTintStrengthPercent = prefs.getInt(
                KEY_AMBIENT_TINT_STRENGTH_PERCENT,
                d.ambientTintStrengthPercent
            ),
            immersiveMediaEnabled = prefs.getBoolean(KEY_IMMERSIVE_MEDIA_ENABLED, d.immersiveMediaEnabled),
            miniEqualizerEnabled = prefs.getBoolean(KEY_MINI_EQUALIZER_ENABLED, d.miniEqualizerEnabled),
            backgroundBlurRadiusPx = migratedBlurRadius,
            clockDepthAlphaPercent = migratedClockDepth,
            showOnFullAod = prefs.getBoolean(KEY_SHOW_ON_FULL_AOD, d.showOnFullAod),
            aodAlphaPercent = prefs.getInt(KEY_AOD_ALPHA_PERCENT, d.aodAlphaPercent),
            alwaysCollapseOnLock = prefs.getBoolean(KEY_ALWAYS_COLLAPSE_ON_LOCK, d.alwaysCollapseOnLock)
        ).sanitized()
    }

    fun writeToSharedPreferences(
        prefs: SharedPreferences,
        config: HyperPillConfig,
        updatedAtMs: Long = System.currentTimeMillis()
    ) {
        val safe = config.sanitized()
        prefs.edit()
            .putInt(KEY_PILL_HEIGHT_DP, safe.pillHeightDp)
            .putInt(KEY_PILL_MAX_WIDTH_DP, safe.pillMaxWidthDp)
            .putInt(KEY_VERTICAL_LIFT_PX, safe.verticalLiftPx)
            .putString(KEY_PLACEMENT_MODE, safe.placementMode.prefValue)
            .putBoolean(KEY_LIQUID_GLASS_ENABLED, safe.liquidGlassEnabled)
            .putBoolean(KEY_LIQUID_GLASS, safe.liquidGlass)
            .putBoolean(KEY_EDGE_SHEEN_ENABLED, safe.edgeSheenEnabled)
            .putBoolean(KEY_AMBIENT_TINT_ENABLED, safe.ambientTintEnabled)
            .putInt(KEY_AMBIENT_TINT_STRENGTH_PERCENT, safe.ambientTintStrengthPercent)
            .putBoolean(KEY_IMMERSIVE_MEDIA_ENABLED, safe.immersiveMediaEnabled)
            .putBoolean(KEY_MINI_EQUALIZER_ENABLED, safe.miniEqualizerEnabled)
            .putInt(KEY_BACKGROUND_BLUR_RADIUS_PX, safe.backgroundBlurRadiusPx)
            .putInt(KEY_CLOCK_DEPTH_ALPHA_PERCENT, safe.clockDepthAlphaPercent)
            .putBoolean(KEY_SHOW_ON_FULL_AOD, safe.showOnFullAod)
            .putInt(KEY_AOD_ALPHA_PERCENT, safe.aodAlphaPercent)
            .putBoolean(KEY_ALWAYS_COLLAPSE_ON_LOCK, safe.alwaysCollapseOnLock)
            .putInt(KEY_CONFIG_SCHEMA_VERSION, CURRENT_CONFIG_SCHEMA_VERSION)
            .putLong(KEY_CONFIG_UPDATED_AT_MS, updatedAtMs)
            .apply()
    }

    fun putConfigExtras(intent: Intent, config: HyperPillConfig, updatedAtMs: Long) {
        val safe = config.sanitized()
        intent.putExtra(KEY_PILL_HEIGHT_DP, safe.pillHeightDp)
        intent.putExtra(KEY_PILL_MAX_WIDTH_DP, safe.pillMaxWidthDp)
        intent.putExtra(KEY_VERTICAL_LIFT_PX, safe.verticalLiftPx)
        intent.putExtra(KEY_PLACEMENT_MODE, safe.placementMode.prefValue)
        intent.putExtra(KEY_LIQUID_GLASS_ENABLED, safe.liquidGlassEnabled)
        intent.putExtra(KEY_LIQUID_GLASS, safe.liquidGlass)
        intent.putExtra(KEY_EDGE_SHEEN_ENABLED, safe.edgeSheenEnabled)
        intent.putExtra(KEY_AMBIENT_TINT_ENABLED, safe.ambientTintEnabled)
        intent.putExtra(KEY_AMBIENT_TINT_STRENGTH_PERCENT, safe.ambientTintStrengthPercent)
        intent.putExtra(KEY_IMMERSIVE_MEDIA_ENABLED, safe.immersiveMediaEnabled)
        intent.putExtra(KEY_MINI_EQUALIZER_ENABLED, safe.miniEqualizerEnabled)
        intent.putExtra(KEY_BACKGROUND_BLUR_RADIUS_PX, safe.backgroundBlurRadiusPx)
        intent.putExtra(KEY_CLOCK_DEPTH_ALPHA_PERCENT, safe.clockDepthAlphaPercent)
        intent.putExtra(KEY_SHOW_ON_FULL_AOD, safe.showOnFullAod)
        intent.putExtra(KEY_AOD_ALPHA_PERCENT, safe.aodAlphaPercent)
        intent.putExtra(KEY_ALWAYS_COLLAPSE_ON_LOCK, safe.alwaysCollapseOnLock)
        intent.putExtra(KEY_CONFIG_UPDATED_AT_MS, updatedAtMs)
    }

    fun readConfigFromIntent(intent: Intent): Pair<HyperPillConfig, Long>? {
        val hasAnyKey = intent.hasExtra(KEY_PILL_HEIGHT_DP) ||
            intent.hasExtra(KEY_PILL_MAX_WIDTH_DP) ||
            intent.hasExtra(KEY_LIQUID_GLASS_ENABLED) ||
            intent.hasExtra(KEY_LIQUID_GLASS) ||
            intent.hasExtra(KEY_CONFIG_UPDATED_AT_MS)
        if (!hasAnyKey) return null

        val d = HyperPillConfig.DEFAULT
        val cfg = HyperPillConfig(
            pillHeightDp = intent.getIntExtra(KEY_PILL_HEIGHT_DP, d.pillHeightDp),
            pillMaxWidthDp = intent.getIntExtra(KEY_PILL_MAX_WIDTH_DP, d.pillMaxWidthDp),
            verticalLiftPx = intent.getIntExtra(KEY_VERTICAL_LIFT_PX, d.verticalLiftPx),
            placementMode = PillPlacementMode.fromPref(intent.getStringExtra(KEY_PLACEMENT_MODE)),
            liquidGlassEnabled = intent.getBooleanExtra(KEY_LIQUID_GLASS_ENABLED, d.liquidGlassEnabled),
            liquidGlass = intent.getBooleanExtra(KEY_LIQUID_GLASS, d.liquidGlass),
            edgeSheenEnabled = intent.getBooleanExtra(KEY_EDGE_SHEEN_ENABLED, d.edgeSheenEnabled),
            ambientTintEnabled = intent.getBooleanExtra(KEY_AMBIENT_TINT_ENABLED, d.ambientTintEnabled),
            ambientTintStrengthPercent = intent.getIntExtra(
                KEY_AMBIENT_TINT_STRENGTH_PERCENT,
                d.ambientTintStrengthPercent
            ),
            immersiveMediaEnabled = intent.getBooleanExtra(KEY_IMMERSIVE_MEDIA_ENABLED, d.immersiveMediaEnabled),
            miniEqualizerEnabled = intent.getBooleanExtra(KEY_MINI_EQUALIZER_ENABLED, d.miniEqualizerEnabled),
            backgroundBlurRadiusPx = intent.getIntExtra(KEY_BACKGROUND_BLUR_RADIUS_PX, d.backgroundBlurRadiusPx),
            clockDepthAlphaPercent = intent.getIntExtra(KEY_CLOCK_DEPTH_ALPHA_PERCENT, d.clockDepthAlphaPercent),
            showOnFullAod = intent.getBooleanExtra(KEY_SHOW_ON_FULL_AOD, d.showOnFullAod),
            aodAlphaPercent = intent.getIntExtra(KEY_AOD_ALPHA_PERCENT, d.aodAlphaPercent),
            alwaysCollapseOnLock = intent.getBooleanExtra(KEY_ALWAYS_COLLAPSE_ON_LOCK, d.alwaysCollapseOnLock)
        ).sanitized()
        val updatedAtMs = intent.getLongExtra(KEY_CONFIG_UPDATED_AT_MS, 0L)
        return cfg to updatedAtMs
    }

    fun broadcastConfigChanged(
        context: Context,
        config: HyperPillConfig,
        updatedAtMs: Long = System.currentTimeMillis()
    ) {
        val intent = Intent(ACTION_CONFIG_CHANGED).apply {
            setPackage(TARGET_SYSTEMUI_PACKAGE)
            putConfigExtras(this, config, updatedAtMs)
        }
        runCatching { context.sendBroadcast(intent) }
            .onFailure { HyperLogger.w("Failed to send config broadcast", it) }
    }
}

/**
 * SystemUI-side XSharedPreferences reader. Only instantiated inside HyperPillCoordinator
 * so MainActivity never touches de.robv.android.xposed.XSharedPreferences.
 */
class HyperPillXposedPrefs {
    private var xPrefs: XSharedPreferences? = null

    private fun ensurePrefs(): XSharedPreferences? {
        xPrefs?.let { return it }
        return runCatching {
            XSharedPreferences(HyperPillPrefs.MODULE_PACKAGE, HyperPillPrefs.PREFS_NAME).also {
                it.makeWorldReadable()
                it.reload()
                xPrefs = it
            }
        }.onFailure {
            HyperLogger.w("Unable to open XSharedPreferences; using defaults/intent extras", it)
        }.getOrNull()
    }

    fun loadInitialConfig(): HyperPillConfig {
        val prefs = ensurePrefs() ?: return HyperPillConfig.DEFAULT
        return runCatching {
            prefs.makeWorldReadable()
            prefs.reload()
            HyperPillPrefs.readFromSharedPreferences(prefs)
        }.getOrElse {
            HyperLogger.w("Failed reading initial XSharedPreferences", it)
            HyperPillConfig.DEFAULT
        }
    }

    fun reloadWithFallback(intent: Intent?): HyperPillConfig {
        val intentPayload = intent?.let { HyperPillPrefs.readConfigFromIntent(it) }
        val extrasConfig = intentPayload?.first
        val extrasUpdatedAt = intentPayload?.second ?: 0L

        val prefs = ensurePrefs()
        val diskResult = prefs?.let { p ->
            runCatching {
                p.makeWorldReadable()
                p.reload()
                val diskUpdatedAt = p.getLong(HyperPillPrefs.KEY_CONFIG_UPDATED_AT_MS, 0L)
                HyperPillPrefs.readFromSharedPreferences(p) to diskUpdatedAt
            }.getOrNull()
        }

        val diskConfig = diskResult?.first
        val diskUpdatedAt = diskResult?.second ?: 0L

        return when {
            diskConfig != null && diskUpdatedAt > 0L && diskUpdatedAt >= extrasUpdatedAt -> diskConfig
            extrasConfig != null -> extrasConfig
            diskConfig != null -> diskConfig
            else -> HyperPillConfig.DEFAULT
        }.sanitized()
    }
}
