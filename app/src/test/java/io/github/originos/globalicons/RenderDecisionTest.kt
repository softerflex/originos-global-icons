package io.github.originos.globalicons

import io.github.originos.globalicons.config.IconMode
import io.github.originos.globalicons.config.ModuleConfig
import io.github.originos.globalicons.render.RenderAction
import io.github.originos.globalicons.render.RenderDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RenderDecisionTest {

    private val hybridConfig = ModuleConfig(
        enabled = true,
        mode = IconMode.HYBRID,
        excludedPackages = setOf("com.example.excluded")
    )

    private val fullMonoConfig = ModuleConfig(
        enabled = true,
        mode = IconMode.FULL_MONOCHROME,
        excludedPackages = setOf("com.example.excluded")
    )

    @Test
    fun disabledModuleAlwaysPassesThrough() {
        val disabledHybrid = hybridConfig.copy(enabled = false)
        val disabledFull = fullMonoConfig.copy(enabled = false)

        assertEquals(
            RenderAction.PASS_THROUGH,
            RenderDecision.decide(disabledHybrid, "com.discord", isSystemApp = false, hasSimpleIconThemeRes = false)
        )
        assertEquals(
            RenderAction.PASS_THROUGH,
            RenderDecision.decide(disabledFull, "com.discord", isSystemApp = false, hasSimpleIconThemeRes = false)
        )
        assertEquals(
            RenderAction.PASS_THROUGH,
            RenderDecision.decide(disabledFull, "com.bbk.calendar", isSystemApp = true, hasSimpleIconThemeRes = true)
        )
    }

    @Test
    fun nullOrBlankPackagePassesThrough() {
        assertEquals(
            RenderAction.PASS_THROUGH,
            RenderDecision.decide(fullMonoConfig, null, isSystemApp = false, hasSimpleIconThemeRes = false)
        )
        assertEquals(
            RenderAction.PASS_THROUGH,
            RenderDecision.decide(fullMonoConfig, "", isSystemApp = false, hasSimpleIconThemeRes = false)
        )
        assertEquals(
            RenderAction.PASS_THROUGH,
            RenderDecision.decide(fullMonoConfig, "   ", isSystemApp = false, hasSimpleIconThemeRes = false)
        )
    }

    @Test
    fun excludedPackagePassesThroughInBothModes() {
        assertEquals(
            RenderAction.PASS_THROUGH,
            RenderDecision.decide(hybridConfig, "com.example.excluded", isSystemApp = false, hasSimpleIconThemeRes = false)
        )
        assertEquals(
            RenderAction.PASS_THROUGH,
            RenderDecision.decide(fullMonoConfig, "com.example.excluded", isSystemApp = false, hasSimpleIconThemeRes = false)
        )
        assertEquals(
            RenderAction.PASS_THROUGH,
            RenderDecision.decide(fullMonoConfig, "com.example.excluded", isSystemApp = true, hasSimpleIconThemeRes = true)
        )
    }

    @Test
    fun excludedDynamicClockStillPassesThroughInFullMonochrome() {
        val config = fullMonoConfig.copy(excludedPackages = setOf("com.android.BBKClock"))
        assertEquals(
            RenderAction.PASS_THROUGH,
            RenderDecision.decide(config, "com.android.BBKClock", isSystemApp = true, hasSimpleIconThemeRes = true)
        )
    }

    @Test
    fun hybridModePreservesSystemAndSupportedChineseApps() {
        assertEquals(
            RenderAction.PASS_THROUGH,
            RenderDecision.decide(hybridConfig, "com.android.settings", isSystemApp = true, hasSimpleIconThemeRes = false)
        )
        assertEquals(
            RenderAction.PASS_THROUGH,
            RenderDecision.decide(hybridConfig, "com.bbk.calendar", isSystemApp = true, hasSimpleIconThemeRes = true)
        )
        assertEquals(
            RenderAction.PASS_THROUGH,
            RenderDecision.decide(hybridConfig, "com.tencent.mm", isSystemApp = false, hasSimpleIconThemeRes = true)
        )
    }

    @Test
    fun hybridModeRecolorsUnsupportedThirdPartyApps() {
        assertEquals(
            RenderAction.RENDER_MONOCHROME,
            RenderDecision.decide(hybridConfig, "com.discord", isSystemApp = false, hasSimpleIconThemeRes = false)
        )
        assertEquals(
            RenderAction.RENDER_MONOCHROME,
            RenderDecision.decide(hybridConfig, "com.EvolveGames.MinesweeperGo", isSystemApp = false, hasSimpleIconThemeRes = false)
        )
    }

    @Test
    fun fullMonochromeModeRecolorsSystemSupportedAndThirdPartyApps() {
        assertEquals(
            RenderAction.RENDER_MONOCHROME,
            RenderDecision.decide(fullMonoConfig, "com.android.settings", isSystemApp = true, hasSimpleIconThemeRes = false)
        )
        assertEquals(
            RenderAction.RENDER_MONOCHROME,
            RenderDecision.decide(fullMonoConfig, "com.tencent.mm", isSystemApp = false, hasSimpleIconThemeRes = true)
        )
        assertEquals(
            RenderAction.RENDER_MONOCHROME,
            RenderDecision.decide(fullMonoConfig, "com.discord", isSystemApp = false, hasSimpleIconThemeRes = false)
        )
    }

    @Test
    fun fullMonochromeUsesDynamicMonochromeForCalendarAndClock() {
        assertTrue(RenderDecision.isDynamicCalendarOrClockPackage("com.bbk.calendar"))
        assertTrue(RenderDecision.isDynamicCalendarOrClockPackage("com.android.BBKClock"))
        assertFalse(RenderDecision.isDynamicCalendarOrClockPackage("com.discord"))
        assertFalse(RenderDecision.isDynamicCalendarOrClockPackage(null))
        assertFalse(RenderDecision.isDynamicCalendarOrClockPackage(""))

        assertEquals(
            RenderAction.RENDER_DYNAMIC_MONOCHROME,
            RenderDecision.decide(fullMonoConfig, "com.bbk.calendar", isSystemApp = true, hasSimpleIconThemeRes = true)
        )
        assertEquals(
            RenderAction.RENDER_DYNAMIC_MONOCHROME,
            RenderDecision.decide(fullMonoConfig, "com.android.BBKClock", isSystemApp = true, hasSimpleIconThemeRes = true)
        )
    }

    @Test
    fun hybridDoesNotUseDynamicMonochromeForCalendarOrClock() {
        assertEquals(
            RenderAction.PASS_THROUGH,
            RenderDecision.decide(hybridConfig, "com.bbk.calendar", isSystemApp = true, hasSimpleIconThemeRes = true)
        )
        assertEquals(
            RenderAction.PASS_THROUGH,
            RenderDecision.decide(hybridConfig, "com.android.BBKClock", isSystemApp = true, hasSimpleIconThemeRes = true)
        )
    }

    @Test
    fun hybridModeIsSystemAppForHybridExcludesGooglePlayAndGoogleApps() {
        assertFalse(RenderDecision.isSystemAppForHybrid("com.android.vending", hasSystemFlag = true))
        assertFalse(RenderDecision.isSystemAppForHybrid("com.android.chrome", hasSystemFlag = true))
        assertFalse(RenderDecision.isSystemAppForHybrid("com.google.android.projection.gearhead", hasSystemFlag = true))
        assertFalse(RenderDecision.isSystemAppForHybrid("com.google.android.youtube", hasSystemFlag = true))

        assertTrue(RenderDecision.isSystemAppForHybrid("com.android.settings", hasSystemFlag = true))
        assertTrue(RenderDecision.isSystemAppForHybrid("com.bbk.launcher2", hasSystemFlag = true))
        assertTrue(RenderDecision.isSystemAppForHybrid("com.vivo.gallery", hasSystemFlag = true))

        assertFalse(RenderDecision.isSystemAppForHybrid("com.android.settings", hasSystemFlag = false))
        assertFalse(RenderDecision.isSystemAppForHybrid(null, hasSystemFlag = true))
        assertFalse(RenderDecision.isSystemAppForHybrid("   ", hasSystemFlag = true))
    }

    @Test
    fun hybridModeRecolorsPlayStoreWhenNotInSimpleIconThemeRes() {
        assertEquals(
            RenderAction.RENDER_MONOCHROME,
            RenderDecision.decide(hybridConfig, "com.android.vending", isSystemApp = true, hasSimpleIconThemeRes = false)
        )
        assertEquals(
            RenderAction.PASS_THROUGH,
            RenderDecision.decide(hybridConfig, "com.android.vending", isSystemApp = true, hasSimpleIconThemeRes = true)
        )
        assertEquals(
            RenderAction.PASS_THROUGH,
            RenderDecision.decide(hybridConfig, "com.android.settings", isSystemApp = true, hasSimpleIconThemeRes = false)
        )
        assertEquals(
            RenderAction.PASS_THROUGH,
            RenderDecision.decide(hybridConfig, "com.bbk.launcher2", isSystemApp = true, hasSimpleIconThemeRes = false)
        )
    }

    @Test
    fun iconModeFromStringParsesSafely() {
        assertEquals(IconMode.HYBRID, IconMode.fromString(null))
        assertEquals(IconMode.HYBRID, IconMode.fromString(""))
        assertEquals(IconMode.HYBRID, IconMode.fromString("unknown"))
        assertEquals(IconMode.HYBRID, IconMode.fromString("hybrid"))
        assertEquals(IconMode.FULL_MONOCHROME, IconMode.fromString("FULL_MONOCHROME"))
        assertEquals(IconMode.FULL_MONOCHROME, IconMode.fromString("  full_monochrome "))
    }
}
