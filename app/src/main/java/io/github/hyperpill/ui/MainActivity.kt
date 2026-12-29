package io.github.hyperpill.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.NestedScrollView
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.LabelFormatter
import com.google.android.material.slider.Slider
import com.google.android.material.snackbar.Snackbar
import io.github.hyperpill.BuildConfig
import io.github.hyperpill.R
import io.github.hyperpill.config.AppLanguage
import io.github.hyperpill.config.HyperPillConfig
import io.github.hyperpill.config.HyperPillPrefs
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {
    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
    private val ink get() = getColor(R.color.ink)
    private val muted get() = getColor(R.color.muted)
    private val accent get() = getColor(R.color.accent)
    private val onAccent get() = getColor(R.color.on_accent)
    private val secondary get() = getColor(R.color.secondary_button)
    private val version = "v${BuildConfig.VERSION_NAME}"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val debouncedPersistRunnable = Runnable { persistAndBroadcast(showErrors = false) }
    private lateinit var prefsHandle: HyperPillPrefs.AppPrefsHandle
    private var currentConfig = HyperPillConfig.DEFAULT
    private var isPreviewInAod = false
    private var isBindingUi = false
    private var hasPendingPersist = false
    private lateinit var rootContainer: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var previewView: PillPreviewView

    // Only bind values on creation/reset. Dependent rows never clear disabled preferences.
    private val bindings = mutableListOf<(HyperPillConfig) -> Unit>()
    private val dependencies = mutableListOf<(HyperPillConfig) -> Unit>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        prefsHandle = HyperPillPrefs.openAppPrefs(this)
        currentConfig = HyperPillPrefs.readFromSharedPreferences(prefsHandle.prefs)
        isPreviewInAod = savedInstanceState?.getBoolean("previewAod") == true
        buildContentView()
        bindConfigToUi(currentConfig)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("previewAod", isPreviewInAod)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        previewView.resumeAnimations()
    }

    override fun onPause() {
        if (hasPendingPersist) flushPendingPersist()
        previewView.pauseAnimations()
        super.onPause()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(debouncedPersistRunnable)
        super.onDestroy()
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun row() = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = false
    }

    private fun label(value: String, size: Float, weight: Int, color: Int = ink, icon: SettingsIcon? = null) =
        TextView(this).apply {
            text = value
            textSize = size
            typeface = Typeface.create(Typeface.DEFAULT, weight, false)
            setTextColor(color)
            gravity = Gravity.CENTER_VERTICAL
            if (icon != null) {
                setCompoundDrawablesRelative(icon.drawable(dp(20), ink), null, null, null)
                compoundDrawablePadding = dp(12)
            }
        }

    private fun card(@StringRes title: Int = 0) = column().apply {
        background = GradientDrawable().apply {
            cornerRadius = dp(24).toFloat()
            setColor(getColor(R.color.card))
        }
        layoutParams = LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) }
        if (title != 0) {
            setPadding(dp(18), dp(16), dp(18), dp(12))
            addView(label(getString(title), 18f, 650).apply {
                isAccessibilityHeading = true
                setPadding(0, 0, 0, dp(10))
            })
        }
    }

    private fun buildContentView() {
        rootContainer = column().apply { setBackgroundColor(getColor(R.color.page)) }
        val content = column()
        val config = resources.configuration
        // Keep the preview pinned when there is room to operate the sliders below it.
        val header = if (config.screenHeightDp >= 640 && config.fontScale <= 1.3f) rootContainer else content
        header.addView(row().apply {
            setPadding(dp(6), dp(16), 0, dp(14))
            addView(label("HyperPill", 32f, 750).apply {
                letterSpacing = -0.035f
                isAccessibilityHeading = true
            })
            addView(label(version, 13f, 500, muted).apply {
                contentDescription = "HyperPill $version (versionCode ${BuildConfig.VERSION_CODE})"
            }, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(10) })
        })
        if (!prefsHandle.isWorldReadableActive) {
            header.addView(label(getString(R.string.module_inactive), 13f, 400, muted).apply {
                setPadding(dp(6), 0, dp(6), dp(12))
            })
        }
        header.addView(buildPreviewCard())
        content.addView(sizeCard())
        content.addView(effectsCard())
        content.addView(languageCard())
        content.addView(aboutCard())
        rootContainer.addView(NestedScrollView(this).apply {
            id = R.id.settings_scroll
            addView(content)
        }, LayoutParams(MATCH_PARENT, 0, 1f))
        bottomBar = buildBottomActionBar()
        rootContainer.addView(bottomBar)
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(dp(16) + bars.left, bars.top, dp(16) + bars.right, bars.bottom)
            insets
        }
        setContentView(rootContainer)
    }

    private fun checkedColors(on: Int, off: Int) = ColorStateList(
        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(on, off)
    )

    private fun chip(@StringRes title: Int) = Chip(this).apply {
        setText(title)
        textSize = 12f
        isCheckedIconVisible = false
        chipMinHeight = dp(32).toFloat()
        shapeAppearanceModel = shapeAppearanceModel.withCornerSize(dp(16).toFloat())
        chipStrokeWidth = 0f
        chipBackgroundColor = checkedColors(accent, secondary)
        setTextColor(checkedColors(onAccent, ink))
        rippleColor = ColorStateList.valueOf(0x20808080)
        setEnsureMinTouchTargetSize(true)
    }

    private fun previewModeTitle() = if (isPreviewInAod) R.string.preview_aod else R.string.preview_awake

    private fun buildPreviewCard() = card().apply {
        setPadding(dp(10), dp(10), dp(10), dp(2))
        previewView = PillPreviewView(this@MainActivity)
        addView(previewView, LayoutParams(MATCH_PARENT, dp(186)))
        addView(row().apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            if (resources.configuration.screenWidthDp / resources.configuration.fontScale >= 360f) {
                addView(label(getString(R.string.live_preview), 12f, 500, muted).apply {
                    setPadding(dp(6), 0, 0, 0)
                }, LayoutParams(0, WRAP_CONTENT, 1f))
            }
            addView(chip(previewModeTitle()).apply {
                isCheckable = true
                isChecked = isPreviewInAod
                setOnCheckedChangeListener { _, checked ->
                    isPreviewInAod = checked
                    setText(previewModeTitle())
                    previewView.applyPreviewState(currentConfig, checked)
                }
            })
            addView(chip(R.string.test_sheen).apply {
                isCheckable = false
                setOnClickListener {
                    if (!previewView.triggerSheenPreview()) {
                        showSnackbar(if (isPreviewInAod) R.string.sheen_needs_awake
                            else R.string.sheen_needs_effects)
                    }
                }
            }, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(8) })
        })
    }

    private fun sizeCard() = card(R.string.section_size).apply {
        with(HyperPillConfig) {
            slider(R.string.pill_height, SettingsIcon.HEIGHT, MIN_PILL_HEIGHT_DP, MAX_PILL_HEIGHT_DP,
                { pillHeightDp }, { "$it dp" }) { copy(pillHeightDp = it) }
            slider(R.string.pill_max_width, SettingsIcon.WIDTH, MIN_PILL_MAX_WIDTH_DP, MAX_PILL_MAX_WIDTH_DP,
                { pillMaxWidthDp }, { "$it dp" }) { copy(pillMaxWidthDp = it) }
            slider(R.string.pill_lift, SettingsIcon.LIFT, MIN_VERTICAL_LIFT_PX, MAX_VERTICAL_LIFT_PX,
                { verticalLiftPx }, { "+$it px" }) { copy(verticalLiftPx = it) }
        }
        addView(label(getString(R.string.fod_note), 13f, 400, muted).apply {
            setPadding(dp(32), 0, 0, dp(4))
        })
    }

    private fun effectsCard() = card(R.string.section_effects).apply {
        val glassOn: HyperPillConfig.() -> Boolean = { liquidGlassEnabled }
        toggle(R.string.glass_effects, SettingsIcon.LAYERS, glassOn) { copy(liquidGlassEnabled = it) }
        toggle(R.string.liquid_glass, SettingsIcon.GLASS, { liquidGlass }, glassOn) { copy(liquidGlass = it) }
        toggle(R.string.edge_sheen, SettingsIcon.SHEEN, { edgeSheenEnabled }, glassOn) { copy(edgeSheenEnabled = it) }
        toggle(R.string.ambient_tint, SettingsIcon.TINT, { ambientTintEnabled }, glassOn) { copy(ambientTintEnabled = it) }
        with(HyperPillConfig) {
            slider(R.string.tint_strength, SettingsIcon.STRENGTH,
                MIN_AMBIENT_TINT_STRENGTH_PERCENT, MAX_AMBIENT_TINT_STRENGTH_PERCENT,
                { ambientTintStrengthPercent }, { "$it%" }, { liquidGlassEnabled && ambientTintEnabled }
            ) { copy(ambientTintStrengthPercent = it) }
            toggle(R.string.equalizer, SettingsIcon.EQ, { miniEqualizerEnabled }, glassOn) { copy(miniEqualizerEnabled = it) }
            slider(R.string.background_blur, SettingsIcon.BLUR, MIN_BACKGROUND_BLUR_RADIUS_PX, MAX_BACKGROUND_BLUR_RADIUS_PX,
                { backgroundBlurRadiusPx }, { if (it == 0) getString(R.string.off) else "$it px" }) { copy(backgroundBlurRadiusPx = it) }
            slider(R.string.clock_opacity, SettingsIcon.CLOCK, MIN_CLOCK_DEPTH_ALPHA_PERCENT, MAX_CLOCK_DEPTH_ALPHA_PERCENT,
                { clockDepthAlphaPercent }, { "$it%" }) { copy(clockDepthAlphaPercent = it) }
            toggle(R.string.show_on_aod, SettingsIcon.AOD, { showOnFullAod }) { copy(showOnFullAod = it) }
            slider(R.string.aod_brightness, SettingsIcon.SUN, MIN_AOD_ALPHA_PERCENT, MAX_AOD_ALPHA_PERCENT,
                { aodAlphaPercent }, { "$it%" }, { showOnFullAod }) { copy(aodAlphaPercent = it) }
        }
        toggle(R.string.immersive_media, SettingsIcon.EXPAND, { immersiveMediaEnabled }) {
            copy(immersiveMediaEnabled = it)
        }
        toggle(R.string.collapse_on_lock, SettingsIcon.LOCK, { alwaysCollapseOnLock }) {
            copy(alwaysCollapseOnLock = it)
        }
    }

    private fun aboutCard() = card(R.string.section_about).apply {
        addView(label(getString(R.string.author), 15f, 500, ink, SettingsIcon.AUTHOR).apply {
            minimumHeight = dp(42)
        })
        link(R.string.github, "github.com/KreneNov/HyperPill", SettingsIcon.GITHUB)
        link(R.string.telegram, "t.me/hyperpillkrene", SettingsIcon.TELEGRAM)
        addView(label(getString(R.string.version, version), 14f, 400, muted, SettingsIcon.INFO).apply {
            minimumHeight = dp(42)
        })
    }

    private fun LinearLayout.link(@StringRes title: Int, address: String, icon: SettingsIcon) {
        addView(row().apply {
            minimumHeight = dp(54)
            background = RippleDrawable(
                ColorStateList.valueOf(0x20808080), null,
                GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(Color.WHITE) }
            )
            addView(ImageView(context).apply { setImageDrawable(icon.drawable(dp(20), ink)) }, LayoutParams(dp(20), dp(20)))
            addView(column().apply {
                addView(label(getString(title), 15f, 500))
                addView(label(address, 13f, 400, muted))
            }, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(12); marginEnd = dp(8) })
            addView(ImageView(context).apply {
                setImageDrawable(SettingsIcon.CHEVRON.drawable(dp(16), muted))
            }, LayoutParams(dp(16), dp(16)))
            setOnClickListener {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://$address")))
                } catch (_: Exception) {
                    showSnackbar(R.string.link_failed)
                }
            }
        })
    }

    private fun languageCard() = card(R.string.section_language).apply {
        // Android owns the live value: it can also be changed from the system settings.
        val current = AppLanguage.fromTags(AppCompatDelegate.getApplicationLocales().toLanguageTags())
        val prefs = prefsHandle.prefs
        if (prefs.getString(HyperPillPrefs.KEY_APP_LANGUAGE, null) != current.prefValue) saveLanguage(current)
        addView(ChipGroup(context).apply {
            isSingleSelection = true
            isSelectionRequired = true
            chipSpacingHorizontal = dp(8)
            for (language in AppLanguage.entries) {
                addView(chip(when (language) {
                    AppLanguage.SYSTEM -> R.string.language_system
                    AppLanguage.VIETNAMESE -> R.string.language_vi
                    AppLanguage.ENGLISH -> R.string.language_en
                }).apply {
                    isCheckable = true
                    isSaveEnabled = false
                    isChecked = language == current
                    setOnCheckedChangeListener { _, checked -> if (checked) applyLanguage(language) }
                })
            }
        })
    }

    private fun saveLanguage(language: AppLanguage) {
        prefsHandle.prefs.edit().putString(HyperPillPrefs.KEY_APP_LANGUAGE, language.prefValue).apply()
    }

    /** Android restarts the activity right away, so a slider value still being debounced is saved first. */
    private fun applyLanguage(language: AppLanguage) {
        flushPendingPersist()
        saveLanguage(language)
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(language.languageTags))
    }

    private fun bindEnabled(container: View, control: View, enabled: (HyperPillConfig.() -> Boolean)?) {
        if (enabled == null) return
        dependencies += { config ->
            val active = config.enabled()
            control.isEnabled = active
            container.isEnabled = active
            container.alpha = if (active) 1f else 0.44f
        }
    }

    private fun LinearLayout.toggle(
        @StringRes titleRes: Int, icon: SettingsIcon, read: HyperPillConfig.() -> Boolean,
        enabled: (HyperPillConfig.() -> Boolean)? = null, change: HyperPillConfig.(Boolean) -> HyperPillConfig
    ) {
        val title = getString(titleRes)
        val line = row().apply { minimumHeight = dp(52) }
        val control = MaterialSwitch(this@MainActivity).apply {
            contentDescription = title
            thumbTintList = checkedColors(onAccent, muted)
            trackTintList = checkedColors(accent, secondary)
            trackDecorationTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            setOnCheckedChangeListener { _, checked ->
                if (!isBindingUi) updateConfig(currentConfig.change(checked), immediate = true)
            }
        }
        line.addView(label(title, 15f, 500, ink, icon), LayoutParams(0, WRAP_CONTENT, 1f).apply {
            marginEnd = dp(10)
        })
        line.addView(control)
        line.setOnClickListener { if (control.isEnabled) control.toggle() }
        addView(line)
        bindings += { control.isChecked = it.read() }
        bindEnabled(line, control, enabled)
    }

    private fun LinearLayout.slider(
        @StringRes titleRes: Int, icon: SettingsIcon, low: Int, high: Int, read: HyperPillConfig.() -> Int,
        format: (Int) -> String, enabled: (HyperPillConfig.() -> Boolean)? = null,
        change: HyperPillConfig.(Int) -> HyperPillConfig
    ) {
        val title = getString(titleRes)
        val block = column().apply { setPadding(0, dp(6), 0, 0) }
        val valueLabel = label("", 13f, 500, muted).apply { fontFeatureSettings = "tnum" }
        block.addView(row().apply {
            addView(label(title, 15f, 500, ink, icon), LayoutParams(0, WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            })
            addView(valueLabel)
        })
        val control = Slider(this@MainActivity).apply {
            contentDescription = title
            valueFrom = low.toFloat()
            valueTo = high.toFloat()
            stepSize = 1f
            isTickVisible = false
            labelBehavior = LabelFormatter.LABEL_GONE
            trackHeight = dp(5)
            thumbWidth = dp(16)
            thumbHeight = dp(16)
            thumbTrackGapSize = 0
            trackStopIndicatorSize = 0
            thumbTintList = ColorStateList.valueOf(accent)
            trackActiveTintList = ColorStateList.valueOf(accent)
            trackInactiveTintList = ColorStateList.valueOf(getColor(R.color.track))
            haloTintList = ColorStateList.valueOf((accent and 0xffffff) or 0x20000000)
            addOnChangeListener { _, rawValue, fromUser ->
                if (fromUser && !isBindingUi) {
                    val next = rawValue.roundToInt()
                    valueLabel.text = format(next)
                    updateConfig(currentConfig.change(next), immediate = false)
                }
            }
        }
        block.addView(control, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { marginStart = dp(16) })
        addView(block)
        bindings += { config ->
            val value = config.read()
            control.value = value.toFloat()
            valueLabel.text = format(value)
        }
        bindEnabled(block, control, enabled)
    }

    private fun action(@StringRes title: Int, primary: Boolean, click: () -> Unit) = MaterialButton(this).apply {
        setText(title)
        textSize = 15f
        isAllCaps = false
        typeface = Typeface.create(Typeface.DEFAULT, 600, false)
        backgroundTintList = ColorStateList.valueOf(if (primary) accent else secondary)
        setTextColor(if (primary) onAccent else ink)
        rippleColor = ColorStateList.valueOf(0x30808080)
        cornerRadius = dp(20)
        minimumHeight = dp(52)
        insetTop = 0
        insetBottom = 0
        setPadding(dp(8), dp(10), dp(8), dp(10))
        setOnClickListener { click() }
    }

    private fun buildBottomActionBar() = row().apply {
        setPadding(0, dp(10), 0, dp(12))
        addView(action(R.string.reset, false, ::confirmResetDefaults), LayoutParams(0, WRAP_CONTENT, 0.4f).apply {
            marginEnd = dp(12)
        })
        addView(action(R.string.sync_now, true) {
            if (flushPendingPersist(forceBroadcast = true)) {
                if (!isPreviewInAod && currentConfig.effectiveEdgeSheenEnabled) previewView.triggerSheenPreview()
                showSnackbar(if (prefsHandle.isWorldReadableActive) R.string.sync_sent
                    else R.string.sync_local)
            }
        }, LayoutParams(0, WRAP_CONTENT, 0.6f))
    }

    private fun confirmResetDefaults() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.reset_title)
            .setMessage(getString(R.string.reset_message, version))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.reset) { _, _ ->
                bindConfigToUi(HyperPillConfig.DEFAULT)
                if (flushPendingPersist(forceBroadcast = true)) showSnackbar(R.string.reset_done)
            }
            .show()
    }

    private fun bindConfigToUi(config: HyperPillConfig) {
        currentConfig = config.sanitized()
        isBindingUi = true
        try {
            bindings.forEach { it(currentConfig) }
            dependencies.forEach { it(currentConfig) }
            previewView.applyPreviewState(currentConfig, isPreviewInAod)
        } finally {
            isBindingUi = false
        }
    }

    private fun updateConfig(next: HyperPillConfig, immediate: Boolean) {
        currentConfig = next.sanitized()
        if (immediate) dependencies.forEach { it(currentConfig) }
        previewView.applyPreviewState(currentConfig, isPreviewInAod)
        hasPendingPersist = true
        if (immediate) {
            flushPendingPersist(forceBroadcast = true)
        } else {
            mainHandler.removeCallbacks(debouncedPersistRunnable)
            mainHandler.postDelayed(debouncedPersistRunnable, SAVE_DEBOUNCE_MS)
        }
    }

    private fun flushPendingPersist(forceBroadcast: Boolean = false): Boolean {
        mainHandler.removeCallbacks(debouncedPersistRunnable)
        if (!hasPendingPersist && !forceBroadcast) return true
        return persistAndBroadcast(showErrors = forceBroadcast)
    }

    private fun persistAndBroadcast(showErrors: Boolean): Boolean {
        hasPendingPersist = false
        val updatedAtMs = System.currentTimeMillis()
        return runCatching {
            HyperPillPrefs.writeToSharedPreferences(prefsHandle.prefs, currentConfig, updatedAtMs)
            HyperPillPrefs.broadcastConfigChanged(this, currentConfig, updatedAtMs)
        }.onFailure {
            if (showErrors) showSnackbar(getString(R.string.save_failed, it.message.orEmpty()))
        }.isSuccess
    }

    private fun showSnackbar(@StringRes message: Int) = showSnackbar(getString(message))

    private fun showSnackbar(message: String) {
        Snackbar.make(rootContainer, message, Snackbar.LENGTH_SHORT)
            .setAnchorView(bottomBar)
            .setBackgroundTint(accent)
            .setTextColor(onAccent)
            .show()
    }

    private companion object {
        const val SAVE_DEBOUNCE_MS = 100L
    }
}
