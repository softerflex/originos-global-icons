package io.github.originos.globalicons

import android.graphics.Bitmap
import android.graphics.Color
import io.github.originos.globalicons.xposed.GlassSnapshotDiskCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GlassSnapshotDiskCacheTest {

    @Test
    fun keysDifferByPackageKindSizeSignatureAndWallpaperId() {
        val k1 = GlassSnapshotDiskCache.buildIconCacheKey("com.exteragram.messenger", true, 117, 117, "sigA", 10)
        val k2 = GlassSnapshotDiskCache.buildIconCacheKey("com.exteragram.messenger", false, 117, 117, "sigA", 10)
        val k3 = GlassSnapshotDiskCache.buildIconCacheKey("com.exteragram.messenger", true, 117, 117, "sigB", 10)
        val k4 = GlassSnapshotDiskCache.buildIconCacheKey("com.exteragram.messenger", true, 117, 117, "sigA", 11)

        assertNotEquals(GlassSnapshotDiskCache.keyToFileName(k1), GlassSnapshotDiskCache.keyToFileName(k2))
        assertNotEquals(GlassSnapshotDiskCache.keyToFileName(k1), GlassSnapshotDiskCache.keyToFileName(k3))
        assertNotEquals(GlassSnapshotDiskCache.keyToFileName(k1), GlassSnapshotDiskCache.keyToFileName(k4))
        assertEquals(GlassSnapshotDiskCache.keyToFileName(k1), GlassSnapshotDiskCache.keyToFileName(k1))
    }

    @Test
    fun folderKeysAreDeterministicAndBounded() {
        val pkgs = listOf("com.exteragram.messenger", "com.zhiliaoapp.musically", "com.android.chrome")
        val f1 = GlassSnapshotDiskCache.buildFolderCacheKey(pkgs, 463, 258, "sigA", 7)
        val f2 = GlassSnapshotDiskCache.buildFolderCacheKey(pkgs, 463, 258, "sigA", 7)
        val f3 = GlassSnapshotDiskCache.buildFolderCacheKey(pkgs, 463, 258, "sigA", 8)
        assertEquals(GlassSnapshotDiskCache.keyToFileName(f1), GlassSnapshotDiskCache.keyToFileName(f2))
        assertNotEquals(GlassSnapshotDiskCache.keyToFileName(f1), GlassSnapshotDiskCache.keyToFileName(f3))
    }

    @Test
    fun saveLoadRoundTripValidatesDimensionsAndPreservesTimestamp() {
        val dir = Files.createTempDirectory("og_snap_test").toFile()
        try {
            val bmp = Bitmap.createBitmap(117, 117, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.argb(255, 80, 120, 180))
            val key = GlassSnapshotDiskCache.buildIconCacheKey("com.exteragram.messenger", true, 117, 117, "sig1", 5)
            val wallTime = 1_700_000_000_000L

            assertTrue(GlassSnapshotDiskCache.saveIfNeeded(dir, key, bmp, wallTime, force = true))

            val loaded = GlassSnapshotDiskCache.load(dir, key, 117, 117)
            assertNotNull(loaded)
            assertEquals(117, loaded!!.bitmap.width)
            assertEquals(117, loaded.bitmap.height)
            assertEquals(wallTime, loaded.capturedWallTimeMs)

            // ±2px tolerance accepted, larger mismatch rejected
            assertNotNull(GlassSnapshotDiskCache.load(dir, key, 118, 116))
            assertNull(GlassSnapshotDiskCache.load(dir, key, 186, 186))

            GlassSnapshotDiskCache.clearAll(dir)
            assertNull(GlassSnapshotDiskCache.load(dir, key, 117, 117))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun pruneIfNeededRemovesOldestEntriesFirst() {
        val dir = Files.createTempDirectory("og_snap_prune").toFile()
        try {
            val oldest = File(dir, "0000000000000001.png").apply { writeBytes(byteArrayOf(1)); setLastModified(1000L) }
            val middle = File(dir, "0000000000000002.png").apply { writeBytes(byteArrayOf(2)); setLastModified(2000L) }
            val newest = File(dir, "0000000000000003.png").apply { writeBytes(byteArrayOf(3)); setLastModified(3000L) }

            GlassSnapshotDiskCache.pruneIfNeeded(dir, maxEntries = 2)

            assertTrue(!oldest.exists())
            assertTrue(middle.exists())
            assertTrue(newest.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
