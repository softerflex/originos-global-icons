package io.github.originos.globalicons.xposed

import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage
import io.github.originos.globalicons.config.PrefsKeys

class GlobalIconsEntry : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        val packageName = lpparam.packageName ?: return

        if (packageName == PrefsKeys.MODULE_PACKAGE) {
            hookSelfStatus(lpparam)
            return
        }

        if (!SCOPE_PACKAGES.contains(packageName)) {
            return
        }

        ConfigReader.init()
        DarkModeHooks.install(lpparam)

        if (packageName == LAUNCHER_PACKAGE) {
            val symbols = LauncherSymbolResolver.resolve(lpparam)
            val hwGlass = LiquidGlassViewHooks.isHardwareLiquidGlassSupported()
            IconBitmapHooks.install(lpparam, symbols)
            LiquidGlassViewHooks.install(lpparam, symbols)
            LauncherCacheHooks.install(lpparam, symbols)
            val cfg = ConfigReader.snapshot
            XposedBridge.log(
                "$TAG: [UniversalCompat] pkg=$packageName ${symbols.summaryString()} " +
                    "hwGlass=$hwGlass prefsReadable=${ConfigReader.isPrefsReadable()} " +
                    "mode=${cfg.mode} enabled=${cfg.enabled}"
            )
        } else {
            IconBitmapHooks.install(lpparam, null)
            if (packageName == SYSTEMUI_PACKAGE) {
                WallpaperBlurHooks.install(lpparam)
            }
        }
    }

    private fun hookSelfStatus(lpparam: XC_LoadPackage.LoadPackageParam) {
        try {
            val statusClass = lpparam.classLoader.loadClass(XposedStatus::class.java.name)
            XposedBridge.hookAllMethods(
                statusClass,
                "isModuleActive",
                XC_MethodReplacement.returnConstant(true)
            )
            XposedBridge.hookAllMethods(
                statusClass,
                "getXposedApiVersion",
                XC_MethodReplacement.returnConstant(XposedBridge.getXposedVersion())
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: failed to hook XposedStatus: ${t.message}")
        }
    }

    companion object {
        private const val TAG = "OGIcons"
        private const val LAUNCHER_PACKAGE = "com.bbk.launcher2"
        private const val SYSTEMUI_PACKAGE = "com.android.systemui"

        val SCOPE_PACKAGES: Set<String> = setOf(
            "com.bbk.launcher2",
            "com.android.systemui",
            "com.vivo.recents",
            "com.vivo.upslide",
            "com.android.settings",
            "com.bbk.theme",
            "com.bbk.lite.theme",
            "com.vivo.smartmultiwindow"
        )
    }
}
