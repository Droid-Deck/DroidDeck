package com.droiddeck.launcher.session

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.core.LogRedactor
import com.droiddeck.launcher.core.SessionLogCapture
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.wayland.WaylandCompositor
import java.io.File
import java.io.EOFException
import java.io.InputStream
import java.io.RandomAccessFile
import java.io.Writer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object SessionArtifacts {
    private const val TAG = "SessionArtifacts"

    const val COMPLETE_MARKER = ".complete"
    private const val DIAGNOSTICS_CLEARED_MARKER = ".diagnostics-cleared"

    private const val RECOVERY_RUNTIME_CAPTURED_MARKER = ".recovery-runtime-captured"
    private const val RECOVERY_RUNTIME_EXPIRED_MARKER = ".recovery-runtime-expired"

    private val SCRUBBED_MARKER = ".scrubbed-r${LogRedactor.RULES_VERSION}"
    private val OLD_SCRUBBED_MARKER = Regex("""\.scrubbed-(r?\d+)""")

    const val SCRUBBED_TREE_MARKER = ".scrubbed-tree"

    private const val DELETE_WAIT_MS = 10_000L

    private val collectingLock = java.util.concurrent.locks.ReentrantLock()
    private val collectingDone = collectingLock.newCondition()
    private val collecting = HashMap<String, Int>()
    private val scrubbing = HashMap<String, Int>()
    private val cancelWaiters = HashMap<String, Int>()
    private val cancelledInFlight = HashSet<String>()
    private val cancelledKeys = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    private fun folderKey(dir: File): String =
        runCatching { dir.canonicalPath }.getOrElse { dir.absoluteFile.toPath().normalize().toString() }

    private fun isActiveLocked(key: String): Boolean = (collecting[key] ?: 0) > 0 || (scrubbing[key] ?: 0) > 0

    private fun isCancelledKey(key: String): Boolean = cancelledKeys.containsKey(key)

    internal fun cancellationCheck(dir: File): () -> Boolean {
        val key = folderKey(dir)
        return { isCancelledKey(key) }
    }

    fun isCancelled(dir: File): Boolean = isCancelledKey(folderKey(dir))

    fun collectionStarted(dir: File) {
        val key = folderKey(dir)
        collectingLock.lock()
        try {
            collecting[key] = (collecting[key] ?: 0) + 1
            if (isCancelledKey(key)) cancelledInFlight.add(key)
        } finally {
            collectingLock.unlock()
        }
    }

    internal fun collectionDone(dir: File) {
        val key = folderKey(dir)
        collectingLock.lock()
        try {
            val remaining = (collecting[key] ?: 0) - 1
            if (remaining > 0) collecting[key] = remaining else collecting.remove(key)
            finishActiveLocked(key)
        } finally {
            collectingLock.unlock()
        }
    }

    private fun enterScrub(key: String): Boolean {
        collectingLock.lock()
        try {
            if (isCancelledKey(key)) return false
            scrubbing[key] = (scrubbing[key] ?: 0) + 1
            return true
        } finally {
            collectingLock.unlock()
        }
    }

    private fun leaveScrub(key: String) {
        collectingLock.lock()
        try {
            val remaining = (scrubbing[key] ?: 0) - 1
            if (remaining > 0) scrubbing[key] = remaining else scrubbing.remove(key)
            finishActiveLocked(key)
        } finally {
            collectingLock.unlock()
        }
    }

    private fun finishActiveLocked(key: String) {
        if (!isActiveLocked(key)) {
            cancelledInFlight.remove(key)
            if ((cancelWaiters[key] ?: 0) == 0) cancelledKeys.remove(key)
            collectingDone.signalAll()
        }
    }

    private fun inFlight(dir: File): Boolean {
        val key = folderKey(dir)
        collectingLock.lock()
        try { return isActiveLocked(key) } finally { collectingLock.unlock() }
    }

    fun awaitCollections(timeoutMs: Long = 30_000) {
        collectingLock.lock()
        try {
            var left = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (collecting.isNotEmpty() && left > 0) left = collectingDone.awaitNanos(left)
        } finally {
            collectingLock.unlock()
        }
    }

    fun deleteFolder(dir: File, timeoutMs: Long = DELETE_WAIT_MS, delete: (File) -> Boolean): Boolean {
        var deleted = false
        deleteFolders(listOf(dir), timeoutMs) { deleted = delete(it) }
        return deleted
    }

    // Cancel and await in-flight collection/scrubbing before unlinking so open FDs do not pin disk blocks.
    fun deleteFolders(dirs: Collection<File>, timeoutMs: Long = DELETE_WAIT_MS, delete: (File) -> Unit) {
        if (dirs.isEmpty()) return
        val dirKeys = dirs.map { it to folderKey(it) }
        val keys = dirKeys.map { it.second }.distinct()
        val idleKeys: Set<String>
        collectingLock.lock()
        try {
            for (key in keys) {
                cancelWaiters[key] = (cancelWaiters[key] ?: 0) + 1
                if (isActiveLocked(key)) cancelledInFlight.add(key)
                cancelledKeys[key] = true
            }
            var left = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (keys.any(::isActiveLocked) && left > 0) {
                try {
                    left = collectingDone.awaitNanos(left)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            idleKeys = keys.filterNot(::isActiveLocked).toSet()
        } finally {
            collectingLock.unlock()
        }
        try {
            for ((dir, key) in dirKeys) {
                if (key in idleKeys) delete(dir)
            }
        } finally {
            collectingLock.lock()
            try {
                for (key in keys) {
                    val remaining = (cancelWaiters[key] ?: 0) - 1
                    if (remaining > 0) cancelWaiters[key] = remaining else cancelWaiters.remove(key)
                    if ((cancelWaiters[key] ?: 0) == 0 && key !in cancelledInFlight) {
                        cancelledKeys.remove(key)
                    }
                }
            } finally {
                collectingLock.unlock()
            }
        }
    }

    fun collect(
        context: Context,
        dir: File,
        reason: String,
        steamArch: String? = null,
        alreadyStarted: Boolean = false,
    ) {
        if (!alreadyStarted) collectionStarted(dir)
        try {
            collectNow(context, dir, reason, steamArch)
        } finally {
            collectionDone(dir)
        }
    }

    private fun collectNow(context: Context, dir: File, reason: String, steamArch: String?) {
        val dirKey = folderKey(dir)
        val cancelled = { isCancelledKey(dirKey) }
        try {
            if (cancelled() || !dir.isDirectory) return
            val wayland = File(dir, "wayland.log")
            if (!wayland.exists()) {
                WaylandCompositor.currentLogFile()?.takeIf { it.isFile }?.let { src ->
                    src.copyTo(wayland, overwrite = true)
                }
            }
            if (cancelled() || !dir.isDirectory) return
            LogRedactor.learnFromRuntime(LinuxRuntime.rootDir(context))
            if (cancelled() || !dir.isDirectory) return
            val record = Record(dir)
            copySteamLogs(context, dir, record, steamArch, shouldStop = cancelled)
            if (cancelled() || !dir.isDirectory) return
            copyRpcs3Log(context, dir, record, shouldStop = cancelled)
            if (cancelled() || !dir.isDirectory) return
            VacDiagnostics.collect(context, dir)
            if (cancelled() || !dir.isDirectory) return
            SessionLogCapture.dumpCrashBuffer(File(dir, "crash.log"))
            if (cancelled() || !dir.isDirectory) return
            SessionLogCapture.dumpMemoryPressure(File(dir, "memory-pressure.log"))
            if (cancelled() || !dir.isDirectory) return
            val scrubbedTree = scrubTree(record, shouldStop = cancelled)
            if (cancelled() || !dir.isDirectory) return
            val scrubbed = markScrubbed(scrubbedTree)
            if (cancelled() || !dir.isDirectory) return
            SessionEvents.record("session.artifacts_collected", mapOf("reason" to reason), dir)
            if (scrubbed && !cancelled() && dir.isDirectory) {
                File(dir, COMPLETE_MARKER).writeText("collected: $reason at ${now()}\n")
            }
        } catch (e: Exception) {
            if (!cancelled()) Log.w(TAG, "collecting session artifacts", e)
        }
    }

    @Synchronized
    fun scrubOlder(context: Context) {
        val current = SessionPaths.current()
        val dirs = LinuxRuntime.logDir(context).listFiles { f ->
            SessionPaths.isSessionFolder(f) && f != current && !File(f, SCRUBBED_MARKER).exists()
        }?.toList() ?: return
        if (dirs.isEmpty()) return
        LogRedactor.learnFromRuntime(LinuxRuntime.rootDir(context))
        var done = 0
        for (dir in dirs) {
            if (SessionState.running) break
            if (scrubAndMark(dir, stopWhenSessionStarts = true)) done++
        }
        val failed = dirs.size - done
        Log.i(TAG, "logs: scrubbed $done folders under r${LogRedactor.RULES_VERSION}" +
            if (failed > 0) ", $failed not fully (again at the next start)" else "")
    }

    fun unmarkMoved(dirs: List<File>) {
        dirs.filter { SessionPaths.isSessionFolder(it) }.forEach { dir ->
            dir.listFiles { f -> OLD_SCRUBBED_MARKER.matches(f.name) || f.name == SCRUBBED_TREE_MARKER }?.forEach { it.delete() }
        }
    }

    private class Scrubbed(val length: Long, val modified: Long)

    private class Record(val dir: File) {
        val files = HashMap<File, Scrubbed>()
        var failed = false
        var deferred = false
    }

    private sealed class ScrubResult {
        class Done(val scrubbed: Scrubbed) : ScrubResult()
        object Failed : ScrubResult()
        object Deferred : ScrubResult()
    }

    private fun scrubFolder(
        dir: File,
        record: Record,
        shouldStop: () -> Boolean,
        beforeReplace: (File) -> Unit,
        listFiles: (File) -> Array<File>?,
    ): Boolean {
        val files = listFiles(dir)?.filter { f -> f.isFile && !f.name.startsWith(".") && f.name != SessionPerformanceLog.FILE && f.name != "${SessionPerformanceLog.FILE}.recorder" && f !in record.files }
        if (files == null) {
            record.failed = true
            return true
        }
        for (f in files) {
            if (shouldStop()) return false
            if (LogRedactor.isBinary(f)) continue
            when (val result = scrubFile(dir, f, shouldStop, beforeReplace)) {
                is ScrubResult.Done -> record.files[f] = result.scrubbed
                ScrubResult.Failed -> record.failed = true
                ScrubResult.Deferred -> {
                    record.failed = true
                    record.deferred = true
                    return false
                }
            }
        }
        return true
    }
    private fun scrubFile(
        dir: File,
        f: File,
        shouldStop: () -> Boolean,
        beforeReplace: (File) -> Unit,
    ): ScrubResult {
        if (shouldStop()) return ScrubResult.Deferred
        val tmp = File(dir, ".${f.name}.scrub")
        return try {
            val before = Scrubbed(f.length(), f.lastModified())
            val scrubbed = tmp.bufferedWriter().use { w -> LogRedactor.scrubTo(f, w, shouldStop) }
            if (!scrubbed) {
                tmp.delete()
                return ScrubResult.Deferred
            }
            val scrubbedLength = tmp.length()
            when (sameContents(tmp, f, shouldStop)) {
                null -> {
                    tmp.delete()
                    ScrubResult.Deferred
                }
                true -> {
                    tmp.delete()
                    before.takeIf { f.length() == it.length && f.lastModified() == it.modified }
                        ?.let { ScrubResult.Done(it) } ?: ScrubResult.Failed
                }
                false -> {
                    if (shouldStop()) {
                        tmp.delete()
                        return ScrubResult.Deferred
                    }
                    beforeReplace(f)
                    if (shouldStop()) {
                        tmp.delete()
                        return ScrubResult.Deferred
                    }
                    if (f.length() != before.length || f.lastModified() != before.modified) {
                        tmp.delete()
                        return ScrubResult.Failed
                    }
                    if (!tmp.renameTo(f)) {
                        tmp.delete()
                        return ScrubResult.Failed
                    }
                    Scrubbed(scrubbedLength, f.lastModified()).takeIf { f.length() == it.length }
                        ?.let { ScrubResult.Done(it) } ?: ScrubResult.Failed
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "could not scrub ${f.name}", e)
            tmp.delete()
            ScrubResult.Failed
        }
    }

    internal fun sameContents(a: File, b: File, shouldStop: () -> Boolean = { false }): Boolean? {
        if (shouldStop()) return null
        if (a.length() != b.length()) return false
        fun readChunk(input: java.io.InputStream, buffer: ByteArray): Int? {
            var count = 0
            while (count < buffer.size) {
                if (shouldStop()) return null
                val read = input.read(buffer, count, buffer.size - count)
                if (shouldStop()) return null
                if (read < 0) break
                if (read == 0) continue
                count += read
            }
            return count
        }
        return a.inputStream().buffered().use { left ->
            b.inputStream().buffered().use { right ->
                val leftBuffer = ByteArray(64 * 1024)
                val rightBuffer = ByteArray(64 * 1024)
                while (true) {
                    val leftCount = readChunk(left, leftBuffer) ?: return null
                    val rightCount = readChunk(right, rightBuffer) ?: return null
                    if (leftCount != rightCount) return false
                    if (leftCount == 0) break
                    if (shouldStop()) return null
                    for (i in 0 until leftCount) if (leftBuffer[i] != rightBuffer[i]) return false
                }
                true
            }
        }
    }

    private fun markScrubbed(record: Record): Boolean {
        val dir = record.dir
        val tree = File(dir, SCRUBBED_TREE_MARKER)
        dir.listFiles { f -> OLD_SCRUBBED_MARKER.matches(f.name) }?.forEach { it.delete() }
        if (record.failed) {
            tree.delete()
            Log.w(TAG, "$dir is not fully scrubbed; it is scrubbed again when shared")
            return false
        }
        return try {
            File(dir, SCRUBBED_MARKER).writeText("scrubbed ${now()}\n")
            val lines = StringBuilder("rules ${LogRedactor.RULES_VERSION}\n")
            record.files.forEach { (f, s) ->
                lines.append(s.length).append('\t').append(s.modified).append('\t')
                    .append(f.relativeTo(dir).invariantSeparatorsPath).append('\n')
            }
            tree.writeText(lines.toString())
            true
        } catch (e: Exception) {
            tree.delete()
            File(dir, SCRUBBED_MARKER).delete()
            false
        }
    }

    fun scrubbedFiles(dir: File): Set<String> {
        val lines = try { File(dir, SCRUBBED_TREE_MARKER).takeIf { it.isFile }?.readLines() } catch (e: Exception) { null }
            ?: return emptySet()
        if (lines.firstOrNull() != "rules ${LogRedactor.RULES_VERSION}") return emptySet()
        return lines.drop(1).mapNotNull { line ->
            val parts = line.split('\t', limit = 3)
            if (parts.size != 3) return@mapNotNull null
            val f = File(dir, parts[2])
            parts[2].takeIf { f.isFile && f.length().toString() == parts[0] && f.lastModified().toString() == parts[1] }
        }.toSet()
    }

    internal fun scrubAndMark(
        dir: File,
        stopWhenSessionStarts: Boolean = false,
        beforeReplace: (File) -> Unit = {},
        listFiles: (File) -> Array<File>? = { it.listFiles() },
        sessionStarted: () -> Boolean = { SessionState.running },
    ): Boolean {
        val dirKey = folderKey(dir)
        if (!enterScrub(dirKey)) return false
        try {
            val cancelled = { isCancelledKey(dirKey) }
            val shouldStop = { cancelled() || (stopWhenSessionStarts && sessionStarted()) }
            val record = scrubTree(
                Record(dir),
                listFiles = listFiles,
                beforeReplace = beforeReplace,
                shouldStop = shouldStop,
            )
            if (cancelled() || !dir.isDirectory) return false
            if (shouldStop()) {
                record.failed = true
                record.deferred = true
            }
            return markScrubbed(record)
        } finally {
            leaveScrub(dirKey)
        }
    }

    private fun scrubTree(
        record: Record,
        listFiles: (File) -> Array<File>? = { it.listFiles() },
        beforeReplace: (File) -> Unit = {},
        shouldStop: () -> Boolean = { false },
    ): Record {
        for (dir in record.dir.walkTopDown().filter { it.isDirectory }) {
            if (shouldStop() || !scrubFolder(dir, record, shouldStop, beforeReplace, listFiles)) {
                record.failed = true
                record.deferred = true
                break
            }
        }
        if (shouldStop()) {
            record.failed = true
            record.deferred = true
        }
        return record
    }

    private const val CLIENT_FILE = "steam-client.txt"

    fun recordClient(dir: File, arch: String) {
        runCatching { File(dir, CLIENT_FILE).writeText("$arch\n") }
    }

    internal fun recordedClient(dir: File): String? =
        runCatching { File(dir, CLIENT_FILE).readText().trim() }.getOrNull()?.takeIf { it == "arm64" || it == "x86_64" }

    private const val LOG_MARKS = "steam-log-marks.txt"
    private const val RPCS3_LOG_MARKS = "rpcs3-log-marks.txt"
    private const val RPCS3_LOGS = "root/.cache/rpcs3"
    private const val RPCS3_LOG = "RPCS3.log"
    private const val MAX_STEAM_LOG = 8L * 1024 * 1024
    private const val HEAD = 4096L

    private class Mark(val size: Long, val head: String)
    private class CopyResult(val files: List<File>, val failed: Boolean, val deferred: Boolean)

    fun markSteamLogs(dir: File, logs: File) {
        logs.listFiles { f -> f.isFile }?.let { markLogs(dir, LOG_MARKS, it.toList()) }
    }

    fun markRpcs3Log(dir: File, root: File) {
        markLogs(dir, RPCS3_LOG_MARKS, listOf(File(root, "$RPCS3_LOGS/$RPCS3_LOG")).filter { it.isFile })
    }

    private fun markLogs(dir: File, marks: String, files: List<File>) {
        val lines = files.mapNotNull { f ->
            val size = f.length()
            head(f, size)?.let { "$size\t$it\t${f.name}" }
        }
        runCatching { File(dir, marks).writeText(lines.joinToString("") { "$it\n" }) }
    }

    private fun head(f: File, length: Long): String? = runCatching {
        val buf = ByteArray(minOf(length, HEAD).toInt())
        f.inputStream().use { input ->
            var off = 0
            while (off < buf.size) {
                val n = input.read(buf, off, buf.size - off)
                if (n < 0) return@runCatching null
                off += n
            }
        }
        java.security.MessageDigest.getInstance("SHA-1").digest(buf).joinToString("") { "%02x".format(it) }
    }.getOrNull()

    private fun logMarks(dir: File, marks: String): List<Mark>? = runCatching {
        File(dir, marks).readLines().mapNotNull { line ->
            val parts = line.split('\t', limit = 3)
            parts.getOrNull(0)?.toLongOrNull()?.let { size -> parts.getOrNull(1)?.let { Mark(size, it) } }
        }
    }.getOrNull()

    private fun startOf(src: File, size: Long, marks: List<Mark>): Long {
        val heads = HashMap<Long, String?>()
        return marks.filter { it.size <= size }.sortedByDescending { it.size }
            .firstOrNull { m -> heads.getOrPut(minOf(m.size, HEAD)) { head(src, m.size) } == m.head }?.size ?: 0L
    }

    private fun copySteamLogs(
        context: Context,
        dir: File,
        record: Record,
        steamArch: String? = null,
        shouldStop: () -> Boolean = { false },
    ) {
        if (shouldStop()) return
        val logs = File(steamArch?.let { SessionPrefs.steamRoot(context, it) } ?: SessionPrefs.activeSteamRoot(context), "logs")
        if (!logs.isDirectory) return
        val out = File(dir, "steam").apply { mkdirs() }
        addCopied(record, copySessionLogsResult(logs, dir, out, shouldStop = shouldStop))
        Log.i(TAG, "collected ${out.listFiles()?.size ?: 0} Steam log(s), scrubbed, into $out")
    }

    private fun copyRpcs3Log(context: Context, dir: File, record: Record, shouldStop: () -> Boolean = { false }) {
        if (shouldStop()) return
        val out = File(dir, "rpcs3")
        val logs = File(LinuxRuntime.rootDir(context), RPCS3_LOGS)
        val copied = copyRpcs3LogResult(logs, dir, out, shouldStop) ?: return
        addCopied(record, copied)
        if (copied.files.isNotEmpty()) Log.i(TAG, "collected RPCS3's log, scrubbed, into $out")
    }

    internal fun copyRpcs3Log(logs: File, dir: File, out: File): List<File> = copyRpcs3LogResult(logs, dir, out) { false }?.files.orEmpty()

    private fun copyRpcs3LogResult(logs: File, dir: File, out: File, shouldStop: () -> Boolean): CopyResult? {
        if (shouldStop() || !File(dir, RPCS3_LOG_MARKS).isFile || !File(logs, RPCS3_LOG).isFile) return null
        out.mkdirs()
        val result = copySessionLogsResult(logs, dir, out, marksName = RPCS3_LOG_MARKS, accept = { it.name == RPCS3_LOG }, shouldStop = shouldStop)
        if (result.files.isEmpty()) out.delete()
        return result
    }

    private fun addCopied(record: Record, result: CopyResult) {
        result.files.forEach { dst -> record.files[dst] = Scrubbed(dst.length(), dst.lastModified()) }
        record.failed = record.failed || result.failed
        record.deferred = record.deferred || result.deferred
    }

    internal fun copySessionLogs(
        logs: File,
        dir: File,
        out: File,
        shouldStop: () -> Boolean = { false },
        openWriter: (File) -> Writer = { it.bufferedWriter() },
    ): List<File> = copySessionLogsResult(logs, dir, out, openWriter = openWriter, shouldStop = shouldStop).files

    private fun copySessionLogsResult(
        logs: File,
        dir: File,
        out: File,
        marksName: String = LOG_MARKS,
        accept: (File) -> Boolean = { true },
        openWriter: (File) -> Writer = { it.bufferedWriter() },
        shouldStop: () -> Boolean,
    ): CopyResult {
        val marks = logMarks(dir, marksName)
        val copied = ArrayList<File>()
        var failed = false
        var deferred = false
        val sources = logs.listFiles { f -> f.isFile && accept(f) } ?: return CopyResult(copied, true, false)
        for (src in sources) {
            if (shouldStop()) {
                failed = true
                deferred = true
                break
            }
            val size = src.length()
            val from = marks?.let { startOf(src, size, it) } ?: 0L
            if (marks != null && from == size || marks == null && size >= MAX_STEAM_LOG) continue
            val dst = File(out, src.name)
            val staging = File(out, ".${src.name}.copy")
            try {
                val complete = openWriter(staging).use { scrubToLimit(src, from, size, staging, it, shouldStop) }
                if (!complete) {
                    staging.delete()
                    failed = true
                    deferred = true
                }
                if (deferred) break
                Files.move(
                    staging.toPath(),
                    dst.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
                copied += dst
            } catch (e: Exception) {
                staging.delete()
                Log.w(TAG, "could not scrub ${src.name}", e)
                failed = true
            }
        }
        return CopyResult(copied, failed, deferred)
    }

    private fun scrubToLimit(
        src: File,
        from: Long,
        size: Long,
        staging: File,
        out: Writer,
        shouldStop: () -> Boolean,
    ): Boolean {
        val marker = EnhancedSessionLogShare.TRUNCATION_MARKER.toByteArray()
        val content = MAX_STEAM_LOG - marker.size
        var cut: Long? = null
        // Plan and read both ranges from one open file, even if Steam rotates the path.
        RandomAccessFile(src, "r").use { input ->
            if (input.length() < size) throw EOFException("log shrank before copy")
            if (size - from <= MAX_STEAM_LOG) {
                if (!scrubSteamLog(input, from, size, out, shouldStop)) return false
            } else {
                val (headEnd, tailStart) = GraphicsReport.headAndTail(input, from, size, content)
                if (!scrubSteamLog(input, from, headEnd, out, shouldStop)) return false
                out.flush()
                cut = staging.length()
                out.write(EnhancedSessionLogShare.TRUNCATION_MARKER)
                if (!scrubSteamLog(input, tailStart, size, out, shouldStop)) return false
            }
            if (input.length() < size) throw EOFException("log shrank during copy")
        }
        out.flush()
        if (size - from < MAX_STEAM_LOG) return true
        RandomAccessFile(staging, "rw").use {
            if (it.length() <= MAX_STEAM_LOG) return true
            val (head, tail) = GraphicsReport.headAndTail(it, 0, it.length(), content)
            GraphicsReport.cutMiddle(it, minOf(head, cut ?: head), maxOf(tail, cut?.plus(marker.size) ?: tail), marker)
        }
        return true
    }

    private fun scrubSteamLog(
        input: RandomAccessFile,
        from: Long,
        until: Long,
        out: Writer,
        shouldStop: () -> Boolean,
    ): Boolean {
        if (from >= until) return true
        var at = if (from > 0) from - 1 else 0L
        input.seek(at)
        var aligned = from == 0L
        while (!aligned && at < until) {
            if (shouldStop()) return false
            val c = input.readUnsignedByte()
            at++
            aligned = c == '\n'.code
            if (c == '\r'.code && at < until) {
                aligned = input.readUnsignedByte() != '\n'.code
                input.seek(at)
            }
        }
        return scrubSteamLog(WholeLines(input, until - at), out, shouldStop)
    }

    // Bound every read. A short source is an error, not a successful partial snapshot.
    private class WholeLines(private val input: RandomAccessFile, private var remaining: Long) : InputStream() {
        override fun read(): Int {
            if (remaining == 0L) return -1
            val byte = input.readUnsignedByte()
            remaining--
            return byte
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (remaining == 0L) return -1
            val count = minOf(len.toLong(), remaining).toInt()
            input.readFully(b, off, count)
            remaining -= count
            return count
        }
    }

    private fun scrubSteamLog(
        input: WholeLines,
        out: java.io.Writer,
        shouldStop: () -> Boolean,
    ): Boolean {
        input.reader().use { reader ->
            val chunk = CharArray(8192)
            val line = StringBuilder(4096)
            var oversized = false
            var pendingCarriageReturn = false

            fun emit() {
                out.write(if (oversized) LogRedactor.OVERSIZED_LINE else LogRedactor.redact(line.toString()))
                out.write("\n")
                line.setLength(0)
                oversized = false
            }

            while (true) {
                if (shouldStop()) return false
                val count = reader.read(chunk)
                if (count < 0) break
                if (shouldStop()) return false
                for (i in 0 until count) {
                    if (shouldStop()) return false
                    val char = chunk[i]
                    if (pendingCarriageReturn) {
                        emit()
                        pendingCarriageReturn = false
                        if (char == '\n') continue
                    }
                    when (char) {
                        '\r' -> pendingCarriageReturn = true
                        '\n' -> emit()
                        else -> {
                            if (!oversized) {
                                if (line.length < LogRedactor.MAX_LINE_LENGTH) line.append(char)
                                else {
                                    line.setLength(0)
                                    oversized = true
                                }
                            }
                        }
                    }
                }
            }
            if (pendingCarriageReturn) {
                if (shouldStop()) return false
                emit()
            }
        }
        return true
    }

    /**
     * Finishes the folders of sessions whose process died without its teardown. Returns true when
     * the newest of them ended because Android killed the app for memory, so the app can say so
     * (a game "crashing" on a phone with little free RAM is usually this, not a driver fault).
     */
    @Synchronized
    fun finishAbandoned(context: Context, beforeGuestStart: Boolean = false): Boolean {
        val stopWhenSessionStarts = !beforeGuestStart
        val parent = LinuxRuntime.logDir(context)
        val abandoned = parent.listFiles { f ->
            SessionPaths.isSessionFolder(f) && !File(f, COMPLETE_MARKER).exists() &&
                !File(f, DIAGNOSTICS_CLEARED_MARKER).exists() && !inFlight(f)
        }?.sortedWith(SessionPaths.chronological) ?: return false
        if (abandoned.isEmpty()) return false
        var killedForMemory = false
        val current = SessionPaths.current()
        val latestPreviousSession = SessionPaths.sessionFolders(context).lastOrNull { it != current }
        LogRedactor.learnFromRuntime(LinuxRuntime.rootDir(context))
        for (dir in abandoned) {
            if (stopWhenSessionStarts && SessionState.running) break
            if (dir == current) continue
            if (beforeGuestStart && dir != latestPreviousSession) continue
            val newest = dir == latestPreviousSession
            val dirKey = folderKey(dir)
            if (!enterScrub(dirKey)) continue
            // Clear Logs can race with the snapshot above. Treat its durable marker as
            // cancellation so a collector that has not registered yet cannot repopulate the folder.
            val cancelled = { isCancelledKey(dirKey) || File(dir, DIAGNOSTICS_CLEARED_MARKER).exists() }
            val shouldStop = { cancelled() || (stopWhenSessionStarts && SessionState.running) }
            try {
                if (cancelled() || !dir.isDirectory) continue
                val recoveryNote = File(dir, "ended-without-teardown.txt")
                val runtimeCaptured = File(dir, RECOVERY_RUNTIME_CAPTURED_MARKER)
                val runtimeExpired = File(dir, RECOVERY_RUNTIME_EXPIRED_MARKER)
                val recoveryPreviouslyAttempted = recoveryNote.exists()
                val recoveryAttempted = recoveryPreviouslyAttempted &&
                    (runtimeCaptured.exists() || runtimeExpired.exists() || !beforeGuestStart)
                if (!recoveryAttempted) {
                    recoveryNote.writeText(
                        "This session's process ended without running its own teardown - killed by\n" +
                            "Android, a native crash, or the device going down - so the files below were\n" +
                            "gathered when the app next started, at ${now()}.\n" +
                            "The logs written during the session (session.log, app.log, wayland.log,\n" +
                            "audio.log, device.txt) were on disk already and are as they were left.\n" +
                            (if (newest) "" else "Steam's logs are not included: a later session has overwritten them.\n") +
                            "crash.log holds Android's crash buffer as of the next app start - if this\n" +
                            "session died of a crash, the entry is in there unless the device rebooted.\n" +
                            (if (newest) exitReasons(context) else "")
                    )
                    restartNote(File(dir, "device.txt").lastModified(), bootedAt())?.let { recoveryNote.appendText(it) }
                    if (newest && lastExitForMemory(context)) killedForMemory = true
                }
                if (cancelled() || !dir.isDirectory) continue
                if (recoveryPreviouslyAttempted && !runtimeCaptured.exists() &&
                    (runtimeExpired.exists() || !beforeGuestStart) &&
                    !recoveryNote.readText().contains("runtime capture did not finish")) {
                    recoveryNote.appendText(
                        "Steam's logs and VAC evidence are not included: runtime capture did not finish " +
                            "before its evidence expired.\n"
                    )
                }
                if (recoveryPreviouslyAttempted && !runtimeCaptured.exists() && !beforeGuestStart) {
                    runtimeExpired.writeText("runtime evidence no longer belongs to this session, at ${now()}\n")
                }
                if (cancelled() || !dir.isDirectory) continue
                val record = Record(dir)
                if (newest && !recoveryAttempted) {
                    copySteamLogs(
                        context,
                        dir,
                        record,
                        steamArch = recordedClient(dir),
                        shouldStop = shouldStop,
                    )
                    copyRpcs3Log(context, dir, record, shouldStop = shouldStop)
                    if (cancelled() || !dir.isDirectory) continue
                    if (!record.deferred && (!stopWhenSessionStarts || !SessionState.running)) {
                        if (!record.failed && VacDiagnostics.collect(context, dir)) {
                            try {
                                runtimeCaptured.writeText("collected at ${now()}\n")
                            } catch (e: Exception) {
                                record.failed = true
                                if (beforeGuestStart) {
                                    runtimeExpired.writeText("runtime capture marker failed, at ${now()}\n")
                                }
                                Log.w(TAG, "could not mark runtime capture for $dir", e)
                            }
                        } else {
                            record.failed = true
                            if (beforeGuestStart) {
                                runtimeExpired.writeText("runtime capture failed, at ${now()}\n")
                            }
                        }
                    }
                }
                if (cancelled() || !dir.isDirectory) continue
                if (record.deferred || stopWhenSessionStarts && SessionState.running) {
                    record.failed = true
                    record.deferred = true
                    markScrubbed(record)
                    break
                }
                val crashLog = File(dir, "crash.log")
                if (!crashLog.exists()) {
                    SessionLogCapture.dumpCrashBuffer(crashLog)
                }
                if (cancelled() || !dir.isDirectory) continue
                val memoryLog = File(dir, "memory-pressure.log")
                if (newest && !memoryLog.exists()) {
                    SessionLogCapture.dumpMemoryPressure(memoryLog, context)
                }
                if (cancelled() || !dir.isDirectory) continue
                if (stopWhenSessionStarts && SessionState.running) {
                    record.failed = true
                    record.deferred = true
                    markScrubbed(record)
                    break
                }
                SessionEvents.record("session.artifacts_recovered", mapOf("newest" to newest), dir)
                if (beforeGuestStart) break
                val scrubbed = scrubTree(record, shouldStop = shouldStop)
                if (cancelled() || !dir.isDirectory) continue
                val marked = markScrubbed(scrubbed)
                if (scrubbed.deferred) break
                if (!marked || cancelled() || !dir.isDirectory) continue
                File(dir, COMPLETE_MARKER).writeText("collected: late, at next app start, ${now()}\n")
                Log.i(TAG, "finished the abandoned session folder $dir")
            } catch (e: Exception) {
                if (!cancelled()) Log.w(TAG, "could not finish $dir", e)
            } finally {
                leaveScrub(dirKey)
            }
        }
        // Whoever finishes the folder first (the agent provider starts before the activity) leaves
        // the notice for the launcher to show.
        if (killedForMemory) SessionPrefs.setMemoryKillNotice(context, true)
        return killedForMemory
    }

    /** Android's newest record for this app's main process says it was killed for memory. */
    private fun lastExitForMemory(context: Context): Boolean {
        if (android.os.Build.VERSION.SDK_INT < 30) return false
        return runCatching {
            val am = context.getSystemService(android.app.ActivityManager::class.java) ?: return false
            am.getHistoricalProcessExitReasons(context.packageName, 0, 3)
                .firstOrNull { it.processName == context.packageName }
                ?.let { memoryKill(it.reason, it.description) } == true
        }.getOrDefault(false)
    }

    // ApplicationExitInfo.REASON_MEMORY_LIMITER (API 37.2), newer than compileSdk.
    private const val REASON_MEMORY_LIMITER = 17

    // The Android 17 behavior changes page instead documents REASON_OTHER with the limiter named in the description.
    internal fun memoryKill(reason: Int, description: String?): Boolean =
        reason == android.app.ApplicationExitInfo.REASON_LOW_MEMORY || reason == REASON_MEMORY_LIMITER ||
            reason == android.app.ApplicationExitInfo.REASON_OTHER && description?.contains("MemoryLimiter") == true

    private fun exitReasons(context: Context): String {
        if (android.os.Build.VERSION.SDK_INT < 30) return ""
        return runCatching {
            val am = context.getSystemService(android.app.ActivityManager::class.java) ?: return ""
            val reasons = am.getHistoricalProcessExitReasons(context.packageName, 0, 3)
            if (reasons.isEmpty()) return ""
            val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
            buildString {
                append("\nAndroid's record of how this app's recent processes ended (newest first):\n")
                reasons.forEach { r ->
                    append("  ${fmt.format(java.util.Date(r.timestamp))} ${r.processName} pid ${r.pid}: reason ${reasonName(r.reason)}, " +
                        "status ${r.status}, importance ${r.importance}, pss ${r.pss / 1024} MB, rss ${r.rss / 1024} MB" +
                        (r.description?.let { " - $it" } ?: "") + "\n")
                }
            }
        }.getOrDefault("")
    }

    private fun reasonName(reason: Int): String = when (reason) {
        android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY (killed for memory)"
        REASON_MEMORY_LIMITER -> "MEMORY_LIMITER (over the app memory limit)"
        android.app.ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        android.app.ApplicationExitInfo.REASON_CRASH -> "CRASH"
        android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        android.app.ApplicationExitInfo.REASON_ANR -> "ANR"
        android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        android.app.ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        android.app.ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        android.app.ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        android.app.ApplicationExitInfo.REASON_OTHER -> "OTHER"
        else -> reason.toString()
    }

    private val packaging = HashMap<String, Int>()

    private fun packagingKey(folder: File) = folder.absoluteFile.normalize().path

    /** Runs [block] with [folder] kept out of [prune] until it returns. */
    fun <T> keeping(folder: File, block: () -> T): T {
        val key = packagingKey(folder)
        synchronized(packaging) { packaging[key] = (packaging[key] ?: 0) + 1 }
        try {
            return block()
        } finally {
            synchronized(packaging) {
                val left = (packaging[key] ?: 1) - 1
                if (left > 0) packaging[key] = left else packaging.remove(key)
            }
        }
    }

    @Synchronized
    fun prune(context: Context): Unit = synchronized(packaging) {
        val current = SessionPaths.current()
        val finished = SessionPaths.sessionFolders(context).filter { it != current && File(it, COMPLETE_MARKER).exists() }
        val old = finished.dropLast(SessionPaths.KEEP_SESSIONS).filter { packagingKey(it) !in packaging }
        deleteFolders(old) { com.droiddeck.launcher.core.FileUtils.delete(it) }
        if (old.isNotEmpty()) Log.i(TAG, "deleted ${old.size} session folder(s) past the newest ${SessionPaths.KEEP_SESSIONS}")
    }

    /** Removes ordinary session artifacts while retaining a benchmark and all its sidecars. */
    internal fun clearOrdinaryLogsPreservingBenchmark(folder: File, csv: File): Boolean {
        val clearedMarker = File(folder, DIAGNOSTICS_CLEARED_MARKER)
        try {
            clearedMarker.writeText("ordinary diagnostics intentionally cleared\n")
        } catch (error: Exception) {
            Log.w(TAG, "could not mark intentionally cleared session $folder", error)
            return false
        }
        val protectedPaths = setOf(
            csv.absoluteFile.toPath().normalize(),
            File(csv.parentFile, csv.name + ".recorder").absoluteFile.toPath().normalize(),
            File(csv.parentFile, csv.name + ".opted-out").absoluteFile.toPath().normalize(),
            clearedMarker.absoluteFile.toPath().normalize(),
        )
        var removed = false
        fun clear(dir: File) {
            val children = dir.listFiles() ?: return
            for (child in children) {
                val path = child.absoluteFile.toPath().normalize()
                if (path in protectedPaths) continue
                if (child.isDirectory && !java.nio.file.Files.isSymbolicLink(child.toPath())) {
                    clear(child)
                    if (child.listFiles()?.isEmpty() == true) child.delete()
                } else if (child.delete() || !child.exists()) {
                    removed = true
                }
            }
        }
        clear(folder)
        return removed
    }

    data class ClearResult(val sessionFolders: Int, val benchmarkCsvs: Int)

    fun clearAll(context: Context): ClearResult {
        SessionLogShare.invalidatePendingPerformanceShares()
        val benchmarkClearToken = SessionPerformanceLog.clearToken(context)
        val (cleared, sessionBenchmarkFiles) = synchronized(SessionPaths) {
            val current = SessionPaths.current()?.let { runCatching { it.canonicalFile }.getOrNull() }
            val gone = benchmarkClearToken.sessionFolders.filter { folder ->
                runCatching { folder.canonicalFile }.getOrNull() != current
            }
            val capturedByPath = benchmarkClearToken.retainedBenchmarkFiles.associateBy {
                runCatching { it.file.canonicalPath }.getOrDefault(it.file.absolutePath)
            }
            // Retire only benchmark files captured at the same Clear Logs cutoff. A new CSV
            // appearing after that snapshot must not be swept with an older session folder.
            var partiallyCleared = 0
            val safeToDelete = gone.filter { folder ->
                val csv = File(folder, SessionPerformanceLog.FILE)
                if (!csv.isFile) return@filter true
                val captured = capturedByPath[runCatching { csv.canonicalPath }.getOrDefault(csv.absolutePath)]
                if (captured == null || !SessionPerformanceLog.isSameCapturedFile(captured)) {
                    return@filter false
                }
                if (!SessionPerformanceLog.markIneligibleForSharing(csv)) {
                    SessionPerformanceLog.markRetirementPending(csv)
                    // Cancel and wait for any collector before unlinking ordinary files.
                    deleteFolders(listOf(folder)) {
                        if (clearOrdinaryLogsPreservingBenchmark(folder, csv)) partiallyCleared++
                    }
                    return@filter false
                }
                // Retire the CSV before recursive folder deletion can remove its opt-out marker.
                if (csv.exists() && !csv.delete()) return@filter false
                if (csv.exists()) return@filter false
                SessionPerformanceLog.removeCapturedRecorderMarkerAfterCsvDeleted(csv, benchmarkClearToken)
                true
            }
            val sessionBenchmarkFiles = benchmarkClearToken.retainedBenchmarkFiles.associate { captured ->
                captured.file to captured.file
            }
            val tools = File(LinuxRuntime.logDir(context), SessionPaths.TOOLS_DIR)
            var cleared = partiallyCleared
            deleteFolders(safeToDelete + listOf(tools)) { dir ->
                com.droiddeck.launcher.core.FileUtils.delete(dir)
                if (dir != tools && !dir.exists()) cleared++
            }
            cleared to sessionBenchmarkFiles
        }
        val sessionBenchmarkCsvs = sessionBenchmarkFiles.count { (_, csv) -> !csv.exists() }
        val standaloneBenchmarkCsvs = SessionPerformanceLog.clearStandalone(context, benchmarkClearToken)
        SessionLogShare.clear(context)
        val benchmarkCsvs = sessionBenchmarkCsvs + standaloneBenchmarkCsvs
        Log.i(TAG, "cleared $cleared session folder(s) and $benchmarkCsvs benchmark CSV(s)")
        return ClearResult(cleared, benchmarkCsvs)
    }
    private fun bootedAt(): Long = System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime()

    internal fun restartNote(sessionStartedAt: Long, bootedAt: Long): String? {
        if (sessionStartedAt <= 0L) return null
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        return if (bootedAt > sessionStartedAt + BOOT_CLOCK_SLACK_MS) {
            "The device itself probably restarted after this session began (estimated boot ${stamp.format(Date(bootedAt))}, from the clock and uptime, so a clock change can fake it):\n" +
                "if so, the whole system went down and crash.log is the new boot's buffer and says nothing about the session.\n"
        } else {
            "The device does not appear to have restarted since this session began (estimated boot ${stamp.format(Date(bootedAt))}, from the clock and uptime):\n" +
                "only this app's processes ended, so crash.log and the exit records cover the end.\n"
        }
    }

    private const val BOOT_CLOCK_SLACK_MS = 60_000L

    private fun now(): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
}
