package com.droiddeck.launcher.gameport.feature.settings

import com.droiddeck.launcher.R

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): feature/settings/app/gameport/feature/settings/SettingsScreen.kt

import com.droiddeck.launcher.gameport.core.designsystem.TourIds
import com.droiddeck.launcher.gameport.core.designsystem.tourTarget
import com.droiddeck.launcher.gameport.core.model.BackdropPresets
import com.droiddeck.launcher.gameport.core.designsystem.DangerTextButton
import com.droiddeck.launcher.gameport.core.designsystem.GameImage
import androidx.compose.material.icons.filled.Deblur
import androidx.compose.material.icons.filled.Refresh
import com.droiddeck.launcher.gameport.core.designsystem.GlassButton
import com.droiddeck.launcher.gameport.core.model.Game
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.Icons
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.Spacer
import android.app.Activity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import com.droiddeck.launcher.gameport.core.designsystem.PillTabs
import com.droiddeck.launcher.gameport.core.model.AccentPresets
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.SolidColor
import com.droiddeck.launcher.gameport.core.model.CoverSize
import com.droiddeck.launcher.gameport.core.model.CoverSpacing
import com.droiddeck.launcher.gameport.core.model.DisplaySettings
import com.droiddeck.launcher.gameport.core.model.HoverAnimation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import com.droiddeck.launcher.gameport.core.model.ReturnMode
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Switch
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import com.droiddeck.launcher.gameport.core.designsystem.BackdropDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.gameport.di.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.droiddeck.launcher.gameport.core.designsystem.BackButton
import com.droiddeck.launcher.gameport.core.designsystem.DangerRed
import com.droiddeck.launcher.gameport.core.designsystem.OnDangerRed
import com.droiddeck.launcher.gameport.core.model.AppLanguage
import com.droiddeck.launcher.gameport.core.model.AppUpdateState
import com.droiddeck.launcher.gameport.core.model.PlayerDefaults
import com.droiddeck.launcher.gameport.core.model.pick
import com.droiddeck.launcher.gameport.core.model.SpeedUnit

private enum class Category(val title: Int) {
    ACCOUNT(R.string.gp_settings_category_account),
    DOWNLOADS(R.string.gp_settings_category_downloads),
    APPEARANCE(R.string.gp_settings_category_appearance),
    HOME(R.string.gp_settings_category_home),
    LANGUAGE(R.string.gp_settings_category_language),
    UPDATES(R.string.gp_settings_category_updates),
    MANAGE(R.string.gp_settings_category_manage),
    GAMES(R.string.gp_settings_category_games),
    PERFORMANCE(R.string.gp_settings_category_performance),
    HIDDEN(R.string.gp_settings_category_hidden),
    INCOMPATIBLE(R.string.gp_settings_category_incompatible),
    HELP(R.string.gp_settings_category_help),
}

/** A full settings page: categories on the left, the selected one on the right. */
@Composable
fun SettingsScreen(onBack: () -> Unit, onOpenGame: (Int) -> Unit = {}, startOnUpdates: Boolean = false, viewModel: SettingsViewModel = hiltViewModel()) {
    val speedUnit by viewModel.speedUnit.collectAsStateWithLifecycle()
    val accountName by viewModel.accountName.collectAsStateWithLifecycle()
    val playerDefaults by viewModel.playerDefaults.collectAsStateWithLifecycle()
    val display by viewModel.display.collectAsStateWithLifecycle()
    val countPlaytime by viewModel.countPlaytimeOnSteam.collectAsStateWithLifecycle()
    val freeMemory by viewModel.freeMemoryBeforeLaunch.collectAsStateWithLifecycle()
    val sendAchievements by viewModel.sendAchievementsToSteam.collectAsStateWithLifecycle()
    val shareVerdicts by viewModel.shareVerdicts.collectAsStateWithLifecycle()
    val returnMode by viewModel.returnMode.collectAsStateWithLifecycle()
    val language by viewModel.language.collectAsStateWithLifecycle()
    val offline by viewModel.offline.collectAsStateWithLifecycle()
    val updateState by viewModel.updateState.collectAsStateWithLifecycle()
    val updateBlocker by viewModel.updateBlocker.collectAsStateWithLifecycle(null)
    val checkHours by viewModel.updateCheckHours.collectAsStateWithLifecycle()
    val activity = LocalContext.current as? Activity
    // The window of "patch all", opened by its button; closing it stops nothing.
    var patchWindow by rememberSaveable { mutableStateOf(false) }
    // The settings open on their first category; the notice of a new version asks for the Updates category.
    var category by rememberSaveable { mutableStateOf(if (startOnUpdates) Category.UPDATES else Category.ACCOUNT) }
    // The games are measured again each time their page opens.
    androidx.compose.runtime.LaunchedEffect(category) { if (category == Category.MANAGE) viewModel.refreshManage() }
    // The tour of the settings acts out two of the pages: it opens Appearance and tries a few colours, then puts back the ones the player had.
    val shownDisplay = display
    com.droiddeck.launcher.gameport.core.designsystem.TourDemo(TourIds.DEMO_SETTINGS_LOOK) {
        try {
            tap(TourIds.SETTINGS_APPEARANCE_ITEM)
            category = Category.APPEARANCE
            kotlinx.coroutines.delay(1_800)
            BackdropPresets.pairs.drop(1).take(2).forEach { (start, end) ->
                viewModel.onDisplayChanged { it.copy(gradientStart = start, gradientEnd = end) }
                kotlinx.coroutines.delay(1_500)
            }
            AccentPresets.colors.drop(1).take(2).forEach { colour ->
                viewModel.onDisplayChanged { it.copy(accent = colour) }
                kotlinx.coroutines.delay(1_300)
            }
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                viewModel.onDisplayChanged { it.copy(gradientStart = shownDisplay.gradientStart, gradientEnd = shownDisplay.gradientEnd, accent = shownDisplay.accent) }
            }
        }
    }
    com.droiddeck.launcher.gameport.core.designsystem.TourDemo(TourIds.DEMO_SETTINGS_HELP) {
        tap(TourIds.SETTINGS_HELP_ITEM)
        category = Category.HELP
        kotlinx.coroutines.delay(2_000)
    }

    Scaffold { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 32.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BackButton(onClick = onBack)
                Text(stringResource(R.string.gp_settings_title), style = MaterialTheme.typography.headlineMedium, modifier = Modifier.weight(1f))
                com.droiddeck.launcher.gameport.core.designsystem.TourHelpButton(com.droiddeck.launcher.gameport.core.model.TourKind.SETTINGS)
            }
            // A wide screen has the categories on the left; a narrow one has them in a row above the page.
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val compact = maxWidth < COMPACT_WIDTH
                val entries = Category.entries.filter { (it != Category.GAMES && it != Category.PERFORMANCE) || viewModel.isHeadset }
                val page: @Composable (Modifier) -> Unit = { modifier ->
                    val pageScroll = rememberScrollState()
                    val pageScope = rememberCoroutineScope()
                    val patchAll = viewModel.patchAll.collectAsStateWithLifecycle().value
                    Column(
                        modifier.fillMaxHeight().tourTarget(TourIds.SETTINGS_PAGE).verticalScroll(pageScroll).padding(bottom = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(20.dp),
                    ) {
                        when (category) {
                            Category.ACCOUNT -> AccountSection(accountName, offline, viewModel::onOfflineModeChanged, countPlaytime, viewModel::onCountPlaytimeOnSteamChanged, sendAchievements, viewModel::onSendAchievementsToSteamChanged, shareVerdicts, viewModel::onShareVerdictsChanged, returnMode, viewModel::onReturnModeChanged, viewModel::onRefreshLibrary, viewModel::onSignOut)
                            Category.DOWNLOADS -> DownloadsSection(speedUnit, viewModel::onSpeedUnitSelected, viewModel.downloadRegionId.collectAsStateWithLifecycle().value, viewModel::onDownloadRegionSelected, viewModel.downloadsAtOnce.collectAsStateWithLifecycle().value, viewModel::onDownloadsAtOnceChanged)
                            Category.APPEARANCE -> AppearanceSection(display, viewModel::onDisplayChanged)
                            Category.HOME -> HomeSection(display, viewModel.isHeadset, viewModel::onDisplayChanged)
                            Category.LANGUAGE -> LanguageSection(language) { chosen ->
                                viewModel.onLanguageSelected(chosen)
                                // The texts are read again in the new language.
                                activity?.recreate()
                            }
                            Category.UPDATES -> {
                                UpdatesSection(
                                    viewModel.installedVersion, updateState, updateBlocker, viewModel.canUpdateInPlace,
                                    checkHours, viewModel::onUpdateCheckHoursChanged, viewModel::onCheckForUpdate, viewModel::onUpdate,
                                    onNotesFocused = { pageScope.launch { pageScroll.animateScrollTo(0) } },
                                )
                                PatchAllRow(patchAll) {
                                    if (!patchAll.running) viewModel.onPatchAll()
                                    patchWindow = true
                                }
                            }
                            Category.MANAGE -> ManageGamesSection(
                                state = viewModel.manage.collectAsStateWithLifecycle().value,
                                onOpenGame = onOpenGame,
                                onUpdate = viewModel::onUpdateGames,
                                onPatch = { ids -> viewModel.onPatchGames(ids); patchWindow = true },
                                onUninstall = viewModel::onUninstallGames,
                                onDiscard = viewModel::onDiscardUnfinished,
                            )
                            Category.GAMES -> GamesSection(playerDefaults.heightCm, viewModel::onDefaultHeightChanged)
                            Category.PERFORMANCE -> PerformanceSection(freeMemory, viewModel::onFreeMemoryBeforeLaunchChanged, playerDefaults, viewModel.platformId, viewModel::onDefaultSharpeningChosen, viewModel::onDefaultSharpenAreaChosen)
                            Category.HIDDEN -> HiddenSection(viewModel.hiddenGames.collectAsStateWithLifecycle().value, viewModel::onShowAgain)
                            Category.HELP -> HelpSection(viewModel::onStartCompleteTour, viewModel::onStartTour, viewModel::onShowFeatures)
                            Category.INCOMPATIBLE -> IncompatibleSection(
                                viewModel.incompatibleGames.collectAsStateWithLifecycle().value,
                                viewModel.showIncompatible.collectAsStateWithLifecycle().value,
                                viewModel::onShowIncompatibleChanged,
                            )
                        }
                        // The window of a run that patches games, whichever page started it: Updates (all) or Manage games (the chosen ones).
                        if (patchWindow) {
                            patchAll.progress?.let { progress ->
                                com.droiddeck.launcher.gameport.core.designsystem.PatchAllDialog(
                                    state = progress,
                                    names = viewModel.gameNames.collectAsStateWithLifecycle().value,
                                    onClose = {
                                        patchWindow = false
                                        if (progress.finished) viewModel.onClosePatchAll()
                                    },
                                    onStop = viewModel::onStopPatchAll,
                                )
                            }
                        }
                    }
                }
                if (compact) {
                    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(Modifier.tourTarget(TourIds.SETTINGS_CATEGORIES).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            entries.forEach { entry -> CategoryItem(entry, entry == category, compact = true, Modifier.tourTarget(tourIdOf(entry))) { category = entry } }
                        }
                        page(Modifier.weight(1f).fillMaxWidth())
                    }
                } else {
                    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(32.dp)) {
                        // Scrolls: with every category the list is taller than a headset screen, and the last ones were cut off.
                        Column(Modifier.width(260.dp).fillMaxHeight().tourTarget(TourIds.SETTINGS_CATEGORIES).verticalScroll(rememberScrollState()).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            entries.forEach { entry -> CategoryItem(entry, entry == category, compact = false, Modifier.tourTarget(tourIdOf(entry))) { category = entry } }
                        }
                        page(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun AccountSection(
    accountName: String?,
    offline: Boolean,
    onOfflineChanged: (Boolean) -> Unit,
    countPlaytime: Boolean,
    onCountPlaytimeChanged: (Boolean) -> Unit,
    sendAchievements: Boolean,
    onSendAchievementsChanged: (Boolean) -> Unit,
    shareVerdicts: Boolean,
    onShareVerdictsChanged: (Boolean) -> Unit,
    returnMode: ReturnMode,
    onReturnModeChanged: (ReturnMode) -> Unit,
    onRefreshLibrary: () -> Unit,
    onSignOut: () -> Unit,
) {
    var confirming by rememberSaveable { mutableStateOf(false) }
    if (confirming) {
        BackdropDialog(
            onDismissRequest = { confirming = false },
            title = { Text(stringResource(R.string.gp_settings_sign_out_confirm_title)) },
            text = { Text(stringResource(R.string.gp_settings_sign_out_confirm_message)) },
            confirmButton = {
                Button(
                    onClick = onSignOut,
                    colors = ButtonDefaults.buttonColors(containerColor = DangerRed, contentColor = OnDangerRed),
                ) { Text(stringResource(R.string.gp_settings_sign_out)) }
            },
            dismissButton = { DangerTextButton(onClick = { confirming = false }) { Text(stringResource(R.string.gp_settings_cancel)) } },
        )
    }
    Text(stringResource(R.string.gp_settings_category_account), style = MaterialTheme.typography.headlineSmall)
    Text(
        stringResource(R.string.gp_settings_account_description),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    accountName?.let { Text(stringResource(R.string.gp_settings_signed_in_as, it), style = MaterialTheme.typography.titleMedium) }
    AgeBlock()
    Row(Modifier.fillMaxWidth().widthIn(max = 720.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.gp_settings_offline), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.gp_settings_offline_description), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = offline, onCheckedChange = onOfflineChanged)
    }
    Row(Modifier.fillMaxWidth().widthIn(max = 720.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.gp_settings_playtime), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.gp_settings_playtime_description), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = countPlaytime, onCheckedChange = onCountPlaytimeChanged)
    }
    Row(Modifier.fillMaxWidth().widthIn(max = 720.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.gp_settings_send_achievements), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.gp_settings_send_achievements_description), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = sendAchievements, onCheckedChange = onSendAchievementsChanged)
    }
    Row(Modifier.fillMaxWidth().widthIn(max = 720.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.gp_settings_share_verdicts), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.gp_settings_share_verdicts_description), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = shareVerdicts, onCheckedChange = onShareVerdictsChanged)
    }
    var choosingReturn by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().widthIn(max = 720.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.gp_settings_return), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.gp_settings_return_description), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Box {
            OutlinedButton(onClick = { choosingReturn = true }, contentPadding = PaddingValues(start = 16.dp, end = 8.dp)) {
                Text(stringResource(returnModeLabel(returnMode)))
                Icon(Icons.Filled.ArrowDropDown, contentDescription = null, modifier = Modifier.size(24.dp))
            }
            DropdownMenu(expanded = choosingReturn, onDismissRequest = { choosingReturn = false }) {
                ReturnMode.entries.forEach { mode ->
                    DropdownMenuItem(
                        text = { Text(stringResource(returnModeLabel(mode))) },
                        leadingIcon = { if (mode == returnMode) Icon(Icons.Filled.Check, contentDescription = null) },
                        onClick = { onReturnModeChanged(mode); choosingReturn = false },
                    )
                }
            }
        }
    }
    AlertsSettingRow()
    // Reads the library again in the background: nothing is emptied, the games shown stay while it goes on.
    var refreshAsked by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().widthIn(max = 720.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.gp_settings_refresh_library), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.gp_settings_refresh_library_description), color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (refreshAsked) Text(stringResource(R.string.gp_settings_refresh_library_asked), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
        }
        GlassButton(onClick = { refreshAsked = true; onRefreshLibrary() }) {
            Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.gp_settings_refresh_library_button))
        }
    }
    Button(
        onClick = { confirming = true },
        colors = ButtonDefaults.buttonColors(containerColor = DangerRed, contentColor = OnDangerRed),
    ) { Text(stringResource(R.string.gp_settings_sign_out)) }
}

@Composable
private fun DownloadsSection(speedUnit: SpeedUnit, onSelect: (SpeedUnit) -> Unit, regionId: Int, onRegionSelected: (Int) -> Unit, downloadsAtOnce: Int, onDownloadsAtOnceChanged: (Int) -> Unit) {
    Text(stringResource(R.string.gp_settings_category_downloads), style = MaterialTheme.typography.headlineSmall)
    Text(stringResource(R.string.gp_settings_speed_unit), style = MaterialTheme.typography.titleMedium)
    SpeedUnit.entries.forEach { unit ->
        Row(
            modifier = Modifier.fillMaxWidth().clickable { onSelect(unit) }.padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = unit == speedUnit, onClick = null)
            Text(
                stringResource(
                    if (unit == SpeedUnit.MEGABYTES_PER_SECOND) R.string.gp_settings_unit_megabytes else R.string.gp_settings_unit_megabits,
                ),
                modifier = Modifier.padding(start = 12.dp),
            )
        }
    }

    // The region downloads come from.
    Text(stringResource(R.string.gp_settings_download_region), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp))
    Text(stringResource(R.string.gp_settings_download_region_description), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.widthIn(max = 720.dp))
    var choosing by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { choosing = true }, contentPadding = PaddingValues(start = 16.dp, end = 8.dp)) {
            Text(com.droiddeck.launcher.gameport.core.model.SteamRegions.nameOf(regionId) ?: stringResource(R.string.gp_settings_download_region_auto))
            Icon(Icons.Filled.ArrowDropDown, contentDescription = null, modifier = Modifier.size(24.dp))
        }
        DropdownMenu(expanded = choosing, onDismissRequest = { choosing = false }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.gp_settings_download_region_auto)) }, onClick = { onRegionSelected(com.droiddeck.launcher.gameport.core.model.SteamRegions.AUTOMATIC); choosing = false })
            com.droiddeck.launcher.gameport.core.model.SteamRegions.all.forEach { (id, name) ->
                DropdownMenuItem(text = { Text(name) }, onClick = { onRegionSelected(id); choosing = false })
            }
        }
    }

    // How many games download at once, from 1 to 10; the installs that follow always go one after the other.
    Text(stringResource(R.string.gp_settings_downloads_at_once), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp))
    Text(stringResource(R.string.gp_settings_downloads_at_once_description), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.widthIn(max = 720.dp))
    var choosingCount by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { choosingCount = true }, contentPadding = PaddingValues(start = 16.dp, end = 8.dp)) {
            Text(downloadsAtOnce.toString())
            Icon(Icons.Filled.ArrowDropDown, contentDescription = null, modifier = Modifier.size(24.dp))
        }
        DropdownMenu(expanded = choosingCount, onDismissRequest = { choosingCount = false }) {
            (1..10).forEach { count ->
                DropdownMenuItem(text = { Text(count.toString()) }, onClick = { onDownloadsAtOnceChanged(count); choosingCount = false })
            }
        }
    }
}

@Composable
private fun LanguageSection(selected: AppLanguage, onSelect: (AppLanguage) -> Unit) {
    Text(stringResource(R.string.gp_settings_category_language), style = MaterialTheme.typography.headlineSmall)
    Text(stringResource(R.string.gp_settings_language_description), color = MaterialTheme.colorScheme.onSurfaceVariant)
    AppLanguage.entries.forEach { language ->
        Row(
            modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp).clickable { if (language != selected) onSelect(language) }.padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = language == selected, onClick = null)
            // Each language is written in itself, so it stays findable whatever language is shown now.
            Text(language.nativeName ?: stringResource(R.string.gp_settings_language_auto), modifier = Modifier.padding(start = 12.dp))
        }
    }
}

@Composable
private fun GamesSection(heightCm: Int, onHeightChanged: (Int) -> Unit) {
    Text(stringResource(R.string.gp_settings_category_games), style = MaterialTheme.typography.headlineSmall)
    Text(stringResource(R.string.gp_settings_games_description), color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text(stringResource(R.string.gp_settings_games_height, heightCm), style = MaterialTheme.typography.titleMedium)
    Slider(
        value = heightCm.toFloat(),
        onValueChange = { onHeightChanged(it.toInt()) },
        valueRange = PlayerDefaults.HEIGHT_RANGE_CM.first.toFloat()..PlayerDefaults.HEIGHT_RANGE_CM.last.toFloat(),
        modifier = Modifier.widthIn(max = 720.dp),
    )
    Text(stringResource(R.string.gp_settings_games_height_description), color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun PerformanceSection(
    freeMemory: Boolean,
    onFreeMemoryChanged: (Boolean) -> Unit,
    defaults: PlayerDefaults,
    platformId: String?,
    onSharpeningChosen: (com.droiddeck.launcher.gameport.core.model.Sharpness) -> Unit,
    onSharpenAreaChosen: (Int) -> Unit,
) {
    Text(stringResource(R.string.gp_settings_category_performance), style = MaterialTheme.typography.headlineSmall)
    Text(stringResource(R.string.gp_settings_performance_description), color = MaterialTheme.colorScheme.onSurfaceVariant)
    Row(Modifier.fillMaxWidth().widthIn(max = 720.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.gp_settings_free_memory), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.gp_settings_free_memory_description), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = freeMemory, onCheckedChange = onFreeMemoryChanged)
    }
    if (com.droiddeck.launcher.gameport.core.model.Sharpening.offeredOn(platformId)) SharpnessDefault(defaults.sharpening, platformId, onSharpeningChosen)
    if (com.droiddeck.launcher.gameport.core.model.Sharpening.byGamePort(platformId) && defaults.sharpening != com.droiddeck.launcher.gameport.core.model.Sharpness.OFF) {
        com.droiddeck.launcher.gameport.core.designsystem.PercentSlider(
            title = stringResource(R.string.gp_settings_sharpening_area),
            percent = defaults.sharpenArea,
            range = com.droiddeck.launcher.gameport.core.model.Sharpening.AREA_RANGE,
            onChosen = { onSharpenAreaChosen(com.droiddeck.launcher.gameport.core.model.Sharpening.area(it)) },
            modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
            color = com.droiddeck.launcher.gameport.core.designsystem.SharpnessPink,
        )
    }
}

/** The default sharpening, for every game that made no choice of its own, among the levels this device offers. */
@Composable
private fun SharpnessDefault(chosen: com.droiddeck.launcher.gameport.core.model.Sharpness, platformId: String?, onChosen: (com.droiddeck.launcher.gameport.core.model.Sharpness) -> Unit) {
    val sharpening = com.droiddeck.launcher.gameport.core.model.Sharpening
    val own = sharpening.byGamePort(platformId)
    val levels = sharpening.offered(platformId)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(androidx.compose.material.icons.Icons.Filled.Deblur, contentDescription = null, tint = com.droiddeck.launcher.gameport.core.designsystem.SharpnessPink)
        Text(stringResource(R.string.gp_settings_sharpening), style = MaterialTheme.typography.titleMedium)
    }
    com.droiddeck.launcher.gameport.core.designsystem.PillTabs(
        labels = levels.map { stringResource(when (it) {
            com.droiddeck.launcher.gameport.core.model.Sharpness.OFF -> R.string.gp_settings_filter_off
            com.droiddeck.launcher.gameport.core.model.Sharpness.LOW -> R.string.gp_settings_sharpness_low
            com.droiddeck.launcher.gameport.core.model.Sharpness.MEDIUM -> if (own) R.string.gp_settings_sharpness_medium else R.string.gp_settings_filter_on
            com.droiddeck.launcher.gameport.core.model.Sharpness.HIGH -> R.string.gp_settings_sharpness_high
        }) },
        selectedIndex = levels.indexOf(sharpening.shown(chosen, platformId)),
        onSelect = { onChosen(levels[it]) },
        modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp),
    )
    Text(stringResource(if (own) R.string.gp_settings_sharpening_description_centre else R.string.gp_settings_sharpening_description), color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** The games hidden in GamePort, each with a button to show it again. Steam's own hidden games are another matter and stay as they are. */
@Composable
private fun HiddenSection(games: List<Game>, onShowAgain: (Int) -> Unit) {
    Text(stringResource(R.string.gp_settings_category_hidden), style = MaterialTheme.typography.headlineSmall)
    Text(stringResource(R.string.gp_settings_hidden_description), color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (games.isEmpty()) {
        Text(stringResource(R.string.gp_settings_hidden_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    games.forEach { game ->
        Row(
            Modifier.fillMaxWidth().widthIn(max = 720.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GameImage(
                art = game.capsuleArt,
                contentDescription = null,
                modifier = Modifier.width(48.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(6.dp)),
            )
            Text(game.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 2)
            GlassButton(onClick = { onShowAgain(game.appId) }) {
                Icon(Icons.Filled.Visibility, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.gp_settings_hidden_show))
            }
        }
    }
}

/** The games of the library confirmed as incompatible, each with why, and the switch that puts them back on the home. */
@Composable
private fun IncompatibleSection(entries: List<SettingsViewModel.IncompatibleEntry>, showAnyway: Boolean, onShowAnywayChanged: (Boolean) -> Unit) {
    val language = LocalConfiguration.current.locales[0].language
    Text(stringResource(R.string.gp_settings_category_incompatible), style = MaterialTheme.typography.headlineSmall)
    Text(stringResource(R.string.gp_settings_incompatible_description), color = MaterialTheme.colorScheme.onSurfaceVariant)
    Row(Modifier.fillMaxWidth().widthIn(max = 720.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.gp_settings_incompatible_show_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.gp_settings_incompatible_show_description), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = showAnyway, onCheckedChange = onShowAnywayChanged)
    }
    if (entries.isEmpty()) {
        Text(stringResource(R.string.gp_settings_incompatible_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    entries.forEach { entry ->
        Row(Modifier.fillMaxWidth().widthIn(max = 720.dp), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.Top) {
            GameImage(
                art = entry.game.capsuleArt,
                contentDescription = null,
                modifier = Modifier.width(62.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(6.dp)),
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(entry.game.name, style = MaterialTheme.typography.titleMedium, maxLines = 2)
                entry.reason?.let { reason ->
                    // The reason runs on from its title, lighter than the name of the game, so the two are not mistaken for each other.
                    val title = reason.title.pick(language)
                    Text(
                        buildAnnotatedString {
                            withStyle(SpanStyle(color = MaterialTheme.colorScheme.primary)) { append(title) }
                            append(reason.separator(language))
                            append(reason.text.pick(language))
                        },
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

private fun returnModeLabel(mode: ReturnMode): Int = when (mode) {
    ReturnMode.NEVER -> R.string.gp_settings_return_never
    ReturnMode.APP -> R.string.gp_settings_return_app
    ReturnMode.LIBRARY -> R.string.gp_settings_return_library
    ReturnMode.ALL -> R.string.gp_settings_return_all
}

/** Below this width the categories move from the left to a row above the page. */
private val COMPACT_WIDTH = 600.dp

private fun tourIdOf(entry: Category): String = when (entry) {
    Category.APPEARANCE -> TourIds.SETTINGS_APPEARANCE_ITEM
    Category.HELP -> TourIds.SETTINGS_HELP_ITEM
    else -> "settings_item_" + entry.name
}

@Composable
private fun CategoryItem(entry: Category, selected: Boolean, compact: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (selected) Color.White.copy(alpha = 0.16f) else Color.White.copy(alpha = 0.06f),
        modifier = modifier.then(if (compact) Modifier else Modifier.fillMaxWidth()).clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick),
    ) {
        Text(
            stringResource(entry.title),
            modifier = Modifier.padding(if (compact) PaddingValues(horizontal = 16.dp, vertical = 10.dp) else PaddingValues(16.dp)),
            style = MaterialTheme.typography.titleMedium,
        )
    }
}

/** Whether adult games are shown: the answer to the question asked once, which can be changed here at any time. */
@Composable
private fun AgeBlock(viewModel: AgeViewModel = com.droiddeck.launcher.gameport.di.hiltViewModel()) {
    val canSee by viewModel.canSeeAdult.collectAsStateWithLifecycle()
    Row(Modifier.fillMaxWidth().widthIn(max = 720.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.gp_settings_age, com.droiddeck.launcher.gameport.core.model.AgePolicy.ADULT_AGE), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.gp_settings_age_description), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = canSee, onCheckedChange = viewModel::onAnswer)
    }
}
