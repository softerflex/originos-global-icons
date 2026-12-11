package io.github.originos.globalicons.xposed

import android.app.AndroidAppHelper
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.sqlite.SQLiteDatabase
import android.os.Handler
import android.os.Looper
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import io.github.originos.globalicons.config.ModuleConfig
import io.github.originos.globalicons.config.PrefsKeys
import io.github.originos.globalicons.xposed.LauncherSymbolResolver.LauncherSymbols
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

object LauncherCacheHooks {
    private const val TAG = "OGIcons"
    private const val PREF_CACHE_STATE = "og_icons_cache_state"
    private const val KEY_LAST_CONFIG_SIG = "last_config_sig"
    private const val RENDERER_SIG_VERSION = "v8_universal_os7_resolver"
    private val SAFE_TABLE_NAME = Regex("[A-Za-z0-9_]+")

    @Volatile
    private var cacheInstanceRef: WeakReference<Any>? = null

    @Volatile
    private var symbolsRef: LauncherSymbols? = null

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

    fun install(lpparam: XC_LoadPackage.LoadPackageParam, symbols: LauncherSymbols? = null) {
        val cl = lpparam.classLoader
        symbolsRef = symbols

        hookEarlyAppLifecycle(cl)
        hookIconManagerInit(cl)
        hookIconCache(cl, symbols)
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

    private fun hookIconCache(cl: ClassLoader, symbols: LauncherSymbols?) {
        val cacheClass = symbols?.iconCacheClass
        if (cacheClass == null) {
            XposedBridge.log("$TAG: IconCache class not resolved in com.bbk.launcher2")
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
            XposedBridge.log("$TAG: hook IconCache constructors failed: ${t.message}")
        }

        symbols.iconCacheGetInstanceMethod?.let { getInstMethod ->
            try {
                XposedBridge.hookMethod(
                    getInstMethod,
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
                XposedBridge.log("$TAG: hook IconCache.getInstance failed: ${t.message}")
            }
        }

        symbols.iconCacheClearMemoryMethod?.let { clearMemMethod ->
            try {
                XposedBridge.hookMethod(
                    clearMemMethod,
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
                XposedBridge.log("$TAG: hook IconCache.clearMemory failed: ${t.message}")
            }
        }

        // Prevent stale cached icon BLOBs from launcher.db if config changed before first DB clear finishes
        symbols.iconCacheGetBlobMethod?.let { getBlobMethod ->
            try {
                XposedBridge.hookMethod(
                    getBlobMethod,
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
                XposedBridge.log("$TAG: hook IconCache.getBlob failed: ${t.message}")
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
            (symbolsRef?.iconCacheContextField?.get(cacheInstance) as? Context)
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
                    val dbCleared = clearMemoryAndDbCaches(appCtx, cl)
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
        return "$RENDERER_SIG_VERSION|${config.refreshNonce}|${config.enabled}|${config.mode.name}|" +
            "${config.palettePreset.name}|${config.liquidGlassTint.name}|" +
            "${config.customBackColor}|${config.customForeColor}|$excluded"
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
                val dbCleared = clearMemoryAndDbCaches(appContext, cl)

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
        for (holderField in symbolsRef?.aarHolderFields.orEmpty()) {
            try {
                holderField.get(null)?.let { targets.add(it) }
            } catch (_: Throwable) {
            }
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

    private fun clearMemoryAndDbCaches(appCtx: Context, cl: ClassLoader): Boolean {
        val symbols = symbolsRef
        var cacheObj = cacheInstanceRef?.get()
        if (cacheObj == null && symbols != null) {
            cacheObj = try {
                symbols.iconCacheGetInstanceMethod?.invoke(null)
            } catch (_: Throwable) {
                null
            } ?: try {
                symbols.iconCacheStaticField?.get(null)
            } catch (_: Throwable) {
                null
            }
        }

        if (cacheObj != null) {
            try {
                symbols?.iconCacheClearMemoryMethod?.invoke(cacheObj, true)
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: IconCache.clearMemory(true) failed: ${t.message}")
            }
            try {
                symbols?.iconCacheClearDbMethod?.invoke(cacheObj)
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: IconCache.clearDb() failed: ${t.message}")
            }
        }
        IconBitmapHooks.clearDynamicClockCache(cl)

        return clearLauncherDbIconBlobs(appCtx)
    }

    /**
     * Opens Launcher's own `launcher.db` directly inside the `com.bbk.launcher2` process via
     * standard `android.database.sqlite.SQLiteDatabase`, clearing all `location_*` icon BLOBs
     * without relying on obfuscated SQL helpers or an external `sqlite3` binary.
     */
    private fun clearLauncherDbIconBlobs(appCtx: Context): Boolean {
        val candidates = LinkedHashMap<String, File>()
        fun addCandidate(file: File?) {
            if (file == null || !file.exists() || !file.canWrite()) return
            val key = try {
                file.canonicalPath
            } catch (_: Throwable) {
                file.absolutePath
            }
            candidates[key] = file
        }

        try {
            addCandidate(appCtx.createDeviceProtectedStorageContext().getDatabasePath("launcher.db"))
        } catch (_: Throwable) {
        }
        try {
            addCandidate(appCtx.getDatabasePath("launcher.db"))
        } catch (_: Throwable) {
        }

        if (candidates.isEmpty()) {
            return false
        }

        var clearedAny = false
        for (dbFile in candidates.values) {
            var db: SQLiteDatabase? = null
            try {
                db = SQLiteDatabase.openDatabase(
                    dbFile.path,
                    null,
                    SQLiteDatabase.OPEN_READWRITE
                )
                try {
                    db.rawQuery("PRAGMA busy_timeout=2000;", null)?.close()
                } catch (_: Throwable) {
                }

                val tablesWithIcon = LinkedHashSet<String>()
                db.rawQuery(
                    "SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'location_%';",
                    null
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        val name = cursor.getString(0)
                        if (!name.isNullOrBlank() && SAFE_TABLE_NAME.matches(name)) {
                            var hasIconCol = false
                            db.rawQuery("PRAGMA table_info(\"$name\");", null).use { colCursor ->
                                while (colCursor.moveToNext()) {
                                    if ("icon".equals(colCursor.getString(1), ignoreCase = true)) {
                                        hasIconCol = true
                                        break
                                    }
                                }
                            }
                            if (hasIconCol) {
                                tablesWithIcon.add(name)
                            }
                        }
                    }
                }

                if (tablesWithIcon.isNotEmpty()) {
                    db.beginTransactionNonExclusive()
                    try {
                        for (table in tablesWithIcon) {
                            db.execSQL("UPDATE \"$table\" SET icon = NULL WHERE icon IS NOT NULL")
                        }
                        db.setTransactionSuccessful()
                    } finally {
                        db.endTransaction()
                    }
                }
                clearedAny = true
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: direct SQLiteDatabase clear on ${dbFile.path} failed: ${t.message}")
            } finally {
                try {
                    db?.close()
                } catch (_: Throwable) {
                }
            }
        }
        return clearedAny
    }

    private fun triggerWorkspaceReload(appContext: Context, @Suppress("UNUSED_PARAMETER") cl: ClassLoader) {
        val symbols = symbolsRef
        if (symbols?.moodCubeGetInstanceMethod != null && symbols.moodCubeReloadMethod != null) {
            try {
                val mgr = symbols.moodCubeGetInstanceMethod.invoke(null)
                if (mgr != null) {
                    symbols.moodCubeReloadMethod.invoke(mgr, true, true, "GlobalIcons")
                    return
                }
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: MoodCube workspace reload failed, falling back: ${t.message}")
            }
        }

        if (symbols?.launcherLoadMgrGetInstanceMethod != null && symbols.launcherLoadMgrReloadMethod != null) {
            try {
                val loadMgr = symbols.launcherLoadMgrGetInstanceMethod.invoke(null, appContext)
                if (loadMgr != null) {
                    symbols.launcherLoadMgrReloadMethod.invoke(loadMgr, "GlobalIcons")
                }
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: LauncherLoadManager reload failed: ${t.message}")
            }
        }
    }
}
