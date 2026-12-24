package com.droiddeck.launcher.gpu

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import com.droiddeck.launcher.core.KernelFiles
import com.droiddeck.launcher.core.SessionPart
import com.droiddeck.launcher.session.SessionState
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ClockLogComponent(
    private val logFile: File,
    private val paused: () -> Boolean = { SessionState.suspended },
) : SessionPart() {
    @Volatile private var running = false
    private var stopped = false
    private var thread: Thread? = null

    @Synchronized override fun start() {
        if (stopped || running) return
        running = true
        thread = Thread({ run() }, "clock-log").apply { isDaemon = true; start() }
    }

    @Synchronized override fun stop() {
        stopped = true
        running = false
        thread?.interrupt()
        thread = null
    }

    private fun run() {
        val policies = File("/sys/devices/system/cpu/cpufreq").listFiles { f -> f.name.startsWith("policy") }
            ?.sortedBy { it.name.removePrefix("policy").toIntOrNull() ?: 0 } ?: emptyList()
        val gpuCandidates = gpuSources()
        val gpu = gpuCandidates.firstOrNull { !it.startsWith("/proc/") && firstNumber(it) != null }
        val stepSources = GpuLimits.stepSources()
        val maxSources = GpuLimits.maxSources()
        val minSources = GpuLimits.minSources()
        val steps = GpuLimits.first(stepSources)
        val power = app().getSystemService(Context.POWER_SERVICE) as? PowerManager
        val time = SimpleDateFormat("HH:mm:ss", Locale.US)
        val stamp = Date()
        val line = StringBuilder(160)
        val nodes = KernelFiles()
        val policyNodes = policies.map { PolicyNodes(it) }
        var samples = 0
        try {
            val zeroCeilings = ArrayList<String>()
            fun probeCeilings(sources: List<String>, refreshZeros: Boolean): String? {
                if (refreshZeros) zeroCeilings.clear()
                for (path in sources) {
                    val value = nodes.firstNumber(path) ?: continue
                    if (value > 0L) return path
                    if (refreshZeros && value == 0L) zeroCeilings.add(path)
                }
                return null
            }
            var ceiling = probeCeilings(maxSources, refreshZeros = true)
            FileWriter(logFile, true).use { w ->
                w.write("== clocks: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.HARDWARE}), every ${PERIOD_MS / 1000}s\n")
                w.write("cpu policies: ${policies.joinToString { p -> p.name + " " + (File(p, "related_cpus").readTextOrNull()?.trim() ?: "?") }}\n")
                probeLines("gpu source", gpuCandidates).forEach { w.write(it + "\n") }
                w.write("gpu clock from: ${gpu ?: "nothing readable"}\n")
                (probeLines("gpu limit", stepSources, ::firstStep) + probeLines("gpu limit", maxSources, ::limit) +
                    probeLines("gpu limit", minSources, ::firstStep)).distinct().forEach { w.write(it + "\n") }
                limitLines(steps, ceiling, GpuLimits.first(minSources)).forEach { w.write(it + "\n") }
                w.flush()
                while (running && logFile.length() < MAX_BYTES) {
                    if (!paused()) {
                        stamp.time = System.currentTimeMillis()
                        line.setLength(0)
                        line.append(time.format(stamp))
                        for (p in policyNodes) {
                            val cur = nodes.firstNumber(p.current)
                            val max = nodes.firstNumber(p.limit)
                            if (p.hardwareMax == null || samples % HARDWARE_LIMIT_EVERY == 0) p.hardwareMax = nodes.firstNumber(p.hardwareLimit)
                            val hw = p.hardwareMax
                            line.append(' ').append(p.label).append(' ').append(mhz(cur)).append('/').append(mhz(max))
                            if (hw != null && max != null && max < hw) line.append("(of ${mhz(hw)})")
                        }
                        if (ceiling == null) {
                            val fullProbe = samples > 0 && samples % HARDWARE_LIMIT_EVERY == 0
                            if (fullProbe || zeroCeilings.isNotEmpty()) {
                                ceiling = probeCeilings(if (fullProbe) maxSources else zeroCeilings, fullProbe)
                                    ?.also { w.write("gpu ceiling from: $it\n") }
                            }
                        }
                        line.append(gpuField(gpu, ceiling, steps?.mhz?.last(), nodes::firstNumber))
                        if (power != null && Build.VERSION.SDK_INT >= 29) {
                            line.append(" | thermal ${power.currentThermalStatus}")
                            if (Build.VERSION.SDK_INT >= 30) {
                                val h = power.getThermalHeadroom(10)
                                if (!h.isNaN()) line.append(String.format(Locale.US, " headroom %.2f", h))
                            }
                        }
                        batteryTenths()?.let { line.append(String.format(Locale.US, " | battery %.1f C", it / 10.0)) }
                        w.write(line.append('\n').toString())
                        w.flush()
                        samples++
                    }
                    try { Thread.sleep(PERIOD_MS) } catch (e: InterruptedException) { break }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "clock log stopped: $e")
        } finally {
            nodes.close()
        }
    }

    private class PolicyNodes(policy: File) {
        val label = "p" + policy.name.removePrefix("policy")
        val current = File(policy, "scaling_cur_freq").path
        val limit = File(policy, "scaling_max_freq").path
        val hardwareLimit = File(policy, "cpuinfo_max_freq").path
        var hardwareMax: Long? = null
    }

    private fun batteryTenths(): Int? =
        app().registerReceiver(null, BATTERY_CHANGED_FILTER)
            ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)?.takeIf { it != Int.MIN_VALUE }

    companion object {
        private const val TAG = "SessionService"
        private const val PERIOD_MS = 2000L
        // Some Qualcomm kernels walk the caller's memory map to answer cpuinfo_max_freq.
        private const val HARDWARE_LIMIT_EVERY = 30
        private const val MAX_BYTES = 4L shl 20
        private val BATTERY_CHANGED_FILTER = IntentFilter(Intent.ACTION_BATTERY_CHANGED)

        private fun gpuSources(): List<String> {
            val list = mutableListOf(
                "/sys/kernel/ged/hal/current_freqency", "/sys/kernel/ged/hal/current_frequency",
                "/proc/gpufreqv2/gpufreq_status", "/proc/gpufreq/gpufreq_var_dump",
                "/sys/kernel/gpu/gpu_clock", "/sys/class/misc/mali0/device/cur_freq",
                "/sys/class/misc/mali0/device/clock", "/sys/class/kgsl/kgsl-3d0/clock_mhz",
                "/sys/class/kgsl/kgsl-3d0/gpu_clock", "/sys/class/kgsl/kgsl-3d0/gpuclk",
                "/sys/class/kgsl/kgsl-3d0/devfreq/cur_freq", "/sys/kernel/gpu/gpu_clock",
                "/sys/devices/platform/soc@0/3d00000.gpu/devfreq/3d00000.gpu/cur_freq",
            )
            listOf("kgsl-3d0", "3d00000.qcom,kgsl-3d0", "2c00000.qcom,kgsl-3d0", "5000000.qcom,kgsl-3d0", "5900000.qcom,kgsl-3d0")
                .forEach { list.add("/sys/class/devfreq/$it/cur_freq") }
            File("/sys/class/devfreq").list()?.sorted()?.forEach { node ->
                if (node.contains("mali", true) || node.contains("gpu", true)) list.add("/sys/class/devfreq/$node/cur_freq")
            }
            return list.distinct()
        }

        internal fun probeLines(label: String, sources: List<String>, read: (String) -> Long? = ::firstNumber): List<String> = sources.mapNotNull { source ->
            when {
                !File(source).exists() -> null
                read(source) != null -> "$label $source: readable"
                else -> "$label $source: refused"
            }
        }

        internal fun limitLines(steps: GpuLimits.Found?, ceiling: String?, floor: GpuLimits.Found?): List<String> = listOf(
            "gpu steps: " + (steps?.let { "${it.mhz.joinToString(" ")} MHz from ${it.path}" } ?: "nothing readable"),
            "gpu ceiling from: " + (ceiling ?: "nothing readable"),
            "gpu floor: " + (floor?.let { "${it.mhz.first()} MHz from ${it.path}" } ?: "nothing readable"),
        )

        internal fun gpuField(clock: String?, ceiling: String?, top: Long?, read: (String) -> Long? = ::firstNumber): String {
            if (clock == null && ceiling == null) return ""
            val field = StringBuilder(" | gpu ").append(mhz(clock?.let(read)))
            ceiling?.let(read)?.takeIf { it > 0 }?.let { max ->
                field.append('/').append(mhz(max))
                if (top != null && GpuLimits.mhz(max) < top) field.append("(of $top)")
            }
            return field.append(" MHz").toString()
        }

        private fun File.readTextOrNull(): String? = runCatching { readText() }.getOrNull()

        private fun firstNumber(path: String): Long? =
            runCatching { parseFirstUnsignedLong(File(path).readText()) }.getOrNull()

        internal fun parseFirstUnsignedLong(text: String): Long? {
            val len = text.length
            var i = 0
            while (i < len && text[i] !in '0'..'9') i++
            if (i >= len) return null
            var value = 0L
            while (i < len && text[i] in '0'..'9') {
                val digit = (text[i++] - '0').toLong()
                if (value > (Long.MAX_VALUE - digit) / 10L) return null
                value = value * 10L + digit
            }
            return value
        }

        internal fun limit(path: String): Long? = firstNumber(path)?.takeIf { it > 0 }

        internal fun firstStep(path: String): Long? = GpuLimits.read(path).firstOrNull()

        internal fun ceilingSource(sources: List<String>, read: (String) -> Long? = ::firstNumber): String? =
            sources.firstOrNull { read(it)?.let { value -> value > 0L } == true }

        private fun mhz(raw: Long?): String = raw?.let { GpuLimits.mhz(it).toString() } ?: "?"
    }
}
