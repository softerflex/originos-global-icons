package io.github.originos.globalicons.render

import android.content.Context
import android.content.res.Configuration
import android.provider.Settings
import io.github.originos.globalicons.config.LiquidGlassTint
import io.github.originos.globalicons.config.ModuleConfig
import io.github.originos.globalicons.config.PaletteColors
import io.github.originos.globalicons.config.PalettePreset
import io.github.originos.globalicons.config.PrefsKeys

object PaletteResolver {
    private const val SYS_PROP_BACK_COLOR = "theme_custom_back_color"
    private const val SYS_PROP_FORE_COLOR = "theme_custom_fore_color"
    private const val SYS_PROP_MAIN_COLOR = "theme_custom_main_color"

    @JvmStatic
    fun createLightPinnedContext(context: Context): Context {
        val currentConfig = context.resources?.configuration ?: return context
        val nightBits = currentConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK
        if (nightBits == Configuration.UI_MODE_NIGHT_NO) {
            return context
        }
        val lightConfig = Configuration(currentConfig).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_NO
        }
        return try {
            context.createConfigurationContext(lightConfig) ?: context
        } catch (_: Throwable) {
            context
        }
    }

    @JvmStatic
    @JvmOverloads
    fun resolveSystemDefaultColors(
        rawBackColor: Int,
        rawForeColor: Int,
        rawMainColor: Int = rawForeColor
    ): PaletteColors {
        if (rawBackColor == 0 || rawForeColor == 0) {
            return PaletteColors(
                backColor = PrefsKeys.DEFAULT_BACK_COLOR,
                foreColor = PrefsKeys.DEFAULT_FORE_COLOR,
                mainColor = PrefsKeys.DEFAULT_FORE_COLOR
            )
        }
        val opaqueBack = ModuleConfig.ensureOpaqueAlpha(rawBackColor)
        val opaqueFore = ModuleConfig.ensureOpaqueAlpha(rawForeColor)
        if (opaqueBack == opaqueFore || (opaqueBack == -1 && opaqueFore == -1)) {
            return PaletteColors(
                backColor = PrefsKeys.DEFAULT_BACK_COLOR,
                foreColor = PrefsKeys.DEFAULT_FORE_COLOR,
                mainColor = PrefsKeys.DEFAULT_FORE_COLOR
            )
        }
        val opaqueMain = if (rawMainColor != 0) {
            ModuleConfig.ensureOpaqueAlpha(rawMainColor)
        } else {
            opaqueFore
        }
        return PaletteColors(
            backColor = opaqueBack,
            foreColor = opaqueFore,
            mainColor = opaqueMain
        )
    }

    @JvmStatic
    @JvmOverloads
    fun resolve(
        context: Context,
        config: ModuleConfig,
        fallbackSystemBack: Int = 0,
        fallbackSystemFore: Int = 0,
        fallbackSystemMain: Int = 0
    ): PaletteColors {
        val lightContext = createLightPinnedContext(context)
        return when (config.palettePreset) {
            PalettePreset.SYSTEM_DEFAULT -> resolveSystemDefault(
                lightContext,
                fallbackSystemBack,
                fallbackSystemFore,
                fallbackSystemMain
            )
            PalettePreset.MATERIAL_YOU -> resolveMaterialYou(lightContext)
            PalettePreset.CUSTOM -> PaletteColors(
                backColor = ModuleConfig.ensureOpaqueAlpha(config.customBackColor),
                foreColor = ModuleConfig.ensureOpaqueAlpha(config.customForeColor),
                mainColor = ModuleConfig.ensureOpaqueAlpha(config.customForeColor)
            )
        }
    }

    @JvmStatic
    @JvmOverloads
    fun resolveSystemDefault(
        context: Context,
        fallbackBack: Int = 0,
        fallbackFore: Int = 0,
        fallbackMain: Int = 0
    ): PaletteColors {
        val cr = context.contentResolver
        var rawBack = 0
        var rawFore = 0
        var rawMain = 0
        if (cr != null) {
            try {
                rawBack = Settings.System.getInt(cr, SYS_PROP_BACK_COLOR, 0)
                rawFore = Settings.System.getInt(cr, SYS_PROP_FORE_COLOR, 0)
                rawMain = Settings.System.getInt(cr, SYS_PROP_MAIN_COLOR, 0)
            } catch (_: Throwable) {
            }
        }
        if (rawBack == 0 || rawFore == 0) {
            rawBack = fallbackBack
            rawFore = fallbackFore
            if (rawMain == 0) rawMain = fallbackMain
        }
        return resolveSystemDefaultColors(rawBack, rawFore, rawMain)
    }

    @JvmStatic
    fun resolveMaterialYou(context: Context): PaletteColors {
        val lightContext = createLightPinnedContext(context)
        return try {
            val res = lightContext.resources
            val back = res.getColor(android.R.color.system_accent2_100, null)
            val fore = res.getColor(android.R.color.system_accent1_600, null)
            val opaqueBack = ModuleConfig.ensureOpaqueAlpha(back)
            val opaqueFore = ModuleConfig.ensureOpaqueAlpha(fore)
            if (opaqueBack == opaqueFore) {
                PaletteColors(
                    backColor = PrefsKeys.FALLBACK_MATERIAL_YOU_BACK_COLOR,
                    foreColor = PrefsKeys.FALLBACK_MATERIAL_YOU_FORE_COLOR
                )
            } else {
                PaletteColors(
                    backColor = opaqueBack,
                    foreColor = opaqueFore,
                    mainColor = opaqueFore
                )
            }
        } catch (_: Throwable) {
            PaletteColors(
                backColor = PrefsKeys.FALLBACK_MATERIAL_YOU_BACK_COLOR,
                foreColor = PrefsKeys.FALLBACK_MATERIAL_YOU_FORE_COLOR
            )
        }
    }

    @JvmStatic
    @JvmOverloads
    fun resolveLiquidGlass(
        context: Context,
        config: ModuleConfig,
        fallbackSystemBack: Int = 0,
        fallbackSystemFore: Int = 0,
        fallbackSystemMain: Int = 0
    ): LiquidGlassColors {
        val lightContext = createLightPinnedContext(context)
        val resolvedPalette = when (config.liquidGlassTint) {
            LiquidGlassTint.CLEAR_WHITE -> PaletteColors(
                backColor = PrefsKeys.DEFAULT_GLASS_TINT_COLOR,
                foreColor = PrefsKeys.DEFAULT_GLASS_GLYPH_COLOR,
                mainColor = PrefsKeys.DEFAULT_GLASS_GLYPH_COLOR
            )
            LiquidGlassTint.SYSTEM_DEFAULT -> resolveSystemDefault(
                lightContext,
                fallbackSystemBack,
                fallbackSystemFore,
                fallbackSystemMain
            )
            LiquidGlassTint.MATERIAL_YOU -> resolveMaterialYou(lightContext)
            LiquidGlassTint.CUSTOM -> PaletteColors(
                backColor = ModuleConfig.ensureOpaqueAlpha(config.customBackColor),
                foreColor = ModuleConfig.ensureOpaqueAlpha(config.customForeColor),
                mainColor = ModuleConfig.ensureOpaqueAlpha(config.customBackColor)
            )
        }
        return LiquidGlassMath.resolveColors(
            tintMode = config.liquidGlassTint,
            resolvedPalette = resolvedPalette,
            customBackColor = config.customBackColor,
            customForeColor = config.customForeColor
        )
    }
}
