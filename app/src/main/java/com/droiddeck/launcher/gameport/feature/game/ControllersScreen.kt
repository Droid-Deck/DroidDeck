package com.droiddeck.launcher.gameport.feature.game

import com.droiddeck.launcher.R

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): feature/game/app/gameport/feature/game/ControllersScreen.kt

import androidx.compose.foundation.layout.offset
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Menu
import com.droiddeck.launcher.gameport.core.designsystem.LocalBackdropColors
import com.droiddeck.launcher.gameport.core.designsystem.GlassBorder
import com.droiddeck.launcher.gameport.core.designsystem.GlassFill
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.Brush
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.Link
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.hoverable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.draw.rotate
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.ExpandMore
import com.droiddeck.launcher.gameport.core.designsystem.TourIds
import com.droiddeck.launcher.gameport.core.designsystem.tourTarget
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.filled.Build
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.OutlinedTextField
import com.droiddeck.launcher.gameport.core.model.SavedControllerProfile
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.TextButton
import androidx.compose.ui.draw.clip
import com.droiddeck.launcher.gameport.core.designsystem.GlassChip
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import com.droiddeck.launcher.gameport.core.designsystem.BackdropDialog
import com.droiddeck.launcher.gameport.core.designsystem.BackdropMenu
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.gameport.di.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.droiddeck.launcher.gameport.core.designsystem.BackButton
import com.droiddeck.launcher.gameport.core.designsystem.DangerButton
import com.droiddeck.launcher.gameport.core.designsystem.DangerTextButton
import com.droiddeck.launcher.gameport.core.designsystem.GlassButton
import com.droiddeck.launcher.gameport.core.designsystem.glass
import com.droiddeck.launcher.gameport.core.designsystem.infoGlass
import com.droiddeck.launcher.gameport.core.model.ControlRef
import com.droiddeck.launcher.gameport.core.model.ControllerLayout
import com.droiddeck.launcher.gameport.core.model.ControllerPreset
import com.droiddeck.launcher.gameport.core.model.ControllerMapping
import com.droiddeck.launcher.gameport.core.model.Hand

/**
 * Lets the player choose, for one game, where each control of the Steam Frame's controllers goes on
 * the controllers of this device. Off by default: GamePort's own mapping applies until it is switched on.
 */
@Composable
fun ControllersScreen(onBack: () -> Unit, viewModel: ControllersViewModel = hiltViewModel()) {
    val mapping by viewModel.mapping.collectAsStateWithLifecycle()
    val gameName by viewModel.gameName.collectAsStateWithLifecycle()
    val history by viewModel.history.collectAsStateWithLifecycle()
    val answer by viewModel.myAnswer.collectAsStateWithLifecycle()
    val community by viewModel.community.collectAsStateWithLifecycle()
    val profiles by viewModel.profiles.collectAsStateWithLifecycle()
    val framePlugin by viewModel.framePlugin.collectAsStateWithLifecycle()
    val framePluginOn by viewModel.framePluginOn.collectAsStateWithLifecycle()
    val framePluginBusy by viewModel.framePluginBusy.collectAsStateWithLifecycle()
    val framePluginWork by viewModel.framePluginWork.collectAsStateWithLifecycle()
    ControllersContent(
        mapping, gameName, onBack, viewModel::onChoose, viewModel::onReset, viewModel.deviceFamily,
        canUndo = history.canUndo, canRedo = history.canRedo, onUndo = viewModel::onUndo, onRedo = viewModel::onRedo,
        onPreset = viewModel::onPreset,
        onPresented = viewModel::onPresented,
        profiles = profiles,
        onSaveProfile = viewModel::onSaveProfile,
        onApplyProfile = viewModel::onApplyProfile,
        onDeleteProfile = viewModel::onDeleteProfile,
        feedback = ControllerFeedbackPage(answer, viewModel::onAnswer, community),
        framePlugin = framePlugin,
        framePluginOn = framePluginOn,
        framePluginBusy = framePluginBusy,
        framePluginWork = framePluginWork,
        onFramePlugin = viewModel::onFramePluginChosen,
    )
}

/** The page of the controllers, from what it shows: the screen feeds it from the game, the tour of the page feeds it made-up values. */
@Composable
internal fun ControllersContent(
    mapping: ControllerMapping,
    gameName: String,
    onBack: () -> Unit,
    onChoose: (Map<ControlRef, List<ControlRef>>) -> Unit,
    onReset: () -> Unit,
    deviceFamily: String? = null,
    canUndo: Boolean = false,
    canRedo: Boolean = false,
    onUndo: () -> Unit = {},
    onRedo: () -> Unit = {},
    /** A ready-made preset chosen from the menu, or automatic when null. */
    onPreset: (ControllerPreset?) -> Unit = {},
    /** The table of the game put forward (its Steam Frame's or its Quest's, or automatic), chosen from the menu shown when the game has more than one. */
    onPresented: (com.droiddeck.launcher.gameport.core.model.PresentedControllers) -> Unit = {},
    /** The profiles saved for the game, and what the page does with them: keep the mapping as it is now under a name, go back to one, delete one. */
    profiles: List<SavedControllerProfile> = emptyList(),
    onSaveProfile: (String) -> Unit = {},
    onApplyProfile: (SavedControllerProfile) -> Unit = {},
    onDeleteProfile: (String) -> Unit = {},
    /** The player's answer about the controls and the mappings players say work; null where there is nothing to say (the tour of the page). */
    feedback: ControllerFeedbackPage? = null,
    /** Whether the game carries Valve's Unreal plugin for the Steam Frame, and whether its extensions are offered; and what the page does when the player changes that. */
    framePlugin: com.droiddeck.launcher.gameport.core.model.SteamFramePluginState = com.droiddeck.launcher.gameport.core.model.SteamFramePluginState.NONE,
    /** What the switch shows: the player's choice, at once (the marks in the game only change when it has been patched again). Disabled while [framePluginBusy]. */
    framePluginOn: Boolean = true,
    framePluginBusy: Boolean = false,
    framePluginWork: com.droiddeck.launcher.gameport.core.model.InstallState? = null,
    onFramePlugin: (Boolean) -> Unit = {},
) {
    var confirmingReset by remember { mutableStateOf(false) }
    // The window that asks for the name of a profile, while a mapping is being saved.
    var namingProfile by remember { mutableStateOf(false) }
    // The Steam Frame (or Meta) control being remapped, while the player picks where it goes.
    var capturing by remember { mutableStateOf<ControlRef?>(null) }
    // The control selected on the drawing or in the list: its destination stands out on the device's controller.
    var focused by remember { mutableStateOf<ControlRef?>(null) }
    // A touch on the drawing only selects a control (its destination lights up); the window to choose it opens from the panel under the drawing.
    val select: (ControlRef?) -> Unit = { source -> focused = source }
    // A touch on a row of the list selects it and, when the mapping can be customised, opens the window at once.
    val selectFromList: (ControlRef) -> Unit = { source -> focused = source; capturing = source }
    var showList by remember { mutableStateOf(false) }
    // Which controller is on the left of the drawing: the one of this device (where the player's own buttons are) unless the player swaps them.
    var deviceFirst by rememberSaveable { mutableStateOf(true) }
    // A link that would sit next to existing ones waits for the player to say whether it replaces them or comes in addition.
    var conflict by remember { mutableStateOf<LinkConflict?>(null) }
    val requestLink: (ControlRef, ControlRef) -> Unit = { source, target ->
        val allocation = mapping.allocation()
        val goesTo = allocation[source].orEmpty()
        val triggers = allocation.filter { (other, targets) -> other != source && target in targets }.keys.toList()
        when {
            // The link exists: touching it again takes it away (and undo brings it back).
            target in goesTo -> onChoose(mapOf(source to goesTo - target))
            goesTo.isEmpty() && triggers.isEmpty() -> onChoose(mapOf(source to listOf(target)))
            else -> conflict = LinkConflict(source, target, goesTo, triggers)
        }
    }

    conflict?.let { c ->
        val allocation = mapping.allocation()
        BackdropDialog(
            onDismissRequest = { conflict = null },
            title = { Text(stringResource(R.string.gp_controllers_conflict_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (c.goesTo.isNotEmpty()) Text(stringResource(R.string.gp_controllers_conflict_goes, targetLabel(c.source), c.goesTo.map { targetLabel(it) }.joinToString(", ")))
                    if (c.triggers.isNotEmpty()) Text(stringResource(R.string.gp_controllers_conflict_triggers, targetLabel(c.target), c.triggers.map { targetLabel(it) }.joinToString(", ")))
                    Text(stringResource(R.string.gp_controllers_conflict_hint), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    GlassButton(onClick = {
                        conflict = null
                        onChoose(mapOf(c.source to c.goesTo + c.target))
                    }) { Icon(Icons.Filled.Add, null, modifier = Modifier.padding(end = 8.dp)); Text(stringResource(R.string.gp_controllers_conflict_add)) }
                    GlassButton(onClick = {
                        conflict = null
                        // Replacing: the control goes only here, and the others no longer trigger this button.
                        val changes = LinkedHashMap<ControlRef, List<ControlRef>>()
                        changes[c.source] = listOf(c.target)
                        for (other in c.triggers) changes[other] = allocation[other].orEmpty() - c.target
                        onChoose(changes)
                    }) { Icon(Icons.Filled.Check, null, modifier = Modifier.padding(end = 8.dp)); Text(stringResource(R.string.gp_controllers_conflict_replace)) }
                }
            },
            dismissButton = { DangerTextButton(onClick = { conflict = null }) { Text(stringResource(R.string.gp_game_settings_cancel)) } },
        )
    }

    if (namingProfile) {
        val suggestion = stringResource(R.string.gp_controllers_profiles_default_name, profiles.size + 1)
        var name by remember { mutableStateOf(suggestion) }
        BackdropDialog(
            onDismissRequest = { namingProfile = false },
            title = { Text(stringResource(R.string.gp_controllers_profiles_save_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it.take(com.droiddeck.launcher.gameport.core.model.SavedControllerProfiles.MAX_NAME) },
                        label = { Text(stringResource(R.string.gp_controllers_profiles_name)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(stringResource(R.string.gp_controllers_profiles_save_hint), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                GlassButton(
                    onClick = { namingProfile = false; onSaveProfile(name) },
                    enabled = com.droiddeck.launcher.gameport.core.model.SavedControllerProfiles.cleanName(name).isNotEmpty(),
                ) { Icon(Icons.Filled.Save, null, modifier = Modifier.padding(end = 8.dp)); Text(stringResource(R.string.gp_controllers_profiles_save_confirm)) }
            },
            dismissButton = { DangerTextButton(onClick = { namingProfile = false }) { Text(stringResource(R.string.gp_game_settings_cancel)) } },
        )
    }

    if (confirmingReset) {
        BackdropDialog(
            onDismissRequest = { confirmingReset = false },
            title = { Text(stringResource(R.string.gp_controllers_reset_title)) },
            text = { Text(stringResource(R.string.gp_controllers_reset_message)) },
            confirmButton = {
                DangerButton(onClick = { confirmingReset = false; onReset() }) { Text(stringResource(R.string.gp_controllers_reset_confirm)) }
            },
            dismissButton = { DangerTextButton(onClick = { confirmingReset = false }) { Text(stringResource(R.string.gp_game_settings_cancel)) } },
        )
    }

    capturing?.let { source ->
        // One control of the Steam Frame may go to several of this device: the ones ticked here. None ticked: nowhere.
        var picked by remember(source) { mutableStateOf(mapping.targetsFor(source)) }
        BackdropDialog(
            onDismissRequest = { capturing = null },
            title = { Text(stringResource(R.string.gp_controllers_choose_title, controlLabel(source.group))) },
            text = {
                // No scrolling of its own: the dialog already scrolls its text, and a scrolling column inside it is measured without a limit, which crashes.
                Column {
                    Text(stringResource(R.string.gp_controllers_choose_hint), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    ControllerLayout.targets.forEach { target ->
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { picked = if (target in picked) picked - target else picked + target },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = target in picked, onCheckedChange = null, modifier = Modifier.padding(12.dp))
                            Text(targetLabel(target))
                        }
                    }
                }
            },
            confirmButton = { GlassButton(onClick = { onChoose(mapOf(source to picked)); capturing = null }) { Text(stringResource(R.string.gp_controllers_apply)) } },
            dismissButton = { DangerTextButton(onClick = { capturing = null }) { Text(stringResource(R.string.gp_game_settings_cancel)) } },
        )
    }

    Scaffold { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            com.droiddeck.launcher.gameport.core.designsystem.PageHeader(onBack, stringResource(R.string.gp_controllers_title), gameName, tour = com.droiddeck.launcher.gameport.core.model.TourKind.GAME_CONTROLLERS) {
                Icon(Icons.Filled.SportsEsports, contentDescription = null, tint = com.droiddeck.launcher.gameport.core.designsystem.KindBlue, modifier = Modifier.size(52.dp))
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                // At the very top, and only when GamePort matches the Steam Frame's controls to this device: the games were made for it, some name its controllers alone and others go beyond.
                if (mapping.translated)                 Row(
                    Modifier.fillMaxWidth().infoGlass(RoundedCornerShape(16.dp)).padding(horizontal = 16.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Icon(Icons.Filled.SportsEsports, contentDescription = null, tint = com.droiddeck.launcher.gameport.core.designsystem.KindBlue, modifier = Modifier.size(24.dp))
                    Text(stringResource(R.string.gp_controllers_origin_note), style = MaterialTheme.typography.bodyMedium)
                }
                // When the game has more than one table of controls (its Steam Frame's, its Quest's), which one is read can be chosen here, next to the presets. It is shown whatever the
                // table in use, so a choice can always be taken back.
                val tables = ControllerChoiceState.of(mapping, deviceFamily)
                if (tables.choosable && tables.offered.size > 1) TableChoice(tables.offered, mapping.presented, tables.usedTable, mapping.addedFrameControls, framePlugin == com.droiddeck.launcher.gameport.core.model.SteamFramePluginState.OFFERED && framePluginOn, onPresented)
                // A game that carries Valve's plugin for the Steam Frame, on any headset: the choice to use the plugin, which is what makes the game expose the
                // Frame's d-pad. Shown whichever controls are chosen, because the Automatic ones borrow the d-pad from the same table. Nothing for any other game or device.
                if (framePlugin.carriesPlugin) {
                    FramePluginChoice(framePluginOn, !framePluginBusy, framePluginWork, onFramePlugin)
                }
                // A game made for the Steam Frame may use controls (X and Y of the right hand, the d-pad) that its Quest controls do not bind: GamePort then adds them, and says it, and what can be done if
                // they still do nothing. Said only when it really added some: a game read through its own Quest controls (Moss II, with its own X and Y) gets no such message.
                if (tables.choosable && tables.offered.size > 1 && mapping.effective != com.droiddeck.launcher.gameport.core.model.PresentedControllers.FRAME && mapping.addedFrameControls) {
                    PatchNotice(stringResource(R.string.gp_controllers_xy_hint), Icons.Filled.Info)
                }
                // What the game reads, under the choice. With the Quest's controls chosen nothing of the Steam Frame's appears on the page: the game's own table is shown once it has run with them,
                // and until then a line says what will happen at the next start.
                val touchChosen = mapping.effective == com.droiddeck.launcher.gameport.core.model.PresentedControllers.TOUCH
                if (mapping.showsRealTable) {
                    RealTableCard(mapping, canChoose = tables.choosable && tables.offered.size > 1)
                } else if (mapping.presented != com.droiddeck.launcher.gameport.core.model.PresentedControllers.AUTO && (tables.fallback || tables.ignored)) {
                    // The choice was tried and could not be followed: said, instead of what would happen at the next start.
                    Text(stringResource(R.string.gp_controllers_choice_failed), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.widthIn(max = 720.dp))
                } else if (mapping.autoAwaitsLaunch) {
                    // Automatic was just chosen: what the last start reported belongs to the choice it was made with.
                    PatchNotice(stringResource(R.string.gp_controllers_auto_waiting), Icons.Filled.Info)
                } else if (touchChosen) {
                    Text(stringResource(R.string.gp_controllers_touch_next), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.widthIn(max = 720.dp))
                } else if (tables.waitingForLaunch || (!mapping.translated && (mapping.used == "native" || mapping.used == "touch") && mapping.tableControls.isEmpty())) {
                    // The game has not told yet what it reads (never started, or started with a patch that does not say): it comes after a start with the patch up to date. Said whatever is
                    // shown below, so that a page that cannot say which tables the game has says why.
                    PatchNotice(stringResource(R.string.gp_controllers_real_waiting))
                }
                // Only what GamePort does by itself is told here; forcing the Steam Frame's controls adds no message above.
                // Not when the developer's list is what puts them there: the game may well have controls for this device.
                if (mapping.automatic && mapping.listed == com.droiddeck.launcher.gameport.core.model.PresentedControllers.AUTO) {
                    // Told in a card of information, like the other notices of the page, not as a bare line of text.
                    Row(
                        Modifier.fillMaxWidth().glass(RoundedCornerShape(16.dp)).padding(horizontal = 16.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Icon(Icons.Filled.Info, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(24.dp))
                        Text(stringResource(R.string.gp_controllers_status_automatic), style = MaterialTheme.typography.bodyMedium)
                    }
                }
                // Nothing to remap while GamePort puts nothing on the controllers, nor when the Steam Frame's were asked for and the game was given its own table (the card says so).
                if (mapping.translated && !mapping.showsRealTable) {
                    Text(
                        stringResource(R.string.gp_controllers_explanation),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.widthIn(max = 720.dp),
                    )

                    Column(Modifier.fillMaxWidth().tourTarget(TourIds.CONTROLLERS_CARDS), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        // Ready-made mappings for the cases that come back from game to game: one touch instead of adding and removing links by hand.
                        var presetMenu by remember { mutableStateOf(false) }
                        // The automatic mapping is in effect while nothing is customised, even when it happens to match a preset: the choice shows "Automatic", not that preset.
                        val onAutomatic = !mapping.enabled || mapping.overrides.isEmpty()
                        // "Automatic" says which of the presets its mapping is, when it is one: the player sees what is chosen for them.
                        val autoPreset = remember(mapping.detected, mapping.listedMapping) { ControllerPreset.matching(mapping.copy(enabled = false, overrides = emptyMap()).allocation()) }
                        val autoLabel = autoPreset?.let { stringResource(R.string.gp_controllers_preset_auto_named, presetName(it)) } ?: stringResource(R.string.gp_controllers_preset_auto)
                        // The chosen preset is stored, not guessed: any hand-made retouch clears it, so a touched-up mapping shows "Custom".
                        val currentPreset = if (onAutomatic) null else mapping.chosenPreset
                        // Only the presets that change something for this game are offered: one that touches controls the game does not use would do nothing.
                        val offered = remember(mapping.detected) { ControllerPreset.entries.filter { it.changesFor(mapping.detected).isNotEmpty() } }
                        // What the game uses on the Steam Frame's controllers, above the mapping choices, folded until opened.
                        GameTableCompact(mapping)
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box {
                            GlassButton(onClick = { presetMenu = true }) {
                                Icon(Icons.Filled.Tune, null, modifier = Modifier.padding(end = 8.dp))
                                Text(
                                    stringResource(
                                        R.string.gp_controllers_preset_label,
                                        when {
                                            onAutomatic -> autoLabel
                                            currentPreset != null -> presetName(currentPreset)
                                            else -> stringResource(R.string.gp_controllers_preset_custom)
                                        },
                                    ),
                                )
                                Icon(Icons.Filled.ArrowDropDown, null)
                            }
                            BackdropMenu(expanded = presetMenu, onDismissRequest = { presetMenu = false }) {
                                DropdownMenuItem(
                                    text = {
                                        Column {
                                            Text(autoLabel)
                                            Text(stringResource(R.string.gp_controllers_preset_auto_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    },
                                    trailingIcon = { if (onAutomatic) Icon(Icons.Filled.Check, null) },
                                    onClick = { presetMenu = false; if (mapping.enabled) confirmingReset = true },
                                )
                                offered.forEach { preset ->
                                    DropdownMenuItem(
                                        text = {
                                            Column {
                                                Text(presetName(preset))
                                                Text(presetHint(preset), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            }
                                        },
                                        trailingIcon = { if (currentPreset == preset) Icon(Icons.Filled.Check, null) },
                                        // The preset replaces the links of its family and freezes the rest; the choice is remembered. One step, so one undo takes it back.
                                        onClick = { presetMenu = false; onPreset(preset) },
                                    )
                                }
                            }
                        }
                        // The mappings the player kept for this game: one touch to come back to one after trying another, and a mapping made by hand is no longer lost.
                        var profilesMenu by remember { mutableStateOf(false) }
                        // Only a customised mapping is kept: the automatic one is always one touch away.
                        val canSaveProfile = !onAutomatic
                        Box {
                            GlassButton(onClick = { profilesMenu = true }) {
                                Icon(Icons.Filled.Save, null, modifier = Modifier.padding(end = 8.dp))
                                Text(stringResource(R.string.gp_controllers_profiles_button, profiles.size))
                                Icon(Icons.Filled.ArrowDropDown, null)
                            }
                            BackdropMenu(expanded = profilesMenu, onDismissRequest = { profilesMenu = false }) {
                                DropdownMenuItem(
                                    text = {
                                        Column {
                                            Text(stringResource(R.string.gp_controllers_profiles_save))
                                            if (!canSaveProfile) Text(stringResource(R.string.gp_controllers_profiles_need_custom), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    },
                                    leadingIcon = { Icon(Icons.Filled.Save, null) },
                                    enabled = canSaveProfile,
                                    onClick = { profilesMenu = false; namingProfile = true },
                                )
                                if (profiles.isEmpty()) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.gp_controllers_profiles_empty), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) },
                                        enabled = false,
                                        onClick = {},
                                    )
                                }
                                profiles.forEach { profile ->
                                    DropdownMenuItem(
                                        text = { Text(profile.name) },
                                        // The profile the game has now carries a check: same links, same preset.
                                        leadingIcon = { if (!onAutomatic && profile.overrides == mapping.overrides) Icon(Icons.Filled.Check, null) },
                                        trailingIcon = {
                                            IconButton(onClick = { onDeleteProfile(profile.name) }) {
                                                Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.gp_controllers_profiles_delete, profile.name))
                                            }
                                        },
                                        onClick = { profilesMenu = false; onApplyProfile(profile) },
                                    )
                                }
                            }
                        }
                        }
                        // Undo and redo for every choice, and the side each controller is drawn on.
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            GlassButton(onClick = onUndo, enabled = canUndo) {
                                Icon(Icons.AutoMirrored.Filled.Undo, null, modifier = Modifier.padding(end = 8.dp))
                                Text(stringResource(R.string.gp_controllers_undo))
                            }
                            GlassButton(onClick = onRedo, enabled = canRedo) {
                                Icon(Icons.AutoMirrored.Filled.Redo, null, modifier = Modifier.padding(end = 8.dp))
                                Text(stringResource(R.string.gp_controllers_redo))
                            }
                            GlassButton(onClick = { confirmingReset = true }, enabled = mapping.overrides.isNotEmpty(), modifier = Modifier.tourTarget(TourIds.CONTROLLERS_RESET)) {
                                Icon(Icons.Filled.RestartAlt, null, modifier = Modifier.padding(end = 8.dp))
                                Text(stringResource(R.string.gp_controllers_reset))
                            }
                            Spacer(Modifier.weight(1f))
                            GlassButton(onClick = { deviceFirst = !deviceFirst }) {
                                Icon(Icons.Filled.SwapHoriz, null, modifier = Modifier.padding(end = 8.dp))
                                Text(stringResource(R.string.gp_controllers_swap))
                            }
                        }
                        ControllerStage(mapping, deviceFamily, focused, select, onToggleTarget = requestLink, deviceFirst = deviceFirst)
                        // The list stays available, folded in a card like the one of the keys the game uses: the same choices, for a screen reader or a finger that misses a small control.
                        val listShape = RoundedCornerShape(16.dp)
                        val listTurn by androidx.compose.animation.core.animateFloatAsState(if (showList) 180f else 0f, label = "list chevron")
                        Column(Modifier.fillMaxWidth().infoGlass(listShape).clip(listShape)) {
                            Row(
                                Modifier.fillMaxWidth().clickable { showList = !showList }.padding(horizontal = 16.dp, vertical = 14.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.AutoMirrored.Filled.List, contentDescription = null, tint = com.droiddeck.launcher.gameport.core.designsystem.KindBlue, modifier = Modifier.size(24.dp))
                                Text(stringResource(R.string.gp_controllers_list_show), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                                Icon(Icons.Filled.ExpandMore, contentDescription = null, modifier = Modifier.rotate(listTurn))
                            }
                            androidx.compose.animation.AnimatedVisibility(visible = showList) {
                                BoxWithConstraints(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
                                    val wide = maxWidth >= 720.dp
                                    val cards: @Composable (Modifier) -> Unit = { modifier ->
                                        ControllerCard(Hand.LEFT, mapping, selectFromList, modifier)
                                        ControllerCard(Hand.RIGHT, mapping, selectFromList, modifier)
                                    }
                                    if (wide) Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) { cards(Modifier.weight(1f)) }
                                    else Column(verticalArrangement = Arrangement.spacedBy(16.dp)) { cards(Modifier.fillMaxWidth()) }
                                }
                            }
                        }
                    }

                    if (feedback != null) ControllerFeedbackSections(mapping, feedback, onChoose)
                }
            }
        }
    }
}

internal val KEY_LINKED = Color(0xFF4CC38A)
internal val KEY_UNLINKED = Color(0xFFFF9800)

/** A colour dot and its meaning, under the panels. */
@Composable
internal fun KeyLegend(color: Color, text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(color))
        Text(text, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * Second proposal for the table of the game, under the first: dense round keys (a stick, letters, arrows, short words) with a ring that says whether the control goes to a button of this
 * device, many to a line. Hovering or touching one opens the card with the button it goes to, the arrow drawn large.
 */
@Composable
internal fun GameTableCompact(mapping: ControllerMapping) {
    val translated = mapping.translated && mapping.detected.isNotEmpty()
    val controls = (if (translated) mapping.detected else mapping.tableControls).filter { it.group != "thumbrest" }
    if (controls.isEmpty()) return
    var open by remember { mutableStateOf(false) }
    val turn by androidx.compose.animation.core.animateFloatAsState(if (open) 180f else 0f, label = "compact chevron")
    val shape = RoundedCornerShape(16.dp)
    Column(Modifier.fillMaxWidth().infoGlass(shape).clip(shape)) {
        Row(
            Modifier.fillMaxWidth().clickable { open = !open }.padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Filled.SportsEsports, contentDescription = null, tint = com.droiddeck.launcher.gameport.core.designsystem.KindBlue, modifier = Modifier.size(24.dp))
            Text(stringResource(R.string.gp_controllers_game_table_b_title), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            Icon(Icons.Filled.ExpandMore, contentDescription = null, modifier = Modifier.rotate(turn))
        }
        androidx.compose.animation.AnimatedVisibility(visible = open) {
            Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val hands = listOf(Hand.LEFT, Hand.RIGHT).map { hand ->
                        hand to controls.filter { it.hand == hand }.sortedBy { ORDER.indexOf(it.group).let { i -> if (i < 0) ORDER.size else i } }
                    }.filter { it.second.isNotEmpty() }
                    val panel: @Composable (Hand, List<ControlRef>, Modifier) -> Unit = { hand, ofHand, modifier ->
                        Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(stringResource(if (hand == Hand.LEFT) R.string.gp_controllers_left else R.string.gp_controllers_right), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                            androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                ofHand.forEach { source -> CompactKey(source, if (translated) mapping.targetsFor(source) else null) }
                            }
                        }
                    }
                    if (maxWidth >= 560.dp && hands.size > 1) {
                        Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) { hands.forEach { (hand, ofHand) -> panel(hand, ofHand, Modifier.weight(1f)) } }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) { hands.forEach { (hand, ofHand) -> panel(hand, ofHand, Modifier.fillMaxWidth()) } }
                    }
                }
                if (translated) Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    KeyLegend(KEY_LINKED, stringResource(R.string.gp_controllers_game_table_linked))
                    KeyLegend(KEY_UNLINKED, stringResource(R.string.gp_controllers_game_table_unlinked))
                }
            }
        }
    }
}

/** What a compact key shows: an icon for the menu and the pad's directions, the letter of a face button, a short word for the rest. */
@Composable
private fun CompactKeySymbol(group: String, color: Color) {
    val icon: androidx.compose.ui.graphics.vector.ImageVector? = when (group) {
        "menu" -> Icons.Filled.Menu
        "dpad_up" -> Icons.Filled.ArrowUpward
        "dpad_down" -> Icons.Filled.ArrowDownward
        "dpad_left" -> Icons.AutoMirrored.Filled.ArrowBack
        "dpad_right" -> Icons.AutoMirrored.Filled.ArrowForward
        else -> null
    }
    if (icon != null) Icon(icon, contentDescription = controlLabel(group), tint = color, modifier = Modifier.size(24.dp))
    else Text(
        when (group) {
            "a", "b", "x", "y" -> group.uppercase()
            "thumbstick" -> stringResource(R.string.gp_controllers_key_stick)
            "view" -> stringResource(R.string.gp_controllers_key_view)
            "trigger" -> stringResource(R.string.gp_controllers_key_trigger)
            "squeeze" -> stringResource(R.string.gp_controllers_key_squeeze)
            "bumper", "shoulder" -> stringResource(R.string.gp_controllers_key_bumper)
            else -> controlLabel(group).take(4)
        },
        style = MaterialTheme.typography.titleSmall,
        color = color,
        maxLines = 1,
    )
}

/** A compact key: a round key of one size for all, its symbol, a ring green when linked and orange when linked to nothing; the card with its destination opens on hover or touch. */
@Composable
internal fun CompactKey(source: ControlRef, targets: List<ControlRef>?, keySize: androidx.compose.ui.unit.Dp = 52.dp) {
    val interaction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var pinned by remember { mutableStateOf(false) }
    val state = when {
        targets == null -> Color.White.copy(alpha = 0.55f)
        targets.isEmpty() -> KEY_UNLINKED
        else -> KEY_LINKED
    }
    val shape = if (source.group.startsWith("dpad") || source.group in listOf("trigger", "bumper", "shoulder", "squeeze")) RoundedCornerShape(14.dp) else CircleShape
    Box {
        Box(
            Modifier
                .size(keySize)
                .clip(shape)
                .background(Color.White.copy(alpha = 0.07f))
                .border(2.dp, state, shape)
                .hoverable(interaction)
                .clickable(interactionSource = interaction, indication = null) { pinned = !pinned },
            contentAlignment = Alignment.Center,
        ) { CompactKeySymbol(source.group, Color.White) }
        if ((hovered || pinned) && targets != null) KeyCard(source, targets) { pinned = false }
    }
}

/** The card that opens under a key: its name, then an arrow drawn large and the buttons of this device it goes to (or that it goes nowhere). */
@Composable
private fun KeyCard(source: ControlRef, targets: List<ControlRef>, onDismiss: () -> Unit) {
    val gap = with(LocalDensity.current) { 6.dp.roundToPx() }
    val colors = LocalBackdropColors.current.toList()
    androidx.compose.ui.window.Popup(
        popupPositionProvider = remember(gap) {
            object : androidx.compose.ui.window.PopupPositionProvider {
                override fun calculatePosition(anchorBounds: androidx.compose.ui.unit.IntRect, windowSize: androidx.compose.ui.unit.IntSize, layoutDirection: androidx.compose.ui.unit.LayoutDirection, popupContentSize: androidx.compose.ui.unit.IntSize) =
                    androidx.compose.ui.unit.IntOffset(
                        (anchorBounds.left + (anchorBounds.width - popupContentSize.width) / 2).coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0)),
                        anchorBounds.bottom + gap,
                    )
            }
        },
        onDismissRequest = onDismiss,
    ) {
        val card = RoundedCornerShape(14.dp)
        Row(
            Modifier.background(Brush.linearGradient(colors), card).background(GlassFill, card).border(1.dp, GlassBorder, card).padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlassChip(label = controlLabel(source.group), contentColor = Color.White)
            if (targets.isEmpty()) {
                Icon(Icons.Filled.LinkOff, contentDescription = null, tint = KEY_UNLINKED, modifier = Modifier.size(22.dp))
                Text(stringResource(R.string.gp_controllers_game_table_goes_nowhere), style = MaterialTheme.typography.bodySmall, color = KEY_UNLINKED)
            } else {
                Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null, tint = KEY_LINKED, modifier = Modifier.size(28.dp))
                targets.forEach { GlassChip(label = targetLabel(it), contentColor = Color.White) }
            }
        }
    }
}

/** A link the player asked for that would sit next to existing ones: [goesTo] are where its control already goes, [triggers] the controls its button already triggers. */
private data class LinkConflict(val source: ControlRef, val target: ControlRef, val goesTo: List<ControlRef>, val triggers: List<ControlRef>)

@Composable
private fun ControllerCard(hand: Hand, mapping: ControllerMapping, onSelect: (ControlRef) -> Unit, modifier: Modifier) {
    val controls = mapping.detected.filter { it.hand == hand && it.group != "thumbrest" }.sortedBy { ORDER.indexOf(it.group).let { i -> if (i < 0) ORDER.size else i } }
    Column(modifier.glass(RoundedCornerShape(18.dp)).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(if (hand == Hand.LEFT) R.string.gp_controllers_left else R.string.gp_controllers_right), style = MaterialTheme.typography.titleLarge)
        if (controls.isEmpty()) Text(stringResource(R.string.gp_controllers_none), color = MaterialTheme.colorScheme.onSurfaceVariant)
        controls.forEach { source ->
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { onSelect(source) }.padding(horizontal = 10.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(controlLabel(source.group), modifier = Modifier.weight(1f))
                val targets = mapping.targetsFor(source)
                val color = Color.White
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (targets.isEmpty()) GlassChip(label = stringResource(R.string.gp_controllers_nothing), contentColor = color)
                    targets.forEach { GlassChip(label = targetLabel(it), contentColor = color) }
                    // Adding a button: the same window, where more than one can be ticked.
                    Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.gp_controllers_add), tint = color, modifier = Modifier.size(20.dp))
                }
            }
        }
    }
}

@Composable
internal fun presetName(preset: ControllerPreset): String = stringResource(
    when (preset) {
        ControllerPreset.FACE_BUTTONS -> R.string.gp_controllers_preset_faces
        ControllerPreset.DPAD_VERTICAL -> R.string.gp_controllers_preset_dpad_vertical
        ControllerPreset.DPAD_HORIZONTAL -> R.string.gp_controllers_preset_dpad_horizontal
    },
)

@Composable
private fun presetHint(preset: ControllerPreset): String = stringResource(
    when (preset) {
        ControllerPreset.FACE_BUTTONS -> R.string.gp_controllers_preset_faces_hint
        ControllerPreset.DPAD_VERTICAL -> R.string.gp_controllers_preset_dpad_vertical_hint
        ControllerPreset.DPAD_HORIZONTAL -> R.string.gp_controllers_preset_dpad_horizontal_hint
    },
)

@Composable
internal fun controlLabel(group: String): String = when (group) {
    "trigger" -> stringResource(R.string.gp_control_trigger)
    "squeeze" -> stringResource(R.string.gp_control_squeeze)
    "thumbstick" -> stringResource(R.string.gp_control_thumbstick)
    "menu" -> stringResource(R.string.gp_control_menu)
    "view" -> stringResource(R.string.gp_control_view)
    "bumper", "shoulder" -> stringResource(R.string.gp_control_bumper)
    "thumbrest" -> stringResource(R.string.gp_control_thumbrest)
    "system" -> stringResource(R.string.gp_control_system)
    "dpad_up" -> stringResource(R.string.gp_control_dpad_up)
    "dpad_down" -> stringResource(R.string.gp_control_dpad_down)
    "dpad_left" -> stringResource(R.string.gp_control_dpad_left)
    "dpad_right" -> stringResource(R.string.gp_control_dpad_right)
    "a", "b", "x", "y" -> stringResource(R.string.gp_control_button, group.uppercase())
    else -> group.replace('_', ' ').replaceFirstChar { it.uppercase() }
}

@Composable
internal fun targetLabel(target: ControlRef): String =
    stringResource(R.string.gp_controllers_target, stringResource(if (target.hand == Hand.LEFT) R.string.gp_controllers_left_short else R.string.gp_controllers_right_short), controlLabel(target.group))

/**
 * The switch that makes the game use Valve's plugin for the Steam Frame: its title, what it unlocks, and that a change patches the game again. The whole row is the switch (one target and
 * one name for a screen reader); it waits while the game is being patched.
 */
@Composable
private fun FramePluginChoice(on: Boolean, enabled: Boolean, work: com.droiddeck.launcher.gameport.core.model.InstallState?, onChange: (Boolean) -> Unit) {
    Column(Modifier.fillMaxWidth().widthIn(max = 720.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
    Row(
        Modifier.fillMaxWidth().widthIn(max = 720.dp).glass(RoundedCornerShape(16.dp))
            .toggleable(value = on, enabled = enabled, role = androidx.compose.ui.semantics.Role.Switch, onValueChange = onChange)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.gp_controllers_plugin_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.gp_controllers_plugin_legend), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        androidx.compose.material3.Switch(checked = on, onCheckedChange = null, enabled = enabled)
    }
    if (work != null) FramePluginProgress(work)
    }
}

/** What happens while the game is patched again, in words and with a bar: why the switch waits, and what is expected of the player when Android asks for something. */
@Composable
private fun FramePluginProgress(work: com.droiddeck.launcher.gameport.core.model.InstallState) {
    val installing = work as? com.droiddeck.launcher.gameport.core.model.InstallState.Installing
    val confirm = installing?.step == com.droiddeck.launcher.gameport.core.model.InstallStep.AWAITING_CONFIRMATION
    val fraction: Float? = when (work) {
        is com.droiddeck.launcher.gameport.core.model.InstallState.Downloading -> work.progress
        is com.droiddeck.launcher.gameport.core.model.InstallState.Installing -> if (work.step == com.droiddeck.launcher.gameport.core.model.InstallStep.COPYING) work.progress else null
        else -> null
    }
    val text = when {
        confirm -> R.string.gp_controllers_plugin_busy_confirm
        work is com.droiddeck.launcher.gameport.core.model.InstallState.Patching -> R.string.gp_controllers_plugin_busy_patching
        installing != null -> R.string.gp_controllers_plugin_busy_installing
        else -> R.string.gp_controllers_plugin_busy_other
    }
    Column(Modifier.fillMaxWidth().infoGlass(RoundedCornerShape(14.dp)).padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(text), style = MaterialTheme.typography.bodyMedium)
        if (confirm) Unit else if (fraction != null) androidx.compose.material3.LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
        else androidx.compose.material3.LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    }
}

/** A notice in orange for what is missing on the game's side (here, a patch that does not tell which tables the game has): a small wrench, the one of the patch button, and a short text. */
@Composable
private fun PatchNotice(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector = Icons.Filled.Build) {
    val shape = RoundedCornerShape(14.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .widthIn(max = 720.dp)
            .clip(shape)
            .background(NoteColors.Orange.copy(alpha = 0.10f))
            .border(1.dp, NoteColors.Orange.copy(alpha = 0.45f), shape)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = NoteColors.Orange, modifier = Modifier.size(18.dp))
        Text(text, color = NoteColors.OrangeText, style = MaterialTheme.typography.bodyMedium)
    }
}

/** The words for each table of the game that can be put forward, and what it means at the next start. */
private fun tableName(choice: com.droiddeck.launcher.gameport.core.model.PresentedControllers): Int = when (choice) {
    com.droiddeck.launcher.gameport.core.model.PresentedControllers.AUTO -> R.string.gp_controllers_preset_auto
    com.droiddeck.launcher.gameport.core.model.PresentedControllers.FRAME -> R.string.gp_controllers_kind_frame
    com.droiddeck.launcher.gameport.core.model.PresentedControllers.TOUCH -> R.string.gp_controllers_kind_touch
}

private fun tableHint(choice: com.droiddeck.launcher.gameport.core.model.PresentedControllers): Int = when (choice) {
    com.droiddeck.launcher.gameport.core.model.PresentedControllers.AUTO -> R.string.gp_controllers_table_auto_hint
    com.droiddeck.launcher.gameport.core.model.PresentedControllers.FRAME -> R.string.gp_controllers_table_frame_hint
    com.droiddeck.launcher.gameport.core.model.PresentedControllers.TOUCH -> R.string.gp_controllers_table_touch_hint
}

/**
 * Which table of the game is read, as a drop-down: its button says the one in use and each entry says in small letters what it means. For "Automatic", the controllers and the profile the
 * game was read through at its last start, once known.
 */
@Composable
private fun TableChoice(
    offered: List<com.droiddeck.launcher.gameport.core.model.PresentedControllers>,
    selected: com.droiddeck.launcher.gameport.core.model.PresentedControllers,
    used: ControllerChoiceState.UsedTable?,
    completedByFrame: Boolean,
    withPlugin: Boolean,
    onChoose: (com.droiddeck.launcher.gameport.core.model.PresentedControllers) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    // The table the game is read through, and, when GamePort added to it controls that only the Steam Frame's table of the game has (the d-pad, X and Y of the right hand), that it did.
    val autoName = used?.let {
        stringResource(if (completedByFrame) R.string.gp_controllers_auto_detail_completed else if (withPlugin) R.string.gp_controllers_auto_detail_plugin else R.string.gp_controllers_auto_detail, stringResource(kindName(it.kind)))
    } ?: stringResource(R.string.gp_controllers_preset_auto)
    Box {
        GlassButton(onClick = { open = true }) {
            Text(stringResource(R.string.gp_controllers_table_label, if (selected == com.droiddeck.launcher.gameport.core.model.PresentedControllers.AUTO) autoName else stringResource(tableName(selected))))
            Icon(Icons.Filled.ArrowDropDown, null)
        }
        BackdropMenu(expanded = open, onDismissRequest = { open = false }) {
            offered.forEach { choice ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(stringResource(tableName(choice)))
                            Text(stringResource(tableHint(choice)), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    },
                    trailingIcon = { if (choice == selected) Icon(Icons.Filled.Check, null) },
                    onClick = { open = false; onChoose(choice) },
                )
            }
        }
    }
}

/**
 * What the game really binds on the table it is read through, when nothing of the Steam Frame's is translated (its own table for this device, or the Touch's): the profile it came
 * from and, for each hand, the controls it uses. Read only: the choice of the Steam Frame's controls, above, is what opens the mapping.
 */
@Composable
private fun RealTableCard(mapping: ControllerMapping, canChoose: Boolean) {
    val byHand = remember(mapping.tableControls) {
        mapping.tableControls
            .sortedWith(compareBy({ it.hand.ordinal }, { ORDER.indexOf(it.group).let { i -> if (i < 0) ORDER.size else i } }, { it.group }))
            .groupBy { it.hand }
    }
    Column(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(16.dp)).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(stringResource(R.string.gp_controllers_real_title), style = MaterialTheme.typography.titleMedium)
        Text(
            stringResource(R.string.gp_controllers_real_profile, mapping.table.removePrefix("/interaction_profiles/")),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        byHand.forEach { (hand, controls) ->
            Text(
                stringResource(
                    R.string.gp_controllers_real_hand,
                    stringResource(if (hand == Hand.LEFT) R.string.gp_controllers_left else R.string.gp_controllers_right),
                    controls.map { controlLabel(it.group) }.joinToString(", "),
                ),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        // The way to the Steam Frame's controls is only mentioned when the menu that offers them is on the page.
        Text(stringResource(if (mapping.effective == com.droiddeck.launcher.gameport.core.model.PresentedControllers.FRAME) R.string.gp_controllers_real_hint_fallback else if (mapping.used == "touch") R.string.gp_controllers_real_hint_touch else if (canChoose) R.string.gp_controllers_real_hint else R.string.gp_controllers_real_hint_alone), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
}

private val ORDER = listOf("thumbstick", "trigger", "squeeze", "bumper", "shoulder", "a", "b", "x", "y", "menu", "view", "dpad_up", "dpad_down", "dpad_left", "dpad_right")
