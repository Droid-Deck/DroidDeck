package com.droiddeck.launcher.input

import android.view.InputDevice
import android.view.KeyEvent

object GuestKeys {
    data class Locks(val caps: Boolean, val num: Boolean)

    fun physicalLocks(event: KeyEvent): Locks? {
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0 ||
            !isPhysicalKeyboard(event) ||
            event.keyCode == KeyEvent.KEYCODE_CAPS_LOCK || event.keyCode == KeyEvent.KEYCODE_NUM_LOCK
        ) return null
        return Locks(event.isCapsLockOn, event.isNumLockOn)
    }

    private fun isPhysicalKeyboard(event: KeyEvent): Boolean =
        event.deviceId > 0 && event.scanCode > 0 && event.isFromSource(InputDevice.SOURCE_KEYBOARD) &&
            (event.flags and KeyEvent.FLAG_SOFT_KEYBOARD) == 0

    fun normalizeKeyboardEscape(event: KeyEvent): KeyEvent {
        if (!isKeyboardEscape(event.keyCode, event.scanCode)) return event
        return KeyEvent(event.downTime, event.eventTime, event.action, KeyEvent.KEYCODE_ESCAPE,
            event.repeatCount, event.metaState, event.deviceId, event.scanCode, event.flags, event.source)
    }

    /** Sends [event] as evdev presses, with Shift around characters typed by a keyboard that has no Shift key; false when it has no evdev code. */
    fun send(event: KeyEvent, preferKeypadScanCode: Boolean = false, sendKey: (code: Int, down: Boolean) -> Unit): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        if (!down && event.action != KeyEvent.ACTION_UP) return false
        var evdev = if (isKeyboardEscape(event.keyCode, event.scanCode)) KEY_ESC else EvdevKeys.fromKeyCode(event.keyCode)
        // Numeric keypad keys can report the same characters as the number row when Num Lock is on.
        if (preferKeypadScanCode && evdev <= 0 &&
            event.keyCode in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_RIGHT_PAREN && isPhysicalKeyboard(event)
        ) {
            evdev = event.scanCode
        }
        val ch = event.unicodeChar
        val plain = if (ch > 0) EvdevKeys.unshiftedChar(ch) else 0
        if (evdev <= 0 && ch > 0) {
            val code = EvdevKeys.fromKeyCode(EvdevKeys.keycodeForChar(if (plain != 0) plain else ch))
            if (code > 0) evdev = code
        }
        val shiftEvdev = if (evdev > 0 && plain != 0 && event.deviceId <= 0) KEY_LEFTSHIFT else 0
        if (evdev <= 0 && event.scanCode > 0) evdev = event.scanCode
        if (evdev <= 0) return false
        if (down) {
            if (shiftEvdev != 0) sendKey(shiftEvdev, true)
            sendKey(evdev, true)
        } else {
            sendKey(evdev, false)
            if (shiftEvdev != 0) sendKey(shiftEvdev, false)
        }
        return true
    }

    fun isKeyboardEscape(keyCode: Int, scanCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_BACK && scanCode == KEY_ESC

    fun softControlKeys(text: String): IntArray? {
        if (text.isEmpty()) return null
        return IntArray(text.length) { i ->
            when (text[i]) {
                '\r', '\n' -> KEY_ENTER
                '\b' -> KEY_BACKSPACE
                '\u007f' -> KEY_DELETE
                '\t' -> KEY_TAB
                else -> return null
            }
        }
    }

    private const val KEY_ESC = 1
    private const val KEY_BACKSPACE = 14
    private const val KEY_TAB = 15
    private const val KEY_ENTER = 28
    private const val KEY_DELETE = 111
    private const val KEY_LEFTSHIFT = 42
}
