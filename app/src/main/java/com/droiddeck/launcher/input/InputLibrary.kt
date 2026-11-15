package com.droiddeck.launcher.input

import java.security.MessageDigest
import java.util.UUID

private const val MAX_INPUT_GAME_KEY_LENGTH = 128

/** Keep existing keys intact; long ad-hoc launch paths have no stable short game ID. */
internal fun boundedInputGameKey(key: String): String {
    if (key.length <= MAX_INPUT_GAME_KEY_LENGTH || !key.startsWith("program:")) return key
    val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
    return "program-sha256:" + digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

enum class InputLayoutTemplate { CUSTOM, OVERLAY, DECK, TRACKPAD }

enum class InputLayoutScreen { MAIN, SECONDARY, BOTH;
    fun supports(role: InputRole) = role != InputRole.PHYSICAL && (this == BOTH ||
        if (role == InputRole.PRIMARY) this == MAIN else this == SECONDARY)
}

data class InputSurfaceStyle(val tint: Int? = ControllerPrefs.STEAM_BLUE, val opacity: Int = 100, val hidden: Set<InputCommand> = emptySet()) {
    fun hides(element: InputSurfaceElement) = element.quickButton?.let { it in hidden } == true
    fun shown(elements: List<InputSurfaceElement>) = if (hidden.isEmpty()) elements else elements.filterNot(::hides)
}

data class SavedInputLayout(
    val id: String, val name: String, val elements: List<InputSurfaceElement> = emptyList(),
    val template: InputLayoutTemplate = InputLayoutTemplate.CUSTOM,
    val style: InputSurfaceStyle = InputSurfaceStyle(),
    val screen: InputLayoutScreen = InputLayoutScreen.BOTH,
    val aspect: Float = 0f,
    val origin: String? = null,
    val scale: Float = 1f,
    val rotated: List<InputSurfaceElement> = emptyList(),
    val rotatedAspect: Float = 0f,
    val rotatedScale: Float = 1f,
    val frameWidth: Int = 0,
    val frameHeight: Int = 0,
) {
    val editable get() = template == InputLayoutTemplate.CUSTOM
    val overlay get() = (origin ?: id).let { it == InputLibraries.OVERLAY || it.startsWith("migrated.layout.") }
    val quickButtons get() = QUICK_BUTTONS.filter { button -> elements.any { it.quickButton == button } }
    fun withQuickButton(button: InputCommand, shown: Boolean) =
        copy(style = style.copy(hidden = if (shown) style.hidden - button else style.hidden + button))
    fun derived(id: String, name: String) = copy(id = id, name = name, origin = origin ?: this.id)
    val adaptiveSticks get() = elements.filter { it.kind == InputElementKind.STICK }.takeIf { editable && it.isNotEmpty() }?.all { it.adaptiveStick }
    fun supports(role: InputRole) = screen.supports(role) && when (template) {
        InputLayoutTemplate.OVERLAY -> role == InputRole.PRIMARY
        InputLayoutTemplate.DECK, InputLayoutTemplate.TRACKPAD -> role == InputRole.SECONDARY
        InputLayoutTemplate.CUSTOM -> true
    }
}

data class SavedInputBindings(
    val id: String, val name: String, val physical: Boolean,
    val layoutId: String? = null,
    val controls: Map<InputControl, InputAction> = emptyMap(),
    val elements: Map<String, InputAction> = emptyMap(),
    val keys: List<PhysicalInputBinding> = emptyList(),
    val clicks: Map<String, InputAction> = emptyMap(),
    val holds: Map<String, InputAction> = emptyMap(),
    val doubles: Map<String, InputAction> = emptyMap(),
) {
    fun compatible(layout: SavedInputLayout?) = if (physical) layout == null
        else layout != null && if (layout.editable) layoutId == layout.id else layoutId == null

    fun action(element: InputSurfaceElement) = elements[element.id]
        ?: if (element.id == "legacy:${element.control.id}") controls[element.control] ?: InputAction.Native()
        else InputAction.Disabled

    fun clickAction(element: InputSurfaceElement) = clicks[element.id]
        ?: defaultElementClick(element, action(element)) { controls[it] ?: InputAction.Native() }

    fun holdAction(element: InputSurfaceElement) = holds[element.id] ?: InputAction.Disabled
    fun doubleAction(element: InputSurfaceElement) = doubles[element.id] ?: InputAction.Disabled
}

data class InputSelection(
    val profile: String = InputProfiles.AUTO, val parts: Map<InputRole, String> = emptyMap(), val profileSelected: Boolean = false,
)

data class InputPart(val bindings: String, val layout: String? = null)

data class SavedInputProfile(val id: String, val name: String, val base: String, val parts: Map<InputRole, InputPart>) {
    fun binding(role: InputRole) = parts.getValue(role).bindings
}

/**
 * One game's own controls: a profile it always uses, the button actions it sets on top of whatever bindings it would otherwise
 * use, on-screen parts copied for it alone, and its own stick dead zone.
 */
data class GameInput(val name: String, val profile: String? = null, val parts: Map<InputRole, InputPart> = emptyMap(),
    val deadZone: Int? = null, val controls: Map<InputControl, InputAction> = emptyMap()) {
    val empty get() = profile == null && parts.isEmpty() && deadZone == null && controls.isEmpty()
}

data class InputLibrary(
    val profiles: List<SavedInputProfile>, val layouts: List<SavedInputLayout>, val bindings: List<SavedInputBindings>,
    val selected: String = InputProfiles.AUTO,
    val steam: String = InputProfile.GAME, val desktop: String = InputProfile.DESKTOP,
    val selections: Map<String, InputSelection> = emptyMap(),
    val games: Map<String, GameInput> = emptyMap(),
) {
    fun profile(id: String) = profiles.first { it.id == id }
    fun preset(id: String) = bindings.first { it.id == id }
    fun layout(profile: String, role: InputRole) = profiles.firstOrNull { it.id == profile }?.parts?.get(role)?.layout
        ?.let { id -> layouts.firstOrNull { it.id == id } }
    private fun mode(isDesktop: Boolean) = if (isDesktop) InputProfile.DESKTOP else InputProfile.GAME
    fun selection(isDesktop: Boolean) = selections[mode(isDesktop)] ?: InputSelection(selected)
    fun defaultId(isDesktop: Boolean) = if (isDesktop) desktop else steam
    fun activeId(isDesktop: Boolean, game: String? = null): String {
        games[game]?.profile?.let { return it }
        val id = selection(isDesktop).profile
        return if (id == InputProfiles.AUTO) defaultId(isDesktop) else id
    }
    fun selectProfile(isDesktop: Boolean, id: String) = copy(selections = selections + (mode(isDesktop) to InputSelection(id, profileSelected = true)))
    fun selectPart(isDesktop: Boolean, role: InputRole, bindingsId: String): InputLibrary {
        require(!isGameOwnedBindings(bindingsId)) { "Game-owned mappings cannot be used as shared mappings" }
        val previous = selection(isDesktop)
        return copy(selections = selections + (mode(isDesktop) to previous.copy(parts = previous.parts + (role to bindingsId))))
    }
    /** Whether the mode's picked parts differ from its profile; older migrations left picks that name the profile's own parts. */
    fun mixed(isDesktop: Boolean): Boolean {
        val profile = profile(activeId(isDesktop))
        return selection(isDesktop).parts.keys.any { activePart(isDesktop, it) != profile.parts.getValue(it) }
    }
    fun activePart(isDesktop: Boolean, role: InputRole, game: String? = null): InputPart {
        games[game]?.parts?.get(role)?.let { return it }
        val binding = selection(isDesktop).parts[role]?.takeIf { games[game]?.profile == null }?.let(::preset)
        return if (binding != null) InputPart(binding.id, binding.layoutId) else profile(activeId(isDesktop, game)).parts.getValue(role)
    }
    /** The part the game would use without its own copy, including the live shared mix when unpinned. */
    fun inheritedGamePart(isDesktop: Boolean, role: InputRole, game: String): InputPart {
        val current = games[game] ?: return activePart(isDesktop, role)
        return copy(games = games + (game to current.copy(parts = current.parts - role))).activePart(isDesktop, role, game)
    }

    /** The bindings [role] uses, with [game]'s own button actions on top for the physical controller. */
    fun activeBindings(isDesktop: Boolean, role: InputRole, game: String? = null): SavedInputBindings {
        val preset = preset(activePart(isDesktop, role, game).bindings)
        val own = games[game]?.controls.orEmpty()
        return if (role != InputRole.PHYSICAL || own.isEmpty()) preset else preset.copy(controls = preset.controls + own)
    }
    fun activeLayout(isDesktop: Boolean, role: InputRole, game: String? = null) =
        activePart(isDesktop, role, game).layout?.let { id -> layouts.first { it.id == id } }
    fun panelPart(isDesktop: Boolean, panel: String?, game: String? = null): InputPart =
        panel?.let { id -> bindings.firstOrNull { it.id == id } }?.let { InputPart(it.id, it.layoutId) } ?: activePart(isDesktop, InputRole.SECONDARY, game)
    fun panelLayout(isDesktop: Boolean, panel: String?, game: String? = null) =
        panelPart(isDesktop, panel, game).layout?.let { id -> layouts.firstOrNull { it.id == id } }
    fun compileActive(isDesktop: Boolean, panel: String? = null, game: String? = null): InputProfile = compileParts(activeId(isDesktop, game), InputRole.entries.associateWith {
        if (it == InputRole.SECONDARY) preset(panelPart(isDesktop, panel, game).bindings) else activeBindings(isDesktop, it, game)
    })
    fun compileStock(isDesktop: Boolean, panel: String? = null, game: String? = null): InputProfile {
        val defaults = InputProfile.defaults(profile(activeId(isDesktop, game)).base)
        val stock = InputStockLayouts.presets(InputStockLayouts.layouts())
        return compileParts(defaults.id, InputRole.entries.associateWith { role ->
            val part = if (role == InputRole.SECONDARY) panelPart(isDesktop, panel, game) else activePart(isDesktop, role, game)
            val origin = layouts.firstOrNull { it.id == part.layout }?.origin ?: part.layout
            stock.firstOrNull { it.id == part.bindings || (origin != null && it.layoutId == origin) }
                ?: SavedInputBindings(part.bindings, "", role == InputRole.PHYSICAL, part.layout, defaults.bindings[role].orEmpty())
        })
    }

    fun saveSelection(isDesktop: Boolean, name: String, id: String = newInputId()): InputLibrary {
        val current = profile(activeId(isDesktop))
        var result = withProfile(SavedInputProfile(id, inputName(name), current.base, InputRole.entries.associateWith { activePart(isDesktop, it) }))
        for (role in InputRole.entries) result = result.usePart(id, role, id, shared = false)
        return result.selectProfile(isDesktop, id)
    }


    fun compile(id: String): InputProfile {
        val profile = profile(id)
        val parts = InputRole.entries.associateWith { preset(profile.binding(it)) }
        return compileParts(id, parts)
    }

    private fun compileParts(id: String, parts: Map<InputRole, SavedInputBindings>): InputProfile {
        return InputProfile(id, parts.mapValues { it.value.controls }.filterValues { it.isNotEmpty() },
            parts.getValue(InputRole.PHYSICAL).keys,
            parts.mapValues { it.value.elements }.filterValues { it.isNotEmpty() },
            parts.mapValues { it.value.clicks }.filterValues { it.isNotEmpty() },
            parts.mapValues { it.value.holds }.filterValues { it.isNotEmpty() },
            parts.mapValues { it.value.doubles }.filterValues { it.isNotEmpty() })
    }

    fun isGameOwnedBindings(id: String) = games.values.any { game -> game.parts.values.any { it.bindings == id } }
    fun usersOfBindings(id: String) = profiles.filter { p -> p.parts.values.any { it.bindings == id } }
    fun selectedBindings(id: String) = selections.values.any { id in it.parts.values } || games.values.any { g -> g.parts.values.any { it.bindings == id } }
    fun usersOfLayout(id: String) = profiles.filter { p -> p.parts.values.any { it.layout == id } }
    /** Game-owned editable copies are not reusable shared defaults; built-in layouts can still be used by both. */
    fun isGameOwnedLayout(id: String) = layouts.any { it.id == id && it.editable } && gamesUsingLayout(id)

    fun sharedLayouts(role: InputRole): List<SavedInputLayout> {
        val gameLayouts = games.values.flatMap { it.parts.values }.mapNotNull { it.layout }.toSet()
        return layouts.filter { it.supports(role) && !(it.editable && it.id in gameLayouts) }
    }

    private fun gamesUsingLayout(id: String) = games.values.any { g -> g.parts.values.any { it.layout == id } }

    /** Gives [game] its own copy of the on-screen part it uses for [role], so edits made for it leave the profile alone. */
    fun withGamePart(isDesktop: Boolean, game: String, name: String, role: InputRole,
        bindingsId: String = newInputId(), layoutId: String = newInputId()): InputLibrary {
        require(role != InputRole.PHYSICAL)
        val current = games[game] ?: GameInput(inputName(name))
        if (role in current.parts) return this
        val source = activePart(isDesktop, role, game)
        val label = (current.name + " / " + role.name.lowercase()).take(80)
        val sourceLayout = source.layout?.let { id -> layouts.first { it.id == id } }
        val copiedLayout = sourceLayout?.takeIf { it.editable }?.derived(layoutId, label)
        val copied = preset(source.bindings).copy(id = bindingsId, name = label, layoutId = copiedLayout?.id ?: preset(source.bindings).layoutId)
        val part = InputPart(copied.id, copiedLayout?.id ?: source.layout)
        return (if (copiedLayout == null) this else withLayout(copiedLayout)).withPreset(copied)
            .copy(games = games + (game to current.copy(parts = current.parts + (role to part))))
    }

    /**
     * Sets what [control] does in [game] alone. An action equal to the one the game would otherwise use drops the override,
     * so the control follows the shared bindings again.
     */
    fun withGameControl(isDesktop: Boolean, game: String, name: String, control: InputControl, action: InputAction): InputLibrary {
        require(action.validFor(control))
        val current = games[game] ?: GameInput(inputName(name))
        val base = preset(activePart(isDesktop, InputRole.PHYSICAL, game).bindings).controls[control] ?: InputAction.Native()
        return withGame(game, current.copy(controls = if (action == base) current.controls - control else current.controls + (control to action)))
    }

    /** Sets [game]'s own stick dead zone, or with null lets it follow the global one. */
    fun withGameDeadZone(game: String, name: String, percent: Int?): InputLibrary {
        require(percent == null || percent in ControllerPrefs.deadZones)
        return withGame(game, (games[game] ?: GameInput(inputName(name))).copy(deadZone = percent))
    }

    fun withGameProfile(game: String, name: String, profile: String?): InputLibrary {
        require(profile == null || profiles.any { it.id == profile })
        return withGame(game, (games[game] ?: GameInput(inputName(name))).copy(profile = profile))
    }

    private fun withGame(key: String, game: GameInput) = copy(games = if (game.empty) games - key else games + (key to game))

    /** Drops [game]'s own controls (its button overrides, one on-screen part, or all of them) and the copies nothing else uses. */
    fun resetGame(game: String, role: InputRole? = null): InputLibrary {
        val current = games[game] ?: return this
        val dropped = if (role == null) current.parts.values.toList() else listOfNotNull(current.parts[role])
        val remaining = when (role) {
            null -> GameInput(current.name)
            InputRole.PHYSICAL -> current.copy(controls = emptyMap())
            else -> current.copy(parts = current.parts - role)
        }
        return withGame(game, remaining).dropUnused(dropped)
    }

    private fun dropUnused(parts: List<InputPart>): InputLibrary {
        var result = this
        for (part in parts) {
            if (result.usersOfBindings(part.bindings).isEmpty() && !result.selectedBindings(part.bindings))
                result = result.copy(bindings = result.bindings.filterNot { it.id == part.bindings })
            val layout = part.layout ?: continue
            if (result.usersOfLayout(layout).isEmpty() && !result.gamesUsingLayout(layout) && result.layouts.first { it.id == layout }.editable &&
                result.bindings.none { it.layoutId == layout })
                result = result.copy(layouts = result.layouts.filterNot { it.id == layout })
        }
        return result
    }

    /**
     * Turns each game's copied button bindings (libraries before version 19) into the actions it sets differently from the
     * bindings it would otherwise use in game mode, and drops the copies.
     */
    internal fun withGameControlOverrides(): InputLibrary {
        var result = this
        for ((key, game) in games) {
            val part = game.parts[InputRole.PHYSICAL] ?: continue
            val stripped = result.copy(games = result.games + (key to game.copy(parts = game.parts - InputRole.PHYSICAL)))
            val mine = preset(part.bindings).controls
            val base = stripped.preset(stripped.activePart(false, InputRole.PHYSICAL, key).bindings).controls
            val controls = (mine.keys + base.keys).filter { (mine[it] ?: InputAction.Native()) != (base[it] ?: InputAction.Native()) }
                .associateWith { mine[it] ?: InputAction.Native() }
            result = stripped.withGame(key, stripped.games.getValue(key).copy(controls = controls)).dropUnused(listOf(part))
        }
        return result
    }

    /** How many controls [game] sets for itself: one per button override, and per element its on-screen copies change. */
    fun gameChanges(isDesktop: Boolean, game: String, only: InputRole? = null): Int {
        val current = games[game] ?: return 0
        val buttons = if (only == null || only == InputRole.PHYSICAL) current.controls.size else 0
        return buttons + current.parts.entries.filter { only == null || it.key == only }.sumOf { (role, part) ->
            val base = inheritedGamePart(isDesktop, role, game)
            val mine = preset(part.bindings)
            val theirs = preset(base.bindings)
            val controls = (mine.controls.keys + theirs.controls.keys).count { (mine.controls[it] ?: InputAction.Native()) != (theirs.controls[it] ?: InputAction.Native()) }
            val keys = (mine.keys.toSet() - theirs.keys.toSet()).size + (theirs.keys.toSet() - mine.keys.toSet()).size
            val layout = part.layout?.let { id -> layouts.firstOrNull { it.id == id } }
            val baseLayout = base.layout?.let { id -> layouts.firstOrNull { it.id == id } }
            val elements = layout?.elements.orEmpty().count { e ->
                val before = baseLayout?.elements?.firstOrNull { it.id == e.id }
                before == null || before != e || mine.action(e) != theirs.action(e) || (e.hasClick && mine.clickAction(e) != theirs.clickAction(e))
            } + if (layout == null) 0 else baseLayout?.elements.orEmpty().count { e -> layout.elements.none { it.id == e.id } }
            val styled = if (layout != null && layout.id != baseLayout?.id && (baseLayout == null || layout.style != baseLayout.style ||
                layout.scale != baseLayout.scale || layout.aspect != baseLayout.aspect || layout.rotated != baseLayout.rotated ||
                layout.rotatedAspect != baseLayout.rotatedAspect || layout.rotatedScale != baseLayout.rotatedScale)) 1 else 0
            controls + keys + styled + if (layout?.id == baseLayout?.id) 0 else elements
        }
    }
    fun withProfile(value: SavedInputProfile) = copy(profiles = profiles.filterNot { it.id == value.id } + value)
    fun withPreset(value: SavedInputBindings) = copy(bindings = bindings.filterNot { it.id == value.id } + value)
    fun withLayout(value: SavedInputLayout) = copy(layouts = layouts.filterNot { it.id == value.id } + value,
        bindings = bindings.map { preset -> if (preset.layoutId != value.id) preset else preset.copy(
            elements = preset.elements.filter { (id, action) -> value.elements.any { it.id == id && action.validFor(it) } },
            clicks = preset.clicks.filter { (id, action) -> value.elements.any { it.id == id && it.hasClick && action.validForClick() } },
            holds = preset.holds.filter { (id, action) -> value.elements.any { it.id == id && it.hasHold && action.validFor(it) } },
            doubles = preset.doubles.filter { (id, action) -> value.elements.any { it.id == id && it.hasHold && action.validFor(it) } }) })

    fun duplicateProfile(id: String, name: String, newId: String = newInputId(), sharePhysical: Boolean = false): InputLibrary {
        require(profiles.size < 64)
        var result = withProfile(profile(id).copy(id = newId, name = inputName(name)))
        for (role in InputRole.entries) result = result.usePart(newId, role, id, shared = sharePhysical && role == InputRole.PHYSICAL)
        return result
    }

    fun usePart(profileId: String, role: InputRole, sourceId: String, shared: Boolean): InputLibrary {
        val target = profile(profileId)
        val source = profile(sourceId).parts.getValue(role)
        if (shared) return withProfile(target.copy(parts = target.parts + (role to source)))
        val sourceLayout = layout(sourceId, role)
        val name = (target.name + " / " + role.name.lowercase()).take(80)
        val copiedLayout = sourceLayout?.takeIf { it.editable }?.derived(newInputId(), name)
        val copiedBindings = preset(source.bindings).copy(id = newInputId(), name = name,
            layoutId = copiedLayout?.id ?: preset(source.bindings).layoutId)
        return (if (copiedLayout == null) this else withLayout(copiedLayout)).withPreset(copiedBindings)
            .withProfile(target.copy(parts = target.parts + (role to InputPart(copiedBindings.id, copiedLayout?.id ?: source.layout))))
    }

    fun useLayout(profileId: String, role: InputRole, layoutId: String, shared: Boolean): InputLibrary {
        require(!isGameOwnedLayout(layoutId)) { "A game-owned layout cannot be used as a shared layout" }
        val source = layouts.first { it.id == layoutId }
        require(source.supports(role))
        val target = profile(profileId)
        val layout = if (shared || !source.editable) source else source.derived(newInputId(), (target.name + " / " + source.name).take(80))
        val previous = preset(target.binding(role))
        val actions = if (previous.compatible(source)) previous else bindings.firstOrNull { it.compatible(source) } ?: SavedInputBindings(newInputId(), target.name, false,
            controls = if (source.editable) emptyMap() else InputProfile.defaults(target.base).bindings[role].orEmpty(),
            elements = if (source.editable) source.elements.associate { it.id to InputAction.Disabled } else emptyMap())
        val copied = actions.copy(id = newInputId(), name = (target.name + " / " + role.name.lowercase()).take(80),
            layoutId = layout.id.takeIf { layout.editable })
        return withLayout(layout).withPreset(copied)
            .withProfile(target.copy(parts = target.parts + (role to InputPart(copied.id, layout.id))))
    }

    fun copyBindings(id: String, name: String, profileId: String? = null, role: InputRole? = null, newId: String = newInputId()): InputLibrary {
        require(bindings.size < 512)
        var result = withPreset(preset(id).copy(id = newId, name = inputName(name)))
        if (profileId != null && role != null) result = result.chooseBindings(profileId, role, newId)
        return result
    }

    fun chooseBindings(profileId: String, role: InputRole, id: String): InputLibrary {
        require(!isGameOwnedBindings(id)) { "Game-owned mappings cannot be used as shared mappings" }
        val profile = profile(profileId)
        require(preset(id).compatible(layout(profileId, role)))
        return withProfile(profile.copy(parts = profile.parts + (role to profile.parts.getValue(role).copy(bindings = id))))
    }

    fun chooseLayout(profileId: String, role: InputRole, id: String): InputLibrary {
        require(!isGameOwnedLayout(id)) { "A game-owned layout cannot be used as a shared layout" }
        val layout = layouts.first { it.id == id }
        require(layout.supports(role))
        val profile = profile(profileId)
        val previous = preset(profile.binding(role))
        val compatible = bindings.firstOrNull { it.id == previous.id && it.compatible(layout) }
            ?: bindings.firstOrNull { it.compatible(layout) }
            ?: SavedInputBindings(newInputId(), layout.name, false, if (layout.editable) layout.id else null)
        return withPreset(compatible).withProfile(profile.copy(parts = profile.parts + (role to InputPart(compatible.id, id))))
    }

    fun copyLayout(id: String, name: String, newId: String = newInputId()): InputLibrary {
        val source = layouts.first { it.id == id }
        require(source.editable)
        return withLayout(source.derived(newId, inputName(name)))
    }

    fun removeProfile(id: String): InputLibrary {
        require(id != InputProfile.GAME && id != InputProfile.DESKTOP)
        return copy(profiles = profiles.filterNot { it.id == id }, selected = selected.takeUnless { it == id } ?: InputProfiles.AUTO,
            steam = steam.takeUnless { it == id } ?: InputProfile.GAME, desktop = desktop.takeUnless { it == id } ?: InputProfile.DESKTOP,
            selections = selections.mapValues { (_, selection) -> if (selection.profile == id) selection.copy(profile = InputProfiles.AUTO) else selection },
            games = games.mapValues { (_, game) -> if (game.profile == id) game.copy(profile = null) else game }.filterValues { !it.empty })
    }

    fun removeLayout(id: String): InputLibrary {
        require(usersOfLayout(id).isEmpty() && !gamesUsingLayout(id) && bindings.none { it.layoutId == id && selectedBindings(it.id) } && layouts.first { it.id == id }.editable)
        return copy(layouts = layouts.filterNot { it.id == id }, bindings = bindings.filterNot { it.layoutId == id })
    }

    fun removeBindings(id: String): InputLibrary {
        require(usersOfBindings(id).isEmpty() && !selectedBindings(id))
        return copy(bindings = bindings.filterNot { it.id == id })
    }

    fun resetProfile(id: String): InputLibrary {
        val p = profile(id)
        var result = this
        val defaults = InputProfile.defaults(p.base)
        val parts = p.parts.mapValues { (role, part) ->
            val previous = preset(part.bindings)
            val isPrivate = usersOfBindings(part.bindings).all { it.id == id }
            val preset = SavedInputBindings(if (isPrivate) previous.id else newInputId(),
                if (isPrivate) previous.name else (p.name + " / " + role.name.lowercase()).take(80), role == InputRole.PHYSICAL,
                part.layout?.takeIf { layout(id, role)?.editable == true }, defaults.bindings[role].orEmpty(),
                elements = (layout(id, role)?.let { InputStockLayouts.actions(it) } ?: emptyMap()) + layout(id, role)?.elements.orEmpty().filter { it.id == "builtin:keyboard" }
                    .associate { it.id to InputAction.Command(InputCommand.KEYBOARD) })
            result = result.withPreset(preset)
            part.copy(bindings = preset.id)
        }
        return result.withProfile(p.copy(parts = parts))
    }

    fun validate(): InputLibrary {
        require(profiles.size in 2..64 && layouts.size in 3..256 && bindings.size in 1..512)
        fun unique(ids: List<String>) { require(ids.all { it.isNotBlank() && it.length <= 128 } && ids.distinct().size == ids.size) }
        unique(profiles.map { it.id }); unique(layouts.map { it.id }); unique(bindings.map { it.id })
        require(profiles.any { it.id == InputProfile.GAME } && profiles.any { it.id == InputProfile.DESKTOP })
        require(selected == InputProfiles.AUTO || profiles.any { it.id == selected })
        require(profiles.any { it.id == steam } && profiles.any { it.id == desktop })
        for (layout in layouts) {
            require(layout.style.opacity in 1..100 && layout.style.hidden.all { it in QUICK_BUTTONS })
            require(layout.aspect == 0f || layout.aspect.isFinite() && layout.aspect in .05f..20f)
            require(layout.rotated.isEmpty() || layout.rotatedAspect.isFinite() && layout.rotatedAspect in .05f..20f && layout.rotatedScale.isFinite() && layout.rotatedScale in .5f..2f)
            require(layout.rotated.size <= 64 && layout.rotated.all { r -> listOf(r.x, r.y, r.width, r.height).all { it.isFinite() } &&
                (!r.turbo || r.kind == InputElementKind.BUTTON || r.kind == InputElementKind.TRIGGER) })
            require(layout.scale.isFinite() && layout.scale in .5f..2f)
            inputName(layout.name); require(layout.elements.size <= 64); unique(layout.elements.map { it.id })
            for (e in layout.elements) {
                inputName(e.name)
                require(e.icon == 0 || InputButtonIcons.has(e.icon))
                require(e.image.isEmpty() || e.image.matches(Regex("[A-Za-z0-9_.-]{1,128}")) && e.image != "." && e.image != "..")
                require(e.opacity.isFinite() && e.opacity in 0.01f..1f)
                require(!e.toggle && !e.turbo || e.kind == InputElementKind.BUTTON || e.kind == InputElementKind.TRIGGER)
                require(listOf(e.x, e.y, e.width, e.height).all { it.isFinite() })
                require(e == e.bounded())
                require(if (e.id.startsWith("legacy:")) e.id == "legacy:${e.control.id}" && e.kind == InputElementKind.from(e.control)
                    else e.control == e.kind.control)
                require(!e.repeat || e.hasHold && !e.toggle)
            }
        }
        for (preset in bindings) {
            inputName(preset.name)
            require(preset.controls.all { (c, a) -> a.validFor(c) })
                require(preset.elements.size <= 64 && preset.keys.size <= 64 && preset.clicks.size <= 64 && preset.holds.size <= 64 && preset.doubles.size <= 64)
            require(preset.keys.map { listOf(it.key.device, it.key.keyCode, it.key.scanCode, it.part?.name) }.distinct().size == preset.keys.size)
            require(preset.physical || preset.keys.isEmpty())
            val layout = preset.layoutId?.let { id -> layouts.first { it.id == id } }
            require(!preset.physical || layout == null && preset.elements.isEmpty() && preset.clicks.isEmpty() &&
                preset.holds.isEmpty() && preset.doubles.isEmpty())
            require(preset.elements.all { (id, action) -> layout?.elements?.firstOrNull { it.id == id }?.let { action.validFor(it) } == true })
            require(preset.clicks.all { (id, action) -> layout?.elements?.any { it.id == id && it.hasClick } == true && action.validForClick() })
            require(preset.holds.all { (id, action) -> layout?.elements?.firstOrNull { it.id == id }?.let { action.validFor(it) && it.hasHold } == true && action.validForTap() })
            require(preset.doubles.all { (id, action) -> layout?.elements?.firstOrNull { it.id == id }?.let { action.validFor(it) && it.hasHold } == true && action.validForTap() })
            require(preset.holds.keys.intersect(preset.doubles.keys).isEmpty())
            require(preset.keys.all { it.key.device.isNotBlank() && it.key.keyCode >= 0 && it.key.scanCode >= 0 &&
                (!it.repeat || it.part == null) &&
                (it.part == null || (it.action !is InputAction.Native && it.action.validForTap())) &&
                it.action.validFor(InputControl.A) && (it.action !is InputAction.Native || it.action.target == null) })
        }
        require(selections.keys.all { it == InputProfile.GAME || it == InputProfile.DESKTOP })
        for (selection in selections.values) {
            require(selection.profile == InputProfiles.AUTO || profiles.any { it.id == selection.profile })
            for ((role, id) in selection.parts) {
                val binding = preset(id)
                require(binding.physical == (role == InputRole.PHYSICAL))
                val layout = binding.layoutId?.let { lid -> layouts.first { it.id == lid } }
                require(binding.compatible(layout) && (layout == null || layout.supports(role)))
            }
        }
        require(games.size <= 512)
        for ((key, game) in games) {
            require(key.isNotBlank() && key.length <= MAX_INPUT_GAME_KEY_LENGTH)
            inputName(game.name)
            require(game.profile == null || profiles.any { it.id == game.profile })
            require(!game.empty && InputRole.PHYSICAL !in game.parts && game.controls.all { (c, a) -> a.validFor(c) } &&
                (game.deadZone == null || game.deadZone in ControllerPrefs.deadZones))
            for ((role, part) in game.parts) {
                val binding = preset(part.bindings)
                require(binding.physical == (role == InputRole.PHYSICAL))
                val layout = part.layout?.let { id -> layouts.first { it.id == id } }
                require(if (role == InputRole.PHYSICAL) layout == null else layout?.supports(role) == true)
                require(binding.compatible(layout))
            }
        }
        for (p in profiles) {
            inputName(p.name); require(p.base == InputProfile.GAME || p.base == InputProfile.DESKTOP)
            require(p.parts.keys == InputRole.entries.toSet())
            for ((role, part) in p.parts) {
                val layout = part.layout?.let { id -> layouts.first { it.id == id } }
                require(if (role == InputRole.PHYSICAL) layout == null else layout?.supports(role) == true)
                require(preset(part.bindings).compatible(layout))
            }
        }
        return this
    }
}

internal fun inputName(value: String): String = value.trim().also { require(it.isNotEmpty() && it.length <= 80) }
fun newInputId(): String = UUID.randomUUID().toString()

internal fun InputAction.validFor(element: InputSurfaceElement): Boolean = when {
    this !is InputAction.Native -> validFor(element.control)
    element.id.startsWith("legacy:") && element.kind == InputElementKind.BUTTON && target in setOf(InputControl.L3, InputControl.R3) -> true
    element.id.startsWith("legacy:") -> validFor(element.control)
    element.kind == InputElementKind.DPAD -> target == null
    target == null -> false
    element.kind == InputElementKind.TRACKPAD -> target.isTrackpad
    element.kind == InputElementKind.STICK -> target == InputControl.LS || target == InputControl.RS
    element.kind == InputElementKind.TRIGGER -> target == InputControl.LT || target == InputControl.RT
    else -> target.dimensions == 1 && target != InputControl.LT && target != InputControl.RT
}
