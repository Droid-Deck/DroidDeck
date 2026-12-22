package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SteamDeckPadTest {
    @Test fun pairedControllerUsesAuxiliaryRingIndependentOfVisibleEventSlots() {
        val rings = "1=/tmp/ring1;0=/tmp/ring0;2=/tmp/ring2"
        assertEquals("/tmp/ring0", SteamDeckPad.pairedControllerRing(rings, nativePads = true, paired = true))
        assertNull(SteamDeckPad.pairedControllerRing("1=/tmp/ring1", nativePads = true, paired = true))
    }

    @Test fun physicalControllerDoesNotEnableHidWithoutPairingOrNativeRoute() {
        val rings = "0=/tmp/ring0"
        assertNull(SteamDeckPad.pairedControllerRing(rings, nativePads = true, paired = false))
        assertNull(SteamDeckPad.pairedControllerRing(rings, nativePads = false, paired = true))
        assertNull(SteamDeckPad.pairedControllerRing("0=", nativePads = true, paired = true))
    }
}
