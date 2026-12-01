package com.droiddeck.launcher.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.droiddeck.launcher.R
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.runtime.RecompCatalog
import com.droiddeck.launcher.runtime.RecompData
import com.droiddeck.launcher.runtime.RecompInstaller
import com.droiddeck.launcher.store.RecompsState
import com.droiddeck.launcher.store.UserAppsState
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoresState

internal enum class RecompFilter { ALL, OWNED, BRING, INSTALLED }

internal class RecompRow(
    val entry: RecompCatalog.Entry, val data: RecompData.State, val installed: RecompInstaller.Installed?,
    val update: RecompInstaller.Release?,
)

internal fun recompRows(): List<RecompRow> = RecompsState.entries.map { e ->
    RecompRow(e, RecompsState.data[e.id] ?: RecompData.State.Missing(e.data.stores), RecompsState.installed[e.id], RecompsState.updates[e.id])
}

internal fun RecompRow.matches(filter: RecompFilter): Boolean = when (filter) {
    RecompFilter.ALL -> true
    RecompFilter.OWNED -> data is RecompData.State.Found || data is RecompData.State.Owned || data is RecompData.State.Incomplete
    RecompFilter.BRING -> data is RecompData.State.BringYourOwn
    RecompFilter.INSTALLED -> installed != null
}

// Installed first, then the ones whose game you already own, then the rest, each alphabetical.
internal fun RecompRow.rank(): Int = when {
    installed != null -> 0
    data is RecompData.State.Found -> 1
    data is RecompData.State.Owned || data is RecompData.State.Incomplete -> 2
    data is RecompData.State.BringYourOwn -> 3
    else -> 4
}

@Composable
internal fun RecompsPage(s: FrontEndState, a: FrontEndActions, onSelect: (String) -> Unit, modifier: Modifier) {
    val ctx = LocalContext.current
    val steamOwned = s.steamGames.filter { it.source == Library.SOURCE_STEAM }.map { it.appId }
    LaunchedEffect(steamOwned.size, StoresState.installed.size, StoresState.library.size) {
        RecompsState.refresh(ctx, steamOwned)
        UserAppsState.refresh(ctx)
    }
    var filter by rememberSaveable { mutableStateOf(RecompFilter.ALL) }
    val rows = recompRows().sortedWith(compareBy<RecompRow> { it.rank() }.thenBy { it.entry.name.lowercase() })
    Column(modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        PageHeader(stringResource(R.string.rail_recomps))
        Lede(stringResource(R.string.recomps_lede))
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RecompFilter.entries.forEach { f ->
                val count = rows.count { it.matches(f) }
                TabChip("${filterLabel(f)} · $count", filter == f, Modifier.testTag("recomps-filter-${f.name.lowercase()}")) { filter = f }
            }
        }
        UserAppsState.lastError?.let { Note(it) }
        val shown = rows.filter { it.matches(filter) }
        when {
            RecompsState.loading -> Text("…", color = MaterialTheme.colorScheme.onSurfaceVariant)
            rows.isEmpty() -> Note(stringResource(R.string.recomps_empty))
            shown.isEmpty() -> Note(stringResource(R.string.recomps_none_here))
            else -> BoxWithConstraints(Modifier.fillMaxWidth()) {
                val columns = if (maxWidth >= 820.dp) 2 else 1
                val gap = 12.dp
                Column(verticalArrangement = Arrangement.spacedBy(gap)) {
                    shown.chunked(columns).forEachIndexed { r, line ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                            line.forEachIndexed { c, row ->
                                RecompCard(row, s, a, onSelect, first = r == 0 && c == 0, steamOwned = steamOwned, modifier = Modifier.weight(1f))
                            }
                            repeat(columns - line.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun filterLabel(f: RecompFilter) = stringResource(when (f) {
    RecompFilter.ALL -> R.string.recomps_filter_all
    RecompFilter.OWNED -> R.string.recomps_filter_owned
    RecompFilter.BRING -> R.string.recomps_filter_bring
    RecompFilter.INSTALLED -> R.string.recomps_filter_installed
})

@Composable
private fun buildLabel(platform: RecompCatalog.Platform?) = stringResource(when (platform) {
    RecompCatalog.Platform.LINUX_ARM64 -> R.string.recomps_build_linux_arm64
    RecompCatalog.Platform.LINUX_X64 -> R.string.recomps_build_linux_x64
    RecompCatalog.Platform.WINDOWS_X64 -> R.string.recomps_build_windows_x64
    else -> R.string.recomps_build_none
})

private fun storeName(store: Store) = store.shortLabel

@Composable
private fun dataLine(data: RecompData.State): Pair<String, Boolean>? = when (data) {
    RecompData.State.NotNeeded -> null
    is RecompData.State.Found -> stringResource(R.string.recomps_data_found, storeName(data.store)) to true
    is RecompData.State.Owned -> stringResource(R.string.recomps_data_owned, storeName(data.store)) to false
    is RecompData.State.Incomplete -> stringResource(R.string.recomps_data_incomplete, storeName(data.store)) to false
    is RecompData.State.Missing -> stringResource(R.string.recomps_data_missing, data.refs.map { storeName(it.store) }.distinct().joinToString(" / ")) to false
    is RecompData.State.BringYourOwn -> stringResource(R.string.recomps_data_bring, data.data.label) to false
}

internal fun storeUrl(ref: RecompCatalog.StoreRef, game: String): String = when (ref.store) {
    Store.STEAM -> "https://store.steampowered.com/app/${ref.id}/"
    Store.GOG -> "https://www.gog.com/en/games?query=" + Uri.encode(game)
    else -> "https://www.google.com/search?q=" + Uri.encode("${ref.store.shortLabel} $game")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecompCard(
    row: RecompRow, s: FrontEndState, a: FrontEndActions, onSelect: (String) -> Unit, first: Boolean, steamOwned: List<Int>, modifier: Modifier,
) {
    val ctx = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val e = row.entry
    val shape = RoundedCornerShape(18.dp)
    val build = row.installed?.platform?.let { RecompCatalog.Platform.of(it) } ?: e.preferred()?.platform
    val busy = UserAppsState.working
    val mine = busy == e.name
    val open = { url: String -> runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
    Column(
        modifier.testTag("recomp-${e.id}").clip(shape).background(colors.surface).border(1.dp, pal.line, shape).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(64.dp).clip(Shape12).background(artBrush(hueOf(e.name))), contentAlignment = Alignment.Center) {
                Text(e.name.take(1), fontSize = 26.sp, fontWeight = FontWeight.Bold, color = colors.onBackground.copy(alpha = 0.6f))
                if (e.art != null) AsyncImage(model = e.art, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize())
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(e.name, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val kind = stringResource(if (e.type == "recomp") R.string.recomps_kind_recomp else R.string.recomps_kind_port, e.origin)
                Text("${e.game} · $kind", fontSize = 12.sp, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Chip(buildLabel(build), ok = row.installed != null)
            dataLine(row.data)?.let { (t, ok) -> Chip(t, ok) }
            if (e.android != null) Chip(stringResource(R.string.recomps_android_too), ok = false)
        }
        val found = row.data as? RecompData.State.Found
        if (found != null) Text(stringResource(R.string.recomps_data_folder, found.guest), fontSize = 11.sp, color = colors.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (row.data is RecompData.State.BringYourOwn && row.data.data.note.isNotEmpty()) {
            Text(row.data.data.note, fontSize = 11.sp, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (mine && UserAppsState.stage != null) Text(UserAppsState.stage.orEmpty(), fontSize = 11.sp, color = pal.signal, maxLines = 1, overflow = TextOverflow.Ellipsis)
        val focus = if (first) Modifier.paneEntry() else Modifier.paneItem("recomp:${e.id}")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val inst = row.installed
            val progress = if (mine) UserAppsState.percent.takeIf { it >= 0 }?.let { it / 100f } else null
            when {
                inst == null -> PrimaryButton(stringResource(R.string.recomps_install), enabled = build != null && busy == null && s.ready, main = true,
                    compact = true, progress = progress, modifier = focus.testTag("recomp-install-${e.id}")) {
                    RecompsState.install(ctx, e, steamOwned)
                }
                inst.appKey.startsWith("added:") -> PrimaryButton(stringResource(R.string.recomps_open_games), main = true, compact = true, modifier = focus) {
                    onSelect("games")
                }
                else -> PrimaryButton(stringResource(R.string.recomps_play), main = true, compact = true, enabled = !s.busy, modifier = focus.testTag("recomp-play-${e.id}")) {
                    UserAppsState.items.firstOrNull { it.key == inst.appKey }?.let(a.onUserApp)
                }
            }
            if (inst != null && row.update != null) SecondaryButton(stringResource(R.string.recomps_update, row.update.tag), enabled = busy == null,
                compact = true, progress = progress) { RecompsState.install(ctx, e, steamOwned, row.update) }
            when (val d = row.data) {
                is RecompData.State.Owned -> if (d.item != null) SecondaryButton(stringResource(R.string.recomps_install_game), compact = true) {
                    StoresState.requestInstall(ctx, d.item)
                } else SecondaryButton(stringResource(R.string.recomps_store_page), compact = true) {
                    e.data.stores.firstOrNull { it.store == d.store }?.let { open(storeUrl(it, e.game)) }
                }
                is RecompData.State.Missing -> d.refs.firstOrNull()?.let { ref ->
                    SecondaryButton(stringResource(R.string.recomps_store_page), compact = true) { open(storeUrl(ref, e.game)) }
                }
                else -> {}
            }
            if (inst != null) SecondaryButton(stringResource(R.string.recomps_remove), enabled = busy == null, compact = true) {
                if (inst.appKey.startsWith("added:")) {
                    UserAppsState.run(ctx, e.name, R.string.recomps_removed, after = { RecompsState.refresh(ctx, steamOwned) }) { app, _ ->
                        RecompInstaller.remove(app, inst); null
                    }
                } else UserAppsState.items.firstOrNull { it.key == inst.appKey }?.let { app ->
                    UserAppsState.run(ctx, e.name, R.string.recomps_removed, after = { RecompsState.refresh(ctx, steamOwned) }) { c, p ->
                        com.droiddeck.launcher.runtime.UserApps.remove(c, app, p)
                    }
                }
            } else SecondaryButton(stringResource(R.string.recomps_project), compact = true) { open(e.homepage) }
        }
    }
}
