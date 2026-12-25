package com.droiddeck.launcher.files

import android.content.Context
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Dataset
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.SdStorage
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.VideogameAsset
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.session.GameSaves
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.ui.GlideDropdownMenu
import com.droiddeck.launcher.ui.LocalPalette
import com.droiddeck.launcher.ui.controllerConfirm
import com.droiddeck.launcher.ui.focusGlide
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Where the shortcuts lead on this device. Read off the main thread, since drives can be slow to answer. */
private class Shortcuts(val drives: List<StorageRoot>, val linux: File?, val quick: List<Triple<Int, ImageVector, File>>, val favorites: List<File>) {
    companion object {
        fun read(context: Context): Shortcuts {
            val shared = File(ExplorerState.INTERNAL)
            val steam = SessionPrefs.activeSteamRoot(context)
            val quick = listOfNotNull(
                Triple(R.string.fm_rail_downloads, Icons.Filled.Download, File(shared, "Download")),
                SessionPrefs.romsDir(context).takeIf { it.isNotEmpty() }?.let { Triple(R.string.fm_rail_roms, Icons.Filled.SportsEsports, File(it)) },
                Triple(R.string.fx_place_steam, Icons.Filled.VideogameAsset, File(steam, "steamapps/common")),
                Triple(R.string.fx_place_prefixes, Icons.Filled.Dataset, File(steam, "steamapps/compatdata")),
                Triple(R.string.fx_place_saves, Icons.Filled.Save, GameSaves.savesDir()),
                Triple(R.string.fm_rail_pictures, Icons.Filled.Image, File(shared, "Pictures")),
                Triple(R.string.fm_rail_session_logs, Icons.Filled.Description, LinuxRuntime.logDir(context)),
            ).filter { it.third.isDirectory }
            return Shortcuts(
                StorageRoots.list(context).filter { it.removable }, LinuxRuntime.rootDir(context).takeIf { File(it, "usr").isDirectory }, quick,
                FavoritesStore.list(context).map(::File).filter { it.exists() },
            )
        }
    }
}

@Composable
internal fun placeSections(state: ExplorerState, tab: PaneTab = state.front): List<RailSection> {
    val context = LocalContext.current
    val changes by FileTasks.changes.collectAsState()
    val found by produceState<Shortcuts?>(null, changes, state.favorites, state.returns) { value = withContext(Dispatchers.IO) { runCatching { Shortcuts.read(context.applicationContext) }.getOrNull() } }
    val quick = found?.quick.orEmpty()
    val here = tab.dir ?: (tab.place as? Place.Archive)?.file
    val inQuick = quick.map { it.third }.filter { here != null && isWithin(here, it) }.maxByOrNull { it.path.length }
    @Composable
    fun item(label: String, icon: ImageVector, dir: File) =
        RailItem(label, icon, if (inQuick != null) inQuick == dir else tab.place != Place.Trash && tab.root == dir) { state.openDrive(dir, tab) }
    return buildList {
        add(RailSection(stringResource(R.string.fm_rail_storage), buildList {
            add(item(stringResource(R.string.fm_drive_internal), Icons.Filled.Smartphone, File(ExplorerState.INTERNAL)))
            found?.drives?.forEach { drive -> add(item(drive.label, Icons.Filled.SdStorage, drive.dir)) }
            found?.linux?.let { add(item(stringResource(R.string.fm_drive_linux), Icons.Filled.Terminal, it)) }
            if (state.pick == null) add(RailItem(stringResource(R.string.fx_trash), Icons.Filled.Delete, tab.place == Place.Trash) { state.go(Place.Trash, tab) })
        }))
        if (quick.isNotEmpty()) add(RailSection(stringResource(R.string.fm_rail_quick), quick.map { (label, icon, dir) ->
            item(stringResource(label), icon, dir)
        }))
        found?.favorites?.takeIf { it.isNotEmpty() }?.let { all ->
            add(RailSection(stringResource(R.string.fm_rail_favorites), all.map { dir -> RailItem(dir.name, Icons.Filled.Star, here == dir) { state.openDrive(dir, tab) } }))
        }
    }
}

@Composable
internal fun PlacesMenu(sections: List<RailSection>, onDismiss: () -> Unit) {
    val pal = LocalPalette.current
    GlideDropdownMenu(expanded = true, onDismissRequest = onDismiss, modifier = Modifier.outlinedMenuCard().widthIn(min = 220.dp)) {
        sections.forEach { section ->
            Text(section.header, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp, modifier = Modifier.padding(start = 14.dp, top = 8.dp, bottom = 2.dp))
            section.items.forEach { item ->
                val open = { onDismiss(); item.onClick() }
                DropdownMenuItem(
                    text = { Text(item.label, fontSize = 14.sp, color = if (item.selected) pal.signal else MaterialTheme.colorScheme.onSurface) },
                    leadingIcon = { Icon(item.icon, null, tint = if (item.selected) pal.signal else MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp)) },
                    onClick = open, modifier = Modifier.focusGlide().controllerConfirm(onClick = open),
                )
            }
        }
    }
}
