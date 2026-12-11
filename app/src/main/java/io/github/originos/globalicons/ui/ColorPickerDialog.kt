package io.github.originos.globalicons.ui

import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.LinearLayout
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import io.github.originos.globalicons.R
import io.github.originos.globalicons.config.ModuleConfig
import io.github.originos.globalicons.databinding.DialogColorPickerBinding
import io.github.originos.globalicons.render.MonochromeMath
import java.util.Locale
import kotlin.math.roundToInt

class ColorPickerDialog : DialogFragment() {

    private var _binding: DialogColorPickerBinding? = null
    private val binding get() = _binding!!

    private var target: Int = TARGET_BACKGROUND
    private var backColor: Int = Color.WHITE
    private var foreColor: Int = 0xFF444444.toInt()
    private var useHsv: Boolean = false
    private var isLiquidGlass: Boolean = false
    private var isUpdatingUi: Boolean = false

    private var activeColor: Int
        get() = if (target == TARGET_BACKGROUND) backColor else foreColor
        set(value) {
            val opaque = ModuleConfig.ensureOpaqueAlpha(value)
            if (target == TARGET_BACKGROUND) {
                backColor = opaque
            } else {
                foreColor = opaque
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val source = savedInstanceState ?: arguments
        if (source != null) {
            target = source.getInt(ARG_TARGET, TARGET_BACKGROUND)
            backColor = ModuleConfig.ensureOpaqueAlpha(source.getInt(ARG_BACK_COLOR, Color.WHITE))
            foreColor = ModuleConfig.ensureOpaqueAlpha(
                source.getInt(ARG_FORE_COLOR, 0xFF444444.toInt())
            )
            useHsv = source.getBoolean(ARG_USE_HSV, false)
            isLiquidGlass = source.getBoolean(ARG_IS_LIQUID_GLASS, false)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(ARG_TARGET, target)
        outState.putInt(ARG_BACK_COLOR, backColor)
        outState.putInt(ARG_FORE_COLOR, foreColor)
        outState.putBoolean(ARG_USE_HSV, useHsv)
        outState.putBoolean(ARG_IS_LIQUID_GLASS, isLiquidGlass)
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        _binding = DialogColorPickerBinding.inflate(layoutInflater)
        setupControls()
        syncAllControls(updateHexField = true)

        return MaterialAlertDialogBuilder(requireContext())
            .setTitle(resolveTargetTitleRes())
            .setView(binding.root)
            .setNegativeButton(R.string.color_picker_cancel, null)
            .setPositiveButton(R.string.color_picker_apply) { _, _ ->
                parentFragmentManager.setFragmentResult(
                    REQUEST_KEY,
                    bundleOf(
                        RESULT_BACK_COLOR to backColor,
                        RESULT_FORE_COLOR to foreColor
                    )
                )
            }
            .create()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private fun setupControls() {
        binding.toggleSliderSpace.check(if (useHsv) R.id.btnSpaceHsv else R.id.btnSpaceRgb)
        binding.toggleSliderSpace.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isUpdatingUi) return@addOnButtonCheckedListener
            useHsv = (checkedId == R.id.btnSpaceHsv)
            syncSlidersFromActiveColor()
        }

        val sliderListener = Slider.OnChangeListener { _, _, fromUser ->
            if (!fromUser || isUpdatingUi) return@OnChangeListener
            activeColor = readColorFromSliders()
            syncPreviewAndHex(updateHexField = true)
            updateSliderValueLabels()
        }
        binding.sliderCh1.addOnChangeListener(sliderListener)
        binding.sliderCh2.addOnChangeListener(sliderListener)
        binding.sliderCh3.addOnChangeListener(sliderListener)

        binding.etHex.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (isUpdatingUi) return
                val raw = s?.toString()?.trim()?.removePrefix("#").orEmpty()
                if (raw.length == 6) {
                    val parsed = raw.toIntOrNull(16)
                    if (parsed != null) {
                        binding.tilHex.error = null
                        activeColor = ModuleConfig.ensureOpaqueAlpha(parsed)
                        syncSlidersFromActiveColor()
                        syncPreviewAndHex(updateHexField = false)
                    } else {
                        binding.tilHex.error = getString(R.string.color_picker_hex_invalid)
                    }
                } else if (raw.isNotEmpty()) {
                    binding.tilHex.error = getString(R.string.color_picker_hex_invalid)
                } else {
                    binding.tilHex.error = null
                }
            }
        })

        binding.btnDialogSwap.setOnClickListener {
            val prevBack = backColor
            backColor = foreColor
            foreColor = prevBack
            syncAllControls(updateHexField = true)
        }

        populateQuickPresets()
    }

    private fun populateQuickPresets() {
        val container = binding.layoutQuickPresets
        container.removeAllViews()
        val density = resources.displayMetrics.density
        val sizePx = (32 * density).roundToInt()
        val marginEndPx = (10 * density).roundToInt()

        for ((index, presetColor) in QUICK_PRESETS.withIndex()) {
            val swatch = View(requireContext()).apply {
                val lp = LinearLayout.LayoutParams(sizePx, sizePx)
                if (index < QUICK_PRESETS.lastIndex) {
                    lp.marginEnd = marginEndPx
                }
                layoutParams = lp
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(presetColor)
                    setStroke((1.5f * density).roundToInt(), 0x44000000)
                }
                contentDescription = formatHex(presetColor)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    activeColor = presetColor
                    syncAllControls(updateHexField = true)
                }
            }
            container.addView(swatch)
        }
    }

    private fun syncAllControls(updateHexField: Boolean) {
        syncSlidersFromActiveColor()
        syncPreviewAndHex(updateHexField)
    }

    private fun syncSlidersFromActiveColor() {
        isUpdatingUi = true
        try {
            val color = activeColor
            if (useHsv) {
                val hsv = FloatArray(3)
                Color.colorToHSV(color, hsv)
                binding.tvLabelCh1.setText(R.string.color_picker_channel_h)
                binding.tvLabelCh2.setText(R.string.color_picker_channel_s)
                binding.tvLabelCh3.setText(R.string.color_picker_channel_v)

                configureSlider(binding.sliderCh1, 360f, hsv[0].roundToInt().toFloat().coerceIn(0f, 360f))
                configureSlider(binding.sliderCh2, 100f, (hsv[1] * 100f).roundToInt().toFloat().coerceIn(0f, 100f))
                configureSlider(binding.sliderCh3, 100f, (hsv[2] * 100f).roundToInt().toFloat().coerceIn(0f, 100f))
            } else {
                binding.tvLabelCh1.setText(R.string.color_picker_channel_r)
                binding.tvLabelCh2.setText(R.string.color_picker_channel_g)
                binding.tvLabelCh3.setText(R.string.color_picker_channel_b)

                configureSlider(binding.sliderCh1, 255f, Color.red(color).toFloat())
                configureSlider(binding.sliderCh2, 255f, Color.green(color).toFloat())
                configureSlider(binding.sliderCh3, 255f, Color.blue(color).toFloat())
            }
            updateSliderValueLabels()
        } finally {
            isUpdatingUi = false
        }
    }

    private fun configureSlider(slider: Slider, maxVal: Float, targetVal: Float) {
        // Reset value to valueFrom first so lowering valueTo never violates Material Slider bounds.
        slider.value = 0f
        slider.valueFrom = 0f
        slider.valueTo = maxVal
        slider.value = targetVal.coerceIn(0f, maxVal)
    }

    private fun readColorFromSliders(): Int {
        return if (useHsv) {
            val hsv = floatArrayOf(
                binding.sliderCh1.value.coerceIn(0f, 360f),
                (binding.sliderCh2.value / 100f).coerceIn(0f, 1f),
                (binding.sliderCh3.value / 100f).coerceIn(0f, 1f)
            )
            ModuleConfig.ensureOpaqueAlpha(Color.HSVToColor(hsv))
        } else {
            val r = binding.sliderCh1.value.roundToInt().coerceIn(0, 255)
            val g = binding.sliderCh2.value.roundToInt().coerceIn(0, 255)
            val b = binding.sliderCh3.value.roundToInt().coerceIn(0, 255)
            Color.rgb(r, g, b)
        }
    }

    private fun updateSliderValueLabels() {
        binding.tvValueCh1.text = binding.sliderCh1.value.roundToInt().toString()
        binding.tvValueCh2.text = binding.sliderCh2.value.roundToInt().toString()
        binding.tvValueCh3.text = binding.sliderCh3.value.roundToInt().toString()
    }

    private fun syncPreviewAndHex(updateHexField: Boolean) {
        val density = resources.displayMetrics.density
        binding.frameColorPreview.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(backColor)
            setStroke((1.5f * density).roundToInt(), 0x33000000)
        }
        binding.ivPreviewGlyph.imageTintList = ColorStateList.valueOf(foreColor)
        binding.tvDialogTargetLabel.setText(resolveTargetTitleRes())
        val ratio = MonochromeMath.contrastRatio(backColor, foreColor)
        binding.tvDialogContrast.text = getString(R.string.palette_contrast_format, ratio)

        if (updateHexField) {
            isUpdatingUi = true
            try {
                binding.tilHex.error = null
                val formatted = formatHex(activeColor)
                binding.etHex.setText(formatted)
                binding.etHex.setSelection(formatted.length)
            } finally {
                isUpdatingUi = false
            }
        }
    }

    private fun resolveTargetTitleRes(): Int {
        return when {
            isLiquidGlass && target == TARGET_BACKGROUND -> R.string.color_picker_title_glass_tint
            isLiquidGlass -> R.string.color_picker_title_glass_glyph
            target == TARGET_BACKGROUND -> R.string.color_picker_title_bg
            else -> R.string.color_picker_title_fg
        }
    }

    private fun formatHex(argb: Int): String =
        String.format(Locale.US, "#%06X", argb and 0x00FFFFFF)

    companion object {
        const val REQUEST_KEY = "color_picker_result"
        const val RESULT_BACK_COLOR = "result_back_color"
        const val RESULT_FORE_COLOR = "result_fore_color"

        const val TARGET_BACKGROUND = 0
        const val TARGET_FOREGROUND = 1

        private const val ARG_TARGET = "arg_target"
        private const val ARG_BACK_COLOR = "arg_back_color"
        private const val ARG_FORE_COLOR = "arg_fore_color"
        private const val ARG_USE_HSV = "arg_use_hsv"
        private const val ARG_IS_LIQUID_GLASS = "arg_is_liquid_glass"

        private val QUICK_PRESETS = intArrayOf(
            0xFFFFFFFF.toInt(),
            0xFF444444.toInt(),
            0xFF111111.toInt(),
            0xFFDCE2F9.toInt(),
            0xFF1B6EF3.toInt(),
            0xFFE8F5E9.toInt(),
            0xFF1B5E20.toInt(),
            0xFFFFF3E0.toInt(),
            0xFFB71C1C.toInt(),
            0xFFEDE7F6.toInt()
        )

        fun newInstance(
            target: Int,
            backColor: Int,
            foreColor: Int,
            isLiquidGlass: Boolean = false
        ): ColorPickerDialog {
            return ColorPickerDialog().apply {
                arguments = bundleOf(
                    ARG_TARGET to target,
                    ARG_BACK_COLOR to backColor,
                    ARG_FORE_COLOR to foreColor,
                    ARG_IS_LIQUID_GLASS to isLiquidGlass
                )
            }
        }
    }
}
