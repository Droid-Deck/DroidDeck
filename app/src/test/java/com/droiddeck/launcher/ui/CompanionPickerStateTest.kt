package com.droiddeck.launcher.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionPickerStateTest {
    @Test
    fun anotherGameStartsWithThePickerClosedButCanOpenItManually() {
        val picker = CompanionPickerState()
        picker.toggle()
        assertTrue(picker.open)
        picker.gameChanged()
        assertFalse(picker.open)
        picker.toggle()
        assertTrue(picker.open)
    }

    @Test
    fun packageCompletionCanOnlyOpenItsOwnGamePicker() {
        val picker = CompanionPickerState()
        val old = picker.gameGeneration
        picker.gameChanged()
        picker.setOpen(old, true)
        assertFalse(picker.open)
        picker.setOpen(picker.gameGeneration, true)
        assertTrue(picker.open)
    }
}
