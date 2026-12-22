package com.droiddeck.launcher.agent

import com.droiddeck.launcher.ui.SessionDrawerPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentControlsTest {
    @Test
    fun optionsMatchExactlyBeforePartly() {
        val labels = listOf("Off", "30 fps", "60 fps", "Offline")
        assertEquals(0, AgentSettings.optionIndex(labels, "off"))
        assertEquals(1, AgentSettings.optionIndex(labels, " 30 FPS "))
        assertEquals(2, AgentSettings.optionIndex(labels, "60"))
        assertNull(AgentSettings.optionIndex(labels, "fps"))
        assertNull(AgentSettings.optionIndex(labels, "90"))
    }

    @Test
    fun aWriteThatLeftTheValueIsAwaitingConfirmation() {
        assertTrue(AgentSettings.awaitingConfirmation(attempted = true, moved = false, promptShown = true))
        assertFalse(AgentSettings.awaitingConfirmation(attempted = true, moved = true, promptShown = false))
        assertFalse(AgentSettings.awaitingConfirmation(attempted = false, moved = false, promptShown = true))
    }

    @Test
    fun aWriteThatLandsOnTheCurrentValueIsNotHeld() {
        assertFalse(AgentSettings.awaitingConfirmation(attempted = true, moved = false, promptShown = false))
    }

    @Test
    fun onlyTheBackgroundBehaviorRowOwnsTheNeverPrompt() {
        assertEquals("suspend-never-confirm", AgentSettings.confirmTagFor("setting-suspend"))
        assertNull(AgentSettings.confirmTagFor("setting-wineSync"))
        assertNull(AgentSettings.confirmTagFor(null))
    }

    @Test
    fun chipTextLosesItsMenuArrow() {
        assertEquals("Follow device rotation", AgentSettings.chipText(" Follow device rotation ▾"))
        assertEquals("30 fps", AgentSettings.chipText("30 fps"))
    }

    @Test
    fun switchValuesReadAsBooleans() {
        assertEquals(true, AgentSettings.switchValue("ON"))
        assertEquals(true, AgentSettings.switchValue("true"))
        assertEquals(false, AgentSettings.switchValue("0"))
        assertEquals(false, AgentSettings.switchValue("disabled"))
        assertNull(AgentSettings.switchValue("maybe"))
    }

    @Test
    fun aControlBelongsToTheLabelAboveItOnly() {
        assertTrue(AgentSettings.controlBelongs(100f, 140f, 110f))
        assertTrue(AgentSettings.controlBelongs(100f, 140f, 300f))
        assertFalse(AgentSettings.controlBelongs(100f, 140f, 500f))
    }

    @Test
    fun drawerPagesByNameIgnoringCase() {
        val offered = listOf(SessionDrawerPage.CONTROLLER, SessionDrawerPage.HUD, SessionDrawerPage.SESSION)
        assertEquals(SessionDrawerPage.HUD, AgentDrawer.pageNamed("hud", offered))
        assertEquals(SessionDrawerPage.SESSION, AgentDrawer.pageNamed(" Session", offered))
        val missing = assertThrows(AgentException::class.java) { AgentDrawer.pageNamed("vr", offered) }
        assertEquals("INVALID_PAGE", missing.code)
        assertTrue(missing.message!!.contains("controller, hud, session"))
    }

    @Test
    fun steamLogsKeepSignInAndCloudLines() {
        val connection = listOf(
            "[2026-12-09 08:36:30] [Logged On, 4, 7] [U:1:1] RecvMsgClientLogOnResponse() : processing complete",
            "[2026-12-09 10:00:59] Connectivity test: Starting test",
            "[2026-12-09 10:21:34] CCMInterface::OnSystemPowerStateSuspend",
            "[2026-12-09 10:22:00] [Logged Off, 4, 0] [U:1:1] Sending SteamServersDisconnected_t",
        )
        assertEquals(listOf(connection[0], connection[3]), AgentSteam.connectionLines(connection))
        val cloud = listOf(
            "[2026-12-09 03:13:08] [AppID 241100] Failed sync for 'AC Exit,Sync Disabled,' [login=false][offlineMode=false]",
            "[2026-12-09 09:56:22] ResumeSuspendedGames...",
            "[2026-12-09 08:38:18] [AppID 7] Successfully synced to ChangeNumber 0",
        )
        assertEquals(listOf(cloud[0], cloud[2]), AgentSteam.cloudLines(cloud))
    }
}
