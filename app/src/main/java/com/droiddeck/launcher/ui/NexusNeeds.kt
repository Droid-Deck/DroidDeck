package com.droiddeck.launcher.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.companion.CompanionGameFiles
import com.droiddeck.launcher.companion.CompanionManifest
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.nexus.NexusAccount
import com.droiddeck.launcher.nexus.NexusGames
import com.droiddeck.launcher.nexus.NexusInstaller
import com.droiddeck.launcher.nexus.NexusMods
import com.droiddeck.launcher.nexus.NexusOAuth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** The newest main, optional or miscellaneous file of a mod whose name contains [pattern]; update files only patch a main file, so they are left out. */
internal fun pickNeedFile(files: List<NexusMods.File>, pattern: String?): NexusMods.File? =
    files.filter { it.current && it.category != "UPDATE" && (pattern == null || it.name.contains(pattern, true)) }.maxByOrNull { it.date }

/**
 * The Nexus mods a companion package needs in each of its installed games, each installed with one press. Shown in the
 * package's page on the Companions tab.
 */
@Composable
internal fun CompanionNeedsGroup(manifest: CompanionManifest, names: Map<Long, String>) {
    if (manifest.requires.isEmpty() || !NexusOAuth.available) return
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
    var failed by remember { mutableStateOf<String?>(null) }
    val signedIn = NexusAccount.user.value != null || remember { NexusAccount.signedIn(context) }
    SettingsGroup(stringResource(R.string.nexus_needs), detail = stringResource(R.string.rail_nexus), tag = "companion-needs") {
        for (id in games) for ((index, need) in manifest.requires.withIndex()) {
            val dir = dirs[id]
            val have = (id to index) in present
            val label = if (games.size > 1) "${need.name} · ${names[id]}" else need.name
            SettingsRow(label, stringResource(if (have) R.string.nexus_section_installed else R.string.nexus_need_missing)) {
                if (!have && dir != null) PrimaryButton(stringResource(R.string.nexus_need_get), enabled = NexusInstaller.busy == null && signedIn, compact = true,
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
            }
        }
    }
    NexusStatus(NexusInstaller.noteFor?.takeIf { it in games } ?: games.first())
    failed?.let { Box(Modifier.padding(top = 8.dp)) { Note(it) } }
    if (!signedIn && manifest.requires.isNotEmpty() && present.size < games.size * manifest.requires.size) NexusAccountGroup()
}
