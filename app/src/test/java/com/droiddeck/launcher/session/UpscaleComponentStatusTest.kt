package com.droiddeck.launcher.session

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
        val statusFile = status(100_000L)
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
            setLastModified(100_000L)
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
}
