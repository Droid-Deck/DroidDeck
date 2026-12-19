package com.droiddeck.launcher.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionPickerStateTest {
    @Test
    fun closesOnlyForANewConfirmedGameWithACompanionPage() {
        val picker = CompanionPickerGame()
        assertFalse(picker.shouldClose(null, false, false))
        assertTrue(picker.shouldClose(100, true, false))
        assertFalse(picker.shouldClose(null, false, false))
        assertFalse(picker.shouldClose(100, true, false))
        assertFalse(picker.shouldClose(101, false, false))
        assertTrue(picker.shouldClose(102, true, false))
    }

    @Test
    fun preservesPackageWorkOrItsNoticeAcrossTheGameChange() {
        val picker = CompanionPickerGame()
        assertFalse(picker.shouldClose(100, true, true))
        assertFalse(picker.shouldClose(100, true, false))
        assertTrue(picker.shouldClose(101, true, false))
    }
}
