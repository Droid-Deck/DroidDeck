package com.droiddeck.launcher.session

import com.droiddeck.launcher.files.FileStamp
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

        File(tmpDir, "unrelated.sock").writeText("x")
        tmpDir.setLastModified(1_007_000L)
        assertTrue(OverlayShown.checkAt(tmp.root, nowMs = 1_012_000L, onDirScan = { dirScans++ }, onFileRead = { fileReads++ }))
        assertEquals(2, dirScans)
        assertEquals(1, fileReads)

        f.writeText("no_display\n")
        f.setLastModified(1_008_000L)
        assertFalse(OverlayShown.checkAt(tmp.root, nowMs = 1_013_000L, onDirScan = { dirScans++ }, onFileRead = { fileReads++ }))
        assertEquals(2, dirScans)
        assertEquals(2, fileReads)

        f.delete()
        tmpDir.setLastModified(1_009_000L)
        assertFalse(OverlayShown.checkAt(tmp.root, nowMs = 1_014_000L, onDirScan = { dirScans++ }, onFileRead = { fileReads++ }))
        assertEquals(3, dirScans)
        assertEquals(2, fileReads)
    }

    @Test fun failedReadOrDirListIsNotCachedAndRetriesOnRecovery() {
        val tmpDir = File(tmp.root, "tmp").apply { mkdirs() }
        val f = config("mangohud.abcdefgh", "preset=3\n", 1_000_000L)
        tmpDir.setLastModified(1_000_000L)

        if (f.setReadable(false, false) && !f.canRead()) {
            try {
                assertFalse(OverlayShown.checkAt(tmp.root, nowMs = 1_005_000L))
            } finally {
                f.setReadable(true, false)
            }
            assertTrue(OverlayShown.checkAt(tmp.root, nowMs = 1_006_000L))
        }

        OverlayShown.clearCache()
        if (tmpDir.setReadable(false, false) && tmpDir.listFiles() == null) {
            try {
                assertFalse(OverlayShown.checkAt(tmp.root, nowMs = 1_007_000L))
            } finally {
                tmpDir.setReadable(true, false)
            }
            assertTrue(OverlayShown.checkAt(tmp.root, nowMs = 1_008_000L))
        }
    }

    @Test fun unstableWindowReadIsNotCachedAcrossLaterStableRead() {
        val tmpDir = File(tmp.root, "tmp").apply { mkdirs() }
        val f = config("mangohud.abcdefgh", "no_display\n", 2_000_001L)
        tmpDir.setLastModified(1_000_000L)

        assertFalse(OverlayShown.checkAt(tmp.root, nowMs = 2_000_010L))

        f.writeText("preset=300\n")
        f.setLastModified(2_000_001L)
        assertTrue(OverlayShown.checkAt(tmp.root, nowMs = 2_000_060L))

        var fileReads = 0
        assertTrue(OverlayShown.checkAt(tmp.root, nowMs = 2_000_070L, onFileRead = { fileReads++ }))
        assertEquals(0, fileReads)
    }

    @Test fun sameSizeEditIsSeenWhenFileTimesAreWholeSeconds() {
        val wholeSeconds: (File) -> FileStamp? = { file ->
            FileStamp.read(file)?.let { it.copy(modifiedNs = Math.floorDiv(it.modifiedNs, 1_000_000_000L) * 1_000_000_000L) }
        }
        val f = config("mangohud.abcdefgh", "no_display\n", 2_000_100L)
        File(tmp.root, "tmp").setLastModified(1_000_000L)
        assertFalse(OverlayShown.checkAt(tmp.root, nowMs = 2_000_300L, stampOf = wholeSeconds))

        f.writeText("preset=300\n")
        f.setLastModified(2_000_600L)
        assertTrue(OverlayShown.checkAt(tmp.root, nowMs = 2_000_900L, stampOf = wholeSeconds))
        assertTrue(OverlayShown.checkAt(tmp.root, nowMs = 2_005_000L, stampOf = wholeSeconds))
    }
}
