package com.droiddeck.launcher.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GestureScopeTest {
    @Test fun twoRomsOnTheSameEmulatorShareTheirGestures() {
        val emulator = "program:/opt/emulators/retroarch"
        assertFalse(gesturesBelongToOneGame(emulator))
    }

    @Test fun gamesRunWithoutSteamShareTheLauncherKey() {
        assertFalse(gesturesBelongToOneGame("program:proton-run"))
        assertFalse(gesturesBelongToOneGame(null))
    }

    @Test fun aSteamGameHasGesturesOfItsOwn() {
        assertTrue(gesturesBelongToOneGame("620"))
    }
}
