package com.droiddeck.launcher.stores.download

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ResumeRetryTest {
    private var saved = 0L
    private var tries = 0
    private var stopped = false

    private fun run(attempt: () -> Unit) = ResumeRetry.run({ stopped }, { saved }, {}, longArrayOf(1L, 1L), {}, attempt)

    @Test fun continuesUntilTheFileIsWhole() {
        run {
            saved += 10
            if (++tries < 6) throw IOException("reset")
        }
        assertEquals(6, tries)
    }

    @Test fun givesUpWhenNothingMoreArrives() {
        assertThrows(IOException::class.java) { run { tries++; throw IOException("unreachable") } }
        assertEquals(3, tries)
    }

    @Test fun aRefusalIsNotRepeated() {
        assertThrows(IllegalStateException::class.java) { run { tries++; throw IllegalStateException("HTTP 403") } }
        assertEquals(1, tries)
    }

    @Test fun cancellingStopsIt() {
        run { tries++; stopped = true; throw IOException("reset") }
        assertEquals(1, tries)
    }

    @Test fun cancellingDuringTheWaitStartsNoOtherAttempt() {
        ResumeRetry.run({ stopped }, { saved }, {}, longArrayOf(1L, 1L), { stopped = true }) { tries++; throw IOException("reset") }
        assertEquals(1, tries)
    }

    @Test fun nothingStartsOnceCancelled() {
        stopped = true
        run { tries++ }
        assertEquals(0, tries)
    }
}
