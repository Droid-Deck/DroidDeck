package com.droiddeck.launcher.input

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhonePointerTest {
    private fun shown(drawer: Boolean = false, glasses: Boolean = false, mouse: Boolean = false, panel: Boolean = false) =
        PhonePointer.shown(drawer, glasses, mouse, panel)

    @Test fun glassesWithAMouseHidePhonePointer() = assertFalse(shown(glasses = true, mouse = true))

    @Test fun glassesWithoutAMouseKeepPhonePointer() = assertTrue(shown(glasses = true))

    @Test fun drawerKeepsPointerOnGlassesWithMouse() = assertTrue(shown(drawer = true, glasses = true, mouse = true))

    @Test fun otherPanelsKeepPointerOnGlassesWithMouse() = assertTrue(shown(glasses = true, mouse = true, panel = true))

    @Test fun sessionsWithoutGlassesHideThePointer() {
        assertFalse(shown())
        assertFalse(shown(mouse = true))
    }

    @Test fun sessionsWithoutGlassesKeepPointerUnderUi() {
        assertTrue(shown(drawer = true))
        assertTrue(shown(panel = true))
    }
}
