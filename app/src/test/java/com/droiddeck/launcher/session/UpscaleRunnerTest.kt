package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpscaleRunnerTest {
    @Test fun theGamesOwnPickWinsOverTheDefault() {
        assertEquals("DroidDeck-Proton-11-14.5", UpscaleRunner.effectiveDir(ProtonDefault.GameChoice(false, "DroidDeck-Proton-11-14.5"), "DroidDeck-Bionic-14.1-r223-Proton"))
        assertEquals("DroidDeck-Bionic-14.1-r223-Proton", UpscaleRunner.effectiveDir(null, "DroidDeck-Bionic-14.1-r223-Proton"))
        assertNull(UpscaleRunner.effectiveDir(null, null))
    }

    @Test fun bionicBuildsAreKnownByTheirPrefix() {
        assertTrue(UpscaleRunner.isBionic("DroidDeck-Bionic-14.1-r223-Proton", "DroidDeck-Bionic"))
        assertFalse(UpscaleRunner.isBionic("DroidDeck-Proton-11-14.5", "DroidDeck-Bionic"))
        assertFalse(UpscaleRunner.isBionic(null, "DroidDeck-Bionic"))
    }
}
