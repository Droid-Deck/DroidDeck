package com.droiddeck.launcher.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.droiddeck.launcher.R
import com.droiddeck.launcher.gameport.GamePortCatalog
import com.droiddeck.launcher.gameport.GamePortState
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoresState
import com.droiddeck.launcher.stores.download.DownloadState
import com.droiddeck.launcher.stores.formatBytes

internal const val GAMEPORT_TAB = "gameport"

// FLAT is the default: a game that needs a headset is no use on a handheld.
internal enum class GamePortFilter { FLAT, YOURS, INSTALLED, ALL }

internal object GamePortView {
    var query by mutableStateOf("")
    var filter by mutableStateOf(GamePortFilter.FLAT)
    var open by mutableStateOf<Int?>(null)
    val grid = LazyGridState()
}

internal class GamePortRow(val game: GamePortCatalog.Game, val owned: Boolean, val pkg: String?)

internal fun gamePortRows(): List<GamePortRow> {
    val owned = GamePortState.ownedIds()
    return GamePortState.games.map { GamePortRow(it, owned?.contains(it.appId) == true, GamePortState.installed[it.appId]) }
}

internal fun GamePortRow.matches(query: String): Boolean = query.isBlank() ||
    query.trim().split(Regex("\\s+")).all { game.name.contains(it, ignoreCase = true) || game.developer.contains(it, ignoreCase = true) }

internal fun GamePortRow.matches(filter: GamePortFilter): Boolean = when (filter) {
    GamePortFilter.FLAT -> game.flat && game.installable
    GamePortFilter.YOURS -> owned && pkg == null
    GamePortFilter.INSTALLED -> pkg != null
    GamePortFilter.ALL -> true
}

// Installed games first, then ones you own, then the best liked.
internal fun visibleGamePorts(rows: List<GamePortRow>, query: String, filter: GamePortFilter): List<GamePortRow> =
    rows.filter { it.matches(query) && it.matches(filter) }
        .sortedWith(compareBy<GamePortRow> { if (it.pkg != null) 0 else if (it.owned) 1 else 2 }
            .thenByDescending { it.game.reviewPercent }.thenBy { it.game.name.lowercase() })

private val GamePortTileWidth = 116.dp

@Composable
internal fun GamePortPage(s: FrontEndState, a: FrontEndActions, modifier: Modifier) {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { GamePortState.refresh(ctx) }
    val libraries = StoresState.library.values.map { System.identityHashCode(it) }
    // Steam's list replaces itself in place once it is read; the rows are rebuilt when it does.
    val rows = remember(GamePortState.games, GamePortState.installed.toMap(), libraries, s.steamGames.size) { gamePortRows() }
    val lifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) GamePortState.refreshInstalled(ctx)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val opened = GamePortView.open?.let { id -> rows.firstOrNull { it.game.appId == id } }
    if (opened != null) {
        BackHandler { GamePortView.open = null }
        GamePortDetail(opened, modifier)
        return
    }
    val searched = remember(rows, GamePortView.query) { rows.filter { it.matches(GamePortView.query) } }
    val shown = remember(searched, GamePortView.filter) { visibleGamePorts(searched, "", GamePortView.filter) }
    val colors = MaterialTheme.colorScheme
    Column(modifier) {
        ModeHeader(
            stringResource(R.string.rail_gameport), GamePortView.query, { GamePortView.query = it },
            placeholder = stringResource(R.string.gameport_search), inlineWhenStacked = true,
            lead = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(end = 4.dp)) {
                    Text(stringResource(R.string.rail_gameport), fontSize = if (LocalNarrowPane.current) 20.sp else 24.sp, fontWeight = FontWeight.Bold,
                        color = colors.onBackground, maxLines = 1)
                    Text(shown.size.toString(), fontSize = 13.sp, color = colors.onSurfaceVariant, maxLines = 1, modifier = Modifier.testTag("gameport-count"))
                }
            },
        ) { DisplayButton() }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 8.dp, bottom = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            GamePortFilter.entries.forEach { f ->
                val n = searched.count { it.matches(f) }
                TabChip("${filterLabel(f)} · $n", GamePortView.filter == f, Modifier.testTag("gameport-filter-${f.name.lowercase()}")) { GamePortView.filter = f }
            }
        }
        if (!GamePortState.signedIn()) Box(Modifier.padding(top = 8.dp)) { Note(stringResource(R.string.gameport_sign_in)) }
        when {
            !GamePortState.loaded -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 16.dp).height(3.dp))
            rows.isEmpty() -> Box(Modifier.padding(top = 12.dp)) { Note(stringResource(R.string.gameport_empty)) }
            shown.isEmpty() -> Box(Modifier.padding(top = 12.dp)) {
                Note(stringResource(if (GamePortView.filter == GamePortFilter.YOURS && GamePortView.query.isBlank()) R.string.gameport_none_yours else R.string.gameport_none_here))
            }
            else -> {
                val level = LibraryDisplay.level
                LazyVerticalGrid(
                    columns = remember(level) { LevelCells(GamePortTileWidth, level) }, state = GamePortView.grid,
                    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp),
                    modifier = Modifier.fillMaxSize().testTag("gameport-list"),
                ) {
                    items(shown, key = { it.game.appId }) { row -> GamePortTile(row, first = row === shown.first()) { GamePortView.open = row.game.appId } }
                    item(key = "credits", span = { GridItemSpan(maxLineSpan) }) {
                        Text(stringResource(R.string.gameport_credits), fontSize = 11.sp, color = colors.onSurfaceVariant,
                            modifier = Modifier.padding(top = 12.dp).testTag("gameport-credits"))
                    }
                }
            }
        }
    }
}

@Composable
private fun filterLabel(f: GamePortFilter) = stringResource(when (f) {
    GamePortFilter.FLAT -> R.string.gameport_filter_flat
    GamePortFilter.YOURS -> R.string.gameport_filter_yours
    GamePortFilter.INSTALLED -> R.string.ports_filter_installed
    GamePortFilter.ALL -> R.string.ports_filter_all
})

@Composable
private fun GamePortTile(row: GamePortRow, first: Boolean, onOpen: () -> Unit) {
    val pal = LocalPalette.current
    val src = remember { MutableInteractionSource() }
    val hot = rememberHot(src)
    val g = row.game
    val working = GamePortState.active(g.appId) != null
    Column(
        Modifier.fillMaxWidth().testTag("gameport-${g.appId}").paneItem("gameport:${g.appId}").then(if (first) Modifier.paneEntry() else Modifier)
            .clip(RoundedCornerShape(10.dp)).glideBorder(hot, RoundedCornerShape(10.dp), pal.signal, pal.line)
            .hoverable(src).clickable(role = Role.Button, interactionSource = src, indication = LocalIndication.current, onClick = onOpen)
            .controllerConfirm(onClick = onOpen),
    ) {
        ArtCard(
            g.name, wide = g.banner, tall = g.cover, download = null, hot = hot, capsule = true, chip = null,
            badge = {
                val label = when {
                    working -> R.string.ports_working to ChipTone.BUSY
                    row.pkg != null -> R.string.ports_filter_installed to ChipTone.OK
                    !g.installable -> R.string.gameport_soon to ChipTone.PLAIN
                    row.owned -> R.string.ports_state_owned to ChipTone.PLAIN
                    else -> null
                }
                if (label != null) Box(Modifier.align(Alignment.TopStart).padding(6.dp).clip(RoundedCornerShape(6.dp)).background(Color.Black.copy(alpha = 0.7f))) {
                    StateChip(headingUppercase(stringResource(label.first)), label.second, small = true)
                }
                if (g.vr) Box(Modifier.align(Alignment.TopEnd).padding(6.dp)) {
                    StateChip(if (g.flat) "VR+" else "VR", ChipTone.PLAIN, small = true)
                }
            },
        ) {
            Text(g.developer.ifBlank { g.release.take(4) }, fontSize = 10.sp, color = Color.White.copy(alpha = 0.75f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GamePortDetail(row: GamePortRow, modifier: Modifier) {
    val ctx = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val g = row.game
    val job = GamePortState.active(g.appId)
    val failed = GamePortState.entry(g.appId)?.takeIf { it.state == DownloadState.FAILED }?.error ?: GamePortState.errors[g.appId]
    BoxWithConstraints(modifier) {
        val stacked = maxWidth < 640.dp
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp).testTag("gameport-detail-${g.appId}")) {
            BackLink(stringResource(R.string.rail_gameport)) { GamePortView.open = null }
            val actions: @Composable () -> Unit = {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val lead = Modifier.paneEntry()
                    when {
                        job != null -> SecondaryButton(stringResource(R.string.ports_cancel), enabled = job.interruptible, progress = job.fraction.takeIf { it > 0f },
                            modifier = lead.testTag("gameport-cancel")) { GamePortState.cancel(ctx, g.appId) }
                        row.pkg != null -> {
                            val update = GamePortState.updateAvailable(GamePortState.builds[g.appId], g.updated)
                            val play: () -> Unit = {
                                if (!GamePortState.launch(ctx, g.appId)) Toast.makeText(ctx, R.string.ports_cannot_open, Toast.LENGTH_LONG).show()
                            }
                            if (update) {
                                PrimaryButton(stringResource(R.string.gameport_update) + g.installBytes.takeIf { it > 0 }?.let { " · " + formatBytes(it) }.orEmpty(),
                                    main = true, modifier = lead.testTag("gameport-update-${g.appId}")) { GamePortState.install(ctx, g) }
                                SecondaryButton(stringResource(R.string.ports_play), modifier = Modifier.testTag("gameport-play-${g.appId}"), onClick = play)
                            } else {
                                PrimaryButton(stringResource(R.string.ports_play), main = true, modifier = lead.testTag("gameport-play-${g.appId}"), onClick = play)
                            }
                            SecondaryButton(stringResource(R.string.gameport_uninstall), modifier = Modifier.testTag("gameport-uninstall")) { GamePortState.uninstall(ctx, g.appId) }
                        }
                        else -> PrimaryButton(
                            stringResource(R.string.ports_install) + g.installBytes.takeIf { it > 0 }?.let { " · " + formatBytes(it) }.orEmpty(),
                            enabled = g.installable && GamePortState.signedIn() && (GamePortState.ownedIds()?.contains(g.appId) ?: true),
                            main = true, modifier = lead.testTag("gameport-install-${g.appId}"),
                        ) { GamePortState.install(ctx, g) }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(if (stacked) 14.dp else 22.dp), modifier = Modifier.padding(top = 8.dp)) {
                Box(Modifier.width(if (stacked) 84.dp else 132.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(12.dp)).background(artBrush(hueOf(g.name))),
                    contentAlignment = Alignment.Center) {
                    Text(g.name.take(1), fontSize = 34.sp, fontWeight = FontWeight.Bold, color = colors.onBackground.copy(alpha = 0.5f))
                    g.cover?.let { AsyncImage(model = it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize()) }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(g.name, fontSize = if (stacked) 22.sp else 26.sp, fontWeight = FontWeight.Bold, color = colors.onBackground)
                    Text(listOf(g.developer, g.release.take(4)).filter { it.isNotBlank() }.joinToString(" · "), fontSize = 14.sp, color = colors.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Chip(stringResource(if (!g.vr) R.string.gameport_flat else if (g.flat) R.string.gameport_flat_or_vr else R.string.gameport_vr_only), ok = g.flat)
                        if (g.reviewPercent >= 0) Chip(stringResource(R.string.gameport_reviews, g.reviewPercent), ok = g.reviewPercent >= 70)
                        when (g.controller) {
                            "full" -> Chip(stringResource(R.string.gameport_controller_full), ok = true)
                            "partial" -> Chip(stringResource(R.string.gameport_controller_partial), ok = false)
                        }
                        Chip(stringResource(if (row.owned) R.string.gameport_owned else R.string.gameport_not_owned), ok = row.owned)
                    }
                    if (!stacked) Box(Modifier.padding(top = 4.dp)) { actions() }
                }
            }
            if (stacked) Box(Modifier.padding(top = 12.dp)) { actions() }
            job?.let {
                Column(Modifier.padding(top = 12.dp)) {
                    LinearProgressIndicator(progress = { it.fraction }, modifier = Modifier.fillMaxWidth().height(3.dp))
                    Text(it.detail.ifBlank { it.stage.name.lowercase().replaceFirstChar { c -> c.uppercase() } + "…" }, fontSize = 12.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
                }
            }
            if (row.pkg == null && job == null) Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                val on = GamePortState.patchEnabled(g.appId)
                SecondaryButton(stringResource(if (on) R.string.gameport_patch_on else R.string.gameport_patch_off), modifier = Modifier.testTag("gameport-patch")) {
                    GamePortState.setPatch(ctx, g.appId, !on)
                }
                Text(stringResource(R.string.gameport_patch_note), fontSize = 12.sp, color = colors.onSurfaceVariant, modifier = Modifier.weight(1f))
            }
            failed?.let { Box(Modifier.padding(top = 12.dp).testTag("gameport-error")) { Note(it) } }
            when {
                !g.installable -> Box(Modifier.padding(top = 12.dp)) { Note(stringResource(R.string.gameport_soon_note)) }
                !g.flat -> Box(Modifier.padding(top = 12.dp)) { Note(stringResource(R.string.gameport_vr_only_note)) }
                !GamePortState.signedIn() -> Box(Modifier.padding(top = 12.dp)) { Note(stringResource(R.string.gameport_sign_in)) }
                !row.owned && GamePortState.ownedIds() != null -> Box(Modifier.padding(top = 12.dp)) { Note(stringResource(R.string.gameport_not_owned_note)) }
            }
            Text(stringResource(R.string.gameport_how), fontSize = 12.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(top = 16.dp))
        }
    }
}
