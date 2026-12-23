package com.droiddeck.launcher.core

/** Parsers for the text the kernel prints, on the bytes as read, without building strings. */
object ProcBytes {
    fun startsWith(text: ByteArray, at: Int, end: Int, key: ByteArray): Boolean {
        if (at < 0 || end - at < key.size) return false
        for (i in key.indices) if (text[at + i] != key[i]) return false
        return true
    }

    fun lineEnd(text: ByteArray, from: Int, size: Int): Int {
        var i = from
        while (i < size && text[i] != NEWLINE) i++
        return i
    }

    /** The value of a `Name:   123 kB` line from just after its name, or -1. */
    fun kbValue(text: ByteArray, from: Int, end: Int): Long {
        var i = from
        while (i < end && (text[i] == SPACE || text[i] == TAB)) i++
        if (i == from) return -1
        val start = i
        var value = 0L
        while (i < end && isDigit(text[i])) {
            val digit = text[i++] - ZERO
            if (value > (Long.MAX_VALUE - digit) / 10) return -1
            value = value * 10 + digit
        }
        val unit = i > start && end - i >= 3 && text[i] == SPACE && text[i + 1] == K && text[i + 2] == B
        return if (unit) value else -1
    }

    /** The first run of digits, or -1 when there is none or it does not fit a Long. */
    fun firstNumber(text: ByteArray, from: Int, end: Int): Long {
        var i = from
        while (i < end && !isDigit(text[i])) i++
        if (i >= end) return -1
        var value = 0L
        while (i < end && isDigit(text[i])) {
            val digit = text[i++] - ZERO
            if (value > (Long.MAX_VALUE - digit) / 10) return -1
            value = value * 10 + digit
        }
        return value
    }

    private fun isDigit(byte: Byte) = byte >= ZERO && byte <= NINE

    private const val ZERO = '0'.code.toByte()
    private const val NINE = '9'.code.toByte()
    private const val SPACE = ' '.code.toByte()
    private const val TAB = '\t'.code.toByte()
    private const val NEWLINE = '\n'.code.toByte()
    private const val K = 'k'.code.toByte()
    private const val B = 'B'.code.toByte()
}
