package com.droiddeck.launcher.ui

import android.view.KeyEvent
import com.droiddeck.launcher.input.InputControl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FoldMenusTest {
    @Test fun theStrongerAxisPicksOneDirection() {
        assertEquals(setOf(KeyEvent.KEYCODE_DPAD_RIGHT), FoldMenus.padDirections(.9f, .6f))
        assertEquals(setOf(KeyEvent.KEYCODE_DPAD_LEFT), FoldMenus.padDirections(-1f, 0f))
        assertEquals(setOf(KeyEvent.KEYCODE_DPAD_DOWN), FoldMenus.padDirections(.2f, .8f))
        assertEquals(setOf(KeyEvent.KEYCODE_DPAD_UP), FoldMenus.padDirections(0f, -1f))
    }

    @Test fun landscapeLeavesPortraitAlone() {
        val choices = com.droiddeck.launcher.session.SessionPrefs.ControlsBelow.entries
        assertEquals(listOf("LANDSCAPE", "ALWAYS"), choices.filter { it.allows(2184, 1968) }.map { it.name })
        assertEquals(listOf("ALWAYS"), choices.filter { it.allows(1968, 2184) }.map { it.name })
    }

    @Test fun aSmallTiltDoesNothing() {
        assertEquals(emptySet<Int>(), FoldMenus.padDirections(.5f, -.5f))
    }

    @Test fun padButtonsKeepTheirGamepadKeys() {
        assertEquals(KeyEvent.KEYCODE_BUTTON_A, FoldMenus.padKey(InputControl.A))
        assertEquals(KeyEvent.KEYCODE_BUTTON_L1, FoldMenus.padKey(InputControl.LB))
        assertEquals(KeyEvent.KEYCODE_DPAD_UP, FoldMenus.padKey(InputControl.UP))
        assertNull(FoldMenus.padKey(InputControl.GUIDE))
    }

    @Test fun unhandledButtonsFallBackLikeARealGamepad() {
        assertEquals(KeyEvent.KEYCODE_DPAD_CENTER, FoldMenus.padFallback(KeyEvent.KEYCODE_BUTTON_A))
        assertEquals(KeyEvent.KEYCODE_BACK, FoldMenus.padFallback(KeyEvent.KEYCODE_BUTTON_B))
        assertNull(FoldMenus.padFallback(KeyEvent.KEYCODE_BUTTON_X))
    }
}
