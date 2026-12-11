package io.github.originos.globalicons.render

import io.github.originos.globalicons.config.IconMode
import io.github.originos.globalicons.config.ModuleConfig

enum class RenderAction {
    PASS_THROUGH,
    RENDER_MONOCHROME,
    RENDER_DYNAMIC_MONOCHROME,
    RENDER_LIQUID_GLASS,
    RENDER_DYNAMIC_LIQUID_GLASS
}

object RenderDecision {
    const val FEATURE_CUT_RADIUS: Int = 0x1
    const val FEATURE_CUT_MARGINS: Int = 0x2
    const val FEATURE_DIM_ICON: Int = 0x4
    const val FEATURE_SKIP_DARK_PREPROCESS: Int = 0x10

    val DYNAMIC_MONOCHROME_PACKAGES: Set<String> = setOf(
        "com.bbk.calendar",
        "com.android.BBKClock"
    )

    @JvmStatic
    fun isDynamicCalendarOrClockPackage(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        return DYNAMIC_MONOCHROME_PACKAGES.contains(packageName)
    }

    @JvmStatic
    fun isSystemAppForHybrid(packageName: String?, hasSystemFlag: Boolean): Boolean {
        if (!hasSystemFlag || packageName.isNullOrBlank()) return false
        if (packageName == "com.android.vending" ||
            packageName == "com.android.chrome" ||
            packageName.startsWith("com.google.android.")
        ) {
            return false
        }
        return true
    }

    @JvmStatic
    @JvmOverloads
    fun decide(
        config: ModuleConfig,
        packageName: String?,
        isSystemApp: Boolean,
        hasSimpleIconThemeRes: Boolean,
        isDynamicClockOrCalendar: Boolean = isDynamicCalendarOrClockPackage(packageName)
    ): RenderAction {
        if (!config.enabled || packageName.isNullOrBlank()) {
            return RenderAction.PASS_THROUGH
        }
        if (config.isPackageExcluded(packageName)) {
            return RenderAction.PASS_THROUGH
        }

        val effectiveSystemApp = isSystemAppForHybrid(packageName, isSystemApp)

        return when (config.mode) {
            IconMode.HYBRID -> {
                if (effectiveSystemApp || hasSimpleIconThemeRes) {
                    RenderAction.PASS_THROUGH
                } else {
                    RenderAction.RENDER_MONOCHROME
                }
            }
            IconMode.FULL_MONOCHROME -> {
                if (isDynamicClockOrCalendar) {
                    RenderAction.RENDER_DYNAMIC_MONOCHROME
                } else {
                    RenderAction.RENDER_MONOCHROME
                }
            }
            IconMode.LIQUID_GLASS -> {
                if (isDynamicClockOrCalendar) {
                    RenderAction.RENDER_DYNAMIC_LIQUID_GLASS
                } else {
                    RenderAction.RENDER_LIQUID_GLASS
                }
            }
        }
    }

    @JvmStatic
    fun sanitizeDarkFeatures(features: Int): Int {
        return (features and FEATURE_DIM_ICON.inv()) or FEATURE_SKIP_DARK_PREPROCESS
    }
}
