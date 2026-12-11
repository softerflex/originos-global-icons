package io.github.originos.globalicons.config

enum class LiquidGlassTint {
    CLEAR_WHITE,
    SYSTEM_DEFAULT,
    MATERIAL_YOU,
    CUSTOM;

    companion object {
        @JvmStatic
        fun fromString(value: String?): LiquidGlassTint {
            if (value.isNullOrBlank()) return CLEAR_WHITE
            return entries.firstOrNull { it.name.equals(value.trim(), ignoreCase = true) }
                ?: CLEAR_WHITE
        }
    }
}
