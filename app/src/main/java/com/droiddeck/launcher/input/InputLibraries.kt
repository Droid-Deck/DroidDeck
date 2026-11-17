package com.droiddeck.launcher.input

import android.content.Context
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.view.Display
import com.droiddeck.launcher.session.SessionPrefs
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

object InputLibraries {
    // 15 and 16 belong to the reverted controller redesign; see redesignVersions.
    private const val VERSION = 19
    private val redesignVersions = 15..16
    private const val KIT_DPAD = "kit:dpad"
    private const val KEYBOARD = "builtin:keyboard"
    private const val REDESIGN_BACKUP = "library-before-controller-revert"
    private const val KEY = "library"
    private const val RECOVERY = "library-recovery."
    const val OVERLAY = "builtin.overlay"
    const val DECK = "builtin.deck"
    const val TRACKPAD = "builtin.trackpad"

    private fun prefs(context: Context) = context.getSharedPreferences("input-profiles", Context.MODE_PRIVATE)

    @Synchronized
    fun read(context: Context): InputLibrary {
        val p = prefs(context)
        val raw = p.getString(KEY, null)
        val decoded = raw?.let { decode(it, context) }
        if (raw != null && decoded == null) return scopeLayouts(upgradeStockLayouts(upgradeOverlay(context, migrate(context))))
        var library = decoded ?: scopeLayouts(upgradeStockLayouts(upgradeOverlay(context, migrate(context))))
        val version = raw?.let { JSONObject(it).getInt("version") } ?: 0
        if (version > VERSION) return library
        if (version in redesignVersions && raw != null) {
            val encoded = encode(library)
            if (encoded.length > 2_000_000) return library
            if (!commitWithBackup(p, raw, REDESIGN_BACKUP, encoded)) {
                android.util.Log.e("InputLibraries", "Could not save the restored input library")
                return library
            }
        }
        if (version < 5) library = scopeLayouts(upgradeStockLayouts(upgradeOverlay(context, library)))
        if (version < 11) library = neutralStockLayouts(library)
        if (version < 10) library = restyleGamepads(context, library)
        if (version < 12) library = barStockLayouts(library)
        if (version < 13) library = LegacyScreenKeyMigration.pin(library)
        if (version < 14) library = deckGamepadSurfaces(context, library)
        if (version < 18) library = recordGamepadFrames(context, library)
        if (version < 6 || !p.contains(LegacyScreenKeyMigration.BACKUP)) {
            val legacy = LegacyScreenKeyMigration.snapshot(context)
            if (legacy != null) {
                val migrated = runCatching { LegacyScreenKeyMigration.migrate(context, library, legacy) }.getOrElse {
                    android.util.Log.e("InputLibraries", "Could not migrate screen keys; keeping the original settings", it)
                    return library
                }
                val merged = mergeScreenKeys(migrated, legacy)
                val upgraded = merged ?: migrated
                val encoded = encode(upgraded)
                require(encoded.length <= 2_000_000)
                val edit = p.edit().putString(KEY, encoded).putString(LegacyScreenKeyMigration.BACKUP, legacy)
                if (merged != null) edit.putBoolean(LegacyScreenKeyMigration.MERGED, true)
                if (!edit.commit()) return library
                LegacyScreenKeyMigration.clean(context)
                return upgraded
            }
        }
        val backup = p.getString(LegacyScreenKeyMigration.BACKUP, null)
        if (backup != null && !p.contains(LegacyScreenKeyMigration.MERGED)) {
            val merged = mergeScreenKeys(library, backup)
            if (merged != null) {
                val encoded = encode(merged)
                if (encoded.length <= 2_000_000 && p.edit().putString(KEY, encoded).putBoolean(LegacyScreenKeyMigration.MERGED, true).commit()) library = merged
            }
        }
        if (raw == null || version < VERSION) write(context, library)
        if (p.contains(LegacyScreenKeyMigration.BACKUP)) LegacyScreenKeyMigration.clean(context)
        return library
    }

    private fun mergeScreenKeys(library: InputLibrary, legacy: String): InputLibrary? = runCatching { LegacyScreenKeyMigration.merge(library, legacy) }
        .onFailure { android.util.Log.e("InputLibraries", "Could not show the imported screen keys with the gamepad", it) }.getOrNull()

    fun hasPendingScreenKeyMigration(context: Context) = !prefs(context).contains(LegacyScreenKeyMigration.BACKUP) && LegacyScreenKeyMigration.snapshot(context) != null

    fun hasLibraryRecovery(context: Context) = prefs(context).all.keys.any { it.startsWith(RECOVERY) }

    @Synchronized
    fun update(context: Context, change: (InputLibrary) -> InputLibrary): InputLibrary {
        val p = prefs(context)
        val stored = p.getString(KEY, null)
        val storedVersion = stored?.let { runCatching { JSONObject(it).getInt("version") }.getOrNull() }
        val invalid = stored != null && decode(stored, context) == null
        val updated = change(read(context)).validate()
        val backupKey = when {
            invalid || (storedVersion != null && storedVersion > VERSION) -> RECOVERY + UUID.nameUUIDFromBytes(stored!!.toByteArray(Charsets.UTF_8))
            stored != null && p.getString(KEY, null) == stored && storedVersion != null && storedVersion in redesignVersions -> REDESIGN_BACKUP
            else -> null
        }
        if (backupKey != null) {
            val encoded = encode(updated)
            require(encoded.length <= 2_000_000) { "The input library is too large to save." }
            check(commitWithBackup(p, requireNotNull(stored), backupKey, encoded)) {
                "Could not save the input library and its recovery copy."
            }
        } else write(context, updated)
        return updated
    }

    private fun commitWithBackup(prefs: android.content.SharedPreferences, raw: String, backupKey: String, encoded: String): Boolean {
        val previousBackup = prefs.getString(backupKey, null)
        if (prefs.edit().putString(backupKey, raw).putString(KEY, encoded).commit()) return true
        // SharedPreferences updates its in-memory values even when the disk write fails.
        prefs.edit().putString(KEY, raw).putString(backupKey, previousBackup).apply()
        return false
    }

    private fun write(context: Context, library: InputLibrary) {
        val encoded = encode(library.validate())
        require(encoded.length <= 2_000_000) { "The input library is too large to save." }
        prefs(context).edit().putString(KEY, encoded).apply()
    }

    private fun migrate(context: Context): InputLibrary {
        val profiles = mutableListOf<SavedInputProfile>()
        val stock = InputStockLayouts.layouts()
        val layouts = (listOf(SavedInputLayout(OVERLAY, "Built-in gamepad", template = InputLayoutTemplate.OVERLAY)) + stock).toMutableList()
        val bindings = InputStockLayouts.presets(stock).toMutableList()
        for (id in listOf(InputProfile.GAME, InputProfile.DESKTOP)) {
            val old = InputProfiles.readLegacy(context, id)
            val name = if (id == InputProfile.GAME) "Game" else "Desktop"
            val legacySurface = InputSurfaceLayout.hasLegacy(context, id) ||
                old.bindings[InputRole.SECONDARY] != InputProfile.defaults(id).bindings[InputRole.SECONDARY]
            val layout = if (legacySurface) SavedInputLayout("$id.layout", "$name touch", InputSurfaceLayout.readLegacy(context, id)).also { layouts += it }
                else stock.first { it.id == if (id == InputProfile.DESKTOP) TRACKPAD else DECK }
            val parts = InputRole.entries.associateWith { role ->
                if (role == InputRole.SECONDARY && !legacySurface) {
                    val preset = bindings.first { it.layoutId == layout.id }
                    return@associateWith InputPart(preset.id, layout.id)
                }
                val preset = SavedInputBindings("$id.${role.name.lowercase()}", "$name / ${role.name.lowercase()}",
                    role == InputRole.PHYSICAL, if (role == InputRole.SECONDARY) layout.id else null,
                    old.bindings[role].orEmpty(), keys = if (role == InputRole.PHYSICAL) old.keys else emptyList())
                bindings += preset
                InputPart(preset.id, when (role) { InputRole.PHYSICAL -> null; InputRole.PRIMARY -> OVERLAY; InputRole.SECONDARY -> layout.id })
            }
            profiles += SavedInputProfile(id, name, id, parts)
        }
        val selected = prefs(context).getString("selected", InputProfiles.AUTO)
            ?.takeIf { it == InputProfiles.AUTO || profiles.any { p -> p.id == it } } ?: InputProfiles.AUTO
        return InputLibrary(profiles, layouts, bindings, selected).validate()
    }

    fun setAdaptiveSticks(context: Context, layoutId: String, on: Boolean): Boolean = runCatching {
        update(context) { library ->
            library.copy(layouts = library.layouts.map { layout ->
                if (layout.id != layoutId || !layout.editable) layout
                else {
                    fun updateSticks(elements: List<InputSurfaceElement>) = elements.map {
                        if (it.kind == InputElementKind.STICK) it.copy(floating = on, hideWhenIdle = it.hideStickAtRest, adaptiveCapture = on)
                        else it
                    }
                    layout.copy(elements = updateSticks(layout.elements), rotated = updateSticks(layout.rotated))
                }
            })
        }
    }.onSuccess { ControllerPrefs.setAdaptiveSticks(context, on) }.isSuccess

    fun setQuickButton(context: Context, layoutId: String, button: InputCommand, shown: Boolean): Boolean = runCatching {
        update(context) { library -> library.layouts.firstOrNull { it.id == layoutId && it.editable }?.let { library.withLayout(it.withQuickButton(button, shown)) } ?: library }
    }.isSuccess

    fun defaultPositions(context: Context, library: InputLibrary, layout: SavedInputLayout): Pair<List<InputSurfaceElement>, Float>? {
        val origin = layout.origin ?: layout.id
        InputStockLayouts.layouts().firstOrNull { it.id == origin }?.let { return it.elements to it.aspect }
        if (origin == OVERLAY || origin.startsWith("migrated.layout.")) {
            val (surfaceContext, metrics) = primaryDisplay(context)
            val size = if (origin == OVERLAY) listOf(metrics.widthPixels, metrics.heightPixels)
                else origin.removePrefix("migrated.layout.").split('x').mapNotNull { it.toIntOrNull() }
            return size.takeIf { it.size == 2 && it.all { side -> side > 0 } }?.let { LegacyGamepadLayout(surfaceContext, it[0], it[1]).elements() to it[0].toFloat() / it[1] }
        }
        return library.layouts.firstOrNull { it.id == origin && it.id != layout.id }?.let { it.elements to it.aspect }
    }

    @Suppress("DEPRECATION")
    internal fun primaryDisplay(context: Context): Pair<Context, DisplayMetrics> {
        val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
        val surfaceContext = display?.let(context::createDisplayContext) ?: context
        return surfaceContext to DisplayMetrics().also { if (display != null) display.getRealMetrics(it) else it.setTo(context.resources.displayMetrics) }
    }

    private fun restyleGamepads(context: Context, library: InputLibrary): InputLibrary {
        if (library.layouts.none { it.id == OVERLAY || it.id.startsWith("migrated.layout.") }) return library
        val (surfaceContext, metrics) = primaryDisplay(context)
        return library.copy(layouts = library.layouts.map { layout ->
            val size = when {
                layout.id == OVERLAY -> listOf(metrics.widthPixels, metrics.heightPixels)
                layout.id.startsWith("migrated.layout.") -> layout.id.removePrefix("migrated.layout.").split('x').mapNotNull { it.toIntOrNull() }
                else -> emptyList()
            }
            if (size.size != 2 || size.any { it <= 0 }) layout
            else layout.copy(elements = LegacyGamepadLayout(surfaceContext, size[0], size[1]).restyle(layout.elements),
                frameWidth = layout.frameWidth.takeIf { it > 0 } ?: size[0], frameHeight = layout.frameHeight.takeIf { it > 0 } ?: size[1])
        })
    }

    private fun recordGamepadFrames(context: Context, library: InputLibrary): InputLibrary {
        val metrics = primaryDisplay(context).second
        return library.copy(layouts = library.layouts.map { layout ->
            if (layout.frameWidth > 0 || !layout.overlay) layout
            else OnScreenLayout.generatedSize(context, layout, metrics.widthPixels, metrics.heightPixels)
                ?.let { (w, h) -> layout.copy(frameWidth = w, frameHeight = h) } ?: layout
        })
    }

    private fun upgradeOverlay(context: Context, library: InputLibrary): InputLibrary {
        if (library.layouts.none { it.template == InputLayoutTemplate.OVERLAY }) return library
        val (surfaceContext, metrics) = primaryDisplay(context)
        val settings = ControllerPrefs.read(context)
        val elements = LegacyGamepadLayout(surfaceContext, metrics.widthPixels.coerceAtLeast(1), metrics.heightPixels.coerceAtLeast(1)).elements()
        val style = InputSurfaceStyle(settings.tint, settings.opacity)
        val replacements = library.layouts.filter { it.template == InputLayoutTemplate.OVERLAY }.associate { old ->
            old.id to old.copy(name = "Gamepad", elements = elements, template = InputLayoutTemplate.CUSTOM, style = style,
                aspect = (metrics.widthPixels.coerceAtLeast(1).toFloat() / metrics.heightPixels.coerceAtLeast(1)).coerceIn(.05f, 20f),
                frameWidth = metrics.widthPixels.coerceAtLeast(1), frameHeight = metrics.heightPixels.coerceAtLeast(1))
        }
        var result = library.copy(layouts = library.layouts.map { replacements[it.id] ?: it })
        val migrated = mutableMapOf<Pair<String, String>, String>()
        for (profile in library.profiles) {
            val parts = profile.parts.mapValues { (role, part) ->
                val layout = replacements[part.layout] ?: return@mapValues part
                val key = part.bindings to layout.id
                val id = migrated.getOrPut(key) {
                    val old = library.preset(part.bindings)
                    val newId = migrationBindingId(result, old.id, layout.id)
                    val keyboard = elements.filter { it.id == "builtin:keyboard" }.associate { it.id to InputAction.Command(InputCommand.KEYBOARD) }
                    val clicks = if (settings.stickClick) old.clicks else old.clicks + elements.filter { it.hasClick }.associate { it.id to InputAction.Disabled }
                    result = result.withPreset(old.copy(id = newId, layoutId = layout.id, elements = old.elements + keyboard, clicks = clicks))
                    newId
                }
                part.copy(bindings = id)
            }
            result = result.withProfile(profile.copy(parts = parts))
        }
        val oldBindings = migrated.keys.map { it.first }.toSet()
        result = result.copy(bindings = result.bindings.filter { it.id !in oldBindings || result.usersOfBindings(it.id).isNotEmpty() })
        // Older editor layouts were resolution-specific. Keep each as a selectable saved layout.
        for (key in ControllerPrefs.prefs(context).all.keys.filter { it.startsWith("layout.") }.sorted()) {
            val size = key.removePrefix("layout.").split('x').mapNotNull { it.toIntOrNull() }
            if (size.size != 2 || size.any { it <= 0 } || result.layouts.size >= 128) continue
            if (size[0] == metrics.widthPixels && size[1] == metrics.heightPixels) continue
            val id = "migrated.$key"
            if (result.layouts.none { it.id == id }) result = result.withLayout(SavedInputLayout(id, "Gamepad ${size[0]} × ${size[1]}",
                LegacyGamepadLayout(surfaceContext, size[0], size[1]).elements(), style = style, aspect = (size[0].toFloat() / size[1]).coerceIn(.05f, 20f),
                frameWidth = size[0], frameHeight = size[1]))
        }
        return result.validate()
    }

    private fun neutralStockLayouts(library: InputLibrary): InputLibrary = library.copy(layouts = library.layouts.map { layout ->
        if ((layout.id == DECK || layout.id == TRACKPAD) && layout.style.tint == ControllerPrefs.STEAM_BLUE) layout.copy(style = layout.style.copy(tint = null))
        else layout
    })

    private fun upgradeStockLayouts(library: InputLibrary): InputLibrary {
        val stock = InputStockLayouts.layouts()
        val replacements = library.layouts.filter { it.template == InputLayoutTemplate.DECK || it.template == InputLayoutTemplate.TRACKPAD }
            .associate { old -> old.id to stock.first { it.id == if (old.template == InputLayoutTemplate.DECK) DECK else TRACKPAD }.copy(id = old.id, name = old.name) }
        var result = library.copy(layouts = library.layouts.map { replacements[it.id] ?: it })
        val migrated = mutableMapOf<Pair<String, String>, String>()
        for (profile in library.profiles) {
            val parts = profile.parts.mapValues { (_, part) ->
                val layout = replacements[part.layout] ?: return@mapValues part
                val id = migrated.getOrPut(part.bindings to layout.id) {
                    val old = library.preset(part.bindings)
                    val id = migrationBindingId(result, old.id, layout.id)
                    val original = library.layouts.first { it.id == layout.id }
                    val stockLayout = layout.copy(id = if (original.template == InputLayoutTemplate.TRACKPAD) TRACKPAD else DECK)
                    result = result.withPreset(old.copy(id = id, layoutId = layout.id,
                        elements = InputStockLayouts.actions(stockLayout) + old.elements, clicks = InputStockLayouts.clicks(stockLayout) + old.clicks))
                    id
                }
                part.copy(bindings = id)
            }
            result = result.withProfile(profile.copy(parts = parts))
        }
        val oldBindings = migrated.keys.map { it.first }.toSet()
        result = result.copy(bindings = result.bindings.filter { it.id !in oldBindings || result.usersOfBindings(it.id).isNotEmpty() })
        return addStockLayouts(result)
    }

    private fun addStockLayouts(library: InputLibrary): InputLibrary {
        val stock = InputStockLayouts.layouts()
        var result = library
        for (layout in stock) if (result.layouts.none { it.id == layout.id }) result = result.withLayout(layout)
        for (preset in InputStockLayouts.presets(stock)) if (result.bindings.none { it.id == preset.id }) result = result.withPreset(preset)
        return result.validate()
    }

    private fun barStockLayouts(library: InputLibrary): InputLibrary {
        var result = library
        for (stock in InputStockLayouts.layouts().filter { it.id == DECK || it.id == TRACKPAD }) {
            val saved = result.layouts.firstOrNull { it.id == stock.id } ?: continue
            val (commands, rest) = saved.elements.partition { it.id.startsWith("command:") }
            val untouched = commands.isNotEmpty() && commands.all { it.control == InputControl.A && it.kind == InputElementKind.BUTTON } &&
                rest.size == stock.elements.size && rest.all { e -> stock.elements.any { s -> s.id == e.id && s.copy(y = e.y, height = e.height) == e &&
                    kotlin.math.abs(s.y + s.height - e.y - e.height) < 1e-3f } }
            if (untouched) result = result.withLayout(saved.copy(elements = stock.elements))
        }
        return addStockLayouts(result)
    }

    private fun deckGamepadSurfaces(context: Context, library: InputLibrary): InputLibrary {
        val leftPad = SessionPrefs.gamepadSurface(context, right = false) == SessionPrefs.SURFACE_TRACKPAD
        val rightStick = SessionPrefs.gamepadSurface(context, right = true) == SessionPrefs.SURFACE_STICK
        if (!leftPad && !rightStick) return library
        val saved = library.layouts.firstOrNull { it.id == DeckPanel.GAMEPAD.layout } ?: return library
        if (saved.elements != InputStockLayouts.gamepad(leftPad = false, rightStick = false)) return library
        return library.withLayout(saved.copy(elements = InputStockLayouts.gamepad(leftPad, rightStick))).validate()
    }

    private fun migrationBindingId(library: InputLibrary, binding: String, layout: String): String {
        val seed = JSONArray(listOf(binding, layout)).toString().toByteArray(Charsets.UTF_8)
        val base = "migrated.bindings." + UUID.nameUUIDFromBytes(seed)
        var id = base
        var suffix = 0
        while (library.bindings.any { it.id == id }) id = "$base.${++suffix}"
        return id
    }

    private fun scopeLayouts(library: InputLibrary): InputLibrary = library.copy(layouts = library.layouts.map { layout ->
        val roles = library.profiles.flatMap { p -> p.parts.filterValues { it.layout == layout.id }.keys } +
            library.selections.values.flatMap { s -> s.parts.filterValues { library.preset(it).layoutId == layout.id }.keys }
        val screen = when {
            InputRole.PRIMARY in roles && InputRole.SECONDARY in roles -> InputLayoutScreen.BOTH
            InputRole.PRIMARY in roles -> InputLayoutScreen.MAIN
            InputRole.SECONDARY in roles -> InputLayoutScreen.SECONDARY
            layout.id == OVERLAY || layout.id.startsWith("migrated.layout.") -> InputLayoutScreen.MAIN
            else -> InputLayoutScreen.SECONDARY
        }
        layout.copy(screen = screen)
    })

    private fun encodeElements(list: List<InputSurfaceElement>) = JSONArray().also { elements ->
        for (e in list) elements.put(JSONObject().put("id", e.id).put("kind", e.kind.name)
            .put("control", e.control.id).put("name", e.name).put("x", e.x.toDouble()).put("y", e.y.toDouble())
            .put("width", e.width.toDouble()).put("height", e.height.toDouble()).put("floating", e.floating).put("hideWhenIdle", e.hideWhenIdle).put("mouseGestures", e.mouseGestures).put("toggle", e.toggle).put("icon", e.icon).put("image", e.image)
            .put("elementOpacity", e.opacity.toDouble()).put("buttonShape", e.buttonShape.name).put("buttonStyle", e.buttonStyle.name).put("showLabel", e.showLabel).put("alwaysShown", e.alwaysShown)
            .put("adaptiveCapture", e.adaptiveCapture).put("turbo", e.turbo)
            .put("stickShape", e.stickShape.name).put("dpadWays", e.dpadWays.name).put("dpadStyle", e.dpadStyle.name))
    }

    private fun decodeElements(array: JSONArray) = array.objects(64).map { e ->
        InputSurfaceElement(requireNotNull(InputControl.fromId(e.getString("control"))), e.getDouble("x").toFloat(),
            e.getDouble("y").toFloat(), e.getDouble("width").toFloat(), e.getDouble("height").toFloat(),
            e.getString("id"), InputElementKind.valueOf(e.getString("kind")), e.getString("name"),
            e.optBoolean("floating", true), e.optBoolean("hideWhenIdle", false), e.optBoolean("mouseGestures", false), e.optBoolean("toggle", false), e.optInt("icon", 0), e.optString("image", ""),
            e.optDouble("elementOpacity", 1.0).toFloat(), InputButtonShape.valueOf(e.optString("buttonShape", InputButtonShape.ROUNDED.name)),
            runCatching { InputButtonStyle.valueOf(e.optString("buttonStyle", InputButtonStyle.SOLID.name)) }.getOrDefault(InputButtonStyle.SOLID), e.optBoolean("showLabel", true), e.optBoolean("alwaysShown", false),
            if (e.isNull("adaptiveCapture")) null else e.optBoolean("adaptiveCapture", false), e.optBoolean("turbo", false),
            runCatching { InputStickShape.valueOf(e.optString("stickShape", InputStickShape.STICK.name)) }.getOrDefault(InputStickShape.STICK),
            runCatching { InputDpadWays.valueOf(e.optString("dpadWays", InputDpadWays.EIGHT.name)) }.getOrDefault(InputDpadWays.EIGHT),
            runCatching { InputDpadStyle.valueOf(e.optString("dpadStyle", InputDpadStyle.CROSS.name)) }.getOrDefault(InputDpadStyle.CROSS))
    }

    internal fun encode(library: InputLibrary): String {
        val layouts = JSONArray()
        for (layout in library.layouts) {
            val encoded = JSONObject().put("id", layout.id).put("name", layout.name).put("template", layout.template.name).put("elements", encodeElements(layout.elements))
            if (layout.rotated.isNotEmpty()) encoded.put("rotated", encodeElements(layout.rotated)).put("rotatedAspect", layout.rotatedAspect.toDouble()).put("rotatedScale", layout.rotatedScale.toDouble())
            layouts.put(encoded
                .put("tint", layout.style.tint ?: JSONObject.NULL).put("opacity", layout.style.opacity).put("screen", layout.screen.name).put("aspect", layout.aspect.toDouble()).put("scale", layout.scale.toDouble())
                .put("hidden", JSONArray(layout.style.hidden.map { it.name }.sorted())).put("origin", layout.origin ?: JSONObject.NULL)
                .apply { if (layout.frameWidth > 0 && layout.frameHeight > 0) put("frameWidth", layout.frameWidth).put("frameHeight", layout.frameHeight) })
        }
        val bindings = JSONArray()
        for (b in library.bindings) {
            val controls = JSONObject(); b.controls.forEach { (c, a) -> controls.put(c.id, InputProfiles.encode(a)) }
            val elements = JSONObject(); b.elements.forEach { (id, a) -> elements.put(id, InputProfiles.encode(a)) }
            val clicks = JSONObject(); b.clicks.forEach { (id, a) -> clicks.put(id, InputProfiles.encode(a)) }
            val keys = JSONArray()
            b.keys.forEach { binding -> keys.put(JSONObject().put("device", binding.key.device).put("name", binding.key.name)
                .put("keyCode", binding.key.keyCode).put("scanCode", binding.key.scanCode).put("action", InputProfiles.encode(binding.action))) }
            bindings.put(JSONObject().put("id", b.id).put("name", b.name).put("physical", b.physical)
                .put("layout", b.layoutId).put("controls", controls).put("elements", elements).put("keys", keys).put("clicks", clicks))
        }
        val profiles = JSONArray()
        for (p in library.profiles) {
            val parts = JSONObject()
            p.parts.forEach { (role, part) -> parts.put(role.name, JSONObject().put("bindings", part.bindings).put("layout", part.layout)) }
            profiles.put(JSONObject().put("id", p.id).put("name", p.name).put("base", p.base).put("parts", parts))
        }
        val selections = JSONObject()
        for ((mode, selection) in library.selections) {
            val parts = JSONObject()
            selection.parts.forEach { (role, id) -> parts.put(role.name, id) }
            selections.put(mode, JSONObject().put("profile", selection.profile).put("parts", parts).put("profileSelected", selection.profileSelected))
        }
        val games = JSONObject()
        for ((key, game) in library.games) {
            val parts = JSONObject()
            game.parts.forEach { (role, part) -> parts.put(role.name, JSONObject().put("bindings", part.bindings).put("layout", part.layout)) }
            val controls = JSONObject(); game.controls.forEach { (c, a) -> controls.put(c.id, InputProfiles.encode(a)) }
            games.put(key, JSONObject().put("name", game.name).put("profile", game.profile ?: JSONObject.NULL).put("parts", parts).put("controls", controls)
                .apply { game.deadZone?.let { put("deadZone", it) } })
        }
        return JSONObject().put("selections", selections).put("version", VERSION).put("selected", library.selected).put("steam", library.steam).put("desktop", library.desktop)
            .put("profiles", profiles).put("layouts", layouts).put("bindings", bindings).put("games", games).toString()
    }

    internal fun decode(raw: String, context: Context? = null): InputLibrary? = runCatching {
        require(raw.length <= 2_000_000)
        val doc = JSONObject(raw)
        val version = doc.getInt("version")
        val restore = context != null && version in redesignVersions
        require(version in 2..VERSION || restore || version > VERSION)
        val generated = mutableSetOf<String>()
        val layouts = doc.getJSONArray("layouts").objects(256).map { layout ->
            val stored = decodeElements(layout.getJSONArray("elements"))
            val id = layout.getString("id")
            val origin = layout.optionalString("origin")
            val followsGamepad = restore && !layout.optBoolean("kitless") &&
                (id == OVERLAY || origin == OVERLAY) &&
                stored.none { it.id.startsWith("legacy:") || it.id == KIT_DPAD || it.id == KEYBOARD }
            if (followsGamepad) generated += id
            SavedInputLayout(id, layout.getString("name"), if (restore) stored.map { it.bounded() } else stored, InputLayoutTemplate.valueOf(layout.getString("template")),
                    runCatching { InputStickShape.valueOf(e.optString("stickShape", InputStickShape.STICK.name)) }.getOrDefault(InputStickShape.STICK),
                    runCatching { InputDpadWays.valueOf(e.optString("dpadWays", InputDpadWays.EIGHT.name)) }.getOrDefault(InputDpadWays.EIGHT),
                    runCatching { InputDpadStyle.valueOf(e.optString("dpadStyle", InputDpadStyle.CROSS.name)) }.getOrDefault(InputDpadStyle.CROSS))
            }
            SavedInputLayout(layout.getString("id"), layout.getString("name"), elements, InputLayoutTemplate.valueOf(layout.getString("template")),
>>>>>>> 1b87bc74b (feat(input): outline fill option for on-screen buttons and triggers)
                InputSurfaceStyle(if (!layout.has("tint")) ControllerPrefs.STEAM_BLUE else if (layout.isNull("tint")) null else layout.getInt("tint"), layout.optInt("opacity", 100),
                    layout.optJSONArray("hidden")?.let { hidden -> (0 until hidden.length()).map { InputCommand.valueOf(hidden.getString(it)) }.toSet() }.orEmpty()),
                InputLayoutScreen.valueOf(layout.optString("screen", InputLayoutScreen.BOTH.name)), layout.optDouble("aspect", 0.0).toFloat(), origin,
                    layout.optDouble("scale", 1.0).toFloat(), layout.optJSONArray("rotated")?.let(::decodeElements).orEmpty(),
                    layout.optDouble("rotatedAspect", 0.0).toFloat(), layout.optDouble("rotatedScale", layout.optDouble("scale", 1.0)).toFloat(),
                    layout.optInt("frameWidth", 0).coerceIn(0, 16384), layout.optInt("frameHeight", 0).coerceIn(0, 16384))
        }
        val bindings = doc.getJSONArray("bindings").objects(512).map { b ->
            val controls = b.getJSONObject("controls").actions(28).mapKeys { requireNotNull(InputControl.fromId(it.key)) }
            val keys = b.getJSONArray("keys").objects(64).map { k -> PhysicalInputBinding(
                PhysicalInputKey(k.getString("device"), k.getString("name"), k.getInt("keyCode"), k.getInt("scanCode")),
                requireNotNull(InputProfiles.decode(k.getJSONObject("action")))) }
            SavedInputBindings(b.getString("id"), b.getString("name"), b.getBoolean("physical"), b.optionalString("layout"),
                controls, b.getJSONObject("elements").actions(64), keys, b.optJSONObject("clicks")?.actions(64).orEmpty())
        }
        val profiles = doc.getJSONArray("profiles").objects(64).map { p ->
            val parts = p.getJSONObject("parts")
            SavedInputProfile(p.getString("id"), p.getString("name"), p.getString("base"), InputRole.entries.associateWith { role ->
                val part = parts.getJSONObject(role.name); InputPart(part.getString("bindings"), part.optionalString("layout"))
            })
        }
        val selections = doc.optJSONObject("selections")?.let { saved ->
            require(saved.length() <= 2)
            saved.keys().asSequence().associateWith { mode ->
                val value = saved.getJSONObject(mode)
                val parts = value.getJSONObject("parts")
                require(parts.length() <= InputRole.entries.size)
                val profile = value.getString("profile")
                InputSelection(profile, parts.keys().asSequence().associate { role -> InputRole.valueOf(role) to parts.getString(role) },
                    value.optBoolean("profileSelected", profile != InputProfiles.AUTO || parts.length() == 0))
            }
        }.orEmpty()
        val games = doc.optJSONObject("games")?.let { saved ->
            require(saved.length() <= 512)
            saved.keys().asSequence().associateWith { key ->
                val game = saved.getJSONObject(key)
                val parts = game.getJSONObject("parts")
                GameInput(game.getString("name"), game.optionalString("profile"), parts.keys().asSequence().associate { role ->
                    val part = parts.getJSONObject(role); InputRole.valueOf(role) to InputPart(part.getString("bindings"), part.optionalString("layout"))
                }, if (game.has("deadZone")) game.getInt("deadZone") else null,
                    game.optJSONObject("controls")?.actions(28).orEmpty().mapKeys { requireNotNull(InputControl.fromId(it.key)) })
            }
        }.orEmpty()
        val library = InputLibrary(profiles, layouts, bindings, doc.getString("selected"), doc.getString("steam"), doc.getString("desktop"), selections, games)
            .let { if (version < 19) it.withGameControlOverrides() else it }
        (if (restore) restoreGamepads(requireNotNull(context), library, generated) else library).validate()
    }.getOrNull()

    private fun restoreGamepads(context: Context, library: InputLibrary, generated: Set<String>): InputLibrary {
        val (display, metrics) = primaryDisplay(context)
        val height = metrics.heightPixels.coerceAtLeast(1)
        val layouts = library.layouts.map { layout ->
            if (layout.id !in generated) return@map layout
            val width = if (layout.aspect > 0f) (layout.aspect * height).toInt().coerceAtLeast(1)
                else metrics.widthPixels.coerceAtLeast(1)
            val gamepad = LegacyGamepadLayout(display, width, height, scale = layout.scale).elements()
            layout.copy(elements = gamepad.take(64 - layout.elements.size) + layout.elements,
                aspect = (width.toFloat() / height).coerceIn(.05f, 20f))
        }
        val byId = layouts.associateBy { it.id }
        val bindings = library.bindings.map { preset ->
            val layout = byId[preset.layoutId] ?: return@map preset
            val elements = layout.elements.associateBy { it.id }
            val defaults = layout.elements.mapNotNull { element ->
                val action = when (element.id) {
                    KEYBOARD -> InputAction.Command(InputCommand.KEYBOARD)
                    KIT_DPAD -> InputAction.Native()
                    else -> return@mapNotNull null
                }
                element.id to action
            }.toMap()
            preset.copy(
                elements = defaults + preset.elements.filter { (id, action) -> elements[id]?.let { action.validFor(it) } == true },
                clicks = preset.clicks.filter { (id, action) -> elements[id]?.hasClick == true && action.validForClick() },
            )
        }
        return library.copy(layouts = layouts, bindings = bindings)
    }

    private fun JSONArray.objects(limit: Int): List<JSONObject> {
        require(length() <= limit)
        return (0 until length()).map { getJSONObject(it) }
    }

    private fun JSONObject.actions(limit: Int): Map<String, InputAction> {
        require(length() <= limit)
        return keys().asSequence().associateWith { requireNotNull(InputProfiles.decode(getJSONObject(it))) }
    }

    private fun JSONObject.optionalString(key: String): String? = if (isNull(key)) null else getString(key)
}
