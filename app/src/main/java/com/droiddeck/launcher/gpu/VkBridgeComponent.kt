package com.droiddeck.launcher.gpu

import android.content.Context
import android.os.Process
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.droiddeck.launcher.core.HostProcess
import com.droiddeck.launcher.core.SessionPart
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class VkBridgeComponent(private val socket: File, private val logFile: File) : SessionPart() {
    @Volatile private var pid = -1
    @Volatile private var exited = false
    @Volatile private var stopping = false
    // a server process was started (or adopted) and its exit callback has not run yet
    @Volatile private var awaiting = false
    // The server's stdout and stderr, merged: its own crash line and the driver's ("LLVM ERROR: ...") come out here, not
    // into logFile, which holds the server's log stream only.
    private val output = java.util.ArrayDeque<String>()
    @Volatile private var outputDone = false

    override fun start() {
        killServer()
        claimSocket()
        stopping = false
        synchronized(owners) {
            latest = this
            killed = null
            crashed = null
        }
        val binary = File(app().applicationInfo.nativeLibraryDir, BINARY)
        if (!binary.isFile) {
            Log.e(TAG, "server missing at $binary; the session will have no Vulkan")
            return
        }
        socket.parentFile?.mkdirs()
        val cacheDir = cacheDir(app())
        writeMode(cacheDir, com.droiddeck.launcher.session.SessionPrefs.vkBridgeMode(app()))
        if (VkBridgeNative.start(app(), socket, logFile, cacheDir)) {
            Log.i(TAG, "server ready in the app's process at $socket")
            return
        }
        socket.delete()
        exited = false
        synchronized(output) { output.clear() }
        outputDone = false
        val cmd = listOf(binary.absolutePath, "--socket", socket.absolutePath, "--log", logFile.absolutePath,
            "--cache-dir", cacheDir.absolutePath)
            .joinToString(" ") { it.replace("\\", "\\\\").replace(" ", "\\ ") }
        val env = arrayOf("HOME=" + app().filesDir)
        pid = HostProcess.start(cmd, env, app().filesDir, { status -> noteExit(status) },
            { line -> Log.i(TAG, line); noteOutput(line) }, null, { outputDone = true })
        awaiting = pid > 0 && !exited
        val began = System.currentTimeMillis()
        val deadline = began + 15_000L
        while (!socket.exists() && !exited && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(50L) } catch (e: InterruptedException) { Thread.currentThread().interrupt(); break }
        }
        val waited = System.currentTimeMillis() - began
        Log.i(TAG, if (socket.exists()) "server ready (pid $pid) at $socket after $waited ms"
            else "server NOT ready (pid $pid, exited=$exited) after $waited ms; see $logFile")
        if (!socket.exists() && VkBridgeNative.start(app(), socket, logFile, cacheDir)) Log.i(TAG, "server ready in the app's process at $socket")
    }

    @VisibleForTesting internal fun noteOutput(line: String) {
        synchronized(output) {
            if (output.size >= OUTPUT_LINES) output.removeFirst()
            output.addLast(line)
        }
    }

    /** The reader thread may still be draining the process's output when the exit callback runs: give it a moment, then
     *  take the process output first (the driver's own word) and the server's log as the fallback. */
    private fun crashReasonAfterOutput(): String {
        val until = System.currentTimeMillis() + OUTPUT_DRAIN_MS
        while (!outputDone && System.currentTimeMillis() < until) {
            try { Thread.sleep(10L) } catch (e: InterruptedException) { Thread.currentThread().interrupt(); break }
        }
        val lines = synchronized(output) { output.toList() }
        return crashReason(lines.asSequence()).ifEmpty { crashReason(logTail(logFile)) }
    }

    /** The server process's exit callback. */
    @VisibleForTesting internal fun noteExit(status: Int) {
        val byAndroid = isKilledBySystem(status, stopping)
        val low = byAndroid && runCatching { lowMemoryAtEnd(logTail(logFile)) }.getOrDefault(false)
        val crash = isCrashStatus(status)
        val why = if (crash) runCatching { crashReasonAfterOutput() }.getOrDefault("") else ""
        // the check and the write under the lock the resets take: a late callback of an older session never publishes after one
        synchronized(owners) {
            if (byAndroid && latest === this) killed = Killed(status, low)
            if (crash && latest === this) crashed = Crashed(status, why)
        }
        exited = true
        awaiting = false
        Log.w(TAG, "server exited with status $status")
        runCatching {
            logFile.appendText("== vkbridge server exited with status $status\n")
            if (byAndroid) logFile.appendText("== killed by the system while the session ran" +
                (if (low) ", with memory low" else "") + " (not stopped by the app)\n")
            if (crash) logFile.appendText("== the server crashed while the session ran" +
                (if (why.isNotEmpty()) ": $why" else "") + " (not stopped by the app)\n")
        }
    }

    /** Takes [serverPid] as this session's running server, as start() does after launching it. */
    @VisibleForTesting internal fun adopt(serverPid: Int) {
        stopping = false
        exited = false
        awaiting = true
        outputDone = true // nobody reads its output here
        synchronized(owners) {
            latest = this
            killed = null
            crashed = null
        }
        pid = serverPid
    }

    override fun stop() {
        // A server whose process is already gone ended on its own (the system killed it) before the session's teardown got
        // here: its exit is left for the exit callback, and killedDuringSession's wait, to note as the system's.
        val p = pid
        if (!(p > 0 && !exited && !processAlive(p))) {
            stopping = true
            killServer()
        }
        synchronized(owners) {
            if (owners.remove(socket.absolutePath, this) && !VkBridgeNative.serving) socket.delete()
        }
    }

    internal fun claim() {
        synchronized(owners) { owners[socket.absolutePath] = this }
    }

    internal fun claimSocket() {
        synchronized(owners) {
            claim()
            if (!VkBridgeNative.serving) socket.delete()
        }
    }

    private fun killServer() {
        if (pid > 0) {
            stopping = true
            Process.killProcess(pid)
            pid = -1
        }
    }

    override fun suspendPid(): Int = pid

    /** Waits up to [ms] for this server's exit to be noted when its process is gone (the session can end a moment
     *  before the exit callback runs). The app's own stop clears the pid, so the wait goes by the callback being
     *  pending, not by the pid: a server that crashed while the teardown was stopping it is still noted. */
    internal fun awaitExitNoted(ms: Long) {
        val until = System.currentTimeMillis() + ms
        while (!exited && awaiting && System.currentTimeMillis() < until) {
            val p = pid
            if (p > 0 && processAlive(p)) return // still running: its exit is not due
            try { Thread.sleep(25L) } catch (e: InterruptedException) { Thread.currentThread().interrupt(); return }
        }
    }

    /** How the bridge server ended when the system killed it while the session ran: its exit status, and
     *  whether its log said memory was low at the end. */
    data class Killed(val status: Int, val lowMemory: Boolean)

    /** How the bridge server ended when it crashed while the session ran (DroidDeck#4116: the Mali driver's shader
     *  compiler aborts inside its own thread and takes the server, and with it every program, down): its exit
     *  status and the last word of its log on why. */
    data class Crashed(val status: Int, val reason: String)

    companion object {
        private const val TAG = "VkBridge"
        private const val CACHE_DIR = "vkbridge-pipelines"
        private const val MODE_FILE = "mode"
        private val owners = ConcurrentHashMap<String, VkBridgeComponent>()
        private const val SIGKILL_STATUS = 128 + 9
        private const val OUTPUT_LINES = 64      // the last lines of the server's output kept for the crash reason
        private const val OUTPUT_DRAIN_MS = 250L // how long the exit callback waits for the reader thread to finish
        // SIGILL, SIGABRT, SIGBUS, SIGFPE, SIGSEGV
        private val CRASH_STATUSES = intArrayOf(128 + 4, 128 + 6, 128 + 7, 128 + 8, 128 + 11)
        @Volatile private var latest: VkBridgeComponent? = null
        @Volatile private var killed: Killed? = null
        @Volatile private var crashed: Crashed? = null

        /** The current session's bridge server, if the system killed it while the session ran (MaliBridge#18:
         *  Android's low-memory killer takes the server, and the game goes with it). Waits briefly for an exit
         *  that has happened but is not noted yet. */
        /** A session starts: the last session's server and its kill are forgotten (a session with the bridge off, or one
         *  that ends before its vk-bridge step, makes no component of its own to replace them). */
        fun newSession() {
            synchronized(owners) {
                latest = null
                killed = null
                crashed = null
            }
        }

        fun killedDuringSession(waitMs: Long = 1_000L): Killed? {
            latest?.awaitExitNoted(waitMs)
            return killed
        }

        /** The current session's bridge server, if it crashed while the session ran. Waits briefly for an exit
         *  that has happened but is not noted yet. */
        fun crashedDuringSession(waitMs: Long = 1_000L): Crashed? {
            latest?.awaitExitNoted(waitMs)
            return crashed
        }

        /** Both ways the server can have ended on its own while the session ran, after one wait: a crash and a system
         *  kill. One wait for both, so that a callback landing during it is not lost to a later, separate read. */
        fun endedDuringSession(waitMs: Long = 1_000L): Pair<Crashed?, Killed?> {
            latest?.awaitExitNoted(waitMs)
            synchronized(owners) { return crashed to killed }
        }

        /** SIGKILL that the app did not send: Android's low-memory killer or its phantom-process limits. A crash
         *  is another signal and has its own reports; the app's own stop kills with SIGKILL too. */
        fun isKilledBySystem(status: Int, stopping: Boolean): Boolean = status == SIGKILL_STATUS && !stopping

        /** A signal that ended the server on its own: the driver's compiler calling abort() (134, DroidDeck#4116), or
         *  a fault in the driver or the server. The app's own stop sends SIGKILL (137), which is not one of these, so
         *  a teardown that has started does not turn a crash into nothing. */
        fun isCrashStatus(status: Int): Boolean = CRASH_STATUSES.any { it == status }

        /** The last word on why the server crashed, in the lines given: the "LLVM ERROR: ..." a compiler abort prints,
         *  else the crash handler's own line. "" when there is neither. */
        fun crashReason(lines: Sequence<String>): String {
            var reason = ""
            for (line in lines) {
                val llvm = line.indexOf("LLVM ERROR: ")
                if (llvm >= 0) reason = line.substring(llvm).trim()
                else if (reason.isEmpty() && line.contains("vkbridge-server E crashed with signal")) reason = line.trim()
            }
            return reason.take(160)
        }

        /** True when the server's last word on memory was "low": the last `mem:` line marked `(low)`, or a
         *  "memory low:" warning not followed by the line that says it is back. */
        fun lowMemoryAtEnd(lines: Sequence<String>): Boolean {
            var low = false
            for (line in lines) {
                when {
                    line.contains(" mem: rss ") -> low = line.contains(" (low) |")
                    line.contains(" memory low: ") -> low = true
                    line.contains(" memory: ") && line.contains(" again") -> low = false
                }
            }
            return low
        }

        private fun logTail(file: File, bytes: Long = 64L * 1024): Sequence<String> {
            val size = file.length()
            val text = java.io.RandomAccessFile(file, "r").use { f ->
                val start = maxOf(0L, size - bytes)
                f.seek(start)
                val buf = ByteArray((size - start).toInt())
                f.readFully(buf)
                String(buf, Charsets.ISO_8859_1)
            }
            return text.lineSequence()
        }

        private fun processAlive(pid: Int): Boolean {
            val stat = runCatching { File("/proc/$pid/stat").readText() }.getOrNull() ?: return false
            val state = stat.substringAfterLast(')').trim().firstOrNull()
            return state != null && state != 'Z' && state != 'X'
        }

        fun cacheDir(context: Context): File {
            val dir = File(context.filesDir, CACHE_DIR)
            val old = File(context.cacheDir, CACHE_DIR)
            if (old.isDirectory) migrate(old, dir)
            dir.mkdirs()
            return dir
        }

        fun writeMode(dir: File, mode: String) {
            val file = File(dir, MODE_FILE)
            if (runCatching { file.readText().trim() }.getOrNull() == mode) return
            val tmp = File(dir, "$MODE_FILE.tmp")
            runCatching {
                tmp.writeText(mode + "\n")
                if (!tmp.renameTo(file)) error("rename failed")
                Log.i(TAG, "bridge mode: $mode")
            }.onFailure { Log.w(TAG, "could not write $file: $it"); tmp.delete() }
        }

        private fun migrate(old: File, dir: File) {
            val moved = if (!dir.exists()) old.renameTo(dir) else false
            if (!moved) {
                dir.mkdirs()
                old.listFiles()?.forEach { f ->
                    val to = File(dir, f.name)
                    if (to.exists()) return@forEach
                    if (!f.renameTo(to)) runCatching { f.copyRecursively(to, overwrite = false) }
                }
                old.deleteRecursively()
            }
            Log.i(TAG, "bridge cache moved from $old to $dir")
        }

        fun stopOrder(parts: List<SessionPart>): Pair<List<SessionPart>, List<SessionPart>> =
            parts.reversed().partition { it !is VkBridgeComponent }

        const val BINARY = "libvkbridge_server.so"
        const val GUEST_ICD = "/usr/local/share/vkbridge/droidbridge_icd.json"
        const val GUEST_LIB = "/usr/local/lib/vkbridge/libvulkan_droidbridge.so"
    }
}
