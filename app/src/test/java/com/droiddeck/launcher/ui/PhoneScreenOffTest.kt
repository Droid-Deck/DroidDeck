package com.droiddeck.launcher.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneScreenOffTest {
    private fun off(requested: Boolean = true, gameOnMonitor: Boolean = true, menuOpen: Boolean = false, peeking: Boolean = false) =
        PhoneScreenOff.off(requested, gameOnMonitor, menuOpen, peeking)

    @Test fun aRequestTurnsThePhoneOffWhileTheGameIsOnAMonitor() {
        assertTrue(off())
    }

    @Test fun withoutARequestThePhoneStaysOn() {
        assertFalse(off(requested = false))
    }

    @Test fun thePhoneComesBackWhenTheGameLeavesTheMonitor() {
        assertFalse(off(gameOnMonitor = false))
    }

    @Test fun theMenuAndATouchShowThePhone() {
        assertFalse(off(menuOpen = true))
        assertFalse(off(peeking = true))
    }
}
