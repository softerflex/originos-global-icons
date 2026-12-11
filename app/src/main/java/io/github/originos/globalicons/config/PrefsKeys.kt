package io.github.originos.globalicons.config

object PrefsKeys {
    const val MODULE_PACKAGE = "io.github.originos.globalicons"
    const val PREFS_NAME = "global_icons_config"

    const val KEY_ENABLED = "enabled"
    const val KEY_ICON_MODE = "icon_mode"
    const val KEY_PALETTE_PRESET = "palette_preset"
    const val KEY_LIQUID_GLASS_TINT = "liquid_glass_tint"
    const val KEY_CUSTOM_BACK_COLOR = "custom_back_color"
    const val KEY_CUSTOM_FORE_COLOR = "custom_fore_color"
    const val KEY_EXCLUDED_PACKAGES = "excluded_packages"
    const val KEY_HOME_WALLPAPER_BLUR_ENABLED = "home_wallpaper_blur_enabled"
    const val KEY_HOME_WALLPAPER_BLUR_INTENSITY = "home_wallpaper_blur_intensity"
    const val KEY_REFRESH_NONCE = "refresh_nonce"
    const val KEY_CONFIG_VERSION = "config_version"

    const val ACTION_CONFIG_CHANGED = "io.github.originos.globalicons.ACTION_CONFIG_CHANGED"
    const val ACTION_REFRESH_ICONS = "io.github.originos.globalicons.ACTION_REFRESH_ICONS"
    const val ACTION_WALLPAPER_BLUR_CHANGED = "io.github.originos.globalicons.ACTION_WALLPAPER_BLUR_CHANGED"

    const val EXTRA_BLUR_ENABLED = "extra_blur_enabled"
    const val EXTRA_BLUR_INTENSITY = "extra_blur_intensity"

    const val DEFAULT_WALLPAPER_BLUR_ENABLED: Boolean = false
    const val DEFAULT_WALLPAPER_BLUR_INTENSITY: Int = 35

    const val DEFAULT_BACK_COLOR: Int = 0xFFFFFFFF.toInt()
    const val DEFAULT_FORE_COLOR: Int = 0xFF444444.toInt()

    const val DEFAULT_GLASS_TINT_COLOR: Int = 0xFFFFFFFF.toInt()
    const val DEFAULT_GLASS_GLYPH_COLOR: Int = 0xFFFFFFFF.toInt()

    const val FALLBACK_MATERIAL_YOU_BACK_COLOR: Int = 0xFFDCE2F9.toInt()
    const val FALLBACK_MATERIAL_YOU_FORE_COLOR: Int = 0xFF1B6EF3.toInt()
}
