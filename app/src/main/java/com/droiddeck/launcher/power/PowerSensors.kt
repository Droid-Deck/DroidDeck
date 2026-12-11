package com.droiddeck.launcher.power

import java.io.File

/**
 * The chip's temperature from the CPU and GPU thermal zones. The sensor the rest of the app uses can be closed to apps
 * by SELinux (it is on some handhelds), and every refused read is logged, so this picks zones an app may read and
 * falls back to the privileged reader only when there are none.
 */
internal class PowerSensors(private val privileged: SysFs?) {
    private val zones: List<String>
    private val direct: Boolean

    init {
        val all = File("/sys/class/thermal").listFiles { f -> f.name.startsWith("thermal_zone") }.orEmpty()
            .mapNotNull { z -> RealSysFs.read("${z.path}/type")?.let { type -> type to "${z.path}/temp" } }
            .filter { (type, _) -> SOC.any { type.startsWith(it) } }
            .map { it.second }
        val readable = all.filter { RealSysFs.read(it)?.toIntOrNull() != null }
        direct = readable.isNotEmpty()
        zones = if (direct) readable else all
    }

    fun socC(): Double? {
        val values = if (direct) zones.mapNotNull { RealSysFs.read(it)?.toIntOrNull() }
        else privileged?.readMany(zones)?.values?.mapNotNull { it?.toIntOrNull() }.orEmpty()
        val hottest = values.filter { it in 1..200_000 }.maxOrNull() ?: return null
        return if (hottest > 1000) hottest / 1000.0 else hottest.toDouble()
    }

    private companion object {
        val SOC = listOf("cpu-", "cpuss", "cpu", "gpuss", "gpu")
    }
}
