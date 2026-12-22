package com.droiddeck.launcher.ui

import com.droiddeck.launcher.ui.DeviceReservation.Action
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DeviceReservationTest {
    private val task = JSONObject().put("claim", "a").put("until", 500)
    private fun read(policy: JSONObject = JSONObject(), now: Long = 100, boot: Int = 1) =
        DeviceReservation(boot, now, policy, task)

    @Test fun takeoverAndReleaseNeverRestoreRevokedTask() {
        val mine = read(read().changed(Action.RESERVE))
        assertTrue(mine.personal)
        assertNull(mine.agent)
        val free = read(mine.changed(Action.RELEASE))
        assertFalse(free.personal)
        assertNull(free.agent)
    }

    @Test fun handoffCanBeCancelledOrCompleted() {
        val request = read().changed(Action.REQUEST)
        val pending = read(request)
        assertTrue(pending.pending)
        assertFalse(read(pending.changed(Action.CANCEL)).pending)
        assertTrue(read(request, now = 500).personal)
        assertTrue(DeviceReservation(1, 101, request, null).personal)
    }

    @Test fun timerAndVisibilityAreIndependent() {
        val mine = read(read().changed(Action.RESERVE, 15))
        assertEquals(1000L, mine.deadline)
        assertEquals(2800L, read(mine.changed(Action.EXTEND)).deadline)
        val hidden = mine.changed(Action.HIDE)
        assertEquals(400L, read(hidden).display()!!.getLong("hidden"))
        assertTrue(read(hidden, now = 400).personal)
        assertFalse(read(hidden, boot = 2).personal)
        assertTrue(read(mine.changed(Action.ALLOW), boot = 2).blocked)
    }
}
