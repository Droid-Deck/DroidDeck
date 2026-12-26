package com.droiddeck.launcher.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WirelessAdbFixTest {
    @Test fun retriesWhenLivePortChanged() {
        assertTrue(WirelessAdbFix.shouldRetryLivePort(40000, 40001, false, false))
    }

    @Test fun retriesWhenServiceRestartedOnSamePort() {
        assertTrue(WirelessAdbFix.shouldRetryLivePort(40000, 40000, true, false))
    }

    @Test fun keepsCachedFailureWhenPortUnchangedAndNotRestarted() {
        assertFalse(WirelessAdbFix.shouldRetryLivePort(40000, 40000, false, false))
    }

    @Test fun retriesWhenCachedAttemptWasRefusedOnSamePort() {
        assertTrue(WirelessAdbFix.shouldRetryLivePort(40000, 40000, false, true))
    }
}
