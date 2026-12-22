package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OutputPacingTest {
    @Test fun phoneOutputIsUnpaced() {
        assertEquals(SessionPrefs.FPS_UNPACED, SessionPrefs.compositorFpsLimit(0))
    }

    @Test fun sessionLimitPacesThePhone() {
        assertEquals(45, SessionPrefs.compositorFpsLimit(0, 45))
    }

    @Test fun sessionLimitNeverExceedsTheGlassesRate() {
        assertEquals(60, SessionPrefs.compositorFpsLimit(60, 90))
        assertEquals(30, SessionPrefs.compositorFpsLimit(60, 30))
    }

    @Test fun explicitlySetFrameLimitsAreStillRespected() {
        for (limit in listOf(20, 30, 60, 90)) {
            assertEquals(limit, SessionPrefs.compositorFpsLimit(0, limit))
        }
    }

    @Test fun mirroringKeepsTheGlassesRate() {
        assertEquals(60, SessionPrefs.compositorFpsLimit(60))
    }

    @Test fun nonSteamLimitHoldsTheGameInGamescope() {
        assertEquals(60, SessionPrefs.gamescopeFrameLimit(true, 60))
        assertEquals(45, SessionPrefs.gamescopeFrameLimit(true, 45))
    }

    @Test fun nonSteamSessionWithoutALimitClearsGamescopesLimit() {
        assertEquals(0, SessionPrefs.gamescopeFrameLimit(true, 0))
        assertEquals(0, SessionPrefs.gamescopeFrameLimit(true, SessionPrefs.FPS_UNPACED))
    }

    @Test fun steamSessionsLeaveGamescopesLimitToSteam() {
        assertNull(SessionPrefs.gamescopeFrameLimit(false, 60))
        assertNull(SessionPrefs.gamescopeFrameLimit(false, 0))
    }

    @Test fun gameModeOverrideCapsAPanelThatRunsFaster() {
        assertEquals(60, SessionPrefs.hostFrameCap(60.000004f, 120.00001f))
        assertEquals(0, SessionPrefs.hostFrameCap(120.00001f, 120.00001f))
        assertEquals(0, SessionPrefs.hostFrameCap(0f, 120f))
    }

    @Test fun hostCapPacesSteamSessionsAndYieldsToLowerLimits() {
        assertEquals(60, SessionPrefs.compositorFpsLimit(0, 0, hostCap = 60))
        assertEquals(45, SessionPrefs.compositorFpsLimit(0, 45, hostCap = 60))
        assertEquals(45, SessionPrefs.compositorFpsLimit(45, 90, hostCap = 60))
    }

    @Test fun clearingASessionLimitDoesNotEchoAStaleAndroidOverrideBackToTheLayer() {
        val staleOverride = SessionPrefs.hostFrameCap(30f, 120f)
        assertEquals(30, staleOverride)
        val own = SessionPrefs.compositorFpsLimit(0)
        assertEquals(120f, SessionPrefs.layerFrameRate(own, 120f, false), 0f)
        assertEquals(staleOverride, SessionPrefs.compositorFpsLimit(0, hostCap = staleOverride))
        assertEquals(SessionPrefs.FPS_UNPACED, SessionPrefs.compositorFpsLimit(0, hostCap = SessionPrefs.hostFrameCap(120f, 120f)))
    }

    @Test fun theLayerVotesOnlyTheSessionsOwnLimits() {
        assertEquals(30f, SessionPrefs.layerFrameRate(SessionPrefs.compositorFpsLimit(0, 30), 120f, false), 0f)
        assertEquals(45f, SessionPrefs.layerFrameRate(SessionPrefs.compositorFpsLimit(0, 45), 120f, false), 0f)
        assertEquals(60f, SessionPrefs.layerFrameRate(SessionPrefs.compositorFpsLimit(60), 120f, false), 0f)
        assertEquals(120f, SessionPrefs.layerFrameRate(SessionPrefs.FPS_UNPACED, 120f, false), 0f)
    }

    @Test fun blackFrameInsertionKeepsThePanelRate() {
        assertEquals(120f, SessionPrefs.layerFrameRate(45, 120f, true), 0f)
    }
}
