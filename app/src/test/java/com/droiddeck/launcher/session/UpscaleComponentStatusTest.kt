package com.droiddeck.launcher.session

import com.droiddeck.launcher.files.FileStamp
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpscaleComponentStatusTest {
    @get:Rule val tmp = TemporaryFolder()

    @After fun clearCaches() {
        UpscaleComponent.clearFileCaches()
    }

    private fun status(modifiedMs: Long) = tmp.newFile("status").apply {
        writeText("layer=1\nactive=1\nnpu=0\nbackend_tag=FSR4.1-Lite-GPU\n")
        setLastModified(modifiedMs)
    }

    @Test fun aStatusFromThisLaunchIsLive() {
        val file = status(100_000L)
        assertNotNull(UpscaleComponent.freshStatus(file, launchedMs = 99_000L, nowMs = 101_000L))
        assertNotNull(UpscaleComponent.freshStatus(file, launchedMs = null, nowMs = 101_000L))
    }

    @Test fun thePreviousGamesStatusIsNotLiveAfterTheNextLaunch() {
        val file = status(100_000L)
        assertNull(UpscaleComponent.freshStatus(file, launchedMs = 102_000L, nowMs = 103_000L))
    }

    @Test fun aStatusOlderThanFiveSecondsIsNotLive() {
        val file = status(100_000L)
        assertNull(UpscaleComponent.freshStatus(file, launchedMs = 99_000L, nowMs = 106_000L))
    }

    @Test fun freshStatusAndLaunchScanReuseCachedParsesAndInvalidateOnUpdate() {
        val statusFile = status(100_001L)
        var statusReads = 0
        val first = UpscaleComponent.freshStatus(statusFile, launchedMs = 99_000L, nowMs = 101_000L) { statusReads++ }
        val second = UpscaleComponent.freshStatus(statusFile, launchedMs = 99_000L, nowMs = 102_000L) { statusReads++ }
        assertNotNull(first)
        assertEquals(first, second)
        assertEquals(1, statusReads)

        statusFile.writeText("layer=1\nactive=1\nnpu=1\nbackend_tag=FSR4.1-Lite-NPU\n")
        statusFile.setLastModified(102_500L)
        val updated = UpscaleComponent.freshStatus(statusFile, launchedMs = 99_000L, nowMs = 103_000L) { statusReads++ }
        assertEquals("FSR4.1-Lite-NPU", updated?.backendTag)
        assertEquals(2, statusReads)

        val gameFile = tmp.newFile("game").apply {
            writeText("app=1086940\non=1\n")
            setLastModified(100_001L)
        }
        var gameReads = 0
        val scan1 = UpscaleComponent.launchScanFile(gameFile, nowMs = 101_000L) { gameReads++ }
        val scan2 = UpscaleComponent.launchScanFile(gameFile, nowMs = 102_000L) { gameReads++ }
        assertEquals("1086940", scan1?.appId)
        assertEquals(scan1, scan2)
        assertEquals(1, gameReads)

        gameFile.writeText("app=570\non=1\n")
        gameFile.setLastModified(103_000L)
        val scan3 = UpscaleComponent.launchScanFile(gameFile, nowMs = 104_000L) { gameReads++ }
        assertEquals("570", scan3?.appId)
        assertEquals(2, gameReads)
    }

    @Test fun failedReadsAreNotCached() {
        val statusFile = status(100_000L)
        val gameFile = tmp.newFile("game-unreadable").apply {
            writeText("app=1086940\non=1\n")
            setLastModified(100_000L)
        }
        var statusReads = 0
        var gameReads = 0
        assumeTrue(statusFile.setReadable(false) && !statusFile.canRead())
        try {
            assertNull(UpscaleComponent.freshStatus(statusFile, launchedMs = 99_000L, nowMs = 103_000L) { statusReads++ })
            assertEquals(1, statusReads)
        } finally {
            statusFile.setReadable(true)
        }
        val recovered = UpscaleComponent.freshStatus(statusFile, launchedMs = 99_000L, nowMs = 104_000L) { statusReads++ }
        assertEquals("FSR4.1-Lite-GPU", recovered?.backendTag)
        assertEquals(2, statusReads)
        assumeTrue(gameFile.setReadable(false) && !gameFile.canRead())
        try {
            assertNull(UpscaleComponent.launchScanFile(gameFile, nowMs = 103_000L) { gameReads++ })
            assertEquals(1, gameReads)
        } finally {
            gameFile.setReadable(true)
        }
        val recoveredScan = UpscaleComponent.launchScanFile(gameFile, nowMs = 104_000L) { gameReads++ }
        assertEquals("1086940", recoveredScan?.appId)
        assertEquals(2, gameReads)
    }

    @Test fun aLaunchFileReplacedDuringTheReadGetsTheNewerTimeAndIsNotCached() {
        val gameFile = tmp.newFile("game-replaced").apply {
            writeText("app=570\non=1\n")
            setLastModified(103_000L)
        }
        val newer = FileStamp.read(gameFile)!!
        val older = newer.copy(modifiedNs = 100_000_000_000L)
        var reads = 0
        fun scan(vararg stamps: FileStamp) = stamps.iterator().let { next ->
            UpscaleComponent.launchScanFile(gameFile, nowMs = 110_000L, stampOf = { next.next() }) { reads++ }
        }
        for (settled in listOf(newer, older)) {
            reads = 0
            val replaced = scan(older, newer)
            assertEquals("570", replaced?.appId)
            assertEquals(103_000L, replaced?.timestampMs)
            assertEquals(settled.modifiedMs, scan(settled, settled)?.timestampMs)
            assertEquals(2, reads)
        }
    }

    @Test fun racyMtimeWindowIsNotCached() {
        val racyFile = tmp.newFile("game-racy").apply {
            writeText("app=111\non=1\n")
            setLastModified(200_000L)
        }
        val racy1 = UpscaleComponent.launchScanFile(racyFile, nowMs = 200_010L)
        assertEquals("111", racy1?.appId)
        racyFile.writeText("app=222\non=1\n")
        racyFile.setLastModified(200_000L)
        val racy2 = UpscaleComponent.launchScanFile(racyFile, nowMs = 200_060L)
        assertEquals("222", racy2?.appId)
    }

    private fun wholeSeconds(file: File): FileStamp? = FileStamp.read(file)?.let {
        it.copy(modifiedNs = Math.floorDiv(it.modifiedNs, 1_000_000_000L) * 1_000_000_000L)
    }

    @Test fun sameSizeEditsAreSeenWhenFileTimesAreWholeSeconds() {
        val gameFile = tmp.newFile("game-coarse").apply {
            writeText("app=111\non=1\n")
            setLastModified(200_100L)
        }
        assertEquals("111", UpscaleComponent.launchScanFile(gameFile, nowMs = 200_300L, stampOf = ::wholeSeconds)?.appId)
        gameFile.writeText("app=222\non=1\n")
        gameFile.setLastModified(200_600L)
        assertEquals("222", UpscaleComponent.launchScanFile(gameFile, nowMs = 200_900L, stampOf = ::wholeSeconds)?.appId)
        assertEquals("222", UpscaleComponent.launchScanFile(gameFile, nowMs = 205_000L, stampOf = ::wholeSeconds)?.appId)

        val statusFile = status(200_100L)
        fun tag(nowMs: Long) =
            UpscaleComponent.freshStatus(statusFile, launchedMs = 199_000L, nowMs = nowMs, stampOf = ::wholeSeconds)?.backendTag
        assertEquals("FSR4.1-Lite-GPU", tag(200_300L))
        statusFile.writeText(statusFile.readText().replace("Lite-GPU", "Lite-NPU"))
        statusFile.setLastModified(200_600L)
        assertEquals("FSR4.1-Lite-NPU", tag(200_900L))
    }
}
