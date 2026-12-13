package io.github.originos.globalicons.xposed

import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Lightweight disk-backed LRU cache for live hardware GPU `PixelCopy` Liquid Glass snapshots
 * inside Launcher's own `cacheDir`.
 *
 * Ensures that even when `com.bbk.launcher2` is killed/restarted by LMK during a prolonged stay
 * in memory-heavy apps (e.g. Telegram, TikTok), the very first swipe-home transition frame still
 * receives the real pixel-exact hardware Liquid Glass snapshot instead of falling back to a
 * synthetic software card.
 */
object GlassSnapshotDiskCache {
    private const val DIR_NAME = "og_glass_snaps_v1"
    private const val MAX_ENTRIES = 48
    private const val MIN_WRITE_INTERVAL_MS = 20_000L
    private const val WALLPAPER_ID_REFRESH_MS = 2_000L

    data class LoadedDiskSnapshot(
        val bitmap: Bitmap,
        val capturedWallTimeMs: Long
    )

    private val lastWrittenUptimeMs = ConcurrentHashMap<String, Long>()

    @Volatile
    private var cachedWallpaperId: Int = Int.MIN_VALUE

    @Volatile
    private var cachedWallpaperIdAtMs: Long = 0L

    fun resolveCacheDir(ctx: Context): File? {
        return try {
            val base = ctx.cacheDir ?: return null
            val dir = File(base, DIR_NAME)
            if (!dir.exists()) {
                dir.mkdirs()
            }
            if (dir.isDirectory && dir.canWrite()) dir else null
        } catch (_: Throwable) {
            null
        }
    }

    fun readWallpaperId(ctx: Context): Int {
        val now = SystemClock.uptimeMillis()
        val prev = cachedWallpaperId
        if (prev != Int.MIN_VALUE && (now - cachedWallpaperIdAtMs) in 0L until WALLPAPER_ID_REFRESH_MS) {
            return prev
        }
        val id = try {
            val wm = WallpaperManager.getInstance(ctx)
            wm.getWallpaperId(WallpaperManager.FLAG_SYSTEM)
        } catch (_: Throwable) {
            -1
        }
        cachedWallpaperId = id
        cachedWallpaperIdAtMs = now
        return id
    }

    fun buildIconCacheKey(
        packageName: String,
        isFolderClickIcon: Boolean,
        width: Int,
        height: Int,
        configSignature: String,
        wallpaperId: Int
    ): String {
        val kind = if (isFolderClickIcon) "fc" else "ws"
        return "icon|$packageName|$kind|${width}x${height}|$wallpaperId|$configSignature"
    }

    fun buildFolderCacheKey(
        childPackages: List<String>,
        width: Int,
        height: Int,
        configSignature: String,
        wallpaperId: Int
    ): String {
        val joined = childPackages.take(6).joinToString(",")
        return "folder|$joined|${width}x${height}|$wallpaperId|$configSignature"
    }

    internal fun keyToFileName(key: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        val hex = StringBuilder(16)
        for (i in 0 until 8) {
            val v = digest[i].toInt() and 0xFF
            hex.append(HEX_CHARS[v ushr 4])
            hex.append(HEX_CHARS[v and 0x0F])
        }
        return "$hex.png"
    }

    fun saveIfNeeded(
        cacheDir: File,
        key: String,
        bitmap: Bitmap,
        wallTimeMs: Long,
        force: Boolean = false
    ): Boolean {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return false
        val fileName = keyToFileName(key)
        val target = File(cacheDir, fileName)
        val nowUptime = SystemClock.uptimeMillis()
        if (!force && target.exists()) {
            val prevWrite = lastWrittenUptimeMs[fileName]
            if (prevWrite != null && (nowUptime - prevWrite) in 0L until MIN_WRITE_INTERVAL_MS) {
                return false
            }
        }
        return try {
            if (!cacheDir.exists()) {
                cacheDir.mkdirs()
            }
            val tmp = File(cacheDir, "$fileName.tmp")
            FileOutputStream(tmp).use { out ->
                val ok = bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                if (!ok) {
                    tmp.delete()
                    return false
                }
            }
            if (wallTimeMs > 0L) {
                tmp.setLastModified(wallTimeMs)
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            if (wallTimeMs > 0L) {
                target.setLastModified(wallTimeMs)
            }
            lastWrittenUptimeMs[fileName] = nowUptime
            pruneIfNeeded(cacheDir, MAX_ENTRIES)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun load(
        cacheDir: File,
        key: String,
        expectedWidth: Int,
        expectedHeight: Int,
        sizeTolerancePx: Int = 2
    ): LoadedDiskSnapshot? {
        if (expectedWidth <= 0 || expectedHeight <= 0) return null
        val target = File(cacheDir, keyToFileName(key))
        if (!target.exists() || !target.canRead() || target.length() <= 0L) return null
        return try {
            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inMutable = false
            }
            val bmp = BitmapFactory.decodeFile(target.absolutePath, opts) ?: return null
            if (bmp.isRecycled ||
                abs(bmp.width - expectedWidth) > sizeTolerancePx ||
                abs(bmp.height - expectedHeight) > sizeTolerancePx
            ) {
                bmp.recycle()
                return null
            }
            LoadedDiskSnapshot(
                bitmap = bmp,
                capturedWallTimeMs = target.lastModified()
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun clearAll(cacheDir: File?) {
        lastWrittenUptimeMs.clear()
        if (cacheDir == null || !cacheDir.isDirectory) return
        try {
            cacheDir.listFiles()?.forEach { f ->
                if (f.isFile && (f.name.endsWith(".png") || f.name.endsWith(".tmp"))) {
                    f.delete()
                }
            }
        } catch (_: Throwable) {
        }
    }

    internal fun pruneIfNeeded(cacheDir: File, maxEntries: Int) {
        val files = cacheDir.listFiles { f -> f.isFile && f.name.endsWith(".png") } ?: return
        if (files.size <= maxEntries) return
        files.sortBy { it.lastModified() }
        val toDelete = files.size - maxEntries
        for (i in 0 until toDelete) {
            val f = files[i]
            lastWrittenUptimeMs.remove(f.name)
            f.delete()
        }
    }

    private const val HEX_CHARS = "0123456789abcdef"
}
