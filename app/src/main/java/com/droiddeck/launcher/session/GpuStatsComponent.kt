package com.droiddeck.launcher.session

import android.os.SystemClock
import android.util.Log
import com.droiddeck.launcher.core.KernelFiles
import com.droiddeck.launcher.core.SessionPart
import com.droiddeck.launcher.hud.BottomHudPresence
import com.droiddeck.launcher.hud.DroidDeckHudHost
import com.droiddeck.launcher.hud.HudMetrics
import com.droiddeck.launcher.runtime.LinuxRuntime
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale

class GpuStatsComponent(
    val dir: File,
    private val root: File,
    private val metrics: HudMetrics? = null,
    private val kgsl: Boolean = File(KGSL).exists(),
    private val loadNodes: () -> List<String> = HudMetrics::gpuUsagePaths,
) : SessionPart() {
    @Volatile private var running = false
    private var thread: Thread? = null
    private val feeds = ArrayList<Feed>()
    private val refreshValues = HashMap<() -> Long?, Long?>(8)
    private val readBuf = ByteArray(32)
    internal var diskWrites = 0
        private set
    private var layerLoad: LayerLoad? = null
    private var memstore: KgslBusy.Reader? = null
    private var memstoreLoad: MemstoreLoad? = null
    private var memstoreState: String? = null
    private var cycleClock: KgslClock.Sampler? = null
    private var loadWanted = false
    private var clockWanted = false

    private class Feed(
        val file: File,
        val source: String,
        val read: () -> Long?,
        val format: String,
        val percent: Boolean = false,
        val heartbeat: Boolean = false,
    ) {
        var written: Long? = null
        var bytes = ByteArray(0)
    }

    private val nodes = KernelFiles()

    private fun nodeText(path: String): String? {
        val size = nodes.read(path)
        return if (size < 0) null else String(nodes.buffer, 0, size)
    }

    fun binds(): List<String> {
        if (!kgsl) return emptyList()
        val list = mutableListOf(dir.path + ":" + KGSL)
        if (File(dir, "perf_now").exists()) list.add(File(dir, "perf_now").path + ":" + MSM_LOAD)
        if (File(dir, "cur_freq").exists()) list.add(File(dir, "cur_freq").path + ":" + MSM_CLOCK)
        return list
    }

    fun prepare(): Boolean {
        sources = ""
        KgslBusy.status = "not tried"
        KgslClock.status = "not tried"
        val unreadable = MANGOHUD_FILES.any { File(KGSL, it).let { f -> f.exists() && !f.canRead() } }
        // Where SELinux hides the kgsl nodes completely (exists() is false too), the layer and cycle-counter feeds stand in.
        if (kgsl && !unreadable && !File(GPUBUSY).canRead() && !loadBlocked()) return false
        return try {
            dir.mkdirs()
            dir.listFiles()?.forEach { java.nio.file.Files.deleteIfExists(it.toPath()) }
            feeds.clear()
            PASSTHROUGH_FILES.forEach { name ->
                runCatching { File(dir, name).writeText(File(KGSL, name).readText()) }
            }
            ((if (kgsl) loadFeed() else nodeLoadFeed()) ?: blockedLoadFeed())?.let { load ->
                feeds.add(load)
                feeds.add(Feed(File(dir, "perf_now"), load.source, load.read, "%-6s\n", percent = true, heartbeat = true))
            }
            (pick("clock_mhz", clockSources(), "%5d\n") { mhz(it) } ?: (if (kgsl) cycleClockFeed() else null))?.let { clock ->
                feeds.add(clock)
                feeds.add(Feed(File(dir, "cur_freq"), clock.source, { clock.read()?.times(1_000_000) }, "%-10d\n", heartbeat = true))
            }
            if (kgsl) pick("temp", tempSources(), "%6d\n") { milliCelsius(it) }?.let { feeds.add(it) }
            if (!kgsl && feeds.isEmpty()) return false
            refresh()
            createMissing(feeds.map { it.file })
            describeSources()
            Log.i(TAG, "hud: GPU stats from the session's own: $sources")
            true
        } catch (e: Exception) {
            Log.w(TAG, "hud: could not stand in for kgsl stats: $e")
            false
        }
    }

    override fun start() {
        if (feeds.isEmpty()) return
        running = true
        thread = Thread({
            while (running) {
                try { Thread.sleep(PERIOD_MS) } catch (e: InterruptedException) { break }
                if (!running) break
                refresh()
            }
            nodes.close()
        }, "gpu-stats").apply { isDaemon = true; start() }
    }

    internal fun refresh() {
        if (layerLoad != null || cycleClock != null || memstore != null) {
            clockWanted = BottomHudPresence.showing || DroidDeckHudHost.collectingDiagnostics || OverlayShown.check(root)
            loadWanted = clockWanted || "showGPULoad" in DroidDeckHudHost.visibleRows
            memstore?.run(loadWanted)
            if (!loadWanted) memstoreLoad?.pause()
            layerLoad?.wanted(loadWanted && memstoreLoad?.working != true)
        }
        refreshValues.clear()
        for (feed in feeds) {
            if (feed.read !in refreshValues) refreshValues[feed.read] = feed.read()
            refreshValues[feed.read]?.let { write(feed, it) }
        }
        memstoreLoad?.let { load ->
            val state = when {
                load.working -> "working"
                load.failed -> "failed"
                else -> null
            }
            if (state != memstoreState) {
                memstoreState = state
                if (load.failed) {
                    memstore?.close()
                    memstore = null
                    KgslBusy.status += ", but the stamps never moved"
                    Log.i(TAG, "hud: kgsl memstore timestamps never moved; GPU load from Vulkan timing")
                } else if (load.working) {
                    Log.i(TAG, "hud: GPU load from the kgsl memstore (all GPU work)")
                }
                describeSources()
            }
        }
    }

    private fun describeSources() {
        sources = MANGOHUD_FILES.joinToString { name ->
            val source = if (name == "gpu_busy_percentage" && memstoreLoad != null) memstoreSource()
                else feeds.firstOrNull { it.file.name == name }?.source
            "$name " + (source ?: "none")
        }
    }

    private fun memstoreSource(): String = when {
        memstoreLoad?.working == true ->
            if (memstore?.mode == KgslBusy.MODE_CONTEXTS) "kgsl memstore per-context timestamps (all GPU work)"
            else "kgsl memstore ringbuffer timestamps (all GPU work)"
        memstoreLoad?.failed == true -> LAYER_SOURCE
        else -> "kgsl memstore once its timestamps move; until then $LAYER_SOURCE"
    }

    override fun stop() {
        running = false
        thread?.interrupt()
        thread = null
        memstore?.close()
        memstore = null
        memstoreLoad = null
        memstoreState = null
        layerLoad?.clear()
        cycleClock?.close()
        cycleClock = null
        sources = ""
    }

    // Android hides the load (kgsl sysfs blocked): the kgsl memstore gives the whole GPU's busy share. The in-game
    // Vulkan layer and the compositor time their own GPU work until the memstore timestamps are seen moving, and
    // for the whole session where they never move.
    private fun blockedLoadFeed(): Feed? {
        if (!noLoadNode(kgsl, loadNodes)) return null
        val load = LayerLoad(guestLoadDir(root), extra = ::compositorBusyNs, onWanted = ::compositorTiming)
            .also { it.clear(); layerLoad = it }
        val sampled = if (!kgsl) null else KgslBusy.open()?.let { reader ->
            memstore = reader
            MemstoreLoad(reader::counts).also { memstoreLoad = it }
        }
        val read = read@{
            if (!loadWanted) return@read null
            val whole = sampled?.percent()
            if (sampled?.working == true) whole else load.percent()
        }
        return Feed(File(dir, "gpu_busy_percentage"), LAYER_SOURCE, read, "%3d %%\n")
    }

    // The clock nodes are blocked too: read the GPU's cycle counter from a small GPU job of our own.
    private fun cycleClockFeed(): Feed? {
        val sampler = KgslClock.open() ?: return null
        cycleClock = sampler
        // clock_mhz and cur_freq both read this; one GPU job per refresh serves both.
        var at = 0L
        var last: Long? = null
        val read = {
            val now = SystemClock.elapsedRealtime()
            if (now - at > PERIOD_MS / 2) { at = now; last = if (clockWanted) sampler.mhz()?.toLong() else null }
            last
        }
        return Feed(File(dir, "clock_mhz"), "GPU cycle counter (own GPU job)", read, "%5d\n")
    }

    private fun compositorBusyNs(): Long? =
        runCatching { com.droiddeck.launcher.wayland.WaylandCompositor.nativeGpuBusyNs() }.getOrNull()?.takeIf { it >= 0 }

    private fun compositorTiming(on: Boolean) {
        runCatching { com.droiddeck.launcher.wayland.WaylandCompositor.nativeSetGpuTiming(on) }
    }

    /**
     * Busy time the layer (tools/gpuload) writes per process, plus [extra] (the compositor's own GPU time), as a share
     * of wall time between two reads.
     */
    internal class LayerLoad(
        private val dir: File,
        private val clock: () -> Long = System::nanoTime,
        private val extra: () -> Long? = { null },
        private val onWanted: (Boolean) -> Unit = {},
    ) {
        private val last = HashMap<String, Long>()
        private var lastAt = 0L
        private var on = false

        fun wanted(on: Boolean) {
            val flag = File(dir, "on")
            if (on && !flag.exists()) runCatching { dir.mkdirs(); flag.createNewFile() }
            if (!on && flag.exists()) { flag.delete(); last.clear(); lastAt = 0L }
            if (on != this.on) onWanted(on)
            this.on = on
        }

        fun percent(): Long? {
            val now = clock()
            val files = dir.listFiles { f -> f.name.isNotEmpty() && f.name.all(Char::isDigit) }.orEmpty()
            var busy = 0L
            val seen = HashSet<String>()
            for (file in files) {
                val total = runCatching { file.readText().trim().substringBefore(' ').toLong() }.getOrNull() ?: continue
                seen += file.name
                last[file.name]?.let { if (total >= it) busy += total - it }
                last[file.name] = total
                if (System.currentTimeMillis() - file.lastModified() > STALE_MS) file.delete()
            }
            extra()?.let { total ->
                seen += EXTRA
                last[EXTRA]?.let { if (total >= it) busy += total - it }
                last[EXTRA] = total
            }
            last.keys.retainAll(seen)
            val wall = now - lastAt
            val first = lastAt == 0L
            lastAt = now
            if (first || wall <= 0) return null
            return (busy * 100 / wall).coerceIn(0, 100)
        }

        fun clear() {
            dir.listFiles()?.forEach { it.delete() }
            last.clear()
            lastAt = 0L
            if (on) onWanted(false)
            on = false
        }

        private companion object {
            const val EXTRA = "compositor"
        }
    }

    /**
     * Busy share over the last [WINDOW] reads from [KgslBusy] running totals (busy samples, samples, samples with
     * new ringbuffer work). Not [working] until new work has been seen; [failed] once [GIVE_UP_SAMPLES] samples
     * passed without any.
     */
    internal class MemstoreLoad(private val counts: () -> LongArray?) {
        var working = false
            private set
        var failed = false
            private set
        private val window = ArrayDeque<LongArray>()
        private var waited = 0L

        fun percent(): Long? {
            if (failed) return null
            val now = counts() ?: return null
            val previous = window.lastOrNull()
            window.addLast(now)
            while (window.size > WINDOW + 1) window.removeFirst()
            if (previous == null) return null
            val fresh = now[1] - previous[1]
            if (fresh <= 0) return null
            if (!working) {
                if (now[2] > previous[2]) {
                    working = true
                } else {
                    waited += fresh
                    if (waited >= GIVE_UP_SAMPLES) failed = true
                    return null
                }
            }
            val base = window.first()
            return ((now[0] - base[0]) * 100 / (now[1] - base[1])).coerceIn(0, 100)
        }

        /** The totals stop while sampling is off; the next reading starts a new window. */
        fun pause() {
            window.clear()
        }

        companion object {
            const val GIVE_UP_SAMPLES = 5_000L
            const val WINDOW = 2
        }
    }

    private fun nodeLoadFeed(): Feed? {
        val metrics = metrics ?: return null
        val node = loadNodes().firstOrNull { HudMetrics.isGpuUsagePathSupported(it) } ?: return null
        return Feed(File(dir, "gpu_busy_percentage"), node, { metrics.gpuUsagePercent?.toLong() }, "%3d %%\n")
    }

    private fun loadFeed(): Feed? {
        latchedBusyFeed()?.let { return it }
        return pick("gpu_busy_percentage", LOAD_SOURCES, "%3d %%\n") { it.coerceIn(0, 100) }
    }

    private fun latchedBusyFeed(): Feed? {
        var load = 0L
        var windowAt = 0L
        val read = read@{
            val pair = nodeText(GPUBUSY)?.let(::parseBusyPair)
                ?: return@read null
            val busy = pair[0]
            val total = pair[1]
            val now = SystemClock.elapsedRealtime()
            if (total > 0) {
                load = (busy * 100 / total).coerceIn(0, 100)
                windowAt = now
            } else if (now - windowAt > LOAD_HOLD_MS) {
                load = 0
            }
            load
        }
        return if (read() != null) Feed(File(dir, "gpu_busy_percentage"), GPUBUSY, read, "%3d %%\n") else null
    }

    private fun pick(name: String, sources: List<String>, format: String, unit: (Long) -> Long?): Feed? {
        for (source in sources) {
            val read = { nodeText(source)?.let(::parseFirstSignedLong)?.let(unit) }
            if (read() != null) return Feed(File(dir, name), source, read, format)
        }
        return null
    }

    private fun write(feed: Feed, value: Long) {
        try {
            if (value != feed.written) {
                val text = if (feed.percent) {
                    String.format(Locale.ROOT, feed.format, "$value %")
                } else {
                    String.format(Locale.ROOT, feed.format, value)
                }
                feed.bytes = text.toByteArray(Charsets.UTF_8)
                feed.written = value
            }
            val bytes = feed.bytes
            if (fileMatches(feed.file, bytes, readBuf)) {
                if (!feed.heartbeat || refreshFreshness(feed.file, HEARTBEAT_MS, force = DroidDeckHudHost.collectingDiagnostics)) {
                    return
                }
            }
            RandomAccessFile(feed.file, "rw").use { raf ->
                raf.seek(0)
                raf.write(bytes)
                if (raf.length() != bytes.size.toLong()) raf.setLength(bytes.size.toLong())
            }
            diskWrites++
        } catch (e: Exception) {
        }
    }

    companion object {
        private const val TAG = "SessionService"
        const val KGSL = "/sys/class/kgsl/kgsl-3d0"
        const val MSM_LOAD = "/sys/kernel/debug/dri/0/perf_now"
        const val MSM_CLOCK = "/sys/devices/platform/soc@0/3d00000.gpu/devfreq/3d00000.gpu/cur_freq"
        private const val GPUBUSY = "$KGSL/gpubusy"
        private const val PERIOD_MS = 500L
        private const val HEARTBEAT_MS = 4_000L
        private const val LOAD_HOLD_MS = 5_000L
        private val MANGOHUD_FILES = listOf("gpu_busy_percentage", "clock_mhz", "temp")
        private val PASSTHROUGH_FILES = listOf("gpu_model", "gpu_chipid")
        const val GUEST_LOAD_DIR = "/run/droiddeck-hud/gpu-load"
        private const val LAYER_SOURCE = "Vulkan timing: games ($GUEST_LOAD_DIR) + DroidDeck compositor"

        /** Where the running session's GPU feeds come from, for the HUD diagnostics export. */
        @Volatile var sources = ""

        /** Why the no-root GPU readers work or not, for the HUD diagnostics export; empty where they were not needed. */
        fun readerStatus(): String =
            if (KgslBusy.status == "not tried" && KgslClock.status == "not tried") ""
            else "kgsl memstore ${KgslBusy.status}; GPU cycle counter ${KgslClock.status}"

        private const val STALE_MS = 30_000L

        fun guestLoadDir(root: File) = File(root, GUEST_LOAD_DIR.removePrefix("/"))

        // A feed with no value yet (the HUD hidden at start) still needs its file, or binds() leaves its node out for
        // the whole session.
        internal fun createMissing(files: List<File>) = files.forEach { runCatching { it.createNewFile() } }

        /** True when this app can see kgsl but none of its GPU load nodes (SELinux-blocked, e.g. the Retroid Pocket Duo). */
        fun loadBlocked(): Boolean = File(KGSL).exists() && !File(GPUBUSY).canRead() && LOAD_SOURCES.none { File(it).canRead() }

        /** Turns on the in-game layer (tools/gpuload) where the load is blocked; empty elsewhere. */
        private fun noLoadNode(): Boolean = noLoadNode(File(KGSL).exists(), HudMetrics::gpuUsagePaths)

        internal fun noLoadNode(kgsl: Boolean, loadNodes: () -> List<String>): Boolean =
            if (kgsl) loadBlocked() else loadNodes().none(HudMetrics::isGpuUsagePathSupported)

        fun guestEnv(root: File): List<String> {
            if (!noLoadNode()) return emptyList()
            guestLoadDir(root).mkdirs()
            return listOf("DROIDDECK_GPU_LOAD=1", "DROIDDECK_GPU_LOAD_DIR=$GUEST_LOAD_DIR")
        }
        private const val QCOM_GPU = "/sys/kernel/gpu"
        // kHz; some Mali devices expose only the GPU clock to the app.
        private const val MALI_CLOCK = "/sys/class/misc/mali0/device/cur_freq"
        private val LOAD_SOURCES = listOf(
            "$KGSL/gpu_busy_percentage", "$KGSL/devfreq/gpu_load", "$KGSL/gpuload", "$QCOM_GPU/gpu_busy",
        )
        private val DEVFREQ_NODES = listOf(
            "kgsl-3d0", "3d00000.qcom,kgsl-3d0", "2c00000.qcom,kgsl-3d0", "5000000.qcom,kgsl-3d0", "5900000.qcom,kgsl-3d0",
        )

        private fun clockSources(): List<String> {
            val sources = mutableListOf(
                "$KGSL/clock_mhz", "$KGSL/gpu_clock", "$KGSL/gpuclk", "$KGSL/devfreq/cur_freq", "$QCOM_GPU/gpu_clock",
                MALI_CLOCK,
            )
            DEVFREQ_NODES.forEach { sources.add("/sys/class/devfreq/$it/cur_freq") }
            File("/sys/class/devfreq").list()?.sorted()?.forEach { node ->
                if (node.contains("kgsl") || node.contains("gpu")) sources.add("/sys/class/devfreq/$node/cur_freq")
            }
            return sources.distinct()
        }

        private fun tempSources(): List<String> =
            listOfNotNull("$KGSL/temp", "$KGSL/devfreq/temp", "$QCOM_GPU/temp", LinuxRuntime.gpuTempSource()).distinct()

        internal fun parseFirstSignedLong(text: String): Long? {
            val len = text.length
            var i = 0
            while (i < len) {
                val c = text[i]
                val negative: Boolean
                if (c == '-' && i + 1 < len && text[i + 1] in '0'..'9') {
                    negative = true
                    i++
                } else if (c in '0'..'9') {
                    negative = false
                } else {
                    i++
                    continue
                }
                val limit = if (negative) Long.MIN_VALUE else -Long.MAX_VALUE
                val multMin = limit / 10L
                var acc = 0L
                while (i < len && text[i] in '0'..'9') {
                    val digit = (text[i] - '0').toLong()
                    if (acc < multMin) return null
                    acc *= 10L
                    if (acc < limit + digit) return null
                    acc -= digit
                    i++
                }
                return if (negative) acc else -acc
            }
            return null
        }

        internal fun parseBusyPair(text: String): LongArray? {
            val len = text.length
            var i = 0
            var count = 0
            var first = 0L
            var second = 0L
            while (i < len) {
                while (i < len && text[i].isWhitespace()) i++
                if (i >= len) break
                val tokenStart = i
                while (i < len && !text[i].isWhitespace()) i++
                val value = parseLongToken(text, tokenStart, i) ?: return null
                if (count == 0) first = value else if (count == 1) second = value
                count++
            }
            return if (count >= 2) longArrayOf(first, second) else null
        }

        private fun parseLongToken(text: String, start: Int, end: Int): Long? {
            if (start >= end) return null
            var i = start
            var negative = false
            when (text[i]) {
                '-' -> {
                    negative = true
                    i++
                }
                '+' -> i++
            }
            if (i >= end) return null
            val limit = if (negative) Long.MIN_VALUE else -Long.MAX_VALUE
            val multMin = limit / 10L
            var acc = 0L
            while (i < end) {
                val c = text[i++]
                if (c !in '0'..'9') return null
                val digit = (c - '0').toLong()
                if (acc < multMin) return null
                acc *= 10L
                if (acc < limit + digit) return null
                acc -= digit
            }
            return if (negative) acc else -acc
        }

        internal fun fileMatches(target: File, expected: ByteArray, readBuf: ByteArray): Boolean {
            val attrs = try {
                Files.readAttributes(target.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (_: Throwable) {
                return false
            }
            if (!attrs.isRegularFile || attrs.size() != expected.size.toLong()) return false
            val buf = if (expected.size <= readBuf.size) readBuf else ByteArray(expected.size)
            return try {
                FileInputStream(target).use { input ->
                    var offset = 0
                    while (offset < expected.size) {
                        val got = input.read(buf, offset, expected.size - offset)
                        if (got <= 0) return false
                        offset += got
                    }
                    if (input.read() != -1) return false
                }
                for (idx in expected.indices) {
                    if (buf[idx] != expected[idx]) return false
                }
                true
            } catch (_: Throwable) {
                false
            }
        }

        internal fun refreshFreshness(target: File, intervalMs: Long, force: Boolean = false): Boolean {
            val now = System.currentTimeMillis()
            val lastMod = target.lastModified()
            if (!force && lastMod in 1L..now && now - lastMod < intervalMs) return true
            val updated = if (force && lastMod == now) now + 1L else now
            return target.setLastModified(updated)
        }

        private fun mhz(raw: Long): Long? = when {
            raw < 0 -> null
            raw > 10_000_000 -> raw / 1_000_000
            raw > 10_000 -> raw / 1_000
            else -> raw
        }

        private fun milliCelsius(raw: Long): Long? = when {
            raw <= 0 -> null
            raw < 1000 -> raw * 1000
            else -> raw
        }
    }
}
