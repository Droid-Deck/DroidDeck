package com.droiddeck.launcher.session

import org.junit.Assert.*
import org.junit.Test

class SteamCompatibilityTest {
    @Test fun delayedToolUpdatesOnlyTheCurrentLaunch() {
        val visits = SteamVisits()
        visits.observe(42, "Game", 10)
        assertTrue(visits.awaitingTool(42, 12))
        assertFalse(visits.awaitingTool(43, 12))
        assertFalse(visits.awaitingTool(42, 100_000))
        visits.observe(42, "Game", 20, "Machlator")
        assertEquals("Machlator", visits.entries.single().tool)
        assertEquals(10L, visits.entries.single().start)
        assertFalse(visits.awaitingTool(42, 22))
        visits.clear()
        assertFalse(visits.awaitingTool(42, 23))
    }

    @Test fun filtersKeepMatchingEvidenceSeparateFromMacResults() {
        val game = SteamCompatibility.parse(sequenceOf(
            "1562430\tDREDGE\tAYN Thor\t2026-10\tgreat\tdefault settings",
            "1562430\tDREDGE\tOther device\t2026-11\truns\tcrashes",
        )).getValue(1562430L)
        assertEquals("AYN Thor", game.filtered(1, "")!!.reports.single().device)
        assertNull(game.filtered(4, "AYN Thor")!!.mac)
        assertEquals(1, game.filtered(4, "AYN Thor")!!.reports.size)
        assertNull(game.filtered(4, "Odin"))
        assertNotNull(game.filtered(2, ""))
        assertNull(game.filtered(3, ""))
        assertEquals(MacEvidence.DREDGE, game.filtered(5, "")!!.mac)
    }

    @Test fun runtimeAndSettingsBelongOnlyToThatVisit() {
        val visits = SteamVisits()
        visits.observe(42, "Game", 10, "DroidDeck-Proton", "FEX · STABILITY")
        visits.observe(null, null, 20)
        visits.observe(42, "Game", 30, "Machlator")
        assertEquals("Machlator", visits.entries.first().tool)
        assertTrue(visits.entries.first().settings.isEmpty())
        assertEquals("FEX · STABILITY", visits.entries.last().settings)
    }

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
