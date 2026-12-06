package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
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

    @Test fun pictureInPictureHoldsTheSessionToThirty() {
        assertEquals(SessionPrefs.PIP_FPS, SessionPrefs.compositorFpsLimit(0, pip = true))
        assertEquals(SessionPrefs.PIP_FPS, SessionPrefs.compositorFpsLimit(0, 60, pip = true))
        assertEquals(20, SessionPrefs.compositorFpsLimit(0, 20, pip = true))
    }

    @Test fun pictureInPictureKeepsTheGlassesRate() {
        assertEquals(60, SessionPrefs.compositorFpsLimit(60, pip = true))
    }

    @Test fun mirroringKeepsTheGlassesRate() {
        assertEquals(60, SessionPrefs.compositorFpsLimit(60))
    }

    @Test fun gameModeOverrideCapsAPanelThatRunsFaster() {
        assertEquals(60, SessionPrefs.hostFrameCap(60.000004f, 120.00001f))
        assertEquals(0, SessionPrefs.hostFrameCap(120.00001f, 120.00001f))
        assertEquals(0, SessionPrefs.hostFrameCap(0f, 120f))
    }

    @Test fun hostCapPacesSteamSessionsAndYieldsToLowerLimits() {
        assertEquals(60, SessionPrefs.compositorFpsLimit(0, 0, hostCap = 60))
        assertEquals(45, SessionPrefs.compositorFpsLimit(0, 45, hostCap = 60))
        assertEquals(SessionPrefs.PIP_FPS, SessionPrefs.compositorFpsLimit(0, 0, pip = true, hostCap = 60))
    }

    @Test fun afterPictureInPictureTheLayerStopsVotingThirtyWhileItsOwnOverrideIsStillReported() {
        val staleOverride = SessionPrefs.hostFrameCap(30f, 120f)
        assertEquals(SessionPrefs.PIP_FPS, staleOverride)
        val own = SessionPrefs.compositorFpsLimit(0, 0, pip = false)
        assertEquals(120f, SessionPrefs.layerFrameRate(own, 120f, false), 0f)
        assertEquals(staleOverride, SessionPrefs.compositorFpsLimit(0, 0, pip = false, hostCap = staleOverride))
        assertEquals(SessionPrefs.FPS_UNPACED, SessionPrefs.compositorFpsLimit(0, 0, pip = false, hostCap = SessionPrefs.hostFrameCap(120f, 120f)))
    }

    @Test fun theLayerVotesOnlyTheSessionsOwnLimits() {
        assertEquals(SessionPrefs.PIP_FPS.toFloat(), SessionPrefs.layerFrameRate(SessionPrefs.compositorFpsLimit(0, pip = true), 120f, false), 0f)
        assertEquals(45f, SessionPrefs.layerFrameRate(SessionPrefs.compositorFpsLimit(0, 45), 120f, false), 0f)
        assertEquals(60f, SessionPrefs.layerFrameRate(SessionPrefs.compositorFpsLimit(60), 120f, false), 0f)
        assertEquals(120f, SessionPrefs.layerFrameRate(SessionPrefs.FPS_UNPACED, 120f, false), 0f)
    }

    @Test fun blackFrameInsertionKeepsThePanelRate() {
        assertEquals(120f, SessionPrefs.layerFrameRate(45, 120f, true), 0f)
    }
}
