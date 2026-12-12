package com.droiddeck.launcher.runtime

import org.junit.Assert.assertEquals
import org.junit.Test

class GuestWorkersTest {
    @Test fun cleanExitNamesItsCode() {
        assertEquals("exit 0", workerEndText(0))
        assertEquals("exit 69", workerEndText(69 shl 8))
    }

    @Test fun killedWorkerNamesTheSignal() {
        assertEquals("signal 9", workerEndText(9))
        assertEquals("signal 11", workerEndText(11))
    }

    @Test fun unrecordedEndIsUnknown() {
        assertEquals("unknown", workerEndText(-1))
    }
}
