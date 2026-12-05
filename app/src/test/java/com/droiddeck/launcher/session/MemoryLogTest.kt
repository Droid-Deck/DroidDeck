package com.droiddeck.launcher.session

import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class MemoryLogTest {
    @Before fun clear() {
        MemoryLog.stop()
        ShadowLog.clear()
    }

    @After fun reset() {
        MemoryLog.stop()
        SessionState.suspended = false
    }

    @Test fun aRunningSessionLogsMemory() {
        SessionState.suspended = false
        MemoryLog.start()
        val deadline = System.currentTimeMillis() + 5_000
        while (ShadowLog.getLogsForTag("Memory").isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue(ShadowLog.getLogsForTag("Memory").isNotEmpty())
    }

    @Test fun aSuspendedSessionLogsNoMemory() {
        SessionState.suspended = true
        MemoryLog.start()
        Thread.sleep(1_500)
        assertTrue(ShadowLog.getLogsForTag("Memory").map { it.msg }.toString(), ShadowLog.getLogsForTag("Memory").isEmpty())
    }
}
