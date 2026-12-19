package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SuspendRecoveryTest {
    @Test fun theFirstAttemptIsDueAtOnceAndLaterOnesBackOff() {
        val recovery = SuspendRecovery(maxAttempts = 3, firstDelayMs = 1_000L)
        assertTrue(recovery.due(0L))
        assertEquals(1_000L, recovery.failed(0L))
        assertFalse(recovery.due(999L))
        assertTrue(recovery.due(1_000L))
        assertEquals(2_000L, recovery.failed(1_000L))
        assertFalse(recovery.due(2_999L))
        assertTrue(recovery.due(3_000L))
    }

    // The service's loop, through the same calls SessionService makes: resumeSession asks request() (explicit
    // for ACTION_RESUME and launch requests, automatic for XR visibility and the queued-launch poll), every
    // policy pass asks holds(), and a failed resume schedules the next pass from failed().
    private class Service(val recovery: SuspendRecovery = SuspendRecovery()) {
        var now = 0L
        var suspended = true
        var counterWritable = false
        var resumes = 0
        var resumeRequested = false
        val scheduled = sortedSetOf<Long>()

        fun resumeSession(explicit: Boolean) {
            if (recovery.request(explicit, now) && suspended) resumeRequested = true
            pass()
        }

        fun pass() {
            if (!suspended || recovery.holds(true, now)) return
            resumes++
            resumeRequested = false
            if (counterWritable) {
                suspended = false
                recovery.reset()
                scheduled.clear()
            } else {
                recovery.failed(now)?.let { scheduled += now + it }
            }
        }

        // Only a scheduled retry or a queued-launch poll runs a pass; time with neither runs nothing.
        fun runUntil(end: Long, pollMs: Long? = null) {
            while (true) {
                val nextPoll = pollMs?.let { now - now % it + it } ?: Long.MAX_VALUE
                val next = minOf(nextPoll, scheduled.firstOrNull() ?: Long.MAX_VALUE)
                if (next > end) break
                now = next
                if (scheduled.remove(next)) pass() else resumeSession(explicit = false)
            }
            now = end
        }
    }

    @Test fun queuedLaunchPollsCannotExceedTheRetryBudget() {
        val service = Service()
        service.pass()
        service.runUntil(600_000L, pollMs = 250L)
        assertEquals(5, service.resumes)
        assertTrue(service.suspended)
        // the overlay stays idle, so its Resume action (an explicit resume) is available and starts over
        assertFalse(service.resumeRequested)
        service.counterWritable = true
        service.resumeSession(explicit = true)
        assertFalse(service.suspended)
    }

    @Test fun xrVisibilityDuringRecoveryWaitsForTheScheduledRetry() {
        val service = Service()
        service.pass()
        service.now = 1_000L
        service.resumeSession(explicit = false)
        assertEquals(1, service.resumes)
        assertFalse(service.resumeRequested)
        service.runUntil(5_000L)
        assertEquals(2, service.resumes)
    }

    @Test fun aScheduledRetryResumesOnceTheCountCanBeWrittenWithoutAnotherEvent() {
        val service = Service()
        service.pass()
        assertEquals(1, service.resumes)
        assertEquals(listOf(5_000L), service.scheduled.toList())
        service.counterWritable = true
        service.runUntil(4_999L)
        assertTrue(service.suspended)
        service.runUntil(5_000L)
        assertFalse(service.suspended)
        assertEquals(2, service.resumes)
    }

    @Test fun nothingResumesWithoutAScheduledRetryOrAnEvent() {
        val service = Service()
        service.pass()
        service.scheduled.clear()
        service.counterWritable = true
        service.runUntil(600_000L)
        assertTrue(service.suspended)
        assertEquals(1, service.resumes)
    }

    @Test fun attemptsAreBoundedUntilAResumeSucceeds() {
        val recovery = SuspendRecovery(maxAttempts = 2, firstDelayMs = 1_000L)
        recovery.failed(0L)
        assertNull(recovery.failed(1_000L))
        assertFalse(recovery.due(1_000_000L))
        recovery.reset()
        assertTrue(recovery.due(0L))
    }
}
