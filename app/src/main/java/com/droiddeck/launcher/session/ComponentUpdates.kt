package com.droiddeck.launcher.session

import java.io.DataInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Locale

object ComponentUpdates {
    const val AUTO = "auto"
    const val MANUAL = "manual"
    const val ORIGINAL = ""
    const val BOOT_SECONDS = 30L
    const val BOOTED_SECONDS = 60L
    const val FAILED_BOOTS_BEFORE_ROLLBACK = 2

    data class Line(val key: String, val comp: String, val prefix: String, val release: String = ComponentsManager.DD_NIGHTLY)

    val LINES = listOf(
        Line("dxvk", "dxvk", "DD-dxvk-"),
        Line("dxvk-arm64ec", "dxvk", "DD-dxvk-arm64ec-"),
        Line("vkd3d", "vkd3d", "DD-vkd3d-proton-"),
        Line("vkd3d-arm64ec", "vkd3d", "DD-vkd3d-proton-arm64ec-"),
        Line("fex", "fex", "DD-FEXCore-"),
        Line("fex-bionic", "fex", "FEXCore-", ComponentsManager.DD_BIONIC),
    )

    private val OWN_PREFIX = ProtonExtras.tools.first { it.id == ProtonExtras.OWN }.prefix

    fun follows(p: ComponentsManager.Proton): Boolean = !p.valve && p.dir.name.startsWith(OWN_PREFIX)

    fun autoFollows(p: ComponentsManager.Proton, comp: String): Boolean =
        follows(p) || (comp == "fex" && !p.valve && ComponentsManager.bionicTool(p.dir.name))

    fun fexLine(p: ComponentsManager.Proton): Line =
        if (ComponentsManager.bionicTool(p.dir.name)) LINES.first { it.release == ComponentsManager.DD_BIONIC } else line("fex", false)

    fun ownId(protonId: String): Boolean = protonId.startsWith(ComponentsManager.safeName(OWN_PREFIX))

    fun strays(
        protons: List<ComponentsManager.Proton>,
        choices: Map<String, Map<String, ComponentsManager.Choice>>,
        placed: Set<String>,
    ): List<Pair<ComponentsManager.Proton, String>> =
        protons.flatMap { p ->
            choices[p.id].orEmpty().filter { (comp, c) -> !autoFollows(p, comp) && !c.auto && c.protonVersion == p.version && c.file in placed }.keys.map { p to it }
        }

    fun unseen(
        protons: List<ComponentsManager.Proton>,
        choices: Map<String, Map<String, ComponentsManager.Choice>>,
        placed: Set<String>,
    ): Boolean {
        val found = protons.mapTo(HashSet()) { it.id }
        return choices.any { (id, comps) -> id !in found && comps.values.any { !it.auto && it.file in placed } }
    }

    fun line(comp: String, arm64ec: Boolean): Line = LINES.first {
        it.comp == comp && (comp == "fex" || it.key.endsWith("-arm64ec") == arm64ec)
    }

    fun pick(
        items: List<ComponentsManager.CatalogItem>, line: Line, bad: Set<String>, rejectedThrough: Map<String, String> = emptyMap(),
    ): ComponentsManager.CatalogItem? {
        val legacyCutoff = bad.filter { belongs(it, line) }.maxWithOrNull(ProtonExtras::compareVersions)
        val official = ComponentsManager.catalogRepository(line.release)
        return items.asSequence().filter { it.release == line.release && it.comp == line.comp && belongs(it.file, line) }
            .filter { it.localFile !in bad }
            .filter { item ->
                val scopedCutoff = rejectedThrough[item.repository]
                val oldCutoff = legacyCutoff.takeIf { item.repository == official }
                (scopedCutoff == null || ProtonExtras.compareVersions(item.file, scopedCutoff) > 0) &&
                    (oldCutoff == null || ProtonExtras.compareVersions(item.file, oldCutoff) > 0)
            }.maxWithOrNull { a, b -> ProtonExtras.compareVersions(a.file, b.file) }
    }

    internal fun relist(items: List<ComponentsManager.CatalogItem>, line: Line, storage: String): ComponentsManager.CatalogItem? {
        val local = items.filter { it.comp == line.comp && it.localFile == storage }
        if (local.isNotEmpty()) {
            if (local.map { Triple(it.repository, it.sourceId, it.digest) }.distinct().size != 1) return null
            return local.firstOrNull { it.release == line.release } ?: local.first()
        }
        if (!belongs(storage, line)) return null
        val legacy = items.filter { it.comp == line.comp && it.release == line.release && it.file == storage }
        return ComponentsManager.catalogMatch(legacy, storage, line.release)
    }

    fun belongs(file: String, line: Line): Boolean =
        file.startsWith(line.prefix) && file.removePrefix(line.prefix).firstOrNull()?.isDigit() == true &&
            (line.comp != "fex" || ComponentsManager.bionicFex(file) == (line.release == ComponentsManager.DD_BIONIC))

    fun arm64ec(pe: ByteArray): Boolean? = hybridImage(pe.inputStream(), arm64Only = false)

    fun arm64x(pe: ByteArray): Boolean = hybridImage(pe.inputStream(), arm64Only = true) == true

    // Read forward through a single DLL. Never buffer a whole archive member or size a
    // buffer from an offset supplied by the image.
    internal fun hybridImage(input: InputStream, arm64Only: Boolean): Boolean? = runCatching {
        val stream = DataInputStream(input)
        val fields = ByteBuffer.allocate(208).order(ByteOrder.LITTLE_ENDIAN)
        var position = 0
        fun readAt(offset: Long, count: Int) {
            require(offset in position.toLong()..(Int.MAX_VALUE - count).toLong())
            val distance = offset.toInt() - position
            require(stream.skipBytes(distance) == distance)
            stream.readFully(fields.array(), 0, count)
            position = offset.toInt() + count
        }
        readAt(0x3c, 4)
        val header = fields.getInt(0).toLong()
        readAt(header, 24)
        if (fields.getInt(0) != 0x4550) return null
        if (arm64Only && (fields.getShort(4).toInt() and 0xffff) != 0xaa64) return false
        val sections = fields.getShort(6).toInt() and 0xffff
        val optionalSize = fields.getShort(20).toInt() and 0xffff
        val optional = header + 24
        readAt(optional, 2)
        if ((fields.getShort(0).toInt() and 0xffff) != 0x20b) return false
        readAt(optional + 112 + 10 * 8, 4)
        val config = fields.getInt(0).toLong() and 0xffffffffL
        if (config == 0L) return false
        val table = optional + optionalSize
        var configOffset = -1L
        for (index in 0 until sections) {
            readAt(table + index * 40, 40)
            val size = fields.getInt(8).toLong() and 0xffffffffL
            val address = fields.getInt(12).toLong() and 0xffffffffL
            if (config - address in 0 until maxOf(size, 1L)) {
                configOffset = (fields.getInt(20).toLong() and 0xffffffffL) + config - address
            }
        }
        readAt(configOffset, 208)
        fields.getInt(0) >= 208 && fields.getLong(0xc8) != 0L
    }.getOrNull()

    fun allArm64x(dlls: Map<String, ByteArray>, owned: Set<String>): Boolean =
        allArm64x(dlls.asSequence().map { it.key to it.value.inputStream() }, owned)

    internal fun allArm64x(dlls: Sequence<Pair<String, InputStream>>, owned: Set<String>): Boolean {
        var found = false
        for ((name, stream) in dlls) {
            if (name.lowercase() !in owned) continue
            if (hybridImage(stream, arm64Only = true) != true) return false
            found = true
        }
        return found
    }

    fun needsArm64x(line: Line, stocks: List<Boolean?>): Boolean =
        line.key.endsWith("-arm64ec") && stocks.any { it != false }

    data class Launch(
      val app: String, val tool: String, val start: String, val seconds: Long,
      val processId: Long? = null, val occurrence: Int = 1,
    ) {
      val boundaryKey get() = "$tool/$app" + (processId?.let { "/$it" } ?: "")
      val startKey get() = "$app $start $processId"
    }

    private val PROCESS = Regex("""^\[(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d)] Game process (added|removed)\s*: AppID (\d+)(?: "(.*))?""")
    private val TOOL = Regex("""compatibilitytools\.d/([^/'"]+)['"]?/|steamapps/common/([^/'"]+)['"]?/proton""")

    private val START_PID = Regex("""", ProcID (\d+)(?:, IP [^"]*)?$""")

    private fun launchStart(process: MatchResult): Launch? {
      val command = process.groupValues[4]
      val tool = TOOL.find(command)?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } } ?: return null
      val pid = START_PID.find(command)?.groupValues?.get(1)?.toLongOrNull()
      return Launch(process.groupValues[3], tool, process.groupValues[1], 0, pid)
    }

    internal fun startsAt(log: List<String>, stamp: String) = log.asSequence()
      .filter { it.startsWith("[$stamp]") }
      .mapNotNull { PROCESS.find(it) }
      .filter { it.groupValues[2] == "added" }
      .mapNotNull(::launchStart)
      .groupingBy { it.boundaryKey }.eachCount()

    internal fun openStarts(log: Sequence<String>, after: String, closed: (Launch, String) -> Unit = { _, _ -> }): Collection<Launch> {
        val open = HashMap<String, Launch>()
        val counts = HashMap<String, Int>()
        for (line in log) {
            val m = PROCESS.find(line) ?: continue
            val (time, what, app) = m.destructured
            if (time <= after) continue
            if (what == "added") {
                val launch = launchStart(m) ?: continue
                val key = "$time/${launch.boundaryKey}"
                val occurrence = (counts[key] ?: 0) + 1
                counts[key] = occurrence
                open[app] = launch.copy(occurrence = occurrence)
            } else {
                open.remove(app)?.let { closed(it, time) }
            }
        }
        return open.values
    }

    fun launches(log: Sequence<String>, after: String): List<Launch> = buildList {
      val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
      openStarts(log, after) { launch, end ->
        val seconds = runCatching { (format.parse(end)!!.time - format.parse(launch.start)!!.time) / 1000 }.getOrNull()
        if (seconds != null) add(launch.copy(seconds = seconds))
      }
    }

    data class Trial(
        val current: String,
        val previous: String,
        val since: String,
        val booted: Map<String, String>,
        val failed: Map<String, Int>,
    )

    data class Verdict(val booted: Map<String, String>, val failed: Map<String, Int>, val rollBack: Boolean)

    fun judge(trial: Trial, runs: List<Launch>, buildOf: ((Launch) -> String)? = null): Verdict {
        val booted = trial.booted.toMutableMap()
        val failed = trial.failed.toMutableMap()
        var rollBack = false
        for (run in runs) {
            val build = buildOf?.invoke(run) ?: if (trial.since.isNotEmpty() && run.start > trial.since) trial.current else trial.previous
            if (run.seconds >= BOOTED_SECONDS) {
                booted[run.app] = build
                if (build == trial.current) failed.remove(run.app)
            } else if (run.seconds < BOOT_SECONDS && build == trial.current && trial.current != trial.previous &&
                booted[run.app] == trial.previous) {
                val n = (failed[run.app] ?: 0) + 1
                failed[run.app] = n
                if (n >= FAILED_BOOTS_BEFORE_ROLLBACK) rollBack = true
            }
        }
        return Verdict(booted, failed, rollBack)
    }

    fun keep(current: String, previous: String, selected: Set<String>): Set<String> =
        (setOf(current, previous) + selected) - ORIGINAL

    fun manual(choice: ComponentsManager.Choice?, applied: String?, auto: Set<String>, current: String? = null): Boolean =
        choice != null && !choice.auto && !choice.file.startsWith("original ") && choice.file != current &&
            (if (applied.isNullOrEmpty()) choice.file !in auto else choice.file != applied)

    fun stale(line: Line?, owned: Set<String>, stored: List<String>, keep: Set<String>, current: String, bad: Set<String> = emptySet()): List<String> {
        val ranked = line?.takeIf { belongs(current, it) }
        fun newer(file: String) = ranked != null && belongs(file, ranked) && ProtonExtras.compareVersions(file, current) > 0
        return (owned + stored.filter { ranked != null && ranked.release == ComponentsManager.DD_NIGHTLY && belongs(it, ranked) })
            .filter { it !in keep && ((it in bad && it in owned) || !newer(it)) }.distinct()
    }
}
