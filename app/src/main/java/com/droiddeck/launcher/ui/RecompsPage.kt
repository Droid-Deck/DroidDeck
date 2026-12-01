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
import androidx.compose.foundation.layout.fillMaxSize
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
import com.droiddeck.launcher.runtime.RecompAndroid
import com.droiddeck.launcher.runtime.RecompCatalog
import com.droiddeck.launcher.runtime.RecompData
import com.droiddeck.launcher.runtime.RecompInstaller
import com.droiddeck.launcher.store.RecompsState
import com.droiddeck.launcher.store.UserAppsState
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoresState

internal enum class RecompFilter { ALL, INSTALLED, OWNED, NATIVE }

internal class RecompRow(
    val entry: RecompCatalog.Entry, val data: RecompData.State, val installed: RecompInstaller.Installed?,
    val update: RecompInstaller.Release?,
)

internal fun recompRows(): List<RecompRow> = RecompsState.entries.map { e ->
    RecompRow(e, RecompsState.data[e.id] ?: RecompData.State.BringYourOwn(e.data), RecompsState.installed[e.id], RecompsState.updates[e.id])
}

internal fun RecompRow.matches(filter: RecompFilter): Boolean = when (filter) {
    RecompFilter.ALL -> true
    RecompFilter.OWNED -> data is RecompData.State.Found || data is RecompData.State.Owned || data is RecompData.State.Incomplete
    RecompFilter.INSTALLED -> installed != null
    RecompFilter.NATIVE -> (installed?.platform?.let { RecompCatalog.Platform.of(it) } ?: entry.preferred()?.platform) in NATIVE
}

private val NATIVE = setOf(RecompCatalog.Platform.LINUX_ARM64, RecompCatalog.Platform.ANDROID)

// The original systems present in the list, most entries first; a system with one entry is not worth a chip.
internal fun recompSystems(rows: List<RecompRow>): List<Pair<String, Int>> =
    rows.groupingBy { it.entry.origin }.eachCount().filter { (origin, n) -> origin.isNotEmpty() && n > 1 }
        .toList().sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })

private fun RecompRow.onSystem(system: String?) = system == null || entry.origin == system

// Installed first, then the ones whose game you already own, then the rest, each by popularity.
internal fun RecompRow.rank(): Int = when {
    installed != null -> 0
    data is RecompData.State.Found -> 1
    data is RecompData.State.Owned || data is RecompData.State.Incomplete -> 2
    else -> 3
}

internal fun RecompRow.matches(query: String): Boolean = query.isBlank() || query.trim().split(Regex("\\s+")).all { word ->
    listOf(entry.name, entry.game, entry.origin, entry.repo).any { it.contains(word, ignoreCase = true) }
}

private const val SHOWN_LIMIT = 300

@Composable
internal fun RecompsPage(s: FrontEndState, a: FrontEndActions, onSelect: (String) -> Unit, modifier: Modifier) {
    val ctx = LocalContext.current
    val steamOwned = s.steamGames.filter { it.source == Library.SOURCE_STEAM }.map { it.appId to it.name }
    LaunchedEffect(steamOwned.size, StoresState.installed.size, StoresState.library.size) {
        RecompsState.refresh(ctx, steamOwned)
        UserAppsState.refresh(ctx)
    }
    val lifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current.lifecycle
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) RecompsState.refresh(ctx, steamOwned)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    var filter by rememberSaveable { mutableStateOf(RecompFilter.ALL) }
    var system by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    val rows = androidx.compose.runtime.remember(RecompsState.entries, RecompsState.data, RecompsState.installed, RecompsState.updates) {
        recompRows().sortedWith(compareBy<RecompRow> { it.rank() }.thenByDescending { it.entry.popularity }.thenBy { it.entry.name.lowercase() })
    }
    val searched = rows.filter { it.matches(query) }
    val shown = searched.filter { it.matches(filter) && it.onSystem(system) }
    val systems = recompSystems(searched.filter { it.matches(filter) })
    BoxWithConstraints(modifier) {
        val columns = if (maxWidth >= 820.dp) 2 else 1
        val full: androidx.compose.foundation.lazy.grid.LazyGridItemSpanScope.() -> androidx.compose.foundation.lazy.grid.GridItemSpan =
            { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }
        androidx.compose.foundation.lazy.grid.LazyVerticalGrid(
            columns = androidx.compose.foundation.lazy.grid.GridCells.Fixed(columns),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 24.dp),
            modifier = Modifier.fillMaxSize().testTag("recomps-list"),
        ) {
            item(key = "header", span = full) {
                Column {
                    PageHeader(stringResource(R.string.rail_recomps))
                    Lede(stringResource(R.string.recomps_lede))
                    AdbTextField(
                        value = query, onValueChange = { query = it }, label = "", keyboardType = androidx.compose.ui.text.input.KeyboardType.Text,
                        imeAction = androidx.compose.ui.text.input.ImeAction.Search, placeholder = stringResource(R.string.recomps_search),
                        compact = true, showLabel = false, modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp).testTag("recomps-search"),
                    )
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        RecompFilter.entries.forEach { f ->
                            val count = searched.count { it.matches(f) && it.onSystem(system) }
                            TabChip("${filterLabel(f)} · $count", filter == f, Modifier.testTag("recomps-filter-${f.name.lowercase()}")) { filter = f }
                        }
                    }
                    if (systems.size > 1) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TabChip(stringResource(R.string.recomps_every_system), system == null, Modifier.testTag("recomps-system-all")) { system = null }
                        systems.forEach { (origin, n) ->
                            TabChip("$origin · $n", system == origin, Modifier.testTag("recomps-system-$origin")) { system = if (system == origin) null else origin }
                        }
                    }
                    UserAppsState.lastError?.let { Box(Modifier.padding(top = 10.dp)) { Note(it) } }
                }
            }
            when {
                RecompsState.loading -> item(key = "loading", span = full) { Text("…", color = MaterialTheme.colorScheme.onSurfaceVariant) }
                rows.isEmpty() -> item(key = "empty", span = full) { Note(stringResource(R.string.recomps_empty)) }
                shown.isEmpty() -> item(key = "none", span = full) { Note(stringResource(R.string.recomps_none_here)) }
                else -> {
                    val visible = shown.take(SHOWN_LIMIT)
                    items(visible.size, key = { visible[it].entry.id }) { i ->
                        RecompCard(visible[i], s, a, onSelect, first = i == 0, steamOwned = steamOwned, modifier = Modifier.fillMaxWidth())
                    }
                    if (shown.size > visible.size) item(key = "more", span = full) {
                        Text(stringResource(R.string.recomps_more_results, visible.size, shown.size), fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            item(key = "credits", span = full) {
                Text(stringResource(R.string.recomps_credits), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp).testTag("recomps-credits"))
            }
        }
    }
}

@Composable
private fun filterLabel(f: RecompFilter) = stringResource(when (f) {
    RecompFilter.ALL -> R.string.recomps_filter_all
    RecompFilter.OWNED -> R.string.recomps_filter_owned
    RecompFilter.INSTALLED -> R.string.recomps_filter_installed
    RecompFilter.NATIVE -> R.string.recomps_filter_native
})

@Composable
private fun buildLabel(platform: RecompCatalog.Platform?) = stringResource(when (platform) {
    RecompCatalog.Platform.LINUX_ARM64 -> R.string.recomps_build_linux_arm64
    RecompCatalog.Platform.LINUX_X64 -> R.string.recomps_build_linux_x64
    RecompCatalog.Platform.WINDOWS_X64 -> R.string.recomps_build_windows_x64
    RecompCatalog.Platform.ANDROID -> R.string.recomps_build_android
    else -> R.string.recomps_build_none
})

private fun storeName(store: Store) = store.shortLabel

private fun sourceName(source: String): String? = when (source) {
    else -> RecompCatalog.FEEDS.firstOrNull { it.id == source }?.name
}

@Composable
private fun dataLine(data: RecompData.State): Pair<String, Boolean>? = when (data) {
    RecompData.State.NotNeeded -> null
    is RecompData.State.Found -> when {
        data.checked -> stringResource(R.string.recomps_data_found_checked, storeName(data.store)) to true
        data.exact -> stringResource(R.string.recomps_data_found, storeName(data.store)) to true
        else -> stringResource(R.string.recomps_data_found_by_name, storeName(data.store)) to false
    }
    is RecompData.State.Incomplete -> stringResource(
        if (data.wrongVersion) R.string.recomps_data_wrong_version else R.string.recomps_data_missing_file,
        storeName(data.store), data.file.substringAfterLast('/'),
    ) to false
    is RecompData.State.Owned -> stringResource(R.string.recomps_data_owned, storeName(data.store)) to false
    is RecompData.State.BringYourOwn -> stringResource(R.string.recomps_data_bring, data.data.label.replace(Regex("^(your own |your )", RegexOption.IGNORE_CASE), "")) to false
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecompCard(
    row: RecompRow, s: FrontEndState, a: FrontEndActions, onSelect: (String) -> Unit, first: Boolean, steamOwned: List<Pair<Int, String>>, modifier: Modifier,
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
            if (e.android != null && build != RecompCatalog.Platform.ANDROID) Chip(stringResource(R.string.recomps_android_too), ok = false)
            if (e.setup != null) Chip(stringResource(R.string.recomps_setup), ok = false)
            e.sources.mapNotNull { sourceName(it) }.forEach { Chip(stringResource(R.string.recomps_via, it), ok = false) }
        }
        val found = row.data as? RecompData.State.Found
        if (found != null) Text(stringResource(R.string.recomps_data_folder, found.guest), fontSize = 11.sp, color = colors.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (row.data is RecompData.State.BringYourOwn && row.data.data.note.isNotEmpty()) {
            Text(row.data.data.note, fontSize = 11.sp, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (e.setup != null) Text(e.setup, fontSize = 11.sp, color = colors.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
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
                inst.appKey.startsWith("android:") -> PrimaryButton(stringResource(R.string.recomps_play), main = true, compact = true,
                    modifier = focus.testTag("recomp-play-${e.id}")) { RecompAndroid.launch(ctx, inst.appKey.removePrefix("android:")) }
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
                }
                else -> {}
            }
            if (inst != null) SecondaryButton(stringResource(R.string.recomps_remove), enabled = busy == null, compact = true) {
                if (inst.appKey.startsWith("android:")) {
                    RecompAndroid.uninstall(ctx, inst.appKey.removePrefix("android:"))
                } else if (inst.appKey.startsWith("added:")) {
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
