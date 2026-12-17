package com.droiddeck.launcher.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.frontend.LibraryCache
import com.droiddeck.launcher.gpu.GpuInfo
import com.droiddeck.launcher.session.SteamVisit
import com.droiddeck.launcher.session.steamVisits
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun RecentGames() {
    val context = LocalContext.current.applicationContext
    var chosen by remember { mutableStateOf<SteamVisit?>(null) }
    chosen?.let { visit ->
        ShareVisit(visit) { chosen = null }
        return
    }
    val entries = steamVisits.entries
    val art by produceState<Map<Long, java.io.File?>>(emptyMap(), entries) {
        value = withContext(Dispatchers.IO) { LibraryCache.load(context).associate { it.appId.toLong() to it.art } }
    }
    Heading(stringResource(R.string.compat_recent))
    entries.forEach { entry ->
        val duration = entry.end?.let { stringResource(R.string.compat_min, (it - entry.start) / 60000L) }
            ?: stringResource(R.string.compat_now)
        EvidenceCard(entry.name, listOf(entry.tool, entry.settings, duration, stringResource(R.string.compat_share))
            .filter { it.isNotBlank() }.joinToString(" · "), art[entry.id]) { chosen = entry }
    }
    CompatibilityNote(stringResource(R.string.compat_recent_note))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.compat_record), Modifier.weight(1f), color = LocalPalette.current.onBackground)
        Switch(steamVisits.enabled, { steamVisits.setRecording(it) })
    }
    if (entries.isEmpty()) CompatibilityNote(stringResource(if (steamVisits.enabled) R.string.compat_empty else R.string.compat_paused))
    else Choice(stringResource(R.string.compat_clear)) { steamVisits.clear() }
}

@Composable
private fun Include(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { change(!checked) }, verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, null, Modifier.padding(8.dp))
        Text(label, color = LocalPalette.current.onBackground)
    }
}

@Composable
internal fun ShareVisit(visit: SteamVisit, allowRemoteArt: Boolean = false, back: () -> Unit) {
    val context = LocalContext.current
    val p = LocalPalette.current
    val gap = Arrangement.spacedBy(6.dp)
    var outcome by remember { mutableStateOf<Int?>(null) }
    var runtime by remember { mutableStateOf(visit.tool) }
    var device by remember { mutableStateOf(false) }
    var versions by remember { mutableStateOf(visit.tool.isNotEmpty()) }
    var settings by remember { mutableStateOf(visit.settings) }
    var performance by remember { mutableStateOf("") }
    var notes by remember { mutableStateOf("") }
    var includeSettings by remember { mutableStateOf(visit.settings.isNotBlank()) }
    var includePerformance by remember { mutableStateOf(false) }
    var includeNotes by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf(false) }
    val exit = { if (preview) preview = false else back() }
    BackHandler(onBack = exit)
    val game by produceState<com.droiddeck.launcher.frontend.Library.SteamGame?>(null, visit.id) {
        value = withContext(Dispatchers.IO) { LibraryCache.load(context).firstOrNull { it.appId.toLong() == visit.id } }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = gap) {
        Choice(if (preview) stringResource(R.string.compat_edit) else stringResource(R.string.common_back), click = exit)
        Heading(stringResource(if (preview) R.string.compat_preview else R.string.compat_share))
    }
    GameBanner(visit.name, "Steam · " + visit.id, game?.hero ?: game?.art ?: if (allowRemoteArt) capsule(visit.id, true) else null)
    val result = outcome
    if (preview && result != null) {
        val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName }
        val gpu = remember { GpuInfo.detect().displayName(context) }
        val message = listOfNotNull(
            "DroidDeck · Steam · ${visit.name} (${visit.id})", stringResource(result),
            if (device) Build.MODEL + " · " + gpu else null,
            if (versions) "DroidDeck $version" else null,
            if (versions) runtime.trim().ifBlank { null } else null,
            settings.trim().takeIf { includeSettings && it.isNotBlank() },
            performance.trim().takeIf { includePerformance && it.isNotBlank() },
            notes.trim().takeIf { includeNotes && it.isNotBlank() },
        ).joinToString("\n")
        Text(message, Modifier.fillMaxWidth().background(p.surface, RoundedCornerShape(12.dp)).padding(16.dp), color = p.onBackground)
        CompatibilityNote(stringResource(R.string.compat_public))
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = gap) {
            Choice(stringResource(R.string.compat_issue), true, pill = true) {
                val url = Uri.parse("https://github.com/Droid-Deck/Website/issues/new").buildUpon()
                    .appendQueryParameter("title", "Steam · ${visit.name} (${visit.id})")
                    .appendQueryParameter("body", message).build()
                openLink(context, url.toString())
            }
            Choice(stringResource(R.string.compat_send), pill = true) {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, message)
                try {
                    context.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(context, R.string.compat_share_error, Toast.LENGTH_SHORT).show()
                }
            }
        }
        return
    }
    val outcomes: @Composable () -> Unit = {
        Heading(stringResource(R.string.compat_result))
        for (label in listOf(R.string.compat_failed, R.string.compat_menu, R.string.compat_issues_play, R.string.compat_playable, R.string.compat_great)) {
            Choice(stringResource(label), outcome == label, Modifier.fillMaxWidth()) { outcome = label }
        }
    }
    val fields: @Composable () -> Unit = {
        Heading(stringResource(R.string.compat_include))
        Include(stringResource(R.string.compat_device), device) { device = it }
        Include(stringResource(R.string.compat_versions), versions) { versions = it }
        if (versions) {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = gap) {
                for (tool in listOf("DroidDeck-Proton", "DroidDeck-Bionic", "Machlator")) {
                    Choice(tool, runtime.startsWith(tool), pill = true) { runtime = tool }
                }
            }
            OutlinedTextField(runtime, { runtime = it.take(80) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text(stringResource(R.string.compat_runtime)) })
        }
        Include(stringResource(R.string.compat_settings), includeSettings) { includeSettings = it }
        if (includeSettings) OutlinedTextField(settings, { settings = it.take(140) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.compat_settings)) })
        Include(stringResource(R.string.compat_perf), includePerformance) { includePerformance = it }
        if (includePerformance) OutlinedTextField(performance, { performance = it.take(100) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.compat_perf)) })
        Include(stringResource(R.string.compat_notes), includeNotes) { includeNotes = it }
        if (includeNotes) OutlinedTextField(notes, { notes = it.take(400) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.compat_notes)) })
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth >= 630.dp) Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = gap) { outcomes() }
            Column(Modifier.weight(1f), verticalArrangement = gap) { fields() }
        } else Column(verticalArrangement = gap) { outcomes(); fields() }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = gap) {
        Box(Modifier.weight(1f)) { CompatibilityNote(stringResource(R.string.compat_private)) }
        Button(enabled = outcome != null, onClick = { preview = true }) { Text(stringResource(R.string.compat_preview)) }
    }
}
