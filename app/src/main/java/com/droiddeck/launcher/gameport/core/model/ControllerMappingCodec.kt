package com.droiddeck.launcher.gameport.core.model

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/model/ControllerMappingCodec.kt

/**
 * The text a [ControllerMapping] is kept as, parts joined by `|`. New parts are only ever added at the end, so a record written by an older version is
 * shorter and reads with the defaults, and a part this version does not know is ignored.
 */
object ControllerMappingCodec {
    /** Marks a mapping written since the defaults changed (0.7.4); the ones before it have no mark. */
    const val VERSION = "v2"

    private val USED = setOf("frame", "touch", "native", "none")
    private val RESULTS = setOf("applied", "fallback", "ignored")
    private val PRESETS = ControllerPreset.entries.map { it.key }.toSet()

    fun encode(mapping: ControllerMapping): String = listOf(
        mapping.detected.joinToString(",") { it.key },
        if (mapping.enabled) "1" else "0",
        mapping.overrides.entries.joinToString(";") { "${it.key}=${it.value}" },
        if (mapping.noticeSeen) "1" else "0",
        mapping.source,
        VERSION,
        if (mapping.presented == PresentedControllers.FRAME) "1" else "0",
        if (mapping.both) "1" else "0",
        if (mapping.silent) "1" else "0",
        // Parts added after the nine of 0.9.3 and before: 9 what the player presented, 10 the profiles the game proposed, 11 what was used, 12 what became of the choice.
        mapping.presented.key,
        ControllerProfile.cleanAll(mapping.profiles).joinToString(",") { "${it.path}=${it.bindings}" },
        mapping.used.takeIf { it in USED }.orEmpty(),
        mapping.presentedResult.takeIf { it in RESULTS }.orEmpty(),
        // 13 the ready-made preset the player chose (empty for automatic or a mix made by hand).
        mapping.preset.takeIf { it in PRESETS }.orEmpty(),
        // 14 the profile of the table the game is read through when it is not the Steam Frame's, 15 the controls that table binds.
        ControllerProfile.cleanTable(mapping.table),
        ControllerProfile.cleanTableControls(mapping.tableControls).joinToString(",") { it.key },
        // 16 the controls of the game's own Steam Frame table, as it proposed it.
        ControllerProfile.cleanTableControls(mapping.frameControls).joinToString(",") { it.key },
        // 17 the last start of each other choice: `key~controls~source~both~silent~used~result~table~tableControls`, separated by `#`.
        mapping.runs.entries.joinToString("#") { (key, run) -> encodeRun(key, run) },
        // 18 the controls of the game's Quest table, 19 of the table of the device's own controllers, 20 the family of the device that reported.
        ControllerProfile.cleanTableControls(mapping.touchControls).joinToString(",") { it.key },
        ControllerProfile.cleanTableControls(mapping.nativeControls).joinToString(",") { it.key },
        mapping.family.takeIf { it in setOf("pico", "meta", "openxr") }.orEmpty(),
        // 21 what the developer's list said when this was written: it tells which choice the reported fields above belong to.
        mapping.listed.key,
    ).joinToString("|")

    private fun encodeRun(key: String, run: RunSnapshot) = listOf(
        key, run.detected.joinToString(",") { it.key }, run.source, if (run.both) "1" else "0", if (run.silent) "1" else "0", run.used.takeIf { it in USED }.orEmpty(),
        run.presentedResult.takeIf { it in RESULTS }.orEmpty(), ControllerProfile.cleanTable(run.table), ControllerProfile.cleanTableControls(run.tableControls).joinToString(",") { it.key },
    ).joinToString("~")

    private fun decodeRuns(text: String): Map<String, RunSnapshot> = text.split('#').mapNotNull { entry ->
        val f = entry.split('~')
        val key = f.getOrNull(0).orEmpty()
        if (key !in setOf("auto", "frame", "touch")) return@mapNotNull null
        key to RunSnapshot(
            detected = f.getOrNull(1).orEmpty().split(',').mapNotNull(ControlRef::parse),
            source = f.getOrNull(2).orEmpty(),
            both = f.getOrNull(3) == "1",
            silent = f.getOrNull(4) == "1",
            used = f.getOrNull(5).orEmpty().takeIf { it in USED }.orEmpty(),
            presentedResult = f.getOrNull(6).orEmpty().takeIf { it in RESULTS }.orEmpty(),
            table = ControllerProfile.cleanTable(f.getOrNull(7).orEmpty()),
            tableControls = ControllerProfile.cleanTableControls(f.getOrNull(8).orEmpty().split(',').mapNotNull(ControlRef::parse)),
        )
    }.toMap()

    /** True when the record carries the current version mark: otherwise reading it freezes a customised mapping as it worked before. */
    fun isCurrent(text: String): Boolean = text.split('|').getOrNull(5) == VERSION

    /** A mapping written before the version was kept, and customised, is frozen as it worked then: the rules have changed since. */
    fun decode(text: String): ControllerMapping {
        val parts = text.split('|')
        val mapping = decodeParts(parts)
        return if (parts.getOrNull(5) == VERSION) withoutViewOnTheMenu(mapping) else mapping.frozenAsBefore()
    }

    /**
     * A ready-made preset wrote down, with the other links, the view button on the menu's control beside the right menu, as the rules then did. The menu button takes one thing only:
     * the view's link is taken off such a mapping. A mapping made by hand is left as it is.
     */
    private fun withoutViewOnTheMenu(mapping: ControllerMapping): ControllerMapping {
        if (mapping.preset.isEmpty() || mapping.overrides["left:view"] != "left:menu") return mapping
        if (mapping.overrides["right:menu"] != "left:menu") return mapping
        return mapping.copy(overrides = mapping.overrides + ("left:view" to "none"))
    }

    private fun decodeParts(parts: List<String>): ControllerMapping = ControllerMapping(
        detected = parts.getOrNull(0).orEmpty().split(',').mapNotNull(ControlRef::parse),
        enabled = parts.getOrNull(1) == "1",
        overrides = parts.getOrNull(2).orEmpty().split(';').mapNotNull { entry ->
            entry.split('=', limit = 2).takeIf { it.size == 2 && it[0].isNotEmpty() }?.let { it[0] to it[1] }
        }.toMap(),
        noticeSeen = parts.getOrNull(3) == "1",
        source = parts.getOrNull(4).orEmpty(),
        both = parts.getOrNull(7) == "1",
        silent = parts.getOrNull(8) == "1",
        // A record from before the choice has no ninth part: what it kept of the Steam Frame's controls (the sixth) becomes the choice.
        presented = parts.getOrNull(9)?.let(PresentedControllers::of)
            ?: if (parts.getOrNull(6) == "1") PresentedControllers.FRAME else PresentedControllers.AUTO,
        profiles = ControllerProfile.cleanAll(parts.getOrNull(10).orEmpty().split(',').mapNotNull { entry ->
            entry.split('=', limit = 2).takeIf { it.size == 2 }?.let { (path, count) -> count.toIntOrNull()?.let { ControllerProfile.clean(path, it) } }
        }),
        used = parts.getOrNull(11).orEmpty().takeIf { it in USED }.orEmpty(),
        presentedResult = parts.getOrNull(12).orEmpty().takeIf { it in RESULTS }.orEmpty(),
        preset = parts.getOrNull(13).orEmpty().takeIf { it in PRESETS }.orEmpty(),
        table = ControllerProfile.cleanTable(parts.getOrNull(14).orEmpty()),
        tableControls = ControllerProfile.cleanTableControls(parts.getOrNull(15).orEmpty().split(',').mapNotNull(ControlRef::parse)),
        frameControls = ControllerProfile.cleanTableControls(parts.getOrNull(16).orEmpty().split(',').mapNotNull(ControlRef::parse)),
        runs = decodeRuns(parts.getOrNull(17).orEmpty()),
        touchControls = ControllerProfile.cleanTableControls(parts.getOrNull(18).orEmpty().split(',').mapNotNull(ControlRef::parse)),
        nativeControls = ControllerProfile.cleanTableControls(parts.getOrNull(19).orEmpty().split(',').mapNotNull(ControlRef::parse)),
        family = parts.getOrNull(20).orEmpty().takeIf { it in setOf("pico", "meta", "openxr") }.orEmpty(),
        listed = PresentedControllers.of(parts.getOrNull(21)),
    )
}
