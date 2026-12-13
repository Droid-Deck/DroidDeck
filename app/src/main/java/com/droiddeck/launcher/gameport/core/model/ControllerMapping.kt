package com.droiddeck.launcher.gameport.core.model

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/model/ControllerMapping.kt

enum class Hand(val key: String) {
    LEFT("left"),
    RIGHT("right"),
    ;

    companion object {
        fun of(key: String): Hand? = entries.firstOrNull { it.key == key }
    }
}

/** A control of a controller, by hand and group: the joystick, the trigger, a button. */
data class ControlRef(val hand: Hand, val group: String) {
    /** The form the OpenXR layer reads: `left:thumbstick`. */
    val key: String get() = "${hand.key}:$group"

    /** A control the Steam Frame has and a Quest's controller does not: X and Y of the right hand, and the d-pad (four directions) of the left. */
    fun isFrameOnly(): Boolean = (hand == Hand.RIGHT && (group == "x" || group == "y")) || (hand == Hand.LEFT && group.startsWith("dpad_"))

    companion object {
        fun parse(key: String): ControlRef? {
            val (handKey, group) = key.split(':', limit = 2).takeIf { it.size == 2 } ?: return null
            return Hand.of(handKey)?.let { ControlRef(it, group) }
        }
    }
}

/**
 * How a game that only knows the Steam Frame's controllers is mapped onto the controllers of the device. The Steam Frame has far more controls
 * than the device (a D-pad, X and Y on the right, bumpers, a view button), so several must share one, or go without: what the game uses decides,
 * only the controls it binds compete. The rules mirror the OpenXR layer's own (`xrlayer/controller_allocation.h`, with the same cases tested
 * there): keep the two in step. A player's choices replace them for one game when [ControllerMapping.enabled].
 *
 * One rule of the layer is NOT mirrored here: when the game also binds the d-pad, a control with no button of its own on the device whose actions are all also reached by controls that
 * have one (Red Matter 2's X and Y, copies of B and A) takes none (`DropCopies`). The page knows the controls a game binds, not the actions behind them, so it still shows the fallback.
 */
object ControllerLayout {
    /** What the device's controllers offer to receive a Steam Frame control. */
    val targets: List<ControlRef> = listOf(
        ControlRef(Hand.LEFT, "trigger"), ControlRef(Hand.LEFT, "squeeze"), ControlRef(Hand.LEFT, "thumbstick"),
        ControlRef(Hand.LEFT, "x"), ControlRef(Hand.LEFT, "y"), ControlRef(Hand.LEFT, "menu"),
        ControlRef(Hand.RIGHT, "trigger"), ControlRef(Hand.RIGHT, "squeeze"), ControlRef(Hand.RIGHT, "thumbstick"),
        ControlRef(Hand.RIGHT, "a"), ControlRef(Hand.RIGHT, "b"),
    )

    private val deviceControls: Set<ControlRef> = targets.toSet() + ControlRef(Hand.LEFT, "thumbrest") + ControlRef(Hand.RIGHT, "thumbrest")

    private val VIEW = ControlRef(Hand.LEFT, "view")

    private fun ref(key: String): ControlRef = checkNotNull(ControlRef.parse(key)) { key }

    /** The controls a Steam Frame control falls back on, in order of preference, when the device has no control of that name. */
    private val fallbacks: Map<ControlRef, List<ControlRef>> = mapOf(
        "right:x" to listOf("left:x", "left:y"),
        "right:y" to listOf("left:y", "left:x"),
        "right:menu" to listOf("left:menu"),
        // The view button only ever takes the menu's control, and only when nothing else has it: the device's menu button is the right menu's (the Steam Frame's own), never two
        // things at once. Never a face button, so that Y and X of the device keep the actions a player gave them.
        "left:view" to listOf("left:menu"),
        // Valve relates the Touch's top button to the Frame's left, up and right and its bottom one to down; the other way round, by what the game uses.
        "left:dpad_up" to listOf("left:y", "left:x"),
        "left:dpad_down" to listOf("left:x", "left:y"),
        "left:dpad_left" to listOf("left:x", "left:y"),
        "left:dpad_right" to listOf("left:y", "left:x"),
        "left:bumper" to listOf("left:squeeze"),
        "right:bumper" to listOf("right:squeeze"),
        // The Steam Frame's profile names the bumpers "shoulder": the same controls.
        "left:shoulder" to listOf("left:squeeze"),
        "right:shoulder" to listOf("right:squeeze"),
    ).entries.associate { (source, list) -> ref(source) to list.map(::ref) }

    /** The order in which the fallbacks are given out: the face buttons first, then the D-pad, the bumpers and the rest. */
    private val fallbackOrder: List<ControlRef> = listOf(
        "right:x", "right:y", "left:dpad_up", "left:dpad_down", "left:dpad_left", "left:dpad_right", "right:menu", "left:view", "left:bumper", "right:bumper", "left:shoulder", "right:shoulder",
    ).map(::ref)

    /**
     * For each control in [used] (the controls the game binds), where it goes. A control the player chose for ([overrides]) goes there. Else it keeps
     * its name when the device has it; else it takes the first of its fallbacks that no other control has taken, and when they are all taken it shares
     * the first one. A control with no fallback (view, the extra ones) goes nowhere.
     */
    fun allocate(used: Set<ControlRef>, overrides: Map<ControlRef, List<ControlRef>> = emptyMap()): Map<ControlRef, List<ControlRef>> {
        val result = LinkedHashMap<ControlRef, List<ControlRef>>()
        val taken = mutableSetOf<ControlRef>()
        for (source in used) overrides[source]?.let { result[source] = it; taken += it }
        for (source in used) if (source !in result && source in deviceControls) { result[source] = listOf(source); taken += source }
        for (source in fallbackOrder) {
            if (source !in used || source in result) continue
            val candidates = fallbacks.getValue(source)
            val free = candidates.firstOrNull { it !in taken }
            if (free != null) { result[source] = listOf(free); taken += free } else if (source != VIEW) result[source] = listOf(candidates.first())
        }
        for (source in used) result.getOrPut(source) { emptyList() }
        return result
    }

    /** The device controls that receive more than one control of the game: pressing one fires every action bound to the others too. */
    fun shared(allocation: Map<ControlRef, List<ControlRef>>): Map<ControlRef, List<ControlRef>> =
        allocation.entries.flatMap { (source, targets) -> targets.map { it to source } }
            .groupBy({ it.first }, { it.second })
            .filterValues { it.size >= 2 }

    /** The controls of a player's choice, written `left:y+left:x`, or `none` for nowhere. */
    fun parseTargets(value: String): List<ControlRef> = if (value == "none") emptyList() else value.split('+').mapNotNull(ControlRef::parse).distinct()

    fun encodeTargets(targets: List<ControlRef>): String = if (targets.isEmpty()) "none" else targets.joinToString("+") { it.key }

    /**
     * Where the layer sent a control before the rules above were made (GamePort 0.7.3 and earlier): the controls the device has kept their name, the right
     * menu went to the left one, the D-pad's up and down to Y and X, and the rest nowhere. A mapping the player customised keeps working this way.
     */
    fun legacyTarget(source: ControlRef): ControlRef? = when {
        source in targets || source.group == "thumbrest" -> source
        source.hand == Hand.RIGHT && source.group == "menu" -> ControlRef(Hand.LEFT, "menu")
        source == ControlRef(Hand.LEFT, "dpad_up") -> ControlRef(Hand.LEFT, "y")
        source == ControlRef(Hand.LEFT, "dpad_down") -> ControlRef(Hand.LEFT, "x")
        else -> null
    }

    /** The `left:x=right:a;…` text the layer reads; a null target is written `none`. */
    fun encode(overrides: Map<String, String?>): String = overrides.entries.joinToString(";") { (source, target) -> "$source=${target ?: "none"}" }
}

private val RAN_WITH = setOf("auto", "frame", "touch")

/**
 * What one start of the game reported for the choice it was made with: the controls it read, through which table, and what became of the choice. One is kept for each choice
 * (Automatic, the Steam Frame's, the Touch's), the last one, no history: the page of a choice shows the same thing every time, whatever the starts made with the others.
 */
data class RunSnapshot(
    val detected: List<ControlRef> = emptyList(),
    val source: String = "",
    val both: Boolean = false,
    val silent: Boolean = false,
    val used: String = "",
    val presentedResult: String = "",
    val table: String = "",
    val tableControls: List<ControlRef> = emptyList(),
) {
    val isEmpty: Boolean get() = this == RunSnapshot()
}

/** What GamePort knows about the controllers of one game and what the player chose. */
data class ControllerMapping(
    /** The controls the game was seen using; empty until it ran once with the patch. */
    val detected: List<ControlRef> = emptyList(),
    /** Whose controllers those controls belong to: `valve` (Steam Frame) or `touch` (Meta Quest). */
    val source: String = "",
    /** Off by default: the layer's defaults apply. */
    val enabled: Boolean = false,
    /** Source control key to the target keys joined by `+`, or `none` for nothing. */
    val overrides: Map<String, String> = emptyMap(),
    /** The page was opened once: the notice that the mapping can be changed is not shown again. */
    val noticeSeen: Boolean = false,
    /** The game has controls for the device's controllers and for the Steam Frame's: by default it uses its own. */
    val both: Boolean = false,
    /** Which of the game's controller tables the player asked to be put forward: automatic (GamePort decides, the default), the Steam Frame's, or the Touch's. */
    val presented: PresentedControllers = PresentedControllers.AUTO,
    /** The table the developer's list names for this game (see [GameDefaultsList]): it is what Automatic gives. [PresentedControllers.AUTO] when the list says nothing. */
    val listed: PresentedControllers = PresentedControllers.AUTO,
    /**
     * The mapping the developer's list names for this game on this family of device: a preset's key or the links themselves (see [ControllerFingerprint]); empty when it names none.
     * It applies while the player chose no link of their own. Not kept with the record, the list says it again.
     */
    val listedMapping: String = "",
    /** The controller profiles the game proposed the last time it ran, with the number of controls of each (empty until it ran with a patch that reports them). */
    val profiles: List<ControllerProfile> = emptyList(),
    /** The table that was really translated or used the last run: `frame`, `touch`, `native` or `none` (empty when not reported). */
    val used: String = "",
    /** What became of the player's choice the last run: `applied`, `fallback` (it could not be applied, automatic was used) or `ignored` (empty when not reported). */
    val presentedResult: String = "",
    /** The last run asked for the game's actions for a minute and none was ever active: the game did not hear the controllers. */
    val silent: Boolean = false,
    /** The key of the ready-made preset the player chose, or empty (automatic, or a mix made by hand). */
    val preset: String = "",
    /** The profile of the table the game was read through at its last start when it is not the Steam Frame's (its own for the device, or the Touch's); empty when none. */
    val table: String = "",
    /** The controls that table binds: what the game really uses on this device, shown when nothing is translated. */
    val tableControls: List<ControlRef> = emptyList(),
    /** The controls of the game's own table for the Steam Frame, as the game proposed it at its last start whichever table it was then read through; empty until it ran with the patch. */
    val frameControls: List<ControlRef> = emptyList(),
    /** The controls of the game's Quest table and of the table of the device's own controllers, whichever table was in use: with the Steam Frame's ([frameControls]) they tell what each choice reads. */
    val touchControls: List<ControlRef> = emptyList(),
    val nativeControls: List<ControlRef> = emptyList(),
    /** The VR family of the device that reported (`pico`, `meta`, `openxr`), empty until one did: the rules that pick the table depend on it. */
    val family: String = "",
    /** The last start of each choice (key `auto`, `frame`, `touch`) other than the one now chosen, whose own is in the fields above: kept so that a choice taken back shows what it showed. */
    val runs: Map<String, RunSnapshot> = emptyMap(),
) {
    private fun snapshot() = RunSnapshot(detected, source, both, silent, used, presentedResult, table, tableControls)

    private fun withSnapshot(s: RunSnapshot) = copy(detected = s.detected, source = s.source, both = s.both, silent = s.silent, used = s.used, presentedResult = s.presentedResult, table = s.table, tableControls = s.tableControls)

    /** The choice really in force: the player's own, else the one of the developer's list, else Automatic. What a start reports and what the page shows go by it. */
    val effective: PresentedControllers get() = if (presented == PresentedControllers.AUTO) listed else presented

    /** What the layer is asked for. A Quest has no table of the Touch to put forward, it is the device's own: asking for it there is asking for nothing. */
    fun forLayer(deviceFamily: String? = family): PresentedControllers =
        if (deviceFamily == "meta" && effective == PresentedControllers.TOUCH) PresentedControllers.AUTO else effective

    /** The ready-made preset the player chose, or empty (automatic, or a mix made by hand). It drives the menu's label; the overrides carry the real links. */
    val chosenPreset: ControllerPreset? get() = ControllerPreset.entries.firstOrNull { it.key == preset }

    /**
     * This mapping with [p] applied as the player's exclusive choice: its links placed, and every device button it claims taken away from any other control
     * that held it, so one button fires one thing. Everything else is frozen as it is, customising on. A device has fewer buttons than the Steam Frame, so
     * choosing the D-pad displaces the face buttons that shared those buttons, and choosing the faces displaces the D-pad.
     */
    fun withPreset(p: ControllerPreset): ControllerMapping {
        val frozen = frozenAsNow()
        val links = p.changesFor(detected.toSet())
        val claimed = links.values.flatten().toSet()
        val placed = links.mapKeys { it.key.key }.mapValues { ControllerLayout.encodeTargets(it.value) }
        val stripped = frozen.overrides
            .filterKeys { it !in placed }
            .mapValues { (_, value) -> ControllerLayout.encodeTargets(ControllerLayout.parseTargets(value).filterNot { it in claimed }) }
        return frozen.copy(enabled = true, preset = p.key, overrides = frozen.overrides + stripped + placed)
    }
    private fun withChoicesFor(fill: (ControlRef) -> List<ControlRef>): ControllerMapping =
        copy(overrides = overrides + detected.filter { it.key !in overrides }.associate { it.key to ControllerLayout.encodeTargets(fill(it)) })

    /**
     * A mapping the player customised, with a choice written for every control they did not choose, as the rules worked before they changed. What the player
     * chose is kept; what they left alone keeps doing what it did, whatever the defaults become. A mapping that is not customised follows the defaults.
     */
    fun frozenAsBefore(): ControllerMapping = if (!enabled) this else withChoicesFor { ControllerLayout.legacyTarget(it)?.let(::listOf).orEmpty() }

    /** The mapping the game has now, written as the player's own: customising starts from what the game does, and stays so when the defaults change. */
    fun frozenAsNow(): ControllerMapping = withChoicesFor { allocation()[it].orEmpty() }

    /** Where every control the game uses goes now: the player's choices when customising, else the defaults. */
    fun allocation(): Map<ControlRef, List<ControlRef>> {
        val chosen = if (hasOwnLinks) overrides.mapNotNull { (key, value) -> ControlRef.parse(key)?.let { it to ControllerLayout.parseTargets(value) } }.toMap() else listedLinks()
        return ControllerLayout.allocate(detected.toSet(), chosen)
    }

    /** The player customises and chose at least one link: their choice is above the developer's list. */
    private val hasOwnLinks: Boolean get() = enabled && overrides.isNotEmpty()

    /** The links [listedMapping] stands for with the controls this game uses; none when it names nothing this version knows. */
    private fun listedLinks(): Map<ControlRef, List<ControlRef>> {
        if (listedMapping.isEmpty()) return emptyMap()
        val preset = ControllerPreset.entries.firstOrNull { it.key == listedMapping } ?: return ControllerFingerprint.parse(listedMapping).orEmpty()
        return copy(listedMapping = "", enabled = false, overrides = emptyMap()).withPreset(preset).overrides
            .mapNotNull { (key, value) -> ControlRef.parse(key)?.let { it to ControllerLayout.parseTargets(value) } }.toMap()
    }

    /** The Steam Frame's controls are asked for a game that also has its own, by the player or by the developer's list; derived from [effective]. */
    val useFrame: Boolean get() = effective == PresentedControllers.FRAME

    /**
     * A new choice puts away what the last start of the previous one reported and takes the last start of the new one (nothing when there was none): what a start reports belongs to the
     * choice it was made with, so each choice always shows its own, and never what another one's start left.
     */
    fun withPresented(choice: PresentedControllers): ControllerMapping = if (presented == choice) this else switchedTo(copy(presented = choice))

    /** The developer's list says [choice] for this game, or stopped saying anything (Automatic). The player's own choice stays above it. */
    fun withListed(choice: PresentedControllers): ControllerMapping = if (listed == choice) this else switchedTo(copy(listed = choice))

    private fun switchedTo(next: ControllerMapping): ControllerMapping {
        val to = next.effective
        if (to == effective) return next
        val kept = if (snapshot().isEmpty) runs else runs + (effective.key to snapshot())
        return next.copy(runs = kept - to.key).withSnapshot(kept[to.key] ?: next.planFor(to))
    }

    /**
     * Turning the Steam Frame's controls on or off; turning them off leaves a choice of the Touch's controllers as it is. When the developer's list asks for them, Automatic would
     * keep them: turning them off then takes the Touch's.
     */
    fun withUseFrame(on: Boolean): ControllerMapping = when {
        on -> withPresented(PresentedControllers.FRAME)
        !useFrame -> this
        listed == PresentedControllers.FRAME -> withPresented(PresentedControllers.TOUCH)
        else -> withPresented(PresentedControllers.AUTO)
    }

    /**
     * What the game's hook reported. The profiles, [used] and [result] come from a hook and a layer that may be older: when they are null or empty,
     * what is kept is left alone and nothing is erased. [present] is the choice the layer says it was given: what is reported belongs to that choice, so it is kept for it, and shown
     * only when it is the choice now chosen (a report of another choice, an old file read for a new start, changes nothing of what the page shows).
     */
    fun withDetected(
        controls: List<ControlRef>,
        source: String,
        both: Boolean,
        silent: Boolean,
        profiles: List<ControllerProfile>? = null,
        used: String? = null,
        result: String? = null,
        present: String? = null,
        table: String? = null,
        tableControls: List<ControlRef>? = null,
        frameControls: List<ControlRef>? = null,
        touchControls: List<ControlRef>? = null,
        nativeControls: List<ControlRef>? = null,
        family: String? = null,
    ): ControllerMapping {
        // What the layer was asked for stands for the choice in force, which may be another word (see [forLayer]).
        val given = forLayer(family?.takeIf { it.isNotEmpty() } ?: this.family).key
        val key = present?.takeIf { it in RAN_WITH && it != given } ?: effective.key
        val base = if (key == effective.key) snapshot() else runs[key] ?: RunSnapshot()
        val reported = base.copy(
            detected = controls.sortedBy { it.key },
            source = source,
            both = both,
            silent = silent,
            used = used?.takeIf { it.isNotEmpty() } ?: base.used,
            presentedResult = result?.takeIf { it.isNotEmpty() } ?: base.presentedResult,
            // The table in use goes with the word that says which table it is: when the layer says one, what it says of the table replaces what was kept (nothing, when it is the Steam
            // Frame's); an old hook or layer that says nothing leaves it alone.
            table = if (used.isNullOrEmpty()) base.table else table.orEmpty(),
            tableControls = if (used.isNullOrEmpty()) base.tableControls else ControllerProfile.cleanTableControls(tableControls.orEmpty()),
        )
        val common = copy(
            // What the game proposes for the Steam Frame is kept whichever table was in use; a hook or layer that says nothing leaves it alone.
            frameControls = frameControls?.let(ControllerProfile::cleanTableControls)?.takeIf { it.isNotEmpty() } ?: this.frameControls,
            profiles = profiles?.let(ControllerProfile::cleanAll)?.takeIf { it.isNotEmpty() } ?: this.profiles,
            touchControls = touchControls?.let(ControllerProfile::cleanTableControls)?.takeIf { it.isNotEmpty() } ?: this.touchControls,
            nativeControls = nativeControls?.let(ControllerProfile::cleanTableControls)?.takeIf { it.isNotEmpty() } ?: this.nativeControls,
            family = family?.takeIf { it.isNotEmpty() } ?: this.family,
        )
        val next = if (key == effective.key) common.withSnapshot(reported) else common.copy(runs = runs + (key to reported))
        // The choice now chosen was never started with: what it reads is told from the game's tables, as the layer will pick it.
        return if (next.snapshot().isEmpty) next.withSnapshot(next.planFor(next.effective)) else next
    }

    /**
     * What [choice] reads for this game on this device, told from the game's tables ([profiles], [frameControls], [touchControls], [nativeControls]) with the layer's rules, for a choice no
     * start was made with. The rules, as the layer applies them: a table of the device's own controllers is read as it is (nothing translated); else, on a Pico, the Quest's table when
     * the game has one (completed with the Steam Frame's X, Y and d-pad when it binds nothing on the left X and Y); else the Steam Frame's, translated. The Steam Frame's choice reads
     * its table whenever the game has one, and the Touch's choice the Quest's table on a Pico with no table of its own. A choice with no meaning here reads what Automatic does.
     * Empty while the game's tables are not known.
     */
    private fun planFor(choice: PresentedControllers): RunSnapshot {
        if (profiles.isEmpty()) return RunSnapshot()
        val kinds = profiles.map { it.kind }.toSet()
        val hasFrame = ControllerProfile.Kind.FRAME in kinds
        val nativeKinds = when (family) {
            "pico" -> setOf(ControllerProfile.Kind.PICO)
            "meta" -> setOf(ControllerProfile.Kind.TOUCH)
            else -> setOf(ControllerProfile.Kind.PICO, ControllerProfile.Kind.TOUCH, ControllerProfile.Kind.INDEX, ControllerProfile.Kind.VIVE, ControllerProfile.Kind.OTHER)
        }
        fun richest(wanted: Set<ControllerProfile.Kind>) = profiles.filter { it.kind in wanted }.maxByOrNull { it.bindings }?.path
        val native = richest(nativeKinds)
        val touch = if (family == "pico" && native == null) richest(setOf(ControllerProfile.Kind.TOUCH)) else null
        val framePlan = if (hasFrame) RunSnapshot(frameControls, "valve", both = native != null || touch != null, used = "frame", presentedResult = "applied") else null
        val touchPlan = touch?.let {
            // The Steam Frame's controls that the Quest's table lacks are added to it, but only when it binds nothing on the left X and Y, which is where they land.
            val free = touchControls.none { c -> c.hand == Hand.LEFT && (c.group == "x" || c.group == "y") }
            val added = if (free) frameControls.filter { c -> c.isFrameOnly() && c !in touchControls } else emptyList()
            RunSnapshot((touchControls + added).sortedBy { c -> c.key }, "touch", both = hasFrame, used = "touch", presentedResult = "applied", table = it, tableControls = touchControls)
        }
        val nativePlan = native?.let {
            RunSnapshot(if (hasFrame) frameControls else emptyList(), if (hasFrame) "valve" else "none", both = hasFrame, used = "native", presentedResult = "applied", table = it, tableControls = nativeControls)
        }
        val auto = nativePlan ?: touchPlan ?: framePlan ?: RunSnapshot(source = "none", used = "none", presentedResult = "applied")
        return when (choice) {
            PresentedControllers.AUTO -> auto
            PresentedControllers.FRAME -> framePlan ?: auto.copy(presentedResult = "ignored")
            PresentedControllers.TOUCH -> touchPlan ?: nativePlan?.takeIf { family == "meta" } ?: auto.copy(presentedResult = "ignored")
        }
    }

    /** The Steam Frame's controls are put on this device's controllers because the player forced it. */
    val forced: Boolean get() = presented == PresentedControllers.FRAME && !noFrameControls

    /** The game ran and has no controls for the Steam Frame's controllers at all: forcing them changes nothing. */
    val noFrameControls: Boolean get() = source == "none"

    /** The game only has the Steam Frame's controls, and GamePort puts them on this device's controllers by itself. */
    val automatic: Boolean get() = presented == PresentedControllers.AUTO && !autoAwaitsLaunch && (!both || used == "frame") && source == "valve" && detected.isNotEmpty() && used != "touch"

    /** The Steam Frame's controls are on this device's controllers, by themselves or by the player's choice: they can be remapped. */
    val translated: Boolean get() = forced || automatic

    /**
     * Automatic is chosen, the game ran (its profiles are known) but never with Automatic: what the starts with other choices reported is not what Automatic will do, so nothing is shown
     * for it until a start with Automatic says it, and the page says so.
     */
    val autoAwaitsLaunch: Boolean get() = effective == PresentedControllers.AUTO && profiles.isNotEmpty() && used.isEmpty() && detected.isEmpty()


    /**
     * The game was read through its own table at its last start and that table is known: what it binds can be shown. A choice of the Steam Frame's controls that the layer could
     * not follow (it fell back to the game's table) still shows it; a choice made since and not tried yet does not.
     */
    val showsRealTable: Boolean get() = tableControls.isNotEmpty() && when (effective) {
        // Automatic: whichever of its own tables the game was read through. The Quest's: only if that is the table it was read through (a table read in another mode is not the choice).
        PresentedControllers.AUTO -> !autoAwaitsLaunch && (used == "native" || used == "touch")
        // On a Quest the Touch's table is the device's own, which the layer calls native.
        PresentedControllers.TOUCH -> used == "touch" || (family == "meta" && used == "native")
        // The Steam Frame's: only when the layer could not follow the choice and gave the game its own table; the page then says so instead of showing the mapping.
        PresentedControllers.FRAME -> presentedResult == "fallback" && (used == "native" || used == "touch")
    }

    /**
     * GamePort added to the game's Quest controls some that only the Steam Frame's table of the game has (X or Y of the right hand, the d-pad): the Quest's table of a game never holds them,
     * so seeing them among the controls read from it means the layer put them there. False when the game is read through its Quest controls as they are (a game made for the Quest, with its
     * own X and Y), or through the Steam Frame's.
     */
    val addedFrameControls: Boolean get() = used == "touch" && detected.any { it.isFrameOnly() }

    /**
     * The text the layer reads: the player's links, only while the Steam Frame's controls are the ones put on this device's controllers. They were made for that table; the
     * Touch's table has controls of the same names (right:a, right:b) that mean other buttons, so a mapping kept from the Frame's table must not reach it: a game read through
     * its Touch table would have its A and B sent to the left X and Y, and the device's A and B would reach nothing. A mapping nobody customised sends nothing.
     */
    fun layerConfig(): String = when {
        !translated -> ""
        hasOwnLinks -> ControllerLayout.encode(overrides)
        else -> ControllerLayout.encode(listedLinks().entries.associate { (source, targets) -> source.key to ControllerLayout.encodeTargets(targets) })
    }

    /** Where [source] goes now. */
    fun targetsFor(source: ControlRef): List<ControlRef> = allocation()[source].orEmpty()

    /** The device controls that now take more than one control of the game. */
    fun sharedTargets(): Map<ControlRef, List<ControlRef>> = ControllerLayout.shared(allocation())
}

/** The controllers the player asks the game to be given. Anything but [AUTO] is the player's own choice and only takes effect at the next start of the game. */
enum class PresentedControllers(val key: String) {
    AUTO("auto"),
    FRAME("frame"),
    TOUCH("touch"),
    ;

    companion object {
        /** An unknown or empty key is automatic. */
        fun of(key: String?): PresentedControllers = entries.firstOrNull { it.key == key } ?: AUTO
    }
}

/** One controller profile the game proposed to the runtime: its OpenXR path and how many controls it binds. */
data class ControllerProfile(val path: String, val bindings: Int) {
    /** What kind of controllers the profile is for, from its path. */
    val kind: Kind
        get() = when {
            path.endsWith("/valve/frame_controller_valve") -> Kind.FRAME
            path.endsWith("/valve/index_controller") -> Kind.INDEX
            path.contains("touch_controller") -> Kind.TOUCH
            path.contains("/bytedance/") -> Kind.PICO
            path.contains("/htc/vive") -> Kind.VIVE
            path.endsWith("/khr/simple_controller") -> Kind.SIMPLE
            path.contains("eye_gaze") -> Kind.GAZE
            else -> Kind.OTHER
        }

    enum class Kind { FRAME, TOUCH, PICO, INDEX, VIVE, SIMPLE, GAZE, OTHER }

    companion object {
        const val MAX_PROFILES = 16
        const val MAX_LENGTH = 200

        /** A profile that can be kept in a record: no separator of the record or of its parts, not empty, not too long, a count that is not negative. */
        fun clean(path: String, bindings: Int): ControllerProfile? {
            val trimmed = path.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_LENGTH || bindings < 0) return null
            if (trimmed.any { it == '|' || it == ',' || it == '=' || it.isISOControl() }) return null
            return ControllerProfile(trimmed, bindings)
        }

        /** The most controls of the table a game is read through that are kept. */
        const val MAX_TABLE_CONTROLS = 40

        /** The path of the profile of the table in use, as it can be kept in a record: it starts with a slash, is not too long and holds none of the record's separators; else empty. */
        fun cleanTable(path: String): String {
            val trimmed = path.trim()
            return if (trimmed.isEmpty() || trimmed[0] != '/' || trimmed.length > MAX_LENGTH || trimmed.any { it == '|' || it == ',' || it == '=' || it.isISOControl() }) "" else trimmed
        }

        /** The controls of the table in use: no repeats, capped. */
        fun cleanTableControls(controls: List<ControlRef>): List<ControlRef> = controls.distinct().take(MAX_TABLE_CONTROLS)

        /** The profiles of a list, cleaned, without repeats and capped. */
        fun cleanAll(profiles: List<ControllerProfile>): List<ControllerProfile> =
            profiles.mapNotNull { clean(it.path, it.bindings) }.distinctBy { it.path }.take(MAX_PROFILES)

        /**
         * One entry as the hook sends it: the path, then the number of controls after a space, a colon, an equal sign, a comma or a semicolon
         * (`/interaction_profiles/x/y:33`). An entry with no number counts no controls; a malformed one (empty, with `|`) is dropped.
         */
        fun parseEntry(entry: String): ControllerProfile? {
            val text = entry.trim()
            val match = ENTRY.matchEntire(text)
            return if (match != null) clean(match.groupValues[1], match.groupValues[2].toIntOrNull() ?: return null) else clean(text, 0)
        }

        private val ENTRY = Regex("""(.+?)[ :=,;]\s*(\d+)""")
    }
}
