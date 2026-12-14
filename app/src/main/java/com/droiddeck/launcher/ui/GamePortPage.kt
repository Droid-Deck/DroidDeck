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
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import com.droiddeck.launcher.gameport.GamePortStartup
import com.droiddeck.launcher.gameport.GamePortUi
import com.droiddeck.launcher.gameport.GamePortUi.Entry
import com.droiddeck.launcher.gameport.GamePortUi.Filter
import com.droiddeck.launcher.gameport.core.model.InstallState
import com.droiddeck.launcher.stores.formatBytes

internal const val GAMEPORT_TAB = "gameport"

// Steam's Android builds: the games of the account that have one, and the ones to get. GamePort's engine (ported) does the work; this page
// is DroidDeck's own, the same shape as the Recomps tab.
@Composable
internal fun GamePortPage(s: FrontEndState, a: FrontEndActions, modifier: Modifier) {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) {
        GamePortStartup.markUsed(ctx)
        GamePortUi.start()
    }
    val entries = GamePortUi.entries()
    val opened = GamePortUi.open?.let { id -> entries.firstOrNull { it.appId == id } }
    if (opened != null) {
        BackHandler { GamePortUi.open = null }
        GamePortDetail(opened, modifier)
        return
    }
    val shown = remember(entries, GamePortUi.filter, GamePortUi.query, GamePortUi.states) { GamePortUi.visible(entries) }
    val colors = MaterialTheme.colorScheme
    Column(modifier) {
        ModeHeader(
            stringResource(R.string.rail_gameport), GamePortUi.query, { GamePortUi.query = it },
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
            Filter.entries.forEach { f ->
                val n = entries.count { GamePortUi.matches(it, f) }
                TabChip("${filterLabel(f)} · $n", GamePortUi.filter == f, Modifier.testTag("gameport-filter-${f.name.lowercase()}")) { GamePortUi.filter = f }
            }
        }
        GamePortUi.connectionNote()?.let { Box(Modifier.padding(top = 8.dp)) { Note(stringResource(it)) } }
        when {
            entries.isEmpty() && GamePortUi.scanning -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 16.dp).height(3.dp))
            shown.isEmpty() -> Box(Modifier.padding(top = 12.dp)) { Note(stringResource(if (GamePortUi.filter == Filter.LIBRARY) R.string.gameport_none_yours else R.string.gameport_none_here)) }
            else -> LazyVerticalGrid(
                columns = remember(LibraryDisplay.level) { LevelCells(116.dp, LibraryDisplay.level) }, state = GamePortUi.grid,
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp),
                modifier = Modifier.fillMaxSize().testTag("gameport-list"),
            ) {
                items(shown, key = { it.appId }) { e -> GamePortTile(e, first = e === shown.first()) { GamePortUi.open = e.appId } }
                item(key = "credits", span = { GridItemSpan(maxLineSpan) }) {
                    Text(stringResource(R.string.gameport_credits), fontSize = 11.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(top = 12.dp))
                }
            }
        }
    }
}

@Composable
private fun filterLabel(f: Filter) = stringResource(when (f) {
    Filter.LIBRARY -> R.string.gameport_filter_library
    Filter.INSTALLED -> R.string.ports_filter_installed
    Filter.STORE -> R.string.gameport_filter_store
    Filter.VR -> R.string.gameport_filter_vr
})

@Composable
private fun GamePortTile(e: Entry, first: Boolean, onOpen: () -> Unit) {
    val pal = LocalPalette.current
    val src = remember { MutableInteractionSource() }
    val hot = rememberHot(src)
    val state = GamePortUi.states[e.appId]
    Column(
        Modifier.fillMaxWidth().testTag("gameport-${e.appId}").paneItem("gameport:${e.appId}").then(if (first) Modifier.paneEntry() else Modifier)
            .clip(RoundedCornerShape(10.dp)).glideBorder(hot, RoundedCornerShape(10.dp), pal.signal, pal.line)
            .hoverable(src).clickable(role = Role.Button, interactionSource = src, indication = LocalIndication.current, onClick = onOpen)
            .controllerConfirm(onClick = onOpen),
    ) {
        ArtCard(
            e.name, wide = null, tall = e.cover, download = null, hot = hot, capsule = true, chip = null,
            badge = {
                val label = GamePortUi.badge(e, state)
                if (label != null) Box(Modifier.align(Alignment.TopStart).padding(6.dp).clip(RoundedCornerShape(6.dp)).background(Color.Black.copy(alpha = 0.7f))) {
                    StateChip(headingUppercase(stringResource(label.first)), label.second, small = true)
                }
                if (e.vr) Box(Modifier.align(Alignment.TopEnd).padding(6.dp)) { StateChip(if (e.flat) "VR+" else "VR", ChipTone.PLAIN, small = true) }
            },
        ) {
            Text(GamePortUi.priceLabel(e)?.takeIf { !e.owned } ?: e.developer.ifBlank { e.year }, fontSize = 10.sp, color = Color.White.copy(alpha = 0.75f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GamePortDetail(e: Entry, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val state = GamePortUi.states[e.appId] ?: InstallState.NotInstalled
    val installed = GamePortUi.installedPackage(e.appId)
    val update = e.appId in GamePortUi.updates
    val steps = GamePortUi.steps(e, state, installed)
    val passing = steps.count { it.ok }
    var open by remember(e.appId) { mutableStateOf(installed == null) }
    BoxWithConstraints(modifier) {
        val stacked = maxWidth < 640.dp
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp).testTag("gameport-detail-${e.appId}")) {
            BackLink(stringResource(R.string.rail_gameport)) { GamePortUi.open = null }
            val actions: @Composable () -> Unit = { GamePortActions(e, state, installed, update) }
            Row(horizontalArrangement = Arrangement.spacedBy(if (stacked) 14.dp else 22.dp), modifier = Modifier.padding(top = 8.dp)) {
                Box(Modifier.width(if (stacked) 84.dp else 132.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(12.dp)).background(artBrush(hueOf(e.name))),
                    contentAlignment = Alignment.Center) {
                    Text(e.name.take(1), fontSize = 34.sp, fontWeight = FontWeight.Bold, color = colors.onBackground.copy(alpha = 0.5f))
                    AsyncImage(model = e.cover, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize())
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(e.name, fontSize = if (stacked) 22.sp else 26.sp, fontWeight = FontWeight.Bold, color = colors.onBackground)
                    Text(listOf(e.developer, e.year).filter { it.isNotBlank() }.joinToString(" · "), fontSize = 14.sp, color = colors.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Chip(stringResource(if (!e.vr) R.string.gameport_flat else if (e.flat) R.string.gameport_flat_or_vr else R.string.gameport_vr_only), ok = e.flat)
                        e.reviewPercent?.let { Chip(stringResource(R.string.gameport_reviews, it), ok = it >= 70) }
                        when (e.controller) {
                            "full" -> Chip(stringResource(R.string.gameport_controller_full), ok = true)
                            "partial" -> Chip(stringResource(R.string.gameport_controller_partial), ok = false)
                        }
                        e.size?.let { Chip(formatBytes(it), ok = true) }
                    }
                    if (!stacked) Box(Modifier.padding(top = 4.dp)) { actions() }
                }
            }
            if (stacked) Box(Modifier.padding(top = 12.dp)) { actions() }
            (state as? InstallState.Downloading)?.let { d ->
                Column(Modifier.padding(top = 12.dp)) {
                    LinearProgressIndicator(progress = { d.progress }, modifier = Modifier.fillMaxWidth().height(3.dp))
                    Text(GamePortUi.progressLine(d), fontSize = 12.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
                }
            }
            if (!e.flat && !GamePortUi.headset) Box(Modifier.padding(top = 12.dp)) { Note(stringResource(R.string.gameport_vr_only_note)) }
            GamePortUi.claimError?.takeIf { it.first == e.appId }?.let { Box(Modifier.padding(top = 12.dp)) { Note(it.second) } }
            val pending = steps.firstOrNull { !it.ok }
            Box(Modifier.padding(top = 12.dp).testTag("gameport-readiness")) {
                ReadinessCard(passing, steps.size, pending?.title.orEmpty(), open = open, onDetails = { open = !open }, ready = pending == null) {
                    steps.forEachIndexed { i, step ->
                        CheckRow(if (step.ok) CheckState.OK else if (step.busy) CheckState.BUSY else CheckState.WARN, step.title, step.detail,
                            divider = i < steps.lastIndex, detailLines = 3)
                    }
                }
            }
            if (installed != null) {
                GamePortSaves(e)
                GamePortExtras(e)
            }
            Text(stringResource(R.string.gameport_how), fontSize = 12.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(top = 16.dp))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GamePortActions(e: Entry, state: InstallState, installed: String?, update: Boolean) {
    val ctx = LocalContext.current
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val lead = Modifier.paneEntry()
        val size = e.size?.let { " · " + formatBytes(it) }.orEmpty()
        when (state) {
            is InstallState.Downloading, InstallState.Queued -> {
                SecondaryButton(stringResource(R.string.ports_cancel), modifier = lead.testTag("gameport-cancel"), progress = (state as? InstallState.Downloading)?.progress) { GamePortUi.cancel(e.appId) }
                if (state is InstallState.Downloading) SecondaryButton(stringResource(R.string.gameport_pause), modifier = Modifier.testTag("gameport-pause")) { GamePortUi.pause(e.appId) }
            }
            InstallState.Patching, is InstallState.Installing, InstallState.Finishing, is InstallState.ExtraContent ->
                SecondaryButton(stringResource(R.string.ports_working), enabled = false, modifier = lead) {}
            InstallState.Interrupted -> {
                PrimaryButton(stringResource(R.string.gameport_resume), main = true, modifier = lead.testTag("gameport-resume")) { GamePortUi.install(e) }
                SecondaryButton(stringResource(R.string.gameport_discard), modifier = Modifier.testTag("gameport-discard")) { GamePortUi.discard(e.appId) }
            }
            is InstallState.ChoosingDuplicate -> {
                PrimaryButton(stringResource(R.string.gameport_duplicate_replace), main = true, modifier = lead.testTag("gameport-duplicate-replace")) { GamePortUi.chooseDuplicate(e.appId, true) }
                SecondaryButton(stringResource(R.string.gameport_duplicate_keep), modifier = Modifier.testTag("gameport-duplicate-keep")) { GamePortUi.chooseDuplicate(e.appId, false) }
            }
            is InstallState.ChoosingVersion -> {
                state.options.forEachIndexed { i, o ->
                    val label = GamePortUi.versionLabel(ctx, o)
                    if (i == 0) PrimaryButton(label, main = true, modifier = lead.testTag("gameport-version-${o.id}")) { GamePortUi.chooseVersion(e.appId, o.id) }
                    else SecondaryButton(label, modifier = Modifier.testTag("gameport-version-${o.id}")) { GamePortUi.chooseVersion(e.appId, o.id) }
                }
                SecondaryButton(stringResource(R.string.ports_cancel), modifier = Modifier.testTag("gameport-version-cancel")) { GamePortUi.chooseVersion(e.appId, null) }
            }
            is InstallState.Failed -> {
                PrimaryButton(stringResource(R.string.gameport_try_again), main = true, modifier = lead.testTag("gameport-retry")) { GamePortUi.install(e) }
                SecondaryButton(stringResource(R.string.gameport_discard), modifier = Modifier.testTag("gameport-discard")) { GamePortUi.discard(e.appId) }
            }
            else -> if (installed != null) {
                if (update) PrimaryButton(stringResource(R.string.gameport_update), main = true, modifier = lead.testTag("gameport-update-${e.appId}")) { GamePortUi.update(e) }
                val play: () -> Unit = {
                    if (!GamePortUi.launch(ctx, e.appId)) Toast.makeText(ctx, R.string.ports_cannot_open, Toast.LENGTH_LONG).show()
                }
                if (update) SecondaryButton(stringResource(R.string.ports_play), modifier = Modifier.testTag("gameport-play-${e.appId}"), onClick = play)
                else PrimaryButton(stringResource(R.string.ports_play), main = true, modifier = lead.testTag("gameport-play-${e.appId}"), onClick = play)
                SecondaryButton(stringResource(R.string.gameport_uninstall), modifier = Modifier.testTag("gameport-uninstall")) { GamePortUi.uninstall(e.appId) }
            } else if (!e.owned) {
                if (e.free) PrimaryButton(stringResource(R.string.gameport_add_free), enabled = GamePortUi.auth is com.droiddeck.launcher.gameport.core.model.AuthState.SignedIn && e.appId !in GamePortUi.claiming,
                    main = true, modifier = lead.testTag("gameport-claim-${e.appId}")) { GamePortUi.claim(e) }
                SecondaryButton(stringResource(R.string.gameport_open_store) + (GamePortUi.priceLabel(e)?.let { " · $it" }.orEmpty()), modifier = if (e.free) Modifier else lead,
                ) { runCatching { ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(GamePortUi.storeUrl(e))).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) } }
            } else PrimaryButton(stringResource(R.string.ports_install) + size, enabled = GamePortUi.canInstall(e), main = true, modifier = lead.testTag("gameport-install-${e.appId}")) {
                GamePortUi.install(e)
            }
        }
    }
}

// The game's saves: this device against Steam Cloud, with what is left to send or fetch.
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GamePortSaves(e: Entry) {
    val line = GamePortUi.savesLine(e.appId) ?: return
    SettingsGroup(stringResource(R.string.gameport_saves)) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(line, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SecondaryButton(stringResource(R.string.gameport_saves_send), compact = true, modifier = Modifier.testTag("gameport-saves-send")) { GamePortUi.sendSaves(e.appId) }
                SecondaryButton(stringResource(R.string.gameport_saves_fetch), compact = true, modifier = Modifier.testTag("gameport-saves-fetch")) { GamePortUi.fetchSaves(e.appId) }
            }
        }
    }
}

// Achievements as a line, and the extra content the account has with a button each.
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GamePortExtras(e: Entry) {
    val achievements = GamePortUi.achievementsLine(e.appId)
    val extras = GamePortUi.extras(e.appId)
    if (achievements != null) SettingsGroup(stringResource(R.string.gameport_achievements)) {
        Text(achievements, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp))
    }
    if (extras.isNotEmpty()) SettingsGroup(stringResource(R.string.gameport_extras)) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            extras.forEach { dlc ->
                val work = GamePortUi.extraWork(e.appId, dlc)
                val installed = GamePortUi.extraInstalled(e.appId, dlc)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(dlc.name, fontSize = 14.sp, color = MaterialTheme.colorScheme.onBackground, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(work?.error ?: formatBytes(dlc.installBytes), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    when {
                        work != null && work.error == null -> SecondaryButton(stringResource(R.string.ports_working), enabled = false, compact = true, progress = work.progress.takeIf { it > 0f }) {}
                        installed -> SecondaryButton(stringResource(R.string.gameport_remove), compact = true, modifier = Modifier.testTag("gameport-extra-remove-${dlc.appId}")) { GamePortUi.removeExtra(e.appId, dlc) }
                        else -> SecondaryButton(stringResource(R.string.ports_install), compact = true, modifier = Modifier.testTag("gameport-extra-install-${dlc.appId}")) { GamePortUi.installExtra(e.appId, dlc) }
                    }
                }
            }
        }
    }
}
