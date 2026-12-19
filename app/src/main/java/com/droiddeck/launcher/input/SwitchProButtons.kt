package com.droiddeck.launcher.input

import android.view.KeyEvent

/** Some handhelds report the letters on the caps instead of Android's standard button positions. */
internal class SwitchProButtons {
    var selectedDevice = ""
    private var swapped = false

    fun usesSwap(device: String, pad: PadState): Boolean {
        // A layout change must not send a held button's release to its neighbour.
        if (pad.isDown(PadState.A) || pad.isDown(PadState.B) || pad.isDown(PadState.X) || pad.isDown(PadState.Y)) return swapped
        return selectedDevice.isNotEmpty() && selectedDevice == device
    }

    fun keyCode(code: Int, slot: Int, device: String, pad: PadState): Int {
        if (slot != 0 || (selectedDevice.isEmpty() && !swapped)) return code
        val other = opposite(code)
        if (other == code) return code
        swapped = usesSwap(device, pad)
        return if (swapped) other else code
    }

    companion object {
        fun opposite(code: Int): Int = when (code) {
            KeyEvent.KEYCODE_BUTTON_A -> KeyEvent.KEYCODE_BUTTON_B
            KeyEvent.KEYCODE_BUTTON_B -> KeyEvent.KEYCODE_BUTTON_A
            KeyEvent.KEYCODE_BUTTON_X -> KeyEvent.KEYCODE_BUTTON_Y
            KeyEvent.KEYCODE_BUTTON_Y -> KeyEvent.KEYCODE_BUTTON_X
            else -> code
        }
    }
}
