package com.droiddeck.launcher.gameport.feature.game

import com.droiddeck.launcher.R

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): feature/game/app/gameport/feature/game/GameCompatScreen.kt

import com.droiddeck.launcher.gameport.core.designsystem.TourIds
import com.droiddeck.launcher.gameport.core.designsystem.tourTarget
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Spacer
import com.droiddeck.launcher.gameport.core.designsystem.GlassButton
import kotlin.math.roundToInt
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.gameport.di.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.droiddeck.launcher.gameport.core.designsystem.PillTabs
import com.droiddeck.launcher.gameport.core.designsystem.PageHeader
import com.droiddeck.launcher.gameport.core.model.PassthroughMode
import com.droiddeck.launcher.gameport.core.model.RecenterMode
import com.droiddeck.launcher.gameport.core.designsystem.glass

/**
 * What the player can turn on when a game does not work as it should, all in one place. Each switch is off until chosen; what GamePort did by itself is
 * told under the switch it concerns, and only when it did.
 */
@Composable
fun GameCompatScreen(onBack: () -> Unit, viewModel: GameCompatViewModel = hiltViewModel()) {
    val mapping by viewModel.mapping.collectAsStateWithLifecycle()
    val settings by viewModel.gameSettings.collectAsStateWithLifecycle()
    val stageFallback by viewModel.stageFallback.collectAsStateWithLifecycle()
    val gameName by viewModel.gameName.collectAsStateWithLifecycle()
    val showOpenInVr by viewModel.showOpenInVr.collectAsStateWithLifecycle()
    val showOvrPluginStandIn by viewModel.showOvrPluginStandIn.collectAsStateWithLifecycle()
    val renameNeeded by viewModel.renameNeeded.collectAsStateWithLifecycle()
    val showHandTilt by viewModel.showHandTilt.collectAsStateWithLifecycle()
    GameCompatContent(mapping, settings, stageFallback, gameName, onBack, viewModel::onUseFrameChanged, viewModel::onRecenterChosen, showOpenInVr, viewModel::onOpenInVrChosen, showOvrPluginStandIn, viewModel::onOvrPluginStandInChosen, viewModel::onPassthroughChosen, viewModel.passthroughListed, viewModel.showEyeFoveation, viewModel::onEyeFoveationChosen, viewModel.showHaptics, viewModel::onHapticsChosen, viewModel::onPackageNameChosen, viewModel.refusesReSignedGames, renameNeeded, viewModel.controllerDeviceFamily, showPicoDisguise = viewModel.showPicoDisguise, onPicoDisguiseChosen = viewModel::onPicoDisguiseChosen, onAllFilesAccessChosen = viewModel::onAllFilesAccessChosen,
        showHandTilt = showHandTilt, onHandTiltChosen = viewModel::onHandTiltChosen, onLanguageChosen = viewModel::onLanguageChosen,
        onWorkaroundChosen = viewModel::onWorkaroundChosen, workarounds = viewModel.workarounds)
}

/** The page of the options, from what it shows: the screen feeds it from the game, the tour of the page feeds it made-up values. */
@Composable
internal fun GameCompatContent(
    mapping: com.droiddeck.launcher.gameport.core.model.ControllerMapping,
    settings: com.droiddeck.launcher.gameport.core.model.GameSettings,
    stageFallback: Boolean,
    gameName: String,
    onBack: () -> Unit,
    onUseFrameChanged: (Boolean) -> Unit,
    onRecenterChosen: (RecenterMode) -> Unit,
    showOpenInVr: Boolean = false,
    onOpenInVrChosen: (Boolean) -> Unit = {},
    showOvrPluginStandIn: Boolean = false,
    onOvrPluginStandInChosen: (Boolean) -> Unit = {},
    onPassthroughChosen: (PassthroughMode) -> Unit = {},
    passthroughListed: Boolean = false,
    showEyeFoveation: Boolean = false,
    onEyeFoveationChosen: (com.droiddeck.launcher.gameport.core.model.EyeFoveationMode) -> Unit = {},
    showHaptics: Boolean = false,
    onHapticsChosen: (Int) -> Unit = {},
    onPackageNameChosen: (com.droiddeck.launcher.gameport.core.model.PackageNameMode) -> Unit = {},
    refusesReSignedGames: Boolean = false,
    renameNeeded: Boolean = false,
    deviceFamily: String? = null,
    showPicoDisguise: Boolean = false,
    onPicoDisguiseChosen: (Boolean) -> Unit = {},
    onAllFilesAccessChosen: (Boolean) -> Unit = {},
    showHandTilt: Boolean = false,
    onHandTiltChosen: (com.droiddeck.launcher.gameport.core.model.HandTilt) -> Unit = {},
    onLanguageChosen: (String) -> Unit = {},
    onWorkaroundChosen: (String, com.droiddeck.launcher.gameport.core.model.WorkaroundMode) -> Unit = { _, _ -> },
    workarounds: List<WorkaroundRow> = emptyList(),
) {
    val choice = ControllerChoiceState.of(mapping, deviceFamily)
    Scaffold { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 32.dp)) {
            PageHeader(onBack, stringResource(R.string.gp_gamecompat_title), gameName, tour = com.droiddeck.launcher.gameport.core.model.TourKind.GAME_COMPAT) {
                Icon(Icons.Filled.Build, contentDescription = null, tint = com.droiddeck.launcher.gameport.core.designsystem.KindBlue, modifier = Modifier.size(52.dp))
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                ChoiceBox(
                    modifier = Modifier.tourTarget(TourIds.GAMECOMPAT_RECENTER),
                    title = stringResource(R.string.gp_gamecompat_recenter),
                    legend = stringResource(R.string.gp_gamecompat_recenter_legend),
                    labels = listOf(R.string.gp_gamecompat_mode_auto, R.string.gp_gamecompat_mode_on, R.string.gp_gamecompat_mode_off).map { stringResource(it) },
                    selected = settings.recenter.ordinal,
                    onSelect = { onRecenterChosen(RecenterMode.entries[it]) },
                    // What GamePort did by itself, said only when it did.
                    note = stringResource(R.string.gp_gamecompat_recenter_auto).takeIf { stageFallback && settings.recenter == RecenterMode.AUTO },
                )
                ChoiceBox(
                    title = stringResource(R.string.gp_gamecompat_passthrough),
                    legend = stringResource(R.string.gp_gamecompat_passthrough_legend),
                    labels = listOf(R.string.gp_gamecompat_mode_auto, R.string.gp_gamecompat_mode_on, R.string.gp_gamecompat_mode_off).map { stringResource(it) },
                    selected = settings.passthrough.ordinal,
                    onSelect = { onPassthroughChosen(PassthroughMode.entries[it]) },
                    note = stringResource(R.string.gp_gamecompat_passthrough_auto).takeIf { passthroughListed && settings.passthrough == PassthroughMode.AUTO },
                )
                ChoiceBox(
                    title = stringResource(R.string.gp_gamecompat_package_name),
                    legend = stringResource(R.string.gp_gamecompat_package_name_legend),
                    labels = listOf(R.string.gp_gamecompat_mode_auto, R.string.gp_gamecompat_mode_on, R.string.gp_gamecompat_mode_off).map { stringResource(it) },
                    selected = settings.packageName.ordinal,
                    onSelect = { onPackageNameChosen(com.droiddeck.launcher.gameport.core.model.PackageNameMode.entries[it]) },
                    note = stringResource(R.string.gp_gamecompat_package_name_auto).takeIf { refusesReSignedGames && settings.packageName == com.droiddeck.launcher.gameport.core.model.PackageNameMode.AUTO },
                    warning = when {
                        refusesReSignedGames && settings.packageName == com.droiddeck.launcher.gameport.core.model.PackageNameMode.OFF -> stringResource(R.string.gp_gamecompat_package_name_refused)
                        renameNeeded -> stringResource(R.string.gp_gamecompat_package_name_warning)
                        else -> null
                    },
                )
                if (showEyeFoveation) ChoiceBox(
                    title = stringResource(R.string.gp_gamecompat_eye_foveation),
                    legend = stringResource(R.string.gp_gamecompat_eye_foveation_legend),
                    labels = listOf(R.string.gp_gamecompat_mode_auto, R.string.gp_gamecompat_mode_on, R.string.gp_gamecompat_mode_off).map { stringResource(it) },
                    selected = settings.eyeFoveation.ordinal,
                    onSelect = { onEyeFoveationChosen(com.droiddeck.launcher.gameport.core.model.EyeFoveationMode.entries[it]) },
                )
                if (showHaptics) ChoiceBox(
                    title = stringResource(R.string.gp_gamecompat_haptics),
                    legend = stringResource(R.string.gp_gamecompat_haptics_legend),
                    labels = listOf(R.string.gp_gamecompat_haptics_normal, R.string.gp_gamecompat_haptics_light, R.string.gp_gamecompat_haptics_strong, R.string.gp_gamecompat_mode_off).map { stringResource(it) },
                    selected = com.droiddeck.launcher.gameport.core.model.HapticsStrength.CHOICES.indexOf(settings.hapticsPercent).coerceAtLeast(0),
                    onSelect = { onHapticsChosen(com.droiddeck.launcher.gameport.core.model.HapticsStrength.CHOICES[it]) },
                )
                // The words come from the developer's console, in French or in English.
                val french = androidx.compose.ui.platform.LocalConfiguration.current.locales[0].language == "fr"
                workarounds.forEach { row ->
                    ChoiceBox(
                        title = row.text.name(french),
                        legend = row.text.text(french),
                        labels = listOf(R.string.gp_gamecompat_mode_auto, R.string.gp_gamecompat_mode_on, R.string.gp_gamecompat_mode_off).map { stringResource(it) },
                        selected = (settings.workarounds[row.id] ?: com.droiddeck.launcher.gameport.core.model.WorkaroundMode.AUTO).ordinal,
                        onSelect = { onWorkaroundChosen(row.id, com.droiddeck.launcher.gameport.core.model.WorkaroundMode.entries[it]) },
                        note = stringResource(R.string.gp_gamecompat_workaround_auto).takeIf { row.listed && (settings.workarounds[row.id] ?: com.droiddeck.launcher.gameport.core.model.WorkaroundMode.AUTO) == com.droiddeck.launcher.gameport.core.model.WorkaroundMode.AUTO },
                    )
                }
                LanguageBox(settings.language, onLanguageChosen)
                if (showHandTilt) HandTiltBox(settings.handTilt, onHandTiltChosen)
                if (showOpenInVr) ChoiceBox(
                    title = stringResource(R.string.gp_gamecompat_open_in_vr),
                    legend = stringResource(R.string.gp_gamecompat_open_in_vr_legend),
                    labels = listOf(R.string.gp_gamecompat_mode_auto, R.string.gp_gamecompat_mode_off).map { stringResource(it) },
                    selected = if (settings.openInVr) 0 else 1,
                    onSelect = { onOpenInVrChosen(it == 0) },
                )
                if (showOvrPluginStandIn) ChoiceBox(
                    title = stringResource(R.string.gp_gamecompat_ovrplugin),
                    legend = stringResource(R.string.gp_gamecompat_ovrplugin_legend),
                    labels = listOf(R.string.gp_gamecompat_mode_auto, R.string.gp_gamecompat_mode_off).map { stringResource(it) },
                    selected = if (settings.ovrPluginStandIn) 0 else 1,
                    onSelect = { onOvrPluginStandInChosen(it == 0) },
                )
                if (showPicoDisguise) ChoiceBox(
                    title = stringResource(R.string.gp_gamecompat_pico_disguise),
                    legend = stringResource(R.string.gp_gamecompat_pico_disguise_legend),
                    labels = listOf(R.string.gp_gamecompat_mode_off, R.string.gp_gamecompat_mode_on).map { stringResource(it) },
                    selected = if (settings.picoDisguise) 1 else 0,
                    onSelect = { onPicoDisguiseChosen(it == 1) },
                )
                ChoiceBox(
                    title = stringResource(R.string.gp_gamecompat_all_files),
                    legend = stringResource(R.string.gp_gamecompat_all_files_legend),
                    labels = listOf(R.string.gp_gamecompat_mode_off, R.string.gp_gamecompat_mode_on).map { stringResource(it) },
                    selected = if (settings.allFilesAccess) 1 else 0,
                    onSelect = { onAllFilesAccessChosen(it == 1) },
                )
                // The choice of the controls is on the page of the controllers, where it shows what each button does: it is not repeated here. Only a game whose tables are not known yet
                // (nothing to choose between) keeps the switch that forces the Steam Frame's controls.
                if (!choice.choosable) {
                    OptionBox(
                        title = stringResource(R.string.gp_controllers_use_frame),
                        legend = stringResource(R.string.gp_controllers_use_frame_legend),
                        checked = mapping.useFrame,
                        onChecked = onUseFrameChanged,
                        // Only when the game ran and the layer saw no control for the Steam Frame's controllers.
                        warning = stringResource(R.string.gp_controllers_use_frame_warning).takeIf { mapping.useFrame && mapping.noFrameControls },
                        hint = stringResource(R.string.gp_controllers_offered_waiting).takeIf { choice.waitingForLaunch },
                    )
                }
            }
        }
    }
}

/** The language the game is told: the device's own (automatic) or one of Steam's, from a list. */
@Composable
private fun LanguageBox(chosen: String, onChosen: (String) -> Unit) {
    var open by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    val automatic = stringResource(R.string.gp_gamecompat_mode_auto)
    Column(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(16.dp)).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.gp_gamecompat_language), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            androidx.compose.foundation.layout.Box {
                com.droiddeck.launcher.gameport.core.designsystem.GlassButton(onClick = { open = true }) {
                    Text(com.droiddeck.launcher.gameport.core.model.SteamLanguage.choices.firstOrNull { it.first == chosen }?.second ?: automatic)
                    androidx.compose.material3.Icon(Icons.Filled.ArrowDropDown, null)
                }
                com.droiddeck.launcher.gameport.core.designsystem.BackdropMenu(expanded = open, onDismissRequest = { open = false }) {
                    (listOf("" to automatic) + com.droiddeck.launcher.gameport.core.model.SteamLanguage.choices).forEach { (key, label) ->
                        androidx.compose.material3.DropdownMenuItem(text = { Text(label) }, onClick = { open = false; onChosen(key) })
                    }
                }
            }
        }
        Text(stringResource(R.string.gp_gamecompat_language_legend), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** A choice among a few, always showing which is taken, with its legend. The first is the automatic one, where GamePort decides. */
@Composable
internal fun ChoiceBox(modifier: Modifier = Modifier, title: String, legend: String, labels: List<String>, selected: Int, onSelect: (Int) -> Unit, note: String? = null, warning: String? = null, accent: Color = CompatOrange, titleEnd: String? = null, fitLabels: Boolean = false, icon: androidx.compose.ui.graphics.vector.ImageVector? = null, extra: (@Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit)? = null, onTitleLine: Boolean = labels.size <= 3, iconTint: Color = com.droiddeck.launcher.gameport.core.designsystem.KindBlue) {
    val card = RoundedCornerShape(16.dp)
    Column(
        modifier.fillMaxWidth().glass(card).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // With few choices the tabs stand on the title's line, to the right; with more, under the legend, across the card.
        val inline = onTitleLine
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (icon != null) Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(22.dp))
            Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            if (titleEnd != null) Text(titleEnd, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.titleMedium)
            if (inline) PillTabs(labels, selected, onSelect, Modifier.width((labels.sumOf { it.length + 6 } * 9).dp), fitLabels = true)
        }
        Text(legend, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        if (!inline) PillTabs(labels, selected, onSelect, Modifier.fillMaxWidth(), fitLabels = fitLabels)
        if (note != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                Icon(Icons.Filled.Info, contentDescription = null, tint = accent, modifier = Modifier.size(20.dp))
                Text(note, color = accent, style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (warning != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                Icon(Icons.Filled.Warning, contentDescription = null, tint = accent, modifier = Modifier.size(20.dp))
                Text(warning, color = accent, style = MaterialTheme.typography.bodySmall)
            }
        }
        // What goes with the choice, inside the same card.
        extra?.invoke(this)
    }
}

/**
 * The tilt of the hands of a game that follows the palm: three sliders, in degrees, and a button that takes it back to none. Offered only for a game the layer saw bind a palm pose,
 * and none by default. A slider is committed when released (a drag does not write the settings at each step); a running game takes the change within a second.
 */
@Composable
private fun HandTiltBox(tilt: com.droiddeck.launcher.gameport.core.model.HandTilt, onChosen: (com.droiddeck.launcher.gameport.core.model.HandTilt) -> Unit) {
    Column(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(16.dp)).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(Icons.Filled.Build, contentDescription = null, tint = com.droiddeck.launcher.gameport.core.designsystem.KindBlue, modifier = Modifier.size(22.dp))
            Text(stringResource(R.string.gp_gamecompat_hand_tilt), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        }
        Text(stringResource(R.string.gp_gamecompat_hand_tilt_legend), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        TiltRow(stringResource(R.string.gp_gamecompat_hand_tilt_pitch), tilt.pitch) { onChosen(tilt.copy(pitch = it)) }
        TiltRow(stringResource(R.string.gp_gamecompat_hand_tilt_yaw), tilt.yaw) { onChosen(tilt.copy(yaw = it)) }
        TiltRow(stringResource(R.string.gp_gamecompat_hand_tilt_roll), tilt.roll) { onChosen(tilt.copy(roll = it)) }
        GlassButton(onClick = { onChosen(com.droiddeck.launcher.gameport.core.model.HandTilt.NONE) }, enabled = !tilt.isNone) {
            Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.gp_gamecompat_hand_tilt_reset))
        }
    }
}

@Composable
private fun TiltRow(label: String, value: Int, onChosen: (Int) -> Unit) {
    var shown by remember(value) { mutableFloatStateOf(value.toFloat()) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.widthIn(min = 140.dp))
        Slider(
            value = shown,
            onValueChange = { shown = it },
            onValueChangeFinished = { onChosen(com.droiddeck.launcher.gameport.core.model.HandTilt.clamp(shown.roundToInt())) },
            valueRange = -com.droiddeck.launcher.gameport.core.model.HandTilt.LIMIT.toFloat()..com.droiddeck.launcher.gameport.core.model.HandTilt.LIMIT.toFloat(),
            modifier = Modifier.weight(1f),
            colors = SliderDefaults.colors(
                thumbColor = com.droiddeck.launcher.gameport.core.designsystem.KindBlue,
                activeTrackColor = com.droiddeck.launcher.gameport.core.designsystem.KindBlue,
                inactiveTrackColor = Color.White.copy(alpha = 0.25f),
            ),
        )
        Text("${shown.roundToInt()}°", style = MaterialTheme.typography.titleMedium, modifier = Modifier.widthIn(min = 56.dp))
    }
}

/** A switch with its legend. A [warning], in orange with a mark, says a doubt about the switch. */
@Composable
private fun OptionBox(
    modifier: Modifier = Modifier,
    title: String,
    legend: String,
    checked: Boolean,
    onChecked: (Boolean) -> Unit,
    warning: String? = null,
    hint: String? = null,
) {
    Column(
        modifier.fillMaxWidth().glass(RoundedCornerShape(16.dp)).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(legend, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
            Switch(checked = checked, onCheckedChange = onChecked)
        }
        if (hint != null) Text(hint, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        if (warning != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                Icon(Icons.Filled.Warning, contentDescription = null, tint = CompatOrange, modifier = Modifier.size(20.dp))
                Text(warning, color = CompatOrange, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

internal fun kindName(kind: com.droiddeck.launcher.gameport.core.model.ControllerProfile.Kind): Int = when (kind) {
    com.droiddeck.launcher.gameport.core.model.ControllerProfile.Kind.FRAME -> R.string.gp_controllers_kind_frame
    com.droiddeck.launcher.gameport.core.model.ControllerProfile.Kind.TOUCH -> R.string.gp_controllers_kind_touch
    com.droiddeck.launcher.gameport.core.model.ControllerProfile.Kind.PICO -> R.string.gp_controllers_kind_pico
    com.droiddeck.launcher.gameport.core.model.ControllerProfile.Kind.INDEX -> R.string.gp_controllers_kind_index
    com.droiddeck.launcher.gameport.core.model.ControllerProfile.Kind.VIVE -> R.string.gp_controllers_kind_vive
    com.droiddeck.launcher.gameport.core.model.ControllerProfile.Kind.SIMPLE -> R.string.gp_controllers_kind_simple
    com.droiddeck.launcher.gameport.core.model.ControllerProfile.Kind.GAZE -> R.string.gp_controllers_kind_gaze
    com.droiddeck.launcher.gameport.core.model.ControllerProfile.Kind.OTHER -> R.string.gp_controllers_kind_other
}

private fun presentedName(choice: com.droiddeck.launcher.gameport.core.model.PresentedControllers): Int = when (choice) {
    com.droiddeck.launcher.gameport.core.model.PresentedControllers.AUTO -> R.string.gp_gamecompat_mode_auto
    com.droiddeck.launcher.gameport.core.model.PresentedControllers.FRAME -> R.string.gp_controllers_kind_frame
    com.droiddeck.launcher.gameport.core.model.PresentedControllers.TOUCH -> R.string.gp_controllers_kind_touch
}

private fun usedName(used: String): Int = when (used) {
    "frame" -> R.string.gp_controllers_kind_frame
    "touch" -> R.string.gp_controllers_kind_touch
    "native" -> R.string.gp_controllers_used_native
    else -> R.string.gp_controllers_used_none
}

private val CompatOrange = Color(0xFFFFB74D)
