package io.github.originos.globalicons.xposed

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import io.github.originos.globalicons.config.ModuleConfig
import io.github.originos.globalicons.config.PaletteColors
import io.github.originos.globalicons.render.GlassSecondaryMode
import io.github.originos.globalicons.render.LiquidGlassColors
import io.github.originos.globalicons.render.LiquidGlassMath
import io.github.originos.globalicons.render.MonochromeMath
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Renders:
 * 1. OriginOS 7 Liquid Glass icon foreground glyphs (transparent interior for live hardware
 *    `com.spacesystem.materialsdk.Material` views in `com.bbk.launcher2`, or complete frosted
 *    specular glass cards for non-Launcher surfaces like Settings, Recents, and live preview).
 * 2. Multi-cell stretched / deform icons (`2x1`, `1x2`, `2x2` — e.g. Claude, Gemini, Calendar,
 *    and stretched system icons) in both Monochrome and Liquid Glass modes, preserving OriginOS 7's
 *    exact G2 superellipse alpha mask and pixel dimensions.
 */
object LiquidGlassRenderer {
    private const val FALLBACK_ICON_SIZE = 192
    private val DEFAULT_INSET_RECT = RectF(0f, 0f, 1f, 1f)

    // Invisible 1/255 alpha squircle anchor (RGB=0, A=1 -> <0.4% change, visually invisible).
    // Preserves the exact outer squircle silhouette for Launcher's alpha-scanning helpers
    // (VivoLauncherFloatingIconView.getMaskIconScale, folder/deform scaling) so app-close
    // animations never crop into the glyph or chop off icon corners!
    internal const val INVISIBLE_SQUIRCLE_ANCHOR_ARGB: Int = 0x01000000

    // Maps rendered bitmaps -> normalized [0..1] tight visible content rect for pixel-exact
    // hardware Material Liquid Glass region placement on ItemIcon / MorphItemIcon views.
    private val bitmapInsetMap: MutableMap<Bitmap, RectF> =
        Collections.synchronizedMap(WeakHashMap())
    private val spanInsetCache = ConcurrentHashMap<String, RectF>()

    fun clearInsetCaches() {
        spanInsetCache.clear()
    }

    fun registerContentInset(bitmap: Bitmap, spanX: Int, spanY: Int, normalizedInset: RectF) {
        val copy = RectF(normalizedInset)
        bitmapInsetMap[bitmap] = copy
        spanInsetCache["${spanX}x${spanY}"] = RectF(copy)
    }

    fun lookupContentInset(bitmap: Bitmap?, spanX: Int, spanY: Int): RectF {
        if (bitmap != null) {
            bitmapInsetMap[bitmap]?.let { return RectF(it) }
        }
        spanInsetCache["${spanX}x${spanY}"]?.let { return RectF(it) }
        return RectF(DEFAULT_INSET_RECT)
    }

    /**
     * Measures tight non-transparent bounding box of [maskSource] normalized to [0..1].
     */
    fun measureNormalizedMaskInset(maskSource: Bitmap?): RectF {
        if (maskSource == null || maskSource.isRecycled) return RectF(DEFAULT_INSET_RECT)
        val w = maskSource.width
        val h = maskSource.height
        if (w <= 0 || h <= 0) return RectF(DEFAULT_INSET_RECT)
        val rect = measureTightAlphaBounds(maskSource) ?: return RectF(DEFAULT_INSET_RECT)
        return RectF(
            (rect.left.toFloat() / w.toFloat()).coerceIn(0f, 0.45f),
            (rect.top.toFloat() / h.toFloat()).coerceIn(0f, 0.45f),
            (rect.right.toFloat() / w.toFloat()).coerceIn(0.55f, 1f),
            (rect.bottom.toFloat() / h.toFloat()).coerceIn(0.55f, 1f)
        )
    }

    /**
     * Renders a `SimpleIconThemeRes` multi-layer vector icon (`mc` + `sc`) in Liquid Glass mode.
     * - `CUTOUT` `sc` layers are punched out (`DST_OUT`) so live refracted glass shines through!
     * - `TONAL` `sc` layers are rendered as frosted semi-translucent glass depth (`secondaryGlyphColor`).
     * - `SOLID` `sc` layers are rendered at full crisp glyph luminance (`glyphColor`).
     */
    fun renderSimpleIconLiquidGlass(
        lightContext: Context,
        mcDrawable: Drawable?,
        scDrawable: Drawable?,
        glassColors: LiquidGlassColors,
        width: Int,
        height: Int,
        spanX: Int,
        spanY: Int,
        maskBitmap: Bitmap?,
        includeStaticGlassPlate: Boolean,
        cacheKey: String? = null
    ): Bitmap? {
        if (mcDrawable == null && scDrawable == null) return null
        val w = if (width > 0) width else FALLBACK_ICON_SIZE
        val h = if (height > 0) height else FALLBACK_ICON_SIZE

        val mcClone = mcDrawable?.let { MonochromeRenderer.cloneMutableDrawable(it, lightContext) }
        val scClone = scDrawable?.let { MonochromeRenderer.cloneMutableDrawable(it, lightContext) }

        val secondaryMode = if (mcClone != null && scClone != null) {
            val role = MonochromeRenderer.resolveScLayerRole(mcClone, scClone, cacheKey)
            LiquidGlassMath.resolveGlassSecondaryMode(role)
        } else {
            GlassSecondaryMode.PRIMARY_GLYPH
        }

        val glyphLayer = compositeSimpleGlassGlyphLayer(
            mcClone = mcClone,
            scClone = scClone,
            secondaryMode = secondaryMode,
            glassColors = glassColors,
            canvasWidth = w,
            canvasHeight = h,
            targetRect = Rect(0, 0, w, h)
        )

        val out = MonochromeRenderer.createSrgbBitmap(w, h)
        val outCanvas = Canvas(out)
        MonochromeRenderer.disableCanvasNightMode(outCanvas)

        if (includeStaticGlassPlate) {
            drawStaticLiquidGlassPlate(outCanvas, w, h, glassColors, maskBitmap)
        } else {
            outCanvas.drawColor(INVISIBLE_SQUIRCLE_ANCHOR_ARGB)
        }

        drawGlyphWithGlassDepth(outCanvas, glyphLayer, RectF(0f, 0f, w.toFloat(), h.toFloat()))
        glyphLayer.recycle()

        if (w == h && maskBitmap != null && !maskBitmap.isRecycled) {
            MonochromeRenderer.applySquircleMask(out, w, maskBitmap)
            registerContentInset(out, spanX, spanY, measureNormalizedMaskInset(maskBitmap))
        } else if (w == h) {
            MonochromeRenderer.applySquircleMask(out, w, null)
            registerContentInset(out, spanX, spanY, DEFAULT_INSET_RECT)
        } else {
            registerContentInset(out, spanX, spanY, DEFAULT_INSET_RECT)
        }
        return out
    }

    /**
     * Renders any 3rd-party or legacy icon in Liquid Glass mode.
     */
    fun renderAppLiquidGlass(
        lightContext: Context,
        srcDrawable: Drawable,
        glassColors: LiquidGlassColors,
        iconSize: Int,
        maskBitmap: Bitmap?,
        includeStaticGlassPlate: Boolean,
        packageName: String? = null
    ): Bitmap {
        val size = if (iconSize > 0) iconSize else FALLBACK_ICON_SIZE
        val glyphBitmap = MonochromeRenderer.extractForegroundGlyphBitmap(
            lightContext = lightContext,
            srcDrawable = srcDrawable,
            size = size,
            glyphColor = glassColors.glyphColor,
            packageName = packageName
        )

        val out = MonochromeRenderer.createSrgbBitmap(size, size)
        val canvas = Canvas(out)
        MonochromeRenderer.disableCanvasNightMode(canvas)

        if (includeStaticGlassPlate) {
            drawStaticLiquidGlassPlate(canvas, size, size, glassColors, maskBitmap)
        } else {
            canvas.drawColor(INVISIBLE_SQUIRCLE_ANCHOR_ARGB)
        }

        drawGlyphWithGlassDepth(canvas, glyphBitmap, RectF(0f, 0f, size.toFloat(), size.toFloat()))
        glyphBitmap.recycle()

        if (maskBitmap != null && !maskBitmap.isRecycled) {
            MonochromeRenderer.applySquircleMask(out, size, maskBitmap)
            registerContentInset(out, 1, 1, measureNormalizedMaskInset(maskBitmap))
        } else {
            MonochromeRenderer.applySquircleMask(out, size, null)
            registerContentInset(out, 1, 1, DEFAULT_INSET_RECT)
        }
        return out
    }

    /**
     * Converts a high-contrast black-background / white-foreground dynamic icon bitmap
     * (Calendar date or Clock dial) into a clean transparent-interior Liquid Glass glyph bitmap.
     */
    fun convertBlackWhiteDynamicToLiquidGlass(
        rawBlackWhite: Bitmap,
        glassColors: LiquidGlassColors,
        iconSize: Int,
        maskBitmap: Bitmap?,
        includeStaticGlassPlate: Boolean
    ): Bitmap {
        val size = if (iconSize > 0) iconSize else rawBlackWhite.width.coerceAtLeast(1)
        val scaled = if (rawBlackWhite.width == size && rawBlackWhite.height == size) {
            rawBlackWhite
        } else {
            Bitmap.createScaledBitmap(rawBlackWhite, size, size, true)
        }

        val pixels = IntArray(size * size)
        scaled.getPixels(pixels, 0, size, 0, 0, size, size)
        if (scaled !== rawBlackWhite) scaled.recycle()

        val glyphRgb = glassColors.glyphColor and 0x00FFFFFF
        val glyphAlpha = (glassColors.glyphColor ushr 24) and 0xFF
        val glyphPixels = IntArray(pixels.size)
        for (i in pixels.indices) {
            val px = pixels[i]
            val srcA = (px ushr 24) and 0xFF
            if (srcA == 0) {
                glyphPixels[i] = 0
            } else {
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                val lum = (r * 77 + g * 150 + b * 29) ushr 8
                val a = (lum * srcA * glyphAlpha) / (255 * 255)
                glyphPixels[i] = if (a <= 5) 0 else (a shl 24) or glyphRgb
            }
        }

        val glyphBitmap = MonochromeRenderer.createSrgbBitmap(size, size)
        glyphBitmap.setPixels(glyphPixels, 0, size, 0, 0, size, size)

        val out = MonochromeRenderer.createSrgbBitmap(size, size)
        val canvas = Canvas(out)
        MonochromeRenderer.disableCanvasNightMode(canvas)

        if (includeStaticGlassPlate) {
            drawStaticLiquidGlassPlate(canvas, size, size, glassColors, maskBitmap)
        } else {
            canvas.drawColor(INVISIBLE_SQUIRCLE_ANCHOR_ARGB)
        }
        drawGlyphWithGlassDepth(canvas, glyphBitmap, RectF(0f, 0f, size.toFloat(), size.toFloat()))
        glyphBitmap.recycle()

        if (maskBitmap != null && !maskBitmap.isRecycled) {
            MonochromeRenderer.applySquircleMask(out, size, maskBitmap)
            registerContentInset(out, 1, 1, measureNormalizedMaskInset(maskBitmap))
        } else {
            MonochromeRenderer.applySquircleMask(out, size, null)
            registerContentInset(out, 1, 1, DEFAULT_INSET_RECT)
        }
        return out
    }

    /**
     * Recolors an already-masked bitmap (e.g. `getRectIconByMask` fallback) to Liquid Glass.
     */
    fun recolorMaskedBitmapToLiquidGlass(
        src: Bitmap,
        glassColors: LiquidGlassColors,
        includeStaticGlassPlate: Boolean
    ): Bitmap {
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0) return src

        val srcPixels = IntArray(w * h)
        src.getPixels(srcPixels, 0, w, 0, 0, w, h)
        val extracted = MonochromeMath.rasterizeAndExtractTwoTone(
            pixels = srcPixels,
            width = w,
            height = h,
            backColor = 0xFF000000.toInt(),
            foreColor = 0xFFFFFFFF.toInt()
        ) ?: return src

        val glyphRgb = glassColors.glyphColor and 0x00FFFFFF
        val glyphAlpha = (glassColors.glyphColor ushr 24) and 0xFF
        val glyphPixels = IntArray(srcPixels.size)
        for (i in srcPixels.indices) {
            val maskA = (srcPixels[i] ushr 24) and 0xFF
            if (maskA == 0) {
                glyphPixels[i] = 0
            } else {
                val lum = (extracted[i] ushr 16) and 0xFF
                val a = (lum * maskA * glyphAlpha) / (255 * 255)
                glyphPixels[i] = if (a <= 5) 0 else (a shl 24) or glyphRgb
            }
        }

        val glyphBitmap = MonochromeRenderer.createSrgbBitmap(w, h)
        glyphBitmap.setPixels(glyphPixels, 0, w, 0, 0, w, h)

        val out = MonochromeRenderer.createSrgbBitmap(w, h)
        val canvas = Canvas(out)
        MonochromeRenderer.disableCanvasNightMode(canvas)

        if (includeStaticGlassPlate) {
            drawStaticLiquidGlassPlate(canvas, w, h, glassColors, src)
        } else {
            canvas.drawColor(INVISIBLE_SQUIRCLE_ANCHOR_ARGB)
        }
        drawGlyphWithGlassDepth(canvas, glyphBitmap, RectF(0f, 0f, w.toFloat(), h.toFloat()))
        glyphBitmap.recycle()

        clipToAlphaMask(out, src)
        registerContentInset(out, 1, 1, measureNormalizedMaskInset(src))
        return out
    }

    /**
     * Renders a multi-cell stretched / deform icon (`2x1`, `1x2`, `2x2` — e.g. Claude, Gemini,
     * Google Calendar, or stretched system icons) in **Monochrome** (`HYBRID` / `FULL_MONOCHROME`),
     * preserving [shapeSourceBitmap]'s exact OriginOS 7 G2 superellipse alpha mask and pixel bounds.
     */
    fun renderStretchedMonochrome(
        lightContext: Context,
        shapeSourceBitmap: Bitmap,
        srcDrawable: Drawable?,
        simpleMc: Drawable?,
        simpleSc: Drawable?,
        simpleCacheKey: String?,
        simpleMatchesSpan: Boolean,
        palette: PaletteColors,
        spanX: Int,
        spanY: Int,
        packageName: String? = null
    ): Bitmap {
        val w = shapeSourceBitmap.width.coerceAtLeast(1)
        val h = shapeSourceBitmap.height.coerceAtLeast(1)
        val backColor = ModuleConfig.ensureOpaqueAlpha(palette.backColor)
        val foreColor = ModuleConfig.ensureOpaqueAlpha(palette.foreColor)

        val tightBounds = measureTightAlphaBounds(shapeSourceBitmap) ?: Rect(0, 0, w, h)
        val out = MonochromeRenderer.createSrgbBitmap(w, h)
        val canvas = Canvas(out)
        MonochromeRenderer.disableCanvasNightMode(canvas)

        // Solid monochrome card plate in active palette background
        canvas.drawColor(backColor)

        if (simpleMc != null || simpleSc != null) {
            val vectorRect = if (simpleMatchesSpan) {
                tightBounds
            } else {
                val layout = LiquidGlassMath.computeStretchedGlyphLayout(
                    contentLeft = tightBounds.left.toFloat(),
                    contentTop = tightBounds.top.toFloat(),
                    contentWidth = tightBounds.width().toFloat(),
                    contentHeight = tightBounds.height().toFloat(),
                    spanX = spanX,
                    spanY = spanY
                )
                // SimpleIconThemeRes 1x1 vectors have ~18% built-in margin around glyph, so scale up slightly
                val boxSize = (layout.glyphSizePx * 1.44f).roundToInt()
                    .coerceAtMost(min(tightBounds.width(), tightBounds.height()))
                val left = tightBounds.left + (tightBounds.width() - boxSize) / 2
                val top = tightBounds.top + (tightBounds.height() - boxSize) / 2
                Rect(left, top, left + boxSize, top + boxSize)
            }
            val mcClone = simpleMc?.let { MonochromeRenderer.cloneMutableDrawable(it, lightContext) }
            val scClone = simpleSc?.let { MonochromeRenderer.cloneMutableDrawable(it, lightContext) }
            var scRole: io.github.originos.globalicons.render.ScLayerRole? = null
            val scColor = if (scClone != null) {
                if (mcClone == null) {
                    foreColor
                } else {
                    val role = MonochromeRenderer.resolveScLayerRole(mcClone, scClone, simpleCacheKey)
                    scRole = role
                    io.github.originos.globalicons.render.SimpleLayerClassifier.resolveSecondaryColor(
                        role,
                        backColor,
                        foreColor
                    )
                }
            } else {
                foreColor
            }
            if (mcClone != null) {
                MonochromeRenderer.drawTintedSimpleLayerWithLift(
                    canvas = canvas,
                    drawable = mcClone,
                    targetRect = vectorRect,
                    color = foreColor,
                    forLiquidGlass = false
                )
            }
            if (scClone != null) {
                if (scRole == null || scRole == io.github.originos.globalicons.render.ScLayerRole.SOLID) {
                    MonochromeRenderer.drawTintedSimpleLayerWithLift(
                        canvas = canvas,
                        drawable = scClone,
                        targetRect = vectorRect,
                        color = scColor,
                        forLiquidGlass = false
                    )
                } else {
                    drawTintedVectorLayerInRect(canvas, scClone, vectorRect, scColor)
                }
            }
        } else if (srcDrawable != null) {
            val layout = LiquidGlassMath.computeStretchedGlyphLayout(
                contentLeft = tightBounds.left.toFloat(),
                contentTop = tightBounds.top.toFloat(),
                contentWidth = tightBounds.width().toFloat(),
                contentHeight = tightBounds.height().toFloat(),
                spanX = spanX,
                spanY = spanY
            )
            val glyph = MonochromeRenderer.extractForegroundGlyphBitmap(
                lightContext = lightContext,
                srcDrawable = srcDrawable,
                size = layout.glyphSizePx,
                glyphColor = foreColor,
                packageName = packageName
            )
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(glyph, layout.offsetXPx, layout.offsetYPx, paint)
            glyph.recycle()
        } else {
            // Fallback: recolor pixels of shapeSourceBitmap directly
            val recolored = MonochromeRenderer.recolorMaskedBitmap(shapeSourceBitmap, palette)
            out.recycle()
            return recolored
        }

        clipToAlphaMask(out, shapeSourceBitmap)
        return out
    }

    /**
     * Renders a multi-cell stretched / deform icon (`2x1`, `1x2`, `2x2`) in **Liquid Glass** mode.
     * In Launcher (`includeStaticGlassPlate = false`), the glass interior is transparent so
     * OriginOS 7's real hardware GPU `Material` Liquid Glass shines cleanly behind the stretched
     * card while the crisp luminous glyph floats centered on top.
     */
    fun renderStretchedLiquidGlass(
        lightContext: Context,
        shapeSourceBitmap: Bitmap,
        srcDrawable: Drawable?,
        simpleMc: Drawable?,
        simpleSc: Drawable?,
        simpleCacheKey: String?,
        simpleMatchesSpan: Boolean,
        glassColors: LiquidGlassColors,
        spanX: Int,
        spanY: Int,
        includeStaticGlassPlate: Boolean,
        packageName: String? = null
    ): Bitmap {
        val w = shapeSourceBitmap.width.coerceAtLeast(1)
        val h = shapeSourceBitmap.height.coerceAtLeast(1)
        val tightBounds = measureTightAlphaBounds(shapeSourceBitmap) ?: Rect(0, 0, w, h)
        val normalizedInset = RectF(
            tightBounds.left.toFloat() / w.toFloat(),
            tightBounds.top.toFloat() / h.toFloat(),
            tightBounds.right.toFloat() / w.toFloat(),
            tightBounds.bottom.toFloat() / h.toFloat()
        )

        val out = MonochromeRenderer.createSrgbBitmap(w, h)
        val canvas = Canvas(out)
        MonochromeRenderer.disableCanvasNightMode(canvas)

        if (includeStaticGlassPlate) {
            drawStaticLiquidGlassPlate(canvas, w, h, glassColors, shapeSourceBitmap)
        } else {
            canvas.drawColor(INVISIBLE_SQUIRCLE_ANCHOR_ARGB)
        }

        if (simpleMc != null || simpleSc != null) {
            val vectorRect = if (simpleMatchesSpan) {
                tightBounds
            } else {
                val layout = LiquidGlassMath.computeStretchedGlyphLayout(
                    contentLeft = tightBounds.left.toFloat(),
                    contentTop = tightBounds.top.toFloat(),
                    contentWidth = tightBounds.width().toFloat(),
                    contentHeight = tightBounds.height().toFloat(),
                    spanX = spanX,
                    spanY = spanY
                )
                val boxSize = (layout.glyphSizePx * 1.44f).roundToInt()
                    .coerceAtMost(min(tightBounds.width(), tightBounds.height()))
                val left = tightBounds.left + (tightBounds.width() - boxSize) / 2
                val top = tightBounds.top + (tightBounds.height() - boxSize) / 2
                Rect(left, top, left + boxSize, top + boxSize)
            }
            val mcClone = simpleMc?.let { MonochromeRenderer.cloneMutableDrawable(it, lightContext) }
            val scClone = simpleSc?.let { MonochromeRenderer.cloneMutableDrawable(it, lightContext) }
            val secondaryMode = if (mcClone != null && scClone != null) {
                val role = MonochromeRenderer.resolveScLayerRole(mcClone, scClone, simpleCacheKey)
                LiquidGlassMath.resolveGlassSecondaryMode(role)
            } else {
                GlassSecondaryMode.PRIMARY_GLYPH
            }
            val glyphLayer = compositeSimpleGlassGlyphLayer(
                mcClone = mcClone,
                scClone = scClone,
                secondaryMode = secondaryMode,
                glassColors = glassColors,
                canvasWidth = w,
                canvasHeight = h,
                targetRect = vectorRect
            )
            try {
                drawGlyphWithGlassDepth(canvas, glyphLayer, RectF(0f, 0f, w.toFloat(), h.toFloat()))
            } finally {
                glyphLayer.recycle()
            }
        } else if (srcDrawable != null) {
            val layout = LiquidGlassMath.computeStretchedGlyphLayout(
                contentLeft = tightBounds.left.toFloat(),
                contentTop = tightBounds.top.toFloat(),
                contentWidth = tightBounds.width().toFloat(),
                contentHeight = tightBounds.height().toFloat(),
                spanX = spanX,
                spanY = spanY
            )
            val glyph = MonochromeRenderer.extractForegroundGlyphBitmap(
                lightContext = lightContext,
                srcDrawable = srcDrawable,
                size = layout.glyphSizePx,
                glyphColor = glassColors.glyphColor,
                packageName = packageName
            )
            val dstRect = RectF(
                layout.offsetXPx,
                layout.offsetYPx,
                layout.offsetXPx + layout.glyphSizePx,
                layout.offsetYPx + layout.glyphSizePx
            )
            drawGlyphWithGlassDepth(canvas, glyph, dstRect)
            glyph.recycle()
        }

        clipToAlphaMask(out, shapeSourceBitmap)
        registerContentInset(out, spanX, spanY, normalizedInset)
        return out
    }

    /**
     * High-fidelity software Liquid Glass card used on surfaces without live GPU backdrop blur
     * (Settings App Manager, Recents, SystemUI, and MainActivity Live Preview).
     */
    fun drawStaticLiquidGlassPlate(
        canvas: Canvas,
        width: Int,
        height: Int,
        glassColors: LiquidGlassColors,
        maskSource: Bitmap?
    ) {
        val w = width.toFloat()
        val h = height.toFloat()
        val bounds = measureTightAlphaBounds(maskSource)?.let { RectF(it) } ?: RectF(0f, 0f, w, h)
        val radius = min(bounds.width(), bounds.height()) * 0.24f

        val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                bounds.left, bounds.top, bounds.right, bounds.bottom,
                glassColors.staticPlateTopArgb,
                glassColors.staticPlateBottomArgb,
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRoundRect(bounds, radius, radius, basePaint)

        // Subtle inner top-left liquid specular sheen
        val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                bounds.left + bounds.width() * 0.22f,
                bounds.top + bounds.height() * 0.16f,
                min(bounds.width(), bounds.height()) * 0.85f,
                intArrayOf(0x45FFFFFF, 0x12FFFFFF, 0x00FFFFFF),
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRoundRect(bounds, radius, radius, sheenPaint)

        // Specular diagonal glass rim matching OriginOS 7 VivoLightGeometry
        val strokeW = (min(bounds.width(), bounds.height()) * 0.022f).coerceIn(1.8f, 4.5f)
        drawSpecularGlassRim(canvas, bounds, radius, strokeW, glassColors.strokeLightColor)
    }

    /**
     * Opaque frosted Liquid Glass fallback card for standalone `IconWindow` snapshots when BOTH
     * live RAM and disk `PixelCopy` caches are cold (e.g., first launch right after install or
     * wallpaper change).
     *
     * Must remain fully opaque (`alpha = 255`) inside the rounded card with a restrained rim so
     * OriginOS `IconControllerUtils.createClampedBitmap2` (which clamps top/bottom border rows
     * behind `origBmp` during portrait-to-icon morphs) never creates horizontal white-stripe seams.
     */
    fun drawIconWindowFallbackTile(
        canvas: Canvas,
        bounds: RectF,
        cornerRadius: Float,
        glassColors: LiquidGlassColors
    ) {
        val minor = min(bounds.width(), bounds.height()).coerceAtLeast(1f)
        val radius = cornerRadius.coerceIn(0f, minor * 0.50f)

        val topOpaque = (0xFF shl 24) or (glassColors.staticPlateTopArgb and 0x00FFFFFF)
        val bottomOpaque = (0xFF shl 24) or (glassColors.staticPlateBottomArgb and 0x00FFFFFF)
        val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                bounds.left, bounds.top, bounds.right, bounds.bottom,
                topOpaque,
                bottomOpaque,
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRoundRect(bounds, radius, radius, basePaint)

        val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                bounds.left + bounds.width() * 0.24f,
                bounds.top + bounds.height() * 0.18f,
                minor * 0.85f,
                intArrayOf(0x28FFFFFF, 0x0AFFFFFF, 0x00FFFFFF),
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRoundRect(bounds, radius, radius, sheenPaint)

        val strokeW = (minor * 0.018f).coerceIn(1.5f, 2.5f)
        drawSoftSpecularGlassRim(canvas, bounds, radius, strokeW, glassColors.strokeLightColor)
    }

    /**
     * Lightweight translucent software Liquid Glass fallback tile drawn behind folder internal
     * glyphs whenever a live `PixelCopy` GPU snapshot is not yet cached (cold cache).
     */
    fun drawTranslucentGlassTile(
        canvas: Canvas,
        bounds: RectF,
        cornerRadius: Float,
        glassColors: LiquidGlassColors
    ) {
        val minor = min(bounds.width(), bounds.height()).coerceAtLeast(1f)
        val radius = cornerRadius.coerceIn(0f, minor * 0.50f)

        val baseFillArgb = if (glassColors.isClearWhite) {
            0x28DCE6F2
        } else {
            val alpha = (glassColors.glassTintOpacity * 0.65f * 255f).roundToInt().coerceIn(32, 118)
            (alpha shl 24) or (glassColors.glassTintRgb and 0x00FFFFFF)
        }
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = baseFillArgb
        }
        canvas.drawRoundRect(bounds, radius, radius, fillPaint)

        val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                bounds.left + bounds.width() * 0.22f,
                bounds.top + bounds.height() * 0.16f,
                minor * 0.85f,
                intArrayOf(0x26FFFFFF, 0x08FFFFFF, 0x00FFFFFF),
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRoundRect(bounds, radius, radius, sheenPaint)

        val strokeW = (minor * 0.022f).coerceIn(1.6f, 3.0f)
        drawSoftSpecularGlassRim(canvas, bounds, radius, strokeW, glassColors.strokeLightColor)
    }

    private fun drawSoftSpecularGlassRim(
        canvas: Canvas,
        bounds: RectF,
        cornerRadius: Float,
        strokeWidth: Float,
        strokeLightColor: Int
    ) {
        val inset = strokeWidth / 2f
        val strokeRect = RectF(
            bounds.left + inset,
            bounds.top + inset,
            bounds.right - inset,
            bounds.bottom - inset
        )
        val rimRgb = strokeLightColor and 0x00FFFFFF
        val rimStrong = (0x7A shl 24) or rimRgb
        val rimSoft = (0x1E shl 24) or rimRgb
        val rimMid = (0x54 shl 24) or rimRgb
        val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            this.strokeWidth = strokeWidth
            shader = LinearGradient(
                strokeRect.left, strokeRect.top, strokeRect.right, strokeRect.bottom,
                intArrayOf(rimStrong, rimSoft, rimSoft, rimMid),
                floatArrayOf(0f, 0.36f, 0.66f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        val innerR = (cornerRadius - inset).coerceAtLeast(0f)
        canvas.drawRoundRect(strokeRect, innerR, innerR, rimPaint)
    }

    private fun drawSpecularGlassRim(
        canvas: Canvas,
        bounds: RectF,
        cornerRadius: Float,
        strokeWidth: Float,
        strokeLightColor: Int
    ) {
        val inset = strokeWidth / 2f
        val strokeRect = RectF(
            bounds.left + inset,
            bounds.top + inset,
            bounds.right - inset,
            bounds.bottom - inset
        )
        val rimRgb = strokeLightColor and 0x00FFFFFF
        val rimStrong = (0xD8 shl 24) or rimRgb
        val rimSoft = (0x2E shl 24) or rimRgb
        val rimMid = (0x9C shl 24) or rimRgb
        val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            this.strokeWidth = strokeWidth
            shader = LinearGradient(
                strokeRect.left, strokeRect.top, strokeRect.right, strokeRect.bottom,
                intArrayOf(rimStrong, rimSoft, rimSoft, rimMid),
                floatArrayOf(0f, 0.36f, 0.66f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        val innerR = (cornerRadius - inset).coerceAtLeast(0f)
        canvas.drawRoundRect(strokeRect, innerR, innerR, rimPaint)
    }

    /**
     * Draws [glyphBitmap] with a delicate optical depth shadow so white/light glass glyphs
     * stay razor-sharp even on bright snowy or white wallpapers.
     */
    private fun drawGlyphWithGlassDepth(canvas: Canvas, glyphBitmap: Bitmap, dstRect: RectF) {
        val minor = min(dstRect.width(), dstRect.height()).coerceAtLeast(1f)
        val blurRadius = (minor * 0.025f).coerceIn(1.5f, 6f)
        val shadowOffsetY = (minor * 0.012f).coerceIn(1f, 3f)

        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = PorterDuffColorFilter(0x36000000, PorterDuff.Mode.SRC_IN)
            maskFilter = BlurMaskFilter(blurRadius, BlurMaskFilter.Blur.NORMAL)
        }
        val shadowDst = RectF(
            dstRect.left,
            dstRect.top + shadowOffsetY,
            dstRect.right,
            dstRect.bottom + shadowOffsetY
        )
        canvas.drawBitmap(glyphBitmap, null, shadowDst, shadowPaint)

        val mainPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(glyphBitmap, null, dstRect, mainPaint)
    }

    private fun compositeSimpleGlassGlyphLayer(
        mcClone: Drawable?,
        scClone: Drawable?,
        secondaryMode: GlassSecondaryMode,
        glassColors: LiquidGlassColors,
        canvasWidth: Int,
        canvasHeight: Int,
        targetRect: Rect
    ): Bitmap {
        val glyphLayer = MonochromeRenderer.createSrgbBitmap(canvasWidth, canvasHeight)
        val glyphCanvas = Canvas(glyphLayer)
        MonochromeRenderer.disableCanvasNightMode(glyphCanvas)

        if (mcClone != null) {
            MonochromeRenderer.drawTintedSimpleLayerWithLift(
                canvas = glyphCanvas,
                drawable = mcClone,
                targetRect = targetRect,
                color = glassColors.glyphColor,
                forLiquidGlass = true
            )
        }
        if (scClone != null) {
            when (secondaryMode) {
                GlassSecondaryMode.PUNCH_OUT -> {
                    val cutLayer = MonochromeRenderer.createSrgbBitmap(canvasWidth, canvasHeight)
                    try {
                        val cutCanvas = Canvas(cutLayer)
                        MonochromeRenderer.disableCanvasNightMode(cutCanvas)
                        drawTintedVectorLayerInRect(cutCanvas, scClone, targetRect, Color.WHITE)
                        val cutPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
                        }
                        glyphCanvas.drawBitmap(cutLayer, 0f, 0f, cutPaint)
                    } finally {
                        cutLayer.recycle()
                    }
                }
                GlassSecondaryMode.TONAL_RECESS -> {
                    val rw = targetRect.width().coerceAtLeast(1)
                    val rh = targetRect.height().coerceAtLeast(1)
                    val scBmp = MonochromeRenderer.createSrgbBitmap(rw, rh)
                    try {
                        val scCanvas = Canvas(scBmp)
                        MonochromeRenderer.disableCanvasNightMode(scCanvas)
                        drawTintedVectorLayerInRect(scCanvas, scClone, Rect(0, 0, rw, rh), Color.WHITE)
                        val scPixels = IntArray(rw * rh)
                        scBmp.getPixels(scPixels, 0, rw, 0, 0, rw, rh)
                        LiquidGlassMath.liftTranslucentVectorAlpha(scPixels, rw, rh, forLiquidGlass = true)

                        val glyphPixels = IntArray(canvasWidth * canvasHeight)
                        glyphLayer.getPixels(glyphPixels, 0, canvasWidth, 0, 0, canvasWidth, canvasHeight)
                        LiquidGlassMath.applyTonalRecessPixels(
                            glyphPixels = glyphPixels,
                            glyphWidth = canvasWidth,
                            scPixels = scPixels,
                            rectLeft = targetRect.left,
                            rectTop = targetRect.top,
                            rectWidth = rw,
                            rectHeight = rh,
                            recessAlpha = Color.alpha(glassColors.secondaryGlyphColor),
                            glyphRgb = glassColors.glyphColor
                        )
                        glyphLayer.setPixels(glyphPixels, 0, canvasWidth, 0, 0, canvasWidth, canvasHeight)
                    } finally {
                        scBmp.recycle()
                    }
                }
                GlassSecondaryMode.TONAL_TRANSLUCENT -> {
                    drawTintedVectorLayerInRect(glyphCanvas, scClone, targetRect, glassColors.secondaryGlyphColor)
                }
                GlassSecondaryMode.PRIMARY_GLYPH -> {
                    MonochromeRenderer.drawTintedSimpleLayerWithLift(
                        canvas = glyphCanvas,
                        drawable = scClone,
                        targetRect = targetRect,
                        color = glassColors.glyphColor,
                        forLiquidGlass = true
                    )
                }
            }
        }
        return glyphLayer
    }

    private fun drawTintedVectorLayer(
        canvas: Canvas,
        drawable: Drawable,
        width: Int,
        height: Int,
        color: Int
    ) {
        drawTintedVectorLayerInRect(canvas, drawable, Rect(0, 0, width, height), color)
    }

    private fun drawTintedVectorLayerInRect(
        canvas: Canvas,
        drawable: Drawable,
        bounds: Rect,
        color: Int
    ) {
        drawable.colorFilter = null
        drawable.setTintMode(PorterDuff.Mode.SRC_IN)
        drawable.setTint(color)
        drawable.bounds = bounds
        drawable.draw(canvas)
    }

    private fun clipToAlphaMask(target: Bitmap, maskBitmap: Bitmap) {
        val canvas = Canvas(target)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        }
        canvas.drawBitmap(maskBitmap, null, Rect(0, 0, target.width, target.height), paint)
    }

    private fun measureTightAlphaBounds(bitmap: Bitmap?): Rect? {
        if (bitmap == null || bitmap.isRecycled) return null
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return null
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        var minX = w
        var minY = h
        var maxX = -1
        var maxY = -1
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val a = (pixels[row + x] ushr 24) and 0xFF
                if (a >= 16) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        if (maxX < minX || maxY < minY) return null
        return Rect(minX, minY, maxX + 1, maxY + 1)
    }
}
