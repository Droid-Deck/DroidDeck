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

    fun start(roots: () -> List<File>, alive: () -> Boolean, report: (String) -> Unit = {}) {
        Thread({
            var baseline = 0L
            var files = emptyList<File>()
            var scanned = 0L
            var trimmed = 0L
            var failureLogged = false
            while (alive()) {
                runCatching {
                    val before = parse(File("/proc/meminfo").readText()) ?: return@runCatching
                    val now = System.currentTimeMillis()
                    if (!shouldTrim(before, baseline) || now - trimmed < MIN_TRIM_MS) return@runCatching
                    if (now - scanned >= RESCAN_MS) {
                        files = roots().asSequence().filter { root ->
                            root.isDirectory && !Files.isSymbolicLink(root.toPath())
                        }.flatMap { root ->
                            root.walkTopDown().onEnter { !Files.isSymbolicLink(it.toPath()) }
                        }.filter { file ->
                            file.isFile && !Files.isSymbolicLink(file.toPath()) && file.length() >= MIN_FILE_BYTES
                        }.toList()
                        if (files.isNotEmpty()) scanned = now
                    }
                    val began = System.nanoTime()
                    var failed = 0
                    files.forEach { if (PageCacheNative.fadviseDontNeed(it.path) != 0) failed++ }
                    val after = parse(File("/proc/meminfo").readText())
                    baseline = after?.fileKb ?: before.fileKb
                    trimmed = now
                    val message = describe(Trim(before, after, files.size, failed, (System.nanoTime() - began) / 1_000_000))
                    Log.i(TAG, message)
                    report(message)
                }.onFailure {
                    if (!failureLogged) Log.w(TAG, "file cache trim failed: $it")
                    failureLogged = true
                }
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
