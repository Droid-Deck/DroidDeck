package com.droiddeck.launcher.session

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

internal data class SteamReport(val device: String, val month: String, val grade: String, val note: String)

internal enum class MacEvidence { ODIN, DREDGE, CONTROL, ARMADA, CONTROLLER, UPSTREAM, EXPERIMENTAL }

internal data class SteamEvidence(val id: Long, val name: String, val reports: List<SteamReport>, val mac: MacEvidence?) {
    fun filtered(index: Int, device: String): SteamEvidence? {
        val matching = when (index) {
            1 -> reports.filter { it.note.contains("default settings", true) }
            2 -> return takeIf { mac in listOf(MacEvidence.CONTROL, MacEvidence.CONTROLLER, MacEvidence.EXPERIMENTAL, MacEvidence.ODIN) ||
                reports.any { r -> listOf("crash", "stutter", "glitch", "freeze").any { r.note.contains(it, true) } } }
            3 -> return takeIf { reports.isEmpty() && mac == null }
            4 -> reports.filter { it.device.replace(" ", "").contains(device.replace(" ", ""), true) }
            5 -> return takeIf { mac != null }
            else -> return this
        }
        return if (matching.isEmpty()) null else copy(reports = matching, mac = null)
    }
}

internal object SteamCompatibility {
    private val ports = mapOf(
        1091500L to ("Cyberpunk 2077" to MacEvidence.ODIN),
        1562430L to ("DREDGE" to MacEvidence.DREDGE),
        870780L to ("Control Ultimate Edition" to MacEvidence.CONTROL),
        1055540L to ("A Short Hike" to MacEvidence.ARMADA),
        2062430L to ("BALL x PIT" to MacEvidence.ARMADA),
        1313140L to ("Cult of the Lamb" to MacEvidence.CONTROLLER),
        1868140L to ("Dave the Diver" to MacEvidence.ARMADA),
        1455840L to ("Dorfromantik" to MacEvidence.ARMADA),
        1092790L to ("Inscryption" to MacEvidence.ARMADA),
        1644940L to ("Loddlenaut" to MacEvidence.ARMADA),
        2420660L to ("Neva" to MacEvidence.ARMADA),
        2303350L to ("Sticky Business" to MacEvidence.ARMADA),
        1332010L to ("Stray" to MacEvidence.ARMADA),
        553420L to ("TUNIC" to MacEvidence.ARMADA),
        2386310L to ("Ultros" to MacEvidence.ARMADA),
        892970L to ("Valheim" to MacEvidence.ARMADA),
        1627720L to ("Lies of P" to MacEvidence.UPSTREAM),
        1030300L to ("Hollow Knight: Silksong" to MacEvidence.UPSTREAM),
        289070L to ("Civilization VI" to MacEvidence.UPSTREAM),
        305620L to ("The Long Dark" to MacEvidence.UPSTREAM),
        632470L to ("Disco Elysium" to MacEvidence.UPSTREAM),
        2334730L to ("Death Must Die" to MacEvidence.UPSTREAM),
        238960L to ("Path of Exile" to MacEvidence.UPSTREAM),
        1601580L to ("Frostpunk 2" to MacEvidence.EXPERIMENTAL),
    )

    fun parse(lines: Sequence<String>): Map<Long, SteamEvidence> {
        val names = mutableMapOf<Long, String>()
        val reports = mutableMapOf<Long, MutableList<SteamReport>>()
        for (line in lines) {
            val fields = line.split('\t', limit = 6)
            if (fields.size < 5) continue
            val id = fields[0].toLongOrNull() ?: continue
            names.putIfAbsent(id, fields[1])
            reports.getOrPut(id) { mutableListOf() }.add(
                SteamReport(fields[2], fields[3], fields[4], fields.getOrNull(5).orEmpty())
            )
        }
        return (ports.keys + names.keys).associateWith { id ->
            val port = ports[id]
            SteamEvidence(id, port?.first ?: names.getValue(id), reports[id].orEmpty().sortedByDescending { it.month }, port?.second)
        }
    }

    private var catalog: Map<Long, SteamEvidence>? = null

    @Synchronized
    fun load(context: Context): Map<Long, SteamEvidence> =
        catalog ?: context.assets.open("steam-reports.tsv").bufferedReader().useLines(::parse).also { catalog = it }
}

internal data class SteamVisit(
    val id: Long, val name: String, val start: Long, val end: Long? = null,
    val tool: String = "", val settings: String = "",
)

internal class SteamVisits {
    var enabled by mutableStateOf(true)
        private set
    val activeId get() = entries.firstOrNull()?.takeIf { it.end == null }?.id

    fun awaitingTool(id: Long?, now: Long = SystemClock.elapsedRealtime()): Boolean {
        val active = entries.firstOrNull() ?: return false
        return active.id == id && active.end == null && active.tool.isEmpty() && now - active.start < 90_000L
    }

    fun setRecording(value: Boolean) {
        enabled = value
        if (!value) clear()
    }

    var entries by mutableStateOf(emptyList<SteamVisit>())
        private set

    fun observe(id: Long?, name: String?, now: Long = SystemClock.elapsedRealtime(), tool: String = "", settings: String = "") {
        if (!enabled) return
        val active = entries.firstOrNull()?.takeIf { it.end == null }
        if (active?.id == id) {
            if (active != null && active.tool.isEmpty() && tool.isNotEmpty()) {
                entries = listOf(active.copy(tool = tool, settings = settings)) + entries.drop(1)
            }
            return
        }
        val closed = if (active == null) entries else listOf(active.copy(end = now)) + entries.drop(1)
        entries = if (id == null || name == null) closed else (listOf(SteamVisit(id, name, now, tool = tool, settings = settings)) + closed).take(20)
    }

    fun clear() { entries = emptyList() }
}

internal val steamVisits = SteamVisits()
