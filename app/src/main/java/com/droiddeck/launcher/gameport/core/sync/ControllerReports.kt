package com.droiddeck.launcher.gameport.core.sync

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/sync/ControllerReports.kt

import com.droiddeck.launcher.gameport.core.model.ProfileCatalog

/**
 * The OpenXR layer's report files about the game's controllers, read for diagnosis.txt: controller-tables.txt (every table the game gave, see xrlayer/controller_tables.h)
 * and controller-usage.txt (what its controls did, see xrlayer/controller_usage.h). Pure, so each case is tested. A line that is not understood is skipped: an older or a
 * newer layer adds or lacks lines, and nothing breaks.
 */
internal object ControllerReports {
    data class Profile(
        val id: String, val name: String, val nameSource: String, val confidence: String, val proof: String, val counter: String, val alternatives: String,
        val witness: String, val bindings: Int, val answer: String, val verdict: String, val why: String,
    )
    data class Action(val id: String, val type: String, val name: String)
    data class Binding(val profile: String, val action: String, val path: String, val mode: String)
    data class Device(val action: String, val path: String, val from: String, val to: String)

    data class Tables(
        val header: Map<String, String>,
        val truncated: List<Map<String, String>>,
        val profiles: List<Profile>,
        val actions: Map<String, Action>,
        val bindings: List<Binding>,
        val device: List<Device>,
        val targets: List<Pair<String, String>>,
        val active: Map<String, Pair<String, String>>,
        val refused: List<Pair<String, String>>,
    )

    data class Use(val id: String, val name: String, val kind: String, val reads: Int, val active: Int, val nonzero: Int, val presses: Int)
    data class Pose(val id: String, val name: String, val hand: String, val stateReads: Int, val stateActive: Int, val located: Int, val positionValid: Int)
    data class Sources(val id: String, val name: String, val count: Int, val paths: String)

    data class Usage(
        val header: Map<String, String>,
        val uses: List<Use>,
        val poses: List<Pose>,
        val sources: List<Sources>,
        val profileChanges: List<String>,
    )

    /** The `key=value` fields of a line; the bare fields are kept by position under "0", "1"... */
    private fun fields(parts: List<String>): Map<String, String> = buildMap {
        parts.forEachIndexed { index, part ->
            val eq = part.indexOf('=')
            if (eq > 0) put(part.substring(0, eq), part.substring(eq + 1)) else put(index.toString(), part)
        }
    }

    private fun int(value: String?): Int = value?.toIntOrNull() ?: 0

    fun parseTables(text: String): Tables? {
        val lines = text.lineSequence().filter { it.isNotBlank() }.toList()
        val head = lines.firstOrNull()?.takeIf { it.startsWith("v=") } ?: return null
        val profiles = mutableListOf<Profile>()
        val actions = linkedMapOf<String, Action>()
        val bindings = mutableListOf<Binding>()
        val device = mutableListOf<Device>()
        val targets = mutableListOf<Pair<String, String>>()
        val active = linkedMapOf<String, Pair<String, String>>()
        val refused = mutableListOf<Pair<String, String>>()
        val truncated = mutableListOf<Map<String, String>>()
        for (line in lines.drop(1)) {
            val parts = line.split('|')
            when (parts[0]) {
                "prof" -> if (parts.size >= 3) {
                    val f = fields(parts)
                    profiles += Profile(parts[1], parts[2], f["name_src"].orEmpty(), f["conf"].orEmpty(), f["proof"].orEmpty(), f["counter"].orEmpty(), f["alt"].orEmpty(),
                        f["witness"].orEmpty(), int(f["n"]), f["answer"].orEmpty(), f["verdict"].orEmpty(), f["why"].orEmpty())
                }
                "act" -> if (parts.size >= 6) actions[parts[1]] = Action(parts[1], parts[3], parts[5])
                "b" -> if (parts.size >= 5) bindings += Binding(parts[1], parts[2], parts[3], parts[4])
                "dev" -> if (parts.size >= 3) { val f = fields(parts); device += Device(parts[1], parts[2], f["from"].orEmpty(), f["to"].orEmpty()) }
                "target" -> if (parts.size >= 3) targets += parts[1] to fields(parts)["result"].orEmpty()
                "active" -> if (parts.size >= 3) { val f = fields(parts); active[parts[1]] = f["runtime"].orEmpty() to f["told"].orEmpty() }
                "refused" -> if (parts.size >= 3) refused += parts[1] to parts[2]
                else -> if (parts[0].startsWith("truncated=")) truncated += fields(parts)
            }
        }
        return Tables(fields(head.split('|')), truncated, profiles, actions, bindings, device, targets, active, refused)
    }

    fun parseUsage(text: String): Usage? {
        val lines = text.lineSequence().filter { it.isNotBlank() }.toList()
        val head = lines.firstOrNull()?.takeIf { it.startsWith("v=") } ?: return null
        val uses = mutableListOf<Use>()
        val poses = mutableListOf<Pose>()
        val sources = mutableListOf<Sources>()
        val changes = mutableListOf<String>()
        for (line in lines.drop(1)) {
            val parts = line.split('|')
            val f = fields(parts)
            when (parts[0]) {
                "use" -> if (parts.size >= 3) uses += Use(parts[1], parts[2], f["kind"].orEmpty(), int(f["reads"]), int(f["active"]), int(f["nonzero"]), int(f["presses"]))
                "pose" -> if (parts.size >= 3) poses += Pose(parts[1], parts[2], f["hand"].orEmpty(), int(f["state_reads"]), int(f["state_active"]), int(f["located"]), int(f["pos_valid"]))
                "src" -> if (parts.size >= 5) sources += Sources(parts[1], parts[2], int(f["n"]), parts[4])
                "profile" -> changes += "${f["t"].orEmpty()} left ${f["left"].orEmpty()}, right ${f["right"].orEmpty()}"
            }
        }
        return Usage(fields(head.split('|')), uses, poses, sources, changes)
    }

    /** "left/x/click" -> "left/x": the control of a short path, its hand and its first part. */
    private fun control(path: String): String = path.split('/').take(2).joinToString("/")

    /** "/user/hand/left/input/x/click" -> "left/x/click", as the layer writes paths. */
    private fun short(path: String): String = path.removePrefix("/user/hand/").replaceFirst("/input/", "/")

    /**
     * The buttons of the device's controllers that no control of the game reaches, for [profile] (the device's profile the game is read through): the controls of the
     * catalog the player presses (click), the system's own left out, whose control (hand and part) no path in [bound] uses.
     */
    fun freeButtons(profile: String, bound: Collection<String>): List<String> {
        val used = bound.map(::control).toSet()
        return ProfileCatalog.controls(profile).map(::short).filter { it.endsWith("/click") && it.count { c -> c == '/' } == 2 }
            .map(::control).distinct().filter { it !in used }
    }

    /** The lines of diagnosis.txt about the controllers, from the two files; nothing when neither was handed over. */
    fun summary(tablesText: String, usageText: String): List<String> = buildList {
        val tables = parseTables(tablesText)
        val usage = parseUsage(usageText)
        if (tables != null) {
            val h = tables.header
            add("controllers, every table the game gave (controller-tables.txt): ${h["profiles"] ?: "?"} profile(s), ${h["bindings"] ?: "?"} binding(s), ${h["actions"] ?: "?"} action(s)" +
                if (tables.truncated.isEmpty()) ", nothing cut" else "")
            tables.truncated.forEach { t -> add("  CUT: ${t["what"]} kept ${t["kept"]} of ${t["total"]}" + (t["cut"]?.let { ", left out by profile $it" } ?: "")) }
            tables.profiles.forEach { p ->
                val naming = when (p.nameSource) {
                    "deduced" -> ", the runtime gave no name: taken for it by deduction (confidence ${p.confidence}, from ${p.proof}" + (if (p.counter != "-") ", against it: ${p.counter}" else "") + ")"
                    "witness" -> ", the runtime gave no name: named by the game's own name for it, which the runtime refused (${p.witness})"
                    "none" -> ", the runtime gave no name and nothing names it (confidence ${p.confidence}" + (if (p.alternatives != "-") ", it fits ${p.alternatives}" else "") + ")"
                    "layer" -> ", named from the game's own text (the runtime does not give it back)"
                    else -> ""
                }
                val answer = when (p.answer) {
                    "kept" -> "kept by the layer to be translated (the runtime does not know it)"
                    "kept_back" -> "kept back by the layer"
                    "-", "" -> "not given to the runtime"
                    else -> "runtime answer ${p.answer}"
                }
                add("  ${p.name}: ${p.bindings} binding(s)$naming; $answer; ${p.verdict} (${p.why})")
            }
            tables.refused.groupBy({ it.first }, { it.second }).forEach { (profile, paths) -> add("  refused by the runtime in $profile: ${paths.take(12).joinToString(", ")}") }
            // The device's side: what the game reaches on this device, the buttons it does not reach, and the buttons that take several controls of the game.
            val nativeUsed = tables.profiles.firstOrNull { it.verdict == "native_used" }
            val deviceProfile = tables.targets.firstOrNull()?.first ?: nativeUsed?.name ?: tables.active.values.firstOrNull()?.first.orEmpty()
            val bound = if (tables.device.isNotEmpty()) tables.device.map { it.path } else tables.bindings.filter { it.profile == nativeUsed?.id }.map { it.path }
            if (deviceProfile.isNotEmpty() && deviceProfile in ProfileCatalog.names && bound.isNotEmpty()) {
                val free = freeButtons(deviceProfile, bound)
                add("controllers, buttons of this device that reach no action of the game ($deviceProfile): " + if (free.isEmpty()) "none" else free.joinToString(", "))
            }
            tables.device.groupBy { control(it.path) }.mapValues { (_, list) -> list.map { it.from }.distinct() }.filterValues { it.size > 1 }.forEach { (button, from) ->
                add("controllers, the device's $button takes ${from.size} controls of the game (their actions fire together): ${from.joinToString(", ")}")
            }
            tables.active.forEach { (hand, value) -> add("controllers, $hand: the runtime has ${value.first} in use, the game is told ${value.second}") }
        }
        if (usage != null) {
            val names = { list: List<Use> -> list.take(15).joinToString(", ") { it.name } + if (list.size > 15) " and ${list.size - 15} more" else "" }
            val used = usage.uses.filter { it.nonzero > 0 }.sortedByDescending { it.presses }
            add("controllers, used during the run (controller-usage.txt, ${usage.header["session_s"] ?: "?"} s): ${used.size} of ${usage.header["actions_read"] ?: usage.uses.size} action(s) read moved away from rest" +
                if (used.isEmpty()) " (no control was used, or none reached the game)" else ": " + used.take(15).joinToString(", ") { "${it.name} x${it.presses}" })
            if (usage.header["truncated"] == "1") add("  CUT: only ${usage.header["shown"]} of ${usage.header["actions_read"]} actions read are listed")
            val never = usage.uses.filter { it.reads > 0 && it.active == 0 }
            if (never.isNotEmpty()) add("controllers, read by the game and never answered by a control: ${names(never)}")
            val unbound = usage.sources.filter { it.count == 0 }
            if (unbound.isNotEmpty()) add("controllers, actions the runtime binds to no control of this device: " + unbound.take(15).joinToString(", ") { it.name } + if (unbound.size > 15) " and ${unbound.size - 15} more" else "")
            usage.poses.forEach { p ->
                val verdict = when {
                    p.located == 0 -> "never located by the game"
                    p.positionValid == 0 -> "the runtime never gave it a valid place"
                    else -> "a valid place ${p.positionValid} of ${p.located} times"
                }
                add("controllers, pose ${p.name} (${p.hand}): active ${p.stateActive} of ${p.stateReads} answers, $verdict")
            }
            if (usage.profileChanges.isNotEmpty()) add("controllers, in use over time: " + usage.profileChanges.take(8).joinToString("; "))
        }
    }
}
