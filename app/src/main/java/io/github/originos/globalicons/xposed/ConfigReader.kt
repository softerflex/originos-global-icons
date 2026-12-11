package io.github.originos.globalicons.xposed

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import io.github.originos.globalicons.config.ModuleConfig
import io.github.originos.globalicons.config.PrefsKeys
import java.util.concurrent.atomic.AtomicBoolean

object ConfigReader {
    private const val TAG = "OGIcons"
    private const val RELOAD_THROTTLE_MS = 250L

    @Volatile
    var snapshot: ModuleConfig = ModuleConfig.DEFAULT
        private set

    private var prefs: XSharedPreferences? = null
    private val initialized = AtomicBoolean(false)
    private val receiverRegistered = AtomicBoolean(false)

    @Volatile
    private var lastCheckUptimeMs: Long = 0L

    private val lock = Any()

    fun init() {
        if (!initialized.compareAndSet(false, true)) return
        try {
            val xPrefs = XSharedPreferences(PrefsKeys.MODULE_PACKAGE, PrefsKeys.PREFS_NAME)
            try {
                xPrefs.makeWorldReadable()
            } catch (_: Throwable) {
            }
            xPrefs.reload()
            prefs = xPrefs
            snapshot = ModuleConfig.fromPreferences(xPrefs).normalized()
            lastCheckUptimeMs = SystemClock.uptimeMillis()
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: ConfigReader init failed, using default config: ${t.message}")
            snapshot = ModuleConfig.DEFAULT
        }
    }

    fun getSnapshot(context: Context? = null): ModuleConfig {
        if (!initialized.get()) {
            init()
        }
        if (context != null) {
            ensureReceiverRegistered(context)
        }
        maybeReloadThrottled()
        return snapshot
    }

    fun isPrefsReadable(): Boolean {
        return try {
            prefs?.file?.canRead() == true
        } catch (_: Throwable) {
            false
        }
    }

    fun forceReload(): ModuleConfig {
        if (!initialized.get()) {
            init()
            return snapshot
        }
        synchronized(lock) {
            try {
                val xPrefs = prefs ?: XSharedPreferences(PrefsKeys.MODULE_PACKAGE, PrefsKeys.PREFS_NAME).also {
                    prefs = it
                }
                xPrefs.reload()
                snapshot = ModuleConfig.fromPreferences(xPrefs).normalized()
                lastCheckUptimeMs = SystemClock.uptimeMillis()
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: ConfigReader forceReload failed: ${t.message}")
            }
        }
        return snapshot
    }

    private fun maybeReloadThrottled() {
        val now = SystemClock.uptimeMillis()
        if (now - lastCheckUptimeMs < RELOAD_THROTTLE_MS) {
            return
        }
        synchronized(lock) {
            val innerNow = SystemClock.uptimeMillis()
            if (innerNow - lastCheckUptimeMs < RELOAD_THROTTLE_MS) {
                return
            }
            lastCheckUptimeMs = innerNow
            try {
                val xPrefs = prefs ?: return
                if (xPrefs.hasFileChanged()) {
                    xPrefs.reload()
                    snapshot = ModuleConfig.fromPreferences(xPrefs).normalized()
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun ensureReceiverRegistered(context: Context) {
        if (receiverRegistered.get()) return
        val appCtx = context.applicationContext ?: context
        if (!receiverRegistered.compareAndSet(false, true)) return

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action == PrefsKeys.ACTION_CONFIG_CHANGED) {
                    forceReload()
                }
            }
        }
        try {
            val filter = IntentFilter(PrefsKeys.ACTION_CONFIG_CHANGED)
            appCtx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } catch (_: Throwable) {
            // Restricted or transient contexts may disallow registerReceiver; polling fallback remains active.
            receiverRegistered.set(false)
        }
    }
}
