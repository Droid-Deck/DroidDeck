package com.droiddeck.launcher.session

import org.junit.Assert.*
import org.junit.Test

class SteamCompatibilityTest {
    @Test fun reportsKeepDifferentResultsAndDoNotImplyAMacTest() {
        val items = SteamCompatibility.parse(sequenceOf(
            "100\tGame\tA\t2026-09\tgreat",
            "100\tGame\tB\t2026-12\truns\tMenu only",
            "invalid",
        ))
        val game = items.getValue(100L)
        assertNull(game.mac)
        assertEquals(listOf("runs", "great"), game.reports.map { it.grade })
        assertEquals("Menu only", game.reports.first().note)
        assertEquals(MacEvidence.ARMADA, items.getValue(1332010L).mac)
        assertEquals(MacEvidence.ODIN, items.getValue(1091500L).mac)
        assertFalse(items.containsKey(1196590L))
    }

    @Test fun visitsAreSeparateEvenWhenTheSameGameRunsAgain() {
        val visits = SteamVisits()
        visits.observe(11L, "One", 10)
        visits.observe(11L, "One", 20)
        visits.observe(12L, "Two", 30)
        visits.observe(null, null, 40)
        visits.observe(11L, "One", 50)
        assertEquals(listOf(11L, 12L, 11L), visits.entries.map { it.id })
        assertEquals(listOf(null, 40L, 30L), visits.entries.map { it.end })
        assertEquals(10L, visits.entries.last().start)
        visits.setRecording(false)
        visits.observe(12L, "Two", 60)
        assertTrue(visits.entries.isEmpty())
    }

    @Test fun skipsUnidentifiedWindowsAndBoundsHistory() {
        val visits = SteamVisits()
        visits.observe(769L, null, 0)
        assertTrue(visits.entries.isEmpty())
        for (id in 1L..25L) visits.observe(id, "Game $id", id)
        assertEquals(20, visits.entries.size)
        assertEquals(25L, visits.activeId)
        visits.clear()
        assertTrue(visits.entries.isEmpty())
    }
}
