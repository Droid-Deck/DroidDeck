package com.droiddeck.launcher.files

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.StatFs
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.automirrored.filled.NoteAdd
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.SortByAlpha
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Category
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Tab
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.VerticalSplit
import androidx.compose.material.icons.filled.ViewList
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.outlined.DataUsage
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.droiddeck.launcher.R
import com.droiddeck.launcher.ui.BrowseChip
import com.droiddeck.launcher.ui.DualScreenPanel
import com.droiddeck.launcher.ui.HeaderIconButton
import com.droiddeck.launcher.ui.LocalPalette
import com.droiddeck.launcher.ui.PrimaryButton
import com.droiddeck.launcher.ui.bumpers
import com.droiddeck.launcher.ui.controllerConfirm
import com.droiddeck.launcher.ui.focusGlide
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val WIDE = 640.dp

@Composable
internal fun ExplorerScreen(state: ExplorerState, modifier: Modifier = Modifier, inTab: Boolean = false, onExit: (() -> Unit)? = null) {
    BackHandler(enabled = state.canGoBack || onExit != null) { if (!state.back()) onExit?.invoke() }
    ReloadOnReturn(state)
    val viewer = state.viewer
    if (viewer != null) {
        ViewerScreen(viewer, state, modifier.fillMaxSize()) { state.viewer = null }
        ExplorerDialogs(state)
        return
    }
    var tasksOpen by remember { mutableStateOf(false) }
    val split = state.split && !state.secondShown
    val steps = split || state.side.tabs.size > 1
    val claim = { if (state.secondShown) state.active = 0 }
    BoxWithConstraints(modifier.fillMaxSize()
        .onPreviewKeyEvent { claim(); false }.pointerInput(state) { awaitEachGesture { awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial); claim() } }
        .onKeyEvent { shortcut(state, it.nativeKeyEvent) }.then(if (steps) Modifier.bumpers({ state.step(-1) }, { state.step(1) }) else Modifier)) {
        val wide = maxWidth >= WIDE
        val beside = maxWidth > maxHeight
        val sections = placeSections(state)
        Column(Modifier.fillMaxSize()) {
            Toolbar(state, wide, sections, inTab)
            Row(Modifier.weight(1f).fillMaxWidth()) {
                if (wide) PlacesRail(stringResource(R.string.fm_rail_title), sections)
                Panes(state, wide, beside, Modifier.weight(1f).fillMaxHeight())
            }
            SelectionBar(state, state.front)
            ClipBar(state, state.front)
            PickBar(state)
            ShareStrip { state.dialog = ExplorerDialog.Share(it) }
            TaskStrip { tasksOpen = true }
        }
        state.opening?.let { OpeningNote(it, Modifier.align(Alignment.Center)) }
    }
    if (tasksOpen) TaskList { tasksOpen = false }
    ExplorerDialogs(state)
}

/** Access granted in the system's settings, or files changed in another app, show on coming back. A card shows as soon as it is there or gone. */
@Composable
private fun ReloadOnReturn(state: ExplorerState) {
    val owner = LocalLifecycleOwner.current
    val app = LocalContext.current.applicationContext
    androidx.compose.runtime.DisposableEffect(app, state) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { state.returns++; state.refresh() }
        }
        val filter = IntentFilter(Intent.ACTION_MEDIA_MOUNTED).apply {
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
            addDataScheme("file")
        }
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED) else app.registerReceiver(receiver, filter)
        onDispose { app.unregisterReceiver(receiver) }
    }
    androidx.compose.runtime.DisposableEffect(owner, state) {
        var left = false
        val watcher = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) left = true
            if (event == Lifecycle.Event.ON_RESUME && left) { ProtectedFiles.forget(); state.returns++; state.refresh() }
        }
        owner.lifecycle.addObserver(watcher)
        onDispose { owner.lifecycle.removeObserver(watcher) }
    }
}

@Composable
private fun OpeningNote(name: String, modifier: Modifier) = Row(
    modifier.clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceVariant).padding(horizontal = 18.dp, vertical = 14.dp),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
) {
    CircularProgressIndicator(Modifier.size(20.dp), color = LocalPalette.current.signal, strokeWidth = 2.dp)
    Text(name, color = MaterialTheme.colorScheme.onBackground, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun Panes(state: ExplorerState, wide: Boolean, beside: Boolean, modifier: Modifier) {
    if (!state.split || state.secondShown) {
        PaneFrame(state, state.sides[0], crumbs = !wide, modifier)
        return
    }
    var share by remember { mutableFloatStateOf(0.5f) }
    BoxWithConstraints(modifier) {
        val length = with(androidx.compose.ui.platform.LocalDensity.current) { (if (beside) maxWidth else maxHeight).toPx() }
        val drag = rememberDraggableState { share = (share + it / length).coerceIn(0.2f, 0.8f) }
        val grip: @Composable () -> Unit = {
            Box(
                (if (beside) Modifier.fillMaxHeight().width(14.dp) else Modifier.fillMaxWidth().height(14.dp))
                    .draggable(drag, if (beside) Orientation.Horizontal else Orientation.Vertical),
                contentAlignment = Alignment.Center,
            ) { Box((if (beside) Modifier.size(3.dp, 44.dp) else Modifier.size(44.dp, 3.dp)).clip(CircleShape).background(LocalPalette.current.line2)) }
        }
        if (beside) Row(Modifier.fillMaxSize()) {
            PaneFrame(state, state.sides[0], true, Modifier.weight(share).fillMaxHeight())
            grip()
            PaneFrame(state, state.sides[1], true, Modifier.weight(1f - share).fillMaxHeight())
        } else Column(Modifier.fillMaxSize()) {
            PaneFrame(state, state.sides[0], true, Modifier.weight(share).fillMaxWidth())
            grip()
            PaneFrame(state, state.sides[1], true, Modifier.weight(1f - share).fillMaxWidth())
        }
    }
}

@Composable
internal fun PaneFrame(state: ExplorerState, side: PaneSide, crumbs: Boolean, modifier: Modifier = Modifier, touchOnly: Boolean = false) {
    val current = state.side === side
    val tab = side.tab
    Column(modifier.padding(horizontal = 4.dp)) {
        if (side.tabs.size > 1) TabRow(state, side)
        if (crumbs) Crumbs(state, tab, state.split && current, Modifier.fillMaxWidth())
        if (tab.searching) FilterRow(state, tab)
        PaneView(state, side, Modifier.weight(1f).fillMaxWidth(), touchOnly)
        FootLine(state, tab)
    }
}

@Composable
private fun FootLine(state: ExplorerState, tab: PaneTab) {
    val context = LocalContext.current
    val changes by FileTasks.changes.collectAsState()
    val free by produceState<Long?>(null, tab.root, changes, state.returns) { value = withContext(Dispatchers.IO) { runCatching { StatFs(tab.root.path).availableBytes }.getOrNull() } }
    Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 3.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        val color = MaterialTheme.colorScheme.onSurfaceVariant
        Text(paneSummary(tab), color = color, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        free?.let { Text(stringResource(R.string.fm_free_space, FileOps.formatBytes(context, it)), color = color, fontSize = 11.sp, maxLines = 1) }
    }
}

@Composable
private fun TabRow(state: ExplorerState, side: PaneSide) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        side.tabs.forEachIndexed { index, tab ->
            val on = index == side.index
            val shape = RoundedCornerShape(9.dp)
            Row(
                Modifier.clip(shape).background(if (on) colors.surfaceVariant else colors.surface).semantics { selected = on }.testTag("files-tab-$index")
                    .fileDrop(state, tab.dir) { },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val open = { state.showTab(side, index) }
                Text(placeLabel(state, tab.place, tab.root), color = if (on) colors.onBackground else colors.onSurfaceVariant, fontSize = 12.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.Medium, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.focusGlide(shape).clickable(role = Role.Tab, onClick = open).controllerConfirm(onClick = open).padding(horizontal = 10.dp, vertical = 7.dp).heightIn(min = 16.dp))
                if (on) Box(Modifier.size(28.dp).clip(CircleShape).focusGlide(CircleShape).clickable(role = Role.Button) { state.closeTab(side, index) }, contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.Close, stringResource(R.string.fx_close_tab), tint = colors.onSurfaceVariant, modifier = Modifier.size(14.dp))
                }
            }
        }
    }
}

@Composable
internal fun placeLabel(state: ExplorerState, place: Place, root: java.io.File): String = when (place) {
    is Place.Trash -> stringResource(R.string.fx_trash)
    is Place.Archive -> if (place.inner.isEmpty()) place.file.name else place.inner.substringAfterLast('/')
    is Place.Folder -> if (place.dir != root) place.dir.name else when {
        root.path == ExplorerState.INTERNAL -> stringResource(R.string.fm_drive_internal)
        root == com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(state.context) -> stringResource(R.string.fm_drive_linux)
        else -> remember(root) { StorageRoots.list(state.context).firstOrNull { it.dir == root }?.label } ?: root.name
    }
}

@Composable
internal fun Crumbs(state: ExplorerState, tab: PaneTab, marked: Boolean, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val steps = remember(tab.place, tab.root) { Place.trail(tab.place, tab.root) }
    val scroll = rememberScrollState()
    LaunchedEffect(steps, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
    Row(modifier.horizontalScroll(scroll).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        steps.forEachIndexed { index, step ->
            val last = index == steps.lastIndex
            if (index > 0) Icon(Icons.Filled.ChevronRight, null, tint = colors.onSurfaceVariant, modifier = Modifier.size(16.dp))
            val shape = RoundedCornerShape(8.dp)
            val open = { if (last) state.dialog = ExplorerDialog.GoTo((step as? Place.Folder)?.dir?.path ?: tab.root.path, tab) else state.go(step, tab, tab.root) }
            Text(
                placeLabel(state, step, tab.root), fontSize = 13.sp, maxLines = 1, fontWeight = if (last) FontWeight.Bold else FontWeight.Medium,
                color = if (last && marked) pal.signal else if (last) colors.onBackground else colors.onSurfaceVariant,
                modifier = Modifier.fileDrop(state, (step as? Place.Folder)?.dir) { }.focusGlide(shape).clip(shape).clickable(role = Role.Button, onClick = open).controllerConfirm(onClick = open).padding(horizontal = 6.dp, vertical = 8.dp),
            )
        }
    }
}

@Composable
private fun FilterRow(state: ExplorerState, tab: PaneTab) {
    val colors = MaterialTheme.colorScheme
    val focus = remember { FocusRequester() }
    LaunchedEffect(tab) { runCatching { focus.requestFocus() } }
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp).clip(RoundedCornerShape(12.dp)).background(colors.surface).padding(start = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(Icons.Filled.Search, null, tint = colors.onSurfaceVariant, modifier = Modifier.size(16.dp))
        Box(Modifier.weight(1f).padding(vertical = 10.dp)) {
            if (tab.query.isEmpty()) Text(stringResource(R.string.fm_filter_folder), color = colors.onSurfaceVariant, fontSize = 14.sp, maxLines = 1)
            BasicTextField(tab.query, { state.search(tab, it) }, Modifier.fillMaxWidth().focusRequester(focus).testTag("files-filter"), singleLine = true,
                textStyle = TextStyle(color = colors.onBackground, fontSize = 14.sp), cursorBrush = SolidColor(LocalPalette.current.signal))
        }
        if (tab.dir != null) BrowseChip(stringResource(R.string.fx_subfolders), tab.deep) { state.search(tab, tab.query, !tab.deep) }
        HeaderIconButton(stringResource(R.string.common_close), Icons.Filled.Close, "filter-close") { state.stopSearch(tab) }
    }
}

@Composable
private fun PickBar(state: ExplorerState) {
    val pick = state.pick ?: return
    if (!pick.folders && pick.all == null) return
    val dir = state.tab.dir
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), horizontalArrangement = Arrangement.End) {
        if (pick.folders) PrimaryButton(stringResource(R.string.fm_select_this_folder), enabled = dir != null, compact = true) { dir?.let(pick.onPick) }
        else PrimaryButton(pick.all.orEmpty(), enabled = dir != null, compact = true) { dir?.let { pick.onAll(it, state.options.showHidden) } }
    }
}

@Composable
private fun Toolbar(state: ExplorerState, wide: Boolean, sections: List<RailSection>, inTab: Boolean) {
    val tab = state.front
    val split = state.split && !state.secondShown
    val pick = state.pick
    val button = Modifier.size(40.dp)
    var places by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        if (!wide) Box {
            HeaderIconButton(stringResource(R.string.fm_rail_storage), Icons.Filled.Menu, "files-places", button) { places = true }
            if (places) PlacesMenu(sections) { places = false }
        }
        HeaderIconButton(stringResource(R.string.fm_back), Icons.AutoMirrored.Filled.ArrowBack, "files-back", button, state.canGoBack) { state.back() }
        HeaderIconButton(stringResource(R.string.fm_up_one_level), Icons.Filled.ArrowUpward, "files-up", button, Place.parent(tab.place, tab.root) != null) { state.up() }
        when {
            pick?.title != null -> Text(pick.title.trimEnd(' ', ':', '：'), color = MaterialTheme.colorScheme.onBackground, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(horizontal = 8.dp))
            wide && !split -> Crumbs(state, tab, false, Modifier.weight(1f))
            else -> Text(stringResource(R.string.fm_rail_title), color = MaterialTheme.colorScheme.onBackground, fontSize = if (inTab) 22.sp else 18.sp, fontWeight = FontWeight.Bold, maxLines = 1, modifier = Modifier.weight(1f).padding(horizontal = 8.dp))
        }
        HeaderIconButton(stringResource(R.string.fm_search), Icons.Filled.Search, "files-search", button) { if (tab.searching) state.stopSearch(tab) else tab.searching = true }
        MenuButton(R.string.fx_view, Icons.AutoMirrored.Filled.Sort, "files-view", button) { viewActions(state) }
        if (pick == null) HeaderIconButton(stringResource(R.string.fx_split), Icons.Filled.VerticalSplit, "files-split", button) {
            if (inTab && DualScreenPanel.available) state.showSecond(!state.secondWanted) else state.showSplit(!state.split)
        }
        MenuButton(R.string.rail_more, Icons.Filled.Add, "files-more", button) { moreActions(state) }
    }
    if (pick?.title != null && wide) Crumbs(state, tab, false, Modifier.fillMaxWidth())
}

@Composable
private fun MenuButton(label: Int, icon: ImageVector, key: String, modifier: Modifier, actions: () -> List<MenuEntry>) {
    var open by remember { mutableStateOf(false) }
    Box {
        HeaderIconButton(stringResource(label), icon, key, modifier) { open = true }
        if (open) ActionMenu(actions()) { open = false }
    }
}

internal fun viewActions(state: ExplorerState): List<MenuEntry> {
    val options = state.options
    fun sort(label: Int, icon: ImageVector, by: SortBy) = MenuEntry(label, icon, mark = if (options.sort != by) null else if (options.descending) "↓" else "↑") { state.sortBy(by) }
    return listOf(
        sort(R.string.fm_sort_name, Icons.Filled.SortByAlpha, SortBy.NAME), sort(R.string.fm_sort_date, Icons.Filled.Schedule, SortBy.DATE), sort(R.string.fm_prop_size, Icons.Filled.Storage, SortBy.SIZE), sort(R.string.fm_prop_type, Icons.Filled.Category, SortBy.TYPE),
        MenuEntry(R.string.fm_list_view, Icons.Filled.ViewList, divided = true, mark = if (!state.gridView) "✓" else null) { state.view(false, state.compact) },
        MenuEntry(R.string.fm_grid_view, Icons.Filled.GridView, mark = if (state.gridView) "✓" else null) { state.view(true, state.compact) },
        MenuEntry(R.string.fm_rows_compact, Icons.AutoMirrored.Filled.Sort, mark = if (state.compact) "✓" else null) { state.view(state.gridView, !state.compact) },
        MenuEntry(R.string.fx_folders_first, Icons.Outlined.Folder, divided = true, mark = if (options.foldersFirst) "✓" else null) { state.foldersFirst(!options.foldersFirst) },
        MenuEntry(R.string.fm_show_hidden, Icons.Filled.Visibility, mark = if (options.showHidden) "✓" else null) { state.showHidden(!options.showHidden) },
        MenuEntry(R.string.fx_folder_sizes, Icons.Outlined.DataUsage, mark = if (state.folderSizes) "✓" else null) { state.showFolderSizes(!state.folderSizes) },
    )
}

internal fun moreActions(state: ExplorerState): List<MenuEntry> = buildList {
    val dir = state.tab.dir
    if (dir != null) {
        add(MenuEntry(R.string.fm_new_folder, Icons.Filled.CreateNewFolder) { state.dialog = ExplorerDialog.NewItem(dir, true) })
        if (state.pick == null) add(MenuEntry(R.string.fx_new_file, Icons.AutoMirrored.Filled.NoteAdd) { state.dialog = ExplorerDialog.NewItem(dir, false) })
        val on = FavoritesStore.isFavorite(state.context, dir.absolutePath)
        add(MenuEntry(if (on) R.string.fm_favorite_remove else R.string.fm_favorite_add, if (on) Icons.Filled.Star else Icons.Filled.StarBorder) { state.toggleFavorite(dir) })
    }
    if (state.tab.place == Place.Trash) add(MenuEntry(R.string.fx_empty_trash, Icons.Filled.DeleteSweep, danger = true) { state.dialog = ExplorerDialog.EmptyTrash })
    if (state.pick == null) {
        add(MenuEntry(R.string.fm_select, Icons.Filled.Checklist, divided = true) { state.tab.selecting = true })
        add(MenuEntry(R.string.fx_new_tab, Icons.Filled.Tab) { state.newTab() })
        if (state.split || state.secondShown) add(MenuEntry(R.string.fx_swap_panes, Icons.Filled.SwapHoriz) { state.swapSides() })
    }
    if (state.pick == null && dir != null) add(MenuEntry(R.string.fx_share, Icons.Filled.Wifi) { state.dialog = ExplorerDialog.Share(dir) })
    add(MenuEntry(R.string.fx_go_to, Icons.AutoMirrored.Filled.DriveFileMove, divided = true) { state.dialog = ExplorerDialog.GoTo(dir?.path ?: state.tab.root.path, state.tab) })
    add(MenuEntry(R.string.stores_refresh, Icons.Filled.Refresh) { state.refresh() })
}

/** The keys a desktop file manager answers to. Text fields take their own first. */
private fun shortcut(state: ExplorerState, event: KeyEvent): Boolean {
    if (event.action != KeyEvent.ACTION_DOWN) return false
    val tab = state.tab
    val subject = if (tab.selected.isNotEmpty()) tab.chosen else listOfNotNull(state.pointed)
    val managing = state.pick == null
    if (event.isCtrlPressed) {
        when (event.keyCode) {
            KeyEvent.KEYCODE_C -> state.hold(subject, false)
            KeyEvent.KEYCODE_X -> if (managing) state.hold(subject, true)
            KeyEvent.KEYCODE_V -> state.paste()
            KeyEvent.KEYCODE_A -> if (managing) state.selectAll(tab)
            KeyEvent.KEYCODE_F -> tab.searching = true
            KeyEvent.KEYCODE_L -> state.dialog = ExplorerDialog.GoTo(tab.dir?.path ?: tab.root.path, tab)
            KeyEvent.KEYCODE_H -> state.showHidden(!state.options.showHidden)
            KeyEvent.KEYCODE_T -> if (managing) state.newTab()
            KeyEvent.KEYCODE_W -> state.closeTab(state.side, state.side.index)
            KeyEvent.KEYCODE_TAB -> state.step(if (event.isShiftPressed) -1 else 1)
            KeyEvent.KEYCODE_N -> if (event.isShiftPressed) tab.dir?.let { state.dialog = ExplorerDialog.NewItem(it, true) }
            KeyEvent.KEYCODE_Z -> FileTasks.tasks.value.lastOrNull { it.state.over && it.undo != null }?.let { FileTasks.undo(state.context, it.id) }
            else -> return false
        }
        return true
    }
    if (event.isAltPressed) {
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> state.back()
            KeyEvent.KEYCODE_DPAD_RIGHT -> state.forward()
            KeyEvent.KEYCODE_DPAD_UP -> state.up()
            else -> return false
        }
        return true
    }
    when (event.keyCode) {
        KeyEvent.KEYCODE_FORWARD_DEL -> if (managing && !tab.searching) state.askDelete(subject, forever = event.isShiftPressed)
        KeyEvent.KEYCODE_DEL -> if (tab.searching) return false else state.up()
        KeyEvent.KEYCODE_F2 -> if (managing && subject.isNotEmpty() && subject.all { it.isPlain }) state.dialog = if (subject.size == 1) ExplorerDialog.Rename(subject.first()) else ExplorerDialog.RenameMany(subject)
        KeyEvent.KEYCODE_F3 -> if (managing) state.showSplit(!state.split)
        KeyEvent.KEYCODE_F5 -> state.refresh()
        else -> return false
    }
    return true
}
