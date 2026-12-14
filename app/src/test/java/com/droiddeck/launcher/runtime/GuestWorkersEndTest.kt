package com.droiddeck.launcher.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GuestWorkersEndTest {
    private fun record(pid: Int, reason: Int, status: Int, description: String?, importance: Int, pssKb: Long, rssKb: Long) =
        GuestWorkers.ExitRecord(pid, "com.droiddeck.launcher:g10", reason, status, description, importance, pssKb, rssKb)

    @Test
    fun aWorkerKilledByAndroidKeepsItsReasonDescriptionAndMemory() {
        val fields = GuestWorkers.endFields("/usr/bin/gamescope", record(6807, 3, 9, "  lmk  ", 100, 300L * 1024, 900L * 1024))!!
        assertEquals("/usr/bin/gamescope", fields["program"])
        assertEquals(6807, fields["pid"])
        assertEquals("LOW_MEMORY", fields["reason"])
        assertEquals(9, fields["status"])
        assertEquals("lmk", fields["description"])
        assertEquals(100, fields["importance"])
        assertEquals(300L, fields["pssMb"])
        assertEquals(900L, fields["rssMb"])
    }

    @Test
    fun aReasonWithoutDescriptionIsStillNoted() {
        val other = GuestWorkers.endFields("/usr/bin/dbus-run-session", record(30430, 13, 0, "   ", 125, 0, 0))!!
        assertEquals("OTHER", other["reason"])
        assertNull(other["description"])
        val unknown = GuestWorkers.endFields("/usr/bin/bash", record(30431, 0, 0, null, 100, 0, 0))!!
        assertEquals("UNKNOWN", unknown["reason"])
        val signaled = GuestWorkers.endFields("/usr/bin/wine", record(7000, 2, 9, null, 100, 0, 0))!!
        assertEquals("SIGNALED", signaled["reason"])
    }

    @Test
    fun aProgramThatExitedItselfIsNotNoted() {
        assertNull(GuestWorkers.endFields("/usr/bin/gamescope", record(6807, 1, 137, null, 100, 0, 0)))
        assertNull(GuestWorkers.endFields("/usr/bin/gamescope", record(6807, 1, 0, null, 100, 0, 0)))
    }
}
