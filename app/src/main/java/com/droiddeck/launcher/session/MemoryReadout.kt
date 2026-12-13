package com.droiddeck.launcher.session

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.droiddeck.launcher.R
import java.io.File
import java.util.Locale

internal object MemoryReadout {
    data class Device(val totalKb: Long, val availableKb: Long, val swapTotalKb: Long, val swapFreeKb: Long) {
        val usedKb get() = (totalKb - availableKb).coerceAtLeast(0)
        val swapUsedKb get() = (swapTotalKb - swapFreeKb).coerceAtLeast(0)
    }

    data class Split(val gameKb: Long, val droiddeckKb: Long, val gpuKb: Long?, val kgslGpuKb: Long? = null)

    fun parseMeminfo(text: String): Device? {
        fun field(name: String) = Regex("""(?m)^$name:\s+(\d+) kB""").find(text)?.groupValues?.get(1)?.toLongOrNull()
        val total = field("MemTotal") ?: return null
        val available = field("MemAvailable") ?: return null
        return Device(total, available, field("SwapTotal") ?: 0, field("SwapFree") ?: 0)
    }

    private val rssAnon = Regex("""(?m)^RssAnon:\s+(\d+) kB""")
    private val rssShmem = Regex("""(?m)^RssShmem:\s+(\d+) kB""")
    private val winePrefix = "WINEPREFIX=".toByteArray()

    fun residentKb(status: String): Long {
        fun field(pattern: Regex) = pattern.find(status)?.groupValues?.get(1)?.toLongOrNull() ?: 0
        return field(rssAnon) + field(rssShmem)
    }

    fun inWinePrefix(environ: ByteArray): Boolean {
        var start = 0
        val key = winePrefix
        for (i in 0..environ.size) {
            if (i == environ.size || environ[i] == 0.toByte()) {
                if (i - start >= key.size && (key.indices).all { environ[start + it] == key[it] }) return true
                start = i + 1
            }
        }
        return false
    }

    fun androidKb(device: Device, split: Split): Long =
        (device.usedKb - split.gameKb - split.droiddeckKb - (split.kgslGpuKb ?: 0)).coerceAtLeast(0)

    fun gb(kb: Long): String = String.format(Locale.US, "%.1f", kb / (1024.0 * 1024.0))

    fun availableMb(): Long? = runCatching { parseMeminfo(File("/proc/meminfo").readText())?.availableKb?.div(1024) }.getOrNull()

    fun device(): Device? = runCatching { parseMeminfo(File("/proc/meminfo").readText()) }.getOrNull()

    fun split(root: Int = android.os.Process.myPid()): Split {
        val children = HashMap<Int, MutableList<Int>>()
        File("/proc").list()?.forEach { entry ->
            val pid = entry.toIntOrNull() ?: return@forEach
            val parent = parentOf(pid) ?: return@forEach
            children.getOrPut(parent) { ArrayList() }.add(pid)
        }
        var game = 0L
        var droiddeck = 0L
        val queue = ArrayDeque<Int>().apply { add(root) }
        val seen = HashSet<Int>()
        while (queue.isNotEmpty()) {
            val pid = queue.removeFirst()
            if (!seen.add(pid)) continue
            val status = runCatching { File("/proc/$pid/status").readText() }.getOrNull()
            if (status != null) {
                val kb = residentKb(status)
                val windows = pid != root && runCatching { inWinePrefix(File("/proc/$pid/environ").readBytes()) }.getOrDefault(false)
                if (windows) game += kb else droiddeck += kb
            }
            children[pid]?.let(queue::addAll)
        }
        val kgslGpuKb = gpuKb()\n        return Split(game, droiddeck, kgslGpuKb ?: mappedGpuKb(seen), kgslGpuKb)
    }

    fun gpuMappedKb(maps: Sequence<String>): Long {
        var bytes = 0L
        maps.forEach { line ->
            if (line.endsWith("kgsl-3d0") || line.contains("/dev/dri/renderD")) {
                val dash = line.indexOf('-')
                val space = line.indexOf(' ')
                if (dash > 0 && space > dash) {
                    bytes += line.substring(dash + 1, space).toLong(16) - line.substring(0, dash).toLong(16)
                }
            }
        }
        return bytes / 1024
    }

    private fun mappedGpuKb(pids: Collection<Int>): Long? =
        pids.sumOf { pid -> runCatching { File("/proc/$pid/maps").useLines { maps -> gpuMappedKb(maps) } }.getOrDefault(0L) }
            .takeIf { it > 0 }

    private fun parentOf(pid: Int): Int? {
        val stat = runCatching { File("/proc/$pid/stat").readText() }.getOrNull() ?: return null
        return parentPid(stat)
    }

    internal fun parentPid(stat: String): Int? {
        val close = stat.lastIndexOf(')')
        if (close < 0 || close + 4 >= stat.length || stat[close + 1] != ' ' || stat[close + 3] != ' ') return null
        val start = close + 4
        val end = stat.indexOf(' ', start)
        return stat.substring(start, if (end < 0) stat.length else end).toIntOrNull()
    }

    private fun gpuKb(): Long? = runCatching {
        File("/sys/class/kgsl/kgsl/page_alloc").readText().trim().split(Regex("\\s+"))[0].toLong() / 1024
    }.getOrNull()
}

object MemoryLog {
    private const val TAG = "Memory"
    private const val PERIOD_MS = 10_000L
    @Volatile private var thread: Thread? = null

    internal fun line(device: MemoryReadout.Device, split: MemoryReadout.Split): String =
        "used ${device.usedKb / 1024}/${device.totalKb / 1024} MB, available ${device.availableKb / 1024} MB, " +
            "swap ${device.swapUsedKb / 1024}/${device.swapTotalKb / 1024} MB | game ${split.gameKb / 1024}, " +
            "droiddeck ${split.droiddeckKb / 1024}, android ${MemoryReadout.androidKb(device, split) / 1024}, " +
            "gpu ${split.gpuKb?.div(1024) ?: "?"} MB"

    fun start() = start(
        sample = { MemoryReadout.device()?.let { android.util.Log.i(TAG, line(it, MemoryReadout.split())) } },
        awaitNextTick = { Thread.sleep(PERIOD_MS) },
    )

    @Synchronized
    internal fun start(sample: () -> Unit, awaitNextTick: () -> Unit) {
        if (thread != null) return
        thread = Thread({
            while (!Thread.currentThread().isInterrupted) {
                if (!SessionState.suspended) runCatching(sample)
                try { awaitNextTick() } catch (e: InterruptedException) { break }
            }
        }, "memory-log").apply { isDaemon = true; start() }
    }

    @Synchronized
    fun stop() {
        thread?.interrupt()
        thread = null
    }
}

class MemoryHud(context: Context) {
    var text by mutableStateOf("")
        private set

    private val context = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var running = false
    @Volatile private var generation = 0
    private var thread: Thread? = null

    fun refresh() {
        if (SessionPrefs.memoryHud(context) == SessionPrefs.MEMORY_HUD_OFF) stop() else start()
    }

    fun start() {
        if (running || SessionPrefs.memoryHud(context) == SessionPrefs.MEMORY_HUD_OFF) return
        running = true
        val token = ++generation
        thread = Thread({
            while (running && generation == token) {
                val line = runCatching { sample() }.getOrDefault("")
                handler.post { if (running && generation == token) text = line }
                try { Thread.sleep(PERIOD_MS) } catch (e: InterruptedException) { break }
            }
        }, "memory-hud").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        generation++
        thread?.interrupt()
        thread = null
        text = ""
    }

    private fun sample(): String {
        val device = MemoryReadout.device() ?: return ""
        val memory = context.getString(
            R.string.memory_hud_simple,
            MemoryReadout.gb(device.usedKb), MemoryReadout.gb(device.totalKb),
            MemoryReadout.gb(device.swapUsedKb), MemoryReadout.gb(device.swapTotalKb),
        )
        if (SessionPrefs.memoryHud(context) != SessionPrefs.MEMORY_HUD_ADVANCED) return memory
        val split = MemoryReadout.split()
        val parts = context.getString(
            R.string.memory_hud_split,
            MemoryReadout.gb(split.gameKb), MemoryReadout.gb(split.droiddeckKb), MemoryReadout.gb(MemoryReadout.androidKb(device, split)),
        )
        val gpu = split.gpuKb?.let { context.getString(R.string.memory_hud_gpu, MemoryReadout.gb(it)) }
        return listOfNotNull(memory, parts, gpu).joinToString("\n")
    }

    private companion object {
        const val PERIOD_MS = 2000L
    }
}
