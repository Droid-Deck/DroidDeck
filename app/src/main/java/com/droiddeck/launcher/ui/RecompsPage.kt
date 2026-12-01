package com.droiddeck.launcher.ui

import android.content.Intent
import android.net.Uri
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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.FilterAlt
import androidx.compose.material.icons.filled.Sort
import androidx.compose.material3.Icon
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
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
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
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.runtime.RecompAndroid
import com.droiddeck.launcher.runtime.RecompCatalog
import com.droiddeck.launcher.runtime.RecompData
import com.droiddeck.launcher.runtime.RecompInstaller
import com.droiddeck.launcher.store.RecompsState
import com.droiddeck.launcher.store.UserAppsState
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoresState

// The first five narrow by your state; the HAS_ ones by which builds a project publishes. Every ticked filter must
// hold, so Linux ARM64 + Linux x86-64 + Windows leaves only projects with all three.
internal enum class RecompFilter(val build: RecompCatalog.Platform? = null) {
    INSTALLED, OWNED, NATIVE, UPDATE, NO_SETUP,
    HAS_LINUX_ARM64(RecompCatalog.Platform.LINUX_ARM64), HAS_LINUX_X64(RecompCatalog.Platform.LINUX_X64),
    HAS_WINDOWS(RecompCatalog.Platform.WINDOWS_X64), HAS_ANDROID(RecompCatalog.Platform.ANDROID),
}

internal enum class RecompSort { BEST, POPULAR, UPDATED, LISTED, TITLE }

// Kept while the app runs, like the Library's search and sort, so leaving the tab and coming back keeps your place.
internal object RecompsView {
    var query by mutableStateOf("")
    var filters by mutableStateOf(emptySet<RecompFilter>())
    var sort by mutableStateOf(RecompSort.BEST)
    var system by mutableStateOf<String?>(null)
    var open by mutableStateOf<String?>(null)
}

internal class RecompRow(
    val entry: RecompCatalog.Entry, val data: RecompData.State, val installed: RecompInstaller.Installed?,
    val update: RecompInstaller.Release?,
) {
    val platform get() = installed?.platform?.let { RecompCatalog.Platform.of(it) } ?: entry.preferred()?.platform
}

internal fun recompRows(): List<RecompRow> = RecompsState.entries.map { e ->
    RecompRow(e, RecompsState.data[e.id] ?: RecompData.State.BringYourOwn(e.data), RecompsState.installed[e.id], RecompsState.updates[e.id])
}

private val NATIVE = setOf(RecompCatalog.Platform.LINUX_ARM64, RecompCatalog.Platform.ANDROID)

private fun RecompRow.owned() = data is RecompData.State.Found || data is RecompData.State.Owned || data is RecompData.State.Incomplete

internal fun RecompRow.matches(filter: RecompFilter): Boolean = when (filter) {
    RecompFilter.INSTALLED -> installed != null
    RecompFilter.OWNED -> owned()
    RecompFilter.NATIVE -> platform in NATIVE
    RecompFilter.UPDATE -> update != null
    RecompFilter.NO_SETUP -> entry.setup == null
    else -> entry.build(filter.build!!) != null
}

internal fun RecompRow.matches(query: String): Boolean = query.isBlank() || query.trim().split(Regex("\\s+")).all { word ->
    listOf(entry.name, entry.game, entry.origin, entry.repo).any { it.contains(word, ignoreCase = true) }
}

// The original systems present in the list, most entries first; a system with one entry is not worth a chip.
internal fun recompSystems(rows: List<RecompRow>): List<Pair<String, Int>> =
    rows.groupingBy { it.entry.origin }.eachCount().filter { (origin, n) -> origin.isNotEmpty() && n > 1 }
        .toList().sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })

// Best for you: installed, then games you have on a store, then native builds, each by popularity.
internal fun RecompRow.rank(): Int = when {
    installed != null -> 0
    data is RecompData.State.Found -> 1
    owned() -> 2
    platform in NATIVE -> 3
    else -> 4
}

internal fun recompOrder(sort: RecompSort): Comparator<RecompRow> = when (sort) {
    RecompSort.BEST -> compareBy<RecompRow> { it.rank() }.thenByDescending { it.entry.popularity }
    RecompSort.POPULAR -> compareByDescending { it.entry.popularity }
    RecompSort.UPDATED -> compareByDescending { it.entry.updated }
    RecompSort.LISTED -> compareByDescending { it.entry.listed }
    RecompSort.TITLE -> compareBy { it.entry.name.lowercase() }
}.thenBy { it.entry.name.lowercase() }

internal fun visibleRecomps(rows: List<RecompRow>, query: String, filters: Set<RecompFilter>, system: String?, sort: RecompSort): List<RecompRow> =
    rows.filter { r -> r.matches(query) && filters.all { r.matches(it) } && (system == null || r.entry.origin == system) }.sortedWith(recompOrder(sort))

private val RecompTileWidth = 116.dp

@Composable
internal fun RecompsPage(s: FrontEndState, a: FrontEndActions, onSelect: (String) -> Unit, modifier: Modifier) {
    val ctx = LocalContext.current
    val steamOwned = s.steamGames.filter { it.source == Library.SOURCE_STEAM }.map { it.appId to it.name }
    LaunchedEffect(steamOwned.size, StoresState.installed.size, StoresState.library.size) {
        RecompsState.refresh(ctx, steamOwned)
        UserAppsState.refresh(ctx)
    }
    val lifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) RecompsState.refresh(ctx, steamOwned)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val rows = remember(RecompsState.entries, RecompsState.data, RecompsState.installed, RecompsState.updates) { recompRows() }
    val opened = RecompsView.open?.let { id -> rows.firstOrNull { it.entry.id == id } }
    if (opened != null) {
        BackHandler { RecompsView.open = null }
        RecompDetail(opened, s, a, onSelect, steamOwned, modifier)
        return
    }
    val searched = remember(rows, RecompsView.query) { rows.filter { it.matches(RecompsView.query) } }
    val shown = remember(searched, RecompsView.filters, RecompsView.system, RecompsView.sort) {
        visibleRecomps(searched, "", RecompsView.filters, RecompsView.system, RecompsView.sort)
    }
    val systems = remember(searched, RecompsView.filters) { recompSystems(searched.filter { r -> RecompsView.filters.all { r.matches(it) } }) }
    val colors = MaterialTheme.colorScheme
    Column(modifier) {
        ModeHeader(
            stringResource(R.string.rail_recomps), RecompsView.query, { RecompsView.query = it },
            placeholder = stringResource(R.string.recomps_search), inlineWhenStacked = true,
            lead = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(end = 4.dp)) {
                    Text(stringResource(R.string.rail_recomps), fontSize = if (LocalNarrowPane.current) 20.sp else 24.sp, fontWeight = FontWeight.Bold,
                        color = colors.onBackground, maxLines = 1)
                    Text(shown.size.toString(), fontSize = 13.sp, color = colors.onSurfaceVariant, maxLines = 1, modifier = Modifier.testTag("recomps-count"))
                }
            },
        ) {
            RecompFilterButton(searched)
            RecompSortButton()
            DisplayButton()
        }
        ActiveFilters()
        if (systems.size > 1) Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 8.dp, bottom = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TabChip(stringResource(R.string.recomps_every_system), RecompsView.system == null, Modifier.testTag("recomps-system-all")) { RecompsView.system = null }
            systems.forEach { (origin, n) ->
                TabChip("$origin · $n", RecompsView.system == origin, Modifier.testTag("recomps-system-$origin")) {
                    RecompsView.system = if (RecompsView.system == origin) null else origin
                }
            }
        }
        UserAppsState.lastError?.let { Box(Modifier.padding(top = 8.dp)) { Note(it) } }
        when {
            RecompsState.loading -> Text("…", color = colors.onSurfaceVariant, modifier = Modifier.padding(top = 16.dp))
            rows.isEmpty() -> Box(Modifier.padding(top = 12.dp)) { Note(stringResource(R.string.recomps_empty)) }
            shown.isEmpty() -> Box(Modifier.padding(top = 12.dp)) { Note(stringResource(R.string.recomps_none_here)) }
            else -> {
                val level = LibraryDisplay.level
                LazyVerticalGrid(
                    columns = remember(level) { LevelCells(RecompTileWidth, level) }, state = rememberLazyGridState(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp),
                    modifier = Modifier.fillMaxSize().testTag("recomps-list"),
                ) {
                    items(shown, key = { it.entry.id }) { row -> RecompTile(row, first = row === shown.first()) { RecompsView.open = row.entry.id } }
                    item(key = "credits", span = { GridItemSpan(maxLineSpan) }) {
                        Text(stringResource(R.string.recomps_credits), fontSize = 11.sp, color = colors.onSurfaceVariant,
                            modifier = Modifier.padding(top = 12.dp).testTag("recomps-credits"))
                    }
                }
            }
        }
    }
}

@Composable
private fun filterLabel(f: RecompFilter) = stringResource(when (f) {
    RecompFilter.INSTALLED -> R.string.recomps_filter_installed
    RecompFilter.OWNED -> R.string.recomps_filter_owned
    RecompFilter.NATIVE -> R.string.recomps_filter_native
    RecompFilter.UPDATE -> R.string.recomps_filter_update
    RecompFilter.NO_SETUP -> R.string.recomps_filter_no_setup
    RecompFilter.HAS_LINUX_ARM64 -> R.string.recomps_has_linux_arm64
    RecompFilter.HAS_LINUX_X64 -> R.string.recomps_has_linux_x64
    RecompFilter.HAS_WINDOWS -> R.string.recomps_has_windows
    RecompFilter.HAS_ANDROID -> R.string.recomps_has_android
})

@Composable
private fun sortLabel(sort: RecompSort) = stringResource(when (sort) {
    RecompSort.BEST -> R.string.recomps_sort_best
    RecompSort.POPULAR -> R.string.recomps_sort_popular
    RecompSort.UPDATED -> R.string.recomps_sort_updated
    RecompSort.LISTED -> R.string.recomps_sort_listed
    RecompSort.TITLE -> R.string.recomps_sort_title
})

@Composable
private fun RecompFilterButton(rows: List<RecompRow>) {
    val pal = LocalPalette.current
    val title = stringResource(R.string.library_filter)
    var at by remember { mutableStateOf<Rect?>(null) }
    val counts = remember(rows) { RecompFilter.entries.associateWith { f -> rows.count { it.matches(f) } } }
    Box(Modifier.onGloballyPositioned { at = it.boundsInRoot() }.testTag("recomps-filter")) {
        HeaderIconButton(title, Icons.Filled.FilterAlt, "recomps-filter") {
            val from = at ?: return@HeaderIconButton
            Steps.ask(StepAsk(
                anchor = from, side = StepSide.Left, accent = pal.signal, pillCorner = 8.dp, items = RecompFilter.entries.size + 2,
                handle = { Icon(Icons.Filled.FilterAlt, null, tint = pal.signal, modifier = Modifier.size(18.dp)) },
            ) {
                StepTitle(title)
                StepList {
                    var item = 0
                    listOf(R.string.recomps_filter_show to RecompFilter.entries.filter { it.build == null },
                        R.string.recomps_filter_builds to RecompFilter.entries.filter { it.build != null }).forEach { (heading, group) ->
                        Text(stringResource(heading), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.stepItem(item++).padding(start = 4.dp, top = 8.dp, bottom = 2.dp))
                        group.forEach { f ->
                            StepChoice(
                                filterLabel(f), selected = f in RecompsView.filters, enabled = open, trailing = counts[f]?.toString(),
                                modifier = Modifier.fillMaxWidth().stepItem(item++).testTag("recomps-filter-${f.name.lowercase()}")
                                    .then(if (f.ordinal == 0) Modifier.focusRequester(first) else Modifier),
                            ) {
                                RecompsView.filters = if (f in RecompsView.filters) RecompsView.filters - f else RecompsView.filters + f
                            }
                        }
                    }
                }
            })
        }
        if (RecompsView.filters.isNotEmpty()) Box(Modifier.align(Alignment.TopEnd).size(8.dp).clip(CircleShape).background(pal.signal))
    }
}

@Composable
private fun RecompSortButton() {
    val pal = LocalPalette.current
    val title = stringResource(R.string.stores_sort)
    var at by remember { mutableStateOf<Rect?>(null) }
    Box(Modifier.onGloballyPositioned { at = it.boundsInRoot() }.testTag("recomps-sort")) {
        HeaderIconButton(title + " · " + sortLabel(RecompsView.sort), Icons.Filled.Sort, "recomps-sort") {
            val from = at ?: return@HeaderIconButton
            Steps.ask(StepAsk(
                anchor = from, side = StepSide.Left, accent = pal.signal, pillCorner = 8.dp, items = RecompSort.entries.size,
                handle = { Icon(Icons.Filled.Sort, null, tint = pal.signal, modifier = Modifier.size(18.dp)) },
            ) {
                StepTitle(title)
                StepList {
                    RecompSort.entries.forEachIndexed { i, sort ->
                        StepChoice(
                            sortLabel(sort), selected = sort == RecompsView.sort, enabled = open,
                            modifier = Modifier.fillMaxWidth().stepItem(i).testTag("recomps-sort-${sort.name.lowercase()}")
                                .then(if (sort == RecompsView.sort) Modifier.focusRequester(first) else Modifier),
                        ) {
                            RecompsView.sort = sort
                            Steps.fold()
                        }
                    }
                }
            })
        }
    }
}

// The filters in use, each one a tap to remove, so a filtered grid never looks like the whole list.
@Composable
private fun ActiveFilters() {
    val filters = RecompsView.filters
    if (filters.isEmpty() && RecompsView.sort == RecompSort.BEST) return
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        if (RecompsView.sort != RecompSort.BEST) Text(sortLabel(RecompsView.sort), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 6.dp))
        filters.sortedBy { it.ordinal }.forEach { f ->
            TabChip(filterLabel(f) + "  ✕", true, Modifier.testTag("recomps-active-${f.name.lowercase()}")) { RecompsView.filters = RecompsView.filters - f }
        }
        if (filters.size > 1) TabChip(stringResource(R.string.recomps_clear_filters), false) { RecompsView.filters = emptySet() }
    }
}

@Composable
private fun platformShort(platform: RecompCatalog.Platform?) = when (platform) {
    RecompCatalog.Platform.LINUX_ARM64 -> stringResource(R.string.recomps_runs_native)
    RecompCatalog.Platform.ANDROID -> stringResource(R.string.recomps_runs_android)
    RecompCatalog.Platform.LINUX_X64 -> stringResource(R.string.recomps_runs_fex)
    RecompCatalog.Platform.WINDOWS_X64 -> stringResource(R.string.recomps_runs_proton)
    null -> ""
}

@Composable
private fun RecompTile(row: RecompRow, first: Boolean, onOpen: () -> Unit) {
    val pal = LocalPalette.current
    val src = remember { MutableInteractionSource() }
    val hot = rememberHot(src)
    val e = row.entry
    val installing = UserAppsState.working == e.name
    Column(
        Modifier.fillMaxWidth().testTag("recomp-${e.id}").paneItem("recomp:${e.id}").then(if (first) Modifier.paneEntry() else Modifier)
            .clip(RoundedCornerShape(10.dp)).glideBorder(hot, RoundedCornerShape(10.dp), pal.signal, pal.line)
            .hoverable(src).clickable(role = Role.Button, interactionSource = src, indication = LocalIndication.current, onClick = onOpen)
            .controllerConfirm(onClick = onOpen),
    ) {
        ArtCard(
            e.name, wide = e.art, tall = e.cover ?: e.art, download = null, hot = hot, capsule = true,
            chip = if (installing) stringResource(R.string.recomps_installing) else null,
            badge = { TileBadges(row) },
        ) {
            Text(listOf(e.origin, platformShort(row.platform)).filter { it.isNotEmpty() }.joinToString(" · "),
                fontSize = 10.sp, color = Color.White.copy(alpha = 0.75f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.BoxScope.TileBadges(row: RecompRow) {
    val pal = LocalPalette.current
    Column(Modifier.align(Alignment.TopStart).padding(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (row.installed != null) Icon(Icons.Filled.CheckCircle, stringResource(R.string.recomps_filter_installed), tint = pal.good,
            modifier = Modifier.size(18.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.55f)))
        val store = when (val d = row.data) {
            is RecompData.State.Found -> d.store
            is RecompData.State.Owned -> d.store
            is RecompData.State.Incomplete -> d.store
            else -> null
        }
        if (store != null) Text(store.shortLabel, fontSize = 9.sp, fontWeight = FontWeight.Bold, color = Color.White,
            modifier = Modifier.clip(RoundedCornerShape(4.dp)).background(Color.Black.copy(alpha = 0.6f)).padding(horizontal = 5.dp, vertical = 2.dp))
    }
    if (row.update != null) Box(Modifier.align(Alignment.TopEnd).padding(7.dp).size(9.dp).clip(CircleShape).background(AttentionAmber))
}

@Composable
private fun buildLabel(platform: RecompCatalog.Platform?) = stringResource(when (platform) {
    RecompCatalog.Platform.LINUX_ARM64 -> R.string.recomps_build_linux_arm64
    RecompCatalog.Platform.LINUX_X64 -> R.string.recomps_build_linux_x64
    RecompCatalog.Platform.WINDOWS_X64 -> R.string.recomps_build_windows_x64
    RecompCatalog.Platform.ANDROID -> R.string.recomps_build_android
    else -> R.string.recomps_build_none
})

private fun storeName(store: Store) = store.shortLabel

private fun sourceName(source: String): String? = listOf(RecompCatalog.DECOMP_BUDDY, RecompCatalog.RECOMP_LAUNCHER, RecompCatalog.RECOMPA)
    .firstOrNull { it.id == source }?.name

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
private fun RecompDetail(
    row: RecompRow, s: FrontEndState, a: FrontEndActions, onSelect: (String) -> Unit, steamOwned: List<Pair<Int, String>>, modifier: Modifier,
) {
    val ctx = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val e = row.entry
    val open: (String) -> Unit = { url -> runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
    var picked by remember(e.id, row.installed?.platform) { mutableStateOf<RecompCatalog.Platform?>(null) }
    BoxWithConstraints(modifier) {
        val stacked = maxWidth < 640.dp
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp).testTag("recomp-detail-${e.id}")) {
            BackLink(stringResource(R.string.rail_recomps)) { RecompsView.open = null }
            val cover: @Composable () -> Unit = {
                Box(Modifier.width(if (stacked) 132.dp else 180.dp).aspectRatio(5f / 7f).clip(RoundedCornerShape(12.dp)).background(artBrush(hueOf(e.name))),
                    contentAlignment = Alignment.Center) {
                    Text(e.name.take(1), fontSize = 40.sp, fontWeight = FontWeight.Bold, color = colors.onBackground.copy(alpha = 0.5f))
                    (e.cover ?: e.art)?.let { AsyncImage(model = it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize()) }
                }
            }
            val heading: @Composable () -> Unit = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(e.name, fontSize = 26.sp, fontWeight = FontWeight.Bold, color = colors.onBackground)
                    val kind = stringResource(if (e.type == "recomp") R.string.recomps_kind_recomp else R.string.recomps_kind_port, e.origin)
                    Text(listOf(e.game.takeIf { it != e.name }, kind).filterNotNull().joinToString(" · "), fontSize = 14.sp, color = colors.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Chip(buildLabel(row.platform), ok = row.platform in NATIVE)
                        dataLine(row.data)?.let { (t, ok) -> Chip(t, ok) }
                        if (e.setup != null) Chip(stringResource(R.string.recomps_setup), ok = false)
                    }
                    Spacer(Modifier.height(4.dp))
                    RecompActions(row, s, a, onSelect, steamOwned, open, picked)
                }
            }
            if (stacked) Column(verticalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.padding(top = 8.dp)) { cover(); heading() }
            else Row(horizontalArrangement = Arrangement.spacedBy(22.dp), modifier = Modifier.padding(top = 8.dp)) {
                cover(); Box(Modifier.weight(1f)) { heading() }
            }
            if (UserAppsState.working == e.name && UserAppsState.stage != null) {
                Text(UserAppsState.stage.orEmpty(), fontSize = 12.sp, color = pal.signal, modifier = Modifier.padding(top = 10.dp))
            }
            DetailSection(stringResource(R.string.recomps_section_needs)) {
                val found = row.data as? RecompData.State.Found
                when {
                    found != null -> DetailText(stringResource(R.string.recomps_data_folder, found.guest))
                    row.data is RecompData.State.NotNeeded -> DetailText(stringResource(R.string.recomps_needs_nothing))
                    else -> DetailText(e.data.label)
                }
                e.data.file?.let { DetailText(stringResource(R.string.recomps_needs_file, it)) }
                if (row.data is RecompData.State.BringYourOwn && e.data.note.isNotEmpty() && e.data.note != e.data.label) DetailText(e.data.note)
                e.setup?.takeIf { it.isNotBlank() }?.let { DetailText(it) }
            }
            DetailSection(stringResource(R.string.recomps_section_builds)) {
                val installedAs = row.installed?.platform?.let { RecompCatalog.Platform.of(it) }
                e.builds.sortedBy { RecompCatalog.PREFERENCE.indexOf(it.platform).let { i -> if (i < 0) 99 else i } }.forEach { b ->
                    val status = when {
                        installedAs == b.platform -> stringResource(R.string.recomps_build_installed)
                        installedAs == RecompCatalog.Platform.LINUX_ARM64 && b.platform == RecompCatalog.Platform.LINUX_X64 &&
                            e.build(RecompCatalog.Platform.LINUX_ARM64) == null -> stringResource(R.string.recomps_build_installed_arm)
                        else -> b.tag
                    }
                    BuildChoice(buildLabel(b.platform), status, selected = (picked ?: row.platform) == b.platform,
                        modifier = Modifier.testTag("recomp-build-${b.platform.key}")) { picked = b.platform }
                }
                DetailText(stringResource(R.string.recomps_builds_hint))
            }
            DetailSection(stringResource(R.string.recomps_section_about)) {
                DetailText(e.repo)
                if (e.license.isNotEmpty()) DetailText(e.license)
                DetailText(e.sources.mapNotNull { sourceName(it) }.joinToString(" · ") { ctx.getString(R.string.recomps_via, it) })
            }
        }
    }
}

@Composable
private fun DetailSection(title: String, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 18.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(headingUppercase(title), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 2.dp))
        content()
    }
}

@Composable
private fun DetailText(text: String, strong: Boolean = false) =
    Text(text, fontSize = 13.sp, color = if (strong) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.onSurfaceVariant,
        fontWeight = if (strong) FontWeight.SemiBold else FontWeight.Normal)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecompActions(
    row: RecompRow, s: FrontEndState, a: FrontEndActions, onSelect: (String) -> Unit, steamOwned: List<Pair<Int, String>>, open: (String) -> Unit,
    picked: RecompCatalog.Platform?,
) {
    val ctx = LocalContext.current
    val e = row.entry
    val busy = UserAppsState.working
    val mine = busy == e.name
    val inst = row.installed
    val chosen = picked?.let { e.build(it) }
    val switching = inst != null && chosen != null && picked != row.platform
    val progress = if (mine) UserAppsState.percent.takeIf { it >= 0 }?.let { it / 100f } else null
    val focus = Modifier.paneEntry()
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when {
            inst == null || switching -> PrimaryButton(
                when {
                    switching -> stringResource(R.string.recomps_install_instead, buildLabel(picked))
                    picked != null -> stringResource(R.string.recomps_install_build, buildLabel(picked))
                    else -> stringResource(R.string.recomps_install)
                },
                enabled = (chosen ?: e.preferred()) != null && busy == null && s.ready, main = true,
                progress = progress, modifier = focus.testTag("recomp-install-${e.id}"),
            ) { RecompsState.install(ctx, e, steamOwned, chosen = chosen) }
            inst.appKey.startsWith("android:") -> PrimaryButton(stringResource(R.string.recomps_play), main = true,
                modifier = focus.testTag("recomp-play-${e.id}")) { RecompAndroid.launch(ctx, inst.appKey.removePrefix("android:")) }
            inst.appKey.startsWith("added:") -> PrimaryButton(stringResource(R.string.recomps_open_games), main = true, modifier = focus) { onSelect("games") }
            else -> PrimaryButton(stringResource(R.string.recomps_play), main = true, enabled = !s.busy, modifier = focus.testTag("recomp-play-${e.id}")) {
                UserAppsState.items.firstOrNull { it.key == inst.appKey }?.let(a.onUserApp)
            }
        }
        if (inst != null && row.update != null) SecondaryButton(stringResource(R.string.recomps_update, row.update.tag), enabled = busy == null,
            progress = progress) { RecompsState.install(ctx, e, steamOwned, row.update) }
        (row.data as? RecompData.State.Owned)?.item?.let { item ->
            SecondaryButton(stringResource(R.string.recomps_install_game)) { StoresState.requestInstall(ctx, item) }
        }
        SecondaryButton(stringResource(R.string.recomps_project)) { open(e.homepage) }
        if (inst != null) SecondaryButton(stringResource(R.string.recomps_remove), enabled = busy == null) {
            when {
                inst.appKey.startsWith("android:") -> RecompAndroid.uninstall(ctx, inst.appKey.removePrefix("android:"))
                inst.appKey.startsWith("added:") -> UserAppsState.run(ctx, e.name, R.string.recomps_removed, after = { RecompsState.refresh(ctx, steamOwned) }) { app, _ ->
                    RecompInstaller.remove(app, inst); null
                }
                else -> UserAppsState.items.firstOrNull { it.key == inst.appKey }?.let { app ->
                    UserAppsState.run(ctx, e.name, R.string.recomps_removed, after = { RecompsState.refresh(ctx, steamOwned) }) { c, p ->
                        com.droiddeck.launcher.runtime.UserApps.remove(c, app, p)
                    }
                }
            }
        }
    }
}

@Composable
private fun BuildChoice(label: String, status: String?, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val src = remember { MutableInteractionSource() }
    val hot = rememberHot(src)
    val shape = RoundedCornerShape(10.dp)
    Row(
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier.fillMaxWidth().clip(shape)
            .background(if (selected) pal.signal.copy(alpha = 0.12f) else Color.Transparent)
            .glideBorder(hot, shape, pal.signal, if (selected) pal.signal.copy(alpha = 0.5f) else pal.line)
            .hoverable(src).clickable(interactionSource = src, indication = LocalIndication.current, role = Role.RadioButton, onClick = onClick)
            .controllerConfirm(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Box(Modifier.size(18.dp).clip(CircleShape).background(if (selected) pal.signal else Color.Transparent)
            .glideBorder(false, CircleShape, pal.signal, if (selected) pal.signal else colors.onSurfaceVariant), contentAlignment = Alignment.Center) {
            if (selected) Box(Modifier.size(7.dp).clip(CircleShape).background(colors.background))
        }
        Text(label, fontSize = 14.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal, color = colors.onBackground,
            modifier = Modifier.weight(1f))
        if (!status.isNullOrEmpty()) Text(status, fontSize = 12.sp, color = colors.onSurfaceVariant, maxLines = 1)
    }
}
