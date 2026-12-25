package com.droiddeck.launcher.ui

import org.junit.Assert.*
import org.junit.Test

class SessionDrawerPageTest {
    @Test fun navigationRunsControllerPerformanceFrameGenDisplayEffectsGameSessionMore() {
        val pages = sessionDrawerPages(hasAgent = false)
        assertEquals(DrawerPages.arrange(emptyList()).strip(), pages.strip())
        assertEquals(
            listOf(SessionDrawerPage.CONTROLLER, SessionDrawerPage.HUD, SessionDrawerPage.POWER, SessionDrawerPage.FRAMEGEN,
                SessionDrawerPage.DISPLAY, SessionDrawerPage.EFFECTS, SessionDrawerPage.GAMES,
                SessionDrawerPage.TASKS, SessionDrawerPage.SESSION, SessionDrawerPage.MORE),
            pages.strip(),
        )
        assertEquals(SessionDrawerPage.MORE, pages.strip().step(SessionDrawerPage.CONTROLLER, -1))
    }

    @Test fun vrAchievementsAndTheAgentStartInsideMore() {
        val pages = sessionDrawerPages(hasAchievements = true, hasAgent = true)
        assertEquals(listOf(SessionDrawerPage.VR, SessionDrawerPage.ACHIEVEMENTS, SessionDrawerPage.AGENT), pages.inMore())
        assertEquals(SessionDrawerPage.MORE, pages.tabFor(SessionDrawerPage.VR))
        assertEquals(SessionDrawerPage.MORE, pages.tabFor(SessionDrawerPage.ACHIEVEMENTS))
        assertEquals(SessionDrawerPage.GAMES, pages.tabFor(SessionDrawerPage.GAMES))
        val strip = pages.strip()
        assertEquals(SessionDrawerPage.CONTROLLER, strip.step(pages.tabFor(SessionDrawerPage.AGENT), 1))
    }

    @Test fun achievementsAreOfferedOnlyForAGameThatHasThem() {
        assertFalse(SessionDrawerPage.ACHIEVEMENTS in sessionDrawerPages(hasAchievements = false, hasAgent = false))
        assertFalse(SessionDrawerPage.AGENT in sessionDrawerPages(hasAgent = false))
        assertEquals(listOf(SessionDrawerPage.VR), sessionDrawerPages(hasAgent = false).inMore())
    }

    @Test fun anOlderSavedOrderKeepsItsPagesAndGetsAMoreTabAfterSession() {
        val saved = listOf("CONTROLLER", "GLASSES", "DISPLAY", "HUD", "EFFECTS", "VR", "GAMES", "AGENT", "SESSION")
        val out = DrawerPages.arrange(saved)
        assertEquals(SessionDrawerPage.entries.toSet(), out.toSet())
        assertEquals(SessionDrawerPage.MORE, out[out.indexOf(SessionDrawerPage.SESSION) + 1])
        assertEquals(listOf(SessionDrawerPage.ACHIEVEMENTS), out.inMore())
        assertTrue(SessionDrawerPage.AGENT in out.strip())
        assertTrue(SessionDrawerPage.VR in out.strip())
    }

    @Test fun aSavedLayoutCanKeepVrOnTheTabStrip() {
        val saved = listOf("CONTROLLER", "HUD", "VR", "FRAMEGEN", "DISPLAY", "EFFECTS",
            "GAMES", "SESSION", "MORE", "ACHIEVEMENTS", "AGENT")
        val out = DrawerPages.arrange(saved)
        assertEquals(
            listOf("CONTROLLER", "HUD", "POWER", "VR", "FRAMEGEN", "DISPLAY", "EFFECTS", "GAMES",
                "TASKS", "SESSION", "MORE", "ACHIEVEMENTS", "AGENT"),
            out.map { it.name },
        )
        assertEquals(SessionDrawerPage.VR, out.tabFor(SessionDrawerPage.VR))
    }

    @Test fun sessionCanBeKeptInsideMore() {
        val saved = listOf("CONTROLLER", "DISPLAY", "HUD", "EFFECTS", "GAMES", "AGENT", "MORE", "SESSION", "VR")
        val out = DrawerPages.arrange(saved)
        assertEquals(listOf(SessionDrawerPage.ACHIEVEMENTS, SessionDrawerPage.SESSION, SessionDrawerPage.VR), out.inMore())
        assertFalse(SessionDrawerPage.SESSION in out.strip())
    }

    @Test fun moreAndSessionCannotBeHidden() {
        assertFalse(DrawerPages.hideable(SessionDrawerPage.MORE))
        assertFalse(DrawerPages.hideable(SessionDrawerPage.SESSION))
        assertTrue(DrawerPages.hideable(SessionDrawerPage.HUD))
    }

    @Test fun defaultDrawerPageMatchesFirstTabOnStrip() {
        val pages = sessionDrawerPages(hasAgent = false)
        assertEquals(pages.strip().first(), defaultDrawerPage(hasAgent = false))
    }

    @Test fun arrangeKeepsSavedOrderAndSlotsNewPagesAfterTheirNeighbour() {
        val saved = listOf("SESSION", "HUD", "CONTROLLER")
        val out = DrawerPages.arrange(saved)
        assertEquals(SessionDrawerPage.entries.toSet(), out.toSet())
        assertEquals(listOf(SessionDrawerPage.SESSION, SessionDrawerPage.HUD), out.filter { it in setOf(SessionDrawerPage.SESSION, SessionDrawerPage.HUD) })
        assertTrue(out.indexOf(SessionDrawerPage.HUD) < out.indexOf(SessionDrawerPage.CONTROLLER))
    }
}
