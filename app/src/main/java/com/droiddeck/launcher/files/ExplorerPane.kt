package com.droiddeck.launcher.files

import android.content.ClipData
import android.content.ClipDescription
import android.view.KeyEvent
import android.view.View
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.draganddrop.dragAndDropSource
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.DragAndDropTransferData
import androidx.compose.ui.draganddrop.toAndroidDragEvent
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.droiddeck.launcher.R
import com.droiddeck.launcher.ui.LocalPalette
import com.droiddeck.launcher.ui.SecondaryButton
import com.droiddeck.launcher.ui.controllerConfirm
import com.droiddeck.launcher.ui.glideBorder
import com.droiddeck.launcher.ui.rememberHot
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.text.DateFormat
import java.util.Date

private const val DRAG_LABEL = "DroidDeck files"

/** The contents of one side: its folder, or why that cannot be shown. */
@Composable
internal fun PaneView(state: ExplorerState, side: PaneSide, modifier: Modifier = Modifier, touchOnly: Boolean = false) {
    val tab = side.tab
    val index = state.sides.indexOf(side)
    var over by remember { mutableStateOf(false) }
    val pal = LocalPalette.current
    Column(modifier) {
        if (tab.partial) AccessRow(state)
        if (tab.found != null && tab.unread.isNotEmpty()) UnreadRow(state, tab)
        Box(
            Modifier.weight(1f).fillMaxWidth().testTag("files-pane-$index")
                .onFocusChanged { if (it.hasFocus) state.active = index }
                .pointerInput(index) { awaitEachGesture { awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial); state.active = index } }
                .fileDrop(state, tab.dir.takeIf { state.pick == null }) { over = it }
                .then(if (over) Modifier.border(2.dp, pal.signal, RoundedCornerShape(12.dp)) else Modifier),
        ) {
            val shown = tab.shown
            when {
                shown.isNotEmpty() -> if (state.gridView) PaneGrid(state, tab, shown, touchOnly) else PaneList(state, tab, shown, touchOnly)
                tab.loading -> LaunchedLoader(Modifier.align(Alignment.Center))
                else -> PaneMessage(state, tab, Modifier.align(Alignment.Center))
            }
            if (tab.searchJob?.isActive == true && tab.found != null) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp), color = pal.signal, trackColor = Color.Transparent)
        }
    }
}

@Composable
private fun AccessRow(state: ExplorerState) = Row(
    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp).testTag("files-access"),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
) {
    Text(stringResource(R.string.fx_needs_all_files), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp, modifier = Modifier.weight(1f))
    SecondaryButton(stringResource(R.string.upd_open_settings), compact = true) { AllFilesAccess.open(state.context) }
}

/** Names the folders a search had to leave out. */
@Composable
private fun UnreadRow(state: ExplorerState, tab: PaneTab) = Row(
    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp).testTag("files-unread"),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
) {
    val names = tab.unread.joinToString(", ") { it.path.removePrefix(tab.dir?.path.orEmpty()).trimStart('/').ifEmpty { it.name } }
    Text(stringResource(R.string.fx_fault_access) + ": " + names, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
    if (tab.unread.any(ProtectedFiles::covers)) SecondaryButton(stringResource(R.string.fx_protected_connect), compact = true) { state.dialog = ExplorerDialog.Protected }
}

/** Only appears once a folder has taken long enough to notice. */
@Composable
private fun LaunchedLoader(modifier: Modifier) {
    var slow by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(300)
        slow = true
    }
    if (slow) CircularProgressIndicator(modifier.size(28.dp), color = LocalPalette.current.signal, strokeWidth = 3.dp)
}

@Composable
private fun PaneMessage(state: ExplorerState, tab: PaneTab, modifier: Modifier) {
    val problem = tab.problem
    val text = when {
        tab.query.isNotBlank() && problem == null -> R.string.fx_no_matches
        problem == null -> if (tab.place == Place.Trash) R.string.fx_trash_empty else R.string.fm_empty_directory
        else -> when (problem) {
            ReadProblem.NEEDS_ALL_FILES -> R.string.fx_needs_all_files
            ReadProblem.PROTECTED -> R.string.fx_protected
            ReadProblem.UNREADABLE -> R.string.fx_fault_access
            ReadProblem.MISSING -> R.string.fx_fault_missing
            ReadProblem.NEEDS_LINUX -> R.string.fx_fault_linux
            ReadProblem.NEEDS_PASSWORD, ReadProblem.WRONG_PASSWORD -> R.string.fx_archive_locked
            ReadProblem.DAMAGED -> R.string.fx_fault_damaged
            ReadProblem.UNSUPPORTED -> R.string.fx_fault_unsupported
        }
    }
    Column(modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(text), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp, textAlign = TextAlign.Center)
        when (problem) {
            ReadProblem.NEEDS_ALL_FILES -> SecondaryButton(stringResource(R.string.upd_open_settings), compact = true) { AllFilesAccess.open(state.context) }
            ReadProblem.PROTECTED -> SecondaryButton(stringResource(R.string.fx_protected_connect), compact = true) { state.dialog = ExplorerDialog.Protected }
            ReadProblem.NEEDS_PASSWORD, ReadProblem.WRONG_PASSWORD -> SecondaryButton(stringResource(R.string.fx_enter_password), compact = true) {
                (tab.place as? Place.Archive)?.let { state.dialog = ExplorerDialog.ArchivePassword(it.file, problem == ReadProblem.WRONG_PASSWORD) }
            }
            else -> Unit
        }
    }
}

@Composable
private fun PaneList(state: ExplorerState, tab: PaneTab, shown: List<FileEntry>, touchOnly: Boolean) {
    LandFocus(tab, shown) { tab.list.scrollToItem(it) }
    val biggest = remember(shown, tab.sizes, state.folderSizes) { if (state.folderSizes) shown.maxOf { tab.sizes[it.key] ?: it.size }.coerceAtLeast(1) else 0L }
    LazyColumn(state = tab.list, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 4.dp)) {
        items(shown, key = { it.key }, contentType = { "row" }) { entry ->
            EntryFrame(state, tab, entry, touchOnly, Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 1.dp)) { menu -> EntryRow(state, tab, entry, biggest, menu) }
        }
    }
}

@Composable
private fun PaneGrid(state: ExplorerState, tab: PaneTab, shown: List<FileEntry>, touchOnly: Boolean) {
    LandFocus(tab, shown) { tab.grid.scrollToItem(it) }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(if (state.compact) 88.dp else 112.dp), state = tab.grid, modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(6.dp),
    ) {
        items(shown, key = { it.key }, contentType = { "tile" }) { entry ->
            EntryFrame(state, tab, entry, touchOnly, Modifier.padding(3.dp)) { EntryTile(state, tab, entry) }
        }
    }
}

/** After going up, brings the folder just left back into view; the entry itself then takes the focus. */
@Composable
private fun LandFocus(tab: PaneTab, shown: List<FileEntry>, scroll: suspend (Int) -> Unit) {
    val target = tab.focusKey
    LaunchedEffect(target, tab.place, shown.size) {
        val at = if (target == null) -1 else shown.indexOfFirst { it.key == target }
        if (at > 3) scroll(at - 2)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun EntryFrame(
    state: ExplorerState, tab: PaneTab, entry: FileEntry, touchOnly: Boolean, modifier: Modifier,
    content: @Composable (openMenu: () -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val pal = LocalPalette.current
    val shape = RoundedCornerShape(10.dp)
    val src = remember { MutableInteractionSource() }
    val hot = rememberHot(src)
    val chosen = entry.key in tab.selected
    var menu by remember { mutableStateOf(false) }
    var over by remember { mutableStateOf(false) }
    val requester = remember { FocusRequester() }
    val keys = LocalWindowInfo.current
    val current by rememberUpdatedState(entry)
    val pickable = state.pick == null || entry.isDirectory || state.pick.accepts(entry.name)
    val cut = ExplorerState.clipboard?.let { it.cut && it.items.any { held -> held.key == entry.key } } == true
    if (tab.focusKey == entry.key) LaunchedEffect(Unit) {
        androidx.compose.runtime.withFrameNanos { }
        runCatching { requester.requestFocus() }
        tab.focusKey = null
    }
    val click: () -> Unit = {
        val held = keys.keyboardModifiers
        when {
            held.isCtrlPressed -> state.toggle(tab, entry)
            held.isShiftPressed && state.pick == null -> state.selectTo(tab, entry)
            tab.selecting -> state.toggle(tab, entry)
            else -> FileOpen.open(context, state, tab, entry)
        }
    }
    Box(modifier) {
        Box(
            Modifier.focusRequester(requester)
                .then(if (entry.isDirectory && entry.inner == null && entry.trashId == null && state.pick == null) Modifier.fileDrop(state, entry.file) { over = it } else Modifier)
                .onFocusChanged { if (it.isFocused) state.pointed = entry else if (state.pointed?.key == entry.key) state.pointed = null }
                .clip(shape)
                .background(if (chosen) pal.primary.copy(alpha = 0.18f) else if (over || hot) pal.signal.copy(alpha = 0.10f) else Color.Transparent)
                .glideBorder(hot || over, shape, pal.signal, if (chosen) pal.primary.copy(alpha = 0.6f) else Color.Transparent)
                .hoverable(src)
                .onPreviewKeyEvent { event ->
                    val key = event.nativeKeyEvent
                    val menuPress = key.keyCode == KeyEvent.KEYCODE_BUTTON_Y || key.keyCode == KeyEvent.KEYCODE_MENU
                    val mark = key.keyCode == KeyEvent.KEYCODE_BUTTON_X || key.keyCode == KeyEvent.KEYCODE_SPACE
                    if (!menuPress && !mark) return@onPreviewKeyEvent false
                    if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) {
                        if (menuPress) { if (state.pick == null) menu = true } else state.toggle(tab, entry)
                    }
                    true
                }
                .then(if (state.pick == null) Modifier.dragSource(state, tab) { current }.secondaryClick { menu = true } else Modifier)
                .combinedClickable(interactionSource = src, indication = androidx.compose.foundation.LocalIndication.current, role = Role.Button,
                    onLongClick = if (state.pick == null) ({ if (entry.key !in tab.selected) state.toggle(tab, entry) }) else null, onClick = click)
                .controllerConfirm(onClick = click)
                .semantics { selected = chosen }
                .alpha(if (cut || !pickable) 0.45f else if (entry.hidden) 0.7f else 1f)
                .testTag("file:" + entry.name),
        ) { content { menu = true } }
        if (menu) Box(Modifier.align(Alignment.BottomEnd)) { EntryMenu(state, tab, entry, touchOnly) { menu = false } }
    }
}

@Composable
private fun EntryRow(state: ExplorerState, tab: PaneTab, entry: FileEntry, biggest: Long, openMenu: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val icon = if (state.compact) 24.dp else 36.dp
    Row(
        Modifier.fillMaxWidth().padding(start = 8.dp, top = if (state.compact) 3.dp else 6.dp, bottom = if (state.compact) 3.dp else 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (tab.selecting) Mark(entry.key in tab.selected)
        EntryArt(entry, icon)
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(entry.name, color = colors.onBackground, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                EntryBadges(entry)
            }
            if (!state.compact) Text(entryDetail(tab, entry), color = colors.onSurfaceVariant, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (biggest > 0) {
                val size = tab.sizes[entry.key] ?: entry.size
                Box(Modifier.padding(top = 3.dp).fillMaxWidth().height(3.dp).clip(CircleShape).background(pal.line)) {
                    Box(Modifier.fillMaxWidth((size.toFloat() / biggest).coerceIn(0f, 1f)).height(3.dp).background(pal.signal))
                }
            }
        }
        if (state.compact) Text(entrySize(tab, entry), color = colors.onSurfaceVariant, fontSize = 12.sp, maxLines = 1)
        if (state.pick == null) Box(
            Modifier.size(width = 40.dp, height = if (state.compact) 28.dp else 40.dp).clip(CircleShape).clickable(role = Role.Button, onClick = openMenu),
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.Filled.MoreVert, stringResource(R.string.fm_actions), tint = colors.onSurfaceVariant, modifier = Modifier.size(18.dp)) }
        else Spacer(Modifier.width(4.dp))
    }
}

@Composable
private fun EntryTile(state: ExplorerState, tab: PaneTab, entry: FileEntry) {
    val colors = MaterialTheme.colorScheme
    Box {
        Column(Modifier.fillMaxWidth().padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(5.dp)) {
            EntryArt(entry, if (state.compact) 44.dp else 64.dp)
            Text(entry.note ?: entry.name, color = colors.onBackground, fontSize = 12.sp, lineHeight = 15.sp, minLines = 2, maxLines = 2, textAlign = TextAlign.Center, overflow = TextOverflow.Ellipsis)
            if (state.folderSizes) Text(entrySize(tab, entry), color = colors.onSurfaceVariant, fontSize = 11.sp, maxLines = 1)
        }
        Row(Modifier.align(Alignment.TopEnd).padding(6.dp)) { EntryBadges(entry) }
        if (tab.selecting) Box(Modifier.align(Alignment.TopStart).padding(6.dp)) { Mark(entry.key in tab.selected) }
    }
}

@Composable
private fun Mark(on: Boolean) = Icon(
    if (on) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked, null,
    tint = if (on) LocalPalette.current.primary else MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp),
)

@Composable
private fun EntryBadges(entry: FileEntry) {
    val tint = if (entry.broken) LocalPalette.current.error else MaterialTheme.colorScheme.onSurfaceVariant
    if (entry.link != null) Icon(Icons.Filled.Link, stringResource(R.string.fx_link), tint = tint, modifier = Modifier.size(14.dp))
    if (entry.encrypted) Icon(Icons.Filled.Lock, stringResource(R.string.fx_encrypted), tint = tint, modifier = Modifier.size(14.dp))
}

@Composable
private fun entrySize(tab: PaneTab, entry: FileEntry): String {
    val size = if (entry.isDirectory) tab.sizes[entry.key] ?: return "" else entry.size
    return FileOps.formatBytes(LocalContext.current, size)
}

private val dates: DateFormat by lazy { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }

internal fun formatFileDate(time: Long): String = synchronized(dates) { dates.format(Date(time)) }

@Composable
private fun entryDetail(tab: PaneTab, entry: FileEntry): String = buildList {
    entry.note?.let(::add)
    entrySize(tab, entry).takeIf { it.isNotEmpty() }?.let(::add)
    val origin = entry.origin
    if (origin != null) origin.parent?.let(::add)
    else if (tab.found != null) entry.file.parent?.let { add(it.removePrefix(tab.dir?.path.orEmpty()).trimStart('/')) }
    if (entry.modified > 0) add(formatFileDate(entry.modified))
}.filter { it.isNotEmpty() }.joinToString("  ·  ")

@Composable
internal fun paneSummary(tab: PaneTab): String {
    val shown = tab.shown
    val chosen = if (tab.selecting) tab.chosen else emptyList()
    val count = if (chosen.isEmpty()) pluralStringResource(R.plurals.fm_items, shown.size, shown.size) else stringResource(R.string.fm_selected_count, chosen.size)
    val bytes = (chosen.ifEmpty { shown }).sumOf { if (it.isDirectory) tab.sizes[it.key] ?: 0L else it.size }
    return if (bytes > 0) count + "  ·  " + FileOps.formatBytes(LocalContext.current, bytes) else count
}

// Dragging

/** Moving after a long press picks files up, as does pulling them with a mouse. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Modifier.dragSource(state: ExplorerState, tab: PaneTab, entry: () -> FileEntry): Modifier {
    if (tab.place == Place.Trash) return this
    val context = LocalContext.current
    // Without a picture of its own, the modifier keeps drawing the row from a recording that new text of the same width does not renew.
    val picture = rememberGraphicsLayer()
    return drawWithContent {
        picture.record { this@drawWithContent.drawContent() }
        drawLayer(picture)
    }.dragAndDropSource(drawDragDecoration = { drawLayer(picture) }) {
        awaitEachGestureThen({ mouse ->
            val held = entry()
            val dragged = state.subject(tab, held)
            if (mouse || dragged.isNotEmpty()) {
                ExplorerState.dragged = dragged
                startTransfer(DragAndDropTransferData(dragClip(context, dragged), flags = View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_GLOBAL_URI_READ))
            }
        })
    }
}

private suspend fun androidx.compose.ui.input.pointer.PointerInputScope.awaitEachGestureThen(start: (mouse: Boolean) -> Unit) = awaitEachGesture {
    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
    if (down.type == PointerType.Mouse) {
        var moved = androidx.compose.ui.geometry.Offset.Zero
        while (true) {
            val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
            if (change.changedToUp() || !change.pressed) return@awaitEachGesture
            moved += change.positionChange()
            if (moved.getDistance() > viewConfiguration.touchSlop) break
        }
        start(true)
        return@awaitEachGesture
    }
    val ended = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
        while (true) {
            val change = awaitPointerEvent(PointerEventPass.Final).changes.firstOrNull { it.id == down.id } ?: return@withTimeoutOrNull true
            if (!change.pressed || (change.position - down.position).getDistance() > viewConfiguration.touchSlop) return@withTimeoutOrNull true
        }
        @Suppress("UNREACHABLE_CODE") true
    }
    if (ended != null) return@awaitEachGesture
    while (true) {
        val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
        if (!change.pressed) return@awaitEachGesture
        if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) break
    }
    start(false)
}

private fun Modifier.secondaryClick(onClick: () -> Unit): Modifier = pointerInput(Unit) {
    awaitEachGesture {
        val event = awaitPointerEvent(PointerEventPass.Initial)
        if (event.type == androidx.compose.ui.input.pointer.PointerEventType.Press && event.buttons.isSecondaryPressed) {
            event.changes.forEach { it.consume() }
            onClick()
        }
    }
}

private fun dragClip(context: android.content.Context, entries: List<FileEntry>): ClipData {
    val files = entries.filter { !it.isDirectory && it.inner == null && !ProtectedFiles.covers(it.file) }.map { it.file }
    if (files.isEmpty()) return ClipData(DRAG_LABEL, arrayOf(ClipDescription.MIMETYPE_TEXT_PLAIN), ClipData.Item(entries.joinToString("\n") { it.file.path }))
    val clip = SharedFiles.clip(context, files)
    return ClipData(DRAG_LABEL, Array(clip.description.mimeTypeCount) { clip.description.getMimeType(it) }, clip.getItemAt(0)).apply {
        for (i in 1 until clip.itemCount) addItem(clip.getItemAt(i))
    }
}

/** Takes files dropped from this explorer or from another app into [dest]. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun Modifier.fileDrop(state: ExplorerState, dest: File?, onOver: (Boolean) -> Unit): Modifier {
    if (dest == null) return this
    // A window on the second screen has no activity for its context, but lives by the one that opened it.
    val activity = LocalContext.current as? android.app.Activity ?: LocalLifecycleOwner.current as? android.app.Activity
    val over by rememberUpdatedState(onOver)
    val target = remember(state, dest) {
        object : DragAndDropTarget {
            override fun onEntered(event: DragAndDropEvent) = over(true)
            override fun onExited(event: DragAndDropEvent) = over(false)
            override fun onEnded(event: DragAndDropEvent) = over(false)
            override fun onDrop(event: DragAndDropEvent): Boolean {
                over(false)
                val drop = event.toAndroidDragEvent()
                if (drop.clipDescription?.label == DRAG_LABEL) return acceptOwn(state, dest)
                val clip = drop.clipData ?: return false
                activity?.requestDragAndDropPermissions(drop)
                val uris = (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
                state.receive(uris, dest)
                return uris.isNotEmpty()
            }
        }
    }
    return dragAndDropTarget(shouldStartDragAndDrop = { true }, target = target)
}

private fun acceptOwn(state: ExplorerState, dest: File): Boolean {
    val entries = ExplorerState.dragged.filter { it.inner != null || (it.file != dest && it.file.parentFile != dest && !isWithin(dest, it.file)) }
    ExplorerState.dragged = emptyList()
    if (entries.isEmpty()) return false
    state.dialog = ExplorerDialog.Dropped(entries, dest)
    return true
}
