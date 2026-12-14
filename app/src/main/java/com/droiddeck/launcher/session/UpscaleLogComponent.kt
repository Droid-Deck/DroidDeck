package com.droiddeck.launcher.session

import android.os.Process
import android.util.Log
import com.droiddeck.launcher.core.HostProcess
import com.droiddeck.launcher.core.SessionPart
import com.droiddeck.launcher.gpu.SocNames
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * upscaler.log in the session folder, so Share logs carries it: the NPU check, each game start the in-game upscaler
 * scanned, every change of what its layer reports (engine, sizes, NPU state, reason) and the layer's own log lines.
 * The file appears only once a game of this session starts with the upscaler or its layer writes a status.
 */
class UpscaleLogComponent(private val logFile: File, private val since: Long = System.currentTimeMillis()) : SessionPart() {
    @Volatile private var running = false
    private var thread: Thread? = null
    private var logcatPid = -1
    private val lock = Any()
    private var writer: FileWriter? = null
    private var lastStatus: String? = null

    @Synchronized override fun start() {
        if (running) return
        running = true
        thread = Thread({ run() }, "upscaler-log").apply { isDaemon = true; start() }
    }

    @Synchronized override fun stop() {
        running = false
        thread?.interrupt()
        thread = null
        if (logcatPid != -1) {
            runCatching { Process.killProcess(logcatPid) }
            logcatPid = -1
        }
        synchronized(lock) {
            if (writer != null) lastStatus?.let { write("last status (with times):\n$it") }
            runCatching { writer?.close() }
            writer = null
        }
    }

    private fun run() {
        val context = app() ?: return
        val run = UpscaleComponent.runDir(context)
        val scanFile = File(run, "game")
        val statusFile = File(run, "status")
        var lastScan = 0L
        var lastKey: String? = null
        try {
            while (running && logFile.length() < MAX_BYTES) {
                val scanned = scanFile.lastModified()
                if (scanFile.isFile && scanned >= since && scanned != lastScan) {
                    lastScan = scanned
                    open()
                    write("game start: " + oneLine(scanFile.readTextOrNull()))
                }
                val status = statusFile.takeIf { it.isFile && it.lastModified() >= since }?.readTextOrNull()
                if (status != null) {
                    open()
                    synchronized(lock) { lastStatus = status }
                    val key = statusKey(status)
                    if (key != lastKey) {
                        lastKey = key
                        write("status: $key")
                    }
                }
                Thread.sleep(PERIOD_MS)
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            Log.w(TAG, "upscaler log stopped", e)
        }
    }

    /** Writes the header and starts the layer's log capture, once. */
    private fun open() {
        synchronized(lock) {
            if (writer != null || !running) return
            writer = runCatching { FileWriter(logFile, true) }.getOrNull() ?: return
            write(npuLine())
        }
        startLayerLog()
    }

    @Synchronized private fun startLayerLog() {
        if (!running || logcatPid != -1) return
        logcatPid = HostProcess.startUncounted(command(since), null, logFile.parentFile, null, onLine = { line ->
            write("layer: $line", stamp = false)
        })
        if (logcatPid == -1) write("layer log: logcat could not be started")
    }

    private fun write(line: String, stamp: Boolean = true) {
        synchronized(lock) {
            val w = writer ?: return
            if (logFile.length() >= MAX_BYTES) return
            runCatching {
                w.write(if (stamp) "${SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())} $line\n" else "$line\n")
                w.flush()
            }
        }
    }

    companion object {
        private const val TAG = "UpscaleLog"
        private const val PERIOD_MS = 1000L
        private const val MAX_BYTES = 1L shl 20

        /** The layer's log tags (tools/upscale/layer): an app reads its own processes' lines without READ_LOGS. */
        private val LAYER_TAGS = listOf(
            "DroidDeckUpscale", "DroidDeckUpscaleNPU", "DroidDeckUpscalePipe", "DroidDeckUpscaleFSR40",
            "DroidDeckUpscaleFSR411", "DroidDeckUpscaleFSR412", "DroidDeckUpscaleFSR3", "DroidDeckUpscaleSGSR2",
            "DroidDeckUpscaleRetire",
        )

        /** Status fields that change every frame; the rest make a line only when they change. */
        private val TIMING_KEYS = setOf("gpu_us", "htp_us", "dispatches", "ts_ms")

        internal fun command(sinceMillis: Long): String {
            val since = "%d.%03d".format(Locale.US, sinceMillis / 1000, sinceMillis % 1000)
            return "/system/bin/logcat -v threadtime -T $since -s " + LAYER_TAGS.joinToString(" ") { "$it:V" }
        }

        internal fun statusKey(text: String): String = text.lineSequence().map { it.trim() }
            .filter { line -> line.contains('=') && line.substringBefore('=').trim() !in TIMING_KEYS }
            .joinToString(" ")

        internal fun oneLine(text: String?): String =
            text.orEmpty().lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ").ifEmpty { "(empty)" }

        internal fun npuLine(
            model: String = SocNames.model(),
            fastRpc: Boolean = UpscaleComponent.fastRpcNow(),
            npu: UpscaleComponent.Npu? = UpscaleComponent.npu(model, fastRpc),
            offArch: String? = UpscaleComponent.npuOffArch(model, fastRpc),
        ): String {
            val state = when {
                npu != null -> "ready (${npu.arch}, ${if (npu.systemLibs) "phone's QNN" else "DroidDeck's QNN"})"
                offArch != null -> "switched off ($offArch, no FastRPC)"
                else -> "none for this chip"
            }
            return "NPU check: chip ${model.ifEmpty { "?" }}, FastRPC ${if (fastRpc) "yes" else "no"}, NPU $state"
        }

        private fun File.readTextOrNull(): String? = runCatching { readText() }.getOrNull()
    }
}
