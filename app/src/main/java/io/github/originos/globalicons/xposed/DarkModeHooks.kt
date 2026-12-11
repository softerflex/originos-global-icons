package io.github.originos.globalicons.xposed

import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import de.robv.android.xposed.callbacks.XCallback
import io.github.originos.globalicons.render.RenderDecision

object DarkModeHooks {
    private const val TAG = "OGIcons"
    private const val LAUNCHER_PACKAGE = "com.bbk.launcher2"
    private const val EXTRA_ACTIVE = "og_dark_active"
    private const val EXTRA_SAVED_MCONTEXT = "og_saved_mcontext"

    private val IN_ICON_REDRAW_CALL: ThreadLocal<Int> = ThreadLocal.withInitial { 0 }

    fun enterIconRedrawCall() {
        val current = IN_ICON_REDRAW_CALL.get() ?: 0
        IN_ICON_REDRAW_CALL.set(current + 1)
    }

    fun exitIconRedrawCall() {
        val current = IN_ICON_REDRAW_CALL.get() ?: 0
        if (current <= 1) {
            IN_ICON_REDRAW_CALL.set(0)
        } else {
            IN_ICON_REDRAW_CALL.set(current - 1)
        }
    }

    fun isInsideIconRedrawCall(): Boolean = (IN_ICON_REDRAW_CALL.get() ?: 0) > 0

    fun install(lpparam: XC_LoadPackage.LoadPackageParam) {
        val cl = lpparam.classLoader
        hookVivoTheme(cl)
        hookIconRedrawUtil(cl)
        hookNightModeController(cl)
        hookIconRedrawManger(cl)
        hookDynamicIcons(cl)

        if (lpparam.packageName == LAUNCHER_PACKAGE) {
            hookLauncherDarkMode(cl)
        }
    }

    private fun hookVivoTheme(cl: ClassLoader) {
        try {
            XposedHelpers.findAndHookMethod(
                "com.vivo.content.VivoTheme",
                cl,
                "isDarkIconMode",
                Resources::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (ConfigReader.getSnapshot().enabled) {
                            param.result = false
                        }
                    }
                }
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: hook VivoTheme.isDarkIconMode failed: ${t.message}")
        }
    }

    private fun hookIconRedrawUtil(cl: ClassLoader) {
        val clazz = XposedHelpers.findClassIfExists("com.vivo.content.IconRedrawUtil", cl)
        if (clazz == null) {
            XposedBridge.log("$TAG: IconRedrawUtil not found")
            return
        }

        safeHook(clazz, "isDimIconEnabled", Int::class.javaPrimitiveType!!) {
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (ConfigReader.getSnapshot().enabled) {
                        param.result = false
                    }
                }
            }
        }

        safeHook(clazz, "isSkipDarkPreProcessEnabled", Int::class.javaPrimitiveType!!) {
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (ConfigReader.getSnapshot().enabled) {
                        param.result = true
                    }
                }
            }
        }

        safeHook(clazz, "createDarkenBitmap", Bitmap::class.java) {
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (ConfigReader.getSnapshot().enabled) {
                        param.result = param.args[0]
                    }
                }
            }
        }

        safeHook(clazz, "getDimColor", Int::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!) {
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (ConfigReader.getSnapshot().enabled) {
                        param.result = param.args[0]
                    }
                }
            }
        }

        safeHook(
            clazz,
            "getThirdDarkIcon",
            Bitmap::class.java,
            String::class.java,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!
        ) {
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (ConfigReader.getSnapshot().enabled) {
                        param.result = null
                    }
                }
            }
        }
    }

    private fun hookNightModeController(cl: ClassLoader) {
        val clazz = XposedHelpers.findClassIfExists("vivo.app.nightmode.NightModeController", cl) ?: return
        safeHook(clazz, "isNightMode") {
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (isInsideIconRedrawCall() && ConfigReader.getSnapshot().enabled) {
                        param.result = false
                    }
                }
            }
        }
    }

    private fun hookIconRedrawManger(cl: ClassLoader) {
        val clazz = XposedHelpers.findClassIfExists("com.vivo.content.IconRedrawManger", cl)
        if (clazz == null) {
            XposedBridge.log("$TAG: IconRedrawManger not found")
            return
        }

        safeHook(clazz, "refreshIconState", Context::class.java) {
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val ctx = param.args[0] as? Context
                    if (ConfigReader.getSnapshot(ctx).enabled) {
                        clearSupportDarkFields(param.thisObject)
                    }
                }
            }
        }

        safeHook(clazz, "setSupportDarkIcon", Boolean::class.javaPrimitiveType!!) {
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (ConfigReader.getSnapshot().enabled) {
                        param.args[0] = false
                    }
                }
            }
        }

        // createIconBitmap overloads (Context, Drawable, pkg, act, addBorder[, features])
        hookAllWithLightPin(
            clazz,
            "createIconBitmap",
            minArgs = 5,
            featuresArgIndex = 5,
            enterRedrawCall = true,
            requireSecondArgDrawable = true
        )

        // createDoubleAppBitmap overloads
        hookAllWithLightPin(
            clazz,
            "createDoubleAppBitmap",
            minArgs = 5,
            featuresArgIndex = 5,
            enterRedrawCall = true,
            requireSecondArgDrawable = true
        )

        // getRectIconByMask overloads
        hookAllWithLightPin(
            clazz,
            "getRectIconByMask",
            minArgs = 4,
            featuresArgIndex = -1,
            enterRedrawCall = true,
            requireSecondArgDrawable = false
        )

        // createSimpleIconInTheme overloads
        hookAllWithLightPin(
            clazz,
            "createSimpleIconInTheme",
            minArgs = 4,
            featuresArgIndex = 3,
            enterRedrawCall = false,
            requireSecondArgDrawable = false
        )

        // createDynamicIcon overloads (Drawable, String, String, boolean, int)
        safeHookAll(clazz, "createDynamicIcon") {
            object : XC_MethodHook(XCallback.PRIORITY_HIGHEST) {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!ConfigReader.getSnapshot().enabled) return

                    val featuresIdx = if (param.args.size > 4 && param.args[4] is Int) 4 else -1
                    if (featuresIdx >= 0) {
                        val rawFeatures = (param.args[featuresIdx] as? Int) ?: 0
                        param.args[featuresIdx] = RenderDecision.sanitizeDarkFeatures(rawFeatures)
                    }

                    val saved = LightContextHelper.pinRedrawManagerContext(param.thisObject, null)
                    if (saved != null) {
                        param.setObjectExtra(EXTRA_SAVED_MCONTEXT, saved)
                    }
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    val saved = param.getObjectExtra(EXTRA_SAVED_MCONTEXT) as? LightContextHelper.PinnedRedrawContext
                    LightContextHelper.restoreRedrawManagerContext(param.thisObject, saved)
                }
            }
        }
    }

    private fun hookDynamicIcons(cl: ClassLoader) {
        val dynamicIconClass = XposedHelpers.findClassIfExists("com.vivo.content.DynamicIcon", cl)
        if (dynamicIconClass != null) {
            hookDynamicLightAndNonDark(dynamicIconClass, "getIcon")
        }

        val calendarClass = XposedHelpers.findClassIfExists("com.vivo.content.DynamicCalendarIcon", cl)
        if (calendarClass != null) {
            hookDynamicLightAndNonDark(calendarClass, "createExploreDynamicIcon")
        }

        val clockClass = XposedHelpers.findClassIfExists("com.vivo.content.DynamicClockIcon", cl)
        if (clockClass != null) {
            hookDynamicLightAndNonDark(clockClass, "createExploreDynamicIcon")
        }
    }

    private fun hookDynamicLightAndNonDark(clazz: Class<*>, methodName: String) {
        safeHookAll(clazz, methodName) {
            object : XC_MethodHook(XCallback.PRIORITY_HIGHEST) {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val args = param.args
                    if (args.isEmpty()) return
                    val rawCtx = args[0] as? Context
                    if (!ConfigReader.getSnapshot(rawCtx).enabled) return
                    if (rawCtx != null) {
                        args[0] = LightContextHelper.pinLight(rawCtx)
                    }
                    val lastIdx = args.lastIndex
                    if (lastIdx >= 1 && args[lastIdx] is Boolean) {
                        args[lastIdx] = false
                    }
                }
            }
        }
    }

    private fun hookLauncherDarkMode(cl: ClassLoader) {
        val iconManagerClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.icon.data.iconcache.IconManager",
            cl
        )
        if (iconManagerClass != null) {
            safeHookAll(iconManagerClass, "setIsDarkIconMode") {
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (ConfigReader.getSnapshot().enabled && param.args.isNotEmpty() && param.args[0] is Boolean) {
                            param.args[0] = false
                        }
                    }
                }
            }
        }

        val aarRedrawClass = XposedHelpers.findClassIfExists(
            "com.example.iconredrawmanager.IconRedrawManager",
            cl
        )
        if (aarRedrawClass != null) {
            try {
                XposedBridge.hookAllConstructors(
                    aarRedrawClass,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val ctx = param.args.firstOrNull() as? Context
                            if (ConfigReader.getSnapshot(ctx).enabled) {
                                clearSupportDarkFields(param.thisObject)
                            }
                        }
                    }
                )
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: hook IconRedrawManager constructors failed: ${t.message}")
            }

            safeHookAll(aarRedrawClass, "setDarkIconMode") {
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (ConfigReader.getSnapshot().enabled && param.args.isNotEmpty() && param.args[0] is Boolean) {
                            param.args[0] = false
                            clearSupportDarkFields(param.thisObject)
                        }
                    }
                }
            }

            for (methodName in listOf(
                "createIconBitmap",
                "createDoubleAppBitmap",
                "createSimpleStyleIcon",
                "createClockIconBitmap",
                "createIconBitmapForRecStyle"
            )) {
                hookAllAarRedrawMethodWithLightPin(aarRedrawClass, methodName)
            }
        }
    }

    private fun hookAllWithLightPin(
        clazz: Class<*>,
        methodName: String,
        minArgs: Int,
        featuresArgIndex: Int,
        enterRedrawCall: Boolean,
        requireSecondArgDrawable: Boolean
    ) {
        safeHookAll(clazz, methodName) {
            object : XC_MethodHook(XCallback.PRIORITY_HIGHEST) {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val args = param.args
                    if (args.size < minArgs) return
                    val rawCtx = args[0] as? Context ?: return
                    if (requireSecondArgDrawable && args[1] !is Drawable) return
                    if (!ConfigReader.getSnapshot(rawCtx).enabled) return

                    param.setObjectExtra(EXTRA_ACTIVE, true)
                    if (enterRedrawCall) {
                        enterIconRedrawCall()
                        clearSupportDarkFields(param.thisObject)
                    }
                    if (featuresArgIndex in args.indices && args[featuresArgIndex] is Int) {
                        val rawFeatures = (args[featuresArgIndex] as? Int) ?: RenderDecision.FEATURE_CUT_RADIUS
                        args[featuresArgIndex] = RenderDecision.sanitizeDarkFeatures(rawFeatures)
                    }

                    val lightCtx = LightContextHelper.pinLight(rawCtx).also { args[0] = it }
                    val saved = LightContextHelper.pinRedrawManagerContext(param.thisObject, lightCtx)
                    if (saved != null) {
                        param.setObjectExtra(EXTRA_SAVED_MCONTEXT, saved)
                    }
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.getObjectExtra(EXTRA_ACTIVE) != true) return
                    try {
                        val saved = param.getObjectExtra(EXTRA_SAVED_MCONTEXT) as? LightContextHelper.PinnedRedrawContext
                        LightContextHelper.restoreRedrawManagerContext(param.thisObject, saved)
                    } finally {
                        if (enterRedrawCall) {
                            exitIconRedrawCall()
                        }
                    }
                }
            }
        }
    }

    private fun hookAllAarRedrawMethodWithLightPin(clazz: Class<*>, methodName: String) {
        safeHookAll(clazz, methodName) {
            object : XC_MethodHook(XCallback.PRIORITY_HIGHEST) {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val rawCtx = param.args.firstOrNull() as? Context
                    if (!ConfigReader.getSnapshot(rawCtx).enabled) return

                    param.setObjectExtra(EXTRA_ACTIVE, true)
                    enterIconRedrawCall()
                    clearSupportDarkFields(param.thisObject)

                    val lightCtx = if (rawCtx != null) {
                        LightContextHelper.pinLight(rawCtx).also { param.args[0] = it }
                    } else {
                        null
                    }
                    val saved = LightContextHelper.pinRedrawManagerContext(param.thisObject, lightCtx)
                    if (saved != null) {
                        param.setObjectExtra(EXTRA_SAVED_MCONTEXT, saved)
                    }
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.getObjectExtra(EXTRA_ACTIVE) != true) return
                    try {
                        val saved = param.getObjectExtra(EXTRA_SAVED_MCONTEXT) as? LightContextHelper.PinnedRedrawContext
                        LightContextHelper.restoreRedrawManagerContext(param.thisObject, saved)
                    } finally {
                        exitIconRedrawCall()
                    }
                }
            }
        }
    }

    private inline fun safeHookAll(
        clazz: Class<*>,
        methodName: String,
        callbackFactory: () -> XC_MethodHook
    ) {
        try {
            XposedBridge.hookAllMethods(clazz, methodName, callbackFactory())
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: hookAll ${clazz.name}.$methodName failed: ${t.message}")
        }
    }

    private fun clearSupportDarkFields(irm: Any?) {
        if (irm == null) return
        try {
            XposedHelpers.setBooleanField(irm, "mIsDarkIconMode", false)
        } catch (_: Throwable) {
        }
        try {
            XposedHelpers.setBooleanField(irm, "mIsSupportDarkIcon", false)
        } catch (_: Throwable) {
        }
        try {
            XposedHelpers.setBooleanField(irm, "mIsSupportDimIcon", false)
        } catch (_: Throwable) {
        }
    }

    private inline fun safeHook(
        clazz: Class<*>,
        methodName: String,
        vararg paramTypes: Class<*>,
        callbackFactory: () -> XC_MethodHook
    ) {
        try {
            XposedHelpers.findAndHookMethod(clazz, methodName, *paramTypes, callbackFactory())
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: hook ${clazz.name}.$methodName failed: ${t.message}")
        }
    }
}
