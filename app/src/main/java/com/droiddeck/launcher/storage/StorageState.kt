package com.droiddeck.launcher.storage

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.util.Log
import com.droiddeck.launcher.R
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.droiddeck.launcher.files.FileOps
import com.droiddeck.launcher.gpu.LosslessInstall
import com.droiddeck.launcher.runtime.FlatpakManager
import com.droiddeck.launcher.session.ComponentsManager
import com.droiddeck.launcher.session.ProtonExtras
import com.droiddeck.launcher.session.ProtonOnCard
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.stores.StoreGameSidecar
import java.io.File

enum class CleanItem { OLD_TOOLS, LEFTOVERS, LEFTOVERS_UNSURE, LOGS, SYSTEM_CACHES, UNUSED_CUSTOM, UNUSED_COMPONENTS, SHADERS }

data class CleanResult(val freedBytes: Long?, val skippedItems: Set<CleanItem> = emptySet(), val interrupted: Boolean = false, val failedItems: Set<CleanItem> = emptySet())

object StorageState {
    private const val TAG = "StorageState"
    const val LOW_SPACE_BYTES = 10L * 1024 * 1024 * 1024
    private const val FRESH_MS = 5L * 60 * 1000

    private val preservationLock = Any()
    private val policyLock = Any()
    private val cleanupRunLock = Any()
    private var nextCleanupRunId = 0L
    @Volatile private var activeCleanupRunId: Long? = null
    @Volatile private var cancelledCleanupRunId = -1L

    private fun cleanupCancelled(runId: Long) = cancelledCleanupRunId == runId

    var preserveGameFiles by mutableStateOf(true)
        private set

    private fun preservationPreferences(context: Context) =
        context.applicationContext.getSharedPreferences("storage-cleanup", Context.MODE_PRIVATE)

    private fun hasLauncherPolicyMarker(context: Context, value: Boolean): Boolean =
        runCatching {
            context.applicationContext.openFileInput("storage-cleanup-policy-owner").bufferedReader().use { it.readText() == "v1:$value" }
        }.getOrDefault(false)

    private fun writeLauncherPolicyMarker(context: Context, value: Boolean): Boolean =
        runCatching {
            context.applicationContext.openFileOutput("storage-cleanup-policy-owner", Context.MODE_PRIVATE).bufferedWriter().use { it.write("v1:$value") }
            true
        }.getOrDefault(false)

    fun loadGameFilePreservation(context: Context) = synchronized(policyLock) {
        val preferences = preservationPreferences(context)
        val stored = preferences.all["preserve_game_files"] as? Boolean ?: true
        if (!hasLauncherPolicyMarker(context, stored)) {
            if (preferences.edit().putBoolean("preserve_game_files", true).putBoolean("policy_initialized", true).commit()) {
                writeLauncherPolicyMarker(context, true)
            }
            preserveGameFiles = true
        } else {
            preserveGameFiles = stored
        }
    }

    fun setGameFilePreservation(context: Context, enabled: Boolean): Boolean = synchronized(policyLock) {
        val preferences = preservationPreferences(context)
        val storedPrevious = preferences.all["preserve_game_files"] as? Boolean ?: true
        val previous = if (hasLauncherPolicyMarker(context, storedPrevious)) storedPrevious else true
        val wasInitialized = preferences.all["policy_initialized"] as? Boolean ?: false
        if (preferences.edit().putBoolean("preserve_game_files", enabled).putBoolean("policy_initialized", true).commit()) {
            if (writeLauncherPolicyMarker(context, enabled)) {
                preserveGameFiles = enabled
                return@synchronized true
            }
        }
        // SharedPreferences may update its in-memory map even when the disk write fails.
        preferences.edit().putBoolean("preserve_game_files", previous).putBoolean("policy_initialized", wasInitialized).commit()
        writeLauncherPolicyMarker(context, previous)
        preserveGameFiles = previous
        false
    }

    fun resetGameFilePreservation(context: Context): Boolean {
        synchronized(cleanupRunLock) {
            activeCleanupRunId?.let { cancelledCleanupRunId = it }
        }
        return synchronized(preservationLock) deletionLock@ {
            synchronized(policyLock) policyUpdate@ {
                val preferences = preservationPreferences(context)
                val storedPrevious = preferences.all["preserve_game_files"] as? Boolean ?: true
                val previous = if (hasLauncherPolicyMarker(context, storedPrevious)) storedPrevious else true
                val wasInitialized = preferences.all["policy_initialized"] as? Boolean ?: false
                if (preferences.edit().putBoolean("preserve_game_files", true).putBoolean("policy_initialized", true).commit() &&
                    writeLauncherPolicyMarker(context, true)) {
                    preserveGameFiles = true
                    return@policyUpdate true
                }
                preferences.edit().putBoolean("preserve_game_files", previous).putBoolean("policy_initialized", wasInitialized).commit()
                writeLauncherPolicyMarker(context, previous)
                preserveGameFiles = previous
                false
            }
        }
    }

    var report by mutableStateOf<StorageReport?>(null)
        private set
    var scanning by mutableStateOf(false)
        private set
    var cleaning by mutableStateOf(false)
        private set
    var storeBatch by mutableStateOf(false)
        private set
    val busy: Boolean get() = cleaning || storeBatch
    private var refreshAgain = false
    val storeSizes = androidx.compose.runtime.mutableStateMapOf<String, Long>()
    private var measuringStores = false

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
        Thread({
            val started = android.os.SystemClock.elapsedRealtime()
            for ((key, folder) in wanted) {
                val bytes = runCatching { StorageScan.measure(folder) }.getOrDefault(0L)
                main.post { storeSizes[key] = bytes }
            }
            Log.i(TAG, "measured ${wanted.size} store games on removable storage in ${android.os.SystemClock.elapsedRealtime() - started} ms")
            main.post {
                measuringStores = false
                measureStoreGames(app)
            }
        }, "storage-store-sizes").start()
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
        Thread({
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
            main.post {
                measuringCards = false
                measureCardGames()
            }
        }, "storage-card-sizes").start()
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
        Thread({
            val result = runCatching { scan(app) }
                .onFailure { Log.w(TAG, "storage scan failed", it) }.getOrNull()
            main.post {
                if (result != null) publish(app, result)
                scanning = false
                if (refreshAgain) refresh(app, force = true)
            }
        }, "storage-scan").start()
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

    fun safeBytes(report: StorageReport): Long = SAFE.sumOf { bytes(report, it) }

    fun clean(context: Context, items: Set<CleanItem>, onDone: (CleanResult) -> Unit) {
        if (busy || SessionState.running) { onDone(CleanResult(null)); return }
        val app = context.applicationContext
        appContext = app
        val runId = synchronized(cleanupRunLock) {
            (++nextCleanupRunId).also { activeCleanupRunId = it }
        }
        cleaning = true
        Thread({
            val before = freeBytes(app)
            val fresh = runCatching { scan(app) }.onFailure { Log.w(TAG, "storage scan before cleanup failed", it) }.getOrNull()
            val skipped = mutableSetOf<CleanItem>()
            val failedItems = mutableSetOf<CleanItem>()
            if (fresh != null && !SessionState.running) {
                val protectedItems = setOf(CleanItem.LEFTOVERS, CleanItem.LEFTOVERS_UNSURE, CleanItem.SHADERS)
                for (item in items) {
                    if (cleanupCancelled(runId)) break
                    synchronized(preservationLock) {
                        if (!cleanupCancelled(runId)) {
                            if (synchronized(policyLock) { preserveGameFiles } && item in protectedItems) {
                                skipped += item
                            } else {
                                runCatching { cleanItem(fresh, item, runId, failedItems) }.onFailure {
                                    if (it !is java.util.concurrent.CancellationException) failedItems += item
                                    Log.w(TAG, "could not clean $item", it)
                                }
                            }
                        }
                    }
                }
            }
            val freed = if (fresh == null) null else (freeBytes(app) - before).coerceAtLeast(0)
            Log.i(TAG, "cleaned ${items.joinToString()} and freed $freed bytes")
            synchronized(cleanupRunLock) {
                if (activeCleanupRunId == runId) activeCleanupRunId = null
            }
            val interrupted = cleanupCancelled(runId)
            finish(app, freed) { onDone(CleanResult(it, skipped, interrupted, failedItems)) }
        }, "storage-clean").start()
    }

    fun removeTool(context: Context, tool: ToolUsage, onDone: (Long?) -> Unit, onFailure: () -> Unit = {}) {
        if (tool.state != ToolState.UNUSED || busy || SessionState.running) { onDone(null); return }
        val app = context.applicationContext
        cleaning = true
        Thread({
            val before = freeBytes(app)
            val current = runCatching { scan(app) }.getOrNull()?.tools?.firstOrNull { it.key == tool.key }
            var failed = false
            val freed = if (current?.state == ToolState.UNUSED && !SessionState.running) {
                val removed = runCatching { deleteTool(current) }.onFailure {
                    Log.w(TAG, "could not remove ${tool.key}", it)
                }.getOrDefault(false)
                if (!removed) {
                    failed = true
                    Log.w(TAG, "incomplete removal of ${tool.key}")
                }
                (freeBytes(app) - before).coerceAtLeast(0)
            } else {
                failed = true
                Log.w(TAG, "kept ${tool.key}: it is in use now or could not be checked")
                null
            }
            finish(app, freed) {
                if (failed) onFailure()
                onDone(it)
            }
        }, "storage-remove-tool").start()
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
        Thread({
            val free = { volume?.let { v -> runCatching { StatFs(v.path).availableBytes }.getOrDefault(0L) } ?: freeBytes(app) }
            val before = free()
            val fresh = runCatching { scan(app) }.getOrNull()
            val done = fresh != null && !SessionState.running &&
                runCatching { action(app, fresh) }.onFailure { Log.w(TAG, "$name failed", it); main.post { lastError = it.message } }.getOrDefault(false)
            val freed = if (done && measure) (free() - before).coerceAtLeast(0) else null
            Log.i(TAG, "$name: freed $freed bytes")
            main.post { progress = null }
            finish(app, freed, onDone)
        }, "storage-$name").start()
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

    fun removeLeftover(context: Context, l: Leftover, onProtected: () -> Unit = {}) {
        var blockedByProtection = false
        act(context, "leftover-${l.appId}", { app, fresh ->
            synchronized(preservationLock) {
                if (synchronized(policyLock) { preserveGameFiles }) {
                    blockedByProtection = true
                    return@synchronized false
                }
                val leftover = fresh.leftovers.firstOrNull { it.appId == l.appId && it.prefix?.path == l.prefix?.path && it.shaders?.path == l.shaders?.path }
                    ?: return@synchronized false
                val deleted = deleteLeftover(leftover)
                if (!deleted) main.post { lastError = app.getString(R.string.storage_leftover_remove_failed) }
                deleted
            }
        }, onDone = { if (blockedByProtection) onProtected() })
    }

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
        com.droiddeck.launcher.stores.StoresState.uninstall(app, next.game) { uninstallNext(app, rest.drop(1)) }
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

    fun removeDirs(context: Context, dirs: List<java.io.File>, onProtected: (Int) -> Unit = {}) {
        var protectedCount = 0
        act(context, "remove-${dirs.size}", { _, fresh ->
            synchronized(preservationLock) {
                val allowed = (fresh.games.flatMap { it.shaderDirs + listOfNotNull(it.prefixDir) } + fresh.leftovers.flatMap { listOfNotNull(it.prefix, it.shaders) } +
                    fresh.kept.filter { keptRemovable(fresh, it) }.flatMap { listOfNotNull(it.dir, it.shaders) }).mapTo(HashSet()) { it.path }
                val preserve = synchronized(policyLock) { preserveGameFiles }
                val protected = if (preserve) fresh.leftovers.flatMap { listOfNotNull(it.prefix, it.shaders) }.mapTo(HashSet()) { it.path } else emptySet()
                val wanted = dirs.distinctBy { it.path }
                protectedCount = wanted.count { it.path in protected }
                val targets = wanted.filter { it.path in allowed && it.path !in protected }
                if (targets.size < wanted.size) Log.w(TAG, "kept ${wanted.size - targets.size} folders that are no longer safe to remove")
                targets.forEach { check(FileOps.delete(it)) { "cannot delete $it" } }
                targets.isNotEmpty()
            }
        }, onDone = { onProtected(protectedCount) })
    }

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
        val rescanned = runCatching { scan(app) }.getOrNull()
        main.post {
            if (rescanned != null) publish(app, rescanned)
            cleaning = false
            lastFreed = freed
            onDone(freed)
            if (refreshAgain) refresh(app, force = true)
        }
    }

    private fun cleanItem(report: StorageReport, item: CleanItem, runId: Long, failedItems: MutableSet<CleanItem>) {
        fun checkCleanup() {
            if (cleanupCancelled(runId)) throw java.util.concurrent.CancellationException("Storage cleanup cancelled")
        }
        fun delete(file: java.io.File?): Boolean {
            checkCleanup()
            return FileOps.delete(file) { cleanupCancelled(runId) }
        }
        fun cleanTools(tools: List<ToolUsage>) {
            tools.forEach { tool ->
                checkCleanup()
                try {
                    if (!deleteTool(tool)) {
                        failedItems += item
                        Log.w(TAG, "incomplete removal of tool ${tool.key}")
                    }
                } catch (e: java.util.concurrent.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failedItems += item
                    Log.w(TAG, "could not remove tool ${tool.key}", e)
                }
            }
        }
        when (item) {
            CleanItem.OLD_TOOLS -> cleanTools(report.unusedTools.filter { it.reason != ToolReason.CUSTOM })
            CleanItem.UNUSED_CUSTOM -> cleanTools(report.unusedTools.filter { it.reason == ToolReason.CUSTOM })
            CleanItem.UNUSED_COMPONENTS -> report.unusedComponents.forEach {
                checkCleanup()
                if (!deleteComponent(appContext!!, it)) failedItems += item
            }
            // Finish each prefix and its shader directory before checking reset cancellation for the next leftover.
            CleanItem.LEFTOVERS -> report.leftovers.filter { it.safe }.forEach {
                checkCleanup()
                if (!deleteLeftover(it)) {
                    failedItems += item
                    Log.w(TAG, "incomplete removal of leftover ${it.appId}")
                }
            }
            CleanItem.LEFTOVERS_UNSURE -> report.leftovers.filter { !it.safe }.forEach {
                checkCleanup()
                if (!deleteLeftover(it)) {
                    failedItems += item
                    Log.w(TAG, "incomplete removal of leftover ${it.appId}")
                }
            }
            CleanItem.LOGS -> report.logs.forEach { if (!delete(it)) failedItems += item }
            CleanItem.SHADERS -> report.games.flatMap { it.shaderDirs }.distinctBy { it.toPath().toAbsolutePath().normalize().toString() }.forEach { if (!delete(it)) failedItems += item }
            CleanItem.SYSTEM_CACHES -> report.systemCaches.flatMap { it.files }.forEach { if (!delete(it)) failedItems += item }
        }
    }

    // Hide tools from Steam before deleting them; retain manifests until all directories are gone.
    internal fun deleteTool(tool: ToolUsage, isCancelled: () -> Boolean = { false }): Boolean {
        if (tool.key.startsWith("pending-removal:")) {
            var deleted = true
            for (dir in tool.dirs) {
                if (!FileOps.delete(dir, isCancelled)) deleted = false
                else File(dir.parentFile, ".droiddeck-pending-${dir.name}").delete()
            }
            return deleted
        }
        val aside = tool.dirs.map { dir ->
            val parent = File(dir.parentFile?.parentFile, ".droiddeck-removing")
            val path = File(parent, dir.name)
            val marker = File(parent, ".droiddeck-pending-${path.name}")
            val owned = runCatching { marker.readText() == "v1:${path.absolutePath}" }.getOrDefault(false)
            // Never claim an unowned parked directory left by an older failed purge.
            if (path.exists() && !owned) File(parent, "${dir.name}-${System.nanoTime()}") else path
        }
        for (path in aside) {
            val marker = File(path.parentFile, ".droiddeck-pending-${path.name}")
            val owned = runCatching { marker.readText() == "v1:${path.absolutePath}" }.getOrDefault(false)
            check(!path.exists() || (owned && FileOps.delete(path, isCancelled))) { "cannot clear unowned or undeletable $path" }
            if (owned && !path.exists()) marker.delete()
        }

        val moved = mutableListOf<Pair<File, File>>()
        val detachedManifests = mutableListOf<Pair<File, File>>()
        synchronized(SessionState.startLock) {
            check(!isCancelled()) { "storage cleanup cancelled" }
            check(!SessionState.running) { "a session started" }
            try {
                for ((dir, target) in tool.dirs.zip(aside)) {
                    check(!isCancelled()) { "storage cleanup cancelled" }
                    if (!dir.exists()) continue
                    target.parentFile?.mkdirs()
                    val marker = File(target.parentFile, ".droiddeck-pending-${target.name}")
                    val markerValue = "v1:${target.absolutePath}"
                    if (marker.exists()) check(runCatching { marker.readText() == markerValue }.getOrDefault(false)) { "unowned pending marker $marker" }
                    else check(runCatching { marker.writeText(markerValue); true }.getOrDefault(false)) { "cannot mark pending removal $target" }
                    if (!dir.renameTo(target)) {
                        if (!moved.any { it.second == target }) marker.delete()
                        error("cannot move $dir aside")
                    }
                    moved += dir to target
                }
                // Hide registrations before releasing the startup lock, so a new session cannot
                // plan mounts from a tool whose files have already been parked.
                for (manifest in tool.manifests) {
                    if (!manifest.exists()) continue
                    val expected = tool.manifestContents[manifest.path]
                        ?: runCatching { manifest.readText() }.getOrDefault("")
                    check(runCatching { manifest.readText() == expected }.getOrDefault(false)) {
                        "manifest changed since storage scan: $manifest"
                    }
                    val detached = File(manifest.parentFile, ".droiddeck-removing-${manifest.name}-${System.nanoTime()}")
                    check(manifest.renameTo(detached)) { "cannot detach manifest $manifest" }
                    detachedManifests += manifest to detached
                    if (!runCatching { detached.readText() == expected }.getOrDefault(false)) {
                        if (!manifest.exists() && !detached.renameTo(manifest))
                            Log.w(TAG, "could not restore changed manifest $detached to $manifest")
                        error("manifest changed during removal: $manifest")
                    }
                }
            } catch (e: Throwable) {
                for ((manifest, detached) in detachedManifests.asReversed()) {
                    if (detached.exists() && !manifest.exists() && !detached.renameTo(manifest))
                        Log.w(TAG, "could not restore manifest $detached to $manifest")
                }
                for ((dir, target) in moved.asReversed()) {
                    if (target.exists()) {
                        dir.parentFile?.mkdirs()
                        if (!target.renameTo(dir)) Log.w(TAG, "could not restore tool directory $target to $dir")
                        else File(target.parentFile, ".droiddeck-pending-${target.name}").delete()
                    }
                }
                throw e
            }
        }

        // Delete detached manifests before purging directories. A Steam-written successor at the
        // original path survives because only the captured detached instance is removed.
        var manifestsDeleted = true
        for ((manifest, detached) in detachedManifests) {
            if (detached.exists() && !FileOps.delete(detached, isCancelled)) {
                manifestsDeleted = false
                synchronized(SessionState.startLock) {
                    if (!manifest.exists() && detached.exists() && !detached.renameTo(manifest))
                        Log.w(TAG, "could not restore manifest $detached to $manifest")
                }
            }
        }
        if (!manifestsDeleted) {
            synchronized(SessionState.startLock) {
                for ((dir, target) in moved.asReversed()) {
                    if (target.exists() && !dir.exists()) {
                        dir.parentFile?.mkdirs()
                        if (!target.renameTo(dir)) Log.w(TAG, "could not restore tool directory $target to $dir")
                        else File(target.parentFile, ".droiddeck-pending-${target.name}").delete()
                    }
                }
            }
            return false
        }

        var directoriesDeleted = true
        for ((_, path) in moved) {
            try {
                if (FileOps.delete(path, isCancelled)) {
                    File(path.parentFile, ".droiddeck-pending-${path.name}").delete()
                } else {
                    directoriesDeleted = false
                }
            } catch (e: java.util.concurrent.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "could not delete tool directory $path", e)
                directoriesDeleted = false
            }
        }
        // Failed purges keep their markers for a later retry; successful purges remove theirs.
        aside.mapNotNull { it.parentFile }.distinct().forEach { parent ->
            if (parent.list()?.isEmpty() == true) parent.delete()
        }
        return directoriesDeleted

    private fun deleteLeftover(leftover: Leftover, isCancelled: () -> Boolean = { false }): Boolean {
        var success = true
        leftover.prefix?.let { if (!FileOps.delete(it, isCancelled)) success = false }
        leftover.shaders?.let { if (!FileOps.delete(it, isCancelled)) success = false }
        return success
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
