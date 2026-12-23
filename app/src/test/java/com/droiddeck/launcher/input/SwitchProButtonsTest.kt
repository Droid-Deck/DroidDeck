package com.droiddeck.launcher.input

import android.view.KeyEvent.*
import org.junit.Assert.assertEquals
import org.junit.Test

class SwitchProButtonsTest {
    private val buttons = SwitchProButtons()
    private val pad = PadState()
    private val odin = "8224:273:odin"

    // Right, bottom, left, top on an AYN Odin 3 in the two Android controller styles.
    private val byLetter = listOf(KEYCODE_BUTTON_A, KEYCODE_BUTTON_B, KEYCODE_BUTTON_Y, KEYCODE_BUTTON_X)
    private val byPosition = listOf(KEYCODE_BUTTON_B, KEYCODE_BUTTON_A, KEYCODE_BUTTON_X, KEYCODE_BUTTON_Y)

    @Test fun odinStyleMatchesXboxStyleOnlyForTheSelectedControllerInSlotZero() {
        fun map(keys: List<Int>, device: String = odin, slot: Int = 0) =
            keys.map { buttons.keyCode(it, slot, device, pad) }

        assertEquals(byPosition, map(byPosition))
        assertEquals(byLetter, map(byLetter))
        buttons.selectedDevice = odin
        assertEquals(byPosition, map(byLetter))
        assertEquals(byLetter, map(byLetter, slot = 1))
        assertEquals(byLetter, map(byLetter, device = "8224:273:external"))
        val other = listOf(KEYCODE_BUTTON_START, KEYCODE_BUTTON_SELECT, KEYCODE_BUTTON_L1, KEYCODE_BUTTON_R1,
            KEYCODE_BUTTON_L2, KEYCODE_BUTTON_R2, KEYCODE_DPAD_UP, KEYCODE_BUTTON_THUMBL, KEYCODE_BUTTON_THUMBR)
        assertEquals(other, map(other))
    }

    @Test fun aLayoutChangeWaitsForHeldButtonsAndTheirRepeatsToFinish() {
        fun map(code: Int) = buttons.keyCode(code, 0, odin, pad)
        buttons.selectedDevice = odin
        assertEquals(KEYCODE_BUTTON_Y, map(KEYCODE_BUTTON_X))
        pad.press(PadState.Y, true)
        buttons.selectedDevice = ""
        assertEquals(KEYCODE_BUTTON_Y, map(KEYCODE_BUTTON_X))
        assertEquals(KEYCODE_BUTTON_X, map(KEYCODE_BUTTON_Y))
        pad.press(PadState.X, true)
        assertEquals(KEYCODE_BUTTON_Y, map(KEYCODE_BUTTON_X))
        pad.press(PadState.Y, false)
        assertEquals(KEYCODE_BUTTON_X, map(KEYCODE_BUTTON_Y))
        pad.press(PadState.X, false)
        assertEquals(KEYCODE_BUTTON_X, map(KEYCODE_BUTTON_X))

        pad.press(PadState.A, true)
        buttons.selectedDevice = odin
        assertEquals(KEYCODE_BUTTON_A, map(KEYCODE_BUTTON_A))
        pad.press(PadState.A, false)
        assertEquals(KEYCODE_BUTTON_B, map(KEYCODE_BUTTON_A))
    }
}
