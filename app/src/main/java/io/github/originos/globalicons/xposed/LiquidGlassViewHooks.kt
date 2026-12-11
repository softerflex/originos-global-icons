package io.github.originos.globalicons.xposed

import android.app.AndroidAppHelper
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import io.github.originos.globalicons.config.IconMode
import io.github.originos.globalicons.config.ModuleConfig
import io.github.originos.globalicons.render.LiquidGlassColors
import io.github.originos.globalicons.render.LiquidGlassMath
import io.github.originos.globalicons.render.PaletteResolver
import java.lang.ref.WeakReference
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap

/**
 * Applies OriginOS 7's native GPU hardware Liquid Glass (`com.spacesystem.materialsdk.Material`)
 * directly onto live Launcher icon views (`ItemIcon`, `AppIcon`, `MorphItemIcon`, `SquareIcon`),
 * reproducing the exact 1:1 real-time backdrop blur, optical edge refraction, G2 superellipse
 * geometry, and specular inner rim highlight used by OriginOS 7's system folders and dock.
 */
object LiquidGlassViewHooks {
    private const val TAG = "OGIcons"
    private const val LAUNCHER_PACKAGE = "com.bbk.launcher2"

    private data class AppliedGlassState(
        val configSignature: String,
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
        val cornerRadius: Float,
        val applied: Boolean
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val trackedViews: MutableMap<View, AppliedGlassState> =
        Collections.synchronizedMap(WeakHashMap())
    private val pendingSyncSet: MutableSet<View> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))
    // Mini-preview MorphItemIcons whose individual Liquid Glass tiles are intentionally cleared
    // during folder close/open animations. Prevents VivoBlurRender.clearBackdropBlurEffect()'s
    // internal view.requestLayout() -> View.layout() from re-applying Liquid Glass 8ms later!
    private val suppressedMiniAnimViews: MutableSet<View> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

    // Cached live GPU PixelCopy snapshots (keyed by ItemIcon / OriginFolderClickIcon / OriginFolderIcon)
    // composited into SurfaceFlinger's IconWindow so Liquid Glass frames animate smoothly on app open/close.
    private data class CachedGlassSnapshot(
        val bitmap: Bitmap,
        val configSignature: String,
        val width: Int,
        val height: Int,
        val capturedAtMs: Long,
        val capturedWallTimeMs: Long = 0L
    )

    private data class TileCutout(
        val rect: RectF,
        val cornerRadius: Float
    )

    private val glassSnapshotCache: MutableMap<View, CachedGlassSnapshot> =
        Collections.synchronizedMap(WeakHashMap())

    // Icons currently hidden as full Views via VivoAsyncAnimBoost.setViewAlpha (ItemIcon.J7 -> e.i.e)
    // so neither stale glyph nor frozen Liquid Glass frame stays behind while IconWindow animates.
    private val viewAlphaHiddenIcons: MutableSet<View> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

    private val inOriginFolderSnapshot = ThreadLocal<Boolean>()

    private val pixelCopyThread: HandlerThread by lazy {
        HandlerThread("OGIconsPixelCopy").apply { start() }
    }
    private val pixelCopyHandler: Handler by lazy {
        Handler(pixelCopyThread.looper)
    }

    @Volatile
    private var activeLauncherRootRef: WeakReference<View>? = null

    @Volatile
    private var activeDragLayerRef: WeakReference<View>? = null

    @Volatile
    private var activeOriginFolderMainRef: WeakReference<View>? = null

    private val reflectionLock = Any()
    @Volatile
    private var sdkResolved = false
    @Volatile
    private var sdkAvailable = false
    @Volatile
    private var canonical1x1SizePx = 0
    @Volatile
    private var canonical1x1TopPx = -1f

    // OriginOS 7 MaterialSDK reflection handles
    private var materialTMethod: Method? = null
    private var materialSMethod: Method? = null
    private var materialCallbackObj: Any? = null
    private var builderA0Method: Method? = null // setMaterial(style, contentType)
    private var builderIMethod: Method? = null  // enableMaterialG2Style(boolean)
    private var builderH0Method: Method? = null // setMaterialFPS(int)
    private var builderFMethod: Method? = null  // chooseMaterialBlurIteration(int)
    private var builderWMethod: Method? = null  // setGlassEffectCustomized(intensity, range)
    private var builderYMethod: Method? = null  // setGlassEffectInnerStrokeLight(color, alpha, rot, lL, lR, w, sat)
    private var builderE0Method: Method? = null // setMaterialCustomized(BlurMaskParams)
    private var builderC0Method: Method? = null // setMaterialCornerRadius(float)
    private var builderJ0Method: Method? = null // setMaterialGroupID(int)
    private var builderB0Method: Method? = null // setMaterialAlpha(float)
    private var builderI0Method: Method? = null // setMaterialForceUpdateBg(boolean)
    private var builderG0Method: Method? = null // setMaterialDrawOnHwUnderlay(boolean)
    private var builderL0Method: Method? = null // setMaterialRegion(RectF)
    private var builderM0Method: Method? = null // setMaterialRegion(RectF, float)
    private var builderVMethod: Method? = null  // setBlurDynamicColorParams(int)
    private var builderDMethod: Method? = null  // apply()

    private var blurMaskBuilderCtor: Constructor<*>? = null // com.spacesystem.materialsdk.a$a(sat, radius)
    private var blurMaskBuilderGMethod: Method? = null      // addLayer(ok.f0)
    private var blurMaskBuilderIMethod: Method? = null      // setFinal(opacity, fusion)
    private var blurMaskBuilderHMethod: Method? = null      // build()
    private var maskLayerCtor: Constructor<*>? = null       // ok.f0(rgb, opacity, fusion)

    private var clearMaterialMethod: Method? = null         // bn.l.h(View)
    private var materialClearAndRemoveMethod: Method? = null // Material.l(View)
    private var viewClearMaterialMethod: Method? = null     // View.clearMaterial()
    private var setMaterialAlphaMethod: Method? = null      // View.setMaterialAlpha(float)
    private var setBatchTypeMethod: Method? = null          // View.setLiquidGlassBatchType(int)
    private var deformMgrB0Method: Method? = null           // x3.b.b0()
    private var deformMgrCMethod: Method? = null            // x3.b.c(spanX, spanY)

    private var itemIconGetInfoMethod: Method? = null
    private var itemIconGetCellAndSpanMethod: Method? = null
    private var cellSpanCField: Field? = null
    private var cellSpanDField: Field? = null
    private var folderClickGetIconTypeMethod: Method? = null
    private var folderClickGetTransparentSizeMethod: Method? = null
    private var squareIconCornerRadiusField: Field? = null
    private var previewContainerGetBgMethod: Method? = null
    private var customItemGetStartAlphaMethod: Method? = null
    private var customItemGetEndAlphaMethod: Method? = null
    private var n1bBigViewsField: Field? = null
    private var n1bSmallViewsField: Field? = null
    private var n1bExtraViewsField: Field? = null
    private var n1bExtraSmallViewsField: Field? = null
    private var n1bSmallBgListField: Field? = null
    private var n1bIsOpenField: Field? = null
    private var n1bManagerField: Field? = null
    private var n1cViewsField: Field? = null
    private var n1cIsOpenField: Field? = null
    private var n1cManagerField: Field? = null
    private var n1eViewsField: Field? = null
    private var n1eAlphaTypeField: Field? = null
    private var c0LayersField: Field? = null
    private var c0IsReverseField: Field? = null
    private var c0D0Field: Field? = null
    private var d0BaseScaleField: Field? = null
    private var c0LayerBigViewsField: Field? = null
    private var c0LayerExtraViewsField: Field? = null
    private var c0LayerSmallBgField: Field? = null
    private var c0LayerGViewsField: Field? = null
    private var c0LayerHViewsField: Field? = null
    private var c0AnimDataClosedScaleField: Field? = null

    private var originFolderGetContainerMethod: Method? = null  // OriginFolderIcon.getContainerForIconInFolder()
    private var f4dGetAppTransMethod: Method? = null            // f4.d.O()
    private var appTransGetExecutorMethod: Method? = null       // apptransition.y.r0()
    private var appTransIsRunningMethod: Method? = null         // apptransition.y.isAppOpenOrCloseAnimationRunning()
    private var eiSetViewAlphaMethod: Method? = null            // e.i.e(View, float)
    private var viewRootImplClass: Class<*>? = null             // android.view.ViewRootImpl
    private var viewRootSurfaceField: Field? = null             // ViewRootImpl.mSurface

    private const val N1_ANIM_TAG_ID = 0x7f0a064e
    private const val TOUCH_CAPTURE_FRESH_MS = 600L

    private val idleCaptureRunnable = Runnable {
        captureIdleSurfaceNow()
    }
    private val folderOpenCaptureRunnable = Runnable {
        captureOpenFolderNow()
    }

    private val lastMiniGlassAlpha: MutableMap<View, Float> =
        Collections.synchronizedMap(WeakHashMap())

    @Volatile
    private var lastAnimPreviewRectNorm: RectF? = null

    @Volatile
    private var lastFolderAnimIsOpen: Boolean = true

    @Volatile
    private var folderAnimGeneration: Long = 0L

    fun install(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != LAUNCHER_PACKAGE) return
        val cl = lpparam.classLoader
        resolveSdkReflection(cl)

        val itemIconClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.icon.ItemIcon",
            cl
        )
        if (itemIconClass == null) {
            XposedBridge.log("$TAG: ItemIcon not found for LiquidGlassViewHooks")
            return
        }

        // Hook lifecycle + layout + drawable setters on ItemIcon (covers AppIcon, MorphItemIcon, SquareIcon, ShortcutIcon)
        hookMethodSafe(itemIconClass, "onAttachedToWindow") {
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    scheduleViewSync(view, cl)
                }
            }
        }

        hookMethodSafe(itemIconClass, "onDetachedFromWindow") {
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    lastMiniGlassAlpha.remove(view)
                    suppressedMiniAnimViews.remove(view)
                    viewAlphaHiddenIcons.remove(view)
                    glassSnapshotCache.remove(view)
                    clearGlassFromView(view, cl)
                    trackedViews.remove(view)
                }
            }
        }

        hookMethodSafe(
            itemIconClass,
            "J7",
            Int::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!
        ) {
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    val alpha = (param.args[0] as? Int) ?: return
                    handleItemIconDrawableAlphaChange(view, alpha)
                }
            }
        }

        hookMethodSafe(itemIconClass, "onTouchEvent", MotionEvent::class.java) {
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    val ev = param.args[0] as? MotionEvent ?: return
                    if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                        handleItemIconTouchDown(view)
                    }
                }
            }
        }

        hookMethodSafe(
            itemIconClass,
            "setCompoundDrawables",
            Drawable::class.java,
            Drawable::class.java,
            Drawable::class.java,
            Drawable::class.java
        ) {
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    scheduleViewSync(view, cl)
                }
            }
        }

        hookMethodSafe(itemIconClass, "setCompoundDrawablesFromCache", Drawable::class.java) {
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    scheduleViewSync(view, cl)
                }
            }
        }

        hookMethodSafe(itemIconClass, "setVisibility", Int::class.javaPrimitiveType!!) {
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    scheduleViewSync(view, cl)
                }
            }
        }

        val previewContainerClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.folder.ContainerForPreviewInFolder",
            cl
        )
        val customItemIconClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.folder.OriginFolderCustomItemIcon",
            cl
        )

        // Hook View.layout on ItemIcon / ContainerForPreviewInFolder / OriginFolderCustomItemIcon
        // to catch bounds & morph resize updates
        try {
            XposedHelpers.findAndHookMethod(
                View::class.java,
                "layout",
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? View ?: return
                        if (!itemIconClass.isInstance(view) &&
                            (previewContainerClass == null || !previewContainerClass.isInstance(view)) &&
                            (customItemIconClass == null || !customItemIconClass.isInstance(view))
                        ) {
                            return
                        }
                        scheduleViewSync(view, cl)
                    }
                }
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: hook View.layout for LiquidGlassViewHooks failed: ${t.message}")
        }

        if (previewContainerClass != null) {
            hookMethodSafe(previewContainerClass, "onAttachedToWindow") {
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? View ?: return
                        scheduleViewSync(view, cl)
                    }
                }
            }
            hookMethodSafe(previewContainerClass, "onDetachedFromWindow") {
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? View ?: return
                        clearGlassFromView(view, cl)
                        trackedViews.remove(view)
                    }
                }
            }
            hookMethodSafe(previewContainerClass, "setBackgroundPreviewDrawable", Drawable::class.java) {
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? View ?: return
                        scheduleViewSync(view, cl)
                    }
                }
            }
        }

        val morphIconClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.icon.morph.MorphItemIcon",
            cl
        )
        if (morphIconClass != null) {
            hookMethodSafe(morphIconClass, "setCompoundDrawablesFromCache", Drawable::class.java) {
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? View ?: return
                        scheduleViewSync(view, cl)
                    }
                }
            }
            hookMethodSafe(
                morphIconClass,
                "C7",
                Drawable::class.java,
                Int::class.javaPrimitiveType!!
            ) {
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? View ?: return
                        scheduleViewSync(view, cl)
                    }
                }
            }
        }

        // Hook OriginFolderClickIcon explicitly: it overrides onAttachedToWindow() calling View.onAttachedToWindow()
        // directly (bypassing ItemIcon.onAttachedToWindow()) and updates drawables via Ya / i8 / onFolderStateChange.
        val folderClickIconClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.folder.OriginFolderClickIcon",
            cl
        )
        if (folderClickIconClass != null) {
            hookMethodSafe(folderClickIconClass, "onAttachedToWindow") {
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? View ?: return
                        scheduleViewSync(view, cl)
                    }
                }
            }
            hookMethodSafe(folderClickIconClass, "onDetachedFromWindow") {
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? View ?: return
                        viewAlphaHiddenIcons.remove(view)
                        glassSnapshotCache.remove(view)
                        clearGlassFromView(view, cl)
                        trackedViews.remove(view)
                    }
                }
            }
            hookMethodSafe(folderClickIconClass, "Ya", Drawable::class.java) {
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? View ?: return
                        scheduleViewSync(view, cl)
                    }
                }
            }
            val itemInfoClass = XposedHelpers.findClassIfExists(
                "com.bbk.launcher2.launcherCommon.mode.e",
                cl
            )
            if (itemInfoClass != null) {
                hookMethodSafe(folderClickIconClass, "i8", Drawable::class.java, itemInfoClass) {
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val view = param.thisObject as? View ?: return
                            scheduleViewSync(view, cl)
                        }
                    }
                }
            }
            hookMethodSafe(
                folderClickIconClass,
                "onFolderStateChange",
                Int::class.javaPrimitiveType!!
            ) {
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? View ?: return
                        scheduleViewSync(view, cl)
                    }
                }
            }
        }

        // Prevent VivoLauncherFloatingIconView from cropping into transparent Liquid Glass glyphs
        // during app-close return animations (secondary defense alongside 0x01000000 squircle anchor).
        val floatingIconClass = XposedHelpers.findClassIfExists(
            "com.android.quickstep.VivoLauncherFloatingIconView",
            cl
        )
        if (floatingIconClass != null) {
            hookMethodSafe(floatingIconClass, "getMaskIconScale", Bitmap::class.java) {
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val ctx = (param.thisObject as? View)?.context
                            ?: AndroidAppHelper.currentApplication()
                            ?: return
                        val config = ConfigReader.getSnapshot(ctx)
                        if (!config.enabled || config.mode != IconMode.LIQUID_GLASS) return
                        val scale = param.result as? Float ?: return
                        if (scale < 0.80f) {
                            param.result = 1.0f
                        }
                    }
                }
            }
        }

        // Prevent OriginOS app-transition IconControllerUtils.getRealAlphaOffsetPadding (c1.d.u)
        // from skipping our 0x01000000 invisible squircle anchor (it defaults to alpha > 150/210),
        // which otherwise shrinks the closing floating icon into the glyph and chops off its corners!
        val iconCtrlUtilsClass = XposedHelpers.findClassIfExists("c1.d", cl)
        val iconCtrlDirClass = XposedHelpers.findClassIfExists("c1.d\$a", cl)
        if (iconCtrlUtilsClass != null && iconCtrlDirClass != null) {
            hookMethodSafe(
                iconCtrlUtilsClass,
                "u",
                Bitmap::class.java,
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                iconCtrlDirClass,
                Int::class.javaPrimitiveType!!
            ) {
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val ctx = AndroidAppHelper.currentApplication() ?: return
                        val config = ConfigReader.getSnapshot(ctx)
                        if (!config.enabled || config.mode != IconMode.LIQUID_GLASS) return
                        val bmp = param.args[0] as? Bitmap ?: return
                        if (bmp.isRecycled) return
                        if (bmp.width <= 600 && bmp.height <= 600) {
                            val threshold = param.args[4] as? Int ?: return
                            if (threshold > 0) {
                                param.args[4] = 0
                            }
                        }
                    }
                }
            }
        }

        // Suppress the milky-gray preview squares created by f4.i.l0 (static ContainerForPreviewInFolder)
        // and f4.i.o0 / f4.i.n0 (animated OriginFolderCustomItemIcon p0 during folder open/close)
        // while in Liquid Glass mode, since real native GPU Liquid Glass replaces both seamlessly.
        val folderPreviewBgClass = XposedHelpers.findClassIfExists("f4.i", cl)
        val cellSpanParamClass = XposedHelpers.findClassIfExists("f4.z", cl)
        if (folderPreviewBgClass != null && cellSpanParamClass != null) {
            hookMethodSafe(
                folderPreviewBgClass,
                "l0",
                cellSpanParamClass,
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!
            ) {
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val ctx = AndroidAppHelper.currentApplication() ?: return
                        val config = ConfigReader.getSnapshot(ctx)
                        if (!config.enabled || config.mode != IconMode.LIQUID_GLASS) return
                        val bmp = param.result as? Bitmap ?: return
                        if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return
                        param.result = Bitmap.createBitmap(
                            bmp.width,
                            bmp.height,
                            Bitmap.Config.ARGB_8888
                        )
                    }
                }
            }
        }
        if (folderPreviewBgClass != null) {
            val animPreviewBgHook = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val ctx = AndroidAppHelper.currentApplication() ?: return
                    val config = ConfigReader.getSnapshot(ctx)
                    if (!config.enabled || config.mode != IconMode.LIQUID_GLASS) return
                    val bmp = param.result as? Bitmap ?: return
                    if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return
                    measureOpaqueBoundsNormalized(bmp)?.let { norm ->
                        lastAnimPreviewRectNorm = norm
                    }
                    param.result = Bitmap.createBitmap(
                        bmp.width,
                        bmp.height,
                        Bitmap.Config.ARGB_8888
                    )
                }
            }
            hookMethodSafe(
                folderPreviewBgClass,
                "o0",
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!
            ) { animPreviewBgHook }
            hookMethodSafe(
                folderPreviewBgClass,
                "n0",
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!
            ) { animPreviewBgHook }
        }

        // Hook OriginOS 7's real physics-based OriginFolderAnimManager (a3.n1):
        // - a3.n1$b.run() (Runnable interface): starts layer open/close animation with exact icon & smallBgView lists.
        // - a3.n1$c.d(dg.c, float, float) (dg.c$d interface): fires every frame for scale/translation of folder icons
        //   (distinguishing the 4 mini-preview icons via nb.c0$c.i closedScale < 0.46f vs big icons ~0.63f).
        // - a3.n1$e.d(dg.c, float, float) (dg.c$d interface): fires every frame for alphaType=1 (smallBgView).
        // - a3.n1.l1(boolean, String): end/cleanup of open/close animation to restore Liquid Glass cleanly.
        val n1StartRunnableClass = XposedHelpers.findClassIfExists("a3.n1\$b", cl)
        if (n1StartRunnableClass != null) {
            hookMethodSafe(n1StartRunnableClass, "run") {
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        handleN1AnimStart(param.thisObject, cl)
                    }
                }
            }
        }
        val springBaseClass = XposedHelpers.findClassIfExists("dg.c", cl)
        val n1ScaleListenerClass = XposedHelpers.findClassIfExists("a3.n1\$c", cl)
        if (n1ScaleListenerClass != null && springBaseClass != null) {
            hookMethodSafe(
                n1ScaleListenerClass,
                "d",
                springBaseClass,
                Float::class.javaPrimitiveType!!,
                Float::class.javaPrimitiveType!!
            ) {
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val value = (param.args[1] as? Float) ?: return
                        handleN1ScaleFrame(param.thisObject, value, cl)
                    }
                }
            }
        }
        val n1AlphaListenerClass = XposedHelpers.findClassIfExists("a3.n1\$e", cl)
        if (n1AlphaListenerClass != null && springBaseClass != null) {
            hookMethodSafe(
                n1AlphaListenerClass,
                "d",
                springBaseClass,
                Float::class.javaPrimitiveType!!,
                Float::class.javaPrimitiveType!!
            ) {
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        handleN1AlphaFrame(param.thisObject, cl)
                    }
                }
            }
        }
        val n1ManagerClass = XposedHelpers.findClassIfExists("a3.n1", cl)
        val originFolderMainClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.folder.OriginFolderMain",
            cl
        )
        if (n1ManagerClass != null) {
            hookMethodSafe(
                n1ManagerClass,
                "V0",
                Boolean::class.javaPrimitiveType!!
            ) {
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val reversed = (param.result as? Boolean) ?: false
                        if (!reversed) return
                        val newIsOpen = (param.args[0] as? Boolean) ?: return
                        handleN1ReverseAnim(param.thisObject, newIsOpen, cl)
                    }
                }
            }
            if (customItemIconClass != null) {
                hookMethodSafe(
                    n1ManagerClass,
                    "m1",
                    List::class.java,
                    List::class.java,
                    customItemIconClass,
                    List::class.java,
                    List::class.java,
                    Boolean::class.javaPrimitiveType!!
                ) {
                    object : XC_MethodHook() {
                        @Suppress("UNCHECKED_CAST")
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val bigViews = param.args[0] as? List<*> ?: emptyList<Any>()
                            val extraViews = param.args[1] as? List<*> ?: emptyList<Any>()
                            val smallBgView = param.args[2] as? View
                            val gViews = param.args[3] as? List<*> ?: emptyList<Any>()
                            val hViews = param.args[4] as? List<*> ?: emptyList<Any>()
                            val isOpen = (param.args[5] as? Boolean) ?: return
                            val combined = ArrayList<View>(
                                bigViews.size + extraViews.size + gViews.size + hViews.size
                            )
                            for (it in bigViews) if (it is View) combined.add(it)
                            for (it in extraViews) if (it is View) combined.add(it)
                            for (it in gViews) if (it is View) combined.add(it)
                            for (it in hViews) if (it is View) combined.add(it)
                            prepareN1PreFrameViews(param.thisObject, combined, smallBgView, isOpen, cl)
                        }
                    }
                }
            }
            hookMethodSafe(
                n1ManagerClass,
                "l1",
                Boolean::class.javaPrimitiveType!!,
                String::class.java
            ) {
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val isOpen = (param.args[0] as? Boolean) ?: return
                        handleN1AnimEnd(param.thisObject, isOpen, cl)
                    }
                }
            }
        }
        val c0BaseClass = XposedHelpers.findClassIfExists("nb.c0", cl)
        if (c0BaseClass != null) {
            hookMethodSafe(
                c0BaseClass,
                "c0",
                View::class.java,
                Boolean::class.javaPrimitiveType!!
            ) {
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val enableHw = (param.args[1] as? Boolean) ?: return
                        if (!enableHw) return
                        val view = param.args[0] as? View ?: return
                        val ctx = view.context ?: AndroidAppHelper.currentApplication() ?: return
                        val config = ConfigReader.getSnapshot(ctx)
                        if (!config.enabled || config.mode != IconMode.LIQUID_GLASS) return
                        if (itemIconClass.isInstance(view) ||
                            isAnimatedPreviewCustomIconView(view) ||
                            view.javaClass.name.contains("OriginFolderCustomItemIcon")
                        ) {
                            param.args[1] = false
                        }
                    }
                }
            }
        }
        if (originFolderMainClass != null) {
            hookMethodSafe(
                View::class.java,
                "setVisibility",
                Int::class.javaPrimitiveType!!
            ) {
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? View ?: return
                        if (!originFolderMainClass.isInstance(view)) return
                        param.setObjectExtra("wasVisible", view.visibility == View.VISIBLE)
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? View ?: return
                        if (!originFolderMainClass.isInstance(view)) return
                        val vis = (param.args[0] as? Int) ?: return
                        val wasVisible = (param.getObjectExtra("wasVisible") as? Boolean) ?: false
                        if (vis == View.VISIBLE) {
                            activeOriginFolderMainRef = WeakReference(view)
                            restoreHiddenIconsUnderView(view)
                            if (!wasVisible && lastFolderAnimIsOpen) {
                                scheduleFolderVisibleGlassSafetyCheck(view, cl)
                            }
                        } else if (activeOriginFolderMainRef?.get() === view) {
                            activeOriginFolderMainRef = null
                        }
                    }
                }
            }
        }

        val originFolderIconClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.folder.OriginFolderIcon",
            cl
        )
        if (originFolderIconClass != null) {
            hookMethodSafe(originFolderIconClass, "dispatchTouchEvent", MotionEvent::class.java) {
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val folderIcon = param.thisObject as? View ?: return
                        val ev = param.args[0] as? MotionEvent ?: return
                        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                            handleOriginFolderTouchDown(folderIcon)
                        }
                    }
                }
            }
        }

        val dragLayerClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.ui.DragLayer",
            cl
        )
        if (dragLayerClass != null) {
            hookMethodSafe(dragLayerClass, "dispatchTouchEvent", MotionEvent::class.java) {
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val dragLayer = param.thisObject as? View ?: return
                        activeDragLayerRef = WeakReference(dragLayer)
                        activeLauncherRootRef = WeakReference(dragLayer.rootView)
                        val ev = param.args[0] as? MotionEvent ?: return
                        val act = ev.actionMasked
                        if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                            scheduleIdleSurfaceCapture(450L)
                        }
                    }
                }
            }
        }

        val itemInfoClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.launcherCommon.mode.e",
            cl
        )
        val baseIconHelperClass = XposedHelpers.findClassIfExists("d1.b", cl)
        if (baseIconHelperClass != null && itemInfoClass != null) {
            hookMethodSafe(
                baseIconHelperClass,
                "f",
                View::class.java,
                itemInfoClass,
                Boolean::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!
            ) {
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.args[0] as? View ?: return
                        val origBmp = param.result as? Bitmap ?: return
                        val replaced = compositeLiquidGlassIntoIconWindow(view, origBmp)
                        if (replaced != null) {
                            param.result = replaced
                        }
                    }
                }
            }
        }

        val originFolderInfoHelperClass = XposedHelpers.findClassIfExists("d1.h", cl)
        if (originFolderInfoHelperClass != null && itemInfoClass != null) {
            hookMethodSafe(
                originFolderInfoHelperClass,
                "f",
                View::class.java,
                itemInfoClass,
                Boolean::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!
            ) {
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        inOriginFolderSnapshot.set(true)
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        inOriginFolderSnapshot.set(false)
                    }
                }
            }
        }

        val iconUtilitiesClass = XposedHelpers.findClassIfExists("f4.t", cl)
        if (iconUtilitiesClass != null) {
            hookMethodSafe(
                iconUtilitiesClass,
                "Z",
                View::class.java,
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!
            ) {
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (inOriginFolderSnapshot.get() != true) return
                        val folderIcon = param.args[0] as? View ?: return
                        val origBmp = param.result as? Bitmap ?: return
                        val replaced = compositeOriginFolderIntoIconWindow(folderIcon, origBmp)
                        if (replaced != null) {
                            param.result = replaced
                        }
                    }
                }
            }
        }
    }

    /**
     * Re-syncs all live attached ItemIcon / MorphItemIcon views immediately when config changes
     * (e.g., toggling Liquid Glass on/off or changing Liquid Glass tint color).
     */
    fun refreshAllAttachedViews(cl: ClassLoader) {
        mainHandler.post {
            glassSnapshotCache.clear()
            val ctx = AndroidAppHelper.currentApplication()
            val config = ctx?.let { ConfigReader.getSnapshot(it) }
            if (config == null || !config.enabled || config.mode != IconMode.LIQUID_GLASS) {
                restoreAllViewAlphaHiddenIcons()
            }
            val snapshot = synchronized(trackedViews) {
                trackedViews.keys.toList()
            }
            for (view in snapshot) {
                if (view.isAttachedToWindow) {
                    suppressedMiniAnimViews.remove(view)
                    trackedViews.remove(view)
                    syncViewOnMainThread(view, cl)
                }
            }
            if (config != null && config.enabled && config.mode == IconMode.LIQUID_GLASS) {
                scheduleIdleSurfaceCapture(400L)
            }
        }
    }

    private fun scheduleViewSync(view: View, cl: ClassLoader) {
        if (shouldIgnoreViewClass(view)) return
        if (suppressedMiniAnimViews.contains(view)) return
        if (!pendingSyncSet.add(view)) return

        val action = Runnable {
            pendingSyncSet.remove(view)
            syncViewOnMainThread(view, cl)
        }
        if (Looper.myLooper() == Looper.getMainLooper() && view.isAttachedToWindow && view.width > 0 && view.height > 0) {
            pendingSyncSet.remove(view)
            syncViewOnMainThread(view, cl)
        } else {
            view.post(action)
        }
    }

    private fun syncViewOnMainThread(view: View, cl: ClassLoader) {
        if (shouldIgnoreViewClass(view)) return
        if (suppressedMiniAnimViews.contains(view)) return
        if (!view.isAttachedToWindow) return

        val ctx = view.context ?: AndroidAppHelper.currentApplication() ?: return
        val config = ConfigReader.getSnapshot(ctx)

        if (!config.enabled || config.mode != IconMode.LIQUID_GLASS || view.visibility == View.GONE) {
            clearIfApplied(view, cl)
            return
        }

        val viewW = view.width
        val viewH = view.height
        if (viewW <= 0 || viewH <= 0) return

        val glassColors = PaletteResolver.resolveLiquidGlass(LightContextHelper.pinLight(ctx), config)
        val sig = buildGlassSignature(config, glassColors)
        view.rootView?.let { activeLauncherRootRef = WeakReference(it) }

        // ContainerForPreviewInFolder (the 117x117 2x2 sub-grid tile inside closed 2x1 / 2x2 folders):
        // Replace Vivo's opaque milky-gray preview square with the EXACT SAME real native 117x117 GPU
        // Liquid Glass tile as sibling OriginFolderClickIcons, while the 4 tiny 49px icons sitting on top
        // stay 100% pure native glyphs (zero fake drawn boxes, zero white swipe flash!).
        if (isFolderPreviewContainerView(view)) {
            if (viewW < 48 || viewH < 48) {
                clearIfApplied(view, cl)
                return
            }
            if (view.background != null) {
                view.background = null
            }
            val minor = min(viewW, viewH).toFloat()
            val cornerRadius = resolveProportionalFolderCornerRadius(minor, cl)
            val prev = trackedViews[view]
            if (prev != null && prev.applied && prev.configSignature == sig &&
                LiquidGlassMath.isSubstantiallySameRect(
                    prev.left, prev.top, prev.right, prev.bottom,
                    0f, 0f, viewW.toFloat(), viewH.toFloat()
                ) &&
                abs(prev.cornerRadius - cornerRadius) <= 0.75f
            ) {
                return
            }
            val region = RectF(0f, 0f, viewW.toFloat(), viewH.toFloat())
            val ok = applyNativeLiquidGlass(view, region, cornerRadius, glassColors, cl)
            if (ok) {
                trackedViews[view] = AppliedGlassState(
                    configSignature = sig,
                    left = 0f,
                    top = 0f,
                    right = viewW.toFloat(),
                    bottom = viewH.toFloat(),
                    cornerRadius = cornerRadius,
                    applied = true
                )
                scheduleIdleSurfaceCapture(380L)
            }
            return
        }

        // Animated folder preview background tile (a3.z1.p0, OriginFolderCustomItemIcon with
        // customStartAlpha == -1f && customEndAlpha == -1f): replace Vivo's milky-gray gradient
        // bitmap with real native GPU Liquid Glass matched 1:1 to 1x1 ItemIcon & ContainerForPreviewInFolder!
        if (isAnimatedPreviewCustomIconView(view)) {
            if (viewW < 64 || viewH < 64) {
                clearIfApplied(view, cl)
                return
            }
            val region = resolveAnimatedPreviewRect(viewW, viewH)
            val rectW = region.width()
            val rectH = region.height()
            if (rectW < 48f || rectH < 48f) return
            val cornerRadius = resolveCornerRadiusPx(1, 1, rectW, rectH, cl)
            val prev = trackedViews[view]
            if (prev != null && prev.applied && prev.configSignature == sig &&
                LiquidGlassMath.isSubstantiallySameRect(
                    prev.left, prev.top, prev.right, prev.bottom,
                    region.left, region.top, region.right, region.bottom
                ) &&
                abs(prev.cornerRadius - cornerRadius) <= 0.75f
            ) {
                return
            }
            val ok = applyNativeLiquidGlass(view, region, cornerRadius, glassColors, cl)
            if (ok) {
                setViewMaterialAlpha(view, view.alpha.coerceIn(0f, 1f))
                trackedViews[view] = AppliedGlassState(
                    configSignature = sig,
                    left = region.left,
                    top = region.top,
                    right = region.right,
                    bottom = region.bottom,
                    cornerRadius = cornerRadius,
                    applied = true
                )
            }
            return
        }

        if (view.javaClass.name.contains("OriginFolderCustomItemIcon")) {
            return
        }

        val pkg = extractPackageName(view)
        if (!pkg.isNullOrEmpty() && config.isPackageExcluded(pkg)) {
            clearIfApplied(view, cl)
            return
        }

        val textView = view as? TextView ?: return
        val topDrawable = try {
            textView.compoundDrawables.getOrNull(1)
        } catch (_: Throwable) {
            null
        } ?: run {
            clearIfApplied(view, cl)
            return
        }

        val isFolderClickIcon = isFolderClickIconView(view)
        val boundsW = topDrawable.bounds.width().let { if (it > 0) it else topDrawable.intrinsicWidth }
        val boundsH = topDrawable.bounds.height().let { if (it > 0) it else topDrawable.intrinsicHeight }
        val minBounds = if (isFolderClickIcon) 24 else 36
        if (boundsW < minBounds || boundsH < minBounds) {
            clearIfApplied(view, cl)
            return
        }

        // Tiny 2x2 mini-preview icons sitting inside ContainerForPreviewInFolder (~49x49px,
        // getIconType() != 0): leave 100% pure native glyphs without any fake drawn outline or
        // flickering GPU blur pass! ContainerForPreviewInFolder itself provides the matching 117x117
        // Liquid Glass tile behind all 4 mini glyphs.
        if (isFolderClickIcon && isFolderMiniPreviewIcon(view, viewW, viewH)) {
            clearIfApplied(view, cl)
            return
        }

        val (spanX, spanY) = if (isFolderClickIcon) (1 to 1) else extractSpan(view)
        val bitmap = (topDrawable as? BitmapDrawable)?.bitmap

        // Exact icon drawable bounds in ItemIcon local coordinates (verified on PD2403 against
        // OriginFolderIconBlurView 15,19-448,205, ContainerForPreviewInFolder 117x117, and
        // 1x1 Monochrome squircle 15,19-201,205):
        // - For clickable OriginFolderClickIcon (getIconType() == 0, 137x137 cell), inset by OriginOS's
        //   exact getIconDrawableTransparentSize() (z3 ~= 10px) so the Liquid Glass tile is 117x117px,
        //   flush with ContainerForPreviewInFolder and preserving the native 20px inter-icon gap!
        // - For normal 1x1 icons, Launcher already trims IconRedrawManager output to the exact 1x1 square
        //   (e.g. 186x186 inside 216x258 cell), so applying pre-cut maskBitmap insets would double-shrink.
        // - Dynamic icons like BBKClock use a custom non-square ClockDrawable spanning full view height
        //   (216x258); snapping them to the canonical 1x1 square keeps Clock flush with neighbor Dock icons!
        val rectLeft: Float
        val rectTop: Float
        val rectRight: Float
        val rectBottom: Float
        if (isFolderClickIcon) {
            val availW = (viewW - view.paddingLeft - view.paddingRight).coerceAtLeast(1)
            val availH = (viewH - view.paddingTop - view.paddingBottom).coerceAtLeast(1)
            val rawSquare = min(min(boundsW, boundsH), min(availW, availH))
                .coerceAtLeast(1)
                .toFloat()
            val z3 = readFolderTransparentInsetPx(view)
            val insetPx = if (z3 > 1f && z3 < rawSquare * 0.25f) {
                ceil(z3.toDouble()).toFloat()
            } else {
                // Native OriginOS 7 folder visual ratio: 117 / 137 = 0.854 -> ~7.3% inset per side
                ceil((rawSquare * 0.073f).toDouble()).toFloat()
            }
            val tileSize = (rawSquare - insetPx * 2f).coerceAtLeast(32f)
            rectLeft = ((viewW - tileSize) / 2f).coerceAtLeast(0f)
            rectTop = ((viewH - tileSize) / 2f).coerceAtLeast(0f)
            rectRight = (rectLeft + tileSize).coerceAtMost(viewW.toFloat())
            rectBottom = (rectTop + tileSize).coerceAtMost(viewH.toFloat())
        } else if (spanX == 1 && spanY == 1) {
            val isNormalSquare = abs(boundsW - boundsH) <= 4 && boundsW < viewW && boundsH < viewH
            val squareSize = if (isNormalSquare) {
                canonical1x1SizePx = boundsW
                val pt = view.paddingTop.toFloat()
                if (pt > 0f) canonical1x1TopPx = pt
                boundsW.toFloat()
            } else {
                val cached = canonical1x1SizePx
                if (cached in 64 until viewW) {
                    cached.toFloat()
                } else {
                    (min(viewW, viewH) * 0.861f).coerceAtMost(min(boundsW, boundsH).toFloat())
                }
            }
            val topOrigin = if (isNormalSquare) {
                view.paddingTop.toFloat()
            } else {
                val cachedTop = canonical1x1TopPx
                val padTop = view.paddingTop.toFloat()
                when {
                    cachedTop >= 0f -> cachedTop
                    padTop > 0f -> padTop
                    else -> ((viewW - squareSize) / 2f).coerceAtLeast(0f)
                }
            }
            rectLeft = ((viewW - squareSize) / 2f).coerceAtLeast(0f)
            rectTop = topOrigin.coerceAtLeast(0f)
            rectRight = (rectLeft + squareSize).coerceAtMost(viewW.toFloat())
            rectBottom = (rectTop + squareSize).coerceAtMost(viewH.toFloat())
        } else {
            val inset = LiquidGlassRenderer.lookupContentInset(bitmap, spanX, spanY)
            val drawLeft = ((viewW - boundsW) / 2f)
            val drawTop = view.paddingTop.toFloat()
            rectLeft = (drawLeft + inset.left * boundsW).coerceAtLeast(0f)
            rectTop = (drawTop + inset.top * boundsH).coerceAtLeast(0f)
            rectRight = (drawLeft + inset.right * boundsW).coerceAtMost(viewW.toFloat())
            rectBottom = (drawTop + inset.bottom * boundsH).coerceAtMost(viewH.toFloat())
        }
        val rectW = rectRight - rectLeft
        val rectH = rectBottom - rectTop
        if (rectW < 32f || rectH < 32f) {
            clearIfApplied(view, cl)
            return
        }

        val cornerRadius = if (isFolderClickIcon) {
            resolveProportionalFolderCornerRadius(min(rectW, rectH), cl, view)
        } else {
            resolveCornerRadiusPx(spanX, spanY, rectW, rectH, cl)
        }

        val prev = trackedViews[view]
        if (prev != null && prev.applied && prev.configSignature == sig &&
            LiquidGlassMath.isSubstantiallySameRect(
                prev.left, prev.top, prev.right, prev.bottom,
                rectLeft, rectTop, rectRight, rectBottom
            ) &&
            abs(prev.cornerRadius - cornerRadius) <= 0.75f
        ) {
            return
        }

        val region = RectF(rectLeft, rectTop, rectRight, rectBottom)
        val ok = applyNativeLiquidGlass(view, region, cornerRadius, glassColors, cl)
        if (ok) {
            trackedViews[view] = AppliedGlassState(
                configSignature = sig,
                left = rectLeft,
                top = rectTop,
                right = rectRight,
                bottom = rectBottom,
                cornerRadius = cornerRadius,
                applied = true
            )
            if (!isInsideOriginFolderMain(view)) {
                scheduleIdleSurfaceCapture(380L)
            }
        }
    }

    private fun applyNativeLiquidGlass(
        view: View,
        region: RectF,
        cornerRadius: Float,
        glassColors: LiquidGlassColors,
        cl: ClassLoader
    ): Boolean {
        resolveSdkReflection(cl)
        if (!sdkAvailable) return false

        return try {
            val builder = if (materialTMethod != null && materialCallbackObj != null) {
                materialTMethod!!.invoke(null, view, materialCallbackObj)
            } else {
                materialSMethod?.invoke(null, view)
            } ?: return false

            val optical = LiquidGlassMath.computeOpticalParams(region.width(), region.height())

            // Build OriginOS 7 BlurMaskParams (exact d9/e 3-layer schema + finalOpacity=1.0f, finalFusion=0)
            val maskBuilder = blurMaskBuilderCtor!!.newInstance(
                LiquidGlassMath.BASE_SATURATION,
                optical.blurRadius
            )
            val layer1 = maskLayerCtor!!.newInstance(
                glassColors.glassTintRgb,
                glassColors.glassTintOpacity,
                0
            )
            val layer2 = maskLayerCtor!!.newInstance(
                glassColors.frostLayerRgb,
                glassColors.frostLayerOpacity,
                glassColors.frostLayerFusion
            )
            val layer3 = maskLayerCtor!!.newInstance(
                LiquidGlassMath.CLEAR_WHITE_RGB,
                0.0f,
                0
            )
            blurMaskBuilderGMethod!!.invoke(maskBuilder, layer1)
            blurMaskBuilderGMethod!!.invoke(maskBuilder, layer2)
            blurMaskBuilderGMethod!!.invoke(maskBuilder, layer3)
            blurMaskBuilderIMethod!!.invoke(maskBuilder, 1.0f, 0)
            val blurMaskParams = blurMaskBuilderHMethod!!.invoke(maskBuilder)

            // Apply exact OriginOS 7 Strong Liquid Glass builder sequence (verified in bn/l.A & d9/e.v)
            builderA0Method!!.invoke(builder, 0, 2)
            builderIMethod?.invoke(builder, true) // G2 superellipse squircle!
            builderH0Method?.invoke(builder, 120) // 120 FPS!
            builderFMethod?.invoke(builder, LiquidGlassMath.BASE_BLUR_ITERATION)
            builderWMethod?.invoke(builder, optical.refractionIntensity, optical.refractionRange)
            builderYMethod?.invoke(
                builder,
                glassColors.strokeLightColor,
                glassColors.strokeLightAlpha,
                0.0f,
                1.0f,
                1.0f,
                optical.strokeWidth,
                LiquidGlassMath.BASE_STROKE_SATURATION
            )
            builderE0Method?.invoke(builder, blurMaskParams)
            if (cornerRadius > 0f) {
                builderC0Method?.invoke(builder, cornerRadius)
            }
            // Clear White shares Launcher's native group 3 (zero extra blur pass, 1:1 with system folders);
            // Tinted modes (System Default, Material You, Custom) use dedicated group 7 so VivoBlurRender
            // applies the icon's own tinted mask color instead of reusing ShortcutAndWidgetContainer's clear cache!
            builderJ0Method?.invoke(builder, if (glassColors.isClearWhite) 3 else 7)
            // Exact bn/l.A() parity: alpha=1.0f, forceUpdateBg=false (enables setBlurShareBackground(true)),
            // drawOnHwUnderlay=false! Without i0(false), VivoBlurRender keeps mForceUpdateBackground=true
            // and skips shared wallpaper blur inside Launcher's ShortcutAndWidgetContainer batch.
            builderB0Method?.invoke(builder, 1.0f)
            builderI0Method?.invoke(builder, false)
            builderG0Method?.invoke(builder, false)
            if (builderM0Method != null && cornerRadius > 0f) {
                builderM0Method!!.invoke(builder, region, cornerRadius)
            } else {
                builderL0Method?.invoke(builder, region)
            }
            if (glassColors.isClearWhite) {
                builderVMethod?.invoke(builder, 2)
            }
            builderDMethod!!.invoke(builder)

            // CRITICAL (verified via live libhwui BackdropBlurDrawable trace):
            // Never set LiquidGlassBatchType=CHILD on ItemIcon/MorphItemIcon — ShortcutAndWidgetContainer's
            // liquidGlassGroup_draw skips MorphItemIcon quads (glassQuads.empty()) while CHILD also suppresses
            // the view's own BackdropBlurDrawable::onDraw. Keeping NONE (0) lets every icon render its own
            // native GPU Liquid Glass with independent corner radius, region, refraction, and custom tint!
            try {
                setBatchTypeMethod?.invoke(view, 0)
            } catch (_: Throwable) {
            }
            view.invalidate()
            true
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: applyNativeLiquidGlass failed on ${view.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    private fun clearIfApplied(view: View, cl: ClassLoader) {
        val prev = trackedViews[view]
        if (isFolderPreviewContainerView(view)) {
            restorePreviewContainerBackgroundIfNeeded(view)
        }
        if (prev != null && prev.applied) {
            clearGlassFromView(view, cl)
            trackedViews[view] = prev.copy(applied = false)
        }
    }

    private fun clearGlassFromView(view: View, cl: ClassLoader) {
        if (isFolderPreviewContainerView(view)) {
            restorePreviewContainerBackgroundIfNeeded(view)
        }
        resolveSdkReflection(cl)
        try {
            materialClearAndRemoveMethod?.invoke(null, view)
        } catch (_: Throwable) {
        }
        try {
            clearMaterialMethod?.invoke(null, view)
        } catch (_: Throwable) {
        }
        try {
            viewClearMaterialMethod?.invoke(view)
        } catch (_: Throwable) {
        }
    }

    private fun restorePreviewContainerBackgroundIfNeeded(view: View) {
        if (view.background != null) return
        try {
            val bg = previewContainerGetBgMethod?.invoke(view) as? Drawable
            if (bg != null) {
                view.background = bg
            }
        } catch (_: Throwable) {
        }
    }

    private fun isFolderPreviewContainerView(view: View): Boolean {
        return view.javaClass.name.contains("ContainerForPreviewInFolder")
    }

    private fun isAnimatedPreviewCustomIconView(view: View): Boolean {
        if (!view.javaClass.name.contains("OriginFolderCustomItemIcon")) return false
        return try {
            val startA = (customItemGetStartAlphaMethod?.invoke(view) as? Float) ?: return false
            val endA = (customItemGetEndAlphaMethod?.invoke(view) as? Float) ?: return false
            startA == -1f && endA == -1f
        } catch (_: Throwable) {
            false
        }
    }

    private fun resolveAnimatedPreviewRect(viewW: Int, viewH: Int): RectF {
        val norm = lastAnimPreviewRectNorm
        if (norm != null) {
            val l = (norm.left * viewW).coerceIn(0f, viewW.toFloat())
            val t = (norm.top * viewH).coerceIn(0f, viewH.toFloat())
            val r = (norm.right * viewW).coerceIn(l, viewW.toFloat())
            val b = (norm.bottom * viewH).coerceIn(t, viewH.toFloat())
            if (r - l >= 48f && b - t >= 48f) {
                return RectF(l, t, r, b)
            }
        }
        val sq = canonical1x1SizePx.takeIf { it in 64 until viewW }?.toFloat()
            ?: (min(viewW, viewH) * 0.861f)
        val left = ((viewW - sq) / 2f).coerceAtLeast(0f)
        val top = canonical1x1TopPx.takeIf { it >= 0f } ?: ((viewW - sq) / 2f).coerceAtLeast(0f)
        return RectF(left, top, (left + sq).coerceAtMost(viewW.toFloat()), (top + sq).coerceAtMost(viewH.toFloat()))
    }

    private fun measureOpaqueBoundsNormalized(bmp: Bitmap): RectF? {
        val w = bmp.width
        val h = bmp.height
        if (w < 16 || h < 16) return null
        val midX = w / 2
        var top = -1
        var bottom = -1
        for (y in 0 until h) {
            if ((bmp.getPixel(midX, y) ushr 24) >= 160) {
                if (top < 0) top = y
                bottom = y
            }
        }
        if (top < 0 || bottom <= top) return null
        val midY = (top + bottom) / 2
        var left = -1
        var right = -1
        for (x in 0 until w) {
            if ((bmp.getPixel(x, midY) ushr 24) >= 160) {
                if (left < 0) left = x
                right = x
            }
        }
        if (left < 0 || right <= left) return null
        return RectF(
            left.toFloat() / w.toFloat(),
            top.toFloat() / h.toFloat(),
            (right + 1).toFloat() / w.toFloat(),
            (bottom + 1).toFloat() / h.toFloat()
        )
    }

    private fun setViewMaterialAlpha(view: View, alpha: Float) {
        val method = setMaterialAlphaMethod ?: return
        try {
            method.invoke(view, alpha.coerceIn(0f, 1f))
            view.invalidate()
        } catch (_: Throwable) {
        }
    }

    private fun readN1BaseClosedScale(manager: Any?): Float {
        if (manager == null) return 0f
        return try {
            val d0 = c0D0Field?.get(manager) ?: return 0f
            d0BaseScaleField?.getFloat(d0) ?: 0f
        } catch (_: Throwable) {
            0f
        }
    }

    private fun readMiniClosedScale(view: View, baseScale: Float): Float {
        val tag = try {
            view.getTag(N1_ANIM_TAG_ID)
        } catch (_: Throwable) {
            null
        } ?: return -1f
        val closedScale = try {
            c0AnimDataClosedScaleField?.getFloat(tag) ?: return -1f
        } catch (_: Throwable) {
            return -1f
        }
        if (closedScale <= 0.01f) return -1f
        // In OriginFolderAnimManager (a3.n1.f1):
        // - Big clickable folder icons get tag.i = d0.o * 1.0
        // - The 4 mini-preview icons inside ContainerForPreviewInFolder get tag.i = d0.o * (d2.z / d2.t) ~= 0.42 * d0.o
        val isMini = if (baseScale > 0.05f) {
            closedScale < baseScale * 0.72f
        } else {
            closedScale < 0.56f
        }
        return if (isMini) closedScale else -1f
    }

    private fun isMiniPreviewAnimIcon(view: View, baseScale: Float): Boolean {
        return readMiniClosedScale(view, baseScale) > 0f
    }

    private fun syncMiniPreviewGlassForScale(view: View, closedScale: Float, cl: ClassLoader) {
        if (view.layerType != View.LAYER_TYPE_NONE) {
            view.setLayerType(View.LAYER_TYPE_NONE, null)
        }
        val targetAlpha = LiquidGlassMath.computeMiniPreviewGlassAlpha(view.scaleX, closedScale)
        if (targetAlpha <= 0.001f) {
            val needsClear = trackedViews[view]?.applied == true ||
                !suppressedMiniAnimViews.contains(view) ||
                (lastMiniGlassAlpha[view] ?: 0f) > 0f
            suppressedMiniAnimViews.add(view)
            if (needsClear) {
                forceClearGlass(view, cl)
            }
            lastMiniGlassAlpha[view] = 0f
            return
        }
        suppressedMiniAnimViews.remove(view)
        var justApplied = false
        if (trackedViews[view]?.applied != true && view.width > 0 && view.height > 0) {
            syncViewOnMainThread(view, cl)
            justApplied = true
        }
        val prevAlpha = lastMiniGlassAlpha[view]
        val isBoundary = targetAlpha >= 0.999f
        if (justApplied || prevAlpha == null || abs(targetAlpha - prevAlpha) >= 0.015f || (isBoundary && prevAlpha < 0.999f)) {
            val clamped = if (isBoundary) 1f else targetAlpha
            setViewMaterialAlpha(view, clamped)
            lastMiniGlassAlpha[view] = clamped
        }
    }

    private fun handleN1ReverseAnim(manager: Any?, newIsOpen: Boolean, cl: ClassLoader) {
        if (manager == null) return
        val ctx = AndroidAppHelper.currentApplication() ?: return
        val config = ConfigReader.getSnapshot(ctx)
        if (!config.enabled || config.mode != IconMode.LIQUID_GLASS) return

        lastFolderAnimIsOpen = newIsOpen
        folderAnimGeneration++

        val layers = try {
            c0LayersField?.get(manager) as? List<*>
        } catch (_: Throwable) {
            null
        } ?: return
        val baseScale = readN1BaseClosedScale(manager)

        for (layer in layers) {
            if (layer == null) continue
            try {
                val smallBg = c0LayerSmallBgField?.get(layer) as? View
                if (smallBg != null && isAnimatedPreviewCustomIconView(smallBg)) {
                    if (smallBg.layerType != View.LAYER_TYPE_NONE) {
                        smallBg.setLayerType(View.LAYER_TYPE_NONE, null)
                    }
                    if (smallBg.width > 0 && smallBg.height > 0 && trackedViews[smallBg]?.applied != true) {
                        syncViewOnMainThread(smallBg, cl)
                    }
                    setViewMaterialAlpha(smallBg, smallBg.alpha.coerceIn(0f, 1f))
                }
                val subLists = listOfNotNull(
                    c0LayerBigViewsField?.get(layer) as? List<*>,
                    c0LayerExtraViewsField?.get(layer) as? List<*>,
                    c0LayerGViewsField?.get(layer) as? List<*>,
                    c0LayerHViewsField?.get(layer) as? List<*>
                )
                for (subList in subLists) {
                    for (item in subList) {
                        val view = item as? View ?: continue
                        if (view.layerType != View.LAYER_TYPE_NONE) {
                            view.setLayerType(View.LAYER_TYPE_NONE, null)
                        }
                        if (view.javaClass.name.contains("OriginFolderCustomItemIcon")) continue
                        val miniClosedScale = readMiniClosedScale(view, baseScale)
                        if (miniClosedScale > 0f) {
                            syncMiniPreviewGlassForScale(view, miniClosedScale, cl)
                        } else {
                            suppressedMiniAnimViews.remove(view)
                            if (view.width > 0 && view.height > 0 && trackedViews[view]?.applied != true) {
                                syncViewOnMainThread(view, cl)
                            }
                            setViewMaterialAlpha(view, 1f)
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun prepareN1PreFrameViews(
        manager: Any?,
        allIconViews: List<View>,
        smallBgView: View?,
        isOpen: Boolean,
        cl: ClassLoader
    ) {
        val ctx = AndroidAppHelper.currentApplication() ?: return
        val config = ConfigReader.getSnapshot(ctx)
        if (!config.enabled || config.mode != IconMode.LIQUID_GLASS) return

        lastFolderAnimIsOpen = isOpen
        folderAnimGeneration++

        val baseScale = readN1BaseClosedScale(manager)
        if (smallBgView != null && isAnimatedPreviewCustomIconView(smallBgView)) {
            if (smallBgView.layerType != View.LAYER_TYPE_NONE) {
                smallBgView.setLayerType(View.LAYER_TYPE_NONE, null)
            }
            if (smallBgView.width > 0 && smallBgView.height > 0 && trackedViews[smallBgView]?.applied != true) {
                syncViewOnMainThread(smallBgView, cl)
            }
            setViewMaterialAlpha(smallBgView, if (isOpen) 1f else 0f)
        }

        for (view in allIconViews) {
            if (viewAlphaHiddenIcons.remove(view)) {
                setAsyncViewAlpha(view, 1f)
                view.alpha = 1f
            }
            if (view.layerType != View.LAYER_TYPE_NONE) {
                view.setLayerType(View.LAYER_TYPE_NONE, null)
            }
            if (view.javaClass.name.contains("OriginFolderCustomItemIcon")) continue
            val miniClosedScale = readMiniClosedScale(view, baseScale)
            if (miniClosedScale > 0f) {
                if (isOpen) {
                    // Opening from closed 4-icon mini-preview: clear individual glass tiles
                    // BEFORE frame 0 so there is zero 2-frame 4-mini-box flash inside smallBgView!
                    suppressedMiniAnimViews.add(view)
                    forceClearGlass(view, cl)
                    lastMiniGlassAlpha[view] = 0f
                } else {
                    syncMiniPreviewGlassForScale(view, miniClosedScale, cl)
                }
            } else {
                suppressedMiniAnimViews.remove(view)
                if (view.width > 0 && view.height > 0 && trackedViews[view]?.applied != true) {
                    syncViewOnMainThread(view, cl)
                }
                setViewMaterialAlpha(view, 1f)
            }
        }
    }

    private fun scheduleFolderVisibleGlassSafetyCheck(folderMainView: View, cl: ClassLoader) {
        val gen = folderAnimGeneration
        mainHandler.postDelayed({
            if (!lastFolderAnimIsOpen || folderAnimGeneration != gen) return@postDelayed
            if (!folderMainView.isAttachedToWindow || !folderMainView.isShown) return@postDelayed
            val ctx = folderMainView.context ?: AndroidAppHelper.currentApplication() ?: return@postDelayed
            val config = ConfigReader.getSnapshot(ctx)
            if (!config.enabled || config.mode != IconMode.LIQUID_GLASS) return@postDelayed
            restoreVisibleFolderIconsRecursively(folderMainView, cl)
        }, 350L)
    }

    private fun restoreVisibleFolderIconsRecursively(root: View, cl: ClassLoader) {
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                restoreVisibleFolderIconsRecursively(root.getChildAt(i), cl)
            }
            return
        }
        if (root.javaClass.name.contains("MorphItemIcon") &&
            root.isAttachedToWindow &&
            root.isShown &&
            root.width > 0 &&
            root.height > 0 &&
            suppressedMiniAnimViews.contains(root)
        ) {
            suppressedMiniAnimViews.remove(root)
            syncViewOnMainThread(root, cl)
            setViewMaterialAlpha(root, 1f)
            lastMiniGlassAlpha.remove(root)
        }
    }

    private fun handleN1AnimStart(runnable: Any?, cl: ClassLoader) {
        if (runnable == null) return
        val ctx = AndroidAppHelper.currentApplication() ?: return
        val config = ConfigReader.getSnapshot(ctx)
        if (!config.enabled || config.mode != IconMode.LIQUID_GLASS) return

        val rawIsOpen = try {
            n1bIsOpenField?.getBoolean(runnable) ?: return
        } catch (_: Throwable) {
            return
        }
        val manager = try {
            n1bManagerField?.get(runnable)
        } catch (_: Throwable) {
            null
        }
        val rev = try {
            (c0IsReverseField?.get(manager) as? Boolean) == true
        } catch (_: Throwable) {
            false
        }
        val effectiveIsOpen = rawIsOpen xor rev
        lastFolderAnimIsOpen = effectiveIsOpen
        folderAnimGeneration++
        val baseScale = readN1BaseClosedScale(manager)

        val smallBgList = try {
            n1bSmallBgListField?.get(runnable) as? List<*>
        } catch (_: Throwable) {
            null
        }
        if (smallBgList != null) {
            for (item in smallBgList) {
                val view = item as? View ?: continue
                if (view.layerType != View.LAYER_TYPE_NONE) {
                    view.setLayerType(View.LAYER_TYPE_NONE, null)
                }
                if (isAnimatedPreviewCustomIconView(view)) {
                    if (view.width > 0 && view.height > 0 && trackedViews[view]?.applied != true) {
                        syncViewOnMainThread(view, cl)
                    }
                    setViewMaterialAlpha(view, view.alpha.coerceIn(0f, 1f))
                }
            }
        }

        val lists = listOfNotNull(
            try { n1bBigViewsField?.get(runnable) as? List<*> } catch (_: Throwable) { null },
            try { n1bSmallViewsField?.get(runnable) as? List<*> } catch (_: Throwable) { null },
            try { n1bExtraViewsField?.get(runnable) as? List<*> } catch (_: Throwable) { null },
            try { n1bExtraSmallViewsField?.get(runnable) as? List<*> } catch (_: Throwable) { null }
        )
        for (list in lists) {
            for (item in list) {
                val view = item as? View ?: continue
                if (viewAlphaHiddenIcons.remove(view)) {
                    setAsyncViewAlpha(view, 1f)
                    view.alpha = 1f
                }
                if (view.layerType != View.LAYER_TYPE_NONE) {
                    view.setLayerType(View.LAYER_TYPE_NONE, null)
                }
                if (view.javaClass.name.contains("OriginFolderCustomItemIcon")) continue
                val miniClosedScale = readMiniClosedScale(view, baseScale)
                if (miniClosedScale > 0f) {
                    syncMiniPreviewGlassForScale(view, miniClosedScale, cl)
                } else {
                    suppressedMiniAnimViews.remove(view)
                    if (view.width > 0 && view.height > 0 && trackedViews[view]?.applied != true) {
                        syncViewOnMainThread(view, cl)
                    }
                    setViewMaterialAlpha(view, 1f)
                }
            }
        }
    }

    private fun forceClearGlass(view: View, cl: ClassLoader) {
        lastMiniGlassAlpha.remove(view)
        if (view.layerType != View.LAYER_TYPE_NONE) {
            view.setLayerType(View.LAYER_TYPE_NONE, null)
        }
        setViewMaterialAlpha(view, 0f)
        clearGlassFromView(view, cl)
        trackedViews[view]?.let { prev ->
            if (prev.applied) {
                trackedViews[view] = prev.copy(applied = false)
            }
        }
        view.invalidate()
    }

    private fun handleN1ScaleFrame(listener: Any?, rawProgress: Float, cl: ClassLoader) {
        if (listener == null) return
        val ctx = AndroidAppHelper.currentApplication() ?: return
        val config = ConfigReader.getSnapshot(ctx)
        if (!config.enabled || config.mode != IconMode.LIQUID_GLASS) return

        val views = try {
            n1cViewsField?.get(listener) as? List<*>
        } catch (_: Throwable) {
            null
        } ?: return
        if (views.isEmpty()) return

        val manager = try {
            n1cManagerField?.get(listener)
        } catch (_: Throwable) {
            null
        }
        val baseScale = readN1BaseClosedScale(manager)

        for (item in views) {
            val view = item as? View ?: continue
            if (isAnimatedPreviewCustomIconView(view)) {
                if (view.layerType != View.LAYER_TYPE_NONE) {
                    view.setLayerType(View.LAYER_TYPE_NONE, null)
                }
                if (view.width > 0 && view.height > 0 && trackedViews[view]?.applied != true) {
                    syncViewOnMainThread(view, cl)
                }
                setViewMaterialAlpha(view, view.alpha.coerceIn(0f, 1f))
            } else if (!view.javaClass.name.contains("OriginFolderCustomItemIcon")) {
                val miniClosedScale = readMiniClosedScale(view, baseScale)
                if (miniClosedScale > 0f) {
                    syncMiniPreviewGlassForScale(view, miniClosedScale, cl)
                }
            }
        }
    }

    private fun handleN1AlphaFrame(listener: Any?, cl: ClassLoader) {
        if (listener == null) return
        val ctx = AndroidAppHelper.currentApplication() ?: return
        val config = ConfigReader.getSnapshot(ctx)
        if (!config.enabled || config.mode != IconMode.LIQUID_GLASS) return

        val alphaType = try {
            n1eAlphaTypeField?.getInt(listener) ?: return
        } catch (_: Throwable) {
            return
        }
        if (alphaType != 1) return

        val views = try {
            n1eViewsField?.get(listener) as? List<*>
        } catch (_: Throwable) {
            null
        } ?: return

        // alphaType == 1: smallBgView (OriginFolderCustomItemIcon) — mirror its exact animated alpha
        // into MaterialSDK so the 117x117 Liquid Glass tile fades 0->1 on close and 1->0 on open!
        for (item in views) {
            val view = item as? View ?: continue
            if (!isAnimatedPreviewCustomIconView(view)) continue
            if (view.width > 0 && view.height > 0 && trackedViews[view]?.applied != true) {
                syncViewOnMainThread(view, cl)
            }
            setViewMaterialAlpha(view, view.alpha.coerceIn(0f, 1f))
        }
    }

    private fun handleN1AnimEnd(manager: Any?, isOpen: Boolean, cl: ClassLoader) {
        if (manager == null) return
        val ctx = AndroidAppHelper.currentApplication() ?: return
        val config = ConfigReader.getSnapshot(ctx)
        if (!config.enabled || config.mode != IconMode.LIQUID_GLASS) return

        lastFolderAnimIsOpen = isOpen
        folderAnimGeneration++

        val layers = try {
            c0LayersField?.get(manager) as? List<*>
        } catch (_: Throwable) {
            null
        } ?: return

        val viewsToRestore = ArrayList<View>()
        for (layer in layers) {
            if (layer == null) continue
            try {
                (c0LayerBigViewsField?.get(layer) as? List<*>)?.forEach {
                    if (it is View && !it.javaClass.name.contains("OriginFolderCustomItemIcon")) {
                        viewsToRestore.add(it)
                    }
                }
                (c0LayerExtraViewsField?.get(layer) as? List<*>)?.forEach {
                    if (it is View && !it.javaClass.name.contains("OriginFolderCustomItemIcon")) {
                        viewsToRestore.add(it)
                    }
                }
                (c0LayerGViewsField?.get(layer) as? List<*>)?.forEach {
                    if (it is View && !it.javaClass.name.contains("OriginFolderCustomItemIcon")) {
                        viewsToRestore.add(it)
                    }
                }
                (c0LayerHViewsField?.get(layer) as? List<*>)?.forEach {
                    if (it is View && !it.javaClass.name.contains("OriginFolderCustomItemIcon")) {
                        viewsToRestore.add(it)
                    }
                }
            } catch (_: Throwable) {
            }
        }
        if (viewsToRestore.isEmpty()) return

        if (isOpen) {
            // Folder finished opening: ensure every icon inside has crisp 100% Liquid Glass.
            for (v in viewsToRestore) {
                lastMiniGlassAlpha.remove(v)
                suppressedMiniAnimViews.remove(v)
                if (viewAlphaHiddenIcons.remove(v)) {
                    setAsyncViewAlpha(v, 1f)
                    v.alpha = 1f
                }
                if (v.layerType != View.LAYER_TYPE_NONE) {
                    v.setLayerType(View.LAYER_TYPE_NONE, null)
                }
                if (v.isAttachedToWindow && v.width > 0 && v.height > 0) {
                    if (trackedViews[v]?.applied != true) {
                        syncViewOnMainThread(v, cl)
                    }
                    setViewMaterialAlpha(v, 1f)
                }
            }
            scheduleFolderOpenCapture(220L)
        } else {
            // Folder finished closing: keep mini-preview icons cleared & in suppressedMiniAnimViews
            // so Frame 0 of the next open never flashes 4 mini glass boxes inside smallBgView.
            // Ensure non-suppressed big icons retain crisp 100% Liquid Glass at LAYER_TYPE_NONE.
            val baseScale = readN1BaseClosedScale(manager)
            for (v in viewsToRestore) {
                lastMiniGlassAlpha.remove(v)
                if (v.layerType != View.LAYER_TYPE_NONE) {
                    v.setLayerType(View.LAYER_TYPE_NONE, null)
                }
                if (isMiniPreviewAnimIcon(v, baseScale) || suppressedMiniAnimViews.contains(v)) {
                    suppressedMiniAnimViews.add(v)
                    if (trackedViews[v]?.applied == true) {
                        forceClearGlass(v, cl)
                    }
                } else if (v.isAttachedToWindow && v.width > 0 && v.height > 0) {
                    if (trackedViews[v]?.applied != true) {
                        syncViewOnMainThread(v, cl)
                    }
                    setViewMaterialAlpha(v, 1f)
                }
            }
            scheduleIdleSurfaceCapture(180L)
        }
    }

    private fun handleItemIconDrawableAlphaChange(view: View, drawableAlpha: Int) {
        val ctx = view.context ?: AndroidAppHelper.currentApplication() ?: return
        val config = ConfigReader.getSnapshot(ctx)
        if (drawableAlpha < 255) {
            if (config.enabled && config.mode == IconMode.LIQUID_GLASS && trackedViews[view]?.applied == true) {
                setAsyncViewAlpha(view, LiquidGlassMath.computeAsyncViewAlphaFromDrawableAlpha(drawableAlpha))
                viewAlphaHiddenIcons.add(view)
            }
        } else {
            if (viewAlphaHiddenIcons.remove(view)) {
                setAsyncViewAlpha(view, 1.0f)
            }
        }
    }

    private fun restoreAllViewAlphaHiddenIcons() {
        val snapshot = synchronized(viewAlphaHiddenIcons) {
            viewAlphaHiddenIcons.toList()
        }
        viewAlphaHiddenIcons.clear()
        for (v in snapshot) {
            setAsyncViewAlpha(v, 1.0f)
        }
    }

    private fun restoreHiddenIconsUnderView(root: View) {
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                restoreHiddenIconsUnderView(root.getChildAt(i))
            }
            return
        }
        if (viewAlphaHiddenIcons.remove(root)) {
            setAsyncViewAlpha(root, 1.0f)
            root.alpha = 1.0f
        }
    }

    private fun setAsyncViewAlpha(view: View, alpha: Float) {
        val getAppTrans = f4dGetAppTransMethod ?: return
        val getExec = appTransGetExecutorMethod ?: return
        val setAlpha = eiSetViewAlphaMethod ?: return
        try {
            val api = getAppTrans.invoke(null) ?: return
            val exec = getExec.invoke(api) ?: return
            setAlpha.invoke(exec, view, alpha.coerceIn(0f, 1f))
        } catch (_: Throwable) {
        }
    }

    private fun isAppTransitionRunning(): Boolean {
        val getAppTrans = f4dGetAppTransMethod ?: return false
        val isRunning = appTransIsRunningMethod ?: return false
        return try {
            val api = getAppTrans.invoke(null) ?: return false
            (isRunning.invoke(api) as? Boolean) == true
        } catch (_: Throwable) {
            false
        }
    }

    private fun isOriginFolderOpen(): Boolean {
        val folder = activeOriginFolderMainRef?.get() ?: return false
        return folder.isAttachedToWindow && folder.isShown
    }

    private fun isInsideOriginFolderMain(view: View): Boolean {
        var cur: Any? = view.parent
        while (cur is View) {
            if (cur.javaClass.name.contains("OriginFolderMain")) return true
            cur = cur.parent
        }
        return false
    }

    private fun getViewRootSurface(rootView: View?): Surface? {
        if (rootView == null || !rootView.isAttachedToWindow) return null
        return try {
            val parent = rootView.parent ?: return null
            val vriClass = viewRootImplClass ?: return null
            if (!vriClass.isInstance(parent)) return null
            val surface = viewRootSurfaceField?.get(parent) as? Surface ?: return null
            if (surface.isValid) surface else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun computeCurrentGlassSignature(ctx: Context, config: ModuleConfig): String {
        val glassColors = PaletteResolver.resolveLiquidGlass(LightContextHelper.pinLight(ctx), config)
        return buildGlassSignature(config, glassColors)
    }

    private fun isSnapshotFresh(view: View, sig: String, expectedW: Int, expectedH: Int): Boolean {
        val existing = glassSnapshotCache[view] ?: return false
        if (existing.bitmap.isRecycled) return false
        if (existing.configSignature != sig) return false
        if (abs(existing.width - expectedW) > 2 || abs(existing.height - expectedH) > 2) return false
        val age = SystemClock.uptimeMillis() - existing.capturedAtMs
        return age in 0L until TOUCH_CAPTURE_FRESH_MS
    }

    private fun surfaceRectOfView(view: View, surfW: Int, surfH: Int): Rect? {
        if (view.width <= 0 || view.height <= 0 || surfW <= 0 || surfH <= 0) return null
        val loc = IntArray(2)
        view.getLocationInSurface(loc)
        val l = loc[0]
        val t = loc[1]
        val r = l + view.width
        val b = t + view.height
        if (l < 0 || t < 0 || r > surfW || b > surfH || r <= l || b <= t) return null
        return Rect(l, t, r, b)
    }

    private fun surfaceRectOfGlassState(view: View, state: AppliedGlassState, surfW: Int, surfH: Int): Rect? {
        if (view.width <= 0 || view.height <= 0 || surfW <= 0 || surfH <= 0) return null
        val loc = IntArray(2)
        view.getLocationInSurface(loc)
        val l = loc[0] + state.left.roundToInt()
        val t = loc[1] + state.top.roundToInt()
        val r = loc[0] + state.right.roundToInt()
        val b = loc[1] + state.bottom.roundToInt()
        if (l < 0 || t < 0 || r > surfW || b > surfH || r <= l || b <= t) return null
        return Rect(l, t, r, b)
    }

    private fun scheduleIdleSurfaceCapture(delayMs: Long) {
        mainHandler.removeCallbacks(idleCaptureRunnable)
        mainHandler.postDelayed(idleCaptureRunnable, delayMs)
    }

    private fun scheduleFolderOpenCapture(delayMs: Long) {
        mainHandler.removeCallbacks(folderOpenCaptureRunnable)
        mainHandler.postDelayed(folderOpenCaptureRunnable, delayMs)
    }

    private fun captureIdleSurfaceNow() {
        val rootView = activeLauncherRootRef?.get() ?: return
        if (!rootView.isAttachedToWindow || !rootView.isShown) return
        val ctx = rootView.context ?: AndroidAppHelper.currentApplication() ?: return
        val config = ConfigReader.getSnapshot(ctx)
        if (!config.enabled || config.mode != IconMode.LIQUID_GLASS) return
        if (isAppTransitionRunning() || viewAlphaHiddenIcons.isNotEmpty() || isOriginFolderOpen()) return

        val dragLayer = activeDragLayerRef?.get()
        if (dragLayer != null && (abs(dragLayer.scaleX - 1f) > 0.02f || abs(dragLayer.scaleY - 1f) > 0.02f)) {
            return
        }

        val surfW = rootView.width
        val surfH = rootView.height
        val surface = getViewRootSurface(rootView) ?: return
        val sig = computeCurrentGlassSignature(ctx, config)

        val snapshotViews = synchronized(trackedViews) {
            trackedViews.entries.mapNotNull { (v, st) ->
                if (st.applied && st.configSignature == sig) v to st else null
            }
        }

        val targets = ArrayList<Pair<View, Rect>>()
        val parentFolders = LinkedHashSet<View>()
        for ((v, st) in snapshotViews) {
            if (!v.isAttachedToWindow || !v.isShown || v.alpha < 0.99f) continue
            if (abs(v.scaleX - 1f) > 0.02f || abs(v.scaleY - 1f) > 0.02f) continue
            if (isInsideOriginFolderMain(v)) continue

            if (isFolderClickIconView(v) || isFolderPreviewContainerView(v)) {
                findAncestorOriginFolderIcon(v)?.let { parentFolders.add(it) }
                if (isFolderClickIconView(v) && !isFolderMiniPreviewIcon(v, v.width, v.height)) {
                    surfaceRectOfGlassState(v, st, surfW, surfH)?.let { targets.add(v to it) }
                }
            } else {
                surfaceRectOfGlassState(v, st, surfW, surfH)?.let { targets.add(v to it) }
            }
        }

        for (folder in parentFolders) {
            if (!folder.isAttachedToWindow || !folder.isShown || folder.alpha < 0.99f) continue
            if (abs(folder.scaleX - 1f) > 0.02f || abs(folder.scaleY - 1f) > 0.02f) continue
            surfaceRectOfView(folder, surfW, surfH)?.let { targets.add(folder to it) }
        }

        if (targets.isEmpty()) return
        requestBatchPixelCopy(surface, Rect(0, 0, surfW, surfH), targets, sig)
    }

    private fun captureOpenFolderNow() {
        val folderMain = activeOriginFolderMainRef?.get() ?: return
        if (!folderMain.isAttachedToWindow || !folderMain.isShown) return
        val rootView = folderMain.rootView ?: return
        val ctx = folderMain.context ?: AndroidAppHelper.currentApplication() ?: return
        val config = ConfigReader.getSnapshot(ctx)
        if (!config.enabled || config.mode != IconMode.LIQUID_GLASS) return
        if (isAppTransitionRunning() || viewAlphaHiddenIcons.isNotEmpty()) return

        val surfW = rootView.width
        val surfH = rootView.height
        val surface = getViewRootSurface(rootView) ?: return
        val sig = computeCurrentGlassSignature(ctx, config)

        val snapshotViews = synchronized(trackedViews) {
            trackedViews.entries.mapNotNull { (v, st) ->
                if (st.applied && st.configSignature == sig) v to st else null
            }
        }
        val targets = ArrayList<Pair<View, Rect>>()
        for ((v, st) in snapshotViews) {
            if (!v.isAttachedToWindow || !v.isShown || v.alpha < 0.99f) continue
            if (abs(v.scaleX - 1f) > 0.02f || abs(v.scaleY - 1f) > 0.02f) continue
            if (!isInsideOriginFolderMain(v)) continue
            surfaceRectOfGlassState(v, st, surfW, surfH)?.let { targets.add(v to it) }
        }
        if (targets.isEmpty()) return
        requestBatchPixelCopy(surface, Rect(0, 0, surfW, surfH), targets, sig)
    }

    private fun handleItemIconTouchDown(view: View) {
        if (!view.isAttachedToWindow || !view.isShown || view.alpha < 0.99f) return
        if (isAppTransitionRunning() || viewAlphaHiddenIcons.contains(view)) return
        val state = trackedViews[view] ?: return
        if (!state.applied) return
        val ctx = view.context ?: AndroidAppHelper.currentApplication() ?: return
        val config = ConfigReader.getSnapshot(ctx)
        if (!config.enabled || config.mode != IconMode.LIQUID_GLASS) return
        val sig = computeCurrentGlassSignature(ctx, config)
        if (state.configSignature != sig) return
        val expW = (state.right - state.left).roundToInt().coerceAtLeast(1)
        val expH = (state.bottom - state.top).roundToInt().coerceAtLeast(1)
        if (!isDynamicClockView(view) && isSnapshotFresh(view, sig, expW, expH)) return

        val rootView = view.rootView ?: return
        val surface = getViewRootSurface(rootView) ?: return
        val rect = surfaceRectOfGlassState(view, state, rootView.width, rootView.height) ?: return
        requestBatchPixelCopy(surface, rect, listOf(view to rect), sig)
    }

    private fun handleOriginFolderTouchDown(folderIcon: View) {
        if (!folderIcon.isAttachedToWindow || !folderIcon.isShown || folderIcon.alpha < 0.99f) return
        if (isOriginFolderOpen() || isAppTransitionRunning()) return
        val ctx = folderIcon.context ?: AndroidAppHelper.currentApplication() ?: return
        val config = ConfigReader.getSnapshot(ctx)
        if (!config.enabled || config.mode != IconMode.LIQUID_GLASS) return
        val sig = computeCurrentGlassSignature(ctx, config)
        val rootView = folderIcon.rootView ?: return
        val surfW = rootView.width
        val surfH = rootView.height
        val surface = getViewRootSurface(rootView) ?: return
        val folderRect = surfaceRectOfView(folderIcon, surfW, surfH) ?: return

        val targets = ArrayList<Pair<View, Rect>>()
        if (!isSnapshotFresh(folderIcon, sig, folderRect.width(), folderRect.height())) {
            targets.add(folderIcon to folderRect)
        }
        val container = try {
            originFolderGetContainerMethod?.invoke(folderIcon) as? ViewGroup
        } catch (_: Throwable) {
            null
        }
        if (container != null) {
            for (i in 0 until container.childCount) {
                val c = container.getChildAt(i) ?: continue
                if (!c.isAttachedToWindow || !c.isShown || c.alpha < 0.99f) continue
                if (!isFolderClickIconView(c) || isFolderMiniPreviewIcon(c, c.width, c.height)) continue
                val st = trackedViews[c] ?: continue
                if (!st.applied || st.configSignature != sig) continue
                val cw = (st.right - st.left).roundToInt().coerceAtLeast(1)
                val ch = (st.bottom - st.top).roundToInt().coerceAtLeast(1)
                if (!isSnapshotFresh(c, sig, cw, ch)) {
                    surfaceRectOfGlassState(c, st, surfW, surfH)?.let { targets.add(c to it) }
                }
            }
        }
        if (targets.isEmpty()) return
        requestBatchPixelCopy(surface, folderRect, targets, sig)
    }

    private fun requestBatchPixelCopy(
        surface: Surface,
        srcRect: Rect,
        targets: List<Pair<View, Rect>>,
        sig: String
    ) {
        val w = srcRect.width()
        val h = srcRect.height()
        if (w <= 0 || h <= 0 || targets.isEmpty() || !surface.isValid) return
        val copyBmp = try {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        } catch (_: Throwable) {
            return
        }
        val nowMs = SystemClock.uptimeMillis()
        val nowWallMs = System.currentTimeMillis()
        try {
            PixelCopy.request(
                surface,
                srcRect,
                copyBmp,
                { result ->
                    try {
                        if (result == PixelCopy.SUCCESS && !copyBmp.isRecycled) {
                            for ((view, rect) in targets) {
                                val relL = rect.left - srcRect.left
                                val relT = rect.top - srcRect.top
                                val cw = rect.width()
                                val ch = rect.height()
                                if (relL < 0 || relT < 0 || relL + cw > w || relT + ch > h || cw <= 0 || ch <= 0) {
                                    continue
                                }
                                val crop = Bitmap.createBitmap(copyBmp, relL, relT, cw, ch)
                                if (hasVisibleNonZeroPixels(crop)) {
                                    glassSnapshotCache[view] = CachedGlassSnapshot(
                                        bitmap = crop,
                                        configSignature = sig,
                                        width = cw,
                                        height = ch,
                                        capturedAtMs = nowMs,
                                        capturedWallTimeMs = nowWallMs
                                    )
                                } else {
                                    crop.recycle()
                                }
                            }
                        }
                    } catch (_: Throwable) {
                    } finally {
                        if (!copyBmp.isRecycled) {
                            copyBmp.recycle()
                        }
                    }
                },
                pixelCopyHandler
            )
        } catch (_: Throwable) {
            if (!copyBmp.isRecycled) {
                copyBmp.recycle()
            }
        }
    }

    private fun compositeLiquidGlassIntoIconWindow(view: View, origBmp: Bitmap): Bitmap? {
        if (view.javaClass.name.contains("OriginFolderIcon")) return null
        if (origBmp.isRecycled || origBmp.width <= 0 || origBmp.height <= 0) return null
        val ctx = view.context ?: AndroidAppHelper.currentApplication() ?: return null
        val config = ConfigReader.getSnapshot(ctx)
        if (!config.enabled || config.mode != IconMode.LIQUID_GLASS) return null
        val state = trackedViews[view] ?: return null
        if (!state.applied) return null

        val glassColors = PaletteResolver.resolveLiquidGlass(LightContextHelper.pinLight(ctx), config)
        val sig = buildGlassSignature(config, glassColors)
        val w = origBmp.width
        val h = origBmp.height

        val anchor = measureAnyAlphaBounds(origBmp)
        val dstRect = if (anchor != null &&
            LiquidGlassMath.shouldUseAnchorBoundsForIconWindow(anchor.width(), anchor.height(), w, h)
        ) {
            RectF(anchor)
        } else {
            RectF(0f, 0f, w.toFloat(), h.toFloat())
        }
        val stateMinor = min(state.right - state.left, state.bottom - state.top).coerceAtLeast(1f)
        val dstMinor = min(dstRect.width(), dstRect.height()).coerceAtLeast(1f)
        val scaledRadius = state.cornerRadius * (dstMinor / stateMinor)

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val snap = glassSnapshotCache[view]
        if (snap != null && !snap.bitmap.isRecycled && snap.configSignature == sig) {
            val nowWallMs = System.currentTimeMillis()
            val refreshedSnap = if (
                isDynamicClockView(view) &&
                LiquidGlassMath.hasClockDisplaySecondChanged(snap.capturedWallTimeMs, nowWallMs)
            ) {
                buildLiveHandsClockSnapshot(
                    srcSnap = snap.bitmap,
                    capturedWallTimeMs = snap.capturedWallTimeMs,
                    nowWallTimeMs = nowWallMs,
                    fallbackGlyphColor = glassColors.glyphColor
                )
            } else {
                null
            }
            if (refreshedSnap != null) {
                drawRoundedSnapshotCutout(canvas, refreshedSnap, dstRect, scaledRadius)
                refreshedSnap.recycle()
            } else {
                drawRoundedSnapshotCutout(canvas, snap.bitmap, dstRect, scaledRadius)
            }
        } else {
            LiquidGlassRenderer.drawTranslucentGlassTile(canvas, dstRect, scaledRadius, glassColors)
            canvas.drawBitmap(origBmp, 0f, 0f, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        }
        return out
    }

    private fun isDynamicClockView(view: View): Boolean {
        return extractPackageName(view) == "com.android.BBKClock"
    }

    private fun renderRotatedClockHandsMask(
        width: Int,
        height: Int,
        scale: Float,
        templates: IconBitmapHooks.ClockHandTemplates,
        angles: io.github.originos.globalicons.render.ClockHandAngles
    ): Bitmap {
        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val cx = width * 0.5f
        val cy = height * 0.5f
        val tCx = templates.hourMask.width * 0.5f
        val tCy = templates.hourMask.height * 0.5f
        fun drawLayer(layer: Bitmap?, deg: Float) {
            if (layer == null || layer.isRecycled) return
            canvas.save()
            canvas.translate(cx, cy)
            canvas.rotate(deg)
            canvas.scale(scale, scale)
            canvas.translate(-tCx, -tCy)
            canvas.drawBitmap(layer, 0f, 0f, paint)
            canvas.restore()
        }
        drawLayer(templates.hourMask, angles.hourDegrees)
        drawLayer(templates.minuteHandMask, angles.minuteDegrees)
        drawLayer(templates.secondDotMask, angles.secondDegrees)
        return out
    }

    private fun sampleClockHandColor(
        srcPixels: IntArray,
        oldMaskPixels: IntArray,
        fallbackColor: Int
    ): Int {
        val brightCandidates = ArrayList<Pair<Float, Int>>()
        for (i in srcPixels.indices) {
            if ((oldMaskPixels[i] ushr 24) >= 220) {
                val px = srcPixels[i]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                val lum = 0.299f * r + 0.587f * g + 0.114f * b
                brightCandidates.add(lum to px)
            }
        }
        if (brightCandidates.size < 4) return fallbackColor
        brightCandidates.sortBy { it.first }
        val idx = (brightCandidates.size * 0.85f).toInt().coerceIn(0, brightCandidates.lastIndex)
        return (0xFF shl 24) or (brightCandidates[idx].second and 0x00FFFFFF)
    }

    private fun buildLiveHandsClockSnapshot(
        srcSnap: Bitmap,
        capturedWallTimeMs: Long,
        nowWallTimeMs: Long,
        fallbackGlyphColor: Int
    ): Bitmap? {
        val templates = IconBitmapHooks.cachedClockHandTemplates ?: return null
        if (templates.hourMask.isRecycled || templates.minuteHandMask.isRecycled) return null
        val w = srcSnap.width
        val h = srcSnap.height
        if (w <= 4 || h <= 4) return null

        val count = w * h
        val scale = (min(w, h).toFloat() / templates.size.coerceAtLeast(1)) * 1.02f
        val oldAngles = LiquidGlassMath.computeClockHandAnglesFromWallTime(capturedWallTimeMs)
        val newAngles = LiquidGlassMath.computeClockHandAnglesFromWallTime(nowWallTimeMs)

        val oldMaskBmp = renderRotatedClockHandsMask(w, h, scale, templates, oldAngles)
        val oldMaskPixels = IntArray(count)
        oldMaskBmp.getPixels(oldMaskPixels, 0, w, 0, 0, w, h)
        oldMaskBmp.recycle()

        val srcPixels = IntArray(count)
        srcSnap.getPixels(srcPixels, 0, w, 0, 0, w, h)
        val workPixels = srcPixels.copyOf()

        val sampledColor = sampleClockHandColor(srcPixels, oldMaskPixels, fallbackGlyphColor)

        val dilatedMask = BooleanArray(count)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                if ((oldMaskPixels[row + x] ushr 24) >= 16) {
                    val y0 = (y - 4).coerceAtLeast(0)
                    val y1 = (y + 4).coerceAtMost(h - 1)
                    val x0 = (x - 4).coerceAtLeast(0)
                    val x1 = (x + 4).coerceAtMost(w - 1)
                    for (ny in y0..y1) {
                        val dy = ny - y
                        val nrow = ny * w
                        for (nx in x0..x1) {
                            val dx = nx - x
                            if (dx * dx + dy * dy <= 20) {
                                dilatedMask[nrow + nx] = true
                            }
                        }
                    }
                }
            }
        }

        val cx = w * 0.5f
        val cy = h * 0.5f
        val candidateDegs = floatArrayOf(
            18f, -18f, 28f, -28f, 40f, -40f, 55f, -55f, 75f, -75f, 100f, -100f, 130f, -130f
        )
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val idx = row + x
                if (!dilatedMask[idx]) continue
                val dx = x - cx
                val dy = y - cy
                val r = kotlin.math.hypot(dx.toDouble(), dy.toDouble())
                if (r < 5.0) continue
                val theta = kotlin.math.atan2(dy.toDouble(), dx.toDouble())
                for (degOff in candidateDegs) {
                    val rad = theta + Math.toRadians(degOff.toDouble())
                    val sx = (cx + r * kotlin.math.cos(rad)).roundToInt()
                    val sy = (cy + r * kotlin.math.sin(rad)).roundToInt()
                    if (sx in 2 until (w - 2) && sy in 2 until (h - 2) && !dilatedMask[sy * w + sx]) {
                        workPixels[idx] = srcPixels[sy * w + sx]
                        break
                    }
                }
            }
        }

        val workBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        workBmp.setPixels(workPixels, 0, w, 0, 0, w, h)

        val newMaskBmp = renderRotatedClockHandsMask(w, h, scale, templates, newAngles)
        val outCanvas = Canvas(workBmp)
        val blurRadius = (min(w, h) * 0.014f).coerceAtLeast(2f)
        val shadowBlurPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            maskFilter = android.graphics.BlurMaskFilter(
                blurRadius,
                android.graphics.BlurMaskFilter.Blur.NORMAL
            )
        }
        val offset = IntArray(2)
        val shadowAlpha = newMaskBmp.extractAlpha(shadowBlurPaint, offset)
        val shadowDrawPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x32000000
        }
        outCanvas.drawBitmap(shadowAlpha, offset[0].toFloat(), offset[1].toFloat(), shadowDrawPaint)
        shadowAlpha.recycle()

        val handPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = android.graphics.PorterDuffColorFilter(
                sampledColor,
                android.graphics.PorterDuff.Mode.SRC_IN
            )
        }
        outCanvas.drawBitmap(newMaskBmp, 0f, 0f, handPaint)
        newMaskBmp.recycle()

        return workBmp
    }

    private fun compositeOriginFolderIntoIconWindow(folderIcon: View, origBmp: Bitmap): Bitmap? {
        if (!folderIcon.javaClass.name.contains("OriginFolderIcon")) return null
        if (origBmp.isRecycled || origBmp.width <= 0 || origBmp.height <= 0) return null
        val ctx = folderIcon.context ?: AndroidAppHelper.currentApplication() ?: return null
        val config = ConfigReader.getSnapshot(ctx)
        if (!config.enabled || config.mode != IconMode.LIQUID_GLASS) return null

        val container = try {
            originFolderGetContainerMethod?.invoke(folderIcon) as? ViewGroup
        } catch (_: Throwable) {
            null
        } ?: return null

        val cutouts = ArrayList<TileCutout>()
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i) ?: continue
            if (isFolderClickIconView(child) && !isFolderMiniPreviewIcon(child, child.width, child.height)) {
                val st = trackedViews[child] ?: continue
                if (st.applied) {
                    val off = offsetRelativeToAncestor(child, folderIcon) ?: continue
                    cutouts.add(
                        TileCutout(
                            rect = RectF(off[0] + st.left, off[1] + st.top, off[0] + st.right, off[1] + st.bottom),
                            cornerRadius = st.cornerRadius
                        )
                    )
                }
            } else if (child is ViewGroup && child.javaClass.name.contains("OriginFolderPreview")) {
                for (j in 0 until child.childCount) {
                    val p = child.getChildAt(j) ?: continue
                    if (!isFolderPreviewContainerView(p)) continue
                    val st = trackedViews[p] ?: continue
                    if (st.applied) {
                        val off = offsetRelativeToAncestor(p, folderIcon) ?: continue
                        cutouts.add(
                            TileCutout(
                                rect = RectF(off[0] + st.left, off[1] + st.top, off[0] + st.right, off[1] + st.bottom),
                                cornerRadius = st.cornerRadius
                            )
                        )
                    }
                }
            }
        }
        if (cutouts.isEmpty()) return null

        val glassColors = PaletteResolver.resolveLiquidGlass(LightContextHelper.pinLight(ctx), config)
        val sig = buildGlassSignature(config, glassColors)
        val w = origBmp.width
        val h = origBmp.height
        val snap = glassSnapshotCache[folderIcon]
        val hasValidSnap = snap != null && !snap.bitmap.isRecycled &&
            snap.configSignature == sig && snap.width == w && snap.height == h

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        if (hasValidSnap) {
            canvas.drawBitmap(origBmp, 0f, 0f, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
            val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
            }
            for (tile in cutouts) {
                canvas.drawRoundRect(tile.rect, tile.cornerRadius, tile.cornerRadius, clearPaint)
                drawRoundedSnapshotCutout(canvas, snap!!.bitmap, tile.rect, tile.cornerRadius, srcRect = tile.rect)
            }
        } else {
            for (tile in cutouts) {
                LiquidGlassRenderer.drawTranslucentGlassTile(canvas, tile.rect, tile.cornerRadius, glassColors)
            }
            canvas.drawBitmap(origBmp, 0f, 0f, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        }
        return out
    }

    private fun drawRoundedSnapshotCutout(
        canvas: Canvas,
        snapBmp: Bitmap,
        dstRect: RectF,
        cornerRadius: Float,
        srcRect: RectF? = null
    ) {
        val layerId = canvas.saveLayer(dstRect, null)
        val drawPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val src = srcRect?.let {
            Rect(
                it.left.roundToInt().coerceIn(0, snapBmp.width),
                it.top.roundToInt().coerceIn(0, snapBmp.height),
                it.right.roundToInt().coerceIn(0, snapBmp.width),
                it.bottom.roundToInt().coerceIn(0, snapBmp.height)
            )
        }
        canvas.drawBitmap(snapBmp, src, dstRect, drawPaint)
        val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        }
        canvas.drawRoundRect(dstRect, cornerRadius, cornerRadius, maskPaint)
        canvas.restoreToCount(layerId)
    }

    private fun offsetRelativeToAncestor(view: View, ancestor: View): IntArray? {
        var dx = 0
        var dy = 0
        var cur: View? = view
        while (cur != null && cur !== ancestor) {
            dx += cur.left
            dy += cur.top
            val p = cur.parent
            cur = if (p is View) p else null
        }
        return if (cur === ancestor) intArrayOf(dx, dy) else null
    }

    private fun findAncestorOriginFolderIcon(view: View): View? {
        var cur: Any? = view.parent
        while (cur is View) {
            if (cur.javaClass.name.contains("OriginFolderIcon")) return cur
            cur = cur.parent
        }
        return null
    }

    private fun measureAnyAlphaBounds(bmp: Bitmap): Rect? {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return null
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        var minX = w
        var minY = h
        var maxX = -1
        var maxY = -1
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                if ((pixels[row + x] ushr 24) != 0) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        return if (maxX >= minX && maxY >= minY) Rect(minX, minY, maxX + 1, maxY + 1) else null
    }

    private fun hasVisibleNonZeroPixels(bmp: Bitmap): Boolean {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return false
        val pts = intArrayOf(w / 2, h / 2, w / 4, h / 4, (w * 3) / 4, (h * 3) / 4, w / 8, h / 2)
        var i = 0
        while (i + 1 < pts.size) {
            if ((bmp.getPixel(pts[i].coerceIn(0, w - 1), pts[i + 1].coerceIn(0, h - 1)) ushr 24) != 0) {
                return true
            }
            i += 2
        }
        return false
    }

    private fun isFolderClickIconView(view: View): Boolean {
        return view.javaClass.name.contains("OriginFolderClickIcon")
    }

    private fun isFolderMiniPreviewIcon(view: View, viewW: Int, viewH: Int): Boolean {
        if (min(viewW, viewH) < 76) return true
        val iconType = readFolderClickIconType(view)
        return iconType != 0
    }

    private fun readFolderClickIconType(view: View): Int {
        return try {
            (folderClickGetIconTypeMethod?.invoke(view) as? Int) ?: 0
        } catch (_: Throwable) {
            0
        }
    }

    private fun readFolderTransparentInsetPx(view: View): Float {
        return try {
            (folderClickGetTransparentSizeMethod?.invoke(view) as? Float) ?: 0f
        } catch (_: Throwable) {
            0f
        }
    }

    private fun readSquareIconCornerRadiusPx(view: View): Float {
        return try {
            (squareIconCornerRadiusField?.getFloat(view)) ?: 0f
        } catch (_: Throwable) {
            0f
        }
    }

    /**
     * Computes exact corner radius for closed-folder 117x117 tiles matched proportionally to 1x1
     * ItemIcon's corner radius so closing an opened folder has ZERO corner curvature snap!
     */
    private fun resolveProportionalFolderCornerRadius(
        tileSizePx: Float,
        cl: ClassLoader,
        folderClickView: View? = null
    ): Float {
        val base1x1 = canonical1x1SizePx.takeIf { it in 120..260 }?.toFloat() ?: 186f
        val r1x1 = resolveCornerRadiusPx(1, 1, base1x1, base1x1, cl)
        val scaled = r1x1 * (tileSizePx / base1x1)
        if (scaled > 4f && scaled <= tileSizePx * 0.50f) {
            return scaled
        }
        val x3 = folderClickView?.let { readSquareIconCornerRadiusPx(it) } ?: 0f
        return if (x3 > 2f && x3 <= tileSizePx * 0.50f) x3 else tileSizePx * 0.245f
    }

    private fun shouldIgnoreViewClass(view: View): Boolean {
        val name = view.javaClass.name
        return name.contains("OriginFolderPreview") ||
            name.contains("FolderIcon")
    }

    private fun extractPackageName(view: View): String? {
        return try {
            val info = itemIconGetInfoMethod?.invoke(view) ?: view.tag ?: return null
            val pkg = XposedHelpers.callMethod(info, "getPackageName") as? String
            if (!pkg.isNullOrBlank()) pkg else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun extractSpan(view: View): Pair<Int, Int> {
        try {
            val cellSpan = itemIconGetCellAndSpanMethod?.invoke(view)
            if (cellSpan != null) {
                val cField = cellSpanCField ?: try {
                    cellSpan.javaClass.getDeclaredField("c").apply { isAccessible = true }.also {
                        cellSpanCField = it
                    }
                } catch (_: Throwable) {
                    null
                }
                val dField = cellSpanDField ?: try {
                    cellSpan.javaClass.getDeclaredField("d").apply { isAccessible = true }.also {
                        cellSpanDField = it
                    }
                } catch (_: Throwable) {
                    null
                }
                val sx = (cField?.getInt(cellSpan) ?: 1).coerceAtLeast(1)
                val sy = (dField?.getInt(cellSpan) ?: 1).coerceAtLeast(1)
                return sx to sy
            }
        } catch (_: Throwable) {
        }
        return 1 to 1
    }

    private fun resolveCornerRadiusPx(
        spanX: Int,
        spanY: Int,
        rectW: Float,
        rectH: Float,
        cl: ClassLoader
    ): Float {
        val minor = min(rectW, rectH)
        try {
            val deformMgr = deformMgrB0Method?.invoke(null)
            if (deformMgr != null && deformMgrCMethod != null) {
                val r = (deformMgrCMethod!!.invoke(deformMgr, spanX, spanY) as? Int) ?: 0
                if (r > 0 && r <= (minor * 0.52f)) {
                    return r.toFloat()
                }
            }
        } catch (_: Throwable) {
        }
        return minor * 0.24f
    }

    private fun buildGlassSignature(config: ModuleConfig, colors: LiquidGlassColors): String {
        return "${config.mode.name}|${colors.tintMode.name}|${colors.glassTintRgb}|" +
            "${colors.glassTintOpacity}|${colors.strokeLightColor}|${colors.glyphColor}"
    }

    private fun resolveSdkReflection(cl: ClassLoader) {
        if (sdkResolved) return
        synchronized(reflectionLock) {
            if (sdkResolved) return
            try {
                val materialClass = Class.forName("com.spacesystem.materialsdk.Material", false, cl)
                val callbackClass = Class.forName("com.spacesystem.materialsdk.Material\$f", false, cl)
                val builderClass = Class.forName("com.spacesystem.materialsdk.b", false, cl)
                val maskParamsClass = Class.forName("com.spacesystem.materialsdk.a", false, cl)
                val maskBuilderClass = Class.forName("com.spacesystem.materialsdk.a\$a", false, cl)
                val maskLayerClass = Class.forName("ok.f0", false, cl)

                materialTMethod = try {
                    materialClass.getDeclaredMethod("t", View::class.java, callbackClass)
                        .apply { isAccessible = true }
                } catch (_: Throwable) {
                    null
                }
                materialSMethod = try {
                    materialClass.getDeclaredMethod("s", View::class.java)
                        .apply { isAccessible = true }
                } catch (_: Throwable) {
                    null
                }
                materialClearAndRemoveMethod = try {
                    materialClass.getDeclaredMethod("l", View::class.java)
                        .apply { isAccessible = true }
                } catch (_: Throwable) {
                    null
                }

                val bnlClass = try {
                    Class.forName("bn.l", false, cl)
                } catch (_: Throwable) {
                    null
                }
                if (bnlClass != null) {
                    materialCallbackObj = try {
                        bnlClass.getDeclaredField("a").apply { isAccessible = true }.get(null)
                    } catch (_: Throwable) {
                        null
                    }
                    clearMaterialMethod = try {
                        bnlClass.getDeclaredMethod("h", View::class.java).apply { isAccessible = true }
                    } catch (_: Throwable) {
                        null
                    }
                }

                builderA0Method = builderClass.getDeclaredMethod(
                    "a0",
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!
                ).apply { isAccessible = true }
                builderIMethod = findMethodOrNull(builderClass, "I", Boolean::class.javaPrimitiveType!!)
                builderH0Method = findMethodOrNull(builderClass, "h0", Int::class.javaPrimitiveType!!)
                builderFMethod = findMethodOrNull(builderClass, "F", Int::class.javaPrimitiveType!!)
                builderWMethod = findMethodOrNull(
                    builderClass,
                    "W",
                    Float::class.javaPrimitiveType!!,
                    Float::class.javaPrimitiveType!!
                )
                builderYMethod = findMethodOrNull(
                    builderClass,
                    "Y",
                    Int::class.javaPrimitiveType!!,
                    Float::class.javaPrimitiveType!!,
                    Float::class.javaPrimitiveType!!,
                    Float::class.javaPrimitiveType!!,
                    Float::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                    Float::class.javaPrimitiveType!!
                )
                builderE0Method = findMethodOrNull(builderClass, "e0", maskParamsClass)
                builderC0Method = findMethodOrNull(builderClass, "c0", Float::class.javaPrimitiveType!!)
                builderJ0Method = findMethodOrNull(builderClass, "j0", Int::class.javaPrimitiveType!!)
                builderB0Method = findMethodOrNull(builderClass, "b0", Float::class.javaPrimitiveType!!)
                builderI0Method = findMethodOrNull(builderClass, "i0", Boolean::class.javaPrimitiveType!!)
                builderG0Method = findMethodOrNull(builderClass, "g0", Boolean::class.javaPrimitiveType!!)
                builderL0Method = findMethodOrNull(builderClass, "l0", RectF::class.java)
                builderM0Method = findMethodOrNull(
                    builderClass,
                    "m0",
                    RectF::class.java,
                    Float::class.javaPrimitiveType!!
                )
                builderVMethod = findMethodOrNull(builderClass, "V", Int::class.javaPrimitiveType!!)
                builderDMethod = builderClass.getDeclaredMethod("D").apply { isAccessible = true }

                blurMaskBuilderCtor = maskBuilderClass.getDeclaredConstructor(
                    Float::class.javaPrimitiveType!!,
                    Float::class.javaPrimitiveType!!
                ).apply { isAccessible = true }
                blurMaskBuilderGMethod = maskBuilderClass.getDeclaredMethod("g", maskLayerClass)
                    .apply { isAccessible = true }
                blurMaskBuilderIMethod = maskBuilderClass.getDeclaredMethod(
                    "i",
                    Float::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!
                ).apply { isAccessible = true }
                blurMaskBuilderHMethod = maskBuilderClass.getDeclaredMethod("h")
                    .apply { isAccessible = true }
                maskLayerCtor = maskLayerClass.getDeclaredConstructor(
                    Int::class.javaPrimitiveType!!,
                    Float::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!
                ).apply { isAccessible = true }

                try {
                    setBatchTypeMethod = View::class.java.getMethod(
                        "setLiquidGlassBatchType",
                        Int::class.javaPrimitiveType!!
                    ).apply { isAccessible = true }
                } catch (_: Throwable) {
                }

                try {
                    setMaterialAlphaMethod = View::class.java.getDeclaredMethod(
                        "setMaterialAlpha",
                        Float::class.javaPrimitiveType!!
                    ).apply { isAccessible = true }
                } catch (_: Throwable) {
                }

                try {
                    viewClearMaterialMethod = View::class.java.getDeclaredMethod(
                        "clearMaterial"
                    ).apply { isAccessible = true }
                } catch (_: Throwable) {
                }

                try {
                    val x3bClass = Class.forName("x3.b", false, cl)
                    deformMgrB0Method = x3bClass.getDeclaredMethod("b0").apply { isAccessible = true }
                    deformMgrCMethod = x3bClass.getDeclaredMethod(
                        "c",
                        Int::class.javaPrimitiveType!!,
                        Int::class.javaPrimitiveType!!
                    ).apply { isAccessible = true }
                } catch (_: Throwable) {
                }

                try {
                    val itemIconClass = Class.forName("com.bbk.launcher2.icon.ItemIcon", false, cl)
                    itemIconGetInfoMethod = findMethodOrNull(itemIconClass, "getInfo")
                    itemIconGetCellAndSpanMethod = findMethodOrNull(itemIconClass, "getCellAndSpan")
                    val qClass = Class.forName("com.bbk.launcher2.launcherCommon.util.q", false, cl)
                    cellSpanCField = qClass.getDeclaredField("c").apply { isAccessible = true }
                    cellSpanDField = qClass.getDeclaredField("d").apply { isAccessible = true }
                } catch (_: Throwable) {
                }

                try {
                    val folderClickClass = Class.forName("com.bbk.launcher2.folder.OriginFolderClickIcon", false, cl)
                    folderClickGetIconTypeMethod = findMethodOrNull(folderClickClass, "getIconType")
                    folderClickGetTransparentSizeMethod = findMethodOrNull(folderClickClass, "getIconDrawableTransparentSize")
                    val squareIconClass = Class.forName("com.bbk.launcher2.icon.morph.SquareIcon", false, cl)
                    squareIconCornerRadiusField = squareIconClass.getDeclaredField("x3").apply { isAccessible = true }
                    val previewContainerClass = Class.forName("com.bbk.launcher2.folder.ContainerForPreviewInFolder", false, cl)
                    previewContainerGetBgMethod = findMethodOrNull(previewContainerClass, "getBackgroundPreviewDrawable")
                } catch (_: Throwable) {
                }

                try {
                    val customItemClass = Class.forName("com.bbk.launcher2.folder.OriginFolderCustomItemIcon", false, cl)
                    customItemGetStartAlphaMethod = findMethodOrNull(customItemClass, "getCustomStartAlpha")
                    customItemGetEndAlphaMethod = findMethodOrNull(customItemClass, "getCustomEndAlpha")
                } catch (_: Throwable) {
                }

                try {
                    val n1bClass = Class.forName("a3.n1\$b", false, cl)
                    n1bBigViewsField = n1bClass.getDeclaredField("b").apply { isAccessible = true }
                    n1bSmallViewsField = n1bClass.getDeclaredField("c").apply { isAccessible = true }
                    n1bExtraViewsField = n1bClass.getDeclaredField("d").apply { isAccessible = true }
                    n1bExtraSmallViewsField = n1bClass.getDeclaredField("e").apply { isAccessible = true }
                    n1bSmallBgListField = n1bClass.getDeclaredField("l").apply { isAccessible = true }
                    n1bIsOpenField = n1bClass.getDeclaredField("j").apply { isAccessible = true }
                    n1bManagerField = n1bClass.getDeclaredField("m").apply { isAccessible = true }

                    val n1cClass = Class.forName("a3.n1\$c", false, cl)
                    n1cViewsField = n1cClass.getDeclaredField("b").apply { isAccessible = true }
                    n1cIsOpenField = n1cClass.getDeclaredField("c").apply { isAccessible = true }
                    n1cManagerField = n1cClass.getDeclaredField("d").apply { isAccessible = true }

                    val n1eClass = Class.forName("a3.n1\$e", false, cl)
                    n1eViewsField = n1eClass.getDeclaredField("c").apply { isAccessible = true }
                    n1eAlphaTypeField = n1eClass.getDeclaredField("d").apply { isAccessible = true }

                    val c0Class = Class.forName("nb.c0", false, cl)
                    c0LayersField = c0Class.getDeclaredField("w").apply { isAccessible = true }
                    c0IsReverseField = c0Class.getDeclaredField("i").apply { isAccessible = true }
                    c0D0Field = c0Class.getDeclaredField("E").apply { isAccessible = true }
                    val d0Class = Class.forName("a3.d0", false, cl)
                    d0BaseScaleField = d0Class.getDeclaredField("o").apply { isAccessible = true }
                    val c0bClass = Class.forName("nb.c0\$b", false, cl)
                    c0LayerBigViewsField = c0bClass.getDeclaredField("c").apply { isAccessible = true }
                    c0LayerExtraViewsField = c0bClass.getDeclaredField("d").apply { isAccessible = true }
                    c0LayerSmallBgField = c0bClass.getDeclaredField("e").apply { isAccessible = true }
                    c0LayerGViewsField = c0bClass.getDeclaredField("g").apply { isAccessible = true }
                    c0LayerHViewsField = c0bClass.getDeclaredField("h").apply { isAccessible = true }
                    val c0cClass = Class.forName("nb.c0\$c", false, cl)
                    c0AnimDataClosedScaleField = c0cClass.getDeclaredField("i").apply { isAccessible = true }
                } catch (_: Throwable) {
                }

                try {
                    val originFolderIconClass = Class.forName("com.bbk.launcher2.folder.OriginFolderIcon", false, cl)
                    originFolderGetContainerMethod = findMethodOrNull(
                        originFolderIconClass,
                        "getContainerForIconInFolder"
                    )
                    val f4dClass = Class.forName("f4.d", false, cl)
                    f4dGetAppTransMethod = findMethodOrNull(f4dClass, "O")
                    val appTransApiClass = Class.forName("apptransition.y", false, cl)
                    appTransGetExecutorMethod = findMethodOrNull(appTransApiClass, "r0")
                    appTransIsRunningMethod = findMethodOrNull(appTransApiClass, "isAppOpenOrCloseAnimationRunning")
                    val eiClass = Class.forName("e.i", false, cl)
                    eiSetViewAlphaMethod = findMethodOrNull(
                        eiClass,
                        "e",
                        View::class.java,
                        Float::class.javaPrimitiveType!!
                    )
                    val vriClass = Class.forName("android.view.ViewRootImpl", false, cl)
                    viewRootImplClass = vriClass
                    viewRootSurfaceField = vriClass.getDeclaredField("mSurface").apply { isAccessible = true }
                } catch (_: Throwable) {
                }

                sdkAvailable = (materialTMethod != null || materialSMethod != null) &&
                    builderA0Method != null &&
                    builderDMethod != null &&
                    blurMaskBuilderCtor != null &&
                    maskLayerCtor != null
                XposedBridge.log("$TAG: LiquidGlassViewHooks MaterialSDK resolved=$sdkAvailable")
            } catch (t: Throwable) {
                sdkAvailable = false
                XposedBridge.log("$TAG: LiquidGlassViewHooks MaterialSDK reflection failed: ${t.message}")
            } finally {
                sdkResolved = true
            }
        }
    }

    private fun findMethodOrNull(clazz: Class<*>, name: String, vararg params: Class<*>): Method? {
        return try {
            clazz.getDeclaredMethod(name, *params).apply { isAccessible = true }
        } catch (_: Throwable) {
            try {
                clazz.getMethod(name, *params).apply { isAccessible = true }
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun hookMethodSafe(
        clazz: Class<*>,
        methodName: String,
        vararg paramTypes: Class<*>,
        callbackFactory: () -> XC_MethodHook
    ) {
        try {
            val args = Array<Any>(paramTypes.size + 1) { idx ->
                if (idx < paramTypes.size) paramTypes[idx] else callbackFactory()
            }
            XposedHelpers.findAndHookMethod(clazz, methodName, *args)
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: LiquidGlassViewHooks hook ${clazz.simpleName}.$methodName failed: ${t.message}")
        }
    }
}
