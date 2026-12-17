package com.droiddeck.launcher.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridItemSpanScope
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import com.droiddeck.launcher.session.CompatibilityLaunch
import kotlinx.coroutines.launch
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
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
import com.droiddeck.launcher.frontend.LibraryCache
import com.droiddeck.launcher.gpu.GpuInfo
import com.droiddeck.launcher.session.MacEvidence
import com.droiddeck.launcher.session.MacGames
import com.droiddeck.launcher.session.SteamCompatibility
import com.droiddeck.launcher.session.SteamEvidence
import com.droiddeck.launcher.session.SteamVisit
import com.droiddeck.launcher.session.steamVisits
import com.droiddeck.launcher.core.FexPreset
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoresState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
private fun catalog(): Map<Long, SteamEvidence> {
    val app = LocalContext.current.applicationContext
    return produceState(emptyMap<Long, SteamEvidence>(), app) {
        value = withContext(Dispatchers.IO) { SteamCompatibility.load(app) }
    }.value
}

private fun grade(mac: MacEvidence) = when (mac) {
    MacEvidence.ODIN, MacEvidence.DREDGE -> R.string.compat_tested
    MacEvidence.ARMADA -> R.string.compat_boot
    MacEvidence.UPSTREAM -> R.string.compat_upstream
    else -> R.string.compat_issues
}

private fun finding(mac: MacEvidence) = when (mac) {
    MacEvidence.ODIN -> R.string.compat_mac_odin
    MacEvidence.DREDGE -> R.string.compat_mac_dredge
    MacEvidence.CONTROL -> R.string.compat_mac_control
    MacEvidence.CONTROLLER -> R.string.compat_mac_controller
    MacEvidence.ARMADA -> R.string.compat_mac_armada
    MacEvidence.UPSTREAM -> R.string.compat_mac_upstream
    MacEvidence.EXPERIMENTAL -> R.string.compat_mac_experimental
}

@Composable
internal fun Heading(text: String) {
    Text(text, fontSize = 20.sp, fontWeight = FontWeight.Bold, color = LocalPalette.current.onBackground)
}

@Composable
internal fun CompatibilityNote(text: String) {
    Text(text, color = LocalPalette.current.onSurfaceVariant, fontSize = 14.sp, lineHeight = 19.sp)
}

@Composable
internal fun EvidenceCard(title: String, body: String, art: Any? = null, onClick: (() -> Unit)? = null) {
    val pal = LocalPalette.current
    val shape = RoundedCornerShape(13.dp)
    Row(
        Modifier.fillMaxWidth().clip(shape).background(pal.surface).border(1.dp, pal.line, shape)
            .then(if (onClick == null) Modifier else Modifier.clickable(onClick = onClick)).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (art != null) AsyncImage(art, null, Modifier.size(48.dp, 68.dp).clip(RoundedCornerShape(6.dp)), contentScale = ContentScale.Crop)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, color = pal.onBackground, fontWeight = FontWeight.SemiBold, fontSize = 16.sp,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            CompatibilityNote(body)
        }
    }
}

@Composable
internal fun Choice(label: String, selected: Boolean = false, modifier: Modifier = Modifier, pill: Boolean = false, click: () -> Unit) {
    val p = LocalPalette.current
    val shape = RoundedCornerShape(if (pill) 24.dp else 10.dp)
    Text(label, modifier.clip(shape).background(if (selected) p.signal.copy(alpha = .18f) else p.surfaceVariant)
        .border(1.dp, if (selected) p.signal else p.line, shape).clickable(onClick = click)
        .padding(horizontal = 12.dp, vertical = if (pill) 7.dp else 9.dp), color = p.onBackground,
        fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 18.sp)
}

private val model get() = Build.MODEL.replace('_', ' ')

@Composable
internal fun GameBanner(title: String, sub: String, art: Any?, action: (@Composable () -> Unit)? = null) {
    val p = LocalPalette.current
    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(p.surfaceVariant)) {
        AsyncImage(art, null, Modifier.matchParentSize(), contentScale = ContentScale.Crop)
        Box(Modifier.matchParentSize().background(Brush.horizontalGradient(listOf(Color(0xff101923), Color(0xca101923), Color.Transparent))))
        Column(Modifier.padding(13.dp).fillMaxWidth(.86f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 22.sp, lineHeight = 26.sp)
            Text(sub, color = Color(0xffd3e4f4), fontSize = 14.sp, lineHeight = 18.sp)
            action?.invoke()
        }
    }
}

internal fun capsule(id: Long, wide: Boolean = false) =
    "https://cdn.cloudflare.steamstatic.com/steam/apps/$id/" + if (wide) "header.jpg" else "library_600x900.jpg"

private fun MacEvidence.source() = when (this) {
    MacEvidence.ODIN, MacEvidence.DREDGE, MacEvidence.CONTROL -> "DroidDeck"
    MacEvidence.CONTROLLER, MacEvidence.ARMADA -> "Armada OS"
    else -> "Machlator ↗"
}

@Composable
private fun status(value: String) = stringResource(when (value) {
    "great" -> R.string.compat_great
    "playable" -> R.string.compat_playable
    else -> R.string.compat_runs
})

@Composable
private fun GameRow(game: SteamEvidence, art: Any?, select: () -> Unit) {
    val p = LocalPalette.current
    val mac = game.mac
    val report = game.reports.firstOrNull()
    val title = when {
        mac != null -> mac.source() + " · Machlator"
        report != null -> report.device + " · " + report.month
        else -> "Steam"
    }
    val result = when {
        mac != null -> stringResource(grade(mac))
        report != null -> status(report.grade) + if (report.note.isBlank()) "" else " · " + report.note
        else -> stringResource(R.string.compat_no_reports)
    }
    val tint = when {
        mac != null && grade(mac) == R.string.compat_issues -> p.warning
        mac != null && grade(mac) == R.string.compat_tested || mac == null && report?.grade in listOf("great", "playable") -> p.good
        else -> p.signal
    }
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(p.surface)
        .border(1.dp, p.line, RoundedCornerShape(12.dp)).clickable(onClick = select).padding(7.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
        if (art != null) AsyncImage(art, null, Modifier.size(43.dp, 59.dp).clip(RoundedCornerShape(7.dp)), contentScale = ContentScale.Crop)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(game.name, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = p.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(title, color = p.onSurfaceVariant, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(result, color = tint, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text("›", color = p.onSurfaceVariant, fontSize = 21.sp)
    }
}

@Composable
private fun Posters(games: List<SteamEvidence>, wide: Boolean, select: (SteamEvidence) -> Unit) {
    val p = LocalPalette.current
    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        items(games, key = { it.id }) { game ->
            val mac = game.mac ?: return@items
            Column(Modifier.width(if (wide) 183.dp else 120.dp).clip(RoundedCornerShape(10.dp)).clickable { select(game) }) {
                Box(Modifier.fillMaxWidth().height(if (wide) 72.dp else 139.dp).clip(RoundedCornerShape(10.dp)).background(p.surfaceVariant)) {
                    Text(game.name, Modifier.align(Alignment.Center).padding(8.dp), color = p.onBackground, fontWeight = FontWeight.Bold)
                    var fallback by remember { mutableStateOf(false) }
                    AsyncImage(capsule(game.id, wide || fallback), null, Modifier.matchParentSize(), contentScale = ContentScale.Crop,
                        onError = { fallback = true })
                    if (!wide) Text(stringResource(grade(mac)), Modifier.align(Alignment.BottomStart).padding(6.dp)
                        .background(Color(0xeb0c1015), RoundedCornerShape(12.dp)).padding(6.dp, 3.dp),
                        color = when (grade(mac)) {
                            R.string.compat_issues -> p.warning
                            R.string.compat_tested -> p.good
                            else -> p.signal
                        }, fontSize = 11.sp)
                }
                Text(game.name, Modifier.padding(top = 5.dp), color = p.onBackground, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp)
                Text(mac.source(), color = p.onSurfaceVariant, fontSize = 12.sp)
            }
        }
    }
}

@Composable
internal fun CompatibilityLibrary(s: FrontEndState, modifier: Modifier) {
    val context = LocalContext.current
    val all = catalog()
    rememberHiddenSync()
    LaunchedEffect(context) { StoresState.refresh(context) }
    val signedIn = StoresState.isSignedIn(Store.STEAM)
    LaunchedEffect(signedIn) { if (signedIn) StoresState.loadLibrary(context, Store.STEAM) }
    val owned = StoresState.library[Store.STEAM].orEmpty()
    val library = remember(s.steamGames, owned) {
        libraryEntries(s.steamGames, mapOf(Store.STEAM to owned), emptySet())
            .filter { it.game?.soundtrack != true }
            .mapNotNull { row -> LibraryHidden.steamId(row.game, row.key)?.let { it to row } }.toMap()
    }
    var tab by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableIntStateOf(0) }
    var searching by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<SteamEvidence?>(null) }
    var reporting by remember { mutableStateOf<SteamVisit?>(null) }
    val p = LocalPalette.current
    val gap = Arrangement.spacedBy(7.dp)
    Column(modifier.padding(horizontal = 16.dp, vertical = 5.dp).testTag("compatibility"), verticalArrangement = gap) {
        reporting?.let { visit ->
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = gap) {
                ShareVisit(visit, allowRemoteArt = true) { reporting = null }
            }
            return@Column
        }
        selected?.let { game ->
            BackHandler { selected = null }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = gap) {
                Choice("←  " + stringResource(R.string.compat_title)) { selected = null }
                Spacer(Modifier.weight(1f))
                Choice(stringResource(R.string.compat_share)) { reporting = SteamVisit(game.id, game.name, 0) }
            }
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = gap) {
                GameEvidence(game, library[game.id]?.game, full = true)
            }
            return@Column
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Heading(stringResource(R.string.compat_title))
            Spacer(Modifier.weight(1f))
            CompatibilityNote(model)
            IconButton(onClick = { if (tab == 2) tab = 0; searching = !searching; query = "" }, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Default.Search, stringResource(R.string.compat_search), tint = p.onSurfaceVariant)
            }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            listOf(R.string.compat_library, R.string.compat_explore, R.string.compat_my_reports).forEachIndexed { index, label ->
                Column(Modifier.clickable { tab = index; filter = 0; query = ""; searching = false }.width(IntrinsicSize.Max)) {
                    Text(stringResource(label), Modifier.padding(vertical = 4.dp), color = if (index == tab) p.signal else p.onSurfaceVariant, fontWeight = FontWeight.SemiBold)
                    if (index == tab) Box(Modifier.fillMaxWidth().height(2.dp).background(p.signal))
                }
            }
        }
        if (tab == 2) {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = gap) { RecentGames() }
            return@Column
        }
        if (searching) OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
            placeholder = { Text(stringResource(R.string.compat_search)) })
        val explore = tab == 1
        val ports = remember(all) {
            val featured = listOf(1091500L, 1562430L, 870780L, 1332010L, 1868140L, 553420L)
            featured.mapNotNull(all::get) + all.values.filter { it.mac != null && it.id !in featured }
        }
        val source = if (explore) all.values else library.mapNotNull { (id, row) ->
            if (LibraryHidden.isHidden(row)) null else all[id] ?: SteamEvidence(id, row.title, emptyList(), null)
        }
        val shown = source.filter { it.name.contains(query.trim(), true) }.mapNotNull { it.filtered(filter, model) }
            .sortedWith(compareBy<SteamEvidence> { it.mac == null }.thenByDescending { it.reports.firstOrNull()?.month }.thenBy { it.name })
        val home = !searching && filter == 0
        val select: (SteamEvidence) -> Unit = { selected = all[it.id] ?: it }
        key(tab, filter, query) {
            BoxWithConstraints {
                val count = if (maxWidth >= 620.dp) 2 else 1
                val span: LazyGridItemSpanScope.() -> GridItemSpan = { GridItemSpan(maxLineSpan) }
                LazyVerticalGrid(GridCells.Fixed(count), verticalArrangement = gap, horizontalArrangement = gap) {
                    if (explore && home) item(span = span) {
                        GameBanner(stringResource(R.string.compat_arm), stringResource(R.string.compat_mac_note),
                            library[1562430L]?.game?.hero ?: capsule(1562430, true)) {
                            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = gap, verticalAlignment = Alignment.CenterVertically) {
                                Choice(stringResource(R.string.compat_browse), true, pill = true) { filter = 5 }
                                TextButton(onClick = { openLink(context, "https://github.com/K1rAQu/Machlator") }) { Text("Machlator by K1rAQu ↗", color = Color.White) }
                            }
                        }
                    }
                    if (explore && home) item(span = span) {
                        Column(verticalArrangement = gap) {
                            Heading(stringResource(R.string.compat_mac_games))
                            Posters(ports, false, select)
                        }
                    }
                    item(span = span) {
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = gap) {
                            listOf(R.string.compat_all, R.string.compat_defaults, R.string.compat_issues, R.string.compat_unreported,
                                R.string.compat_device_only, R.string.compat_mac_games).forEachIndexed { i, label ->
                                Choice(stringResource(label), filter == i, pill = true) { filter = i }
                            }
                        }
                    }
                    item(span = span) { Heading(stringResource(if (home) R.string.compat_latest else R.string.compat_all)) }
                    if (shown.isEmpty()) item(span = span) { CompatibilityNote(stringResource(R.string.compat_none)) }
                    fun LazyGridScope.cards(rows: List<SteamEvidence>) {
                        items(rows, key = { it.id }) { game ->
                            GameRow(game, library[game.id]?.game?.art ?: if (explore) capsule(game.id) else null) { select(game) }
                        }
                    }
                    if (!explore && home) {
                        cards(shown.take(4))
                        if (ports.isNotEmpty()) item(span = span) {
                            Column(verticalArrangement = gap) {
                                Heading(stringResource(R.string.compat_more))
                                Posters(ports.take(6), true, select)
                            }
                        }
                        cards(shown.drop(4))
                    } else cards(shown)
                }
            }
        }
    }
}

internal fun openLink(context: android.content.Context, url: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, R.string.compat_share_error, Toast.LENGTH_SHORT).show()
    }
}

@Composable
internal fun CompatibilityDetail(id: Long, title: String, game: Library.SteamGame?) {
    var reporting by remember(id) { mutableStateOf(false) }
    val evidence = catalog()[id] ?: SteamEvidence(id, title, emptyList(), null)
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (reporting) ShareVisit(SteamVisit(id, title, 0), allowRemoteArt = true) { reporting = false }
        else {
            Choice(stringResource(R.string.compat_share)) { reporting = true }
            GameEvidence(evidence, game, full = true)
        }
    }
}

@Composable
private fun GameEvidence(game: SteamEvidence, installed: Library.SteamGame?, full: Boolean = false) {
    var compare by remember(game.id) { mutableStateOf(full) }
    val mac = game.mac
    val context = LocalContext.current
    val gpu = remember { GpuInfo.detect() }
    val art = installed?.hero ?: installed?.art ?: if (full && mac != null) capsule(game.id, true) else null
    GameBanner(installed?.name ?: game.name, model + " · " + gpu.displayName(context), art)
    if (compare) {
        if (!full) Choice("←  " + stringResource(R.string.compat_details)) { compare = false }
        Comparison(game, gpu)
    } else {
        if (mac != null) EvidenceCard("Machlator · " + stringResource(grade(mac)), stringResource(finding(mac)))
        Choice("⇄   " + stringResource(R.string.compat_compare), true, Modifier.fillMaxWidth()) { compare = true }
    }
    if (game.reports.isEmpty()) {
        if (mac == null) CompatibilityNote(stringResource(R.string.compat_no_reports))
    } else {
        CompatibilityNote(stringResource(R.string.compat_reports_hint))
        for (report in game.reports) {
            EvidenceCard(report.device, listOf(status(report.grade), report.month, report.note).filter { it.isNotBlank() }.joinToString(" · "))
        }
    }
}

@Composable
private fun Comparison(game: SteamEvidence, gpu: GpuInfo) {
    val p = LocalPalette.current
    val mac = game.mac
    val tools = listOf("DroidDeck-Proton", "Machlator", "DroidDeck-Bionic")
    var index by remember(game.id) { mutableIntStateOf(if (mac == null) 0 else 1) }
    var review by remember { mutableStateOf(false) }
    val supported = MacGames.supported(gpu.family)
    val label = tools[index]
    val options: @Composable () -> Unit = {
        Heading(stringResource(R.string.compat_ways))
        tools.forEachIndexed { i, tool ->
            val build = when (i) {
                1 -> "Apple Silicon · " + stringResource(if (mac == null) R.string.compat_unverified else grade(mac))
                2 -> "Windows · Bionic"
                else -> "Windows · Proton"
            }
            Choice("$tool\n$build", index == i, Modifier.fillMaxWidth()) { index = i; review = false }
        }
    }
    val detail: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth().background(p.surface, RoundedCornerShape(14.dp)).padding(15.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Heading(label)
            if (index == 1 && mac != null) {
                Text(mac.source() + " · " + stringResource(grade(mac)), color = if (grade(mac) == R.string.compat_issues) p.warning else p.signal)
                CompatibilityNote(stringResource(finding(mac)))
            }
            CompatibilityNote(stringResource(when {
                index == 0 -> R.string.compat_windows
                index == 2 -> R.string.compat_bionic
                !supported -> R.string.compat_mac_hardware
                mac == null -> R.string.compat_unverified
                else -> R.string.compat_mac
            }))
            if (index != 1 || (supported && mac != null)) {
                Choice(stringResource(R.string.compat_review), true, pill = true) { review = !review }
                if (review) CompatibilityNote(stringResource(R.string.compat_switch, label))
            }
            if (index != 1) StabilityTrial(game)
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val gap = Arrangement.spacedBy(10.dp)
        if (maxWidth >= 630.dp) Row(horizontalArrangement = gap) {
            Column(Modifier.weight(.44f), verticalArrangement = gap) { options() }
            Box(Modifier.weight(.56f)) { detail() }
        } else Column(verticalArrangement = gap) { options(); detail() }
    }
}

@Composable
private fun StabilityTrial(game: SteamEvidence) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    if (game.id !in 1L..4294967295L) return
    val file = remember(game.id) { CompatibilityLaunch.trial(context, game.id) }
    var show by remember(game.id) { mutableStateOf(false) }
    var pending by remember(game.id) { mutableStateOf(false) }
    var preset by remember(game.id) { mutableStateOf("") }
    LaunchedEffect(game.id) {
        val state = withContext(Dispatchers.IO) { file.exists() to CompatibilityLaunch.preset(context, game.id.toString()) }
        pending = state.first
        preset = state.second
    }
    if (pending || preset != "STABILITY") Choice(stringResource(if (pending) R.string.compat_queued else R.string.compat_fix)) { show = true }
    if (show) AlertDialog(
        onDismissRequest = { show = false },
        title = { GameBanner(game.name, stringResource(R.string.compat_fix), null) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                CompatibilityNote(stringResource(R.string.compat_trial_info))
                Text("FEX · " + stringResource(FexPreset.byId(preset).label) + " → " + stringResource(R.string.fex_stability_label))
            }
        },
        dismissButton = { TextButton(onClick = { show = false }) { Text(stringResource(android.R.string.cancel)) } },
        confirmButton = {
            Button(onClick = {
                show = false
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            if (pending) file.delete() else {
                                file.parentFile?.mkdirs()
                                file.createNewFile()
                            }
                            file.exists()
                        }.getOrDefault(pending)
                    }
                    if (result == pending) Toast.makeText(context, R.string.compat_trial_error, Toast.LENGTH_SHORT).show()
                    pending = result
                }
            }) { Text(stringResource(if (pending) R.string.compat_cancel_trial else R.string.compat_try)) }
        },
    )
}

@Composable
internal fun BottomCompatibilityPanel(runningGame: () -> String?, back: (() -> Unit)? = null) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SessionCompatibility(true, Modifier, runningGame, back)
    }
}

@Composable
internal fun SessionCompatibility(steam: Boolean, focus: Modifier, runningGame: () -> String?, back: (() -> Unit)? = null) {
    val app = LocalContext.current.applicationContext
    var recent by remember { mutableStateOf(false) }
    val all = catalog()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (steam) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (back != null) Choice(stringResource(R.string.compat_art), click = back)
            Choice(stringResource(R.string.compat_title), !recent) { recent = false }
            Choice(stringResource(R.string.compat_recent) + "  " + steamVisits.entries.size, recent, focus.testTag("compat-recent")) { recent = true }
        }
        if (recent || !steam) {
            RecentGames()
        } else {
            val id = rememberShownGame(runningGame)
            if (id == null) {
                CompatibilityNote(stringResource(R.string.compat_pick))
            } else key(id) {
                val game by produceState<Library.SteamGame?>(null, id) {
                    value = withContext(Dispatchers.IO) {
                        LibraryCache.load(app).firstOrNull { Library.fromSteamClient(it) && it.appId.toLong() == id }
                    }
                }
                CompatibilityNote(stringResource(if (runningGame()?.toLongOrNull() == id) R.string.compat_running else R.string.compat_selected))
                GameEvidence(all[id] ?: SteamEvidence(id, game?.name ?: stringResource(R.string.compat_app, id), emptyList(), null), game)
            }
        }
    }
}
