package com.droiddeck.launcher.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.DisplayMetrics
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.droiddeck.launcher.R
import com.droiddeck.launcher.input.*
import com.droiddeck.launcher.session.SessionPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun InputSettingsDialog(onBack: () -> Unit, onChanged: () -> Unit) {
    val context = LocalContext.current
    val activity = context.findActivity() as? com.droiddeck.launcher.SessionActivity
    val target = activity?.inputEditorDisplay(InputRole.SECONDARY)
    if (activity != null && target != null && target.displayId != activity.window.decorView.display?.displayId) {
        InputDisplayContent(activity, target, onBack) { InputSettingsPane(onBack, onChanged) }
    } else InputSettingsWindow(onBack, onChanged)
}

@Composable
private fun InputSettingsWindow(onBack: () -> Unit, onChanged: () -> Unit) {
    Dialog(onDismissRequest = onBack, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        InputSettingsPane(onBack, onChanged)
    }
}

@Composable
private fun InputSettingsPane(onBack: () -> Unit, onChanged: () -> Unit) {
    var editingSurface by remember { mutableStateOf(false) }
    val window = (androidx.compose.ui.platform.LocalView.current.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window
    DisposableEffect(window, editingSurface) {
        window?.setDimAmount(if (editingSurface) 0f else .32f)
        onDispose { }
    }
    BoxWithConstraints(Modifier.fillMaxSize().systemBarsPadding().padding(8.dp)) {
        CompositionLocalProvider(LocalNarrowPane provides (maxWidth < NarrowPaneWidth)) {
            Surface(Modifier.fillMaxSize(), color = if (editingSurface) androidx.compose.ui.graphics.Color.Transparent else MaterialTheme.colorScheme.surface) {
                InputSettingsPage(onBack, onChanged, onSurfaceEditing = { editingSurface = it })
            }
        }
    }
}

<<<<<<< HEAD
private enum class InputPage { HOME, PROFILE, BUTTONS, SOURCE, LAYOUTS, REUSE }
private data class InputBindingEdit(val preset: String, val control: InputControl, val element: InputSurfaceElement? = null, val key: PhysicalInputKey? = null, val click: Boolean = false)
=======
private enum class InputPage { HOME, PROFILE, SOURCE, LAYOUTS, REUSE }
private data class InputBindingEdit(val preset: String, val control: InputControl, val element: InputSurfaceElement? = null, val key: PhysicalInputKey? = null, val part: ElementSource? = null)
>>>>>>> ff2eac3bb (feat(input): hold and double-tap actions, autofire, and physical button bindings for screen keys)
private data class InputNameRequest(val title: Int, val initial: String, val sources: List<Pair<String, String>> = emptyList(),
    val source: String = "", val offerSharing: Boolean = false, val save: (String, String, Boolean) -> Unit)
private data class InputConfirmation(val title: String, val detail: String, val action: () -> Unit)
private data class InputReuseRequest(val name: String, val layoutOnly: Boolean, val apply: (Boolean) -> Unit)

@Composable
fun InputSettingsPage(onBack: () -> Unit, onChanged: () -> Unit = {}, embedded: Boolean = false, onSurfaceEditing: (Boolean) -> Unit = {}) {
    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground) {
        InputSettingsContent(onBack, onChanged, embedded, onSurfaceEditing)
    }
}

@Composable
private fun InputSettingsContent(onBack: () -> Unit, onChanged: () -> Unit, embedded: Boolean, onSurfaceEditing: (Boolean) -> Unit) {
    val context = LocalContext.current
    val host = rememberMenuHost()
    var library by remember { mutableStateOf(InputLibraries.read(context)) }
    var page by remember { mutableStateOf(InputPage.HOME) }
    var bindingsTab by remember { mutableIntStateOf(0) }
    var profileId by remember { mutableStateOf(InputProfile.GAME) }
    var role by remember { mutableStateOf(InputRole.PHYSICAL) }
    var edit by remember { mutableStateOf<InputBindingEdit?>(null) }
    var naming by remember { mutableStateOf<InputNameRequest?>(null) }
    var confirmation by remember { mutableStateOf<InputConfirmation?>(null) }
    var reuse by remember { mutableStateOf<InputReuseRequest?>(null) }
    var capture by remember { mutableStateOf(false) }
    var surface by remember { mutableStateOf(false) }
    LaunchedEffect(surface) { onSurfaceEditing(surface) }
    DisposableEffect(Unit) { onDispose { onSurfaceEditing(false) } }
    var managingLayout by remember { mutableStateOf<SavedInputLayout?>(null) }
    var exporting by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val controller = rememberControllerSettings()
    fun update(change: (InputLibrary) -> InputLibrary): Boolean = runCatching { InputLibraries.update(context, change) }
        .onSuccess { library = it; onChanged() }.onFailure { error = it.message ?: context.getString(R.string.input_save_failed) }.isSuccess
    fun go(next: InputPage) { page = next; host.open = null }
    fun back() {
        when {
            edit != null -> edit = null
            page == InputPage.HOME -> onBack()
            page == InputPage.PROFILE -> go(InputPage.HOME)
            page == InputPage.SOURCE && role == InputRole.PHYSICAL -> go(InputPage.BUTTONS)
            page == InputPage.SOURCE || page == InputPage.BUTTONS -> go(InputPage.PROFILE)
            else -> go(InputPage.SOURCE)
        }
    }
    BackHandler(enabled = !embedded || page != InputPage.HOME || edit != null, onBack = ::back)
    val profile = library.profile(profileId)
    val preset = library.preset(profile.binding(role))
    val layout = library.layout(profileId, role)
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val target = role
        scope.launch {
            val raw = withContext(Dispatchers.IO) { readLayoutFile(context, uri) }
            val metrics = inputDisplayMetrics(context, target)
            val screen = if (target == InputRole.PRIMARY) InputLayoutScreen.MAIN else InputLayoutScreen.SECONDARY
            val name = layoutFileName(context, uri) ?: context.getString(R.string.ctrl_layout)
            val imported = raw?.let {
                if (WinlatorLayouts.isIcp(it) && WinlatorLayouts.needsConversion(it)) WinlatorLayouts.import(it, name, screen, metrics.widthPixels, metrics.heightPixels)
                else InputLayoutFile.import(context, it, name, screen, layout?.style ?: InputSurfaceStyle(), metrics.widthPixels, metrics.heightPixels, metrics.density)
            }
            if (imported == null) error = context.getString(R.string.input_layout_import_failed)
            else if (update { it.withLayout(imported.first).withPreset(imported.second).chooseLayout(profileId, target, imported.first.id) }) go(InputPage.SOURCE)
        }
    }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val text = exporting
        exporting = null
        if (uri != null && text != null) scope.launch {
            val saved = withContext(Dispatchers.IO) { runCatching { context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray()) } != null }.getOrDefault(false) }
            if (!saved) error = context.getString(R.string.input_save_failed)
        }
    }
    fun exportedLayout(saved: SavedInputLayout): String? {
        val metrics = inputDisplayMetrics(context, if (saved.screen == InputLayoutScreen.SECONDARY) InputRole.SECONDARY else InputRole.PRIMARY)
        return InputLayoutFile.export(saved, library.bindings.firstOrNull { it.id == preset.id && it.layoutId == saved.id }
            ?: library.bindings.firstOrNull { it.layoutId == saved.id }, metrics.widthPixels, metrics.heightPixels)
    }
    fun importLayout() = importer.launch(arrayOf("application/json", "text/plain", "application/octet-stream", "*/*"))
    fun rename(title: Int, name: String, save: (String) -> Unit) {
        naming = InputNameRequest(title, name) { value, _, _ -> save(value) }
    }
    fun newProfile(copy: Boolean) {
        naming = InputNameRequest(if (copy) R.string.input_copy_profile else R.string.input_new_profile,
            if (copy) profileLabel(context, profile) else "", library.profiles.map { it.id to profileLabel(context, it) }, profileId, offerSharing = true) { name, source, shared ->
            val id = newInputId()
            if (update { it.duplicateProfile(source, name, id, sharePhysical = shared) }) { profileId = id; go(InputPage.PROFILE) }
        }
    }
    fun editPart(nextRole: InputRole) { role = nextRole; bindingsTab = 0; go(InputPage.SOURCE) }
    val pageFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    val inputMode = androidx.compose.ui.platform.LocalInputModeManager.current
    var settled by remember { mutableStateOf(false) }
    LaunchedEffect(page, role, profileId, edit != null, surface) {
        if (!settled) { settled = true; return@LaunchedEffect }
        if (surface || inputMode.inputMode != androidx.compose.ui.input.InputMode.Keyboard) return@LaunchedEffect
        repeat(2) { withFrameNanos { } }
        runCatching { pageFocus.requestFocus() }
    }
    val editing = edit
    Box(Modifier.focusRequester(pageFocus).focusGroup()) {
    if (editing != null) {
        val b = library.preset(editing.preset)
        var elementProperties by remember(editing) { mutableStateOf(editing.element) }
        var holdRepeat by remember(editing) { mutableStateOf(if (editing.part != ElementSource.HOLD) false else
            editing.element?.let { e -> layout?.elements?.find { it.id == e.id }?.repeat }
                ?: (editing.key?.let { k -> b.keys.firstOrNull { it.key == k && it.part == null }?.repeat } ?: false)) }
        val current = editing.element?.let { e -> when (editing.part) {
            ElementSource.CLICK -> b.clickAction(e)
            ElementSource.HOLD -> b.holdAction(e)
            ElementSource.DOUBLE -> b.doubleAction(e)
            null -> b.action(e)
        } }
            ?: editing.key?.let { k -> b.keys.firstOrNull { it.key == k && it.part == editing.part }?.action ?: InputAction.Disabled }
            ?: b.controls[editing.control] ?: InputAction.Native()
        InputActionEditor(editing.control, current, when (editing.part) {
            ElementSource.CLICK -> stringResource(R.string.input_click_name, editing.element?.name ?: editing.key?.label ?: "")
            ElementSource.HOLD -> stringResource(R.string.input_hold_name, editing.element?.name ?: editing.key?.label ?: "")
            ElementSource.DOUBLE -> stringResource(R.string.input_double_name, editing.element?.name ?: editing.key?.label ?: "")
            null -> editing.element?.name ?: editing.key?.label ?: editing.control.label
        },
            properties = { action -> when (editing.part) {
                null -> elementProperties?.let { e -> InputElementProperties(e, action) { elementProperties = it } }
                ElementSource.HOLD -> ToggleRow(host, "hold-repeat", stringResource(R.string.input_repeat), null, holdRepeat) { holdRepeat = it }
                else -> Unit
            } },
            onBack = { edit = null }, element = editing.element, nativeTargets = editing.key == null, click = editing.part == ElementSource.CLICK,
            tapOnly = editing.part == ElementSource.HOLD || editing.part == ElementSource.DOUBLE,
            detail = if (library.usersOfBindings(b.id).size > 1) stringResource(R.string.input_shared_detail, b.name, library.usersOfBindings(b.id).size)
                else "${profileLabel(context, profile)} · ${roleLabel(role)}", onSave = { action ->
                if (update { l ->
                    val geometry = if (editing.part == ElementSource.HOLD && editing.element != null && layout != null)
                        l.withLayout(layout.copy(elements = layout.elements.map {
                            if (it.id == editing.element.id) it.copy(repeat = holdRepeat) else it }))
                    else if (editing.part == null && elementProperties != null && layout != null) l.withLayout(layout.copy(elements = layout.elements.map {
                        if (it.id == elementProperties!!.id) elementProperties!!.copy(name = elementProperties!!.name.trim().ifBlank { it.name }) else it
                    })) else l
                    geometry.withPreset(when {
                    editing.element != null && editing.part == ElementSource.CLICK -> b.copy(clicks = b.clicks + (editing.element.id to action))
                    editing.element != null && editing.part == ElementSource.HOLD -> b.copy(holds = if (action is InputAction.Disabled) b.holds - editing.element.id else b.holds + (editing.element.id to action))
                    editing.element != null && editing.part == ElementSource.DOUBLE -> b.copy(doubles = if (action is InputAction.Disabled) b.doubles - editing.element.id else b.doubles + (editing.element.id to action))
                    editing.element != null -> b.copy(elements = b.elements + (editing.element.id to action))
                    editing.key != null -> b.copy(keys = run {
                        val normal = b.keys.firstOrNull { it.key == editing.key && it.part == null }
                        val others = b.keys.filterNot { it.key == editing.key && (it.part == editing.part || it.part == null) }
                        val normalOut = normal?.let { if (editing.part == ElementSource.HOLD) it.copy(repeat = holdRepeat) else it }
                        others + listOfNotNull(normalOut, PhysicalInputBinding(editing.key, action, editing.part))
                    })
                    else -> b.copy(controls = b.controls + (editing.control to action))
                }) }) edit = null
            })
    } else if (!surface && page == InputPage.BUTTONS) {
        InputButtonsPane(profile.binding(InputRole.PHYSICAL), profileLabel(context, profile), null, onBack = ::back, onChanged = { library = InputLibraries.read(context); onChanged() },
            onMore = { role = InputRole.PHYSICAL; bindingsTab = 2; go(InputPage.SOURCE) })
    } else if (!surface) key(page, profileId, role) {
        SettingsPage(host, title = when (page) {
            InputPage.HOME -> if (embedded) null else stringResource(R.string.setup_controller)
            InputPage.PROFILE -> profileLabel(context, profile)
            InputPage.BUTTONS -> stringResource(R.string.flow_buttons)
            InputPage.SOURCE -> roleLabel(role)
            InputPage.LAYOUTS -> stringResource(R.string.input_saved_layouts)
            InputPage.REUSE -> stringResource(R.string.input_use_settings_from)
        }, eyebrow = when (page) {
                InputPage.SOURCE -> profileLabel(context, profile)
                InputPage.LAYOUTS, InputPage.REUSE -> "${profileLabel(context, profile)} · ${roleLabel(role)}"
                else -> null
            },
            onBack = ::back, showBack = !(embedded && page == InputPage.HOME), compactLayout = true) {
            when (page) {
                InputPage.HOME -> {
                    if (InputLibraries.hasPendingScreenKeyMigration(context)) InputHint(stringResource(R.string.input_import_failed))
                    if (InputLibraries.hasLibraryRecovery(context)) InputHint(stringResource(R.string.input_library_recovery_saved))
                    if (library.profiles.any { it.id.startsWith("migrated.screenkeys.") }) Text(stringResource(R.string.input_imported_keys_hint),
                        Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    SettingsGroup(stringResource(R.string.input_profiles)) {
                        for (p in library.profiles) {
                            val pinned = library.games.values.count { it.profile == p.id }
                            val inGame = library.activeId(false) == p.id
                            val inDesktop = library.activeId(true) == p.id
                            val uses = listOfNotNull(when {
                                inGame && inDesktop -> stringResource(R.string.flow_in_use_both)
                                inGame -> stringResource(R.string.flow_in_use_game)
                                inDesktop -> stringResource(R.string.flow_in_use_desktop)
                                else -> null
                            }, when {
                                p.id == library.steam && p.id == library.desktop -> stringResource(R.string.input_default_both)
                                p.id == library.steam -> stringResource(R.string.input_default_game)
                                p.id == library.desktop -> stringResource(R.string.input_default_desktop)
                                else -> null
                            }, if (pinned > 0) stringResource(R.string.flow_used_games, pinned) else null)
                            InputNavigationRow(profileLabel(context, p), uses.joinToString(" · ").ifEmpty { null }, Modifier.testTag("input-profile-${p.id}")) { profileId = p.id; go(InputPage.PROFILE) }
                        }
                        for (desktop in listOf(true, false)) {
                            val selection = library.selection(desktop)
                            if (selection.profile != InputProfiles.AUTO || library.mixed(desktop)) InputHint(stringResource(R.string.flow_mode_override_hint,
                                stringResource(if (desktop) R.string.input_desktop_mode else R.string.input_game_mode)))
                        }
                        PadTextButton(onClick = { newProfile(false) }, modifier = Modifier.padding(8.dp)) { Text(stringResource(R.string.input_new_profile)) }
                    }
                    if (library.games.isNotEmpty()) SettingsGroup(stringResource(R.string.flow_games)) {
                        InputHint(stringResource(R.string.flow_games_hint))
                        for ((key, game) in library.games.entries.sortedBy { it.value.name.lowercase() }) {
                            val pinned = game.profile?.let { id -> library.profiles.firstOrNull { it.id == id }?.let { profileLabel(context, it) } }
                            val changes = library.gameChanges(false, key)
                            ActionRow(game.name, listOfNotNull(pinned, if (changes > 0) stringResource(R.string.flow_changes_count, changes) else null,
                                game.deadZone?.let { stringResource(R.string.ctrl_dead_zone) + " " + stringResource(R.string.ctrl_percent, it) })
                                .joinToString(" · ").ifEmpty { null }, stringResource(R.string.flow_clear), { confirmation = InputConfirmation(context.getString(R.string.flow_clear_title, game.name), context.getString(R.string.flow_clear_body, game.name)) { update { it.resetGame(key) } } },
                                modifier = Modifier.testTag("input-game-$key"))
                        }
                    }
                    SettingsGroup(stringResource(R.string.flow_touch_controls)) {
                        var touch by remember { mutableStateOf(ControllerPrefs.read(context)) }
                        SliderRow(stringResource(R.string.flow_size_overall), null, touch.size, ControllerPrefs.sizes.first()..ControllerPrefs.sizes.last(), step = 5,
                            format = { "$it%" }) { ControllerPrefs.setSize(context, it); touch = ControllerPrefs.read(context); onChanged() }
                        SliderRow(stringResource(R.string.ctrl_opacity), null, touch.onScreenOpacity, ControllerPrefs.onScreenOpacityRange, step = 5,
                            format = { "$it%" }) { ControllerPrefs.setOnScreenOpacity(context, it); touch = ControllerPrefs.read(context); onChanged() }
                    }
                    SettingsGroup(stringResource(R.string.input_device_settings)) {
                        ToggleRow(host, "controller-rumble", stringResource(R.string.ctrl_rumble), null, controller.rumble) { ControllerPrefs.setRumble(context, it); onChanged() }
                        ChoiceRow(host, "controller-dead-zone", stringResource(R.string.ctrl_dead_zone), null, ControllerPrefs.deadZones.map { it to stringResource(R.string.ctrl_percent, it) }, controller.deadZone) { ControllerPrefs.setDeadZone(context, it); onChanged() }
                        ToggleRow(host, "controller-joycon-vr", stringResource(R.string.ctrl_joycon_vr), stringResource(R.string.ctrl_joycon_vr_hint), controller.joyConVr) { ControllerPrefs.setJoyConVr(context, it); onChanged() }
                        val millis = stringResource(R.string.input_millis)
                        var holdDelay by remember { mutableIntStateOf(ScreenKeyTiming.hold(context)) }
                        var doubleWindow by remember { mutableIntStateOf(ScreenKeyTiming.double(context)) }
                        var repeatDelay by remember { mutableIntStateOf(ScreenKeyTiming.repeat(context)) }
                        SliderRow(stringResource(R.string.input_hold_delay), null, holdDelay, ScreenKeyTiming.HOLD_RANGE, step = 50,
                            format = { "$it $millis" }, modifier = Modifier.testTag("setting-hold-delay")) {
                            holdDelay = it; ScreenKeyTiming.setHold(context, it)
                        }
                        SliderRow(stringResource(R.string.input_double_window), null, doubleWindow, ScreenKeyTiming.DOUBLE_RANGE, step = 25,
                            format = { "$it $millis" }, modifier = Modifier.testTag("setting-double-window")) {
                            doubleWindow = it; ScreenKeyTiming.setDouble(context, it)
                        }
                        SliderRow(stringResource(R.string.input_repeat_delay), null, repeatDelay, ScreenKeyTiming.REPEAT_RANGE, step = 10,
                            format = { "$it $millis" }, modifier = Modifier.testTag("setting-repeat-delay")) {
                            repeatDelay = it; ScreenKeyTiming.setRepeat(context, it)
                        }
                    }
                    SettingsGroup(stringResource(R.string.shortcuts_title)) { PhysicalShortcutRows() }
                    SettingsGroup(stringResource(R.string.input_latency)) {
                        var measuring by remember { mutableStateOf(InputTiming.enabled) }
                        var timing by remember { mutableStateOf(InputTiming.report()) }
                        InputHint(stringResource(R.string.input_latency_hint))
                        ToggleRow(host, "input-measure", stringResource(R.string.input_measure), null, measuring) { measuring = it; InputTiming.enabled = it; if (it) InputTiming.reset() }
                        var reading by remember { mutableStateOf(false) }
                        ActionRow(stringResource(R.string.input_measurements), stringResource(R.string.input_measure_instructions),
                            stringResource(R.string.input_read_timing), { timing = InputTiming.report(); reading = true })
                        if (reading) AlertDialog(onDismissRequest = { reading = false }, title = { Text(stringResource(R.string.input_measurements)) },
                            text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text(timing)
                                Text(stringResource(R.string.input_measure_instructions), style = MaterialTheme.typography.bodySmall)
                            } }, confirmButton = { PadTextButton(onClick = { reading = false }) { Text(stringResource(R.string.common_close)) } })
                    }
                }
                InputPage.PROFILE -> {
                    val uses = when {
                        library.steam == profileId && library.desktop == profileId -> "both"
                        library.steam == profileId -> "game"
                        library.desktop == profileId -> "desktop"
                        else -> "none"
                    }
                    fun applyDefault(l: InputLibrary, pick: String) =
                        l.copy(steam = if (pick == "game" || pick == "both") profileId else if (l.steam == profileId) InputProfile.GAME else l.steam,
                            desktop = if (pick == "desktop" || pick == "both") profileId else if (l.desktop == profileId) InputProfile.DESKTOP else l.desktop)
                    fun usesIn(l: InputLibrary) = when {
                        l.steam == profileId && l.desktop == profileId -> "both"
                        l.steam == profileId -> "game"
                        l.desktop == profileId -> "desktop"
                        else -> "none"
                    }
                    // A built-in profile is the fallback for its own mode, so it can't give that mode up.
                    val defaults = listOf("game" to stringResource(R.string.input_game_mode), "desktop" to stringResource(R.string.input_desktop_mode),
                        "both" to stringResource(R.string.flow_both_modes), "none" to stringResource(R.string.flow_no_mode))
                        .filter { (pick, _) -> pick == uses || usesIn(applyDefault(library, pick)) == pick }
                    SettingsGroup(stringResource(R.string.flow_default_for)) {
                        ChoiceRow(host, "profile-default", stringResource(R.string.flow_default_for), null, defaults, uses) { pick ->
                            update { applyDefault(it, pick) }
                        }
                    }
                    SettingsGroup(stringResource(R.string.input_profile_controls)) {
                        InputNavigationRow(stringResource(R.string.flow_buttons), stringResource(R.string.input_physical_hint),
                            Modifier.testTag("input-part-physical")) { role = InputRole.PHYSICAL; go(InputPage.BUTTONS) }
                        for (r in listOf(InputRole.PRIMARY, InputRole.SECONDARY)) {
                            InputNavigationRow(if (r == InputRole.PRIMARY) stringResource(R.string.flow_layout) else roleLabel(r), library.layout(profileId, r)?.name,
                                Modifier.testTag("input-part-${r.name.lowercase()}"), leading = {
                                    library.layout(profileId, r)?.let { InputLayoutThumbnail(it, r) }
                                }) { editPart(r) }
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    Actions {
                        SecondaryButton(stringResource(R.string.input_rename)) { rename(R.string.input_rename, profile.name) { name -> update { it.withProfile(profile.copy(name = name)) } } }
                        SecondaryButton(stringResource(R.string.input_copy_profile)) { newProfile(true) }
                        SecondaryButton(stringResource(R.string.input_reset_actions)) {
                            confirmation = InputConfirmation(context.getString(R.string.input_reset_actions), context.getString(R.string.input_reset_profile_detail, profileLabel(context, profile))) { update { it.resetProfile(profileId) } }
                        }
                        if (profileId !in listOf(InputProfile.GAME, InputProfile.DESKTOP)) SecondaryButton(stringResource(R.string.input_delete)) {
                            confirmation = InputConfirmation(context.getString(R.string.input_delete), context.getString(R.string.input_delete_profile_detail, profileLabel(context, profile))) {
                                if (update { it.removeProfile(profileId) }) { profileId = InputProfile.GAME; go(InputPage.HOME) }
                            }
                        }
                    }
                }
                InputPage.SOURCE -> {
                    if (layout != null) SettingsGroup(stringResource(R.string.ctrl_layout)) {
                        if (layout.editable) InputNavigationRow(stringResource(R.string.input_edit_layout), layout.name, Modifier.testTag("input-surface-${role.name.lowercase()}")) { surface = true }
                        else InputHint(layout.name)
                        InputNavigationRow(stringResource(R.string.input_saved_layouts), stringResource(R.string.input_saved_layouts_hint)) { go(InputPage.LAYOUTS) }
                        InputNavigationRow(stringResource(R.string.boot_movie_import), null, Modifier.testTag("input-source-import")) { importLayout() }
                        val exported = remember(layout, library) { exportedLayout(layout) }
                        if (exported != null) InputNavigationRow(stringResource(R.string.screen_key_layout_export), layout.name, Modifier.testTag("input-source-export")) {
                            exporting = exported
                            exporter.launch(InputLayoutFile.fileName(layout))
                        }
                        if (layout.editable) {
                            if (PadKit.forOverlay(context, layout).let { kit -> role != InputRole.PRIMARY || kit == null || layout.elements.any { !kit.artwork(it) } }) {
                                InputColorRow(host, layout.style.tint) { color -> update { it.withLayout(layout.copy(style = layout.style.copy(tint = color))) } }
                            }
                            if (!library.isGameOwnedLayout(layout.id)) {
                                SliderRow(stringResource(R.string.ctrl_opacity), layout.name, layout.style.opacity, 1..100,
                                    format = { "$it%" }, modifier = Modifier.testTag("input-layout-opacity")) { opacity ->
                                    update { current ->
                                        val saved = current.layouts.firstOrNull { it.id == layout.id }
                                        if (saved == null || current.isGameOwnedLayout(saved.id)) current
                                        else current.withLayout(saved.copy(style = saved.style.copy(opacity = opacity)))
                                    }
                                }
                            }
                        }
                        if (role == InputRole.SECONDARY) InputHint(stringResource(R.string.flow_second_screen_hint))
                    }
                    SettingsGroup(stringResource(R.string.input_assign_actions)) {
                        val users = library.usersOfBindings(preset.id)
                        if (users.size > 1) InputHint(stringResource(R.string.input_shared_with, users.filterNot { it.id == profileId }.joinToString { profileLabel(context, it) }))
                        val elements = layout?.takeIf { it.editable }?.elements
                        if (elements != null) {
                            if (elements.isEmpty()) InputHint(stringResource(R.string.input_empty_elements))
                            for (e in elements) {
                                InputNavigationRow(e.name, actionLabel(preset.action(e)), Modifier.testTag("input-element-${e.id}")) { edit = InputBindingEdit(preset.id, e.control, e) }
                                if (e.hasClick) InputNavigationRow(stringResource(R.string.input_click_name, e.name), actionLabel(preset.clickAction(e)), Modifier.testTag("input-click-${e.id}")) { edit = InputBindingEdit(preset.id, InputControl.A, e, part = ElementSource.CLICK) }
                                if (e.hasHold && !e.toggle) InputNavigationRow(stringResource(R.string.input_hold_name, e.name), actionLabel(preset.holdAction(e)), Modifier.testTag("input-hold-${e.id}")) { edit = InputBindingEdit(preset.id, InputControl.A, e, part = ElementSource.HOLD) }
                                if (e.hasHold && !e.toggle) InputNavigationRow(stringResource(R.string.input_double_name, e.name), actionLabel(preset.doubleAction(e)), Modifier.testTag("input-double-${e.id}")) { edit = InputBindingEdit(preset.id, InputControl.A, e, part = ElementSource.DOUBLE) }
                            }
                        } else {
                            Box(Modifier.padding(horizontal = 12.dp, vertical = 12.dp)) {
                            SheetChips(listOf(stringResource(R.string.input_buttons), stringResource(R.string.input_axes)) +
                                if (preset.physical) listOf(stringResource(R.string.input_extra_keys)) else emptyList(), bindingsTab) { bindingsTab = it }
                            }
                            val controls = InputControl.padControls.asList()
                            if (bindingsTab != 2) InputControlGrid(preset, controls, bindingsTab == 1) { edit = InputBindingEdit(preset.id, it) }
                            else {
                                for (b in preset.keys.filter { it.part == null }) {
                                    val hold = preset.keys.firstOrNull { it.key == b.key && it.part == ElementSource.HOLD }
                                    val double = preset.keys.firstOrNull { it.key == b.key && it.part == ElementSource.DOUBLE }
                                    InputNavigationRow(b.key.label, actionLabel(b.action)) { edit = InputBindingEdit(preset.id, InputControl.A, key = b.key) }
                                    InputNavigationRow(stringResource(R.string.input_hold_name, b.key.name), actionLabel(hold?.action ?: InputAction.Disabled)) { edit = InputBindingEdit(preset.id, InputControl.A, key = b.key, part = ElementSource.HOLD) }
                                    InputNavigationRow(stringResource(R.string.input_double_name, b.key.name), actionLabel(double?.action ?: InputAction.Disabled)) { edit = InputBindingEdit(preset.id, InputControl.A, key = b.key, part = ElementSource.DOUBLE) }
                                    PadTextButton(onClick = { update { it.withPreset(preset.copy(keys = preset.keys.filterNot { k -> k.key == b.key })) } }) { Text(stringResource(R.string.input_remove_binding)) }
                                }
                                InputNavigationRow(stringResource(R.string.input_capture), stringResource(R.string.input_capture_hint)) { capture = true }
                            }
                        }
                    }
                    SettingsGroup(stringResource(R.string.input_reuse)) {
                        InputNavigationRow(stringResource(R.string.input_use_settings_from), stringResource(R.string.input_reuse_hint)) { go(InputPage.REUSE) }
                        if (library.usersOfBindings(preset.id).size > 1 || layout?.let { it.editable && library.usersOfLayout(it.id).size > 1 } == true)
                            InputNavigationRow(stringResource(R.string.input_make_independent), stringResource(R.string.input_independent_hint), Modifier.testTag("input-make-independent")) {
                                update { it.usePart(profileId, role, profileId, shared = false) }
                            }
                    }
                }
                InputPage.LAYOUTS -> {
                    var community by remember { mutableStateOf(false) }
                    Box(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                        SheetChips(listOf(stringResource(R.string.flow_mine), stringResource(R.string.flow_community)), if (community) 1 else 0) { community = it == 1 }
                    }
                    if (community) CommunityLayouts(role) { imported ->
                        if (update { it.withLayout(imported.first).withPreset(imported.second).chooseLayout(profileId, role, imported.first.id) }) go(InputPage.SOURCE)
                    }
                    else InputHint(stringResource(R.string.input_layout_geometry_hint))
                    if (!community) SettingsGroup(stringResource(R.string.input_saved_layouts)) {
                        var showOther by remember { mutableStateOf(false) }
                        val available = library.sharedLayouts(role)
                        val other = available.filter { saved -> !saved.id.startsWith("builtin.") && saved.id != layout?.id &&
                            library.usersOfLayout(saved.id).isEmpty() && library.bindings.none { it.layoutId == saved.id && library.selectedBindings(it.id) } }
                        for (saved in available.filter { showOther || it !in other }) {
                            InputLayoutRow(saved, role, if (saved.id == layout?.id) stringResource(R.string.input_current_layout) else null,
                                onManage = { managingLayout = saved }) {
                                reuse = InputReuseRequest(saved.name, layoutOnly = true) { shared -> if (update { it.useLayout(profileId, role, saved.id, shared) }) go(InputPage.SOURCE) }
                            }
                        }
                        if (other.isNotEmpty()) PadTextButton(onClick = { showOther = !showOther }, modifier = Modifier.padding(8.dp)) {
                            Text(stringResource(if (showOther) R.string.input_hide_other_layouts else R.string.input_other_layouts, other.size))
                        }
                        Row {
                            PadTextButton(onClick = { naming = InputNameRequest(R.string.input_new_layout, "") { name, _, _ ->
                                val created = SavedInputLayout(newInputId(), name, screen = if (role == InputRole.PRIMARY) InputLayoutScreen.MAIN else InputLayoutScreen.SECONDARY)
                                if (update { it.withLayout(created).useLayout(profileId, role, created.id, shared = true) }) { go(InputPage.SOURCE); surface = true }
                            } }, modifier = Modifier.padding(8.dp)) { Text(stringResource(R.string.input_new_layout)) }
                            PadTextButton(onClick = { importLayout() },
                                modifier = Modifier.padding(8.dp).testTag("input-layout-import")) { Text(stringResource(R.string.boot_movie_import)) }
                        }
                    }

                }
                InputPage.BUTTONS -> Unit
                InputPage.REUSE -> {
                    InputHint(stringResource(R.string.input_reuse_explanation, roleLabel(role)))
                    SettingsGroup(stringResource(R.string.input_profiles)) {
                        for (p in library.profiles.filterNot { it.id == profileId }) InputNavigationRow(profileLabel(context, p), library.layout(p.id, role)?.name) {
                            reuse = InputReuseRequest(profileLabel(context, p), layoutOnly = false) { shared -> if (update { it.usePart(profileId, role, p.id, shared) }) go(InputPage.SOURCE) }
                        }
                    }
                }

            }
        }
    }
    }
    managingLayout?.let { saved -> AlertDialog(onDismissRequest = { managingLayout = null }, title = { Text(saved.name) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.input_layout_count, saved.elements.size))
            SecondaryButton(stringResource(R.string.input_rename)) {
                managingLayout = null
                rename(R.string.input_rename_layout, saved.name) { name -> update { it.withLayout(saved.copy(name = name)) } }
            }
<<<<<<< HEAD
            val exported = remember(saved, library) { exportedLayout(saved) }
=======
            val exportBindings = remember(saved, library) {
                library.bindings.firstOrNull { it.id == preset.id && it.layoutId == saved.id }
                    ?: library.bindings.firstOrNull { it.layoutId == saved.id }
            }
            val dropped = remember(saved, exportBindings) { InputLayoutFile.droppedFeatures(saved, exportBindings) }
            val exported = remember(saved, exportBindings) {
                val metrics = inputDisplayMetrics(context, if (saved.screen == InputLayoutScreen.SECONDARY) InputRole.SECONDARY else InputRole.PRIMARY)
                InputLayoutFile.export(saved, exportBindings, metrics.widthPixels, metrics.heightPixels)
            }
            if (dropped) InputHint(stringResource(R.string.input_export_dropped))
>>>>>>> ff2eac3bb (feat(input): hold and double-tap actions, autofire, and physical button bindings for screen keys)
            if (exported != null) SecondaryButton(stringResource(R.string.screen_key_layout_export)) {
                managingLayout = null
                exporting = exported
                exporter.launch(InputLayoutFile.fileName(saved))
            }
            val used = library.usersOfLayout(saved.id).isNotEmpty() || library.bindings.any { it.layoutId == saved.id && library.selectedBindings(it.id) }
            if (!used && saved.editable) SecondaryButton(stringResource(R.string.input_delete)) {
                managingLayout = null
                confirmation = InputConfirmation(context.getString(R.string.input_delete), context.getString(R.string.input_delete_layout_detail, saved.name)) { update { it.removeLayout(saved.id) } }
            }
        } }, confirmButton = { PadTextButton(onClick = { managingLayout = null }) { Text(stringResource(R.string.common_close)) } }) }
    if (capture) InputCaptureDialog(onDismiss = { capture = false }) { capture = false; edit = InputBindingEdit(preset.id, InputControl.A, key = it) }
    if (surface) InputSurfaceDialog(profileId, onDismiss = { surface = false; library = InputLibraries.read(context) }, onChanged = {
        library = InputLibraries.read(context); onChanged()
    }, role = role, layoutId = layout?.id, bindingsId = preset.id, scope = library.profiles.firstOrNull { it.id == profileId }?.let { profileLabel(context, it) })
    naming?.let { request -> key(request) { InputNameDialog(request) { naming = null } } }
    reuse?.let { request -> key(request) { InputReuseDialog(request) { reuse = null } } }
    confirmation?.let { request -> AlertDialog(onDismissRequest = { confirmation = null }, title = { Text(request.title) },
        text = { Text(request.detail) }, confirmButton = { PadTextButton(onClick = { confirmation = null; request.action() }) { Text(stringResource(R.string.common_ok)) } },
        dismissButton = { PadTextButton(onClick = { confirmation = null }) { Text(stringResource(R.string.common_cancel)) } }) }
    error?.let { message -> AlertDialog(onDismissRequest = { error = null }, title = { Text(stringResource(R.string.input_save_failed)) },
        text = { Text(message) }, confirmButton = { PadTextButton(onClick = { error = null }) { Text(stringResource(R.string.common_ok)) } }) }
}

@Composable
private fun InputNameDialog(request: InputNameRequest, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(request.initial) }
    var source by remember { mutableStateOf(request.source) }
    var shared by remember { mutableStateOf(false) }
    val host = rememberMenuHost()
    AlertDialog(onDismissRequest = onDismiss, title = { Text(stringResource(request.title)) }, text = { Column(Modifier.verticalScroll(rememberScrollState())) {
        OutlinedTextField(name, { name = it.take(80) }, label = { Text(stringResource(R.string.input_name)) }, singleLine = true, modifier = Modifier.testTag("input-name"))
        if (request.sources.isNotEmpty()) ChoiceRow(host, "input-copy-source", stringResource(R.string.input_start_from), null, request.sources, source) { source = it }
        if (request.offerSharing) {
            Row(Modifier.fillMaxWidth().focusRow(role = Role.Checkbox, checked = shared) { shared = !shared }.testTag("input-share-physical"), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(shared, null)
                Text(stringResource(R.string.input_share_physical))
            }
            Text(stringResource(R.string.input_new_independent_hint), style = MaterialTheme.typography.bodySmall)
        }
    } }, confirmButton = { PadTextButton(enabled = name.isNotBlank(), onClick = { request.save(name.trim(), source, shared); onDismiss() }) { Text(stringResource(R.string.gesture_save_changes)) } },
        dismissButton = { PadTextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } })
}

@Composable
private fun InputReuseDialog(request: InputReuseRequest, onDismiss: () -> Unit) {
    var shared by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(request.name) }, text = { Column(Modifier.verticalScroll(rememberScrollState())) {
        Text(stringResource(if (request.layoutOnly) R.string.input_reuse_layout_detail else R.string.input_reuse_part_detail))
        for (link in listOf(false, true)) Row(Modifier.fillMaxWidth().focusRow(role = Role.RadioButton, checked = shared == link) { shared = link }, verticalAlignment = Alignment.CenterVertically) {
            RadioButton(shared == link, null)
            Text(stringResource(if (link) R.string.input_keep_shared else R.string.input_independent_copy))
        }
    } }, confirmButton = { PadTextButton(onClick = { request.apply(shared); onDismiss() }) { Text(stringResource(R.string.common_ok)) } },
        dismissButton = { PadTextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } })
}

@Composable
private fun InputControlGrid(preset: SavedInputBindings, available: List<InputControl>, axes: Boolean, onPick: (InputControl) -> Unit) {
    val controls = available.filter { (it.dimensions == 2 || it == InputControl.LT || it == InputControl.RT) == axes }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(12.dp)) {
        val columns = if (maxWidth < 480.dp) 2 else 4
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (row in controls.chunked(columns)) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (control in row) OutlinedCard(onClick = { onPick(control) }, modifier = Modifier.weight(1f).controllerConfirm { onPick(control) }.testTag("input-binding-${control.id}")) {
                    Column(Modifier.padding(12.dp).heightIn(min = 48.dp)) {
                        Text(control.label, style = MaterialTheme.typography.titleMedium)
                        Text(actionLabel(preset.controls[control] ?: InputAction.Native()), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun InputNavigationRow(title: String, detail: String?, modifier: Modifier = Modifier, leading: (@Composable () -> Unit)? = null, onClick: () -> Unit) {
    Row(modifier.fillMaxWidth().focusRow(RoundedCornerShape(0.dp), onClick = onClick).heightIn(min = 64.dp).padding(14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        leading?.invoke()
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text("›", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

internal fun quickButtonLabel(button: InputCommand) = when (button) {
    InputCommand.STEAM -> R.string.ctrl_steam_button
    InputCommand.QUICK_ACCESS -> R.string.ctrl_qam_button
    else -> R.string.ctrl_keyboard_button
}

@Suppress("DEPRECATION")
internal fun inputDisplayMetrics(context: Context, role: InputRole): DisplayMetrics = DisplayMetrics().also { metrics ->
    (context.findActivity() as? com.droiddeck.launcher.SessionActivity)?.inputEditorDisplay(role)?.getRealMetrics(metrics)
        ?: metrics.setTo(context.resources.displayMetrics)
}

private fun readLayoutFile(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.openInputStream(uri)?.use { input ->
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            out.write(buffer, 0, read)
            if (out.size() > 1_000_000) return@use null
        }
        out.toString(Charsets.UTF_8.name())
    }
}.getOrNull()

private fun layoutFileName(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0)?.substringBeforeLast('.')?.trim()?.takeIf { it.isNotEmpty() } else null
    }
}.getOrNull()

@Composable
internal fun roleLabel(role: InputRole) = stringResource(when (role) {
    InputRole.PHYSICAL -> R.string.input_physical; InputRole.PRIMARY -> R.string.input_primary; InputRole.SECONDARY -> R.string.input_secondary
})

@Composable
private fun InputHint(text: String) {
    Text(text, Modifier.padding(14.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
