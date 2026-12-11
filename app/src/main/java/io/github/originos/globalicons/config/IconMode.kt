package io.github.originos.globalicons.config

enum class IconMode {
    HYBRID,
    FULL_MONOCHROME,
    LIQUID_GLASS;

    companion object {
        @JvmStatic
        fun fromString(value: String?): IconMode {
            if (value.isNullOrBlank()) return HYBRID
            return entries.firstOrNull { it.name.equals(value.trim(), ignoreCase = true) } ?: HYBRID
        }
    }
}
