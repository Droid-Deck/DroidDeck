package com.droiddeck.launcher.ports

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.droiddeck.launcher.R
import com.droiddeck.launcher.core.Downloader
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoresState
import com.droiddeck.launcher.stores.download.DownloadEntry
import com.droiddeck.launcher.stores.download.DownloadQueue
import com.droiddeck.launcher.stores.download.DownloadStage
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

object PortsState {
    private const val TAG = "Ports"
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "ports").apply { isDaemon = true } }

    var ports by mutableStateOf<List<PortCatalog.Port>>(emptyList())
        private set
    var loading by mutableStateOf(false)
        private set
    var loaded by mutableStateOf(false)
        private set
    var found by mutableStateOf<Map<String, List<PortMatch.Found>>>(emptyMap())
        private set
    var installed by mutableStateOf<Map<String, PortApk.Installed>>(emptyMap())
    // Every installed build of each port; [installed] holds the first (the one DroidDeck last installed).
    var installedAll by mutableStateOf<Map<String, List<PortApk.Installed>>>(emptyMap())
        private set
    var packageConflicts by mutableStateOf<Map<String, Set<String>>>(emptyMap())
        private set
    var incompatible by mutableStateOf<Set<String>>(emptySet())
        private set
    var errors by mutableStateOf<Map<String, String>>(emptyMap())
        private set
    // Where each port's game files were last copied, keyed by [deliveryKey]. Kept across restarts, so a set-up port's
    // page reads as done.
    var delivered by mutableStateOf<Map<String, String>>(emptyMap())
        private set

    fun deliveryKey(portId: String, need: PortCatalog.DataNeed?) = "$portId|${need?.id ?: ""}"

    fun deliveredAny(portId: String, needs: List<PortCatalog.DataNeed> = emptyList(), apk: PortCatalog.Apk? = null) =
        delivered.any { (key, path) ->
            if (!key.startsWith("$portId|")) return@any false
            val need = needs.firstOrNull { deliveryKey(portId, it) == key }
            val incomplete = if (need?.wholeFolder == true) PortPartial.isTreePartial(partial, path) else isPartial(path)
            !incomplete && PortData.acceptsDelivery(path, need, apk)
        }

    var partial by mutableStateOf<Set<String>>(emptySet())
        private set

    fun isPartial(path: String) = PortPartial.isPartial(partial, path)

    private val partialLock = Any()
    private var pendingEdits = PortPartial.PendingEdits()
    private var partialVersion = 0L
    private var partialShown = 0L

    private fun partialFile(app: Context) = File(app.filesDir, "ports/partial.json")

    private fun readPartial(app: Context): Set<String> = runCatching {
        val json = org.json.JSONArray(String(android.util.AtomicFile(partialFile(app)).readFully()))
        (0 until json.length()).map { json.getString(it) }.toSet()
    }.getOrDefault(emptySet())

    private fun editPartial(app: Context, required: Boolean = false, edit: (Set<String>) -> Set<String>) {
        val (version, next) = synchronized(partialLock) {
            val before = readPartial(app)
            val next = edit(pendingEdits.applyTo(before))
            if (next == before) pendingEdits = PortPartial.PendingEdits()
            else runCatching {
                writeAtomic(partialFile(app), org.json.JSONArray(next.toList()).toString())
                // AtomicFile may log a failed replacement without throwing.
                if (required && readPartial(app) != next) throw java.io.IOException("partial mark was not saved")
            }.onSuccess { pendingEdits = PortPartial.PendingEdits() }
                .onFailure {
                    Log.w(TAG, "partial: $it")
                    if (required) throw it
                    pendingEdits = PortPartial.PendingEdits(added = next - before, removed = before - next)
                }
            ++partialVersion to next
        }
        main.post { if (version > partialShown) { partialShown = version; partial = next } }
    }

    private fun currentPartial(app: Context): Set<String> = synchronized(partialLock) {
        pendingEdits.applyTo(readPartial(app))
    }

    internal fun ensureCompleteSource(app: Context, plan: PortData.Plan, keepExistingZip: Boolean) {
        val current = currentPartial(app)
        if (keepExistingZip) {
            if (PortPartial.isTreePartial(current, plan.source.path)) {
                throw Refused(app.getString(R.string.ports_zip_source_incomplete))
            }
            return
        }
        val roots = plan.only.ifEmpty { listOf(plan.source) }
        if (roots.any { PortPartial.isTreePartial(current, it.path) }) {
            throw Refused(app.getString(R.string.ports_source_incomplete))
        }
    }

    internal fun markPartial(app: Context, path: String) = editPartial(app, required = true) { PortPartial.begin(it, path) }

    internal fun loadPartial(app: Context, prune: Boolean) =
        editPartial(app) { paths -> if (prune) PortPartial.prune(paths) { it.exists() || busy(it) } else paths }

    private fun writeAtomic(target: File, text: String) {
        val file = android.util.AtomicFile(target.apply { parentFile?.mkdirs() })
        val out = file.startWrite()
        try {
            out.write(text.toByteArray())
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
    }

    private fun deliveredFile(app: Context) = File(app.filesDir, "ports/delivered.json")

    // The saved records, and the keys whose folders are verified gone.
    private fun readDelivered(app: Context): Pair<Map<String, String>, Map<String, String>> = runCatching {
        val json = org.json.JSONObject(String(android.util.AtomicFile(deliveredFile(app)).readFully()))
        // A folder that is gone counts only when DroidDeck can see the whole of shared storage.
        val sees = runCatching { !com.droiddeck.launcher.files.AllFilesAccess.missing() }.getOrDefault(false)
        val all = json.keys().asSequence().associateWith { json.getString(it) }
        val gone = if (sees) all.filterValues { !File(it).exists() } else emptyMap()
        (all - gone.keys) to gone
    }.getOrDefault(emptyMap<String, String>() to emptyMap())

    // Which mark set each record, so a refresh that checked disk before it doesn't drop it.
    private var marks = 0L
    private val markedAt = mutableMapOf<String, Long>()

    internal fun markDelivered(app: Context, key: String, path: String, repaired: Set<File> = emptySet()) {
        editPartial(app) { PortPartial.finish(it, path, folder = File(path).isDirectory, repaired = repaired) }
        main.post {
            markedAt[key] = ++marks
            delivered = delivered + (key to path)
            val snapshot = delivered
            worker.execute {
                runCatching { writeAtomic(deliveredFile(app), org.json.JSONObject(snapshot).toString()) }.onFailure { Log.w(TAG, "delivered: $it") }
            }
        }
    }

    // An action held while the player grants a permission in Android's settings. It runs when they come back with it
    // granted, so the press that asked isn't lost; coming back without it drops the action.
    private var waiting: Pair<() -> Boolean, () -> Unit>? = null

    fun whenAllowed(granted: () -> Boolean, ask: () -> Unit, action: () -> Unit) {
        if (granted()) { waiting = null; action(); return }
        waiting = granted to action
        ask()
    }

    fun resumeWaiting() {
        val (granted, action) = waiting ?: return
        waiting = null
        // Declined: the rest of an Update all would only ask again.
        if (granted()) action() else queue.clear()
    }

    fun canInstall(context: Context) = com.droiddeck.launcher.update.SelfInstaller.canInstall(context)

    fun askInstalls(context: Context) {
        runCatching {
            context.startActivity(com.droiddeck.launcher.update.SelfInstaller.permissionIntent(context).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    // Each port's downloads and copies run in the Downloads queue, so they get its progress, speed, ETA, notification and
    // tab; these keys find them again. The rows borrow Steam as their store and carry "recomps:<port>" as their origin.
    enum class JobKind { APK, DATA, STORE }

    fun jobId(portId: String, kind: JobKind) = "recomps-${kind.name.lowercase()}-$portId"

    fun entry(portId: String, kind: JobKind): DownloadEntry? = StoresState.download("${Store.STEAM.id}:${jobId(portId, kind)}")

    fun active(portId: String, kind: JobKind): DownloadEntry? = entry(portId, kind)?.takeIf { it.isActive }

    fun origin(portId: String) = "recomps:$portId"

    fun cancel(context: Context, portId: String, kind: JobKind) {
        entry(portId, kind)?.let { DownloadQueue.cancel(context.applicationContext, it.key) }
    }

    private var again = false
    private var installedAgain = false


    fun refresh(context: Context, force: Boolean = false, offline: Boolean = false) {
        val app = context.applicationContext
        if (loading) {
            if (!offline) again = true
            return
        }
        loading = true
        val since = marks
        PortApk.onChanged = { main.post { refreshInstalled(app) } }
        PortApk.onFailed = { pkg, message -> main.post { ports.firstOrNull { pkg in it.packages }?.let { setError(it.id, message) } } }
        worker.execute {
            val list = runCatching { PortCatalog.load(app, force, offline) }.onFailure { Log.w(TAG, "load: $it") }.getOrDefault(emptyList())
            val copies = runCatching { PortMatch.copies(app) }.getOrDefault(emptyList())
            val index = PortMatch.Index(copies)
            val matches = list.associate { it.id to PortMatch.find(it, index) }.filterValues { it.isNotEmpty() }
            val scanned = list.associate { p -> p.id to PortApk.scanInstalled(app, p) }
            val all = scanned.mapValues { it.value.installed }.filterValues { it.isNotEmpty() }
            val conflicts = scanned.mapValues { it.value.packageConflicts }.filterValues { it.isNotEmpty() }
            val inst = all.mapValues { it.value.first() }
            val bad = PortApk.incompatible(app)
            val (copied, gone) = readDelivered(app)
            val sees = runCatching { !com.droiddeck.launcher.files.AllFilesAccess.missing() }.getOrDefault(false)
            loadPartial(app, prune = sees)
            main.post {
                ports = list; found = matches; installed = inst; installedAll = all; packageConflicts = conflicts; incompatible = bad
                // A record made since the check stays.
                delivered = copied + delivered.filter { (key, path) -> gone[key] != path || (markedAt[key] ?: 0) > since }
                loading = false; loaded = loaded || !offline
                if (installedAgain) { installedAgain = false; refreshInstalled(app) }
                if (again) { again = false; refresh(app) }
            }
        }
    }

    // The saved catalog, for the Library's "Android port" button: it shows once the tab has loaded the catalogs.
    fun ensureLoaded(context: Context) {
        if (!loaded && !loading && ports.isEmpty()) refresh(context, offline = true)
    }

    fun refreshInstalled(context: Context) {
        val app = context.applicationContext
        val list = ports
        // Before the first catalog there is nothing to check; the refresh that publishes it checks again afterwards.
        if (list.isEmpty()) { installedAgain = true; return }
        worker.execute {
            val scanned = list.associate { p -> p.id to PortApk.scanInstalled(app, p) }
            val all = scanned.mapValues { it.value.installed }.filterValues { it.isNotEmpty() }
            val conflicts = scanned.mapValues { it.value.packageConflicts }.filterValues { it.isNotEmpty() }
            val inst = all.mapValues { it.value.first() }
            val bad = PortApk.incompatible(app)
            // A refresh that replaced the catalog meanwhile has published its own answer.
            // A catalog that changed meanwhile is read again rather than dropped, so a result found here isn't lost.
            main.post { if (ports === list) { installed = inst; installedAll = all; packageConflicts = conflicts; incompatible = bad } else refreshInstalled(app) }
        }
    }

    // Ports of the game a Library page shows: by Steam app ID when the catalog names one, else by title.
    fun portsFor(store: Store?, id: String?, title: String?, steamAppId: Int?): List<PortCatalog.Port> {
        if (title.isNullOrBlank() && steamAppId == null) return emptyList()
        val copy = PortMatch.Copy(if (steamAppId != null) Store.STEAM else store ?: Store.STEAM, steamAppId?.toString() ?: id, title.orEmpty(), null, null)
        val index = PortMatch.Index(listOf(copy))
        return ports.filter { PortMatch.find(it, index).isNotEmpty() }
    }

    // A fork that installs over what is there, else the first one with code for this device.
    fun preferredApk(port: PortCatalog.Port): PortCatalog.Apk? {
        val inst = installed[port.id]
        inst?.let { i -> port.apks.firstOrNull { (it.pkg ?: i.pkg) == i.pkg && (i.repo == null || it.repo == i.repo) } ?: port.apks.firstOrNull { it.pkg == i.pkg } }?.let { return it }
        return port.apks.filterNot { it.pkg != null && it.pkg in incompatible }.sortedWith(compareBy({ it.beta }, { -it.downloads })).firstOrNull()
            ?: port.apks.firstOrNull()
    }

    // A newer release of the installed fork, signed so that it installs over it.
    fun update(port: PortCatalog.Port): PortCatalog.Apk? = installed[port.id]?.let { updateFor(port, it) }

    // A newer release of the fork [inst] came from (any installed build, not only the first), signed to install over it.
    fun updateFor(port: PortCatalog.Port, inst: PortApk.Installed): PortCatalog.Apk? {
        if (inst.trust != PortApk.Trust.OK) return null
        val tag = inst.tag ?: return null
        val apk = port.apks.firstOrNull { (it.pkg ?: inst.pkg) == inst.pkg && (inst.repo == null || it.repo == inst.repo) } ?: return null
        return apk.takeIf { it.tag.isNotEmpty() && PortApk.normalize(it.tag) != PortApk.normalize(tag) }
    }

    // Ports with an update, for the tab's filter, "Update all" and the rail's dot.
    val updates: List<PortCatalog.Port> get() = ports.filter { update(it) != null }

    private val queue = ArrayDeque<String>()
    private val stagingDirs = mutableSetOf<String>()

    // One at a time: each update is a download and then Android's own install, which may ask to confirm.
    fun updateAll(context: Context) {
        val app = context.applicationContext
        queue.clear()
        updates.forEach { queue.addLast(it.id) }
        next(app)
    }

    val queued: Int get() = queue.size


    private fun next(app: Context) {
        // The last job's row turns terminal only once its job returns: wait for it rather than drop the queue.
        if (ports.any { active(it.id, JobKind.APK) != null }) { if (queue.isNotEmpty()) main.postDelayed({ next(app) }, 1000); return }
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            val port = ports.firstOrNull { it.id == id } ?: continue
            val apk = update(port) ?: continue
            installApk(app, port, apk)
            return
        }
    }

    private const val CHECK_EVERY_MS = 6L * 60 * 60 * 1000
    @Volatile private var checkedAt = 0L

    // On each return to DroidDeck, at most every 6 hours, and only once the tab has been used: the catalogs are
    // revalidated with their ETags, so an unchanged catalog costs three small requests.
    fun checkInBackground(context: Context) {
        val now = System.currentTimeMillis()
        if (now - checkedAt < CHECK_EVERY_MS || loading) return
        if (listOf("recompa", "decomp-buddy").none { java.io.File(context.filesDir, "ports/$it.json").isFile }) return
        checkedAt = now
        refresh(context, force = loaded)
    }

    private fun setError(portId: String, message: String?) {
        errors = if (message == null) errors - portId else errors + (portId to message)
    }

    // An APK job lasts until Android has answered its install session, so the next queued update starts only then.
    private fun finish(portId: String, error: String?, app: Context? = null) = main.post {
        setError(portId, error)
        if (app != null) main.postDelayed({ next(app) }, 500)
    }

    private fun enqueue(context: Context, port: PortCatalog.Port, kind: JobKind, name: String, bytes: Long, folders: List<File> = emptyList(),
                        job: () -> DownloadQueue.DownloadJob) = enqueue(context, port.id, port.cover, kind, name, bytes, folders, {}, job)

    private fun enqueue(context: Context, portId: String, cover: String?, kind: JobKind, name: String, bytes: Long, folders: List<File>,
                        remember: () -> Unit, job: () -> DownloadQueue.DownloadJob) {
        setError(portId, null)
        val app = context.applicationContext
        DownloadQueue.enqueue(app, DownloadEntry(
            store = Store.STEAM, id = jobId(portId, kind), name = name, cover = cover, bytesTotal = bytes, origin = origin(portId),
        ), remember) { job().let { if (folders.isNotEmpty()) exclusive(app, portId, folders, it) else it } }
    }

    // Folders a copy or store download is writing to. A job whose folder is one of them, or inside or around one, waits
    // for the player to start it again rather than write the same files at once (Steam, GOG and copies alike). It is
    // taken before the job creates the folder.
    private val busyFolders = mutableListOf<String>()

    private fun folderKey(f: File) = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath).trimEnd('/') + "/"

    private fun clashes(key: String) = busyFolders.any { it.startsWith(key) || key.startsWith(it) }

    private fun busy(f: File) = folderKey(f).let { key -> synchronized(busyFolders) { clashes(key) } }

    // A copy holds the folder it reads as well as what it writes, so nothing changes its source mid-copy.
    internal fun exclusive(app: Context, portId: String, folders: List<File>, inner: DownloadQueue.DownloadJob) = object : DownloadQueue.DownloadJob {
        override fun run(handle: DownloadQueue.JobHandle): String? {
            val keys = folders.map(::folderKey).distinct()
            synchronized(busyFolders) {
                if (keys.any(::clashes)) {
                    val msg = app.getString(R.string.ports_folder_busy)
                    finish(portId, msg)
                    throw IllegalStateException(msg)
                }
                busyFolders += keys
            }
            try {
                return inner.run(handle)
            } finally {
                synchronized(busyFolders) { keys.forEach { busyFolders.remove(it) } }
            }
        }

        override fun cancel(deleteFiles: Boolean) = inner.cancel(deleteFiles)
    }

    fun installApk(context: Context, port: PortCatalog.Port, apk: PortCatalog.Apk) {
        val app = context.applicationContext
        // Asked before the download, so granting it doesn't cost a second one.
        if (!canInstall(app)) {
            whenAllowed({ canInstall(app) }, { askInstalls(app) }) { installApk(app, port, apk) }
            return
        }
        enqueue(app, port, JobKind.APK, app.getString(R.string.ports_job_apk, port.name), apk.size) {
            object : DownloadQueue.DownloadJob {
                private val stop = AtomicBoolean(false)

                override fun run(handle: DownloadQueue.JobHandle): String? {
                    // A retried row keeps the last attempt's flags: this attempt may be paused until it submits.
                    handle.interruptible(true)
                    handle.stage(DownloadStage.DOWNLOAD)
                    // Each job its own folder: the queue may run two APK jobs at once.
                    // Old leftovers are swept, never a folder a running job holds (a long download doesn't touch its folder's time).
                    val root = File(app.cacheDir, "ports").apply { mkdirs() }
                    val dir = synchronized(stagingDirs) {
                        root.listFiles()?.filter { it.name !in stagingDirs && System.currentTimeMillis() - it.lastModified() > 24 * 3600_000L }
                            ?.forEach { it.deleteRecursively() }
                        File(root, "apk-%08x-%d".format(port.id.hashCode(), System.nanoTime())).apply { mkdirs(); stagingDirs += name }
                    }
                    try {
                        val download = File(dir, apk.fileName.replace('/', '_'))
                        var session = -1
                        val error = runCatching {
                            val ok = Downloader.downloadFile(apk.url, download, false, apk.sha256, { stop.get() || handle.isCancelled }) { f ->
                                if (f >= 0) {
                                    if (apk.size > 0) handle.progress((f * apk.size).toLong(), apk.size)
                                    else handle.stageProgress((f * 1000).toLong(), 1000)
                                }
                            }
                            if (stop.get() || handle.isCancelled) { finish(port.id, null, app); return null }
                            if (!ok) return@runCatching app.getString(R.string.ports_download_failed)
                            handle.stage(DownloadStage.INSTALL)
                            val file = if (download.name.endsWith(".zip", ignoreCase = true))
                                PortApk.unzipApk(download, apk.zipEntry, File(dir, "port.apk"), apk.entryPath, apk.entrySha256) else download
                            // Once Android has the APK the job can't be paused: a resume would download and submit it again.
                            if (stop.get() || handle.isCancelled) { finish(port.id, null, app); return null }
                            handle.interruptible(false)
                            PortApk.install(app, port, apk, file) { session = it }
                        }.getOrElse { it.message ?: it.toString() }
                        if (error != null) {
                            finish(port.id, error, app)
                            throw IllegalStateException(error)
                        }
                        // The row stays open until Android answers: installed, refused or cancelled at its prompt.
                        handle.stage(DownloadStage.INSTALL, app.getString(R.string.ports_waiting_android))
                        val result = PortApk.awaitResult(session, 15 * 60_000L) { stop.get() || handle.isCancelled }
                        // No answer (stopped or timed out): end Android's session too, so its prompt can't still install
                        // this port while the next update in a batch starts.
                        // If Android won't end it, its prompt may still be open: the rest of a batch waits for the player.
                        if (result == null && !PortApk.abandon(app, session)) main.post { queue.clear() }
                        main.postDelayed({ refreshInstalled(app) }, 1000)
                        when {
                            result == null && (stop.get() || handle.isCancelled) -> { finish(port.id, null, app); return null }
                            result == null -> { finish(port.id, app.getString(R.string.ports_no_answer), app); throw IllegalStateException(app.getString(R.string.ports_no_answer)) }
                            result.status != android.content.pm.PackageInstaller.STATUS_SUCCESS -> {
                                finish(port.id, result.message, app)
                                throw IllegalStateException(result.message ?: app.getString(R.string.ports_download_failed))
                            }
                        }
                        finish(port.id, null, app)
                        return download.path
                    } finally {
                        dir.deleteRecursively()
                        synchronized(stagingDirs) { stagingDirs -= dir.name }
                    }
                }

                override fun cancel(deleteFiles: Boolean) { stop.set(true) }
            }
        }
    }

    // [move]: the files leave [source] as they arrive, and the store install they came from (if any) is uninstalled.
    fun copyData(context: Context, port: PortCatalog.Port, need: PortCatalog.DataNeed?, source: File, target: File, shape: PortData.Shape,
                 named: List<String> = emptyList(), move: Boolean = false, keepExistingZip: Boolean = false) {
        val app = context.applicationContext
        // A ZIP is written beside the folder it is named after, so it holds that file, not the folder.
        val writes = if (shape == PortData.Shape.ZIP) PortData.Plan(source, target, shape).zipFile else target
        val label = app.getString(if (move) R.string.ports_job_move else R.string.ports_job_copy, port.game.ifBlank { port.name })
        enqueue(app, port, JobKind.DATA, label, 0, listOf(writes, source)) {
            object : DownloadQueue.DownloadJob {
                private val stop = AtomicBoolean(false)

                override fun run(handle: DownloadQueue.JobHandle): String? {
                    var reserved: String? = null
                    try {
                        return transfer(handle) { reserved = it }
                    } finally {
                        // The uninstall that follows a move waits for this before it takes the same reservation.
                        reserved?.let { DownloadQueue.releaseRemoval(it) }
                    }
                }

                private fun transfer(handle: DownloadQueue.JobHandle, reserve: (String) -> Unit): String? {
                    handle.stage(DownloadStage.MANIFEST)
                    var origin: Origin? = null
                    var repaired: Set<File> = emptySet()
                    var clearRecord: File? = null
                    val out = try {
                        origin = if (move) originOf(app, source) else null
                        origin?.let { o ->
                            if (o.steam && com.droiddeck.launcher.stores.steam.SteamClient.clientMayRun()) throw Refused(app.getString(R.string.ports_move_close_steam))
                            if (DownloadQueue.isActive(o.key)) throw Refused(app.getString(R.string.ports_move_store_busy, o.title))
                            // Held for the whole move, as an uninstall holds it, so the store starts no download, update
                            // or repair of the game while its files are being taken.
                            if (!DownloadQueue.stopForRemoval(app, o.key)) throw Refused(app.getString(R.string.ports_move_store_busy, o.title))
                            reserve(o.key)
                        }
                        val record = File(app.filesDir, "ports/copies/%08x.json".format(target.absolutePath.hashCode()))
                        val plan = PortData.plan(port, need, source, target, shape, named, record, move, origin?.keep.orEmpty())
                        ensureCompleteSource(app, plan, keepExistingZip)
                        if (plan.shape == PortData.Shape.FOLDER && plan.only.isEmpty()) clearRecord = record
                        val copied = PortData.copy(plan, { stop.get() || handle.isCancelled },
                            starting = { if (plan.result == plan.target) markPartial(app, plan.target.path) },
                            keepExistingZip = keepExistingZip,
                            onRepaired = { paths -> repaired = PortPartial.repairedPaths(target, paths, currentPartial(app)) }) { p ->
                            handle.progress(p.done, p.total, p.file)
                        }
                        if (shape == PortData.Shape.FOLDER && copied.isDirectory) {
                            if (stop.get() || handle.isCancelled) throw InterruptedException()
                            runCatching { PortRedistDlls.supplyMissing(app, need, source, copied, stop) }
                                .onFailure { Log.w(TAG, "redist DLL lookup failed for ${port.id}", it) }
                            if (stop.get() || handle.isCancelled) throw InterruptedException()
                        }
                        copied
                    } catch (e: InterruptedException) {
                        finish(port.id, null, app)
                        return null
                    } catch (e: Exception) {
                        val message = when (e) {
                            is PortData.MissingFile -> app.getString(R.string.ports_missing_file, e.name)
                            is PortData.Overlap -> app.getString(R.string.ports_overlap)
                            is Refused -> e.message!!
                            else -> app.getString(if (move) R.string.ports_move_failed else R.string.ports_copy_failed, e.message ?: e.toString())
                        }
                        finish(port.id, message, app)
                        throw IllegalStateException(message)
                    }
                    markDelivered(app, deliveryKey(port.id, need), out.absolutePath, repaired)
                    PortData.clearRepaired(clearRecord)
                    origin?.takeIf { it.exact }?.let { o ->
                        Log.i(TAG, "moved ${o.title} into ${out.path}; uninstalling what is left of it")
                        main.post { o.remove(app) }
                    }
                    finish(port.id, null, app)
                    return out.absolutePath
                }

                override fun cancel(deleteFiles: Boolean) { stop.set(true) }
            }
        }
    }

    private class Refused(message: String) : Exception(message)

    // The store install a move takes files from: the install itself, or a folder inside it. Either way the move is
    // guarded like the install; only a move of the whole install ([exact]) uninstalls the rest ([remove]), keeping
    // [keep] in it for that uninstall.
    private class Origin(val key: String, val title: String, val keep: Set<String>, val steam: Boolean, val exact: Boolean, val remove: (Context) -> Unit)

    private fun originOf(app: Context, source: File): Origin? {
        fun canonical(f: File) = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)
        val path = canonical(source)
        fun within(folder: File): Boolean? = canonical(folder).let { f -> if (path == f) true else if (path.startsWith("$f/")) false else null }
        StoresState.installed.firstNotNullOfOrNull { g -> within(g.folder)?.let { g to it } }?.let { (g, exact) ->
            val keep = if (exact) setOf(com.droiddeck.launcher.stores.StoreGameSidecar.FILE_NAME) else emptySet()
            return Origin(g.key, g.sidecar.title, keep, steam = false, exact = exact) { c ->
                StoresState.uninstall(c, g) { StoresState.notifyLibraryChanged(c); refresh(c, offline = true) }
            }
        }
        val steam = runCatching {
            com.droiddeck.launcher.stores.steam.SteamLibraryFolders.installed(com.droiddeck.launcher.stores.steam.SteamClient.libraries(app))
        }.getOrNull().orEmpty()
        for ((appId, game) in steam) {
            val dir = game.installDir ?: continue
            val folder = File(game.library.host, "steamapps/common/$dir")
            val exact = within(folder) ?: continue
            val manifest = File(game.library.host, "steamapps/appmanifest_$appId.acf")
            return Origin(com.droiddeck.launcher.stores.steam.SteamStore.key(appId), game.name, emptySet(), steam = true, exact = exact) { c ->
                com.droiddeck.launcher.stores.steam.SteamStore.uninstall(c, appId, manifest, fallback = {
                    com.droiddeck.launcher.frontend.GameRemoval.delete(
                        com.droiddeck.launcher.frontend.GameRemoval.SteamFiles(folder, manifest, null)
                    )
                }) { StoresState.notifyLibraryChanged(c); refresh(c, offline = true) }
            }
        }
        return null
    }

    // The game's files straight from Steam into [target]: the build for [os] on [branch], no install and copy.
    fun downloadFromSteam(context: Context, port: PortCatalog.Port, need: PortCatalog.DataNeed?, appId: Int, os: String, branch: String, target: File, bytes: Long, label: String) =
        storeDownload(context.applicationContext, storeJob(port, need, target, label, bytes).put("appId", appId).put("os", os).put("branch", branch))

    // An owned GOG game straight into [target], for ports that use its Windows build.
    fun downloadFromGog(context: Context, port: PortCatalog.Port, need: PortCatalog.DataNeed?, item: com.droiddeck.launcher.stores.CatalogItem, target: File, label: String) =
        storeDownload(context.applicationContext, storeJob(port, need, target, label, item.sizeBytes).put("gog", com.droiddeck.launcher.stores.download.SavedQueue.itemJson(item)))

    internal fun storeJob(port: PortCatalog.Port, need: PortCatalog.DataNeed?, target: File, label: String, bytes: Long): org.json.JSONObject =
        org.json.JSONObject().put("port", port.id).put("cover", port.cover.orEmpty()).put("delivery", deliveryKey(port.id, need))
            .put("target", target.path).put("label", label).put("bytes", bytes)

    internal fun resumeStore(context: Context, job: org.json.JSONObject) = storeDownload(context.applicationContext, job)

    internal fun storeExportJob(
        app: Context,
        portId: String,
        key: String,
        target: File,
        create: (starting: () -> Unit) -> Pair<DownloadQueue.DownloadJob, () -> List<String>>,
    ): DownloadQueue.DownloadJob {
        val starting = { markPartial(app, target.path) }
        val (inner, written) = create(starting)
        return object : DownloadQueue.DownloadJob {
            override fun run(handle: DownloadQueue.JobHandle): String? {
                val out = try {
                    inner.run(handle)
                } catch (e: Exception) {
                    finish(portId, e.message ?: e.toString(), app)
                    throw e
                } ?: run { finish(portId, null, app); return null }
                markDelivered(app, key, out, PortPartial.repairedPaths(target, written(), currentPartial(app)))
                finish(portId, null, app)
                return out
            }

            override fun cancel(deleteFiles: Boolean) = inner.cancel(deleteFiles)
        }
    }

    private fun storeDownload(app: Context, job: org.json.JSONObject) {
        val portId = job.getString("port")
        val key = job.getString("delivery")
        val target = File(job.getString("target"))
        val gog = job.optJSONObject("gog")?.let { com.droiddeck.launcher.stores.download.SavedQueue.itemOf(it) }
        val entryKey = "${Store.STEAM.id}:${jobId(portId, JobKind.STORE)}"
        enqueue(app, portId, job.optString("cover").ifEmpty { null }, JobKind.STORE, job.getString("label"), job.optLong("bytes"), listOf(target),
            { com.droiddeck.launcher.stores.download.SavedQueue.rememberJob(app, entryKey, job) }) {
            storeExportJob(app, portId, key, target) { starting ->
                val export = gog?.let { com.droiddeck.launcher.stores.gog.GogExportJob(app, it, target, starting) }
                    ?: com.droiddeck.launcher.stores.steam.SteamExportJob(app, job.getInt("appId"), job.getString("os"), job.getString("branch"), target, starting)
                export to {
                    when (export) {
                        is com.droiddeck.launcher.stores.gog.GogExportJob -> export.writtenPaths
                        is com.droiddeck.launcher.stores.steam.SteamExportJob -> export.writtenPaths
                        else -> emptyList()
                    }
                }
            }
        }
    }

    class SteamBranch(val name: String, val description: String, val buildId: Long)

    class SteamPlan(val downloadBytes: Long, val installBytes: Long, val buildId: Long, val branches: List<SteamBranch>, val error: String?)

    private val steamPlans = java.util.concurrent.ConcurrentHashMap<String, SteamPlan>()

    // What downloading [appId]'s [os] build on [branch] from Steam would take, with its branches. Reaches the network;
    // call off the main thread. Answers are kept for the run.
    fun steamPlan(context: Context, appId: Int, os: String, branch: String): SteamPlan {
        val key = "$appId|$os|$branch"
        steamPlans[key]?.let { return it }
        val app = context.applicationContext
        val answer = com.droiddeck.launcher.stores.steam.SteamEngine.planFor(app, appId, com.droiddeck.launcher.stores.steam.SteamClient.language(app), os, branch)
        val branches = answer.optJSONArray("branches")?.let { a ->
            (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { SteamBranch(it.optString("name"), it.optString("description"), it.optLong("buildId")) }
        }.orEmpty()
        val plan = SteamPlan(answer.optLong("downloadBytes"), answer.optLong("installBytes"), answer.optLong("buildId"), branches,
            if (answer.optBoolean("ok")) null else com.droiddeck.launcher.stores.steam.SteamStore.errorText(app, answer))
        if (plan.error == null || branches.isNotEmpty()) steamPlans[key] = plan
        return plan
    }

    // The branch a port was made for, when its text names a version a branch is named or described by: every
    // component must match ("1.5.12620" picks 1_5_12620, never 1_5_12459; "2.5" picks 2_5_old).
    fun branchFor(text: String, branches: List<SteamBranch>): String? {
        val versions = Regex("(?<![\\d.])\\d+(?:\\.\\d+)+(?!\\d|\\.\\d)").findAll(text).map { it.value.split('.') }.toList()
        for (parts in versions.sortedByDescending { it.size }) {
            val sep = parts.joinToString("[._]")
            val pattern = Regex("(?<![0-9])(?<![0-9][._])$sep(?![._]?[0-9])")
            branches.firstOrNull { b -> b.name != "public" && (pattern.containsMatchIn(b.name) || pattern.containsMatchIn(b.description)) }?.let { return it.name }
        }
        return null
    }
}
