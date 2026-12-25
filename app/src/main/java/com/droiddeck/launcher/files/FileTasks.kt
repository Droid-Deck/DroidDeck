package com.droiddeck.launcher.files

import android.content.Context
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

enum class ConflictChoice { OVERWRITE, NEWER, KEEP_BOTH, SKIP }

internal enum class TaskKind { COPY, MOVE, TRASH, DELETE, RESTORE, RENAME, EXTRACT, COMPRESS }

internal enum class TaskState {
    QUEUED, RUNNING, PAUSED, ASKING, DONE, FAILED, CANCELLED;

    val over: Boolean get() = this == DONE || this == FAILED || this == CANCELLED
}

/** An undo names files by path, so it carries their marks and leaves alone whatever has taken their place since. */
internal sealed interface TaskSpec {
    /** [folders] are made first: undoing a merge brings back folders that were left empty and removed. */
    data class Transfer(val items: List<Pair<File, File>>, val move: Boolean, val folders: List<File> = emptyList(), val marks: Map<File, FileMark> = emptyMap()) : TaskSpec
    /** [copies] are in folders that have no trash. Undoing a copy deletes them, and what they were made from is still there. */
    data class Trash(val files: List<File>, val copies: List<File> = emptyList(), val marks: Map<File, FileMark> = emptyMap()) : TaskSpec
    data class Delete(val files: List<File>) : TaskSpec
    data class Restore(val ids: List<String>) : TaskSpec
    data class Rename(val items: List<Pair<File, File>>, val marks: Map<File, FileMark> = emptyMap()) : TaskSpec
    data class Extract(val archive: File, val dest: File, val pick: Set<String>? = null, val base: String = "", val password: String? = null, val ownFolder: Boolean = false) : TaskSpec
    data class Compress(val sources: List<File>, val target: File, val format: PackFormat, val level: PackLevel, val password: String?) : TaskSpec
    data class Import(val uris: List<android.net.Uri>, val dest: File) : TaskSpec

    val kind: TaskKind get() = when (this) {
        is Import -> TaskKind.COPY
        is Transfer -> if (move) TaskKind.MOVE else TaskKind.COPY
        is Trash -> TaskKind.TRASH
        is Delete -> TaskKind.DELETE
        is Restore -> TaskKind.RESTORE
        is Rename -> TaskKind.RENAME
        is Extract -> TaskKind.EXTRACT
        is Compress -> TaskKind.COMPRESS
    }

    companion object {
        fun into(sources: List<File>, dest: File, move: Boolean) = Transfer(sources.map { it to File(dest, it.name) }, move)
    }
}

internal sealed interface TaskQuestion {
    /** [replaceable] is false when one is a folder and the other a file, where only another name can work. */
    data class Conflict(val name: String, val folder: File, val newSize: Long, val newDate: Long, val oldSize: Long, val oldDate: Long, val replaceable: Boolean) : TaskQuestion
    data class Password(val archive: String, val wrong: Boolean) : TaskQuestion
}

internal data class TaskFailure(val path: String, val fault: FileFault, val detail: String? = null)

internal data class TaskView(
    val id: Long,
    val kind: TaskKind,
    val state: TaskState,
    val name: String,
    val count: Int,
    val dest: File?,
    val current: String = "",
    val doneBytes: Long = 0,
    val totalBytes: Long = 0,
    val doneItems: Int = 0,
    val totalItems: Int = 0,
    val speed: Long = 0,
    val question: TaskQuestion? = null,
    val failures: List<TaskFailure> = emptyList(),
    val leftOut: Int = 0,
    val results: List<File> = emptyList(),
    val undo: TaskSpec? = null,
) {
    /** Negative while the end cannot be known. */
    val fraction: Float get() = when {
        state == TaskState.DONE -> 1f
        totalBytes > 0 -> (doneBytes.toDouble() / totalBytes).toFloat().coerceIn(0f, 1f)
        totalItems > 0 && totalBytes == 0L && kind != TaskKind.EXTRACT -> (doneItems.toFloat() / totalItems).coerceIn(0f, 1f)
        else -> -1f
    }
    val secondsLeft: Long get() = if (speed > 0 && totalBytes > doneBytes) (totalBytes - doneBytes) / speed else -1
}

/** Every copy, move, delete, extract and compress in the app, whichever screen started it. */
internal object FileTasks {
    private const val AT_ONCE = 3
    private const val FINISHED_KEPT = 20
    private const val NOTIFY_AFTER_MS = 700L

    private val ids = AtomicLong()
    private val pool = Executors.newFixedThreadPool(AT_ONCE) { Thread(it, "file-task").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 } }
    private val running = java.util.concurrent.ConcurrentHashMap<Long, FileTask>()
    private val views = MutableStateFlow<List<TaskView>>(emptyList())
    private val touches = MutableStateFlow(0L)

    val tasks: StateFlow<List<TaskView>> = views.asStateFlow()
    /** Moves on whenever a task has changed files, so open folders read themselves again. */
    val changes: StateFlow<Long> = touches.asStateFlow()

    fun submit(context: Context, spec: TaskSpec): Long {
        val app = context.applicationContext
        val task = FileTask(app, ids.incrementAndGet(), spec, ::publish) { touches.update { it + 1 } }
        running[task.id] = task
        publish(task.view())
        pool.execute {
            try {
                task.run()
            } finally {
                running.remove(task.id)
                touches.update { it + 1 }
                trim()
                FileTaskService.sync(app)
            }
        }
        Handler(Looper.getMainLooper()).postDelayed({ if (running.containsKey(task.id)) FileTaskService.start(app) }, NOTIFY_AFTER_MS)
        return task.id
    }

    fun touched() = touches.update { it + 1 }
    fun view(id: Long): TaskView? = views.value.firstOrNull { it.id == id }
    fun active(): List<TaskView> = views.value.filter { !it.state.over }
    fun pause(id: Long) { running[id]?.pause(true) }
    fun resume(id: Long) { running[id]?.pause(false) }
    fun cancel(id: Long) { running[id]?.cancel() }
    fun resolve(id: Long, choice: ConflictChoice, forAll: Boolean) { running[id]?.answer(ConflictAnswer(choice, forAll)) }
    fun password(id: Long, password: String?) { if (password == null) cancel(id) else running[id]?.answer(password) }
    fun dismiss(id: Long) = views.update { all -> all.filterNot { it.id == id && it.state.over } }
    fun dismissFinished() = views.update { all -> all.filterNot { it.state.over } }

    fun undo(context: Context, id: Long): Long? {
        val spec = view(id)?.undo ?: return null
        dismiss(id)
        return submit(context, spec)
    }

    private fun publish(view: TaskView) = views.update { all ->
        if (all.any { it.id == view.id }) all.map { if (it.id == view.id) view else it } else all + view
    }

    private fun trim() = views.update { all ->
        val drop = all.filter { it.state.over }.dropLast(FINISHED_KEPT).map { it.id }.toSet()
        if (drop.isEmpty()) all else all.filterNot { it.id in drop }
    }
}

internal data class ConflictAnswer(val choice: ConflictChoice, val forAll: Boolean)

internal class FileTask(
    private val context: Context,
    val id: Long,
    private val spec: TaskSpec,
    private val publish: (TaskView) -> Unit,
    private val changed: () -> Unit,
) : ArchiveHost {
    private val lock = ReentrantLock()
    private val woken = lock.newCondition()
    private var paused = false
    @Volatile override var cancelled = false
        private set
    private var question: TaskQuestion? = null
    private var reply: Any? = null
    private var standing: ConflictChoice? = null

    @Volatile private var state = TaskState.QUEUED
    @Volatile private var current = ""
    @Volatile private var doneBytes = 0L
    @Volatile private var totalBytes = 0L
    @Volatile private var doneItems = 0
    @Volatile private var totalItems = 0
    @Volatile private var speed = 0L
    @Volatile private var leftOut = 0
    @Volatile private var undo: TaskSpec? = null
    private val failures = java.util.concurrent.CopyOnWriteArrayList<TaskFailure>()
    private val results = java.util.concurrent.CopyOnWriteArrayList<File>()
    /** Where each path of an archive went, null for one left out. */
    private val extracted = HashMap<String, File?>()
    /** What the person agreed to replace. */
    private val agreed = HashSet<File>()
    /** What came out of an archive or another app, and the folders among it. */
    private val written = HashMap<File, FileMark>()
    private val folders = HashSet<File>()
    private val tops = ArrayList<File>()
    /** The folder something for a protected one is made in first, on a volume nobody chose, and how much went there since its free space was looked at. */
    private var stage: File? = null
    /** Where files from another app go. How much comes in is up to that app, whatever it said before. */
    private var incoming: File? = null
    private var unchecked = 0L
    private var lastPublish = 0L
    private var sampleAt = 0L
    private var sampleBytes = 0L

    fun view(): TaskView {
        val (name, count, dest) = when (spec) {
            is TaskSpec.Transfer -> Triple(spec.items.firstOrNull()?.first?.name.orEmpty(), spec.items.size, spec.items.firstOrNull()?.second?.parentFile)
            is TaskSpec.Trash -> (spec.files + spec.copies).let { Triple(it.firstOrNull()?.name.orEmpty(), it.size, null) }
            is TaskSpec.Delete -> Triple(spec.files.firstOrNull()?.name.orEmpty(), spec.files.size, null)
            is TaskSpec.Restore -> Triple("", spec.ids.size, null)
            is TaskSpec.Rename -> Triple(spec.items.firstOrNull()?.second?.name.orEmpty(), spec.items.size, null)
            is TaskSpec.Extract -> Triple(spec.archive.name, 1, spec.dest)
            is TaskSpec.Compress -> Triple(spec.target.name, 1, spec.target.parentFile)
            is TaskSpec.Import -> Triple(current, spec.uris.size, spec.dest)
        }
        return TaskView(id, spec.kind, state, name, count, dest, current, doneBytes, totalBytes, doneItems, totalItems, speed, question,
            failures.toList(), leftOut, results.toList(), undo)
    }

    private fun show(force: Boolean = false) {
        val now = System.nanoTime() / 1_000_000
        if (!force && now - lastPublish < 120) return
        lastPublish = now
        if (now - sampleAt >= 500) {
            if (sampleAt > 0) {
                val rate = ((doneBytes - sampleBytes) * 1000 / (now - sampleAt)).coerceAtLeast(0)
                speed = if (speed == 0L) rate else (speed * 7 + rate * 3) / 10
            }
            sampleAt = now
            sampleBytes = doneBytes
        }
        publish(view())
    }

    fun pause(on: Boolean) = lock.withLock {
        paused = on
        woken.signalAll()
    }

    fun cancel() = lock.withLock {
        cancelled = true
        woken.signalAll()
    }

    fun answer(value: Any) = lock.withLock {
        if (question == null) return@withLock
        reply = value
        woken.signalAll()
    }

    override fun checkpoint() = lock.withLock {
        if (cancelled) throw CancellationException()
        if (!paused) return@withLock
        state = TaskState.PAUSED
        speed = 0
        show(force = true)
        while (paused && !cancelled) woken.await()
        if (cancelled) throw CancellationException()
        state = TaskState.RUNNING
        sampleAt = 0
        show(force = true)
    }

    private fun ask(asked: TaskQuestion): Any = lock.withLock {
        question = asked
        reply = null
        state = TaskState.ASKING
        show(force = true)
        while (reply == null && !cancelled) woken.await()
        question = null
        if (cancelled) throw CancellationException()
        state = TaskState.RUNNING
        sampleAt = 0
        show(force = true)
        reply!!
    }

    override fun onItem(name: String) {
        current = name
        doneItems++
        show()
    }

    override fun onBytes(count: Long) {
        doneBytes += count
        (stage ?: incoming?.takeIf { doneBytes > totalBytes })?.let {
            unchecked += count
            if (unchecked >= FileGate.CHECKED) {
                unchecked = 0
                if (it.usableSpace < FileGate.SPARE) throw FileFaultException(FileFault.NO_SPACE)
            }
        }
        show()
    }

    override val spare: Long get() = if (stage != null) FileGate.SPARE else 0

    override fun skipped(path: String, why: FileFault) {
        failures += TaskFailure(path, why)
    }

    private fun failed(path: String, error: Throwable) {
        if (error is CancellationException) throw error
        failures += TaskFailure(path, FileFault.of(error), error.message)
    }

    override fun place(target: File, size: Long, modified: Long): File? {
        if (spec !is TaskSpec.Extract) return settled(target, size, modified)
        // An archive is read again after a wrong password, and its later entries stand in for earlier ones of the same name.
        val key = if (size < 0) target.path + "/" else target.path
        if (key in extracted) return extracted[key]
        return settled(target, size, modified).also { extracted[key] = it }
    }

    override fun mayReplace(target: File): Boolean = target in agreed || written[target]?.holds(target) == true

    override fun made(file: File, asked: File, replaced: Boolean) {
        if (spec !is TaskSpec.Extract && spec !is TaskSpec.Import) return
        written[file] = FileMark.of(file) ?: return
        if (file != asked) extracted.entries.forEach { if (it.value == asked) it.setValue(file) }
        if (replaced) return
        if (file.parentFile !in folders) tops += file
        if (file.isDirectory && !FileOps.isSymlink(file)) folders += file
    }

    /** Throws when something else has taken the place of [file] since this app made it. */
    private fun known(file: File, marks: Map<File, FileMark>) {
        val mark = marks[file] ?: return
        val same = if (ProtectedFiles.covers(file)) ProtectedFiles.mark(context, file) == mark else !FileNames.exists(file) || mark.holds(file)
        if (!same) throw FileFaultException(FileFault.CHANGED)
    }

    private fun marked(files: List<File>) = TaskSpec.Trash(files, marks = FileMark.gather(files, written))

    private fun settled(target: File, size: Long, modified: Long): File? {
        if (!FileNames.exists(target)) return target
        val folder = target.isDirectory
        val replaceable = !folder && size >= 0
        val choice = standing?.takeIf { replaceable || it == ConflictChoice.SKIP || it == ConflictChoice.KEEP_BOTH } ?: run {
            val asked = TaskQuestion.Conflict(target.name, target.parentFile ?: target, size, modified, if (folder) -1 else target.length(), target.lastModified(), replaceable)
            val answer = ask(asked) as ConflictAnswer
            if (answer.forAll) standing = answer.choice
            answer.choice
        }
        val place = when (choice) {
            ConflictChoice.OVERWRITE -> if (replaceable) target else FileNames.free(target)
            // Shared storage and FAT keep times to two seconds.
            ConflictChoice.NEWER -> target.takeIf { replaceable && modified > target.lastModified() + 2000 }
            ConflictChoice.KEEP_BOTH -> FileNames.free(target)
            ConflictChoice.SKIP -> null
        }
        if (place == target) agreed += target
        if (place == null) {
            leftOut++
            if (totalBytes > 0) onBytes(size.coerceAtLeast(0))
        }
        return place
    }

    fun run() {
        try {
            checkpoint()
            state = TaskState.RUNNING
            show(force = true)
            when (spec) {
                is TaskSpec.Transfer -> transfer(spec)
                is TaskSpec.Trash -> trash(spec)
                is TaskSpec.Delete -> delete(spec.files)
                is TaskSpec.Restore -> restore(spec.ids)
                is TaskSpec.Rename -> rename(spec)
                is TaskSpec.Extract -> extract(spec)
                is TaskSpec.Compress -> compress(spec)
                is TaskSpec.Import -> receive(spec)
            }
            state = if (failures.isEmpty()) TaskState.DONE else TaskState.FAILED
        } catch (e: CancellationException) {
            state = TaskState.CANCELLED
        } catch (e: Throwable) {
            failures += TaskFailure(spec.subject(), FileFault.of(e), e.message)
            state = TaskState.FAILED
        }
        speed = 0
        current = ""
        show(force = true)
    }

    private fun TaskSpec.subject(): String = when (this) {
        is TaskSpec.Extract -> archive.path
        is TaskSpec.Compress -> target.path
        is TaskSpec.Transfer -> items.firstOrNull()?.second?.parent.orEmpty()
        else -> view().name
    }

    private fun transfer(spec: TaskSpec.Transfer) {
        val mover = FileTransfer(this, ::failed, changed)
        for (folder in spec.folders) {
            if (!mover.folder(folder)) failed(folder.path, FileFaultException(if (FileNames.exists(folder)) FileFault.EXISTS else FileFault.NO_ACCESS))
        }
        val guarded = spec.items.filter { ProtectedFiles.covers(it.first) || ProtectedFiles.covers(it.second) }
        val plain = spec.items - guarded.toSet()
        val passed = ArrayList<Pair<File, File>>()
        val marks = HashMap<File, FileMark>()
        try {
            val far = if (spec.move) plain.filterNot { (from, to) -> FileTransfer.sameVolume(from, to) } else plain
            val (bytes, items) = mover.measure(far.map { it.first })
            totalBytes = bytes
            totalItems = items
            far.groupBy { it.second.parentFile }.forEach { (dest, group) ->
                val free = generateSequence(dest) { it.parentFile }.firstOrNull { it.exists() }?.usableSpace ?: 0L
                val need = if (group.size == far.size) bytes else mover.measure(group.map { it.first }).first
                if (free in 1 until need) throw FileFaultException(FileFault.NO_SPACE)
            }
            for ((from, to) in plain) {
                try {
                    known(from, spec.marks)
                } catch (e: FileFaultException) {
                    failed(from.path, e)
                    continue
                }
                (if (spec.move) mover.move(from, to, spec.marks[from]) else mover.copy(from, to))?.let { results += it }
                changed()
            }
            for ((from, to) in guarded) {
                checkpoint()
                current = from.name
                show(force = true)
                try {
                    if (spec.move && from == to) continue
                    known(from, spec.marks)
                    val placed = ProtectedFiles.transfer(context, from, to, spec.move, spec.marks[from]) { cancelled }
                    results += placed.file
                    // An original that could not go may be missing parts, and then the copy is the only whole one.
                    placed.left?.let { throw it }
                    passed += from to placed.file
                    marks[placed.file] = placed.mark
                } catch (e: Exception) {
                    failed(from.path, e)
                }
                changed()
            }
        } finally {
            mover.settle()
            val landed = mover.landed
            marks += mover.marks
            if (spec.move) marks += FileMark.gather(landed.map { it.second }, mover.made)
            undo = when {
                landed.isEmpty() && mover.merged.isEmpty() && passed.isEmpty() -> null
                // Backwards, so what was merged into a folder leaves it before the folder itself goes.
                spec.move -> TaskSpec.Transfer((landed.asReversed() + passed.asReversed()).map { it.second to it.first }, true, mover.merged.toList(), marks)
                else -> landed.map { it.second }.let { all ->
                    val made = all.toHashSet()
                    val (locked, open) = passed.map { it.second }.partition(ProtectedFiles::covers)
                    val tops = all.filter { file -> generateSequence(file.parentFile) { it.parentFile }.none { it in made } }
                    TaskSpec.Trash(tops + open, locked, marks + FileMark.gather(tops, mover.made))
                }
            }
        }
        if (mover.interrupted) throw CancellationException()
    }

    private inline fun <T> each(all: List<T>, name: (T) -> String, step: (T) -> Unit) {
        totalItems = all.size
        for (one in all) {
            checkpoint()
            onItem(name(one).substringAfterLast('/'))
            try {
                step(one)
            } catch (e: Exception) {
                failed(name(one), e)
            }
        }
    }

    private fun trash(spec: TaskSpec.Trash) {
        val copies = spec.copies.toSet()
        val bins = FileTrash.bins(context)
        val ids = ArrayList<String>()
        try {
            each(spec.files + spec.copies, { it.path }) { file ->
                if (file in copies) ProtectedFiles.delete(context, file, spec.marks[file]) { cancelled }
                else FileNames.naming {
                    known(file, spec.marks)
                    ids += FileTrash.put(file, bins).id
                }
            }
        } finally {
            if (ids.isNotEmpty()) undo = TaskSpec.Restore(ids)
        }
    }

    private fun restore(ids: List<String>) {
        val bins = FileTrash.bins(context)
        each(ids, { it }) { results += FileTrash.restore(FileTrash.find(it, bins) ?: throw FileFaultException(FileFault.MISSING)) }
    }

    private fun delete(files: List<File>) {
        val mover = FileTransfer(this, ::failed, changed)
        val (guarded, plain) = files.partition(ProtectedFiles::covers)
        totalItems = mover.count(plain) + guarded.size
        plain.forEach { mover.remove(it); changed() }
        for (file in guarded) {
            checkpoint()
            onItem(file.name)
            try {
                ProtectedFiles.delete(context, file) { cancelled }
            } catch (e: Exception) {
                failed(file.path, e)
            }
        }
    }

    /** The deepest go first, so that every path still leads somewhere when its turn comes. */
    private fun rename(spec: TaskSpec.Rename) {
        totalItems = spec.items.size
        val known = spec.items.filter { (from, _) ->
            checkpoint()
            runCatching { known(from, spec.marks) }.onFailure { failed(from.path, it) }.isSuccess
        }
        // What a folder on a card holds has other names by the time it is its turn, when this renames that as well.
        val own = spec.marks.mapValues { (file, mark) ->
            if (mark.inside != null && known.any { (from, _) -> from.path.startsWith(file.path + File.separator) }) mark.copy(inside = null) else mark
        }
        val levels = known.groupBy { (from, _) -> generateSequence(from) { it.parentFile }.count() }.toSortedMap(reverseOrder()).values
        val done = ArrayList<ArrayList<Pair<File, File>>>()
        val parked = LinkedHashMap<File, Parked>()
        val marks = HashMap<File, FileMark>()
        try {
            for (level in levels) {
                done += ArrayList<Pair<File, File>>()
                renameLevel(level, done.last(), parked, marks, own)
                unpark(parked, done.last(), marks)
            }
        } catch (e: CancellationException) {
            for (level in done.asReversed()) {
                stepAside(level, parked, marks)
                unpark(parked, level, marks)
            }
            throw e
        } finally {
            val all = done.flatten()
            val names = all.toMap()
            // Where a path leads now that folders above it may have new names as well.
            fun now(file: File): File {
                val parent = file.parentFile?.let(::now)
                val name = names[file]?.name ?: file.name
                return if (parent == null || (parent == file.parentFile && name == file.name)) file else File(parent, name)
            }
            val ends = all.map { (from, to) -> File(now(to.parentFile!!), to.name) to File(now(from.parentFile!!), from.name) }
            results += ends.map { it.first }
            if (all.isNotEmpty()) undo = TaskSpec.Rename(ends, all.zip(ends).mapNotNull { (old, new) -> marks[old.second]?.let { new.first to it } }.toMap())
        }
    }

    /** A file on its way to another name, and what it was when it got the one it waits under. */
    private class Parked(val via: File, private val mark: FileMark?) {
        fun check() { if (mark?.holds(via) != true) throw FileFaultException(FileFault.CHANGED, via.path) }
    }

    private fun park(file: File, via: File): Parked {
        java.nio.file.Files.move(file.toPath(), via.toPath())
        val mark = FileMark.of(via)
        return Parked(via, mark?.renamed(via)?.takeIf { it.holds(via) } ?: mark)
    }

    /** Names that swap, shift along, or only change case need a step through a name nothing uses, kept in [parked]. */
    private fun renameLevel(items: List<Pair<File, File>>, done: MutableList<Pair<File, File>>, parked: MutableMap<File, Parked>, marks: MutableMap<File, FileMark>, own: Map<File, FileMark>) {
        val sources = items.map { it.first.path.lowercase() }.toSet()
        val targets = items.map { it.second.path.lowercase() }.toSet()
        val ready = items.filterIndexed { index, (from, to) ->
            checkpoint()
            try {
                FileNames.problem(to.name, to.parentFile)?.let { throw FileFaultException(it) }
                if (to.path.lowercase() !in sources && FileNames.exists(to)) throw FileFaultException(FileFault.EXISTS)
                if (from.path.lowercase() in targets) {
                    val via = File(from.parentFile, ".droiddeck-rename-$id-$index")
                    parked[from] = FileNames.naming {
                        known(from, own)
                        park(from, via)
                    }
                }
                true
            } catch (e: Exception) {
                failed(from.path, e)
                false
            }
        }
        for ((from, to) in ready) {
            checkpoint()
            onItem(to.name)
            try {
                if (FileNames.exists(to)) throw FileFaultException(FileFault.EXISTS)
                FileNames.naming {
                    parked[from]?.check()
                    val now = parked[from]?.via ?: from
                    own[from]?.let { known(now, mapOf(now to it)) }
                    java.nio.file.Files.move(now.toPath(), to.toPath())
                    FileMark.of(to)?.let { marks[to] = it.renamed(to) }
                }
                parked.remove(from)
                done += from to to
            } catch (e: Exception) {
                failed(from.path, e)
            }
        }
    }

    /** All of them step aside first: a new name can be the old name of a file that has yet to go back. */
    private fun stepAside(done: MutableList<Pair<File, File>>, parked: MutableMap<File, Parked>, marks: Map<File, FileMark>) {
        done.toList().forEachIndexed { index, pair ->
            val (from, to) = pair
            val via = File(from.parentFile, ".droiddeck-rename-$id-back-$index")
            try {
                parked[from] = FileNames.naming {
                    known(to, marks)
                    park(to, via)
                }
                done -= pair
            } catch (e: Exception) {
                failures += TaskFailure(to.path, FileFault.of(e), e.message)
            }
        }
    }

    /** Where the old name is taken by now, the file gets another one, which counts as a rename that can be undone. */
    private fun unpark(parked: MutableMap<File, Parked>, done: MutableList<Pair<File, File>>, marks: MutableMap<File, FileMark>) {
        for ((from, one) in parked) {
            try {
                FileNames.naming {
                    one.check()
                    val placed = FileNames.put(one.via, from, over = false)
                    if (placed != from) {
                        done += from to placed
                        FileMark.of(placed)?.let { marks[placed] = it.renamed(placed) }
                    }
                }
            } catch (e: Exception) {
                failures += TaskFailure(one.via.path, FileFault.of(e), e.message)
            }
        }
        parked.clear()
    }

    /** Another app's folder takes no writing, so [fill] makes everything elsewhere and the shell puts it in [dest]. */
    private fun throughShell(dest: File, ownFolder: Boolean, fill: (File) -> Unit) {
        val whole = ownFolder || !ProtectedFiles.exists(context, dest)
        val stage = ProtectedFiles.staging(context)
        val marks = LinkedHashMap<File, FileMark>()
        try {
            this.stage = stage
            try { fill(stage) } finally { this.stage = null }
            val items = if (whole) listOf(stage to dest) else stage.listFiles().orEmpty().map { it to File(dest, it.name) }
            for ((from, to) in items) {
                checkpoint()
                try {
                    val placed = ProtectedFiles.transfer(context, from, to, move = false) { cancelled }
                    marks[placed.file] = placed.mark
                    results += placed.file
                } catch (e: Exception) {
                    failed(to.path, e)
                }
                changed()
            }
        } finally {
            FileOps.delete(stage)
            if (marks.isNotEmpty()) undo = TaskSpec.Trash(emptyList(), marks.keys.toList(), marks)
        }
    }

    private fun extract(spec: TaskSpec.Extract) {
        if (ProtectedFiles.covers(spec.dest)) return throughShell(spec.dest, spec.ownFolder) { unpack(spec, it) }
        val made = !spec.dest.exists()
        if (!spec.dest.isDirectory && !spec.dest.mkdirs()) throw FileFaultException(FileFault.NO_ACCESS, spec.dest.path)
        if (made) made(spec.dest, spec.dest, replaced = false)
        var whole = false
        try {
            unpack(spec, spec.dest)
            results += spec.dest
            whole = true
        } finally {
            val left = whole || !made || !spec.dest.delete()
            if (left && tops.isNotEmpty()) undo = marked(tops.toList())
        }
    }

    private fun unpack(spec: TaskSpec.Extract, dest: File) {
        var password = spec.password
        while (true) {
            try {
                if (Archives.listsCheaply(spec.archive)) {
                    val items = Archives.list(context, spec.archive, password).filter { !it.isDirectory && Archives.picked(it.path, spec.pick) }
                    totalBytes = items.sumOf { it.size.coerceAtLeast(0) }
                    totalItems = items.size
                    if (dest.usableSpace in 1 until totalBytes) throw FileFaultException(FileFault.NO_SPACE)
                }
                doneBytes = 0
                doneItems = 0
                return Archives.extract(context, spec.archive, dest, password, spec.pick, spec.base, this)
            } catch (e: ArchiveException) {
                val wrong = e.reason == ArchiveException.Reason.WRONG_PASSWORD
                if (!wrong && e.reason != ArchiveException.Reason.PASSWORD_NEEDED) throw e
                password = ask(TaskQuestion.Password(spec.archive.name, wrong)) as String
            }
        }
    }

    private fun receive(spec: TaskSpec.Import) {
        if (ProtectedFiles.covers(spec.dest)) return throughShell(spec.dest, ownFolder = false) { stage -> bringIn(spec, stage) }
        if (!spec.dest.isDirectory && !spec.dest.mkdirs()) throw FileFaultException(FileFault.NO_ACCESS, spec.dest.path)
        try {
            incoming = spec.dest
            results += bringIn(spec, spec.dest)
        } finally {
            if (tops.isNotEmpty()) undo = marked(tops.toList())
        }
    }

    private fun bringIn(spec: TaskSpec.Import, dest: File): List<File> {
        val known = spec.uris.map { it to SharedFiles.describe(context, it) }
        totalBytes = if (known.all { it.second.size >= 0 }) known.sumOf { it.second.size } else 0
        totalItems = known.size
        if (dest.usableSpace in 1 until totalBytes) throw FileFaultException(FileFault.NO_SPACE)
        val came = ArrayList<File>()
        for ((uri, info) in known) {
            checkpoint()
            onItem(info.name)
            try {
                val target = place(File(dest, info.name), info.size.coerceAtLeast(0), info.modified) ?: continue
                val input = context.contentResolver.openInputStream(uri) ?: throw FileFaultException(FileFault.MISSING)
                came += input.use { Archives.write(it, target, this) }
            } catch (e: Exception) {
                failed(info.name, e)
            }
        }
        return came
    }

    private fun compress(spec: TaskSpec.Compress) {
        val (bytes, items) = FileTransfer(this, ::failed, changed).measure(Archives.named(spec.sources).map { it.first })
        totalBytes = bytes
        totalItems = items
        val target = FileNames.free(spec.target)
        val mark = Archives.pack(spec.sources, target, spec.format, spec.level, spec.password, this)
        results += target
        undo = TaskSpec.Trash(listOf(target), marks = listOfNotNull(mark?.let { target to it }).toMap())
    }
}
