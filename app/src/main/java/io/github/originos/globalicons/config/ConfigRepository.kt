package io.github.originos.globalicons.config

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences

object ConfigRepository {

    @Suppress("DEPRECATION")
    @SuppressLint("WorldReadableFiles")
    fun openPreferences(context: Context): SharedPreferences {
        return try {
            context.getSharedPreferences(PrefsKeys.PREFS_NAME, Context.MODE_WORLD_READABLE)
        } catch (_: SecurityException) {
            context.getSharedPreferences(PrefsKeys.PREFS_NAME, Context.MODE_PRIVATE)
        }
    }

    fun isWorldReadableAvailable(context: Context): Boolean {
        return try {
            @Suppress("DEPRECATION")
            context.getSharedPreferences(PrefsKeys.PREFS_NAME, Context.MODE_WORLD_READABLE)
            true
        } catch (_: SecurityException) {
            false
        }
    }

    fun load(context: Context): ModuleConfig {
        val prefs = openPreferences(context.applicationContext ?: context)
        return ModuleConfig.fromPreferences(prefs)
    }

    fun save(
        context: Context,
        config: ModuleConfig,
        notifyChanged: Boolean = true
    ): ModuleConfig {
        val appContext = context.applicationContext ?: context
        val prefs = openPreferences(appContext)
        val currentVersion = prefs.getLong(PrefsKeys.KEY_CONFIG_VERSION, 0L)
        val normalized = config.normalized()
        val nextVersion = maxOf(currentVersion, normalized.configVersion) + 1L
        val persisted = normalized.copy(configVersion = nextVersion)

        prefs.edit()
            .putBoolean(PrefsKeys.KEY_ENABLED, persisted.enabled)
            .putString(PrefsKeys.KEY_ICON_MODE, persisted.mode.name)
            .putString(PrefsKeys.KEY_PALETTE_PRESET, persisted.palettePreset.name)
            .putString(PrefsKeys.KEY_LIQUID_GLASS_TINT, persisted.liquidGlassTint.name)
            .putInt(PrefsKeys.KEY_CUSTOM_BACK_COLOR, persisted.customBackColor)
            .putInt(PrefsKeys.KEY_CUSTOM_FORE_COLOR, persisted.customForeColor)
            .putStringSet(PrefsKeys.KEY_EXCLUDED_PACKAGES, HashSet(persisted.excludedPackages))
            .putBoolean(PrefsKeys.KEY_HOME_WALLPAPER_BLUR_ENABLED, persisted.homeWallpaperBlurEnabled)
            .putInt(PrefsKeys.KEY_HOME_WALLPAPER_BLUR_INTENSITY, persisted.homeWallpaperBlurIntensity)
            .putLong(PrefsKeys.KEY_REFRESH_NONCE, persisted.refreshNonce)
            .putLong(PrefsKeys.KEY_CONFIG_VERSION, persisted.configVersion)
            .commit()

        if (notifyChanged) {
            sendConfigChangedBroadcast(appContext)
        }
        return persisted
    }

    fun setEnabled(context: Context, enabled: Boolean): ModuleConfig {
        val current = load(context)
        return save(context, current.copy(enabled = enabled))
    }

    fun setIconMode(context: Context, mode: IconMode): ModuleConfig {
        val current = load(context)
        return save(context, current.copy(mode = mode))
    }

    fun setPalettePreset(context: Context, preset: PalettePreset): ModuleConfig {
        val current = load(context)
        return save(context, current.copy(palettePreset = preset))
    }

    fun setLiquidGlassTint(context: Context, tint: LiquidGlassTint): ModuleConfig {
        val current = load(context)
        return save(context, current.copy(liquidGlassTint = tint))
    }

    fun setCustomColors(context: Context, backColor: Int, foreColor: Int): ModuleConfig {
        val current = load(context)
        return save(
            context,
            current.copy(
                customBackColor = ModuleConfig.ensureOpaqueAlpha(backColor),
                customForeColor = ModuleConfig.ensureOpaqueAlpha(foreColor)
            )
        )
    }

    fun setPackageExcluded(context: Context, packageName: String, excluded: Boolean): ModuleConfig {
        val trimmed = packageName.trim()
        if (trimmed.isEmpty()) return load(context)
        val current = load(context)
        val updated = current.excludedPackages.toMutableSet()
        if (excluded) {
            updated.add(trimmed)
        } else {
            updated.remove(trimmed)
        }
        return save(context, current.copy(excludedPackages = updated))
    }

    fun setExcludedPackages(context: Context, packages: Set<String>): ModuleConfig {
        val current = load(context)
        return save(context, current.copy(excludedPackages = packages))
    }

    fun clearExcludedPackages(context: Context): ModuleConfig {
        val current = load(context)
        return save(context, current.copy(excludedPackages = emptySet()))
    }

    fun setHomeWallpaperBlur(
        context: Context,
        enabled: Boolean,
        intensity: Int,
        notifyWallpaper: Boolean = true
    ): ModuleConfig {
        val clamped = intensity.coerceIn(0, 100)
        val current = load(context)
        val saved = save(
            context = context,
            config = current.copy(
                homeWallpaperBlurEnabled = enabled,
                homeWallpaperBlurIntensity = clamped
            ),
            notifyChanged = false
        )
        if (notifyWallpaper) {
            sendWallpaperBlurBroadcast(context, enabled, clamped)
        }
        return saved
    }

    fun bumpRefreshNonce(context: Context): ModuleConfig {
        val current = load(context)
        return save(context, current.copy(refreshNonce = current.refreshNonce + 1L))
    }

    /**
     * Migrates settings saved under MODE_PRIVATE before LSPosed activation into the
     * Xposed MODE_WORLD_READABLE preferences file as soon as world-readable prefs become active.
     */
    @Suppress("DEPRECATION")
    @SuppressLint("WorldReadableFiles")
    fun ensureWorldReadableSynced(context: Context): Boolean {
        val appContext = context.applicationContext ?: context
        if (!isWorldReadableAvailable(appContext)) return false
        return try {
            val wrPrefs = appContext.getSharedPreferences(PrefsKeys.PREFS_NAME, Context.MODE_WORLD_READABLE)
            if (wrPrefs.contains(PrefsKeys.KEY_CONFIG_VERSION)) {
                return true
            }
            val privatePrefs = appContext.getSharedPreferences(PrefsKeys.PREFS_NAME, Context.MODE_PRIVATE)
            val initialConfig = if (privatePrefs.contains(PrefsKeys.KEY_CONFIG_VERSION) ||
                privatePrefs.contains(PrefsKeys.KEY_ICON_MODE) ||
                privatePrefs.contains(PrefsKeys.KEY_ENABLED)
            ) {
                ModuleConfig.fromPreferences(privatePrefs)
            } else {
                ModuleConfig.DEFAULT
            }
            save(appContext, initialConfig, notifyChanged = true)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun sendWallpaperBlurBroadcast(context: Context, enabled: Boolean, intensity: Int) {
        val intent = Intent(PrefsKeys.ACTION_WALLPAPER_BLUR_CHANGED).apply {
            putExtra(PrefsKeys.EXTRA_BLUR_ENABLED, enabled)
            putExtra(PrefsKeys.EXTRA_BLUR_INTENSITY, intensity.coerceIn(0, 100))
        }
        try {
            context.sendBroadcast(intent)
        } catch (_: Throwable) {
        }
    }

    fun sendConfigChangedBroadcast(context: Context) {
        val intent = Intent(PrefsKeys.ACTION_CONFIG_CHANGED)
        try {
            context.sendBroadcast(intent)
        } catch (_: Throwable) {
        }
    }

    fun sendRefreshIconsBroadcast(context: Context) {
        val intent = Intent(PrefsKeys.ACTION_REFRESH_ICONS)
        try {
            context.sendBroadcast(intent)
        } catch (_: Throwable) {
        }
    }
}
