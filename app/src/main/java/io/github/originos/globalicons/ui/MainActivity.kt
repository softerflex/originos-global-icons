package io.github.originos.globalicons.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.ImageView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.google.android.material.snackbar.Snackbar
import io.github.originos.globalicons.R
import io.github.originos.globalicons.config.ConfigRepository
import io.github.originos.globalicons.config.IconMode
import io.github.originos.globalicons.config.LiquidGlassTint
import io.github.originos.globalicons.config.ModuleConfig
import io.github.originos.globalicons.config.PaletteColors
import io.github.originos.globalicons.config.PalettePreset
import io.github.originos.globalicons.databinding.ActivityMainBinding
import io.github.originos.globalicons.render.LiquidGlassColors
import io.github.originos.globalicons.render.MonochromeMath
import io.github.originos.globalicons.render.PaletteResolver
import io.github.originos.globalicons.xposed.XposedStatus
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private var currentConfig: ModuleConfig = ModuleConfig.DEFAULT
    private var isBindingUi: Boolean = false
    private var isTutorialExpanded: Boolean = false
    private var lastLiveBlurBroadcastMs: Long = 0L

    private val exclusionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        reloadAndRender()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        supportFragmentManager.setFragmentResultListener(
            ColorPickerDialog.REQUEST_KEY,
            this
        ) { _, result ->
            val newBack = result.getInt(
                ColorPickerDialog.RESULT_BACK_COLOR,
                currentConfig.customBackColor
            )
            val newFore = result.getInt(
                ColorPickerDialog.RESULT_FORE_COLOR,
                currentConfig.customForeColor
            )
            currentConfig = ConfigRepository.setCustomColors(this, newBack, newFore)
            renderState()
        }

        isTutorialExpanded = savedInstanceState?.getBoolean(KEY_TUTORIAL_EXPANDED)
            ?: !XposedStatus.isModuleActive()
        applyTutorialExpandedState(animate = false)

        setupInteractions()
        reloadAndRender()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_TUTORIAL_EXPANDED, isTutorialExpanded)
    }

    override fun onResume() {
        super.onResume()
        if (XposedStatus.isModuleActive()) {
            ConfigRepository.ensureWorldReadableSynced(this)
        }
        reloadAndRender()
    }

    private fun setupInteractions() {
        binding.chipAuthorTelegram.setOnClickListener {
            openAuthorTelegram()
        }

        binding.rowTutorialHeader.setOnClickListener {
            isTutorialExpanded = !isTutorialExpanded
            applyTutorialExpandedState(animate = true)
        }

        binding.cardStatusBanner.setOnClickListener {
            if (!XposedStatus.isModuleActive()) {
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.status_inactive_title)
                    .setMessage(R.string.status_inactive_action_hint)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
        }

        binding.rowMasterEnable.setOnClickListener {
            binding.switchMasterEnable.toggle()
        }
        binding.switchMasterEnable.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingUi) return@setOnCheckedChangeListener
            currentConfig = ConfigRepository.setEnabled(this, isChecked)
            renderState()
        }

        val selectMode = { newMode: IconMode ->
            if (!isBindingUi && newMode != currentConfig.mode) {
                currentConfig = ConfigRepository.setIconMode(this, newMode)
                renderState()
            }
        }
        binding.optionModeHybrid.setOnClickListener { selectMode(IconMode.HYBRID) }
        binding.optionModeFull.setOnClickListener { selectMode(IconMode.FULL_MONOCHROME) }
        binding.optionModeLiquidGlass.setOnClickListener { selectMode(IconMode.LIQUID_GLASS) }

        binding.chipGroupPalette.setOnCheckedStateChangeListener { _, checkedIds ->
            if (isBindingUi) return@setOnCheckedStateChangeListener
            val checkedId = checkedIds.firstOrNull()
            if (currentConfig.mode == IconMode.LIQUID_GLASS) {
                val newTint = when (checkedId) {
                    R.id.chipPaletteSystem -> LiquidGlassTint.SYSTEM_DEFAULT
                    R.id.chipPaletteMaterialYou -> LiquidGlassTint.MATERIAL_YOU
                    R.id.chipPaletteCustom -> LiquidGlassTint.CUSTOM
                    else -> LiquidGlassTint.CLEAR_WHITE
                }
                if (newTint != currentConfig.liquidGlassTint) {
                    currentConfig = ConfigRepository.setLiquidGlassTint(this, newTint)
                    renderState()
                }
            } else {
                val newPreset = when (checkedId) {
                    R.id.chipPaletteMaterialYou -> PalettePreset.MATERIAL_YOU
                    R.id.chipPaletteCustom -> PalettePreset.CUSTOM
                    else -> PalettePreset.SYSTEM_DEFAULT
                }
                if (newPreset != currentConfig.palettePreset) {
                    currentConfig = ConfigRepository.setPalettePreset(this, newPreset)
                    renderState()
                }
            }
        }

        binding.rowBackSwatch.setOnClickListener {
            handleSwatchClick(ColorPickerDialog.TARGET_BACKGROUND)
        }
        binding.rowForeSwatch.setOnClickListener {
            handleSwatchClick(ColorPickerDialog.TARGET_FOREGROUND)
        }
        binding.btnSwapColors.setOnClickListener {
            val isCustomActive = if (currentConfig.mode == IconMode.LIQUID_GLASS) {
                currentConfig.liquidGlassTint == LiquidGlassTint.CUSTOM
            } else {
                currentConfig.palettePreset == PalettePreset.CUSTOM
            }
            if (isCustomActive) {
                currentConfig = ConfigRepository.setCustomColors(
                    this,
                    currentConfig.customForeColor,
                    currentConfig.customBackColor
                )
                renderState()
            }
        }

        binding.rowWallpaperBlurToggle.setOnClickListener {
            binding.switchWallpaperBlur.toggle()
        }
        binding.switchWallpaperBlur.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingUi) return@setOnCheckedChangeListener
            val targetIntensity = if (isChecked && currentConfig.homeWallpaperBlurIntensity <= 0) {
                35
            } else {
                currentConfig.homeWallpaperBlurIntensity
            }
            currentConfig = ConfigRepository.setHomeWallpaperBlur(
                context = this,
                enabled = isChecked,
                intensity = targetIntensity
            )
            renderState()
        }
        binding.sliderWallpaperBlur.addOnChangeListener { _, value, fromUser ->
            val intVal = value.roundToInt().coerceIn(0, 100)
            binding.tvWallpaperBlurValue.text = getString(R.string.wallpaper_blur_value_format, intVal)
            if (!fromUser || isBindingUi) return@addOnChangeListener
            val now = SystemClock.uptimeMillis()
            if (now - lastLiveBlurBroadcastMs >= 90L) {
                lastLiveBlurBroadcastMs = now
                ConfigRepository.sendWallpaperBlurBroadcast(
                    context = this,
                    enabled = currentConfig.homeWallpaperBlurEnabled,
                    intensity = intVal
                )
            }
        }
        binding.sliderWallpaperBlur.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {}

            override fun onStopTrackingTouch(slider: Slider) {
                if (isBindingUi) return
                val intVal = slider.value.roundToInt().coerceIn(0, 100)
                currentConfig = ConfigRepository.setHomeWallpaperBlur(
                    context = this@MainActivity,
                    enabled = currentConfig.homeWallpaperBlurEnabled,
                    intensity = intVal
                )
                renderState()
            }
        })

        binding.cardExclusions.setOnClickListener {
            exclusionLauncher.launch(Intent(this, ExclusionListActivity::class.java))
        }

        binding.btnRefreshCache.setOnClickListener {
            triggerCacheRefresh()
        }
    }

    private fun handleSwatchClick(target: Int) {
        val isLiquidGlass = currentConfig.mode == IconMode.LIQUID_GLASS
        val isCustom = if (isLiquidGlass) {
            currentConfig.liquidGlassTint == LiquidGlassTint.CUSTOM
        } else {
            currentConfig.palettePreset == PalettePreset.CUSTOM
        }

        if (isCustom) {
            ColorPickerDialog.newInstance(
                target = target,
                backColor = currentConfig.customBackColor,
                foreColor = currentConfig.customForeColor,
                isLiquidGlass = isLiquidGlass
            ).show(supportFragmentManager, TAG_COLOR_PICKER)
        } else {
            val hintRes = if (isLiquidGlass) {
                R.string.palette_glass_readonly_hint
            } else {
                R.string.palette_readonly_hint
            }
            Snackbar.make(
                binding.rootCoordinator,
                hintRes,
                Snackbar.LENGTH_LONG
            ).setAction(R.string.palette_custom) {
                if (isLiquidGlass) {
                    val glass = resolveLightPinnedGlass()
                    val initTint = ModuleConfig.ensureOpaqueAlpha(glass.glassTintRgb)
                    val initGlyph = ModuleConfig.ensureOpaqueAlpha(glass.glyphColor)
                    currentConfig = ConfigRepository.save(
                        this,
                        currentConfig.copy(
                            liquidGlassTint = LiquidGlassTint.CUSTOM,
                            customBackColor = initTint,
                            customForeColor = initGlyph
                        )
                    )
                } else {
                    val resolved = resolveLightPinnedPalette()
                    currentConfig = ConfigRepository.save(
                        this,
                        currentConfig.copy(
                            palettePreset = PalettePreset.CUSTOM,
                            customBackColor = resolved.backColor,
                            customForeColor = resolved.foreColor
                        )
                    )
                }
                renderState()
                ColorPickerDialog.newInstance(
                    target = target,
                    backColor = currentConfig.customBackColor,
                    foreColor = currentConfig.customForeColor,
                    isLiquidGlass = isLiquidGlass
                ).show(supportFragmentManager, TAG_COLOR_PICKER)
            }.show()
        }
    }

    private fun triggerCacheRefresh() {
        binding.btnRefreshCache.isEnabled = false
        binding.btnRefreshCache.setText(R.string.cache_refreshing)
        CacheRefreshController.refreshCache(this) { result ->
            if (isFinishing || isDestroyed) return@refreshCache
            binding.btnRefreshCache.isEnabled = true
            binding.btnRefreshCache.setText(R.string.cache_refresh_button)
            Snackbar.make(binding.rootCoordinator, result.message, Snackbar.LENGTH_LONG).show()
        }
    }

    private fun reloadAndRender() {
        currentConfig = ConfigRepository.load(this)
        renderState()
    }

    private fun renderState() {
        isBindingUi = true
        try {
            updateStatusBanner()
            binding.switchMasterEnable.isChecked = currentConfig.enabled
            updateModeSelectionCards(currentConfig.mode)

            val isLiquidGlass = currentConfig.mode == IconMode.LIQUID_GLASS
            binding.chipPaletteClearGlass.visibility = if (isLiquidGlass) View.VISIBLE else View.GONE

            if (isLiquidGlass) {
                binding.chipGroupPalette.check(
                    when (currentConfig.liquidGlassTint) {
                        LiquidGlassTint.CLEAR_WHITE -> R.id.chipPaletteClearGlass
                        LiquidGlassTint.SYSTEM_DEFAULT -> R.id.chipPaletteSystem
                        LiquidGlassTint.MATERIAL_YOU -> R.id.chipPaletteMaterialYou
                        LiquidGlassTint.CUSTOM -> R.id.chipPaletteCustom
                    }
                )
            } else {
                binding.chipGroupPalette.check(
                    when (currentConfig.palettePreset) {
                        PalettePreset.SYSTEM_DEFAULT -> R.id.chipPaletteSystem
                        PalettePreset.MATERIAL_YOU -> R.id.chipPaletteMaterialYou
                        PalettePreset.CUSTOM -> R.id.chipPaletteCustom
                    }
                )
            }

            updatePaletteCard()
            updateWallpaperBlurCard()
            updateExclusionsCard()
        } finally {
            isBindingUi = false
        }
    }

    private fun updateStatusBanner() {
        val active = XposedStatus.isModuleActive()
        val apiVersion = XposedStatus.getXposedApiVersion()
        val worldReadable = ConfigRepository.isWorldReadableAvailable(this)

        if (active) {
            val bg = ContextCompat.getColor(this, R.color.og_status_active_bg)
            val fg = ContextCompat.getColor(this, R.color.og_status_active_fg)
            val stroke = ContextCompat.getColor(this, R.color.og_status_active_stroke)
            binding.cardStatusBanner.setCardBackgroundColor(bg)
            binding.cardStatusBanner.strokeColor = stroke
            binding.ivStatusIcon.setImageResource(R.drawable.ic_check_circle)
            binding.ivStatusIcon.imageTintList = ColorStateList.valueOf(fg)
            binding.tvStatusTitle.setText(R.string.status_active_title)
            binding.tvStatusTitle.setTextColor(fg)
            binding.tvStatusSubtitle.text = if (worldReadable) {
                getString(R.string.status_active_subtitle, apiVersion)
            } else {
                getString(R.string.status_active_no_prefs_subtitle, apiVersion)
            }
            binding.tvStatusSubtitle.setTextColor(fg)
        } else {
            val bg = ContextCompat.getColor(this, R.color.og_status_inactive_bg)
            val fg = ContextCompat.getColor(this, R.color.og_status_inactive_fg)
            val stroke = ContextCompat.getColor(this, R.color.og_status_inactive_stroke)
            binding.cardStatusBanner.setCardBackgroundColor(bg)
            binding.cardStatusBanner.strokeColor = stroke
            binding.ivStatusIcon.setImageResource(R.drawable.ic_warning)
            binding.ivStatusIcon.imageTintList = ColorStateList.valueOf(fg)
            binding.tvStatusTitle.setText(R.string.status_inactive_title)
            binding.tvStatusTitle.setTextColor(fg)
            binding.tvStatusSubtitle.setText(R.string.status_inactive_subtitle)
            binding.tvStatusSubtitle.setTextColor(fg)
        }
    }

    private fun updatePaletteCard() {
        val density = resources.displayMetrics.density
        val isLiquidGlass = currentConfig.mode == IconMode.LIQUID_GLASS

        if (isLiquidGlass) {
            val glass = resolveLightPinnedGlass()
            val tintSwatchColor = if (glass.isClearWhite) {
                0xFFFFFFFF.toInt()
            } else {
                ModuleConfig.ensureOpaqueAlpha(glass.glassTintRgb)
            }
            val glyphSwatchColor = ModuleConfig.ensureOpaqueAlpha(glass.glyphColor)

            binding.tvPaletteCardTitle.setText(R.string.palette_glass_card_title)
            binding.tvBackSwatchLabel.setText(R.string.palette_glass_tint_label)
            binding.tvForeSwatchLabel.setText(R.string.palette_glass_glyph_label)

            binding.viewBackSwatch.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(tintSwatchColor)
                setStroke((1.5f * density).roundToInt(), 0x33000000)
            }
            binding.viewForeSwatch.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(glyphSwatchColor)
                setStroke((1.5f * density).roundToInt(), 0x33000000)
            }

            binding.tvBackHex.text = formatHex(tintSwatchColor)
            binding.tvForeHex.text = formatHex(glyphSwatchColor)
            binding.tvContrastRatio.setText(
                if (glass.isClearWhite) R.string.palette_glass_clear_badge else R.string.palette_glass_tinted_badge
            )

            val isCustom = currentConfig.liquidGlassTint == LiquidGlassTint.CUSTOM
            binding.btnSwapColors.visibility = if (isCustom) View.VISIBLE else View.GONE
            binding.tvPaletteHint.setText(
                if (isCustom) R.string.palette_glass_custom_hint else R.string.palette_glass_readonly_hint
            )
            return
        }

        val palette = resolveLightPinnedPalette()
        binding.tvPaletteCardTitle.setText(R.string.palette_card_title)
        binding.tvBackSwatchLabel.setText(R.string.palette_background_label)
        binding.tvForeSwatchLabel.setText(R.string.palette_foreground_label)

        binding.viewBackSwatch.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(palette.backColor)
            setStroke((1.5f * density).roundToInt(), 0x33000000)
        }
        binding.viewForeSwatch.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(palette.foreColor)
            setStroke((1.5f * density).roundToInt(), 0x33000000)
        }

        binding.tvBackHex.text = formatHex(palette.backColor)
        binding.tvForeHex.text = formatHex(palette.foreColor)

        val ratio = MonochromeMath.contrastRatio(palette.backColor, palette.foreColor)
        binding.tvContrastRatio.text = getString(R.string.palette_contrast_format, ratio)

        val isCustom = currentConfig.palettePreset == PalettePreset.CUSTOM
        binding.btnSwapColors.visibility = if (isCustom) View.VISIBLE else View.GONE
        binding.tvPaletteHint.setText(
            if (isCustom) R.string.palette_custom_hint else R.string.palette_readonly_hint
        )
    }

    private fun updateWallpaperBlurCard() {
        val enabled = currentConfig.homeWallpaperBlurEnabled
        val intensity = currentConfig.homeWallpaperBlurIntensity.coerceIn(0, 100)
        binding.switchWallpaperBlur.isChecked = enabled
        binding.layoutWallpaperBlurSlider.visibility = if (enabled) View.VISIBLE else View.GONE
        binding.sliderWallpaperBlur.value = intensity.toFloat()
        binding.tvWallpaperBlurValue.text = getString(R.string.wallpaper_blur_value_format, intensity)
    }

    private fun openAuthorTelegram() {
        val handle = getString(R.string.author_telegram_handle)
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(getString(R.string.author_telegram_url)))
            startActivity(intent)
        } catch (_: Throwable) {
            val clipboard = getSystemService(ClipboardManager::class.java)
            clipboard?.setPrimaryClip(ClipData.newPlainText("Telegram", handle))
            Snackbar.make(binding.rootCoordinator, R.string.author_telegram_copied, Snackbar.LENGTH_SHORT).show()
        }
    }

    private fun applyTutorialExpandedState(animate: Boolean) {
        binding.layoutTutorialSteps.visibility = if (isTutorialExpanded) View.VISIBLE else View.GONE
        val targetRotation = if (isTutorialExpanded) 180f else 0f
        if (animate) {
            binding.ivTutorialChevron.animate().rotation(targetRotation).setDuration(180L).start()
        } else {
            binding.ivTutorialChevron.rotation = targetRotation
        }
    }

    private fun updateModeSelectionCards(activeMode: IconMode) {
        val selectedBg = ContextCompat.getColor(this, R.color.og_option_selected_bg)
        val selectedStroke = ContextCompat.getColor(this, R.color.og_option_selected_stroke)
        val unselectedBg = ContextCompat.getColor(this, R.color.og_option_unselected_bg)
        val unselectedStroke = ContextCompat.getColor(this, R.color.og_option_unselected_stroke)
        val primaryColor = MaterialColors.getColor(
            this,
            com.google.android.material.R.attr.colorPrimary,
            ContextCompat.getColor(this, R.color.og_primary)
        )

        val options: List<Triple<IconMode, MaterialCardView, ImageView>> = listOf(
            Triple(IconMode.HYBRID, binding.optionModeHybrid, binding.ivCheckModeHybrid),
            Triple(IconMode.FULL_MONOCHROME, binding.optionModeFull, binding.ivCheckModeFull),
            Triple(IconMode.LIQUID_GLASS, binding.optionModeLiquidGlass, binding.ivCheckModeLiquidGlass)
        )

        for ((mode, card, checkView) in options) {
            val isSelected = (mode == activeMode)
            card.setCardBackgroundColor(if (isSelected) selectedBg else unselectedBg)
            card.strokeColor = if (isSelected) selectedStroke else unselectedStroke
            if (isSelected) {
                checkView.setImageResource(R.drawable.ic_check_circle)
                checkView.imageTintList = ColorStateList.valueOf(primaryColor)
            } else {
                checkView.setImageResource(R.drawable.bg_radio_unselected)
                checkView.imageTintList = null
            }
        }
    }

    private fun updateExclusionsCard() {
        binding.tvExclusionsSummary.text = formatExcludedCountRu(currentConfig.excludedPackages.size)
    }

    private fun formatExcludedCountRu(count: Int): String {
        if (count == 0) return getString(R.string.exclusions_count_zero)
        val mod100 = count % 100
        val mod10 = count % 10
        val resId = when {
            mod100 in 11..14 -> R.string.exclusions_count_many
            mod10 == 1 -> R.string.exclusions_count_one
            mod10 in 2..4 -> R.string.exclusions_count_few
            else -> R.string.exclusions_count_many
        }
        return getString(resId, count)
    }

    private fun resolveLightPinnedPalette(): PaletteColors {
        val lightCtx = PaletteResolver.createLightPinnedContext(this)
        return PaletteResolver.resolve(lightCtx, currentConfig)
    }

    private fun resolveLightPinnedGlass(): LiquidGlassColors {
        val lightCtx = PaletteResolver.createLightPinnedContext(this)
        return PaletteResolver.resolveLiquidGlass(lightCtx, currentConfig)
    }

    private fun formatHex(argb: Int): String =
        String.format(Locale.US, "#%06X", argb and 0x00FFFFFF)

    companion object {
        private const val TAG_COLOR_PICKER = "color_picker_dialog"
        private const val KEY_TUTORIAL_EXPANDED = "key_tutorial_expanded"
    }
}
