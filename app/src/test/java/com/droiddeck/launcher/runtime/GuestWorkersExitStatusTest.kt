package com.droiddeck.launcher.runtime

import android.app.ApplicationExitInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GuestWorkersExitStatusTest {
    @Test
    fun anEmptyProcessKillWithoutAStatusWaitsForTheZygotesRecord() {
        assertNull(GuestWorkers.waitStatus(ApplicationExitInfo.REASON_OTHER, 0))
        assertNull(GuestWorkers.waitStatus(ApplicationExitInfo.REASON_UNKNOWN, 0))
        assertNull(GuestWorkers.waitStatus(ApplicationExitInfo.REASON_LOW_MEMORY, 0))
    }

    @Test
    fun anOwnExitGivesItsCodeAndAKillItsSignal() {
        assertEquals(7 shl 8, GuestWorkers.waitStatus(ApplicationExitInfo.REASON_EXIT_SELF, 7))
        assertEquals(0, GuestWorkers.waitStatus(ApplicationExitInfo.REASON_EXIT_SELF, 0))
        assertEquals(9, GuestWorkers.waitStatus(ApplicationExitInfo.REASON_LOW_MEMORY, 9))
        assertEquals(6, GuestWorkers.waitStatus(ApplicationExitInfo.REASON_CRASH_NATIVE, 6))
    }

    @Test
    fun anEndNamesItsCodeOrSignal() {
        assertEquals("exit 0", GuestWorkers.endCode(0, false))
        assertEquals("exit 69", GuestWorkers.endCode(69 shl 8, false))
        assertEquals("signal 9", GuestWorkers.endCode(9, false))
        assertEquals("signal 11", GuestWorkers.endCode(11, false))
        assertEquals("status unknown", GuestWorkers.endCode(-1, false))
    }

    @Test
    fun anAssumedKillIsNotReportedAsARecordedSignal() {
        assertEquals("killed, no signal recorded", GuestWorkers.endCode(9, true))
        assertEquals("status unknown", GuestWorkers.endCode(-1, true))
    }
}
