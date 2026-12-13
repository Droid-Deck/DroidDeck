package com.droiddeck.launcher.runtime

import org.junit.Assert.assertEquals
import org.junit.Test

class GuestWorkersTest {
    @Test fun cleanExitNamesItsCode() {
        assertEquals("exit 0", workerEndText(WorkerEnd(0)))
        assertEquals("exit 69", workerEndText(WorkerEnd(69 shl 8)))
    }

    @Test fun killedWorkerNamesTheSignal() {
        assertEquals("signal 9", workerEndText(WorkerEnd(9)))
        assertEquals("signal 11", workerEndText(WorkerEnd(11)))
    }

    @Test fun assumedKillIsNotReportedAsARecordedSignal() {
        val end = WorkerEnd(9, unrecordedReason = 3)
        assertEquals(9, end.status)
        assertEquals("killed, no signal recorded (exit reason 3)", workerEndText(end))
    }

    @Test fun unrecordedEndIsUnknown() {
        assertEquals("unknown", workerEndText(WorkerEnd(-1)))
    }
}
