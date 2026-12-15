package com.droiddeck.launcher.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** The newest current file of a mod whose name contains [pattern], which is what a package's need installs. */
internal fun pickNeedFile(files: List<NexusMods.File>, pattern: String?): NexusMods.File? =
    files.filter { it.current && it.category != "UPDATE" && (pattern == null || it.name.contains(pattern, true)) }.maxByOrNull { it.date }

/**
 * The Nexus mods a companion package needs in each of its installed games, each installed with one press. Shown in the
 * package's page on the Companions tab.
 */
@Composable
internal fun CompanionNeedsGroup(manifest: CompanionManifest, names: Map<Long, String>) {
    if (manifest.requires.isEmpty()) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val revision = NexusInstaller.revision.intValue
    val games = manifest.steamApps.filter { it in names }
    if (games.isEmpty()) return
    val dirs by produceState<Map<Long, File>>(emptyMap(), games) {
        value = withContext(Dispatchers.IO) { games.mapNotNull { id -> CompanionGameFiles.gameDir(context, id)?.let { id to it } }.toMap() }
    }
    val present by produceState<Set<Pair<Long, Int>>>(emptySet(), dirs, revision) {
        value = withContext(Dispatchers.IO) {
            dirs.flatMap { (id, dir) -> manifest.requires.filter { n -> n.present.any { File(dir, it).exists() } }.map { id to it.modId } }.toSet()
        }
    }
    var failed by remember { mutableStateOf<String?>(null) }
    val signedIn = NexusAccount.user.value != null || remember { NexusAccount.key(context) != null }
    SettingsGroup(stringResource(R.string.nexus_needs), detail = stringResource(R.string.rail_nexus), tag = "companion-needs") {
        for (id in games) for (need in manifest.requires) {
            val dir = dirs[id]
            val have = (id to need.modId) in present
            val label = if (games.size > 1) "${need.name} · ${names[id]}" else need.name
            SettingsRow(label, stringResource(if (have) R.string.nexus_section_installed else R.string.nexus_need_missing)) {
                if (!have && dir != null) PrimaryButton(stringResource(R.string.nexus_need_get), enabled = NexusInstaller.busy == null && signedIn, compact = true,
                    modifier = Modifier.testTag("companion-need-${need.modId}-$id")) {
                    failed = null
                    scope.launch {
                        try {
                            val (game, file) = withContext(Dispatchers.IO) {
                                val game = NexusGames.byDomain(need.domain) ?: throw IllegalStateException(context.getString(R.string.nexus_offline, need.domain))
                                game to (pickNeedFile(NexusMods.files(game.id, need.modId), need.file)
                                    ?: throw IllegalStateException(context.getString(R.string.nexus_file_gone)))
                            }
                            val target = NexusInstaller.Target(id, names[id] ?: need.name, dir, withContext(Dispatchers.IO) { Library.protonPrefix(context, id) })
                            NexusInstaller.install(context, target, game, need.modId, file.fileId)
                        } catch (e: Exception) {
                            failed = e.message ?: e.javaClass.simpleName
                        }
                    }
                }
            }
        }
    }
    NexusStatus(NexusInstaller.noteFor?.takeIf { it in games } ?: games.first())
    failed?.let { Box(Modifier.padding(top = 8.dp)) { Note(it) } }
    if (!signedIn && manifest.requires.isNotEmpty() && present.size < games.size * manifest.requires.size) NexusAccountGroup()
}
