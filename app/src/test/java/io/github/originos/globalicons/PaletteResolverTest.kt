package io.github.originos.globalicons

import android.content.Context
import android.content.res.Configuration
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import io.github.originos.globalicons.config.ModuleConfig
import io.github.originos.globalicons.config.PalettePreset
import io.github.originos.globalicons.config.PrefsKeys
import io.github.originos.globalicons.render.PaletteResolver
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PaletteResolverTest {

    @Test
    fun resolveSystemDefaultColorsValidatesZeroesIdenticalAndAlpha() {
        val valid = PaletteResolver.resolveSystemDefaultColors(
            rawBackColor = 0x00FAFAFA,
            rawForeColor = 0x22333333,
            rawMainColor = 0x00666666
        )
        assertEquals(0xFFFAFAFA.toInt(), valid.backColor)
        assertEquals(0xFF333333.toInt(), valid.foreColor)
        assertEquals(0xFF666666.toInt(), valid.mainColor)

        val zeroBack = PaletteResolver.resolveSystemDefaultColors(0, 0xFF111111.toInt())
        assertEquals(PrefsKeys.DEFAULT_BACK_COLOR, zeroBack.backColor)
        assertEquals(PrefsKeys.DEFAULT_FORE_COLOR, zeroBack.foreColor)

        val zeroFore = PaletteResolver.resolveSystemDefaultColors(0xFFEEEEEE.toInt(), 0)
        assertEquals(PrefsKeys.DEFAULT_BACK_COLOR, zeroFore.backColor)
        assertEquals(PrefsKeys.DEFAULT_FORE_COLOR, zeroFore.foreColor)

        val identical = PaletteResolver.resolveSystemDefaultColors(0xFF123456.toInt(), 0x00123456)
        assertEquals(PrefsKeys.DEFAULT_BACK_COLOR, identical.backColor)
        assertEquals(PrefsKeys.DEFAULT_FORE_COLOR, identical.foreColor)

        val zeroMainFallsBackToOpaqueFore = PaletteResolver.resolveSystemDefaultColors(
            rawBackColor = 0xFFFFFFFF.toInt(),
            rawForeColor = 0x00224466,
            rawMainColor = 0
        )
        assertEquals(0xFF224466.toInt(), zeroMainFallsBackToOpaqueFore.mainColor)
    }

    @Test
    fun createLightPinnedContextForcesUiModeNightNo() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val nightConfig = Configuration(baseContext.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
        }
        val nightContext = baseContext.createConfigurationContext(nightConfig)

        val pinned = PaletteResolver.createLightPinnedContext(nightContext)
        val pinnedNightMask = pinned.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        assertEquals(Configuration.UI_MODE_NIGHT_NO, pinnedNightMask)
    }

    @Test
    fun resolveReadsSystemSettingsAndRespectsCustomAndMaterialYouPresets() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val cr = context.contentResolver
        Settings.System.putInt(cr, "theme_custom_back_color", 0xFFF1F8E9.toInt())
        Settings.System.putInt(cr, "theme_custom_fore_color", 0xFF33691E.toInt())
        Settings.System.putInt(cr, "theme_custom_main_color", 0xFF558B2F.toInt())

        val sysConfig = ModuleConfig(palettePreset = PalettePreset.SYSTEM_DEFAULT)
        val sysPalette = PaletteResolver.resolve(context, sysConfig)
        assertEquals(0xFFF1F8E9.toInt(), sysPalette.backColor)
        assertEquals(0xFF33691E.toInt(), sysPalette.foreColor)
        assertEquals(0xFF558B2F.toInt(), sysPalette.mainColor)

        val customConfig = ModuleConfig(
            palettePreset = PalettePreset.CUSTOM,
            customBackColor = 0x00E8F5E9,
            customForeColor = 0x101B5E20
        )
        val customPalette = PaletteResolver.resolve(context, customConfig)
        assertEquals(0xFFE8F5E9.toInt(), customPalette.backColor)
        assertEquals(0xFF1B5E20.toInt(), customPalette.foreColor)
        assertEquals(0xFF1B5E20.toInt(), customPalette.mainColor)

        val matYouConfig = ModuleConfig(palettePreset = PalettePreset.MATERIAL_YOU)
        val matYouPalette = PaletteResolver.resolve(context, matYouConfig)
        // Always opaque alpha regardless of whether device/Robolectric theme resolves tokens or fallback
        assertEquals(0xFF, (matYouPalette.backColor ushr 24) and 0xFF)
        assertEquals(0xFF, (matYouPalette.foreColor ushr 24) and 0xFF)
    }
}
