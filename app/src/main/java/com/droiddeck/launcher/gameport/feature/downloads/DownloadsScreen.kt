@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): feature/downloads/app/gameport/feature/downloads/DownloadsScreen.kt

package com.droiddeck.launcher.gameport.feature.downloads

import com.droiddeck.launcher.R

import com.droiddeck.launcher.gameport.core.designsystem.TourIds
import com.droiddeck.launcher.gameport.core.designsystem.tourTarget
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.lazy.rememberLazyListState
import com.droiddeck.launcher.gameport.core.designsystem.installErrorText
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.filled.Settings
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import com.droiddeck.launcher.gameport.core.designsystem.DangerButton
import com.droiddeck.launcher.gameport.core.designsystem.DangerTrashButton
import com.droiddeck.launcher.gameport.core.designsystem.GameImage
import com.droiddeck.launcher.gameport.core.designsystem.GlassButton
import com.droiddeck.launcher.gameport.core.designsystem.GlassChip
import com.droiddeck.launcher.gameport.core.designsystem.glass
import com.droiddeck.launcher.gameport.core.designsystem.InstallStepper
import com.droiddeck.launcher.gameport.core.designsystem.installStatusText
import com.droiddeck.launcher.gameport.core.designsystem.speedText
import com.droiddeck.launcher.gameport.core.model.stage
import com.droiddeck.launcher.gameport.core.model.InstallState
import com.droiddeck.launcher.gameport.core.model.SpeedUnit
import com.droiddeck.launcher.gameport.core.model.InstallError
import com.droiddeck.launcher.gameport.core.install.ExpansionStorageAccess

@Composable
fun DownloadsScreen(
    onBack: () -> Unit,
    onGameClick: (Int) -> Unit,
    viewModel: DownloadsViewModel = hiltViewModel(),
) {
    val entries by viewModel.entries.collectAsStateWithLifecycle()
    val speedUnit by viewModel.speedUnit.collectAsStateWithLifecycle()
    val updatable by viewModel.updatable.collectAsStateWithLifecycle()
    val context = LocalContext.current
    DownloadsContent(
        entries = entries,
        speedUnit = speedUnit,
        updatable = updatable,
        onBack = onBack,
        onGameClick = onGameClick,
        onUpdate = viewModel::onUpdate,
        onCancel = viewModel::onCancel,
        onPause = viewModel::onPause,
        onReopenConfirmation = viewModel::onReopenConfirmation,
        onDiscard = viewModel::onDiscard,
        onUninstall = viewModel::onUninstall,
        onResume = viewModel::onResume,
        onPlay = { entry -> viewModel.launchIntent(entry)?.let(context::startActivity) },
    )
}

/** The page of the downloads, from what it shows: the screen feeds it from the installs, the tour of the page feeds it made-up entries. */
@Composable
internal fun DownloadsContent(
    entries: List<DownloadEntry>,
    speedUnit: SpeedUnit,
    updatable: Set<Int>,
    onBack: () -> Unit,
    onGameClick: (Int) -> Unit,
    onUpdate: (DownloadEntry) -> Unit,
    onCancel: (Int) -> Unit,
    onPause: (Int) -> Unit,
    onReopenConfirmation: (DownloadEntry) -> Unit = {},
    onDiscard: (Int) -> Unit,
    onUninstall: (Int) -> Unit,
    onResume: (DownloadEntry) -> Unit,
    onPlay: (DownloadEntry) -> Unit,
) {
    Scaffold { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 32.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 16.dp).tourTarget(TourIds.DOWNLOADS_HEADER),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BackButton(onClick = onBack)
                Text(stringResource(R.string.gp_downloads_title), style = MaterialTheme.typography.headlineMedium, modifier = Modifier.weight(1f))
                com.droiddeck.launcher.gameport.core.designsystem.TourHelpButton(com.droiddeck.launcher.gameport.core.model.TourKind.DOWNLOADS)
            }
            if (entries.isEmpty()) {
                Text(stringResource(R.string.gp_downloads_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val waiting = entries.filter { it.appId in updatable && it.state is InstallState.Installed && it.game != null }
            // The list is ordered by what needs doing first, and the order changes when a game is done (it moves down), once Steam has answered about
            // updates, and so on. A list that keeps its place on the item it showed follows that item down and leaves the rest of the downloads above the top,
            // as if they had gone. The page stays at the top: whatever changes the order, it is put back there.
            val listState = rememberLazyListState()
            val order = entries.map { it.appId }
            LaunchedEffect(order, waiting.size > 1) { listState.scrollToItem(0) }
            LazyColumn(state = listState, contentPadding = PaddingValues(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                // One game with an update has its own line and button below; the summary is only for several.
                if (waiting.size > 1) {
                    item(key = "updates") {
                        Row(
                            Modifier.fillMaxWidth().tourTarget(TourIds.DOWNLOADS_UPDATES).glass(RoundedCornerShape(18.dp)).padding(horizontal = 16.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                stringResource(R.string.gp_downloads_update_many, waiting.size),
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Button(onClick = { waiting.forEach(onUpdate) }) {
                                Text(stringResource(R.string.gp_downloads_update_all))
                            }
                        }
                    }
                }
                items(entries, key = DownloadEntry::appId) { entry ->
                    EntryRow(
                        modifier = if (entry.appId == entries.first().appId) Modifier.tourTarget(TourIds.DOWNLOADS_ENTRY) else Modifier,
                        entry = entry,
                        speedUnit = speedUnit,
                        updateAvailable = entry.appId in updatable,
                        onUpdate = { onUpdate(entry) },
                        onOpen = { onGameClick(entry.appId) },
                        onCancel = { onCancel(entry.appId) },
                        onPause = { onPause(entry.appId) },
                        onReopenConfirmation = { onReopenConfirmation(entry) },
                        onDiscard = { onDiscard(entry.appId) },
                        onUninstall = { onUninstall(entry.appId) },
                        onResume = { onResume(entry) },
                        onPlay = { onPlay(entry) },
                    )
                }
            }
        }
    }
}

@Composable
private fun EntryRow(
    modifier: Modifier = Modifier,
    entry: DownloadEntry,
    speedUnit: SpeedUnit,
    updateAvailable: Boolean,
    onUpdate: () -> Unit,
    onOpen: () -> Unit,
    onCancel: () -> Unit,
    onPause: () -> Unit,
    onReopenConfirmation: () -> Unit = {},
    onDiscard: () -> Unit,
    onUninstall: () -> Unit,
    onResume: () -> Unit,
    onPlay: () -> Unit,
) {
    val entryContext = LocalContext.current
    val gone = entry.game?.ownership == com.droiddeck.launcher.gameport.core.model.Ownership.GONE
    BoxWithConstraints(modifier.fillMaxWidth().glass(RoundedCornerShape(18.dp)).padding(12.dp)) {
        val compact = maxWidth < COMPACT_WIDTH
        val cover: @Composable () -> Unit = {
            Box(Modifier.width(54.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(10.dp))) {
                entry.game?.let { GameImage(it.capsuleArt, null, Modifier.fillMaxSize()) }
            }
        }
        val info: @Composable ColumnScope.() -> Unit = {
            // The name is plain text that opens the game, so it lines up with the rest instead of sitting inside a button.
            Text(
                entry.game?.name ?: stringResource(R.string.gp_downloads_unknown_game, entry.appId),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.bleed(NAME_BLEED).clip(RoundedCornerShape(8.dp)).clickable(onClick = onOpen).padding(horizontal = NAME_BLEED),
            )
            when (val state = entry.state) {
                InstallState.Queued, is InstallState.Downloading, InstallState.Patching, is InstallState.Installing, InstallState.Finishing, is InstallState.ExtraContent -> {
                    // The same steps and words as on the game's page.
                    state.stage?.let { InstallStepper(it) }
                    com.droiddeck.launcher.gameport.core.designsystem.InstallStatusLine(state, speedUnit)
                    if (state is InstallState.Downloading) LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
                    else if (state is InstallState.ExtraContent) LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
                    else LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                is InstallState.ChoosingVersion -> Text(stringResource(R.string.gp_downloads_choose_version))
                is InstallState.ChoosingDuplicate -> Text(stringResource(R.string.gp_downloads_choose_duplicate))
                InstallState.Interrupted -> Text(stringResource(R.string.gp_downloads_interrupted))
                is InstallState.Failed -> Text(installErrorText(state.error), color = MaterialTheme.colorScheme.error)
                is InstallState.Installed ->
                    if (gone) Text(stringResource(R.string.gp_downloads_gone), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else if (updateAvailable) GlassChip(stringResource(R.string.gp_downloads_update_available), accent = Color(0xFF66BB6A))
                    else Text(stringResource(R.string.gp_downloads_installed))
                InstallState.NotInstalled -> Unit
            }
        }
        val actions: @Composable () -> Unit = {
            when (entry.state) {
                InstallState.Queued, is InstallState.Downloading, is InstallState.ExtraContent -> {
                    if (entry.state is InstallState.Downloading) GlassButton(onClick = onPause) { Text(stringResource(R.string.gp_downloads_pause)) }
                    DangerButton(onClick = onCancel) { Text(stringResource(R.string.gp_downloads_cancel)) }
                }
                // In the install step: the confirmation window can be opened again, and the install given up (the download stays).
                is InstallState.Installing -> {
                    if ((entry.state as InstallState.Installing).step == com.droiddeck.launcher.gameport.core.model.InstallStep.AWAITING_CONFIRMATION) {
                        GlassButton(onClick = onReopenConfirmation) { Text(stringResource(R.string.gp_downloads_reopen_confirmation)) }
                    }
                    DangerButton(onClick = onCancel) { Text(stringResource(R.string.gp_downloads_cancel)) }
                }
                InstallState.Interrupted, is InstallState.Failed -> {
                    if ((entry.state as? InstallState.Failed)?.error.let { it == InstallError.ExpansionStoragePermission || it == InstallError.ExpansionFiles }) {
                        OutlinedButton(onClick = { ExpansionStorageAccess.openSettings(entryContext) }) {
                            androidx.compose.material3.Icon(androidx.compose.material.icons.Icons.Filled.Settings, contentDescription = null, modifier = Modifier.size(18.dp))
                            androidx.compose.foundation.layout.Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.gp_game_error_expansion_storage_open))
                        }
                    }
                    if (entry.game != null && !gone) Button(onClick = onResume) { Text(stringResource(R.string.gp_downloads_resume)) }
                    DangerButton(onClick = onDiscard) { Text(stringResource(R.string.gp_downloads_discard)) }
                }
                is InstallState.Installed -> {
                    if (!gone) {
                        if (updateAvailable) GlassButton(onClick = onUpdate) { Text(stringResource(R.string.gp_downloads_update)) }
                        Button(onClick = onPlay) { Text(stringResource(R.string.gp_downloads_play)) }
                    }
                    DangerTrashButton(onClick = onUninstall, contentDescription = stringResource(R.string.gp_downloads_uninstall))
                }
                else -> Unit
            }
        }
        if (compact) {
            // Narrow: the name and its state on top, the actions under them.
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.Top) {
                    cover()
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp), content = info)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { actions() }
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                cover()
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp), content = info)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { actions() }
            }
        }
    }
}

/** Below this width an entry puts its actions under the name. */
private val COMPACT_WIDTH = 600.dp


/** The highlight that shows when the name is pointed at reaches this far past the text, on each side. */
private val NAME_BLEED = 8.dp

/**
 * Lets the content (and what is drawn around it, such as a hover highlight) extend [horizontal] past
 * each side of the space it takes in the layout: the text beside it does not move.
 */
private fun Modifier.bleed(horizontal: Dp): Modifier = layout { measurable, constraints ->
    val extra = horizontal.roundToPx()
    val wider = if (constraints.hasBoundedWidth) constraints.copy(minWidth = 0, maxWidth = constraints.maxWidth + 2 * extra) else constraints
    val placeable = measurable.measure(wider)
    layout((placeable.width - 2 * extra).coerceAtLeast(0), placeable.height) { placeable.place(-extra, 0) }
}
