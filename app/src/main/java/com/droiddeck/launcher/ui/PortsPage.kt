package com.droiddeck.launcher.ui

import android.app.Activity
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.focus.focusRequester
import androidx.compose.material.icons.filled.Sort
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import com.droiddeck.launcher.files.AllFilesAccess
import com.droiddeck.launcher.files.InAppFilePicker
import com.droiddeck.launcher.ports.PortApk
import com.droiddeck.launcher.ports.PortCatalog
import com.droiddeck.launcher.ports.PortData
import com.droiddeck.launcher.ports.PortMatch
import com.droiddeck.launcher.ports.PortPartial
import com.droiddeck.launcher.ports.PortsState
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoresState
import com.droiddeck.launcher.stores.formatBytes
import com.droiddeck.launcher.stores.formatSpeed
import com.droiddeck.launcher.stores.download.DownloadEntry
import com.droiddeck.launcher.stores.download.DownloadState
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import java.io.File

internal enum class PortFilter { ALL, YOURS, INSTALLED, UPDATES }

// SUGGESTED: installed ports, then games on this device, then games you own, each by popularity.
internal enum class PortSort { SUGGESTED, POPULAR, UPDATED, ADDED, TITLE_ASC, TITLE_DESC }

// Kept while the app runs, so leaving the tab and coming back keeps your place. [open] is also how the Library's
// "Android port" button opens a port.
internal object PortsView {
    var query by mutableStateOf("")
    var filter by mutableStateOf(PortFilter.ALL)
    var open by mutableStateOf<String?>(null)
    var sort by mutableStateOf(PortSort.SUGGESTED)
    // The Library's button for a game with several ports shows just those, under the game's name.
    var only by mutableStateOf<Pair<String, Set<String>>?>(null)
    // The list's place survives opening a port and coming back.
    val grid = androidx.compose.foundation.lazy.grid.LazyGridState()
    // Counts returns to DroidDeck, so checks of what Android allows are read again after a trip to its settings.
    var resumes by mutableIntStateOf(0)

    fun load(context: android.content.Context) {
        sort = SessionPrefs.portsSort(context)?.let { saved -> PortSort.entries.firstOrNull { it.name == saved } } ?: PortSort.SUGGESTED
    }

    fun sortBy(context: android.content.Context, to: PortSort) {
        sort = to
        SessionPrefs.setPortsSort(context, to.name)
    }
}

internal class PortRow(val port: PortCatalog.Port, val found: List<PortMatch.Found>, val installed: PortApk.Installed?) {
    val local get() = found.firstOrNull { it.installed }
    val owned get() = found.firstOrNull()
}

internal fun portRows(): List<PortRow> = PortsState.ports.map { PortRow(it, PortsState.found[it.id].orEmpty(), PortsState.installed[it.id]) }

internal fun PortRow.matches(query: String): Boolean = query.isBlank() || query.trim().split(Regex("\\s+")).all { word ->
    (port.titles + port.repos).any { it.contains(word, ignoreCase = true) }
}

// "Your games" are the ones still to set up: an installed port is under "Installed" instead.
internal fun PortRow.matches(filter: PortFilter): Boolean = when (filter) {
    PortFilter.ALL -> true
    PortFilter.YOURS -> found.isNotEmpty() && installed == null
    PortFilter.INSTALLED -> installed != null
    PortFilter.UPDATES -> PortsState.update(port) != null
}

// Installed ports first, then games whose files are on this device, then games you own, each by popularity.
internal fun PortRow.rank(): Int = when {
    installed != null -> 0
    local != null -> 1
    found.isNotEmpty() -> 2
    else -> 3
}

// What a tile and the Library's button say about a port: the next thing to do with it.
internal enum class PortStatus { UPDATE, READY, INSTALLED, FILES_FOUND, OWNED }

internal fun PortRow.status(): PortStatus? = when {
    installed != null && PortsState.update(port) != null -> PortStatus.UPDATE
    installed != null && PortsState.deliveredAny(port.id, port.needs, PortsState.preferredApk(port)) -> PortStatus.READY
    installed != null -> PortStatus.INSTALLED
    local != null -> PortStatus.FILES_FOUND
    found.isNotEmpty() -> PortStatus.OWNED
    else -> null
}

@Composable
private fun statusLabel(s: PortStatus) = stringResource(when (s) {
    PortStatus.UPDATE -> R.string.ports_state_update
    PortStatus.READY -> R.string.ports_state_ready
    PortStatus.INSTALLED -> R.string.ports_filter_installed
    PortStatus.FILES_FOUND -> R.string.ports_state_found
    PortStatus.OWNED -> R.string.ports_state_owned
})

private fun statusTone(s: PortStatus) = when (s) {
    PortStatus.UPDATE -> ChipTone.WARN
    PortStatus.READY, PortStatus.INSTALLED -> ChipTone.OK
    PortStatus.FILES_FOUND -> ChipTone.BUSY
    PortStatus.OWNED -> ChipTone.PLAIN
}

internal fun visiblePorts(rows: List<PortRow>, query: String, filter: PortFilter, sort: PortSort = PortSort.SUGGESTED): List<PortRow> {
    val byName = compareBy<PortRow> { it.port.name.lowercase() }
    val order = when (sort) {
        PortSort.SUGGESTED -> compareBy<PortRow> { it.rank() }.thenByDescending { it.port.downloads }.then(byName)
        PortSort.POPULAR -> compareByDescending<PortRow> { it.port.downloads }.then(byName)
        PortSort.UPDATED -> compareByDescending<PortRow> { it.port.updated }.then(byName)
        PortSort.ADDED -> compareByDescending<PortRow> { it.port.added }.then(byName)
        PortSort.TITLE_ASC -> byName
        PortSort.TITLE_DESC -> byName.reversed()
    }
    return rows.filter { it.matches(query) && it.matches(filter) }.sortedWith(order)
}

// Recompa writes its notes in Markdown; the page shows them as plain text.
internal fun plainText(md: String): String = md.replace(Regex("\\*\\*([^*]+)\\*\\*"), "$1").replace(Regex("(?<![\\w*])\\*([^*\\n]+)\\*"), "$1")
    .replace(Regex("`([^`]+)`"), "$1").replace(Regex("\\[([^\\]]+)]\\(([^)]+)\\)"), "$1 ($2)").trim()

private val PortTileWidth = 116.dp

@Composable
internal fun PortsPage(s: FrontEndState, a: FrontEndActions, modifier: Modifier) {
    val ctx = LocalContext.current
    remember { LibraryDisplay.load(ctx); PortsView.load(ctx) }
    // Owned games only count once each store's library is loaded, which otherwise waits for the Library tab.
    LaunchedEffect(Unit) { Store.entries.filter { StoresState.isSignedIn(it) }.forEach { StoresState.loadLibrary(ctx, it) } }
    // Stores replace a library's list in place (cache first, then the network), so the lists' identities are watched.
    val libraries = StoresState.library.values.map { System.identityHashCode(it) }
    LaunchedEffect(StoresState.installed, libraries, s.steamGames.size) { PortsState.refresh(ctx) }
    val lifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                PortsView.resumes++
                PortsState.resumeWaiting()
                PortsState.refreshInstalled(ctx)
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val rows = remember(PortsState.ports, PortsState.found, PortsState.installed) { portRows() }
    val opened = PortsView.open?.let { id -> rows.firstOrNull { it.port.id == id } }
    if (opened != null) {
        BackHandler { PortsView.open = null }
        PortDetail(opened, s, modifier)
        return
    }
    val only = PortsView.only
    val searched = remember(rows, PortsView.query, only) { rows.filter { it.matches(PortsView.query) && (only == null || it.port.id in only.second) } }
    val shown = remember(searched, PortsView.filter, PortsView.sort) { visiblePorts(searched, "", PortsView.filter, PortsView.sort) }
    val colors = MaterialTheme.colorScheme
    Column(modifier) {
        ModeHeader(
            stringResource(R.string.rail_ports), PortsView.query, { PortsView.query = it },
            placeholder = stringResource(R.string.ports_search), inlineWhenStacked = true,
            lead = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(end = 4.dp)) {
                    Text(stringResource(R.string.rail_ports), fontSize = if (LocalNarrowPane.current) 20.sp else 24.sp, fontWeight = FontWeight.Bold,
                        color = colors.onBackground, maxLines = 1)
                    Text(shown.size.toString(), fontSize = 13.sp, color = colors.onSurfaceVariant, maxLines = 1, modifier = Modifier.testTag("ports-count"))
                }
            },
        ) {
            // An action, not a filter: it stays in the header rather than scroll away with the chips.
            val pending = PortsState.updates.size
            if (pending > 0) {
                SecondaryButton(stringResource(R.string.ports_update_all, pending), compact = true,
                    enabled = PortsState.ports.none { PortsState.active(it.id, PortsState.JobKind.APK) != null },
                    modifier = Modifier.testTag("ports-update-all")) { PortsState.updateAll(ctx) }
            }
            PortSortButton()
            DisplayButton()
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 8.dp, bottom = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PortFilter.entries.forEach { f ->
                val n = searched.count { it.matches(f) }
                when {
                    // Opened from a game's Library page, the game's own chip takes the place of "All"; pressing it shows every port.
                    f == PortFilter.ALL && only != null -> TabChip("${only.first} · $n  ✕", PortsView.filter == f, Modifier.testTag("ports-only")) {
                        PortsView.only = null
                        PortsView.filter = PortFilter.ALL
                    }
                    f != PortFilter.UPDATES || n > 0 || PortsView.filter == f ->
                        TabChip("${filterLabel(f)} · $n", PortsView.filter == f, Modifier.testTag("ports-filter-${f.name.lowercase()}")) { PortsView.filter = f }
                }
            }
        }
        when {
            PortsState.loading && rows.isEmpty() -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 16.dp).height(3.dp))
            rows.isEmpty() -> Box(Modifier.padding(top = 12.dp)) { Note(stringResource(R.string.ports_empty)) }
            shown.isEmpty() -> Box(Modifier.padding(top = 12.dp)) {
                Note(stringResource(if (PortsView.filter == PortFilter.YOURS && PortsView.query.isBlank()) R.string.ports_none_yours else R.string.ports_none_here))
            }
            else -> {
                val level = LibraryDisplay.level
                LazyVerticalGrid(
                    columns = remember(level) { LevelCells(PortTileWidth, level) }, state = PortsView.grid,
                    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp),
                    modifier = Modifier.fillMaxSize().testTag("ports-list"),
                ) {
                    items(shown, key = { it.port.id }) { row -> PortTile(row, first = row === shown.first()) { PortsView.open = row.port.id } }
                    item(key = "credits", span = { GridItemSpan(maxLineSpan) }) {
                        Text(stringResource(R.string.ports_credits_short), fontSize = 11.sp, color = colors.onSurfaceVariant,
                            modifier = Modifier.padding(top = 12.dp).testTag("ports-credits"))
                    }
                }
            }
        }
    }
}

@Composable
private fun PortSortButton() {
    val pal = LocalPalette.current
    val title = stringResource(R.string.stores_sort)
    var at by remember { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    Box(Modifier.onGloballyPositioned { at = it.boundsInRoot() }) {
        HeaderIconButton(title, Icons.Filled.Sort, "ports-sort") {
            val from = at ?: return@HeaderIconButton
            Steps.ask(StepAsk(
                anchor = from, side = StepSide.Left, accent = pal.signal, pillCorner = 8.dp, items = PortSort.entries.size,
                handle = { Icon(Icons.Filled.Sort, null, tint = pal.signal, modifier = Modifier.size(18.dp)) },
            ) {
                StepTitle(title)
                StepList {
                    PortSort.entries.forEachIndexed { i, sort ->
                        val label = stringResource(when (sort) {
                            PortSort.SUGGESTED -> R.string.ports_sort_suggested
                            PortSort.POPULAR -> R.string.ports_sort_popular
                            PortSort.UPDATED -> R.string.ports_sort_updated
                            PortSort.ADDED -> R.string.ports_sort_added
                            PortSort.TITLE_ASC -> R.string.stores_sort_title_asc
                            PortSort.TITLE_DESC -> R.string.stores_sort_title_desc
                        })
                        StepChoice(
                            label, selected = sort == PortsView.sort, enabled = open,
                            modifier = Modifier.fillMaxWidth().stepItem(i).then(if (sort == PortsView.sort) Modifier.focusRequester(first) else Modifier),
                        ) {
                            PortsView.sortBy(ctx, sort)
                            scope.launch { PortsView.grid.scrollToItem(0) }
                            Steps.fold()
                        }
                    }
                }
            })
        }
    }
}

@Composable
private fun filterLabel(f: PortFilter) = stringResource(when (f) {
    PortFilter.ALL -> R.string.ports_filter_all
    PortFilter.YOURS -> R.string.ports_filter_yours
    PortFilter.INSTALLED -> R.string.ports_filter_installed
    PortFilter.UPDATES -> R.string.ports_filter_updates
})

@Composable
private fun PortTile(row: PortRow, first: Boolean, onOpen: () -> Unit) {
    val pal = LocalPalette.current
    val src = remember { MutableInteractionSource() }
    val hot = rememberHot(src)
    val p = row.port
    val working = PortsState.JobKind.entries.any { PortsState.active(p.id, it) != null }
    val status = row.status()
    val update = PortsState.update(p)
    Column(
        Modifier.fillMaxWidth().testTag("port-${p.id}").paneItem("port:${p.id}").then(if (first) Modifier.paneEntry() else Modifier)
            .clip(RoundedCornerShape(10.dp)).glideBorder(hot, RoundedCornerShape(10.dp), pal.signal, pal.line)
            .hoverable(src).clickable(role = Role.Button, interactionSource = src, indication = LocalIndication.current, onClick = onOpen)
            .controllerConfirm(onClick = onOpen),
    ) {
        ArtCard(
            p.name, wide = p.screenshots.firstOrNull(), tall = p.cover, download = null, hot = hot, capsule = true, chip = null,
            badge = {
                // Backed, since the chips' own fills are see-through and covers can be any colour.
                if (working || status != null) Box(Modifier.align(Alignment.TopStart).padding(6.dp).clip(RoundedCornerShape(6.dp))
                    .background(Color.Black.copy(alpha = 0.7f)).testTag("port-status-${p.id}")) {
                    when {
                        working -> StateChip(headingUppercase(stringResource(R.string.ports_working)), ChipTone.BUSY, small = true)
                        status != null -> StateChip(headingUppercase(statusLabel(status)), statusTone(status), small = true)
                    }
                }
                row.owned?.let { f -> Box(Modifier.align(Alignment.TopEnd).padding(6.dp)) { StateChip(f.copy.store.shortLabel, ChipTone.PLAIN, small = true) } }
            },
        ) {
            val line = when {
                update != null && row.installed != null -> "${row.installed.tag ?: row.installed.version.orEmpty()} → ${update.tag}"
                else -> p.game.takeIf { !it.equals(p.name, ignoreCase = true) } ?: originLabel(p.origin)
            }
            Text(line, fontSize = 10.sp, color = Color.White.copy(alpha = 0.75f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

private fun originLabel(origin: String) = when (origin) { "dos" -> "DOS"; "mac" -> "Mac"; else -> "PC" }

@Composable
private fun ownershipLine(row: PortRow): Pair<String, Boolean> {
    val best = row.owned ?: return stringResource(R.string.ports_data_none) to false
    val store = best.copy.store.shortLabel
    return when {
        best.installed && best.how == PortMatch.How.EXACT -> stringResource(R.string.ports_data_installed, store) to true
        best.installed -> stringResource(R.string.ports_data_installed_by_name, store) to true
        else -> stringResource(R.string.ports_data_owned, store) to false
    }
}

// One row of a port's readiness card.
private class Step(val state: CheckState, val title: String, val detail: String?, val tag: String, val action: (@Composable () -> Unit)? = null)

// What a job is doing, as the Downloads queue sees it: bytes, speed and time left.
@Composable
private fun jobText(d: DownloadEntry, kind: PortsState.JobKind): String = buildList {
    when {
        d.state == DownloadState.QUEUED -> add(stringResource(R.string.ports_job_queued, d.queuePosition.coerceAtLeast(1)))
        d.state == DownloadState.PAUSED -> add(stringResource(R.string.stores_dl_paused))
        d.stage == com.droiddeck.launcher.stores.download.DownloadStage.INSTALL && kind == PortsState.JobKind.APK ->
            add(stringResource(R.string.ports_waiting_android))
        d.bytesTotal > 0 -> add("${formatBytes(d.bytesDone)} / ${formatBytes(d.bytesTotal)}")
        else -> add(stringResource(if (kind == PortsState.JobKind.APK) R.string.ports_downloading_apk else R.string.ports_copying_start))
    }
    if (d.speedBps > 0) add(formatSpeed(d.speedBps))
    if (d.etaSeconds >= 0) add(stringResource(R.string.ports_left, com.droiddeck.launcher.stores.download.DownloadNotificationText.eta(d.etaSeconds)))
}.joinToString(" · ")

// Android throws when no shared storage volume is mounted; the copy then reports what is wrong.
private fun mayWriteShared() = runCatching { !AllFilesAccess.missing() }.getOrDefault(true)

private fun failed(portId: String, kind: PortsState.JobKind) = PortsState.entry(portId, kind)?.takeIf { it.state == DownloadState.FAILED }?.error

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PortDetail(row: PortRow, s: FrontEndState, modifier: Modifier) {
    val ctx = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val p = row.port
    var pickedApk by remember(p.id) { mutableStateOf<PortCatalog.Apk?>(null) }
    // The catalog is rebuilt on refresh, so a picked build is found again by its repo and package.
    val apk = pickedApk?.let { a -> p.apks.firstOrNull { it.repo == a.repo && it.pkg == a.pkg } } ?: PortsState.preferredApk(p)
    val all = PortsState.installedAll[p.id].orEmpty()
    fun installedOf(a: PortCatalog.Apk): PortApk.Installed? = all.firstOrNull { i -> (a.pkg ?: i.pkg) == i.pkg && (i.repo == null || i.repo == a.repo) }
    // What the page acts on: the chosen build when it is installed; nothing when it has a package of its own that isn't;
    // otherwise the installed build it would replace.
    val inst = apk?.let(::installedOf) ?: when {
        apk?.pkg != null -> all.firstOrNull { it.pkg == apk.pkg }
        else -> row.installed
    }
    val picked = pickedApk != null
    // Another build than the one installed: a different package, or another fork publishing the same package.
    // An installed copy of unknown origin counts as another build once the player picks one.
    val switching = inst != null && apk != null && ((apk.pkg != null && apk.pkg != inst.pkg) ||
        (if (inst.repo != null) apk.repo != inst.repo else picked))
    val update = inst?.let { PortsState.updateFor(p, it) }
    val files = (if (p.needs.isEmpty()) listOf(null) else p.needs).map { rememberFiles(row, it, apk, inst, several = p.needs.size > 1) }
    val steps = appSteps(row, apk, inst, switching, update) + files.flatMap { it.steps }
    val ready = inst != null && files.all { it.done } && steps.none { it.state == CheckState.WARN && it.tag == "port-check-access" }
    val passing = steps.count { it.state == CheckState.OK }
    val zipToImport = files.any { it.zipToImport }
    var open by remember(p.id, ready) { mutableStateOf(!ready || zipToImport) }
    // A failed update leaves the port playable; its error opens the card rather than hide behind Details.
    val warning = steps.firstOrNull { it.state == CheckState.WARN }?.tag
    LaunchedEffect(warning) { if (warning != null) open = true }
    BoxWithConstraints(modifier) {
        val stacked = maxWidth < 640.dp
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp).testTag("port-detail-${p.id}")) {
            BackLink(stringResource(R.string.rail_ports)) { PortsView.open = null }
            val actions: @Composable () -> Unit = { PortActions(row, apk, inst, switching, update) }
            Row(horizontalArrangement = Arrangement.spacedBy(if (stacked) 14.dp else 22.dp), modifier = Modifier.padding(top = 8.dp)) {
                Box(Modifier.width(if (stacked) 84.dp else 132.dp).aspectRatio(5f / 7f).clip(RoundedCornerShape(12.dp)).background(artBrush(hueOf(p.name))),
                    contentAlignment = Alignment.Center) {
                    Text(p.name.take(1), fontSize = 34.sp, fontWeight = FontWeight.Bold, color = colors.onBackground.copy(alpha = 0.5f))
                    p.cover?.let { AsyncImage(model = it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize()) }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(p.name, fontSize = if (stacked) 22.sp else 26.sp, fontWeight = FontWeight.Bold, color = colors.onBackground)
                    Text(stringResource(R.string.ports_kind, p.game.ifBlank { p.name }, originLabel(p.origin)), fontSize = 14.sp, color = colors.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        inst?.let { Chip(stringResource(R.string.ports_app_version, it.tag ?: it.version ?: ""), ok = true) }
                        ownershipLine(row).let { (t, ok) -> Chip(t, ok) }
                        if (p.vulkan) Chip(stringResource(R.string.ports_needs_vulkan), ok = false)
                        if (apk?.dualScreen == true) Chip(stringResource(R.string.ports_dual_screen), ok = true)
                    }
                    if (!stacked) Box(Modifier.padding(top = 4.dp)) { actions() }
                }
            }
            if (stacked) Box(Modifier.padding(top = 12.dp)) { actions() }
            // A running update or its error shows even while the installed build stays playable.
            val pending = steps.firstOrNull { it.state != CheckState.OK }?.title
            val line = when {
                ready -> pending ?: update?.let { stringResource(R.string.ports_update, it.tag) }.orEmpty()
                else -> pending.orEmpty()
            }
            Box(Modifier.testTag("port-readiness")) {
                ReadinessCard(passing, steps.size, line, open = open, onDetails = { open = !open },
                    title = if (ready && zipToImport) stringResource(R.string.ports_zip_ready) else null, ready = ready) {
                    steps.forEachIndexed { i, step ->
                        Box(Modifier.testTag(step.tag)) {
                            CheckRow(step.state, step.title, step.detail, divider = i < steps.lastIndex, detailLines = 3, action = step.action)
                        }
                    }
                }
            }
            files.forEach { it.group() }
            if (p.apks.size > 1) SettingsGroup(stringResource(R.string.ports_section_builds)) {
                val bad = PortsState.incompatible
                Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    p.apks.forEach { b ->
                        val status = listOfNotNull(
                            b.tag.takeIf { it.isNotBlank() },
                            stringResource(R.string.ports_beta).takeIf { b.beta },
                            stringResource(R.string.ports_dual_screen).takeIf { b.dualScreen },
                            stringResource(R.string.ports_not_for_device).takeIf { b.pkg != null && b.pkg in bad },
                            installedOf(b)?.let { i -> stringResource(R.string.ports_installed_version, i.tag ?: i.version ?: "") },
                        ).joinToString(" · ")
                        Choice(b.label ?: b.repo, status, selected = apk?.repo == b.repo && apk.pkg == b.pkg, modifier = Modifier.testTag("port-build-${b.repo}")) { pickedApk = b }
                    }
                }
            }
            SettingsGroup(stringResource(R.string.ports_section_about)) {
                if (p.description.isNotBlank()) SettingsRow(p.game.ifBlank { p.name }, p.description) {}
                val via = p.sources.mapNotNull { id -> PortCatalog.FEEDS.firstOrNull { it.id == id }?.name }.joinToString(" · ") { ctx.getString(R.string.ports_via, it) }
                SettingsRow(p.repos.joinToString(", "), via.ifBlank { null }) {
                    SecondaryButton(stringResource(R.string.ports_project), compact = true, modifier = Modifier.testTag("port-project-${p.id}")) { openUrl(ctx, p.homepage) }
                }
                if (inst != null) SettingsRow(stringResource(R.string.ports_uninstall_row), null) {
                    SecondaryButton(stringResource(R.string.ports_uninstall), compact = true, enabled = PortsState.active(p.id, PortsState.JobKind.APK) == null,
                        modifier = Modifier.testTag("port-uninstall-${p.id}")) { PortApk.uninstall(ctx, inst.pkg) }
                }
            }
        }
    }
}

// The readiness card's first rows: may DroidDeck install apps, and is the Android app installed and current.
@Composable
private fun appSteps(row: PortRow, apk: PortCatalog.Apk?, inst: PortApk.Installed?, switching: Boolean, update: PortCatalog.Apk?): List<Step> {
    val ctx = LocalContext.current
    val p = row.port
    val job = PortsState.active(p.id, PortsState.JobKind.APK)
    val filesError = failed(p.id, PortsState.JobKind.DATA) ?: failed(p.id, PortsState.JobKind.STORE)
    val error = failed(p.id, PortsState.JobKind.APK) ?: PortsState.errors[p.id]?.takeIf { it != filesError }
    val packageConflict = PortApk.hasPackageConflict(PortsState.packageConflicts[p.id].orEmpty(), apk?.pkg)
    // An update asks for the permission when it is pressed; listed here it would hold a playable port below "ready".
    val wantsInstall = inst == null || switching
    val mayInstall = remember(PortsView.resumes) { PortsState.canInstall(ctx) }
    val allow = stringResource(R.string.ports_allow)
    return buildList {
        if (wantsInstall && !mayInstall && job == null) add(Step(CheckState.WARN, stringResource(R.string.ports_check_installs),
            stringResource(R.string.ports_check_installs_detail), "port-check-installs") {
            SecondaryButton(allow, compact = true, modifier = Modifier.testTag("port-allow-installs")) { PortsState.askInstalls(ctx) }
        })
        val size = apk?.size?.takeIf { it > 0 }?.let { formatBytes(it) }
        add(when {
            job != null -> Step(CheckState.BUSY, stringResource(R.string.ports_check_app_busy), jobText(job, PortsState.JobKind.APK), "port-check-app") { DownloadsLink(p.id) }
            inst == null -> Step(CheckState.WARN, stringResource(R.string.ports_check_app),
                error ?: if (packageConflict) stringResource(R.string.ports_package_conflict)
                else listOfNotNull(size, stringResource(R.string.ports_check_app_detail)).joinToString(" · "), "port-check-app")
            inst.trust == PortApk.Trust.UNVERIFIED && apk != null && !switching -> Step(CheckState.WARN, stringResource(R.string.ports_check_app_ok),
                error ?: stringResource(R.string.ports_unverified), "port-check-app") {
                SecondaryButton(stringResource(R.string.ports_reinstall), compact = true, modifier = Modifier.testTag("port-reinstall-${p.id}")) { PortsState.installApk(ctx, p, apk) }
            }
            inst.trust == PortApk.Trust.OLD_KEY -> Step(CheckState.WARN, stringResource(R.string.ports_check_app_ok), stringResource(R.string.ports_old_key), "port-check-app")
            inst.trust == PortApk.Trust.UNKNOWN_SIGNER -> Step(CheckState.WARN, stringResource(R.string.ports_check_app_ok), stringResource(R.string.ports_unknown_signer), "port-check-app")
            error != null -> Step(CheckState.WARN, stringResource(R.string.ports_check_app_ok), error, "port-check-app")
            else -> Step(CheckState.OK, stringResource(R.string.ports_check_app_ok),
                listOfNotNull(inst.tag ?: inst.version, update?.let { stringResource(R.string.ports_update, it.tag) }).joinToString(" · ").ifBlank { null }, "port-check-app")
        })
    }
}

// One filled button: the next thing to do with the app. Everything else on the page is secondary.
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PortActions(row: PortRow, apk: PortCatalog.Apk?, inst: PortApk.Installed?, switching: Boolean, update: PortCatalog.Apk?) {
    val ctx = LocalContext.current
    val p = row.port
    val job = PortsState.active(p.id, PortsState.JobKind.APK)
    val mine = job != null
    val size = apk?.size?.takeIf { it > 0 }?.let { " · " + formatBytes(it) }.orEmpty()
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val lead = Modifier.paneEntry()
        when {
            // Once Android has the install (its prompt is open) the job can't be stopped from here; answer the prompt.
            mine -> SecondaryButton(stringResource(R.string.ports_cancel), enabled = job!!.interruptible, progress = job.fraction.takeIf { it > 0f }, modifier = lead.testTag("port-cancel")) {
                PortsState.cancel(ctx, p.id, PortsState.JobKind.APK)
            }
            inst == null || switching -> PrimaryButton(
                stringResource(if (switching) R.string.ports_install_this else R.string.ports_install) + size, enabled = apk != null, main = true,
                modifier = lead.testTag("port-install-${p.id}"),
            ) { apk?.let { PortsState.installApk(ctx, p, it) } }
            else -> PrimaryButton(stringResource(R.string.ports_play), main = true, modifier = lead.testTag("port-play-${p.id}")) {
                if (!PortApk.launch(ctx, inst.pkg)) Toast.makeText(ctx, R.string.ports_cannot_open, Toast.LENGTH_LONG).show()
            }
        }
        if (switching && !mine) SecondaryButton(stringResource(R.string.ports_play), modifier = Modifier.testTag("port-open-installed-${p.id}")) {
            if (!PortApk.launch(ctx, inst!!.pkg)) Toast.makeText(ctx, R.string.ports_cannot_open, Toast.LENGTH_LONG).show()
        }
        if (inst != null && update != null && !mine && !switching) SecondaryButton(stringResource(R.string.ports_update, update.tag) +
            update.size.takeIf { it > 0 }?.let { " · " + formatBytes(it) }.orEmpty(), modifier = Modifier.testTag("port-update-${p.id}")) {
            PortsState.installApk(ctx, p, update)
        }
    }
}

// Opens Downloads as a hop, so its back chip (and system back) return here, to the same port.
@Composable
private fun DownloadsLink(portId: String) {
    val show = LocalShowSection.current
    var at by remember { mutableStateOf(androidx.compose.ui.geometry.Rect.Zero) }
    val back = stringResource(R.string.rail_ports)
    Text(
        stringResource(R.string.ports_see_downloads), fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = LocalPalette.current.signal,
        modifier = Modifier.padding(start = 8.dp).testTag("port-see-downloads")
            .onGloballyPositioned { at = it.boundsInRoot() }.hopSource("port:$portId")
            .clip(RoundedCornerShape(6.dp)).clickable(role = Role.Button) {
                Hops.go(HopOrigin(PORTS_TAB, HOP_SURFACE_GAMES, null, "port:$portId", at, back, dest = "downloads", page = "downloads")) { show("downloads") }
            }.padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

private enum class Dest { PORT_FOLDER, NEW_FOLDER, ZIP, CUSTOM }

// One thing the port needs from the PC game: its rows in the readiness card, and the "Game files" group that says
// where they are copied from and to.
private class Files(val steps: List<Step>, val done: Boolean, val zipToImport: Boolean, val group: @Composable () -> Unit)

@Composable
private fun rememberFiles(row: PortRow, need0: PortCatalog.DataNeed?, apk: PortCatalog.Apk?, inst: PortApk.Installed?, several: Boolean): Files {
    // Instructions name the first build's package ("Android/data/<its package>/files"); another build reads its own.
    val need = need0?.let { n ->
        val mine = apk?.pkg
        val parts = n.path?.split('/')
        val other = row.port.packages.firstOrNull { it != mine && parts?.contains(it) == true }
        if (mine != null && other != null) n.withPath(parts!!.joinToString("/") { if (it == other) mine else it }, n.pathSource) else n
    }
    val ctx = LocalContext.current
    val p = row.port
    val key = "${p.id}/${need?.id}"
    val zipImport = need?.fileName == null && PortData.openSa2UsesZip(apk)
    // DroidDeck's store installs are Windows builds, so a port that needs the macOS or Linux build is not offered them.
    // A port that runs only one store's build is never offered another store's copy, download or install.
    val onlyStore = PortCatalog.storeOnly(p, need)
    val usable = row.found.filter { onlyStore == null || it.copy.store == onlyStore }
    val local = if (need?.os != null) emptyList() else usable.filter { it.installed }
    val ownedOnly = usable.filter { !it.installed && it.copy.item != null }
    var customSource by remember(key) { mutableStateOf<File?>(null) }
    // A folder the player picked stays the source when the copies found change; otherwise the first copy is.
    var sourcePicked by remember(key) { mutableStateOf(false) }
    var source by remember(key, local.map { it.copy.folder?.path }) {
        mutableStateOf(customSource?.takeIf { sourcePicked } ?: local.firstOrNull()?.copy?.folder)
    }
    // An owned Steam copy can be downloaded straight into the port's folder, as the build the port needs.
    val steamAppId = usable.firstOrNull { it.copy.store == Store.STEAM }?.copy?.id?.toIntOrNull()
    val os = need?.os ?: "windows"
    val osName = when (os) { "macos" -> "macOS"; "linux" -> "Linux"; else -> "Windows" }
    // GOG installs the Windows build, so it can download straight into the folder only for ports that use that build.
    val gogItem = if (os == "windows") usable.firstOrNull { it.copy.store == Store.GOG && it.copy.item != null }?.copy?.item else null
    var remote by remember(key, steamAppId, gogItem?.id) {
        mutableStateOf(if (sourcePicked || local.isNotEmpty()) null else if (steamAppId != null) Store.STEAM else if (gogItem != null) Store.GOG else null)
    }
    val fromSteam = remote == Store.STEAM
    var steamBranch by remember(key) { mutableStateOf<String?>(null) }
    var steamPlan by remember(key) { mutableStateOf<PortsState.SteamPlan?>(null) }
    var steamBranches by remember(key) { mutableStateOf(emptyList<PortsState.SteamBranch>()) }
    var suggestedBranch by remember(key) { mutableStateOf<String?>(null) }
    LaunchedEffect(key, steamAppId, steamBranch) {
        val id = steamAppId ?: return@LaunchedEffect
        steamPlan = null
        val branch = steamBranch
        val plan = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { PortsState.steamPlan(ctx, id, os, branch ?: "public") }
        if (branch == null) {
            steamBranches = plan.branches
            suggestedBranch = PortsState.branchFor(need?.text.orEmpty() + "\n" + p.description, plan.branches)
            steamBranch = suggestedBranch ?: "public"
            if (steamBranch == "public") steamPlan = plan
        } else steamPlan = plan
    }
    var sourceSize by remember(key, source) { mutableStateOf(0L) }
    LaunchedEffect(key, source) {
        val from = source ?: return@LaunchedEffect
        sourceSize = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { PortData.files(PortData.Plan(from, from, PortData.Shape.FOLDER)).sumOf { it.size } }.getOrDefault(0L)
        }
    }
    val portFolder = need?.path
    val kind = PortData.kindOf(portFolder)
    val ownerPkg = PortData.packageOfFolder(portFolder)
    val ownerInstalled = remember(ownerPkg, inst) {
        ownerPkg != null && runCatching { ctx.packageManager.getPackageInfo(ownerPkg, 0) }.isSuccess
    }
    val portTarget = portFolder?.let { PortData.defaultTarget(p, need) }
    val portWritable = portTarget != null && PortData.canWrite(portTarget, ownerInstalled = ownerInstalled)
    val zipFits = PortData.allowsZip(need, apk)
    // Picked again when the folder or whether it can be written changes (another build picked, its app installed).
    var dest by remember(key, portTarget?.path, portWritable, zipImport, zipFits) {
        mutableStateOf(when {
            zipImport && remote == null -> Dest.ZIP
            portTarget != null && portWritable -> Dest.PORT_FOLDER
            need?.wantsZip == true && zipFits -> Dest.ZIP
            else -> Dest.NEW_FOLDER
        })
    }
    // A store download is written as a folder: a ZIP chosen before it gives way to a new folder, the one shown.
    LaunchedEffect(remote, dest) { if (remote != null && dest == Dest.ZIP) dest = Dest.NEW_FOLDER }
    var present by remember(key, source) { mutableStateOf(emptyList<String>()) }
    var onlyNamed by remember(key, source) { mutableStateOf(false) }
    // Moving takes the files out of the installed copy (then uninstalls it), so the game never takes its size twice.
    var moveRequested by remember(key, source) { mutableStateOf(false) }
    val sourceStore = local.firstOrNull { it.copy.folder == source }?.copy?.store
    LaunchedEffect(key, source) {
        val from = source
        present = if (from == null || need == null || need.fileName != null || need.wholeFolder || need.names.isEmpty()) emptyList()
            else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { PortData.present(from, need.names) }
    }
    var customDest by remember(key) { mutableStateOf<File?>(null) }
    val staging = PortData.defaultTarget(p, null)
    val pickSource = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        InAppFilePicker.pickedFile(r.data)?.let { customSource = it; source = it; sourcePicked = true; remote = null }
    }
    val pickDest = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        InAppFilePicker.pickedFile(r.data)?.let { customDest = it; dest = Dest.CUSTOM }
    }
    val chooseSource = { pickSource.launch(InAppFilePicker.buildDirIntent(ctx, ctx.getString(R.string.ports_from_choose), PortData.storageRoot().path)) }
    val target = when (dest) {
        Dest.PORT_FOLDER -> portTarget?.takeIf { portWritable }
        Dest.NEW_FOLDER, Dest.ZIP -> staging
        Dest.CUSTOM -> customDest
    }
    val shape = if (dest == Dest.ZIP && remote == null) PortData.Shape.ZIP else PortData.Shape.FOLDER
    val preserveZip = zipImport && shape == PortData.Shape.ZIP
    val moveFiles = moveRequested && !preserveZip
    val running = PortsState.active(p.id, PortsState.JobKind.DATA)?.let { PortsState.JobKind.DATA }
        ?: PortsState.active(p.id, PortsState.JobKind.STORE)?.let { PortsState.JobKind.STORE }
    // Copying writes to shared storage, which takes all-files access: asked before the copy, and the copy runs once it is given.
    val mayWrite = remember(PortsView.resumes) { mayWriteShared() }
    val withAccess: (() -> Unit) -> Unit = { action -> PortsState.whenAllowed(::mayWriteShared, { AllFilesAccess.open(ctx) }, action) }
    val plan = steamPlan
    // The press that starts this copy or download, its label, and whether it can start yet.
    val (goLabel, goEnabled, go) = when {
        fromSteam -> Triple(
            (plan?.downloadBytes?.takeIf { it > 0 } ?: plan?.installBytes?.takeIf { it > 0 })?.let { stringResource(R.string.ports_steam_go, formatBytes(it)) }
                ?: stringResource(R.string.ports_steam_go_unknown),
            plan != null && plan.error == null && target != null && steamAppId != null,
        ) {
            withAccess {
                PortsState.downloadFromSteam(ctx, p, need, steamAppId!!, os, steamBranch ?: "public", target!!, plan!!.downloadBytes.takeIf { it > 0 } ?: plan.installBytes,
                    ctx.getString(R.string.ports_job_store, p.game.ifBlank { p.name }, if (os == "windows") Store.STEAM.shortLabel else osName))
            }
        }
        remote == Store.GOG && gogItem != null -> Triple(stringResource(R.string.ports_store_go, Store.GOG.shortLabel), target != null) {
            withAccess { PortsState.downloadFromGog(ctx, p, need, gogItem, target!!, ctx.getString(R.string.ports_job_store, p.game.ifBlank { p.name }, Store.GOG.shortLabel)) }
        }
        else -> Triple(
            when {
                moveFiles && sourceSize > 0 -> stringResource(R.string.ports_move_size, formatBytes(sourceSize))
                moveFiles -> stringResource(R.string.ports_move)
                sourceSize > 0 -> stringResource(R.string.ports_copy_size, formatBytes(sourceSize))
                else -> stringResource(R.string.ports_copy)
            },
            source != null && target != null,
        ) {
            val from = source!!
            val to = target!!
            val names = if (onlyNamed) present else emptyList()
            val move = moveFiles
            withAccess { PortsState.copyData(ctx, p, need, from, to, shape, names, move,
                keepExistingZip = preserveZip) }
        }
    }
    val goButton: @Composable (String) -> Unit = { label ->
        SecondaryButton(label, compact = true, enabled = goEnabled, modifier = Modifier.testTag("port-copy")) { go() }
    }
    val sourceLine: String? = when {
        fromSteam -> stringResource(if (need?.os != null) R.string.ports_from_steam_os else R.string.ports_from_steam, osName)
        remote == Store.GOG -> stringResource(R.string.ports_from_store, Store.GOG.shortLabel)
        else -> source?.let { s -> local.firstOrNull { it.copy.folder == s }?.let { "${it.copy.store.shortLabel} · ${it.copy.title}" } ?: s.path }
    }
    val destLabel = stringResource(when (dest) {
        Dest.PORT_FOLDER -> when (need?.pathSource) {
            PortCatalog.PathSource.INSTRUCTIONS -> R.string.ports_to_text_folder
            PortCatalog.PathSource.DECOMP_BUDDY -> R.string.ports_to_buddy_folder
            else -> R.string.ports_to_port_folder
        }
        Dest.NEW_FOLDER -> R.string.ports_to_new_folder
        Dest.ZIP -> if (zipImport) R.string.ports_to_zip_in_folder else R.string.ports_to_zip
        Dest.CUSTOM -> R.string.ports_to_choose
    })
    val zipPath = if (zipImport) staging.parent else staging.path + ".zip"
    val destPath = when (dest) { Dest.ZIP -> zipPath; else -> target?.path }
    // Files copied before DroidDeck kept a note of it, or by hand, count when the port's folder or the Download one has them.
    val recorded = PortsState.delivered[PortsState.deliveryKey(p.id, need)]
        ?.takeIf { PortData.acceptsDelivery(it, need, apk) }
        // A copy into another build's private folder doesn't serve this one.
        ?.takeUnless { appFolder.containsMatchIn(it) && (portTarget == null || (it != portTarget.path && !it.startsWith(portTarget.path.trimEnd('/') + "/"))) }
    val unfinished = PortsState.partial
    var onDisk by remember(key, portTarget?.path, zipImport, recorded, unfinished) { mutableStateOf<String?>(null) }
    var openSa2Input by remember(key, zipImport, recorded, unfinished) { mutableStateOf<PortData.OpenSa2Input?>(null) }
    LaunchedEffect(key, portTarget?.path, PortsView.resumes, recorded, zipImport, zipFits, running.takeIf { zipImport }, unfinished) {
        val zip = File(staging.path + ".zip")
        val partial = { path: String -> PortPartial.isPartial(unfinished, path) }
        if (zipImport) {
            if (running != null) return@LaunchedEffect
            openSa2Input = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                PortData.openSa2Input(listOfNotNull(recorded?.let(::File), zip, staging)
                    .distinct().filterNot { PortPartial.isTreePartial(unfinished, it.path) })
            }
        } else {
            onDisk = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    val dirPartial = if (need?.wholeFolder == true) { path: String -> PortPartial.isTreePartial(unfinished, path) } else partial
                    val delivered = recorded?.let(::File)?.takeIf {
                        if (it.isDirectory) PortMatch.holdsGame(it, need, dirPartial) else need?.wholeFolder != true && !partial(it.path)
                    }
                    delivered?.path
                        ?: listOfNotNull(portTarget, staging).firstOrNull { PortMatch.holdsGame(it, need, dirPartial) }?.path
                        ?: zip.takeIf { !partial(it.path) && zipFits && zipHoldsGame(it, need) }?.path
                }.getOrNull()
            }
        }
    }
    val zipInput = openSa2Input?.takeIf { zipImport && running == null }
    val out = (if (zipImport) zipInput?.file?.path else onDisk)?.takeIf { running == null }
    val stepTitle: (Int) -> String = { res -> if (several && need != null) "${ctx.getString(res)}: ${need.label}" else ctx.getString(res) }
    val error = failed(p.id, PortsState.JobKind.DATA) ?: failed(p.id, PortsState.JobKind.STORE)
    val steps = buildList {
        if (out == null && running == null && !mayWrite) add(Step(CheckState.WARN, ctx.getString(R.string.ports_check_files_access),
            ctx.getString(R.string.ports_check_files_access_detail), "port-check-files-access") {
            SecondaryButton(stringResource(R.string.ports_allow), compact = true, modifier = Modifier.testTag("port-allow-files")) { AllFilesAccess.open(ctx) }
        })
        val owned = if (local.isEmpty() && need?.os == null) ownedOnly.firstOrNull {
            (steamAppId == null || it.copy.store != Store.STEAM) && (gogItem == null || it.copy.store != Store.GOG)
        } else null
        val tag = "port-check-files"
        add(when {
            running != null -> Step(CheckState.BUSY, stepTitle(
                if (PortsState.entry(p.id, running)?.name == ctx.getString(R.string.ports_job_move, p.game.ifBlank { p.name })) R.string.ports_check_files_busy_move
                else R.string.ports_check_files_busy),
                PortsState.entry(p.id, running)?.let { jobText(it, running) }, tag) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    DownloadsLink(p.id)
                    SecondaryButton(stringResource(R.string.ports_cancel), compact = true, modifier = Modifier.padding(start = 8.dp).testTag("port-copy-cancel")) {
                        PortsState.cancel(ctx, p.id, running)
                    }
                }
            }
            zipInput != null && !zipInput.isZip -> Step(CheckState.WARN, ctx.getString(R.string.ports_zip_needed),
                error ?: ctx.getString(R.string.ports_zip_needed_detail), tag) {
                val folder = zipInput.file
                val sameZip = PortData.sameZipTransfer(folder, source, target, shape)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SecondaryButton(stringResource(R.string.ports_make_zip), compact = true, modifier = Modifier.testTag("port-make-zip")) {
                        withAccess {
                            val zipTarget = File(folder.parentFile, folder.name + ".zip")
                            PortsState.copyData(ctx, p, need, folder, zipTarget, PortData.Shape.ZIP, keepExistingZip = true)
                        }
                    }
                    if (!sameZip && goEnabled) goButton(goLabel)
                }
            }
            zipInput?.isZip == true -> Step(CheckState.OK, ctx.getString(R.string.ports_zip_import),
                listOfNotNull(error, ctx.getString(R.string.ports_zip_import_detail, zipInput.file.path)).joinToString("\n"), tag) {
                if (goEnabled) goButton(stringResource(if (moveFiles) R.string.ports_move_again else R.string.ports_copy_again))
            }
            out != null -> {
                val picker = need?.delivery == PortCatalog.Delivery.IN_APP_PICKER || out.startsWith(staging.parent.orEmpty())
                Step(CheckState.OK, stepTitle(R.string.ports_check_files_ok),
                    listOfNotNull(ctx.getString(R.string.ports_copied, out), ctx.getString(R.string.ports_copied_pick, p.name).takeIf { picker }).joinToString("\n"), tag) {
                    goButton(stringResource(if (moveFiles) R.string.ports_move_again else R.string.ports_copy_again))
                }
            }
            sourceLine != null -> Step(CheckState.WARN, stepTitle(R.string.ports_check_files),
                error ?: listOfNotNull(sourceLine, destPath).joinToString(" → "), tag) { goButton(goLabel) }
            owned != null -> Step(CheckState.WARN, stepTitle(R.string.ports_check_files_get),
                ctx.getString(R.string.ports_owned_install_first, owned.copy.store.shortLabel), tag) {
                SecondaryButton(stringResource(R.string.ports_install_game, owned.copy.store.shortLabel), compact = true, modifier = Modifier.testTag("port-install-game")) {
                    StoresState.requestInstall(ctx, owned.copy.item!!)
                }
            }
            else -> Step(CheckState.WARN, stepTitle(R.string.ports_check_files_find), ctx.getString(R.string.ports_no_copy), tag) {
                SecondaryButton(stringResource(R.string.ports_to_choose), compact = true, modifier = Modifier.testTag("port-source-pick")) { chooseSource() }
            }
        })
        // Files outside Download reach the port by path, which takes its own file access; Download is for its picker.
        val pkg = inst?.pkg
        if (!zipImport && out != null && pkg != null && !out.startsWith(staging.parent.orEmpty())) {
            val access = remember(pkg, out, PortsView.resumes) { PortApk.storageAccess(ctx, pkg) }
            if (access != null) {
                // Android doesn't tell other apps whether all-files access was given, so that one is offered, not flagged.
                val state = if (access == PortApk.StorageAccess.ALL_FILES) CheckState.OK else CheckState.WARN
                add(Step(state, ctx.getString(R.string.ports_access_open, p.name),
                    ctx.getString(if (access == PortApk.StorageAccess.ALL_FILES) R.string.ports_access_all_files else R.string.ports_access_storage, p.name),
                    "port-check-access") {
                    SecondaryButton(stringResource(R.string.ports_allow), compact = true, modifier = Modifier.testTag("port-file-access")) {
                        PortApk.openStorageSettings(ctx, pkg, access)
                    }
                })
            }
        }
    }
    val group: @Composable () -> Unit = {
        var editFrom by remember(key) { mutableStateOf(false) }
        var editWhat by remember(key) { mutableStateOf(false) }
        var editTo by remember(key) { mutableStateOf(false) }
        var editHow by remember(key) { mutableStateOf(false) }
        val about = buildList {
            if (need != null) {
                if (zipImport) add(stringResource(R.string.ports_opensa2_instructions))
                else if (need.instructions.isNotBlank()) add(plainText(need.instructions))
                need.fileName?.let { add(stringResource(R.string.ports_needs_file, it)) }
            } else add(stringResource(R.string.ports_needs_unknown))
            need?.os?.let { add(stringResource(R.string.ports_needs_os, if (it == "macos") "macOS" else "Linux", p.game.ifBlank { p.name })) }
            onlyStore?.let { add(stringResource(R.string.ports_needs_store, p.name, it.shortLabel)) }
        }
        SettingsGroup(if (several && need != null) need.label else stringResource(R.string.ports_section_files), tag = "port-files") {
            if (about.isNotEmpty()) SettingsRow(need?.label ?: stringResource(R.string.ports_section_files), about.joinToString("\n"), stacked = true) {}
            EditRow(stringResource(R.string.ports_from), sourceLine ?: stringResource(R.string.ports_no_copy), editFrom, "port-edit-from") { editFrom = !editFrom }
            if (editFrom) Options {
                local.forEach { f ->
                    val folder = f.copy.folder!!
                    val how = stringResource(if (f.how == PortMatch.How.EXACT) R.string.ports_match_exact else R.string.ports_match_title)
                    val where = if (source == folder && sourceSize > 0) stringResource(R.string.ports_source_size, folder.path, formatBytes(sourceSize)) else folder.path
                    Choice("${f.copy.store.shortLabel} · ${f.copy.title}", "$how · $where", selected = remote == null && source == folder, copyPath = folder.path,
                        modifier = Modifier.testTag("port-source-${f.copy.store.id}")) { source = folder; sourcePicked = false; remote = null }
                }
                if (steamAppId != null) {
                    val status = when {
                        plan == null -> stringResource(R.string.ports_steam_checking)
                        plan.error != null -> plan.error
                        // Older appinfo gives no download size, only the size on disk.
                        plan.downloadBytes <= 0 -> stringResource(R.string.ports_steam_disk, formatBytes(plan.installBytes))
                        else -> stringResource(R.string.ports_steam_size, formatBytes(plan.downloadBytes), formatBytes(plan.installBytes))
                    }
                    Choice(if (need?.os != null) stringResource(R.string.ports_from_steam_os, osName) else stringResource(R.string.ports_from_steam), status,
                        selected = fromSteam, modifier = Modifier.testTag("port-source-steam")) { remote = Store.STEAM }
                    if (fromSteam && steamBranches.size > 1) {
                        SubHeading(stringResource(R.string.ports_steam_version))
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            // Latest, then the version the port's text names, then the rest.
                            steamBranches.sortedBy { when (it.name) { "public" -> 0; suggestedBranch -> 1; else -> 2 } }.forEach { b ->
                                val label = if (b.name == "public") stringResource(R.string.ports_steam_latest) else b.description.ifBlank { b.name }
                                TabChip(label, (steamBranch ?: "public") == b.name, Modifier.testTag("port-steam-branch-${b.name}")) { steamBranch = b.name }
                            }
                        }
                    }
                }
                gogItem?.let { item ->
                    val size = item.sizeBytes.takeIf { it > 0 } ?: com.droiddeck.launcher.stores.gog.GogLibrary.sizeOf(ctx, item.id)
                    Choice(stringResource(R.string.ports_from_store, Store.GOG.shortLabel), size.takeIf { it > 0 }?.let { stringResource(R.string.ports_store_size, formatBytes(it)) },
                        selected = remote == Store.GOG, modifier = Modifier.testTag("port-source-gog")) { remote = Store.GOG }
                }
                customSource?.let { c -> Choice(stringResource(R.string.ports_from_folder), c.path, selected = remote == null && source == c, copyPath = c.path) { source = c; sourcePicked = true; remote = null } }
                Choice(stringResource(R.string.ports_from_choose), null, selected = false, modifier = Modifier.testTag("port-source-choose")) { chooseSource() }
            }
            if (present.isNotEmpty() && remote == null) {
                EditRow(stringResource(R.string.ports_what), if (onlyNamed) present.joinToString(", ") else stringResource(R.string.ports_what_all), editWhat, "port-edit-what") {
                    editWhat = !editWhat
                }
                if (editWhat) Options {
                    Choice(stringResource(R.string.ports_what_all), null, selected = !onlyNamed, modifier = Modifier.testTag("port-what-all")) { onlyNamed = false }
                    Choice(stringResource(R.string.ports_what_named), present.joinToString(", "), selected = onlyNamed,
                        modifier = Modifier.testTag("port-what-named")) { onlyNamed = true }
                }
            }
            if (remote == null && source != null) {
                EditRow(stringResource(R.string.ports_how), stringResource(if (moveFiles) R.string.ports_how_move else R.string.ports_how_copy), editHow, "port-edit-how") {
                    editHow = !editHow
                }
                if (editHow) Options {
                    Choice(stringResource(R.string.ports_how_copy), stringResource(R.string.ports_how_copy_detail), selected = !moveFiles,
                        modifier = Modifier.testTag("port-how-copy")) { moveRequested = false }
                    if (!preserveZip) Choice(stringResource(R.string.ports_how_move),
                        sourceStore?.let { stringResource(R.string.ports_how_move_store, it.shortLabel) } ?: stringResource(R.string.ports_how_move_folder),
                        selected = moveFiles, modifier = Modifier.testTag("port-how-move")) { moveRequested = true }
                }
            }
            val privateNote = if (portTarget != null && kind == PortData.Kind.APP_PRIVATE && android.os.Build.VERSION.SDK_INT >= 30)
                stringResource(R.string.ports_private_folder, portFolder.orEmpty(), staging.path) else null
            EditRow(stringResource(R.string.ports_to), listOfNotNull(destLabel, destPath).joinToString(" · ") + privateNote?.let { "\n$it" }.orEmpty(),
                editTo, "port-edit-to") { editTo = !editTo }
            if (editTo) Options {
                if (portTarget != null) {
                    val hint = when (need?.pathSource) {
                        PortCatalog.PathSource.INSTRUCTIONS, PortCatalog.PathSource.DECOMP_BUDDY -> stringResource(R.string.ports_suggested)
                        else -> null
                    }
                    Choice(stringResource(when (need?.pathSource) {
                        PortCatalog.PathSource.INSTRUCTIONS -> R.string.ports_to_text_folder
                        PortCatalog.PathSource.DECOMP_BUDDY -> R.string.ports_to_buddy_folder
                        else -> R.string.ports_to_port_folder
                    }), listOfNotNull(portTarget.path, hint).joinToString(" · "), selected = dest == Dest.PORT_FOLDER, enabled = portWritable,
                        copyPath = portTarget.path, modifier = Modifier.testTag("port-dest-port")) { dest = Dest.PORT_FOLDER }
                    when {
                        privateNote != null -> PathLine(privateNote, java.io.File(PortData.storageRoot(), portFolder.orEmpty().trim('/')).path)
                        kind == PortData.Kind.APP_PRIVATE && !ownerInstalled -> DetailText(stringResource(R.string.ports_private_install_first, p.name))
                        kind == PortData.Kind.APP_PRIVATE -> DetailText(stringResource(R.string.ports_private_removed))
                        dest == Dest.PORT_FOLDER -> DetailText(stringResource(R.string.ports_public_folder))
                    }
                }
                Choice(stringResource(R.string.ports_to_new_folder), staging.path, selected = dest == Dest.NEW_FOLDER, copyPath = staging.path, modifier = Modifier.testTag("port-dest-folder")) { dest = Dest.NEW_FOLDER }
                if (zipFits && remote == null) Choice(stringResource(if (zipImport) R.string.ports_to_zip_in_folder else R.string.ports_to_zip), zipPath, selected = dest == Dest.ZIP, copyPath = zipPath, modifier = Modifier.testTag("port-dest-zip")) { dest = Dest.ZIP }
                Choice(stringResource(R.string.ports_to_choose), customDest?.path, selected = dest == Dest.CUSTOM, copyPath = customDest?.path, modifier = Modifier.testTag("port-dest-choose")) {
                    pickDest.launch(InAppFilePicker.buildDirIntent(ctx, ctx.getString(R.string.ports_to_choose), PortData.storageRoot().path))
                }
            }
        }
    }
    return Files(steps, done = out != null && (!zipImport || zipInput?.isZip == true), zipToImport = zipInput?.isZip == true, group = group)
}

// A build's own folder under Android/data, media or obb.
private val appFolder = Regex("/Android/(data|media|obb)/")

// The same for a ZIP DroidDeck made: its entries, matched by their last path parts. Its writer stores files only, so a
// named folder is there when something under it is.
private fun zipHoldsGame(zip: File, need: PortCatalog.DataNeed?): Boolean {
    if (!zip.isFile) return false
    val files = java.util.zip.ZipFile(zip).use { z ->
        z.entries().asSequence().filterNot { it.isDirectory }.map { "/" + it.name.lowercase() }.toList()
    }
    fun norm(name: String) = "/" + name.replace('\\', '/').trim('/').lowercase()
    fun hasFile(name: String) = norm(name).let { n -> files.any { it.endsWith(n) } }
    fun has(name: String) = norm(name).let { n -> files.any { it.endsWith(n) || "$n/" in it } }
    need?.fileName?.let { return hasFile(it) }
    if (need != null && need.names.isNotEmpty()) return need.names.all(::has)
    return files.isNotEmpty()
}

// A summary row of the "Game files" group; Change opens its choices under it.
@Composable
private fun EditRow(label: String, value: String, open: Boolean, tag: String, onToggle: () -> Unit) {
    SettingsRow(label, value) {
        SecondaryButton(stringResource(if (open) R.string.common_hide else R.string.ports_change), compact = true, modifier = Modifier.testTag(tag), onClick = onToggle)
    }
}

@Composable
private fun Options(content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { content() }
    Box(Modifier.fillMaxWidth().height(1.dp).background(LocalPalette.current.line))
}

@Composable
private fun SubHeading(text: String) = Text(text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onBackground,
    modifier = Modifier.padding(top = 6.dp))

@Composable
private fun DetailText(text: String, strong: Boolean = false) =
    Text(text, fontSize = 13.sp, color = if (strong) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.onSurfaceVariant,
        fontWeight = if (strong) FontWeight.SemiBold else FontWeight.Normal)

@Composable
private fun Choice(label: String, status: String?, selected: Boolean, modifier: Modifier = Modifier, enabled: Boolean = true, copyPath: String? = null, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val src = remember { MutableInteractionSource() }
    val hot = rememberHot(src)
    val shape = RoundedCornerShape(10.dp)
    val alpha = if (enabled) 1f else 0.45f
    Row(
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier.fillMaxWidth().clip(shape)
            .background(if (selected) pal.signal.copy(alpha = 0.12f) else Color.Transparent)
            .glideBorder(hot, shape, pal.signal, if (selected) pal.signal.copy(alpha = 0.5f) else pal.line)
            .hoverable(src).clickable(enabled = enabled, interactionSource = src, indication = LocalIndication.current, role = Role.RadioButton, onClick = onClick)
            .controllerConfirm(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 9.dp),
    ) {
        Box(Modifier.size(18.dp).clip(CircleShape).background(if (selected) pal.signal else Color.Transparent)
            .glideBorder(false, CircleShape, pal.signal, if (selected) pal.signal else colors.onSurfaceVariant.copy(alpha = alpha)), contentAlignment = Alignment.Center) {
            if (selected) Box(Modifier.size(7.dp).clip(CircleShape).background(colors.background))
        }
        Column(Modifier.weight(1f)) {
            Text(label, fontSize = 14.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal, color = colors.onBackground.copy(alpha = alpha),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!status.isNullOrEmpty()) Text(status, fontSize = 11.sp, color = colors.onSurfaceVariant.copy(alpha = alpha), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (!copyPath.isNullOrEmpty()) CopyPathButton(copyPath)
    }
}

// A path the page names, with a button that puts it on the clipboard (to paste into a port's own folder picker or a file manager).
@Composable
private fun PathLine(text: String, path: String, strong: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) { DetailText(text, strong) }
        CopyPathButton(path)
    }
}

@Composable
private fun CopyPathButton(path: String) {
    val ctx = LocalContext.current
    SmallIconButton(Icons.Outlined.ContentCopy, stringResource(R.string.ports_copy_path), MaterialTheme.colorScheme.onSurfaceVariant) {
        runCatching {
            ctx.getSystemService(android.content.ClipboardManager::class.java)?.setPrimaryClip(android.content.ClipData.newPlainText(path, path))
        }
        // Android 13+ shows its own confirmation when something is copied.
        if (android.os.Build.VERSION.SDK_INT < 33) Toast.makeText(ctx, ctx.getString(R.string.ports_path_copied, path), Toast.LENGTH_SHORT).show()
    }
}

// The Library's way into this tab: shown on a game's page when a catalog has an Android port of it. A single port's
// button says what it needs next, so the player doesn't have to open it to find out.
@Composable
internal fun AndroidPortButton(store: Store?, id: String?, title: String?, steamAppId: Int?) {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { PortsState.ensureLoaded(ctx) }
    val ports = remember(PortsState.ports, store, id, title, steamAppId) { PortsState.portsFor(store, id, title, steamAppId) }
    val port = ports.firstOrNull() ?: return
    val show = LocalShowSection.current
    val status = if (ports.size == 1) PortRow(port, PortsState.found[port.id].orEmpty(), PortsState.installed[port.id]).status() else null
    SecondaryButton(
        when {
            ports.size > 1 -> stringResource(R.string.ports_library_button_many, ports.size)
            status != null -> stringResource(R.string.ports_library_button_state, statusLabel(status))
            else -> stringResource(R.string.ports_library_button)
        },
        modifier = Modifier.testTag("game-android-port"),
    ) {
        if (ports.size == 1) {
            PortsView.only = null
            PortsView.open = port.id
        } else {
            PortsView.open = null
            PortsView.query = ""
            PortsView.filter = PortFilter.ALL
            PortsView.only = title.orEmpty().ifBlank { port.game } to ports.map { it.id }.toSet()
        }
        show(PORTS_TAB)
    }
}

internal const val PORTS_TAB = "recomps"
