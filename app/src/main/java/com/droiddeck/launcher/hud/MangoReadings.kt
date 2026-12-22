package com.droiddeck.launcher.hud

import android.os.Environment
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.session.BatteryRuntimeEstimator
import java.io.BufferedReader
import java.io.File
import java.io.FileReader
import kotlin.math.abs
import kotlin.math.roundToInt

internal fun hotterHudTemperature(cpuC: Int?, gpuC: Int?): Int? =
    when {
        cpuC == null -> gpuC
        gpuC == null -> cpuC
        else -> maxOf(cpuC, gpuC)
    }

internal class MangoReadings(
    private val sessionDir: File,
    private val rootDir: File,
    private val gpuSampleAfterMs: Long = 0L,
) {
    class Cpu(val percent: Int, val perCore: IntArray)
    class Memory(val usedBytes: Long, val totalBytes: Long, val swapUsedBytes: Long, val swapTotalBytes: Long)
    class Battery(val percent: Int?, val watts: Float, val charging: Boolean, val runtimeText: String?)

    private val batteryRuntimeEstimator = BatteryRuntimeEstimator()
    private var lastBatteryDischarging: Boolean? = null

    private val cpuLock = Any()
    private val cpuTimes = HashMap<String, LongArray>()
    private val cpuPercents = HashMap<String, Int>()
    private var primeCpu = false

    fun pauseCpu() = synchronized(cpuLock) {
        cpuTimes.clear()
        cpuPercents.clear()
        primeCpu = true
    }

    fun pauseBattery() {
        batteryRuntimeEstimator.reset()
        lastBatteryDischarging = null
    }

    @JvmOverloads
    fun cpu(stat: File = statFile()): Cpu? = synchronized(cpuLock) {
        val statFields = LongArray(10)
        var total: Int? = null
        val cores = ArrayList<Int>()
        val ok = runCatching {
            stat.bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("cpu")) break
                    val keyEnd = line.indexOfFirst { it == ' ' || it == '\t' }
                    if (keyEnd <= 0) continue
                    val count = parseLongFields(line, keyEnd, statFields)
                    if (count < 10) continue
                    val key = line.substring(0, keyEnd)
                    val percent = cpuPercent(key, statFields)
                    if (key == "cpu") total = percent else cores.add(percent)
                }
            }
        }.isSuccess
        if (!ok) return null
        if (primeCpu && total != null) {
            primeCpu = false
            return null
        }
        total?.let { Cpu(it, cores.toIntArray()) }
    }

    private fun statFile(): File =
        File(sessionDir, "proc-stat").takeIf { !File("/proc/stat").canRead() && it.isFile } ?: File("/proc/stat")

    private fun cpuPercent(key: String, v: LongArray): Int {
        val user = v[0] - v[8]
        val nice = v[1] - v[9]
        val systemAll = v[2] + v[5] + v[6]
        val idleAll = v[3] + v[4]
        val virt = v[8] + v[9]
        val totalTime = user + nice + systemAll + idleAll + v[7] + virt
        val last = cpuTimes.getOrPut(key) { LongArray(6) }
        val pUser = (user - last[0]).coerceAtLeast(0L)
        val pNice = (nice - last[1]).coerceAtLeast(0L)
        val pSys = (systemAll - last[2]).coerceAtLeast(0L)
        val pSteal = (v[7] - last[3]).coerceAtLeast(0L)
        val pVirt = (virt - last[4]).coerceAtLeast(0L)
        val totalPeriod = (totalTime - last[5]).coerceAtLeast(0L).toFloat()
        last[0] = user
        last[1] = nice
        last[2] = systemAll
        last[3] = v[7]
        last[4] = virt
        last[5] = totalTime
        if (totalPeriod == 0f) return cpuPercents[key] ?: 0
        val busy = pNice * 100f / totalPeriod + pUser * 100f / totalPeriod +
            pSys * 100f / totalPeriod + (pSteal + pVirt) * 100f / totalPeriod
        return busy.coerceIn(0f, 100f).toInt().also { cpuPercents[key] = it }
    }

    fun cpuTempC(): Int? = externalCpuTemp() ?: hardwareCpuTempC()

    private fun hardwareCpuTempC(): Int? {
        var sum = 0f
        var count = 0
        for (zone in LinuxRuntime.cpuTempZones()) {
            val milli = readLong(File(zone, "temp")) ?: continue
            sum += milli / 1000f
            count++
        }
        return if (count == 0) null else (sum / count).toInt()
    }

    /** Optional ADB helper feed: /sdcard/DroidDeck/cpu-temp, written from the host while a session runs. */
    private fun externalCpuTemp(): Int? {
        val file = File(Environment.getExternalStorageDirectory(), "DroidDeck/cpu-temp")
        if (!file.isFile || System.currentTimeMillis() - file.lastModified() > CPU_TEMP_FRESH_MS) return null
        return readFloat(file)?.takeIf { it.isFinite() && it in -20f..150f }?.roundToInt()
    }

    fun gpuPercent(): Int? {
        val feed = fresh(File(sessionDir, "sys/kgsl-3d0/perf_now"), afterMs = gpuSampleAfterMs)
        val source = feed ?: LinuxRuntime.gpuLoadSource()?.let(::File) ?: return null
        return leadingNumber(source)?.toInt()?.coerceIn(0, 100)
    }

    fun gpuClockMhz(): Int? {
        val feed = fresh(File(sessionDir, "sys/kgsl-3d0/cur_freq"))
        val source = feed ?: listOf("$KGSL/devfreq/cur_freq", "$KGSL/gpuclk").map(::File).firstOrNull { it.canRead() } ?: return null
        val hz = leadingNumber(source) ?: return null
        return (hz / 1_000_000.0).toInt().takeIf { it > 0 }
    }

    fun gpuTempC(): Int? {
        val milli = LinuxRuntime.gpuTempSource()?.let { readLong(File(it)) } ?: return null
        return (milli / 1000.0).toInt()
    }

    /** Reuse the HUD's hardware sensors, not its optional external ADB file on the power worker. */
    fun chipTempC(): Int? = hotterHudTemperature(hardwareCpuTempC(), gpuTempC())

    @JvmOverloads
    fun memory(meminfo: File = File("/proc/meminfo")): Memory? {
        var total = -1L
        var available = -1L
        var swapTotal = -1L
        var swapFree = -1L
        runCatching {
            meminfo.bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    when {
                        total < 0 && line.startsWith("MemTotal:") ->
                            total = parseFirstLong(line, 9) ?: -1L
                        available < 0 && line.startsWith("MemAvailable:") ->
                            available = parseFirstLong(line, 13) ?: -1L
                        swapTotal < 0 && line.startsWith("SwapTotal:") ->
                            swapTotal = parseFirstLong(line, 10) ?: -1L
                        swapFree < 0 && line.startsWith("SwapFree:") ->
                            swapFree = parseFirstLong(line, 9) ?: -1L
                    }
                    if (total >= 0 && available >= 0 && swapTotal >= 0 && swapFree >= 0) break
                }
            }
        }
        if (total < 0 || available < 0) return null
        val st = swapTotal.coerceAtLeast(0L)
        val sf = swapFree.coerceAtLeast(0L)
        return Memory((total - available) * 1024, total * 1024, (st - sf) * 1024, st * 1024)
    }

    /** The KGSL total DroidDeck shares with the session (GpuMemComponent). */
    fun vramBytes(): Long? = fresh(File(rootDir, VRAM_FILE), VRAM_FRESH_MS)?.let(::readLong)?.takeIf { it > 0 }

    fun battery(): Battery? {
        val dirs = File(sessionDir, "sys/power_supply").listFiles { f -> f.name.contains("BAT") }?.sortedBy { it.name }?.take(2)
        if (dirs.isNullOrEmpty()) return null

        var weightedChargeNow = 0.0
        var weightedChargeFull = 0.0
        var allHaveWeightedCharge = true
        val perBatteryPercents = ArrayList<Int>()
        var runtimeChargeUah = 0.0
        var runtimeChargeComplete = true
        var aggregateCurrentUa = 0.0
        var currentComplete = true
        var watts = 0.0
        var anyDischarging = false
        var anyChargingStatus = false
        var allFull = true
        var suppliedRuntimeSeconds: Long? = null

        for (dir in dirs) {
            val status = readFirstLine(File(dir, "status"))
            val isDischarging = status == "Discharging" || status == "Not charging"
            if (isDischarging) anyDischarging = true
            if (status == "Charging" || status == "Unknown") anyChargingStatus = true
            if (status != "Full") allFull = false

            val chargeNowFile = File(dir, "charge_now")
            val chargeFullFile = File(dir, "charge_full")
            val energyNowFile = File(dir, "energy_now")
            val energyFullFile = File(dir, "energy_full")
            val voltageFile = File(dir, "voltage_now")
            val chargeNow = if (chargeNowFile.isFile) readFloat(chargeNowFile)?.toDouble() else null
            val chargeFull = if (chargeFullFile.isFile) readFloat(chargeFullFile)?.toDouble() else null
            val energyNow = if (energyNowFile.isFile) readFloat(energyNowFile)?.toDouble() else null
            val energyFull = if (energyFullFile.isFile) readFloat(energyFullFile)?.toDouble() else null
            val voltageUv = if (voltageFile.isFile) readFloat(voltageFile)?.toDouble() else null

            val nowForPercent: Double? = when {
                chargeNow != null && chargeNow >= 0.0 -> chargeNow
                energyNow != null && voltageUv != null -> BatteryRuntimeEstimator.chargeMicroampHoursFromEnergy(energyNow, voltageUv)
                else -> null
            }
            val fullForPercent: Double? = when {
                chargeFull != null && chargeFull > 0.0 -> chargeFull
                energyFull != null && voltageUv != null -> BatteryRuntimeEstimator.chargeMicroampHoursFromEnergy(energyFull, voltageUv)
                else -> null
            }
            if (nowForPercent != null && fullForPercent != null && fullForPercent > 0.0) {
                weightedChargeNow += nowForPercent
                weightedChargeFull += fullForPercent
                perBatteryPercents += (nowForPercent * 100.0 / fullForPercent).roundToInt().coerceIn(0, 100)
            } else {
                allHaveWeightedCharge = false
                readFloat(File(dir, "capacity"))?.roundToInt()?.coerceIn(0, 100)?.let { perBatteryPercents += it }
            }

            when {
                chargeNow != null && chargeNow >= 0.0 -> runtimeChargeUah += chargeNow
                energyNow != null && voltageUv != null ->
                    BatteryRuntimeEstimator.chargeMicroampHoursFromEnergy(energyNow, voltageUv)?.let { runtimeChargeUah += it }
                        ?: run { runtimeChargeComplete = false }
                else -> runtimeChargeComplete = false
            }

            if (dirs.size == 1) {
                suppliedRuntimeSeconds = readLong(File(dir, "time_to_empty_avg"))?.takeIf { it > 0L }
                    ?: readLong(File(dir, "time_to_empty_now"))?.takeIf { it > 0L }
                    ?: suppliedRuntimeSeconds
            }

            val currentFile = File(dir, "current_now")
            val powerFile = File(dir, "power_now")
            val currentNow = if (currentFile.isFile) readFloat(currentFile)?.toDouble() else null
            val powerNow = if (powerFile.isFile && (isDischarging || (currentNow == null && voltageUv != null))) {
                readFloat(powerFile)?.toDouble()
            } else null
            val currentForEta = when {
                currentNow != null -> abs(currentNow)
                powerNow != null && voltageUv != null -> BatteryRuntimeEstimator.currentMicroampsFromPower(powerNow, voltageUv)
                else -> null
            }
            if (currentForEta == null) currentComplete = false else aggregateCurrentUa += currentForEta

            if (isDischarging) {
                if (powerNow != null) watts += abs(powerNow) / 1_000_000.0
                else if (currentNow != null && voltageUv != null) watts += abs(currentNow * voltageUv) / 1_000_000_000_000.0
            }
        }

        val percent = when {
            allHaveWeightedCharge && weightedChargeFull > 0.0 -> (weightedChargeNow * 100.0 / weightedChargeFull).roundToInt().coerceIn(0, 100)
            perBatteryPercents.isNotEmpty() -> perBatteryPercents.average().roundToInt().coerceIn(0, 100)
            else -> null
        }
        if (lastBatteryDischarging != null && lastBatteryDischarging != anyDischarging) {
            batteryRuntimeEstimator.reset()
        }
        lastBatteryDischarging = anyDischarging
        val estimatedHours = if (anyDischarging && runtimeChargeComplete && currentComplete)
            batteryRuntimeEstimator.estimateHours(runtimeChargeUah, aggregateCurrentUa) else null
        val runtimeHours = suppliedRuntimeSeconds?.let { it / 3600.0 } ?: estimatedHours
        val charging = !anyDischarging && anyChargingStatus
        val runtimeText = when {
            anyDischarging -> BatteryRuntimeEstimator.formatDuration(runtimeHours)
            charging -> "Charging"
            allFull -> "Full"
            else -> null
        }
        return Battery(percent, if (anyDischarging) watts.toFloat() else 0f, charging, runtimeText)
    }

    private fun fresh(file: File, maxAgeMs: Long = FEED_FRESH_MS, afterMs: Long = 0L): File? {
        if (!file.isFile) return null
        val modified = file.lastModified()
        return file.takeIf { modified > afterMs && System.currentTimeMillis() - modified < maxAgeMs }
    }


    companion object {
        private const val KGSL = "/sys/class/kgsl/kgsl-3d0"
        const val VRAM_FILE = "run/droiddeck-hud/gpu-mem"
        private const val FEED_FRESH_MS = 10_000L
        private const val VRAM_FRESH_MS = 15_000L
        private const val CPU_TEMP_FRESH_MS = 10_000L

        private fun readFirstLine(file: File): String? = runCatching {
            BufferedReader(FileReader(file), 256).use { it.readLine() }
        }.getOrNull()

        private fun readLong(file: File): Long? = readFirstLine(file)?.trim()?.toLongOrNull()
        private fun readFloat(file: File): Float? = readFirstLine(file)?.trim()?.toFloatOrNull()

        private fun parseFirstLong(line: String, start: Int): Long? {
            var i = start
            val len = line.length
            while (i < len && (line[i] == ' ' || line[i] == '\t')) i++
            var value = 0L
            var digits = 0
            while (i < len && line[i] in '0'..'9') {
                val d = (line[i] - '0').toLong()
                if (value > (Long.MAX_VALUE - d) / 10L) return null
                value = value * 10L + d
                digits++
                i++
            }
            return if (digits > 0) value else null
        }

        private fun parseLongFields(line: String, start: Int, out: LongArray): Int {
            var i = start
            val len = line.length
            var count = 0
            while (count < out.size) {
                while (i < len && (line[i] == ' ' || line[i] == '\t')) i++
                if (i >= len) break
                val tokenStart = i
                var value = 0L
                var valid = true
                while (i < len && line[i] != ' ' && line[i] != '\t') {
                    val c = line[i]
                    if (c in '0'..'9') {
                        val d = (c - '0').toLong()
                        if (value > (Long.MAX_VALUE - d) / 10L) valid = false
                        else value = value * 10L + d
                    } else {
                        valid = false
                    }
                    i++
                }
                out[count++] = if (valid && i > tokenStart) value else 0L
            }
            return count
        }

        fun leadingNumber(file: File): Double? {
            val line = readFirstLine(file) ?: return null
            var i = 0
            val len = line.length
            while (i < len && line[i].isWhitespace()) i++
            val start = i
            if (i < len && line[i] == '-') i++
            val intStart = i
            while (i < len && line[i] in '0'..'9') i++
            if (i == intStart) return null
            if (i + 1 < len && line[i] == '.' && line[i + 1] in '0'..'9') {
                i++
                while (i < len && line[i] in '0'..'9') i++
            }
            return line.substring(start, i).toDoubleOrNull()
        }
    }
}
