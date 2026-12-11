package io.github.originos.globalicons.xposed

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.BlendModeColorFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.InsetDrawable
import de.robv.android.xposed.XposedBridge
import io.github.originos.globalicons.config.ModuleConfig
import io.github.originos.globalicons.config.PaletteColors
import io.github.originos.globalicons.render.LiquidGlassMath
import io.github.originos.globalicons.render.MonochromeMath
import io.github.originos.globalicons.render.ScLayerRole
import io.github.originos.globalicons.render.SimpleLayerClassifier
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

object MonochromeRenderer {
    private const val TAG = "OGIcons"
    private const val FALLBACK_ICON_SIZE = 192
    private const val MAX_ROLE_CACHE_SIZE = 512

    private data class IrmBorderReflection(
        val addIconBorderMethod: Method?,
        val isAlienRadiusMethod: Method?,
        val isOpenThemeMethod: Method?,
        val mStandardShapeField: Field?
    )

    private class FieldHolder(val field: Field?)

    private val reflectionLock = Any()

    @Volatile
    private var factoryResolved = false
    private var factoryCtor: Constructor<*>? = null
    private var factoryWrapMethod: Method? = null

    private val irmReflectionCache = ConcurrentHashMap<Class<*>, IrmBorderReflection>()
    private val maskBitmapFieldCache = ConcurrentHashMap<Class<*>, FieldHolder>()
    private val scRoleCache = ConcurrentHashMap<String, ScLayerRole>()
    private val nativeApkMonoPresentCache = ConcurrentHashMap<String, Boolean>()

    @Volatile
    private var canvasSetNightModeResolved = false
    private var canvasSetNightModeMethod: Method? = null

    fun clearSimpleRoleCache() {
        scRoleCache.clear()
        nativeApkMonoPresentCache.clear()
    }

    /**
     * Resolves an app's genuine APK `<monochrome>` adaptive icon drawable directly via
     * `PackageManager.getResourcesForApplication`, bypassing Vivo's `/system/etc/theme/style/`
     * flat colorful PNG overrides (e.g. `com.android.chrome.png`) that otherwise hide the app's
     * crisp Material You monochrome vector layer.
     */
    internal fun resolveNativeApkMonochromeDrawable(
        lightContext: Context,
        packageName: String?
    ): Drawable? {
        if (packageName.isNullOrEmpty()) return null
        if (nativeApkMonoPresentCache[packageName] == false) return null
        return try {
            val pm = lightContext.packageManager
            val appInfo = pm.getApplicationInfo(packageName, 0)
            if (appInfo.icon == 0) {
                nativeApkMonoPresentCache[packageName] = false
                return null
            }
            val appRes = pm.getResourcesForApplication(appInfo)
            val dpi = lightContext.resources.displayMetrics.densityDpi
            val raw = try {
                appRes.getDrawableForDensity(appInfo.icon, dpi, null)
            } catch (_: Throwable) {
                appRes.getDrawable(appInfo.icon, null)
            }
            val mono = (raw as? AdaptiveIconDrawable)?.monochrome
            if (nativeApkMonoPresentCache.size >= MAX_ROLE_CACHE_SIZE) {
                nativeApkMonoPresentCache.clear()
            }
            nativeApkMonoPresentCache[packageName] = (mono != null)
            mono
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Composites OriginOS SimpleIconThemeRes vector layers (bg, mc, sc) into a clean,
     * unified monochrome bitmap matching the active [palette] without foreign accent hues.
     *
     * Automatically classifies the secondary layer [scDrawable] via [SimpleLayerClassifier]:
     * - [ScLayerRole.CUTOUT] (strictly enclosed in mc, e.g. Calculator '=', Settings inner ring) -> backColor
     * - [ScLayerRole.TONAL] (overlapping/touching mc, e.g. Gallery, Messages, Notes, Themes) -> 52% tonal blend
     * - [ScLayerRole.SOLID] (separated from mc, e.g. Camera inner ring, Contacts shoulders, Recorder dot) -> foreColor
     */
    fun renderSimpleIconMonochrome(
        irm: Any?,
        lightContext: Context,
        bgDrawable: Drawable?,
        mcDrawable: Drawable?,
        scDrawable: Drawable?,
        palette: PaletteColors,
        width: Int,
        height: Int,
        isAlienMode: Boolean,
        applySquircleMaskAndBorder: Boolean,
        maskBitmap: Bitmap?,
        firstTemplate: Any?,
        addBorder: Boolean,
        cacheKey: String? = null
    ): Bitmap? {
        if (mcDrawable == null && scDrawable == null) return null

        val w = if (width > 0) width else FALLBACK_ICON_SIZE
        val h = if (height > 0) height else FALLBACK_ICON_SIZE
        val backColor = ModuleConfig.ensureOpaqueAlpha(palette.backColor)
        val foreColor = ModuleConfig.ensureOpaqueAlpha(palette.foreColor)

        val mcClone = mcDrawable?.let { cloneMutableDrawable(it, lightContext) }
        val scClone = scDrawable?.let { cloneMutableDrawable(it, lightContext) }
        val bgClone = bgDrawable?.let { cloneMutableDrawable(it, lightContext) }

        var scRole: ScLayerRole? = null
        val scColor = if (scClone != null) {
            if (mcClone == null) {
                foreColor
            } else {
                val role = resolveScLayerRole(mcClone, scClone, cacheKey)
                scRole = role
                SimpleLayerClassifier.resolveSecondaryColor(role, backColor, foreColor)
            }
        } else {
            foreColor
        }

        val out = createSrgbBitmap(w, h)
        val canvas = Canvas(out)
        disableCanvasNightMode(canvas)

        val useSquircleCanvasFill = applySquircleMaskAndBorder && !isAlienMode && w == h
        if (useSquircleCanvasFill || bgClone == null) {
            canvas.drawColor(backColor)
        } else {
            drawTintedLayer(canvas, bgClone, w, h, backColor)
        }

        if (mcClone != null) {
            drawTintedSimpleLayerWithLift(
                canvas = canvas,
                drawable = mcClone,
                targetRect = Rect(0, 0, w, h),
                color = foreColor,
                forLiquidGlass = false
            )
        }
        if (scClone != null) {
            if (scRole == null || scRole == ScLayerRole.SOLID) {
                drawTintedSimpleLayerWithLift(
                    canvas = canvas,
                    drawable = scClone,
                    targetRect = Rect(0, 0, w, h),
                    color = scColor,
                    forLiquidGlass = false
                )
            } else {
                drawTintedLayer(canvas, scClone, w, h, scColor)
            }
        }

        if (useSquircleCanvasFill) {
            applySquircleMask(out, w, maskBitmap)
            return applyBorderIfNeeded(irm, out, firstTemplate, addBorder)
        }
        return out
    }

    internal fun resolveScLayerRole(
        mcDrawable: Drawable,
        scDrawable: Drawable,
        cacheKey: String?
    ): ScLayerRole {
        if (!cacheKey.isNullOrEmpty()) {
            scRoleCache[cacheKey]?.let { return it }
        }
        val grid = SimpleLayerClassifier.ANALYSIS_GRID_SIZE
        val mcAlpha = rasterizeAlphaGrid(mcDrawable, grid)
        val scAlpha = rasterizeAlphaGrid(scDrawable, grid)
        val role = SimpleLayerClassifier.classifyScLayer(mcAlpha, scAlpha, grid, grid)
        if (!cacheKey.isNullOrEmpty()) {
            if (scRoleCache.size >= MAX_ROLE_CACHE_SIZE) {
                scRoleCache.clear()
            }
            scRoleCache[cacheKey] = role
        }
        return role
    }

    private fun rasterizeAlphaGrid(drawable: Drawable, gridSize: Int): ByteArray {
        val bmp = Bitmap.createBitmap(gridSize, gridSize, Bitmap.Config.ARGB_8888)
        return try {
            val c = Canvas(bmp)
            disableCanvasNightMode(c)
            drawable.setTintList(null)
            drawable.colorFilter = null
            drawable.setBounds(0, 0, gridSize, gridSize)
            drawable.draw(c)
            val pixels = IntArray(gridSize * gridSize)
            bmp.getPixels(pixels, 0, gridSize, 0, 0, gridSize, gridSize)
            ByteArray(pixels.size) { i -> ((pixels[i] ushr 24) and 0xFF).toByte() }
        } catch (_: Throwable) {
            ByteArray(gridSize * gridSize)
        } finally {
            bmp.recycle()
        }
    }

    internal fun drawTintedSimpleLayerWithLift(
        canvas: Canvas,
        drawable: Drawable,
        targetRect: Rect,
        color: Int,
        forLiquidGlass: Boolean
    ) {
        val rw = targetRect.width().coerceAtLeast(1)
        val rh = targetRect.height().coerceAtLeast(1)
        val bmp = createSrgbBitmap(rw, rh)
        try {
            val c = Canvas(bmp)
            disableCanvasNightMode(c)
            drawable.colorFilter = null
            drawable.setTintMode(PorterDuff.Mode.SRC_IN)
            drawable.setTint(Color.WHITE)
            drawable.setBounds(0, 0, rw, rh)
            drawable.draw(c)

            val pixels = IntArray(rw * rh)
            bmp.getPixels(pixels, 0, rw, 0, 0, rw, rh)
            LiquidGlassMath.liftTranslucentVectorAlpha(pixels, rw, rh, forLiquidGlass)

            val tintA = Color.alpha(color)
            val rgb = color and 0x00FFFFFF
            for (i in pixels.indices) {
                val a = (pixels[i] ushr 24) and 0xFF
                val outA = (a * tintA) / 255
                pixels[i] = if (outA == 0) 0 else (outA shl 24) or rgb
            }
            bmp.setPixels(pixels, 0, rw, 0, 0, rw, rh)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(bmp, targetRect.left.toFloat(), targetRect.top.toFloat(), paint)
        } finally {
            bmp.recycle()
        }
    }

    private fun drawTintedLayer(
        canvas: Canvas,
        drawable: Drawable,
        width: Int,
        height: Int,
        color: Int
    ) {
        drawable.colorFilter = null
        drawable.setTintMode(PorterDuff.Mode.SRC_IN)
        drawable.setTint(color)
        drawable.setBounds(0, 0, width, height)
        drawable.draw(canvas)
    }

    internal fun disableCanvasNightMode(canvas: Canvas) {
        if (!canvasSetNightModeResolved) {
            synchronized(reflectionLock) {
                if (!canvasSetNightModeResolved) {
                    canvasSetNightModeMethod = try {
                        Canvas::class.java.getMethod("setNightMode", Int::class.javaPrimitiveType)
                    } catch (_: Throwable) {
                        null
                    }
                    canvasSetNightModeResolved = true
                }
            }
        }
        try {
            canvasSetNightModeMethod?.invoke(canvas, 0)
        } catch (_: Throwable) {
        }
    }

    fun renderMonochrome(
        irm: Any?,
        lightContext: Context,
        srcDrawable: Drawable,
        palette: PaletteColors,
        iconSize: Int,
        maskBitmap: Bitmap?,
        firstTemplate: Any?,
        addBorder: Boolean,
        packageName: String? = null
    ): Bitmap? {
        val size = if (iconSize > 0) iconSize else FALLBACK_ICON_SIZE
        val backColor = ModuleConfig.ensureOpaqueAlpha(palette.backColor)
        val foreColor = ModuleConfig.ensureOpaqueAlpha(palette.foreColor)

        val out = createSrgbBitmap(size, size)
        val canvas = Canvas(out)
        canvas.drawColor(backColor)

        var drewForeground = false

        val nativeMono = (srcDrawable as? AdaptiveIconDrawable)?.monochrome
            ?: resolveNativeApkMonochromeDrawable(lightContext, packageName)

        if (nativeMono != null) {
            // Branch A: Official Adaptive icon WITH <monochrome> (including bypassing Vivo theme PNG overrides)
            val mono = cloneMutableDrawable(nativeMono, lightContext)
            mono.setBounds(0, 0, size, size)
            mono.colorFilter = BlendModeColorFilter(foreColor, BlendMode.SRC_IN)
            val save = canvas.save()
            val scale = MonochromeMath.ADAPTIVE_MONOCHROME_DRAW_SCALE
            val half = size / 2.0f
            canvas.scale(scale, scale, half, half)
            mono.draw(canvas)
            canvas.restoreToCount(save)
            drewForeground = true
        } else if (srcDrawable is AdaptiveIconDrawable) {
            // Branch B: Adaptive icon WITHOUT <monochrome>
            drewForeground = drawViaMonochromeIconFactory(
                canvas,
                srcDrawable,
                size,
                foreColor,
                lightContext.classLoader
            )
        } else {
            // Branch C: Legacy non-adaptive icon
            val extraInset = AdaptiveIconDrawable.getExtraInsetFraction()
            val legacyScale = MonochromeMath.computeLegacyIconScale(extraInset)
            val insets = MonochromeMath.computeSquareInsets(
                srcDrawable.intrinsicWidth,
                srcDrawable.intrinsicHeight,
                legacyScale
            )
            val fg = InsetDrawable(srcDrawable, insets[0], insets[1], insets[0], insets[1])
            val wrappedAdaptive = AdaptiveIconDrawable(ColorDrawable(Color.WHITE), fg)
            drewForeground = drawViaMonochromeIconFactory(
                canvas,
                wrappedAdaptive,
                size,
                foreColor,
                lightContext.classLoader
            )
        }

        // Branch D: Safety fallback if reflection fails or factory output is degenerate
        if (!drewForeground || isBitmapOutputDegenerate(out, size)) {
            val extracted = renderFallbackTwoTone(srcDrawable, size, backColor, foreColor)
            if (extracted != null) {
                out.setPixels(extracted, 0, size, 0, 0, size, size)
            } else if (!drewForeground) {
                canvas.drawColor(backColor)
            }
        }

        applySquircleMask(out, size, maskBitmap)
        return applyBorderIfNeeded(irm, out, firstTemplate, addBorder)
    }

    fun applyMaskAndBorder(
        irm: Any?,
        bitmap: Bitmap,
        iconSize: Int,
        maskBitmap: Bitmap?,
        firstTemplate: Any?,
        addBorder: Boolean
    ): Bitmap {
        val size = if (iconSize > 0) iconSize else bitmap.width.coerceAtLeast(1)
        val mutable = if (bitmap.isMutable && bitmap.config == Bitmap.Config.ARGB_8888 && bitmap.width == size && bitmap.height == size) {
            bitmap
        } else {
            val out = createSrgbBitmap(size, size)
            val c = Canvas(out)
            val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            c.drawBitmap(bitmap, null, Rect(0, 0, size, size), p)
            out
        }

        applySquircleMask(mutable, size, maskBitmap)
        return applyBorderIfNeeded(irm, mutable, firstTemplate, addBorder)
    }

    fun recolorMaskedBitmap(src: Bitmap, palette: PaletteColors): Bitmap {
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0) return src
        val backColor = ModuleConfig.ensureOpaqueAlpha(palette.backColor)
        val foreColor = ModuleConfig.ensureOpaqueAlpha(palette.foreColor)

        val srcPixels = IntArray(w * h)
        src.getPixels(srcPixels, 0, w, 0, 0, w, h)
        val extracted = MonochromeMath.rasterizeAndExtractTwoTone(srcPixels, w, h, backColor, foreColor)
            ?: return src

        val outPixels = IntArray(w * h)
        for (i in srcPixels.indices) {
            val alpha = (srcPixels[i] ushr 24) and 0xFF
            if (alpha == 0) {
                outPixels[i] = 0
            } else {
                outPixels[i] = (alpha shl 24) or (extracted[i] and 0x00FFFFFF)
            }
        }

        val out = createSrgbBitmap(w, h)
        out.setPixels(outPixels, 0, w, 0, 0, w, h)
        return out
    }

    fun extractMaskBitmap(firstTemplate: Any?): Bitmap? {
        if (firstTemplate == null) return null
        return try {
            val field = resolveMaskBitmapField(firstTemplate.javaClass) ?: return null
            field.get(firstTemplate) as? Bitmap
        } catch (_: Throwable) {
            null
        }
    }

    private fun drawViaMonochromeIconFactory(
        canvas: Canvas,
        adaptive: AdaptiveIconDrawable,
        size: Int,
        foreColor: Int,
        classLoader: ClassLoader?
    ): Boolean {
        return try {
            resolveFactoryReflection(classLoader)
            val ctor = factoryCtor ?: return false
            val wrap = factoryWrapMethod ?: return false
            val factory = ctor.newInstance(size)
            val wrapped = wrap.invoke(factory, adaptive) as? Drawable ?: return false
            wrapped.setBounds(0, 0, size, size)
            wrapped.colorFilter = BlendModeColorFilter(foreColor, BlendMode.SRC_IN)
            wrapped.draw(canvas)
            true
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: MonochromeIconFactory reflection failed: ${t.message}")
            false
        }
    }

    private fun renderFallbackTwoTone(
        srcDrawable: Drawable,
        size: Int,
        backColor: Int,
        foreColor: Int
    ): IntArray? {
        return try {
            val raw = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val c = Canvas(raw)
            if (srcDrawable is AdaptiveIconDrawable) {
                srcDrawable.setBounds(0, 0, size, size)
                srcDrawable.draw(c)
            } else {
                val pad = (size * 0.12f).toInt()
                srcDrawable.setBounds(pad, pad, size - pad, size - pad)
                srcDrawable.draw(c)
            }
            val pixels = IntArray(size * size)
            raw.getPixels(pixels, 0, size, 0, 0, size, size)
            raw.recycle()
            MonochromeMath.rasterizeAndExtractTwoTone(pixels, size, size, backColor, foreColor)
        } catch (_: Throwable) {
            null
        }
    }

    private fun isBitmapOutputDegenerate(bitmap: Bitmap, size: Int): Boolean {
        val pixels = IntArray(size * size)
        bitmap.getPixels(pixels, 0, size, 0, 0, size, size)
        return MonochromeMath.isDegenerateOutput(pixels)
    }

    internal fun applySquircleMask(target: Bitmap, size: Int, maskBitmap: Bitmap?) {
        val canvas = Canvas(target)
        if (maskBitmap != null && !maskBitmap.isRecycled) {
            val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
            }
            canvas.drawBitmap(maskBitmap, null, Rect(0, 0, size, size), maskPaint)
            return
        }

        // Fallback rounded rect mask (22% radius) if mMaskBitmap is unavailable
        val fallbackMask = Bitmap.createBitmap(size, size, Bitmap.Config.ALPHA_8)
        val maskCanvas = Canvas(fallbackMask)
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        val radius = size * 0.22f
        maskCanvas.drawRoundRect(RectF(0f, 0f, size.toFloat(), size.toFloat()), radius, radius, fillPaint)

        val dstInPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        }
        canvas.drawBitmap(fallbackMask, 0f, 0f, dstInPaint)
        fallbackMask.recycle()
    }

    private fun applyBorderIfNeeded(
        irm: Any?,
        bitmap: Bitmap,
        firstTemplate: Any?,
        addBorder: Boolean
    ): Bitmap {
        if (!addBorder || irm == null || firstTemplate == null) {
            return bitmap
        }
        val refs = resolveIrmReflection(irm.javaClass, firstTemplate.javaClass)
        try {
            val stdField = refs.mStandardShapeField
            if (stdField != null && !stdField.getBoolean(irm)) return bitmap
            if ((refs.isAlienRadiusMethod?.invoke(irm) as? Boolean) == true) return bitmap
            if ((refs.isOpenThemeMethod?.invoke(irm) as? Boolean) == true) return bitmap
        } catch (_: Throwable) {
        }
        val method = refs.addIconBorderMethod ?: return bitmap
        return try {
            val mutable = if (bitmap.isMutable) {
                bitmap
            } else {
                bitmap.copy(bitmap.config ?: Bitmap.Config.ARGB_8888, true)
            }
            (method.invoke(irm, mutable, firstTemplate) as? Bitmap) ?: mutable
        } catch (_: Throwable) {
            bitmap
        }
    }

    internal fun cloneMutableDrawable(drawable: Drawable, context: Context): Drawable {
        val cs = drawable.constantState
        return if (cs != null) {
            cs.newDrawable(context.resources).mutate()
        } else {
            drawable.mutate()
        }
    }

    internal fun createSrgbBitmap(width: Int, height: Int): Bitmap {
        return Bitmap.createBitmap(
            width,
            height,
            Bitmap.Config.ARGB_8888,
            true,
            ColorSpace.get(ColorSpace.Named.SRGB)
        )
    }

    /**
     * Extracts a pure transparent-background foreground glyph bitmap tinted to [glyphColor].
     * Reuses the exact 4-branch adaptive/legacy/fallback extraction pipeline so monochrome
     * stretched icons and Liquid Glass icons have identical silhouette quality.
     */
    internal fun extractForegroundGlyphBitmap(
        lightContext: Context,
        srcDrawable: Drawable,
        size: Int,
        glyphColor: Int,
        packageName: String? = null
    ): Bitmap {
        val targetSize = if (size > 0) size else FALLBACK_ICON_SIZE
        val out = createSrgbBitmap(targetSize, targetSize)
        val canvas = Canvas(out)
        disableCanvasNightMode(canvas)

        val opaqueGlyph = ModuleConfig.ensureOpaqueAlpha(glyphColor)
        var drew = false

        val nativeMono = (srcDrawable as? AdaptiveIconDrawable)?.monochrome
            ?: resolveNativeApkMonochromeDrawable(lightContext, packageName)

        if (nativeMono != null) {
            val mono = cloneMutableDrawable(nativeMono, lightContext)
            mono.setBounds(0, 0, targetSize, targetSize)
            mono.colorFilter = BlendModeColorFilter(opaqueGlyph, BlendMode.SRC_IN)
            val save = canvas.save()
            val scale = MonochromeMath.ADAPTIVE_MONOCHROME_DRAW_SCALE
            val half = targetSize / 2.0f
            canvas.scale(scale, scale, half, half)
            mono.draw(canvas)
            canvas.restoreToCount(save)
            drew = true
        } else if (srcDrawable is AdaptiveIconDrawable) {
            drew = drawViaMonochromeIconFactory(
                canvas,
                srcDrawable,
                targetSize,
                opaqueGlyph,
                lightContext.classLoader
            )
        } else {
            val extraInset = AdaptiveIconDrawable.getExtraInsetFraction()
            val legacyScale = MonochromeMath.computeLegacyIconScale(extraInset)
            val insets = MonochromeMath.computeSquareInsets(
                srcDrawable.intrinsicWidth,
                srcDrawable.intrinsicHeight,
                legacyScale
            )
            val fg = InsetDrawable(srcDrawable, insets[0], insets[1], insets[0], insets[1])
            val wrappedAdaptive = AdaptiveIconDrawable(ColorDrawable(Color.WHITE), fg)
            drew = drawViaMonochromeIconFactory(
                canvas,
                wrappedAdaptive,
                targetSize,
                opaqueGlyph,
                lightContext.classLoader
            )
        }

        if (!drew || isTransparentGlyphDegenerate(out, targetSize)) {
            val fallbackPixels = renderFallbackTwoTone(
                srcDrawable = srcDrawable,
                size = targetSize,
                backColor = 0xFF000000.toInt(),
                foreColor = 0xFFFFFFFF.toInt()
            )
            if (fallbackPixels != null) {
                val glyphRgb = opaqueGlyph and 0x00FFFFFF
                val converted = IntArray(fallbackPixels.size)
                for (i in fallbackPixels.indices) {
                    val px = fallbackPixels[i]
                    val srcA = (px ushr 24) and 0xFF
                    if (srcA == 0) {
                        converted[i] = 0
                    } else {
                        // In fallback two-tone, foreground pixels are white (lum ~ 255) and background is black (lum ~ 0).
                        val lum = (px ushr 16) and 0xFF
                        val a = (lum * srcA) / 255
                        converted[i] = if (a <= 4) 0 else (a shl 24) or glyphRgb
                    }
                }
                out.setPixels(converted, 0, targetSize, 0, 0, targetSize, targetSize)
            }
        }

        val targetAlpha = (glyphColor ushr 24) and 0xFF
        if (targetAlpha in 1..254) {
            val pixels = IntArray(targetSize * targetSize)
            out.getPixels(pixels, 0, targetSize, 0, 0, targetSize, targetSize)
            val rgb = glyphColor and 0x00FFFFFF
            for (i in pixels.indices) {
                val a = ((pixels[i] ushr 24) and 0xFF) * targetAlpha / 255
                pixels[i] = if (a == 0) 0 else (a shl 24) or rgb
            }
            out.setPixels(pixels, 0, targetSize, 0, 0, targetSize, targetSize)
        }
        return out
    }

    private fun isTransparentGlyphDegenerate(bitmap: Bitmap, size: Int): Boolean {
        val pixels = IntArray(size * size)
        bitmap.getPixels(pixels, 0, size, 0, 0, size, size)
        var fgCount = 0
        val total = pixels.size
        if (total == 0) return true
        for (px in pixels) {
            if (((px ushr 24) and 0xFF) >= 24) {
                fgCount++
            }
        }
        val ratio = fgCount.toFloat() / total.toFloat()
        return ratio < 0.012f || ratio > 0.88f
    }

    private fun resolveFactoryReflection(classLoader: ClassLoader?) {
        if (factoryResolved) return
        synchronized(reflectionLock) {
            if (factoryResolved) return
            try {
                val clazz = Class.forName(
                    "com.vivo.content.monochrome.MonochromeIconFactory",
                    false,
                    classLoader ?: MonochromeRenderer::class.java.classLoader
                )
                factoryCtor = clazz.getDeclaredConstructor(Int::class.javaPrimitiveType).apply {
                    isAccessible = true
                }
                factoryWrapMethod = clazz.getDeclaredMethod("wrap", AdaptiveIconDrawable::class.java).apply {
                    isAccessible = true
                }
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: failed to resolve MonochromeIconFactory: ${t.message}")
            } finally {
                factoryResolved = true
            }
        }
    }

    private fun resolveIrmReflection(
        irmClass: Class<*>,
        firstTemplateClass: Class<*>? = null
    ): IrmBorderReflection {
        irmReflectionCache[irmClass]?.let { existing ->
            if (existing.addIconBorderMethod != null || firstTemplateClass == null) {
                return existing
            }
        }
        val cl = irmClass.classLoader
        val templateClass = firstTemplateClass
            ?: try {
                Class.forName("${irmClass.name}\$IconTemplate", false, cl)
            } catch (_: Throwable) {
                try {
                    Class.forName("${irmClass.name}\$b", false, cl)
                } catch (_: Throwable) {
                    null
                }
            }
        val addBorder = if (templateClass != null) {
            try {
                irmClass.getDeclaredMethod("addIconBorder", Bitmap::class.java, templateClass)
                    .apply { isAccessible = true }
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: failed to resolve ${irmClass.name}.addIconBorder: ${t.message}")
                null
            }
        } else {
            null
        }
        val isAlien = try {
            irmClass.getDeclaredMethod("isAlienThemeAndRaduisChange").apply { isAccessible = true }
        } catch (_: Throwable) {
            null
        }
        val isOpen = try {
            irmClass.getDeclaredMethod("isOpenTheme").apply { isAccessible = true }
        } catch (_: Throwable) {
            null
        }
        val stdShape = try {
            irmClass.getDeclaredField("mStandardShape").apply { isAccessible = true }
        } catch (_: Throwable) {
            null
        }
        val resolved = IrmBorderReflection(
            addIconBorderMethod = addBorder,
            isAlienRadiusMethod = isAlien,
            isOpenThemeMethod = isOpen,
            mStandardShapeField = stdShape
        )
        irmReflectionCache[irmClass] = resolved
        return resolved
    }

    private fun resolveMaskBitmapField(templateClass: Class<*>): Field? {
        maskBitmapFieldCache[templateClass]?.let { return it.field }
        val resolved = try {
            templateClass.getDeclaredField("mMaskBitmap").apply { isAccessible = true }
        } catch (_: Throwable) {
            try {
                val candidate = templateClass.getDeclaredField("a").apply { isAccessible = true }
                if (candidate.type == Bitmap::class.java) candidate else null
            } catch (_: Throwable) {
                null
            }
        }
        maskBitmapFieldCache.putIfAbsent(templateClass, FieldHolder(resolved))
        return resolved
    }
}
