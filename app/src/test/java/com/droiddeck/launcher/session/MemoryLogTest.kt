package com.droiddeck.launcher.session

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class MemoryLogTest {
    @After fun reset() {
        MemoryLog.stop()
        SessionState.suspended = false
    }

    @Test fun samplingFollowsSuspendAndResume() {
        val samples = AtomicInteger()
        val tickFinished = Semaphore(0)
        val advance = Semaphore(0)
        fun assertSamplesAfterTick(expected: Int) {
            assertTrue("Memory logger didn't finish its tick", tickFinished.tryAcquire(5, TimeUnit.SECONDS))
            assertEquals(expected, samples.get())
        }

        SessionState.suspended = true
        MemoryLog.start(sample = { samples.incrementAndGet() }, awaitNextTick = {
            tickFinished.release()
            advance.acquire()
        })
        assertSamplesAfterTick(0)

        SessionState.suspended = false
        advance.release()
        assertSamplesAfterTick(1)

        SessionState.suspended = true
        advance.release()
        assertSamplesAfterTick(1)

        SessionState.suspended = false
        advance.release()
        assertSamplesAfterTick(2)
    }
}
