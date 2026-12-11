package io.github.originos.globalicons.config

enum class PalettePreset {
    SYSTEM_DEFAULT,
    MATERIAL_YOU,
    CUSTOM;

    companion object {
        @JvmStatic
        fun fromString(value: String?): PalettePreset {
            if (value.isNullOrBlank()) return SYSTEM_DEFAULT
            return entries.firstOrNull { it.name.equals(value.trim(), ignoreCase = true) }
                ?: SYSTEM_DEFAULT
        }
    }
}
