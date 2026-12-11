package io.github.originos.globalicons

import io.github.originos.globalicons.config.IconMode
import io.github.originos.globalicons.config.LiquidGlassTint
import io.github.originos.globalicons.config.ModuleConfig
import io.github.originos.globalicons.config.PaletteColors
import io.github.originos.globalicons.render.GlassSecondaryMode
import io.github.originos.globalicons.render.LiquidGlassMath
import io.github.originos.globalicons.render.RenderAction
import io.github.originos.globalicons.render.RenderDecision
import io.github.originos.globalicons.render.ScLayerRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiquidGlassMathTest {

    private val bluePalette = PaletteColors(
        backColor = 0xFFE3F2FD.toInt(),
        foreColor = 0xFF1565C0.toInt(),
        mainColor = 0xFF1E88E5.toInt()
    )

    @Test
    fun clearWhiteIsDefaultAndProducesFrostedWhiteGlassWithWhiteGlyph() {
        assertEquals(LiquidGlassTint.CLEAR_WHITE, ModuleConfig.DEFAULT.liquidGlassTint)

        val colors = LiquidGlassMath.resolveColors(
            tintMode = LiquidGlassTint.CLEAR_WHITE,
            resolvedPalette = bluePalette,
            customBackColor = 0xFF123456.toInt(),
            customForeColor = 0xFF654321.toInt()
        )

        assertTrue(colors.isClearWhite)
        assertEquals(LiquidGlassTint.CLEAR_WHITE, colors.tintMode)
        assertEquals(LiquidGlassMath.CLEAR_FROST_RGB, colors.glassTintRgb)
        assertEquals(LiquidGlassMath.CLEAR_GLYPH_ARGB, colors.glyphColor)
        assertEquals(LiquidGlassMath.CLEAR_SECONDARY_GLYPH_ARGB, colors.secondaryGlyphColor)
        assertEquals(0xFFFFFFFF.toInt(), colors.strokeLightColor)
        assertEquals(7, colors.frostLayerFusion)
        assertEquals(0.10f, colors.glassTintOpacity, 0.001f)
        assertEquals(0.10f, colors.frostLayerOpacity, 0.001f)
        assertEquals(0.45f, colors.strokeLightAlpha, 0.001f)
    }

    @Test
    fun materialYouAndSystemDefaultTintGlassAndKeepLuminousGlyph() {
        val matYou = LiquidGlassMath.resolveColors(
            tintMode = LiquidGlassTint.MATERIAL_YOU,
            resolvedPalette = bluePalette,
            customBackColor = 0xFFFFFFFF.toInt(),
            customForeColor = 0xFFFFFFFF.toInt()
        )

        assertFalse(matYou.isClearWhite)
        assertEquals(LiquidGlassTint.MATERIAL_YOU, matYou.tintMode)
        // Highest-saturation color in bluePalette is foreColor (0x1565C0) or mainColor (0x1E88E5)
        assertTrue(matYou.glassTintRgb == 0x1565C0 || matYou.glassTintRgb == 0x1E88E5)
        assertTrue(matYou.glassTintOpacity in 0.12f..0.40f)
        // Glyph should be brightened toward white for clear legibility over glass
        val r = (matYou.glyphColor ushr 16) and 0xFF
        val g = (matYou.glyphColor ushr 8) and 0xFF
        val b = matYou.glyphColor and 0xFF
        assertTrue("Glyph should be luminous on tinted glass, got ($r,$g,$b)", r >= 180 && g >= 200 && b >= 230)

        val sysDefault = LiquidGlassMath.resolveColors(
            tintMode = LiquidGlassTint.SYSTEM_DEFAULT,
            resolvedPalette = bluePalette,
            customBackColor = 0xFFFFFFFF.toInt(),
            customForeColor = 0xFFFFFFFF.toInt()
        )
        assertFalse(sysDefault.isClearWhite)
        assertEquals(LiquidGlassTint.SYSTEM_DEFAULT, sysDefault.tintMode)
    }

    @Test
    fun customModeSupportsClearGlassWithCustomGlyphAndTintedGlass() {
        // Clear white glass + colored glyph
        val clearWithPurpleGlyph = LiquidGlassMath.resolveColors(
            tintMode = LiquidGlassTint.CUSTOM,
            resolvedPalette = bluePalette,
            customBackColor = 0xFFFFFFFF.toInt(),
            customForeColor = 0xFF8E24AA.toInt()
        )
        assertTrue(clearWithPurpleGlyph.isClearWhite)
        assertEquals(0x8E24AA, clearWithPurpleGlyph.glyphColor and 0x00FFFFFF)
        assertEquals(0xF5, (clearWithPurpleGlyph.glyphColor ushr 24) and 0xFF)

        // Colored glass + white glyph
        val emeraldGlassWhiteGlyph = LiquidGlassMath.resolveColors(
            tintMode = LiquidGlassTint.CUSTOM,
            resolvedPalette = bluePalette,
            customBackColor = 0xFF00897B.toInt(),
            customForeColor = 0xFFFFFFFF.toInt()
        )
        assertFalse(emeraldGlassWhiteGlyph.isClearWhite)
        assertEquals(0x00897B, emeraldGlassWhiteGlyph.glassTintRgb)
        assertEquals(0xFFFFFF, emeraldGlassWhiteGlyph.glyphColor and 0x00FFFFFF)

        // Both near-white stays clear white
        val bothWhite = LiquidGlassMath.resolveColors(
            tintMode = LiquidGlassTint.CUSTOM,
            resolvedPalette = bluePalette,
            customBackColor = 0xFFFAFAFA.toInt(),
            customForeColor = 0xFFFFFFFF.toInt()
        )
        assertTrue(bothWhite.isClearWhite)
    }

    @Test
    fun opticalParamsScaleSmoothlyBetween1x1And2x2() {
        val small1x1 = LiquidGlassMath.computeOpticalParams(176f, 176f)
        val large2x2 = LiquidGlassMath.computeOpticalParams(440f, 440f)

        assertTrue(small1x1.refractionIntensity in 105f..LiquidGlassMath.BASE_REFRACTION_INTENSITY)
        assertTrue(small1x1.refractionRange in 40f..LiquidGlassMath.BASE_REFRACTION_RANGE)
        assertEquals(4, small1x1.strokeWidth)
        assertEquals(LiquidGlassMath.BASE_REFRACTION_INTENSITY, large2x2.refractionIntensity, 0.01f)
        assertEquals(LiquidGlassMath.BASE_REFRACTION_RANGE, large2x2.refractionRange, 0.01f)
        assertEquals(4, large2x2.strokeWidth)
        assertTrue(large2x2.refractionIntensity >= small1x1.refractionIntensity)
        assertTrue(large2x2.refractionRange >= small1x1.refractionRange)
    }

    @Test
    fun opticalParamsMatchFolderTilesTo1x1AndScaleDownTinyIcons() {
        val miniPreview = LiquidGlassMath.computeOpticalParams(44f, 44f)
        val folderClick = LiquidGlassMath.computeOpticalParams(117f, 117f)
        val regular1x1 = LiquidGlassMath.computeOpticalParams(186f, 186f)

        assertEquals(2, miniPreview.strokeWidth)
        assertEquals(4, folderClick.strokeWidth)
        assertEquals(4, regular1x1.strokeWidth)

        // Closed-folder 117px tiles stay matched to 1x1 186px icons (zero reflection snap on folder close!)
        assertEquals(regular1x1.blurRadius, folderClick.blurRadius, 0.01f)
        assertEquals(regular1x1.refractionIntensity, folderClick.refractionIntensity, 0.01f)
        assertEquals(regular1x1.refractionRange, folderClick.refractionRange, 0.01f)
        assertEquals(regular1x1.strokeWidth, folderClick.strokeWidth)

        assertTrue(miniPreview.refractionRange < folderClick.refractionRange)
        assertTrue(miniPreview.refractionIntensity < folderClick.refractionIntensity)
    }

    @Test
    fun stretchedGlyphLayoutCentersAndScalesForAllSpans() {
        // 2x1 horizontal pill (e.g. Google Calendar on Page 3)
        val layout2x1 = LiquidGlassMath.computeStretchedGlyphLayout(
            contentLeft = 10f, contentTop = 8f,
            contentWidth = 420f, contentHeight = 180f,
            spanX = 2, spanY = 1
        )
        assertEquals(119, layout2x1.glyphSizePx) // round(180 * 0.66)
        assertEquals(10f + (420f - 119f) / 2f, layout2x1.offsetXPx, 0.01f)
        assertEquals(8f + (180f - 119f) / 2f, layout2x1.offsetYPx, 0.01f)

        // 1x2 vertical pill (e.g. Gemini on Page 3)
        val layout1x2 = LiquidGlassMath.computeStretchedGlyphLayout(
            contentLeft = 6f, contentTop = 12f,
            contentWidth = 180f, contentHeight = 420f,
            spanX = 1, spanY = 2
        )
        assertEquals(119, layout1x2.glyphSizePx)
        assertEquals(6f + (180f - 119f) / 2f, layout1x2.offsetXPx, 0.01f)
        assertEquals(12f + (420f - 119f) / 2f, layout1x2.offsetYPx, 0.01f)

        // 2x2 large square (e.g. Claude on Page 3)
        val layout2x2 = LiquidGlassMath.computeStretchedGlyphLayout(
            contentLeft = 0f, contentTop = 0f,
            contentWidth = 420f, contentHeight = 420f,
            spanX = 2, spanY = 2
        )
        assertEquals(227, layout2x2.glyphSizePx) // round(420 * 0.54)
        assertEquals((420f - 227f) / 2f, layout2x2.offsetXPx, 0.01f)
        assertEquals((420f - 227f) / 2f, layout2x2.offsetYPx, 0.01f)

        // 1x1 standard icon
        val layout1x1 = LiquidGlassMath.computeStretchedGlyphLayout(
            contentLeft = 0f, contentTop = 0f,
            contentWidth = 180f, contentHeight = 180f,
            spanX = 1, spanY = 1
        )
        assertEquals(133, layout1x1.glyphSizePx) // round(180 * 0.74)
    }

    @Test
    fun glassSecondaryModeMapsAllSimpleLayerRoles() {
        assertEquals(GlassSecondaryMode.PUNCH_OUT, LiquidGlassMath.resolveGlassSecondaryMode(ScLayerRole.CUTOUT))
        assertEquals(GlassSecondaryMode.TONAL_RECESS, LiquidGlassMath.resolveGlassSecondaryMode(ScLayerRole.TONAL_INSET))
        assertEquals(GlassSecondaryMode.TONAL_TRANSLUCENT, LiquidGlassMath.resolveGlassSecondaryMode(ScLayerRole.TONAL))
        assertEquals(GlassSecondaryMode.PRIMARY_GLYPH, LiquidGlassMath.resolveGlassSecondaryMode(ScLayerRole.SOLID))
    }

    @Test
    fun renderDecisionRoutesLiquidGlassCorrectly() {
        val glassConfig = ModuleConfig(
            enabled = true,
            mode = IconMode.LIQUID_GLASS,
            excludedPackages = setOf("com.example.excluded")
        )

        assertEquals(
            RenderAction.RENDER_LIQUID_GLASS,
            RenderDecision.decide(glassConfig, "com.anthropic.claude", isSystemApp = false, hasSimpleIconThemeRes = false)
        )
        assertEquals(
            RenderAction.RENDER_LIQUID_GLASS,
            RenderDecision.decide(glassConfig, "com.android.settings", isSystemApp = true, hasSimpleIconThemeRes = true)
        )
        assertEquals(
            RenderAction.RENDER_DYNAMIC_LIQUID_GLASS,
            RenderDecision.decide(glassConfig, "com.android.BBKClock", isSystemApp = true, hasSimpleIconThemeRes = true)
        )
        assertEquals(
            RenderAction.RENDER_DYNAMIC_LIQUID_GLASS,
            RenderDecision.decide(glassConfig, "com.bbk.calendar", isSystemApp = true, hasSimpleIconThemeRes = true)
        )
        assertEquals(
            RenderAction.PASS_THROUGH,
            RenderDecision.decide(glassConfig, "com.example.excluded", isSystemApp = false, hasSimpleIconThemeRes = false)
        )
        assertEquals(
            RenderAction.PASS_THROUGH,
            RenderDecision.decide(glassConfig.copy(enabled = false), "com.anthropic.claude", isSystemApp = false, hasSimpleIconThemeRes = false)
        )
    }

    @Test
    fun enumParsingHandlesLiquidGlassAndTintSafely() {
        assertEquals(IconMode.LIQUID_GLASS, IconMode.fromString("LIQUID_GLASS"))
        assertEquals(IconMode.LIQUID_GLASS, IconMode.fromString("  liquid_glass "))
        assertEquals(LiquidGlassTint.CLEAR_WHITE, LiquidGlassTint.fromString(null))
        assertEquals(LiquidGlassTint.CLEAR_WHITE, LiquidGlassTint.fromString("unknown"))
        assertEquals(LiquidGlassTint.SYSTEM_DEFAULT, LiquidGlassTint.fromString("system_default"))
        assertEquals(LiquidGlassTint.MATERIAL_YOU, LiquidGlassTint.fromString("MATERIAL_YOU"))
        assertEquals(LiquidGlassTint.CUSTOM, LiquidGlassTint.fromString(" custom "))
    }

    @Test
    fun miniPreviewGlassAlphaTracksScaleReversibly() {
        val closed = 0.225f
        assertEquals(0.0f, LiquidGlassMath.computeMiniPreviewGlassAlpha(0.225f, closed), 0.001f)
        assertEquals(0.0f, LiquidGlassMath.computeMiniPreviewGlassAlpha(0.40f, closed), 0.001f)
        assertEquals(0.0f, LiquidGlassMath.computeMiniPreviewGlassAlpha(0.55f, closed), 0.001f)
        val mid = LiquidGlassMath.computeMiniPreviewGlassAlpha(0.69f, closed)
        assertEquals(0.50f, mid, 0.02f)
        assertEquals(1.0f, LiquidGlassMath.computeMiniPreviewGlassAlpha(0.83f, closed), 0.001f)
        assertEquals(1.0f, LiquidGlassMath.computeMiniPreviewGlassAlpha(1.0f, closed), 0.001f)

        var prev = 0.0f
        var s = closed
        while (s <= 1.001f) {
            val a = LiquidGlassMath.computeMiniPreviewGlassAlpha(s, closed)
            assertTrue("alpha must be monotonic at scale=$s (prev=$prev a=$a)", a >= prev - 1e-5f)
            prev = a
            s += 0.02f
        }
    }

    @Test
    fun iconWindowAlphaAndAnchorBoundsHelpersWorkAcrossAllShapes() {
        assertEquals(0.0f, LiquidGlassMath.computeAsyncViewAlphaFromDrawableAlpha(0), 0.001f)
        assertEquals(0.0f, LiquidGlassMath.computeAsyncViewAlphaFromDrawableAlpha(-5), 0.001f)
        assertEquals(0.502f, LiquidGlassMath.computeAsyncViewAlphaFromDrawableAlpha(128), 0.01f)
        assertEquals(1.0f, LiquidGlassMath.computeAsyncViewAlphaFromDrawableAlpha(255), 0.001f)
        assertEquals(1.0f, LiquidGlassMath.computeAsyncViewAlphaFromDrawableAlpha(300), 0.001f)

        // OriginFolderClickIcon 117x117 inside 137x137 (~85% >= 60%) -> use anchor bounds
        assertTrue(LiquidGlassMath.shouldUseAnchorBoundsForIconWindow(117, 117, 137, 137))
        // Standard 186x186 inside 186x186 -> use anchor bounds
        assertTrue(LiquidGlassMath.shouldUseAnchorBoundsForIconWindow(186, 186, 186, 186))
        // Thin dynamic glyph (e.g. Clock hands 90x110 inside 186x186) -> fall back to full card
        assertFalse(LiquidGlassMath.shouldUseAnchorBoundsForIconWindow(90, 110, 186, 186))
        assertFalse(LiquidGlassMath.shouldUseAnchorBoundsForIconWindow(150, 150, 0, 186))
    }

    @Test
    fun clockRingAlphaRemappingLiftsRingAndIsMonotonic() {
        assertEquals(0, LiquidGlassMath.remapClockRingAlphaForGlass(-10))
        assertEquals(0, LiquidGlassMath.remapClockRingAlphaForGlass(0))
        assertEquals(
            LiquidGlassMath.CLOCK_RING_TARGET_ALPHA,
            LiquidGlassMath.remapClockRingAlphaForGlass(LiquidGlassMath.CLOCK_RING_SOURCE_ALPHA)
        )
        assertEquals(255, LiquidGlassMath.remapClockRingAlphaForGlass(255))
        assertEquals(255, LiquidGlassMath.remapClockRingAlphaForGlass(300))

        var prev = 0
        for (a in 0..255) {
            val mapped = LiquidGlassMath.remapClockRingAlphaForGlass(a)
            assertTrue("mapped alpha out of range at $a: $mapped", mapped in 0..255)
            assertTrue("mapped alpha non-monotonic at $a: prev=$prev mapped=$mapped", mapped >= prev)
            prev = mapped
        }
    }

    @Test
    fun clockHandAnglesMatchOriginOsClockConvention() {
        // 12:00:00 -> hour rotated +180° from downward SVG, minute & second at 0°
        val noon = LiquidGlassMath.computeClockHandAngles(12, 0, 0)
        assertEquals(180f, noon.hourDegrees, 0.01f)
        assertEquals(0f, noon.minuteDegrees, 0.01f)
        assertEquals(0f, noon.secondDegrees, 0.01f)

        // 03:30:15 -> hour = 90 + 15 + 180 = 285°, minute = 180°, second = 90°
        val afternoon = LiquidGlassMath.computeClockHandAngles(15, 30, 15)
        assertEquals(285f, afternoon.hourDegrees, 0.01f)
        assertEquals(180f, afternoon.minuteDegrees, 0.01f)
        assertEquals(90f, afternoon.secondDegrees, 0.01f)

        // 06:00:59 -> (180 + 180) % 360 = 0°
        val six = LiquidGlassMath.computeClockHandAngles(6, 0, 59)
        assertEquals(0f, six.hourDegrees, 0.01f)
        assertEquals(0f, six.minuteDegrees, 0.01f)
        assertEquals(354f, six.secondDegrees, 0.01f)

        // Wall-time helper with UTC
        val utc = java.util.TimeZone.getTimeZone("UTC")
        // 2026-01-01T09:15:45Z -> epoch ms
        val cal = java.util.Calendar.getInstance(utc).apply {
            clear()
            set(2026, java.util.Calendar.JANUARY, 1, 9, 15, 45)
        }
        val fromWall = LiquidGlassMath.computeClockHandAnglesFromWallTime(cal.timeInMillis, utc)
        // 9*30 + 15*0.5 + 180 = 457.5 % 360 = 97.5°
        assertEquals(97.5f, fromWall.hourDegrees, 0.01f)
        assertEquals(90f, fromWall.minuteDegrees, 0.01f)
        assertEquals(270f, fromWall.secondDegrees, 0.01f)
    }

    @Test
    fun clockDisplaySecondChangedDetectsBoundaryCrossings() {
        assertFalse(LiquidGlassMath.hasClockDisplaySecondChanged(0L, 1000L))
        assertFalse(LiquidGlassMath.hasClockDisplaySecondChanged(1000L, 0L))
        assertFalse(LiquidGlassMath.hasClockDisplaySecondChanged(5010L, 5999L))
        assertTrue(LiquidGlassMath.hasClockDisplaySecondChanged(5999L, 6000L))
        assertTrue(LiquidGlassMath.hasClockDisplaySecondChanged(5000L, 8500L))
    }

    @Test
    fun translucentVectorAlphaLiftIgnoresPureSolidIconWithAntiAliasedEdges() {
        val w = 48
        val h = 48
        val pixels = IntArray(w * h)
        // Solid square 14..34 at alpha=255 with 1px AA border at alpha=30
        for (y in 13..35) {
            for (x in 13..35) {
                val isBorder = (x == 13 || x == 35 || y == 13 || y == 35)
                val a = if (isBorder) 30 else 255
                pixels[y * w + x] = (a shl 24) or 0x00FFFFFF
            }
        }
        val lifted = LiquidGlassMath.liftTranslucentVectorAlpha(pixels, w, h, forLiquidGlass = true)
        assertFalse(lifted)
        assertEquals(30, (pixels[13 * w + 24] ushr 24) and 0xFF)
        assertEquals(255, (pixels[24 * w + 24] ushr 24) and 0xFF)
    }

    @Test
    fun translucentVectorAlphaLiftBoostsLowAlphaPlateausWithoutBloatingSolidEdges() {
        // Monotonicity check across all alpha values
        for (glass in listOf(true, false)) {
            var prev = 0
            for (a in 0..255) {
                val out = LiquidGlassMath.computeLiftedTranslucentAlpha(a, minPlateauAlpha = 26, forLiquidGlass = glass)
                assertTrue("out=$out out of range for a=$a", out in 0..255)
                assertTrue("non-monotonic for glass=$glass at a=$a: prev=$prev out=$out", out >= prev)
                prev = out
            }
        }

        fun makeSample(): IntArray {
            val w = 64
            val h = 64
            val px = IntArray(w * h)
            // 20x20 translucent plateau at alpha=26 (0.10 * 255)
            for (y in 4 until 24) {
                for (x in 4 until 24) {
                    px[y * w + x] = (26 shl 24) or 0x00FFFFFF
                }
            }
            // Separate 20x20 solid square at alpha=255 with 1px AA pixel at alpha=30
            for (y in 34..54) {
                for (x in 34..54) {
                    val isEdge = (x == 34 || x == 54 || y == 34 || y == 54)
                    val a = if (isEdge) 30 else 255
                    px[y * w + x] = (a shl 24) or 0x00FFFFFF
                }
            }
            return px
        }

        val glassPx = makeSample()
        assertTrue(LiquidGlassMath.liftTranslucentVectorAlpha(glassPx, 64, 64, forLiquidGlass = true))
        val glassInteriorA = (glassPx[14 * 64 + 14] ushr 24) and 0xFF
        val glassSolidAaA = (glassPx[34 * 64 + 44] ushr 24) and 0xFF
        assertTrue("Expected Glass interior lift (~118), got $glassInteriorA", glassInteriorA in 110..128)
        assertEquals(30, glassSolidAaA)

        val monoPx = makeSample()
        assertTrue(LiquidGlassMath.liftTranslucentVectorAlpha(monoPx, 64, 64, forLiquidGlass = false))
        val monoInteriorA = (monoPx[14 * 64 + 14] ushr 24) and 0xFF
        val monoSolidAaA = (monoPx[34 * 64 + 44] ushr 24) and 0xFF
        assertTrue("Expected Mono interior lift (~86), got $monoInteriorA", monoInteriorA in 80..95)
        assertEquals(30, monoSolidAaA)
    }

    @Test
    fun tonalRecessBlendsOpaqueGlyphDownToSecondaryAlpha() {
        val glyph = IntArray(4) { (247 shl 24) or 0x00FFFFFF }
        glyph[3] = 0 // empty mc pixel
        val sc = intArrayOf(
            (255 shl 24) or 0x00FFFFFF,
            (128 shl 24) or 0x00FFFFFF,
            0,
            (255 shl 24) or 0x00FFFFFF
        )
        LiquidGlassMath.applyTonalRecessPixels(
            glyphPixels = glyph,
            glyphWidth = 2,
            scPixels = sc,
            rectLeft = 0,
            rectTop = 0,
            rectWidth = 2,
            rectHeight = 2,
            recessAlpha = 140,
            glyphRgb = 0xF7FFFFFF.toInt()
        )
        assertEquals(140, (glyph[0] ushr 24) and 0xFF)
        assertEquals(193, (glyph[1] ushr 24) and 0xFF)
        assertEquals(247, (glyph[2] ushr 24) and 0xFF)
        assertEquals(140, (glyph[3] ushr 24) and 0xFF)
    }
}
