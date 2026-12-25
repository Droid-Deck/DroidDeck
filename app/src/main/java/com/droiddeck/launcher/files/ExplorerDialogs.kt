package com.droiddeck.launcher.files

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.ui.BrowseChip
import com.droiddeck.launcher.ui.DialogToggleRow
import com.droiddeck.launcher.ui.LocalPalette
import com.droiddeck.launcher.ui.controllerConfirm
import com.droiddeck.launcher.ui.focusGlide
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
internal fun DialogButton(text: String, enabled: Boolean = true, danger: Boolean = false, onClick: () -> Unit) {
    TextButton(onClick, Modifier.focusGlide(CircleShape).controllerConfirm(enabled, onClick), enabled) { Text(text, color = if (danger && enabled) LocalPalette.current.error else androidx.compose.ui.graphics.Color.Unspecified) }
}

@Composable
private fun FileDialog(title: String, onDismiss: () -> Unit, confirm: String, enabled: Boolean = true, danger: Boolean = false, onConfirm: () -> Unit, content: @Composable () -> Unit) =
    OutlinedAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, fontSize = 18.sp, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) { content() } },
        confirmButton = { DialogButton(confirm, enabled, danger, onConfirm) },
        dismissButton = { DialogButton(stringResource(R.string.common_cancel), onClick = onDismiss) },
    )

@Composable
private fun NameField(value: TextFieldValue, label: String, fault: FileFault?, password: Boolean = false, focus: Boolean = true, onDone: () -> Unit, onChange: (TextFieldValue) -> Unit) {
    val requester = remember { FocusRequester() }
    if (focus) LaunchedEffect(Unit) { runCatching { requester.requestFocus() } }
    OutlinedTextField(
        value, onChange, label = { Text(label) }, singleLine = true, isError = fault != null, supportingText = fault?.let { { Text(stringResource(it.text)) } },
        visualTransformation = if (password) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = if (password) KeyboardType.Password else KeyboardType.Text, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        modifier = Modifier.fillMaxWidth().focusRequester(requester).testTag("files-name"),
    )
}

/** Everything the explorer asks. One window shows these, whichever screen the question came from. */
@Composable
internal fun ExplorerDialogs(state: ExplorerState) {
    val context = LocalContext.current
    val tasks by FileTasks.tasks.collectAsState()
    tasks.firstOrNull { it.question != null }?.let { task ->
        when (val asked = task.question!!) {
            is TaskQuestion.Conflict -> ConflictDialog(task, asked)
            is TaskQuestion.Password -> PasswordDialog(asked.archive, asked.wrong, { FileTasks.cancel(task.id) }) { FileTasks.password(task.id, it) }
        }
        return
    }
    state.notice?.let { fault ->
        OutlinedAlertDialog(onDismissRequest = { state.notice = null }, text = { Text(stringResource(fault.text)) },
            confirmButton = { DialogButton(stringResource(R.string.common_ok)) { state.notice = null } })
        return
    }
    val close = { state.dialog = null }
    when (val dialog = state.dialog) {
        null -> Unit
        is ExplorerDialog.NewItem -> NewItemDialog(state, dialog, close)
        is ExplorerDialog.Rename -> RenameDialog(state, dialog.entry, close)
        is ExplorerDialog.RenameMany -> RenameManyDialog(state, dialog.entries, close)
        is ExplorerDialog.Delete -> DeleteDialog(state, dialog, close)
        is ExplorerDialog.Compress -> CompressDialog(state, dialog, close)
        is ExplorerDialog.Properties -> PropertiesDialog(state, dialog.entries, close)
        is ExplorerDialog.OpenWith -> OpenWithDialog(state, dialog.file, close)
        is ExplorerDialog.Dropped -> DroppedDialog(state, dialog, close)
        is ExplorerDialog.GoTo -> GoToDialog(state, dialog.from, dialog.tab, close)
        is ExplorerDialog.Trashed -> TrashedDialog(state, dialog.entry, close)
        is ExplorerDialog.ArchivePassword -> PasswordDialog(dialog.file.name, dialog.wrong, close) { close(); state.unlock(dialog.file, it) }
        is ExplorerDialog.Share -> ShareDialog(dialog.dir, close)
        ExplorerDialog.Protected -> FileDialog(stringResource(R.string.fx_protected_title), close, stringResource(R.string.fx_protected_connect), onConfirm = { close(); connect(context) }) {
            Text(stringResource(R.string.fx_protected_text))
        }
        ExplorerDialog.EmptyTrash -> FileDialog(stringResource(R.string.fx_trash_empty_ask), close, stringResource(R.string.fx_delete_forever), danger = true, onConfirm = { close(); state.emptyTrash() }) {
            Text(stringResource(R.string.fm_cannot_undo))
        }
    }
}

private fun connect(context: Context) {
    ProtectedFiles.forget()
    com.droiddeck.launcher.core.WirelessAdbPairingService.start(context)
    com.droiddeck.launcher.PairingGuideActivity.start(context, null, false)
}

@Composable
private fun NewItemDialog(state: ExplorerState, dialog: ExplorerDialog.NewItem, close: () -> Unit) {
    var name by remember { mutableStateOf(TextFieldValue(if (dialog.folder) "" else ".txt")) }
    val fault = if (name.text.isBlank()) null else FileNames.problem(name.text, dialog.dir)
    val ok = name.text.isNotBlank() && fault == null
    val make = {
        if (ok) {
            close()
            state.create(dialog.dir, name.text.trim(), dialog.folder) { state.tab.focusKey = it.path }
        }
    }
    FileDialog(stringResource(if (dialog.folder) R.string.fm_new_folder else R.string.fx_new_file), close, stringResource(R.string.fm_create), ok, onConfirm = make) {
        NameField(name, stringResource(if (dialog.folder) R.string.fm_folder_name else R.string.fm_new_name), fault, onDone = make) { name = it }
    }
}

@Composable
private fun RenameDialog(state: ExplorerState, entry: FileEntry, close: () -> Unit) {
    val stem = FileNames.split(entry.name, entry.isDirectory).first
    // The part before the extension is selected, since that is nearly always what changes.
    var name by remember(entry.key) { mutableStateOf(TextFieldValue(entry.name, TextRange(0, stem.length))) }
    val fault = if (name.text.isBlank()) null else FileNames.problem(name.text, entry.file.parentFile)
    val ok = name.text.isNotBlank() && fault == null && name.text != entry.name
    val rename = {
        if (ok) {
            close()
            state.rename(listOf(entry.file to File(entry.file.parentFile, name.text)))
        }
    }
    FileDialog(stringResource(R.string.fm_rename), close, stringResource(R.string.fm_rename), ok, onConfirm = rename) {
        NameField(name, stringResource(R.string.fm_new_name), fault, onDone = rename) { name = it }
    }
}

internal object BatchNames {
    /** In a pattern, * stands for the old name and # for a counter as wide as there are #s. */
    fun pattern(names: List<Pair<String, Boolean>>, pattern: String, start: Int): List<String> = names.mapIndexed { i, (name, folder) ->
        val (stem, end) = FileNames.split(name, folder)
        val counted = Regex("#+").replace(pattern) { (start + i).toString().padStart(it.value.length, '0') }
        counted.replace("*", stem) + end
    }

    fun replace(names: List<Pair<String, Boolean>>, find: String, with: String): List<String> = names.map { (name, folder) ->
        val (stem, end) = FileNames.split(name, folder)
        if (find.isEmpty()) name else stem.replace(find, with, ignoreCase = true) + end
    }

    fun clash(names: List<String>): Boolean = names.map { it.lowercase() }.toSet().size != names.size
}

@Composable
private fun RenameManyDialog(state: ExplorerState, entries: List<FileEntry>, close: () -> Unit) {
    var replacing by remember { mutableStateOf(false) }
    var pattern by remember { mutableStateOf(TextFieldValue("* ##", TextRange(4))) }
    var find by remember { mutableStateOf(TextFieldValue()) }
    var with by remember { mutableStateOf(TextFieldValue()) }
    val old = remember(entries) { entries.map { it.name to it.isDirectory } }
    val new = if (replacing) BatchNames.replace(old, find.text, with.text) else BatchNames.pattern(old, pattern.text, 1)
    val fault = new.zip(entries).firstNotNullOfOrNull { (name, entry) -> FileNames.problem(name, entry.file.parentFile) } ?: FileFault.EXISTS.takeIf { BatchNames.clash(new.zip(entries) { name, entry -> File(entry.file.parentFile, name).path }) }
    val ok = fault == null && new != entries.map { it.name }
    val rename = {
        if (ok) {
            close()
            state.rename(entries.map { it.file }.zip(new) { file, name -> file to File(file.parentFile, name) })
        }
    }
    FileDialog(pluralStringResource(R.plurals.fx_rename_many, entries.size, entries.size), close, stringResource(R.string.fm_rename), ok, onConfirm = rename) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BrowseChip(stringResource(R.string.fx_rename_pattern), !replacing) { replacing = false }
            BrowseChip(stringResource(R.string.fx_rename_replace), replacing) { replacing = true }
        }
        if (replacing) {
            NameField(find, stringResource(R.string.fm_edit_find), null, onDone = rename) { find = it }
            NameField(with, stringResource(R.string.fm_edit_replace), fault, focus = false, onDone = rename) { with = it }
        } else {
            NameField(pattern, stringResource(R.string.fm_new_name), fault, onDone = rename) { pattern = it }
            Text(stringResource(R.string.fx_rename_hint), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        }
        new.take(4).forEachIndexed { i, name -> Text(entries[i].name + "  →  " + name, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        if (new.size > 4) Text(pluralStringResource(R.plurals.fm_and_more, new.size - 4, new.size - 4), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
    }
}

@Composable
private fun DeleteDialog(state: ExplorerState, dialog: ExplorerDialog.Delete, close: () -> Unit) {
    val all = dialog.entries
    val title = if (all.size == 1) stringResource(R.string.fm_delete_text, all.first().name) else pluralStringResource(R.plurals.fm_delete_items_title, all.size, all.size)
    FileDialog(title, close, stringResource(R.string.fx_delete_forever), danger = true, onConfirm = { close(); state.delete(all, dialog.forever) }) {
        Text(stringResource(R.string.fm_cannot_undo))
        if (all.size > 1) all.take(5).forEach { Text("• " + it.name, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        if (all.size > 5) Text(pluralStringResource(R.plurals.fm_and_more, all.size - 5, all.size - 5), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CompressDialog(state: ExplorerState, dialog: ExplorerDialog.Compress, close: () -> Unit) {
    val first = dialog.entries.first()
    val start = if (dialog.entries.size == 1) FileNames.split(first.name, first.isDirectory).first else dialog.dir.name.ifBlank { "Archive" }
    var name by remember { mutableStateOf(TextFieldValue(start, TextRange(0, start.length))) }
    var format by remember { mutableStateOf(PackFormat.ZIP) }
    var level by remember { mutableStateOf(PackLevel.NORMAL) }
    var password by remember { mutableStateOf(TextFieldValue()) }
    val fault = if (name.text.isBlank()) null else FileNames.problem(name.text + "." + format.suffix, dialog.dir)
    val ok = name.text.isNotBlank() && fault == null
    val pack = {
        if (ok) {
            close()
            state.compress(dialog.entries, File(dialog.dir, name.text.trim() + "." + format.suffix), format, level, password.text.takeIf { it.isNotEmpty() && format.passwords })
        }
    }
    FileDialog(stringResource(R.string.fx_compress), close, stringResource(R.string.fm_create), ok, onConfirm = pack) {
        NameField(name, stringResource(R.string.fm_new_name), fault, focus = false, onDone = pack) { name = it }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            PackFormat.entries.forEach { one -> BrowseChip(one.suffix, one == format) { format = one } }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            PackLevel.entries.forEach { one ->
                BrowseChip(stringResource(when (one) {
                    PackLevel.STORE -> R.string.fx_level_store
                    PackLevel.FAST -> R.string.fx_level_fast
                    PackLevel.NORMAL -> R.string.fx_level_normal
                    PackLevel.BEST -> R.string.fx_level_best
                }), one == level) { level = one }
            }
        }
        if (format.passwords) NameField(password, stringResource(R.string.fx_password_optional), null, password = true, focus = false, onDone = pack) { password = it }
    }
}

@Composable
private fun PasswordDialog(archive: String, wrong: Boolean, onCancel: () -> Unit, onPassword: (String) -> Unit) {
    var password by remember(archive, wrong) { mutableStateOf(TextFieldValue()) }
    val go = { if (password.text.isNotEmpty()) onPassword(password.text) }
    FileDialog(archive, onCancel, stringResource(R.string.common_ok), password.text.isNotEmpty(), onConfirm = go) {
        NameField(password, stringResource(R.string.fx_password), if (wrong) FileFault.PASSWORD else null, password = true, onDone = go) { password = it }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConflictDialog(task: TaskView, asked: TaskQuestion.Conflict) {
    val context = LocalContext.current
    var all by remember(task.id) { mutableStateOf(false) }
    val answer = { choice: ConflictChoice -> FileTasks.resolve(task.id, choice, all) }
    OutlinedAlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(R.string.fm_already_exists, asked.name), fontSize = 18.sp, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(asked.folder.path, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                fun facts(size: Long, date: Long) = listOfNotNull(if (size > 0) FileOps.formatBytes(context, size) else null, if (date > 0) formatFileDate(date) else null).joinToString("  ·  ")
                Fact(stringResource(R.string.fx_conflict_new), facts(asked.newSize, asked.newDate))
                Fact(stringResource(R.string.fx_conflict_old), facts(asked.oldSize, asked.oldDate))
                DialogToggleRow(stringResource(R.string.fm_conflict_apply_all), all) { all = it }
            }
        },
        confirmButton = {
            FlowRow(horizontalArrangement = Arrangement.End) {
                DialogButton(stringResource(R.string.common_cancel)) { FileTasks.cancel(task.id) }
                DialogButton(stringResource(R.string.fm_conflict_skip)) { answer(ConflictChoice.SKIP) }
                DialogButton(stringResource(R.string.fm_conflict_keep_both)) { answer(ConflictChoice.KEEP_BOTH) }
                if (asked.replaceable) {
                    DialogButton(stringResource(R.string.fx_conflict_newer)) { answer(ConflictChoice.NEWER) }
                    DialogButton(stringResource(R.string.fm_conflict_overwrite), danger = true) { answer(ConflictChoice.OVERWRITE) }
                }
            }
        },
    )
}

@Composable
private fun DroppedDialog(state: ExplorerState, dialog: ExplorerDialog.Dropped, close: () -> Unit) {
    val all = dialog.entries
    val what = if (all.size == 1) all.first().name else pluralStringResource(R.plurals.fm_items, all.size, all.size)
    OutlinedAlertDialog(
        onDismissRequest = close,
        title = { Text(what, fontSize = 18.sp, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = { Text(dialog.dest.path, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp) },
        confirmButton = {
            DialogButton(stringResource(R.string.fx_copy_here)) { close(); state.send(all, dialog.dest, false) }
            if (all.none { it.inner != null }) DialogButton(stringResource(R.string.fx_move_here)) { close(); state.send(all, dialog.dest, true) }
        },
        dismissButton = { DialogButton(stringResource(R.string.common_cancel), onClick = close) },
    )
}

@Composable
private fun GoToDialog(state: ExplorerState, from: String, tab: PaneTab, close: () -> Unit) {
    var path by remember { mutableStateOf(TextFieldValue(from, TextRange(from.length))) }
    var fault by remember { mutableStateOf<FileFault?>(null) }
    val go = {
        val file = oneName(File(path.text.trim()))
        when {
            file.isDirectory || ProtectedFiles.covers(file) -> { close(); state.go(Place.Folder(file), tab) }
            file.isFile -> { close(); file.parentFile?.let { state.go(Place.Folder(it), tab); tab.focusKey = file.path } }
            else -> fault = FileFault.MISSING
        }
        Unit
    }
    FileDialog(stringResource(R.string.fx_go_to), close, stringResource(R.string.fm_edit_open), path.text.startsWith("/"), onConfirm = go) {
        NameField(path, stringResource(R.string.fm_prop_location), fault, onDone = go) { path = it; fault = null }
    }
}

@Composable
private fun TrashedDialog(state: ExplorerState, entry: FileEntry, close: () -> Unit) = OutlinedAlertDialog(
    onDismissRequest = close,
    title = { Text(entry.name, fontSize = 18.sp, maxLines = 2, overflow = TextOverflow.Ellipsis) },
    text = {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Fact(stringResource(R.string.fm_prop_location), entry.origin?.parent.orEmpty())
            Fact(stringResource(R.string.fx_deleted_on), formatFileDate(entry.modified))
        }
    },
    confirmButton = { DialogButton(stringResource(R.string.common_restore)) { close(); state.restore(listOf(entry)) } },
    dismissButton = {
        DialogButton(stringResource(R.string.fx_delete_forever), danger = true) { state.dialog = ExplorerDialog.Delete(listOf(entry), true) }
        DialogButton(stringResource(R.string.common_cancel), onClick = close)
    },
)

@Composable
private fun OpenWithDialog(state: ExplorerState, file: File, close: () -> Unit) {
    val context = LocalContext.current
    val kind = FileKinds.of(file.name)
    val run = { block: () -> Unit -> close(); block() }
    OutlinedAlertDialog(
        onDismissRequest = close,
        title = { Text(file.name, fontSize = 18.sp, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                val addGame = state.onAddGame
                if (addGame != null && kind == FileKind.WINDOWS_APP) Choice(R.string.fx_add_game, Icons.Filled.SportsEsports) { run { addGame(file) } }
                Choice(R.string.fx_open_app, Icons.AutoMirrored.Filled.OpenInNew) { run { SharedFiles.view(context, file, choose = true) } }
                Choice(R.string.fx_open_text, Icons.Filled.Description) { run { state.viewer = Viewer.Text(file) } }
                if (kind == FileKind.IMAGE || kind == FileKind.OTHER) Choice(R.string.fx_open_image, Icons.Filled.Image) { run { state.viewer = Viewer.Images(listOf(file), 0) } }
                if (kind == FileKind.VIDEO || kind == FileKind.AUDIO || kind == FileKind.OTHER) Choice(R.string.fx_open_media, Icons.Filled.PlayArrow) { run { state.viewer = Viewer.Media(listOf(file), 0) } }
                Choice(R.string.fx_open_hex, Icons.Filled.Code) { run { state.viewer = Viewer.Hex(file) } }
            }
        },
        confirmButton = { DialogButton(stringResource(R.string.common_cancel), onClick = close) },
    )
}

@Composable
private fun Choice(label: Int, icon: ImageVector, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().focusGlide().clip(androidx.compose.foundation.shape.RoundedCornerShape(12.dp)).clickable(role = Role.Button, onClick = onClick).controllerConfirm(onClick = onClick).padding(12.dp),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
) {
    Icon(icon, null, tint = LocalPalette.current.primary, modifier = Modifier.size(22.dp))
    Text(stringResource(label), color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp)
}

@Composable
private fun Fact(label: String, value: String, mono: Boolean = false, onClick: (() -> Unit)? = null) = Row(
    Modifier.fillMaxWidth().then(if (onClick != null) Modifier.focusGlide().clickable(onClick = onClick).controllerConfirm(onClick = onClick) else Modifier).padding(vertical = 2.dp),
) {
    Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp, modifier = Modifier.width(96.dp))
    Text(value, color = MaterialTheme.colorScheme.onSurface, fontSize = 12.sp, fontFamily = if (mono) FontFamily.Monospace else null, modifier = Modifier.weight(1f))
}

@Composable
private fun PropertiesDialog(state: ExplorerState, entries: List<FileEntry>, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val one = entries.singleOrNull()
    var size by remember { mutableStateOf<Pair<Long, Int>?>(null) }
    var facts by remember { mutableStateOf<FileFacts?>(null) }
    var attrs by remember { mutableStateOf<FileAttrState?>(null) }
    var sums by remember { mutableStateOf<Map<String, String>?>(null) }
    var summing by remember { mutableStateOf(false) }
    var expected by remember { mutableStateOf(TextFieldValue()) }
    val onDisk = entries.all { it.inner == null && !ProtectedFiles.covers(it.file) }
    LaunchedEffect(entries) {
        val job = coroutineContext[kotlinx.coroutines.Job]
        withContext(Dispatchers.IO) {
            if (onDisk && one != null) {
                facts = FileFacts.read(one.file)
                attrs = readFileAttrs(one.file)
            }
            size = if (onDisk) runCatching { FileFacts.weigh(entries.map { it.file }) { job?.isActive == false } }.getOrNull() else entries.sumOf { it.size } to entries.size
        }
    }
    fun change(work: () -> Boolean) {
        scope.launch {
            if (withContext(Dispatchers.IO) { work() }) FileTasks.touched() else state.notice = FileFault.NO_ACCESS
            one?.let { attrs = withContext(Dispatchers.IO) { readFileAttrs(it.file) }; facts = withContext(Dispatchers.IO) { FileFacts.read(it.file) } }
        }
    }
    OutlinedAlertDialog(
        onDismissRequest = close,
        title = { Text(one?.name ?: pluralStringResource(R.plurals.fm_items, entries.size, entries.size), fontSize = 18.sp, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val path = one?.file?.path ?: entries.first().file.parent.orEmpty()
                Fact(stringResource(R.string.fm_prop_location), path + if (one?.inner != null) FileEntry.ARCHIVE_MARK + one.inner else "") { copyText(context, path) }
                if (one != null) Fact(stringResource(R.string.fm_prop_type), if (one.isDirectory) stringResource(R.string.fm_type_folder) else if (one.extension.isEmpty()) stringResource(R.string.fm_type_file) else stringResource(R.string.fm_type_ext_file, one.extension.uppercase()))
                val known = size
                Fact(stringResource(R.string.fm_prop_size), if (known == null) "…" else FileOps.formatBytes(context, known.first) + if (one?.isDirectory == false) "" else "  ·  " + pluralStringResource(R.plurals.fm_items, known.second, known.second))
                if (one != null && one.modified > 0) Fact(stringResource(R.string.fm_prop_modified), formatFileDate(one.modified))
                if (one?.link != null) Fact(stringResource(R.string.fx_link), one.link)
                facts?.let {
                    if (it.mode.isNotEmpty()) Fact(stringResource(R.string.fx_permissions), it.mode, mono = true)
                    if (it.owner.isNotEmpty()) Fact(stringResource(R.string.fx_owner), it.owner, mono = true)
                }
                if (onDisk && one != null) {
                    val now = attrs
                    if (now != null) {
                        DialogToggleRow(stringResource(R.string.fm_read_only), now.readOnly) { on -> change { setReadOnly(one.file, on) } }
                        if (now.hiddenSupported) DialogToggleRow(stringResource(R.string.fm_hidden), now.hidden) { on -> change { setHidden(one.file, on) } }
                        // Shared storage gives every file the same mode, so there is nothing to switch there.
                        if (!one.isDirectory && !one.file.path.startsWith("/storage/")) DialogToggleRow(stringResource(R.string.fx_executable), facts?.executable == true) { on -> change { one.file.setExecutable(on, false) } }
                    }
                    if (!one.isDirectory) {
                        val made = sums
                        if (made == null) DialogButton(stringResource(if (summing) R.string.common_working else R.string.fx_checksums), enabled = !summing) {
                            summing = true
                            scope.launch {
                                sums = withContext(Dispatchers.IO) { runCatching { FileFacts.checksums(one.file) { !isActiveNow(coroutineContext) } }.getOrDefault(emptyMap()) }
                                summing = false
                            }
                        } else {
                            made.forEach { (name, sum) -> Fact(name, sum, mono = true) { copyText(context, sum) } }
                            OutlinedTextField(expected, { expected = it }, label = { Text(stringResource(R.string.fx_checksum_compare)) }, singleLine = true, modifier = Modifier.fillMaxWidth().focusGlide())
                            val wanted = expected.text.trim()
                            if (wanted.isNotEmpty()) {
                                val same = made.values.any { it.equals(wanted, ignoreCase = true) }
                                Text(stringResource(if (same) R.string.fx_checksum_same else R.string.fx_checksum_differs), color = if (same) LocalPalette.current.good else LocalPalette.current.error, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { DialogButton(stringResource(R.string.fm_done), onClick = close) },
    )
}

private fun isActiveNow(context: kotlin.coroutines.CoroutineContext) = context[kotlinx.coroutines.Job]?.isActive != false

internal fun copyText(context: Context, text: String) {
    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(null, text))
}
