package com.droiddeck.launcher.core

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile

/**
 * A /proc or /sys node read repeatedly through one descriptor; the kernel regenerates it on each read from the start.
 * Not for ordinary files: a replaced one would keep being read from its old inode. One thread per instance.
 */
class KernelFile(private val path: File) : Closeable {
    private var file: RandomAccessFile? = null

    constructor(path: String) : this(File(path))

    /** Bytes read into [buffer] (cut off at its size), or -1. */
    fun read(buffer: ByteArray): Int {
        // A descriptor of an exited task or a removed node fails for good; its successor needs a new one.
        val held = file != null
        val size = readOnce(buffer)
        return if (size < 0 && held) readOnce(buffer) else size
    }

    private fun readOnce(buffer: ByteArray): Int = try {
        val input = file ?: RandomAccessFile(path, "r").also { file = it }
        input.seek(0)
        var total = 0
        while (total < buffer.size) {
            val got = input.read(buffer, total, buffer.size - total)
            if (got <= 0) break
            total += got
        }
        total
    } catch (_: Exception) {
        close()
        -1
    }

    override fun close() {
        runCatching { file?.close() }
        file = null
    }
}

/** [KernelFile]s by path, read into one buffer. One thread per instance. */
class KernelFiles : Closeable {
    val buffer = ByteArray(4096)
    private val files = HashMap<String, KernelFile>()

    fun read(path: String): Int = files.getOrPut(path) { KernelFile(path) }.read(buffer)

    fun firstNumber(path: String): Long? = ProcBytes.firstNumber(buffer, 0, read(path)).takeIf { it >= 0 }

    override fun close() = files.values.forEach { it.close() }
}
