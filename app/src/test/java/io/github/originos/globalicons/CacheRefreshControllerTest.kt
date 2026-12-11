package io.github.originos.globalicons

import io.github.originos.globalicons.ui.CacheRefreshController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CacheRefreshControllerTest {

    @Test
    fun buildClearLauncherDbSqlCoversKnownLocationTables() {
        val sql = CacheRefreshController.buildClearLauncherDbSql()

        assertTrue(sql.startsWith("PRAGMA busy_timeout=2000;"))
        for (table in listOf(
            "location_jan",
            "location_feb",
            "location_jan_drawer",
            "location_feb_drawer",
            "location_simple"
        )) {
            assertTrue(
                "Expected SQL to clear table $table, got: $sql",
                sql.contains("UPDATE $table SET icon=NULL WHERE icon IS NOT NULL;")
            )
        }
    }

    @Test
    fun buildClearLauncherDbSqlFiltersUnsafeTableNamesAndDeduplicates() {
        val sql = CacheRefreshController.buildClearLauncherDbSql(
            listOf(
                " location_jan ",
                "location_jan",
                "location_feb; DROP TABLE users;--",
                "location_invalid-name",
                "location with space",
                "\"location_quoted\"",
                "",
                "   ",
                "location_custom_2"
            )
        )

        assertEquals(
            "PRAGMA busy_timeout=2000;" +
                " UPDATE location_jan SET icon=NULL WHERE icon IS NOT NULL;" +
                " UPDATE location_custom_2 SET icon=NULL WHERE icon IS NOT NULL;",
            sql
        )
    }

    @Test
    fun buildClearLauncherDbSqlReturnsEmptyWhenAllTableNamesAreUnsafe() {
        val sql = CacheRefreshController.buildClearLauncherDbSql(
            listOf("", "   ", "bad;table", "bad-table", "bad'table")
        )
        assertEquals("", sql)
    }

    @Test
    fun buildRootCleanupCommandIncludesDynamicSqliteMasterDiscoveryAndSafeSanitization() {
        val cmd = CacheRefreshController.buildRootCleanupCommand()

        assertTrue(cmd.contains("rm -f /data/bbkcore/thirdDarkIcon/*.png"))
        assertTrue(cmd.contains("/data/user_de/0/com.bbk.launcher2/databases/launcher.db"))
        assertTrue(cmd.contains("/data/user/0/com.bbk.launcher2/databases/launcher.db"))
        assertTrue(cmd.contains("SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'location_%';"))
        assertTrue(cmd.contains("case \"\$t\" in ''|*[!A-Za-z0-9_]*) continue ;; esac;"))
        assertTrue(cmd.contains("PRAGMA busy_timeout=2000;"))
        assertTrue(cmd.contains("UPDATE location_jan SET icon=NULL WHERE icon IS NOT NULL;"))
        assertTrue(cmd.contains("UPDATE location_feb_drawer SET icon=NULL WHERE icon IS NOT NULL;"))
        assertTrue(cmd.contains("am force-stop com.bbk.launcher2"))
        assertTrue(cmd.contains("am force-stop com.vivo.recents"))
        assertFalse(cmd.contains("DROP TABLE"))
    }
}
