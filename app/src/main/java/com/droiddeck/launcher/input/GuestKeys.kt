package com.droiddeck.launcher.input

import android.view.KeyEvent

object GuestKeys {
    fun normalizeKeyboardEscape(event: KeyEvent): KeyEvent {
        if (!isKeyboardEscape(event.keyCode, event.scanCode)) return event
        return KeyEvent(event.downTime, event.eventTime, event.action, KeyEvent.KEYCODE_ESCAPE,
            event.repeatCount, event.metaState, event.deviceId, event.scanCode, event.flags, event.source)
    }

    /** Guest evdev code for [event], or 0 when it has none. */
    fun evdevKey(event: KeyEvent): Int {
        var evdev = mappedEvdev(event)
        if (evdev <= 0 && event.scanCode > 0) evdev = event.scanCode
        return evdev
    }

    private fun mappedEvdev(event: KeyEvent): Int {
        var evdev = if (isKeyboardEscape(event.keyCode, event.scanCode)) KEY_ESC else EvdevKeys.fromKeyCode(event.keyCode)
        val ch = event.unicodeChar
        val plain = if (ch > 0) EvdevKeys.unshiftedChar(ch) else 0
        if (evdev <= 0 && ch > 0) {
            val code = EvdevKeys.fromKeyCode(EvdevKeys.keycodeForChar(if (plain != 0) plain else ch))
            if (code > 0) evdev = code
        }
        return evdev
    }

    /** Sends [event] as evdev presses, with Shift around characters typed by a keyboard that has no Shift key; false when it has no evdev code. */
    fun send(event: KeyEvent, sendKey: (code: Int, down: Boolean) -> Unit): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        if (!down && event.action != KeyEvent.ACTION_UP) return false
        var evdev = mappedEvdev(event)
        val ch = event.unicodeChar
        val plain = if (ch > 0) EvdevKeys.unshiftedChar(ch) else 0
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

    private const val KEY_ESC = 1
    private const val KEY_LEFTSHIFT = 42
}
