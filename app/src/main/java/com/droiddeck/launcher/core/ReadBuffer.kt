package com.droiddeck.launcher.core

import java.io.File
import java.io.FileInputStream

/** One buffer for reading many small files whole, grown to the largest. One thread per instance. */
class ReadBuffer(initial: Int = 8192) {
    var bytes = ByteArray(initial)
        private set

    /** The file's size in [bytes], or -1 when it cannot be read. */
    fun read(file: File): Int = try {
        FileInputStream(file).use { input ->
            var total = 0
            while (true) {
                if (total == bytes.size) bytes = bytes.copyOf(bytes.size * 2)
                val got = input.read(bytes, total, bytes.size - total)
                if (got < 0) break
                total += got
            }
            total
        }
    } catch (_: Exception) {
        -1
    }

    /** Whether [file] reads as exactly [expected]. */
    fun holds(file: File, expected: ByteArray): Boolean {
        if (read(file) != expected.size) return false
        for (i in expected.indices) if (bytes[i] != expected[i]) return false
        return true
    }
}
