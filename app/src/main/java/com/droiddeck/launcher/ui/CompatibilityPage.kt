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
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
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
private fun Heading(text: String) {
    Text(text, fontSize = 20.sp, fontWeight = FontWeight.Bold, color = LocalPalette.current.onBackground)
}

@Composable
private fun CompatibilityNote(text: String) {
    Text(text, color = LocalPalette.current.onSurfaceVariant, fontSize = 14.sp, lineHeight = 19.sp)
}

@Composable
private fun EvidenceCard(title: String, body: String, art: Any? = null, onClick: (() -> Unit)? = null) {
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
internal fun CompatibilityLibrary(s: FrontEndState, modifier: Modifier) {
    val context = LocalContext.current
    val all = catalog()
    val owned = StoresState.library[Store.STEAM].orEmpty()
    val library = remember(s.steamGames, owned) {
        libraryEntries(s.steamGames, mapOf(Store.STEAM to owned), emptySet())
            .filter { it.game?.soundtrack != true }
            .mapNotNull { row -> LibraryHidden.steamId(row.game, row.key)?.let { it to row } }.toMap()
    }
    var tab by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<SteamEvidence?>(null) }
    val current = selected
    val gap = Arrangement.spacedBy(10.dp)
    Column(modifier.padding(16.dp).testTag("compatibility"), verticalArrangement = gap) {
        if (current != null) {
            BackHandler { selected = null }
            SecondaryButton(stringResource(R.string.common_back), compact = true) { selected = null }
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = gap) {
                GameEvidence(current, library[current.id]?.game)
            }
            return@Column
        }
        Heading(stringResource(R.string.compat_title))
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = gap) {
            listOf(R.string.compat_library, R.string.compat_explore, R.string.compat_recent).forEachIndexed { i, label ->
                FilterChip(tab == i, { tab = i }, { Text(stringResource(label)) })
            }
        }
        if (tab == 2) {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = gap) { RecentGames() }
            return@Column
        }
        if (tab == 1) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.compat_mac_note), Modifier.weight(1f), color = LocalPalette.current.onBackground)
                TextButton(onClick = {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/K1rAQu/Machlator"))
                    try { context.startActivity(intent) } catch (_: ActivityNotFoundException) {
                        Toast.makeText(context, R.string.compat_share_error, Toast.LENGTH_SHORT).show()
                    }
                }) { Text(stringResource(R.string.compat_info)) }
            }
        }
        OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
            placeholder = { Text(stringResource(R.string.compat_search)) })
        val games = if (tab == 0) library.mapNotNull { (id, row) ->
            if (LibraryHidden.isHidden(row)) null else all[id] ?: SteamEvidence(id, row.title, emptyList(), null)
        } else all.values
        val shown = games.filter { it.name.contains(query.trim(), ignoreCase = true) }
            .sortedWith(compareBy<SteamEvidence>({ it.mac == null }, { it.reports.isEmpty() }, { it.name.lowercase() }))
        if (shown.isEmpty()) CompatibilityNote(stringResource(R.string.compat_none))
        key(tab, query) {
            LazyVerticalGrid(GridCells.Adaptive(255.dp), horizontalArrangement = gap, verticalArrangement = gap) {
                items(shown, key = { it.id }) { game ->
                    val label = game.mac?.let { "Machlator · " + stringResource(grade(it)) }
                        ?: if (game.reports.isEmpty()) stringResource(R.string.compat_no_reports)
                        else stringResource(R.string.compat_reports, game.reports.size)
                    EvidenceCard(game.name, label, library[game.id]?.game?.art) { selected = game }
                }
            }
        }
    }
}

@Composable
private fun GameEvidence(game: SteamEvidence, installed: Library.SteamGame?) {
    var compare by remember(game.id) { mutableStateOf(false) }
    Heading(installed?.name ?: game.name)
    val mac = game.mac
    if (mac != null) EvidenceCard("Machlator · " + stringResource(grade(mac)), stringResource(finding(mac)), installed?.art)
    SecondaryButton(stringResource(R.string.compat_compare), compact = true) { compare = !compare }
    if (compare) {
        EvidenceCard("DroidDeck-Proton", stringResource(R.string.compat_windows))
        EvidenceCard("DroidDeck-Bionic", stringResource(R.string.compat_bionic))
        val supported = remember { MacGames.supported(GpuInfo.detect().family) }
        EvidenceCard("Machlator", stringResource(when {
            !supported -> R.string.compat_mac_hardware
            mac == null -> R.string.compat_unverified
            else -> R.string.compat_mac
        }))
    }
    if (game.reports.isEmpty()) {
        if (mac == null) CompatibilityNote(stringResource(R.string.compat_no_reports))
    } else {
        CompatibilityNote(stringResource(R.string.compat_reports_hint))
        for (report in game.reports) {
            val status = stringResource(when (report.grade) {
                "great" -> R.string.compat_great
                "playable" -> R.string.compat_playable
                else -> R.string.compat_runs
            })
            EvidenceCard(report.device, listOf(status, report.month, report.note).filter { it.isNotBlank() }.joinToString(" · "))
        }
    }
}

@Composable
internal fun BottomCompatibilityPanel(runningGame: () -> String?, back: (() -> Unit)? = null) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (back != null) SecondaryButton(stringResource(R.string.common_back), compact = true, onClick = back)
        SessionCompatibility(true, Modifier, runningGame)
    }
}

@Composable
internal fun SessionCompatibility(steam: Boolean, focus: Modifier, runningGame: () -> String? = { steamVisits.activeId?.toString() }) {
    val app = LocalContext.current.applicationContext
    var recent by remember { mutableStateOf(false) }
    val all = catalog()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (steam) SecondaryButton(
            stringResource(if (recent) R.string.common_back else R.string.compat_recent),
            compact = true, modifier = focus.testTag("compat-recent"),
        ) { recent = !recent }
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

@Composable
private fun RecentGames() {
    var chosen by remember { mutableStateOf<SteamVisit?>(null) }
    val visit = chosen
    if (visit != null) {
        ShareVisit(visit) { chosen = null }
        return
    }
    CompatibilityNote(stringResource(R.string.compat_recent_note))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.compat_record), Modifier.weight(1f), color = LocalPalette.current.onBackground)
        Switch(steamVisits.enabled, { steamVisits.setRecording(it) })
    }
    val entries = steamVisits.entries
    if (entries.isEmpty()) CompatibilityNote(stringResource(if (steamVisits.enabled) R.string.compat_empty else R.string.compat_paused))
    entries.forEach { entry ->
        val duration = entry.end?.let { stringResource(R.string.compat_min, (it - entry.start) / 60000L) }
            ?: stringResource(R.string.compat_now)
        EvidenceCard(entry.name, duration + " · " + stringResource(R.string.compat_share)) { chosen = entry }
    }
    if (entries.isNotEmpty()) SecondaryButton(stringResource(R.string.compat_clear), compact = true) { steamVisits.clear() }
}

@Composable
private fun ShareVisit(visit: SteamVisit, back: () -> Unit) {
    val context = LocalContext.current
    var outcome by remember { mutableStateOf<Int?>(null) }
    var runtime by remember { mutableStateOf("") }
    var device by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf(false) }
    SecondaryButton(stringResource(R.string.common_back), compact = true) { if (preview) preview = false else back() }
    val selected = outcome
    if (preview && selected != null) {
        val message = listOfNotNull(
            "DroidDeck · Steam · ${visit.name} (${visit.id})",
            stringResource(selected), runtime.ifBlank { null },
            if (device) Build.MODEL else null,
        ).joinToString("\n")
        Heading(stringResource(R.string.compat_preview))
        Text(message, color = LocalPalette.current.onBackground)
        CompatibilityNote(stringResource(R.string.compat_private))
        Button(onClick = {
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, message)
            try {
                context.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(context, R.string.compat_share_error, Toast.LENGTH_SHORT).show()
            }
        }) { Text(stringResource(R.string.compat_send)) }
        return
    }
    Heading(visit.name)
    CompatibilityNote(stringResource(R.string.compat_result))
    for (label in listOf(R.string.compat_failed, R.string.compat_menu, R.string.compat_issues_play, R.string.compat_playable, R.string.compat_great)) {
        FilterChip(selected == label, { outcome = label }, { Text(stringResource(label)) })
    }
    CompatibilityNote(stringResource(R.string.compat_runtime))
    for (tool in listOf("DroidDeck-Proton", "DroidDeck-Bionic", "Machlator")) {
        FilterChip(runtime == tool, { runtime = if (runtime == tool) "" else tool }, { Text(tool) })
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(device, { device = it })
        Text(stringResource(R.string.compat_device), color = LocalPalette.current.onBackground)
    }
    Button(enabled = selected != null, onClick = { preview = true }) { Text(stringResource(R.string.compat_preview)) }
}
