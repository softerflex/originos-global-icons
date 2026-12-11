package io.github.originos.globalicons.render

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

object MonochromeMath {
    const val OPAQUE_ALPHA_MASK: Int = 0xFF000000.toInt()
    const val ADAPTIVE_MONOCHROME_DRAW_SCALE: Float = 1.0f / 0.742489f
    const val DEFAULT_EXTRA_INSET_FRACTION: Float = 0.25f

    private const val MAX_SQUARE_AREA_FACTOR: Double = 0.6510416865348816
    private const val LEGACY_SCALE_MULTIPLIER: Double = 0.699999988079071

    @JvmField
    val LEGACY_ICON_SCALE: Float = computeLegacyIconScale(DEFAULT_EXTRA_INSET_FRACTION)

    @JvmStatic
    @JvmOverloads
    fun computeLegacyIconScale(extraInsetFraction: Float = DEFAULT_EXTRA_INSET_FRACTION): Float {
        val safeFraction = if (extraInsetFraction.isFinite() && extraInsetFraction >= 0f) {
            extraInsetFraction
        } else {
            DEFAULT_EXTRA_INSET_FRACTION
        }
        val areaFactor = sqrt(MAX_SQUARE_AREA_FACTOR) * LEGACY_SCALE_MULTIPLIER
        val insetDivisor = 1.0 + 2.0 * safeFraction.toDouble()
        return (areaFactor / insetDivisor).toFloat()
    }

    @JvmStatic
    @JvmOverloads
    fun computeSquareInsets(
        intrinsicWidth: Int,
        intrinsicHeight: Int,
        scale: Float = LEGACY_ICON_SCALE
    ): FloatArray {
        val w = intrinsicWidth.toFloat()
        val h = intrinsicHeight.toFloat()
        var scaleX = scale
        var scaleY = scale
        if (h > w && w > 0f) {
            scaleX *= w / h
        } else if (w > h && h > 0f) {
            scaleY *= h / w
        }
        val insetX = (1.0f - scaleX) / 2.0f
        val insetY = (1.0f - scaleY) / 2.0f
        return floatArrayOf(insetX, insetY)
    }

    @JvmStatic
    fun ensureOpaqueAlpha(argb: Int): Int = argb or OPAQUE_ALPHA_MASK

    @JvmStatic
    fun perceptualLuminance(argb: Int): Float {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return ((0.2126f * r + 0.7152f * g + 0.0722f * b) / 255.0f).coerceIn(0.0f, 1.0f)
    }

    @JvmStatic
    fun wcagRelativeLuminance(argb: Int): Double {
        fun linearize(channel8Bit: Int): Double {
            val c = channel8Bit / 255.0
            return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        val r = linearize((argb ushr 16) and 0xFF)
        val g = linearize((argb ushr 8) and 0xFF)
        val b = linearize(argb and 0xFF)
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    @JvmStatic
    fun contrastRatio(colorA: Int, colorB: Int): Double {
        val l1 = wcagRelativeLuminance(ensureOpaqueAlpha(colorA))
        val l2 = wcagRelativeLuminance(ensureOpaqueAlpha(colorB))
        val lighter = max(l1, l2)
        val darker = min(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }

    @JvmStatic
    fun blendOverOpaque(backColor: Int, foreColor: Int, alphaFraction: Float): Int {
        val t = alphaFraction.coerceIn(0.0f, 1.0f)
        val invT = 1.0f - t

        val br = (backColor ushr 16) and 0xFF
        val bg = (backColor ushr 8) and 0xFF
        val bb = backColor and 0xFF

        val fr = (foreColor ushr 16) and 0xFF
        val fg = (foreColor ushr 8) and 0xFF
        val fb = foreColor and 0xFF

        val r = (br * invT + fr * t).roundToInt().coerceIn(0, 255)
        val g = (bg * invT + fg * t).roundToInt().coerceIn(0, 255)
        val b = (bb * invT + fb * t).roundToInt().coerceIn(0, 255)

        return OPAQUE_ALPHA_MASK or (r shl 16) or (g shl 8) or b
    }

    @JvmStatic
    @JvmOverloads
    fun extractForegroundAlpha(argb: Int, darkIsForeground: Boolean = true): Float {
        val alpha = ((argb ushr 24) and 0xFF) / 255.0f
        if (alpha <= 0.0f) return 0.0f
        val lum = perceptualLuminance(argb)
        val raw = if (darkIsForeground) 1.0f - lum else lum
        return (raw * alpha).coerceIn(0.0f, 1.0f)
    }

    @JvmStatic
    fun extractAlphaMask(pixels: IntArray, width: Int, height: Int): FloatArray {
        if (width <= 0 || height <= 0 || pixels.size != width * height) {
            return FloatArray(0)
        }

        val count = pixels.size
        var visibleCount = 0
        var minAlpha = 255
        var minLum = 1.0f
        var maxLum = 0.0f

        var borderTotal = 0
        var borderVisibleCount = 0
        var borderLumSum = 0.0

        val borderThickness = max(1, min(width, height) / 16)

        for (y in 0 until height) {
            val rowOffset = y * width
            val isBorderY = y < borderThickness || y >= height - borderThickness
            for (x in 0 until width) {
                val px = pixels[rowOffset + x]
                val a = (px ushr 24) and 0xFF
                if (a < minAlpha) minAlpha = a
                val isBorder = isBorderY || x < borderThickness || x >= width - borderThickness
                if (isBorder) borderTotal++

                if (a >= 16) {
                    val lum = perceptualLuminance(px)
                    visibleCount++
                    if (lum < minLum) minLum = lum
                    if (lum > maxLum) maxLum = lum
                    if (isBorder) {
                        borderVisibleCount++
                        borderLumSum += lum
                    }
                }
            }
        }

        if (visibleCount == 0) {
            return FloatArray(count)
        }

        val lumRange = maxLum - minLum
        val mask = FloatArray(count)

        if (lumRange < 0.08f) {
            if (minAlpha < 128) {
                for (i in 0 until count) {
                    val a = (pixels[i] ushr 24) and 0xFF
                    mask[i] = (a / 255.0f).coerceIn(0.0f, 1.0f)
                }
            }
            return mask
        }

        val bgLum: Float = if (borderTotal > 0 && borderVisibleCount >= (borderTotal * 0.35f)) {
            (borderLumSum / borderVisibleCount).toFloat()
        } else {
            estimateOpaqueEdgeLuminance(pixels, width, height)
        }

        val maxDist = max(bgLum - minLum, maxLum - bgLum).coerceAtLeast(0.08f)

        for (i in 0 until count) {
            val px = pixels[i]
            val a = ((px ushr 24) and 0xFF) / 255.0f
            if (a < 0.06f) {
                mask[i] = 0.0f
            } else {
                val lum = perceptualLuminance(px)
                val dist = (abs(lum - bgLum) / maxDist).coerceIn(0.0f, 1.0f)
                val weighted = (dist * a).coerceIn(0.0f, 1.0f)
                mask[i] = when {
                    weighted < 0.04f -> 0.0f
                    weighted > 0.96f -> 1.0f
                    else -> weighted
                }
            }
        }
        return mask
    }

    private fun estimateOpaqueEdgeLuminance(pixels: IntArray, width: Int, height: Int): Float {
        var edgeSum = 0.0
        var edgeCount = 0

        for (y in 0 until height) {
            val rowOffset = y * width
            var firstX = -1
            var lastX = -1
            for (x in 0 until width) {
                if (((pixels[rowOffset + x] ushr 24) and 0xFF) >= 128) {
                    if (firstX == -1) firstX = x
                    lastX = x
                }
            }
            if (firstX != -1) {
                edgeSum += perceptualLuminance(pixels[rowOffset + firstX])
                edgeCount++
                if (lastX != firstX) {
                    edgeSum += perceptualLuminance(pixels[rowOffset + lastX])
                    edgeCount++
                }
            }
        }
        return if (edgeCount > 0) (edgeSum / edgeCount).toFloat() else 1.0f
    }

    @JvmStatic
    @JvmOverloads
    fun isDegenerateAlpha(
        alphaMask: FloatArray,
        minActiveFraction: Float = 0.005f,
        maxActiveFraction: Float = 0.995f
    ): Boolean {
        if (alphaMask.isEmpty()) return true
        var activeCount = 0
        var minVal = 1.0f
        var maxVal = 0.0f
        for (v in alphaMask) {
            if (v > 0.05f) activeCount++
            if (v < minVal) minVal = v
            if (v > maxVal) maxVal = v
        }
        val fraction = activeCount.toFloat() / alphaMask.size.toFloat()
        if (fraction < minActiveFraction) return true
        if (fraction > maxActiveFraction && (maxVal - minVal) < 0.05f) return true
        return false
    }

    @JvmStatic
    fun isDegenerateOutput(pixels: IntArray): Boolean {
        if (pixels.isEmpty()) return true
        val first = pixels[0]
        var anyOpaque = false
        var allSame = true
        for (px in pixels) {
            if (((px ushr 24) and 0xFF) >= 16) {
                anyOpaque = true
            }
            if (px != first) {
                allSame = false
            }
            if (anyOpaque && !allSame) {
                return false
            }
        }
        return !anyOpaque || allSame
    }

    @JvmStatic
    fun remapAlphaMaskToTwoTone(
        alphaMask: FloatArray,
        backColor: Int,
        foreColor: Int
    ): IntArray {
        val opaqueBack = ensureOpaqueAlpha(backColor)
        val opaqueFore = ensureOpaqueAlpha(foreColor)
        val out = IntArray(alphaMask.size)
        for (i in alphaMask.indices) {
            out[i] = blendOverOpaque(opaqueBack, opaqueFore, alphaMask[i])
        }
        return out
    }

    @JvmStatic
    fun rasterizeAndExtractTwoTone(
        pixels: IntArray,
        width: Int,
        height: Int,
        backColor: Int,
        foreColor: Int
    ): IntArray? {
        val alphaMask = extractAlphaMask(pixels, width, height)
        if (isDegenerateAlpha(alphaMask)) {
            return null
        }
        val remapped = remapAlphaMaskToTwoTone(alphaMask, backColor, foreColor)
        return if (isDegenerateOutput(remapped)) null else remapped
    }
}
