package io.github.originos.globalicons.xposed

import android.app.AndroidAppHelper
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import io.github.originos.globalicons.config.ModuleConfig
import io.github.originos.globalicons.config.PrefsKeys
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

object LauncherCacheHooks {
    private const val TAG = "OGIcons"
    private const val CACHE_CLASS = "u3.f"
    private const val PREF_CACHE_STATE = "og_icons_cache_state"
    private const val KEY_LAST_CONFIG_SIG = "last_config_sig"
    private const val RENDERER_SIG_VERSION = "v7_sys_translucent_tonal_recess"
    private val SAFE_TABLE_NAME = Regex("[A-Za-z0-9_]+")

    @Volatile
    private var cacheInstanceRef: WeakReference<Any>? = null

    private val receiverRegistered = AtomicBoolean(false)
    private val coldStartSyncInFlight = AtomicBoolean(false)
    @Volatile
    private var pendingColdStartSync = true
    @Volatile
    private var dbSyncComplete = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val refreshExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "OGIcons-CacheRefresh").apply { isDaemon = true }
    }

    fun install(lpparam: XC_LoadPackage.LoadPackageParam) {
        val cl = lpparam.classLoader

        hookEarlyAppLifecycle(cl)
        hookIconManagerInit(cl)
        hookIconCache(cl)
    }

    private fun hookEarlyAppLifecycle(cl: ClassLoader) {
        val appMainClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.LauncherApplicationMain",
            cl
        )
        if (appMainClass != null) {
            try {
                XposedHelpers.findAndHookMethod(
                    appMainClass,
                    "onCreate",
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val app = param.thisObject as? Context ?: return
                            onLauncherContextAvailable(app, cl)
                        }
                    }
                )
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: hook LauncherApplicationMain.onCreate failed: ${t.message}")
            }
        }

        try {
            XposedHelpers.findAndHookMethod(
                Application::class.java,
                "onCreate",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val app = param.thisObject as? Context ?: return
                        if (app.packageName == "com.bbk.launcher2") {
                            onLauncherContextAvailable(app, cl)
                        }
                    }
                }
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: hook Application.onCreate failed: ${t.message}")
        }
    }

    private fun hookIconManagerInit(cl: ClassLoader) {
        val iconManagerClass = XposedHelpers.findClassIfExists(
            "com.bbk.launcher2.icon.data.iconcache.IconManager",
            cl
        ) ?: return

        try {
            XposedBridge.hookAllConstructors(
                iconManagerClass,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val ctx = AndroidAppHelper.currentApplication() ?: return
                        onLauncherContextAvailable(ctx, cl)
                    }
                }
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: hook IconManager constructors failed: ${t.message}")
        }
    }

    private fun hookIconCache(cl: ClassLoader) {
        val cacheClass = XposedHelpers.findClassIfExists(CACHE_CLASS, cl)
        if (cacheClass == null) {
            XposedBridge.log("$TAG: $CACHE_CLASS not found in com.bbk.launcher2")
            return
        }

        try {
            XposedBridge.hookAllConstructors(
                cacheClass,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val instance = param.thisObject ?: return
                        cacheInstanceRef = WeakReference(instance)
                        val ctx = resolveContext(instance)
                        if (ctx != null) {
                            onLauncherContextAvailable(ctx, cl)
                        }
                    }
                }
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: hook $CACHE_CLASS constructors failed: ${t.message}")
        }

        try {
            XposedHelpers.findAndHookMethod(
                cacheClass,
                "X",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val instance = param.result ?: return
                        cacheInstanceRef = WeakReference(instance)
                        val ctx = resolveContext(instance)
                        if (ctx != null) {
                            onLauncherContextAvailable(ctx, cl)
                        }
                    }
                }
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: hook $CACHE_CLASS.X() failed: ${t.message}")
        }

        try {
            XposedHelpers.findAndHookMethod(
                cacheClass,
                "w",
                Boolean::class.javaPrimitiveType!!,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val instance = param.thisObject ?: return
                        cacheInstanceRef = WeakReference(instance)
                        val ctx = resolveContext(instance)
                        if (ctx != null) {
                            onLauncherContextAvailable(ctx, cl)
                        }
                    }
                }
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: hook $CACHE_CLASS.w(boolean) failed: ${t.message}")
        }

        // Prevent stale cached icon BLOBs from launcher.db if config changed before first DB clear finishes
        val iconKeyClass = XposedHelpers.findClassIfExists("u6.a", cl)
        val cacheEntryClass = XposedHelpers.findClassIfExists("i6.a", cl)
        if (iconKeyClass != null && cacheEntryClass != null) {
            try {
                XposedHelpers.findAndHookMethod(
                    cacheClass,
                    "w0",
                    iconKeyClass,
                    cacheEntryClass,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val instance = param.thisObject
                            if (instance != null) {
                                cacheInstanceRef = WeakReference(instance)
                            }
                            if (!dbSyncComplete) {
                                val ctx = instance?.let { resolveContext(it) }
                                    ?: AndroidAppHelper.currentApplication()
                                val config = ConfigReader.getSnapshot(ctx)
                                if (ctx != null && pendingColdStartSync) {
                                    checkColdStartConfigSync(ctx.applicationContext ?: ctx, cl)
                                }
                                if (config.enabled) {
                                    param.result = null
                                }
                            }
                        }
                    }
                )
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: hook $CACHE_CLASS.w0 failed: ${t.message}")
            }
        }
    }

    private fun onLauncherContextAvailable(context: Context, cl: ClassLoader) {
        val appCtx = context.applicationContext ?: context
        ensureReceiverRegistered(appCtx, cl)
        checkColdStartConfigSync(appCtx, cl)
    }

    private fun resolveContext(cacheInstance: Any): Context? {
        return try {
            (XposedHelpers.getObjectField(cacheInstance, "d") as? Context)
                ?: AndroidAppHelper.currentApplication()
        } catch (_: Throwable) {
            AndroidAppHelper.currentApplication()
        }
    }

    private fun ensureReceiverRegistered(appCtx: Context, cl: ClassLoader) {
        if (receiverRegistered.get()) return
        if (!receiverRegistered.compareAndSet(false, true)) return

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                if (action == PrefsKeys.ACTION_REFRESH_ICONS || action == PrefsKeys.ACTION_CONFIG_CHANGED) {
                    ConfigReader.forceReload()
                    LiquidGlassViewHooks.refreshAllAttachedViews(cl)
                    if (action == PrefsKeys.ACTION_REFRESH_ICONS) {
                        triggerInProcessRefresh(appCtx, cl)
                    }
                }
            }
        }

        try {
            val filter = IntentFilter().apply {
                addAction(PrefsKeys.ACTION_REFRESH_ICONS)
                addAction(PrefsKeys.ACTION_CONFIG_CHANGED)
            }
            appCtx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } catch (t: Throwable) {
            receiverRegistered.set(false)
            XposedBridge.log("$TAG: LauncherCacheHooks registerReceiver failed: ${t.message}")
        }
    }

    private fun checkColdStartConfigSync(appCtx: Context, cl: ClassLoader) {
        if (!pendingColdStartSync) return
        if (!coldStartSyncInFlight.compareAndSet(false, true)) return
        refreshExecutor.execute {
            try {
                val config = ConfigReader.getSnapshot(appCtx)
                val sig = buildConfigSignature(config)
                val prefs = appCtx.getSharedPreferences(PREF_CACHE_STATE, Context.MODE_PRIVATE)
                val lastSig = prefs.getString(KEY_LAST_CONFIG_SIG, null)
                if (lastSig == sig) {
                    pendingColdStartSync = false
                    dbSyncComplete = true
                } else {
                    val dbCleared = clearMemoryAndDbCaches(cl)
                    if (dbCleared) {
                        prefs.edit().putString(KEY_LAST_CONFIG_SIG, sig).apply()
                        pendingColdStartSync = false
                        dbSyncComplete = true
                    }
                }
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: checkColdStartConfigSync failed: ${t.message}")
            } finally {
                coldStartSyncInFlight.set(false)
            }
        }
    }

    private fun buildConfigSignature(config: ModuleConfig): String {
        val excluded = config.excludedPackages.sorted().joinToString(",")
        return "$RENDERER_SIG_VERSION|${config.enabled}|${config.mode.name}|${config.palettePreset.name}|" +
            "${config.liquidGlassTint.name}|${config.customBackColor}|${config.customForeColor}|$excluded"
    }

    private fun triggerInProcessRefresh(appContext: Context, cl: ClassLoader) {
        refreshExecutor.execute {
            dbSyncComplete = false
            try {
                MonochromeRenderer.clearSimpleRoleCache()
                LiquidGlassRenderer.clearInsetCaches()
                IconBitmapHooks.clearDynamicClockCache(cl)
                reInitFrameworkIconRedrawManger(appContext, cl)
                reInitAarIconRedrawManagers(cl)
                val dbCleared = clearMemoryAndDbCaches(cl)

                val config = ConfigReader.getSnapshot(appContext)
                if (dbCleared) {
                    appContext.getSharedPreferences(PREF_CACHE_STATE, Context.MODE_PRIVATE)
                        .edit()
                        .putString(KEY_LAST_CONFIG_SIG, buildConfigSignature(config))
                        .apply()
                    pendingColdStartSync = false
                } else {
                    pendingColdStartSync = true
                }
            } finally {
                dbSyncComplete = !pendingColdStartSync
            }

            mainHandler.post {
                LiquidGlassViewHooks.refreshAllAttachedViews(cl)
                triggerWorkspaceReload(appContext, cl)
            }
        }
    }

    private fun reInitFrameworkIconRedrawManger(appContext: Context, cl: ClassLoader) {
        try {
            val irmClass = XposedHelpers.findClassIfExists("com.vivo.content.IconRedrawManger", cl)
            if (irmClass != null) {
                val irm = XposedHelpers.callStaticMethod(irmClass, "getInstance", appContext)
                if (irm != null) {
                    XposedHelpers.callMethod(irm, "reInitExternalCall", appContext)
                }
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: IconRedrawManger.reInitExternalCall failed: ${t.message}")
        }
    }

    private fun reInitAarIconRedrawManagers(cl: ClassLoader) {
        val aarClass = XposedHelpers.findClassIfExists(
            "com.example.iconredrawmanager.IconRedrawManager",
            cl
        ) ?: return

        val targets = LinkedHashSet<Any>()
        try {
            val flClass = XposedHelpers.findClassIfExists("f4.l", cl)
            if (flClass != null) {
                XposedHelpers.getStaticObjectField(flClass, "c")?.let { targets.add(it) }
            }
        } catch (_: Throwable) {
        }
        try {
            val imClass = XposedHelpers.findClassIfExists(
                "com.bbk.launcher2.icon.data.iconcache.IconManager",
                cl
            )
            if (imClass != null) {
                val im = XposedHelpers.callStaticMethod(imClass, "getInstance")
                if (im != null) {
                    XposedHelpers.getObjectField(
                        im,
                        "mExploreExquisiteHotseatIconRedrawManager"
                    )?.let { targets.add(it) }
                }
            }
        } catch (_: Throwable) {
        }
        try {
            val n1aClass = XposedHelpers.findClassIfExists("n1.a", cl)
            if (n1aClass != null) {
                XposedHelpers.getStaticObjectField(n1aClass, "e")?.let { targets.add(it) }
            }
        } catch (_: Throwable) {
        }

        if (targets.isEmpty()) return

        val slock = try {
            XposedHelpers.getStaticObjectField(aarClass, "SLOCK")
        } catch (_: Throwable) {
            null
        }
        for (mgr in targets) {
            try {
                if (slock != null) {
                    synchronized(slock) {
                        reInitSingleAarManager(mgr)
                    }
                } else {
                    reInitSingleAarManager(mgr)
                }
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: IconRedrawManager reInit failed: ${t.message}")
            }
        }
    }

    private fun reInitSingleAarManager(mgr: Any) {
        try {
            XposedHelpers.setBooleanField(mgr, "mIsDarkIconMode", false)
        } catch (_: Throwable) {
        }
        XposedHelpers.callMethod(mgr, "clearInit")
        XposedHelpers.callMethod(mgr, "init")
    }

    private fun clearMemoryAndDbCaches(cl: ClassLoader): Boolean {
        var cacheObj = cacheInstanceRef?.get()
        if (cacheObj == null) {
            val cacheClass = XposedHelpers.findClassIfExists(CACHE_CLASS, cl)
            if (cacheClass != null) {
                cacheObj = try {
                    XposedHelpers.callStaticMethod(cacheClass, "X")
                } catch (_: Throwable) {
                    null
                } ?: try {
                    XposedHelpers.getStaticObjectField(cacheClass, "l")
                } catch (_: Throwable) {
                    null
                }
            }
        }

        if (cacheObj != null) {
            try {
                XposedHelpers.callMethod(cacheObj, "w", true)
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: $CACHE_CLASS.w(true) failed: ${t.message}")
            }
            try {
                XposedHelpers.callMethod(cacheObj, "C")
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: $CACHE_CLASS.C() failed: ${t.message}")
            }
        }
        IconBitmapHooks.clearDynamicClockCache(cl)

        return clearLauncherDbIconBlobs(cl)
    }

    private fun clearLauncherDbIconBlobs(cl: ClassLoader): Boolean {
        return try {
            val f4dClass = XposedHelpers.findClassIfExists("f4.d", cl) ?: return false
            val env = XposedHelpers.callStaticMethod(f4dClass, "r") ?: return false
            val providerReady = (XposedHelpers.callMethod(env, "W1") as? Boolean) ?: false
            if (!providerReady) return false

            val tables = LinkedHashSet<String>()
            (XposedHelpers.callMethod(env, "R5") as? Iterable<*>)?.forEach { entry ->
                if (entry is String && SAFE_TABLE_NAME.matches(entry)) {
                    tables.add(entry)
                }
            }
            (XposedHelpers.callMethod(env, "Gb") as? String)?.let { primary ->
                if (SAFE_TABLE_NAME.matches(primary)) {
                    tables.add(primary)
                }
            }

            for (table in tables) {
                try {
                    XposedHelpers.callMethod(
                        env,
                        "U3",
                        "UPDATE $table SET icon = NULL WHERE itemType = 0 OR itemType = 30 OR itemType = 31"
                    )
                } catch (t: Throwable) {
                    XposedBridge.log("$TAG: clear DB icon BLOBs on $table failed: ${t.message}")
                }
            }
            true
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: clearLauncherDbIconBlobs failed: ${t.message}")
            false
        }
    }

    private fun triggerWorkspaceReload(appContext: Context, cl: ClassLoader) {
        try {
            val moodCubeClass = XposedHelpers.findClassIfExists("u9.h", cl)
            if (moodCubeClass != null) {
                val mgr = XposedHelpers.callStaticMethod(moodCubeClass, "R1")
                if (mgr != null) {
                    XposedHelpers.callMethod(mgr, "m", true, true, "GlobalIcons")
                    return
                }
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: u9.h.m workspace reload failed, falling back: ${t.message}")
        }

        try {
            val loadMgrClass = XposedHelpers.findClassIfExists(
                "com.bbk.launcher2.data.loading.LauncherLoadManager",
                cl
            )
            if (loadMgrClass != null) {
                val loadMgr = XposedHelpers.callStaticMethod(loadMgrClass, "n1", appContext)
                if (loadMgr != null) {
                    XposedHelpers.callMethod(loadMgr, "R1", "GlobalIcons")
                }
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: LauncherLoadManager.R1 reload failed: ${t.message}")
        }
    }
}
