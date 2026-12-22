package com.droiddeck.launcher.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WirelessPairingKeypadTest {
    @Test fun sixDigitsKeepLeadingZeroesAndRejectExtraKeys() {
        val pad = WirelessPairingKeypad()
        assertFalse(pad.ready)
        listOf(0, 0, 1, 2, 3, 4).forEach { assertTrue(pad.press(it)) }
        assertTrue(pad.ready)
        assertFalse(pad.press(5))
        assertFalse(pad.press(WirelessPairingKeypad.SUBMIT))
        assertEquals("001234", pad.digits)
    }

    @Test fun deleteLetsYouCorrectTheLastDigit() {
        val pad = WirelessPairingKeypad()
        assertFalse(pad.press(WirelessPairingKeypad.DELETE))
        "321987".forEach { pad.press(it.digitToInt()) }
        assertTrue(pad.press(WirelessPairingKeypad.DELETE))
        assertFalse(pad.ready)
        assertEquals("32198–", pad.display)
        assertTrue(pad.press(6))
        assertEquals("321986", pad.digits)
    }

    @Test fun standardReplyKeepsLeadingZeroesAndRejectsNonAsciiOrIncompleteCodes() {
        assertEquals("001234", WirelessPairingKeypad.parseReply(" 001234 "))
        listOf(null, "", "12345", "1234567", "123 45", "abcdef", "١٢٣٤٥٦").forEach {
            assertNull(WirelessPairingKeypad.parseReply(it))
        }
    }

    @Test fun startingAnotherAttemptClearsTheCode() {
        val pad = WirelessPairingKeypad()
        assertFalse(pad.press(-1))
        pad.press(7)
        pad.clear()
        assertEquals("", pad.digits)
        assertEquals("––––––", pad.display)
    }
}
