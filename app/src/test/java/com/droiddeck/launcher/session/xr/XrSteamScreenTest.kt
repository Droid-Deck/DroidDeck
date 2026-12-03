package com.droiddeck.launcher.session.xr

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class XrSteamScreenTest {
    @Test fun steamAndSteamVrAloneAreSteamsScreen() {
        assertTrue(XrSteamScreen.shown(250820L, listOf(769L, 250820L)))
        assertTrue(XrSteamScreen.shown(0L, listOf(769L)))
    }

    @Test fun aRunningGameKeepsItFlatEvenWithSteamVrFocused() {
        assertFalse(XrSteamScreen.shown(250820L, listOf(769L, 250820L, 1245620L)))
        assertFalse(XrSteamScreen.shown(1245620L, null))
    }

    @Test fun aReportWithNoFocusIsUnknown() {
        assertFalse(XrSteamScreen.shown(null, null))
        assertFalse(XrSteamScreen.shown(null, emptyList()))
        assertFalse(XrSteamScreen.shown(0L, emptyList()))
    }
}
