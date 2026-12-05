package com.droiddeck.launcher.input

/** Combine button state across devices without interrupting another mouse's drag. */
internal class MouseButtonMasks(private val changed: (Int, Int) -> Unit) {
    private val devices = mutableMapOf<Int, Int>()
    private var combined = 0

    fun update(device: Int, mask: Int) {
        if (mask == 0) devices.remove(device) else devices[device] = mask
        val next = devices.values.fold(0) { all, buttons -> all or buttons }
        if (next != combined) {
            val edges = combined xor next
            combined = next
            changed(edges, next)
        }
    }

    fun edge(device: Int, button: Int, down: Boolean) {
        val old = devices[device] ?: 0
        update(device, if (down) old or button else old and button.inv())
    }

    fun clear() {
        devices.clear()
        combined = 0
    }
}
