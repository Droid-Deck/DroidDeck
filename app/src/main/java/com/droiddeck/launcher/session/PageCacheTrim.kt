package com.droiddeck.launcher.session

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.atomic.AtomicLong
import java.util.function.BooleanSupplier

internal object PageCacheTrim {
    private const val TAG = "PageCacheTrim"
    internal const val MIN_FILE_BYTES = 8L shl 20
    private const val POLL_MS = 3000L
    internal const val RESCAN_MS = 120_000L
    private val generation = AtomicLong()
    private val library = RecentScan()

    data class Mem(val freeKb: Long, val fileKb: Long)
    private class Scan(val root: File, val at: Long, val files: List<ByteArray>)

    internal class RecentScan {
      private var last: Scan? = null

      @Synchronized fun lookup(root: File, now: Long): List<ByteArray>? =
        last?.takeIf { it.root == root && now - it.at in 0 until RESCAN_MS }?.files

      @Synchronized fun publish(root: File, at: Long, files: List<ByteArray>, active: BooleanSupplier): Boolean {
        // A cancelled native walk can return a partial list.
        if (!active.asBoolean) return false
        last = Scan(root, at, files)
        return true
      }

      @Synchronized fun expire(now: Long) {
        if (last?.let { now - it.at >= RESCAN_MS } == true) last = null
      }
    }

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

    internal fun untilCancelled(alive: () -> Boolean): BooleanSupplier {
      // The collector and its caller run on the same worker. A stopped service can briefly run again.
      var active = true
      return BooleanSupplier {
        active = active && alive()
        active
      }
    }

    fun start(localRoot: File, libraryRoot: () -> File?, alive: () -> Boolean) {
        // A new service instance can start while the previous instance is still scanning.
        val id = synchronized(library) { generation.incrementAndGet() }
        val active = untilCancelled { generation.get() == id && alive() }
        Thread({
            var baseline = 0L
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            val local = RecentScan()
            var trims = 0
            var failureLogged = false
            while (active.asBoolean) {
                runCatching {
                    val mem = parse(File("/proc/meminfo").readText())
                    if (mem != null && shouldTrim(mem, baseline)) {
                        val began = System.nanoTime()
                        var count = 0
                        var after: Mem? = mem
                        // Reclaim local files before paying for a walk through Android's SD card provider.
                        for (root in listOfNotNull(localRoot, libraryRoot())) {
                            if (!active.asBoolean) return@Thread
                            if (!shouldTrim(after ?: mem, baseline)) break
                            if (!root.isDirectory) continue
                            // Only the secondary library walk survives a session restart.
                            val cache = if (root == localRoot) local else library
                            val now = SystemClock.elapsedRealtime()
                            val files = cache.lookup(root, now) ?: run {
                                val found = scan(root, active)
                                val end = SystemClock.elapsedRealtime()
                                if (!cache.publish(root, end, found, active)) return@Thread
                                if (cache === library) Handler(Looper.getMainLooper()).postDelayed({
                                  library.expire(SystemClock.elapsedRealtime())
                                }, RESCAN_MS)
                                Log.i(TAG, "scan: ${found.size} files, ${end - now} ms")
                                found
                            }
                            for (path in files) {
                                if (!active.asBoolean) return@Thread
                                PageCacheNative.fadviseDontNeed(path)
                            }
                            count += files.size
                            after = parse(File("/proc/meminfo").readText())
                        }
                        baseline = after?.fileKb ?: mem.fileKb
                        trims++
                        Log.i(TAG, "trim #$trims: free ${mem.freeKb / 1024} -> ${after?.freeKb?.div(1024)} MB, file cache ${mem.fileKb / 1024} -> ${after?.fileKb?.div(1024)} MB, $count files, ${(System.nanoTime() - began) / 1_000_000} ms")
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

    private fun scan(root: File, active: BooleanSupplier): List<ByteArray> {
        val paths = ArrayList<ByteArray>()
        if (PageCacheNative.collect(root.absolutePath.toByteArray(), MIN_FILE_BYTES, paths, active)) return paths
        return bigFiles(root).map { it.path.toByteArray() }
    }
}

internal object PageCacheNative {
    init {
        System.loadLibrary("sdnative")
    }

    @JvmStatic external fun collect(root: ByteArray, minimum: Long, results: ArrayList<ByteArray>, active: BooleanSupplier): Boolean
    @JvmStatic external fun fadviseDontNeed(path: ByteArray): Int
}
