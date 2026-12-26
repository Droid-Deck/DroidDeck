package com.droiddeck.launcher.session

import com.droiddeck.launcher.core.ProcBytes
import com.droiddeck.launcher.core.ReadBuffer
import java.io.File

internal object MemoryReadout {
    data class Device(val totalKb: Long, val availableKb: Long, val swapTotalKb: Long, val swapFreeKb: Long) {
        val usedKb get() = (totalKb - availableKb).coerceAtLeast(0)
        val swapUsedKb get() = (swapTotalKb - swapFreeKb).coerceAtLeast(0)
    }

    data class Split(val gameKb: Long, val droiddeckKb: Long, val gpuKb: Long?, val kgslGpuKb: Long? = null)

    fun parseMeminfo(text: String): Device? {
        var total = -1L
        var available = -1L
        var swapTotal = -1L
        var swapFree = -1L
        var pos = 0
        val len = text.length
        while (pos < len) {
            val nl = text.indexOf('\n', pos).let { if (it < 0) len else it }
            when {
                total < 0 && text.regionMatches(pos, "MemTotal:", 0, 9) ->
                    total = parseKbField(text, pos + 9, nl) ?: -1L
                available < 0 && text.regionMatches(pos, "MemAvailable:", 0, 13) ->
                    available = parseKbField(text, pos + 13, nl) ?: -1L
                swapTotal < 0 && text.regionMatches(pos, "SwapTotal:", 0, 10) ->
                    swapTotal = parseKbField(text, pos + 10, nl) ?: -1L
                swapFree < 0 && text.regionMatches(pos, "SwapFree:", 0, 9) ->
                    swapFree = parseKbField(text, pos + 9, nl) ?: -1L
            }
            if (total >= 0 && available >= 0 && swapTotal >= 0 && swapFree >= 0) break
            pos = nl + 1
        }
        if (total < 0 || available < 0) return null
        return Device(total, available, swapTotal.coerceAtLeast(0), swapFree.coerceAtLeast(0))
    }

    private val winePrefix = "WINEPREFIX=".toByteArray()

    fun residentKb(status: String): Long {
        var anon = -1L
        var shmem = -1L
        var pos = 0
        val len = status.length
        while (pos < len) {
            val nl = status.indexOf('\n', pos).let { if (it < 0) len else it }
            when {
                anon < 0 && status.regionMatches(pos, "RssAnon:", 0, 8) ->
                    anon = parseKbField(status, pos + 8, nl) ?: -1L
                shmem < 0 && status.regionMatches(pos, "RssShmem:", 0, 9) ->
                    shmem = parseKbField(status, pos + 9, nl) ?: -1L
            }
            if (anon >= 0 && shmem >= 0) break
            pos = nl + 1
        }
        return anon.coerceAtLeast(0) + shmem.coerceAtLeast(0)
    }

    fun inWinePrefix(environ: ByteArray, size: Int = environ.size): Boolean {
        var start = 0
        for (i in 0..size) {
            if (i == size || environ[i] == 0.toByte()) {
                if (ProcBytes.startsWith(environ, start, i, winePrefix)) return true
                start = i + 1
            }
        }
        return false
    }

    fun androidKb(device: Device, split: Split): Long =
        (device.usedKb - split.gameKb - split.droiddeckKb - (split.kgslGpuKb ?: 0)).coerceAtLeast(0)

    fun availableMb(): Long? = runCatching { parseMeminfo(File("/proc/meminfo").readText())?.availableKb?.div(1024) }.getOrNull()

    fun device(): Device? = runCatching { parseMeminfo(File("/proc/meminfo").readText()) }.getOrNull()

    private val uidKey = "Uid:".toByteArray()
    private val anonKey = "RssAnon:".toByteArray()
    private val shmemKey = "RssShmem:".toByteArray()

    private fun readOwnedResidentKb(status: ByteArray, size: Int, uid: Int): Long? {
        var matchedUid = false
        var anon = -1L
        var shmem = -1L
        var line = 0
        while (line < size) {
            val end = ProcBytes.lineEnd(status, line, size)
            if (!matchedUid && ProcBytes.startsWith(status, line, end, uidKey)) {
                if (ProcBytes.firstNumber(status, line + uidKey.size, end) != uid.toLong()) return null
                matchedUid = true
            } else if (anon < 0 && ProcBytes.startsWith(status, line, end, anonKey)) {
                anon = ProcBytes.kbValue(status, line + anonKey.size, end)
            } else if (shmem < 0 && ProcBytes.startsWith(status, line, end, shmemKey)) {
                shmem = ProcBytes.kbValue(status, line + shmemKey.size, end)
            }
            if (matchedUid && anon >= 0 && shmem >= 0) break
            line = end + 1
        }
        return if (matchedUid) anon.coerceAtLeast(0) + shmem.coerceAtLeast(0) else null
    }

    internal fun split(mapped: MappedGpu = MappedGpu()): Split =
        split(File("/proc"), android.os.Process.myPid(), android.os.Process.myUid(), gpuKb(), mapped)

    internal fun split(proc: File, self: Int, uid: Int, kgslGpuKb: Long?, mapped: MappedGpu = MappedGpu()): Split {
        var game = 0L
        var droiddeck = 0L
        val owned = ArrayList<File>()
        val buffer = ReadBuffer()
        proc.list()?.forEach { name ->
            val pid = name.toIntOrNull() ?: return@forEach
            val dir = File(proc, name)
            val statusSize = buffer.read(File(dir, "status"))
            val kb = (if (statusSize < 0) null else readOwnedResidentKb(buffer.bytes, statusSize, uid)) ?: return@forEach
            owned.add(dir)
            val environSize = if (pid == self) -1 else buffer.read(File(dir, "environ"))
            if (environSize >= 0 && inWinePrefix(buffer.bytes, environSize)) game += kb else droiddeck += kb
        }
        return Split(game, droiddeck, kgslGpuKb ?: mapped.kb { mappedGpuKb(owned) }, kgslGpuKb)
    }

    /** Listing a game's memory map takes its map lock and prints every mapping, so the sum is kept for [keepMs]. */
    internal class MappedGpu(private val keepMs: Long = 0, private val nowMs: () -> Long = android.os.SystemClock::elapsedRealtime) {
        private var last: Long? = null
        private var readAt: Long? = null

        fun kb(read: () -> Long?): Long? {
            val now = nowMs()
            if (readAt.let { it == null || now - it >= keepMs }) {
                last = read()
                readAt = now
            }
            return last
        }
    }

    fun gpuMappedKb(maps: Sequence<String>): Long {
        var bytes = 0L
        maps.forEach { line ->
            if (line.endsWith("kgsl-3d0") || line.contains("/dev/dri/renderD")) {
                val dash = line.indexOf('-')
                val space = line.indexOf(' ')
                if (dash > 0 && space > dash) {
                    val start = parseHexLong(line, 0, dash)
                    val end = parseHexLong(line, dash + 1, space)
                    if (start >= 0 && end >= start) bytes += end - start
                }
            }
        }
        return bytes / 1024
    }

    private fun mappedGpuKb(processes: Collection<File>): Long? =
        processes.sumOf { dir -> runCatching { File(dir, "maps").useLines { maps -> gpuMappedKb(maps) } }.getOrDefault(0L) }
            .takeIf { it > 0 }

    private fun gpuKb(): Long? = runCatching {
        val text = File("/sys/class/kgsl/kgsl/page_alloc").readText()
        parseFirstLong(text, 0, text.length)?.div(1024)
    }.getOrNull()

    private fun parseKbField(text: String, start: Int, end: Int): Long? {
        var i = start
        while (i < end && (text[i] == ' ' || text[i] == '\t')) i++
        if (i == start || i >= end) return null
        var value = 0L
        var digits = 0
        while (i < end && text[i] in '0'..'9') {
            val d = (text[i] - '0').toLong()
            if (value > (Long.MAX_VALUE - d) / 10L) return null
            value = value * 10L + d
            digits++
            i++
        }
        if (digits == 0) return null
        return if (i + 3 <= end && text[i] == ' ' && text[i + 1] == 'k' && text[i + 2] == 'B') value else null
    }

    private fun parseFirstLong(text: String, start: Int, end: Int): Long? {
        var i = start
        while (i < end && text[i] <= ' ') i++
        var value = 0L
        var digits = 0
        while (i < end && text[i] in '0'..'9') {
            val d = (text[i] - '0').toLong()
            if (value > (Long.MAX_VALUE - d) / 10L) return null
            value = value * 10L + d
            digits++
            i++
        }
        return if (digits > 0) value else null
    }

    private fun parseHexLong(text: String, start: Int, end: Int): Long {
        if (start >= end) return -1L
        var value = 0L
        for (i in start until end) {
            val c = text[i]
            val d = when (c) {
                in '0'..'9' -> c - '0'
                in 'a'..'f' -> c - 'a' + 10
                in 'A'..'F' -> c - 'A' + 10
                else -> return -1L
            }
            value = (value shl 4) or d.toLong()
        }
        return value
    }
}

object MemoryLog {
    private const val TAG = "Memory"
    private const val PERIOD_MS = 10_000L
    private const val MAPPED_GPU_KEEP_MS = 55_000L
    @Volatile private var thread: Thread? = null

    internal fun line(device: MemoryReadout.Device, split: MemoryReadout.Split): String =
        "used ${device.usedKb / 1024}/${device.totalKb / 1024} MB, available ${device.availableKb / 1024} MB, " +
            "swap ${device.swapUsedKb / 1024}/${device.swapTotalKb / 1024} MB | game ${split.gameKb / 1024}, " +
            "droiddeck ${split.droiddeckKb / 1024}, android ${MemoryReadout.androidKb(device, split) / 1024}, " +
            "gpu ${split.gpuKb?.div(1024) ?: "?"} MB"

    private val STATE = Regex("""used \d+/(\d+) MB, available (\d+) MB, swap (\d+)/(\d+) MB \| game """)

    /** Whether the last [line] in a log shows under a sixteenth of memory and a twentieth of swap left. */
    internal fun endsExhausted(log: Sequence<String>): Boolean {
        val (total, available, swapUsed, swapTotal) =
            log.mapNotNull { STATE.find(it) }.lastOrNull()?.groupValues?.drop(1)?.map { it.toLong() } ?: return false
        return available * 16 <= total && (swapTotal - swapUsed) * 20 <= swapTotal
    }

    fun start() {
        val mapped = MemoryReadout.MappedGpu(MAPPED_GPU_KEEP_MS)
        start(
            sample = { MemoryReadout.device()?.let { android.util.Log.i(TAG, line(it, MemoryReadout.split(mapped))) } },
            awaitNextTick = { Thread.sleep(PERIOD_MS) },
        )
    }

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
