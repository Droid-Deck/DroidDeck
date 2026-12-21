package com.droiddeck.launcher.session

import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.util.Log
import com.droiddeck.launcher.core.SessionPart
import java.io.File
import kotlin.math.abs

class BatteryComponent(val dir: File, private val vpowerDir: File) : SessionPart() {
    @Volatile private var running = false
    private var thread: Thread? = null
    private val runtimeEstimator = BatteryRuntimeEstimator()
    private var lastDischarging: Boolean? = null
    private val writeLock = Any()
    private val lastWritten = HashMap<File, String>()
    private var ueventDirty = true
    private val batDir = File(dir, "BAT1")
    private val modelName = android.os.Build.MODEL.replace(' ', '_')
    private val manufacturer = android.os.Build.MANUFACTURER.replace(' ', '_')

    override fun start() {
        synchronized(writeLock) {
            lastWritten.clear()
            ueventDirty = true
        }
        File(dir, "BAT0").deleteRecursively()
        running = true
        write()
        thread = Thread({
            while (running) {
                try { Thread.sleep(PERIOD_MS) } catch (e: InterruptedException) { break }
                if (running) write()
            }
        }, "battery-sysfs").apply { isDaemon = true; start() }
        Log.i(TAG, "battery: BAT1 written to ${dir.path} every ${PERIOD_MS / 1000} s")
    }

    override fun stop() {
        running = false
        thread?.interrupt()
        thread = null
        synchronized(writeLock) {
            lastWritten.clear()
            ueventDirty = true
        }
        for (name in VPOWER_FILES) File(vpowerDir, name).delete()
    }

    internal fun write() = synchronized(writeLock) {
        val ctx = app() ?: return@synchronized
        try {
            val bm = ctx.getSystemService(BatteryManager::class.java)
            val sticky: Intent? = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val status = sticky?.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN) ?: BatteryManager.BATTERY_STATUS_UNKNOWN
            val level = sticky?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = sticky?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.takeIf { it > 0 } ?: 100
            val pct = if (level >= 0) level * 100 / scale else (bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 50)
            val voltageUv = ((sticky?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0).toLong() * 1000L).takeIf { it > 0 } ?: 3_800_000L
            val tempDeci = sticky?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
            val tech = sticky?.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY)?.takeIf { it.isNotBlank() } ?: "Li-ion"
            val chargeNowUah = bm?.getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)?.takeIf { it > 0 && it != Long.MIN_VALUE } ?: 0L
            val currentNowUa = toMicroamps(bm?.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)?.takeIf { it != Long.MIN_VALUE } ?: 0L)
            val currentAvgUa = toMicroamps(bm?.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE)?.takeIf { it != Long.MIN_VALUE && it != 0L } ?: 0L)
                .takeIf { it != 0L } ?: currentNowUa
            val discharging = status == BatteryManager.BATTERY_STATUS_DISCHARGING || status == BatteryManager.BATTERY_STATUS_NOT_CHARGING
            if (lastDischarging != null && lastDischarging != discharging) runtimeEstimator.reset()
            lastDischarging = discharging
            val currentForRuntimeUa = currentNowUa.takeIf { it != 0L } ?: currentAvgUa
            val chargeFullUah = if (chargeNowUah > 0 && pct > 0) chargeNowUah * 100 / pct else 0L
            val energyNowUwh = chargeNowUah * voltageUv / 1_000_000L
            val energyFullUwh = chargeFullUah * voltageUv / 1_000_000L
            val powerNowUw = abs(currentNowUa) * voltageUv / 1_000_000L
            val runtimeHours = if (discharging)
                runtimeEstimator.estimateHours(chargeNowUah.toDouble(), currentForRuntimeUa.toDouble())
            else null
            val timeToEmptyS = BatteryRuntimeEstimator.secondsFromHours(runtimeHours)
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING
            val timeToFullS = if (charging && chargeFullUah > chargeNowUah && abs(currentAvgUa) > 0) (chargeFullUah - chargeNowUah) * 3600L / abs(currentAvgUa) else 0L
            val statusText = when (status) {
                BatteryManager.BATTERY_STATUS_CHARGING -> if (pct >= 100) "Full" else "Charging"
                BatteryManager.BATTERY_STATUS_DISCHARGING -> "Discharging"
                BatteryManager.BATTERY_STATUS_FULL -> "Full"
                BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "Not charging"
                else -> "Unknown"
            }
            val capacityLevel = when {
                status == BatteryManager.BATTERY_STATUS_FULL || pct >= 100 -> "Full"
                pct <= 5 -> "Critical"
                pct <= 15 -> "Low"
                else -> "Normal"
            }
            if (!batDir.isDirectory) batDir.mkdirs()
            val attrs = linkedMapOf(
                "type" to "Battery",
                "present" to "1",
                "status" to statusText,
                "capacity" to pct.toString(),
                "capacity_level" to capacityLevel,
                "technology" to tech,
                "voltage_now" to voltageUv.toString(),
                "voltage_min_design" to voltageUv.toString(),
                "current_now" to currentNowUa.toString(),
                "current_avg" to currentAvgUa.toString(),
                "charge_now" to chargeNowUah.toString(),
                "charge_full" to chargeFullUah.toString(),
                "charge_full_design" to chargeFullUah.toString(),
                "energy_now" to energyNowUwh.toString(),
                "energy_full" to energyFullUwh.toString(),
                "energy_full_design" to energyFullUwh.toString(),
                "power_now" to powerNowUw.toString(),
                "time_to_empty_now" to timeToEmptyS.toString(),
                "time_to_empty_avg" to timeToEmptyS.toString(),
                "time_to_full_now" to timeToFullS.toString(),
                "time_to_full_avg" to timeToFullS.toString(),
                "temp" to tempDeci.toString(),
                "model_name" to modelName,
                "manufacturer" to manufacturer,
                "scope" to "System",
            )
            for ((k, v) in attrs) {
                if (put(File(batDir, k), v + "\n")) ueventDirty = true
            }
            val ueventFile = File(batDir, "uevent")
            if (ueventDirty || !ueventFile.isFile) {
                ueventDirty = true
                val uevent = StringBuilder("POWER_SUPPLY_NAME=BAT1\n")
                for ((k, v) in attrs) uevent.append("POWER_SUPPLY_").append(k.uppercase()).append('=').append(v).append('\n')
                put(ueventFile, uevent.toString())
                ueventDirty = false
            }
            val plugged = (sticky?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
            if (!vpowerDir.isDirectory) vpowerDir.mkdirs()
            val vpower = linkedMapOf(
                "ac_status" to if (plugged) "Connected" else "Disconnected",
                "battery_percent" to "%.2f".format(java.util.Locale.ROOT, pct.toDouble()),
                "battery_status" to statusText,
                "secs_until_battery_full" to (if (timeToFullS > 0) timeToFullS else -1L).toString(),
                "secs_until_shutdown_request" to (if (timeToEmptyS > 0) timeToEmptyS else -1L).toString(),
            )
            for ((k, v) in vpower) put(File(vpowerDir, k), v + "\n")
        } catch (t: Throwable) {
            Log.w(TAG, "battery: could not write", t)
        }
    }

    private fun put(target: File, text: String): Boolean {
        if (lastWritten[target] == text && target.isFile) return false
        lastWritten.remove(target)
        val tmp = File(target.parentFile, "." + target.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(target)) { target.writeText(text); tmp.delete() }
        lastWritten[target] = text
        return true
    }

    companion object {
        private const val TAG = "SessionService"
        internal fun toMicroamps(raw: Long): Long = BatteryRuntimeEstimator.toMicroamps(raw)
        private const val PERIOD_MS = 5_000L
        private val VPOWER_FILES = listOf(
            "ac_status", "battery_percent", "battery_status",
            "secs_until_battery_full", "secs_until_shutdown_request",
        )
    }
}
