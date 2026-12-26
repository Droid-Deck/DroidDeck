package com.droiddeck.launcher.session

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import com.droiddeck.launcher.R
import java.io.File
import java.util.ArrayList
import java.util.UUID

object SessionLogShare {
    data class Details(val sizeBytes: Long, val modifiedAt: Long)

    private val main = Handler(Looper.getMainLooper())
    private val benchmarkExportLifetimeMs = 24L * 60L * 60L * 1000L
    private val diagnosticExportLifetimeMs = 24L * 60L * 60L * 1000L
    private val maxDiagnosticExports = 3
    private val performanceShareLock = Any()
    private var performanceShareGeneration = 0L

    /** Invalidates prepared CSVs that have not yet been handed to a recipient. */
    internal fun invalidatePendingPerformanceShares() = synchronized(performanceShareLock) {
        performanceShareGeneration++
    }

    private fun performanceShareToken(): Long = synchronized(performanceShareLock) {
        performanceShareGeneration
    }

    private fun isPerformanceShareCurrent(token: Long): Boolean = synchronized(performanceShareLock) {
        token == performanceShareGeneration
    }

    var progress by mutableStateOf<Float?>(null)
        private set

    fun prepare(context: Context, folder: () -> File?, done: (File?) -> Unit) {
        if (progress != null) return
        progress = 0f
        Thread({
            val zip = runCatching { folder()?.let { dir -> zipFolder(context, dir) { p -> main.post { if (progress != null) progress = p } } } }
                .onFailure { Log.w("SessionLogShare", "could not package session logs", it) }
                .getOrNull()
            main.post { progress = null; done(zip) }
        }, "share-logs").start()
    }

    fun latest(context: Context): File? = sessions(context).lastOrNull()

    fun preparePerformanceCsv(context: Context, done: (File?) -> Unit) {
        if (progress != null) return
        val token = performanceShareToken()
        progress = 0f
        Thread({
            val csv = runCatching { performanceCsv(context) }
                .onFailure { Log.w("SessionLogShare", "could not prepare performance benchmark CSV", it) }
                .getOrNull()
            main.post {
                progress = null
                if (!isPerformanceShareCurrent(token)) {
                    csv?.delete()
                    return@post
                }
                done(csv)
            }
        }, "share-performance-csv").start()
    }

    internal fun performanceCsv(context: Context): File? = SessionPerformanceLog.withRecorderLock {
        performanceCsvLocked(context)
    }

    private fun performanceCsvLocked(context: Context): File? {
        pruneBenchmarkExports(context)
        if (!SessionPrefs.performanceBenchmarkLogs(context)) return null
        val directory = benchmarkExportDir(context).apply { mkdirs() }
        SessionPerformanceLog.recoverInterrupted(context)
        fun validCandidate(csv: File): File? {
            if (!csv.isFile || !SessionPerformanceLog.isEligibleForSharing(csv) ||
                !SessionPerformanceLog.hasRecorderProvenance(context, csv)) return null
            return try {
                when (SessionPerformanceLog.validateForSharing(csv)) {
                    true -> csv
                    false -> null
                    null -> null // Active recording: never repair, truncate, or delete it.
                }
            } catch (failure: Exception) {
                Log.w("SessionLogShare", "could not validate benchmark CSV $csv; skipping it", failure)
                null
            }
        }
        val sessionCsvs = sessions(context).mapNotNull { folder ->
            validCandidate(File(folder, SessionPerformanceLog.FILE))
        }
        val standaloneDir = File(SessionFiles.logDirectory(context), SessionPerformanceLog.BENCHMARKS_DIR)
        val standaloneCsvs = standaloneDir.listFiles { file -> file.isFile && file.extension == "csv" }
            ?.mapNotNull(::validCandidate).orEmpty()
        val source = (sessionCsvs + standaloneCsvs).maxByOrNull { it.lastModified() } ?: return null
        val snapshot = File(directory, "performance-benchmark-${System.currentTimeMillis()}-${UUID.randomUUID()}.csv")
        source.copyTo(snapshot, overwrite = false)
        return snapshot
    }

    fun shareCsvIntent(context: Context, csv: File): Intent {
        val shared = csv
        val uri = FileProvider.getUriForFile(context, context.packageName + ".logs", shared)
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/csv")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, shared.nameWithoutExtension)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(shared.name, uri)
        return Intent.createChooser(send, context.getString(R.string.logshare_chooser))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    fun sessions(context: Context): List<File> {
        val current = SessionPaths.current()?.takeIf { it.isDirectory && SessionPaths.isSessionFolder(it) }
        return (SessionPaths.sessionFolders(context) + listOfNotNull(current))
            .distinctBy { it.absoluteFile.toPath().normalize().toString() }
            .sortedWith(SessionPaths.chronological)
    }

    fun details(folder: File): Details {
        var size = 0L
        var modified = folder.lastModified()
        folder.walkTopDown().filter { it.isFile }.forEach { file ->
            size += file.length()
            modified = maxOf(modified, file.lastModified())
        }
        return Details(size, modified)
    }

    fun deleteSession(context: Context, folder: File): Boolean {
        if (runCatching { SessionPaths.current()?.canonicalFile == folder.canonicalFile }.getOrDefault(false)) return false
        val knownSession = runCatching { folder.canonicalFile }.getOrNull() in sessions(context).mapNotNull { runCatching { it.canonicalFile }.getOrNull() }
        return knownSession && folder.isDirectory && SessionArtifacts.deleteFolder(folder) { it.deleteRecursively() }
    }

    fun prepareEnhanced(context: Context, folder: () -> File?, done: (List<File>) -> Unit) {
        if (progress != null) return
        progress = 0f
        Thread({
            val zips = runCatching {
                folder()?.let { dir ->
                    SessionArtifacts.keeping(dir) {
                        EnhancedSessionLogShare.create(context, dir, onProgress = { p ->
                            main.post { if (progress != null) progress = p }
                        })
                    }
                }.orEmpty()
            }.onFailure { Log.w("SessionLogShare", "could not package enhanced diagnostics", it) }
                .getOrDefault(emptyList())
            main.post { progress = null; done(zips) }
        }, "share-diagnostics").start()
    }


    fun zipFolder(context: Context, folder: File, out: File = File(exportDir(context), "session-${System.currentTimeMillis()}-${UUID.randomUUID()}"), onProgress: ((Float) -> Unit)? = null): File? {
        return SessionArtifacts.keeping(folder) { EnhancedSessionLogShare.createLegacy(context, folder, onProgress, out) }
    }

    const val STORES_DIR = "stores"

    internal fun shareDir(context: Context): File = File(context.cacheDir, "share")

    internal fun exportDir(context: Context): File = File(context.cacheDir, "diagnostic-exports")

    internal fun benchmarkExportDir(context: Context): File = File(context.cacheDir, "benchmark-exports")

    private fun pruneBenchmarkExports(context: Context) {
        val directory = benchmarkExportDir(context)
        val cutoff = System.currentTimeMillis() - benchmarkExportLifetimeMs
        directory.listFiles()?.filter { it.isFile && it.lastModified() < cutoff }?.forEach { it.delete() }
    }

    private fun pruneDiagnosticExports(context: Context) {
        val directory = exportDir(context)
        val cutoff = System.currentTimeMillis() - diagnosticExportLifetimeMs
        val exports = directory.listFiles()?.filter {
            it.isDirectory && !java.nio.file.Files.isSymbolicLink(it.toPath())
        }?.sortedByDescending { it.lastModified() }.orEmpty()
        exports.forEachIndexed { index, export ->
            if (export.lastModified() < cutoff || index >= maxDiagnosticExports) {
                export.deleteRecursively()
            }
        }
    }

    fun clear(context: Context) {
        shareDir(context).deleteRecursively()
        File(context.cacheDir, "shared-logs").deleteRecursively()
        pruneDiagnosticExports(context)
        pruneBenchmarkExports(context)
    }

    fun shareIntent(context: Context, zip: File): Intent {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".logs", zip)
        val send = Intent(Intent.ACTION_SEND)
            .setType("application/zip")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, zip.nameWithoutExtension)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(zip.name, uri)
        return Intent.createChooser(send, context.getString(R.string.logshare_chooser)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    fun shareEnhancedIntent(context: Context, zips: List<File>): Intent {
        require(zips.isNotEmpty())
        val uris = ArrayList(zips.map { FileProvider.getUriForFile(context, context.packageName + ".logs", it) })
        val send = Intent(Intent.ACTION_SEND_MULTIPLE)
            .setType("application/zip")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            .putExtra(Intent.EXTRA_SUBJECT, zips.first().name.substringBeforeLast('-'))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newUri(context.contentResolver, zips.first().name, uris.first()).also { clip ->
            for (i in 1 until uris.size) clip.addItem(ClipData.Item(uris[i]))
        }
        return Intent.createChooser(send, context.getString(R.string.logshare_chooser))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
