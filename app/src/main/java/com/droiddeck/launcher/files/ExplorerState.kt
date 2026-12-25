package com.droiddeck.launcher.files

import android.content.Context
import android.net.Uri
import android.os.FileObserver
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.droiddeck.launcher.ui.AgentPhotos
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CancellationException

private const val HISTORY_LIMIT = 50

internal fun canNavigateUp(currentDir: File, currentRoot: File): Boolean =
    currentDir != currentRoot && currentDir.parentFile?.exists() == true

// Back leaves after a drive hop instead of replaying a stack of hops one press at a time.
internal fun backExitsAtRootHop(currentDir: File, currentRoot: File, previous: Pair<File, File>): Boolean =
    currentDir == currentRoot && previous.first == previous.second

/** What someone came to choose. [all] offers the whole folder too, under that label. */
internal class PickRequest(
    val folders: Boolean, extensions: List<String>, val title: String?, types: List<String> = emptyList(),
    val all: String? = null, val onAll: (File, Boolean) -> Unit = { _, _ -> }, val forGames: Boolean = false, val onPick: (File) -> Unit,
) {
    private val endings = extensions.map { "." + it.lowercase() }

    private val families = types.takeUnless { "*/*" in it }.orEmpty().map { it.removeSuffix("*") }
    val onlyImages = !folders && (endings.isNotEmpty() && extensions.all { FileKinds.of("a.$it") == FileKind.IMAGE } || families.isNotEmpty() && families.all { it.startsWith("image/") })

    fun accepts(name: String): Boolean = (endings.isEmpty() || name.lowercase().let { lower -> endings.any { lower.endsWith(it) } }) &&
        (families.isEmpty() || FileKinds.mime(name).let { type -> families.any(type::startsWith) })

    /** A program needs what lies next to it, so one is not looked for inside archives. */
    private val opensArchives = !folders && extensions.none { FileKinds.of("a.$it") == FileKind.WINDOWS_APP }
    private fun leadsOn(entry: FileEntry) = opensArchives && entry.kind == FileKind.ARCHIVE && entry.inner == null && !ProtectedFiles.covers(entry.file)
    fun shows(entry: FileEntry): Boolean = entry.isDirectory || (!folders && accepts(entry.name)) || leadsOn(entry)
}

internal class PaneTab(place: Place, root: File, private val options: () -> ListOptions, private val pick: PickRequest?) {
    var place by mutableStateOf(place)
    var root by mutableStateOf(root)
    var read by mutableStateOf<List<FileEntry>>(emptyList())
    var problem by mutableStateOf<ReadProblem?>(null)
    /** Android leaves files out of this folder without saying so, until all-files access is on. */
    var partial by mutableStateOf(false)
    var loading by mutableStateOf(true)
    var searching by mutableStateOf(false)
    var query by mutableStateOf("")
    var deep by mutableStateOf(false)
    var found by mutableStateOf<List<FileEntry>?>(null)
    /** Folders the search could not look into. */
    var unread by mutableStateOf<List<File>>(emptyList())
    var selecting by mutableStateOf(false)
    var selected by mutableStateOf<Set<String>>(emptySet())
    var sizes by mutableStateOf<Map<String, Long>>(emptyMap())
    val back = mutableStateListOf<Pair<Place, File>>()
    val forward = mutableStateListOf<Pair<Place, File>>()
    val list = LazyListState()
    val grid = LazyGridState()
    var focusKey: String? = null
    internal var landing = false
    internal var loadJob: Job? = null
    internal var searchJob: Job? = null
    internal var sizeJob: Job? = null

    val shown: List<FileEntry> by derivedStateOf(::arranged)

    /** What [shown] holds, for the loader, which can finish before the state it was made in is applied. */
    internal fun arranged(): List<FileEntry> {
        val source = found ?: read
        val wanted = source.filter { (pick == null || pick.shows(it)) && (found != null || FileSearch.matches(it.name, query) || it.note?.let { note -> FileSearch.matches(note, query) } == true) }
        return if (this.place == Place.Trash) wanted else FileListing.arrange(wanted, options(), sizes)
    }
    val chosen: List<FileEntry> get() = shown.filter { it.key in selected }
    val dir: File? get() = (place as? Place.Folder)?.dir

    fun clearSelection() {
        selecting = false
        selected = emptySet()
    }
}

internal class PaneSide(first: PaneTab) {
    val tabs = mutableStateListOf(first)
    var index by mutableIntStateOf(0)
    val tab: PaneTab get() = tabs[index.coerceIn(0, tabs.lastIndex)]
}

internal class FileClip(val items: List<FileEntry>, val cut: Boolean)

internal sealed interface ExplorerDialog {
    data class NewItem(val dir: File, val folder: Boolean) : ExplorerDialog
    data class Rename(val entry: FileEntry) : ExplorerDialog
    data class RenameMany(val entries: List<FileEntry>) : ExplorerDialog
    data class Delete(val entries: List<FileEntry>, val forever: Boolean) : ExplorerDialog
    data class Compress(val entries: List<FileEntry>, val dir: File) : ExplorerDialog
    data class Properties(val entries: List<FileEntry>) : ExplorerDialog
    data class OpenWith(val file: File) : ExplorerDialog
    data class Dropped(val entries: List<FileEntry>, val dest: File) : ExplorerDialog
    data class GoTo(val from: String, val tab: PaneTab) : ExplorerDialog
    data class Trashed(val entry: FileEntry) : ExplorerDialog
    data class ArchivePassword(val file: File, val wrong: Boolean) : ExplorerDialog
    data class Share(val dir: File) : ExplorerDialog
    data object Protected : ExplorerDialog
    data object EmptyTrash : ExplorerDialog
}

internal sealed interface Viewer {
    data class Text(val file: File) : Viewer
    data class Images(val files: List<File>, val index: Int) : Viewer
    data class Media(val files: List<File>, val index: Int) : Viewer
    data class Pdf(val file: File) : Viewer
    data class Hex(val file: File) : Viewer
}

/** What one file explorer shows and does, whichever window or display draws it. */
internal class ExplorerState(context: Context, private val scope: CoroutineScope, start: File? = null, val pick: PickRequest? = null, private val saved: Boolean = false) {
    val context: Context = context.applicationContext
    private val prefs = this.context.getSharedPreferences("file_manager", Context.MODE_PRIVATE)
    /** Choosing a game keeps its own answer on hidden files: adding a whole folder goes by it. */
    private val hiddenPrefs = if (pick?.forGames == true) this.context.getSharedPreferences("game_picker", Context.MODE_PRIVATE) else prefs
    private val hiddenKey = if (pick?.forGames == true) "show_hidden" else "fmShowHidden"

    var options by mutableStateOf(ListOptions(SortBy.of(prefs.getString("fmSortBy", null)), prefs.getBoolean("fmSortDesc", false), prefs.getBoolean("fmFoldersFirst", true), hiddenPrefs.getBoolean(hiddenKey, pick?.forGames != true)))
        private set
    var gridView by mutableStateOf(prefs.getBoolean("fmGridView", true))
        private set
    var compact by mutableStateOf(prefs.getBoolean("fmCompactRows", false))
        private set
    var folderSizes by mutableStateOf(prefs.getBoolean("fmFolderSizes", false))
        private set

    val sides: List<PaneSide>
    var active by mutableIntStateOf(0)
    var split by mutableStateOf(false)
        private set
    /** The second pane is on the other screen, and this one keeps to the first. */
    var secondShown by mutableStateOf(false)
    var secondWanted by mutableStateOf(prefs.getBoolean("fxSecond", true))
        private set
    var dialog by mutableStateOf<ExplorerDialog?>(null)
    private var shownViewer by mutableStateOf<Viewer?>(null)
    var viewer: Viewer?
        get() = shownViewer
        set(value) { supersede(); shownViewer = value }
    /** Moves on with everything the person opens or leaves, so a file that took long to open does not come up over something newer. */
    private var asked = 0
    var opening by mutableStateOf<String?>(null)
    var notice by mutableStateOf<FileFault?>(null)
    var favorites by mutableIntStateOf(0)
        private set
    /** The entry the controller or keyboard is on, which shortcuts act on when nothing is selected. */
    var pointed: FileEntry? = null
    var onAddGame: ((File) -> Unit)? = null
    /** Moves on when the app comes back to the front, by when a card may have been put in or taken out. */
    var returns by mutableIntStateOf(0)
    /** For when no launcher page is there to take a game itself. */
    val handOff: (File) -> Unit = { GameHandoff.send(this.context, it) }
    private val passwords = HashMap<String, String>()
    private val watchers = arrayOfNulls<FileObserver>(2)

    val side: PaneSide get() = sides[active]
    val tab: PaneTab get() = side.tab
    val other: PaneTab get() = sides[1 - active].tab
    /** The tab this screen's own bars are about. */
    val front: PaneTab get() = if (secondShown) sides[0].tab else tab

    init {
        val from = start?.let(::oneName)
        val first = when {
            from != null && (from.isDirectory || ProtectedFiles.covers(from)) -> Place.Folder(from)
            from != null && from.isFile && FileKinds.of(from.name) == FileKind.ARCHIVE -> Place.Archive(from)
            else -> Place.Folder(File(INTERNAL))
        }
        val remembered = if (saved && start == null) prefs.getString(LAYOUT, null)?.let(::restore) else null
        sides = remembered ?: listOf(PaneSide(tabAt(first)), PaneSide(tabAt(Place.Folder(File(INTERNAL)))))
        sides[0].tab.landing = pick != null || start != null
        load(sides[0].tab)
        if (split) load(sides[1].tab)
        scope.launch {
            FileTasks.changes.drop(1).collect {
                delay(150)
                refresh()
            }
        }
        scope.launch(Dispatchers.IO) { runCatching { FileTrash.purgeOld(FileTrash.bins(this@ExplorerState.context)) } }
    }

    private fun tabAt(place: Place, root: File = rootFor(place)) = PaneTab(place, root, { options }, pick)

    private fun rootFor(place: Place): File = when (place) {
        is Place.Folder -> rootOf(context, place.dir)
        is Place.Archive -> rootOf(context, place.file)
        Place.Trash -> File(INTERNAL)
    }

    private fun restore(text: String): List<PaneSide>? = runCatching {
        val saved = JSONObject(text)
        val sides = saved.getJSONArray("sides")
        List(2) { i ->
            val side = sides.getJSONObject(i)
            val places = side.getJSONArray("tabs").let { all -> List(all.length()) { Place.parse(all.getString(it)) } }
                .filter { it !is Place.Folder || it.dir.isDirectory || ProtectedFiles.covers(it.dir) }.filter { it !is Place.Archive || it.file.isFile }
            val tabs = places.ifEmpty { listOf(Place.Folder(File(INTERNAL))) }.map { tabAt(it) }
            PaneSide(tabs.first()).apply {
                tabs.drop(1).forEach { this.tabs += it }
                index = side.getInt("index").coerceIn(0, tabs.lastIndex)
            }
        }.also { split = saved.optBoolean("split") }
    }.getOrNull()

    private fun remember() {
        if (!saved) return
        val json = JSONObject().put("split", split).put("sides", JSONArray(sides.map { side ->
            JSONObject().put("index", side.index).put("tabs", JSONArray(side.tabs.map { it.place.saved }))
        }))
        prefs.edit().putString(LAYOUT, json.toString()).apply()
    }

    fun sideOf(tab: PaneTab): Int = if (sides[1].tabs.any { it === tab }) 1 else 0

    fun load(tab: PaneTab, quiet: Boolean = false) {
        tab.loadJob?.cancel()
        val place = tab.place
        if (!quiet) tab.loading = true
        tab.loadJob = scope.launch {
            val password = (place as? Place.Archive)?.let { passwords[it.file.path] }
            val (listing, partial) = withContext(Dispatchers.IO) { PlaceReader.read(context, place, password) to hidesFiles(place) }
            if (tab.place != place) return@launch
            tab.read = listing.entries
            tab.problem = listing.problem
            tab.partial = partial && listing.problem == null
            if (tab.landing) land(tab)
            tab.loading = false
            if (tab.selected.isNotEmpty()) {
                val keys = listing.entries.map { it.key }.toSet()
                if (tab.found == null) tab.selected = tab.selected.intersect(keys)
            }
            when (listing.problem) {
                ReadProblem.NEEDS_PASSWORD, ReadProblem.WRONG_PASSWORD ->
                    if (!quiet) dialog = ExplorerDialog.ArchivePassword((place as Place.Archive).file, listing.problem == ReadProblem.WRONG_PASSWORD)
                else -> Unit
            }
            measure(tab)
        }
        watch(tab)
    }

    /** Focus goes to the entry that leads back to where the person was, or to the first one. */
    private fun land(tab: PaneTab) {
        tab.landing = false
        val left = tab.focusKey
        val shown = tab.arranged()
        val way = left?.let { shown.firstOrNull { entry -> left == entry.key || left.startsWith(entry.key + File.separator) } }
        tab.focusKey = (way ?: shown.firstOrNull())?.key
    }

    private fun hidesFiles(place: Place): Boolean = place is Place.Folder && AllFilesAccess.mayHideFilesIn(place.dir.path) &&
        !(pick?.onlyImages == true && AgentPhotos.access(context) == AgentPhotos.Access.ALL)

    /** Drops whatever is still being opened. */
    fun supersede() {
        asked++
        opening = null
    }

    fun refresh() {
        reload(sides[0].tab)
        if (split || secondShown) reload(sides[1].tab)
    }

    private fun reload(tab: PaneTab, quiet: Boolean = true) {
        load(tab, quiet)
        if (tab.found != null) search(tab, tab.query, quiet = true)
    }

    private fun watch(tab: PaneTab) {
        val index = sideOf(tab)
        if (sides[index].tab !== tab) return
        watchers[index]?.stopWatching()
        val dir = tab.dir ?: return
        val mask = FileObserver.CREATE or FileObserver.DELETE or FileObserver.MOVED_FROM or FileObserver.MOVED_TO or FileObserver.CLOSE_WRITE or FileObserver.DELETE_SELF
        @Suppress("DEPRECATION")
        watchers[index] = object : FileObserver(dir.path, mask) {
            private var pending: Job? = null
            override fun onEvent(event: Int, path: String?) {
                if (path?.startsWith(".droiddeck-") == true) return
                synchronized(this) {
                    pending?.cancel()
                    pending = scope.launch {
                        delay(400)
                        if (tab.dir == dir) reload(tab)
                    }
                }
            }
        }.also { runCatching { it.startWatching() } }
    }

    fun close() {
        watchers.forEach { it?.stopWatching() }
    }

    private fun measure(tab: PaneTab) {
        tab.sizeJob?.cancel()
        if (!folderSizes || tab.dir == null) {
            tab.sizes = emptyMap()
            return
        }
        val folders = tab.read.filter { it.isDirectory && it.link == null }
        tab.sizeJob = scope.launch {
            val known = HashMap<String, Long>()
            for (folder in folders) {
                val job = coroutineContext[Job]
                known[folder.key] = withContext(Dispatchers.IO) {
                    try {
                        if (ProtectedFiles.covers(folder.file)) ProtectedFiles.size(context, folder.file) else FileOps.totalSize(folder.file) { job?.isActive == false }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        0L
                    }
                }
                ensureActive()
                tab.sizes = known.toMap()
            }
        }
    }

    // Going places

    fun go(place: Place, tab: PaneTab = this.tab, root: File = if (place is Place.Folder && isWithin(place.dir, tab.root)) tab.root else rootFor(place), record: Boolean = true) {
        supersede()
        if (place == tab.place) return load(tab)
        if (record) {
            tab.back += tab.place to tab.root
            if (tab.back.size > HISTORY_LIMIT) tab.back.removeAt(0)
            tab.forward.clear()
        }
        tab.focusKey = tab.place.key.takeIf { it.startsWith(place.key) }
        tab.landing = true
        tab.place = place
        tab.root = root
        tab.read = emptyList()
        tab.problem = null
        tab.partial = false
        stopSearch(tab)
        tab.clearSelection()
        scope.launch {
            tab.list.scrollToItem(0)
            tab.grid.scrollToItem(0)
        }
        if (pick != null) tab.dir?.let { prefs.edit().putString("lastFilePickerDir", it.absolutePath).apply() }
        load(tab)
        remember()
    }

    fun openDrive(dir: File, tab: PaneTab = this.tab) = go(Place.Folder(dir), tab, root = if (dir.path == INTERNAL || dir.parentFile?.path == "/storage") dir else rootOf(context, dir))

    /** False when there is nothing to go back to, so the press belongs to whoever holds the explorer. */
    fun back(): Boolean {
        val tab = front
        if (viewer != null) { viewer = null; return true }
        if (tab.selecting) { tab.clearSelection(); return true }
        if (tab.searching) { stopSearch(tab); return true }
        while (tab.back.isNotEmpty() && gone(tab.back.last().first)) tab.back.removeAt(tab.back.lastIndex)
        val previous = tab.back.lastOrNull()
        if (previous != null) {
            val here = tab.dir
            val before = (previous.first as? Place.Folder)?.dir
            if (here != null && before != null && backExitsAtRootHop(here, tab.root, before to previous.second)) return false
            tab.back.removeAt(tab.back.lastIndex)
            tab.forward += tab.place to tab.root
            go(previous.first, tab, previous.second, record = false)
            return true
        }
        val up = Place.parent(tab.place, tab.root) ?: return false
        go(up, tab, tab.root, record = false)
        return true
    }

    val canGoBack: Boolean get() = viewer != null || front.let { tab ->
        tab.selecting || tab.searching || Place.parent(tab.place, tab.root) != null || tab.back.lastOrNull()?.let { (place, root) ->
            val here = tab.dir
            here == null || place !is Place.Folder || !backExitsAtRootHop(here, tab.root, place.dir to root)
        } == true
    }

    private fun gone(place: Place) = when (place) {
        is Place.Folder -> !place.dir.isDirectory && !ProtectedFiles.covers(place.dir)
        is Place.Archive -> !place.file.isFile
        Place.Trash -> false
    }

    fun forward() {
        val next = tab.forward.removeLastOrNull() ?: return
        tab.back += tab.place to tab.root
        go(next.first, tab, next.second, record = false)
    }

    fun up() {
        Place.parent(tab.place, tab.root)?.let { go(it, tab, tab.root) }
    }

    // Panes and tabs

    fun showSplit(on: Boolean) {
        if (split == on) return
        split = on
        if (on) reload(sides[1].tab, quiet = false) else {
            if (active == 1) {
                val kept = sides[1].tab
                active = 0
                go(kept.place, sides[0].tab, kept.root)
            }
            watchers[1]?.stopWatching()
        }
        remember()
    }

    fun showSecond(on: Boolean) {
        secondWanted = on
        prefs.edit().putBoolean("fxSecond", on).apply()
    }

    fun secondScreen(on: Boolean) {
        secondShown = on
        active = 0
        if (on) reload(sides[1].tab, quiet = sides[1].tab.read.isNotEmpty())
    }

    fun swapSides() {
        val a = sides[0].tabs.toList() to sides[0].index
        val b = sides[1].tabs.toList() to sides[1].index
        sides[0].tabs.apply { clear(); addAll(b.first) }
        sides[0].index = b.second
        sides[1].tabs.apply { clear(); addAll(a.first) }
        sides[1].index = a.second
        refresh()
        remember()
    }

    fun newTab(place: Place = tab.place, inBackground: Boolean = false) {
        val side = side
        if (side.tabs.size >= TAB_LIMIT) return
        side.tabs.add(side.index + 1, tabAt(place))
        val fresh = side.tabs[side.index + 1]
        if (!inBackground) {
            side.index++
            supersede()
        }
        load(fresh)
        remember()
    }

    fun closeTab(side: PaneSide, index: Int) {
        if (side.tabs.size <= 1) return
        side.tabs[index].run { loadJob?.cancel(); searchJob?.cancel(); sizeJob?.cancel() }
        side.tabs.removeAt(index)
        if (side.index > index || side.index > side.tabs.lastIndex) side.index--
        supersede()
        reload(side.tab)
        remember()
    }

    fun showTab(side: PaneSide, index: Int) {
        side.index = index.coerceIn(0, side.tabs.lastIndex)
        active = sides.indexOf(side)
        supersede()
        reload(side.tab, quiet = side.tab.read.isNotEmpty())
        remember()
    }

    /** The shoulder buttons walk through every tab of both panes in turn. */
    fun step(by: Int) {
        val all = sides.take(if (split) 2 else 1).flatMap { side -> side.tabs.indices.map { side to it } }
        if (all.size < 2) return
        val at = all.indexOfFirst { it.first === side && it.second == side.index }
        val (side, index) = all[(at + by).mod(all.size)]
        showTab(side, index)
    }

    // Search and view

    fun search(tab: PaneTab, query: String, deep: Boolean = tab.deep, quiet: Boolean = false) {
        tab.query = query
        tab.deep = deep
        tab.searchJob?.cancel()
        if (!quiet) tab.unread = emptyList()
        val dir = tab.dir
        if (!deep || query.isBlank() || dir == null) {
            tab.found = null
            return
        }
        tab.searchJob = scope.launch {
            delay(250)
            if (!quiet) tab.found = emptyList()
            val hits = ArrayList<FileEntry>()
            val unread = FileSearch.walk(dir, query, options.showHidden, ::guarded) { batch ->
                hits += batch
                if (!quiet) withContext(Dispatchers.Main) { tab.found = hits.toList() }
            }
            tab.unread = unread
            if (quiet) {
                tab.found = hits.toList()
                tab.selected = tab.selected.intersect(hits.map { it.key }.toSet())
            }
        }
    }

    private fun guarded(folder: File, cancelled: () -> Boolean): ProtectedFiles.Tree? =
        if (ProtectedFiles.covers(folder)) runCatching { ProtectedFiles.tree(context, folder, cancelled) }.getOrNull() else null

    fun stopSearch(tab: PaneTab) {
        tab.searchJob?.cancel()
        tab.searching = false
        tab.query = ""
        tab.found = null
    }

    fun sortBy(sort: SortBy) {
        options = if (options.sort == sort) options.copy(descending = !options.descending) else options.copy(sort = sort, descending = sort == SortBy.DATE || sort == SortBy.SIZE)
        prefs.edit().putString("fmSortBy", sort.id).putBoolean("fmSortDesc", options.descending).apply()
    }

    fun showHidden(on: Boolean) {
        options = options.copy(showHidden = on)
        hiddenPrefs.edit().putBoolean(hiddenKey, on).apply()
        // A search through folders left out what was hidden, so there is nothing to show until it runs again.
        sides.flatMap { it.tabs }.filter { it.found != null }.forEach { search(it, it.query, quiet = it.searchJob?.isActive != true) }
    }

    fun foldersFirst(on: Boolean) {
        options = options.copy(foldersFirst = on)
        prefs.edit().putBoolean("fmFoldersFirst", on).apply()
    }

    fun view(grid: Boolean, compact: Boolean) {
        gridView = grid
        this.compact = compact
        prefs.edit().putBoolean("fmGridView", grid).putBoolean("fmCompactRows", compact).apply()
    }

    fun showFolderSizes(on: Boolean) {
        folderSizes = on
        prefs.edit().putBoolean("fmFolderSizes", on).apply()
        sides.forEach { measure(it.tab) }
    }

    fun toggleFavorite(dir: File): Boolean = FavoritesStore.toggle(context, dir.absolutePath).also { favorites++ }

    // Choosing

    fun toggle(tab: PaneTab, entry: FileEntry) {
        if (pick != null) return
        tab.selecting = true
        tab.selected = if (entry.key in tab.selected) tab.selected - entry.key else tab.selected + entry.key
        if (tab.selected.isEmpty()) tab.selecting = false
    }

    fun selectAll(tab: PaneTab) {
        val all = tab.shown.map { it.key }.toSet()
        tab.selected = if (tab.selected.containsAll(all)) emptySet() else all
        tab.selecting = tab.selected.isNotEmpty()
    }

    fun selectTo(tab: PaneTab, entry: FileEntry) {
        val shown = tab.shown
        val to = shown.indexOfFirst { it.key == entry.key }
        val from = shown.indexOfLast { it.key in tab.selected }
        if (from < 0 || to < 0) return toggle(tab, entry)
        tab.selecting = true
        tab.selected = tab.selected + shown.subList(minOf(from, to), maxOf(from, to) + 1).map { it.key }
    }

    /** What an action on [entry] covers: the whole selection when it is part of one. */
    fun subject(tab: PaneTab, entry: FileEntry): List<FileEntry> = if (entry.key in tab.selected) tab.chosen else listOf(entry)

    // Doing

    fun hold(entries: List<FileEntry>, cut: Boolean) {
        if (entries.isEmpty()) return
        clipboard = FileClip(entries, cut && entries.all { it.inner == null && it.trashId == null })
        tab.clearSelection()
    }

    fun paste(dest: File? = tab.dir) {
        val clip = clipboard ?: return
        if (dest == null) return
        send(clip.items, dest, clip.cut)
        if (clip.cut) clipboard = null
    }

    fun send(entries: List<FileEntry>, dest: File, move: Boolean) {
        if (entries.isEmpty()) return
        val (packed, plain) = entries.partition { it.inner != null }
        packed.groupBy { it.file }.forEach { (archive, items) ->
            val base = items.first().inner!!.substringBeforeLast('/', "")
            FileTasks.submit(context, TaskSpec.Extract(archive, dest, items.map { it.inner!! }.toSet(), base, passwords[archive.path]))
        }
        if (plain.isNotEmpty()) FileTasks.submit(context, TaskSpec.into(plain.map { it.file }, dest, move))
        tab.clearSelection()
    }

    fun sendToOther(entries: List<FileEntry>, move: Boolean) {
        other.dir?.let { send(entries, it, move) }
    }

    fun receive(uris: List<Uri>, dest: File) {
        if (uris.isEmpty()) return
        FileTasks.submit(context, TaskSpec.Import(uris, dest))
        FileTaskService.hold(context, uris)
    }

    fun extract(archives: List<FileEntry>, dest: File, ownFolder: Boolean) {
        archives.forEach { entry ->
            val target = if (ownFolder) FileNames.free(File(dest, ArchiveFormat.baseName(entry.name))) else dest
            FileTasks.submit(context, TaskSpec.Extract(entry.file, target, password = passwords[entry.file.path], ownFolder = ownFolder))
        }
        tab.clearSelection()
    }

    fun delete(entries: List<FileEntry>, forever: Boolean) {
        val trashed = entries.mapNotNull { it.trashId }
        val files = entries.filter { it.trashId == null && it.inner == null }.map { it.file }
        when {
            trashed.isNotEmpty() -> scope.launch {
                val slots = withContext(Dispatchers.IO) { FileTrash.bins(context).let { bins -> trashed.mapNotNull { FileTrash.find(it, bins)?.slot } } }
                FileTasks.submit(context, TaskSpec.Delete(slots))
            }
            files.isEmpty() -> Unit
            forever || files.any(ProtectedFiles::covers) -> FileTasks.submit(context, TaskSpec.Delete(files))
            else -> FileTasks.submit(context, TaskSpec.Trash(files))
        }
        tab.clearSelection()
    }

    /** Deleting can be undone, so only what cannot be is asked about first. */
    fun askDelete(entries: List<FileEntry>, forever: Boolean = false) {
        val lasting = forever || entries.any { it.trashId != null || ProtectedFiles.covers(it.file) }
        if (entries.isEmpty()) return
        if (lasting) dialog = ExplorerDialog.Delete(entries, true) else delete(entries, false)
    }

    fun restore(entries: List<FileEntry>) {
        FileTasks.submit(context, TaskSpec.Restore(entries.mapNotNull { it.trashId }))
        tab.clearSelection()
    }

    fun emptyTrash() {
        scope.launch {
            val slots = withContext(Dispatchers.IO) { FileTrash.list(FileTrash.bins(context)).map { it.slot } }
            if (slots.isNotEmpty()) FileTasks.submit(context, TaskSpec.Delete(slots))
        }
    }

    fun rename(pairs: List<Pair<File, File>>) {
        val real = pairs.filter { it.first != it.second }
        if (real.isNotEmpty()) FileTasks.submit(context, TaskSpec.Rename(real))
        tab.clearSelection()
    }

    fun compress(entries: List<FileEntry>, target: File, format: PackFormat, level: PackLevel, password: String?) {
        FileTasks.submit(context, TaskSpec.Compress(entries.map { it.file }, target, format, level, password))
        tab.clearSelection()
    }

    fun create(dir: File, name: String, folder: Boolean, then: (File) -> Unit = {}) {
        scope.launch {
            val file = File(dir, name)
            val fault = withContext(Dispatchers.IO) {
                FileNames.problem(name, dir) ?: runCatching {
                    when {
                        FileNames.exists(file) -> throw FileFaultException(FileFault.EXISTS)
                        ProtectedFiles.covers(file) -> if (folder) ProtectedFiles.makeFolder(context, file) else ProtectedFiles.makeFile(context, file)
                        folder -> java.nio.file.Files.createDirectory(file.toPath())
                        else -> java.nio.file.Files.createFile(file.toPath())
                    }
                }.exceptionOrNull()?.let(FileFault::of)
            }
            notice = fault
            FileTasks.touched()
            if (fault == null) then(file)
        }
    }

    fun unlock(file: File, password: String) {
        passwords[file.path] = password
        sides.map { it.tab }.filter { (it.place as? Place.Archive)?.file == file }.forEach { load(it) }
    }

    /** Runs [then] with a file the app can open: itself, or a copy of what is in an archive or a protected folder. */
    fun withFile(entry: FileEntry, then: (File) -> Unit) {
        supersede()
        val mine = asked
        if (entry.inner == null && !ProtectedFiles.covers(entry.file)) return then(entry.file)
        scope.launch {
            opening = entry.name
            val result = withContext(Dispatchers.IO) {
                runCatching { if (entry.inner != null) unpackOne(entry) else ProtectedFiles.fetch(context, entry.file) }
            }
            if (mine != asked) return@launch
            opening = null
            result.onSuccess(then).onFailure { error ->
                if (error is ArchiveException && FileFault.of(error) == FileFault.PASSWORD) {
                    dialog = ExplorerDialog.ArchivePassword(entry.file, error.reason == ArchiveException.Reason.WRONG_PASSWORD)
                } else notice = FileFault.of(error)
            }
        }
    }

    /** Runs [then] with what [read] finds in a file, which can take a while. */
    fun <T> inspect(read: () -> T, then: (T) -> Unit): Job {
        val mine = asked
        return scope.launch {
            val result = withContext(Dispatchers.IO) { read() }
            if (mine == asked) then(result)
        }
    }

    private fun unpackOne(entry: FileEntry): File {
        val inner = entry.inner!!
        val folder = OpenedCopies.folder(File(context.cacheDir, "opened"), OpenedCopies.name(entry.file))
        val target = File(folder, inner)
        if (target.isFile && target.length() == entry.size) return target
        Archives.extract(context, entry.file, folder, passwords[entry.file.path], setOf(inner), "", object : ArchiveHost {
            override fun checkpoint() = Unit
            override fun onItem(name: String) = Unit
            override fun onBytes(count: Long) = Unit
            override fun place(target: File, size: Long, modified: Long) = target
            override fun mayReplace(target: File) = true
            override fun skipped(path: String, why: FileFault) = Unit
        })
        if (!target.isFile) throw FileFaultException(FileFault.DAMAGED)
        return target
    }

    companion object {
        const val INTERNAL = "/storage/emulated/0"
        private const val LAYOUT = "fxLayout"
        private const val TAB_LIMIT = 8

        /** One clipboard for every explorer, so files can go from the tab to a picker and back. */
        var clipboard by mutableStateOf<FileClip?>(null)
        /** What is being dragged. Android passes the live objects to a drop target in the same window only. */
        var dragged: List<FileEntry> = emptyList()

        @Volatile private var kept: ExplorerState? = null

        /** The Files tab's explorer. The second screen draws the same one. */
        fun shared(context: Context): ExplorerState = kept ?: synchronized(this) {
            kept ?: ExplorerState(context, CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Main.immediate), saved = true).also {
                it.onAddGame = it.handOff
                kept = it
            }
        }
    }
}

internal object FileSearch {
    private const val LIMIT = 2000

    /** Plain text matches anywhere in a name; with * or ? the whole name has to fit. */
    fun matches(name: String, query: String): Boolean {
        val wanted = query.trim()
        if (wanted.isEmpty()) return true
        if ('*' !in wanted && '?' !in wanted) return wanted.split(' ').all { name.contains(it, ignoreCase = true) }
        return fits(folded(name), folded(wanted))
    }

    private fun folded(text: String): IntArray = text.codePoints().map { Character.toLowerCase(Character.toUpperCase(it)) }.toArray()

    /** Goes back to the last * only, so many of them cost no more than the two lengths multiplied. */
    private fun fits(name: IntArray, pattern: IntArray): Boolean {
        var at = 0
        var next = 0
        var star = -1
        var from = 0
        while (at < name.size) {
            when {
                next < pattern.size && pattern[next] == '*'.code -> { star = next++; from = at }
                next < pattern.size && (pattern[next] == '?'.code || pattern[next] == name[at]) -> { next++; at++ }
                star >= 0 -> { next = star + 1; at = ++from }
                else -> return false
            }
        }
        while (next < pattern.size && pattern[next] == '*'.code) next++
        return next == pattern.size
    }

    /**
     * Returns the folders that could not be read. [guarded] is asked for everything below such a folder first, and gives null
     * when it cannot tell either.
     */
    suspend fun walk(
        dir: File, query: String, hidden: Boolean, guarded: (File, () -> Boolean) -> ProtectedFiles.Tree?, onFound: suspend (List<FileEntry>) -> Unit,
    ): List<File> = withContext(Dispatchers.IO) {
        val unread = ArrayList<File>()
        val waiting = ArrayDeque(listOf(dir))
        var batch = ArrayList<FileEntry>()
        var total = 0
        var sent = System.nanoTime()
        while (waiting.isNotEmpty() && total < LIMIT) {
            ensureActive()
            val folder = waiting.removeFirst()
            val inside = folder.listFiles()
            if (inside == null) {
                val below = guarded(folder) { !isActive }
                ensureActive()
                // Some protected folders cannot even be seen, so only a folder below the first can be taken for deleted.
                if (below == null && (folder == dir || folder.exists())) unread += folder
                unread += below?.unread.orEmpty()
                for (entry in below?.entries.orEmpty()) {
                    if (total >= LIMIT) break
                    if (!hidden && entry.file.path.removePrefix(folder.path).contains(File.separator + ".")) continue
                    if (matches(entry.name, query)) { batch += entry; total++ }
                }
            }
            for (file in inside.orEmpty()) {
                if (total >= LIMIT) break
                if ((!hidden && file.name.startsWith(".")) || file.name == FileTrash.FOLDER) continue
                if (matches(file.name, query)) FileEntry.of(file)?.let { batch += it; total++ }
                if (file.isDirectory && !FileOps.isSymlink(file)) waiting += file
            }
            if (batch.isNotEmpty() && System.nanoTime() - sent > 200_000_000L) {
                onFound(batch)
                batch = ArrayList()
                sent = System.nanoTime()
            }
        }
        if (batch.isNotEmpty()) onFound(batch)
        unread
    }
}
