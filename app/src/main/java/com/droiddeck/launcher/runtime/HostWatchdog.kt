package com.droiddeck.launcher.runtime

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.droiddeck.launcher.core.HostProcess
import com.droiddeck.launcher.session.OrphanReaper
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Keeps a dedicated host-liveness watchdog process running while a session is active so that
 * guest workers and session children cannot outlive the main Android app process (for example
 * after a system_server/zygote restart or an abrupt kill).
 */
object HostWatchdog {
    private const val TAG = "HostWatchdog"
    const val BINARY = "libddwatchdog.so"

    internal const val MAGIC = 0x44445744
    internal const val VERSION = 1
    internal const val MAX_WORKERS = 128
    internal const val MAX_EXTRA = 64
    internal const val TOTAL_SLOTS = MAX_WORKERS + MAX_EXTRA
    internal const val HEADER_BYTES = 32
    internal const val SLOT_BYTES = 16
    internal const val TABLE_BYTES = HEADER_BYTES + TOTAL_SLOTS * SLOT_BYTES

    private const val QUIT_BYTE = 'Q'.code
    private const val MAX_RESTARTS = 4
    private const val STOP_WAIT_MS = 300L
    private const val READY_WAIT_MS = 2000L
    private val RESTART_DELAYS_MS = longArrayOf(250L, 1000L, 2000L, 4000L)

    private class Running(
        val id: Long,
        val ready: CountDownLatch = CountDownLatch(1),
        var pid: Int = -1,
        var startTicks: Long = 0L,
        var pipeWrite: ParcelFileDescriptor? = null,
        var pipeStream: OutputStream? = null,
        @Volatile var stopping: Boolean = false,
    )

    private val lock = Any()
    private val tableLock = Any()

    private val activeGenerations = HashSet<Int>()
    private val workerPids = IntArray(MAX_WORKERS)
    private val workerStarts = LongArray(MAX_WORKERS)
    private val extraPids = IntArray(MAX_EXTRA)
    private val extraStarts = LongArray(MAX_EXTRA)

    private var tableSeq = 0L
    private var runSeq = 0L
    private var tableFile: File? = null
    private var tableRaf: RandomAccessFile? = null
    private var tableBuf: MappedByteBuffer? = null
    private var current: Running? = null
    private var appContext: Context? = null
    private var restarts = 0

    fun acquire(context: Context, generation: Int) {
        val app = context.applicationContext
        val startRun: Running?
        val file: File?
        synchronized(lock) {
            appContext = app
            activeGenerations.add(generation)
            if (tableFile == null) ensureTableLocked(app)
            file = tableFile
            if (current == null && file != null) {
                restarts = 0
                startRun = Running(++runSeq).also { current = it }
            } else {
                startRun = null
            }
        }
        if (startRun != null && file != null) {
            Thread({ launch(app, startRun, file) }, "host-watchdog-start").apply {
                isDaemon = true
                start()
            }
        }
    }

    fun isActive(): Boolean = synchronized(tableLock) { tableBuf != null }

    /** Re-attempts watchdog startup once if an earlier launch failed while a session is still active. */
    fun retryStart(context: Context) {
        val app = context.applicationContext
        val binary = File(app.applicationInfo.nativeLibraryDir, BINARY)
        if (!binary.isFile) return
        val startRun: Running?
        val file: File?
        synchronized(lock) {
            if (activeGenerations.isEmpty() || current != null) return
            if (tableFile == null) ensureTableLocked(app)
            file = tableFile
            startRun = if (file != null) Running(++runSeq).also { current = it } else null
        }
        if (startRun != null && file != null) {
            Thread({ launch(app, startRun, file) }, "host-watchdog-retry").apply {
                isDaemon = true
                start()
            }
        }
    }

    /** Waits for the in-flight watchdog launch to settle before starting session components. */
    fun awaitReady(timeoutMs: Long = READY_WAIT_MS): Boolean {
        val run = synchronized(lock) { current } ?: return false
        return runCatching { run.ready.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false) &&
            synchronized(lock) { current === run && run.pid > 1 && !run.stopping }
    }

    fun release(generation: Int) {
        val toStop: Running?
        synchronized(lock) {
            activeGenerations.remove(generation)
            if (activeGenerations.isNotEmpty()) return
            toStop = current
            current = null
            toStop?.stopping = true
        }
        toStop?.let { stopRunning(it) }
        synchronized(lock) {
            if (activeGenerations.isEmpty() && current == null) {
                closeTableLocked()
            }
        }
    }

    fun trackWorker(slotIndex: Int, pid: Int, startTicks: Long = readStartTicks(pid)) {
        if (slotIndex !in 0 until MAX_WORKERS || pid <= 1) return
        synchronized(tableLock) {
            workerPids[slotIndex] = pid
            workerStarts[slotIndex] = startTicks
            tableBuf?.let { writeSlot(it, slotIndex, pid, startTicks) }
        }
    }

    fun clearWorker(slotIndex: Int, pid: Int) {
        if (slotIndex !in 0 until MAX_WORKERS || pid <= 1) return
        synchronized(tableLock) {
            if (workerPids[slotIndex] != pid) return
            workerPids[slotIndex] = 0
            workerStarts[slotIndex] = 0L
            tableBuf?.let { writeSlot(it, slotIndex, 0, 0L) }
        }
    }

    fun trackChild(pid: Int) {
        if (pid <= 1) return
        val startTicks = readStartTicks(pid)
        if (startTicks <= 0L) return
        synchronized(tableLock) {
            val buf = tableBuf ?: return
            var target = -1
            for (i in 0 until MAX_EXTRA) {
                if (extraPids[i] == pid) {
                    extraStarts[i] = startTicks
                    writeSlot(buf, MAX_WORKERS + i, pid, startTicks)
                    return
                }
                if (target < 0 && extraPids[i] == 0) target = i
            }
            if (target < 0) {
                for (i in 0 until MAX_EXTRA) {
                    val existing = extraPids[i]
                    if (existing <= 1 || readStartTicks(existing) != extraStarts[i]) {
                        target = i
                        break
                    }
                }
            }
            if (target < 0) return
            extraPids[target] = pid
            extraStarts[target] = startTicks
            writeSlot(buf, MAX_WORKERS + target, pid, startTicks)
        }
    }

    fun clearChild(pid: Int) {
        if (pid <= 1) return
        synchronized(tableLock) {
            for (i in 0 until MAX_EXTRA) {
                if (extraPids[i] != pid) continue
                extraPids[i] = 0
                extraStarts[i] = 0L
                tableBuf?.let { writeSlot(it, MAX_WORKERS + i, 0, 0L) }
                return
            }
        }
    }

    internal enum class WatchdogProbe { SAME, GONE, UNKNOWN }

    internal fun probeStartTicks(pid: Int, expectedStartTicks: Long, procRoot: File = File("/proc")): WatchdogProbe {
        if (pid <= 1 || expectedStartTicks <= 0L) return WatchdogProbe.GONE
        val stat = try {
            File(procRoot, "$pid/stat").readText()
        } catch (_: java.nio.file.NoSuchFileException) {
            return WatchdogProbe.GONE
        } catch (_: Throwable) {
            // FileInputStream throws FileNotFoundException for both ENOENT and EMFILE/EACCES;
            // only treat the process as gone when /proc/<pid> itself no longer exists.
            return if (!File(procRoot, pid.toString()).exists()) WatchdogProbe.GONE else WatchdogProbe.UNKNOWN
        }
        val ticks = parseStartTicks(stat)
        if (ticks <= 0L) return WatchdogProbe.UNKNOWN
        return if (ticks == expectedStartTicks) WatchdogProbe.SAME else WatchdogProbe.GONE
    }

    internal fun waitAndTerminateWatchdog(
        pid: Int,
        timeoutMs: Long = STOP_WAIT_MS,
        probe: () -> WatchdogProbe,
        kill: (Int) -> Unit,
        sleep: (Long) -> Unit = { Thread.sleep(it) },
        nowNanos: () -> Long = { System.nanoTime() },
    ): WatchdogProbe {
        val deadline = nowNanos() + timeoutMs * 1_000_000L
        var state = probe()
        while (state != WatchdogProbe.GONE && nowNanos() < deadline) {
            try {
                sleep(10L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
            state = probe()
        }
        if (state == WatchdogProbe.SAME) runCatching { kill(pid) }
        return state
    }

    internal fun readStartTicks(pid: Int, procRoot: File = File("/proc")): Long {
        if (pid <= 0) return 0L
        val stat = runCatching { File(procRoot, "$pid/stat").readText() }.getOrNull() ?: return 0L
        return parseStartTicks(stat)
    }

    internal fun parseStartTicks(stat: String): Long {
        val close = stat.lastIndexOf(')')
        if (close < 0 || close + 2 >= stat.length) return 0L
        val fields = stat.substring(close + 2).trim().split(Regex("\\s+"))
        if (fields.size < 20) return 0L
        return fields[19].toLongOrNull()?.takeIf { it > 0L } ?: 0L
    }

    internal fun initTableBuffer(buf: MappedByteBuffer, hostPid: Int, hostUid: Int, hostStart: Long) {
        buf.order(ByteOrder.nativeOrder())
        for (i in 0 until TABLE_BYTES step 4) buf.putInt(i, 0)
        buf.putInt(0, MAGIC)
        buf.putInt(4, VERSION)
        buf.putInt(8, hostPid)
        buf.putInt(12, hostUid)
        buf.putLong(16, hostStart)
        buf.putInt(24, TOTAL_SLOTS)
        buf.putInt(28, 0)
    }

    internal fun writeSlot(buf: MappedByteBuffer, index: Int, pid: Int, startTicks: Long) {
        val off = HEADER_BYTES + index * SLOT_BYTES
        // Zero pid before rewriting start_ticks so a concurrent death never observes a mixed pair.
        buf.putInt(off + 8, 0)
        buf.putLong(off, startTicks)
        buf.putInt(off + 8, pid)
    }

    internal fun cleanStaleTableFiles(dir: File, ownPid: Int, pidAlive: (Int) -> Boolean) {
        dir.listFiles()?.forEach { file ->
            val match = Regex("""^watchdog-(\d+)-\d+\.bin$""").matchEntire(file.name) ?: return@forEach
            val pid = match.groupValues[1].toIntOrNull() ?: return@forEach
            if (pid != ownPid && !pidAlive(pid)) runCatching { file.delete() }
        }
    }

    private fun ensureTableLocked(app: Context) {
        val dir = File(app.filesDir, "watchdog")
        if (!dir.isDirectory && !dir.mkdirs()) {
            Log.w(TAG, "could not create ${dir.path}")
            return
        }
        val ownPid = Process.myPid()
        cleanStaleTableFiles(dir, ownPid) { pid -> File("/proc/$pid").exists() }
        val file = File(dir, "watchdog-$ownPid-${++tableSeq}.bin")
        var raf: RandomAccessFile? = null
        try {
            raf = RandomAccessFile(file, "rw")
            raf.setLength(TABLE_BYTES.toLong())
            val buf = raf.channel.map(FileChannel.MapMode.READ_WRITE, 0, TABLE_BYTES.toLong())
            initTableBuffer(buf, ownPid, Process.myUid(), readStartTicks(ownPid))
            synchronized(tableLock) {
                for (i in 0 until MAX_WORKERS) {
                    if (workerPids[i] > 1) writeSlot(buf, i, workerPids[i], workerStarts[i])
                }
                for (i in 0 until MAX_EXTRA) {
                    extraPids[i] = 0
                    extraStarts[i] = 0L
                }
                tableBuf = buf
            }
            tableRaf = raf
            raf = null
            tableFile = file
        } catch (e: Exception) {
            Log.w(TAG, "could not map watchdog table ${file.path}", e)
            runCatching { raf?.close() }
            runCatching { file.delete() }
        }
    }

    private fun closeTableLocked() {
        val raf = tableRaf
        val file = tableFile
        synchronized(tableLock) {
            tableBuf = null
            for (i in 0 until MAX_EXTRA) {
                extraPids[i] = 0
                extraStarts[i] = 0L
            }
        }
        tableRaf = null
        tableFile = null
        runCatching { raf?.close() }
        runCatching { file?.delete() }
    }

    private fun launch(app: Context, run: Running, file: File) {
        try {
            val binary = File(app.applicationInfo.nativeLibraryDir, BINARY)
            if (!binary.isFile) {
                Log.w(TAG, "watchdog binary missing at ${binary.path}")
                synchronized(lock) { if (current === run) current = null }
                return
            }
            val argv = listOf(binary.absolutePath, "--table", file.absolutePath)
            val env = listOf("PATH=/system/bin")

            var started = false
            if (GuestWorkers.enabled(app)) {
                started = launchInWorker(app, run, argv, env)
            }
            if (!started && !run.stopping) {
                started = launchDirect(run, argv)
            }
            if (!started) {
                Log.w(TAG, "could not start host watchdog")
                synchronized(lock) { if (current === run) current = null }
                return
            }
        } finally {
            run.ready.countDown()
        }

        val abandon = synchronized(lock) { run.stopping || current !== run || activeGenerations.isEmpty() }
        if (abandon) {
            stopRunning(run)
            synchronized(lock) {
                if (activeGenerations.isEmpty() && current == null) closeTableLocked()
            }
        }
    }

    private fun launchInWorker(app: Context, run: Running, argv: List<String>, env: List<String>): Boolean {
        var readPfd: ParcelFileDescriptor? = null
        var writePfd: ParcelFileDescriptor? = null
        var devNull: ParcelFileDescriptor? = null
        var handedOffWrite = false
        try {
            val pipe = ParcelFileDescriptor.createPipe()
            readPfd = pipe[0]
            writePfd = pipe[1]
            Os.fcntlInt(writePfd.fileDescriptor, OsConstants.F_SETFD, OsConstants.FD_CLOEXEC)
            devNull = ParcelFileDescriptor.open(File("/dev/null"), ParcelFileDescriptor.MODE_WRITE_ONLY)
            val pid = GuestWorkers.start(
                app, argv, env, listOf(readPfd, devNull, devNull),
                trackInWatchdog = false,
            ) { status -> onWatchdogExit(run, status) }
            if (pid <= 1) return false
            val started = readStartTicks(pid)
            OrphanReaper.keep(pid)
            synchronized(lock) {
                run.pid = pid
                run.startTicks = started
                run.pipeWrite = writePfd
            }
            handedOffWrite = true
            Log.i(TAG, "started host watchdog pid $pid in worker")
            return true
        } catch (e: Exception) {
            Log.w(TAG, "could not start host watchdog in worker", e)
            return false
        } finally {
            runCatching { readPfd?.close() }
            if (!handedOffWrite) runCatching { writePfd?.close() }
            runCatching { devNull?.close() }
        }
    }

    private fun launchDirect(run: Running, argv: List<String>): Boolean {
        return try {
            val process = ProcessBuilder(argv)
                .redirectErrorStream(true)
                .redirectOutput(File("/dev/null"))
                .start()
            val pid = HostProcess.pidOf(process)
            val started = if (pid > 1) readStartTicks(pid) else 0L
            if (pid > 1) OrphanReaper.keep(pid)
            synchronized(lock) {
                run.pid = pid
                run.startTicks = started
                run.pipeStream = process.outputStream
            }
            Log.i(TAG, "started host watchdog pid $pid directly")
            Thread({
                val status = runCatching { process.waitFor() }.getOrDefault(-1)
                onWatchdogExit(run, status)
            }, "host-watchdog-wait").apply { isDaemon = true; start() }
            true
        } catch (e: Exception) {
            Log.w(TAG, "could not start host watchdog directly", e)
            false
        }
    }

    private fun stopRunning(run: Running) {
        val pid: Int
        val startTicks: Long
        val pipeWrite: ParcelFileDescriptor?
        val pipeStream: OutputStream?
        synchronized(lock) {
            run.stopping = true
            pid = run.pid
            startTicks = run.startTicks
            pipeWrite = run.pipeWrite
            run.pipeWrite = null
            pipeStream = run.pipeStream
            run.pipeStream = null
        }
        if (pipeWrite != null) {
            runCatching { Os.write(pipeWrite.fileDescriptor, byteArrayOf(QUIT_BYTE.toByte()), 0, 1) }
            runCatching { pipeWrite.close() }
        }
        if (pipeStream != null) {
            runCatching { pipeStream.write(QUIT_BYTE); pipeStream.flush() }
            runCatching { pipeStream.close() }
        }
        if (pid > 1) {
            waitAndTerminateWatchdog(
                pid = pid,
                probe = { probeStartTicks(pid, startTicks) },
                kill = { Process.killProcess(it) },
            )
            OrphanReaper.release(pid)
        }
    }

    private fun onWatchdogExit(run: Running, status: Int) {
        val pid = synchronized(lock) {
            val exited = run.pid
            run.pid = -1
            run.startTicks = 0L
            exited
        }
        if (pid > 1) OrphanReaper.release(pid)
        val app: Context?
        val file: File?
        val next: Running?
        val delayMs: Long
        synchronized(lock) {
            run.pipeWrite?.let { pfd -> runCatching { pfd.close() } }
            run.pipeWrite = null
            run.pipeStream?.let { s -> runCatching { s.close() } }
            run.pipeStream = null
            if (run.stopping || current !== run || activeGenerations.isEmpty()) return
            if (restarts >= MAX_RESTARTS) {
                Log.w(TAG, "host watchdog exited ($status) too many times; not restarting again")
                current = null
                return
            }
            delayMs = RESTART_DELAYS_MS[minOf(restarts, RESTART_DELAYS_MS.lastIndex)]
            restarts++
            app = appContext
            file = tableFile
            next = if (app != null && file != null) Running(++runSeq).also { current = it } else { current = null; null }
        }
        if (app == null || file == null || next == null) return
        Log.w(TAG, "host watchdog exited unexpectedly (status $status); restarting in $delayMs ms")
        Thread({
            try {
                Thread.sleep(delayMs)
            } catch (_: InterruptedException) {
                return@Thread
            }
            val stillNeeded = synchronized(lock) { current === next && activeGenerations.isNotEmpty() && !next.stopping }
            if (stillNeeded) launch(app, next, file)
        }, "host-watchdog-restart").apply { isDaemon = true; start() }
    }
}
