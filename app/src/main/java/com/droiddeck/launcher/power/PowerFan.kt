package com.droiddeck.launcher.power

/**
 * A fan the vendor's service lets DroidDeck set. [period] is the duty that means 100%; without it (some firmware has no
 * period node) only the device's own fan profiles are offered, since a duty could not be put on a scale.
 */
internal class FanInfo(val period: Int?)

/**
 * The fan follows the vendor's own mode setting: mode 6 holds the duty written to fan_speed, every other mode is the
 * vendor's profile and rewrites the duty within seconds. Those settings are not writable by an app, so they go through
 * the privileged writer.
 */
internal object PowerFan {
    private const val BASE = "/sys/class/gpio5_pwm2"
    private const val CUSTOM_MODE = 6
    private const val SMART_MODE = 4

    /**
     * The mode handed back at the end. A custom (manual) fan is never handed back: nothing would drive its duty any more
     * and the vendor curve would stay off, so it goes back to the device's Smart profile instead.
     */
    fun handBackMode(saved: FanSaved): String = if (saved.mode.trim().toIntOrNull() == CUSTOM_MODE) SMART_MODE.toString() else saved.mode

    fun detect(writer: PowerWriter): FanInfo? {
        val values = writer.readMany(listOf("$BASE/period", "$BASE/duty"))
        if (values["$BASE/duty"] == null || PowerDevice.readFanMode(writer) == null) return null
        return FanInfo(values["$BASE/period"]?.toIntOrNull()?.takeIf { it > 0 })
    }

    fun save(writer: PowerWriter): FanSaved? {
        val parts = writer.exec("echo \"$(settings get system fan_mode)|$(settings get system fan_speed)\"")?.split("|") ?: return null
        val mode = parts.getOrNull(0)?.trim()?.takeIf { it.toIntOrNull() != null } ?: return null
        return FanSaved(mode, parts.getOrNull(1)?.trim()?.takeIf { it.toIntOrNull() != null })
    }

    /** Percent as the fan sees it: duty over the period. */
    fun readPercent(writer: PowerWriter, info: FanInfo): Int? {
        val period = info.period ?: return null
        return writer.readMany(listOf("$BASE/duty"))["$BASE/duty"]?.toIntOrNull()?.let { (it * 100L / period).toInt().coerceIn(0, 100) }
    }

    fun set(writer: PowerWriter, info: FanInfo, percent: Int): Boolean {
        val period = info.period ?: return false
        val duty = (percent.coerceIn(0, 100) * period.toLong() / 100).toInt()
        return writer.run("settings put system fan_speed $duty\nsettings put system fan_mode $CUSTOM_MODE")
    }

    /** One of the device's own fan profiles. */
    fun setVendor(writer: PowerWriter, mode: Int): Boolean = writer.run("settings put system fan_mode $mode")

    fun restore(writer: PowerWriter, saved: FanSaved): Boolean {
        val speed = if (saved.speed == null) "settings delete system fan_speed" else "settings put system fan_speed ${saved.speed}"
        return writer.run("settings put system fan_mode ${handBackMode(saved)}\n$speed")
    }

    /** What a profile may ask for, given how hot the chip is: a hot chip is never left with a quiet fan. */
    fun safe(percent: Int, socC: Double?, thermalStatus: Int = 0): Int {
        val byTemp = when {
            socC == null -> percent
            socC >= 90 -> 100
            socC >= 82 -> maxOf(percent, 60)
            socC >= 75 -> maxOf(percent, 30)
            else -> percent
        }
        // Android's own thermal status (3 = severe) sees skin and battery sensors that sysfs does not show apps.
        val byStatus = if (thermalStatus >= 3) maxOf(byTemp, 50) else byTemp
        return maxOf(byStatus, MIN_PERCENT).coerceIn(0, 100)
    }

    /** Below this the fan on these handhelds stalls instead of turning slowly. */
    const val MIN_PERCENT = 10
}
