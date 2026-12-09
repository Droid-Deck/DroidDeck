package com.droiddeck.launcher.power

/**
 * The performance mode some handhelds keep in their own settings, normally changed from the vendor's side menu, which
 * cannot be opened over a session. It sets the CPU and GPU floors, not the ceilings.
 */
internal object PowerDevice {
    private const val KEY = "performance_mode"

    fun read(writer: PowerWriter): Int? = writer.exec("settings get system $KEY")?.trim()?.toIntOrNull()

    fun readFanMode(writer: PowerWriter): Int? = writer.exec("settings get system fan_mode")?.trim()?.toIntOrNull()

    fun set(writer: PowerWriter, mode: Int): Boolean = writer.run("settings put system $KEY $mode")
}
