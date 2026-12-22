package com.droiddeck.launcher.input

import android.view.KeyEvent

object GuestKeys {
    fun normalizeKeyboardEscape(event: KeyEvent): KeyEvent {
        if (!isKeyboardEscape(event.keyCode, event.scanCode)) return event
        return KeyEvent(event.downTime, event.eventTime, event.action, KeyEvent.KEYCODE_ESCAPE,
            event.repeatCount, event.metaState, event.deviceId, event.scanCode, event.flags, event.source)
    }

    /** Sends [event] as evdev presses, with Shift around characters typed by a keyboard that has no Shift key; false when it has no evdev code. */
    fun send(event: KeyEvent, layout: GuestLayout? = GuestLayout.active, sendText: ((String) -> Unit)? = null,
             sendKey: (code: Int, down: Boolean) -> Unit): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        if (!down && event.action != KeyEvent.ACTION_UP) return false
        (if (down) layout else layout ?: GuestLayout.active)?.let { if (GuestLayout.sendTyped(it, event, sendKey)) return true }
        val text = layout?.untypable(event) ?: 0
        if (text > 0) {
            if (sendText == null) return false
            if (down) sendText(String(Character.toChars(text)))
            return true
        }
        var evdev = if (isKeyboardEscape(event.keyCode, event.scanCode)) KEY_ESC else EvdevKeys.fromKeyCode(event.keyCode)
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

    fun repeatText(event: KeyEvent, layout: GuestLayout? = GuestLayout.active, sendText: (String) -> Unit) {
        val text = layout?.takeIf { it.typingText(event) }?.untypable(event) ?: 0
        if (text > 0) sendText(String(Character.toChars(text)))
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
