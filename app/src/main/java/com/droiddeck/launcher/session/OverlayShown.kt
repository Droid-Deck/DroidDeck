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
        val dirMtime: FileTime,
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
            synchronized(lock) {
                if (cached?.tmpPath == tmpDir.path) cached = null
            }
            return false
        }
        val dirMtime = dirAttrs.lastModifiedTime()
        val dirKey = dirAttrs.fileKey()
        val prev = synchronized(lock) { cached?.takeIf { it.tmpPath == tmpDir.path } }

        val dirStable = abs(nowMs - dirMtime.toMillis()) >= RACY_MTIME_MS
        val candidates = if (prev != null && dirStable && prev.dirMtime == dirMtime && prev.dirKey == dirKey) {
            prev.candidates
        } else {
            onDirScan?.invoke()
            tmpDir.listFiles { f -> f.name.startsWith("mangohud.") || f.name == "droiddeck-mangohud.conf" }
                ?.asList()
                .orEmpty()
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

        if (newest == null || newestAttrs == null) {
            val afterDir = stat(tmpDir)
            if (afterDir != null && afterDir.isDirectory
                && afterDir.lastModifiedTime() == dirMtime
                && afterDir.fileKey() == dirKey
            ) {
                synchronized(lock) {
                    cached = CachedState(tmpDir.path, dirMtime, dirKey, candidates, null, null, -1L, null, false)
                }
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
            if (prev.dirMtime != dirMtime || prev.dirKey != dirKey || prev.candidates !== candidates) {
                synchronized(lock) {
                    cached = CachedState(
                        tmpDir.path, dirMtime, dirKey, candidates,
                        newest.path, fileMtime, fileLen, fileKey, prev.shown,
                    )
                }
            }
            return prev.shown
        }

        onFileRead?.invoke()
        val shown = runCatching { !newest.readText().contains("no_display") }.getOrDefault(false)
        val afterFile = stat(newest)
        if (afterFile != null && afterFile.isRegularFile
            && afterFile.lastModifiedTime() == fileMtime
            && afterFile.size() == fileLen
            && afterFile.fileKey() == fileKey
        ) {
            synchronized(lock) {
                cached = CachedState(
                    tmpDir.path, dirMtime, dirKey, candidates,
                    newest.path, fileMtime, fileLen, fileKey, shown,
                )
            }
        }
        return shown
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
