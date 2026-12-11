package io.github.originos.globalicons

import io.github.originos.globalicons.render.MonochromeMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MonochromeMathTest {

    @Test
    fun legacyIconScaleAndSquareInsetsMatchMonoManagerFormula() {
        val scale = MonochromeMath.computeLegacyIconScale(0.25f)
        // sqrt(0.6510416865348816) * 0.7 / 1.5 ~= 0.376542
        assertEquals(0.376542f, scale, 0.0005f)
        assertEquals(scale, MonochromeMath.LEGACY_ICON_SCALE, 0.00001f)

        val squareInsets = MonochromeMath.computeSquareInsets(100, 100, scale)
        assertEquals((1f - scale) / 2f, squareInsets[0], 0.0001f)
        assertEquals((1f - scale) / 2f, squareInsets[1], 0.0001f)

        val wideInsets = MonochromeMath.computeSquareInsets(200, 100, scale)
        // Wide icon preserves width scale and shrinks height scale by half
        assertEquals((1f - scale) / 2f, wideInsets[0], 0.0001f)
        assertEquals((1f - (scale * 0.5f)) / 2f, wideInsets[1], 0.0001f)

        val tallInsets = MonochromeMath.computeSquareInsets(100, 200, scale)
        assertEquals((1f - (scale * 0.5f)) / 2f, tallInsets[0], 0.0001f)
        assertEquals((1f - scale) / 2f, tallInsets[1], 0.0001f)
    }

    @Test
    fun contrastRatioAndBlendOverOpaqueBehaveCorrectly() {
        val white = 0xFFFFFFFF.toInt()
        val black = 0xFF000000.toInt()
        assertEquals(21.0, MonochromeMath.contrastRatio(white, black), 0.05)
        assertEquals(1.0, MonochromeMath.contrastRatio(white, white), 0.001)

        // Blend ignores non-opaque input alpha and produces opaque endpoints
        val transparentBack = 0x00E8F5E9
        val semiFore = 0x401B5E20
        assertEquals(0xFFE8F5E9.toInt(), MonochromeMath.blendOverOpaque(transparentBack, semiFore, 0.0f))
        assertEquals(0xFF1B5E20.toInt(), MonochromeMath.blendOverOpaque(transparentBack, semiFore, 1.0f))

        val mid = MonochromeMath.blendOverOpaque(0xFFFFFFFF.toInt(), 0xFF000000.toInt(), 0.5f)
        assertEquals(0xFF, (mid ushr 24) and 0xFF)
        assertEquals(128, (mid ushr 16) and 0xFF)
        assertEquals(128, (mid ushr 8) and 0xFF)
        assertEquals(128, mid and 0xFF)
    }

    @Test
    fun extractForegroundAlphaRespectsTransparencyAndPolarity() {
        assertEquals(0.0f, MonochromeMath.extractForegroundAlpha(0x00000000), 0.0001f)
        assertEquals(1.0f, MonochromeMath.extractForegroundAlpha(0xFF000000.toInt(), darkIsForeground = true), 0.0001f)
        assertEquals(0.0f, MonochromeMath.extractForegroundAlpha(0xFFFFFFFF.toInt(), darkIsForeground = true), 0.0001f)
        assertEquals(1.0f, MonochromeMath.extractForegroundAlpha(0xFFFFFFFF.toInt(), darkIsForeground = false), 0.0001f)
    }

    @Test
    fun extractAlphaMaskAndTwoToneRemapProduceExactPaletteColors() {
        val width = 16
        val height = 16
        val bgSrc = 0xFFFFFFFF.toInt()
        val fgSrc = 0xFF112233.toInt()
        val pixels = IntArray(width * height) { idx ->
            val x = idx % width
            val y = idx / width
            if (x in 5..10 && y in 5..10) fgSrc else bgSrc
        }

        val targetBack = 0xFFE8F5E9.toInt()
        val targetFore = 0xFF1B5E20.toInt()

        val mask = MonochromeMath.extractAlphaMask(pixels, width, height)
        assertEquals(width * height, mask.size)
        assertFalse(MonochromeMath.isDegenerateAlpha(mask))

        val twoTone = MonochromeMath.rasterizeAndExtractTwoTone(pixels, width, height, targetBack, targetFore)
        assertNotNull(twoTone)
        twoTone!!
        assertFalse(MonochromeMath.isDegenerateOutput(twoTone))

        // Border pixels should map cleanly to targetBack, center pixels to targetFore
        assertEquals(targetBack, twoTone[0])
        assertEquals(targetFore, twoTone[7 * width + 7])

        // Deterministic across repeated calls
        val secondRun = MonochromeMath.rasterizeAndExtractTwoTone(pixels, width, height, targetBack, targetFore)
        assertNotNull(secondRun)
        assertTrue(twoTone.contentEquals(secondRun))
    }

    @Test
    fun extractAlphaMaskHandlesTransparentOuterBackgroundWithUniformColorShape() {
        val width = 16
        val height = 16
        val pixels = IntArray(width * height) { idx ->
            val x = idx % width
            val y = idx / width
            if (x in 4..11 && y in 4..11) 0xFF2196F3.toInt() else 0x00000000
        }

        val targetBack = 0xFFFFFFFF.toInt()
        val targetFore = 0xFF444444.toInt()
        val result = MonochromeMath.rasterizeAndExtractTwoTone(pixels, width, height, targetBack, targetFore)

        assertNotNull(result)
        result!!
        assertEquals(targetBack, result[0])
        assertEquals(targetFore, result[8 * width + 8])
    }

    @Test
    fun degenerateInputsReturnNullAndAreFlagged() {
        val width = 16
        val height = 16
        val allTransparent = IntArray(width * height) { 0x00000000 }
        val allSolid = IntArray(width * height) { 0xFF336699.toInt() }

        assertNull(
            MonochromeMath.rasterizeAndExtractTwoTone(
                allTransparent, width, height, 0xFFFFFFFF.toInt(), 0xFF444444.toInt()
            )
        )
        assertNull(
            MonochromeMath.rasterizeAndExtractTwoTone(
                allSolid, width, height, 0xFFFFFFFF.toInt(), 0xFF444444.toInt()
            )
        )

        assertTrue(MonochromeMath.isDegenerateOutput(IntArray(0)))
        assertTrue(MonochromeMath.isDegenerateOutput(allTransparent))
        assertTrue(MonochromeMath.isDegenerateOutput(allSolid))
        assertTrue(MonochromeMath.isDegenerateAlpha(FloatArray(0)))
        assertTrue(MonochromeMath.isDegenerateAlpha(FloatArray(100) { 0.0f }))
        assertTrue(MonochromeMath.isDegenerateAlpha(FloatArray(100) { 1.0f }))
    }
}
