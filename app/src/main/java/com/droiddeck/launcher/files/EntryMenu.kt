package com.droiddeck.launcher.files

import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.DriveFileRenameOutline
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.Tab
import androidx.compose.material.icons.filled.Unarchive
import androidx.compose.material.icons.filled.VerticalSplit
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.ui.GlideDropdownMenu
import com.droiddeck.launcher.ui.LocalPalette
import com.droiddeck.launcher.ui.controllerConfirm
import com.droiddeck.launcher.ui.focusGlide

internal class MenuEntry(val label: Int, val icon: ImageVector, val danger: Boolean = false, val divided: Boolean = false, val mark: String? = null, val run: () -> Unit)

/** What can be done with [entry], or with the selection it is part of. */
internal fun entryActions(context: android.content.Context, state: ExplorerState, tab: PaneTab, entry: FileEntry, touchOnly: Boolean): List<MenuEntry> {
    val all = state.subject(tab, entry)
    val one = all.size == 1
    val file = entry.file
    val paired = state.split || state.secondShown
    if (entry.trashId != null) return listOf(
        MenuEntry(R.string.common_restore, Icons.Filled.Restore) { state.restore(all) },
        MenuEntry(R.string.fm_select, Icons.Filled.Checklist) { state.toggle(tab, entry) },
        MenuEntry(R.string.fm_properties, Icons.Filled.Info) { state.dialog = ExplorerDialog.Properties(all) },
        MenuEntry(R.string.fx_delete_forever, Icons.Filled.DeleteForever, danger = true, divided = true) { state.askDelete(all, forever = true) },
    )
    return buildList {
        if (one) add(MenuEntry(R.string.fm_edit_open, if (entry.isDirectory) Icons.Filled.FolderOpen else Icons.Filled.FileOpen) { FileOpen.open(context, state, tab, entry) })
        if (entry.inner != null) {
            add(MenuEntry(R.string.fx_extract_beside, Icons.Filled.Unarchive) { file.parentFile?.let { state.send(all, it, false) } })
            if (paired && state.other.dir != null) add(MenuEntry(R.string.fx_extract_other, Icons.Filled.VerticalSplit) { state.sendToOther(all, false) })
            add(MenuEntry(R.string.fm_copy, Icons.Filled.ContentCopy) { state.hold(all, false) })
            add(MenuEntry(R.string.fm_select, Icons.Filled.Checklist) { state.toggle(tab, entry) })
            add(MenuEntry(R.string.fm_properties, Icons.Filled.Info) { state.dialog = ExplorerDialog.Properties(all) })
            return@buildList
        }
        val archives = all.filter { it.kind == FileKind.ARCHIVE && !ProtectedFiles.covers(it.file) }
        if (one && !entry.isDirectory) add(MenuEntry(R.string.fx_open_with, Icons.AutoMirrored.Filled.OpenInNew) { state.withFile(entry) { state.dialog = ExplorerDialog.OpenWith(it) } })
        if (one && entry.kind == FileKind.WINDOWS_APP && state.onAddGame != null) add(MenuEntry(R.string.fx_add_game, Icons.Filled.SportsEsports) { state.onAddGame?.invoke(file) })
        if (one && entry.isDirectory) {
            add(MenuEntry(R.string.fx_open_tab, Icons.Filled.Tab) { state.newTab(Place.Folder(file)) })
            if (paired) add(MenuEntry(R.string.fx_open_other, Icons.Filled.VerticalSplit) { state.go(Place.Folder(file), state.other) })
        }
        if (archives.isNotEmpty() && archives.size == all.size) {
            file.parentFile?.let { here ->
                add(MenuEntry(R.string.fx_extract_folder, Icons.Filled.Unarchive, divided = true) { state.extract(archives, here, ownFolder = true) })
                add(MenuEntry(R.string.fx_extract_here, Icons.Filled.Unarchive) { state.extract(archives, here, ownFolder = false) })
            }
            if (paired) state.other.dir?.let { there -> add(MenuEntry(R.string.fx_extract_other, Icons.Filled.VerticalSplit) { state.extract(archives, there, ownFolder = true) }) }
        }
        add(MenuEntry(R.string.fm_copy, Icons.Filled.ContentCopy, divided = true) { state.hold(all, false) })
        add(MenuEntry(R.string.fm_cut, Icons.Filled.ContentCut) { state.hold(all, true) })
        if (paired && state.other.dir != null) {
            add(MenuEntry(R.string.fx_copy_other, Icons.Filled.VerticalSplit) { state.sendToOther(all, false) })
            add(MenuEntry(R.string.fx_move_other, Icons.AutoMirrored.Filled.DriveFileMove) { state.sendToOther(all, true) })
        }
        if (!touchOnly && all.all { it.isPlain }) add(MenuEntry(R.string.fm_rename, Icons.Filled.DriveFileRenameOutline) { state.dialog = if (one) ExplorerDialog.Rename(entry) else ExplorerDialog.RenameMany(all) })
        if (!touchOnly && all.all { it.isPlain }) file.parentFile?.let { here -> add(MenuEntry(R.string.fx_compress, Icons.Filled.FolderZip) { state.dialog = ExplorerDialog.Compress(all, here) }) }
        if (all.none { it.isDirectory || ProtectedFiles.covers(it.file) }) add(MenuEntry(R.string.sync_share, Icons.Filled.Share) { SharedFiles.share(context, all.map { it.file }) })
        if (one && entry.isDirectory) {
            val on = FavoritesStore.isFavorite(context, file.absolutePath)
            add(MenuEntry(if (on) R.string.fm_favorite_remove else R.string.fm_favorite_add, if (on) Icons.Filled.Star else Icons.Filled.StarBorder) { state.toggleFavorite(file) })
        }
        if (entry.key !in tab.selected) add(MenuEntry(R.string.fm_select, Icons.Filled.Checklist) { state.toggle(tab, entry) })
        add(MenuEntry(R.string.fm_properties, Icons.Filled.Info) { state.dialog = ExplorerDialog.Properties(all) })
        add(MenuEntry(R.string.common_delete, Icons.Filled.Delete, danger = true, divided = true) { state.askDelete(all) })
    }
}

@Composable
internal fun EntryMenu(state: ExplorerState, tab: PaneTab, entry: FileEntry, touchOnly: Boolean, onDismiss: () -> Unit) {
    val context = LocalContext.current
    ActionMenu(entryActions(context, state, tab, entry, touchOnly), onDismiss)
}

@Composable
internal fun ActionMenu(actions: List<MenuEntry>, onDismiss: () -> Unit) {
    val pal = LocalPalette.current
    GlideDropdownMenu(expanded = true, onDismissRequest = onDismiss, modifier = Modifier.outlinedMenuCard().widthIn(min = 200.dp)) {
        actions.forEachIndexed { index, action ->
            if (action.divided && index > 0) MenuItemDivider()
            val run = { onDismiss(); action.run() }
            DropdownMenuItem(
                text = { Text(stringResource(action.label), fontSize = 14.sp, color = if (action.danger) pal.error else MaterialTheme.colorScheme.onSurface) },
                leadingIcon = { Icon(action.icon, null, tint = if (action.danger) pal.error else pal.primary, modifier = Modifier.size(20.dp)) },
                trailingIcon = action.mark?.let { mark -> { Text(mark, color = pal.signal, fontSize = 14.sp) } },
                onClick = run, modifier = Modifier.focusGlide().controllerConfirm(onClick = run),
            )
        }
    }
}
