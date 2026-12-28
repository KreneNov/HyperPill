package io.github.hyperpill.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.NestedScrollView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.google.android.material.snackbar.Snackbar
import io.github.hyperpill.config.HyperPillConfig
import io.github.hyperpill.config.HyperPillPrefs
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private val density by lazy { resources.displayMetrics.density }
    private fun dp(v: Float): Int = (v * density).roundToInt()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val debouncedPersistRunnable = Runnable {
        persistAndBroadcast(showErrors = false)
    }

    private lateinit var prefsHandle: HyperPillPrefs.AppPrefsHandle
    private var currentConfig: HyperPillConfig = HyperPillConfig.DEFAULT
    private var isPreviewInAod: Boolean = false
    private var isBindingUi: Boolean = false
    private var hasPendingPersist: Boolean = false

    // Header & status
    private lateinit var rootContainer: LinearLayout
    private lateinit var previewContainer: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var previewView: PillPreviewView
    private lateinit var chipModeToggle: Chip
    private lateinit var chipTestSheen: Chip

    // Card 1: Size & Position
    private lateinit var sliderHeight: Slider
    private lateinit var valueHeight: TextView
    private lateinit var sliderMaxWidth: Slider
    private lateinit var valueMaxWidth: TextView
    private lateinit var subtitleMaxWidth: TextView
    private lateinit var sliderVerticalLift: Slider
    private lateinit var valueVerticalLift: TextView

    // Card 2: Liquid Glass & Effects
    private lateinit var switchLiquidGlass: MaterialSwitch
    private lateinit var glassChildrenContainer: LinearLayout
    private lateinit var switchEdgeSheen: MaterialSwitch
    private lateinit var switchAmbientTint: MaterialSwitch
    private lateinit var switchMiniEq: MaterialSwitch
    private lateinit var tintStrengthRow: LinearLayout
    private lateinit var sliderTintStrength: Slider
    private lateinit var valueTintStrength: TextView
    private lateinit var sliderBlurRadius: Slider
    private lateinit var valueBlurRadius: TextView
    private lateinit var sliderClockDepth: Slider
    private lateinit var valueClockDepth: TextView

    // Card 3: AOD & Behavior
    private lateinit var switchShowOnAod: MaterialSwitch
    private lateinit var aodAlphaRow: LinearLayout
    private lateinit var sliderAodAlpha: Slider
    private lateinit var valueAodAlpha: TextView
    private lateinit var switchAlwaysCollapse: MaterialSwitch

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        prefsHandle = HyperPillPrefs.openAppPrefs(this)
        currentConfig = HyperPillPrefs.readFromSharedPreferences(prefsHandle.prefs)

        buildContentView()
        bindConfigToUi(currentConfig)
        applyEdgeToEdgeInsets()
    }

    override fun onResume() {
        super.onResume()
        previewView.resumeAnimations()
    }

    override fun onPause() {
        if (hasPendingPersist) {
            flushPendingPersist()
        }
        previewView.pauseAnimations()
        super.onPause()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(debouncedPersistRunnable)
        super.onDestroy()
    }

    private fun buildContentView() {
        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Fixed Top Section: Header + Status + Pinned Live Preview Card
        previewContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(10f), dp(16f), dp(8f))
        }
        previewContainer.addView(buildHeader())
        if (!prefsHandle.isWorldReadableActive) {
            previewContainer.addView(buildWarningBanner())
        }
        previewContainer.addView(buildPreviewCard())
        rootContainer.addView(
            previewContainer,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        // Scrollable 3 Settings Cards
        val scrollView = NestedScrollView(this).apply {
            isFillViewport = false
            clipToPadding = false
            setPadding(dp(16f), dp(6f), dp(16f), dp(16f))
        }
        val cardsColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        cardsColumn.addView(buildSizePositionCard())
        cardsColumn.addView(buildLiquidGlassCard())
        cardsColumn.addView(buildAodBehaviorCard())
        scrollView.addView(
            cardsColumn,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        rootContainer.addView(
            scrollView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        // Fixed Bottom Action Bar
        bottomBar = buildBottomActionBar()
        rootContainer.addView(
            bottomBar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        setContentView(rootContainer)
    }

    private fun applyEdgeToEdgeInsets() {
        val initialTop = previewContainer.paddingTop
        val initialBottom = bottomBar.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            previewContainer.setPadding(
                dp(16f) + bars.left,
                initialTop + bars.top,
                dp(16f) + bars.right,
                dp(8f)
            )
            bottomBar.setPadding(
                dp(16f) + bars.left,
                dp(10f),
                dp(16f) + bars.right,
                initialBottom + bars.bottom
            )
            insets
        }
    }

    private fun buildHeader(): View {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(10f)
            }
        }

        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleView = TextView(this).apply {
            text = "HyperPill"
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 23f)
            typeface = Typeface.create(Typeface.DEFAULT, 700, false)
            letterSpacing = -0.02f
        }
        val versionBadge = TextView(this).apply {
            text = "v3.0.0-beta1"
            setTextColor(Color.parseColor("#9AC4FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            typeface = Typeface.create(Typeface.DEFAULT, 600, false)
            setPadding(dp(7f), dp(2f), dp(7f), dp(2f))
            background = GradientDrawable().apply {
                cornerRadius = dp(10f).toFloat()
                setColor(Color.argb(38, 91, 155, 255))
                setStroke(dp(1f).coerceAtLeast(1), Color.argb(72, 91, 155, 255))
            }
        }
        titleRow.addView(titleView)
        titleRow.addView(
            versionBadge,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(8f)
            }
        )
        header.addView(
            titleRow,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )

        // LSPosed Status Pill Badge
        val isActive = prefsHandle.isWorldReadableActive
        val dotColor = if (isActive) Color.parseColor("#34D399") else Color.parseColor("#F59E0B")
        val statusText = if (isActive) "Hot-Reload sẵn sàng" else "Chưa bật LSPosed"
        val statusPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10f), dp(5f), dp(10f), dp(5f))
            background = GradientDrawable().apply {
                cornerRadius = dp(20f).toFloat()
                setColor(
                    if (isActive) Color.argb(32, 52, 211, 153)
                    else Color.argb(38, 245, 158, 11)
                )
                setStroke(
                    dp(1f).coerceAtLeast(1),
                    if (isActive) Color.argb(80, 52, 211, 153)
                    else Color.argb(88, 245, 158, 11)
                )
            }
        }
        val dot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(dotColor)
            }
        }
        val label = TextView(this).apply {
            text = statusText
            setTextColor(if (isActive) Color.parseColor("#A7F3D0") else Color.parseColor("#FDE68A"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            typeface = Typeface.create(Typeface.DEFAULT, 600, false)
        }
        statusPill.addView(dot, LinearLayout.LayoutParams(dp(7f), dp(7f)).apply { marginEnd = dp(6f) })
        statusPill.addView(label)
        header.addView(statusPill)
        return header
    }

    private fun buildWarningBanner(): View {
        val banner = TextView(this).apply {
            text = "Chưa kích hoạt trong LSPosed — cần bật module & khởi động lại SystemUI"
            setTextColor(Color.parseColor("#FDE68A"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setPadding(dp(12f), dp(9f), dp(12f), dp(9f))
            background = GradientDrawable().apply {
                cornerRadius = dp(14f).toFloat()
                setColor(Color.argb(38, 245, 158, 11))
                setStroke(dp(1f).coerceAtLeast(1), Color.argb(90, 245, 158, 11))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(10f)
            }
        }
        return banner
    }

    private fun buildPreviewCard(): View {
        val card = createGlassCard(bottomMarginDp = 2f)
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12f), dp(12f), dp(12f), dp(10f))
        }

        previewView = PillPreviewView(this)
        inner.addView(
            previewView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(186f)
            )
        )

        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8f)
            }
        }

        val hintLabel = TextView(this).apply {
            text = "Live Preview"
            setTextColor(COLOR_TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            typeface = Typeface.create(Typeface.DEFAULT, 500, false)
        }
        chipRow.addView(hintLabel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        chipModeToggle = Chip(this).apply {
            text = "Màn sáng"
            isCheckable = true
            isChecked = false
            isChipIconVisible = false
            setEnsureMinTouchTargetSize(false)
            chipMinHeight = dp(30f).toFloat()
            shapeAppearanceModel = shapeAppearanceModel.withCornerSize(dp(15f).toFloat())
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            setTextColor(Color.parseColor("#E6EEFF"))
            chipBackgroundColor = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(Color.argb(66, 142, 123, 255), Color.argb(46, 255, 255, 255))
            )
            chipStrokeWidth = dp(1f).toFloat()
            chipStrokeColor = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(Color.argb(140, 142, 123, 255), Color.argb(42, 255, 255, 255))
            )
            setOnCheckedChangeListener { _, checked ->
                isPreviewInAod = checked
                text = if (checked) "Full AOD" else "Màn sáng"
                previewView.applyPreviewState(currentConfig, isPreviewInAod)
            }
        }
        chipRow.addView(
            chipModeToggle,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(8f)
            }
        )

        chipTestSheen = Chip(this).apply {
            text = "Test Sheen"
            isCheckable = false
            setEnsureMinTouchTargetSize(false)
            chipMinHeight = dp(30f).toFloat()
            shapeAppearanceModel = shapeAppearanceModel.withCornerSize(dp(15f).toFloat())
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            setTextColor(Color.parseColor("#CFE2FF"))
            chipBackgroundColor = ColorStateList.valueOf(Color.argb(48, 91, 155, 255))
            chipStrokeWidth = dp(1f).toFloat()
            chipStrokeColor = ColorStateList.valueOf(Color.argb(112, 91, 155, 255))
            setOnClickListener {
                val triggered = previewView.triggerSheenPreview()
                if (!triggered) {
                    val reason = if (isPreviewInAod) {
                        "Đang ở chế độ Full AOD — chuyển về Màn sáng để xem vệt sáng"
                    } else {
                        "Hãy bật Liquid Glass & Vệt sáng viền kính để thử hiệu ứng"
                    }
                    showSnackbar(reason)
                }
            }
        }
        chipRow.addView(chipTestSheen)

        inner.addView(chipRow)
        card.addView(inner)
        return card
    }

    private fun buildSizePositionCard(): View {
        val card = createGlassCard()
        val body = createCardBody("Kích thước & Vị trí")

        val hRow = createSliderRow(
            title = "Chiều cao viên thuốc",
            subtitle = null,
            from = HyperPillConfig.MIN_PILL_HEIGHT_DP.toFloat(),
            to = HyperPillConfig.MAX_PILL_HEIGHT_DP.toFloat(),
            initial = currentConfig.pillHeightDp.toFloat(),
            valueFormatter = { "${it.roundToInt()} dp" }
        ) { value ->
            updateConfig(currentConfig.copy(pillHeightDp = value.roundToInt()), immediate = false)
        }
        sliderHeight = hRow.slider
        valueHeight = hRow.valueText
        body.addView(hRow.container)
        body.addView(createDivider())

        val wRow = createSliderRow(
            title = "Bề rộng tối đa",
            subtitle = "Chiều rộng tối thiểu tự động: ${currentConfig.pillMinWidthDp} dp",
            from = HyperPillConfig.MIN_PILL_MAX_WIDTH_DP.toFloat(),
            to = HyperPillConfig.MAX_PILL_MAX_WIDTH_DP.toFloat(),
            initial = currentConfig.pillMaxWidthDp.toFloat(),
            valueFormatter = { "${it.roundToInt()} dp" }
        ) { value ->
            val updated = currentConfig.copy(pillMaxWidthDp = value.roundToInt())
            subtitleMaxWidth.text = "Chiều rộng tối thiểu tự động: ${updated.pillMinWidthDp} dp"
            updateConfig(updated, immediate = false)
        }
        sliderMaxWidth = wRow.slider
        valueMaxWidth = wRow.valueText
        subtitleMaxWidth = wRow.subtitleText!!
        body.addView(wRow.container)
        body.addView(createDivider())

        val liftRow = createSliderRow(
            title = "Nâng lên khỏi vân tay",
            subtitle = "Dịch viên thuốc lên trên tính từ vị trí chuẩn 2224 px",
            from = HyperPillConfig.MIN_VERTICAL_LIFT_PX.toFloat(),
            to = HyperPillConfig.MAX_VERTICAL_LIFT_PX.toFloat(),
            initial = currentConfig.verticalLiftPx.toFloat(),
            valueFormatter = { "+${it.roundToInt()} px" }
        ) { value ->
            updateConfig(currentConfig.copy(verticalLiftPx = value.roundToInt()), immediate = false)
        }
        sliderVerticalLift = liftRow.slider
        valueVerticalLift = liftRow.valueText
        body.addView(liftRow.container)

        val safeNote = TextView(this).apply {
            text = "Vùng cảm biến vân tay UDFPS luôn được bảo vệ tự động (mép dưới ≤ 2230 px)."
            setTextColor(Color.parseColor("#8FB8FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
            background = GradientDrawable().apply {
                cornerRadius = dp(12f).toFloat()
                setColor(Color.argb(26, 91, 155, 255))
                setStroke(dp(1f).coerceAtLeast(1), Color.argb(56, 91, 155, 255))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8f)
            }
        }
        body.addView(safeNote)

        card.addView(body)
        return card
    }

    private fun buildLiquidGlassCard(): View {
        val card = createGlassCard()
        val body = createCardBody("Liquid Glass & Hiệu ứng")

        val masterRow = createSwitchRow(
            title = "Hiệu ứng Liquid Glass",
            subtitle = "Công tắc tổng cho độ bóng, vệt sáng, ánh màu và sóng nhạc",
            checked = currentConfig.liquidGlassEnabled
        ) { checked ->
            val next = currentConfig.copy(liquidGlassEnabled = checked)
            updateDependencyStates(next)
            updateConfig(next, immediate = true)
        }
        switchLiquidGlass = masterRow.toggle
        body.addView(masterRow.container)

        glassChildrenContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val sheenRow = createSwitchRow(
            title = "Vệt sáng viền kính",
            subtitle = "Chạy 1 nhịp phản quang khi mở khóa hoặc chuyển thẻ",
            checked = currentConfig.edgeSheenEnabled
        ) { checked ->
            updateConfig(currentConfig.copy(edgeSheenEnabled = checked), immediate = true)
        }
        switchEdgeSheen = sheenRow.toggle
        glassChildrenContainer.addView(createDivider())
        glassChildrenContainer.addView(sheenRow.container)

        val tintRow = createSwitchRow(
            title = "Ánh màu theo ảnh bìa / app",
            subtitle = "Tự lấy màu chủ đạo dịu nhẹ theo nội dung đang phát",
            checked = currentConfig.ambientTintEnabled
        ) { checked ->
            val next = currentConfig.copy(ambientTintEnabled = checked)
            updateDependencyStates(next)
            updateConfig(next, immediate = true)
        }
        switchAmbientTint = tintRow.toggle
        glassChildrenContainer.addView(createDivider())
        glassChildrenContainer.addView(tintRow.container)

        val eqRow = createSwitchRow(
            title = "Sóng nhạc Mini Equalizer",
            subtitle = "3 cột sóng nhịp theo nhạc khi màn hình sáng",
            checked = currentConfig.miniEqualizerEnabled
        ) { checked ->
            updateConfig(currentConfig.copy(miniEqualizerEnabled = checked), immediate = true)
        }
        switchMiniEq = eqRow.toggle
        glassChildrenContainer.addView(createDivider())
        glassChildrenContainer.addView(eqRow.container)

        val tintStrengthRowSpec = createSliderRow(
            title = "Cường độ ánh màu",
            subtitle = null,
            from = HyperPillConfig.MIN_AMBIENT_TINT_STRENGTH_PERCENT.toFloat(),
            to = HyperPillConfig.MAX_AMBIENT_TINT_STRENGTH_PERCENT.toFloat(),
            initial = currentConfig.ambientTintStrengthPercent.toFloat(),
            valueFormatter = { "${it.roundToInt()}%" }
        ) { value ->
            updateConfig(
                currentConfig.copy(ambientTintStrengthPercent = value.roundToInt()),
                immediate = false
            )
        }
        tintStrengthRow = tintStrengthRowSpec.container
        sliderTintStrength = tintStrengthRowSpec.slider
        valueTintStrength = tintStrengthRowSpec.valueText
        glassChildrenContainer.addView(createDivider())
        glassChildrenContainer.addView(tintStrengthRow)

        body.addView(glassChildrenContainer)
        body.addView(createDivider())

        val blurRow = createSliderRow(
            title = "Độ mờ kính nền (Blur)",
            subtitle = "Đặt 0 px để tắt hẳn MIUI background blur (tối đa 84 px, mặc định 64 px giữ mượt 120Hz)",
            from = HyperPillConfig.MIN_BACKGROUND_BLUR_RADIUS_PX.toFloat(),
            to = HyperPillConfig.MAX_BACKGROUND_BLUR_RADIUS_PX.toFloat(),
            initial = currentConfig.backgroundBlurRadiusPx.toFloat(),
            valueFormatter = { v -> if (v.roundToInt() == 0) "Tắt" else "${v.roundToInt()} px" }
        ) { value ->
            updateConfig(currentConfig.copy(backgroundBlurRadiusPx = value.roundToInt()), immediate = false)
        }
        sliderBlurRadius = blurRow.slider
        valueBlurRadius = blurRow.valueText
        body.addView(blurRow.container)
        body.addView(createDivider())

        val clockRow = createSliderRow(
            title = "Độ mờ đồng hồ khi bung thông báo",
            subtitle = "Mặc định 100% giữ đồng hồ rõ nét phía trên Stack; kéo giảm để làm mờ",
            from = HyperPillConfig.MIN_CLOCK_DEPTH_ALPHA_PERCENT.toFloat(),
            to = HyperPillConfig.MAX_CLOCK_DEPTH_ALPHA_PERCENT.toFloat(),
            initial = currentConfig.clockDepthAlphaPercent.toFloat(),
            valueFormatter = { v ->
                val p = v.roundToInt()
                if (p >= 100) "100% (Giữ nguyên)" else "$p%"
            }
        ) { value ->
            updateConfig(currentConfig.copy(clockDepthAlphaPercent = value.roundToInt()), immediate = false)
        }
        sliderClockDepth = clockRow.slider
        valueClockDepth = clockRow.valueText
        body.addView(clockRow.container)

        card.addView(body)
        return card
    }

    private fun buildAodBehaviorCard(): View {
        val card = createGlassCard(bottomMarginDp = 6f)
        val body = createCardBody("Chế độ AOD & Hành vi")

        val aodSwitchRow = createSwitchRow(
            title = "Hiển thị trên Full-Screen AOD",
            subtitle = "Tắt sẽ ẩn viên thuốc khi vào màn hình luôn bật",
            checked = currentConfig.showOnFullAod
        ) { checked ->
            val next = currentConfig.copy(showOnFullAod = checked)
            updateDependencyStates(next)
            updateConfig(next, immediate = true)
        }
        switchShowOnAod = aodSwitchRow.toggle
        body.addView(aodSwitchRow.container)
        body.addView(createDivider())

        val aodAlphaRowSpec = createSliderRow(
            title = "Độ sáng trên AOD",
            subtitle = null,
            from = HyperPillConfig.MIN_AOD_ALPHA_PERCENT.toFloat(),
            to = HyperPillConfig.MAX_AOD_ALPHA_PERCENT.toFloat(),
            initial = currentConfig.aodAlphaPercent.toFloat(),
            valueFormatter = { "${it.roundToInt()}%" }
        ) { value ->
            updateConfig(currentConfig.copy(aodAlphaPercent = value.roundToInt()), immediate = false)
        }
        aodAlphaRow = aodAlphaRowSpec.container
        sliderAodAlpha = aodAlphaRowSpec.slider
        valueAodAlpha = aodAlphaRowSpec.valueText
        body.addView(aodAlphaRow)
        body.addView(createDivider())

        val collapseRow = createSwitchRow(
            title = "Luôn thu về viên thuốc khi khóa máy",
            subtitle = "Tắt: giữ nguyên Pill hoặc Stack theo trạng thái gần nhất",
            checked = currentConfig.alwaysCollapseOnLock
        ) { checked ->
            updateConfig(currentConfig.copy(alwaysCollapseOnLock = checked), immediate = true)
        }
        switchAlwaysCollapse = collapseRow.toggle
        body.addView(collapseRow.container)

        card.addView(body)
        return card
    }

    private fun buildBottomActionBar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16f), dp(10f), dp(16f), dp(12f))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EB0E1118"))
                setStroke(dp(1f).coerceAtLeast(1), Color.argb(20, 255, 255, 255))
            }
        }

        val resetBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Đặt lại mặc định"
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f)
            setTextColor(Color.parseColor("#D5DCEB"))
            strokeColor = ColorStateList.valueOf(Color.argb(56, 255, 255, 255))
            strokeWidth = dp(1f).coerceAtLeast(1)
            cornerRadius = dp(16f)
            minimumHeight = dp(48f)
            setOnClickListener { confirmResetDefaults() }
        }
        bar.addView(
            resetBtn,
            LinearLayout.LayoutParams(0, dp(48f), 1f).apply {
                marginEnd = dp(10f)
            }
        )

        val syncBtn = MaterialButton(this).apply {
            text = "Đồng bộ ngay"
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f)
            typeface = Typeface.create(Typeface.DEFAULT, 600, false)
            setTextColor(Color.parseColor("#071326"))
            backgroundTintList = ColorStateList.valueOf(COLOR_ACCENT_BLUE)
            cornerRadius = dp(16f)
            minimumHeight = dp(48f)
            setOnClickListener {
                flushPendingPersist(forceBroadcast = true)
                if (!isPreviewInAod && currentConfig.effectiveEdgeSheenEnabled) {
                    previewView.triggerSheenPreview()
                }
                showSnackbar(
                    if (prefsHandle.isWorldReadableActive) "Đã gửi cấu hình sang SystemUI"
                    else "Đã lưu cục bộ — cần bật module trong LSPosed để áp dụng"
                )
            }
        }
        bar.addView(
            syncBtn,
            LinearLayout.LayoutParams(0, dp(48f), 1f)
        )
        return bar
    }

    private fun confirmResetDefaults() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Đặt lại mặc định?")
            .setMessage("Toàn bộ kích thước, hiệu ứng Liquid Glass và thiết lập AOD sẽ trở về mặc định của bản v3.0.0-beta1.")
            .setNegativeButton("Hủy", null)
            .setPositiveButton("Đặt lại") { _, _ ->
                currentConfig = HyperPillConfig.DEFAULT
                bindConfigToUi(currentConfig)
                flushPendingPersist(forceBroadcast = true)
                showSnackbar("Đã khôi phục mặc định")
            }
            .show()
    }

    private fun bindConfigToUi(config: HyperPillConfig) {
        val safe = config.sanitized()
        currentConfig = safe
        isBindingUi = true
        try {
            sliderHeight.value = safe.pillHeightDp.toFloat()
            valueHeight.text = "${safe.pillHeightDp} dp"

            sliderMaxWidth.value = safe.pillMaxWidthDp.toFloat()
            valueMaxWidth.text = "${safe.pillMaxWidthDp} dp"
            subtitleMaxWidth.text = "Chiều rộng tối thiểu tự động: ${safe.pillMinWidthDp} dp"

            sliderVerticalLift.value = safe.verticalLiftPx.toFloat()
            valueVerticalLift.text = "+${safe.verticalLiftPx} px"

            switchLiquidGlass.isChecked = safe.liquidGlassEnabled
            switchEdgeSheen.isChecked = safe.edgeSheenEnabled
            switchAmbientTint.isChecked = safe.ambientTintEnabled
            switchMiniEq.isChecked = safe.miniEqualizerEnabled

            sliderTintStrength.value = safe.ambientTintStrengthPercent.toFloat()
            valueTintStrength.text = "${safe.ambientTintStrengthPercent}%"

            sliderBlurRadius.value = safe.backgroundBlurRadiusPx.toFloat()
            valueBlurRadius.text = if (safe.backgroundBlurRadiusPx == 0) "Tắt" else "${safe.backgroundBlurRadiusPx} px"

            sliderClockDepth.value = safe.clockDepthAlphaPercent.toFloat()
            valueClockDepth.text = if (safe.clockDepthAlphaPercent >= 100) {
                "100% (Giữ nguyên)"
            } else {
                "${safe.clockDepthAlphaPercent}%"
            }

            switchShowOnAod.isChecked = safe.showOnFullAod
            sliderAodAlpha.value = safe.aodAlphaPercent.toFloat()
            valueAodAlpha.text = "${safe.aodAlphaPercent}%"
            switchAlwaysCollapse.isChecked = safe.alwaysCollapseOnLock

            updateDependencyStates(safe)
            previewView.applyPreviewState(safe, isPreviewInAod)
        } finally {
            isBindingUi = false
        }
    }

    private fun updateDependencyStates(config: HyperPillConfig) {
        val glassOn = config.liquidGlassEnabled
        switchEdgeSheen.isEnabled = glassOn
        switchAmbientTint.isEnabled = glassOn
        switchMiniEq.isEnabled = glassOn
        glassChildrenContainer.alpha = if (glassOn) 1f else 0.44f

        val tintActive = glassOn && config.ambientTintEnabled
        sliderTintStrength.isEnabled = tintActive
        tintStrengthRow.alpha = if (tintActive) 1f else 0.44f

        val aodOn = config.showOnFullAod
        sliderAodAlpha.isEnabled = aodOn
        aodAlphaRow.alpha = if (aodOn) 1f else 0.44f
    }

    private fun updateConfig(next: HyperPillConfig, immediate: Boolean) {
        if (isBindingUi) return
        currentConfig = next.sanitized()
        previewView.applyPreviewState(currentConfig, isPreviewInAod)
        hasPendingPersist = true
        if (immediate) {
            flushPendingPersist(forceBroadcast = true)
        } else {
            mainHandler.removeCallbacks(debouncedPersistRunnable)
            mainHandler.postDelayed(debouncedPersistRunnable, SAVE_DEBOUNCE_MS)
        }
    }

    private fun flushPendingPersist(forceBroadcast: Boolean = false) {
        mainHandler.removeCallbacks(debouncedPersistRunnable)
        if (hasPendingPersist || forceBroadcast) {
            persistAndBroadcast(showErrors = forceBroadcast)
        }
    }

    private fun persistAndBroadcast(showErrors: Boolean) {
        hasPendingPersist = false
        val updatedAtMs = System.currentTimeMillis()
        runCatching {
            HyperPillPrefs.writeToSharedPreferences(prefsHandle.prefs, currentConfig, updatedAtMs)
            HyperPillPrefs.broadcastConfigChanged(this, currentConfig, updatedAtMs)
        }.onFailure {
            if (showErrors) {
                showSnackbar("Không thể lưu cấu hình: ${it.message}")
            }
        }
    }

    private fun showSnackbar(message: String) {
        Snackbar.make(rootContainer, message, Snackbar.LENGTH_SHORT)
            .setAnchorView(bottomBar)
            .setBackgroundTint(Color.parseColor("#23293A"))
            .setTextColor(COLOR_TEXT_PRIMARY)
            .show()
    }

    // --- Reusable dark glass UI builders ---
    private fun createGlassCard(bottomMarginDp: Float = 12f): MaterialCardView {
        return MaterialCardView(this).apply {
            radius = dp(20f).toFloat()
            cardElevation = 0f
            setCardBackgroundColor(COLOR_CARD_BG)
            strokeWidth = dp(1f).coerceAtLeast(1)
            strokeColor = COLOR_CARD_BORDER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(bottomMarginDp)
            }
        }
    }

    private fun createCardBody(sectionTitle: String): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(14f), dp(16f), dp(14f))
            addView(
                TextView(this@MainActivity).apply {
                    text = sectionTitle
                    setTextColor(Color.parseColor("#9AC4FF"))
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
                    typeface = Typeface.create(Typeface.DEFAULT, 700, false)
                    letterSpacing = 0.04f
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = dp(6f)
                    }
                }
            )
        }
    }

    private fun createDivider(): View {
        return View(this).apply {
            setBackgroundColor(Color.argb(18, 255, 255, 255))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(1f).coerceAtLeast(1)
            ).apply {
                topMargin = dp(6f)
                bottomMargin = dp(6f)
            }
        }
    }

    private class SliderRow(
        val container: LinearLayout,
        val slider: Slider,
        val valueText: TextView,
        val subtitleText: TextView?
    )

    private fun createSliderRow(
        title: String,
        subtitle: String?,
        from: Float,
        to: Float,
        initial: Float,
        valueFormatter: (Float) -> String,
        onChanged: (Float) -> Unit
    ): SliderRow {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(2f), 0, dp(2f))
        }
        val topLine = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleView = TextView(this).apply {
            text = title
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            typeface = Typeface.create(Typeface.DEFAULT, 500, false)
        }
        val valueText = TextView(this).apply {
            text = valueFormatter(initial)
            setTextColor(Color.parseColor("#BFD7FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            typeface = Typeface.create(Typeface.DEFAULT, 600, false)
            fontFeatureSettings = "tnum"
            setPadding(dp(8f), dp(2f), dp(8f), dp(2f))
            background = GradientDrawable().apply {
                cornerRadius = dp(10f).toFloat()
                setColor(Color.argb(30, 91, 155, 255))
            }
        }
        topLine.addView(titleView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        topLine.addView(valueText)
        container.addView(topLine)

        val subtitleView = subtitle?.let { sub ->
            TextView(this).apply {
                text = sub
                setTextColor(COLOR_TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(2f)
                }
            }.also { container.addView(it) }
        }

        val slider = Slider(this).apply {
            valueFrom = from
            valueTo = to
            stepSize = 1f
            value = initial.coerceIn(from, to)
            isTickVisible = false
            thumbTintList = ColorStateList.valueOf(COLOR_ACCENT_BLUE)
            trackActiveTintList = ColorStateList.valueOf(COLOR_ACCENT_BLUE)
            trackInactiveTintList = ColorStateList.valueOf(Color.argb(48, 255, 255, 255))
            haloTintList = ColorStateList.valueOf(Color.argb(48, 91, 155, 255))
            addOnChangeListener { _, newValue, fromUser ->
                valueText.text = valueFormatter(newValue)
                if (fromUser && !isBindingUi) {
                    onChanged(newValue)
                }
            }
        }
        container.addView(
            slider,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(2f)
            }
        )
        return SliderRow(container, slider, valueText, subtitleView)
    }

    private class SwitchRow(
        val container: LinearLayout,
        val toggle: MaterialSwitch
    )

    private fun createSwitchRow(
        title: String,
        subtitle: String?,
        checked: Boolean,
        onCheckedChanged: (Boolean) -> Unit
    ): SwitchRow {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48f)
            setPadding(0, dp(2f), 0, dp(2f))
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        textCol.addView(
            TextView(this).apply {
                text = title
                setTextColor(COLOR_TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
                typeface = Typeface.create(Typeface.DEFAULT, 500, false)
            }
        )
        if (!subtitle.isNullOrBlank()) {
            textCol.addView(
                TextView(this).apply {
                    text = subtitle
                    setTextColor(COLOR_TEXT_SECONDARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = dp(2f)
                    }
                }
            )
        }
        row.addView(
            textCol,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(12f)
            }
        )

        val toggle = MaterialSwitch(this).apply {
            isChecked = checked
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(Color.WHITE, Color.parseColor("#B5BED1"))
            )
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(COLOR_ACCENT_BLUE, Color.parseColor("#2A3142"))
            )
            trackDecorationTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(Color.TRANSPARENT, Color.argb(46, 255, 255, 255))
            )
            setOnCheckedChangeListener { _, isChecked ->
                if (!isBindingUi) {
                    onCheckedChanged(isChecked)
                }
            }
        }
        row.addView(toggle)
        row.setOnClickListener {
            if (toggle.isEnabled) {
                toggle.toggle()
            }
        }
        return SwitchRow(row, toggle)
    }

    private companion object {
        const val SAVE_DEBOUNCE_MS = 100L
        val COLOR_BG = Color.parseColor("#0B0D12")
        val COLOR_CARD_BG = Color.parseColor("#161A24")
        val COLOR_CARD_BORDER = Color.argb(26, 255, 255, 255)
        val COLOR_TEXT_PRIMARY = Color.parseColor("#F2F5FA")
        val COLOR_TEXT_SECONDARY = Color.parseColor("#9AA5BA")
        val COLOR_ACCENT_BLUE = Color.parseColor("#5B9BFF")
    }
}
