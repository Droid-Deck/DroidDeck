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

internal sealed interface TaskSpec {
    data class Transfer(val items: List<Pair<File, File>>, val move: Boolean) : TaskSpec
    data class Trash(val files: List<File>) : TaskSpec
    data class Delete(val files: List<File>) : TaskSpec
    data class Restore(val ids: List<String>) : TaskSpec
    data class Rename(val items: List<Pair<File, File>>) : TaskSpec
    data class Extract(val archive: File, val dest: File, val pick: Set<String>? = null, val base: String = "", val password: String? = null) : TaskSpec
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
    private var cancelled = false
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
    private val written = HashSet<String>()
    private var lastPublish = 0L
    private var sampleAt = 0L
    private var sampleBytes = 0L

    fun view(): TaskView {
        val (name, count, dest) = when (spec) {
            is TaskSpec.Transfer -> Triple(spec.items.firstOrNull()?.first?.name.orEmpty(), spec.items.size, spec.items.firstOrNull()?.second?.parentFile)
            is TaskSpec.Trash -> Triple(spec.files.firstOrNull()?.name.orEmpty(), spec.files.size, null)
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
        show()
    }

    override fun skipped(path: String, why: FileFault) {
        failures += TaskFailure(path, why)
    }

    private fun failed(path: String, error: Throwable) {
        if (error is CancellationException) throw error
        failures += TaskFailure(path, FileFault.of(error), error.message)
    }

    override fun place(target: File, size: Long, modified: Long): File? {
        if (!FileNames.exists(target) || target.path in written) return target.also { written += it.path }
        val folder = target.isDirectory
        val choice = standing?.takeUnless { folder && it != ConflictChoice.SKIP } ?: run {
            val asked = TaskQuestion.Conflict(target.name, target.parentFile ?: target, size, modified, if (folder) -1 else target.length(), target.lastModified(), !folder)
            val answer = ask(asked) as ConflictAnswer
            if (answer.forAll) standing = answer.choice
            answer.choice
        }
        val place = when (choice) {
            ConflictChoice.OVERWRITE -> if (folder) FileNames.free(target) else target
            // Shared storage and FAT keep times to two seconds.
            ConflictChoice.NEWER -> target.takeIf { !folder && modified > target.lastModified() + 2000 }
            ConflictChoice.KEEP_BOTH -> FileNames.free(target)
            ConflictChoice.SKIP -> null
        }
        if (place == null) {
            leftOut++
            onBytes(size.coerceAtLeast(0))
        } else written += place.path
        return place
    }

    fun run() {
        try {
            checkpoint()
            state = TaskState.RUNNING
            show(force = true)
            when (spec) {
                is TaskSpec.Transfer -> transfer(spec)
                is TaskSpec.Trash -> trash(spec.files)
                is TaskSpec.Delete -> delete(spec.files)
                is TaskSpec.Restore -> restore(spec.ids)
                is TaskSpec.Rename -> rename(spec.items)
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
        val guarded = spec.items.filter { ProtectedFiles.covers(it.first) || ProtectedFiles.covers(it.second) }
        val plain = spec.items - guarded.toSet()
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
                val fresh = !FileNames.exists(to)
                val landed = if (spec.move) mover.move(from, to) else mover.copy(from, to)
                if (landed != null) {
                    results += landed
                    if (fresh || landed != to) moved += from to landed
                }
                changed()
            }
            for ((from, to) in guarded) {
                checkpoint()
                current = from.name
                show(force = true)
                try {
                    val target = if (ProtectedFiles.exists(context, to)) FileNames.free(to) { ProtectedFiles.exists(context, it) } else to
                    ProtectedFiles.transfer(context, from, target, spec.move)
                    results += target
                } catch (e: Exception) {
                    failed(from.path, e)
                }
                changed()
            }
        } finally {
            mover.settle()
            undo = when {
                moved.isEmpty() -> null
                spec.move -> TaskSpec.Transfer(moved.map { it.second to it.first }, true)
                else -> TaskSpec.Trash(moved.map { it.second })
            }
        }
    }

    private val moved = ArrayList<Pair<File, File>>()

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

    private fun trash(files: List<File>) {
        val bins = FileTrash.bins(context)
        val ids = ArrayList<String>()
        try {
            each(files, { it.path }) { ids += FileTrash.put(it, bins).id }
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
                ProtectedFiles.delete(context, file)
            } catch (e: Exception) {
                failed(file.path, e)
            }
        }
    }

    private fun rename(items: List<Pair<File, File>>) {
        val sources = items.map { it.first.path.lowercase() }.toSet()
        val done = ArrayList<Pair<File, File>>()
        // Names that swap, shift along, or only change case need a step through a name nothing uses.
        val steps = items.map { (from, to) ->
            if (to.path.lowercase() in sources) Triple(from, File(from.parentFile, ".droiddeck-rename-$id-${items.indexOfFirst { it.first == from }}"), to) else Triple(from, null, to)
        }
        totalItems = items.size
        val parked = steps.map { (from, via, to) ->
            checkpoint()
            var held = from
            try {
                if (via != null) {
                    java.nio.file.Files.move(from.toPath(), via.toPath())
                    held = via
                }
            } catch (e: Exception) {
                failed(from.path, e)
                return@map null
            }
            Triple(from, held, to)
        }
        for ((from, held, to) in parked.filterNotNull()) {
            onItem(to.name)
            try {
                FileNames.problem(to.name, to.parentFile)?.let { throw FileFaultException(it) }
                if (FileNames.exists(to)) throw FileFaultException(FileFault.EXISTS)
                java.nio.file.Files.move(held.toPath(), to.toPath())
                done += from to to
                results += to
            } catch (e: Exception) {
                if (held != from) runCatching { java.nio.file.Files.move(held.toPath(), from.toPath()) }
                failed(from.path, e)
            }
        }
        if (done.isNotEmpty()) undo = TaskSpec.Rename(done.map { it.second to it.first })
    }

    private fun extract(spec: TaskSpec.Extract) {
        val made = !spec.dest.exists()
        if (!spec.dest.isDirectory && !spec.dest.mkdirs()) throw FileFaultException(FileFault.NO_ACCESS, spec.dest.path)
        var password = spec.password
        try {
            while (true) {
                try {
                    if (Archives.listsCheaply(spec.archive)) {
                        val items = Archives.list(context, spec.archive, password).filter { !it.isDirectory && Archives.picked(it.path, spec.pick) }
                        totalBytes = items.sumOf { it.size.coerceAtLeast(0) }
                        totalItems = items.size
                        if (spec.dest.usableSpace in 1 until totalBytes) throw FileFaultException(FileFault.NO_SPACE)
                    }
                    doneBytes = 0
                    doneItems = 0
                    Archives.extract(context, spec.archive, spec.dest, password, spec.pick, spec.base, this)
                    break
                } catch (e: ArchiveException) {
                    val wrong = e.reason == ArchiveException.Reason.WRONG_PASSWORD
                    if (!wrong && e.reason != ArchiveException.Reason.PASSWORD_NEEDED) throw e
                    password = ask(TaskQuestion.Password(spec.archive.name, wrong)) as String
                }
            }
            results += spec.dest
            if (made) undo = TaskSpec.Trash(listOf(spec.dest))
        } finally {
            if (made) spec.dest.delete()
        }
    }

    private fun receive(spec: TaskSpec.Import) {
        val made = ArrayList<File>()
        if (!spec.dest.isDirectory && !spec.dest.mkdirs()) throw FileFaultException(FileFault.NO_ACCESS, spec.dest.path)
        val known = spec.uris.map { it to SharedFiles.describe(context, it) }
        totalBytes = if (known.all { it.second.size >= 0 }) known.sumOf { it.second.size } else 0
        totalItems = known.size
        if (spec.dest.usableSpace in 1 until totalBytes) throw FileFaultException(FileFault.NO_SPACE)
        for ((uri, info) in known) {
            checkpoint()
            onItem(info.name)
            try {
                val wanted = File(spec.dest, info.name)
                val fresh = !FileNames.exists(wanted)
                val target = place(wanted, info.size.coerceAtLeast(0), info.modified) ?: continue
                val input = context.contentResolver.openInputStream(uri) ?: throw FileFaultException(FileFault.MISSING)
                input.use { Archives.write(it, target, this) }
                results += target
                if (fresh || target != wanted) made += target
            } catch (e: Exception) {
                failed(info.name, e)
            }
        }
        if (made.isNotEmpty()) undo = TaskSpec.Trash(made)
    }

    private fun compress(spec: TaskSpec.Compress) {
        val (bytes, items) = FileTransfer(this, ::failed, changed).measure(spec.sources)
        totalBytes = bytes
        totalItems = items
        val target = FileNames.free(spec.target)
        Archives.pack(spec.sources, target, spec.format, spec.level, spec.password, this)
        results += target
        undo = TaskSpec.Trash(listOf(target))
    }
}
