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

    @Test fun attemptsAreBoundedUntilAResumeSucceeds() {
        val recovery = SuspendRecovery(maxAttempts = 2, firstDelayMs = 1_000L)
        recovery.failed(0L)
        assertNull(recovery.failed(1_000L))
        assertFalse(recovery.due(1_000_000L))
        recovery.reset()
        assertTrue(recovery.due(0L))
    }
}
