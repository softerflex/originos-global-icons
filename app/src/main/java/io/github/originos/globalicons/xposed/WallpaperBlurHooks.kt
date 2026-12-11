package io.github.originos.globalicons.xposed

import android.app.AndroidAppHelper
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceHolder
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import io.github.originos.globalicons.config.PrefsKeys
import io.github.originos.globalicons.render.WallpaperBlurMath
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Provides real-time, adjustable Home Screen wallpaper Gaussian blur inside `com.android.systemui`
 * (`ImageWallpaper$CanvasEngine`) by intercepting `drawFrameOnCanvas(Bitmap)` and replacing the
 * drawn frame with a fast 3-pass Gaussian-approximated blurred copy while keeping Vivo's native
 * Surface locking, P3/sRGB color space handling, and Surface posting 100% intact.
 *
 * Design guarantees:
 * - Only affects Home Screen (`getSourceFlag() != 2`); Lock Screen (`2`) stays 100% sharp.
 * - Never modifies the wallpaper file on disk; turning blur off restores the crisp original immediately.
 * - Renders directly into the wallpaper Surface buffer so OriginOS 7 Liquid Glass icons refract cleanly.
 * - Caches a lightweight downsampled sharp copy per Home engine for ~5ms live slider updates.
 */
object WallpaperBlurHooks {
    private const val TAG = "OGIcons"
    private const val SYSTEMUI_PACKAGE = "com.android.systemui"
    private const val IMAGE_WALLPAPER_CLASS = "com.android.systemui.wallpapers.ImageWallpaper"
    private const val CANVAS_ENGINE_CLASS = "com.android.systemui.wallpapers.ImageWallpaper\$CanvasEngine"
    private const val EXTRA_TEMP_BLUR_BITMAP = "og_temp_blur_bitmap"
    private const val SHARP_CACHE_MAX_DIM = 640

    private val activeEngines: MutableSet<Any> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))
    private val sharpPreviewCache: MutableMap<Any, Bitmap> =
        Collections.synchronizedMap(WeakHashMap())
    private val receiverRegistered = AtomicBoolean(false)

    // Instant live-override cache updated directly from ACTION_WALLPAPER_BLUR_CHANGED broadcast extras
    // so dragging the slider updates the wallpaper surface in milliseconds without disk sync delay.
    @Volatile
    private var hasBroadcastOverride = false
    @Volatile
    private var overrideEnabled = false
    @Volatile
    private var overrideIntensity = PrefsKeys.DEFAULT_WALLPAPER_BLUR_INTENSITY

    fun install(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != SYSTEMUI_PACKAGE) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return

        val cl = lpparam.classLoader
        val imageWallpaperClass = XposedHelpers.findClassIfExists(IMAGE_WALLPAPER_CLASS, cl)
        val canvasEngineClass = XposedHelpers.findClassIfExists(CANVAS_ENGINE_CLASS, cl)
        if (canvasEngineClass == null) {
            Log.w(TAG, "WallpaperBlurHooks: ImageWallpaper\$CanvasEngine not found")
            return
        }

        if (imageWallpaperClass != null) {
            try {
                XposedBridge.hookAllMethods(
                    imageWallpaperClass,
                    "onCreate",
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val ctx = (param.thisObject as? Context)
                                ?: AndroidAppHelper.currentApplication()
                                ?: return
                            ensureReceiverRegistered(ctx)
                        }
                    }
                )
            } catch (t: Throwable) {
                Log.w(TAG, "WallpaperBlurHooks: hook ImageWallpaper.onCreate failed: ${t.message}")
            }
        }

        try {
            XposedBridge.hookAllMethods(
                canvasEngineClass,
                "onCreate",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val engine = param.thisObject ?: return
                        activeEngines.add(engine)
                        resolveEngineContext(engine)?.let { ensureReceiverRegistered(it) }
                    }
                }
            )
        } catch (t: Throwable) {
            Log.w(TAG, "WallpaperBlurHooks: hook CanvasEngine.onCreate failed: ${t.message}")
        }

        try {
            XposedBridge.hookAllMethods(
                canvasEngineClass,
                "onDestroy",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val engine = param.thisObject ?: return
                        activeEngines.remove(engine)
                        sharpPreviewCache.remove(engine)?.let {
                            if (!it.isRecycled) it.recycle()
                        }
                    }
                }
            )
        } catch (t: Throwable) {
            Log.w(TAG, "WallpaperBlurHooks: hook CanvasEngine.onDestroy failed: ${t.message}")
        }

        try {
            XposedBridge.hookAllMethods(
                canvasEngineClass,
                "drawFrameOnCanvas",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val engine = param.thisObject ?: return
                        val bmpIdx = param.args.indexOfFirst { it is Bitmap }
                        if (bmpIdx < 0) return

                        activeEngines.add(engine)
                        val ctx = resolveEngineContext(engine)
                        if (ctx != null) {
                            ensureReceiverRegistered(ctx)
                        }

                        val sourceFlag = readSourceFlag(engine)
                        if (sourceFlag == 2) {
                            // Never blur Lock Screen wallpaper (FLAG_LOCK == 2)
                            return
                        }

                        val srcBitmap = param.args[bmpIdx] as? Bitmap ?: return
                        if (srcBitmap.isRecycled) return

                        // Refresh cached sharp preview copy whenever SystemUI draws a genuine full-res bitmap
                        val existingCache = sharpPreviewCache[engine]
                        if (srcBitmap !== existingCache && max(srcBitmap.width, srcBitmap.height) > SHARP_CACHE_MAX_DIM) {
                            val sharpSmall = createDownsampledSoftwareCopy(srcBitmap, SHARP_CACHE_MAX_DIM)
                            if (sharpSmall != null) {
                                val old = sharpPreviewCache.put(engine, sharpSmall)
                                if (old != null && old !== sharpSmall && !old.isRecycled) {
                                    old.recycle()
                                }
                            }
                        }

                        val (enabled, intensity) = readEffectiveBlurState(ctx)
                        if (!enabled || intensity <= 0) {
                            return
                        }

                        val displayMinDim = resolveDisplayMinDimPx(ctx, engine)
                        val sigmaPx = WallpaperBlurMath.computeBlurRadiusPx(
                            intensityPercent = intensity,
                            enabled = true,
                            surfaceMinDimPx = displayMinDim
                        )
                        if (sigmaPx <= 0.5f) return

                        val t0 = SystemClock.uptimeMillis()
                        val blurred = buildBlurredWallpaperBitmap(srcBitmap, sigmaPx, displayMinDim)
                        if (blurred != null) {
                            param.setObjectExtra(EXTRA_TEMP_BLUR_BITMAP, blurred)
                            param.args[bmpIdx] = blurred
                            val dt = SystemClock.uptimeMillis() - t0
                            Log.i(
                                TAG,
                                "WallpaperBlur applied: flag=$sourceFlag intensity=$intensity% " +
                                    "sigma=${"%.1f".format(sigmaPx)} work=${blurred.width}x${blurred.height} dt=${dt}ms"
                            )
                        }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        val temp = param.getObjectExtra(EXTRA_TEMP_BLUR_BITMAP) as? Bitmap ?: return
                        param.setObjectExtra(EXTRA_TEMP_BLUR_BITMAP, null)
                        if (!temp.isRecycled) {
                            temp.recycle()
                        }
                    }
                }
            )
            Log.i(TAG, "WallpaperBlurHooks installed on ImageWallpaper\$CanvasEngine")
            XposedBridge.log("$TAG: WallpaperBlurHooks installed on ImageWallpaper\$CanvasEngine")
        } catch (t: Throwable) {
            Log.e(TAG, "WallpaperBlurHooks: hook drawFrameOnCanvas failed: ${t.message}", t)
        }
    }

    private fun buildBlurredWallpaperBitmap(
        src: Bitmap,
        sigmaScreenPx: Float,
        displayMinDimPx: Int
    ): Bitmap? {
        return try {
            val (workW, workH, boxRadius) = WallpaperBlurMath.computeWorkingBlurPlan(
                srcWidth = src.width,
                srcHeight = src.height,
                sigmaScreenPx = sigmaScreenPx,
                displayMinDimPx = displayMinDimPx
            )
            if (boxRadius <= 0) return null

            val softSrc = if (src.config == Bitmap.Config.HARDWARE) {
                src.copy(Bitmap.Config.ARGB_8888, false)
            } else {
                src
            } ?: return null

            val workBitmap = try {
                val out = Bitmap.createBitmap(workW, workH, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(out)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                canvas.drawBitmap(softSrc, null, Rect(0, 0, workW, workH), paint)
                out
            } finally {
                if (softSrc !== src && !softSrc.isRecycled) {
                    softSrc.recycle()
                }
            }

            val pixels = IntArray(workW * workH)
            workBitmap.getPixels(pixels, 0, workW, 0, 0, workW, workH)
            WallpaperBlurMath.blurArgbPixelsInPlace(pixels, workW, workH, boxRadius, passes = 3)
            workBitmap.setPixels(pixels, 0, workW, 0, 0, workW, workH)
            workBitmap
        } catch (t: Throwable) {
            Log.e(TAG, "WallpaperBlurHooks: buildBlurredWallpaperBitmap failed: ${t.message}", t)
            null
        }
    }

    private fun createDownsampledSoftwareCopy(src: Bitmap, maxDim: Int): Bitmap? {
        return try {
            val w = src.width.coerceAtLeast(1)
            val h = src.height.coerceAtLeast(1)
            val maxSide = max(w, h)
            val scale = if (maxSide > maxDim) maxDim.toFloat() / maxSide.toFloat() else 1f
            val dstW = (w * scale).roundToInt().coerceAtLeast(16)
            val dstH = (h * scale).roundToInt().coerceAtLeast(16)

            val softSrc = if (src.config == Bitmap.Config.HARDWARE) {
                src.copy(Bitmap.Config.ARGB_8888, false)
            } else {
                src
            } ?: return null

            try {
                val copy = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(copy)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                canvas.drawBitmap(softSrc, null, Rect(0, 0, dstW, dstH), paint)
                copy
            } finally {
                if (softSrc !== src && !softSrc.isRecycled) {
                    softSrc.recycle()
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun resolveDisplayMinDimPx(context: Context?, engine: Any): Int {
        try {
            val dm = context?.resources?.displayMetrics
            if (dm != null && dm.widthPixels > 0 && dm.heightPixels > 0) {
                return min(dm.widthPixels, dm.heightPixels)
            }
        } catch (_: Throwable) {
        }
        try {
            val holder = XposedHelpers.getObjectField(engine, "mSurfaceHolder") as? SurfaceHolder
            val frame = holder?.surfaceFrame
            if (frame != null && frame.width() > 0 && frame.height() > 0) {
                return min(frame.width(), frame.height()).coerceAtMost(1440)
            }
        } catch (_: Throwable) {
        }
        return 1080
    }

    private fun readSourceFlag(engine: Any): Int {
        return try {
            (XposedHelpers.callMethod(engine, "getSourceFlag") as? Int)
                ?: (XposedHelpers.callMethod(engine, "getWallpaperFlags") as? Int)
                ?: 1
        } catch (_: Throwable) {
            try {
                (XposedHelpers.callMethod(engine, "getWallpaperFlags") as? Int) ?: 1
            } catch (_: Throwable) {
                1
            }
        }
    }

    private fun readEffectiveBlurState(context: Context?): Pair<Boolean, Int> {
        if (hasBroadcastOverride) {
            return overrideEnabled to overrideIntensity
        }
        val config = ConfigReader.getSnapshot(context)
        return config.homeWallpaperBlurEnabled to config.homeWallpaperBlurIntensity
    }

    private fun resolveEngineContext(engine: Any): Context? {
        return try {
            (XposedHelpers.callMethod(engine, "getDisplayContext") as? Context)
                ?: (XposedHelpers.getObjectField(engine, "mContext") as? Context)
                ?: AndroidAppHelper.currentApplication()
        } catch (_: Throwable) {
            AndroidAppHelper.currentApplication()
        }
    }

    private fun ensureReceiverRegistered(context: Context) {
        if (receiverRegistered.get()) return
        val appCtx = context.applicationContext ?: context
        if (!receiverRegistered.compareAndSet(false, true)) return

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                if (action == PrefsKeys.ACTION_WALLPAPER_BLUR_CHANGED) {
                    if (intent.hasExtra(PrefsKeys.EXTRA_BLUR_ENABLED)) {
                        overrideEnabled = intent.getBooleanExtra(PrefsKeys.EXTRA_BLUR_ENABLED, false)
                        overrideIntensity = intent.getIntExtra(
                            PrefsKeys.EXTRA_BLUR_INTENSITY,
                            PrefsKeys.DEFAULT_WALLPAPER_BLUR_INTENSITY
                        ).coerceIn(0, 100)
                        hasBroadcastOverride = true
                    } else {
                        hasBroadcastOverride = false
                    }
                    ConfigReader.forceReload()
                    Log.i(
                        TAG,
                        "WallpaperBlur broadcast: enabled=$overrideEnabled intensity=$overrideIntensity " +
                            "engines=${activeEngines.size}"
                    )
                    redrawAllHomeEngines(ctx)
                } else if (action == PrefsKeys.ACTION_CONFIG_CHANGED) {
                    val prev = readEffectiveBlurState(ctx)
                    hasBroadcastOverride = false
                    val reloaded = ConfigReader.forceReload()
                    if (reloaded.homeWallpaperBlurEnabled != prev.first ||
                        reloaded.homeWallpaperBlurIntensity != prev.second
                    ) {
                        redrawAllHomeEngines(ctx)
                    }
                }
            }
        }

        try {
            val filter = IntentFilter().apply {
                addAction(PrefsKeys.ACTION_WALLPAPER_BLUR_CHANGED)
                addAction(PrefsKeys.ACTION_CONFIG_CHANGED)
            }
            appCtx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } catch (t: Throwable) {
            receiverRegistered.set(false)
            Log.e(TAG, "WallpaperBlurHooks registerReceiver failed: ${t.message}", t)
        }
    }

    private fun redrawAllHomeEngines(context: Context?) {
        val (enabled, intensity) = readEffectiveBlurState(context)
        val wantBlur = enabled && intensity > 0
        val snapshot = synchronized(activeEngines) {
            activeEngines.toList()
        }
        for (engine in snapshot) {
            if (readSourceFlag(engine) == 2) continue
            try {
                val holder = XposedHelpers.getObjectField(engine, "mSurfaceHolder") as? SurfaceHolder
                if (holder == null || holder.surface == null || !holder.surface.isValid) continue

                val outer = XposedHelpers.getObjectField(engine, "this\$0")
                val executor = if (outer != null) {
                    XposedHelpers.getObjectField(outer, "mLongExecutor") as? Executor
                } else {
                    null
                }
                val task = Runnable {
                    redrawSingleHomeEngine(engine, wantBlur)
                }
                if (executor != null) {
                    executor.execute(task)
                } else {
                    Thread(task, "OGIcons-WallpaperBlurRedraw").start()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "WallpaperBlurHooks schedule redraw failed: ${t.message}")
            }
        }
    }

    private fun redrawSingleHomeEngine(engine: Any, wantBlur: Boolean) {
        try {
            val surfaceLock = try {
                XposedHelpers.getObjectField(engine, "mSurfaceLock")
            } catch (_: Throwable) {
                null
            } ?: Any()

            // Fast path when blurring: reuse cached sharp downsampled copy (zero disk I/O, ~5ms!)
            if (wantBlur) {
                val cached = sharpPreviewCache[engine]
                if (cached != null && !cached.isRecycled) {
                    synchronized(surfaceLock) {
                        XposedHelpers.callMethod(engine, "drawFrameOnCanvas", cached)
                    }
                    return
                }
            }

            // Fast path when live full-res mBitmap is still resident in memory
            val liveBitmap = try {
                XposedHelpers.getObjectField(engine, "mBitmap") as? Bitmap
            } catch (_: Throwable) {
                null
            }
            if (liveBitmap != null && !liveBitmap.isRecycled) {
                synchronized(surfaceLock) {
                    XposedHelpers.callMethod(engine, "drawFrameOnCanvas", liveBitmap)
                }
                return
            }

            // Otherwise mBitmap was unloaded by ImageWallpaper's 2s timeout: reload cleanly from WallpaperManager
            try {
                XposedHelpers.setObjectField(engine, "mBitmap", null)
            } catch (_: Throwable) {
            }
            XposedHelpers.callMethod(engine, "loadWallpaperAndDrawFrameInternal")
        } catch (t: Throwable) {
            Log.e(TAG, "WallpaperBlurHooks redrawSingleHomeEngine failed: ${t.message}", t)
        }
    }
}
