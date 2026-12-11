package io.github.originos.globalicons

import io.github.originos.globalicons.render.WallpaperBlurMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WallpaperBlurMathTest {

    @Test
    fun disabledOrZeroIntensityReturnsZeroRadius() {
        assertEquals(0f, WallpaperBlurMath.computeBlurRadiusPx(35, enabled = false, surfaceMinDimPx = 1080), 0.0001f)
        assertEquals(0f, WallpaperBlurMath.computeBlurRadiusPx(100, enabled = false, surfaceMinDimPx = 1260), 0.0001f)
        assertEquals(0f, WallpaperBlurMath.computeBlurRadiusPx(0, enabled = true, surfaceMinDimPx = 1080), 0.0001f)
        assertEquals(0f, WallpaperBlurMath.computeBlurRadiusPx(-10, enabled = true, surfaceMinDimPx = 1080), 0.0001f)
    }

    @Test
    fun intensityIncreasesMonotonicallyAndClampsAt100() {
        var previous = 0f
        for (pct in 1..100) {
            val radius = WallpaperBlurMath.computeBlurRadiusPx(pct, enabled = true, surfaceMinDimPx = 1080)
            assertTrue("Expected positive blur at $pct%, got $radius", radius >= 1f)
            assertTrue("Expected monotonic increase at $pct%: $radius vs $previous", radius >= previous)
            previous = radius
        }
        assertEquals(
            WallpaperBlurMath.MAX_RADIUS_AT_1080P_PX,
            WallpaperBlurMath.computeBlurRadiusPx(100, enabled = true, surfaceMinDimPx = 1080),
            0.05f
        )
        assertEquals(
            WallpaperBlurMath.computeBlurRadiusPx(100, enabled = true, surfaceMinDimPx = 1080),
            WallpaperBlurMath.computeBlurRadiusPx(250, enabled = true, surfaceMinDimPx = 1080),
            0.0001f
        )
    }

    @Test
    fun perceptualCurveMatchesExpectedOriginOsTargets() {
        val defaultBlur = WallpaperBlurMath.computeBlurRadiusPx(35, enabled = true, surfaceMinDimPx = 1080)
        val strongBlur = WallpaperBlurMath.computeBlurRadiusPx(80, enabled = true, surfaceMinDimPx = 1080)

        assertTrue("35% should land in ~25..45px at 1080p, got $defaultBlur", defaultBlur in 25f..45f)
        assertTrue("80% should land in ~75..100px at 1080p, got $strongBlur", strongBlur in 75f..100f)
        assertTrue(strongBlur > defaultBlur * 2f)
    }

    @Test
    fun radiusScalesWithSurfaceResolution() {
        val r720 = WallpaperBlurMath.computeBlurRadiusPx(50, enabled = true, surfaceMinDimPx = 720)
        val r1080 = WallpaperBlurMath.computeBlurRadiusPx(50, enabled = true, surfaceMinDimPx = 1080)
        val r1260 = WallpaperBlurMath.computeBlurRadiusPx(50, enabled = true, surfaceMinDimPx = 1260)
        val r1440 = WallpaperBlurMath.computeBlurRadiusPx(50, enabled = true, surfaceMinDimPx = 1440)

        assertTrue(r720 < r1080)
        assertTrue(r1080 < r1260)
        assertTrue(r1260 < r1440)
        assertEquals(r1080 * (1260f / 1080f), r1260, 0.05f)
    }

    @Test
    fun boxBlurPreservesSolidColorAndSmoothsHardEdgeWithoutBorderDarkening() {
        val w = 64
        val h = 64
        // 1. Solid uniform color must stay 100% identical (no edge darkening / vignette)
        val solidColor = 0xFF4A78B5.toInt()
        val solid = IntArray(w * h) { solidColor }
        WallpaperBlurMath.blurArgbPixelsInPlace(solid, w, h, boxRadius = 6, passes = 3)
        for (px in solid) {
            assertEquals(solidColor, px)
        }

        // 2. Hard step edge (left black, right white) must smooth monotonically across center
        val step = IntArray(w * h) { idx ->
            val x = idx % w
            if (x < w / 2) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
        WallpaperBlurMath.blurArgbPixelsInPlace(step, w, h, boxRadius = 6, passes = 3)
        val midRow = (h / 2) * w
        val leftFar = (step[midRow + 0] ushr 16) and 0xFF
        val midLeft = (step[midRow + w / 2 - 2] ushr 16) and 0xFF
        val midRight = (step[midRow + w / 2 + 2] ushr 16) and 0xFF
        val rightFar = (step[midRow + w - 1] ushr 16) and 0xFF
        assertTrue("Expected left edge black ($leftFar)", leftFar <= 5)
        assertTrue("Expected right edge white ($rightFar)", rightFar >= 250)
        assertTrue("Expected smooth transition across step: $midLeft -> $midRight", midLeft in 40..140 && midRight in 115..220 && midRight > midLeft)
    }

    @Test
    fun workingBlurPlanScalesRadiusWithIntensity() {
        val (w1, h1, r1) = WallpaperBlurMath.computeWorkingBlurPlan(2160, 2400, sigmaScreenPx = 10f, displayMinDimPx = 1080)
        val (w2, h2, r2) = WallpaperBlurMath.computeWorkingBlurPlan(2160, 2400, sigmaScreenPx = 85f, displayMinDimPx = 1080)
        assertTrue(w1 <= 640 && h1 <= 640)
        assertTrue(w2 <= 384 && h2 <= 384)
        assertTrue("Strong blur should produce larger box radius ($r2 > $r1)", r2 > r1)
    }
}
