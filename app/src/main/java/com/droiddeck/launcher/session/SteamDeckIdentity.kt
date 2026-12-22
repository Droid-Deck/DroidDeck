package com.droiddeck.launcher.session

import java.io.File

internal object SteamDeckIdentity {
    fun binds(dir: File, arch: String?, enabled: Boolean, room: Int = Int.MAX_VALUE): List<String> {
        if (!enabled) return emptyList()
        // Steam reads NUL-terminated device tree properties on ARM and DMI text on x86.
        val properties = when (arch) {
            "arm64" -> mapOf(
                "/proc/device-tree/compatible" to "Valve\u0000",
                "/proc/device-tree/model" to "Jupiter\u0000",
            )
            "x86_64" -> mapOf(
                "/sys/devices/virtual/dmi/id/sys_vendor" to "Valve\n",
                "/sys/devices/virtual/dmi/id/product_name" to "Jupiter\n",
            )
            else -> return emptyList()
        }
        if (properties.size > room) return emptyList()
        dir.mkdirs()
        return properties.map { (path, value) ->
            val file = File(dir, path.substringAfterLast('/'))
            file.writeText(value)
            "${file.path}:$path"
        }
    }
}
