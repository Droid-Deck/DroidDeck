package com.droiddeck.launcher.session

import android.content.Context
import android.os.Build
import android.os.PerformanceHintManager
import android.os.PowerManager
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.droiddeck.launcher.core.KernelFile
import com.droiddeck.launcher.gpu.SocNames
import com.droiddeck.launcher.wayland.WaylandCompositor
import java.io.File
import kotlin.math.abs

object GameThreadHints {
    private const val TAG = "GameThreadHints"
    private const val REPORT_MS = 50L
    private const val SCAN_EVERY = 20
    private const val ENTER = 0.6
    private const val LEAVE = 0.15
    private const val MAX_THREADS = 2
    private const val TOP_PROCESSES = 3
    private const val PACE_WINDOW_S = 3
    private const val PACE_LEAVE_S = 10
    private const val PACE_TOLERANCE = 0.08
    private const val PACED_SCAN_EVERY = 10

    private val NOT_GAMES = setOf("steam", "steamwebhelper")
    private const val MIN_PACED_FPS = 59.0
    private const val MIN_MEASURED_FPS = 10.0

    private val SOCS = setOf("CQ8725S", "SM8750", "SM8750P", "SM8550", "QCS8550")

    internal data class Timing(val targetNs: Long, val actualNs: Long)

    /** Programs that draw nothing, such as a headless benchmark, still need the boost. */
    private val UNMEASURED = Timing(targetNs = 10_000_000L, actualNs = 15_000_000L)

    private var worker: Thread? = null

    @Synchronized
    fun start(context: Context): String {
        if (!SessionPrefs.gameThreadHints(context)) return "game thread hints: off"
        if (Build.VERSION.SDK_INT < 31 || !supported(SocNames.model())) return "game thread hints: not on this chip"
        val hm = context.getSystemService(PerformanceHintManager::class.java)
            ?: return "game thread hints: no PerformanceHintManager"
        val pm = context.getSystemService(PowerManager::class.java)
        worker?.interrupt()
        worker = Thread({ run(hm, pm) }, "game-thread-hints").apply { isDaemon = true; start() }
        return "game thread hints: watching"
    }

    @Synchronized
    fun stop() {
        worker?.interrupt()
        worker = null
    }

    private fun run(hm: PerformanceHintManager, pm: PowerManager) {
        val scanner = Scanner()
        var session: PerformanceHintManager.Session? = null
        var boosted = emptySet<Int>()
        var targetNs = 0L
        val frames = ArrayDeque<Pair<Long, Long>>()
        var pacedFor = 0
        try {
            while (!Thread.currentThread().isInterrupted) {
                frames.addLast(WaylandCompositor.gameFrameCount() to System.nanoTime())
                if (frames.size > PACE_WINDOW_S + 1) frames.removeFirst()
                val fps = measuredFps(frames.first().first, frames.first().second, frames.last().first, frames.last().second)
                val refreshHz = SessionState.refreshHz.toDouble()
                val limit = frameLimit()
                val paced = frames.size > PACE_WINDOW_S && holdsPace(fps, refreshHz, limit)
                val timing = timing(fps, refreshHz, limit)
                pacedFor = if (paced) pacedFor + 1 else 0
                val busy = if (scanDue(pacedFor, boosted)) scanner.sample() else emptyMap()
                val spare = pm.isPowerSaveMode || pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_CRITICAL
                val next = when {
                    spare || pacedFor >= PACE_LEAVE_S -> emptySet()
                    paced -> pick(boosted, busy.filterKeys { it in boosted })
                    else -> pick(boosted, busy)
                }
                if (next != boosted) {
                    session = update(hm, session, next, timing.targetNs)
                    targetNs = timing.targetNs
                    boosted = if (session == null) emptySet() else next
                    Log.i(TAG, (if (session == null && next.isNotEmpty()) "no session for " else "boosting ") +
                        next.joinToString { "${readName("/proc/$it/comm")}/$it ${((busy[it] ?: 0.0) * 100).toInt()}%" }.ifEmpty { "nothing" } +
                        " (game ${fps.toInt()} fps${if (paced) ", holding pace" else ""})")
                }

                val active = session
                if (active == null) {
                    Thread.sleep(REPORT_MS * SCAN_EVERY)
                } else {
                    if (timing.targetNs != targetNs) {
                        active.updateTargetWorkDuration(timing.targetNs)
                        targetNs = timing.targetNs
                    }
                    repeat(SCAN_EVERY) {
                        if (Thread.currentThread().isInterrupted) return
                        active.reportActualWorkDuration(timing.actualNs)
                        Thread.sleep(REPORT_MS)
                    }
                }
            }
        } catch (_: InterruptedException) {
        } catch (t: Throwable) {
            Log.w(TAG, "stopped", t)
        } finally {
            session?.close()
            scanner.close()
        }
    }

    private fun update(hm: PerformanceHintManager, session: PerformanceHintManager.Session?, tids: Set<Int>, targetNs: Long): PerformanceHintManager.Session? {
        session?.close()
        if (tids.isEmpty()) return null
        return try {
            hm.createHintSession(tids.toIntArray(), targetNs)
        } catch (t: RuntimeException) {
            Log.w(TAG, "createHintSession", t)
            null
        }
    }

    internal fun supported(soc: String): Boolean = SocNames.normalizedModel(soc) in SOCS

    internal fun holdsPace(fps: Double, refreshHz: Double, limit: Int = 0): Boolean {
        if (fps < MIN_MEASURED_FPS || refreshHz <= 0) return false
        if (limitApplies(limit, refreshHz)) return near(fps, limit.toDouble())
        if (fps < MIN_PACED_FPS) return false
        return (1..4).any { k -> refreshHz / k >= MIN_PACED_FPS && near(fps, refreshHz / k) }
    }

    internal fun timing(fps: Double, refreshHz: Double, limit: Int = 0): Timing {
        if (!(fps >= MIN_MEASURED_FPS) || refreshHz <= 0) return UNMEASURED
        val targetNs = frameNs(targetFps(fps, refreshHz, limit))
        val actualNs = frameNs(fps)
        return Timing(targetNs, if (holdsPace(fps, refreshHz, limit)) minOf(actualNs, targetNs) else actualNs)
    }

    internal fun measuredFps(firstCount: Long, firstNs: Long, lastCount: Long, lastNs: Long): Double =
        if (lastNs <= firstNs || lastCount <= firstCount) 0.0 else (lastCount - firstCount) * 1e9 / (lastNs - firstNs)

    private fun targetFps(fps: Double, refreshHz: Double, limit: Int): Double =
        if (limitApplies(limit, refreshHz)) limit.toDouble()
        else (4 downTo 1).map { refreshHz / it }
            .firstOrNull { it >= MIN_PACED_FPS && fps < it * (1 + PACE_TOLERANCE) } ?: refreshHz

    private fun limitApplies(limit: Int, refreshHz: Double) = limit > 0 && limit <= refreshHz + 0.5

    private fun frameNs(fps: Double) = (1e9 / fps).toLong()

    /** While the game holds its pace nothing gets boosted; a rare scan keeps the share each thread is compared with. */
    internal fun scanDue(pacedFor: Int, boosted: Set<Int>): Boolean =
        pacedFor < PACE_LEAVE_S || boosted.isNotEmpty() || pacedFor % PACED_SCAN_EVERY == 0

    private fun frameLimit(): Int = SessionState.fpsLimit.takeIf { it > 0 && SessionState.noSteam }
        ?: WaylandCompositor.refreshTargetFrameRate().coerceAtLeast(0)

    private fun near(fps: Double, rate: Double) = abs(fps - rate) < PACE_TOLERANCE * rate

    internal fun pick(boosted: Set<Int>, busy: Map<Int, Double>): Set<Int> =
        busy.entries
            .filter { (tid, share) -> share >= if (tid in boosted) LEAVE else ENTER }
            .sortedWith(compareByDescending<Map.Entry<Int, Double>> { it.key in boosted }.thenByDescending { it.value })
            .take(MAX_THREADS)
            .map { it.key }
            .toSet()

    private fun readName(path: String) = try { File(path).readText().trim() } catch (_: Exception) { "?" }

    private class Scanner : AutoCloseable {
        private val self = Process.myPid()
        private val hz = Os.sysconf(OsConstants._SC_CLK_TCK).toDouble()
        private var lastNs = 0L
        private var lastProcess = HashMap<Int, Long>()
        private var lastThread = HashMap<Int, Long>()
        private var lastBusy = HashMap<Int, Double>()
        private var processStats = HashMap<Int, KernelFile>()
        private var threadStats = HashMap<Int, KernelFile>()
        private val stat = ByteArray(2048)

        fun sample(): Map<Int, Double> {
            val now = System.nanoTime()
            val seconds = (now - lastNs) / 1e9
            lastNs = now
            val process = HashMap<Int, Long>()
            val openProcesses = HashMap<Int, KernelFile>()
            File("/proc").list()?.forEach { entry ->
                val pid = entry.toIntOrNull() ?: return@forEach
                val file = processStats.remove(pid) ?: KernelFile("/proc/$pid/stat")
                cpuTicks(file)?.let { process[pid] = it; openProcesses[pid] = file }
            }
            processStats.values.forEach { it.close() }
            processStats = openProcesses
            val top = process.entries
                .map { (pid, ticks) -> pid to ticks - (lastProcess[pid] ?: ticks) }
                .filter { (pid, delta) -> delta > 0 && pid != self }
                .sortedByDescending { it.second }
                .asSequence()
                .filter { (pid, _) -> readName("/proc/$pid/comm") !in NOT_GAMES }
                .take(TOP_PROCESSES)
                .toList()
            lastProcess = process
            val thread = HashMap<Int, Long>()
            val busy = HashMap<Int, Double>()
            val openThreads = HashMap<Int, KernelFile>()
            for ((pid, _) in top) {
                File("/proc/$pid/task").list()?.forEach { entry ->
                    val tid = entry.toIntOrNull() ?: return@forEach
                    val file = threadStats.remove(tid) ?: KernelFile("/proc/$pid/task/$tid/stat")
                    val ticks = cpuTicks(file) ?: return@forEach
                    openThreads[tid] = file
                    thread[tid] = ticks
                    lastThread[tid]?.let { before -> busy[tid] = ((ticks - before) / hz / seconds + (lastBusy[tid] ?: 0.0)) / 2 }
                }
            }
            threadStats.values.forEach { it.close() }
            threadStats = openThreads
            lastThread = thread
            lastBusy = busy
            return busy
        }

        private fun cpuTicks(file: KernelFile): Long? = parseCpuTicks(stat, file.read(stat)).also { if (it == null) file.close() }

        override fun close() {
            processStats.values.forEach { it.close() }
            threadStats.values.forEach { it.close() }
        }
    }

    internal fun parseCpuTicks(stat: ByteArray, size: Int): Long? {
        if (size <= 0 || size > stat.size) return null
        // The task name can contain spaces and closing parentheses. Fields 14 and 15 are utime and stime.
        var pos = size - 1
        while (pos >= 0 && stat[pos] != ')'.code.toByte()) pos--
        if (pos < 0) return null
        pos += 2
        repeat(11) {
            while (pos < size && stat[pos] != ' '.code.toByte()) pos++
            pos++
        }
        var total = 0L
        repeat(2) {
            val start = pos
            var ticks = 0L
            while (pos < size && stat[pos] != ' '.code.toByte()) {
                val digit = stat[pos++].toInt() - '0'.code
                if (digit !in 0..9 || ticks > (Long.MAX_VALUE - digit) / 10) return null
                ticks = ticks * 10 + digit
            }
            if (pos == start || pos >= size || total > Long.MAX_VALUE - ticks) return null
            total += ticks
            pos++
        }
        return total
    }
}
