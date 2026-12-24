package com.droiddeck.launcher.session

import com.droiddeck.launcher.files.FileStamp
import java.io.File

object OverlayShown {
    private data class CachedState(
        val tmpPath: String,
        val dirStamp: FileStamp?,
        val candidates: List<File>,
        val configPath: String?,
        val configStamp: FileStamp?,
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
        stampOf: (File) -> FileStamp? = FileStamp::read,
    ): Boolean {
        val tmpDir = File(root, "tmp")
        val dirStamp = stampOf(tmpDir)
        if (dirStamp == null || !dirStamp.isDirectory) {
            clearFor(tmpDir.path)
            return false
        }
        val prev = synchronized(lock) { cached?.takeIf { it.tmpPath == tmpDir.path } }

        val dirStable = dirStamp.settled(nowMs)
        val reusedDir = prev != null && dirStable && prev.dirStamp == dirStamp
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
        var newestStamp: FileStamp? = null
        for (candidate in candidates) {
            val stamp = stampOf(candidate) ?: continue
            if (newestStamp == null || stamp.modifiedNs > newestStamp.modifiedNs) {
                newest = candidate
                newestStamp = stamp
            }
        }

        val cacheDir = dirStable && stampOf(tmpDir) == dirStamp

        if (newest == null || newestStamp == null) {
            if (cacheDir) {
                synchronized(lock) {
                    cached = CachedState(tmpDir.path, dirStamp, candidates, null, null, false)
                }
            } else {
                clearFor(tmpDir.path)
            }
            return false
        }

        val fileStable = newestStamp.settled(nowMs)
        if (prev != null && fileStable
            && prev.configPath == newest.path
            && prev.configStamp == newestStamp
        ) {
            if (!reusedDir) {
                synchronized(lock) {
                    cached = CachedState(
                        tmpDir.path,
                        if (cacheDir) dirStamp else null,
                        if (cacheDir) candidates else emptyList(),
                        newest.path, newestStamp, prev.shown,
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
        val cacheFile = fileStable && stampOf(newest) == newestStamp
        if (cacheDir || cacheFile) {
            synchronized(lock) {
                cached = CachedState(
                    tmpDir.path,
                    if (cacheDir) dirStamp else null,
                    if (cacheDir) candidates else emptyList(),
                    if (cacheFile) newest.path else null,
                    if (cacheFile) newestStamp else null,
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
}
