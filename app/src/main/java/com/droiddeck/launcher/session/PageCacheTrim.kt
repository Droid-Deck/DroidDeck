package com.droiddeck.launcher.session

import android.util.Log
import java.io.File
import java.nio.file.Files

internal object PageCacheTrim {
    private const val TAG = "PageCacheTrim"
    private const val MIN_FILE_BYTES = 8L shl 20
    private const val POLL_MS = 3000L
    private const val RESCAN_MS = 120_000L
    private const val MIN_TRIM_MS = 30_000L

    data class Mem(val freeKb: Long, val fileKb: Long)

    data class Trim(val before: Mem, val after: Mem?, val files: Int, val failed: Int, val ms: Long)

    fun parse(meminfo: String): Mem? {
        fun field(name: String): Long? =
            Regex("""(?m)^${Regex.escape(name)}:\s+(\d+) kB""").find(meminfo)?.groupValues?.get(1)?.toLongOrNull()
        val free = field("MemFree") ?: return null
        val file = field("Active(file)") ?: return null
        val inactive = field("Inactive(file)") ?: return null
        return Mem(free, file + inactive)
    }

    fun shouldTrim(mem: Mem, baselineFileKb: Long): Boolean {
        val built = mem.fileKb - baselineFileKb
        if (built <= 0) return false
        return (mem.freeKb < 2560 * 1024 && built >= 768 * 1024) ||
            (mem.freeKb < 1024 * 1024 && built >= 128 * 1024)
    }

    fun describe(trim: Trim): String {
        val after = trim.after
        return "trim: free ${trim.before.freeKb / 1024} -> ${after?.freeKb?.div(1024)} MB, " +
            "file cache ${trim.before.fileKb / 1024} -> ${after?.fileKb?.div(1024)} MB, " +
            "${trim.files} file(s), ${trim.failed} failed, ${trim.ms} ms"
    }

    internal class Worker(
        private val roots: () -> List<File>,
        private val alive: () -> Boolean,
        private val readMem: () -> Mem?,
        private val clock: () -> Long,
        private val advise: (String) -> Int,
        private val report: (String) -> Unit,
    ) {
        private var baseline: Long? = null
        private var files = emptyList<File>()
        private var scanned: Long? = null
        private var trimmed: Long? = null

        fun poll() {
            if (!alive()) return
            val before = readMem() ?: return
            val base = baseline
            if (base == null) {
                baseline = before.fileKb
                return
            }
            val now = clock()
            if (!shouldTrim(before, base) || trimmed?.let { now - it < MIN_TRIM_MS } == true) return
            val began = now
            if (scanned?.let { now - it >= RESCAN_MS } != false) {
                val found = mutableListOf<File>()
                for (root in roots()) {
                    if (!alive()) return
                    if (Files.isSymbolicLink(root.toPath())) continue
                    val directory = root.canonicalFile
                    for (file in directory.walkTopDown().onEnter {
                        alive() && !Files.isSymbolicLink(it.toPath())
                    }) {
                        if (!alive()) return
                        if (!Files.isSymbolicLink(file.toPath()) && file.isFile && file.length() >= MIN_FILE_BYTES) {
                            found.add(file)
                        }
                    }
                }
                files = found.distinctBy { it.path }
                scanned = clock()
            }
            var failed = 0
            for (file in files) {
                if (!alive()) return
                if (advise(file.path) != 0) failed++
            }
            if (!alive()) return
            val after = readMem()
            if (!alive()) return
            baseline = after?.fileKb ?: before.fileKb
            val completed = clock()
            trimmed = completed
            report(describe(Trim(before, after, files.size, failed, completed - began)))
        }
    }

    fun start(roots: () -> List<File>, alive: () -> Boolean, report: (String) -> Unit = {}) {
        Thread({
            val worker = Worker(
                roots, alive,
                { parse(File("/proc/meminfo").readText()) },
                { System.nanoTime() / 1_000_000 },
                PageCacheNative::fadviseDontNeed,
                { message -> Log.i(TAG, message); report(message) },
            )
            var failureLogged = false
            while (alive()) {
                runCatching { worker.poll() }.onFailure {
                    if (!failureLogged) Log.w(TAG, "file cache trim failed: $it")
                    failureLogged = true
                }
                if (!alive()) break
                Thread.sleep(POLL_MS)
            }
        }, "page-cache-trim").apply { isDaemon = true }.start()
    }
}

internal object PageCacheNative {
    init {
        System.loadLibrary("sdnative")
    }

    @JvmStatic external fun fadviseDontNeed(path: String): Int
}
