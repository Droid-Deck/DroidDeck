package com.droiddeck.launcher.session

import android.util.Log
import com.droiddeck.launcher.core.SessionPart
import com.droiddeck.launcher.hud.BottomHudPresence
import com.droiddeck.launcher.hud.DroidDeckHudHost
import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes

class GpuMemComponent(
    private val file: File,
    private val root: File,
    private val kgslRoot: File = File(KGSL_ROOT),
    private val procRoot: File = File("/proc"),
) : SessionPart() {
    @Volatile private var running = false
    private var thread: Thread? = null
    private var source = ""
    private val readBuf = ByteArray(32)
    internal var diskWrites = 0
        private set

    fun prepare(): Boolean {
        val bytes = sample() ?: return false
        write(bytes)
        Log.i(TAG, "hud: gpu memory from $source (${bytes / (1024 * 1024)} MiB now)")
        return true
    }

    override fun start() {
        running = true
        thread = Thread({
            while (running) {
                try { Thread.sleep(PERIOD_MS) } catch (e: InterruptedException) { break }
                if (running && ("showVram" in DroidDeckHudHost.visibleRows || BottomHudPresence.showing ||
                        OverlayShown.check(root))) sample()?.let { write(it) }
            }
        }, "gpu-mem").apply { isDaemon = true; start() }
    }

    override fun stop() {
        running = false
        thread?.interrupt()
        thread = null
        file.delete()
    }

    internal fun sample(): Long? {
        readLong(File(kgslRoot, "page_alloc"))?.let { source = "${kgslRoot.path}/page_alloc"; return it }
        var cachedPids: List<String>? = null
        val kgslProc = File(kgslRoot, "proc")
        val kgslProcMissing = try {
            !Files.readAttributes(kgslProc.toPath(), BasicFileAttributes::class.java).isDirectory
        } catch (_: NoSuchFileException) {
            true
        } catch (_: Throwable) {
            // Preserve fallback on SELinux-restricted execute-only directories where stat is denied.
            false
        }
        if (!kgslProcMissing) {
            val own = sessionPids().also { cachedPids = it }
            val listed = kgslProc.list()?.toHashSet()
            val kgslPids = if (listed == null) own else own.filter { it in listed }
            var perProcess = 0L
            var anyProcess = false
            for (pid in kgslPids) {
                val pidDir = File(kgslProc, pid)
                val mapped = readLong(File(pidDir, "gpumem_mapped")) ?: continue
                perProcess += mapped + (readLong(File(pidDir, "gpumem_unmapped")) ?: 0L)
                anyProcess = true
            }
            if (anyProcess) { source = "${kgslRoot.path}/proc/<pid>/gpumem_*"; return perProcess }
        }
        val pids = cachedPids ?: sessionPids()
        var mappedKb = 0L
        var anyMap = false
        for (pid in pids) {
            val kb = kgslMappedKb(pid) ?: continue
            mappedKb += kb
            anyMap = true
        }
        if (anyMap) { source = "${procRoot.path}/<pid>/maps (KGSL mappings)"; return mappedKb * 1024 }
        return null
    }

    private fun sessionPids(): List<String> =
        procRoot.list()?.filter { it.isNotEmpty() && it.all(Char::isDigit) }.orEmpty()

    private fun kgslMappedKb(pid: String): Long? =
        runCatching { File(procRoot, "$pid/maps").useLines { maps -> MemoryReadout.gpuMappedKb(maps) } }.getOrNull()

    internal fun write(bytes: Long) {
        try {
            val payload = "$bytes\n".toByteArray(Charsets.UTF_8)
            if (GpuStatsComponent.fileMatches(file, payload, readBuf) &&
                GpuStatsComponent.refreshFreshness(file, HEARTBEAT_MS)) {
                return
            }
            file.parentFile?.let { if (!it.isDirectory) it.mkdirs() }
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeBytes(payload)
            if (!tmp.renameTo(file)) tmp.delete() else diskWrites++
        } catch (e: Exception) {
        }
    }

    companion object {
        private const val TAG = "SessionService"
        private const val KGSL_ROOT = "/sys/class/kgsl/kgsl"
        private const val PERIOD_MS = 5_000L
        private const val HEARTBEAT_MS = 5_000L

        private fun readLong(file: File): Long? =
            runCatching { file.readText().trim().toLong() }.getOrNull()
    }
}
