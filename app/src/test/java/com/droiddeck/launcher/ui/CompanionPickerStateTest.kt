package com.droiddeck.launcher.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionPickerStateTest {
    @Test
    fun closesOnlyForANewConfirmedGameWithACompanionPage() {
        val picker = CompanionPickerGame()
        assertFalse(picker.shouldClose(null, false, false, null))
        assertTrue(picker.shouldClose(100, true, false, null))
        assertFalse(picker.shouldClose(null, false, false, null))
        // Returning to the Companion panel of the same session doesn't close the picker again.
        assertFalse(picker.shouldClose(100, true, false, null))
        assertFalse(picker.shouldClose(101, false, false, null))
        assertTrue(picker.shouldClose(102, true, false, null))
    }

    @Test
    fun waitsForPackageWorkThenPreservesOnlyTheCurrentGamesNotice() {
        val picker = CompanionPickerGame()
        assertFalse(picker.shouldClose(100, true, true, null))
        assertFalse(picker.shouldClose(100, true, false, 100))
        assertFalse(picker.shouldClose(101, true, true, null))
        assertTrue(picker.shouldClose(101, true, false, 100))
    }
}
