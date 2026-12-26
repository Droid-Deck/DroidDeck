package com.droiddeck.launcher.session

import org.junit.Assert.*
import org.junit.Test

class SplitScreenTest {
    @Test fun offeredOnlyWhereAndroidCanOpenItFromFullscreen() {
        assertFalse(SplitScreen.available(sdk = 31, supported = true, gameOnMonitor = false))
        assertTrue(SplitScreen.available(sdk = 32, supported = true, gameOnMonitor = false))
        assertFalse(SplitScreen.available(sdk = 35, supported = false, gameOnMonitor = false))
    }

    @Test fun notOfferedWhileTheGameIsOnAMonitor() {
        assertFalse(SplitScreen.available(sdk = 35, supported = true, gameOnMonitor = true))
    }

    @Test fun pictureInPictureIsNotSplitScreen() {
        assertTrue(SplitScreen.active(multiWindow = true, pictureInPicture = false))
        assertFalse(SplitScreen.active(multiWindow = true, pictureInPicture = true))
        assertFalse(SplitScreen.active(multiWindow = false, pictureInPicture = false))
    }
}
