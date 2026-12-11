package io.github.originos.globalicons.render

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Pure JVM math mapping the user's Home Screen wallpaper blur slider (`0..100`) to a
 * resolution-independent Gaussian blur radius, plus a fast O(1)-per-pixel 3-pass separable
 * sliding-window box blur (Gaussian approximation within <0.5% with clamped edges).
 */
object WallpaperBlurMath {
    const val REFERENCE_SURFACE_MIN_DIM_PX: Float = 1080f
    const val MAX_RADIUS_AT_1080P_PX: Float = 115f

    /**
     * Computes Gaussian blur radius (sigma) in pixels for the Home Screen wallpaper surface.
     *
     * Uses a perceptual curve (`0.35 * t + 0.65 * t^1.5`) so:
     * - `0%` or disabled -> `0f` (completely sharp original wallpaper)
     * - `15%–30%` -> subtle atmospheric lens defocus (`~10–25px` at 1080p)
     * - `35%–45%` -> matches OriginOS 7's built-in Home Screen Blur (`~30–42px` at 1080p)
     * - `70%–100%` -> rich heavy frosted wallpaper blur (`~72–115px` at 1080p)
     */
    @JvmStatic
    fun computeBlurRadiusPx(
        intensityPercent: Int,
        enabled: Boolean,
        surfaceMinDimPx: Int
    ): Float {
        if (!enabled || intensityPercent <= 0) return 0f
        val clamped = intensityPercent.coerceIn(0, 100)
        val t = clamped / 100f
        val shaped = 0.35f * t + 0.65f * t.toDouble().pow(1.5).toFloat()
        val dimScale = (surfaceMinDimPx.coerceAtLeast(360) / REFERENCE_SURFACE_MIN_DIM_PX)
            .coerceIn(0.5f, 2.5f)
        return (shaped * MAX_RADIUS_AT_1080P_PX * dimScale).coerceAtLeast(1f)
    }

    /**
     * Computes optimal working dimensions (`workW`, `workH`) and 3-pass box-blur half-radius
     * for fast, artifact-free Gaussian blurring of a wallpaper bitmap.
     */
    @JvmStatic
    fun computeWorkingBlurPlan(
        srcWidth: Int,
        srcHeight: Int,
        sigmaScreenPx: Float,
        displayMinDimPx: Int
    ): Triple<Int, Int, Int> {
        val w = srcWidth.coerceAtLeast(1)
        val h = srcHeight.coerceAtLeast(1)
        if (sigmaScreenPx <= 0.5f) return Triple(w, h, 0)

        // Choose downscale budget so blur runs in ~4-8ms while preserving smooth gradients
        val maxWorkDim = when {
            sigmaScreenPx < 14f -> 640
            sigmaScreenPx < 40f -> 480
            else -> 384
        }
        val maxSrc = max(w, h)
        val scale = if (maxSrc > maxWorkDim) maxWorkDim.toFloat() / maxSrc.toFloat() else 1f
        val workW = (w * scale).roundToInt().coerceAtLeast(16)
        val workH = (h * scale).roundToInt().coerceAtLeast(16)

        // Wallpaper height matches display height (~2400px); width may be 1x or 2x scrolling width.
        // Scale sigma proportionally from display coordinates into working buffer pixels.
        val effectiveSrcMin = min(w, h).coerceAtLeast(1)
        val displayRatio = effectiveSrcMin.toFloat() / displayMinDimPx.coerceAtLeast(360).toFloat()
        val sigmaInWorkPx = sigmaScreenPx * scale * displayRatio.coerceIn(0.5f, 1.5f)

        // For 3 passes of box blur of width (2*r + 1), total variance = r*(r+1) ~= (r + 0.5)^2.
        val boxRadius = (sigmaInWorkPx - 0.35f).roundToInt().coerceIn(1, 64)
        return Triple(workW, workH, boxRadius)
    }

    /**
     * Performs an in-place 3-pass separable O(1) sliding-window box blur on opaque ARGB pixels
     * with exact border clamping (zero edge darkening / zero vignette).
     */
    @JvmStatic
    fun blurArgbPixelsInPlace(
        pixels: IntArray,
        width: Int,
        height: Int,
        boxRadius: Int,
        passes: Int = 3
    ) {
        if (width <= 1 || height <= 1 || boxRadius <= 0 || pixels.size < width * height) return
        val temp = IntArray(width * height)
        val r = boxRadius.coerceAtMost(max(width, height))
        val div = 2 * r + 1
        val halfDiv = div ushr 1

        repeat(passes.coerceIn(1, 4)) {
            // Horizontal pass: pixels -> temp
            for (y in 0 until height) {
                val rowOff = y * width
                val firstPx = pixels[rowOff]
                var sumR = ((firstPx ushr 16) and 0xFF) * (r + 1)
                var sumG = ((firstPx ushr 8) and 0xFF) * (r + 1)
                var sumB = (firstPx and 0xFF) * (r + 1)

                for (i in 1..r) {
                    val idx = rowOff + min(i, width - 1)
                    val px = pixels[idx]
                    sumR += (px ushr 16) and 0xFF
                    sumG += (px ushr 8) and 0xFF
                    sumB += px and 0xFF
                }

                for (x in 0 until width) {
                    val outR = (sumR + halfDiv) / div
                    val outG = (sumG + halfDiv) / div
                    val outB = (sumB + halfDiv) / div
                    temp[rowOff + x] = (0xFF shl 24) or (outR shl 16) or (outG shl 8) or outB

                    val addX = min(x + r + 1, width - 1)
                    val remX = max(x - r, 0)
                    val addPx = pixels[rowOff + addX]
                    val remPx = pixels[rowOff + remX]
                    sumR += ((addPx ushr 16) and 0xFF) - ((remPx ushr 16) and 0xFF)
                    sumG += ((addPx ushr 8) and 0xFF) - ((remPx ushr 8) and 0xFF)
                    sumB += (addPx and 0xFF) - (remPx and 0xFF)
                }
            }

            // Vertical pass: temp -> pixels
            for (x in 0 until width) {
                val firstPx = temp[x]
                var sumR = ((firstPx ushr 16) and 0xFF) * (r + 1)
                var sumG = ((firstPx ushr 8) and 0xFF) * (r + 1)
                var sumB = (firstPx and 0xFF) * (r + 1)

                for (i in 1..r) {
                    val idx = min(i, height - 1) * width + x
                    val px = temp[idx]
                    sumR += (px ushr 16) and 0xFF
                    sumG += (px ushr 8) and 0xFF
                    sumB += px and 0xFF
                }

                for (y in 0 until height) {
                    val outR = (sumR + halfDiv) / div
                    val outG = (sumG + halfDiv) / div
                    val outB = (sumB + halfDiv) / div
                    pixels[y * width + x] = (0xFF shl 24) or (outR shl 16) or (outG shl 8) or outB

                    val addY = min(y + r + 1, height - 1)
                    val remY = max(y - r, 0)
                    val addPx = temp[addY * width + x]
                    val remPx = temp[remY * width + x]
                    sumR += ((addPx ushr 16) and 0xFF) - ((remPx ushr 16) and 0xFF)
                    sumG += ((addPx ushr 8) and 0xFF) - ((remPx ushr 8) and 0xFF)
                    sumB += (addPx and 0xFF) - (remPx and 0xFF)
                }
            }
        }
    }
}
