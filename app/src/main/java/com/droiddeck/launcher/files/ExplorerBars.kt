package com.droiddeck.launcher.files

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DriveFileRenameOutline
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.VerticalSplit
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.ui.HeaderIconButton
import com.droiddeck.launcher.ui.LocalPalette
import com.droiddeck.launcher.ui.PrimaryButton
import com.droiddeck.launcher.ui.SecondaryButton

private val BAR = RoundedCornerShape(12.dp)

@Composable
internal fun Bar(modifier: Modifier = Modifier, content: @Composable () -> Unit) =
    Box(modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 3.dp).clip(BAR).background(MaterialTheme.colorScheme.surface).padding(horizontal = 10.dp, vertical = 5.dp)) { content() }

/** The actions for a selection stay at the bottom, near the thumbs. */
@Composable
internal fun SelectionBar(state: ExplorerState, tab: PaneTab, touchOnly: Boolean = false) {
    if (!tab.selecting) return
    val context = LocalContext.current
    val chosen = tab.chosen
    val paired = (state.split || state.secondShown) && state.other.dir != null
    Bar(Modifier.testTag("files-selection")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.fm_selected_count, chosen.size), color = MaterialTheme.colorScheme.onBackground, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                modifier = Modifier.padding(end = 8.dp))
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End)) {
                val some = chosen.isNotEmpty()
                val real = chosen.all { it.inner == null && it.trashId == null }
                val plain = chosen.all { it.isPlain }
                @Composable
                fun act(label: Int, icon: androidx.compose.ui.graphics.vector.ImageVector, key: String, enabled: Boolean = some, run: () -> Unit) =
                    HeaderIconButton(stringResource(label), icon, "sel-$key", Modifier.size(40.dp), enabled, run)
                if (chosen.any { it.trashId != null }) act(R.string.common_restore, Icons.Filled.Restore, "restore") { state.restore(chosen) }
                else {
                    act(R.string.fm_copy, Icons.Filled.ContentCopy, "copy") { state.hold(chosen, false) }
                    if (real) act(R.string.fm_cut, Icons.Filled.ContentCut, "cut") { state.hold(chosen, true) }
                    if (paired) {
                        act(R.string.fx_copy_other, Icons.Filled.VerticalSplit, "copy-other") { state.sendToOther(chosen, false) }
                        if (real) act(R.string.fx_move_other, Icons.AutoMirrored.Filled.DriveFileMove, "move-other") { state.sendToOther(chosen, true) }
                    }
                    if (plain && !touchOnly) {
                        act(R.string.fm_rename, Icons.Filled.DriveFileRenameOutline, "rename") { state.dialog = if (chosen.size == 1) ExplorerDialog.Rename(chosen.first()) else ExplorerDialog.RenameMany(chosen) }
                        act(R.string.fx_compress, Icons.Filled.FolderZip, "compress", some && tab.dir != null) { tab.dir?.let { state.dialog = ExplorerDialog.Compress(chosen, it) } }
                    }
                    if (plain && chosen.none { it.isDirectory }) act(R.string.sync_share, Icons.Filled.Share, "share") { SharedFiles.share(context, chosen.map { it.file }) }
                }
                act(R.string.fm_properties, Icons.Filled.Info, "info") { state.dialog = ExplorerDialog.Properties(chosen) }
                if (real || chosen.any { it.trashId != null }) act(R.string.common_delete, Icons.Filled.Delete, "delete") { state.askDelete(chosen) }
                act(R.string.fm_select_all, Icons.Filled.SelectAll, "all", true) { state.selectAll(tab) }
                act(R.string.fm_done, Icons.Filled.Close, "done", true) { tab.clearSelection() }
            }
        }
    }
}

@Composable
internal fun ClipBar(state: ExplorerState, tab: PaneTab) {
    val clip = ExplorerState.clipboard ?: return
    if (tab.selecting) return
    val what = if (clip.items.size == 1) clip.items.first().name else pluralStringResource(R.plurals.fm_items, clip.items.size, clip.items.size)
    Bar(Modifier.testTag("files-clip")) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(if (clip.cut) Icons.Filled.ContentCut else Icons.Filled.ContentCopy, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
            Text(what, color = MaterialTheme.colorScheme.onBackground, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            PrimaryButton(stringResource(if (clip.cut) R.string.fx_move_here else R.string.fx_copy_here), enabled = tab.dir != null, compact = true, icon = Icons.Filled.ContentPaste) { state.paste(tab.dir) }
            HeaderIconButton(stringResource(R.string.common_cancel), Icons.Filled.Close, "clip-cancel", Modifier.size(36.dp)) { ExplorerState.clipboard = null }
        }
    }
}

/** The task that matters most right now, and a way to all of them. */
@Composable
internal fun TaskStrip(onAll: () -> Unit) {
    val context = LocalContext.current
    val tasks by FileTasks.tasks.collectAsState()
    val task = tasks.lastOrNull { it.state == TaskState.ASKING } ?: tasks.lastOrNull { !it.state.over } ?: tasks.lastOrNull() ?: return
    // Quick work is over before a bar for it could be read.
    var ready by remember(task.id) { mutableStateOf(false) }
    LaunchedEffect(task.id, task.state.over) {
        if (task.state.over) {
            ready = true
            if (task.state != TaskState.FAILED) {
                kotlinx.coroutines.delay(if (task.undo != null) 8000 else 2500)
                FileTasks.dismiss(task.id)
            }
        } else {
            kotlinx.coroutines.delay(400)
            ready = true
        }
    }
    if (!ready) return
    Bar(Modifier.testTag("files-task").clickable(role = Role.Button, onClick = onAll)) { TaskRow(task, tasks.count { !it.state.over }) { FileTasks.undo(context, task.id) } }
}

@Composable
private fun TaskRow(task: TaskView, active: Int, onUndo: () -> Unit) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            when (task.state) {
                TaskState.DONE -> Icon(Icons.Filled.CheckCircle, null, tint = pal.good, modifier = Modifier.size(18.dp))
                TaskState.FAILED -> Icon(Icons.Filled.ErrorOutline, null, tint = pal.error, modifier = Modifier.size(18.dp))
                else -> Unit
            }
            Column(Modifier.weight(1f)) {
                Text(TaskText.title(context, task), color = colors.onBackground, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val first = task.failures.firstOrNull()
                Text(if (task.state == TaskState.FAILED && first != null) File(first.path).name + ": " + stringResource(first.fault.text) else TaskText.progress(context, task),
                    color = colors.onSurfaceVariant, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (active > 1) Text("+" + (active - 1), color = pal.signal, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            val small = Modifier.size(36.dp)
            when {
                task.state == TaskState.PAUSED -> HeaderIconButton(stringResource(R.string.stores_dl_resume), Icons.Filled.PlayArrow, "task-resume-${task.id}", small) { FileTasks.resume(task.id) }
                task.state == TaskState.RUNNING -> HeaderIconButton(stringResource(R.string.stores_dl_pause), Icons.Filled.Pause, "task-pause-${task.id}", small) { FileTasks.pause(task.id) }
                task.state.over && task.undo != null -> SecondaryButton(stringResource(R.string.fx_undo), compact = true, onClick = onUndo)
            }
            if (task.state.over) HeaderIconButton(stringResource(R.string.common_close), Icons.Filled.Close, "task-close-${task.id}", small) { FileTasks.dismiss(task.id) }
            else HeaderIconButton(stringResource(R.string.common_cancel), Icons.Filled.Close, "task-cancel-${task.id}", small) { FileTasks.cancel(task.id) }
        }
        if (!task.state.over) {
            val line = Modifier.fillMaxWidth().clip(CircleShape)
            if (task.fraction >= 0) LinearProgressIndicator({ task.fraction }, line, color = pal.signal, trackColor = pal.line)
            else if (task.state == TaskState.RUNNING) LinearProgressIndicator(line, color = pal.signal, trackColor = pal.line)
        }
    }
}

@Composable
internal fun TaskList(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val tasks by FileTasks.tasks.collectAsState()
    if (tasks.isEmpty()) LaunchedEffect(Unit) { onDismiss() }
    OutlinedAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.fx_tasks_channel)) },
        text = {
            LazyColumn(Modifier.heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(tasks.asReversed(), key = { it.id }) { task ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        TaskRow(task, 0) { FileTasks.undo(context, task.id) }
                        task.failures.take(20).forEach { fault ->
                            Text(stringResource(fault.fault.text) + ": " + fault.path, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                        }
                        if (task.failures.size > 20) Text(pluralStringResource(R.plurals.fm_and_more, task.failures.size - 20, task.failures.size - 20), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                    }
                }
            }
        },
        confirmButton = { DialogButton(stringResource(R.string.common_close), onClick = onDismiss) },
        dismissButton = if (tasks.any { it.state.over }) ({ DialogButton(stringResource(R.string.stores_dl_clear)) { FileTasks.dismissFinished() } }) else null,
    )
}

private typealias File = java.io.File
