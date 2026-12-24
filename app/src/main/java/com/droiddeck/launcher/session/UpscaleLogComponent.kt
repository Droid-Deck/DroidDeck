package com.droiddeck.launcher.session

import android.os.Process
import android.util.Log
import com.droiddeck.launcher.core.HostProcess
import com.droiddeck.launcher.core.SessionPart
import com.droiddeck.launcher.files.FileStamp
import com.droiddeck.launcher.gpu.SocNames
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * upscaler.log in the session folder, so Share logs carries it: the NPU check, each game start the in-game upscaler
 * scanned, every change of what its layer reports (engine, sizes, NPU state, reason) and log lines about the NPU.
 * The file appears only once a game of this session starts with the upscaler or its layer writes a status.
 */
class UpscaleLogComponent(private val logFile: File, private val since: Long = System.currentTimeMillis()) : SessionPart() {
    @Volatile private var running = false
    private var stopped = false
    private var thread: Thread? = null
    private var logcatPid = -1
    private val lock = Any()
    private var writer: FileWriter? = null
    private var lastStatus: String? = null
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val timeDate = Date()

    internal class State(
        private val since: Long,
        private val stampOf: (File) -> FileStamp? = FileStamp::read,
        private val readFile: (File) -> String? = { it.readTextOrNull() },
        private val isOpen: () -> Boolean = { true },
    ) {
        private var lastScan = 0L
        private var lastObservedScanStamp: FileStamp? = null
        private var lastReadScanStamp: FileStamp? = null
        private var lastStatusStamp: FileStamp? = null
        private var lastStatusText: String? = null
        private var lastKey: String? = null
        private var lastStatusLogged = false

        fun poll(
            scanFile: File,
            statusFile: File,
            nowMs: Long = System.currentTimeMillis(),
            onNewScanObserved: () -> Unit = {},
            onScan: (String?) -> Unit,
            onStatus: (status: String, key: String?) -> Boolean,
        ) {
            val scanStamp = stampOf(scanFile)?.takeIf { it.isFile }
            if (scanStamp != null && scanStamp.modifiedMs >= since && (scanStamp != lastReadScanStamp || !isOpen())) {
                if (scanStamp != lastObservedScanStamp) {
                    lastObservedScanStamp = scanStamp
                    lastScan = scanStamp.modifiedMs
                    lastStatusStamp = null
                    lastStatusText = null
                    lastKey = null
                    lastStatusLogged = false
                    onNewScanObserved()
                }
                val text = readFile(scanFile)
                val after = stampOf(scanFile)?.takeIf { it.isFile }
                if (text != null && after == scanStamp) {
                    lastScan = scanStamp.modifiedMs
                    onScan(text)
                    if (isOpen()) lastReadScanStamp = scanStamp
                }
            }
            val statusStamp = stampOf(statusFile)?.takeIf { it.isFile }
            val minMod = maxOf(since, lastScan)
            if (statusStamp == null || statusStamp.modifiedMs < minMod) {
                if (statusStamp == null) {
                    lastStatusStamp = null
                    lastStatusText = null
                }
                return
            }
            val stable = statusStamp.settled(nowMs)
            if (stable && statusStamp == lastStatusStamp) {
                if (isOpen() && lastStatusLogged) return
                val cachedStatus = lastStatusText
                if (cachedStatus != null) {
                    val logged = onStatus(cachedStatus, if (!lastStatusLogged) lastKey else null)
                    if (logged) lastStatusLogged = true
                    return
                }
            }
            val status = readFile(statusFile)
            if (status == null) {
                lastStatusStamp = null
                lastStatusText = null
                return
            }
            val after = stampOf(statusFile)?.takeIf { it.isFile }
            val key = statusKey(status)
            val changedKey = if (key != lastKey || !lastStatusLogged) key else null
            val logged = onStatus(status, changedKey)
            lastKey = key
            lastStatusLogged = logged
            if (stable && after == statusStamp) {
                lastStatusStamp = statusStamp
                lastStatusText = status
            } else {
                lastStatusStamp = null
                lastStatusText = null
            }
        }
    }

    @Synchronized override fun start() {
        if (stopped || running) return
        running = true
        thread = Thread({ run() }, "upscaler-log").apply { isDaemon = true; start() }
    }

    @Synchronized override fun stop() {
        stopped = true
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
        val state = State(since, isOpen = { synchronized(lock) { writer != null } })
        try {
            while (running && logFile.length() < MAX_BYTES) {
                state.poll(
                    scanFile = scanFile,
                    statusFile = statusFile,
                    onNewScanObserved = { synchronized(lock) { lastStatus = null } },
                    onScan = { text ->
                        open()
                        write("game start: " + oneLine(text))
                    },
                    onStatus = { status, changedKey ->
                        open()
                        synchronized(lock) { lastStatus = status }
                        if (changedKey != null) write("status: $changedKey") else synchronized(lock) { writer != null }
                    },
                )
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
        logcatPid = HostProcess.startUncounted(command(since, Process.myUid()), null, logFile.parentFile, null, onLine = { line ->
            write("layer: $line", stamp = false)
        })
        if (logcatPid == -1) write("layer log: logcat could not be started")
    }

    private fun write(line: String, stamp: Boolean = true): Boolean {
        synchronized(lock) {
            val w = writer ?: return false
            if (logFile.length() >= MAX_BYTES) return false
            return runCatching {
                if (stamp) {
                    timeFormat.timeZone = TimeZone.getDefault()
                    timeDate.time = System.currentTimeMillis()
                    w.write(timeFormat.format(timeDate))
                    w.write(' '.code)
                }
                w.write(line)
                w.write('\n'.code)
                w.flush()
            }.isSuccess
        }
    }

    companion object {
        private const val TAG = "UpscaleLog"
        private const val PERIOD_MS = 1000L
        private const val MAX_BYTES = 1L shl 20

        /**
         * Lines of this app's processes about the upscaler or the NPU: the layer's own and those of Qualcomm's FastRPC and
         * QNN libraries in the game process (they log under the game's name). Matched on the message, as logcat's regex is.
         */
        private const val LAYER_LINES = "QNN|Qnn|HTP|FastRPC|fastrpc|adsprpc|cdsp|rpcmem|NPU|FSR|fsr|SGSR|XeSS"

        /** Status fields that change every frame; the rest make a line only when they change. */
        private val TIMING_KEYS = setOf("gpu_us", "htp_us", "dispatches", "ts_ms")

        internal fun command(sinceMillis: Long, uid: Int): String {
            val since = "%d.%03d".format(Locale.US, sinceMillis / 1000, sinceMillis % 1000)
            return "/system/bin/logcat -v threadtime -T $since --uid=$uid --regex=$LAYER_LINES"
        }

        internal fun statusKey(text: String): String {
            val len = text.length
            val out = StringBuilder(len)
            var pos = 0
            while (pos < len) {
                var end = text.indexOf('\n', pos)
                if (end < 0) end = len
                var lineStart = pos
                var lineEnd = if (end > pos && text[end - 1] == '\r') end - 1 else end
                while (lineStart < lineEnd && text[lineStart].isWhitespace()) lineStart++
                while (lineEnd > lineStart && text[lineEnd - 1].isWhitespace()) lineEnd--
                if (lineStart < lineEnd) {
                    var eq = lineStart
                    while (eq < lineEnd && text[eq] != '=') eq++
                    if (eq < lineEnd) {
                        var keyEnd = eq
                        while (keyEnd > lineStart && text[keyEnd - 1].isWhitespace()) keyEnd--
                        if (!isTimingKey(text, lineStart, keyEnd)) {
                            if (out.isNotEmpty()) out.append(' ')
                            out.append(text, lineStart, lineEnd)
                        }
                    }
                }
                pos = end + 1
            }
            return out.toString()
        }

        private fun isTimingKey(text: String, start: Int, end: Int): Boolean {
            val len = end - start
            for (k in TIMING_KEYS) {
                if (k.length == len && text.regionMatches(start, k, 0, len)) return true
            }
            return false
        }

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
