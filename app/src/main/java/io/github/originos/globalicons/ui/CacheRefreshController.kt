package io.github.originos.globalicons.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.annotation.VisibleForTesting
import io.github.originos.globalicons.R
import io.github.originos.globalicons.config.ConfigRepository
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object CacheRefreshController {

    private const val LAUNCHER_DB_PATH =
        "/data/user_de/0/com.bbk.launcher2/databases/launcher.db"
    private const val LAUNCHER_CE_DB_PATH =
        "/data/user/0/com.bbk.launcher2/databases/launcher.db"

    private val SAFE_TABLE_NAME_REGEX = Regex("^[A-Za-z0-9_]+$")

    @VisibleForTesting
    internal val KNOWN_LAUNCHER_ICON_TABLES = listOf(
        "location_jan",
        "location_feb",
        "location_jan_drawer",
        "location_feb_drawer",
        "location_simple"
    )

    @VisibleForTesting
    internal fun buildClearLauncherDbSql(
        tables: Collection<String> = KNOWN_LAUNCHER_ICON_TABLES
    ): String {
        val sanitizedTables = tables
            .map { it.trim() }
            .filter { SAFE_TABLE_NAME_REGEX.matches(it) }
            .distinct()
        if (sanitizedTables.isEmpty()) {
            return ""
        }
        return buildString {
            append("PRAGMA busy_timeout=2000;")
            for (table in sanitizedTables) {
                append(" UPDATE ")
                append(table)
                append(" SET icon=NULL WHERE icon IS NOT NULL;")
            }
        }
    }

    @VisibleForTesting
    internal fun buildRootCleanupCommand(
        tables: Collection<String> = KNOWN_LAUNCHER_ICON_TABLES
    ): String {
        val knownSql = buildClearLauncherDbSql(tables)
        val knownSqlStep = if (knownSql.isNotEmpty()) {
            "\"\$SQLITE_BIN\" \"\$DB_PATH\" '$knownSql' >/dev/null 2>&1 || true; "
        } else {
            ""
        }
        return "rm -f /data/bbkcore/thirdDarkIcon/*.png; " +
            "SQLITE_BIN=\$(command -v sqlite3 2>/dev/null || true); " +
            "if [ -z \"\$SQLITE_BIN\" ] && [ -x /system/bin/sqlite3 ]; then SQLITE_BIN=/system/bin/sqlite3; fi; " +
            "if [ -z \"\$SQLITE_BIN\" ] && [ -x /system/xbin/sqlite3 ]; then SQLITE_BIN=/system/xbin/sqlite3; fi; " +
            "if [ -n \"\$SQLITE_BIN\" ]; then " +
            "for DB_PATH in $LAUNCHER_DB_PATH $LAUNCHER_CE_DB_PATH; do " +
            "if [ -f \"\$DB_PATH\" ]; then " +
            knownSqlStep +
            "LOCATION_TABLES=\$(\"\$SQLITE_BIN\" \"\$DB_PATH\" \"SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'location_%';\" 2>/dev/null || true); " +
            "for t in \$LOCATION_TABLES; do " +
            "case \"\$t\" in ''|*[!A-Za-z0-9_]*) continue ;; esac; " +
            "\"\$SQLITE_BIN\" \"\$DB_PATH\" \"PRAGMA busy_timeout=2000; UPDATE \\\"\$t\\\" SET icon=NULL WHERE icon IS NOT NULL;\" >/dev/null 2>&1 || true; " +
            "done; " +
            "fi; " +
            "done; " +
            "fi; " +
            "am force-stop com.bbk.launcher2; " +
            "am force-stop com.vivo.recents"
    }

    private val ROOT_CLEANUP_COMMAND = buildRootCleanupCommand()
    private const val ROOT_TIMEOUT_SECONDS = 8L

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    data class RefreshResult(
        val broadcastsSent: Boolean,
        val rootGranted: Boolean,
        val darkCacheCleared: Boolean,
        val processesStopped: Boolean,
        val message: String
    )

    fun refreshCache(context: Context, onComplete: (RefreshResult) -> Unit) {
        val appContext = context.applicationContext ?: context
        ConfigRepository.bumpRefreshNonce(appContext)
        ConfigRepository.sendConfigChangedBroadcast(appContext)
        ConfigRepository.sendRefreshIconsBroadcast(appContext)

        executor.execute {
            val rootSuccess = executeRootCleanup()
            val result = if (rootSuccess) {
                RefreshResult(
                    broadcastsSent = true,
                    rootGranted = true,
                    darkCacheCleared = true,
                    processesStopped = true,
                    message = appContext.getString(R.string.cache_refresh_root_success)
                )
            } else {
                RefreshResult(
                    broadcastsSent = true,
                    rootGranted = false,
                    darkCacheCleared = false,
                    processesStopped = false,
                    message = appContext.getString(R.string.cache_refresh_no_root)
                )
            }
            mainHandler.post { onComplete(result) }
        }
    }

    private fun executeRootCleanup(): Boolean {
        var process: Process? = null
        return try {
            process = ProcessBuilder("su", "-c", ROOT_CLEANUP_COMMAND)
                .redirectErrorStream(true)
                .start()
            process.outputStream.close()
            val finished = process.waitFor(ROOT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                false
            } else {
                process.exitValue() == 0
            }
        } catch (_: Throwable) {
            try {
                process?.destroyForcibly()
            } catch (_: Throwable) {
            }
            false
        }
    }
}
