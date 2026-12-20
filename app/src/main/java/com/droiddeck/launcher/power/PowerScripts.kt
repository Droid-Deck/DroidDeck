package com.droiddeck.launcher.power

import org.json.JSONObject

/** What the device had before DroidDeck changed anything: values, the file modes that keep them in place, and the fan. */
internal data class Saved(
    val limits: Limits,
    val modes: Map<String, String>,
    val fan: FanSaved?,
    val governors: Map<Int, String> = emptyMap(),
    val performanceMode: Int? = null,
)

internal data class FanSaved(val mode: String, val speed: String?)

/**
 * Shell text that sets limits. The vendor's performance service writes the stock value back within seconds unless the
 * node is locked read-only after the write, so every write is unlock, write, lock, as ClusterTune and PULSE also do. A
 * restore writes the original value and puts the original mode back, which hands the node back to the vendor exactly
 * as it was.
 */
internal object PowerScripts {
    private const val LOCKED = "444"
    private const val WATCH_CHUNK = 150

    private fun write(path: String, value: Any, mode: String) = "chmod 666 $path; echo $value > $path; chmod $mode $path"

    /** Governors are written as they are and given back their original mode afterwards. */
    fun governors(hw: Hardware, governors: Map<Int, String>, modes: Map<String, String>): List<String> =
        hw.clusters.mapNotNull { c ->
            val path = PowerNodes.governor(c.policy)
            governors[c.policy]?.let { write(path, it, modes[path] ?: "644") }
        }

    /** Only the nodes that differ from [baseline] are written; a floor is written only when a lower ceiling needs it. */
    fun limits(hw: Hardware, wanted: Limits, baseline: Limits, modes: Map<String, String>, restoring: Boolean = false): List<String> {
        val lines = ArrayList<String>()
        fun mode(path: String) = if (restoring) modes[path] ?: LOCKED else LOCKED
        for (c in hw.clusters) {
            val w = wanted.cpu[c.policy] ?: continue
            val b = baseline.cpu[c.policy]
            val max = PowerNodes.scalingMax(c.policy)
            val min = PowerNodes.scalingMin(c.policy)
            if (w.minKhz != b?.minKhz) lines += write(min, w.minKhz, mode(min))
            lines += write(max, w.maxKhz, mode(max))
            if (w.minKhz != b?.minKhz) lines += write(min, w.minKhz, mode(min))
        }
        val g = wanted.gpu
        if (hw.gpu != null && g != null) {
            val b = baseline.gpu
            if (g.minLevel != b?.minLevel) lines += write(PowerNodes.GPU_MIN_LEVEL, g.minLevel, mode(PowerNodes.GPU_MIN_LEVEL))
            lines += write(PowerNodes.GPU_MAX_LEVEL, g.maxLevel, mode(PowerNodes.GPU_MAX_LEVEL))
        }
        return lines
    }

    /**
     * What a finished restore leaves behind: each saved ceiling and governor value, and the saved mode of every node the
     * restore writes. Floors are left out of the values because the vendor moves them every second or two. Without
     * [limits], only governors. A snapshot whose limits were given up to another tool has no limits, so their nodes'
     * modes are not checked either: nothing writes them back.
     */
    fun expected(hw: Hardware, saved: Saved, limits: Boolean = true): Pair<Map<String, String>, Map<String, String>> {
        val values = LinkedHashMap<String, String>()
        val written = HashSet<String>()
        if (limits) {
            for (c in hw.clusters) saved.limits.cpu[c.policy]?.let {
                values[PowerNodes.scalingMax(c.policy)] = it.maxKhz.toString()
                written += PowerNodes.scalingMax(c.policy)
                written += PowerNodes.scalingMin(c.policy)
            }
            if (hw.gpu != null) saved.limits.gpu?.let {
                values[PowerNodes.GPU_MAX_LEVEL] = it.maxLevel.toString()
                written += PowerNodes.GPU_MAX_LEVEL
                written += PowerNodes.GPU_MIN_LEVEL
            }
        }
        for (c in hw.clusters) saved.governors[c.policy]?.let {
            values[PowerNodes.governor(c.policy)] = it
            written += PowerNodes.governor(c.policy)
        }
        return values to saved.modes.filterKeys { it in written }
    }

    /** Nodes whose value or mode is not what [expected] wants; reading nothing back counts as a mismatch. */
    fun mismatches(
        expected: Pair<Map<String, String>, Map<String, String>>,
        values: Map<String, String?>,
        modes: Map<String, String?>,
    ): List<String> =
        expected.first.filter { (path, want) -> values[path]?.trim() != want }.keys.toList() +
            expected.second.filter { (path, want) -> modes[path]?.trim() != want }.keys.map { "$it (mode)" }

    /** Every node a session may touch, for reading their modes before the first write. */
    fun nodes(hw: Hardware): List<String> =
        hw.clusters.flatMap { listOf(PowerNodes.scalingMax(it.policy), PowerNodes.scalingMin(it.policy), PowerNodes.governor(it.policy)) } +
            if (hw.gpu != null) listOf(PowerNodes.GPU_MAX_LEVEL, PowerNodes.GPU_MIN_LEVEL) else emptyList()

    /** Writes the whole saved state back, floors included, each with its original mode. */
    fun restore(hw: Hardware, saved: Saved): List<String> =
        limits(hw, saved.limits, Limits(emptyMap(), null), saved.modes, restoring = true) +
            governors(hw, saved.governors, saved.modes)

    /**
     * Restores [lines] if the process [pid] ends without doing it. The device service takes 240 characters at most and
     * waits for whatever its shell starts, so the restore and the waiting loop are written to files a piece at a time,
     * and the loop is started in a session of its own with nothing attached to the service's shell.
     */
    fun watchdog(lines: List<String>, pid: Int, marker: String, file: String, loop: String, launch: Boolean = true): List<String> = buildList {
        // The restore is built beside the live one and moved into place in one step, so a loop that fires mid-rebuild
        // always finds a whole script.
        val next = "$file.new"
        // Truncating (not removing) the new file means an empty restore still replaces the old one.
        add(if (launch) "rm -f $loop; : > $next; echo 1 > $marker" else ": > $next")
        fun append(text: String, target: String) {
            val chunks = text.chunked(WATCH_CHUNK)
            chunks.forEachIndexed { i, chunk ->
                add(if (i < chunks.lastIndex) "printf '%s' '$chunk' >> $target" else "echo '$chunk' >> $target")
            }
        }
        for (line in lines) append(line, next)
        add("mv -f $next $file")
        if (!launch) return@buildList
        // The wait reads a FIFO nothing writes to, so it forks no sleep every two seconds; a read that returns at once
        // (the FIFO could not be made or opened) falls back to sleep rather than spinning.
        val fifo = "$loop.p"
        append(
            "mkfifo $fifo 2>/dev/null; while [ -e /proc/$pid ] && [ -e $marker ]; do s=\$SECONDS; " +
                "read -t 2 x <> $fifo 2>/dev/null; [ \$SECONDS -gt \$s ] || sleep 2; done; " +
                "[ -e $marker ] && sh $file; rm -f $marker $file $loop $fifo",
            loop,
        )
        add("setsid sh $loop </dev/null >/dev/null 2>&1 &")
    }
}

/** A snapshot in a form that survives the app being killed. */
internal object PowerSnapshot {
    fun encode(saved: Saved): String = JSONObject().apply {
        val limits = saved.limits
        put("cpu", JSONObject().also { o -> limits.cpu.forEach { (p, l) -> o.put(p.toString(), "${l.minKhz},${l.maxKhz}") } })
        limits.gpu?.let { put("gpu", "${it.minLevel},${it.maxLevel}") }
        put("modes", JSONObject(saved.modes))
        saved.fan?.let { put("fan", "${it.mode}|${it.speed ?: ""}") }
        if (saved.governors.isNotEmpty()) put("gov", JSONObject(saved.governors.mapKeys { it.key.toString() }))
        saved.performanceMode?.let { put("perf", it) }
    }.toString()

    fun decode(text: String?): Saved? = runCatching {
        val j = JSONObject(text!!)
        val cpu = HashMap<Int, ClusterLimit>()
        j.getJSONObject("cpu").let { o ->
            for (key in o.keys()) {
                val (min, max) = o.getString(key).split(",").map { it.toInt() }
                cpu[key.toInt()] = ClusterLimit(min, max)
            }
        }
        val gpu = if (j.has("gpu")) j.getString("gpu").split(",").map { it.toInt() }.let { GpuLimit(it[0], it[1]) } else null
        val modes = HashMap<String, String>()
        j.optJSONObject("modes")?.let { o -> for (key in o.keys()) modes[key] = o.getString(key) }
        val fan = if (j.has("fan")) j.getString("fan").split("|", limit = 2).let { FanSaved(it[0], it.getOrNull(1)?.takeIf { s -> s.isNotEmpty() }) } else null
        val governors = HashMap<Int, String>()
        j.optJSONObject("gov")?.let { o -> for (key in o.keys()) governors[key.toInt()] = o.getString(key) }
        Saved(Limits(cpu, gpu), modes, fan, governors, if (j.has("perf")) j.getInt("perf") else null)
    }.getOrNull()
}

/** Clamps what a profile asks for into what the device allows, so nothing is ever written outside it. */
internal object PowerClamp {
    fun limits(hw: Hardware, bounds: Limits, wanted: Limits): Limits {
        val cpu = HashMap<Int, ClusterLimit>()
        for (c in hw.clusters) {
            val outer = bounds.cpu[c.policy] ?: ClusterLimit(c.lowest, c.highest)
            val w = wanted.cpu[c.policy] ?: outer
            val max = w.maxKhz.coerceIn(c.lowest, outer.maxKhz)
            val min = w.minKhz.coerceIn(c.lowest, max)
            cpu[c.policy] = ClusterLimit(min, max)
        }
        val gpu = hw.gpu?.let { g ->
            val outer = bounds.gpu ?: GpuLimit(g.top, 0)
            val w = wanted.gpu ?: outer
            val max = w.maxLevel.coerceIn(outer.maxLevel, g.top)
            val min = w.minLevel.coerceIn(max, g.top)
            GpuLimit(min, max)
        }
        return Limits(cpu, gpu)
    }
}
