package com.droiddeck.launcher.core

import java.io.File

object MemoryStall {
    private const val FULL_AVG10 = 0.5

    fun now(): Boolean = runCatching { stalling(File("/proc/pressure/memory").readText()) }.getOrDefault(false)

    fun stalling(pressure: String): Boolean = pressure.lineSequence()
        .firstOrNull { it.startsWith("full ") }
        ?.split(' ')
        ?.firstOrNull { it.startsWith("avg10=") }
        ?.removePrefix("avg10=")
        ?.toDoubleOrNull()
        ?.let { it >= FULL_AVG10 } ?: false
}
