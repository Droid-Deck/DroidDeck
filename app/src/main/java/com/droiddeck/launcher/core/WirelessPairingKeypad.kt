package com.droiddeck.launcher.core

internal class WirelessPairingKeypad {
    var digits = ""
        private set
    val ready: Boolean get() = digits.length == LENGTH
    val display: String get() = digits.padEnd(LENGTH, '–')

    fun press(key: Int): Boolean {
        val next = when {
            key == DELETE -> digits.dropLast(1)
            key in 0..9 && !ready -> digits + key
            else -> digits
        }
        if (next == digits) return false
        digits = next
        return true
    }

    fun clear() {
        digits = ""
    }

    companion object {
        const val LENGTH = 6
        const val DELETE = 10
        const val SUBMIT = 11

        fun parseReply(text: CharSequence?): String? =
            text?.toString()?.trim()?.takeIf { it.length == LENGTH && it.all { digit -> digit in '0'..'9' } }
    }
}
