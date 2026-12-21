package com.droiddeck.launcher.input

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopKeyboardButtonTest {
    private fun show(
        textInput: Boolean = true,
        textField: Boolean = true,
        pcKeyboardOpen: Boolean = false,
        hardKeyboard: Boolean = false,
        keyboardCovering: Boolean = false,
    ) = DesktopKeyboardButton.shouldShow(textInput, textField, pcKeyboardOpen, hardKeyboard, keyboardCovering)

    @Test fun showsOnAFocusedTextFieldWithoutAHardwareKeyboard() = assertTrue(show())

    @Test fun staysHiddenWithAHardwareKeyboard() = assertFalse(show(hardKeyboard = true))

    @Test fun staysHiddenWithoutAFocusedTextField() = assertFalse(show(textField = false))

    @Test fun staysHiddenOutsideDesktopTextInput() = assertFalse(show(textInput = false))

    @Test fun staysHiddenWhileAKeyboardIsOpen() {
        assertFalse(show(pcKeyboardOpen = true))
        assertFalse(show(keyboardCovering = true))
    }
}
