package com.droiddeck.launcher.session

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

    fun pick(items: List<ComponentsManager.CatalogItem>, line: Line, bad: Set<String>): ComponentsManager.CatalogItem? {
        val newestBad = bad.filter { belongs(it, line) }.maxWithOrNull { a, b -> ProtonExtras.compareVersions(a, b) }
        return items.filter { it.release == line.release && it.comp == line.comp && belongs(it.file, line) }
            .filter { newestBad == null || ProtonExtras.compareVersions(it.file, newestBad) > 0 }
            .maxWithOrNull { a, b -> ProtonExtras.compareVersions(a.file, b.file) }
    }

    fun belongs(file: String, line: Line): Boolean =
        file.startsWith(line.prefix) && file.removePrefix(line.prefix).firstOrNull()?.isDigit() == true &&
            (line.comp != "fex" || ComponentsManager.bionicFex(file) == (line.release == ComponentsManager.DD_BIONIC))

    fun arm64ec(pe: ByteArray): Boolean? = runCatching {
        val b = ByteBuffer.wrap(pe).order(ByteOrder.LITTLE_ENDIAN)
        val header = b.getInt(0x3c)
        if (b.getInt(header) != 0x4550) return null
        val sections = b.getShort(header + 6).toInt() and 0xffff
        val optionalSize = b.getShort(header + 20).toInt() and 0xffff
        val optional = header + 24
        if ((b.getShort(optional).toInt() and 0xffff) != 0x20b) return false
        val loadConfigRva = b.getInt(optional + 112 + 10 * 8)
        if (loadConfigRva == 0) return false
        val table = optional + optionalSize
        var offset = -1
        for (i in 0 until sections) {
            val s = table + i * 40
            val size = b.getInt(s + 8)
            val va = b.getInt(s + 12)
            if (loadConfigRva >= va && loadConfigRva < va + maxOf(size, 1)) offset = b.getInt(s + 20) + loadConfigRva - va
        }
        if (offset < 0) return null
        b.getInt(offset) >= 0xC8 + 8 && b.getLong(offset + 0xC8) != 0L
    }.getOrNull()

    fun arm64x(pe: ByteArray): Boolean = runCatching {
        val b = ByteBuffer.wrap(pe).order(ByteOrder.LITTLE_ENDIAN)
        val header = b.getInt(0x3c)
        b.getInt(header) == 0x4550 && (b.getShort(header + 4).toInt() and 0xffff) == 0xaa64 && arm64ec(pe) == true
    }.getOrDefault(false)

    fun allArm64x(dlls: Map<String, ByteArray>, owned: Set<String>): Boolean {
        val graphics = dlls.filterKeys { it.lowercase() in owned }
        return graphics.isNotEmpty() && graphics.values.all(::arm64x)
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
        val previousByInstallation: Map<String, String> = emptyMap(),
        val sinceByInstallation: Map<String, String> = emptyMap(),
        val scopeByInstallation: Boolean = false,
    )

    data class Verdict(val booted: Map<String, String>, val failed: Map<String, Int>, val rollBack: Boolean)

    fun judge(trial: Trial, runs: List<Launch>, buildOf: ((Launch) -> String?)? = null): Verdict {
        val booted = trial.booted.toMutableMap()
        val failed = trial.failed.toMutableMap()
        var rollBack = false
        for (run in runs) {
            val installation = run.tool
            val scoped = trial.scopeByInstallation || trial.previousByInstallation.isNotEmpty()
            val previous = trial.previousByInstallation[installation] ?: if (scoped) null else trial.previous
            val since = trial.sinceByInstallation[installation] ?: trial.since
            val build = buildOf?.invoke(run) ?: if (since.isNotEmpty() && run.start > since) trial.current else previous
            val key = if (scoped) "${installation}|" + run.app else run.app
            if (build == null) continue
            if (run.seconds >= BOOTED_SECONDS) {
                booted[key] = build
                if (build == trial.current) failed.remove(key)
            } else if (run.seconds < BOOT_SECONDS && build == trial.current && trial.current != previous &&
                previous != null && booted[key] == previous) {
                val n = (failed[key] ?: 0) + 1
                failed[key] = n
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
