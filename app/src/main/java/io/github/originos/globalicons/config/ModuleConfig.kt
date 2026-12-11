package io.github.originos.globalicons.config

import android.content.SharedPreferences

data class ModuleConfig(
    val enabled: Boolean = true,
    val mode: IconMode = IconMode.HYBRID,
    val palettePreset: PalettePreset = PalettePreset.SYSTEM_DEFAULT,
    val liquidGlassTint: LiquidGlassTint = LiquidGlassTint.CLEAR_WHITE,
    val customBackColor: Int = PrefsKeys.DEFAULT_BACK_COLOR,
    val customForeColor: Int = PrefsKeys.DEFAULT_FORE_COLOR,
    val excludedPackages: Set<String> = emptySet(),
    val homeWallpaperBlurEnabled: Boolean = PrefsKeys.DEFAULT_WALLPAPER_BLUR_ENABLED,
    val homeWallpaperBlurIntensity: Int = PrefsKeys.DEFAULT_WALLPAPER_BLUR_INTENSITY,
    val refreshNonce: Long = 0L,
    val configVersion: Long = 1L
) {
    fun normalized(): ModuleConfig = copy(
        customBackColor = ensureOpaqueAlpha(customBackColor),
        customForeColor = ensureOpaqueAlpha(customForeColor),
        excludedPackages = excludedPackages
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet(),
        homeWallpaperBlurIntensity = homeWallpaperBlurIntensity.coerceIn(0, 100),
        refreshNonce = if (refreshNonce < 0L) 0L else refreshNonce,
        configVersion = if (configVersion < 1L) 1L else configVersion
    )

    fun isPackageExcluded(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        return excludedPackages.contains(packageName)
    }

    companion object {
        const val OPAQUE_ALPHA_MASK: Int = 0xFF000000.toInt()

        @JvmField
        val DEFAULT = ModuleConfig()

        @JvmStatic
        fun ensureOpaqueAlpha(argb: Int): Int = argb or OPAQUE_ALPHA_MASK

        @JvmStatic
        fun normalizeColor(argb: Int): Int = ensureOpaqueAlpha(argb)

        @JvmStatic
        fun fromPreferences(prefs: SharedPreferences): ModuleConfig {
            val enabled = prefs.getBoolean(PrefsKeys.KEY_ENABLED, DEFAULT.enabled)
            val mode = IconMode.fromString(prefs.getString(PrefsKeys.KEY_ICON_MODE, DEFAULT.mode.name))
            val preset = PalettePreset.fromString(
                prefs.getString(PrefsKeys.KEY_PALETTE_PRESET, DEFAULT.palettePreset.name)
            )
            val glassTint = LiquidGlassTint.fromString(
                prefs.getString(PrefsKeys.KEY_LIQUID_GLASS_TINT, DEFAULT.liquidGlassTint.name)
            )
            val backColor = ensureOpaqueAlpha(
                prefs.getInt(PrefsKeys.KEY_CUSTOM_BACK_COLOR, DEFAULT.customBackColor)
            )
            val foreColor = ensureOpaqueAlpha(
                prefs.getInt(PrefsKeys.KEY_CUSTOM_FORE_COLOR, DEFAULT.customForeColor)
            )
            val excludedRaw = prefs.getStringSet(PrefsKeys.KEY_EXCLUDED_PACKAGES, emptySet())
                ?: emptySet()
            val excluded = excludedRaw
                .asSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toSet()
            val blurEnabled = prefs.getBoolean(
                PrefsKeys.KEY_HOME_WALLPAPER_BLUR_ENABLED,
                DEFAULT.homeWallpaperBlurEnabled
            )
            val blurIntensity = prefs.getInt(
                PrefsKeys.KEY_HOME_WALLPAPER_BLUR_INTENSITY,
                DEFAULT.homeWallpaperBlurIntensity
            ).coerceIn(0, 100)
            val refreshNonce = prefs.getLong(PrefsKeys.KEY_REFRESH_NONCE, DEFAULT.refreshNonce)
            val version = prefs.getLong(PrefsKeys.KEY_CONFIG_VERSION, DEFAULT.configVersion)
            return ModuleConfig(
                enabled = enabled,
                mode = mode,
                palettePreset = preset,
                liquidGlassTint = glassTint,
                customBackColor = backColor,
                customForeColor = foreColor,
                excludedPackages = excluded,
                homeWallpaperBlurEnabled = blurEnabled,
                homeWallpaperBlurIntensity = blurIntensity,
                refreshNonce = if (refreshNonce < 0L) 0L else refreshNonce,
                configVersion = if (version < 1L) 1L else version
            )
        }
    }
}
