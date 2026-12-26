package com.droiddeck.launcher.session

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.hardware.display.DisplayManager
import android.view.Display
import android.os.SystemClock
import android.util.Log
import com.droiddeck.launcher.hud.FrameStats
import com.droiddeck.launcher.hud.GameFrameFeed
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.wayland.WaylandCompositor
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Opt-in session benchmark CSV. Frame data is polled frequently, while rows are written
 * at the user-selected interval so long intervals do not lose Gamescope frame samples.
 */
object SessionPerformanceLog {
    const val FILE = "performance-benchmark.csv"
    const val BENCHMARKS_DIR = "performance-benchmarks"
    private const val TAG = "SessionPerformanceLog"
    private const val FRAME_POLL_MS = 250L
    private const val MAX_BYTES = 10L * 1024 * 1024

    private val lock = Any()
    private val reservedMutations = mutableSetOf<String>()
    private var generation = 0L
    @Volatile private var executor: ScheduledExecutorService? = null
    @Volatile private var output: File? = null
    @Volatile private var startedAt = 0L
    @Volatile private var nextSampleAt = 0L
    private var intervalMs = 5_000L
    private var previousCpu: Pair<Long, Long>? = null
    private var previousCoreCpu: Map<Int, Pair<Long, Long>> = emptyMap()
    private var previousGpuBusy: Pair<Long, Long>? = null
    private var previousFrameCount = 0L
    private var previousGameCpuTicks: Long? = null
    private var previousGamePid = 0
    private var generatedFramesInterval = 0L
    private var generatedFramesTotal = 0L
    private var appLogOffset = 0L
    private var appLogFile: File? = null
    private val generatedFramesPattern = Regex("""(\d+) generated frames(?! skipped)""")
    private var previousThrottleCount: Long? = null
    private var frameGenEngine = ""
    private var frameGenMode = ""
    private var hudMetrics: com.droiddeck.launcher.hud.HudMetrics? = null
    private var frameFeed: GameFrameFeed? = null
    private var suppressPreserveOnStop = false
    @Volatile private var disableRequested = false

    internal data class CapturedFile(
        val file: File,
        val fileKey: Any?,
        val length: Long,
        val modifiedAt: Long,
    )

    internal data class ClearToken(
        val generation: Long,
        val output: File?,
        val standaloneFiles: Set<File>,
        val outputFileKey: Any? = null,
        val capturedAt: Long = System.currentTimeMillis(),
        val sessionFolders: Set<File> = emptySet(),
        val retainedBenchmarkFiles: List<CapturedFile> = emptyList(),
        val capturedRecorderMarkers: Map<File, String> = emptyMap(),
    )

    internal fun requestDisable() { disableRequested = true }
    internal fun cancelDisableRequest() { disableRequested = false }
    internal fun clearToken(context: Context): ClearToken = synchronized(lock) {
        val capturedAt = System.currentTimeMillis()
        val directory = File(SessionFiles.logDirectory(context), BENCHMARKS_DIR)
        val files = directory.listFiles()?.filter { file ->
            file.isFile && (file.extension == "csv" || file.name.endsWith(".recording") ||
                file.name.endsWith(".pending") || file.name.endsWith(".opted-out"))
        }?.toSet().orEmpty()
        val currentOutput = output
        val outputFileKey = currentOutput?.takeIf { it.exists() }?.let(::fileKey)
        val sessionFolders = SessionPaths.sessionFolders(context).toSet()
        val retainedBenchmarkFiles = sessionFolders.mapNotNull { folder ->
            File(folder, FILE).takeIf { it.isFile }?.let { file ->
                CapturedFile(file, fileKey(file), file.length(), file.lastModified())
            }
        }
        val capturedRecorderMarkers = (
            directory.listFiles()?.filter { it.isFile && it.name.endsWith(".recorder") }.orEmpty() +
                sessionFolders.map { File(it, FILE + ".recorder") }.filter { it.isFile }
            ).distinct().mapNotNull { marker ->
                runCatching { marker to marker.readText() }.getOrNull()
            }.toMap()
        ClearToken(
            generation, currentOutput, files, outputFileKey, capturedAt, sessionFolders,
            retainedBenchmarkFiles, capturedRecorderMarkers,
        )
    }

    private fun fileKey(file: File): Any? = runCatching {
        java.nio.file.Files.readAttributes(
            file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java,
        ).fileKey()
    }.getOrNull()

    internal fun isSameCapturedFile(captured: CapturedFile): Boolean {
        val file = captured.file
        if (!file.isFile) return false
        val currentKey = fileKey(file)
        return if (captured.fileKey != null) {
            currentKey == captured.fileKey
        } else {
            currentKey == null && file.length() == captured.length && file.lastModified() == captured.modifiedAt
        }
    }

    /** Makes a benchmark unavailable to sharing if Clear Logs cannot remove its session folder. */
    internal fun markIneligibleForSharing(file: File): Boolean = runCatching {
        optOutMarker(file).writeText("")
        true
    }.onFailure { Log.w(TAG, "could not mark benchmark ineligible for sharing: $file", it) }.getOrDefault(false)

    private fun optOutMarker(file: File) = File(file.parentFile, file.name + ".opted-out")

    private fun recorderMarker(file: File) = File(file.parentFile, file.name + ".recorder")

    private fun provenanceSecret(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences("session-performance-log", Context.MODE_PRIVATE)
        return prefs.getString("provenance-secret", null) ?: java.util.UUID.randomUUID().toString().also {
            check(prefs.edit().putString("provenance-secret", it).commit())
        }
    }

    private fun provenanceValue(context: Context, file: File, nonce: String, identityKey: String): String {
        val input = provenanceSecret(context) + "\n" + canonicalPath(file) + "\n" + identityKey + "\n" + nonce
        return java.security.MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    internal fun writeRecorderMarker(context: Context, file: File, identity: Any? = fileKey(file)) {
        val identityKey = identity?.toString()
            ?: throw java.io.IOException("filesystem file identity unavailable for benchmark provenance")
        val nonce = java.util.UUID.randomUUID().toString()
        recorderMarker(file).writeText("$nonce\n$identityKey\n${provenanceValue(context, file, nonce, identityKey)}\n")
    }

    internal fun hasRecorderProvenance(context: Context, file: File): Boolean = runCatching {
        val parts = recorderMarker(file).readLines()
        val currentIdentity = fileKey(file)?.toString() ?: return@runCatching false
        parts.size == 3 && parts[0].isNotBlank() && parts[1] == currentIdentity &&
            parts[2] == provenanceValue(context, file, parts[0], parts[1])
    }.getOrDefault(false)

    private fun deleteRecorderMarkerIfUnchanged(file: File, capturedContent: String? = null) {
        val marker = recorderMarker(file)
        if (capturedContent == null || runCatching { marker.readText() == capturedContent }.getOrDefault(false)) {
            marker.delete()
        }
    }

    internal fun removeCapturedRecorderMarkerAfterCsvDeleted(csv: File, token: ClearToken) {
        if (csv.exists()) return
        val marker = recorderMarker(csv)
        val captured = token.capturedRecorderMarkers[marker] ?: return
        deleteRecorderMarkerIfUnchanged(csv, captured)
    }

    private fun deleteCsvAndMarkers(file: File): Boolean {
        val deleted = file.delete() || !file.exists()
        if (deleted && !file.exists()) {
            optOutMarker(file).delete()
            recorderMarker(file).delete()
        }
        return deleted
    }

    private fun deleteCapturedCsvAndMarkers(
        file: File,
        token: ClearToken,
        markerContentCapturedForRecovery: String? = null,
    ): Boolean {
        val deleted = file.delete() || !file.exists()
        if (!deleted || file.exists()) return false
        optOutMarker(file).delete()
        val marker = recorderMarker(file)
        val captured = token.capturedRecorderMarkers[marker] ?: markerContentCapturedForRecovery
        if (captured != null && marker.isFile &&
            runCatching { marker.readText() == captured }.getOrDefault(false)) {
            marker.delete()
        }
        return true
    }

    private fun discardOptedOut(file: File) {
        if ((file.delete() || !file.exists()) && !file.exists()) {
            optOutMarker(file).delete()
            recorderMarker(file).delete()
        } else runCatching { optOutMarker(file).writeText("") }
            .onFailure { Log.w(TAG, "could not mark opted-out benchmark ineligible", it) }
    }

    private val retirementPending = java.util.concurrent.ConcurrentHashMap<String, CapturedFile>()

    internal fun markRetirementPending(file: File) {
        val path = canonicalPath(file) ?: file.absoluteFile.toPath().normalize().toString()
        retirementPending[path] = CapturedFile(file, fileKey(file), file.length(), file.lastModified())
    }

    internal fun isEligibleForSharing(file: File): Boolean {
        val path = canonicalPath(file) ?: file.absoluteFile.toPath().normalize().toString()
        val pending = retirementPending[path]
        if (pending != null) {
            if (isSameCapturedFile(pending)) return false
            retirementPending.remove(path, pending)
        }
        return !optOutMarker(file).exists()
    }

    fun start(context: Context, directory: File) {
        synchronized(lock) {
            val sessionPath = canonicalPath(directory) ?: return
            if (reservedMutations.any { overlaps(it, sessionPath) }) {
                Log.w(TAG, "skipping performance log start while its session path is being mutated")
                return
            }
            if (!SessionPrefs.performanceBenchmarkLogs(context)) {
                output?.takeIf { it.isFile }?.let(::discardOptedOut)
                stopLocked()
                disableRequested = true
                suppressPreserveOnStop = true
                return
            }
            stopLocked()
            disableRequested = false
            suppressPreserveOnStop = false
            recoverInterruptedLocked(context)
            val runGeneration = generation
            val file = if (SessionPaths.currentSessionLogsRetained(context)) {
                File(directory, FILE)
            } else {
                File(File(SessionFiles.logDirectory(context), BENCHMARKS_DIR).apply { mkdirs() },
                    ".${directory.name}-${java.util.UUID.randomUUID()}.recording")
            }
            runCatching {
                optOutMarker(file).delete()
                intervalMs = SessionPrefs.performanceBenchmarkIntervalSeconds(context) * 1_000L
                file.writeText(
                    "elapsed_ms,interval_seconds,fps_current,fps_average,frametime_ms,frametime_min_ms,frametime_max_ms,frametime_stddev_ms,frametime_p50_ms,frametime_p95_ms,frametime_p99_ms,frame_samples_graph,frames_presented_interval,frames_over_33ms_graph,frames_over_50ms_graph,fps_1_percent_low,fps_0_1_percent_low,slow_frames_last_1s,host_cpu_percent,game_process_cpu_percent,cpu_per_core_percent,cpu_governors,cpu_freq_min_mhz,cpu_freq_max_mhz,cpu_throttle_events_interval,gpu_load_percent,gpu_busy_percent,cpu_clock_mhz,gpu_clock_mhz,cpu_temperature_c,gpu_temperature_c,launcher_cpu_ms_total,game_process_rss_mb,game_process_pss_mb,zram_used_mb,memory_pressure_some_avg10,available_memory_mb,total_memory_mb,used_ram_mb,used_vram_mb,swap_used_mb,battery_percent,battery_temperature_c,battery_power_mw,power_source,thermal_status,display_width,display_height,display_refresh_hz,game_engine,game_output_width,game_output_height,game_refresh_hz,steam_focused,framegen_active,framegen_engine,framegen_mode,framegen_source_fps,framegen_output_fps,framegen_generated_log_delta,framegen_generated_total,framegen_output_source_ratio\n"
                )
                writeRecorderMarker(context, file)
                output = file
                startedAt = SystemClock.elapsedRealtime()
                nextSampleAt = startedAt
                previousCpu = readCpuTotals()
                previousCoreCpu = readPerCoreCpuTotals()
                previousGpuBusy = readGpuBusy()
                previousFrameCount = 0L
                previousGameCpuTicks = null
                previousGamePid = 0
                frameGenEngine = ""
                frameGenMode = ""
                generatedFramesInterval = 0L
                generatedFramesTotal = 0L
                appLogFile = File(directory, "app.log")
                appLogOffset = appLogFile?.length() ?: 0L
                previousThrottleCount = readThrottleCount()
                val app = context.applicationContext
                hudMetrics = com.droiddeck.launcher.hud.HudMetrics(app)
                frameFeed = runCatching { GameFrameFeed.forRoot(LinuxRuntime.rootDir(app)) }
                    .onFailure { Log.w(TAG, "game frame feed unavailable; FPS fields will be blank", it) }
                    .getOrNull()
                executor = Executors.newSingleThreadScheduledExecutor { task ->
                    Thread(task, "session-performance-log").apply { isDaemon = true }
                }.also { service ->
                    service.scheduleAtFixedRate({ tick(app, runGeneration) }, 0, FRAME_POLL_MS, TimeUnit.MILLISECONDS)
                }
            }.onFailure {
                output = null
                executor?.shutdownNow()
                executor = null
                frameFeed?.close()
                frameFeed = null
                hudMetrics = null
                Log.w(TAG, "could not start performance log", it)
            }
        }
    }

    fun stop(context: Context? = null, preserveCsvOnly: Boolean = false) {
        synchronized(lock) {
            val file = output
            val optedOut = disableRequested || (context != null && !SessionPrefs.performanceBenchmarkLogs(context))
            if (preserveCsvOnly && !optedOut && !suppressPreserveOnStop && context != null && file?.isFile == true) {
                runCatching {
                    val directory = File(SessionFiles.logDirectory(context), BENCHMARKS_DIR).apply { mkdirs() }
                    val base = if (file.parentFile?.name == BENCHMARKS_DIR) {
                        file.name.removePrefix(".").substringBefore(".recording").ifBlank { "session" }
                    } else file.parentFile?.name ?: "session"
                    val name = "$base-${System.currentTimeMillis()}-${java.util.UUID.randomUUID()}.csv"
                    val published = File(directory, name)
                    if (!validateAndRepairCsv(file)) {
                        deleteCsvAndMarkers(file)
                        throw java.io.IOException("refusing to publish malformed benchmark CSV")
                    }
                    val pending = File(directory, ".$name.pending")
                    val sourceIdentity = fileKey(file)
                        ?: throw java.io.IOException("filesystem file identity unavailable for benchmark publication")
                    writeRecorderMarker(context, published, sourceIdentity)
                    try {
                        if (!file.renameTo(published)) {
                            try {
                                file.copyTo(pending, overwrite = false)
                                val pendingIdentity = fileKey(pending)
                                    ?: throw java.io.IOException("filesystem file identity unavailable for pending benchmark")
                                writeRecorderMarker(context, published, pendingIdentity)
                                if (!pending.renameTo(published)) throw java.io.IOException("could not publish benchmark CSV")
                                if ((file.delete() || !file.exists()) && !file.exists()) recorderMarker(file).delete()
                            } finally {
                                pending.delete()
                            }
                        } else {
                            recorderMarker(file).delete()
                        }
                        if (!hasRecorderProvenance(context, published)) {
                            throw java.io.IOException("published benchmark provenance did not validate")
                        }
                    } catch (failure: Exception) {
                        if (!published.exists()) deleteRecorderMarkerIfUnchanged(published)
                        throw failure
                    }
                    published.setLastModified(System.currentTimeMillis())
                    directory.listFiles { candidate ->
                        candidate.isFile && candidate.extension == "csv" && hasRecorderProvenance(context, candidate)
                    }?.sortedByDescending { it.lastModified() }
                        ?.drop(SessionPaths.KEEP_SESSIONS)
                        ?.forEach { deleteCsvAndMarkers(it) }
                }.onFailure {
                    Log.w(TAG, "could not preserve benchmark CSV", it)
                    if (file.parentFile?.name != BENCHMARKS_DIR && !SessionPaths.retainCurrentForBenchmark(context)) {
                        Log.e(TAG, "could not retain session after benchmark publication failure")
                    }
                }
            } else if (optedOut && file?.isFile == true) {
                discardOptedOut(file)
            }
            stopLocked()
        }
    }

    /** Publishes interrupted benchmark-only recordings after process death. */
    fun recoverInterrupted(context: Context) = synchronized(lock) { recoverInterruptedLocked(context) }

    private fun recoverInterruptedLocked(context: Context) {
        if (!SessionPrefs.performanceBenchmarkLogs(context)) return
        val directory = File(SessionFiles.logDirectory(context), BENCHMARKS_DIR)
        val recordings = directory.listFiles { file -> file.isFile && file.name.startsWith(".") && file.name.endsWith(".recording") }.orEmpty()
        recordings.forEach { source ->
            if (source == output || !isEligibleForSharing(source) ||
                !hasRecorderProvenance(context, source)) return@forEach
            runCatching {
                val recordingModified = source.lastModified()
                if (!validateAndRepairCsv(source)) {
                    deleteCsvAndMarkers(source)
                    return@runCatching
                }
                val base = source.name.removePrefix(".").removeSuffix(".recording").ifBlank { "recovered-session" }
                val existingShareable = directory.listFiles { file ->
                    file.isFile && file.extension == "csv" && file.name.startsWith("$base-")
                }.orEmpty().any { candidate ->
                    hasRecorderProvenance(context, candidate) && validateAndRepairCsv(candidate)
                }
                if (existingShareable) {
                    deleteCsvAndMarkers(source)
                    return@runCatching
                }
                val name = "$base-${System.currentTimeMillis()}-${java.util.UUID.randomUUID()}.csv"
                val published = File(directory, name)
                val pending = File(directory, ".$name.pending")
                val sourceIdentity = fileKey(source)
                    ?: throw java.io.IOException("filesystem file identity unavailable for benchmark recovery")
                writeRecorderMarker(context, published, sourceIdentity)
                try {
                    if (!source.renameTo(published)) {
                        try {
                            source.copyTo(pending, overwrite = false)
                            val pendingIdentity = fileKey(pending)
                                ?: throw java.io.IOException("filesystem file identity unavailable for pending recovery")
                            writeRecorderMarker(context, published, pendingIdentity)
                            if (!pending.renameTo(published)) throw java.io.IOException("could not recover benchmark CSV")
                            if ((source.delete() || !source.exists()) && !source.exists()) recorderMarker(source).delete()
                        } finally {
                            pending.delete()
                        }
                    } else {
                        recorderMarker(source).delete()
                    }
                    if (!hasRecorderProvenance(context, published)) {
                        throw java.io.IOException("recovered benchmark provenance did not validate")
                    }
                    published.setLastModified(recordingModified)
                } catch (failure: Exception) {
                    if (!published.exists()) deleteRecorderMarkerIfUnchanged(published)
                    throw failure
                }
            }.onFailure {
                // Keep a validated source if publication failed for an I/O reason; a later
                // start or share can retry. Invalid CSVs are deleted by validation above.
                Log.w(TAG, "could not recover interrupted benchmark CSV", it)
            }
        }
        directory.listFiles { file ->
            file.isFile && file.extension == "csv" && hasRecorderProvenance(context, file)
        }?.sortedByDescending { it.lastModified() }?.drop(SessionPaths.KEEP_SESSIONS)
            ?.forEach { deleteCsvAndMarkers(it) }
    }
    /** Immediately stops an active recording and discards its unshared session CSV. */
    fun disable(context: Context) {
        requestDisable()
        synchronized(lock) {
            suppressPreserveOnStop = true
            val file = output
            if (file?.isFile == true) discardOptedOut(file)
            stopLocked()
        }
    }

    /** Clears only recordings that existed when Clear Logs began. */
    internal fun clearStandalone(context: Context, token: ClearToken = clearToken(context)): Int = synchronized(lock) {
        val directory = File(SessionFiles.logDirectory(context), BENCHMARKS_DIR)
        val original = token.output
        val active = output
        var deletedCsvs = 0
        // Clear Logs must not revoke benchmark consent or interrupt a recording that is
        // still active. The active output is excluded from the captured deletion set below.
        val preserveActiveRecording = active != null && active == original && executor != null
        if (active != null && active == original && !preserveActiveRecording &&
            (generation == token.generation || executor == null)) {
            if (executor != null) stopLocked()
            if (active.isFile) {
                if (deleteCapturedCsvAndMarkers(active, token)) {
                    if (active.extension == "csv") deletedCsvs++
                } else {
                    discardOptedOut(active)
                }
            }
            if (output == active) output = null
        }

        val capturedRecordings = token.standaloneFiles.filter {
            it.name.startsWith(".") && it.name.endsWith(".recording")
        }
        val capturedPublishedNames = capturedRecordings.map { recording ->
            recording.name.removePrefix(".").removeSuffix(".recording")
        }.toSet()
        val capturedPendingCsvs = token.standaloneFiles.mapNotNull { file ->
            file.name.takeIf { file.name.startsWith(".") && file.name.endsWith(".csv.pending") }
                ?.removePrefix(".")?.removeSuffix(".pending")
        }.toSet()
        val detachedRetainedOutput = original?.takeIf { file ->
            active != original && file.parentFile?.name != BENCHMARKS_DIR && file.isFile &&
                token.outputFileKey != null &&
                runCatching {
                    java.nio.file.Files.readAttributes(file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java).fileKey()
                }.getOrNull() == token.outputFileKey
        }
        val candidates = LinkedHashSet<File>().apply {
            addAll(token.standaloneFiles.filterNot { preserveActiveRecording && it == active })
            detachedRetainedOutput?.takeUnless { preserveActiveRecording && it == active }?.let(::add)
            capturedPublishedNames.forEach { base ->
                directory.listFiles { file ->
                    file.isFile && file.extension == "csv" && file.name.startsWith("$base-")
                }?.forEach(::add)
            }
            capturedPendingCsvs.forEach { add(File(directory, it)) }
        }
        val recoveredPublications = candidates.filter { file ->
            file.isFile && file.extension == "csv" &&
                capturedPublishedNames.any { base -> file.name.startsWith("$base-") }
        }
        val capturedWorkingFiles = token.standaloneFiles.filterNot { it.name.endsWith(".opted-out") }
        candidates.filter { it.name.endsWith(".opted-out") }.forEach { marker ->
            val working = File(marker.parentFile, marker.name.removeSuffix(".opted-out"))
            if (working in capturedWorkingFiles && working.exists()) return@forEach
            if (marker.exists()) marker.delete()
        }
        candidates.filterNot { it.name.endsWith(".opted-out") }.forEach { file ->
            if (!file.exists()) return@forEach
            val recoveryMarker = if (file in recoveredPublications &&
                hasRecorderProvenance(context, file)) {
                runCatching { recorderMarker(file).readText() }.getOrNull()
            } else null
            if (deleteCapturedCsvAndMarkers(file, token, recoveryMarker)) {
                if (file.extension == "csv") deletedCsvs++
            } else {
                discardOptedOut(file)
            }
        }
        token.capturedRecorderMarkers.forEach { (marker, capturedContent) ->
            val csv = File(marker.parentFile, marker.name.removeSuffix(".recorder"))
            if (!csv.exists() && marker.isFile &&
                runCatching { marker.readText() == capturedContent }.getOrDefault(false)) {
                marker.delete()
            }
        }
        // Keep a discard marker whenever its working file could not be removed.
        token.standaloneFiles.filter { it.name.endsWith(".opted-out") }.forEach { marker ->
            val working = File(marker.parentFile, marker.name.removeSuffix(".opted-out"))
            if (!working.exists()) marker.delete()
        }
        if (directory.listFiles().isNullOrEmpty()) directory.delete()
        deletedCsvs
    }

    private fun stopLocked(preserveOutputOnStop: Boolean = false) {
        generation++
        executor?.shutdownNow()
        executor = null
        if (!preserveOutputOnStop) output = null
        previousCpu = null
        previousCoreCpu = emptyMap()
        previousGpuBusy = null
        previousFrameCount = 0L
        generatedFramesInterval = 0L
        generatedFramesTotal = 0L
        appLogOffset = 0L
        appLogFile = null
        previousThrottleCount = null
        frameGenEngine = ""
        frameGenMode = ""
        hudMetrics = null
        runCatching { frameFeed?.close() }
        frameFeed = null
    }

    private fun tick(context: Context, runGeneration: Long) = synchronized(lock) {
        if (runGeneration != generation) return@synchronized
        val nowNs = SystemClock.elapsedRealtimeNanos()
        runCatching { frameFeed?.poll(nowNs) }
            .onFailure { Log.w(TAG, "could not poll game frame metrics", it) }
        if (runGeneration != generation) return@synchronized
        collectGeneratedFrames()
        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs >= nextSampleAt) {
            nextSampleAt = nowMs + intervalMs
            sample(context, nowNs, runGeneration)
        }
    }

    private fun sample(context: Context, nowNs: Long, runGeneration: Long) {
        val file = output ?: return
        try {
            if (!file.isFile || file.length() >= MAX_BYTES) {
                synchronized(lock) { if (generation == runGeneration && output == file) stopLocked(preserveOutputOnStop = true) }
                return
            }
            val memory = ActivityManager.MemoryInfo()
            (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.getMemoryInfo(memory)
            val device = hudMetrics?.snapshot()
            val cpu = readCpuTotals()
            val oldCpu = synchronized(lock) {
                val old = previousCpu
                previousCpu = cpu
                old
            }
            val coreCpu = readPerCoreCpuTotals()
            val corePercent = perCorePercent(coreCpu, previousCoreCpu)
            previousCoreCpu = coreCpu
            val gpuBusy = readGpuBusy()
            val gpuBusyPercent = gpuBusyPercent(gpuBusy, previousGpuBusy)
            previousGpuBusy = gpuBusy
            val throttleCount = readThrottleCount()
            val throttleDelta = if (throttleCount != null && previousThrottleCount != null)
                (throttleCount - previousThrottleCount!!).coerceAtLeast(0) else null
            previousThrottleCount = throttleCount
            val gamePid = frameFeed?.takeIf { it.live }?.pid ?: 0
            if (gamePid != previousGamePid) previousGameCpuTicks = null
            val gameCpuTicks = if (gamePid > 1) readProcessCpuTicks(gamePid) else null
            val processCpuPercent = if (gameCpuTicks != null && previousGameCpuTicks != null &&
                cpu != null && oldCpu != null && cpu.first > oldCpu.first) {
                val deltaTicks = (gameCpuTicks - previousGameCpuTicks!!).coerceAtLeast(0)
                (deltaTicks.toDouble() * Runtime.getRuntime().availableProcessors() * 100.0 /
                    (cpu.first - oldCpu.first)).coerceIn(0.0, Runtime.getRuntime().availableProcessors() * 100.0)
            } else null
            previousGameCpuTicks = gameCpuTicks
            previousGamePid = gamePid
            val gameRss = if (gamePid > 1) readProcessRssKb(gamePid)?.div(1024L) else null
            val gamePss = if (gamePid > 1) readProcessPssKb(gamePid)?.div(1024L) else null
            val zramUsed = readZramUsedMb()
            val cpuFreqMin = readCpuFrequencyMhz("scaling_min_freq")
            val cpuFreqMax = readCpuFrequencyMhz("scaling_max_freq")
            val memoryPressure = readMemoryPressureAvg10()
            val swapUsed = readSwapUsedMb()
            val display = (context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)
                ?.getDisplay(Display.DEFAULT_DISPLAY)
            val displayMode = display?.mode
            val displayRefresh = display?.refreshRate
            val powerSource = batteryPowerSource(context)
            val batteryPower = readBatteryPowerMw()
            val fgActive = runCatching { WaylandCompositor.nativeFrameGenActive() }.getOrNull()
            val fgStats = runCatching { WaylandCompositor.nativeFrameGenStats() }.getOrNull()
            val fgSourceFps = fgStats?.getOrNull(2)?.takeIf { fgActive == true && it > 0f }
            val fgOutputFps = fgStats?.getOrNull(3)?.takeIf { fgActive == true && it > 0f }
            val fgGenerated = synchronized(lock) {
                val interval = generatedFramesInterval
                generatedFramesInterval = 0L
                interval to generatedFramesTotal
            }
            val feed = frameFeed
            val stats = feed?.takeIf { it.live }?.stats
            val frameCount = feed?.sessionFrameCount()
            val framesInInterval = frameCount?.let { (it - previousFrameCount).coerceAtLeast(0L) }
            if (frameCount != null) previousFrameCount = frameCount
            val frameWindow = stats?.let { s -> FloatArray(FrameStats.GRAPH_FRAMES).also { s.graph(it) } }
                ?.filter { it > 0f }.orEmpty()
            val frameMin = frameWindow.minOrNull()
            val frameMax = frameWindow.maxOrNull()
            val frameMean = frameWindow.takeIf { it.isNotEmpty() }?.average()
            val frameStddev = if (frameMean != null) kotlin.math.sqrt(frameWindow.map { (it - frameMean) * (it - frameMean) }.average()) else null
            val framesOver33 = frameWindow.count { it > 33.333334f }
            val framesOver50 = frameWindow.count { it > 50f }
            val cpuPercent = if (cpu != null && oldCpu != null) {
                val totalDelta = cpu.first - oldCpu.first
                val idleDelta = cpu.second - oldCpu.second
                if (totalDelta > 0) ((totalDelta - idleDelta).coerceAtLeast(0) * 100.0 / totalDelta).coerceIn(0.0, 100.0)
                else null
            } else null
            val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            val batteryPercent = if (level >= 0 && scale > 0) level * 100.0 / scale else null
            val tempTenths = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
            val batteryTemp = if (tempTenths != Int.MIN_VALUE) tempTenths / 10.0 else null
            val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.currentThermalStatus
            } else null
            val lows = runCatching { stats?.lows(nowNs) }.getOrNull()
            val framePercentiles = framePercentiles(stats)
            val fields = listOf(
                (SystemClock.elapsedRealtime() - startedAt).toString(),
                (intervalMs / 1_000L).toString(),
                stats?.fps?.takeIf { it > 0f }?.csv() ?: "",
                stats?.averageFps()?.takeIf { it > 0f }?.csv() ?: "",
                stats?.takeIf { it.fps > 0f }?.frametimeMs()?.csv() ?: "",
                frameMin?.csv() ?: "",
                frameMax?.csv() ?: "",
                frameStddev?.csv() ?: "",
                framePercentiles?.getOrNull(0)?.csv() ?: "",
                framePercentiles?.getOrNull(1)?.csv() ?: "",
                framePercentiles?.getOrNull(2)?.csv() ?: "",
                if (stats != null) frameWindow.size.toString() else "",
                framesInInterval?.toString() ?: "",
                if (stats != null) framesOver33.toString() else "",
                if (stats != null) framesOver50.toString() else "",
                lows?.low1Fps?.takeIf { it > 0f }?.csv() ?: "",
                lows?.low01Fps?.takeIf { it > 0f }?.csv() ?: "",
                stats?.slowFrames(nowNs, 1_000_000_000L)?.toString() ?: "",
                (device?.cpuPercent?.toString() ?: cpuPercent?.csv() ?: ""),
                processCpuPercent?.csv() ?: "",
                corePercent?.joinToString(";") { "${it.first}:${it.second.csv()}" } ?: "",
                readCpuGovernors(),
                cpuFreqMin?.csv() ?: "",
                cpuFreqMax?.csv() ?: "",
                throttleDelta?.toString() ?: "",
                device?.gpuPercent?.toString() ?: "",
                gpuBusyPercent?.csv() ?: "",
                device?.cpuClockMhz?.toString() ?: "",
                device?.gpuClockMhz?.toString() ?: "",
                device?.cpuTempC?.toString() ?: "",
                device?.gpuTempC?.toString() ?: "",
                android.os.Process.getElapsedCpuTime().toString(),
                gameRss?.toString() ?: "",
                gamePss?.toString() ?: "",
                zramUsed?.toString() ?: "",
                memoryPressure?.csv() ?: "",
                (memory.availMem / (1024 * 1024)).toString(),
                (memory.totalMem / (1024 * 1024)).toString(),
                device?.let { (it.ramUsedBytes / (1024 * 1024)).toString() } ?: "",
                device?.vramUsedBytes?.let { (it / (1024 * 1024)).toString() } ?: "",
                swapUsed?.toString() ?: "",
                (device?.battery?.percent?.toString() ?: batteryPercent?.csv() ?: ""),
                (device?.battery?.tempC?.toString() ?: batteryTemp?.csv() ?: ""),
                batteryPower?.csv() ?: "",
                powerSource,
                thermal?.toString() ?: "",
                displayMode?.physicalWidth?.toString() ?: "",
                displayMode?.physicalHeight?.toString() ?: "",
                displayRefresh?.csv() ?: "",
                frameFeed?.engine ?: "",
                frameFeed?.outputWidth?.takeIf { it > 0 }?.toString() ?: "",
                frameFeed?.outputHeight?.takeIf { it > 0 }?.toString() ?: "",
                frameFeed?.refreshMilliHz?.takeIf { it > 0 }?.div(1000f)?.csv() ?: "",
                frameFeed?.steamFocused?.toString() ?: "",
                fgActive?.toString() ?: "",
                frameGenEngine,
                frameGenMode,
                fgSourceFps?.csv() ?: "",
                fgOutputFps?.csv() ?: "",
                fgGenerated.first.toString(),
                fgGenerated.second.toString(),
                if (fgSourceFps != null && fgSourceFps > 0f && fgOutputFps != null) (fgOutputFps / fgSourceFps).csv() else "",
            )
            val selectedMetrics = SessionPrefs.performanceBenchmarkMetrics(context)
            val row = fields.mapIndexed { index, value ->
                val metric = when (index) {
                    in 2..17 -> "fps"
                    in 18..23, 27, 31 -> "cpu"
                    25, 26, 28 -> "gpu"
                    24, 29, 30, 45 -> "thermal"
                    in 32..40 -> "memory"
                    in 41..44 -> "battery"
                    in 46..53 -> "display"
                    in 54..61 -> "framegen"
                    else -> null
                }
                if (metric != null && metric !in selectedMetrics) "" else value
            }.joinToString(",") + "\n"
            val encodedRow = row.toByteArray(Charsets.UTF_8)
            synchronized(lock) {
                if (generation == runGeneration && output == file) {
                    if (file.length() + encodedRow.size <= MAX_BYTES) {
                        val previousLength = file.length()
                        try {
                            FileOutputStream(file, true).use { it.write(encodedRow) }
                        } catch (e: Exception) {
                            runCatching { RandomAccessFile(file, "rw").use { it.setLength(previousLength) } }
                                .onFailure { Log.w(TAG, "could not roll back incomplete benchmark row", it) }
                            throw e
                        }
                    } else {
                        stopLocked(preserveOutputOnStop = true)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "could not append performance sample", e)
        }
    }

    internal fun <T> withRecorderLock(block: () -> T): T = synchronized(lock) { block() }

    internal fun reserveMutation(directory: File): String? = synchronized(lock) {
        val root = canonicalPath(directory) ?: return@synchronized null
        val active = output?.takeIf { it.isFile }?.let(::canonicalPath)
        if (active != null && active != root && active.startsWith("$root/")) return@synchronized null
        if (reservedMutations.any { overlaps(it, root) }) return@synchronized null
        reservedMutations.add(root)
        root
    }

    internal fun releaseMutation(path: String) = synchronized(lock) {
        reservedMutations.remove(path)
    }

    internal fun hasActiveRecordingUnder(directory: File): Boolean = synchronized(lock) {
        val active = output?.takeIf { it.isFile } ?: return@synchronized false
        val root = canonicalPath(directory) ?: return@synchronized false
        val recording = canonicalPath(active) ?: return@synchronized false
        recording != root && recording.startsWith("$root/")
    }

    internal fun hasReservedMutationUnder(directory: File): Boolean = synchronized(lock) {
        val path = canonicalPath(directory) ?: return@synchronized true
        reservedMutations.any { overlaps(it, path) }
    }

    internal fun isReservedMutationOrDescendant(file: File): Boolean = synchronized(lock) {
        val path = canonicalPath(file) ?: return@synchronized true
        reservedMutations.any { path == it || path.startsWith("$it/") }
    }

    private fun canonicalPath(file: File): String? =
        runCatching { file.canonicalFile.toPath().normalize().toString() }.getOrNull()

    private fun overlaps(first: String, second: String): Boolean =
        first == second || first.startsWith("$second/") || second.startsWith("$first/")

    /** Validates a retained candidate without ever mutating the active recording. */
    internal fun validateForSharing(file: File): Boolean? = synchronized(lock) {
        if (output?.absoluteFile?.toPath()?.normalize() == file.absoluteFile.toPath().normalize()) return@synchronized null
        val valid = validateAndRepairCsv(file)
        if (!valid && !deleteCsvAndMarkers(file)) Log.w(TAG, "could not remove invalid benchmark CSV $file")
        valid
    }

    /** Repairs interrupted rows without changing the recording's age for latest-file ordering. */
    internal fun validateAndRepairCsv(file: File): Boolean {
        val modified = file.lastModified()
        val valid = validateAndRepairCsvContents(file)
        if (file.isFile) file.setLastModified(modified)
        return valid
    }

    private fun validateAndRepairCsvContents(file: File): Boolean {
        if (!file.isFile || file.length() <= 0L) return false
        val columns = file.bufferedReader().use { reader ->
            reader.readLine()?.takeIf { it.startsWith("elapsed_ms,interval_seconds,") }?.split(',')?.size
        } ?: return false
        RandomAccessFile(file, "rw").use { recording ->
            val length = recording.length()
            if (length == 0L) return false
            recording.seek(length - 1L)
            if (recording.read() != '\n'.code) {
                var position = length - 1L
                while (position >= 0L) {
                    recording.seek(position)
                    if (recording.read() == '\n'.code) break
                    position--
                }
                if (position < 0L) return false
                recording.setLength(position + 1L)
            }
        }
        if (file.length() <= 0L) return false
        return file.bufferedReader().useLines { lines ->
            val rows = lines.iterator()
            if (!rows.hasNext() || rows.next().split(',').size != columns) return@useLines false
            var hasData = false
            while (rows.hasNext()) {
                val row = rows.next()
                if (row.split(',').size != columns) return@useLines false
                hasData = true
            }
            hasData
        }
    }

    private fun collectGeneratedFrames() {
        val file = appLogFile ?: return
        runCatching {
            if (!file.isFile) return
            RandomAccessFile(file, "r").use { log ->
                if (log.length() < appLogOffset) appLogOffset = 0L
                log.seek(appLogOffset)
                while (true) {
                    val line = log.readLine() ?: break
                    val count = generatedFramesPattern.find(line)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
                    val generating = Regex("""generating: (LSFG Native|DD-FG Native|ZeroFG) (.+?) at \d+x\d+""").find(line)
                    val modeChange = Regex("""(LSFG Native|DD-FG Native|ZeroFG) now (.+)$""").find(line)
                    if (generating != null || modeChange != null) synchronized(lock) {
                        val match = generating ?: modeChange!!
                        frameGenEngine = match.groupValues[1]
                        frameGenMode = match.groupValues[2].trim()
                    }
                    if (count > 0) synchronized(lock) {
                        generatedFramesInterval += count
                        generatedFramesTotal += count
                    }
                }
                appLogOffset = log.filePointer
            }
        }.onFailure { Log.d(TAG, "could not read frame-generation counters", it) }
    }

    private fun readPerCoreCpuTotals(): Map<Int, Pair<Long, Long>> = runCatching {
        File("/proc/stat").useLines { lines ->
            lines.mapNotNull { line ->
                val parts = line.trim().split(Regex("\\s+"))
                val match = Regex("cpu(\\d+)").matchEntire(parts.firstOrNull().orEmpty()) ?: return@mapNotNull null
                val values = parts.drop(1).mapNotNull { it.toLongOrNull() }
                if (values.size < 4) return@mapNotNull null
                val total = values.take(8).sum()
                val idle = values[3] + (values.getOrNull(4) ?: 0L)
                match.groupValues[1].toInt() to (total to idle)
            }.toMap()
        }
    }.getOrDefault(emptyMap())

    private fun perCorePercent(current: Map<Int, Pair<Long, Long>>, previous: Map<Int, Pair<Long, Long>>): List<Pair<Int, Double>>? {
        if (current.isEmpty() || previous.isEmpty()) return null
        return current.mapNotNull { (core, now) ->
            val old = previous[core] ?: return@mapNotNull null
            val total = now.first - old.first
            val idle = now.second - old.second
            if (total <= 0) null else core to (((total - idle).coerceAtLeast(0) * 100.0 / total).coerceIn(0.0, 100.0))
        }.takeIf { it.isNotEmpty() }
    }


    private fun readCpuFrequencyMhz(name: String): Double? = runCatching {
        val values = File("/sys/devices/system/cpu").listFiles { f -> f.name.matches(Regex("cpu\\d+")) }
            ?.mapNotNull { cpu -> File(cpu, "cpufreq/$name").takeIf { it.canRead() }?.readText()?.trim()?.toLongOrNull() }
            ?.filter { it > 0L } ?: return null
        if (values.isEmpty()) null else values.average() / 1000.0
    }.getOrNull()

    private fun readProcessPssKb(pid: Int): Long? = runCatching {
        File("/proc/$pid/smaps_rollup").useLines { lines ->
            lines.firstOrNull { it.startsWith("Pss:") }?.split(Regex("\\s+"))?.getOrNull(1)?.toLongOrNull()
        }
    }.getOrNull()

    private fun readZramUsedMb(): Long? = runCatching {
        val stats = File("/sys/block/zram0/mm_stat").readText().trim().split(Regex("\\s+"))
        stats.getOrNull(2)?.toLongOrNull()?.div(1024L * 1024L)
    }.getOrNull()

    private fun readCpuGovernors(): String = runCatching {
        File("/sys/devices/system/cpu").listFiles { f -> f.name.matches(Regex("cpu\\d+")) }
            ?.sortedBy { it.name.removePrefix("cpu").toIntOrNull() ?: Int.MAX_VALUE }
            ?.mapNotNull { cpu -> File(cpu, "cpufreq/scaling_governor").takeIf { it.canRead() }?.readText()?.trim() }
            ?.distinct()?.joinToString(";").orEmpty()
    }.getOrDefault("")

    private fun readThrottleCount(): Long? = runCatching {
        File("/sys/devices/system/cpu").listFiles { f -> f.name.matches(Regex("cpu\\d+")) }
            ?.mapNotNull { cpu ->
                File(cpu, "thermal_throttle").listFiles()
                    ?.filter { it.name.endsWith("_throttle_count") }
                    ?.mapNotNull { it.readText().trim().toLongOrNull() }?.sum()
            }?.sum()
    }.getOrNull()

    private fun readGpuBusy(): Pair<Long, Long>? = runCatching {
        val values = File("/sys/class/kgsl/kgsl-3d0/gpubusy").readText().trim().split(Regex("\\s+"))
        if (values.size < 2) null else {
            val busy = values[0].toLongOrNull() ?: return null
            val total = values[1].toLongOrNull() ?: return null
            busy to total
        }
    }.getOrNull()

    private fun gpuBusyPercent(current: Pair<Long, Long>?, previous: Pair<Long, Long>?): Double? {
        if (current == null) return null
        // The target kernels reset gpubusy on read; each sample already represents its own interval.
        val busy = current.first
        val total = current.second
        return if (busy >= 0 && total > 0) (busy * 100.0 / total).coerceIn(0.0, 100.0) else null
    }


    private fun readProcessCpuTicks(pid: Int): Long? = runCatching {
        val stat = File("/proc/$pid/stat").readText()
        val close = stat.lastIndexOf(')')
        if (close < 0) return null
        val fields = stat.substring(close + 1).trim().split(Regex("\\s+"))
        val user = fields.getOrNull(11)?.toLongOrNull() ?: return null
        val system = fields.getOrNull(12)?.toLongOrNull() ?: return null
        user + system
    }.getOrNull()

    private fun readProcessRssKb(pid: Int): Long? = runCatching {
        File("/proc/$pid/status").useLines { lines ->
            lines.firstOrNull { it.startsWith("VmRSS:") }?.split(Regex("\\s+"))?.getOrNull(1)?.toLongOrNull()
        }
    }.getOrNull()

    private fun readMemoryPressureAvg10(): Double? = runCatching {
        File("/proc/pressure/memory").useLines { lines ->
            lines.firstOrNull { it.startsWith("some ") }?.split(Regex("\\s+"))
                ?.firstOrNull { it.startsWith("avg10=") }?.substringAfter("=")?.toDoubleOrNull()
        }
    }.getOrNull()

    private fun readSwapUsedMb(): Long? = runCatching {
        val values = File("/proc/meminfo").readLines().mapNotNull { line ->
            val parts = line.split(Regex("\\s+"))
            if (parts.size >= 3 && (parts[0] == "SwapTotal:" || parts[0] == "SwapFree:"))
                parts[0] to (parts[1].toLongOrNull() ?: return@mapNotNull null) else null
        }.toMap()
        val total = values["SwapTotal:"] ?: return null
        val free = values["SwapFree:"] ?: return null
        (total - free).coerceAtLeast(0) / 1024L
    }.getOrNull()

    private fun batteryPowerSource(context: Context): String {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        return when (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) {
            BatteryManager.BATTERY_PLUGGED_AC -> "ac"
            BatteryManager.BATTERY_PLUGGED_USB -> "usb"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
            else -> "battery"
        }
    }

    private fun readBatteryPowerMw(): Double? = runCatching {
        val currentUa = File("/sys/class/power_supply/battery/current_now").readText().trim().toLongOrNull() ?: return null
        val voltageUv = File("/sys/class/power_supply/battery/voltage_now").readText().trim().toLongOrNull() ?: return null
        kotlin.math.abs(currentUa.toDouble() * voltageUv.toDouble()) / 1_000_000_000.0
    }.getOrNull()

    private fun framePercentiles(stats: FrameStats?): FloatArray? {
        if (stats == null) return null
        val window = FloatArray(FrameStats.GRAPH_FRAMES)
        if (stats.graph(window) == 0L) return null
        val sorted = window.filter { it > 0f }.sorted()
        if (sorted.isEmpty()) return null
        fun at(p: Double) = sorted[((sorted.size - 1) * p).toInt().coerceIn(0, sorted.size - 1)]
        return floatArrayOf(at(0.50), at(0.95), at(0.99))
    }

    private fun Double.csv(): String = String.format(Locale.US, "%.1f", this)
    private fun Float.csv(): String = String.format(Locale.US, "%.2f", this)

    private fun readCpuTotals(): Pair<Long, Long>? = runCatching {
        val fields = File("/proc/stat").useLines { lines ->
            lines.first().trim().split(Regex("\\s+")).drop(1).mapNotNull { it.toLongOrNull() }
        }
        if (fields.size < 4) return null
        val idle = fields[3] + (fields.getOrNull(4) ?: 0L)
        fields.take(8).sum() to idle
    }.getOrNull()
}
