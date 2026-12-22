package com.droiddeck.launcher.ui

import android.app.Activity
import android.os.Environment
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.companion.CompanionGameFiles
import com.droiddeck.launcher.companion.CompanionManifest
import com.droiddeck.launcher.files.InAppFilePicker
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.nexus.NexusAccount
import com.droiddeck.launcher.nexus.NexusApi
import com.droiddeck.launcher.nexus.NexusGames
import com.droiddeck.launcher.nexus.NexusInstaller
import com.droiddeck.launcher.nexus.NexusMods
import com.droiddeck.launcher.nexus.NexusOAuth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** The newest main, optional or miscellaneous file of a mod whose name contains [pattern]; update files only patch a main file, so they are left out. */
internal fun pickNeedFile(files: List<NexusMods.File>, pattern: String?): NexusMods.File? =
    files.filter { it.current && it.category != "UPDATE" && (pattern == null || it.name.contains(pattern, true)) }.maxByOrNull { it.date }

/**
 * The Nexus mods a companion package needs in each of its installed games. Shown in the package's page on the
 * Companions tab. With DroidDeck's own Nexus Mods access each installs with one press; either way the user can instead
 * download the file from the mod's page and have DroidDeck install that file, asking Nexus Mods nothing.
 */
@Composable
internal fun CompanionNeedsGroup(manifest: CompanionManifest, names: Map<Long, String>) {
    if (manifest.requires.isEmpty()) return
    val online = NexusOAuth.available
    val context = LocalContext.current
    val revision = NexusInstaller.revision.intValue
    val games = manifest.steamApps.filter { it in names }
    if (games.isEmpty()) return
    // Each game's folder arrives with its prefix, so Get never starts before the prefix is known.
    val found by produceState<Map<Long, Pair<File, File?>>>(emptyMap(), games) {
        value = withContext(Dispatchers.IO) {
            games.mapNotNull { id -> CompanionGameFiles.gameDir(context, id)?.let { id to (it to Library.protonPrefix(context, id)) } }.toMap()
        }
    }
    val dirs = remember(found) { found.mapValues { it.value.first } }
    // Keyed by each requirement's place in the list, as two requirements can name the same mod with different files.
    val present by produceState<Set<Pair<Long, Int>>>(emptySet(), dirs, revision, manifest.requires) {
        value = withContext(Dispatchers.IO) {
            dirs.flatMap { (id, dir) ->
                manifest.requires.withIndex().filter { (_, n) -> n.present.any { File(dir, it).exists() } }.map { id to it.index }
            }.toSet()
        }
    }
    // What DroidDeck installed itself, which it can also take out again; a mod put there by hand has no record.
    val ours by produceState<List<NexusInstaller.Installed>>(emptyList(), revision) {
        value = withContext(Dispatchers.IO) { NexusInstaller.installed(context) }
    }
    var failed by remember { mutableStateOf<String?>(null) }
    val signedIn = online && (NexusAccount.user.value != null || remember { NexusAccount.signedIn(context) })
    // Which row's file the picker is choosing, as "game:requirement"; saved, as the picker is an activity of its own.
    var picking by rememberSaveable { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val (id, index) = picking?.split(':')?.let { it[0].toLong() to it[1].toInt() } ?: return@rememberLauncherForActivityResult
        picking = null
        val file = InAppFilePicker.pickedFile(r.data)?.takeIf { r.resultCode == Activity.RESULT_OK } ?: return@rememberLauncherForActivityResult
        val need = manifest.requires.getOrNull(index) ?: return@rememberLauncherForActivityResult
        failed = null
        // The page may have been rebuilt while the picker was open, before its game folders were found again.
        scope.launch {
            val (dir, prefix) = found[id] ?: withContext(Dispatchers.IO) {
                CompanionGameFiles.gameDir(context, id)?.let { it to Library.protonPrefix(context, id) }
            } ?: return@launch
            val target = NexusInstaller.Target(id, names[id] ?: need.name, dir, prefix)
            if (!NexusInstaller.installFile(context, target, need.domain, need.modId, need.name, file)) failed = context.getString(R.string.nexus_busy)
        }
    }
    SettingsGroup(stringResource(R.string.nexus_needs), detail = stringResource(R.string.rail_nexus), tag = "companion-needs") {
        for (id in games) for ((index, need) in manifest.requires.withIndex()) {
            val dir = dirs[id]
            val have = (id to index) in present
            val label = if (games.size > 1) "${need.name} · ${names[id]}" else need.name
            // Every install of the mod in this game: one from Nexus Mods and a later one from a file can both be on record.
            val records = if (have) ours.filter { it.key == id && it.domain == need.domain && it.modId == need.modId } else emptyList()
            val remove: @Composable () -> Unit = {
                if (records.isNotEmpty()) SecondaryButton(stringResource(R.string.nexus_remove), enabled = NexusInstaller.busy == null && NexusInstaller.choosing == null,
                    compact = true, modifier = Modifier.testTag("companion-need-remove-${need.modId}-$id")) {
                    failed = null
                    if (!NexusInstaller.remove(context, records, dir)) failed = context.getString(R.string.nexus_busy)
                }
            }
            val state = when {
                have -> stringResource(R.string.nexus_section_installed)
                online -> stringResource(R.string.nexus_need_missing)
                need.file != null -> stringResource(R.string.nexus_need_download_named, need.file)
                else -> stringResource(R.string.nexus_need_download)
            }
            val installFile: @Composable (Boolean) -> Unit = { primary ->
                val chooseFile = {
                    picking = "$id:$index"
                    val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).path
                    pick.launch(InAppFilePicker.buildIntent(context, listOf("zip", "7z", "rar"), context.getString(R.string.nexus_need_pick, need.name), downloads))
                }
                val enabled = NexusInstaller.busy == null && NexusInstaller.choosing == null
                val tag = Modifier.testTag("companion-need-file-${need.modId}-$id")
                if (primary) PrimaryButton(stringResource(R.string.nexus_need_install_file), enabled = enabled, compact = true, modifier = tag, onClick = chooseFile)
                else SecondaryButton(stringResource(R.string.nexus_need_install_file), enabled = enabled, compact = true, modifier = tag, onClick = chooseFile)
            }
            if (!online) SettingsRow(label, state) {
                if (!have && dir != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SecondaryButton(stringResource(R.string.nexus_need_page), compact = true, modifier = Modifier.testTag("companion-need-page-${need.modId}-$id")) {
                        openUrl(context, "${NexusApi.SITE}/${need.domain}/mods/${need.modId}?tab=files")
                    }
                    installFile(true)
                } else remove()
            } else SettingsRow(label, state) {
                // A file the user downloaded installs without signing in, so it stays on offer beside the one-press install.
                if (!have && dir != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    installFile(false)
                    PrimaryButton(stringResource(R.string.nexus_need_get), enabled = NexusInstaller.busy == null && signedIn, compact = true,
                        modifier = Modifier.testTag("companion-need-${need.modId}-$id")) {
                        failed = null
                        val target = NexusInstaller.Target(id, names[id] ?: need.name, dir, found[id]?.second)
                        // The lookup runs inside the installer's job, so a second press cannot slip in before it starts.
                        val accepted = NexusInstaller.install(context, target) {
                            val game = NexusGames.byDomain(need.domain) ?: throw IllegalStateException(context.getString(R.string.nexus_offline, need.domain))
                            val file = pickNeedFile(NexusMods.files(game.id, need.modId), need.file)
                                ?: throw IllegalStateException(context.getString(R.string.nexus_file_gone))
                            NexusInstaller.Request(game, need.modId, file.fileId)
                        }
                        if (!accepted) failed = context.getString(R.string.nexus_busy)
                    }
                } else remove()
            }
        }
    }
    NexusStatus(NexusInstaller.noteFor?.takeIf { it in games } ?: games.first())
    failed?.let { Box(Modifier.padding(top = 8.dp)) { Note(it) } }
    if (online && !signedIn && manifest.requires.isNotEmpty() && present.size < games.size * manifest.requires.size) NexusAccountGroup()
}
