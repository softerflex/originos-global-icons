package io.github.originos.globalicons.xposed

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.View
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage
import io.github.originos.globalicons.xposed.DexBytecodeScanner.DexScanQuery
import io.github.originos.globalicons.xposed.DexBytecodeScanner.DexScanResult
import io.github.originos.globalicons.xposed.DexBytecodeScanner.FieldTraceRule
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Properties

/**
 * Resolves all R8-obfuscated `BBKLauncher2` classes, methods, and fields using invariant
 * DEX string anchors and structural signatures, caching results per Launcher APK timestamp
 * for sub-millisecond cold starts on any OriginOS 7 device or firmware version.
 */
object LauncherSymbolResolver {

    private const val TAG = "OGIcons"
    private const val CACHE_FILE_NAME = "og_icons_symbols_v2.props"
    private const val CACHE_SCHEMA = "v4"
    private const val AAR_IRM_CLASS = "com.example.iconredrawmanager.IconRedrawManager"
    private const val AAR_IRM_DESCRIPTOR = "Lcom/example/iconredrawmanager/IconRedrawManager;"

    // Keys stored in og_icons_symbols_v2.props
    private const val K_STAMP = "apk_stamp"
    private const val K_ICON_CACHE_CLS = "icon_cache.cls"
    private const val K_ICON_CACHE_CLEAR_MEM = "icon_cache.clear_mem"
    private const val K_ICON_CACHE_CLEAR_DB = "icon_cache.clear_db"
    private const val K_ICON_CACHE_GET_BLOB = "icon_cache.get_blob"

    private const val K_TF_CLS = "tf.cls"
    private const val K_TF_METHOD = "tf.method"

    private const val K_MORPH_CLS = "morph.cls"
    private const val K_MORPH_METHOD = "morph.method"
    private const val K_MORPH_PARAM_COUNT = "morph.param_count"

    private const val K_DEFORM_CLS = "deform.cls"

    private const val K_CLOCK_CLS = "clock.cls"
    private const val K_CLOCK_CREATE = "clock.create"
    private const val K_CLOCK_RELEASE = "clock.release"
    private const val K_CLOCK_STRUCT_CLS = "clock.struct_cls"
    private const val K_CLOCK_DIAL_F = "clock.f_dial"
    private const val K_CLOCK_HOUR_F = "clock.f_hour"
    private const val K_CLOCK_MINUTE_F = "clock.f_minute"
    private const val K_CLOCK_SECOND_F = "clock.f_second"
    private const val K_CLOCK_HOUR_DRAW_F = "clock.f_hour_draw"
    private const val K_CLOCK_MINUTE_DRAW_F = "clock.f_minute_draw"
    private const val K_CLOCK_SECOND_DRAW_F = "clock.f_second_draw"

    private const val K_AAR_HOLDERS = "aar.holders"

    private const val K_MOOD_CLS = "mood.cls"
    private const val K_MOOD_RELOAD = "mood.reload"
    private const val K_LOAD_MGR_RELOAD = "load_mgr.reload"

    private const val K_ITEM_ICON_ALPHA_M = "item_icon.alpha_m"
    private const val K_MORPH_ITEM_DRAW_M = "morph_item.draw_m"

    private const val K_CELL_SPAN_X_F = "cell_span.x_f"
    private const val K_CELL_SPAN_Y_F = "cell_span.y_f"

    private const val K_ICON_CTRL_CLS = "icon_ctrl.cls"
    private const val K_ICON_CTRL_PADDING_M = "icon_ctrl.padding_m"

    private const val K_FOLDER_BG_CLS = "folder_bg.cls"
    private const val K_FOLDER_BG_ANIM_METHODS = "folder_bg.anim_methods"

    private const val K_FOLDER_ANIM_CLS = "folder_anim.cls"
    private const val K_FOLDER_ANIM_END_M = "folder_anim.end_m"
    private const val K_FOLDER_ANIM_REVERSE_M = "folder_anim.reverse_m"
    private const val K_FOLDER_ANIM_RUNNABLE_CLS = "folder_anim.runnable_cls"
    private const val K_FOLDER_ANIM_LISTENERS = "folder_anim.listeners"

    private const val K_D0_CLS = "d0.cls"
    private const val K_D0_SCALE_F = "d0.scale_f"

    private const val K_C0_ANIM_CLS = "c0_anim.cls"
    private const val K_C0_ANIM_SCALE_F = "c0_anim.scale_f"

    private const val K_BASE_INFO_CLS = "base_info.cls"
    private const val K_BASE_INFO_SNAP_M = "base_info.snap_m"

    private const val K_FOLDER_INFO_CLS = "folder_info.cls"
    private const val K_FOLDER_INFO_SNAP_M = "folder_info.snap_m"

    private const val K_ICON_UTILS_CLS = "icon_utils.cls"
    private const val K_ICON_UTILS_BITMAP_M = "icon_utils.bitmap_m"

    private const val K_APP_TRANS_IFACE_CLS = "app_trans.iface_cls"
    private const val K_APP_TRANS_GETTER_CLS = "app_trans.getter_cls"
    private const val K_APP_TRANS_GETTER_M = "app_trans.getter_m"

    private const val K_BLUR_MODEL_CLS = "blur_model.cls"
    private const val K_BLUR_MODEL_GET_PS = "blur_model.get_ps"
    private const val K_BLUR_MODEL_SET_PS = "blur_model.set_ps"
    private const val K_BLUR_MODEL_PS_FIELD = "blur_model.ps_field"
    private const val K_BLUR_CTRL_CLS = "blur_ctrl.cls"

    private val ANCHOR_LAUNCHER_ICON_CACHE = "Launcher.IconCache"
    private val ANCHOR_CLEAR_MEM = "clearIconCacheBitmap"
    private val ANCHOR_SQL_WHERE = " = NULL WHERE "
    private val ANCHOR_SQL_DONE = "clearAllDbIcons done, total="
    private val ANCHOR_SQL_SET = " SET "
    private val ANCHOR_ITEM_TYPE = "itemType"

    private val ANCHOR_TF_AAR = "SvgThemeIconManager_aar"
    private val ANCHOR_TF_BACK = "getIconBackColor"

    private val ANCHOR_MORPH_COLOR = "#2A2A2B_#252526_0"
    private val ANCHOR_MORPH_WIDTH = ",  src.getWidth() ="

    private val ANCHOR_DEFORM_1 = ", FILL_CELL_NOT_FILL: "
    private val ANCHOR_DEFORM_2 = ", aplusThirdGlobalTheme:"

    private val ANCHOR_CLOCK_CLASS = "Launcher.DynamicClockIcon"
    private val ANCHOR_CLOCK_ENABLED = "createExploreDynamic isDynamicClockEnabled "
    private val ANCHOR_CLOCK_STRUCT = ", exploreClockStruct"
    private val ANCHOR_CLOCK_HOUR = ";hourBitmap "
    private val ANCHOR_CLOCK_RELEASE = "release"

    private val ANCHOR_MOOD_CLS = "LauncherMoodCubeManager"
    private val ANCHOR_MOOD_RELOAD = "changeIconStyleWithThemeApp forceReloadLauncher from "
    private val ANCHOR_LOAD_MGR_DRAWER = "rebindDrawerData: "

    private val ANCHOR_ITEM_ICON_ALPHA = " setItemIconDrawableAlpha alpha:"
    private val ANCHOR_MORPH_ITEM_PREFIX = "D_"

    private val ANCHOR_ICON_CTRL = "IconControllerUtils"
    private val ANCHOR_FOLDER_UTILS = "Launcher.FolderIconUtilities"
    private val ANCHOR_FOLDER_BG = "getOriginSmallPreviewFolderBg isShowTitle ="

    private val ANCHOR_FOLDER_ANIM = "OriginFolderAnimManager"
    private val ANCHOR_FOLDER_ANIM_END = "viewScaleTransAlphaAnimEnd isOpen ="
    private val ANCHOR_FOLDER_ANIM_REV = ", isOpenFolderAnimRunning: "
    private val ANCHOR_FOLDER_ANIM_START = "originFolderAnim  start mLayerAnimEndCount ="

    private val ANCHOR_D0_CLS = "{folderCellCountX: "
    private val ANCHOR_D0_SCALE = ", pagedViewToPreviewScale: "

    private val ANCHOR_C0_ANIM_SCALE = "}, viewScaleX{"

    private val ANCHOR_BASE_INFO_PAD = ", iconLeftOffsetPadding "
    private val ANCHOR_BASE_INFO_HOTSEAT = ", isHotseat ="

    private val ANCHOR_FOLDER_INFO_HELPER = "OriginFolderIconInfoHelper"
    private val ANCHOR_FOLDER_INFO_ERR = "originalIcon ! instanceof OriginFolderIcon"

    private val ANCHOR_ICON_UTILS = "Launcher.IconUtilities"
    private val ANCHOR_ICON_UTILS_BMP = "getViewBitmap width "

    private val ANCHOR_BLUR_MODEL = "BlurModel"
    private val ANCHOR_POWER_SAVE_TYPE = "power_save_type"
    private val ANCHOR_BLUR_CTRL = "Launcher.BlurController"

    data class LauncherSymbols(
        val cacheHit: Boolean = false,
        val scanMs: Long = 0L,
        val iconCacheClass: Class<*>? = null,
        val iconCacheGetInstanceMethod: Method? = null,
        val iconCacheStaticField: Field? = null,
        val iconCacheContextField: Field? = null,
        val iconCacheClearMemoryMethod: Method? = null,
        val iconCacheClearDbMethod: Method? = null,
        val iconCacheGetBlobMethod: Method? = null,
        val tfColorsClass: Class<*>? = null,
        val tfColorsMethod: Method? = null,
        val morphUtilsClass: Class<*>? = null,
        val morphScaleBitmapMethod: Method? = null,
        val deformMgrClass: Class<*>? = null,
        val deformMgrGetInstanceMethod: Method? = null,
        val deformMgrCornerRadiusMethod: Method? = null,
        val deformMgrDrawableMethods: List<Method> = emptyList(),
        val dynamicClockClass: Class<*>? = null,
        val dynamicClockGetInstanceMethod: Method? = null,
        val dynamicClockCreateMethod: Method? = null,
        val dynamicClockReleaseMethod: Method? = null,
        val dynamicClockStructMapField: Field? = null,
        val clockStructDialField: Field? = null,
        val clockStructHourField: Field? = null,
        val clockStructMinuteField: Field? = null,
        val clockStructSecondField: Field? = null,
        val clockStructHourDrawableField: Field? = null,
        val clockStructMinuteDrawableField: Field? = null,
        val clockStructSecondDrawableField: Field? = null,
        val aarHolderFields: List<Field> = emptyList(),
        val moodCubeClass: Class<*>? = null,
        val moodCubeGetInstanceMethod: Method? = null,
        val moodCubeReloadMethod: Method? = null,
        val launcherLoadMgrClass: Class<*>? = null,
        val launcherLoadMgrGetInstanceMethod: Method? = null,
        val launcherLoadMgrReloadMethod: Method? = null,
        val itemIconDrawableAlphaMethod: Method? = null,
        val morphIconDrawableMethod: Method? = null,
        val cellSpanXField: Field? = null,
        val cellSpanYField: Field? = null,
        val iconCtrlUtilsClass: Class<*>? = null,
        val iconCtrlPaddingMethod: Method? = null,
        val folderPreviewBgClass: Class<*>? = null,
        val folderStaticPreviewBgMethod: Method? = null,
        val folderAnimPreviewBgMethods: List<Method> = emptyList(),
        val folderAnimMgrClass: Class<*>? = null,
        val folderAnimEndMethod: Method? = null,
        val folderAnimReverseMethod: Method? = null,
        val folderAnimPreFrameMethod: Method? = null,
        val folderAnimStartRunnableClass: Class<*>? = null,
        val folderAnimSpringListenerMethods: List<Method> = emptyList(),
        val folderAnimBaseClass: Class<*>? = null,
        val folderAnimHwLayerMethod: Method? = null,
        val d0Class: Class<*>? = null,
        val d0BaseScaleField: Field? = null,
        val c0AnimDataClass: Class<*>? = null,
        val c0AnimDataClosedScaleField: Field? = null,
        val baseIconInfoHelperClass: Class<*>? = null,
        val baseIconSnapshotMethod: Method? = null,
        val originFolderInfoHelperClass: Class<*>? = null,
        val originFolderSnapshotMethod: Method? = null,
        val iconUtilitiesClass: Class<*>? = null,
        val getViewBitmapMethod: Method? = null,
        val appTransInterfaceClass: Class<*>? = null,
        val appTransGetterMethod: Method? = null,
        val blurModelClass: Class<*>? = null,
        val blurModelGetPowerSaveMethod: Method? = null,
        val blurModelSetPowerSaveMethod: Method? = null,
        val blurModelPowerSaveField: Field? = null,
        val blurControllerClass: Class<*>? = null,
        val blurControllerGetInstanceMethod: Method? = null,
        val blurControllerGetModelMethod: Method? = null
    ) {
        fun resolvedCoreCount(): Int {
            val checks = listOf(
                iconCacheClass, iconCacheClearMemoryMethod, iconCacheGetBlobMethod,
                tfColorsMethod, morphScaleBitmapMethod, deformMgrClass,
                dynamicClockCreateMethod, moodCubeReloadMethod
            )
            return checks.count { it != null }
        }

        fun resolvedAllCount(): Int {
            val checks = listOf(
                iconCacheClass, iconCacheClearMemoryMethod, iconCacheClearDbMethod, iconCacheGetBlobMethod,
                tfColorsMethod, morphScaleBitmapMethod, deformMgrGetInstanceMethod, deformMgrCornerRadiusMethod,
                dynamicClockCreateMethod, dynamicClockReleaseMethod, clockStructDialField, clockStructHourDrawableField,
                moodCubeReloadMethod, launcherLoadMgrReloadMethod, itemIconDrawableAlphaMethod, morphIconDrawableMethod,
                cellSpanXField, iconCtrlPaddingMethod, folderStaticPreviewBgMethod, folderAnimMgrClass,
                folderAnimStartRunnableClass, folderAnimHwLayerMethod, d0BaseScaleField, c0AnimDataClosedScaleField,
                baseIconSnapshotMethod, originFolderSnapshotMethod, getViewBitmapMethod, appTransGetterMethod,
                blurModelGetPowerSaveMethod, blurModelSetPowerSaveMethod, blurModelPowerSaveField,
                blurControllerGetModelMethod
            )
            return checks.count { it != null } +
                (if (aarHolderFields.isNotEmpty()) 1 else 0) +
                (if (folderAnimSpringListenerMethods.isNotEmpty()) 1 else 0) +
                (if (folderAnimPreviewBgMethods.isNotEmpty()) 1 else 0)
        }

        fun totalTargetCount(): Int = 35

        fun summaryString(): String {
            return "resolved=${resolvedAllCount()}/${totalTargetCount()} " +
                "core=${resolvedCoreCount()}/8 cacheHit=$cacheHit scanMs=$scanMs"
        }
    }

    private val lock = Any()
    @Volatile
    private var cachedSymbols: LauncherSymbols? = null

    fun resolve(lpparam: XC_LoadPackage.LoadPackageParam): LauncherSymbols {
        cachedSymbols?.let { return it }
        synchronized(lock) {
            cachedSymbols?.let { return it }

            val t0 = SystemClock.uptimeMillis()
            val appInfo = lpparam.appInfo
            val apkPaths = buildList {
                appInfo?.sourceDir?.let { add(it) }
                appInfo?.splitSourceDirs?.forEach { add(it) }
            }
            val stamp = buildApkStamp(apkPaths)
            val cacheFile = resolveCacheFile(appInfo)

            var cacheHit = false
            var symbolMap: Map<String, String>? = null
            if (cacheFile != null && stamp.isNotEmpty()) {
                symbolMap = tryLoadCache(cacheFile, stamp)
                if (symbolMap != null) {
                    cacheHit = true
                }
            }

            if (symbolMap == null) {
                val scanResult = try {
                    DexBytecodeScanner.scanApkFiles(apkPaths, buildScanQuery())
                } catch (t: Throwable) {
                    XposedBridge.log("$TAG: LauncherSymbolResolver DEX scan failed: ${t.message}")
                    null
                }
                symbolMap = if (scanResult != null) buildSymbolMap(scanResult) else emptyMap()
                if (cacheFile != null && stamp.isNotEmpty() && symbolMap.isNotEmpty()) {
                    trySaveCache(cacheFile, stamp, symbolMap)
                }
            }

            val dt = (SystemClock.uptimeMillis() - t0).coerceAtLeast(0L)
            val bound = bindSymbols(lpparam.classLoader, symbolMap, cacheHit, dt)
            cachedSymbols = bound
            return bound
        }
    }

    internal fun buildScanQuery(): DexScanQuery {
        return DexScanQuery(
            anchorStrings = setOf(
                ANCHOR_LAUNCHER_ICON_CACHE, ANCHOR_CLEAR_MEM, ANCHOR_SQL_WHERE,
                ANCHOR_SQL_DONE, ANCHOR_SQL_SET, ANCHOR_ITEM_TYPE,
                ANCHOR_TF_AAR, ANCHOR_TF_BACK,
                ANCHOR_MORPH_COLOR, ANCHOR_MORPH_WIDTH,
                ANCHOR_DEFORM_1, ANCHOR_DEFORM_2,
                ANCHOR_CLOCK_CLASS, ANCHOR_CLOCK_ENABLED, ANCHOR_CLOCK_STRUCT,
                ANCHOR_CLOCK_HOUR, ANCHOR_CLOCK_RELEASE,
                ANCHOR_MOOD_CLS, ANCHOR_MOOD_RELOAD, ANCHOR_LOAD_MGR_DRAWER,
                ANCHOR_ITEM_ICON_ALPHA, ANCHOR_MORPH_ITEM_PREFIX,
                ANCHOR_ICON_CTRL, ANCHOR_FOLDER_UTILS, ANCHOR_FOLDER_BG,
                ANCHOR_FOLDER_ANIM, ANCHOR_FOLDER_ANIM_END, ANCHOR_FOLDER_ANIM_REV,
                ANCHOR_FOLDER_ANIM_START,
                ANCHOR_D0_CLS, ANCHOR_D0_SCALE, ANCHOR_C0_ANIM_SCALE,
                ANCHOR_BASE_INFO_PAD, ANCHOR_BASE_INFO_HOTSEAT,
                ANCHOR_FOLDER_INFO_HELPER, ANCHOR_FOLDER_INFO_ERR,
                ANCHOR_ICON_UTILS, ANCHOR_ICON_UTILS_BMP,
                ANCHOR_BLUR_MODEL, ANCHOR_POWER_SAVE_TYPE, ANCHOR_BLUR_CTRL
            ),
            fieldTraceRules = listOf(
                FieldTraceRule(
                    ruleId = "d0_scale",
                    triggerString = ANCHOR_D0_SCALE
                ),
                FieldTraceRule(
                    ruleId = "c0_anim_scale",
                    triggerString = ANCHOR_C0_ANIM_SCALE
                ),
                FieldTraceRule(
                    ruleId = "cell_span",
                    triggerString = " : ",
                    requiredClassDescriptor = "Lcom/bbk/launcher2/launcherCommon/util/q;"
                )
            ),
            staticFieldTypeDescriptors = setOf(AAR_IRM_DESCRIPTOR),
            methodNameExactLookup = setOf("isAppOpenOrCloseAnimationRunning"),
            trackInnerClassesOfAnchorClasses = setOf(ANCHOR_FOLDER_ANIM),
            traceFieldWritesOfAnchorClasses = setOf(ANCHOR_BLUR_MODEL, ANCHOR_POWER_SAVE_TYPE)
        )
    }

    internal fun buildSymbolMap(scan: DexScanResult): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val hits = scan.methodHits

        // 1. IconCache (u3.f)
        val clearMemHit = hits.firstOrNull {
            it.matchedAnchors.contains(ANCHOR_LAUNCHER_ICON_CACHE) &&
                it.matchedAnchors.contains(ANCHOR_CLEAR_MEM) &&
                it.paramDescriptors == listOf("Z") &&
                it.returnDescriptor == "V"
        } ?: hits.firstOrNull {
            it.matchedAnchors.contains(ANCHOR_CLEAR_MEM) && it.paramDescriptors == listOf("Z")
        }
        val iconCacheCls = clearMemHit?.className
        if (iconCacheCls != null) {
            out[K_ICON_CACHE_CLS] = iconCacheCls
            out[K_ICON_CACHE_CLEAR_MEM] = clearMemHit.methodName

            val clearDbHit = hits.firstOrNull {
                it.className == iconCacheCls &&
                    it.paramDescriptors.isEmpty() &&
                    it.returnDescriptor == "V" &&
                    it.matchedAnchors.contains(ANCHOR_SQL_WHERE) &&
                    it.matchedAnchors.contains(ANCHOR_SQL_DONE)
            } ?: hits.firstOrNull {
                it.className == iconCacheCls &&
                    it.paramDescriptors.isEmpty() &&
                    it.returnDescriptor == "V" &&
                    it.matchedAnchors.contains(ANCHOR_SQL_WHERE) &&
                    it.matchedAnchors.contains(ANCHOR_SQL_SET)
            }
            if (clearDbHit != null) {
                out[K_ICON_CACHE_CLEAR_DB] = clearDbHit.methodName
            }

            val getBlobHit = hits.firstOrNull {
                it.className == iconCacheCls &&
                    it.returnDescriptor == "[B" &&
                    it.paramDescriptors.size == 2 &&
                    it.matchedAnchors.contains(ANCHOR_ITEM_TYPE)
            }
            if (getBlobHit != null) {
                out[K_ICON_CACHE_GET_BLOB] = getBlobHit.methodName
            }
        }

        // 2. TfColors (tf.a.g)
        val tfHit = hits.firstOrNull {
            it.isStatic &&
                it.paramDescriptors.isEmpty() &&
                it.returnDescriptor == "[I" &&
                it.matchedAnchors.contains(ANCHOR_TF_AAR) &&
                it.matchedAnchors.contains(ANCHOR_TF_BACK)
        } ?: hits.firstOrNull {
            it.isStatic &&
                it.paramDescriptors.isEmpty() &&
                it.returnDescriptor == "[I" &&
                it.matchedAnchors.contains(ANCHOR_TF_AAR)
        }
        if (tfHit != null) {
            out[K_TF_CLS] = tfHit.className
            out[K_TF_METHOD] = tfHit.methodName
        }

        // 3. MorphIconUtils (a4.g.q)
        val morphHit = hits.firstOrNull {
            it.isStatic &&
                it.returnDescriptor == "Landroid/graphics/Bitmap;" &&
                it.paramDescriptors.firstOrNull() == "Landroid/graphics/Bitmap;" &&
                it.matchedAnchors.contains(ANCHOR_MORPH_COLOR)
        } ?: hits.firstOrNull {
            it.isStatic &&
                it.returnDescriptor == "Landroid/graphics/Bitmap;" &&
                it.paramDescriptors.size >= 10 &&
                it.paramDescriptors.firstOrNull() == "Landroid/graphics/Bitmap;" &&
                it.matchedAnchors.contains(ANCHOR_MORPH_WIDTH)
        }
        if (morphHit != null) {
            out[K_MORPH_CLS] = morphHit.className
            out[K_MORPH_METHOD] = morphHit.methodName
            out[K_MORPH_PARAM_COUNT] = morphHit.paramDescriptors.size.toString()
        }

        // 4. DeformIconSizeStyleManager (x3.b)
        val deformHit = hits.firstOrNull {
            it.matchedAnchors.contains(ANCHOR_DEFORM_1) ||
                it.matchedAnchors.contains(ANCHOR_DEFORM_2)
        }
        if (deformHit != null) {
            out[K_DEFORM_CLS] = deformHit.className
        }

        // 5. DynamicClockIcon (q3.a)
        val clockCreateHit = hits.firstOrNull {
            it.matchedAnchors.contains(ANCHOR_CLOCK_STRUCT) &&
                it.matchedAnchors.contains(ANCHOR_CLOCK_HOUR) &&
                it.returnDescriptor == "Landroid/graphics/Bitmap;" &&
                it.paramDescriptors == listOf("Landroid/content/Context;", "I", "I")
        } ?: hits.firstOrNull {
            it.matchedAnchors.contains(ANCHOR_CLOCK_CLASS) &&
                it.matchedAnchors.contains(ANCHOR_CLOCK_ENABLED) &&
                it.returnDescriptor == "Landroid/graphics/Bitmap;" &&
                it.paramDescriptors == listOf("Landroid/content/Context;", "I", "I")
        }
        if (clockCreateHit != null) {
            out[K_CLOCK_CLS] = clockCreateHit.className
            out[K_CLOCK_CREATE] = clockCreateHit.methodName
            val releaseHit = hits.firstOrNull {
                it.className == clockCreateHit.className &&
                    !it.isStatic &&
                    it.paramDescriptors.isEmpty() &&
                    it.returnDescriptor == "V" &&
                    it.matchedAnchors.contains(ANCHOR_CLOCK_RELEASE)
            }
            if (releaseHit != null) {
                out[K_CLOCK_RELEASE] = releaseHit.methodName
            }
        }
        scan.clockStructFields?.let { cs ->
            out[K_CLOCK_STRUCT_CLS] = cs.structClassName
            cs.dialField?.let { out[K_CLOCK_DIAL_F] = it }
            cs.hourField?.let { out[K_CLOCK_HOUR_F] = it }
            cs.minuteField?.let { out[K_CLOCK_MINUTE_F] = it }
            cs.secondField?.let { out[K_CLOCK_SECOND_F] = it }
            cs.hourDrawableField?.let { out[K_CLOCK_HOUR_DRAW_F] = it }
            cs.minuteDrawableField?.let { out[K_CLOCK_MINUTE_DRAW_F] = it }
            cs.secondDrawableField?.let { out[K_CLOCK_SECOND_DRAW_F] = it }
        }

        // 6. AAR static holders (f4.l.c, n1.a.e, ...)
        val aarHolders = scan.staticFieldsByType[AAR_IRM_DESCRIPTOR].orEmpty()
            .filter { it.className != AAR_IRM_CLASS }
            .map { "${it.className}#${it.fieldName}" }
            .distinct()
        if (aarHolders.isNotEmpty()) {
            out[K_AAR_HOLDERS] = aarHolders.joinToString(",")
        }

        // 7. MoodCubeManager (u9.h) & LauncherLoadManager
        val moodHit = hits.firstOrNull {
            it.matchedAnchors.contains(ANCHOR_MOOD_RELOAD) &&
                it.paramDescriptors == listOf("Z", "Z", "Ljava/lang/String;")
        } ?: hits.firstOrNull {
            it.matchedAnchors.contains(ANCHOR_MOOD_CLS) &&
                it.paramDescriptors == listOf("Z", "Z", "Ljava/lang/String;")
        }
        if (moodHit != null) {
            out[K_MOOD_CLS] = moodHit.className
            out[K_MOOD_RELOAD] = moodHit.methodName
        }

        val drawerReloadName = hits.firstOrNull {
            it.className == "com.bbk.launcher2.data.loading.LauncherLoadManager" &&
                it.matchedAnchors.contains(ANCHOR_LOAD_MGR_DRAWER)
        }?.methodName
        val loadMgrMethods = scan.classMethods["com.bbk.launcher2.data.loading.LauncherLoadManager"].orEmpty()
        val workspaceReload = loadMgrMethods
            .filter {
                !it.isStatic &&
                    it.returnDescriptor == "V" &&
                    it.paramDescriptors == listOf("Ljava/lang/String;") &&
                    it.methodName != drawerReloadName &&
                    it.insnsCount >= 12
            }
            .maxByOrNull { it.insnsCount }
        if (workspaceReload != null) {
            out[K_LOAD_MGR_RELOAD] = workspaceReload.methodName
        }

        // 8. ItemIcon.J7 & MorphItemIcon.C7
        val itemIconAlphaHit = hits.firstOrNull {
            it.className == "com.bbk.launcher2.icon.ItemIcon" &&
                it.matchedAnchors.contains(ANCHOR_ITEM_ICON_ALPHA) &&
                it.paramDescriptors == listOf("I", "Z")
        }
        if (itemIconAlphaHit != null) {
            out[K_ITEM_ICON_ALPHA_M] = itemIconAlphaHit.methodName
        }

        val morphItemDrawName = hits.firstOrNull {
            it.className == "com.bbk.launcher2.icon.morph.MorphItemIcon" &&
                it.matchedAnchors.contains(ANCHOR_MORPH_ITEM_PREFIX) &&
                it.paramDescriptors == listOf("Landroid/graphics/drawable/Drawable;", "I")
        }?.methodName ?: scan.classMethods["com.bbk.launcher2.icon.morph.MorphItemIcon"].orEmpty()
            .firstOrNull {
                !it.isStatic &&
                    it.returnDescriptor == "V" &&
                    it.paramDescriptors == listOf("Landroid/graphics/drawable/Drawable;", "I")
            }?.methodName
        if (morphItemDrawName != null) {
            out[K_MORPH_ITEM_DRAW_M] = morphItemDrawName
        }

        // 9. CellAndSpan int fields (util.q: 1st & 2nd int after " : ")
        val cellSpanInts = scan.fieldTraces["cell_span"].orEmpty()
            .filter { !it.isWrite && it.fieldTypeDescriptor == "I" }
        if (cellSpanInts.size >= 2) {
            out[K_CELL_SPAN_X_F] = cellSpanInts[0].fieldName
            out[K_CELL_SPAN_Y_F] = cellSpanInts[1].fieldName
        }

        // 10. IconControllerUtils (c1.d.u)
        val iconCtrlCls = hits.firstOrNull { it.matchedAnchors.contains(ANCHOR_ICON_CTRL) }?.className
        if (iconCtrlCls != null) {
            val paddingHit = hits.firstOrNull {
                it.className == iconCtrlCls &&
                    it.isStatic &&
                    it.returnDescriptor == "I" &&
                    it.paramDescriptors.size == 5 &&
                    it.paramDescriptors[0] == "Landroid/graphics/Bitmap;" &&
                    it.paramDescriptors[1] == "I" &&
                    it.paramDescriptors[2] == "I" &&
                    it.paramDescriptors[4] == "I"
            }
            if (paddingHit != null) {
                out[K_ICON_CTRL_CLS] = iconCtrlCls
                out[K_ICON_CTRL_PADDING_M] = paddingHit.methodName
            }
        }

        // 11. FolderIconUtilities (f4.i)
        val folderBgHits = hits.filter {
            it.matchedAnchors.contains(ANCHOR_FOLDER_BG) &&
                it.returnDescriptor == "Landroid/graphics/Bitmap;" &&
                it.isStatic
        }
        val folderBgCls = hits.firstOrNull { it.matchedAnchors.contains(ANCHOR_FOLDER_UTILS) }?.className
            ?: folderBgHits.firstOrNull()?.className
        if (folderBgCls != null) {
            out[K_FOLDER_BG_CLS] = folderBgCls
            val animNames = folderBgHits.filter { it.className == folderBgCls }
                .map { it.methodName }
                .distinct()
            if (animNames.isNotEmpty()) {
                out[K_FOLDER_BG_ANIM_METHODS] = animNames.joinToString(",")
            }
        }

        // 12. OriginFolderAnimManager (a3.n1) + Runnable ($b) + SpringListeners ($c/$e) + d0 + c0$c
        val folderAnimHit = hits.firstOrNull {
            it.matchedAnchors.contains(ANCHOR_FOLDER_ANIM) &&
                it.matchedAnchors.contains(ANCHOR_FOLDER_ANIM_END)
        } ?: hits.firstOrNull { it.matchedAnchors.contains(ANCHOR_FOLDER_ANIM_END) }
        val folderAnimCls = folderAnimHit?.className
        if (folderAnimCls != null) {
            out[K_FOLDER_ANIM_CLS] = folderAnimCls
            folderAnimHit?.let { out[K_FOLDER_ANIM_END_M] = it.methodName }
            hits.firstOrNull {
                it.className == folderAnimCls &&
                    it.matchedAnchors.contains(ANCHOR_FOLDER_ANIM_REV) &&
                    it.paramDescriptors == listOf("Z") &&
                    it.returnDescriptor == "Z"
            }?.let { out[K_FOLDER_ANIM_REVERSE_M] = it.methodName }

            val animPrefix = "$folderAnimCls$"
            val listenerMethods = scan.classMethods.entries
                .filter { it.key.startsWith(animPrefix) }
                .flatMap { it.value }
                .filter {
                    !it.isStatic &&
                        it.returnDescriptor == "V" &&
                        it.paramDescriptors.size == 3 &&
                        it.paramDescriptors[1] == "F" &&
                        it.paramDescriptors[2] == "F"
                }
                .map { "${it.className}#${it.methodName}" }
                .distinct()
            if (listenerMethods.isNotEmpty()) {
                out[K_FOLDER_ANIM_LISTENERS] = listenerMethods.joinToString(",")
            }
        }
        hits.firstOrNull { it.matchedAnchors.contains(ANCHOR_FOLDER_ANIM_START) }?.let {
            out[K_FOLDER_ANIM_RUNNABLE_CLS] = it.className
        }

        hits.firstOrNull {
            it.matchedAnchors.contains(ANCHOR_D0_CLS) &&
                it.matchedAnchors.contains(ANCHOR_D0_SCALE)
        }?.let { d0Hit ->
            out[K_D0_CLS] = d0Hit.className
            scan.fieldTraces["d0_scale"].orEmpty()
                .firstOrNull { !it.isWrite && it.fieldTypeDescriptor == "F" }
                ?.let { out[K_D0_SCALE_F] = it.fieldName }
        }

        hits.firstOrNull { it.matchedAnchors.contains(ANCHOR_C0_ANIM_SCALE) }?.let { c0AnimHit ->
            out[K_C0_ANIM_CLS] = c0AnimHit.className
            val floatReads = scan.fieldTraces["c0_anim_scale"].orEmpty()
                .filter { !it.isWrite && it.fieldTypeDescriptor == "F" }
            if (floatReads.size >= 2) {
                out[K_C0_ANIM_SCALE_F] = floatReads[1].fieldName
            }
        }

        // 13. IconWindow snapshot hooks (d1.b.f, d1.h.f, f4.t.Z, apptransition.y / f4.d.O)
        hits.firstOrNull {
            it.matchedAnchors.contains(ANCHOR_BASE_INFO_PAD) &&
                it.matchedAnchors.contains(ANCHOR_BASE_INFO_HOTSEAT) &&
                it.returnDescriptor == "Landroid/graphics/Bitmap;"
        }?.let {
            out[K_BASE_INFO_CLS] = it.className
            out[K_BASE_INFO_SNAP_M] = it.methodName
        }

        hits.firstOrNull {
            it.matchedAnchors.contains(ANCHOR_FOLDER_INFO_HELPER) &&
                it.matchedAnchors.contains(ANCHOR_FOLDER_INFO_ERR) &&
                it.returnDescriptor == "Landroid/graphics/Bitmap;"
        }?.let {
            out[K_FOLDER_INFO_CLS] = it.className
            out[K_FOLDER_INFO_SNAP_M] = it.methodName
        }

        val iconUtilsHit = hits.firstOrNull {
            it.isStatic &&
                it.matchedAnchors.contains(ANCHOR_ICON_UTILS) &&
                it.matchedAnchors.contains(ANCHOR_ICON_UTILS_BMP) &&
                it.paramDescriptors == listOf("Landroid/view/View;", "I", "I") &&
                it.returnDescriptor == "Landroid/graphics/Bitmap;"
        } ?: hits.firstOrNull {
            it.isStatic &&
                it.matchedAnchors.contains(ANCHOR_ICON_UTILS_BMP) &&
                it.paramDescriptors == listOf("Landroid/view/View;", "I", "I") &&
                it.returnDescriptor == "Landroid/graphics/Bitmap;"
        }
        iconUtilsHit?.let {
            out[K_ICON_UTILS_CLS] = it.className
            out[K_ICON_UTILS_BITMAP_M] = it.methodName
        }

        val appTransMethod = scan.methodsByExactName["isAppOpenOrCloseAnimationRunning"]
            .orEmpty()
            .firstOrNull { it.paramDescriptors.isEmpty() && it.returnDescriptor == "Z" }
        if (appTransMethod != null) {
            out[K_APP_TRANS_IFACE_CLS] = appTransMethod.className
            val getter = scan.staticZeroArgMethodsByReturnType[appTransMethod.classDescriptor]
                .orEmpty()
                .firstOrNull()
            if (getter != null) {
                out[K_APP_TRANS_GETTER_CLS] = getter.className
                out[K_APP_TRANS_GETTER_M] = getter.methodName
            }
        }

        // 14. BlurModel (m4.k) & BlurController (m4.j) — Power Saving Mode blur policy
        val blurModelCandidateClasses = hits
            .filter { it.matchedAnchors.contains(ANCHOR_BLUR_MODEL) && !it.className.contains('$') }
            .map { it.className }
            .distinct()
        val powerSaveGetterHits = hits.filter {
            !it.isStatic &&
                !it.className.contains('$') &&
                it.paramDescriptors.isEmpty() &&
                it.returnDescriptor == "I" &&
                it.matchedAnchors.contains(ANCHOR_POWER_SAVE_TYPE)
        }
        val blurModelCls = blurModelCandidateClasses.firstOrNull { cls ->
            powerSaveGetterHits.any { it.className == cls }
        } ?: blurModelCandidateClasses.firstOrNull()
            ?: powerSaveGetterHits.firstOrNull { candidate ->
                val clsDesc = "L${candidate.className.replace('.', '/')};"
                val writes = scan.methodFieldWrites[candidate.className].orEmpty()
                val fieldName = writes.firstOrNull {
                    !it.isStatic &&
                        it.methodName == candidate.methodName &&
                        it.paramDescriptors.isEmpty() &&
                        it.returnDescriptor == "I"
                }?.writtenFields?.firstOrNull {
                    it.declaringClassDescriptor == clsDesc && it.fieldTypeDescriptor == "I"
                }?.fieldName
                fieldName != null && writes.any { w ->
                    !w.isStatic &&
                        w.methodName != "<init>" &&
                        w.paramDescriptors == listOf("I") &&
                        w.returnDescriptor == "V" &&
                        w.writtenFields.any { wf ->
                            wf.declaringClassDescriptor == clsDesc &&
                                wf.fieldName == fieldName &&
                                wf.fieldTypeDescriptor == "I"
                        }
                }
            }?.className
            ?: powerSaveGetterHits.firstOrNull()?.className

        if (blurModelCls != null) {
            out[K_BLUR_MODEL_CLS] = blurModelCls
            val blurModelDesc = "L${blurModelCls.replace('.', '/')};"
            val getPsHit = powerSaveGetterHits.firstOrNull { it.className == blurModelCls }
            if (getPsHit != null) {
                out[K_BLUR_MODEL_GET_PS] = getPsHit.methodName
                val classWrites = scan.methodFieldWrites[blurModelCls].orEmpty()
                val psFieldName = classWrites.firstOrNull {
                    !it.isStatic &&
                        it.methodName == getPsHit.methodName &&
                        it.paramDescriptors.isEmpty() &&
                        it.returnDescriptor == "I"
                }?.writtenFields?.firstOrNull {
                    it.declaringClassDescriptor == blurModelDesc &&
                        it.fieldTypeDescriptor == "I"
                }?.fieldName
                if (psFieldName != null) {
                    out[K_BLUR_MODEL_PS_FIELD] = psFieldName
                    val setPsHit = classWrites.firstOrNull {
                        !it.isStatic &&
                            it.methodName != "<init>" &&
                            it.paramDescriptors == listOf("I") &&
                            it.returnDescriptor == "V" &&
                            it.writtenFields.any { wf ->
                                wf.declaringClassDescriptor == blurModelDesc &&
                                    wf.fieldName == psFieldName &&
                                    wf.fieldTypeDescriptor == "I"
                            }
                    }
                    if (setPsHit != null) {
                        out[K_BLUR_MODEL_SET_PS] = setPsHit.methodName
                    }
                }
            }
        }

        val blurCtrlCls = hits.firstOrNull {
            it.matchedAnchors.contains(ANCHOR_BLUR_CTRL) && !it.className.contains('$')
        }?.className ?: hits.firstOrNull {
            it.matchedAnchors.contains(ANCHOR_BLUR_CTRL)
        }?.className
        if (blurCtrlCls != null) {
            out[K_BLUR_CTRL_CLS] = blurCtrlCls
        }

        return out
    }

    private fun bindSymbols(
        cl: ClassLoader,
        map: Map<String, String>,
        cacheHit: Boolean,
        scanMs: Long
    ): LauncherSymbols {
        val itemIconClass = loadClassOrNull("com.bbk.launcher2.icon.ItemIcon", cl)
        val cellAndSpanClass = try {
            itemIconClass?.getMethod("getCellAndSpan")?.returnType
        } catch (_: Throwable) {
            null
        } ?: loadClassOrNull("com.bbk.launcher2.launcherCommon.util.q", cl)

        // IconCache
        val iconCacheClass = loadClassOrNull(map[K_ICON_CACHE_CLS], cl)
        val iconCacheClearMem = findMethodOrNull(
            iconCacheClass,
            map[K_ICON_CACHE_CLEAR_MEM],
            Boolean::class.javaPrimitiveType!!
        )
        val iconCacheClearDb = findMethodOrNull(iconCacheClass, map[K_ICON_CACHE_CLEAR_DB])
        val iconCacheGetBlob = iconCacheClass?.declaredMethods?.firstOrNull { m ->
            m.name == map[K_ICON_CACHE_GET_BLOB] &&
                m.parameterCount == 2 &&
                m.returnType == ByteArray::class.java
        }?.apply { isAccessible = true }
        val iconCacheGetInst = iconCacheClass?.declaredMethods?.firstOrNull { m ->
            Modifier.isStatic(m.modifiers) && m.parameterCount == 0 && m.returnType == iconCacheClass
        }?.apply { isAccessible = true }
        val iconCacheStaticField = iconCacheClass?.declaredFields?.firstOrNull { f ->
            Modifier.isStatic(f.modifiers) && f.type == iconCacheClass
        }?.apply { isAccessible = true }
        val iconCacheContextField = iconCacheClass?.declaredFields?.firstOrNull { f ->
            !Modifier.isStatic(f.modifiers) && Context::class.java.isAssignableFrom(f.type)
        }?.apply { isAccessible = true }

        // TfColors
        val tfColorsClass = loadClassOrNull(map[K_TF_CLS], cl)
        val tfColorsMethod = findMethodOrNull(tfColorsClass, map[K_TF_METHOD])

        // MorphIconUtils
        val morphUtilsClass = loadClassOrNull(map[K_MORPH_CLS], cl)
        val morphParamCount = map[K_MORPH_PARAM_COUNT]?.toIntOrNull()
        val morphScaleBitmapMethod = morphUtilsClass?.declaredMethods?.firstOrNull { m ->
            Modifier.isStatic(m.modifiers) &&
                m.name == map[K_MORPH_METHOD] &&
                m.returnType == Bitmap::class.java &&
                m.parameterCount >= 8 &&
                (morphParamCount == null || m.parameterCount == morphParamCount) &&
                m.parameterTypes.firstOrNull() == Bitmap::class.java
        }?.apply { isAccessible = true }

        // DeformIconSizeStyleManager
        val deformMgrClass = loadClassOrNull(map[K_DEFORM_CLS], cl)
        val deformGetInst = deformMgrClass?.declaredMethods?.firstOrNull { m ->
            Modifier.isStatic(m.modifiers) && m.parameterCount == 0 && m.returnType == deformMgrClass
        }?.apply { isAccessible = true }
        val deformCornerMethod = resolveCornerRadiusMethod(deformMgrClass)
        val deformDrawableMethods = deformMgrClass?.declaredMethods?.filter { m ->
            !Modifier.isStatic(m.modifiers) &&
                BitmapDrawable::class.java.isAssignableFrom(m.returnType) &&
                m.parameterCount == 6 &&
                m.parameterTypes[0] == BitmapDrawable::class.java &&
                m.parameterTypes[1] == Int::class.javaPrimitiveType &&
                m.parameterTypes[2] == Int::class.javaPrimitiveType &&
                m.parameterTypes[3] == String::class.java &&
                m.parameterTypes[4] == String::class.java
        }?.map { it.apply { isAccessible = true } }.orEmpty()

        // DynamicClockIcon
        val dynamicClockClass = loadClassOrNull(map[K_CLOCK_CLS], cl)
        val dynamicClockGetInst = findMethodOrNull(
            dynamicClockClass,
            dynamicClockClass?.declaredMethods?.firstOrNull { m ->
                Modifier.isStatic(m.modifiers) &&
                    m.parameterCount == 1 &&
                    m.parameterTypes[0] == ComponentName::class.java &&
                    m.returnType == dynamicClockClass
            }?.name,
            ComponentName::class.java
        )
        val dynamicClockCreate = findMethodOrNull(
            dynamicClockClass,
            map[K_CLOCK_CREATE],
            Context::class.java,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!
        )
        val dynamicClockRelease = findMethodOrNull(dynamicClockClass, map[K_CLOCK_RELEASE])
        val dynamicClockStructMapField = dynamicClockClass?.declaredFields?.firstOrNull { f ->
            !Modifier.isStatic(f.modifiers) && Map::class.java.isAssignableFrom(f.type)
        }?.apply { isAccessible = true }

        val clockStructClass = loadClassOrNull(map[K_CLOCK_STRUCT_CLS], cl)
        val clockDialF = getFieldOrNull(clockStructClass, map[K_CLOCK_DIAL_F])
        val clockHourF = getFieldOrNull(clockStructClass, map[K_CLOCK_HOUR_F])
        val clockMinuteF = getFieldOrNull(clockStructClass, map[K_CLOCK_MINUTE_F])
        val clockSecondF = getFieldOrNull(clockStructClass, map[K_CLOCK_SECOND_F])
        val clockHourDrawF = getFieldOrNull(clockStructClass, map[K_CLOCK_HOUR_DRAW_F])
        val clockMinuteDrawF = getFieldOrNull(clockStructClass, map[K_CLOCK_MINUTE_DRAW_F])
        val clockSecondDrawF = getFieldOrNull(clockStructClass, map[K_CLOCK_SECOND_DRAW_F])

        // AAR static holders
        val aarHolderFields = map[K_AAR_HOLDERS].orEmpty()
            .split(',')
            .filter { it.contains('#') }
            .mapNotNull { entry ->
                val parts = entry.split('#', limit = 2)
                val cls = loadClassOrNull(parts[0], cl)
                getFieldOrNull(cls, parts[1])
            }

        // MoodCubeManager & LauncherLoadManager
        val moodCubeClass = loadClassOrNull(map[K_MOOD_CLS], cl)
        val moodCubeGetInst = moodCubeClass?.declaredMethods?.firstOrNull { m ->
            Modifier.isStatic(m.modifiers) && m.parameterCount == 0 && m.returnType == moodCubeClass
        }?.apply { isAccessible = true }
        val moodCubeReload = findMethodOrNull(
            moodCubeClass,
            map[K_MOOD_RELOAD],
            Boolean::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!,
            String::class.java
        )

        val loadMgrClass = loadClassOrNull("com.bbk.launcher2.data.loading.LauncherLoadManager", cl)
        val loadMgrGetInst = loadMgrClass?.declaredMethods?.firstOrNull { m ->
            Modifier.isStatic(m.modifiers) &&
                m.parameterCount == 1 &&
                m.parameterTypes[0] == Context::class.java &&
                m.returnType == loadMgrClass
        }?.apply { isAccessible = true }
        val loadMgrReload = findMethodOrNull(loadMgrClass, map[K_LOAD_MGR_RELOAD], String::class.java)

        // ItemIcon & MorphItemIcon & CellAndSpan
        val itemIconAlphaMethod = findMethodOrNull(
            itemIconClass,
            map[K_ITEM_ICON_ALPHA_M],
            Int::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!
        )
        val morphItemClass = loadClassOrNull("com.bbk.launcher2.icon.morph.MorphItemIcon", cl)
        val morphItemDrawMethod = findMethodOrNull(
            morphItemClass,
            map[K_MORPH_ITEM_DRAW_M],
            Drawable::class.java,
            Int::class.javaPrimitiveType!!
        )

        val cellSpanXField = getFieldOrNull(cellAndSpanClass, map[K_CELL_SPAN_X_F])
        val cellSpanYField = getFieldOrNull(cellAndSpanClass, map[K_CELL_SPAN_Y_F])

        // IconControllerUtils
        val iconCtrlCls = loadClassOrNull(map[K_ICON_CTRL_CLS], cl)
        val iconCtrlPaddingMethod = iconCtrlCls?.declaredMethods?.firstOrNull { m ->
            Modifier.isStatic(m.modifiers) &&
                m.name == map[K_ICON_CTRL_PADDING_M] &&
                m.parameterCount == 5 &&
                m.parameterTypes[0] == Bitmap::class.java &&
                m.returnType == Int::class.javaPrimitiveType
        }?.apply { isAccessible = true }

        // FolderIconUtilities
        val folderBgCls = loadClassOrNull(map[K_FOLDER_BG_CLS], cl)
        val folderStaticBgMethod = folderBgCls?.declaredMethods?.firstOrNull { m ->
            Modifier.isStatic(m.modifiers) &&
                m.returnType == Bitmap::class.java &&
                m.parameterCount == 6 &&
                cellAndSpanClass != null &&
                m.parameterTypes[0].isAssignableFrom(cellAndSpanClass) &&
                m.parameterTypes[1] == Int::class.javaPrimitiveType &&
                m.parameterTypes[2] == Int::class.javaPrimitiveType &&
                m.parameterTypes[3] == Int::class.javaPrimitiveType &&
                m.parameterTypes[4] == Int::class.javaPrimitiveType &&
                m.parameterTypes[5] == Boolean::class.javaPrimitiveType
        }?.apply { isAccessible = true }
        val animBgNames = map[K_FOLDER_BG_ANIM_METHODS].orEmpty()
            .split(',')
            .filter { it.isNotBlank() }
            .toSet()
        val folderAnimBgMethods = folderBgCls?.declaredMethods?.filter { m ->
            Modifier.isStatic(m.modifiers) &&
                m.returnType == Bitmap::class.java &&
                animBgNames.contains(m.name)
        }?.map { it.apply { isAccessible = true } }.orEmpty()

        // OriginFolderAnimManager & base & inner helpers
        val folderAnimMgrCls = loadClassOrNull(map[K_FOLDER_ANIM_CLS], cl)
        val folderAnimEndMethod = findMethodOrNull(
            folderAnimMgrCls,
            map[K_FOLDER_ANIM_END_M],
            Boolean::class.javaPrimitiveType!!,
            String::class.java
        )
        val folderAnimReverseMethod = findMethodOrNull(
            folderAnimMgrCls,
            map[K_FOLDER_ANIM_REVERSE_M],
            Boolean::class.javaPrimitiveType!!
        )
        val customItemIconCls = loadClassOrNull("com.bbk.launcher2.folder.OriginFolderCustomItemIcon", cl)
        val folderAnimPreFrameMethod = folderAnimMgrCls?.declaredMethods?.firstOrNull { m ->
            !Modifier.isStatic(m.modifiers) &&
                m.parameterCount == 6 &&
                m.parameterTypes[0] == List::class.java &&
                m.parameterTypes[1] == List::class.java &&
                (customItemIconCls == null || m.parameterTypes[2] == customItemIconCls) &&
                m.parameterTypes[3] == List::class.java &&
                m.parameterTypes[4] == List::class.java &&
                m.parameterTypes[5] == Boolean::class.javaPrimitiveType
        }?.apply { isAccessible = true }
        val folderAnimRunnableCls = loadClassOrNull(map[K_FOLDER_ANIM_RUNNABLE_CLS], cl)
        val folderAnimListeners = map[K_FOLDER_ANIM_LISTENERS].orEmpty()
            .split(',')
            .filter { it.contains('#') }
            .mapNotNull { entry ->
                val parts = entry.split('#', limit = 2)
                val lCls = loadClassOrNull(parts[0], cl) ?: return@mapNotNull null
                val hasListField = lCls.declaredFields.any { List::class.java.isAssignableFrom(it.type) }
                val hasMgrField = folderAnimMgrCls != null &&
                    lCls.declaredFields.any { it.type == folderAnimMgrCls }
                if (!hasListField || !hasMgrField) return@mapNotNull null
                lCls.declaredMethods.firstOrNull { m ->
                    m.name == parts[1] &&
                        m.parameterCount == 3 &&
                        m.parameterTypes[1] == Float::class.javaPrimitiveType &&
                        m.parameterTypes[2] == Float::class.javaPrimitiveType
                }?.apply { isAccessible = true }
            }

        val folderAnimBaseCls = folderAnimMgrCls?.superclass?.takeIf { it != Any::class.java }
        val folderAnimHwLayerMethod = folderAnimBaseCls?.declaredMethods?.firstOrNull { m ->
            !Modifier.isStatic(m.modifiers) &&
                m.returnType == Void.TYPE &&
                m.parameterCount == 2 &&
                m.parameterTypes[0] == View::class.java &&
                m.parameterTypes[1] == Boolean::class.javaPrimitiveType
        }?.apply { isAccessible = true }

        val d0Cls = loadClassOrNull(map[K_D0_CLS], cl)
        val d0ScaleField = getFieldOrNull(d0Cls, map[K_D0_SCALE_F])
        val c0AnimCls = loadClassOrNull(map[K_C0_ANIM_CLS], cl)
        val c0AnimScaleField = getFieldOrNull(c0AnimCls, map[K_C0_ANIM_SCALE_F])

        // IconWindow snapshots & AppTransition
        val baseInfoCls = loadClassOrNull(map[K_BASE_INFO_CLS], cl)
        val baseInfoSnapMethod = baseInfoCls?.declaredMethods?.firstOrNull { m ->
            m.name == map[K_BASE_INFO_SNAP_M] &&
                m.returnType == Bitmap::class.java &&
                m.parameterCount == 4 &&
                m.parameterTypes[0] == View::class.java &&
                m.parameterTypes[2] == Boolean::class.javaPrimitiveType &&
                m.parameterTypes[3] == Boolean::class.javaPrimitiveType
        }?.apply { isAccessible = true }

        val folderInfoCls = loadClassOrNull(map[K_FOLDER_INFO_CLS], cl)
        val folderInfoSnapMethod = folderInfoCls?.declaredMethods?.firstOrNull { m ->
            m.name == map[K_FOLDER_INFO_SNAP_M] &&
                m.returnType == Bitmap::class.java &&
                m.parameterCount == 4 &&
                m.parameterTypes[0] == View::class.java &&
                m.parameterTypes[2] == Boolean::class.javaPrimitiveType &&
                m.parameterTypes[3] == Boolean::class.javaPrimitiveType
        }?.apply { isAccessible = true }

        val iconUtilsCls = loadClassOrNull(map[K_ICON_UTILS_CLS], cl)
        val getViewBitmapMethod = findMethodOrNull(
            iconUtilsCls,
            map[K_ICON_UTILS_BITMAP_M],
            View::class.java,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!
        )

        val appTransIfaceCls = loadClassOrNull(map[K_APP_TRANS_IFACE_CLS], cl)
        val appTransGetterCls = loadClassOrNull(map[K_APP_TRANS_GETTER_CLS], cl)
        val appTransGetterMethod = findMethodOrNull(appTransGetterCls, map[K_APP_TRANS_GETTER_M])

        // BlurModel & BlurController
        val blurModelCls = loadClassOrNull(map[K_BLUR_MODEL_CLS], cl)
        val blurModelGetPsMethod = findMethodOrNull(blurModelCls, map[K_BLUR_MODEL_GET_PS])
        val blurModelSetPsMethod = findMethodOrNull(
            blurModelCls,
            map[K_BLUR_MODEL_SET_PS],
            Int::class.javaPrimitiveType!!
        )
        val blurModelPsField = getFieldOrNull(blurModelCls, map[K_BLUR_MODEL_PS_FIELD])
        val blurCtrlCls = loadClassOrNull(map[K_BLUR_CTRL_CLS], cl)
        val blurCtrlGetInstMethod = blurCtrlCls?.declaredMethods?.firstOrNull { m ->
            Modifier.isStatic(m.modifiers) &&
                m.parameterCount == 0 &&
                m.returnType == blurCtrlCls
        }?.apply { isAccessible = true }
        val blurCtrlGetModelMethod = if (blurCtrlCls != null && blurModelCls != null) {
            blurCtrlCls.declaredMethods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.parameterCount == 0 &&
                    m.returnType == blurModelCls
            }?.apply { isAccessible = true }
        } else {
            null
        }

        return LauncherSymbols(
            cacheHit = cacheHit,
            scanMs = scanMs,
            iconCacheClass = iconCacheClass,
            iconCacheGetInstanceMethod = iconCacheGetInst,
            iconCacheStaticField = iconCacheStaticField,
            iconCacheContextField = iconCacheContextField,
            iconCacheClearMemoryMethod = iconCacheClearMem,
            iconCacheClearDbMethod = iconCacheClearDb,
            iconCacheGetBlobMethod = iconCacheGetBlob,
            tfColorsClass = tfColorsClass,
            tfColorsMethod = tfColorsMethod,
            morphUtilsClass = morphUtilsClass,
            morphScaleBitmapMethod = morphScaleBitmapMethod,
            deformMgrClass = deformMgrClass,
            deformMgrGetInstanceMethod = deformGetInst,
            deformMgrCornerRadiusMethod = deformCornerMethod,
            deformMgrDrawableMethods = deformDrawableMethods,
            dynamicClockClass = dynamicClockClass,
            dynamicClockGetInstanceMethod = dynamicClockGetInst,
            dynamicClockCreateMethod = dynamicClockCreate,
            dynamicClockReleaseMethod = dynamicClockRelease,
            dynamicClockStructMapField = dynamicClockStructMapField,
            clockStructDialField = clockDialF,
            clockStructHourField = clockHourF,
            clockStructMinuteField = clockMinuteF,
            clockStructSecondField = clockSecondF,
            clockStructHourDrawableField = clockHourDrawF,
            clockStructMinuteDrawableField = clockMinuteDrawF,
            clockStructSecondDrawableField = clockSecondDrawF,
            aarHolderFields = aarHolderFields,
            moodCubeClass = moodCubeClass,
            moodCubeGetInstanceMethod = moodCubeGetInst,
            moodCubeReloadMethod = moodCubeReload,
            launcherLoadMgrClass = loadMgrClass,
            launcherLoadMgrGetInstanceMethod = loadMgrGetInst,
            launcherLoadMgrReloadMethod = loadMgrReload,
            itemIconDrawableAlphaMethod = itemIconAlphaMethod,
            morphIconDrawableMethod = morphItemDrawMethod,
            cellSpanXField = cellSpanXField,
            cellSpanYField = cellSpanYField,
            iconCtrlUtilsClass = iconCtrlCls,
            iconCtrlPaddingMethod = iconCtrlPaddingMethod,
            folderPreviewBgClass = folderBgCls,
            folderStaticPreviewBgMethod = folderStaticBgMethod,
            folderAnimPreviewBgMethods = folderAnimBgMethods,
            folderAnimMgrClass = folderAnimMgrCls,
            folderAnimEndMethod = folderAnimEndMethod,
            folderAnimReverseMethod = folderAnimReverseMethod,
            folderAnimPreFrameMethod = folderAnimPreFrameMethod,
            folderAnimStartRunnableClass = folderAnimRunnableCls,
            folderAnimSpringListenerMethods = folderAnimListeners,
            folderAnimBaseClass = folderAnimBaseCls,
            folderAnimHwLayerMethod = folderAnimHwLayerMethod,
            d0Class = d0Cls,
            d0BaseScaleField = d0ScaleField,
            c0AnimDataClass = c0AnimCls,
            c0AnimDataClosedScaleField = c0AnimScaleField,
            baseIconInfoHelperClass = baseInfoCls,
            baseIconSnapshotMethod = baseInfoSnapMethod,
            originFolderInfoHelperClass = folderInfoCls,
            originFolderSnapshotMethod = folderInfoSnapMethod,
            iconUtilitiesClass = iconUtilsCls,
            getViewBitmapMethod = getViewBitmapMethod,
            appTransInterfaceClass = appTransIfaceCls,
            appTransGetterMethod = appTransGetterMethod,
            blurModelClass = blurModelCls,
            blurModelGetPowerSaveMethod = blurModelGetPsMethod,
            blurModelSetPowerSaveMethod = blurModelSetPsMethod,
            blurModelPowerSaveField = blurModelPsField,
            blurControllerClass = blurCtrlCls,
            blurControllerGetInstanceMethod = blurCtrlGetInstMethod,
            blurControllerGetModelMethod = blurCtrlGetModelMethod
        )
    }

    private fun resolveCornerRadiusMethod(deformMgrClass: Class<*>?): Method? {
        if (deformMgrClass == null) return null
        for (iface in deformMgrClass.interfaces) {
            val ifaceMethod = iface.declaredMethods.firstOrNull { m ->
                m.parameterCount == 2 &&
                    m.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    m.parameterTypes[1] == Int::class.javaPrimitiveType &&
                    m.returnType == Int::class.javaPrimitiveType
            }
            if (ifaceMethod != null) {
                try {
                    return deformMgrClass.getMethod(
                        ifaceMethod.name,
                        Int::class.javaPrimitiveType!!,
                        Int::class.javaPrimitiveType!!
                    ).apply { isAccessible = true }
                } catch (_: Throwable) {
                }
            }
        }
        return null
    }

    /**
     * Extracts `packageName` from Launcher `ItemInfo` (`e`/`f`) using unobfuscated `getPackageName()`
     * with fallbacks to `ComponentName` / `Intent`.
     */
    fun extractPackageName(itemInfo: Any?): String? {
        if (itemInfo == null) return null
        try {
            val m = itemInfo.javaClass.getMethod("getPackageName")
            val pkg = m.invoke(itemInfo) as? String
            if (!pkg.isNullOrBlank()) return pkg
        } catch (_: Throwable) {
        }
        extractComponentName(itemInfo)?.packageName?.takeIf { it.isNotBlank() }?.let { return it }
        return null
    }

    /**
     * Extracts `activityName` from Launcher `ItemInfo` using unobfuscated `getComponentName()` /
     * `getIntent()` before falling back to any declared zero-arg `String` activity getter.
     */
    fun extractActivityName(itemInfo: Any?): String? {
        if (itemInfo == null) return null
        extractComponentName(itemInfo)?.className?.takeIf { it.isNotBlank() }?.let { return it }
        try {
            val m = itemInfo.javaClass.getMethod("f")
            if (m.returnType == String::class.java) {
                (m.invoke(itemInfo) as? String)?.takeIf { it.isNotBlank() }?.let { return it }
            }
        } catch (_: Throwable) {
        }
        return null
    }

    private fun extractComponentName(itemInfo: Any): ComponentName? {
        try {
            val m = itemInfo.javaClass.getMethod("getComponentName")
            (m.invoke(itemInfo) as? ComponentName)?.let { return it }
        } catch (_: Throwable) {
        }
        try {
            val m = itemInfo.javaClass.getMethod("getIntent")
            (m.invoke(itemInfo) as? Intent)?.component?.let { return it }
        } catch (_: Throwable) {
        }
        return null
    }

    private fun buildApkStamp(apkPaths: List<String>): String {
        if (apkPaths.isEmpty()) return ""
        return apkPaths.joinToString("|") { p ->
            val f = File(p)
            if (f.exists()) "${f.name}:${f.length()}:${f.lastModified()}" else p
        } + "|$CACHE_SCHEMA"
    }

    private fun resolveCacheFile(appInfo: android.content.pm.ApplicationInfo?): File? {
        val baseDir = appInfo?.deviceProtectedDataDir ?: appInfo?.dataDir ?: return null
        val cacheDir = File(baseDir, "cache")
        if (!cacheDir.exists()) {
            cacheDir.mkdirs()
        }
        return File(cacheDir, CACHE_FILE_NAME)
    }

    private fun tryLoadCache(cacheFile: File, expectedStamp: String): Map<String, String>? {
        if (!cacheFile.exists() || !cacheFile.canRead()) return null
        return try {
            val props = Properties()
            FileInputStream(cacheFile).use { props.load(it) }
            if (props.getProperty(K_STAMP) != expectedStamp) return null
            val out = HashMap<String, String>()
            for (name in props.stringPropertyNames()) {
                if (name != K_STAMP) {
                    props.getProperty(name)?.let { out[name] = it }
                }
            }
            out
        } catch (_: Throwable) {
            null
        }
    }

    private fun trySaveCache(cacheFile: File, stamp: String, map: Map<String, String>) {
        try {
            val props = Properties()
            props.setProperty(K_STAMP, stamp)
            for ((k, v) in map) {
                props.setProperty(k, v)
            }
            val tmp = File(cacheFile.parentFile, "$CACHE_FILE_NAME.tmp")
            FileOutputStream(tmp).use { props.store(it, "OGIcons Universal Symbol Cache") }
            if (!tmp.renameTo(cacheFile)) {
                tmp.copyTo(cacheFile, overwrite = true)
                tmp.delete()
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: failed to save symbol cache: ${t.message}")
        }
    }

    private fun loadClassOrNull(name: String?, cl: ClassLoader): Class<*>? {
        if (name.isNullOrBlank()) return null
        return try {
            Class.forName(name, false, cl)
        } catch (_: Throwable) {
            null
        }
    }

    private fun findMethodOrNull(clazz: Class<*>?, name: String?, vararg params: Class<*>): Method? {
        if (clazz == null || name.isNullOrBlank()) return null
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

    internal fun getFieldOrNull(clazz: Class<*>?, name: String?): Field? {
        if (clazz == null || name.isNullOrBlank()) return null
        var cur: Class<*>? = clazz
        while (cur != null && cur != Any::class.java) {
            try {
                return cur.getDeclaredField(name).apply { isAccessible = true }
            } catch (_: Throwable) {
            }
            cur = cur.superclass
        }
        return null
    }
}
