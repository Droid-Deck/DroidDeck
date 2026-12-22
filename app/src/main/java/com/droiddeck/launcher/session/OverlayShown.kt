package com.droiddeck.launcher.session

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import kotlin.math.abs

object OverlayShown {
    private const val RACY_MTIME_MS = 50L

    private data class CachedState(
        val tmpPath: String,
        val dirMtime: FileTime?,
        val dirKey: Any?,
        val candidates: List<File>,
        val configPath: String?,
        val fileMtime: FileTime?,
        val fileLength: Long,
        val fileKey: Any?,
        val shown: Boolean,
    )

    private val lock = Any()
    private var cached: CachedState? = null

    fun check(root: File): Boolean = checkAt(root, System.currentTimeMillis())

    internal fun checkAt(
        root: File,
        nowMs: Long,
        onDirScan: (() -> Unit)? = null,
        onFileRead: (() -> Unit)? = null,
    ): Boolean {
        val tmpDir = File(root, "tmp")
        val dirAttrs = stat(tmpDir)
        if (dirAttrs == null || !dirAttrs.isDirectory) {
            clearFor(tmpDir.path)
            return false
        }
        val dirMtime = dirAttrs.lastModifiedTime()
        val dirKey = dirAttrs.fileKey()
        val prev = synchronized(lock) { cached?.takeIf { it.tmpPath == tmpDir.path } }

        val dirStable = abs(nowMs - dirMtime.toMillis()) >= RACY_MTIME_MS
        val reusedDir = prev != null && dirStable && prev.dirMtime == dirMtime && prev.dirKey == dirKey
        val candidates = if (reusedDir) {
            prev!!.candidates
        } else {
            onDirScan?.invoke()
            val listed = tmpDir.listFiles { f -> f.name.startsWith("mangohud.") || f.name == "droiddeck-mangohud.conf" }
            if (listed == null) {
                clearFor(tmpDir.path)
                return false
            }
            listed.asList()
        }

        var newest: File? = null
        var newestAttrs: BasicFileAttributes? = null
        for (candidate in candidates) {
            val attrs = stat(candidate) ?: continue
            if (newestAttrs == null || attrs.lastModifiedTime() > newestAttrs.lastModifiedTime()) {
                newest = candidate
                newestAttrs = attrs
            }
        }

        val afterDir = if (dirStable) stat(tmpDir) else null
        val cacheDir = dirStable && afterDir != null && afterDir.isDirectory
            && afterDir.lastModifiedTime() == dirMtime
            && afterDir.fileKey() == dirKey

        if (newest == null || newestAttrs == null) {
            if (cacheDir) {
                synchronized(lock) {
                    cached = CachedState(tmpDir.path, dirMtime, dirKey, candidates, null, null, -1L, null, false)
                }
            } else {
                clearFor(tmpDir.path)
            }
            return false
        }

        val fileMtime = newestAttrs.lastModifiedTime()
        val fileLen = newestAttrs.size()
        val fileKey = newestAttrs.fileKey()
        val fileStable = abs(nowMs - fileMtime.toMillis()) >= RACY_MTIME_MS
        if (prev != null && fileStable
            && prev.configPath == newest.path
            && prev.fileMtime == fileMtime
            && prev.fileLength == fileLen
            && prev.fileKey == fileKey
        ) {
            if (!reusedDir) {
                synchronized(lock) {
                    cached = CachedState(
                        tmpDir.path,
                        if (cacheDir) dirMtime else null,
                        if (cacheDir) dirKey else null,
                        if (cacheDir) candidates else emptyList(),
                        newest.path, fileMtime, fileLen, fileKey, prev.shown,
                    )
                }
            }
            return prev.shown
        }

        onFileRead?.invoke()
        val text = runCatching { newest.readText() }.getOrNull()
        if (text == null) {
            clearFor(tmpDir.path)
            return false
        }
        val shown = !text.contains("no_display")
        val afterFile = if (fileStable) stat(newest) else null
        val cacheFile = fileStable && afterFile != null && afterFile.isRegularFile
            && afterFile.lastModifiedTime() == fileMtime
            && afterFile.size() == fileLen
            && afterFile.fileKey() == fileKey
        if (cacheDir || cacheFile) {
            synchronized(lock) {
                cached = CachedState(
                    tmpDir.path,
                    if (cacheDir) dirMtime else null,
                    if (cacheDir) dirKey else null,
                    if (cacheDir) candidates else emptyList(),
                    if (cacheFile) newest.path else null,
                    if (cacheFile) fileMtime else null,
                    if (cacheFile) fileLen else -1L,
                    if (cacheFile) fileKey else null,
                    shown,
                )
            }
        } else {
            clearFor(tmpDir.path)
        }
        return shown
    }

    private fun clearFor(tmpPath: String) {
        synchronized(lock) {
            if (cached?.tmpPath == tmpPath) cached = null
        }
    }

    internal fun clearCache() {
        synchronized(lock) { cached = null }
    }

    private fun stat(file: File): BasicFileAttributes? = try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
    } catch (_: Exception) {
        null
    }
}
