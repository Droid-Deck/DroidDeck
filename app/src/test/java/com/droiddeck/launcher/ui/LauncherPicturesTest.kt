package com.droiddeck.launcher.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LauncherPicturesTest {
    @Test fun picturesGoOnlyWhileADrawnSessionCoversTheLauncher() {
        assertTrue(LauncherPictures.covered(launchersStarted = 0, sessionRunning = true, sessionDrawn = true))
        assertFalse(LauncherPictures.covered(launchersStarted = 1, sessionRunning = true, sessionDrawn = true))
        assertFalse(LauncherPictures.covered(launchersStarted = 0, sessionRunning = true, sessionDrawn = false))
        assertFalse(LauncherPictures.covered(launchersStarted = 0, sessionRunning = false, sessionDrawn = true))
    }
}
