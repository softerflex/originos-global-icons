package io.github.originos.globalicons.render

import io.github.originos.globalicons.config.LiquidGlassTint
import io.github.originos.globalicons.config.ModuleConfig
import io.github.originos.globalicons.config.PaletteColors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure JVM optical parameters for OriginOS 7 Liquid Glass icon rendering.
 *
 * Mirrors OriginOS 7's native `MaterialEffectManager` (`d9/e` Strong Liquid Glass + `d9/b` Glass Icon)
 * layer structure:
 * - Hardware GPU backdrop blur + saturation + multi-layer `MaskLayer(rgb, opacity, fusion)`
 * - Optical edge refraction (`refractionIntensity`, `refractionRange`)
 * - Specular inner stroke rim highlight (`strokeLightColor`, `strokeLightAlpha`, `strokeWidth`)
 * - Crisp luminous foreground glyph (`glyphColor`) + secondary tonal layer (`secondaryGlyphColor`)
 */
data class LiquidGlassColors(
    val tintMode: LiquidGlassTint,
    val isClearWhite: Boolean,
    val glassTintRgb: Int,          // 24-bit RGB (0x00RRGGBB) for primary tint mask layer
    val glassTintOpacity: Float,    // Primary tint mask layer opacity [0..1]
    val frostLayerRgb: Int,         // Secondary neutral frost / depth mask layer RGB
    val frostLayerOpacity: Float,   // Secondary frost layer opacity
    val frostLayerFusion: Int,      // Vivo MaterialSDK fusion mode (0=normal, 7=multiply/depth)
    val strokeLightColor: Int,      // ARGB specular inner rim highlight color
    val strokeLightAlpha: Float,    // Specular inner rim alpha
    val glyphColor: Int,            // ARGB foreground glyph/outline color
    val secondaryGlyphColor: Int,   // ARGB tonal secondary layer color (with alpha)
    val staticPlateTopArgb: Int,    // Software fallback top-left frosted tint (Settings/Recents/Preview)
    val staticPlateBottomArgb: Int  // Software fallback bottom-right frosted tint
)

data class OpticalRefractionParams(
    val refractionIntensity: Float,
    val refractionRange: Float,
    val blurRadius: Float,
    val strokeWidth: Int
)

data class StretchedGlyphLayout(
    val glyphSizePx: Int,
    val offsetXPx: Float,
    val offsetYPx: Float
)

data class ClockHandAngles(
    val hourDegrees: Float,
    val minuteDegrees: Float,
    val secondDegrees: Float
)

object LiquidGlassMath {
    const val CLEAR_WHITE_RGB: Int = 0x00FFFFFF
    const val CLEAR_FROST_RGB: Int = 0x00E6E6E6
    const val CLEAR_DEPTH_RGB: Int = 0x00262626
    const val CLEAR_GLYPH_ARGB: Int = 0xF7FFFFFF.toInt()
    const val CLEAR_SECONDARY_GLYPH_ARGB: Int = 0x8CFFFFFF.toInt()
    const val CLOCK_RING_SOURCE_ALPHA: Int = 77
    const val CLOCK_RING_TARGET_ALPHA: Int = 158

    // OriginOS 7 Strong Liquid Glass (`d9/e`) exact optical defaults
    const val BASE_REFRACTION_INTENSITY: Float = 140.0f
    const val BASE_REFRACTION_RANGE: Float = 60.0f
    const val BASE_BLUR_RADIUS: Float = 20.0f
    const val BASE_SATURATION: Float = 0.02f
    const val BASE_BLUR_ITERATION: Int = 4
    const val BASE_STROKE_SATURATION: Float = 0.4f

    const val MINI_GLASS_CLEAR_OPENNESS: Float = 0.42f
    const val MINI_GLASS_FULL_OPENNESS: Float = 0.78f

    @JvmStatic
    fun resolveColors(
        tintMode: LiquidGlassTint,
        resolvedPalette: PaletteColors,
        customBackColor: Int,
        customForeColor: Int
    ): LiquidGlassColors {
        return when (tintMode) {
            LiquidGlassTint.CLEAR_WHITE -> buildClearWhite()
            LiquidGlassTint.SYSTEM_DEFAULT -> buildTinted(
                tintMode = tintMode,
                tintSourceArgb = pickAccentColor(resolvedPalette),
                glyphSourceArgb = brightenForGlassGlyph(pickAccentColor(resolvedPalette), 0.72f)
            )
            LiquidGlassTint.MATERIAL_YOU -> buildTinted(
                tintMode = tintMode,
                tintSourceArgb = pickAccentColor(resolvedPalette),
                glyphSourceArgb = brightenForGlassGlyph(pickAccentColor(resolvedPalette), 0.76f)
            )
            LiquidGlassTint.CUSTOM -> {
                val backOpaque = ModuleConfig.ensureOpaqueAlpha(customBackColor)
                val foreOpaque = ModuleConfig.ensureOpaqueAlpha(customForeColor)
                if (isNearWhite(backOpaque) && isNearWhite(foreOpaque)) {
                    buildClearWhite().copy(tintMode = LiquidGlassTint.CUSTOM)
                } else if (isNearWhite(backOpaque)) {
                    // User wants clear white glass with custom colored icon glyph!
                    val clear = buildClearWhite()
                    val glyph = withAlpha(foreOpaque, 0xF5)
                    val sec = withAlpha(foreOpaque, 0x8A)
                    clear.copy(
                        tintMode = LiquidGlassTint.CUSTOM,
                        strokeLightColor = blendRgbOpaque(foreOpaque, 0xFFFFFFFF.toInt(), 0.65f),
                        glyphColor = glyph,
                        secondaryGlyphColor = sec
                    )
                } else {
                    buildTinted(
                        tintMode = LiquidGlassTint.CUSTOM,
                        tintSourceArgb = backOpaque,
                        glyphSourceArgb = foreOpaque,
                        customTintOpacity = 0.36f
                    )
                }
            }
        }
    }

    @JvmStatic
    fun buildClearWhite(): LiquidGlassColors {
        return LiquidGlassColors(
            tintMode = LiquidGlassTint.CLEAR_WHITE,
            isClearWhite = true,
            // Matches OriginOS 7 `d9/e.s()` light-pinned clear Liquid Glass layers 1:1
            glassTintRgb = CLEAR_FROST_RGB,
            glassTintOpacity = 0.10f,
            frostLayerRgb = CLEAR_DEPTH_RGB,
            frostLayerOpacity = 0.10f,
            frostLayerFusion = 7,
            strokeLightColor = 0xFFFFFFFF.toInt(),
            strokeLightAlpha = 0.45f,
            glyphColor = CLEAR_GLYPH_ARGB,
            secondaryGlyphColor = CLEAR_SECONDARY_GLYPH_ARGB,
            staticPlateTopArgb = 0xD4D4DCE8.toInt(),
            staticPlateBottomArgb = 0xB89AA8BE.toInt()
        )
    }

    private fun buildTinted(
        tintMode: LiquidGlassTint,
        tintSourceArgb: Int,
        glyphSourceArgb: Int,
        customTintOpacity: Float = 0.32f
    ): LiquidGlassColors {
        val tintRgb = tintSourceArgb and 0x00FFFFFF
        val rimColor = blendRgbOpaque(tintSourceArgb, 0xFFFFFFFF.toInt(), 0.55f)
        val glyph = withAlpha(ModuleConfig.ensureOpaqueAlpha(glyphSourceArgb), 0xF7)
        val secondaryGlyph = withAlpha(ModuleConfig.ensureOpaqueAlpha(glyphSourceArgb), 0x8C)

        val plateTop = withAlpha(blendRgbOpaque(tintSourceArgb, 0xFFFFFFFF.toInt(), 0.28f), 0xD2)
        val plateBottom = withAlpha(blendRgbOpaque(tintSourceArgb, 0xFF1A2230.toInt(), 0.24f), 0xC2)

        return LiquidGlassColors(
            tintMode = tintMode,
            isClearWhite = false,
            glassTintRgb = tintRgb,
            glassTintOpacity = customTintOpacity.coerceIn(0.14f, 0.45f),
            frostLayerRgb = CLEAR_WHITE_RGB,
            frostLayerOpacity = 0.08f,
            frostLayerFusion = 0,
            strokeLightColor = rimColor,
            strokeLightAlpha = 0.52f,
            glyphColor = glyph,
            secondaryGlyphColor = secondaryGlyph,
            staticPlateTopArgb = plateTop,
            staticPlateBottomArgb = plateBottom
        )
    }

    /**
     * Computes optical refraction, blur radius, and specular rim parameters across:
     * - Full home screen `1x1` / `2x1` / `1x2` / `2x2` cards (`160..440px`)
     * - Closed-folder clickable tiles & `ContainerForPreviewInFolder` (`96..150px`), matched seamlessly
     *   to `1x1` `ItemIcon` optics so closing an opened folder (`OriginFolderMain` -> `OriginFolderClickIcon`)
     *   produces ZERO abrupt reflection jump on hand-off!
     * - Tiny icons `<96px` (scaled down proportionally if ever requested).
     */
    @JvmStatic
    fun computeOpticalParams(widthPx: Float, heightPx: Float): OpticalRefractionParams {
        val minor = min(widthPx, heightPx).coerceAtLeast(1f)
        if (minor < 96f) {
            val ratio = (minor / 186f).coerceIn(0.24f, 0.65f)
            val refractionIntensity = (128f * (0.45f + 0.55f * ratio)).coerceIn(55f, 112f)
            val refractionRange = (minor * 0.28f).coerceIn(10f, 34f)
            val blurRadius = (BASE_BLUR_RADIUS * (0.60f + 0.40f * ratio)).coerceIn(12f, BASE_BLUR_RADIUS)
            val strokeWidth = if (minor < 64f) 2 else 3
            return OpticalRefractionParams(
                refractionIntensity = refractionIntensity,
                refractionRange = refractionRange,
                blurRadius = blurRadius,
                strokeWidth = strokeWidth
            )
        }
        // Keep closed-folder 117px tiles & 1x1 186px tiles visually matched to avoid any reflection snap
        // when OriginFolderMain's scaled 186px ItemIcon hands off to OriginFolderClickIcon!
        val effectiveMinor = minor.coerceAtLeast(186f)
        val scale = (effectiveMinor / 260f).coerceIn(0.68f, 1.0f)
        val refractionIntensity = (BASE_REFRACTION_INTENSITY * (0.78f + 0.22f * scale))
            .coerceIn(105f, BASE_REFRACTION_INTENSITY)
        val refractionRange = (BASE_REFRACTION_RANGE * (0.72f + 0.28f * scale))
            .coerceIn(40f, BASE_REFRACTION_RANGE)
        return OpticalRefractionParams(
            refractionIntensity = refractionIntensity,
            refractionRange = refractionRange,
            blurRadius = BASE_BLUR_RADIUS,
            strokeWidth = 4
        )
    }

    /**
     * Computes centered foreground glyph bounds inside a stretched multi-cell icon (`2x1`, `1x2`, `2x2`)
     * or `1x1` icon content rect.
     *
     * - `2x2` (large 4-cell square, aspect ~ 1.0): 54% of minor axis so the glyph has confident,
     *   balanced visual mass without touching the rounded edges.
     * - `2x1` / `1x2` (elongated 2-cell pill, aspect >= 1.4): 66% of minor axis so the glyph
     *   matches the optical weight of neighboring 1x1 icons.
     * - `1x1`: 74% of minor axis.
     */
    @JvmStatic
    fun computeStretchedGlyphLayout(
        contentLeft: Float,
        contentTop: Float,
        contentWidth: Float,
        contentHeight: Float,
        spanX: Int,
        spanY: Int
    ): StretchedGlyphLayout {
        val w = contentWidth.coerceAtLeast(1f)
        val h = contentHeight.coerceAtLeast(1f)
        val minor = min(w, h)
        val major = max(w, h)
        val aspect = major / minor

        val glyphFraction = when {
            spanX > 1 && spanY > 1 -> 0.54f
            spanX > 1 || spanY > 1 || aspect >= 1.35f -> 0.66f
            else -> 0.74f
        }
        val glyphSize = (minor * glyphFraction).roundToInt().coerceAtLeast(1)
        val offsetX = contentLeft + (w - glyphSize) / 2f
        val offsetY = contentTop + (h - glyphSize) / 2f
        return StretchedGlyphLayout(
            glyphSizePx = glyphSize,
            offsetXPx = offsetX,
            offsetYPx = offsetY
        )
    }

    /**
     * Resolves how each `SimpleIconThemeRes` secondary layer (`sc`) renders in Liquid Glass mode:
     * - [ScLayerRole.CUTOUT] -> punch out transparent (`DST_OUT`) so live refracted glass shines through!
     * - [ScLayerRole.TONAL] -> translucent frosted secondary glyph (`secondaryGlyphColor`)
     * - [ScLayerRole.SOLID] -> full crisp primary glyph (`glyphColor`)
     */
    @JvmStatic
    fun resolveGlassSecondaryMode(role: ScLayerRole): GlassSecondaryMode {
        return when (role) {
            ScLayerRole.CUTOUT -> GlassSecondaryMode.PUNCH_OUT
            ScLayerRole.TONAL_INSET -> GlassSecondaryMode.TONAL_RECESS
            ScLayerRole.TONAL -> GlassSecondaryMode.TONAL_TRANSLUCENT
            ScLayerRole.SOLID -> GlassSecondaryMode.PRIMARY_GLYPH
        }
    }

    @JvmStatic
    fun pickAccentColor(palette: PaletteColors): Int {
        val candidates = intArrayOf(palette.mainColor, palette.foreColor, palette.backColor)
        var best = ModuleConfig.ensureOpaqueAlpha(palette.foreColor)
        var bestSat = -1f
        for (raw in candidates) {
            val c = ModuleConfig.ensureOpaqueAlpha(raw)
            val sat = rgbSaturation(c)
            if (sat > bestSat) {
                bestSat = sat
                best = c
            }
        }
        return best
    }

    @JvmStatic
    fun brightenForGlassGlyph(argb: Int, mixToWhite: Float): Int {
        val t = mixToWhite.coerceIn(0f, 1f)
        return blendRgbOpaque(argb, 0xFFFFFFFF.toInt(), t)
    }

    @JvmStatic
    fun isNearWhite(argb: Int): Boolean {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        val minC = min(r, min(g, b))
        val maxC = max(r, max(g, b))
        return minC >= 235 && (maxC - minC) <= 16
    }

    @JvmStatic
    fun rgbSaturation(argb: Int): Float {
        val r = ((argb ushr 16) and 0xFF) / 255f
        val g = ((argb ushr 8) and 0xFF) / 255f
        val b = (argb and 0xFF) / 255f
        val maxC = max(r, max(g, b))
        val minC = min(r, min(g, b))
        if (maxC <= 0.0001f) return 0f
        return (maxC - minC) / maxC
    }

    @JvmStatic
    fun blendRgbOpaque(fromArgb: Int, toArgb: Int, fraction: Float): Int {
        val t = fraction.coerceIn(0f, 1f)
        val r1 = (fromArgb ushr 16) and 0xFF
        val g1 = (fromArgb ushr 8) and 0xFF
        val b1 = fromArgb and 0xFF
        val r2 = (toArgb ushr 16) and 0xFF
        val g2 = (toArgb ushr 8) and 0xFF
        val b2 = toArgb and 0xFF
        val r = (r1 + (r2 - r1) * t).roundToInt().coerceIn(0, 255)
        val g = (g1 + (g2 - g1) * t).roundToInt().coerceIn(0, 255)
        val b = (b1 + (b2 - b1) * t).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    @JvmStatic
    fun withAlpha(argb: Int, alpha: Int): Int {
        return ((alpha.coerceIn(0, 255)) shl 24) or (argb and 0x00FFFFFF)
    }

    @JvmStatic
    fun computeMiniPreviewGlassAlpha(scaleX: Float, closedScale: Float): Float {
        val span = 1.0f - closedScale
        if (span <= 0.05f) return 1.0f
        val openness = ((scaleX - closedScale) / span).coerceIn(0.0f, 1.0f)
        if (openness <= MINI_GLASS_CLEAR_OPENNESS) return 0.0f
        if (openness >= MINI_GLASS_FULL_OPENNESS) return 1.0f
        return ((openness - MINI_GLASS_CLEAR_OPENNESS) /
            (MINI_GLASS_FULL_OPENNESS - MINI_GLASS_CLEAR_OPENNESS)).coerceIn(0.0f, 1.0f)
    }

    @JvmStatic
    fun isSubstantiallySameRect(
        l1: Float, t1: Float, r1: Float, b1: Float,
        l2: Float, t2: Float, r2: Float, b2: Float,
        epsilon: Float = 0.75f
    ): Boolean {
        return abs(l1 - l2) <= epsilon &&
            abs(t1 - t2) <= epsilon &&
            abs(r1 - r2) <= epsilon &&
            abs(b1 - b2) <= epsilon
    }

    /**
     * Converts Launcher's drawable alpha [0..255] into the matching View RenderNode alpha [0..1]
     * so `VivoAsyncAnimBoost.setViewAlpha` hides/restores both glyph and GPU Liquid Glass together.
     */
    @JvmStatic
    fun computeAsyncViewAlphaFromDrawableAlpha(drawableAlpha: Int): Float {
        return drawableAlpha.coerceIn(0, 255) / 255f
    }

    /**
     * Decides whether measured non-zero alpha bounds (`anchorW x anchorH`) represent the full
     * optical card footprint inside an `IconWindow` snapshot (`origBmp` of size `bmpW x bmpH`)
     * rather than a thin standalone foreground glyph (such as dynamic Clock).
     */
    @JvmStatic
    fun shouldUseAnchorBoundsForIconWindow(
        anchorW: Int,
        anchorH: Int,
        bmpW: Int,
        bmpH: Int
    ): Boolean {
        return bmpW > 0 && bmpH > 0 &&
            anchorW >= bmpW * 0.60f &&
            anchorH >= bmpH * 0.60f
    }

    /**
     * Lifts the dim 30% (`alpha <= 77`) translucent clock dial donut ring in
     * `com.android.BBKClock` to ~62% (`158`) in Liquid Glass mode while keeping
     * soft anti-aliased edges monotonic and solid hands (`255`) unchanged.
     */
    @JvmStatic
    fun remapClockRingAlphaForGlass(alpha: Int): Int {
        val a = alpha.coerceIn(0, 255)
        if (a == 0) return 0
        if (a >= 255) return 255
        return if (a <= CLOCK_RING_SOURCE_ALPHA) {
            kotlin.math.round(a * CLOCK_RING_TARGET_ALPHA / CLOCK_RING_SOURCE_ALPHA.toFloat())
                .toInt()
                .coerceIn(0, CLOCK_RING_TARGET_ALPHA)
        } else {
            val t = (a - CLOCK_RING_SOURCE_ALPHA).toFloat() / (255 - CLOCK_RING_SOURCE_ALPHA)
            kotlin.math.round(CLOCK_RING_TARGET_ALPHA + t * (255 - CLOCK_RING_TARGET_ALPHA))
                .toInt()
                .coerceIn(CLOCK_RING_TARGET_ALPHA, 255)
        }
    }

    /**
     * Computes OriginOS `q3.a` rotation angles in degrees for the Clock vectors:
     * hour vector points down (`+180°`), minute and second-dot vectors point up (`0°`).
     */
    @JvmStatic
    fun computeClockHandAngles(hour24: Int, minute: Int, second: Int): ClockHandAngles {
        val hour12 = ((hour24 % 12) + 12) % 12
        val minNorm = ((minute % 60) + 60) % 60
        val secNorm = ((second % 60) + 60) % 60
        val hourDeg = ((hour12 * 30f + minNorm * 0.5f + 180f) % 360f + 360f) % 360f
        val minDeg = (minNorm * 6f) % 360f
        val secDeg = (secNorm * 6f) % 360f
        return ClockHandAngles(hourDeg, minDeg, secDeg)
    }

    @JvmStatic
    fun computeClockHandAnglesFromWallTime(
        wallTimeMs: Long,
        timeZone: java.util.TimeZone = java.util.TimeZone.getDefault()
    ): ClockHandAngles {
        val cal = java.util.Calendar.getInstance(timeZone)
        cal.timeInMillis = wallTimeMs
        return computeClockHandAngles(
            hour24 = cal.get(java.util.Calendar.HOUR_OF_DAY),
            minute = cal.get(java.util.Calendar.MINUTE),
            second = cal.get(java.util.Calendar.SECOND)
        )
    }

    @JvmStatic
    fun hasClockDisplaySecondChanged(capturedWallTimeMs: Long, nowWallTimeMs: Long): Boolean {
        if (capturedWallTimeMs <= 0L || nowWallTimeMs <= 0L) return false
        return (capturedWallTimeMs / 1000L) != (nowWallTimeMs / 1000L)
    }

    @JvmStatic
    fun computeLiftedTranslucentAlpha(
        alpha: Int,
        minPlateauAlpha: Int,
        forLiquidGlass: Boolean
    ): Int {
        val a = alpha.coerceIn(0, 255)
        if (a == 0) return 0
        if (a >= 255) return 255

        fun curve(v: Int): Int {
            val x = v / 255.0
            val lifted = if (forLiquidGlass) {
                (0.28 + 0.72 * Math.pow(x, 0.60)) * 255.0
            } else {
                (0.16 + 0.84 * Math.pow(x, 0.68)) * 255.0
            }
            return lifted.roundToInt().coerceIn(v, 255)
        }

        val mp = minPlateauAlpha.coerceIn(1, 255)
        return if (a < mp) {
            (a * curve(mp) / mp.toFloat()).roundToInt().coerceIn(0, 255)
        } else {
            curve(a)
        }
    }

    /**
     * Lifts interior low-`fillAlpha` (`0.10..0.40`) structural regions in SimpleIconThemeRes vectors
     * only when a genuine interior translucent plateau (>=20 interior pixels in `18..165`) is found,
     * keeping 1px anti-aliased edges of solid `1.0` shapes completely untouched.
     */
    @JvmStatic
    fun liftTranslucentVectorAlpha(
        pixels: IntArray,
        width: Int,
        height: Int,
        forLiquidGlass: Boolean
    ): Boolean {
        if (width <= 2 || height <= 2 || pixels.size < width * height) return false
        val count = width * height
        val rawA = IntArray(count) { (pixels[it] ushr 24) and 0xFF }

        val hist = IntArray(256)
        for (y in 1 until height - 1) {
            val row = y * width
            for (x in 1 until width - 1) {
                val a = rawA[row + x]
                if (a !in 18..165) continue

                var max3x3 = 0
                for (dy in -1..1) {
                    val nRow = (y + dy) * width
                    for (dx in -1..1) {
                        val na = rawA[nRow + x + dx]
                        if (na > max3x3) max3x3 = na
                    }
                }
                if (max3x3 > a + 4) continue

                var matchingCardinal = 0
                if (abs(rawA[row + x - 1] - a) <= 2) matchingCardinal++
                if (abs(rawA[row + x + 1] - a) <= 2) matchingCardinal++
                if (abs(rawA[row - width + x] - a) <= 2) matchingCardinal++
                if (abs(rawA[row + width + x] - a) <= 2) matchingCardinal++
                if (matchingCardinal >= 2) {
                    hist[a]++
                }
            }
        }

        val isPlateau = BooleanArray(256)
        var minPlateauA = Int.MAX_VALUE
        for (a in 18..165) {
            var sum = 0
            val lo = (a - 2).coerceAtLeast(18)
            val hi = (a + 2).coerceAtMost(165)
            for (k in lo..hi) {
                sum += hist[k]
            }
            if (sum >= 20) {
                isPlateau[a] = true
                if (a < minPlateauA) minPlateauA = a
            }
        }
        if (minPlateauA == Int.MAX_VALUE) return false

        for (y in 0 until height) {
            val row = y * width
            val y0 = (y - 1).coerceAtLeast(0)
            val y1 = (y + 1).coerceAtMost(height - 1)
            for (x in 0 until width) {
                val idx = row + x
                val a = rawA[idx]
                if (a == 0 || a >= 250) continue

                var max3x3 = 0
                val x0 = (x - 1).coerceAtLeast(0)
                val x1 = (x + 1).coerceAtMost(width - 1)
                for (ny in y0..y1) {
                    val nRow = ny * width
                    for (nx in x0..x1) {
                        val na = rawA[nRow + nx]
                        if (na > max3x3) max3x3 = na
                    }
                }
                if (max3x3 <= 190 || isPlateau[a]) {
                    val newA = computeLiftedTranslucentAlpha(a, minPlateauA, forLiquidGlass)
                    pixels[idx] = (newA shl 24) or (pixels[idx] and 0x00FFFFFF)
                }
            }
        }
        return true
    }

    @JvmStatic
    fun applyTonalRecessPixels(
        glyphPixels: IntArray,
        glyphWidth: Int,
        scPixels: IntArray,
        rectLeft: Int,
        rectTop: Int,
        rectWidth: Int,
        rectHeight: Int,
        recessAlpha: Int,
        glyphRgb: Int
    ) {
        if (glyphWidth <= 0 || rectWidth <= 0 || rectHeight <= 0) return
        if (scPixels.size < rectWidth * rectHeight) return
        val glyphHeight = glyphPixels.size / glyphWidth
        if (glyphHeight <= 0) return
        val cleanRgb = glyphRgb and 0x00FFFFFF
        val targetRecess = recessAlpha.coerceIn(0, 255)

        val lxStart = (-rectLeft).coerceAtLeast(0)
        val lxEnd = (glyphWidth - rectLeft).coerceAtMost(rectWidth)
        val lyStart = (-rectTop).coerceAtLeast(0)
        val lyEnd = (glyphHeight - rectTop).coerceAtMost(rectHeight)
        if (lxStart >= lxEnd || lyStart >= lyEnd) return

        for (ly in lyStart until lyEnd) {
            val scRow = ly * rectWidth
            val gRow = (rectTop + ly) * glyphWidth + rectLeft
            for (lx in lxStart until lxEnd) {
                val scA = (scPixels[scRow + lx] ushr 24) and 0xFF
                if (scA == 0) continue
                val gi = gRow + lx
                val mcA = (glyphPixels[gi] ushr 24) and 0xFF
                val t = scA / 255f
                val outA = if (mcA > 0) {
                    (mcA * (1f - t) + min(mcA, targetRecess) * t).roundToInt().coerceIn(0, 255)
                } else {
                    (targetRecess * t).roundToInt().coerceIn(0, 255)
                }
                glyphPixels[gi] = if (outA == 0) 0 else (outA shl 24) or cleanRgb
            }
        }
    }
}

enum class GlassSecondaryMode {
    PUNCH_OUT,
    TONAL_RECESS,
    TONAL_TRANSLUCENT,
    PRIMARY_GLYPH
}
