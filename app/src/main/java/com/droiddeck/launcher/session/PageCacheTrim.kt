package com.droiddeck.launcher.session

import android.util.Log
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

internal object PageCacheTrim {
    private const val TAG = "PageCacheTrim"
    internal const val MIN_FILE_BYTES = 8L shl 20
    private const val POLL_MS = 3000L
    private const val RESCAN_MS = 120_000L

    data class Mem(val freeKb: Long, val fileKb: Long)

    fun parse(meminfo: String): Mem? {
        fun field(name: String) = Regex("""(?m)^$name:\s+(\d+) kB""").find(meminfo)?.groupValues?.get(1)?.toLongOrNull()
        val free = field("MemFree") ?: return null
        val file = (field("Active\\(file\\)") ?: return null) + (field("Inactive\\(file\\)") ?: return null)
        return Mem(free, file)
    }

    fun shouldTrim(mem: Mem, baselineFileKb: Long): Boolean {
        val built = mem.fileKb - baselineFileKb
        return (mem.freeKb < 2560 * 1024 && built >= 768 * 1024) ||
            (mem.freeKb < 1024 * 1024 && built >= 128 * 1024)
    }

    fun start(roots: () -> List<File>, alive: () -> Boolean) {
        Thread({
            var baseline = 0L
            var files = emptyList<File>()
            var scanned = 0L
            var trims = 0
            var failureLogged = false
            while (alive()) {
                runCatching {
                    val mem = parse(File("/proc/meminfo").readText())
                    if (mem != null && shouldTrim(mem, baseline)) {
                        val now = System.currentTimeMillis()
                        if (now - scanned > RESCAN_MS) {
                            files = roots().flatMap { root -> bigFiles(root) }
                            scanned = now
                        }
                        val began = System.nanoTime()
                        files.forEach(::drop)
                        val after = parse(File("/proc/meminfo").readText())
                        baseline = after?.fileKb ?: mem.fileKb
                        trims++
                        Log.i(TAG, "trim #$trims: free ${mem.freeKb / 1024} -> ${after?.freeKb?.div(1024)} MB, file cache ${mem.fileKb / 1024} -> ${after?.fileKb?.div(1024)} MB, ${files.size} files, ${(System.nanoTime() - began) / 1_000_000} ms")
                    }
                }.onFailure {
                    if (!failureLogged) Log.w(TAG, "trim failed: $it")
                    failureLogged = true
                }
                Thread.sleep(POLL_MS)
            }
        }, "page-cache-trim").apply { isDaemon = true }.start()
    }

    // java.io's directory listing hands raw entry names to JNI NewStringUTF, which aborts the
    // process on names that are not valid UTF-8; NIO decodes them with replacement instead.
    // Without FOLLOW_LINKS, symlinked directories are never descended into, like the old onEnter,
    // except that a starting directory that is itself a link has to be resolved first; a link
    // whose target has vanished yields an empty result instead of an error.
    internal fun bigFiles(root: File): List<File> {
        val out = ArrayList<File>()
        val start = root.toPath()
        val real = if (Files.isSymbolicLink(start)) {
            try {
                start.toRealPath()
            } catch (_: IOException) {
                return out
            }
        } else start
        Files.walkFileTree(real, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isRegularFile && attrs.size() >= MIN_FILE_BYTES) out.add(file.toFile())
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, error: IOException): FileVisitResult = FileVisitResult.CONTINUE

            override fun postVisitDirectory(dir: Path, error: IOException?): FileVisitResult = FileVisitResult.CONTINUE
        })
        return out
    }

    private fun drop(file: File) {
        PageCacheNative.fadviseDontNeed(file.path)
    }
}

internal object PageCacheNative {
    init {
        System.loadLibrary("sdnative")
    }

    @JvmStatic external fun fadviseDontNeed(path: String): Int
}
