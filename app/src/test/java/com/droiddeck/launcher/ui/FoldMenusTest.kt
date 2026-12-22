package com.droiddeck.launcher.ui

import android.view.KeyEvent
import com.droiddeck.launcher.input.InputControl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FoldMenusTest {
    @Test fun theStrongerAxisPicksOneDirection() {
        assertEquals(setOf(KeyEvent.KEYCODE_DPAD_RIGHT), PadMenuKeys.padDirections(.9f, .6f))
        assertEquals(setOf(KeyEvent.KEYCODE_DPAD_LEFT), PadMenuKeys.padDirections(-1f, 0f))
        assertEquals(setOf(KeyEvent.KEYCODE_DPAD_DOWN), PadMenuKeys.padDirections(.2f, .8f))
        assertEquals(setOf(KeyEvent.KEYCODE_DPAD_UP), PadMenuKeys.padDirections(0f, -1f))
    }

    @Test fun landscapeLeavesPortraitAlone() {
        val choices = com.droiddeck.launcher.session.SessionPrefs.ControlsBelow.entries
        assertEquals(listOf("LANDSCAPE", "ALWAYS"), choices.filter { it.allows(2184, 1968) }.map { it.name })
        assertEquals(listOf("ALWAYS"), choices.filter { it.allows(1968, 2184) }.map { it.name })
    }

    @Test fun aSmallTiltDoesNothing() {
        assertEquals(emptySet<Int>(), PadMenuKeys.padDirections(.5f, -.5f))
    }

    @Test fun padButtonsKeepTheirGamepadKeys() {
        assertEquals(KeyEvent.KEYCODE_BUTTON_A, PadMenuKeys.padKey(InputControl.A))
        assertEquals(KeyEvent.KEYCODE_BUTTON_L1, PadMenuKeys.padKey(InputControl.LB))
        assertEquals(KeyEvent.KEYCODE_DPAD_UP, PadMenuKeys.padKey(InputControl.UP))
        assertNull(PadMenuKeys.padKey(InputControl.GUIDE))
    }

    @Test fun unhandledButtonsFallBackLikeARealGamepad() {
        assertEquals(KeyEvent.KEYCODE_DPAD_CENTER, PadMenuKeys.padFallback(KeyEvent.KEYCODE_BUTTON_A))
        assertEquals(KeyEvent.KEYCODE_BACK, PadMenuKeys.padFallback(KeyEvent.KEYCODE_BUTTON_B))
        assertNull(PadMenuKeys.padFallback(KeyEvent.KEYCODE_BUTTON_X))
    }
}
