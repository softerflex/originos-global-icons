package io.github.originos.globalicons.xposed

import android.app.AndroidAppHelper
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.provider.Settings
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import io.github.originos.globalicons.config.IconMode
import io.github.originos.globalicons.config.ModuleConfig
import io.github.originos.globalicons.config.PaletteColors
import io.github.originos.globalicons.render.LiquidGlassColors
import io.github.originos.globalicons.render.PaletteResolver
import io.github.originos.globalicons.render.RenderAction
import io.github.originos.globalicons.render.RenderDecision
import io.github.originos.globalicons.xposed.LauncherSymbolResolver.LauncherSymbols
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

object IconBitmapHooks {
    private const val TAG = "OGIcons"
    private const val LAUNCHER_PACKAGE = "com.bbk.launcher2"
    private const val MAX_SYSTEM_CACHE_SIZE = 1024
    private const val EXTRA_PENDING_ACTION = "og_pending_action"
    private const val EXTRA_SUPPRESS_TF = "og_suppress_tf"

    private class IrmReflectionHolder(
        val resThemeField: Field?,
        val mStyleModeField: Field?,
        val mIconSizeField: Field?,
        val mThemePtahField: Field?,
        val mUserIdField: Field?,
        val mBackColorField: Field?,
        val mForeColorField: Field?,
        val mMainColorField: Field?,
        val mIconTemplatesField: Field?,
        val slockField: Field?,
        val updateSimpleApkResourcesMethod: Method?,
        val createSimpleIconInThemeMethod: Method?,
        val getResThemeMethod: Method?,
        val initSimpleStyleIconMethod: Method?,
        val createSimpleStyleIconInThemeMethod: Method?,
        val aarGetDrawableFromResApkMethod: Method?,
        val aarGetIconWidthAndHeightMethod: Method?,
        val aarGetIconNameMethod: Method?,
        val fwGetDrawableFromResApkMethod: Method?,
        val fwActivityIconSetField: Field?,
        val fwIsZeissCameraMethod: Method?,
        val fwGetZeissCameraPackageNameMethod: Method?,
        val isAlienModeMethod: Method?,
        val getInstanceMethod: Method?
    )

    private data class SimpleIconLayers(
        val bg: Drawable?,
        val mc: Drawable?,
        val sc: Drawable?,
        val isAlien: Boolean,
        val cacheKey: String
    )

    private val IN_HOOK: ThreadLocal<Boolean> = ThreadLocal.withInitial { false }
    private val HOTSEAT_RENDERED_IN_IRM: ThreadLocal<Boolean> = ThreadLocal.withInitial { false }
    private val SUPPRESS_TF_OVERRIDE_DEPTH: ThreadLocal<Int> = ThreadLocal.withInitial { 0 }
    private val renderedBitmaps: MutableSet<Bitmap> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))
    private val systemAppCache = ConcurrentHashMap<String, Boolean>()
    private val irmReflectionCache = ConcurrentHashMap<Class<*>, IrmReflectionHolder>()

    private val reflectionLock = Any()

    @Volatile
    private var isLauncherProcess = false

    @Volatile
    private var symbolsRef: LauncherSymbols? = null

    @Volatile
    private var dynamicReflectionResolved = false
    private var createDynamicIconMethod: Method? = null
    private var dynamicGetIconMethod: Method? = null
    private var calendarComp: ComponentName? = null
    private var clockComp: ComponentName? = null

    private fun shouldIncludeStaticGlassPlate(): Boolean {
        return !isLauncherProcess || !LiquidGlassViewHooks.isHardwareLiquidGlassSupported()
    }

    fun install(lpparam: XC_LoadPackage.LoadPackageParam, symbols: LauncherSymbols? = null) {
        val cl = lpparam.classLoader
        isLauncherProcess = (lpparam.packageName == LAUNCHER_PACKAGE)
        symbolsRef = symbols
        hookIconRedrawManger(cl)

        if (isLauncherProcess) {
            hookLauncherAarRedrawManager(cl)
            hookLauncherTfColors(symbols)
            hookLauncherHotseat(cl)
            hookLauncherMorphIcons(cl, symbols)
            hookLauncherDynamicClock(cl, symbols)
        }
    }

    private fun hookIconRedrawManger(cl: ClassLoader) {
        val irmClass = XposedHelpers.findClassIfExists("com.vivo.content.IconRedrawManger", cl)
        if (irmClass == null) {
            XposedBridge.log("$TAG: IconRedrawManger not found for IconBitmapHooks")
            return
        }

        // Core createIconBitmap overloads (Context, Drawable, pkg, activity, addBorder[, features, ...])
        try {
            XposedBridge.hookAllMethods(
                irmClass,
                "createIconBitmap",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (IN_HOOK.get() == true) return
                        if (param.args.size < 4) return

                        val context = param.args[0] as? Context ?: return
                        val srcDrawable = param.args[1] as? Drawable ?: return
                        val packageName = param.args[2] as? String ?: return
                        val activityName = param.args[3] as? String
                        val addBorder = (param.args.getOrNull(4) as? Boolean) ?: true
                        val features = (param.args.getOrNull(5) as? Int) ?: RenderDecision.FEATURE_CUT_RADIUS

                        val config = ConfigReader.getSnapshot(context)
                        if (!config.enabled || packageName.isEmpty() || config.isPackageExcluded(packageName)) {
                            enterSuppressTf(param)
                            return
                        }

                        val irm = param.thisObject ?: return
                        val lightCtx = LightContextHelper.pinLight(context)
                        val isSystem = isSystemPackage(lightCtx, packageName)

                        val hasSimpleIconThemeRes = if (config.mode == IconMode.HYBRID && !isSystem) {
                            probeSimpleIconThemeRes(irm, lightCtx, packageName, activityName, features)
                        } else {
                            false
                        }

                        val action = RenderDecision.decide(
                            config = config,
                            packageName = packageName,
                            isSystemApp = isSystem,
                            hasSimpleIconThemeRes = hasSimpleIconThemeRes
                        )
                        if (action == RenderAction.PASS_THROUGH) {
                            enterSuppressTf(param)
                            return
                        }

                        val rendered = renderForAction(
                            irm = irm,
                            lightCtx = lightCtx,
                            srcDrawableProvider = { srcDrawable },
                            packageName = packageName,
                            activityName = activityName,
                            config = config,
                            action = action,
                            addBorder = addBorder
                        )
                        if (rendered != null) {
                            markRendered(rendered)
                            param.result = rendered
                        }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        exitSuppressTf(param)
                    }
                }
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: hook IconRedrawManger.createIconBitmap failed: ${t.message}")
        }

        // Secondary hook for getRectIconByMask in FULL_MONOCHROME / LIQUID_GLASS (or 3P in HYBRID)
        try {
            XposedBridge.hookAllMethods(
                irmClass,
                "getRectIconByMask",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (IN_HOOK.get() == true) return
                        val resultBitmap = param.result as? Bitmap ?: return
                        if (renderedBitmaps.contains(resultBitmap)) return
                        val context = param.args.firstOrNull() as? Context ?: return
                        val firstStrIdx = (1 until param.args.size).firstOrNull { param.args[it] is String } ?: return
                        val packageName = param.args[firstStrIdx] as? String ?: return

                        val config = ConfigReader.getSnapshot(context)
                        if (!config.enabled || packageName.isEmpty() || config.isPackageExcluded(packageName)) {
                            return
                        }

                        val irm = param.thisObject ?: return
                        val lightCtx = LightContextHelper.pinLight(context)

                        val activityName = param.args.getOrNull(firstStrIdx + 1) as? String
                        if (config.mode == IconMode.HYBRID) {
                            val isSystem = isSystemPackage(lightCtx, packageName)
                            if (isSystem) return
                            val hasSimple = probeSimpleIconThemeRes(irm, lightCtx, packageName, activityName, 0)
                            if (hasSimple) return
                        }

                        val palette = resolvePalette(irm, lightCtx, config)
                        val includeStaticPlate = shouldIncludeStaticGlassPlate()
                        if (isLauncherProcess && packageName == "com.android.BBKClock" &&
                            (config.mode == IconMode.FULL_MONOCHROME ||
                                (config.mode == IconMode.LIQUID_GLASS && !includeStaticPlate))
                        ) {
                            val holder = resolveIrmReflection(irm.javaClass)
                            val firstTemplate = readTemplates(holder, irm)?.firstOrNull()
                            val maskBitmap = MonochromeRenderer.extractMaskBitmap(firstTemplate)
                            val dial = if (config.mode == IconMode.LIQUID_GLASS) {
                                renderEmptyLauncherClockDialLiquidGlass(
                                    width = resultBitmap.width.coerceAtLeast(1),
                                    maskBitmap = maskBitmap
                                )
                            } else {
                                renderEmptyLauncherClockDialMonochrome(
                                    irm = irm,
                                    palette = palette,
                                    iconSize = resultBitmap.width.coerceAtLeast(1),
                                    maskBitmap = maskBitmap,
                                    firstTemplate = firstTemplate,
                                    addBorder = false
                                )
                            }
                            markRendered(dial)
                            param.result = dial
                            return
                        }
                        if (config.mode == IconMode.LIQUID_GLASS) {
                            val glassColors = resolveLiquidGlassColors(irm, lightCtx, config)
                            if (!RenderDecision.isDynamicCalendarOrClockPackage(packageName)) {
                                val holder = resolveIrmReflection(irm.javaClass)
                                val firstTemplate = readTemplates(holder, irm)?.firstOrNull()
                                val maskBitmap = MonochromeRenderer.extractMaskBitmap(firstTemplate)
                                val simpleGlass = renderSimpleIconLiquidGlassIfAvailable(
                                    irm = irm,
                                    holder = holder,
                                    lightCtx = lightCtx,
                                    packageName = packageName,
                                    activityName = activityName,
                                    glassColors = glassColors,
                                    iconSize = resultBitmap.width.coerceAtLeast(1),
                                    spanX = 1,
                                    spanY = 1,
                                    isSingle = false,
                                    weatherType = -1,
                                    useSingleSuffix = false,
                                    maskBitmap = maskBitmap,
                                    includeStaticPlate = includeStaticPlate
                                )
                                if (simpleGlass != null) {
                                    markRendered(simpleGlass)
                                    param.result = simpleGlass
                                    return
                                }
                                // Bypass Vivo's flat theme PNG override (e.g. com.android.chrome.png) whenever
                                // the app's own APK provides a crisp native <monochrome> adaptive vector!
                                if (MonochromeRenderer.resolveNativeApkMonochromeDrawable(lightCtx, packageName) != null) {
                                    val nativeMonoGlass = LiquidGlassRenderer.renderAppLiquidGlass(
                                        lightContext = lightCtx,
                                        srcDrawable = android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT),
                                        glassColors = glassColors,
                                        iconSize = resultBitmap.width.coerceAtLeast(1),
                                        maskBitmap = maskBitmap,
                                        includeStaticGlassPlate = includeStaticPlate,
                                        packageName = packageName
                                    )
                                    markRendered(nativeMonoGlass)
                                    param.result = nativeMonoGlass
                                    return
                                }
                            }
                            val recoloredGlass = LiquidGlassRenderer.recolorMaskedBitmapToLiquidGlass(
                                src = resultBitmap,
                                glassColors = glassColors,
                                includeStaticGlassPlate = includeStaticPlate
                            )
                            markRendered(recoloredGlass)
                            param.result = recoloredGlass
                            return
                        }
                        if (!RenderDecision.isDynamicCalendarOrClockPackage(packageName)) {
                            val holder = resolveIrmReflection(irm.javaClass)
                            val firstTemplate = readTemplates(holder, irm)?.firstOrNull()
                            val maskBitmap = MonochromeRenderer.extractMaskBitmap(firstTemplate)
                            if (config.mode == IconMode.FULL_MONOCHROME) {
                                val simpleBitmap = renderSimpleIconMonochromeIfAvailable(
                                    irm = irm,
                                    holder = holder,
                                    lightCtx = lightCtx,
                                    packageName = packageName,
                                    activityName = activityName,
                                    palette = palette,
                                    iconSize = resultBitmap.width.coerceAtLeast(1),
                                    spanX = 1,
                                    spanY = 1,
                                    isSingle = false,
                                    weatherType = -1,
                                    useSingleSuffix = false,
                                    maskBitmap = maskBitmap,
                                    firstTemplate = firstTemplate,
                                    addBorder = false
                                )
                                if (simpleBitmap != null) {
                                    markRendered(simpleBitmap)
                                    param.result = simpleBitmap
                                    return
                                }
                            }
                            if (MonochromeRenderer.resolveNativeApkMonochromeDrawable(lightCtx, packageName) != null) {
                                val nativeMono = MonochromeRenderer.renderMonochrome(
                                    irm = irm,
                                    lightContext = lightCtx,
                                    srcDrawable = android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT),
                                    palette = palette,
                                    iconSize = resultBitmap.width.coerceAtLeast(1),
                                    maskBitmap = maskBitmap,
                                    firstTemplate = firstTemplate,
                                    addBorder = false,
                                    packageName = packageName
                                )
                                if (nativeMono != null) {
                                    markRendered(nativeMono)
                                    param.result = nativeMono
                                    return
                                }
                            }
                        }
                        val recolored = MonochromeRenderer.recolorMaskedBitmap(resultBitmap, palette)
                        markRendered(recolored)
                        param.result = recolored
                    }
                }
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: hook IconRedrawManger.getRectIconByMask failed: ${t.message}")
        }
    }

    private fun hookLauncherAarRedrawManager(cl: ClassLoader) {
        val aarClass = XposedHelpers.findClassIfExists(
            "com.example.iconredrawmanager.IconRedrawManager",
            cl
        )
        if (aarClass == null) {
            XposedBridge.log("$TAG: com.example.iconredrawmanager.IconRedrawManager not found")
            return
        }

        // 1) createIconBitmap overloads (Drawable-based 5-arg+ and String-based 6/7-arg;
        //    11/12-arg String overloads delegate to createSimpleStyleIcon below).
        try {
            XposedBridge.hookAllMethods(
                aarClass,
                "createIconBitmap",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (IN_HOOK.get() == true) return
                        val args = param.args
                        if (args.size < 4) return
                        val context = args[0] as? Context ?: return

                        val isDrawableBranch = args[1] is Drawable
                        val isShortStringBranch = !isDrawableBranch && args.size in 5..8 && args[1] is String
                        if (!isDrawableBranch && !isShortStringBranch) return

                        val packageName = (if (isDrawableBranch) args.getOrNull(2) else args.getOrNull(1)) as? String ?: return
                        val activityName = (if (isDrawableBranch) args.getOrNull(3) else args.getOrNull(2)) as? String
                        val addBorder = (if (isDrawableBranch) args.getOrNull(4) else args.getOrNull(3)) as? Boolean ?: true

                        val config = ConfigReader.getSnapshot(context)
                        if (!config.enabled || packageName.isEmpty() || config.isPackageExcluded(packageName)) {
                            enterSuppressTf(param)
                            return
                        }

                        val srcDrawable = if (isDrawableBranch) args[1] as? Drawable else null
                        val irm = param.thisObject ?: return
                        val lightCtx = LightContextHelper.pinLight(context)
                        val action = decideAarAction(irm, lightCtx, config, packageName, activityName)
                        if (action == RenderAction.PASS_THROUGH) {
                            enterSuppressTf(param)
                            return
                        }

                        val rendered = renderForAction(
                            irm = irm,
                            lightCtx = lightCtx,
                            srcDrawableProvider = {
                                srcDrawable ?: resolveAppDrawable(lightCtx, packageName, activityName)
                            },
                            packageName = packageName,
                            activityName = activityName,
                            config = config,
                            action = action,
                            addBorder = addBorder
                        )
                        if (rendered != null) {
                            markRendered(rendered)
                            param.result = rendered
                        }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        exitSuppressTf(param)
                    }
                }
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: hook IconRedrawManager.createIconBitmap failed: ${t.message}")
        }

        // 2) createSimpleStyleIcon overloads (all createSimpleStyleIcon & 11/12-arg createIconBitmap delegate here)
        try {
            XposedBridge.hookAllMethods(
                aarClass,
                "createSimpleStyleIcon",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (IN_HOOK.get() == true) return
                        val args = param.args
                        if (args.size < 10) return
                        val context = args[0] as? Context ?: return
                        val packageName = args[1] as? String ?: return
                        val activityName = args.getOrNull(2) as? String
                        val addBorder = (args.getOrNull(3) as? Boolean) ?: true
                        val spanX = (args.getOrNull(4) as? Int) ?: 1
                        val spanY = (args.getOrNull(5) as? Int) ?: 1
                        val isSingle = (args.getOrNull(6) as? Boolean) ?: false
                        val weatherType = (args.getOrNull(7) as? Int) ?: -1
                        val useSingleSuffix = (args.getOrNull(9) as? Boolean) ?: false
                        val irm = param.thisObject ?: return

                        val config = ConfigReader.getSnapshot(context)
                        if (!config.enabled || packageName.isEmpty() || config.isPackageExcluded(packageName)) {
                            enterSuppressTf(param)
                            return
                        }

                        val lightCtx = LightContextHelper.pinLight(context)
                        val action = decideAarAction(irm, lightCtx, config, packageName, activityName)
                        if (action == RenderAction.PASS_THROUGH) {
                            enterSuppressTf(param)
                            return
                        }

                        if (spanX > 1 || spanY > 1) {
                            if (config.mode == IconMode.LIQUID_GLASS &&
                                action != RenderAction.RENDER_DYNAMIC_LIQUID_GLASS
                            ) {
                                val holder = resolveIrmReflection(irm.javaClass)
                                val glassColors = resolveLiquidGlassColors(irm, lightCtx, config)
                                val iconSize = readIntField(holder.mIconSizeField, irm, 192).let { if (it > 0) it else 192 }
                                val renderedGlassSpan = renderSimpleIconLiquidGlassIfAvailable(
                                    irm = irm,
                                    holder = holder,
                                    lightCtx = lightCtx,
                                    packageName = packageName,
                                    activityName = activityName,
                                    glassColors = glassColors,
                                    iconSize = iconSize,
                                    spanX = spanX,
                                    spanY = spanY,
                                    isSingle = isSingle,
                                    weatherType = weatherType,
                                    useSingleSuffix = useSingleSuffix,
                                    maskBitmap = null,
                                    includeStaticPlate = shouldIncludeStaticGlassPlate()
                                )
                                if (renderedGlassSpan != null) {
                                    markRendered(renderedGlassSpan)
                                    param.result = renderedGlassSpan
                                    return
                                }
                            } else if (config.mode == IconMode.FULL_MONOCHROME &&
                                action != RenderAction.RENDER_DYNAMIC_MONOCHROME
                            ) {
                                val holder = resolveIrmReflection(irm.javaClass)
                                val palette = resolvePalette(irm, lightCtx, config)
                                val iconSize = readIntField(holder.mIconSizeField, irm, 192).let { if (it > 0) it else 192 }
                                val renderedSpan = renderSimpleIconMonochromeIfAvailable(
                                    irm = irm,
                                    holder = holder,
                                    lightCtx = lightCtx,
                                    packageName = packageName,
                                    activityName = activityName,
                                    palette = palette,
                                    iconSize = iconSize,
                                    spanX = spanX,
                                    spanY = spanY,
                                    isSingle = isSingle,
                                    weatherType = weatherType,
                                    useSingleSuffix = useSingleSuffix,
                                    maskBitmap = null,
                                    firstTemplate = null,
                                    addBorder = addBorder
                                )
                                if (renderedSpan != null) {
                                    markRendered(renderedSpan)
                                    param.result = renderedSpan
                                    return
                                }
                            }
                            param.setObjectExtra(EXTRA_PENDING_ACTION, action)
                            return
                        }

                        val rendered = renderForAction(
                            irm = irm,
                            lightCtx = lightCtx,
                            srcDrawableProvider = { resolveAppDrawable(lightCtx, packageName, activityName) },
                            packageName = packageName,
                            activityName = activityName,
                            config = config,
                            action = action,
                            addBorder = addBorder,
                            isSingle = isSingle,
                            weatherType = weatherType,
                            useSingleSuffix = useSingleSuffix
                        )
                        if (rendered != null) {
                            markRendered(rendered)
                            param.result = rendered
                        }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            if (IN_HOOK.get() == true) return
                            val pending = param.getObjectExtra(EXTRA_PENDING_ACTION) as? RenderAction ?: return
                            if (pending == RenderAction.PASS_THROUGH) return
                            val resultBitmap = param.result as? Bitmap ?: return
                            if (renderedBitmaps.contains(resultBitmap)) return
                            val context = param.args.firstOrNull() as? Context ?: return
                            val irm = param.thisObject ?: return
                            val config = ConfigReader.getSnapshot(context)
                            if (!config.enabled) return
                            val lightCtx = LightContextHelper.pinLight(context)
                            val recolored = if (config.mode == IconMode.LIQUID_GLASS) {
                                val glassColors = resolveLiquidGlassColors(irm, lightCtx, config)
                                LiquidGlassRenderer.recolorMaskedBitmapToLiquidGlass(
                                    src = resultBitmap,
                                    glassColors = glassColors,
                                    includeStaticGlassPlate = shouldIncludeStaticGlassPlate()
                                )
                            } else {
                                val palette = resolvePalette(irm, lightCtx, config)
                                MonochromeRenderer.recolorMaskedBitmap(resultBitmap, palette)
                            }
                            markRendered(recolored)
                            param.result = recolored
                        } finally {
                            exitSuppressTf(param)
                        }
                    }
                }
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: hook IconRedrawManager.createSimpleStyleIcon failed: ${t.message}")
        }

        // 3) createClockIconBitmap overloads
        try {
            XposedBridge.hookAllMethods(
                aarClass,
                "createClockIconBitmap",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (IN_HOOK.get() == true) return
                        val args = param.args
                        if (args.size < 8) return
                        val context = args[0] as? Context ?: return
                        val packageName = args[1] as? String ?: return
                        val activityName = args.getOrNull(2) as? String
                        val irm = param.thisObject ?: return

                        val config = ConfigReader.getSnapshot(context)
                        if (!config.enabled || packageName.isEmpty() || config.isPackageExcluded(packageName)) {
                            enterSuppressTf(param)
                            return
                        }

                        val lightCtx = LightContextHelper.pinLight(context)
                        val action = decideAarAction(irm, lightCtx, config, packageName, activityName)
                        if (action == RenderAction.PASS_THROUGH) {
                            enterSuppressTf(param)
                            return
                        }

                        val holder = resolveIrmReflection(irm.javaClass)
                        val iconTypeIdx = findClockIconTypeIndex(args)
                        val styleModeIdx = (iconTypeIdx + 1).takeIf { it < args.size && args[it] is Int }
                        if (styleModeIdx != null) {
                            val rawStyleMode = (args[styleModeIdx] as? Int) ?: 0
                            if (rawStyleMode != 5 && rawStyleMode != 6) {
                                args[styleModeIdx] = if (isAlienMode(holder, irm)) 6 else 5
                            }
                        }
                        param.setObjectExtra(EXTRA_PENDING_ACTION, action)
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            if (IN_HOOK.get() == true) return
                            val pending = param.getObjectExtra(EXTRA_PENDING_ACTION) as? RenderAction ?: return
                            if (pending == RenderAction.PASS_THROUGH) return

                            val args = param.args
                            val iconType = args.getOrNull(findClockIconTypeIndex(args)) as? String
                            val resultBitmap = param.result as? Bitmap
                            val includeStaticPlate = shouldIncludeStaticGlassPlate()
                            if (iconType == "clock_dial" && isLauncherProcess &&
                                (pending != RenderAction.RENDER_DYNAMIC_LIQUID_GLASS || !includeStaticPlate)
                            ) {
                                val context = args.getOrNull(0) as? Context
                                val irm = param.thisObject
                                if (context != null && irm != null) {
                                    val config = ConfigReader.getSnapshot(context)
                                    val lightCtx = LightContextHelper.pinLight(context)
                                    val holder = resolveIrmReflection(irm.javaClass)
                                    val iconSize = (resultBitmap?.width ?: readIntField(holder.mIconSizeField, irm, 192))
                                        .let { if (it > 0) it else 192 }
                                    val firstTemplate = readTemplates(holder, irm)?.firstOrNull()
                                    val maskBitmap = MonochromeRenderer.extractMaskBitmap(firstTemplate)
                                    val dial = if (pending == RenderAction.RENDER_DYNAMIC_LIQUID_GLASS) {
                                        renderEmptyLauncherClockDialLiquidGlass(iconSize, maskBitmap)
                                    } else {
                                        val addBorder = (args.getOrNull(3) as? Boolean) ?: true
                                        val palette = resolvePalette(irm, lightCtx, config)
                                        renderEmptyLauncherClockDialMonochrome(
                                            irm = irm,
                                            palette = palette,
                                            iconSize = iconSize,
                                            maskBitmap = maskBitmap,
                                            firstTemplate = firstTemplate,
                                            addBorder = addBorder
                                        )
                                    }
                                    markRendered(dial)
                                    param.result = dial
                                    return
                                }
                            }
                            if (resultBitmap != null) {
                                if (pending == RenderAction.RENDER_DYNAMIC_LIQUID_GLASS && iconType == "clock_dial") {
                                    val context = args.getOrNull(0) as? Context
                                    val irm = param.thisObject
                                    if (context != null && irm != null) {
                                        val config = ConfigReader.getSnapshot(context)
                                        val lightCtx = LightContextHelper.pinLight(context)
                                        val holder = resolveIrmReflection(irm.javaClass)
                                        val glassColors = resolveLiquidGlassColors(irm, lightCtx, config)
                                        val firstTemplate = readTemplates(holder, irm)?.firstOrNull()
                                        val maskBitmap = MonochromeRenderer.extractMaskBitmap(firstTemplate)
                                        val converted = LiquidGlassRenderer.convertBlackWhiteDynamicToLiquidGlass(
                                            rawBlackWhite = resultBitmap,
                                            glassColors = glassColors,
                                            iconSize = resultBitmap.width.coerceAtLeast(1),
                                            maskBitmap = maskBitmap,
                                            includeStaticGlassPlate = includeStaticPlate
                                        )
                                        markRendered(converted)
                                        param.result = converted
                                        return
                                    }
                                }
                                markRendered(resultBitmap)
                                return
                            }

                            if (iconType == "clock_dial") {
                                val context = args.getOrNull(0) as? Context ?: return
                                val packageName = args.getOrNull(1) as? String ?: return
                                val addBorder = (args.getOrNull(3) as? Boolean) ?: true
                                val irm = param.thisObject ?: return
                                val config = ConfigReader.getSnapshot(context)
                                if (!config.enabled) return
                                val lightCtx = LightContextHelper.pinLight(context)
                                val holder = resolveIrmReflection(irm.javaClass)
                                val iconSize = readIntField(holder.mIconSizeField, irm, 192).let { if (it > 0) it else 192 }
                                val firstTemplate = readTemplates(holder, irm)?.firstOrNull()
                                val maskBitmap = MonochromeRenderer.extractMaskBitmap(firstTemplate)
                                val dyn = if (pending == RenderAction.RENDER_DYNAMIC_LIQUID_GLASS) {
                                    val glassColors = resolveLiquidGlassColors(irm, lightCtx, config)
                                    renderDynamicLiquidGlass(
                                        irm = irm,
                                        lightCtx = lightCtx,
                                        packageName = packageName,
                                        glassColors = glassColors,
                                        iconSize = iconSize,
                                        maskBitmap = maskBitmap,
                                        includeStaticPlate = includeStaticPlate
                                    )
                                } else {
                                    val palette = resolvePalette(irm, lightCtx, config)
                                    renderDynamicMonochrome(
                                        irm = irm,
                                        lightCtx = lightCtx,
                                        packageName = packageName,
                                        palette = palette,
                                        iconSize = iconSize,
                                        maskBitmap = maskBitmap,
                                        firstTemplate = firstTemplate,
                                        addBorder = addBorder
                                    )
                                }
                                if (dyn != null) {
                                    markRendered(dyn)
                                    param.result = dyn
                                }
                            }
                        } finally {
                            exitSuppressTf(param)
                        }
                    }
                }
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: hook IconRedrawManager.createClockIconBitmap failed: ${t.message}")
        }
    }

    private fun findClockIconTypeIndex(args: Array<Any?>): Int {
        for (i in 3 until args.size) {
            val v = args[i]
            if (v is String && v.startsWith("clock_")) {
                return i
            }
        }
        return 6
    }

    private fun hookLauncherTfColors(symbols: LauncherSymbols?) {
        val tfMethod = symbols?.tfColorsMethod ?: run {
            XposedBridge.log("$TAG: TfColors method not resolved")
            return
        }
        try {
            XposedBridge.hookMethod(
                tfMethod,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (IN_HOOK.get() == true) return
                        if ((SUPPRESS_TF_OVERRIDE_DEPTH.get() ?: 0) > 0) return
                        val appCtx = AndroidAppHelper.currentApplication() ?: return
                        val config = ConfigReader.getSnapshot(appCtx)
                        if (!config.enabled ||
                            (config.mode != IconMode.FULL_MONOCHROME && config.mode != IconMode.LIQUID_GLASS)
                        ) {
                            return
                        }
                        val orig = param.result as? IntArray
                        val fallbackBack = orig?.getOrNull(0) ?: 0
                        val fallbackFore = orig?.getOrNull(1) ?: 0
                        val fallbackMain = orig?.getOrNull(2) ?: 0
                        val lightCtx = LightContextHelper.pinLight(appCtx)
                        if (config.mode == IconMode.LIQUID_GLASS) {
                            val glassColors = PaletteResolver.resolveLiquidGlass(
                                context = lightCtx,
                                config = config,
                                fallbackSystemBack = fallbackBack,
                                fallbackSystemFore = fallbackFore,
                                fallbackSystemMain = fallbackMain
                            )
                            val opaqueGlyph = ModuleConfig.ensureOpaqueAlpha(glassColors.glyphColor)
                            // Pure black bg so clock_dial converts cleanly to transparent interior while
                            // clock_hour / clock_minute / clock_dial_center render in crisp glyphColor.
                            param.result = intArrayOf(
                                0xFF000000.toInt(),
                                opaqueGlyph,
                                opaqueGlyph
                            )
                            return
                        }
                        val palette = PaletteResolver.resolve(
                            context = lightCtx,
                            config = config,
                            fallbackSystemBack = fallbackBack,
                            fallbackSystemFore = fallbackFore,
                            fallbackSystemMain = fallbackMain
                        )
                        val opaqueBack = ModuleConfig.ensureOpaqueAlpha(palette.backColor)
                        val opaqueFore = ModuleConfig.ensureOpaqueAlpha(palette.foreColor)
                        param.result = intArrayOf(
                            opaqueBack,
                            opaqueFore,
                            opaqueFore
                        )
                    }
                }
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: hook TfColors.${tfMethod.name} failed: ${t.message}")
        }
    }

    private fun hookLauncherHotseat(cl: ClassLoader) {
        val iconManagerClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.icon.data.iconcache.IconManager",
            cl
        ) ?: return

        try {
            XposedBridge.hookAllMethods(
                iconManagerClass,
                "getExploreHotseatIcon",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        HOTSEAT_RENDERED_IN_IRM.set(false)
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (IN_HOOK.get() == true) return
                        if (HOTSEAT_RENDERED_IN_IRM.get() == true) return
                        val resultBitmap = param.result as? Bitmap ?: return
                        if (renderedBitmaps.contains(resultBitmap)) return
                        val itemInfo = param.args.firstOrNull() ?: return
                        val pkg = LauncherSymbolResolver.extractPackageName(itemInfo) ?: return
                        if (pkg.isEmpty()) return
                        val act = LauncherSymbolResolver.extractActivityName(itemInfo)

                        val rawCtx = AndroidAppHelper.currentApplication() ?: return
                        val config = ConfigReader.getSnapshot(rawCtx)
                        if (!config.enabled || config.isPackageExcluded(pkg)) {
                            return
                        }

                        val lightCtx = LightContextHelper.pinLight(rawCtx)
                        val irm = getExploreRedrawManagerInstance(cl)
                            ?: getIconRedrawMangerInstance(lightCtx, cl)
                            ?: return
                        val isSystem = isSystemPackage(lightCtx, pkg)
                        val hasSimple = if (config.mode == IconMode.HYBRID && !isSystem) {
                            probeSimpleIconThemeRes(irm, lightCtx, pkg, act, 0)
                        } else {
                            false
                        }

                        val action = RenderDecision.decide(
                            config = config,
                            packageName = pkg,
                            isSystemApp = isSystem,
                            hasSimpleIconThemeRes = hasSimple
                        )
                        if (action == RenderAction.PASS_THROUGH) {
                            return
                        }

                        val srcArgDrawable = param.args.firstOrNull { it is Drawable } as? Drawable
                        val rendered = renderForAction(
                            irm = irm,
                            lightCtx = lightCtx,
                            srcDrawableProvider = {
                                srcArgDrawable
                                    ?: resolveAppDrawable(lightCtx, pkg, act)
                                    ?: BitmapDrawable(lightCtx.resources, resultBitmap)
                            },
                            packageName = pkg,
                            activityName = act,
                            config = config,
                            action = action,
                            addBorder = true
                        )
                        if (rendered != null) {
                            markRendered(rendered)
                            param.result = rendered
                        }
                    }
                }
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: hook IconManager.getExploreHotseatIcon failed: ${t.message}")
        }
    }

    /**
     * Hooks OriginOS 7's multi-cell stretched / deform icon builders (`2x1`, `1x2`, `2x2`)
     * dynamically via DEX-resolved symbols so stretched icons work across all OriginOS 7 versions.
     */
    private fun hookLauncherMorphIcons(cl: ClassLoader, symbols: LauncherSymbols?) {
        // 1) Primary stretched bitmap builder: MorphIconUtils (e.g. createOverseaRuleScaleBitmap)
        symbols?.morphScaleBitmapMethod?.let { morphMethod ->
            try {
                XposedBridge.hookMethod(
                    morphMethod,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (IN_HOOK.get() == true) return
                            val resultBitmap = param.result as? Bitmap ?: return
                            if (renderedBitmaps.contains(resultBitmap)) return

                            val morphState = (param.args.getOrNull(1) as? Int) ?: 0
                            val (spanX, spanY) = morphStateToSpan(morphState)
                            if (spanX <= 1 && spanY <= 1) return

                            val stringArgs = param.args.filterIsInstance<String>()
                            val itemInfo = param.args.firstOrNull { arg ->
                                arg != null && arg !is Bitmap && arg !is String &&
                                    arg !is Number && arg !is Boolean
                            }
                            val pkg = stringArgs.getOrNull(0)?.takeIf { it.isNotBlank() }
                                ?: extractPackageFromItemInfo(itemInfo)
                                ?: return
                            val act = stringArgs.getOrNull(1)?.takeIf { it.isNotBlank() }
                                ?: extractActivityFromItemInfo(itemInfo)

                            val themed = renderStretchedIconForLauncher(
                                cl = cl,
                                shapeSourceBitmap = resultBitmap,
                                packageName = pkg,
                                activityName = act,
                                spanX = spanX,
                                spanY = spanY
                            )
                            if (themed != null) {
                                markRendered(themed)
                                param.result = themed
                            }
                        }
                    }
                )
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: hook MorphIconUtils.${morphMethod.name} failed: ${t.message}")
            }
        }

        // 2) Safety net on DeformIconSizeStyleManager BitmapDrawable builders
        for (deformMethod in symbols?.deformMgrDrawableMethods.orEmpty()) {
            try {
                XposedBridge.hookMethod(
                    deformMethod,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (IN_HOOK.get() == true) return
                            val outDrawable = param.result as? BitmapDrawable ?: return
                            val resultBitmap = outDrawable.bitmap ?: return
                            if (renderedBitmaps.contains(resultBitmap)) return

                            val morphState = (param.args.getOrNull(1) as? Int) ?: 0
                            val (spanX, spanY) = morphStateToSpan(morphState)
                            if (spanX <= 1 && spanY <= 1) return

                            val itemInfo = param.args.getOrNull(5)
                            val pkg = (param.args.getOrNull(3) as? String)?.takeIf { it.isNotBlank() }
                                ?: extractPackageFromItemInfo(itemInfo)
                                ?: return
                            val act = (param.args.getOrNull(4) as? String)?.takeIf { it.isNotBlank() }
                                ?: extractActivityFromItemInfo(itemInfo)

                            val themed = renderStretchedIconForLauncher(
                                cl = cl,
                                shapeSourceBitmap = resultBitmap,
                                packageName = pkg,
                                activityName = act,
                                spanX = spanX,
                                spanY = spanY
                            ) ?: return

                            markRendered(themed)
                            val appCtx = AndroidAppHelper.currentApplication()
                            val res = appCtx?.resources
                            param.result = wrapBitmapLikeDrawable(outDrawable, res, themed)
                        }
                    }
                )
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: hook DeformMgr.${deformMethod.name} failed: ${t.message}")
            }
        }
    }

    /**
     * Hooks OriginOS 7's live dynamic Clock renderer (`Launcher.DynamicClockIcon`) resolved via DEX
     * scanning so the live dial & rotating hands render cleanly across all OriginOS 7 builds.
     */
    private fun hookLauncherDynamicClock(cl: ClassLoader, symbols: LauncherSymbols?) {
        val clockCreateMethod = symbols?.dynamicClockCreateMethod ?: run {
            XposedBridge.log("$TAG: DynamicClockIcon create method not resolved")
            return
        }

        try {
            XposedBridge.hookMethod(
                clockCreateMethod,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (IN_HOOK.get() == true) return
                        val rawCtx = (param.args.getOrNull(0) as? Context)
                            ?: AndroidAppHelper.currentApplication()
                            ?: return
                        val config = ConfigReader.getSnapshot(rawCtx)
                        if (!config.enabled || config.isPackageExcluded("com.android.BBKClock")) {
                            return
                        }
                        if (config.mode != IconMode.FULL_MONOCHROME && config.mode != IconMode.LIQUID_GLASS) {
                            return
                        }

                        val morphState = (param.args.getOrNull(1) as? Int) ?: 3
                        val clockObj = param.thisObject ?: return
                        val structMap = try {
                            symbols.dynamicClockStructMapField?.get(clockObj) as? Map<*, *>
                        } catch (_: Throwable) {
                            null
                        } ?: return
                        val struct = structMap[morphState] ?: return

                        val bitmapFields = struct.javaClass.declaredFields.filter {
                            !Modifier.isStatic(it.modifiers) && it.type == Bitmap::class.java
                        }.onEach { it.isAccessible = true }
                        val drawableFields = struct.javaClass.declaredFields.filter {
                            !Modifier.isStatic(it.modifiers) && BitmapDrawable::class.java.isAssignableFrom(it.type)
                        }.onEach { it.isAccessible = true }

                        val dialField = symbols.clockStructDialField ?: bitmapFields.getOrNull(0)
                        val hourField = symbols.clockStructHourField ?: bitmapFields.getOrNull(1)
                        val minuteField = symbols.clockStructMinuteField ?: bitmapFields.getOrNull(2)
                        val secondField = symbols.clockStructSecondField ?: bitmapFields.getOrNull(3)
                        val hourDrawableField = symbols.clockStructHourDrawableField ?: drawableFields.getOrNull(0)
                        val minuteDrawableField = symbols.clockStructMinuteDrawableField ?: drawableFields.getOrNull(1)
                        val secondDrawableField = symbols.clockStructSecondDrawableField ?: drawableFields.getOrNull(2)

                        val lightCtx = LightContextHelper.pinLight(rawCtx)
                        val irm = getExploreRedrawManagerInstance(cl)
                            ?: getIconRedrawMangerInstance(lightCtx, cl)

                        val existingDial = (dialField?.get(struct) as? Bitmap) ?: (param.result as? Bitmap)
                        val existingHourDrawable = hourDrawableField?.get(struct) as? BitmapDrawable
                        val existingHourBmp = existingHourDrawable?.bitmap
                        val dialW = existingDial?.width?.takeIf { it > 0 } ?: 192
                        val dialH = existingDial?.height?.takeIf { it > 0 } ?: 192
                        val handW = existingHourBmp?.width?.takeIf { it > 0 } ?: dialW
                        val handH = existingHourBmp?.height?.takeIf { it > 0 } ?: dialH

                        val (spanX, spanY) = morphStateToSpan(morphState)
                        val hourVec = loadSimpleClockVector(lightCtx, "clock_hour", spanX, spanY)
                        val minuteVec = loadSimpleClockVector(lightCtx, "clock_minute", spanX, spanY)
                        val secondVec = loadSimpleClockVector(lightCtx, "clock_dial_center", spanX, spanY)
                        if (hourVec == null || minuteVec == null) {
                            return
                        }

                        val holder = irm?.let { resolveIrmReflection(it.javaClass) }
                        val firstTemplate = if (irm != null && holder != null) {
                            readTemplates(holder, irm)?.firstOrNull()
                        } else {
                            null
                        }
                        val maskBitmap = MonochromeRenderer.extractMaskBitmap(firstTemplate)

                        val newDial: Bitmap
                        val handColor: Int
                        if (config.mode == IconMode.LIQUID_GLASS) {
                            val glassColors = if (irm != null) {
                                resolveLiquidGlassColors(irm, lightCtx, config)
                            } else {
                                PaletteResolver.resolveLiquidGlass(lightCtx, config)
                            }
                            newDial = if (shouldIncludeStaticGlassPlate()) {
                                LiquidGlassRenderer.renderAppLiquidGlass(
                                    lightContext = lightCtx,
                                    srcDrawable = android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT),
                                    glassColors = glassColors,
                                    iconSize = minOf(dialW, dialH),
                                    maskBitmap = if (spanX == 1 && spanY == 1) maskBitmap else null,
                                    includeStaticGlassPlate = true,
                                    packageName = "com.android.BBKClock"
                                )
                            } else {
                                renderEmptyLauncherClockDialLiquidGlass(
                                    width = dialW,
                                    height = dialH
                                )
                            }
                            handColor = glassColors.glyphColor
                        } else {
                            val palette = if (irm != null) {
                                resolvePalette(irm, lightCtx, config)
                            } else {
                                PaletteResolver.resolve(lightCtx, config)
                            }
                            newDial = if (spanX == 1 && spanY == 1 && irm != null) {
                                renderEmptyLauncherClockDialMonochrome(
                                    irm = irm,
                                    palette = palette,
                                    iconSize = dialW,
                                    maskBitmap = maskBitmap,
                                    firstTemplate = firstTemplate,
                                    addBorder = true
                                )
                            } else {
                                renderEmptyStretchedClockDialMonochrome(
                                    palette = palette,
                                    width = dialW,
                                    height = dialH,
                                    shapeMask = existingDial
                                )
                            }
                            handColor = ModuleConfig.ensureOpaqueAlpha(palette.foreColor)
                        }

                        val rawHour = renderSimpleClockLayerBitmap(lightCtx, hourVec, handW, handH, handColor)
                        val rawMinute = renderSimpleClockLayerBitmap(lightCtx, minuteVec, handW, handH, handColor)
                        val rawSecond = if (secondVec != null) {
                            renderSimpleClockLayerBitmap(lightCtx, secondVec, handW, handH, handColor)
                        } else {
                            null
                        }
                        val newHour: Bitmap
                        val newMinute: Bitmap
                        val newSecond: Bitmap?
                        if (config.mode == IconMode.LIQUID_GLASS) {
                            val hourSolidMask = arrayOfNulls<Bitmap>(1)
                            val minuteSolidMask = arrayOfNulls<Bitmap>(1)
                            val secondSolidMask = arrayOfNulls<Bitmap>(1)
                            newHour = enhanceClockLayerForGlass(
                                src = rawHour,
                                tintColor = handColor,
                                boostTranslucentRing = false,
                                addCenteredDepthShadow = true,
                                outSolidMask = hourSolidMask
                            )
                            newMinute = enhanceClockLayerForGlass(
                                src = rawMinute,
                                tintColor = handColor,
                                boostTranslucentRing = true,
                                addCenteredDepthShadow = true,
                                outSolidMask = minuteSolidMask
                            )
                            newSecond = rawSecond?.let {
                                enhanceClockLayerForGlass(
                                    src = it,
                                    tintColor = handColor,
                                    boostTranslucentRing = false,
                                    addCenteredDepthShadow = true,
                                    outSolidMask = secondSolidMask
                                )
                            }
                            val hMask = hourSolidMask[0]
                            val mMask = minuteSolidMask[0]
                            if (hMask != null && mMask != null) {
                                cachedClockHandTemplates = ClockHandTemplates(
                                    size = handW.coerceAtLeast(1),
                                    hourMask = hMask,
                                    minuteHandMask = mMask,
                                    secondDotMask = secondSolidMask[0]
                                )
                            }
                        } else {
                            newHour = rawHour
                            newMinute = rawMinute
                            newSecond = rawSecond
                        }

                        val res = rawCtx.resources
                        val hourWrapped = wrapBitmapLikeDrawable(existingHourDrawable, res, newHour)
                        val prevMinuteDrawable = minuteDrawableField?.get(struct) as? BitmapDrawable
                        val minuteWrapped = wrapBitmapLikeDrawable(prevMinuteDrawable, res, newMinute)
                        val prevSecondDrawable = secondDrawableField?.get(struct) as? BitmapDrawable
                        val secondWrapped = if (newSecond != null) {
                            wrapBitmapLikeDrawable(prevSecondDrawable, res, newSecond)
                        } else {
                            prevSecondDrawable
                        }

                        dialField?.set(struct, newDial)
                        hourField?.set(struct, newHour)
                        minuteField?.set(struct, newMinute)
                        if (newSecond != null) {
                            secondField?.set(struct, newSecond)
                        }
                        if (hourWrapped != null) hourDrawableField?.set(struct, hourWrapped)
                        if (minuteWrapped != null) minuteDrawableField?.set(struct, minuteWrapped)
                        if (secondWrapped != null) secondDrawableField?.set(struct, secondWrapped)

                        markRendered(newDial)
                        param.result = newDial
                    }
                }
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: hook DynamicClockIcon.${clockCreateMethod.name} failed: ${t.message}")
        }
    }

    /**
     * Releases Launcher's cached DynamicClockIcon layers so switching modes or palettes
     * immediately rebuilds the live Clock dial and hands with zero stale cache.
     */
    fun clearDynamicClockCache(@Suppress("UNUSED_PARAMETER") cl: ClassLoader) {
        try {
            val getInstance = symbolsRef?.dynamicClockGetInstanceMethod ?: return
            val releaseMethod = symbolsRef?.dynamicClockReleaseMethod ?: return
            val comp = clockComp ?: ComponentName("com.android.BBKClock", "com.android.BBKClock.Timer")
            val instance = getInstance.invoke(null, comp) ?: return
            releaseMethod.invoke(instance)
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: clearDynamicClockCache failed: ${t.message}")
        }
    }

    private fun loadSimpleClockVector(
        lightCtx: Context,
        part: String,
        spanX: Int,
        spanY: Int
    ): Drawable? {
        return try {
            val res = lightCtx.packageManager.getResourcesForApplication("com.vivo.simpleiconthemeres")
            val shape = "${spanX}x${spanY}"
            val candidates = listOf(
                "com_android_bbkclock_b_s5_${part}_${shape}_0",
                "com_android_bbkclock_b_s5_${part}_1x1_0",
                "com_android_bbkclock_${part}_b_s5_${shape}_mc",
                "com_android_bbkclock_${part}_b_s5_${shape}_sc",
                "com_android_bbkclock_${part}_b_s5_1x1_mc",
                "com_android_bbkclock_${part}_b_s5_1x1_sc"
            )
            for (name in candidates) {
                val id = res.getIdentifier(name, "drawable", "com.vivo.simpleiconthemeres")
                if (id != 0) {
                    val d = res.getDrawable(id, lightCtx.theme)
                    if (d != null) return d
                }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun renderSimpleClockLayerBitmap(
        lightCtx: Context,
        vectorDrawable: Drawable,
        width: Int,
        height: Int,
        tintColor: Int
    ): Bitmap {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val raw = MonochromeRenderer.createSrgbBitmap(w, h)
        val out = MonochromeRenderer.createSrgbBitmap(w, h)
        try {
            val clone = MonochromeRenderer.cloneMutableDrawable(vectorDrawable, lightCtx)
            clone.colorFilter = null
            clone.setTintList(null)
            clone.setBounds(0, 0, w, h)
            val rawCanvas = Canvas(raw)
            MonochromeRenderer.disableCanvasNightMode(rawCanvas)
            clone.draw(rawCanvas)

            // SRC_IN tint preserves each vector path's exact fillAlpha (e.g. 0.3 on the outer
            // clock donut ring vs 1.0 on the minute hand) while recoloring RGB cleanly!
            val outCanvas = Canvas(out)
            MonochromeRenderer.disableCanvasNightMode(outCanvas)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                colorFilter = PorterDuffColorFilter(tintColor, PorterDuff.Mode.SRC_IN)
            }
            outCanvas.drawBitmap(raw, 0f, 0f, paint)
        } finally {
            raw.recycle()
        }
        return out
    }

    private fun renderEmptyLauncherClockDialMonochrome(
        irm: Any,
        palette: PaletteColors,
        iconSize: Int,
        maskBitmap: Bitmap?,
        firstTemplate: Any?,
        addBorder: Boolean
    ): Bitmap {
        val size = iconSize.coerceAtLeast(1)
        val raw = MonochromeRenderer.createSrgbBitmap(size, size)
        val canvas = Canvas(raw)
        MonochromeRenderer.disableCanvasNightMode(canvas)
        canvas.drawColor(ModuleConfig.ensureOpaqueAlpha(palette.backColor))
        return MonochromeRenderer.applyMaskAndBorder(
            irm = irm,
            bitmap = raw,
            iconSize = size,
            maskBitmap = maskBitmap,
            firstTemplate = firstTemplate,
            addBorder = addBorder
        )
    }

    private fun renderEmptyStretchedClockDialMonochrome(
        palette: PaletteColors,
        width: Int,
        height: Int,
        shapeMask: Bitmap?
    ): Bitmap {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val out = MonochromeRenderer.createSrgbBitmap(w, h)
        val canvas = Canvas(out)
        MonochromeRenderer.disableCanvasNightMode(canvas)
        canvas.drawColor(ModuleConfig.ensureOpaqueAlpha(palette.backColor))
        if (shapeMask != null && !shapeMask.isRecycled) {
            val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
            }
            canvas.drawBitmap(shapeMask, null, Rect(0, 0, w, h), maskPaint)
        }
        return out
    }

    private fun renderEmptyLauncherClockDialLiquidGlass(
        width: Int,
        @Suppress("UNUSED_PARAMETER") maskBitmap: Bitmap? = null,
        height: Int = width
    ): Bitmap {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val out = MonochromeRenderer.createSrgbBitmap(w, h)
        val canvas = Canvas(out)
        MonochromeRenderer.disableCanvasNightMode(canvas)
        val radius = minOf(w, h) * 0.252f
        val anchorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = LiquidGlassRenderer.INVISIBLE_SQUIRCLE_ANCHOR_ARGB
        }
        canvas.drawRoundRect(0f, 0f, w.toFloat(), h.toFloat(), radius, radius, anchorPaint)
        return out
    }

    internal data class ClockHandTemplates(
        val size: Int,
        val hourMask: Bitmap,
        val minuteHandMask: Bitmap,
        val secondDotMask: Bitmap?
    )

    @Volatile
    internal var cachedClockHandTemplates: ClockHandTemplates? = null

    private fun enhanceClockLayerForGlass(
        src: Bitmap,
        tintColor: Int,
        boostTranslucentRing: Boolean,
        addCenteredDepthShadow: Boolean,
        outSolidMask: Array<Bitmap?>? = null
    ): Bitmap {
        if (src.isRecycled || src.width <= 0 || src.height <= 0) return src
        val w = src.width
        val h = src.height
        val count = w * h
        val pixels = IntArray(count)
        src.getPixels(pixels, 0, w, 0, 0, w, h)

        val sourceGlyphAlpha = android.graphics.Color.alpha(tintColor).coerceAtLeast(1)
        val rgb = tintColor and 0x00FFFFFF
        val solidPixels = if (addCenteredDepthShadow) IntArray(count) else null
        val normalizedMaskPixels = if (outSolidMask != null) IntArray(count) else null
        val solidThreshold = if (boostTranslucentRing) 110 else 1

        for (i in 0 until count) {
            val origA = (pixels[i] ushr 24) and 0xFF
            if (origA == 0) continue
            val unscaledA = kotlin.math.round(origA * 255f / sourceGlyphAlpha).toInt().coerceIn(0, 255)
            if (unscaledA >= solidThreshold) {
                if (solidPixels != null) {
                    solidPixels[i] = (origA shl 24) or rgb
                }
                if (normalizedMaskPixels != null) {
                    normalizedMaskPixels[i] = (unscaledA shl 24) or 0x00FFFFFF
                }
            }
            if (boostTranslucentRing) {
                val remappedUnscaled = io.github.originos.globalicons.render.LiquidGlassMath
                    .remapClockRingAlphaForGlass(unscaledA)
                val newA = kotlin.math.round(remappedUnscaled * sourceGlyphAlpha / 255f)
                    .toInt()
                    .coerceIn(0, 255)
                pixels[i] = (newA shl 24) or rgb
            }
        }

        if (outSolidMask != null && normalizedMaskPixels != null) {
            val maskBmp = MonochromeRenderer.createSrgbBitmap(w, h)
            maskBmp.setPixels(normalizedMaskPixels, 0, w, 0, 0, w, h)
            outSolidMask[0] = maskBmp
        }

        val out = MonochromeRenderer.createSrgbBitmap(w, h)
        val canvas = Canvas(out)
        MonochromeRenderer.disableCanvasNightMode(canvas)

        if (solidPixels != null) {
            val solidBmp = MonochromeRenderer.createSrgbBitmap(w, h)
            solidBmp.setPixels(solidPixels, 0, w, 0, 0, w, h)
            val blurRadius = (minOf(w, h) * 0.014f).coerceAtLeast(2f)
            val shadowBlurPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                maskFilter = android.graphics.BlurMaskFilter(
                    blurRadius,
                    android.graphics.BlurMaskFilter.Blur.NORMAL
                )
            }
            val offset = IntArray(2)
            val shadowAlpha = solidBmp.extractAlpha(shadowBlurPaint, offset)
            val shadowDrawPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0x32000000
            }
            canvas.drawBitmap(shadowAlpha, offset[0].toFloat(), offset[1].toFloat(), shadowDrawPaint)
            shadowAlpha.recycle()
            solidBmp.recycle()
        }

        if (boostTranslucentRing) {
            val boosted = MonochromeRenderer.createSrgbBitmap(w, h)
            boosted.setPixels(pixels, 0, w, 0, 0, w, h)
            canvas.drawBitmap(boosted, 0f, 0f, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
            boosted.recycle()
        } else {
            canvas.drawBitmap(src, 0f, 0f, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        }
        return out
    }

    private fun wrapBitmapLikeDrawable(
        previous: BitmapDrawable?,
        res: Resources?,
        bitmap: Bitmap
    ): BitmapDrawable? {
        if (previous == null) {
            return if (res != null) BitmapDrawable(res, bitmap) else BitmapDrawable(null, bitmap)
        }
        return try {
            val cls = previous.javaClass
            val instance = if (res != null) {
                try {
                    cls.getConstructor(Resources::class.java, Bitmap::class.java).newInstance(res, bitmap)
                } catch (_: Throwable) {
                    BitmapDrawable(res, bitmap)
                }
            } else {
                try {
                    cls.getConstructor(Bitmap::class.java).newInstance(bitmap)
                } catch (_: Throwable) {
                    BitmapDrawable(null, bitmap)
                }
            }
            if (cls.isInstance(instance)) {
                var cur: Class<*>? = cls
                while (cur != null && cur != BitmapDrawable::class.java && cur != Any::class.java) {
                    for (f in cur.declaredFields) {
                        if (!Modifier.isStatic(f.modifiers) && f.type == Boolean::class.javaPrimitiveType) {
                            f.isAccessible = true
                            try {
                                f.setBoolean(instance, f.getBoolean(previous))
                            } catch (_: Throwable) {
                            }
                        }
                    }
                    cur = cur.superclass
                }
            }
            try {
                instance.alpha = previous.alpha
            } catch (_: Throwable) {
            }
            instance
        } catch (_: Throwable) {
            BitmapDrawable(res, bitmap)
        }
    }

    private fun renderStretchedIconForLauncher(
        cl: ClassLoader,
        shapeSourceBitmap: Bitmap,
        packageName: String,
        activityName: String?,
        spanX: Int,
        spanY: Int
    ): Bitmap? {
        val rawCtx = AndroidAppHelper.currentApplication() ?: return null
        val config = ConfigReader.getSnapshot(rawCtx)
        if (!config.enabled || packageName.isEmpty() || config.isPackageExcluded(packageName)) {
            return null
        }

        val lightCtx = LightContextHelper.pinLight(rawCtx)
        val irm = getExploreRedrawManagerInstance(cl)
            ?: getIconRedrawMangerInstance(lightCtx, cl)
            ?: return null

        val isSystem = isSystemPackage(lightCtx, packageName)
        val hasSimple = if (config.mode == IconMode.HYBRID && !isSystem) {
            probeSimpleIconThemeRes(irm, lightCtx, packageName, activityName, 0)
        } else {
            false
        }
        val action = RenderDecision.decide(
            config = config,
            packageName = packageName,
            isSystemApp = isSystem,
            hasSimpleIconThemeRes = hasSimple
        )
        if (action == RenderAction.PASS_THROUGH) {
            return null
        }

        // Load SimpleIconThemeRes stretched vector layers if available (system & CN apps in Mono/Glass)
        val holder = resolveIrmReflection(irm.javaClass)
        var simpleMatchesSpan = false
        val simpleLayers = if (config.mode == IconMode.FULL_MONOCHROME || config.mode == IconMode.LIQUID_GLASS) {
            val exactSpan = loadSimpleIconLayers(
                irm = irm,
                holder = holder,
                lightCtx = lightCtx,
                packageName = packageName,
                activityName = activityName,
                spanX = spanX,
                spanY = spanY,
                isSingle = false,
                weatherType = -1,
                useSingleSuffix = false
            )
            if (exactSpan != null) {
                simpleMatchesSpan = true
                exactSpan
            } else {
                loadSimpleIconLayers(
                    irm = irm,
                    holder = holder,
                    lightCtx = lightCtx,
                    packageName = packageName,
                    activityName = activityName,
                    spanX = 1,
                    spanY = 1,
                    isSingle = false,
                    weatherType = -1,
                    useSingleSuffix = false
                )
            }
        } else {
            null
        }

        val srcDrawable = if (simpleLayers == null) {
            resolveAppDrawable(lightCtx, packageName, activityName)
        } else {
            null
        }

        return when (config.mode) {
            IconMode.LIQUID_GLASS -> {
                val glassColors = resolveLiquidGlassColors(irm, lightCtx, config)
                LiquidGlassRenderer.renderStretchedLiquidGlass(
                    lightContext = lightCtx,
                    shapeSourceBitmap = shapeSourceBitmap,
                    srcDrawable = srcDrawable,
                    simpleMc = simpleLayers?.mc,
                    simpleSc = simpleLayers?.sc,
                    simpleCacheKey = simpleLayers?.cacheKey,
                    simpleMatchesSpan = simpleMatchesSpan,
                    glassColors = glassColors,
                    spanX = spanX,
                    spanY = spanY,
                    includeStaticGlassPlate = shouldIncludeStaticGlassPlate(),
                    packageName = packageName
                )
            }
            IconMode.HYBRID, IconMode.FULL_MONOCHROME -> {
                val palette = resolvePalette(irm, lightCtx, config)
                LiquidGlassRenderer.renderStretchedMonochrome(
                    lightContext = lightCtx,
                    shapeSourceBitmap = shapeSourceBitmap,
                    srcDrawable = srcDrawable,
                    simpleMc = simpleLayers?.mc,
                    simpleSc = simpleLayers?.sc,
                    simpleCacheKey = simpleLayers?.cacheKey,
                    simpleMatchesSpan = simpleMatchesSpan,
                    palette = palette,
                    spanX = spanX,
                    spanY = spanY,
                    packageName = packageName
                )
            }
        }
    }

    private fun morphStateToSpan(morphState: Int): Pair<Int, Int> {
        return when (morphState) {
            4 -> 2 to 1
            5 -> 1 to 2
            6 -> 2 to 2
            else -> 1 to 1
        }
    }

    private fun extractPackageFromItemInfo(itemInfo: Any?): String? {
        return LauncherSymbolResolver.extractPackageName(itemInfo)
    }

    private fun extractActivityFromItemInfo(itemInfo: Any?): String? {
        return LauncherSymbolResolver.extractActivityName(itemInfo)
    }

    private fun decideAarAction(
        irm: Any,
        lightCtx: Context,
        config: ModuleConfig,
        packageName: String,
        activityName: String?
    ): RenderAction {
        val isSystem = isSystemPackage(lightCtx, packageName)
        val hasSimpleIconThemeRes = if (config.mode == IconMode.HYBRID && !isSystem) {
            probeSimpleIconThemeRes(irm, lightCtx, packageName, activityName, 0)
        } else {
            false
        }
        return RenderDecision.decide(
            config = config,
            packageName = packageName,
            isSystemApp = isSystem,
            hasSimpleIconThemeRes = hasSimpleIconThemeRes
        )
    }

    private fun enterSuppressTf(param: XC_MethodHook.MethodHookParam) {
        if (param.getObjectExtra(EXTRA_SUPPRESS_TF) == true) return
        param.setObjectExtra(EXTRA_SUPPRESS_TF, true)
        val current = SUPPRESS_TF_OVERRIDE_DEPTH.get() ?: 0
        SUPPRESS_TF_OVERRIDE_DEPTH.set(current + 1)
    }

    private fun exitSuppressTf(param: XC_MethodHook.MethodHookParam) {
        if (param.getObjectExtra(EXTRA_SUPPRESS_TF) != true) return
        param.setObjectExtra(EXTRA_SUPPRESS_TF, false)
        val current = SUPPRESS_TF_OVERRIDE_DEPTH.get() ?: 0
        SUPPRESS_TF_OVERRIDE_DEPTH.set(if (current <= 1) 0 else current - 1)
    }

    private fun markRendered(bitmap: Bitmap) {
        renderedBitmaps.add(bitmap)
        HOTSEAT_RENDERED_IN_IRM.set(true)
    }

    private fun resolveAppDrawable(
        context: Context,
        packageName: String,
        activityName: String?
    ): Drawable? {
        val pm = context.packageManager ?: return null
        if (!activityName.isNullOrEmpty()) {
            val resolvedClass = if (activityName.startsWith(".")) {
                packageName + activityName
            } else {
                activityName
            }
            try {
                return pm.getActivityIcon(ComponentName(packageName, resolvedClass))
            } catch (_: Throwable) {
            }
        }
        return try {
            pm.getApplicationIcon(packageName)
        } catch (_: Throwable) {
            null
        }
    }

    private fun getExploreRedrawManagerInstance(cl: ClassLoader): Any? {
        for (field in symbolsRef?.aarHolderFields.orEmpty()) {
            try {
                val mgr = field.get(null)
                if (mgr != null) return mgr
            } catch (_: Throwable) {
            }
        }
        return try {
            val imClass = XposedHelpers.findClassIfExists(
                "com.bbk.launcher2.icon.data.iconcache.IconManager",
                cl
            ) ?: return null
            val im = XposedHelpers.callStaticMethod(imClass, "getInstance") ?: return null
            XposedHelpers.getObjectField(im, "mExploreExquisiteHotseatIconRedrawManager")
        } catch (_: Throwable) {
            null
        }
    }

    private fun renderForAction(
        irm: Any,
        lightCtx: Context,
        srcDrawableProvider: () -> Drawable?,
        packageName: String,
        activityName: String?,
        config: ModuleConfig,
        action: RenderAction,
        addBorder: Boolean,
        spanX: Int = 1,
        spanY: Int = 1,
        isSingle: Boolean = false,
        weatherType: Int = -1,
        useSingleSuffix: Boolean = false
    ): Bitmap? {
        val holder = resolveIrmReflection(irm.javaClass)
        val iconSize = readIntField(holder.mIconSizeField, irm, 192).let { if (it > 0) it else 192 }
        val templates = readTemplates(holder, irm)
        val firstTemplate = templates?.firstOrNull()
        val maskBitmap = MonochromeRenderer.extractMaskBitmap(firstTemplate)

        if (action == RenderAction.RENDER_DYNAMIC_LIQUID_GLASS || action == RenderAction.RENDER_LIQUID_GLASS) {
            val glassColors = resolveLiquidGlassColors(irm, lightCtx, config)
            val includeStaticPlate = shouldIncludeStaticGlassPlate()

            if (action == RenderAction.RENDER_DYNAMIC_LIQUID_GLASS) {
                if (isLauncherProcess && packageName == "com.android.BBKClock" && !includeStaticPlate) {
                    // Never bake static hands into Launcher's base Clock bitmap when hardware LiquidGlass runs.
                    return renderEmptyLauncherClockDialLiquidGlass(iconSize, maskBitmap)
                }
                val dynGlass = renderDynamicLiquidGlass(
                    irm = irm,
                    lightCtx = lightCtx,
                    packageName = packageName,
                    glassColors = glassColors,
                    iconSize = iconSize,
                    maskBitmap = maskBitmap,
                    includeStaticPlate = includeStaticPlate
                )
                if (dynGlass != null) {
                    return dynGlass
                }
            }

            val simpleGlass = renderSimpleIconLiquidGlassIfAvailable(
                irm = irm,
                holder = holder,
                lightCtx = lightCtx,
                packageName = packageName,
                activityName = activityName,
                glassColors = glassColors,
                iconSize = iconSize,
                spanX = spanX,
                spanY = spanY,
                isSingle = isSingle,
                weatherType = weatherType,
                useSingleSuffix = useSingleSuffix,
                maskBitmap = maskBitmap,
                includeStaticPlate = includeStaticPlate
            )
            if (simpleGlass != null) {
                return simpleGlass
            }

            val srcDrawable = srcDrawableProvider() ?: return null
            return LiquidGlassRenderer.renderAppLiquidGlass(
                lightContext = lightCtx,
                srcDrawable = srcDrawable,
                glassColors = glassColors,
                iconSize = iconSize,
                maskBitmap = maskBitmap,
                includeStaticGlassPlate = includeStaticPlate,
                packageName = packageName
            )
        }

        val palette = resolvePalette(irm, lightCtx, config)

        if (action == RenderAction.RENDER_DYNAMIC_MONOCHROME) {
            if (isLauncherProcess && packageName == "com.android.BBKClock") {
                // Never bake static hands into Launcher's base Clock bitmap; q3/a draws live themed hands on top!
                return renderEmptyLauncherClockDialMonochrome(
                    irm = irm,
                    palette = palette,
                    iconSize = iconSize,
                    maskBitmap = maskBitmap,
                    firstTemplate = firstTemplate,
                    addBorder = addBorder
                )
            }
            val dynamicBitmap = renderDynamicMonochrome(
                irm = irm,
                lightCtx = lightCtx,
                packageName = packageName,
                palette = palette,
                iconSize = iconSize,
                maskBitmap = maskBitmap,
                firstTemplate = firstTemplate,
                addBorder = addBorder
            )
            if (dynamicBitmap != null) {
                return dynamicBitmap
            }
        }

        // In FULL_MONOCHROME, prefer OriginOS's crisp hand-authored vector layers from
        // SimpleIconThemeRes.apk (covering all system apps + supported CN apps) recolored
        // cleanly into our active monochrome palette instead of raster-extracting raw OEM bitmaps.
        if (config.mode == IconMode.FULL_MONOCHROME) {
            val simpleBitmap = renderSimpleIconMonochromeIfAvailable(
                irm = irm,
                holder = holder,
                lightCtx = lightCtx,
                packageName = packageName,
                activityName = activityName,
                palette = palette,
                iconSize = iconSize,
                spanX = spanX,
                spanY = spanY,
                isSingle = isSingle,
                weatherType = weatherType,
                useSingleSuffix = useSingleSuffix,
                maskBitmap = maskBitmap,
                firstTemplate = firstTemplate,
                addBorder = addBorder
            )
            if (simpleBitmap != null) {
                return simpleBitmap
            }
        }

        val srcDrawable = srcDrawableProvider() ?: return null
        return MonochromeRenderer.renderMonochrome(
            irm = irm,
            lightContext = lightCtx,
            srcDrawable = srcDrawable,
            palette = palette,
            iconSize = iconSize,
            maskBitmap = maskBitmap,
            firstTemplate = firstTemplate,
            addBorder = addBorder,
            packageName = packageName
        )
    }

    private fun renderSimpleIconMonochromeIfAvailable(
        irm: Any,
        holder: IrmReflectionHolder,
        lightCtx: Context,
        packageName: String,
        activityName: String?,
        palette: PaletteColors,
        iconSize: Int,
        spanX: Int,
        spanY: Int,
        isSingle: Boolean,
        weatherType: Int,
        useSingleSuffix: Boolean,
        maskBitmap: Bitmap?,
        firstTemplate: Any?,
        addBorder: Boolean
    ): Bitmap? {
        val layers = loadSimpleIconLayers(
            irm = irm,
            holder = holder,
            lightCtx = lightCtx,
            packageName = packageName,
            activityName = activityName,
            spanX = spanX,
            spanY = spanY,
            isSingle = isSingle,
            weatherType = weatherType,
            useSingleSuffix = useSingleSuffix
        ) ?: return null

        val isOneByOne = spanX <= 1 && spanY <= 1
        var targetW = iconSize
        var targetH = iconSize
        if (!isOneByOne && holder.aarGetIconWidthAndHeightMethod != null) {
            try {
                val wh = holder.aarGetIconWidthAndHeightMethod.invoke(irm, spanX, spanY) as? IntArray
                if (wh != null && wh.size >= 2 && wh[0] > 0 && wh[1] > 0) {
                    targetW = wh[0] * spanX
                    targetH = wh[1] * spanY
                }
            } catch (_: Throwable) {
            }
        }

        return MonochromeRenderer.renderSimpleIconMonochrome(
            irm = irm,
            lightContext = lightCtx,
            bgDrawable = layers.bg,
            mcDrawable = layers.mc,
            scDrawable = layers.sc,
            palette = palette,
            width = targetW,
            height = targetH,
            isAlienMode = layers.isAlien,
            applySquircleMaskAndBorder = isOneByOne,
            maskBitmap = maskBitmap,
            firstTemplate = firstTemplate,
            addBorder = addBorder,
            cacheKey = layers.cacheKey
        )
    }

    private fun renderSimpleIconLiquidGlassIfAvailable(
        irm: Any,
        holder: IrmReflectionHolder,
        lightCtx: Context,
        packageName: String,
        activityName: String?,
        glassColors: LiquidGlassColors,
        iconSize: Int,
        spanX: Int,
        spanY: Int,
        isSingle: Boolean,
        weatherType: Int,
        useSingleSuffix: Boolean,
        maskBitmap: Bitmap?,
        includeStaticPlate: Boolean
    ): Bitmap? {
        val layers = loadSimpleIconLayers(
            irm = irm,
            holder = holder,
            lightCtx = lightCtx,
            packageName = packageName,
            activityName = activityName,
            spanX = spanX,
            spanY = spanY,
            isSingle = isSingle,
            weatherType = weatherType,
            useSingleSuffix = useSingleSuffix
        ) ?: return null

        val isOneByOne = spanX <= 1 && spanY <= 1
        var targetW = iconSize
        var targetH = iconSize
        if (!isOneByOne && holder.aarGetIconWidthAndHeightMethod != null) {
            try {
                val wh = holder.aarGetIconWidthAndHeightMethod.invoke(irm, spanX, spanY) as? IntArray
                if (wh != null && wh.size >= 2 && wh[0] > 0 && wh[1] > 0) {
                    targetW = wh[0] * spanX
                    targetH = wh[1] * spanY
                }
            } catch (_: Throwable) {
            }
        }

        return LiquidGlassRenderer.renderSimpleIconLiquidGlass(
            lightContext = lightCtx,
            mcDrawable = layers.mc,
            scDrawable = layers.sc,
            glassColors = glassColors,
            width = targetW,
            height = targetH,
            spanX = spanX,
            spanY = spanY,
            maskBitmap = if (isOneByOne) maskBitmap else null,
            includeStaticGlassPlate = includeStaticPlate,
            cacheKey = layers.cacheKey
        )
    }

    private fun renderDynamicLiquidGlass(
        irm: Any,
        lightCtx: Context,
        packageName: String,
        glassColors: LiquidGlassColors,
        iconSize: Int,
        maskBitmap: Bitmap?,
        includeStaticPlate: Boolean
    ): Bitmap? {
        val holder = resolveIrmReflection(irm.javaClass)
        resolveDynamicReflection(irm.javaClass.classLoader)

        val createMethod = createDynamicIconMethod ?: return null
        val getMethod = dynamicGetIconMethod ?: return null
        val comp = when (packageName) {
            "com.bbk.calendar" -> calendarComp ?: ComponentName(
                "com.bbk.calendar",
                "com.bbk.calendar.MainActivity"
            )
            "com.android.BBKClock" -> clockComp ?: ComponentName(
                "com.android.BBKClock",
                "com.android.BBKClock.Timer"
            )
            else -> return null
        }

        IN_HOOK.set(true)
        val saved = LightContextHelper.pinRedrawManagerContext(irm, lightCtx)
        return try {
            ensureResThemeLoaded(holder, irm)
            val themePath = holder.mThemePtahField?.get(irm) as? String
            val userId = readIntField(holder.mUserIdField, irm, 0)
            val styleMode = readIntField(holder.mStyleModeField, irm, 5)
            val dynamicStyle = if (styleMode == 5 || styleMode == 6) styleMode else 5

            val dyIcon = createMethod.invoke(null, comp, lightCtx, themePath, userId, iconSize)
                ?: return null

            // Render high-contrast black-bg / white-fg dynamic icon so every foreground stroke
            // converts cleanly into anti-aliased transparent-interior Liquid Glass glyph alpha.
            val rawDynamicBitmap = getMethod.invoke(
                dyIcon,
                lightCtx,
                true,
                1,
                dynamicStyle,
                0xFF000000.toInt(),
                0xFFFFFFFF.toInt(),
                0xFFFFFFFF.toInt(),
                false
            ) as? Bitmap ?: return null

            LiquidGlassRenderer.convertBlackWhiteDynamicToLiquidGlass(
                rawBlackWhite = rawDynamicBitmap,
                glassColors = glassColors,
                iconSize = iconSize,
                maskBitmap = maskBitmap,
                includeStaticGlassPlate = includeStaticPlate
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: renderDynamicLiquidGlass($packageName) failed: ${t.message}")
            null
        } finally {
            LightContextHelper.restoreRedrawManagerContext(irm, saved)
            IN_HOOK.set(false)
        }
    }

    private fun resolveLiquidGlassColors(
        irm: Any,
        lightCtx: Context,
        config: ModuleConfig
    ): LiquidGlassColors {
        val holder = resolveIrmReflection(irm.javaClass)
        val fallbackBack = readIntField(holder.mBackColorField, irm, 0)
        val fallbackFore = readIntField(holder.mForeColorField, irm, 0)
        val fallbackMain = readIntField(holder.mMainColorField, irm, 0)
        return PaletteResolver.resolveLiquidGlass(
            context = lightCtx,
            config = config,
            fallbackSystemBack = fallbackBack,
            fallbackSystemFore = fallbackFore,
            fallbackSystemMain = fallbackMain
        )
    }

    private fun loadSimpleIconLayers(
        irm: Any,
        holder: IrmReflectionHolder,
        lightCtx: Context,
        packageName: String,
        activityName: String?,
        spanX: Int,
        spanY: Int,
        isSingle: Boolean,
        weatherType: Int,
        useSingleSuffix: Boolean
    ): SimpleIconLayers? {
        val normalizedAct = when {
            activityName.isNullOrBlank() || activityName.equals("null", ignoreCase = true) -> null
            activityName.startsWith(".") -> packageName + activityName
            else -> activityName
        }

        val iconStatus = try {
            Settings.System.getInt(lightCtx.contentResolver, "$packageName.icon.status", 0)
        } catch (_: Throwable) {
            0
        }

        // Path 1: Launcher AAR com.example.iconredrawmanager.IconRedrawManager
        holder.aarGetDrawableFromResApkMethod?.let { aarGetDrawable ->
            IN_HOOK.set(true)
            val saved = LightContextHelper.pinRedrawManagerContext(irm, lightCtx)
            return try {
                val lockObj = readSlock(holder, irm)
                synchronized(lockObj) {
                    val alien = isAlienMode(holder, irm)
                    val origStyle = readIntField(holder.mStyleModeField, irm, 5)
                    val targetStyle = if (alien) 6 else 5
                    val shouldSwapStyle = origStyle != 5 && origStyle != 6 && holder.mStyleModeField != null
                    if (shouldSwapStyle) {
                        holder.mStyleModeField?.setInt(irm, targetStyle)
                    }
                    try {
                        ensureResThemeLoaded(holder, irm)
                        val suffix = try {
                            (holder.aarGetIconNameMethod?.invoke(irm, useSingleSuffix, spanX, spanY) as? String)
                                ?: ""
                        } catch (_: Throwable) {
                            ""
                        }
                        val sc = aarGetDrawable.invoke(
                            irm, packageName, normalizedAct, "sc$suffix",
                            spanX, spanY, iconStatus, isSingle, weatherType
                        ) as? Drawable
                        val mc = aarGetDrawable.invoke(
                            irm, packageName, normalizedAct, "mc$suffix",
                            spanX, spanY, iconStatus, isSingle, weatherType
                        ) as? Drawable
                        val bg = aarGetDrawable.invoke(
                            irm, packageName, normalizedAct, "bg$suffix",
                            spanX, spanY, iconStatus, isSingle, weatherType
                        ) as? Drawable

                        if (mc == null && sc == null) {
                            null
                        } else {
                            SimpleIconLayers(
                                bg = bg,
                                mc = mc,
                                sc = sc,
                                isAlien = alien,
                                cacheKey = "aar|$packageName|${normalizedAct ?: ""}|$spanX|$spanY|$iconStatus|$alien|$weatherType|$suffix"
                            )
                        }
                    } finally {
                        if (shouldSwapStyle) {
                            try {
                                holder.mStyleModeField?.setInt(irm, origStyle)
                            } catch (_: Throwable) {
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: loadSimpleIconLayers(aar,$packageName) failed: ${t.message}")
                null
            } finally {
                LightContextHelper.restoreRedrawManagerContext(irm, saved)
                IN_HOOK.set(false)
            }
        }

        // Path 2: Framework com.vivo.content.IconRedrawManger
        holder.fwGetDrawableFromResApkMethod?.let { fwGetDrawable ->
            IN_HOOK.set(true)
            val saved = LightContextHelper.pinRedrawManagerContext(irm, lightCtx)
            return try {
                val lockObj = readSlock(holder, irm)
                synchronized(lockObj) {
                    ensureResThemeLoaded(holder, irm)
                    val alien = isAlienMode(holder, irm)
                    val styleMode = if (alien) 6 else 5
                    val shape = "${spanX}x${spanY}"

                    val actSet = try {
                        holder.fwActivityIconSetField?.get(null) as? Set<*>
                    } catch (_: Throwable) {
                        null
                    }
                    val isActivityMatch = normalizedAct != null &&
                        (actSet?.contains(normalizedAct) == true ||
                            normalizedAct == "com.android.dialer.TwelveKeyDialer")
                    val isZeiss = try {
                        (holder.fwIsZeissCameraMethod?.invoke(irm, packageName) as? Boolean) == true
                    } catch (_: Throwable) {
                        false
                    }
                    val pkgForRes = when {
                        isActivityMatch -> normalizedAct!!
                        isZeiss -> try {
                            (holder.fwGetZeissCameraPackageNameMethod?.invoke(irm, packageName) as? String)
                                ?: packageName
                        } catch (_: Throwable) {
                            packageName
                        }
                        else -> packageName
                    }

                    var sc = fwGetDrawable.invoke(irm, pkgForRes, normalizedAct, "sc", shape, styleMode) as? Drawable
                    var mc = fwGetDrawable.invoke(irm, pkgForRes, normalizedAct, "mc", shape, styleMode) as? Drawable
                    var bg = fwGetDrawable.invoke(irm, pkgForRes, normalizedAct, "bg", shape, styleMode) as? Drawable

                    if (mc == null && sc == null && pkgForRes != packageName) {
                        sc = fwGetDrawable.invoke(irm, packageName, normalizedAct, "sc", shape, styleMode) as? Drawable
                        mc = fwGetDrawable.invoke(irm, packageName, normalizedAct, "mc", shape, styleMode) as? Drawable
                        bg = fwGetDrawable.invoke(irm, packageName, normalizedAct, "bg", shape, styleMode) as? Drawable
                    }

                    if (mc == null && sc == null) {
                        null
                    } else {
                        SimpleIconLayers(
                            bg = bg,
                            mc = mc,
                            sc = sc,
                            isAlien = alien,
                            cacheKey = "fw|$pkgForRes|${normalizedAct ?: ""}|$shape|$iconStatus|$alien"
                        )
                    }
                }
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: loadSimpleIconLayers(fw,$packageName) failed: ${t.message}")
                null
            } finally {
                LightContextHelper.restoreRedrawManagerContext(irm, saved)
                IN_HOOK.set(false)
            }
        }

        return null
    }

    private fun probeSimpleIconThemeRes(
        irm: Any,
        lightCtx: Context,
        packageName: String,
        activityName: String?,
        features: Int
    ): Boolean {
        val holder = resolveIrmReflection(irm.javaClass)

        holder.createSimpleIconInThemeMethod?.let { method ->
            IN_HOOK.set(true)
            val saved = LightContextHelper.pinRedrawManagerContext(irm, lightCtx)
            return try {
                ensureResThemeLoaded(holder, irm)
                val styleMode = readIntField(holder.mStyleModeField, irm, 5)
                val probeStyle = if (styleMode == 5 || styleMode == 6) styleMode else 5
                val sanitizedFeatures = features and RenderDecision.FEATURE_DIM_ICON.inv()
                val probeBitmap = method.invoke(
                    irm,
                    lightCtx,
                    packageName,
                    activityName,
                    sanitizedFeatures,
                    "1x1",
                    probeStyle
                ) as? Bitmap
                probeBitmap != null
            } catch (_: Throwable) {
                false
            } finally {
                LightContextHelper.restoreRedrawManagerContext(irm, saved)
                IN_HOOK.set(false)
            }
        }

        holder.createSimpleStyleIconInThemeMethod?.let { aarMethod ->
            IN_HOOK.set(true)
            val saved = LightContextHelper.pinRedrawManagerContext(irm, lightCtx)
            return try {
                val lockObj = readSlock(holder, irm)
                synchronized(lockObj) {
                    val origStyle = readIntField(holder.mStyleModeField, irm, 5)
                    val shouldSwapStyle = origStyle != 5 && origStyle != 6 && holder.mStyleModeField != null
                    if (shouldSwapStyle) {
                        val targetStyle = if (isAlienMode(holder, irm)) 6 else 5
                        holder.mStyleModeField?.setInt(irm, targetStyle)
                    }
                    try {
                        ensureResThemeLoaded(holder, irm)
                        val probeBitmap = aarMethod.invoke(
                            irm,
                            lightCtx,
                            packageName,
                            activityName,
                            1,
                            1,
                            false,
                            -1,
                            false,
                            false
                        ) as? Bitmap
                        probeBitmap != null
                    } finally {
                        if (shouldSwapStyle) {
                            try {
                                holder.mStyleModeField?.setInt(irm, origStyle)
                            } catch (_: Throwable) {
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
                false
            } finally {
                LightContextHelper.restoreRedrawManagerContext(irm, saved)
                IN_HOOK.set(false)
            }
        }

        return false
    }

    private fun renderDynamicMonochrome(
        irm: Any,
        lightCtx: Context,
        packageName: String,
        palette: PaletteColors,
        iconSize: Int,
        maskBitmap: Bitmap?,
        firstTemplate: Any?,
        addBorder: Boolean
    ): Bitmap? {
        val holder = resolveIrmReflection(irm.javaClass)
        resolveDynamicReflection(irm.javaClass.classLoader)

        val createMethod = createDynamicIconMethod ?: return null
        val getMethod = dynamicGetIconMethod ?: return null
        val comp = when (packageName) {
            "com.bbk.calendar" -> calendarComp ?: ComponentName(
                "com.bbk.calendar",
                "com.bbk.calendar.MainActivity"
            )
            "com.android.BBKClock" -> clockComp ?: ComponentName(
                "com.android.BBKClock",
                "com.android.BBKClock.Timer"
            )
            else -> return null
        }

        IN_HOOK.set(true)
        val saved = LightContextHelper.pinRedrawManagerContext(irm, lightCtx)
        return try {
            ensureResThemeLoaded(holder, irm)
            val themePath = holder.mThemePtahField?.get(irm) as? String
            val userId = readIntField(holder.mUserIdField, irm, 0)
            val styleMode = readIntField(holder.mStyleModeField, irm, 5)
            val dynamicStyle = if (styleMode == 5 || styleMode == 6) styleMode else 5

            val dyIcon = createMethod.invoke(null, comp, lightCtx, themePath, userId, iconSize)
                ?: return null

            val rawDynamicBitmap = getMethod.invoke(
                dyIcon,
                lightCtx,
                true,
                1,
                dynamicStyle,
                palette.backColor,
                palette.foreColor,
                palette.foreColor,
                false
            ) as? Bitmap ?: return null

            MonochromeRenderer.applyMaskAndBorder(
                irm = irm,
                bitmap = rawDynamicBitmap,
                iconSize = iconSize,
                maskBitmap = maskBitmap,
                firstTemplate = firstTemplate,
                addBorder = addBorder
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: renderDynamicMonochrome($packageName) failed: ${t.message}")
            null
        } finally {
            LightContextHelper.restoreRedrawManagerContext(irm, saved)
            IN_HOOK.set(false)
        }
    }

    private fun ensureResThemeLoaded(holder: IrmReflectionHolder, irm: Any) {
        try {
            if (holder.updateSimpleApkResourcesMethod != null) {
                val resTheme = holder.resThemeField?.get(irm)
                if (resTheme == null) {
                    holder.updateSimpleApkResourcesMethod.invoke(irm)
                }
            } else if (holder.initSimpleStyleIconMethod != null) {
                val resTheme = holder.getResThemeMethod?.invoke(irm)
                if (resTheme == null) {
                    holder.initSimpleStyleIconMethod.invoke(irm)
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun resolvePalette(irm: Any, lightCtx: Context, config: ModuleConfig): PaletteColors {
        val holder = resolveIrmReflection(irm.javaClass)
        val fallbackBack = readIntField(holder.mBackColorField, irm, 0)
        val fallbackFore = readIntField(holder.mForeColorField, irm, 0)
        val fallbackMain = readIntField(holder.mMainColorField, irm, 0)
        return PaletteResolver.resolve(
            context = lightCtx,
            config = config,
            fallbackSystemBack = fallbackBack,
            fallbackSystemFore = fallbackFore,
            fallbackSystemMain = fallbackMain
        )
    }

    private fun isSystemPackage(context: Context, packageName: String): Boolean {
        systemAppCache[packageName]?.let { return it }
        val hasSystemFlag = try {
            val pm = context.packageManager
            val appInfo = pm.getApplicationInfo(packageName, 0)
            (appInfo.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
        } catch (_: Throwable) {
            false
        }
        val isSys = RenderDecision.isSystemAppForHybrid(packageName, hasSystemFlag)
        if (systemAppCache.size >= MAX_SYSTEM_CACHE_SIZE) {
            systemAppCache.clear()
        }
        systemAppCache[packageName] = isSys
        return isSys
    }

    private fun getIconRedrawMangerInstance(context: Context, cl: ClassLoader): Any? {
        return try {
            val irmClass = XposedHelpers.findClassIfExists("com.vivo.content.IconRedrawManger", cl)
                ?: return null
            val holder = resolveIrmReflection(irmClass)
            holder.getInstanceMethod?.invoke(null, context)
        } catch (_: Throwable) {
            null
        }
    }

    private fun readIntField(field: Field?, instance: Any, defaultValue: Int): Int {
        if (field == null) return defaultValue
        return try {
            field.getInt(instance)
        } catch (_: Throwable) {
            defaultValue
        }
    }

    private fun readTemplates(holder: IrmReflectionHolder, irm: Any): Array<*>? {
        return try {
            holder.mIconTemplatesField?.get(irm) as? Array<*>
        } catch (_: Throwable) {
            null
        }
    }

    private fun readSlock(holder: IrmReflectionHolder, irm: Any): Any {
        return try {
            holder.slockField?.get(null)
        } catch (_: Throwable) {
            null
        } ?: irm
    }

    private fun isAlienMode(holder: IrmReflectionHolder, irm: Any): Boolean {
        val method = holder.isAlienModeMethod ?: return false
        return try {
            (method.invoke(irm) as? Boolean) == true
        } catch (_: Throwable) {
            false
        }
    }

    private fun resolveIrmReflection(irmClass: Class<*>): IrmReflectionHolder {
        irmReflectionCache[irmClass]?.let { return it }
        val resolved = IrmReflectionHolder(
            resThemeField = getFieldOrNull(irmClass, "resTheme"),
            mStyleModeField = getFieldOrNull(irmClass, "mStyleMode"),
            mIconSizeField = getFieldOrNull(irmClass, "mIconSize"),
            mThemePtahField = getFieldOrNull(irmClass, "mThemePtah"),
            mUserIdField = getFieldOrNull(irmClass, "mUserId"),
            mBackColorField = getFieldOrNull(irmClass, "mBackColor"),
            mForeColorField = getFieldOrNull(irmClass, "mForeColor"),
            mMainColorField = getFieldOrNull(irmClass, "mMainColor"),
            mIconTemplatesField = getFieldOrNull(irmClass, "mIconTemplates"),
            slockField = getFieldOrNull(irmClass, "SLOCK"),
            updateSimpleApkResourcesMethod = try {
                irmClass.getDeclaredMethod("updateSimpleApkResources").apply { isAccessible = true }
            } catch (_: Throwable) {
                null
            },
            createSimpleIconInThemeMethod = try {
                irmClass.getDeclaredMethod(
                    "createSimpleIconInTheme",
                    Context::class.java,
                    String::class.java,
                    String::class.java,
                    Int::class.javaPrimitiveType!!,
                    String::class.java,
                    Int::class.javaPrimitiveType!!
                ).apply { isAccessible = true }
            } catch (_: Throwable) {
                null
            },
            getResThemeMethod = try {
                irmClass.getDeclaredMethod("getResTheme").apply { isAccessible = true }
            } catch (_: Throwable) {
                null
            },
            initSimpleStyleIconMethod = try {
                irmClass.getDeclaredMethod("initSimpleStyleIcon").apply { isAccessible = true }
            } catch (_: Throwable) {
                null
            },
            createSimpleStyleIconInThemeMethod = try {
                irmClass.getDeclaredMethod(
                    "createSimpleStyleIconInTheme",
                    Context::class.java,
                    String::class.java,
                    String::class.java,
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                    Boolean::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                    Boolean::class.javaPrimitiveType!!,
                    Boolean::class.javaPrimitiveType!!
                ).apply { isAccessible = true }
            } catch (_: Throwable) {
                null
            },
            aarGetDrawableFromResApkMethod = try {
                irmClass.getDeclaredMethod(
                    "getDrawableFromResApk",
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                    Boolean::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!
                ).apply { isAccessible = true }
            } catch (_: Throwable) {
                null
            },
            aarGetIconWidthAndHeightMethod = try {
                irmClass.getDeclaredMethod(
                    "getIconWidthAndHeight",
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!
                ).apply { isAccessible = true }
            } catch (_: Throwable) {
                null
            },
            aarGetIconNameMethod = try {
                irmClass.getDeclaredMethod(
                    "getIconName",
                    Boolean::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!
                ).apply { isAccessible = true }
            } catch (_: Throwable) {
                null
            },
            fwGetDrawableFromResApkMethod = try {
                irmClass.getDeclaredMethod(
                    "getDrawableFromResApk",
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    Int::class.javaPrimitiveType!!
                ).apply { isAccessible = true }
            } catch (_: Throwable) {
                null
            },
            fwActivityIconSetField = getFieldOrNull(irmClass, "mActivityIconSet"),
            fwIsZeissCameraMethod = try {
                irmClass.getDeclaredMethod("isZeissCamera", String::class.java)
                    .apply { isAccessible = true }
            } catch (_: Throwable) {
                null
            },
            fwGetZeissCameraPackageNameMethod = try {
                irmClass.getDeclaredMethod("getZeissCameraPackageName", String::class.java)
                    .apply { isAccessible = true }
            } catch (_: Throwable) {
                null
            },
            isAlienModeMethod = try {
                irmClass.getDeclaredMethod("isAlienMode").apply { isAccessible = true }
            } catch (_: Throwable) {
                null
            },
            getInstanceMethod = try {
                irmClass.getDeclaredMethod("getInstance", Context::class.java).apply {
                    isAccessible = true
                }
            } catch (_: Throwable) {
                null
            }
        )
        irmReflectionCache.putIfAbsent(irmClass, resolved)
        return irmReflectionCache[irmClass] ?: resolved
    }

    private fun resolveDynamicReflection(cl: ClassLoader?) {
        if (dynamicReflectionResolved) return
        synchronized(reflectionLock) {
            if (dynamicReflectionResolved) return
            try {
                val dynamicClass = Class.forName(
                    "com.vivo.content.DynamicIcon",
                    false,
                    cl ?: IconBitmapHooks::class.java.classLoader
                )
                createDynamicIconMethod = dynamicClass.getDeclaredMethod(
                    "createDynamicIcon",
                    ComponentName::class.java,
                    Context::class.java,
                    String::class.java,
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!
                ).apply { isAccessible = true }

                dynamicGetIconMethod = dynamicClass.getDeclaredMethod(
                    "getIcon",
                    Context::class.java,
                    Boolean::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                    Boolean::class.javaPrimitiveType!!
                ).apply { isAccessible = true }

                calendarComp = try {
                    dynamicClass.getDeclaredField("CALENDAR_COMP").apply { isAccessible = true }
                        .get(null) as? ComponentName
                } catch (_: Throwable) {
                    null
                }

                clockComp = try {
                    dynamicClass.getDeclaredField("CLOCK_COMP").apply { isAccessible = true }
                        .get(null) as? ComponentName
                } catch (_: Throwable) {
                    null
                }
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: failed to resolve DynamicIcon reflection: ${t.message}")
            } finally {
                dynamicReflectionResolved = true
            }
        }
    }

    private fun getFieldOrNull(clazz: Class<*>, name: String): Field? {
        return try {
            clazz.getDeclaredField(name).apply { isAccessible = true }
        } catch (_: Throwable) {
            null
        }
    }
}
