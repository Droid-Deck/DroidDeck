package com.droiddeck.launcher.stores.download

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.stores.StoreInstalls
import com.droiddeck.launcher.stores.StoresState
import java.util.concurrent.atomic.AtomicBoolean

object DownloadQueue {
    private const val TAG = "StoreDownloads"
    private const val REMOVAL_WAIT_MS = 30_000L

    interface DownloadJob {
        fun run(handle: JobHandle): String?
        fun cancel(deleteFiles: Boolean)
    }

    class JobHandle internal constructor(val key: String, internal val cancelled: AtomicBoolean) {
        val isCancelled: Boolean get() = cancelled.get()
        fun stage(stage: DownloadStage, detail: String = "") = enter(key, stage, stripSpeed(detail))
        fun stageProgress(done: Long, total: Long, items: Int = 0, itemsTotal: Int = 0, bytes: Boolean = false) = stageCount(key, done, total, items, itemsTotal, bytes)
        fun diskSize(bytes: Long) = update(key) { if (bytes > 0) it.copy(diskBytes = bytes) else it }
        fun progress(bytesDone: Long, bytesTotal: Long, detail: String? = null, @Suppress("UNUSED_PARAMETER") speedBps: Long = -1L) = measure(key, bytesDone, bytesTotal, detail?.let(::stripSpeed))
        fun log(line: String) = StoresState.logLine(line)
        fun interruptible(value: Boolean) = update(key) {
            check(value || !cancelled.get()) { "The operation was paused before installer application" }
            it.copy(interruptible = value)
        }
        fun maintenance(reusedBytes: Long, appliedBytes: Long) = update(key) { it.copy(reusedBytes = reusedBytes, appliedBytes = appliedBytes) }
    }

    private fun stripSpeed(s: String): String = s.replace(Regex("\\s+\\S+ [KMG]B/s\\s*$"), "").trimEnd()

    private fun enter(key: String, stage: DownloadStage, detail: String) {
        synchronized(lock) {
            val item = items[key] ?: return
            val moved = item.entry.stage != stage || item.entry.state != DownloadState.RUNNING
            transitionLocked(item, stage)
            item.entry = item.entry.copy(detail = detail.ifEmpty { item.entry.detail }, state = DownloadState.RUNNING)
            publishLocked(progressOnly = !moved)
        }
    }

    private fun transitionLocked(item: Item, stage: DownloadStage) {
        val e = item.entry
        if (e.stage == stage) return
        item.speedAt = 0L; item.speedBytes = 0L; item.speedEwma = 0.0
        val passed = e.stagesPassed or (1 shl e.stage.ordinal)
        // Streaming installers (GOG) alternate between DOWNLOAD and INSTALL; the install count lives on across the swaps.
        val streaming = e.stage in STREAMED && stage in STREAMED && (passed and (1 shl DownloadStage.INSTALL.ordinal)) != 0
        item.entry = if (streaming) e.copy(stage = stage, stagesPassed = passed, speedBps = 0, etaSeconds = -1)
        else e.copy(
            stage = stage, stagesPassed = passed, speedBps = 0, etaSeconds = -1,
            stageDone = 0, stageTotal = 0, stageItems = 0, stageItemsTotal = 0,
        )
    }

    private const val SPEED_WINDOW_MS = 3000.0
    private val STREAMED = setOf(DownloadStage.DOWNLOAD, DownloadStage.INSTALL)

    private fun stageCount(key: String, done: Long, total: Long, files: Int, filesTotal: Int, bytes: Boolean) {
        synchronized(lock) {
            val item = items[key] ?: return
            val e = item.entry
            var speed = e.speedBps
            if (bytes) speed = sample(item, done)
            val eta = if (bytes && speed > 0 && total > done) (total - done) / speed else -1L
            item.entry = e.copy(stageDone = done, stageTotal = total, stageItems = files, stageItemsTotal = filesTotal, speedBps = if (bytes) speed else 0, etaSeconds = eta)
            publishLocked(progressOnly = true)
        }
    }

    private fun sample(item: Item, done: Long): Long {
        val now = System.currentTimeMillis()
        if (item.speedAt == 0L) { item.speedAt = now; item.speedBytes = done; return item.speedEwma.toLong() }
        val dt = now - item.speedAt
        if (dt >= 250) {
            val inst = (done - item.speedBytes).coerceAtLeast(0) * 1000.0 / dt
            val alpha = 1.0 - Math.exp(-dt / SPEED_WINDOW_MS)
            item.speedEwma = if (item.speedEwma <= 0.0) inst else item.speedEwma + (inst - item.speedEwma) * alpha
            item.speedAt = now; item.speedBytes = done
        }
        return item.speedEwma.toLong()
    }

    private fun measure(key: String, bytesDone: Long, bytesTotal: Long, detail: String?) {
        synchronized(lock) {
            val item = items[key] ?: return
            transitionLocked(item, DownloadStage.DOWNLOAD)
            val e = item.entry
            val done = if (bytesDone >= 0) bytesDone else e.bytesDone
            val total = if (bytesTotal > 0) bytesTotal else e.bytesTotal
            if (bytesDone >= 0) sample(item, done)
            val speed = item.speedEwma.toLong()
            val eta = if (speed > 0 && total > done) (total - done) / speed else -1L
            val moved = e.stage != DownloadStage.DOWNLOAD || e.state != DownloadState.RUNNING
            item.entry = e.copy(state = DownloadState.RUNNING, stage = DownloadStage.DOWNLOAD, bytesDone = done, bytesTotal = total, detail = detail ?: e.detail, speedBps = speed, etaSeconds = eta)
            publishLocked(progressOnly = !moved)
        }
    }

    private class Item(var entry: DownloadEntry, val factory: (() -> DownloadJob)? = null, val retry: (() -> Unit)? = null, var job: DownloadJob? = null, val cancelled: AtomicBoolean = AtomicBoolean(false), var pauseRequested: Boolean = false) {
        var speedAt = 0L
        var speedBytes = 0L
        var speedEwma = 0.0
    }

    private val lock = Any()
    private val cancelling = HashSet<String>()
    private val items = LinkedHashMap<String, Item>()
    private val heldPaused = HashSet<String>()
    private val removing = HashSet<String>()
    private val cleaningUp = HashMap<String, Int>()

    fun holdForRemoval(key: String): Boolean = synchronized(lock) {
        val item = items[key]
        if (item?.entry?.isActive == true || item?.job != null || key in cleaningUp || key in removing || key in cancelling) {
            return@synchronized false
        }
        removing.add(key)
        true
    }

    fun releaseRemoval(key: String) { synchronized(lock) { removing.remove(key); (lock as Object).notifyAll() } }

    fun stopForRemoval(context: Context, key: String): Boolean {
        if (synchronized(lock) { busyLocked(key) }) cancel(context, key)
        val deadline = android.os.SystemClock.uptimeMillis() + REMOVAL_WAIT_MS
        return synchronized(lock) {
            while (true) {
                val busy = busyLocked(key)
                if (!busy && key !in cleaningUp && key !in removing && key !in cancelling) break
                val left = deadline - android.os.SystemClock.uptimeMillis()
                if (busy && left <= 0) return@synchronized false
                (lock as Object).wait(if (busy) left else 0L)
            }
            removing.add(key)
            true
        }
    }

    private fun busyLocked(key: String): Boolean = items[key].let { it?.entry?.isActive == true || it?.job != null }

    private fun beginCleanup(key: String): Boolean = synchronized(lock) {
        if (key in removing) return@synchronized false
        cleaningUp.merge(key, 1, Int::plus)
        true
    }

    private fun holdCleanup(key: String) { synchronized(lock) { cleaningUp.merge(key, 1, Int::plus) } }

    private fun endCleanup(key: String) {
        synchronized(lock) {
            cleaningUp.computeIfPresent(key) { _, n -> (n - 1).takeIf { it > 0 } }
            (lock as Object).notifyAll()
        }
    }

    private fun cleanUpLater(context: Context, key: String, name: String, work: () -> Unit) {
        Thread({
            try {
                val deleting = ArrayList<Thread>()
                try { StoreInstalls.collectingDiscards(deleting, work) } finally { deleting.forEach { it.join() } }
            } finally {
                endCleanup(key)
                advance(context)
            }
        }, name).start()
    }

    fun holdPaused(key: String) = synchronized(lock) { heldPaused.add(key) }
    fun dropHeld(key: String) = synchronized(lock) { heldPaused.remove(key) }
    private var running = 0

    fun parallel(context: Context): Int = SessionPrefs.gameStoresParallel(context)

    @JvmStatic
    fun workerFactory(name: String): java.util.concurrent.ThreadFactory {
        val n = java.util.concurrent.atomic.AtomicInteger()
        return java.util.concurrent.ThreadFactory { r ->
            Thread({
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                r.run()
            }, "$name-${n.incrementAndGet()}")
        }
    }

    fun setParallel(context: Context, count: Int) {
        SessionPrefs.setGameStoresParallel(context, count)
        advance(context.applicationContext)
    }

    fun entry(key: String): DownloadEntry? = synchronized(lock) { items[key]?.entry }

    fun isActive(key: String): Boolean = entry(key)?.isActive == true

    fun isCancelling(key: String): Boolean = synchronized(lock) { key in cancelling }

    internal fun cleanupFinished(key: String?) {
        if (key == null) return
        synchronized(lock) {
            cancelling.remove(key)
            (lock as Object).notifyAll()
        }
    }

    fun anyActive(): Boolean = synchronized(lock) { items.values.any { it.entry.isActive } }

    fun enqueue(context: Context, entry: DownloadEntry, onAccepted: (() -> Unit)? = null, factory: () -> DownloadJob): Boolean {
        val app = context.applicationContext
        synchronized(lock) {
            val cleanupKey = entry.cleanupKey
            if (cleanupKey != null && isCancelling(cleanupKey)) {
                Log.i(TAG, "${entry.key}: previous cancellation is still cleaning up")
                return false
            }
            if (entry.key in removing) { Log.i(TAG, "${entry.key}: being uninstalled"); return false }
            items[entry.key]?.let { if (it.entry.isActive) { Log.i(TAG, "${entry.key}: already queued"); return false } }
            items.remove(entry.key)
            // The callback records the task's ownership snapshot; run it before advance() can see the item.
            onAccepted?.invoke()
            val state = if (heldPaused.remove(entry.key)) DownloadState.PAUSED else DownloadState.QUEUED
            items[entry.key] = Item(entry.copy(state = state, stage = DownloadStage.MANIFEST, startedAt = System.currentTimeMillis()), factory)
            renumber()
        }
        StoresState.logLine("${entry.store.label}: queued \"${entry.name}\"" + if (entry.bytesTotal > 0) " (${com.droiddeck.launcher.stores.formatBytes(entry.bytesTotal)})" else "")
        publish(app)
        advance(app)
        return true
    }

    // Wait until the queue snapshot has the start boundary before the native
    // installer can create a publication receipt. Ordinary snapshots stay async.
    internal fun checkpointXboxStart() {
        val saved = synchronized(lock) { SavedQueue.save(items.values.map { it.entry }) }
        check(saved?.get() == true) { "Could not save Xbox install progress." }
    }

    /** Waits until the queue snapshot, including state remembered just before, is on disk. */
    internal fun checkpoint() {
        val saved = synchronized(lock) { SavedQueue.save(items.values.filterNot { it.cancelled.get() && !it.pauseRequested }.map { it.entry }) }
        check(saved == null || saved.get() == true) { "Could not save the download queue." }
    }

    fun recordFailed(context: Context, entry: DownloadEntry, error: String, retry: (() -> Unit)? = null) {
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (items[entry.key]?.entry?.isActive == true) return
            items.remove(entry.key)
            heldPaused.remove(entry.key)
            items[entry.key] = Item(
                entry.copy(
                    state = DownloadState.FAILED,
                    error = error,
                    speedBps = 0,
                    etaSeconds = -1,
                    startedAt = now,
                    finishedAt = now
                ),
                retry = retry
            )
            renumber()
            publishLocked()
        }
        StoresState.logLine("${entry.store.label}: \"${entry.name}\" failed: $error")
        StoreDownloadService.ended(app, entry.copy(state = DownloadState.FAILED, error = error), installed = false, gamesKey = null)
    }

    fun pause(key: String) {
        val item = synchronized(lock) { items[key] } ?: return
        synchronized(lock) {
            if (!item.entry.interruptible) return
            if (item.entry.state == DownloadState.QUEUED) { item.entry = item.entry.copy(state = DownloadState.PAUSED, queuePosition = 0); renumber(); publishLocked(); return }
            if (item.entry.state != DownloadState.RUNNING) return
            if (item.cancelled.get() && !item.pauseRequested) return // a destructive cancel already owns the job
            item.pauseRequested = true
            item.cancelled.set(true)
            item.job?.cancel(deleteFiles = false)
        }
        StoresState.logLine("paused \"${item.entry.name}\"")
    }

    fun resume(context: Context, key: String) {
        val app = context.applicationContext
        val retry: (() -> Unit)?
        synchronized(lock) {
            val item = items[key] ?: return
            if (key in removing) return
            if (item.entry.state != DownloadState.PAUSED && item.entry.state != DownloadState.FAILED) return
            retry = item.retry
            if (retry == null && item.factory == null) return
            items.remove(key)
            if (retry == null) {
                items[key] = Item(item.entry.copy(state = DownloadState.QUEUED, speedBps = 0, etaSeconds = -1, error = null, startedAt = System.currentTimeMillis()), item.factory)
            }
            renumber()
            publishLocked()
        }
        if (retry != null) { retry(); return }
        StoresState.logLine("resumed \"${entry(key)?.name}\"")
        advance(app)
    }

    fun retry(context: Context, key: String) = resume(context, key)

    fun cancel(context: Context, key: String) {
        val app = context.applicationContext
        val item: Item
        val wasRunning: Boolean
        var cleanupKey: String? = null
        var cleanup = false
        var awaitDeletion: List<Thread> = emptyList()
        synchronized(lock) {
            item = items[key] ?: return
            if (!item.entry.interruptible) return
            val candidate = item.entry.cleanupKey?.takeIf { item.factory != null }
            if (candidate != null && !cancelling.add(candidate)) {
                Log.i(TAG, "$key: already cancelling")
                return
            }
            cleanupKey = candidate
            wasRunning = item.entry.state == DownloadState.RUNNING
            if (wasRunning) {
                item.pauseRequested = false
                item.cancelled.set(true)
                val deleting = StoreInstalls.collectingDiscards {
                    if (runCatching { item.job?.cancel(deleteFiles = true) }.isFailure) cleanupFinished(cleanupKey)
                }
                // Persist the cancellation now: the worker may take a while to stop and the process may not outlive it.
                // The job has already written its own cleanup record, so a stop between the two cannot lose the registration.
                saveLocked()
                if (deleting.isNotEmpty()) { holdCleanup(key); awaitDeletion = deleting }
            }
            if (!wasRunning) {
                cleanup = beginCleanup(key)
                if (!cleanup) cleanupFinished(cleanupKey)
                item.entry = item.entry.copy(state = DownloadState.CANCELLED, queuePosition = 0, finishedAt = System.currentTimeMillis())
                renumber()
                publishLocked()
            }
        }
        if (!wasRunning && cleanup) {
            cleanUpLater(app, key, "store-dl-cancel") {
                if (runCatching { item.factory?.invoke()?.cancel(deleteFiles = true) }.isFailure) cleanupFinished(cleanupKey)
            }
        }
        if (awaitDeletion.isNotEmpty()) cleanUpLater(app, key, "store-dl-cancel-wait") { awaitDeletion.forEach { it.join() } }
        StoresState.logLine("cancelled \"${item.entry.name}\"")
        StoreDownloadService.finish(app, key)
        advance(app)
        Thread({ Thread.sleep(3000); synchronized(lock) { if (items[key]?.entry?.state == DownloadState.CANCELLED) { items.remove(key); publishLocked() } } }, "store-dl-cancelled").start()
    }

    fun clear(context: Context, key: String) {
        val app = context.applicationContext
        val item: Item
        var cleanupKey: String? = null
        var cleanup = false
        synchronized(lock) {
            item = items[key] ?: return
            if (item.entry.state == DownloadState.RUNNING || item.entry.state == DownloadState.QUEUED) return
            if (item.entry.state == DownloadState.FAILED || item.entry.state == DownloadState.PAUSED) {
                val candidate = item.entry.cleanupKey?.takeIf { item.factory != null }
                if (candidate == null || cancelling.add(candidate)) {
                    cleanup = beginCleanup(key)
                    if (cleanup) cleanupKey = candidate else cleanupFinished(candidate)
                }
            }
            items.remove(key)
            publishLocked()
        }
        if (cleanup) cleanUpLater(app, key, "store-dl-clear") {
            if (runCatching { item.factory?.invoke()?.cancel(deleteFiles = true) }.isFailure) cleanupFinished(cleanupKey)
        }
        StoreDownloadService.finish(app, key)
    }

    fun dismissFinished() {
        synchronized(lock) {
            items.entries.removeAll { !it.value.entry.isActive }
            publishLocked()
        }
    }

    fun dismiss(key: String) {
        synchronized(lock) {
            val item = items[key] ?: return
            if (item.entry.isActive) return
            items.remove(key)
            publishLocked()
        }
    }

    private fun renumber() {
        var pos = 1
        for (item in items.values) if (item.entry.state == DownloadState.QUEUED) item.entry = item.entry.copy(queuePosition = pos++)
    }

    private fun update(key: String, transform: (DownloadEntry) -> DownloadEntry) {
        synchronized(lock) {
            val item = items[key] ?: return
            item.entry = transform(item.entry)
            publishLocked()
        }
    }

    private fun publish(context: Context) { synchronized(lock) { publishLocked() }; StoreDownloadService.sync(context) }

    private const val PROGRESS_PUBLISH_MS = 250L
    private var lastPublishAt = 0L
    private var publishPending = false
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    /** A cancelled running job stays RUNNING until its worker stops; it must not come back after a process stop meanwhile. */
    private fun saveLocked() {
        SavedQueue.save(items.values.filterNot { it.cancelled.get() && !it.pauseRequested }.map { it.entry })
    }

    private fun publishLocked(progressOnly: Boolean = false) {
        val now = android.os.SystemClock.uptimeMillis()
        if (progressOnly) {
            val wait = lastPublishAt + PROGRESS_PUBLISH_MS - now
            if (wait > 0) {
                if (!publishPending) {
                    publishPending = true
                    main.postDelayed({ synchronized(lock) { publishPending = false; publishLocked() } }, wait)
                }
                return
            }
        }
        lastPublishAt = now
        if (!progressOnly) saveLocked()
        val list = items.values.map { it.entry }.sortedByDescending { it.startedAt }
        StoresState.post { StoresState.publishDownloads(list) }
    }

    private fun advance(context: Context) {
        while (true) {
            val next: Item
            synchronized(lock) {
                if (running >= parallel(context)) return
                next = items.values.firstOrNull { it.entry.state == DownloadState.QUEUED && it.entry.key !in cleaningUp } ?: return
                running++
                next.entry = next.entry.copy(state = DownloadState.RUNNING, stage = DownloadStage.MANIFEST, queuePosition = 0)
                renumber()
                publishLocked()
            }
            StoreDownloadService.start(context)
            Thread({ runItem(context, next) }, "store-dl-${next.entry.key}").start()
        }
    }

    private fun runItem(context: Context, item: Item) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
        val handle = JobHandle(item.entry.key, item.cancelled)
        var result: String? = null
        var error: String? = null
        try {
            val job = checkNotNull(item.factory).invoke()
            var cancelled = false
            var paused = false
            synchronized(lock) {
                item.job = job
                cancelled = item.cancelled.get()
                paused = item.pauseRequested
            }
            StoresState.logLine("${item.entry.store.label}: fetching manifest for \"${item.entry.name}\"")
            val deleting = ArrayList<Thread>()
            try {
                StoreInstalls.collectingDiscards(deleting) {
                    if (cancelled) {
                        try {
                            job.cancel(deleteFiles = !paused)
                        } catch (t: Throwable) {
                            synchronized(lock) { cleanupFinished(item.entry.cleanupKey) }
                            throw t
                        }
                    }
                    result = job.run(handle)
                }
            } finally {
                if (deleting.isNotEmpty()) {
                    holdCleanup(item.entry.key)
                    cleanUpLater(context, item.entry.key, "store-dl-run-discard") { deleting.forEach { it.join() } }
                }
            }
            if (result == null && !item.cancelled.get()) error = "install failed"
        } catch (t: Throwable) {
            error = t.message ?: t.javaClass.simpleName
            Log.w(TAG, "${item.entry.key} failed", t)
            synchronized(lock) {
                if (item.job == null) cleanupFinished(item.entry.cleanupKey)
            }
        }
        synchronized(lock) {
            running--
            val now = System.currentTimeMillis()
            item.entry = when {
                item.cancelled.get() && item.pauseRequested -> item.entry.copy(state = DownloadState.PAUSED, speedBps = 0, etaSeconds = -1)
                item.cancelled.get() -> item.entry.copy(state = DownloadState.CANCELLED, finishedAt = now, speedBps = 0, etaSeconds = -1)
                result != null -> item.entry.copy(state = DownloadState.INSTALLED, stage = DownloadStage.DONE, installPath = result, bytesDone = item.entry.bytesTotal, speedBps = 0, etaSeconds = -1, finishedAt = now)
                else -> item.entry.copy(state = DownloadState.FAILED, error = error, speedBps = 0, etaSeconds = -1, finishedAt = now)
            }
            item.job = null
            publishLocked()
            (lock as Object).notifyAll()
        }
        when (item.entry.state) {
            DownloadState.INSTALLED -> {
                StoresState.logLine("installed \"${item.entry.name}\" → ${result}")
                StoresState.notifyLibraryChanged(context)
                // A job from another tab (a Recomps copy or download) opens that tab; a store install opens its game.
                val games = item.entry.origin?.substringBefore(':') ?: runCatching {
                    com.droiddeck.launcher.frontend.LibraryCache.load(context).firstOrNull { it.gameFiles?.absolutePath == result }?.let { "app:${it.appId}" }
                }.getOrNull()
                StoreDownloadService.ended(context, item.entry, installed = true, gamesKey = games)
            }
            DownloadState.FAILED -> {
                StoresState.logLine("${item.entry.store.label}: \"${item.entry.name}\" failed: $error")
                StoreDownloadService.ended(context, item.entry, installed = false, gamesKey = null)
            }
            DownloadState.CANCELLED -> StoresState.notifyLibraryChanged(context)
            else -> {}
        }
        StoreDownloadService.finish(context, item.entry.key)
        advance(context)
    }
}
