package com.droiddeck.launcher.session

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpscaleComponentStatusTest {
    @get:Rule val tmp = TemporaryFolder()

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
}
