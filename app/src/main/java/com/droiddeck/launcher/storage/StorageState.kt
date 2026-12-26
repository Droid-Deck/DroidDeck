package com.droiddeck.launcher.storage

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.droiddeck.launcher.R
import com.droiddeck.launcher.files.FileOps
import com.droiddeck.launcher.gpu.LosslessInstall
import com.droiddeck.launcher.runtime.FlatpakManager
import com.droiddeck.launcher.session.ComponentsManager
import com.droiddeck.launcher.session.ProtonExtras
import com.droiddeck.launcher.session.ProtonOnCard
import com.droiddeck.launcher.session.SessionArtifacts
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.stores.StoreGameSidecar
import java.io.File

enum class CleanItem { OLD_TOOLS, LEFTOVERS, LEFTOVERS_UNSURE, LOGS, SYSTEM_CACHES, UNUSED_CUSTOM, UNUSED_COMPONENTS, SHADERS }

object StorageState {
    private const val TAG = "StorageState"
    const val LOW_SPACE_BYTES = 10L * 1024 * 1024 * 1024
    private const val FRESH_MS = 5L * 60 * 1000

    var report by mutableStateOf<StorageReport?>(null)
        private set
    var scanning by mutableStateOf(false)
        private set
    var scanError by mutableStateOf<String?>(null)
        private set
    var cleaning by mutableStateOf(false)
        private set
    var storeBatch by mutableStateOf(false)
        private set
    val busy: Boolean get() = cleaning || storeBatch
    private var refreshAgain = false
    val storeSizes = androidx.compose.runtime.mutableStateMapOf<String, Long>()
    private var measuringStores = false
    internal var scanner: (Context) -> StorageReport = { scan(it) }

    private fun errorMessage(t: Throwable): String = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName

    internal fun resetForTest() {
        report = null
        saved = null
        scanning = false
        scanError = null
        cleaning = false
        storeBatch = false
        refreshAgain = false
        measuringStores = false
        measuringCards = false
        cardGeneration = 0
        cardsPublishedAt = 0L
        cardSizes.clear()
        cardFailures.clear()
        lastFreed = null
        lastNote = null
        progress = null
        lastError = null
        storeSizes.clear()
        scanner = { scan(it) }
        keepGameFiles = true
    }

    internal fun setTestSnapshot(report: StorageReport? = null, saved: StorageSummary? = null, scanning: Boolean = false, scanError: String? = null) {
        this.report = report
        this.saved = saved
        this.scanning = scanning
        this.scanError = scanError
    }

    private fun sizeKey(usage: StoreGameUsage): String = with(usage.game) {
        "${folder.path}|${sidecar.installVersion}|${sidecar.installedAt}|${StoreGameSidecar.file(folder).lastModified()}"
    }

    fun storeBytes(usage: StoreGameUsage): Long = if (usage.bytes >= 0) usage.bytes else storeSizes[sizeKey(usage)] ?: -1L

    private fun measureStoreGames(app: Context) {
        val current = report ?: return
        if (measuringStores) return
        val wanted = current.storeGames.filter { it.bytes < 0 && sizeKey(it) !in storeSizes }.map { sizeKey(it) to it.game.folder }
        if (wanted.isEmpty()) return
        measuringStores = true
        try {
            Thread({
                try {
                    val started = android.os.SystemClock.elapsedRealtime()
                    for ((key, folder) in wanted) {
                        val bytes = runCatching { StorageScan.measure(folder) }.getOrDefault(0L)
                        main.post { storeSizes[key] = bytes }
                    }
                    Log.i(TAG, "measured ${wanted.size} store games on removable storage in ${android.os.SystemClock.elapsedRealtime() - started} ms")
                } finally {
                    main.post {
                        measuringStores = false
                        measureStoreGames(app)
                    }
                }
            }, "storage-store-sizes").start()
        } catch (t: Throwable) {
            Log.w(TAG, "could not measure store games", t)
            measuringStores = false
        }
    }

    /** Game bytes, workshop bytes and when they were measured, by [StorageScan.sizeKey]. */
    private val cardSizes = java.util.concurrent.ConcurrentHashMap<String, LongArray>()
    /** The report generation in which a card folder could not be read; the next report tries it again. */
    private val cardFailures = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private var cardGeneration = 0
    private var cardsPublishedAt = 0L
    private var measuringCards = false

    // The manifest does not change when files inside the install folder do, so each report measures sizes that were
    // already old when it was published again, once.
    private fun cardSizeWanted(key: String): Boolean =
        cardFailures[key] != cardGeneration && cardSizes[key].let { it == null || it[2] <= cardsPublishedAt - FRESH_MS }

    private fun measureCardGames() {
        val current = report ?: return
        if (measuringCards) return
        val wanted = current.games.mapNotNull { g -> g.sizeKey?.takeIf { cardSizeWanted(it) }?.let { it to g } }
        if (wanted.isEmpty()) return
        measuringCards = true
        val generation = cardGeneration
        try {
            Thread({
                try {
                    val started = android.os.SystemClock.elapsedRealtime()
                    for ((key, g) in wanted) {
                        val game = g.gameDir.let { if (it == null) 0L else StorageScan.measureFolder(it) }
                        val workshop = g.workshopDir.let { if (it == null) 0L else StorageScan.measureFolder(it) }
                        if (game == null || workshop == null) {
                            cardFailures[key] = generation
                            continue
                        }
                        cardSizes[key] = longArrayOf(game, workshop, System.currentTimeMillis())
                        main.post { fillCardSizes() }
                    }
                    Log.i(TAG, "measured ${wanted.size} Steam games on removable storage in ${android.os.SystemClock.elapsedRealtime() - started} ms")
                } finally {
                    main.post {
                        measuringCards = false
                        measureCardGames()
                    }
                }
            }, "storage-card-sizes").start()
        } catch (t: Throwable) {
            Log.w(TAG, "could not measure card games", t)
            measuringCards = false
        }
    }

    private fun fillCardSizes() {
        val current = report ?: return
        val games = current.games.map { g ->
            g.sizeKey?.let { cardSizes[it] }?.takeIf { it[0] != g.game || it[1] != g.workshop }?.let { g.withSizes(it[0], it[1]) } ?: g
        }
        if (games.indices.all { games[it] === current.games[it] }) return
        report = current.withGames(games.sortedByDescending { it.total })
    }

    private fun scan(app: Context): StorageReport = StorageScan.scan(app, cardSizes)

    /** The last scan's overview from disk, shown until this run's first scan lands. */
    var saved by mutableStateOf<StorageSummary?>(null)
        private set

    private fun publish(app: Context, result: StorageReport) {
        loadKeepGameFiles(app)
        report = result
        val summary = StorageSummary.of(result)
        saved = summary
        Thread({
            runCatching { StorageSummary.file(app.filesDir).writeText(summary.toJson()) }.onFailure { Log.w(TAG, "could not keep the storage summary", it) }
        }, "storage-summary").start()
        val live = result.storeGames.mapTo(HashSet()) { sizeKey(it) }
        storeSizes.keys.retainAll(live)
        measureStoreGames(app)
        val cards = result.games.mapNotNullTo(HashSet()) { it.sizeKey }
        cardSizes.keys.retainAll(cards)
        cardFailures.keys.retainAll(cards)
        cardGeneration++
        cardsPublishedAt = System.currentTimeMillis()
        fillCardSizes()
        measureCardGames()
    }
    var lastFreed by mutableStateOf<Long?>(null)
    var lastNote by mutableStateOf<String?>(null)
    var progress by mutableStateOf<String?>(null)
        private set
    var lastError by mutableStateOf<String?>(null)

    var openRequests by mutableIntStateOf(0)
        private set
    var openPending = false

    @Volatile var lowSpaceDismissed = false

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var appContext: Context? = null

    fun requestOpen() {
        openPending = true
        openRequests++
    }

    fun refresh(context: Context, force: Boolean = false) {
        loadKeepGameFiles(context.applicationContext)
        val current = report
        if (current == null && saved == null) {
            saved = runCatching { StorageSummary.fromJson(StorageSummary.file(context.applicationContext.filesDir).readText()) }.getOrNull()
        }
        if (scanning || cleaning) {
            if (force) refreshAgain = true
            return
        }
        if (!force && current != null && System.currentTimeMillis() - current.at < FRESH_MS) return
        refreshAgain = false
        val app = context.applicationContext
        scanning = true
        scanError = null
        try {
            Thread({
                var result: StorageReport? = null
                var failure: String? = null
                try {
                    result = scanner(app)
                } catch (t: Throwable) {
                    Log.w(TAG, "storage scan failed", t)
                    failure = errorMessage(t)
                } finally {
                    main.post {
                        try {
                            if (result != null) {
                                scanError = null
                                publish(app, result)
                            } else {
                                scanError = failure ?: "scan failed"
                            }
                        } catch (t: Throwable) {
                            Log.w(TAG, "could not publish storage report", t)
                            scanError = errorMessage(t)
                        } finally {
                            scanning = false
                        }
                        if (refreshAgain) refresh(app, force = true)
                    }
                }
            }, "storage-scan").start()
        } catch (t: Throwable) {
            Log.w(TAG, "could not start storage scan", t)
            scanning = false
            scanError = errorMessage(t)
        }
    }

    fun freeBytes(context: Context): Long = runCatching { StatFs(context.filesDir.path).availableBytes }.getOrDefault(Long.MAX_VALUE)

    fun lowOnSpace(context: Context): Boolean = freeBytes(context) < LOW_SPACE_BYTES

    fun shouldWarnLowSpace(warningEnabled: Boolean, dismissed: Boolean, sessionRunning: Boolean, freeBytes: Long): Boolean =
        warningEnabled && !dismissed && !sessionRunning && freeBytes < LOW_SPACE_BYTES

    fun bytes(report: StorageReport, item: CleanItem): Long = when (item) {
        CleanItem.OLD_TOOLS -> report.unusedTools.filter { it.reason != ToolReason.CUSTOM }.sumOf { it.bytes }
        CleanItem.LEFTOVERS -> report.leftovers.filter { it.safe }.sumOf { it.bytes }
        CleanItem.LEFTOVERS_UNSURE -> report.leftovers.filter { !it.safe }.sumOf { it.bytes }
        CleanItem.LOGS -> report.logBytes
        CleanItem.UNUSED_CUSTOM -> report.unusedTools.filter { it.reason == ToolReason.CUSTOM }.sumOf { it.bytes }
        CleanItem.UNUSED_COMPONENTS -> report.unusedComponents.sumOf { it.bytes }
        CleanItem.SHADERS -> report.installedShaders
        CleanItem.SYSTEM_CACHES -> report.systemCacheBytes
    }

    val SAFE = setOf(CleanItem.OLD_TOOLS, CleanItem.LEFTOVERS, CleanItem.LOGS, CleanItem.SYSTEM_CACHES)

    private val GAME_FILES = setOf(CleanItem.LEFTOVERS, CleanItem.LEFTOVERS_UNSURE, CleanItem.SHADERS)

    // A game on a library that is not mounted reads as uninstalled, so its prefix and shaders look like leftovers.
    var keepGameFiles by mutableStateOf(true)
        private set

    private fun cleanupPrefs(context: Context) = context.getSharedPreferences("storage-cleanup", Context.MODE_PRIVATE)

    fun loadKeepGameFiles(context: Context) {
        keepGameFiles = cleanupPrefs(context).getBoolean("keepGameFiles", true)
    }

    fun setKeepGameFiles(context: Context, keep: Boolean) {
        cleanupPrefs(context).edit().putBoolean("keepGameFiles", keep).apply()
        keepGameFiles = keep
    }

    fun kept(item: CleanItem) = keepGameFiles && item in GAME_FILES

    fun safeBytes(report: StorageReport): Long = SAFE.filterNot(::kept).sumOf { bytes(report, it) }

    fun clean(context: Context, items: Set<CleanItem>, onDone: (Long?) -> Unit) {
        if (busy || SessionState.running) { onDone(null); return }
        val app = context.applicationContext
        appContext = app
        cleaning = true
        lastError = null
        lastNote = null
        try {
            loadKeepGameFiles(app)
            val wanted = items.filterNot(::kept)
            Thread({
                var freed: Long? = null
                try {
                    val before = freeBytes(app)
                    val fresh = runCatching { scanner(app) }.onFailure {
                        Log.w(TAG, "storage scan before cleanup failed", it)
                        main.post { lastError = errorMessage(it) }
                    }.getOrNull()
                    if (fresh != null && !SessionState.running) {
                        for (item in wanted) runCatching { cleanItem(app, fresh, item) }.onFailure { Log.w(TAG, "could not clean $item", it) }
                        ProtonExtras.forgetDeleted(app)
                    }
                    freed = if (fresh == null) null else (freeBytes(app) - before).coerceAtLeast(0)
                    Log.i(TAG, "cleaned ${wanted.joinToString()} and freed $freed bytes")
                } catch (t: Throwable) {
                    Log.w(TAG, "cleanup failed", t)
                    main.post { lastError = errorMessage(t) }
                } finally {
                    finish(app, freed, onDone)
                }
            }, "storage-clean").start()
        } catch (t: Throwable) {
            Log.w(TAG, "could not start cleanup", t)
            cleaning = false
            lastError = errorMessage(t)
            onDone(null)
        }
    }

    fun removeTool(context: Context, tool: ToolUsage, onDone: (Long?) -> Unit) {
        if (tool.state != ToolState.UNUSED || busy || SessionState.running) { onDone(null); return }
        val app = context.applicationContext
        cleaning = true
        lastError = null
        lastNote = null
        try {
            Thread({
                var freed: Long? = null
                try {
                    val before = freeBytes(app)
                    val current = runCatching { scanner(app) }.getOrNull()?.tools?.firstOrNull { it.key == tool.key }
                    freed = if (current?.state == ToolState.UNUSED && !SessionState.running) {
                        runCatching { deleteTool(current) }.onFailure { Log.w(TAG, "could not remove ${tool.key}", it) }
                        ProtonExtras.forgetDeleted(app)
                        (freeBytes(app) - before).coerceAtLeast(0)
                    } else {
                        Log.w(TAG, "kept ${tool.key}: it is in use now or could not be checked")
                        null
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "could not remove ${tool.key}", t)
                    main.post { lastError = errorMessage(t) }
                } finally {
                    finish(app, freed, onDone)
                }
            }, "storage-remove-tool").start()
        } catch (t: Throwable) {
            Log.w(TAG, "could not start removing ${tool.key}", t)
            cleaning = false
            lastError = errorMessage(t)
            onDone(null)
        }
    }

    private fun act(
        context: Context, name: String, action: (Context, StorageReport) -> Boolean, onDone: (Long?) -> Unit = {},
        volume: File? = null, measure: Boolean = true,
    ) {
        if (busy || SessionState.running) { onDone(null); return }
        val app = context.applicationContext
        appContext = app
        cleaning = true
        lastError = null
        lastNote = null
        try {
            Thread({
                var freed: Long? = null
                try {
                    val free = { volume?.let { v -> runCatching { StatFs(v.path).availableBytes }.getOrDefault(0L) } ?: freeBytes(app) }
                    val before = free()
                    val fresh = runCatching { scanner(app) }.onFailure {
                        Log.w(TAG, "$name scan failed", it)
                        main.post { lastError = errorMessage(it) }
                    }.getOrNull()
                    val done = fresh != null && !SessionState.running &&
                        runCatching { action(app, fresh) }.onFailure { Log.w(TAG, "$name failed", it); main.post { lastError = errorMessage(it) } }.getOrDefault(false)
                    freed = if (done && measure) (free() - before).coerceAtLeast(0) else null
                    Log.i(TAG, "$name: freed $freed bytes")
                } catch (t: Throwable) {
                    Log.w(TAG, "$name failed", t)
                    main.post { lastError = errorMessage(t) }
                } finally {
                    main.post { progress = null }
                    finish(app, freed, onDone)
                }
            }, "storage-$name").start()
        } catch (t: Throwable) {
            Log.w(TAG, "could not start $name", t)
            cleaning = false
            lastError = errorMessage(t)
            onDone(null)
        }
    }

    fun protonOnCard(context: Context, on: Boolean, onDone: (Long?) -> Unit) = act(context, "proton-card", { app, _ ->
        try {
            ProtonOnCard.apply(app, on, { SessionState.running }) { pct ->
                main.post { progress = app.getString(R.string.storage_proton_card_moving, pct) }
            }
            SessionPrefs.setProtonOnCard(app, on)
            // Bringing the files back frees nothing worth reporting.
            on
        } catch (e: ProtonOnCard.NoSpace) {
            main.post { lastError = app.getString(R.string.storage_proton_card_no_space, format(e.needed)) }
            false
        }
    }, onDone)

    /** Hardlinks identical immutable Windows runtime and font files across Wine/Proton prefixes on the same volume. */
    fun deduplicatePrefixes(context: Context, onDone: (Long?) -> Unit = {}) {
        if (busy || SessionState.running) { onDone(null); return }
        val app = context.applicationContext
        appContext = app
        cleaning = true
        lastError = null
        lastNote = null
        try {
            Thread({
                var freed: Long? = null
                try {
                    val held = { ProtonExtras.heldBySave(app) }
                    if (held()) {
                        main.post { lastError = app.getString(R.string.storage_prefix_dedup_saved) }
                    } else {
                        val fresh = runCatching { scanner(app) }.onFailure {
                            Log.w(TAG, "prefix dedup scan failed", it)
                            main.post { lastError = errorMessage(it) }
                        }.getOrNull()
                        if (fresh != null && !SessionState.running && !held()) {
                            val result = PrefixDedup.deduplicate(
                                prefixDirs = StorageScan.prefixDirs(app, fresh),
                                cancelled = { SessionState.running || held() },
                                commit = { place -> synchronized(SessionState.startLock) { !SessionState.running && !held() && run { place(); true } } },
                                onProgress = { pct -> main.post { progress = app.getString(R.string.storage_prefix_dedup_running, pct) } },
                            )
                            Log.i(TAG, "prefix dedup: linked ${result.filesLinked} files across ${result.prefixesScanned} prefixes, reclaimed ${result.bytesReclaimed} bytes, failed ${result.filesFailed}")
                            if (result.filesLinked > 0) freed = result.bytesReclaimed
                            else if (result.filesFailed > 0) main.post { lastError = app.resources.getQuantityString(R.plurals.storage_prefix_dedup_failed, result.filesFailed, result.filesFailed) }
                            else main.post { lastNote = app.getString(R.string.storage_prefix_dedup_already_shared) }
                        }
                    }
                } catch (e: java.io.InterruptedIOException) {
                    Log.i(TAG, "prefix dedup stopped: ${e.message}")
                    if (ProtonExtras.heldBySave(app)) {
                        main.post { lastError = app.getString(R.string.storage_prefix_dedup_saved) }
                    } else if (!SessionState.running) {
                        main.post { lastError = errorMessage(e) }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "prefix dedup failed", t)
                    main.post { lastError = errorMessage(t) }
                } finally {
                    main.post { progress = null }
                    finish(app, freed, onDone)
                }
            }, "storage-prefix-dedup").start()
        } catch (t: Throwable) {
            Log.w(TAG, "could not start prefix dedup", t)
            cleaning = false
            lastError = errorMessage(t)
            onDone(null)
        }
    }

    /**
     * The x86-64 client starts native games through droiddeck-direct, which cannot unpack them. Frame generation reads
     * Lossless Scaling's files directly, without starting it.
     */
    fun canPack(game: GameUsage) = !game.x64 && game.gameDir != null && game.appId != LosslessInstall.APP_ID

    fun packGame(context: Context, game: GameUsage) { if (canPack(game)) gamePack(context, game, pack = true) }

    fun unpackGame(context: Context, game: GameUsage) = gamePack(context, game, pack = false)

    private fun gamePack(context: Context, game: GameUsage, pack: Boolean) {
        val dir = game.gameDir ?: return
        act(context, (if (pack) "pack-" else "unpack-") + game.appId, { app, fresh ->
            val current = fresh.games.firstOrNull { it.appId == game.appId && it.x64 == game.x64 && it.gameDir == dir } ?: return@act false
            val build = GamePack.build(dir, current.appId)
            val step = if (pack) R.string.storage_compressing else R.string.storage_uncompressing
            val shown = { pct: Int -> main.post { progress = app.getString(step, current.name, pct) }; Unit }
            val stop = { SessionState.running }
            // A save state reopens the game's mapped files directly, without the launcher that unpacks them.
            val held = { ProtonExtras.heldBySave(app) }
            if (pack && held()) {
                main.post { lastError = app.getString(R.string.storage_compress_saved) }
                return@act false
            }
            try {
                if (pack) GamePack.pack(dir, build, stop, { place ->
                    synchronized(SessionState.startLock) { !SessionState.running && !held() && run { place(); true } }
                }, shown) > 0
                else GamePack.unpack(dir, build, stop, shown)
            } catch (e: GamePack.NoSpace) {
                main.post { lastError = app.getString(R.string.storage_unpack_no_space, format(e.needed)) }
                false
            } catch (e: GamePack.NativeArm) {
                main.post { lastError = app.getString(R.string.storage_compress_native, current.name) }
                false
            } finally {
                // A run that stopped partway keeps its archive, and so its size key, with other files in the folder.
                current.sizeKey?.let { cardSizes.remove(it) }
            }
        }, volume = dir, measure = pack)
    }

    fun clearShaders(context: Context, appId: Int, x64: Boolean = false) = act(context, "shaders-$appId", { _, fresh ->
        val dirs = fresh.games.firstOrNull { it.appId == appId && it.x64 == x64 }?.shaderDirs.orEmpty()
        dirs.isNotEmpty() && dirs.map { FileOps.delete(it) }.all { it }
    })

    fun resetPrefix(context: Context, game: GameUsage) = act(context, "prefix-${game.appId}", { _, fresh ->
        val dir = fresh.games.firstOrNull { it.appId == game.appId && it.x64 == game.x64 && it.prefixDir?.path == game.prefixDir?.path }
            ?.prefixDir ?: error("prefix not found")
        check(FileOps.delete(dir)) { "cannot delete $dir" }
        true
    })

    fun removeLeftover(context: Context, l: Leftover) = act(context, "leftover-${l.appId}", { _, fresh ->
        val leftover = fresh.leftovers.firstOrNull { it.appId == l.appId && it.prefix?.path == l.prefix?.path && it.shaders?.path == l.shaders?.path }
            ?: return@act false
        deleteLeftover(leftover)
        true
    })

    /**
     * Whether a kept prefix may be removed. A store app's prefix can go, as Wine makes a new one and the app can be set up
     * again, but not while a store game is installed inside it, as Battle.net does on drive C, or while a download may write to it.
     */
    internal fun keptRemovable(report: StorageReport, prefix: KeptPrefix): Boolean =
        prefix.owner != PrefixOwner.LAUNCHER || (report.storeGames.none { it.game.folder.path.startsWith(prefix.dir.path + "/") } &&
            !com.droiddeck.launcher.stores.download.DownloadQueue.anyActive())

    fun resetKept(context: Context, prefix: KeptPrefix) = act(context, "kept-${prefix.dir.name}", { _, fresh ->
        val kept = fresh.kept.firstOrNull { it.dir.path == prefix.dir.path && it.owner == prefix.owner }
            ?.takeIf { keptRemovable(fresh, it) } ?: return@act false
        val reset = kept.owner == PrefixOwner.SHARED || kept.owner == PrefixOwner.GAME
        (listOf(kept.dir) + listOfNotNull(kept.shaders?.takeUnless { reset })).forEach { check(FileOps.delete(it)) { "cannot delete $it" } }
        true
    })

    fun uninstallStoreGames(context: Context, games: List<StoreGameUsage>) {
        if (busy || SessionState.running || games.isEmpty()) return
        storeBatch = true
        uninstallNext(context.applicationContext, games)
    }

    private fun uninstallNext(app: Context, games: List<StoreGameUsage>) {
        val rest = games.dropWhile { com.droiddeck.launcher.stores.download.DownloadQueue.isActive(it.game.key) }
        val next = rest.firstOrNull()
        if (next == null || SessionState.running) {
            storeBatch = false
            com.droiddeck.launcher.stores.StoresState.notifyLibraryChanged(app)
            refresh(app, force = true)
            return
        }
        try {
            com.droiddeck.launcher.stores.StoresState.uninstall(app, next.game) { uninstallNext(app, rest.drop(1)) }
        } catch (t: Throwable) {
            Log.w(TAG, "could not uninstall ${next.game.key}", t)
            storeBatch = false
            lastError = errorMessage(t)
            com.droiddeck.launcher.stores.StoresState.notifyLibraryChanged(app)
            refresh(app, force = true)
        }
    }

    /** Clears one cache, as found by a fresh scan, so a file that became busy since stays. */
    fun clearSystemCache(context: Context, kind: SystemCache) = act(context, "cache-$kind", { _, fresh ->
        val files = fresh.systemCaches.firstOrNull { it.kind == kind }?.files.orEmpty()
        files.forEach { FileOps.delete(it) }
        files.isNotEmpty()
    })

    /** Deletes a checkout the fresh scan still lists, and the main repository's record of it if it was a worktree. */
    fun removeCheckout(context: Context, dir: java.io.File) = act(context, "checkout-${dir.name}", { app, fresh ->
        val checkout = fresh.checkouts.firstOrNull { it.dir.path == dir.path } ?: return@act false
        val record = SystemCaches.worktreeRecord(com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(app), checkout.dir)
        check(FileOps.delete(checkout.dir)) { "cannot delete ${checkout.dir}" }
        record?.let { FileOps.delete(it) }
        true
    })

    fun removeDirs(context: Context, dirs: List<java.io.File>) = act(context, "remove-${dirs.size}", { _, fresh ->
        val allowed = (fresh.games.flatMap { it.shaderDirs + listOfNotNull(it.prefixDir) } + fresh.leftovers.flatMap { listOfNotNull(it.prefix, it.shaders) } +
            fresh.kept.filter { keptRemovable(fresh, it) }.flatMap { listOfNotNull(it.dir, it.shaders) }).mapTo(HashSet()) { it.path }
        val wanted = dirs.distinctBy { it.path }
        val targets = wanted.filter { it.path in allowed }
        if (targets.size < wanted.size) Log.w(TAG, "kept ${wanted.size - targets.size} folders that are no longer safe to remove")
        targets.forEach { check(FileOps.delete(it)) { "cannot delete $it" } }
        targets.isNotEmpty()
    })

    fun removeComponent(context: Context, usage: ComponentUsage) = act(context, "component", { app, fresh ->
        val current = fresh.components.firstOrNull { it.packageFile == usage.packageFile && it.protonId == usage.protonId &&
            it.comp == usage.comp && it.version == usage.version } ?: return@act false
        !current.inUse && deleteComponent(app, current)
    })

    fun uninstallFlatpak(context: Context, id: String) = act(context, "flatpak-$id", { app, fresh ->
        if (fresh.flatpakApps.none { it.id == id }) return@act false
        val error = FlatpakManager.uninstall(app, id) { step, _ -> main.post { progress = step } }
        if (error != null) main.post { lastError = error }
        error == null
    })

    fun pruneFlatpak(context: Context) = act(context, "flatpak-prune", { app, _ ->
        val error = FlatpakManager.prune(app) { step, _ -> main.post { progress = step } }
        if (error != null) main.post { lastError = error }
        error == null
    })

    private fun deleteComponent(app: Context, usage: ComponentUsage): Boolean {
        if (usage.inUse) return false
        usage.packageFile?.let { file ->
            return runCatching { ComponentsManager.deletePackage(app, file) }.onFailure { Log.w(TAG, "kept $file", it) }.isSuccess
        }
        val proton = usage.protonId ?: return false
        return ComponentsManager.deleteUnusedOriginal(app, proton, usage.comp, usage.version)
    }

    private fun finish(app: Context, freed: Long?, onDone: (Long?) -> Unit) {
        var rescanned: StorageReport? = null
        var rescanError: String? = null
        try {
            rescanned = scanner(app)
        } catch (t: Throwable) {
            Log.w(TAG, "storage rescan after cleanup failed", t)
            rescanError = errorMessage(t)
        }
        main.post {
            try {
                if (rescanned != null) {
                    scanError = null
                    publish(app, rescanned)
                } else {
                    scanError = rescanError ?: "scan failed"
                }
            } catch (t: Throwable) {
                Log.w(TAG, "could not publish storage report", t)
                scanError = errorMessage(t)
            } finally {
                cleaning = false
                progress = null
            }
            lastFreed = freed
            runCatching { onDone(freed) }.onFailure { Log.w(TAG, "storage action callback failed", it) }
            if (refreshAgain) refresh(app, force = true)
        }
    }

    private fun cleanItem(app: Context, report: StorageReport, item: CleanItem) {
        when (item) {
            CleanItem.OLD_TOOLS -> report.unusedTools.filter { it.reason != ToolReason.CUSTOM }.forEach(::deleteTool)
            CleanItem.UNUSED_CUSTOM -> report.unusedTools.filter { it.reason == ToolReason.CUSTOM }.forEach(::deleteTool)
            CleanItem.UNUSED_COMPONENTS -> report.unusedComponents.forEach { deleteComponent(app, it) }
            CleanItem.LEFTOVERS -> report.leftovers.filter { it.safe }.forEach(::deleteLeftover)
            CleanItem.LEFTOVERS_UNSURE -> report.leftovers.filter { !it.safe }.forEach(::deleteLeftover)
            CleanItem.LOGS -> SessionArtifacts.deleteFolders(report.logs) { FileOps.delete(it) }
            CleanItem.SHADERS -> report.games.flatMap { it.shaderDirs }.forEach { FileOps.delete(it) }
            CleanItem.SYSTEM_CACHES -> report.systemCaches.flatMap { it.files }.forEach { FileOps.delete(it) }
        }
    }

    // A session could start mid-delete and find half a tool, so it is moved aside under the start lock first. The
    // aside folder is one level up, where Steam does not look for tools, and on the same volume.
    internal fun deleteTool(tool: ToolUsage) {
        val aside = tool.dirs.map { File(File(it.parentFile?.parentFile, ".droiddeck-removing"), it.name) }
        aside.forEach { FileOps.delete(it) }
        synchronized(SessionState.startLock) {
            check(!SessionState.running) { "a session started" }
            tool.manifests.forEach { check(!it.exists() || it.delete()) { "cannot delete $it" } }
            tool.dirs.zip(aside).forEach { (dir, to) ->
                to.parentFile?.mkdirs()
                check(!dir.exists() || dir.renameTo(to)) { "cannot move $dir aside" }
            }
        }
        aside.forEach { FileOps.delete(it) }
        aside.mapNotNull { it.parentFile }.distinct().forEach { if (it.list()?.isEmpty() == true) it.delete() }
    }

    private fun deleteLeftover(leftover: Leftover) {
        leftover.prefix?.let { FileOps.delete(it) }
        leftover.shaders?.let { FileOps.delete(it) }
    }

    fun format(bytes: Long): String {
        val gb = bytes / (1024.0 * 1024 * 1024)
        return when {
            gb >= 100 -> String.format(java.util.Locale.US, "%.0f GB", gb)
            gb >= 10 -> String.format(java.util.Locale.US, "%.1f GB", gb)
            gb >= 0.995 -> String.format(java.util.Locale.US, "%.2f GB", gb)
            bytes >= 1024L * 1024 -> String.format(java.util.Locale.US, "%.0f MB", bytes / (1024.0 * 1024))
            else -> "0 MB"
        }
    }
}
