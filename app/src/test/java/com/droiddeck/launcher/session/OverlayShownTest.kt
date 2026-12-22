package com.droiddeck.launcher.session

import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OverlayShownTest {
    @get:Rule val tmp = TemporaryFolder()

    @After fun clearCache() {
        OverlayShown.clearCache()
    }

    private fun config(name: String, text: String, modified: Long) =
        File(tmp.root, "tmp").apply { mkdirs() }.resolve(name).apply { writeText(text); setLastModified(modified) }

    @Test fun noConfigIsHidden() {
        assertFalse(OverlayShown.check(tmp.root))
    }

    @Test fun mangohudConfigFollowsNoDisplay() {
        val f = config("mangohud.abcdefgh", "no_display\n", 1_000_000L)
        assertFalse(OverlayShown.check(tmp.root))
        f.writeText("preset=3\n")
        assertTrue(OverlayShown.check(tmp.root))
    }

    @Test fun steamSessionConfigFollowsNoDisplay() {
        val f = config("droiddeck-mangohud.conf", "no_display\n", 1_000_000L)
        assertFalse(OverlayShown.check(tmp.root))
        f.writeText("preset=3\n")
        assertTrue(OverlayShown.check(tmp.root))
    }

    @Test fun newestConfigWins() {
        config("mangohud.abcdefgh", "no_display\n", 1_000_000L)
        config("droiddeck-mangohud.conf", "preset=3\n", 2_000_000L)
        assertTrue(OverlayShown.check(tmp.root))
        config("mangohud.abcdefgh", "no_display\n", 3_000_000L)
        assertFalse(OverlayShown.check(tmp.root))
    }

    @Test fun steadyStateSkipsDirectoryScanAndFileRead() {
        val tmpDir = File(tmp.root, "tmp").apply { mkdirs() }
        val f = config("mangohud.abcdefgh", "preset=3\n", 1_000_000L)
        tmpDir.setLastModified(1_000_000L)

        var dirScans = 0
        var fileReads = 0
        assertTrue(OverlayShown.checkAt(tmp.root, nowMs = 1_005_000L, onDirScan = { dirScans++ }, onFileRead = { fileReads++ }))
        assertTrue(OverlayShown.checkAt(tmp.root, nowMs = 1_006_000L, onDirScan = { dirScans++ }, onFileRead = { fileReads++ }))
        assertEquals(1, dirScans)
        assertEquals(1, fileReads)

        // Unrelated file churn in /tmp rescans directory but skips rereading unchanged config.
        File(tmpDir, "unrelated.sock").writeText("x")
        tmpDir.setLastModified(1_007_000L)
        assertTrue(OverlayShown.checkAt(tmp.root, nowMs = 1_012_000L, onDirScan = { dirScans++ }, onFileRead = { fileReads++ }))
        assertEquals(2, dirScans)
        assertEquals(1, fileReads)

        // In-place config edit skips directory rescan and rereads config.
        f.writeText("no_display\n")
        f.setLastModified(1_008_000L)
        assertFalse(OverlayShown.checkAt(tmp.root, nowMs = 1_013_000L, onDirScan = { dirScans++ }, onFileRead = { fileReads++ }))
        assertEquals(2, dirScans)
        assertEquals(2, fileReads)

        // Deleting the config invalidates the cached result.
        f.delete()
        tmpDir.setLastModified(1_009_000L)
        assertFalse(OverlayShown.checkAt(tmp.root, nowMs = 1_014_000L, onDirScan = { dirScans++ }, onFileRead = { fileReads++ }))
        assertEquals(3, dirScans)
        assertEquals(2, fileReads)
    }
}
