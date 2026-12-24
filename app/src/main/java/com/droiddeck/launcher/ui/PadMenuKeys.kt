package com.droiddeck.launcher.ui

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import com.droiddeck.launcher.input.InputControl
import com.droiddeck.launcher.input.InputElementKind
import com.droiddeck.launcher.input.InputSurfaceElement
import kotlin.math.abs

/** Turns the on-screen gamepad into the keys a gamepad would send to the app's own menus. */
internal class PadMenuKeys(
    private val target: () -> View,
    private val dispatch: (View, KeyEvent) -> Boolean,
    private val scroll: (Float) -> Unit = {},
) {
    private val handler = Handler(Looper.getMainLooper())
    private val keys = HashMap<Int, HeldKey>()
    private val sticks = HashMap<String, Set<Int>>()
    private var scrollBy = 0f
    private val scrollTick = object : Runnable {
        override fun run() {
            if (scrollBy == 0f) return
            scroll(scrollBy)
            handler.postDelayed(this, SCROLL_MS)
        }
    }

    /** A touch puts the window in touch mode, where Compose drops the focus the pad moves. */
    fun keepFocus() {
        val root = target()
        (root.findFocus() ?: root).requestFocusFromTouch()
    }

    fun tap(root: View, code: Int) {
        val now = SystemClock.uptimeMillis()
        send(root, code, now, true)
        send(root, code, now, false)
    }

    fun input(element: InputSurfaceElement, x: Float, y: Float) {
        when {
            element.control == InputControl.RS -> scrollWith(y)
            element.control == InputControl.LS || element.kind == InputElementKind.DPAD -> {
                val now = padDirections(x, y)
                val before = sticks.put(element.id, now).orEmpty()
                (before - now).forEach { press(it, false) }
                (now - before).forEach { press(it, true) }
            }
            else -> padKey(element.control)?.let { press(it, x > .5f) }
        }
    }

    private fun scrollWith(value: Float) {
        val next = if (abs(value) < STICK_THRESHOLD) 0f else value
        val start = scrollBy == 0f && next != 0f
        scrollBy = next
        if (start) scrollTick.run()
    }

    private inner class HeldKey(val code: Int, val root: View) : Runnable {
        val downTime = SystemClock.uptimeMillis()
        private var repeats = 0
        private var fallback: Int? = null

        fun down() {
            if (!send(root, code, downTime, true)) fallback = padFallback(code)?.also { send(root, it, downTime, true) }
            handler.postDelayed(this, REPEAT_DELAY_MS)
        }

        override fun run() {
            if (!root.isAttachedToWindow) return
            repeats++
            send(root, fallback ?: code, downTime, true, repeats)
            handler.postDelayed(this, REPEAT_MS)
        }

        fun up(cancelled: Boolean) {
            handler.removeCallbacks(this)
            val handled = send(root, code, downTime, false, cancelled = cancelled)
            fallback?.let { send(root, it, downTime, false, cancelled = cancelled || handled) }
        }
    }

    private fun press(code: Int, down: Boolean) {
        if (down) {
            if (code !in keys) keys[code] = HeldKey(code, target()).also { it.down() }
        } else keys.remove(code)?.up(false)
    }

    private fun send(root: View, code: Int, downTime: Long, down: Boolean, repeat: Int = 0, cancelled: Boolean = false): Boolean {
        val event = KeyEvent(downTime, SystemClock.uptimeMillis(), if (down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, code, repeat, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, if (cancelled) KeyEvent.FLAG_CANCELED else 0, InputDevice.SOURCE_KEYBOARD)
        return dispatch(root, event)
    }

    fun release() {
        keys.values.toList().forEach { it.up(true) }
        keys.clear()
        sticks.clear()
        scrollBy = 0f
    }

    companion object {
        private const val REPEAT_DELAY_MS = 400L
        private const val REPEAT_MS = 90L
        private const val SCROLL_MS = 130L
        private const val STICK_THRESHOLD = .55f

        internal fun padDirections(x: Float, y: Float): Set<Int> = when {
            maxOf(abs(x), abs(y)) < STICK_THRESHOLD -> emptySet()
            abs(x) > abs(y) -> setOf(if (x > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT)
            else -> setOf(if (y > 0) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP)
        }

        internal fun padKey(control: InputControl): Int? = when (control) {
            InputControl.A -> KeyEvent.KEYCODE_BUTTON_A
            InputControl.B -> KeyEvent.KEYCODE_BUTTON_B
            InputControl.X -> KeyEvent.KEYCODE_BUTTON_X
            InputControl.Y -> KeyEvent.KEYCODE_BUTTON_Y
            InputControl.LB -> KeyEvent.KEYCODE_BUTTON_L1
            InputControl.RB -> KeyEvent.KEYCODE_BUTTON_R1
            InputControl.LT -> KeyEvent.KEYCODE_BUTTON_L2
            InputControl.RT -> KeyEvent.KEYCODE_BUTTON_R2
            InputControl.SELECT -> KeyEvent.KEYCODE_BUTTON_SELECT
            InputControl.START -> KeyEvent.KEYCODE_BUTTON_START
            InputControl.UP -> KeyEvent.KEYCODE_DPAD_UP
            InputControl.DOWN -> KeyEvent.KEYCODE_DPAD_DOWN
            InputControl.LEFT -> KeyEvent.KEYCODE_DPAD_LEFT
            InputControl.RIGHT -> KeyEvent.KEYCODE_DPAD_RIGHT
            else -> null
        }

        /** The input dispatcher adds these for real gamepads. */
        internal fun padFallback(code: Int): Int? = when (code) {
            KeyEvent.KEYCODE_BUTTON_A -> KeyEvent.KEYCODE_DPAD_CENTER
            KeyEvent.KEYCODE_BUTTON_B -> KeyEvent.KEYCODE_BACK
            else -> null
        }
    }
}
