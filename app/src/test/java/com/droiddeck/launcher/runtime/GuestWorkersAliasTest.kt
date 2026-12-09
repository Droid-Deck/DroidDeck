package com.droiddeck.launcher.runtime

import org.junit.Assert.assertEquals
import org.junit.Test

class GuestWorkersAliasTest {
    @Test
    fun aSkippedAliasKeyIsReplacedAtOnceAndAnIssuedOneAfterItsTeardown() {
        val first = GuestWorkers.nextSession()
        val saved = first + 2
        GuestWorkers.alias(saved, first)
        assertEquals(first, GuestWorkers.ownerOf(saved))
        GuestWorkers.stopGuests(first)

        val second = GuestWorkers.nextSession()
        GuestWorkers.stopGuests(second)
        val third = GuestWorkers.nextSession()
        assertEquals(saved + 1, third)
        GuestWorkers.alias(saved, third)
        assertEquals(third, GuestWorkers.ownerOf(saved))

        val running = GuestWorkers.nextSession()
        val restored = GuestWorkers.nextSession()
        GuestWorkers.alias(running, restored)
        assertEquals(running, GuestWorkers.ownerOf(running))
        GuestWorkers.stopGuests(running)
        assertEquals(restored, GuestWorkers.ownerOf(running))
    }
}
