package com.droiddeck.launcher.session

import android.os.SystemClock
import android.util.Log
import com.droiddeck.launcher.core.SessionPart
import java.io.File
import java.io.FileInputStream

class CpuStatComponent @JvmOverloads constructor(
    val file: File,
    private val cpuRoot: File = File("/sys/devices/system/cpu"),
    private val procStat: File = File("/proc/stat"),
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
) : SessionPart() {
    @Volatile private var running = false
    private var thread: Thread? = null
    private val cores = (0 until coreCount(cpuRoot)).toList()
    private val idleTimeFiles: Array<Array<File>?> = Array(cores.size) { core -> discoverIdleFiles(cpuRoot, core) }
    private val readBuf = ByteArray(64)
    private val outputBuf = StringBuilder(512)
    private val tmpFile = File(file.parentFile, file.name + ".tmp")
    private val busy = LongArray(cores.size)
    private val idle = LongArray(cores.size)
    private val lastIdleUs = LongArray(cores.size)
    private val hasBaseline = BooleanArray(cores.size)
    private var lastMs = 0L
    private val bootSeconds = (System.currentTimeMillis() - nowMs()) / 1000

    fun prepare(): Boolean {
        if (procStat.canRead() || cores.isEmpty() || idleUs(0) == null) return false
        lastMs = nowMs()
        for (i in cores) {
            val us = idleUs(i)
            if (us != null) {
                lastIdleUs[i] = us
                hasBaseline[i] = true
            }
        }
        write()
        Log.i(TAG, "hud: /proc/stat from the cores' idle times (${cores.size} cores)")
        return true
    }

    override fun start() {
        running = true
        thread = Thread({
            while (running) {
                try { Thread.sleep(PERIOD_MS) } catch (e: InterruptedException) { break }
                if (!running) break
                sample()
                write()
            }
        }, "cpu-stat").apply { isDaemon = true; start() }
    }

    override fun stop() {
        running = false
        thread?.interrupt()
        thread = null
    }

    internal fun sample() {
        val now = nowMs()
        val elapsed = (now - lastMs) / MS_PER_TICK
        if (elapsed <= 0) return
        lastMs += elapsed * MS_PER_TICK
        for (i in cores) {
            val us = idleUs(i)
            val idleTicks = when {
                us == null -> elapsed
                !hasBaseline[i] -> {
                    hasBaseline[i] = true
                    lastIdleUs[i] = us
                    elapsed
                }
                else -> ((us - lastIdleUs[i]) / US_PER_TICK).coerceIn(0, elapsed).also { lastIdleUs[i] = us }
            }
            idle[i] += idleTicks
            busy[i] += elapsed - idleTicks
        }
    }

    internal fun write() {
        outputBuf.setLength(0)
        outputBuf.append("cpu  ").append(busy.sum()).append(" 0 0 ").append(idle.sum()).append(" 0 0 0 0 0 0\n")
        for (i in cores) {
            outputBuf.append("cpu").append(i).append(' ').append(busy[i]).append(" 0 0 ").append(idle[i]).append(" 0 0 0 0 0 0\n")
        }
        outputBuf.append("intr 0\nctxt 0\nbtime ").append(bootSeconds).append("\nprocesses 1\nprocs_running 1\nprocs_blocked 0\n")
        try {
            tmpFile.writeText(outputBuf.toString())
            if (!tmpFile.renameTo(file)) tmpFile.delete()
        } catch (e: Exception) {
        }
    }

    private fun idleUs(core: Int): Long? {
        val files = idleTimeFiles[core] ?: discoverIdleFiles(cpuRoot, core)?.also { idleTimeFiles[core] = it } ?: return null
        var total = 0L
        for (timeFile in files) {
            total += readAsciiLong(timeFile, readBuf) ?: run {
                idleTimeFiles[core] = null
                hasBaseline[core] = false
                return null
            }
        }
        return total
    }

    companion object {
        private const val TAG = "SessionService"
        private const val PERIOD_MS = 500L
        private const val MS_PER_TICK = 10L
        private const val US_PER_TICK = 10_000L

        private fun isCpuDir(name: String): Boolean {
            if (name.length <= 3 || !name.startsWith("cpu")) return false
            for (i in 3 until name.length) if (name[i] !in '0'..'9') return false
            return true
        }

        private fun coreCount(cpuRoot: File): Int =
            cpuRoot.list()?.count(::isCpuDir) ?: 0

        private fun discoverIdleFiles(cpuRoot: File, core: Int): Array<File>? {
            val states = File(cpuRoot, "cpu$core/cpuidle").listFiles { f -> f.name.startsWith("state") }
                ?: return null
            if (states.isEmpty()) return null
            return Array(states.size) { i -> File(states[i], "time") }
        }

        internal fun readAsciiLong(file: File, buf: ByteArray): Long? {
            val n = try {
                FileInputStream(file).use { input ->
                    var total = 0
                    while (total < buf.size) {
                        val got = input.read(buf, total, buf.size - total)
                        if (got <= 0) break
                        total += got
                    }
                    total
                }
            } catch (_: Exception) {
                return null
            }
            var i = 0
            while (i < n && buf[i] <= ' '.code.toByte()) i++
            if (i == n) return null
            var negative = false
            if (buf[i] == '-'.code.toByte()) {
                negative = true
                i++
            }
            var value = 0L
            var digits = 0
            while (i < n) {
                val c = buf[i]
                if (c < '0'.code.toByte() || c > '9'.code.toByte()) break
                val d = (c - '0'.code.toByte()).toLong()
                if (value > (Long.MAX_VALUE - d) / 10L) return null
                value = value * 10L + d
                digits++
                i++
            }
            if (digits == 0) return null
            while (i < n && buf[i] <= ' '.code.toByte()) i++
            if (i != n) return null
            return if (negative) -value else value
        }
    }
}
