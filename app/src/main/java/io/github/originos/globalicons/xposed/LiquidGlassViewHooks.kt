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
import android.provider.Settings
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import io.github.originos.globalicons.config.IconMode
import io.github.originos.globalicons.config.ModuleConfig
import io.github.originos.globalicons.render.LiquidGlassColors
import io.github.originos.globalicons.render.LiquidGlassMath
import io.github.originos.globalicons.render.PaletteResolver
import io.github.originos.globalicons.xposed.LauncherSymbolResolver.LauncherSymbols
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Applies OriginOS 7's native GPU hardware Liquid Glass directly onto live Launcher icon views
 * (`ItemIcon`, `AppIcon`, `MorphItemIcon`, `SquareIcon`, `OriginFolderClickIcon`,
 * `ContainerForPreviewInFolder`, `OriginFolderCustomItemIcon`) using unobfuscated `android.view.View`
 * Material APIs and dynamic DEX-resolved Launcher hooks for universal OriginOS 7 compatibility.
 */
object LiquidGlassViewHooks {
    private const val TAG = "OGIcons"
    private const val LAUNCHER_PACKAGE = "com.bbk.launcher2"
    private const val POWER_SAVE_TYPE_SETTING = "power_save_type"
    private const val POWER_SAVE_TYPE_NORMAL = 1
    private const val POWER_SAVE_TYPE_LOW_POWER = 2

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
    private val suppressedMiniAnimViews: MutableSet<View> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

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

    private val viewAlphaHiddenIcons: MutableSet<View> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

    private val inOriginFolderSnapshot = ThreadLocal<Boolean>()
    private val bypassPowerSaveBlurHook = ThreadLocal<Boolean>()

    @Volatile
    private var blurModelInstanceRef: WeakReference<Any>? = null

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

    @Volatile
    private var symbolsRef: LauncherSymbols? = null

    private val reflectionLock = Any()

    @Volatile
    private var viewApiResolved = false

    @Volatile
    private var hardwareGlassSupported = false

    @Volatile
    private var canonical1x1SizePx = 0

    @Volatile
    private var canonical1x1TopPx = -1f

    @Volatile
    private var folderAnimTagId = 0

    @Volatile
    private var folderAnimTagResolved = false

    // Direct unobfuscated android.view.View Material / Liquid Glass APIs
    private var viewSetMaterialMethod: Method? = null
    private var viewEnableG2StyleMethod: Method? = null
    private var viewSetMaterialFps1Method: Method? = null
    private var viewSetMaterialFps2Method: Method? = null
    private var viewChooseBlurIterMethod: Method? = null
    private var viewSetGlassEffectMethod: Method? = null
    private var viewSetInnerStroke7Method: Method? = null
    private var viewSetInnerStroke6Method: Method? = null
    private var viewSetMaterialCustomized13Method: Method? = null
    private var viewSetMaterialCustomized10Method: Method? = null
    private var viewSetCornerRadiusMethod: Method? = null
    private var viewSetGroupIdMethod: Method? = null
    private var viewSetMaterialAlphaMethod: Method? = null
    private var viewSetForceUpdateBgMethod: Method? = null
    private var viewSetDrawOnHwUnderlayMethod: Method? = null
    private var viewSetRegionRadiusMethod: Method? = null
    private var viewSetRegionMethod: Method? = null
    private var viewSetBlurDynColorMethod: Method? = null
    private var viewSetBatchTypeMethod: Method? = null
    private var viewClearMaterialMethod: Method? = null

    // Direct unobfuscated android.view.VivoAsyncAnimBoost handles
    private var animBoostResolved = false
    private var animBoostGetInstanceMethod: Method? = null
    private var animBoostGetLooperMethod: Method? = null
    private var animBoostSetViewAlphaMethod: Method? = null
    private var animBoostClearAlphaDirtyMethod: Method? = null

    // Unobfuscated / resolved Launcher View reflection handles
    private var cachedItemIconClass: Class<*>? = null
    private var baseDragViewClass: Class<*>? = null
    private var baseDragViewGetOriginViewMethod: Method? = null
    private var baseDragViewGetBitmapMethod: Method? = null
    private var baseDragViewGetBlurSizeOutlineMethod: Method? = null
    private var itemIconGetInfoMethod: Method? = null
    private var itemIconGetCellAndSpanMethod: Method? = null
    private var cellSpanFallbackXField: Field? = null
    private var cellSpanFallbackYField: Field? = null
    private var folderClickGetIconTypeMethod: Method? = null
    private var folderClickGetTransparentSizeMethod: Method? = null
    private var squareIconCornerRadiusField: Field? = null
    private var previewContainerGetBgMethod: Method? = null
    private var customItemGetStartAlphaMethod: Method? = null
    private var customItemGetEndAlphaMethod: Method? = null
    private var originFolderGetContainerMethod: Method? = null
    private var appTransIsRunningMethod: Method? = null
    private var viewRootImplClass: Class<*>? = null
    private var viewRootSurfaceField: Field? = null

    // Structural per-class field caches for R8-obfuscated folder animation helpers
    private val listFieldsCache = ConcurrentHashMap<Class<*>, List<Field>>()
    private val c0LayersFieldCache = ConcurrentHashMap<Class<*>, Field?>()
    private val c0D0FieldCache = ConcurrentHashMap<Class<*>, Field?>()

    private const val TOUCH_CAPTURE_FRESH_MS = 600L
    private const val MAX_IDLE_CAPTURE_RETRIES = 8

    @Volatile
    private var idleCaptureRetryCount = 0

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

    fun isHardwareLiquidGlassSupported(): Boolean {
        resolveViewMaterialReflection()
        return hardwareGlassSupported
    }

    fun install(lpparam: XC_LoadPackage.LoadPackageParam, symbols: LauncherSymbols? = null) {
        if (lpparam.packageName != LAUNCHER_PACKAGE) return
        val cl = lpparam.classLoader
        symbolsRef = symbols
        resolveViewMaterialReflection()
        resolveLauncherViewReflection(cl, symbols)
        installPowerSaveBlurHooks(symbols)

        val itemIconClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.icon.ItemIcon",
            cl
        )
        if (itemIconClass == null) {
            XposedBridge.log("$TAG: ItemIcon not found for LiquidGlassViewHooks")
            return
        }

        val previewContainerClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.folder.ContainerForPreviewInFolder",
            cl
        )
        val customItemIconClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.folder.OriginFolderCustomItemIcon",
            cl
        )
        val dragViewClass = baseDragViewClass

        // Hook View attach/detach/layout once at android.view.View level (avoids subclass
        // NoSuchMethodError warnings and catches all icon/folder/drag subclasses uniformly).
        hookMethodSafe(View::class.java, "onAttachedToWindow") {
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    if (!isTrackedGlassCandidate(view, itemIconClass, previewContainerClass, customItemIconClass, dragViewClass)) {
                        return
                    }
                    scheduleViewSync(view, cl)
                }
            }
        }

        hookMethodSafe(View::class.java, "onDetachedFromWindow") {
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    if (!isTrackedGlassCandidate(view, itemIconClass, previewContainerClass, customItemIconClass, dragViewClass)) {
                        return
                    }
                    lastMiniGlassAlpha.remove(view)
                    suppressedMiniAnimViews.remove(view)
                    viewAlphaHiddenIcons.remove(view)
                    glassSnapshotCache.remove(view)
                    if (!isDragView(view) || trackedViews[view]?.applied == true) {
                        clearGlassFromView(view)
                    }
                    trackedViews.remove(view)
                }
            }
        }

        hookMethodSafe(
            View::class.java,
            "layout",
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!
        ) {
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    if (!isTrackedGlassCandidate(view, itemIconClass, previewContainerClass, customItemIconClass, dragViewClass)) {
                        return
                    }
                    scheduleViewSync(view, cl)
                }
            }
        }

        // Dynamic ItemIcon drawable alpha change (app open/close async alpha sync)
        symbols?.itemIconDrawableAlphaMethod?.let { alphaMethod ->
            hookResolvedMethodSafe(alphaMethod, "ItemIcon.setDrawableAlpha") {
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? View ?: return
                        val alpha = (param.args.getOrNull(0) as? Int) ?: return
                        handleItemIconDrawableAlphaChange(view, alpha)
                    }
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

        hookAllMethodsSafe(itemIconClass, "setCompoundDrawablesFromCache") {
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

        if (previewContainerClass != null) {
            hookAllMethodsSafe(previewContainerClass, "setBackgroundPreviewDrawable") {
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
            hookAllMethodsSafe(morphIconClass, "setCompoundDrawablesFromCache") {
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? View ?: return
                        scheduleViewSync(view, cl)
                    }
                }
            }
            val morphDrawHook = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    scheduleViewSync(view, cl)
                }
            }
            val resolvedMorphDraw = symbols?.morphIconDrawableMethod
            if (resolvedMorphDraw != null) {
                hookResolvedMethodSafe(resolvedMorphDraw, "MorphItemIcon.drawMethod") { morphDrawHook }
            } else {
                for (m in morphIconClass.declaredMethods) {
                    if (!Modifier.isStatic(m.modifiers) &&
                        m.returnType == Void.TYPE &&
                        m.parameterCount == 2 &&
                        m.parameterTypes[0] == Drawable::class.java &&
                        m.parameterTypes[1] == Int::class.javaPrimitiveType
                    ) {
                        hookResolvedMethodSafe(m, "MorphItemIcon.${m.name}") { morphDrawHook }
                    }
                }
            }
        }

        // Hook OriginFolderClickIcon drawable/state updaters generically by signature
        val folderClickIconClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.folder.OriginFolderClickIcon",
            cl
        )
        if (folderClickIconClass != null) {
            val resyncHook = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    scheduleViewSync(view, cl)
                }
            }
            for (m in folderClickIconClass.declaredMethods) {
                if (Modifier.isStatic(m.modifiers) || m.returnType != Void.TYPE) continue
                val p = m.parameterTypes
                val isSingleDrawable = p.size == 1 && p[0] == Drawable::class.java
                val isDrawableWithInfo = p.size == 2 && p[0] == Drawable::class.java && !p[1].isPrimitive
                if (isSingleDrawable || isDrawableWithInfo) {
                    hookResolvedMethodSafe(m, "OriginFolderClickIcon.${m.name}") { resyncHook }
                }
            }
            hookAllMethodsSafe(folderClickIconClass, "onFolderStateChange") {
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? View ?: return
                        scheduleViewSync(view, cl)
                    }
                }
            }
        }

        val floatingIconClass = XposedHelpers.findClassIfExists(
            "com.android.quickstep.VivoLauncherFloatingIconView",
            cl
        )
        if (floatingIconClass != null) {
            hookAllMethodsSafe(floatingIconClass, "getMaskIconScale") {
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

        // Prevent IconControllerUtils from skipping our 0x01000000 squircle alpha anchor
        symbols?.iconCtrlPaddingMethod?.let { paddingMethod ->
            hookResolvedMethodSafe(paddingMethod, "IconControllerUtils.padding") {
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val ctx = AndroidAppHelper.currentApplication() ?: return
                        val config = ConfigReader.getSnapshot(ctx)
                        if (!config.enabled || config.mode != IconMode.LIQUID_GLASS) return
                        val bmp = param.args.getOrNull(0) as? Bitmap ?: return
                        if (bmp.isRecycled) return
                        if (bmp.width <= 600 && bmp.height <= 600) {
                            val thresholdIdx = param.args.lastIndex
                            val threshold = (param.args.getOrNull(thresholdIdx) as? Int) ?: return
                            if (threshold > 0) {
                                param.args[thresholdIdx] = 0
                            }
                        }
                    }
                }
            }
        }

        // Suppress milky-gray preview tiles in FolderIconUtilities (both static and animated preview BGs)
        symbols?.folderStaticPreviewBgMethod?.let { staticBgMethod ->
            hookResolvedMethodSafe(staticBgMethod, "FolderIconUtilities.staticPreviewBg") {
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
        symbols?.folderAnimPreviewBgMethods.orEmpty().forEach { m ->
            hookResolvedMethodSafe(m, "FolderIconUtilities.${m.name}") { animPreviewBgHook }
        }

        // Dynamic OriginFolderAnimManager hooks (open/close animations & seamless preview tile crossfade)
        symbols?.folderAnimStartRunnableClass?.let { startRunnableCls ->
            hookMethodSafe(startRunnableCls, "run") {
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        handleN1AnimStart(param.thisObject, cl)
                    }
                }
            }
        }
        symbols?.folderAnimSpringListenerMethods.orEmpty().forEach { listenerMethod ->
            hookResolvedMethodSafe(listenerMethod, "OriginFolderAnim.springListener") {
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        handleSpringAnimFrame(param.thisObject, cl)
                    }
                }
            }
        }
        symbols?.folderAnimReverseMethod?.let { revMethod ->
            hookResolvedMethodSafe(revMethod, "OriginFolderAnim.reverse") {
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val reversed = (param.result as? Boolean) ?: false
                        if (!reversed) return
                        val newIsOpen = (param.args.getOrNull(0) as? Boolean) ?: return
                        handleN1ReverseAnim(param.thisObject, newIsOpen, cl)
                    }
                }
            }
        }
        symbols?.folderAnimPreFrameMethod?.let { preFrameMethod ->
            hookResolvedMethodSafe(preFrameMethod, "OriginFolderAnim.preFrame") {
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val bigViews = param.args.getOrNull(0) as? List<*> ?: emptyList<Any>()
                        val extraViews = param.args.getOrNull(1) as? List<*> ?: emptyList<Any>()
                        val smallBgView = param.args.getOrNull(2) as? View
                        val gViews = param.args.getOrNull(3) as? List<*> ?: emptyList<Any>()
                        val hViews = param.args.getOrNull(4) as? List<*> ?: emptyList<Any>()
                        val isOpen = (param.args.getOrNull(5) as? Boolean) ?: return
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
        symbols?.folderAnimEndMethod?.let { endMethod ->
            hookResolvedMethodSafe(endMethod, "OriginFolderAnim.end") {
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val isOpen = (param.args.getOrNull(0) as? Boolean) ?: return
                        handleN1AnimEnd(param.thisObject, isOpen, cl)
                    }
                }
            }
        }
        symbols?.folderAnimHwLayerMethod?.let { hwLayerMethod ->
            hookResolvedMethodSafe(hwLayerMethod, "OriginFolderAnim.setHwLayer") {
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val enableHw = (param.args.getOrNull(1) as? Boolean) ?: return
                        if (!enableHw) return
                        val view = param.args.getOrNull(0) as? View ?: return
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

        val originFolderMainClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.folder.OriginFolderMain",
            cl
        )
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

        symbols?.baseIconSnapshotMethod?.let { baseSnapMethod ->
            hookResolvedMethodSafe(baseSnapMethod, "BaseIconInfoHelper.snapshot") {
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.args.getOrNull(0) as? View ?: return
                        val origBmp = param.result as? Bitmap ?: return
                        val replaced = compositeLiquidGlassIntoIconWindow(view, origBmp)
                        if (replaced != null) {
                            param.result = replaced
                        }
                    }
                }
            }
        }

        symbols?.originFolderSnapshotMethod?.let { folderSnapMethod ->
            hookResolvedMethodSafe(folderSnapMethod, "OriginFolderInfoHelper.snapshot") {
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

        symbols?.getViewBitmapMethod?.let { viewBmpMethod ->
            hookResolvedMethodSafe(viewBmpMethod, "IconUtilities.getViewBitmap") {
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (inOriginFolderSnapshot.get() != true) return
                        val folderIcon = param.args.getOrNull(0) as? View ?: return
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

    private fun installPowerSaveBlurHooks(symbols: LauncherSymbols?) {
        val getPs = symbols?.blurModelGetPowerSaveMethod
        val setPs = symbols?.blurModelSetPowerSaveMethod
        val psField = symbols?.blurModelPowerSaveField

        if (getPs != null) {
            hookResolvedMethodSafe(getPs, "BlurModel.getPowerSaveType") {
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val model = param.thisObject ?: return
                        blurModelInstanceRef = WeakReference(model)
                        if ((param.result as? Int) != POWER_SAVE_TYPE_LOW_POWER) return
                        val ctx = AndroidAppHelper.currentApplication() ?: return
                        val config = ConfigReader.getSnapshot(ctx)
                        if (!config.enabled || config.mode != IconMode.LIQUID_GLASS) return
                        try {
                            psField?.setInt(model, POWER_SAVE_TYPE_NORMAL)
                        } catch (_: Throwable) {
                        }
                        param.result = POWER_SAVE_TYPE_NORMAL
                    }
                }
            }
        }

        if (setPs != null) {
            hookResolvedMethodSafe(setPs, "BlurModel.setPowerSaveType") {
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val model = param.thisObject ?: return
                        blurModelInstanceRef = WeakReference(model)
                        if (bypassPowerSaveBlurHook.get() == true) return
                        if ((param.args.getOrNull(0) as? Int) != POWER_SAVE_TYPE_LOW_POWER) return
                        val ctx = AndroidAppHelper.currentApplication() ?: return
                        val config = ConfigReader.getSnapshot(ctx)
                        if (!config.enabled || config.mode != IconMode.LIQUID_GLASS) return
                        param.args[0] = POWER_SAVE_TYPE_NORMAL
                    }
                }
            }
        }
    }

    private fun resolveLiveBlurModel(): Any? {
        blurModelInstanceRef?.get()?.let { return it }
        val syms = symbolsRef ?: return null
        val getCtrl = syms.blurControllerGetInstanceMethod ?: return null
        return try {
            val ctrl = getCtrl.invoke(null) ?: return null
            val model = syms.blurControllerGetModelMethod?.invoke(ctrl) ?: run {
                val modelCls = syms.blurModelClass ?: return@run null
                ctrl.javaClass.declaredFields.firstOrNull { f ->
                    !Modifier.isStatic(f.modifiers) && f.type == modelCls
                }?.apply { isAccessible = true }?.get(ctrl)
            }
            if (model != null) {
                blurModelInstanceRef = WeakReference(model)
            }
            model
        } catch (_: Throwable) {
            null
        }
    }

    private fun syncPowerSaveBlurPolicy(ctx: Context?, config: ModuleConfig?) {
        if (ctx == null) return
        val syms = symbolsRef ?: return
        val setPs = syms.blurModelSetPowerSaveMethod ?: return
        val psField = syms.blurModelPowerSaveField ?: return
        val model = resolveLiveBlurModel() ?: return
        try {
            val realType = Settings.System.getInt(
                ctx.contentResolver,
                POWER_SAVE_TYPE_SETTING,
                POWER_SAVE_TYPE_NORMAL
            )
            val wantLiquidGlass = config != null && config.enabled && config.mode == IconMode.LIQUID_GLASS
            val desired = if (wantLiquidGlass && realType == POWER_SAVE_TYPE_LOW_POWER) {
                POWER_SAVE_TYPE_NORMAL
            } else {
                realType
            }
            val current = psField.getInt(model)
            if (current != desired) {
                bypassPowerSaveBlurHook.set(true)
                try {
                    setPs.invoke(model, desired)
                } finally {
                    bypassPowerSaveBlurHook.set(false)
                }
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: syncPowerSaveBlurPolicy failed: ${t.message}")
        }
    }

    private fun isTrackedGlassCandidate(
        view: View,
        itemIconClass: Class<*>,
        previewContainerClass: Class<*>?,
        customItemIconClass: Class<*>?,
        dragViewClass: Class<*>?
    ): Boolean {
        return itemIconClass.isInstance(view) ||
            (previewContainerClass != null && previewContainerClass.isInstance(view)) ||
            (customItemIconClass != null && customItemIconClass.isInstance(view)) ||
            (dragViewClass != null && dragViewClass.isInstance(view))
    }

    fun refreshAllAttachedViews(cl: ClassLoader) {
        mainHandler.post {
            glassSnapshotCache.clear()
            val ctx = AndroidAppHelper.currentApplication()
            if (ctx != null) {
                val diskDir = GlassSnapshotDiskCache.resolveCacheDir(ctx)
                pixelCopyHandler.post {
                    GlassSnapshotDiskCache.clearAll(diskDir)
                }
            }
            val config = ctx?.let { ConfigReader.getSnapshot(it) }
            syncPowerSaveBlurPolicy(ctx, config)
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
            if (!isDragView(view) || trackedViews[view]?.applied == true) {
                clearIfApplied(view)
            }
            return
        }

        val viewW = view.width
        val viewH = view.height
        if (viewW <= 0 || viewH <= 0) return

        val glassColors = PaletteResolver.resolveLiquidGlass(LightContextHelper.pinLight(ctx), config)
        val sig = buildGlassSignature(config, glassColors)
        view.rootView?.let { activeLauncherRootRef = WeakReference(it) }

        if (isDragView(view)) {
            syncDragViewOnMainThread(view, viewW, viewH, glassColors, sig)
            return
        }

        if (isFolderPreviewContainerView(view)) {
            if (viewW < 48 || viewH < 48) {
                clearIfApplied(view)
                return
            }
            if (view.background != null) {
                view.background = null
            }
            val minor = min(viewW, viewH).toFloat()
            val cornerRadius = resolveProportionalFolderCornerRadius(minor)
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
            val resetFirst = prev != null && prev.applied && prev.configSignature != sig
            val ok = applyNativeLiquidGlass(view, region, cornerRadius, glassColors, resetFirst)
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

        if (isAnimatedPreviewCustomIconView(view)) {
            if (viewW < 64 || viewH < 64) {
                clearIfApplied(view)
                return
            }
            val region = resolveAnimatedPreviewRect(viewW, viewH)
            val rectW = region.width()
            val rectH = region.height()
            if (rectW < 48f || rectH < 48f) return
            val cornerRadius = resolveCornerRadiusPx(1, 1, rectW, rectH)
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
            val resetFirst = prev != null && prev.applied && prev.configSignature != sig
            val ok = applyNativeLiquidGlass(view, region, cornerRadius, glassColors, resetFirst)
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
            clearIfApplied(view)
            return
        }

        val textView = view as? TextView ?: return
        val topDrawable = try {
            textView.compoundDrawables.getOrNull(1)
        } catch (_: Throwable) {
            null
        } ?: run {
            clearIfApplied(view)
            return
        }

        val isFolderClickIcon = isFolderClickIconView(view)
        val boundsW = topDrawable.bounds.width().let { if (it > 0) it else topDrawable.intrinsicWidth }
        val boundsH = topDrawable.bounds.height().let { if (it > 0) it else topDrawable.intrinsicHeight }
        val minBounds = if (isFolderClickIcon) 24 else 36
        if (boundsW < minBounds || boundsH < minBounds) {
            clearIfApplied(view)
            return
        }

        if (isFolderClickIcon && isFolderMiniPreviewIcon(view, viewW, viewH)) {
            clearIfApplied(view)
            return
        }

        val (spanX, spanY) = if (isFolderClickIcon) (1 to 1) else extractSpan(view)
        val bitmap = (topDrawable as? BitmapDrawable)?.bitmap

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
            clearIfApplied(view)
            return
        }

        val cornerRadius = if (isFolderClickIcon) {
            resolveProportionalFolderCornerRadius(min(rectW, rectH), view)
        } else {
            resolveCornerRadiusPx(spanX, spanY, rectW, rectH)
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
        val resetFirst = prev != null && prev.applied && prev.configSignature != sig
        val ok = applyNativeLiquidGlass(view, region, cornerRadius, glassColors, resetFirst)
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

    private fun syncDragViewOnMainThread(
        dragView: View,
        viewW: Int,
        viewH: Int,
        glassColors: LiquidGlassColors,
        sig: String
    ) {
        val originView = readDragOriginView(dragView) ?: return
        val itemIconCls = cachedItemIconClass ?: return
        // Only apply to dragged app/icon views; leave folders/widgets to Launcher's native blur.
        if (!itemIconCls.isInstance(originView)) return
        val originState = trackedViews[originView]
        if (originState == null || !originState.applied) {
            clearIfApplied(dragView)
            return
        }

        val region = resolveDragViewGlassRect(dragView, viewW, viewH, originView, originState)
        val rectW = region.width()
        val rectH = region.height()
        if (rectW < 32f || rectH < 32f) {
            clearIfApplied(dragView)
            return
        }
        val cornerRadius = originState.cornerRadius
        val prev = trackedViews[dragView]
        if (prev != null && prev.applied && prev.configSignature == sig &&
            LiquidGlassMath.isSubstantiallySameRect(
                prev.left, prev.top, prev.right, prev.bottom,
                region.left, region.top, region.right, region.bottom
            ) &&
            abs(prev.cornerRadius - cornerRadius) <= 0.75f
        ) {
            return
        }
        val resetFirst = prev != null && prev.applied && prev.configSignature != sig
        val ok = applyNativeLiquidGlass(dragView, region, cornerRadius, glassColors, resetFirst)
        if (ok) {
            trackedViews[dragView] = AppliedGlassState(
                configSignature = sig,
                left = region.left,
                top = region.top,
                right = region.right,
                bottom = region.bottom,
                cornerRadius = cornerRadius,
                applied = true
            )
        }
    }

    private fun resolveDragViewGlassRect(
        dragView: View,
        viewW: Int,
        viewH: Int,
        originView: View,
        originState: AppliedGlassState
    ): RectF {
        val vw = viewW.toFloat()
        val vh = viewH.toFloat()
        val tileW = (originState.right - originState.left).coerceIn(32f, vw)
        val tileH = (originState.bottom - originState.top).coerceIn(32f, vh)
        val blurPad = try {
            ((baseDragViewGetBlurSizeOutlineMethod?.invoke(dragView) as? Int) ?: 0).coerceAtLeast(0).toFloat()
        } catch (_: Throwable) {
            0f
        }
        val halfBlur = blurPad * 0.5f

        var left: Float
        var top: Float
        if (originView.width > 0 && originView.height > 0 &&
            abs(vw - (originView.width + blurPad)) <= 8f &&
            abs(vh - (originView.height + blurPad)) <= 8f
        ) {
            left = originState.left + halfBlur
            top = originState.top + halfBlur
        } else {
            left = (vw - tileW) * 0.5f
            top = if (vh <= tileH + blurPad + 12f) {
                (vh - tileH) * 0.5f
            } else {
                originState.top + halfBlur
            }
        }
        left = left.coerceIn(0f, (vw - tileW).coerceAtLeast(0f))
        top = top.coerceIn(0f, (vh - tileH).coerceAtLeast(0f))

        val dragBmp = try {
            baseDragViewGetBitmapMethod?.invoke(dragView) as? Bitmap
        } catch (_: Throwable) {
            null
        }
        if (dragBmp != null && !dragBmp.isRecycled && dragBmp.width == viewW && dragBmp.height == viewH) {
            val bounds = measureAnyAlphaBounds(dragBmp)
            if (bounds != null && bounds.width() <= tileW + 8f && bounds.height() <= tileH + 8f) {
                val outOfRect = bounds.left < left - 4f ||
                    bounds.right > left + tileW + 4f ||
                    bounds.top < top - 4f ||
                    bounds.bottom > top + tileH + 4f
                if (outOfRect) {
                    left = (bounds.exactCenterX() - tileW * 0.5f).coerceIn(0f, (vw - tileW).coerceAtLeast(0f))
                    top = (bounds.exactCenterY() - tileH * 0.5f).coerceIn(0f, (vh - tileH).coerceAtLeast(0f))
                }
            }
        }

        return RectF(left, top, (left + tileW).coerceAtMost(vw), (top + tileH).coerceAtMost(vh))
    }

    private fun isDragView(view: View): Boolean {
        val cls = baseDragViewClass ?: return false
        return cls.isInstance(view)
    }

    private fun readDragOriginView(dragView: View): View? {
        return try {
            baseDragViewGetOriginViewMethod?.invoke(dragView) as? View
        } catch (_: Throwable) {
            null
        }
    }

    private fun applyNativeLiquidGlass(
        view: View,
        region: RectF,
        cornerRadius: Float,
        glassColors: LiquidGlassColors,
        resetMaterialFirst: Boolean = false
    ): Boolean {
        resolveViewMaterialReflection()
        if (!hardwareGlassSupported) return false

        return try {
            if (resetMaterialFirst) {
                try {
                    viewClearMaterialMethod?.invoke(view)
                } catch (_: Throwable) {
                }
            }

            val setMatResult = viewSetMaterialMethod!!.invoke(view, 0, 2)
            if ((setMatResult as? Boolean) == false) {
                return false
            }

            val optical = LiquidGlassMath.computeOpticalParams(region.width(), region.height())

            viewEnableG2StyleMethod?.invoke(view, true)
            if (viewSetMaterialFps1Method != null) {
                viewSetMaterialFps1Method!!.invoke(view, 120)
            } else {
                viewSetMaterialFps2Method?.invoke(view, 120, false)
            }
            viewChooseBlurIterMethod?.invoke(view, LiquidGlassMath.BASE_BLUR_ITERATION)
            viewSetGlassEffectMethod?.invoke(
                view,
                optical.refractionIntensity,
                optical.refractionRange
            )
            if (viewSetInnerStroke7Method != null) {
                viewSetInnerStroke7Method!!.invoke(
                    view,
                    glassColors.strokeLightColor,
                    glassColors.strokeLightAlpha,
                    0.0f,
                    1.0f,
                    1.0f,
                    optical.strokeWidth,
                    LiquidGlassMath.BASE_STROKE_SATURATION
                )
            } else {
                viewSetInnerStroke6Method?.invoke(
                    view,
                    glassColors.strokeLightColor,
                    glassColors.strokeLightAlpha,
                    0.0f,
                    1.0f,
                    1.0f,
                    optical.strokeWidth
                )
            }

            if (viewSetMaterialCustomized13Method != null) {
                viewSetMaterialCustomized13Method!!.invoke(
                    view,
                    LiquidGlassMath.BASE_SATURATION,
                    optical.blurRadius,
                    glassColors.glassTintRgb,
                    glassColors.glassTintOpacity,
                    0,
                    glassColors.frostLayerRgb,
                    glassColors.frostLayerOpacity,
                    glassColors.frostLayerFusion,
                    LiquidGlassMath.CLEAR_WHITE_RGB,
                    0.0f,
                    0,
                    1.0f,
                    0
                )
            } else {
                viewSetMaterialCustomized10Method?.invoke(
                    view,
                    LiquidGlassMath.BASE_SATURATION,
                    optical.blurRadius,
                    glassColors.glassTintRgb,
                    glassColors.glassTintOpacity,
                    0,
                    glassColors.frostLayerRgb,
                    glassColors.frostLayerOpacity,
                    glassColors.frostLayerFusion,
                    1.0f,
                    0
                )
            }

            if (cornerRadius > 0f) {
                viewSetCornerRadiusMethod?.invoke(view, cornerRadius)
            }
            viewSetGroupIdMethod?.invoke(view, if (glassColors.isClearWhite) 3 else 7)
            viewSetMaterialAlphaMethod?.invoke(view, 1.0f)
            viewSetForceUpdateBgMethod?.invoke(view, false)
            viewSetDrawOnHwUnderlayMethod?.invoke(view, false)
            if (viewSetRegionRadiusMethod != null && cornerRadius > 0f) {
                viewSetRegionRadiusMethod!!.invoke(view, region, cornerRadius)
            } else {
                viewSetRegionMethod?.invoke(view, region)
            }
            if (glassColors.isClearWhite) {
                viewSetBlurDynColorMethod?.invoke(view, 2)
            }
            try {
                viewSetBatchTypeMethod?.invoke(view, 0)
            } catch (_: Throwable) {
            }
            view.invalidate()
            true
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: applyNativeLiquidGlass failed on ${view.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    private fun clearIfApplied(view: View) {
        val prev = trackedViews[view]
        if (isFolderPreviewContainerView(view)) {
            restorePreviewContainerBackgroundIfNeeded(view)
        }
        if (prev != null && prev.applied) {
            clearGlassFromView(view)
            trackedViews[view] = prev.copy(applied = false)
        }
    }

    private fun clearGlassFromView(view: View) {
        if (isFolderPreviewContainerView(view)) {
            restorePreviewContainerBackgroundIfNeeded(view)
        }
        resolveViewMaterialReflection()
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
        val method = viewSetMaterialAlphaMethod ?: return
        try {
            method.invoke(view, alpha.coerceIn(0f, 1f))
            view.invalidate()
        } catch (_: Throwable) {
        }
    }

    private fun resolveFolderAnimTagId(ctx: Context?): Int {
        if (!folderAnimTagResolved && ctx != null) {
            val id = try {
                ctx.resources.getIdentifier("tag_os6_0_folder_anim_params", "id", LAUNCHER_PACKAGE)
            } catch (_: Throwable) {
                0
            }
            if (id != 0) {
                folderAnimTagId = id
            }
            folderAnimTagResolved = true
        }
        return folderAnimTagId
    }

    private fun findD0Field(manager: Any, d0Cls: Class<*>): Field? {
        val mgrCls = manager.javaClass
        c0D0FieldCache[mgrCls]?.let { return it }
        var cur: Class<*>? = mgrCls
        var found: Field? = null
        while (cur != null && cur != Any::class.java) {
            val match = cur.declaredFields.firstOrNull { it.type == d0Cls }
            if (match != null) {
                match.isAccessible = true
                found = match
                break
            }
            cur = cur.superclass
        }
        c0D0FieldCache[mgrCls] = found
        return found
    }

    private fun findLayersListField(manager: Any): Field? {
        val cls = symbolsRef?.folderAnimBaseClass ?: manager.javaClass.superclass ?: manager.javaClass
        c0LayersFieldCache[cls]?.let { return it }
        val match = cls.declaredFields.firstOrNull { f ->
            !Modifier.isStatic(f.modifiers) && List::class.java.isAssignableFrom(f.type)
        }?.apply { isAccessible = true }
        c0LayersFieldCache[cls] = match
        return match
    }

    private fun getListFieldsFor(clazz: Class<*>): List<Field> {
        return listFieldsCache.getOrPut(clazz) {
            val out = ArrayList<Field>()
            var cur: Class<*>? = clazz
            while (cur != null && cur != Any::class.java) {
                for (f in cur.declaredFields) {
                    if (!Modifier.isStatic(f.modifiers) && List::class.java.isAssignableFrom(f.type)) {
                        f.isAccessible = true
                        out.add(f)
                    }
                }
                cur = cur.superclass
            }
            out
        }
    }

    private fun readN1BaseClosedScale(manager: Any?): Float {
        if (manager == null) return 0f
        val d0Cls = symbolsRef?.d0Class ?: return 0f
        val scaleField = symbolsRef?.d0BaseScaleField ?: return 0f
        return try {
            val d0Field = findD0Field(manager, d0Cls) ?: return 0f
            val d0 = d0Field.get(manager) ?: return 0f
            scaleField.getFloat(d0)
        } catch (_: Throwable) {
            0f
        }
    }

    private fun readMiniClosedScale(view: View, baseScale: Float): Float {
        val tagId = resolveFolderAnimTagId(view.context)
        if (tagId == 0) return -1f
        val tag = try {
            view.getTag(tagId)
        } catch (_: Throwable) {
            null
        } ?: return -1f
        val scaleField = symbolsRef?.c0AnimDataClosedScaleField ?: return -1f
        val closedScale = try {
            if (!scaleField.declaringClass.isInstance(tag)) return -1f
            scaleField.getFloat(tag)
        } catch (_: Throwable) {
            return -1f
        }
        if (closedScale <= 0.01f) return -1f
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
                forceClearGlass(view)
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
            findLayersListField(manager)?.get(manager) as? List<*>
        } catch (_: Throwable) {
            null
        } ?: return
        val baseScale = readN1BaseClosedScale(manager)

        for (layer in layers) {
            if (layer == null) continue
            try {
                // Check any direct View field on layer (e.g. smallBg OriginFolderCustomItemIcon)
                for (f in layer.javaClass.declaredFields) {
                    if (Modifier.isStatic(f.modifiers)) continue
                    if (View::class.java.isAssignableFrom(f.type)) {
                        f.isAccessible = true
                        val v = f.get(layer) as? View ?: continue
                        if (isAnimatedPreviewCustomIconView(v)) {
                            if (v.layerType != View.LAYER_TYPE_NONE) {
                                v.setLayerType(View.LAYER_TYPE_NONE, null)
                            }
                            if (v.width > 0 && v.height > 0 && trackedViews[v]?.applied != true) {
                                syncViewOnMainThread(v, cl)
                            }
                            setViewMaterialAlpha(v, v.alpha.coerceIn(0f, 1f))
                        }
                    }
                }
                for (listField in getListFieldsFor(layer.javaClass)) {
                    val subList = listField.get(layer) as? List<*> ?: continue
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
                    suppressedMiniAnimViews.add(view)
                    forceClearGlass(view)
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

        val mgrCls = symbolsRef?.folderAnimMgrClass
        var manager: Any? = null
        var isOpen: Boolean? = null
        val listCandidates = ArrayList<List<*>>()

        for (f in runnable.javaClass.declaredFields) {
            if (Modifier.isStatic(f.modifiers)) continue
            f.isAccessible = true
            try {
                when {
                    f.type == Boolean::class.javaPrimitiveType -> {
                        if (isOpen == null) isOpen = f.getBoolean(runnable)
                    }
                    mgrCls != null && mgrCls.isAssignableFrom(f.type) -> {
                        manager = f.get(runnable)
                    }
                    List::class.java.isAssignableFrom(f.type) -> {
                        (f.get(runnable) as? List<*>)?.let { listCandidates.add(it) }
                    }
                }
            } catch (_: Throwable) {
            }
        }

        if (isOpen != null) {
            lastFolderAnimIsOpen = isOpen
        }
        folderAnimGeneration++
        val baseScale = readN1BaseClosedScale(manager)

        for (list in listCandidates) {
            for (item in list) {
                val view = item as? View ?: continue
                if (viewAlphaHiddenIcons.remove(view)) {
                    setAsyncViewAlpha(view, 1f)
                    view.alpha = 1f
                }
                if (view.layerType != View.LAYER_TYPE_NONE) {
                    view.setLayerType(View.LAYER_TYPE_NONE, null)
                }
                if (isAnimatedPreviewCustomIconView(view)) {
                    if (view.width > 0 && view.height > 0 && trackedViews[view]?.applied != true) {
                        syncViewOnMainThread(view, cl)
                    }
                    setViewMaterialAlpha(view, view.alpha.coerceIn(0f, 1f))
                } else if (!view.javaClass.name.contains("OriginFolderCustomItemIcon")) {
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
    }

    private fun forceClearGlass(view: View) {
        lastMiniGlassAlpha.remove(view)
        if (view.layerType != View.LAYER_TYPE_NONE) {
            view.setLayerType(View.LAYER_TYPE_NONE, null)
        }
        setViewMaterialAlpha(view, 0f)
        clearGlassFromView(view)
        trackedViews[view]?.let { prev ->
            if (prev.applied) {
                trackedViews[view] = prev.copy(applied = false)
            }
        }
        view.invalidate()
    }

    private fun handleSpringAnimFrame(listener: Any?, cl: ClassLoader) {
        if (listener == null) return
        val ctx = AndroidAppHelper.currentApplication() ?: return
        val config = ConfigReader.getSnapshot(ctx)
        if (!config.enabled || config.mode != IconMode.LIQUID_GLASS) return

        val mgrCls = symbolsRef?.folderAnimMgrClass
        var manager: Any? = null
        var views: List<*>? = null
        for (f in listener.javaClass.declaredFields) {
            if (Modifier.isStatic(f.modifiers)) continue
            f.isAccessible = true
            try {
                if (views == null && List::class.java.isAssignableFrom(f.type)) {
                    views = f.get(listener) as? List<*>
                } else if (manager == null && mgrCls != null && mgrCls.isAssignableFrom(f.type)) {
                    manager = f.get(listener)
                }
            } catch (_: Throwable) {
            }
        }
        if (views.isNullOrEmpty()) return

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

    private fun handleN1AnimEnd(manager: Any?, isOpen: Boolean, cl: ClassLoader) {
        if (manager == null) return
        val ctx = AndroidAppHelper.currentApplication() ?: return
        val config = ConfigReader.getSnapshot(ctx)
        if (!config.enabled || config.mode != IconMode.LIQUID_GLASS) return

        lastFolderAnimIsOpen = isOpen
        folderAnimGeneration++

        val layers = try {
            findLayersListField(manager)?.get(manager) as? List<*>
        } catch (_: Throwable) {
            null
        } ?: return

        val viewsToRestore = ArrayList<View>()
        for (layer in layers) {
            if (layer == null) continue
            try {
                for (listField in getListFieldsFor(layer.javaClass)) {
                    (listField.get(layer) as? List<*>)?.forEach {
                        if (it is View && !it.javaClass.name.contains("OriginFolderCustomItemIcon")) {
                            viewsToRestore.add(it)
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }
        if (viewsToRestore.isEmpty()) return

        if (isOpen) {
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
            val baseScale = readN1BaseClosedScale(manager)
            for (v in viewsToRestore) {
                lastMiniGlassAlpha.remove(v)
                if (v.layerType != View.LAYER_TYPE_NONE) {
                    v.setLayerType(View.LAYER_TYPE_NONE, null)
                }
                if (isMiniPreviewAnimIcon(v, baseScale) || suppressedMiniAnimViews.contains(v)) {
                    suppressedMiniAnimViews.add(v)
                    if (trackedViews[v]?.applied == true) {
                        forceClearGlass(v)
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
                if (viewAlphaHiddenIcons.isEmpty() && !isOriginFolderOpen()) {
                    scheduleIdleSurfaceCapture(350L)
                }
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

    private fun resolveAnimBoostReflection() {
        if (animBoostResolved) return
        synchronized(reflectionLock) {
            if (animBoostResolved) return
            try {
                val cls = Class.forName("android.view.VivoAsyncAnimBoost")
                animBoostGetInstanceMethod = findMethodOrNull(cls, "getInstance")
                animBoostGetLooperMethod = findMethodOrNull(cls, "getAnimLooper")
                animBoostSetViewAlphaMethod = findMethodOrNull(
                    cls,
                    "setViewAlpha",
                    View::class.java,
                    Float::class.javaPrimitiveType!!
                )
                animBoostClearAlphaDirtyMethod = findMethodOrNull(
                    cls,
                    "clearAlphaDirty",
                    View::class.java
                )
            } catch (_: Throwable) {
            } finally {
                animBoostResolved = true
            }
        }
    }

    private fun setAsyncViewAlpha(view: View, alpha: Float) {
        val clamped = alpha.coerceIn(0f, 1f)
        resolveAnimBoostReflection()
        var boostApplied = false
        try {
            val res = animBoostSetViewAlphaMethod?.invoke(null, view, clamped)
            boostApplied = (res as? Boolean) ?: (animBoostSetViewAlphaMethod != null)
        } catch (_: Throwable) {
        }

        if (clamped >= 0.999f) {
            val restoreOnMain = Runnable {
                try {
                    view.alpha = 1.0f
                    animBoostClearAlphaDirtyMethod?.invoke(null, view)
                    view.invalidate()
                } catch (_: Throwable) {
                }
            }
            if (Looper.myLooper() === Looper.getMainLooper()) {
                restoreOnMain.run()
            } else {
                mainHandler.post(restoreOnMain)
            }
            return
        }

        if (!boostApplied) {
            if (Looper.myLooper() === Looper.getMainLooper()) {
                view.alpha = clamped
            } else {
                mainHandler.post { view.alpha = clamped }
            }
        }
    }

    private fun isAppTransitionRunning(): Boolean {
        val getAppTrans = symbolsRef?.appTransGetterMethod ?: return false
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

    private fun scheduleIdleSurfaceCapture(delayMs: Long, isRetry: Boolean = false) {
        if (!isRetry) {
            idleCaptureRetryCount = 0
        }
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
        if (isOriginFolderOpen()) return
        val dragLayer = activeDragLayerRef?.get()
        val dragLayerScaled = dragLayer != null &&
            (abs(dragLayer.scaleX - 1f) > 0.02f || abs(dragLayer.scaleY - 1f) > 0.02f)
        if (isAppTransitionRunning() || viewAlphaHiddenIcons.isNotEmpty() || dragLayerScaled) {
            if (idleCaptureRetryCount < MAX_IDLE_CAPTURE_RETRIES) {
                idleCaptureRetryCount++
                scheduleIdleSurfaceCapture(420L, isRetry = true)
            }
            return
        }
        idleCaptureRetryCount = 0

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
            if (isDragView(v) || isInsideOriginFolderMain(v)) continue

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
            if (isDragView(v) || !isInsideOriginFolderMain(v)) continue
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

    private fun buildDiskKeyForCapturedView(
        view: View,
        width: Int,
        height: Int,
        sig: String,
        wallpaperId: Int
    ): String? {
        if (view.javaClass.name.contains("OriginFolderIcon")) {
            val childPkgs = extractOriginFolderChildPackages(view)
            if (childPkgs.isEmpty()) return null
            return GlassSnapshotDiskCache.buildFolderCacheKey(
                childPackages = childPkgs,
                width = width,
                height = height,
                configSignature = sig,
                wallpaperId = wallpaperId
            )
        }
        if (isInsideOriginFolderMain(view)) return null
        val pkg = extractPackageName(view) ?: return null
        return GlassSnapshotDiskCache.buildIconCacheKey(
            packageName = pkg,
            isFolderClickIcon = isFolderClickIconView(view),
            width = width,
            height = height,
            configSignature = sig,
            wallpaperId = wallpaperId
        )
    }

    private fun extractOriginFolderChildPackages(folderIcon: View): List<String> {
        val container = try {
            originFolderGetContainerMethod?.invoke(folderIcon) as? ViewGroup
        } catch (_: Throwable) {
            null
        } ?: return emptyList()
        val pkgs = ArrayList<String>(6)
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i) ?: continue
            if (isFolderClickIconView(child)) {
                extractPackageName(child)?.let { pkgs.add(it) }
            }
        }
        return pkgs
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
        val appCtx = targets.firstOrNull()?.first?.context ?: AndroidAppHelper.currentApplication()
        val diskDir = appCtx?.let { GlassSnapshotDiskCache.resolveCacheDir(it) }
        val wallpaperId = appCtx?.let { GlassSnapshotDiskCache.readWallpaperId(it) } ?: -1
        // Precompute disk keys on main thread where View hierarchy access is safe
        val targetDiskKeys = HashMap<View, String>(targets.size)
        if (diskDir != null) {
            for ((view, rect) in targets) {
                buildDiskKeyForCapturedView(view, rect.width(), rect.height(), sig, wallpaperId)?.let {
                    targetDiskKeys[view] = it
                }
            }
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
                                    val dKey = targetDiskKeys[view]
                                    if (diskDir != null && dKey != null) {
                                        GlassSnapshotDiskCache.saveIfNeeded(diskDir, dKey, crop, nowWallMs)
                                    }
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
        var snap = glassSnapshotCache[view]
        if (snap == null || snap.bitmap.isRecycled || snap.configSignature != sig) {
            snap = tryHydrateIconDiskSnapshot(view, state, ctx, sig)
        }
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
            LiquidGlassRenderer.drawIconWindowFallbackTile(canvas, dstRect, scaledRadius, glassColors)
            canvas.drawBitmap(origBmp, 0f, 0f, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        }
        return out
    }

    private fun tryHydrateIconDiskSnapshot(
        view: View,
        state: AppliedGlassState,
        ctx: Context,
        sig: String
    ): CachedGlassSnapshot? {
        if (isInsideOriginFolderMain(view)) return null
        val diskDir = GlassSnapshotDiskCache.resolveCacheDir(ctx) ?: return null
        val pkg = extractPackageName(view) ?: return null
        val expW = (state.right - state.left).roundToInt().coerceAtLeast(1)
        val expH = (state.bottom - state.top).roundToInt().coerceAtLeast(1)
        val wallpaperId = GlassSnapshotDiskCache.readWallpaperId(ctx)
        val key = GlassSnapshotDiskCache.buildIconCacheKey(
            packageName = pkg,
            isFolderClickIcon = isFolderClickIconView(view),
            width = expW,
            height = expH,
            configSignature = sig,
            wallpaperId = wallpaperId
        )
        val loaded = GlassSnapshotDiskCache.load(diskDir, key, expW, expH) ?: return null
        val hydrated = CachedGlassSnapshot(
            bitmap = loaded.bitmap,
            configSignature = sig,
            width = loaded.bitmap.width,
            height = loaded.bitmap.height,
            capturedAtMs = SystemClock.uptimeMillis(),
            capturedWallTimeMs = loaded.capturedWallTimeMs
        )
        glassSnapshotCache[view] = hydrated
        return hydrated
    }

    private fun tryHydrateFolderDiskSnapshot(
        folderIcon: View,
        w: Int,
        h: Int,
        ctx: Context,
        sig: String
    ): CachedGlassSnapshot? {
        val diskDir = GlassSnapshotDiskCache.resolveCacheDir(ctx) ?: return null
        val childPkgs = extractOriginFolderChildPackages(folderIcon)
        if (childPkgs.isEmpty()) return null
        val wallpaperId = GlassSnapshotDiskCache.readWallpaperId(ctx)
        val key = GlassSnapshotDiskCache.buildFolderCacheKey(
            childPackages = childPkgs,
            width = w,
            height = h,
            configSignature = sig,
            wallpaperId = wallpaperId
        )
        val loaded = GlassSnapshotDiskCache.load(diskDir, key, w, h) ?: return null
        val hydrated = CachedGlassSnapshot(
            bitmap = loaded.bitmap,
            configSignature = sig,
            width = loaded.bitmap.width,
            height = loaded.bitmap.height,
            capturedAtMs = SystemClock.uptimeMillis(),
            capturedWallTimeMs = loaded.capturedWallTimeMs
        )
        glassSnapshotCache[folderIcon] = hydrated
        return hydrated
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
        var snap = glassSnapshotCache[folderIcon]
        var hasValidSnap = snap != null && !snap.bitmap.isRecycled &&
            snap.configSignature == sig && abs(snap.width - w) <= 2 && abs(snap.height - h) <= 2
        if (!hasValidSnap) {
            snap = tryHydrateFolderDiskSnapshot(folderIcon, w, h, ctx, sig)
            hasValidSnap = snap != null && !snap.bitmap.isRecycled &&
                snap.configSignature == sig && abs(snap.width - w) <= 2 && abs(snap.height - h) <= 2
        }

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

    private fun resolveProportionalFolderCornerRadius(
        tileSizePx: Float,
        folderClickView: View? = null
    ): Float {
        val base1x1 = canonical1x1SizePx.takeIf { it in 120..260 }?.toFloat() ?: 186f
        val r1x1 = resolveCornerRadiusPx(1, 1, base1x1, base1x1)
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
            LauncherSymbolResolver.extractPackageName(info)
        } catch (_: Throwable) {
            null
        }
    }

    private fun collectNonStaticIntFields(clazz: Class<*>): List<Field> {
        val out = ArrayList<Field>()
        var cur: Class<*>? = clazz
        while (cur != null && cur != Any::class.java) {
            for (f in cur.declaredFields) {
                if (!Modifier.isStatic(f.modifiers) && f.type == Int::class.javaPrimitiveType) {
                    f.isAccessible = true
                    out.add(f)
                }
            }
            if (out.size >= 4) break
            cur = cur.superclass
        }
        return out
    }

    private fun extractSpan(view: View): Pair<Int, Int> {
        try {
            val cellSpan = itemIconGetCellAndSpanMethod?.invoke(view)
            if (cellSpan != null) {
                val xField = symbolsRef?.cellSpanXField ?: cellSpanFallbackXField ?: run {
                    val intFields = collectNonStaticIntFields(cellSpan.javaClass)
                    if (intFields.size >= 4) {
                        intFields[2].also { cellSpanFallbackXField = it }
                    } else {
                        null
                    }
                }
                val yField = symbolsRef?.cellSpanYField ?: cellSpanFallbackYField ?: run {
                    val intFields = collectNonStaticIntFields(cellSpan.javaClass)
                    if (intFields.size >= 4) {
                        intFields[3].also { cellSpanFallbackYField = it }
                    } else {
                        null
                    }
                }
                val sx = (xField?.getInt(cellSpan) ?: 1).coerceAtLeast(1)
                val sy = (yField?.getInt(cellSpan) ?: 1).coerceAtLeast(1)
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
        rectH: Float
    ): Float {
        val minor = min(rectW, rectH)
        val getInst = symbolsRef?.deformMgrGetInstanceMethod
        val getRadius = symbolsRef?.deformMgrCornerRadiusMethod
        if (getInst != null && getRadius != null) {
            try {
                val deformMgr = getInst.invoke(null)
                if (deformMgr != null) {
                    val r = (getRadius.invoke(deformMgr, spanX, spanY) as? Int) ?: 0
                    if (r > 0 && r <= (minor * 0.52f)) {
                        return r.toFloat()
                    }
                }
            } catch (_: Throwable) {
            }
        }
        return minor * 0.24f
    }

    private fun buildGlassSignature(config: ModuleConfig, colors: LiquidGlassColors): String {
        return "${config.mode.name}|${colors.tintMode.name}|${colors.glassTintRgb}|" +
            "${colors.glassTintOpacity}|${colors.strokeLightColor}|${colors.glyphColor}"
    }

    private fun resolveViewMaterialReflection() {
        if (viewApiResolved) return
        synchronized(reflectionLock) {
            if (viewApiResolved) return
            try {
                val viewCls = View::class.java
                val iT = Int::class.javaPrimitiveType!!
                val fT = Float::class.javaPrimitiveType!!
                val bT = Boolean::class.javaPrimitiveType!!

                viewSetMaterialMethod = findMethodOrNull(viewCls, "setMaterial", iT, iT)
                viewEnableG2StyleMethod = findMethodOrNull(viewCls, "enableMaterialG2Style", bT)
                viewSetMaterialFps1Method = findMethodOrNull(viewCls, "setMaterialFPS", iT)
                viewSetMaterialFps2Method = findMethodOrNull(viewCls, "setMaterialFPS", iT, bT)
                viewChooseBlurIterMethod = findMethodOrNull(viewCls, "chooseMaterialBlurIteration", iT)
                viewSetGlassEffectMethod = findMethodOrNull(viewCls, "setGlassEffectCustomized", fT, fT)
                viewSetInnerStroke7Method = findMethodOrNull(
                    viewCls, "setGlassEffectInnerStrokeLight", iT, fT, fT, fT, fT, iT, fT
                )
                viewSetInnerStroke6Method = findMethodOrNull(
                    viewCls, "setGlassEffectInnerStrokeLight", iT, fT, fT, fT, fT, iT
                )
                viewSetMaterialCustomized13Method = findMethodOrNull(
                    viewCls, "setMaterialCustomized",
                    fT, fT, iT, fT, iT, iT, fT, iT, iT, fT, iT, fT, iT
                )
                viewSetMaterialCustomized10Method = findMethodOrNull(
                    viewCls, "setMaterialCustomized",
                    fT, fT, iT, fT, iT, iT, fT, iT, fT, iT
                )
                viewSetCornerRadiusMethod = findMethodOrNull(viewCls, "setMaterialCornerRadius", fT)
                viewSetGroupIdMethod = findMethodOrNull(viewCls, "setMaterialGroupID", iT)
                viewSetMaterialAlphaMethod = findMethodOrNull(viewCls, "setMaterialAlpha", fT)
                viewSetForceUpdateBgMethod = findMethodOrNull(viewCls, "setMaterialForceUpdateBg", bT)
                viewSetDrawOnHwUnderlayMethod = findMethodOrNull(viewCls, "setMaterialDrawOnHwUnderlay", bT)
                viewSetRegionRadiusMethod = findMethodOrNull(viewCls, "setMaterialRegion", RectF::class.java, fT)
                viewSetRegionMethod = findMethodOrNull(viewCls, "setMaterialRegion", RectF::class.java)
                viewSetBlurDynColorMethod = findMethodOrNull(viewCls, "setBlurDynamicColorParams", iT)
                viewSetBatchTypeMethod = findMethodOrNull(viewCls, "setLiquidGlassBatchType", iT)
                viewClearMaterialMethod = findMethodOrNull(viewCls, "clearMaterial")

                hardwareGlassSupported = viewSetMaterialMethod != null &&
                    (viewSetMaterialCustomized13Method != null || viewSetMaterialCustomized10Method != null)
            } catch (t: Throwable) {
                hardwareGlassSupported = false
                XposedBridge.log("$TAG: LiquidGlassViewHooks View Material API lookup failed: ${t.message}")
            } finally {
                viewApiResolved = true
            }
        }
    }

    private fun resolveLauncherViewReflection(cl: ClassLoader, symbols: LauncherSymbols?) {
        try {
            val itemIconClass = Class.forName("com.bbk.launcher2.icon.ItemIcon", false, cl)
            cachedItemIconClass = itemIconClass
            itemIconGetInfoMethod = findMethodOrNull(itemIconClass, "getInfo")
            itemIconGetCellAndSpanMethod = findMethodOrNull(itemIconClass, "getCellAndSpan")
        } catch (_: Throwable) {
        }

        try {
            val dragCls = Class.forName(
                "com.bbk.launcher2.launcherCommon.ui.dragndrop.BaseDragView",
                false,
                cl
            )
            baseDragViewClass = dragCls
            baseDragViewGetOriginViewMethod = findMethodOrNull(dragCls, "getOriginView")
            baseDragViewGetBitmapMethod = findMethodOrNull(dragCls, "getBitmap")
            baseDragViewGetBlurSizeOutlineMethod = findMethodOrNull(dragCls, "getBlurSizeOutline")
        } catch (_: Throwable) {
        }

        try {
            val folderClickClass = Class.forName("com.bbk.launcher2.folder.OriginFolderClickIcon", false, cl)
            folderClickGetIconTypeMethod = findMethodOrNull(folderClickClass, "getIconType")
            folderClickGetTransparentSizeMethod = findMethodOrNull(folderClickClass, "getIconDrawableTransparentSize")
            val squareIconClass = Class.forName("com.bbk.launcher2.icon.morph.SquareIcon", false, cl)
            squareIconCornerRadiusField = squareIconClass.declaredFields.firstOrNull { f ->
                !Modifier.isStatic(f.modifiers) && f.type == Float::class.javaPrimitiveType
            }?.apply { isAccessible = true }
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
            val originFolderIconClass = Class.forName("com.bbk.launcher2.folder.OriginFolderIcon", false, cl)
            originFolderGetContainerMethod = findMethodOrNull(originFolderIconClass, "getContainerForIconInFolder")
            symbols?.appTransInterfaceClass?.let { iface ->
                appTransIsRunningMethod = findMethodOrNull(iface, "isAppOpenOrCloseAnimationRunning")
            }
            val vriClass = Class.forName("android.view.ViewRootImpl", false, cl)
            viewRootImplClass = vriClass
            viewRootSurfaceField = vriClass.getDeclaredField("mSurface").apply { isAccessible = true }
        } catch (_: Throwable) {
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

    private fun hookResolvedMethodSafe(
        method: Method,
        label: String,
        callbackFactory: () -> XC_MethodHook
    ) {
        try {
            XposedBridge.hookMethod(method, callbackFactory())
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: LiquidGlassViewHooks hook $label failed: ${t.message}")
        }
    }

    private fun hookAllMethodsSafe(
        clazz: Class<*>,
        methodName: String,
        callbackFactory: () -> XC_MethodHook
    ) {
        try {
            val unhooks = XposedBridge.hookAllMethods(clazz, methodName, callbackFactory())
            if (unhooks.isEmpty()) {
                XposedBridge.log("$TAG: LiquidGlassViewHooks no methods named $methodName on ${clazz.simpleName}")
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: LiquidGlassViewHooks hookAll ${clazz.simpleName}.$methodName failed: ${t.message}")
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
