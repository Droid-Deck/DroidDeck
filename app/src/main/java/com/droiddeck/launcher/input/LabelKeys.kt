package com.droiddeck.launcher.input

class LabelKeys(
    private val sendText: ((String) -> Unit)? = null,
    private val layout: () -> GuestLayout? = { GuestLayout.active },
    private val sendKey: (code: Int, down: Boolean) -> Unit,
) {
    private val modifiers = LinkedHashSet<Int>()
    private val held = HashMap<Int, Int>()
    private var caps = false

    @Synchronized
    fun key(code: Int, down: Boolean) {
        if (code in PC_MODIFIERS) {
            if (down) modifiers += code else modifiers -= code
            sendKey(code, down)
            return
        }
        if (!down) {
            val sent = held.remove(code) ?: code
            if (sent != TEXT && sent !in held.values) sendKey(sent, false)
            return
        }
        if ((held[code] ?: TEXT) != TEXT) return
        if (code == KEY_CAPSLOCK) caps = !caps
        when (val typed = layout()?.typeLabel(code, modifiers)) {
            null -> press(code, code)
            is GuestLayout.Typed.Text -> if (sendText == null) press(code, code) else {
                held[code] = TEXT
                sendText(String(Character.toChars(if (caps) GuestLayout.caseFlipped(typed.ch) else typed.ch)))
            }
            is GuestLayout.Typed.Key -> {
                typed.toggles.forEach { (toggle, on) -> sendKey(toggle, on) }
                press(code, typed.evdev)
                typed.toggles.asReversed().forEach { (toggle, on) -> sendKey(toggle, !on) }
            }
        }
    }

    @Synchronized
    fun clear() {
        modifiers.clear()
        held.clear()
    }

    private fun press(code: Int, evdev: Int) {
        held[code] = evdev
        sendKey(evdev, true)
    }

    private companion object {
        const val TEXT = 0
        const val KEY_CAPSLOCK = 58
    }
}
