package com.droiddeck.launcher.stores.battlenet

import android.content.Context
import android.util.Log
import androidx.compose.runtime.mutableStateMapOf
import com.droiddeck.launcher.R
import com.droiddeck.launcher.frontend.AddedGames
import com.droiddeck.launcher.runtime.BattleNet
import com.droiddeck.launcher.runtime.GuestCommand
import com.droiddeck.launcher.session.GameStorage
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.InstalledStoreGame
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreInstallRoot
import com.droiddeck.launcher.stores.StoreInstalls
import com.droiddeck.launcher.stores.StoreLanguage
import com.droiddeck.launcher.stores.StoresState
import com.droiddeck.launcher.stores.download.DownloadEntry
import com.droiddeck.launcher.stores.download.DownloadQueue
import com.droiddeck.launcher.stores.download.DownloadStage
import com.droiddeck.launcher.stores.download.SavedQueue
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object BattleNetInstall {
    internal fun isCleaning(folder: File): Boolean = folder.absolutePath in cleanupRunning

    private const val TAG = "BattleNetInstall"
    internal const val PROGRESS = "BNET_PROGRESS "
    internal const val STATE = "BNET_STATE "
    internal const val DONE = "BNET_DONE "
    internal const val ERROR = "BNET_ERROR "
    private const val CN = "cn"
    private const val BUILD_INFO = ".build.info"
    private const val CHECK_AGAIN_MS = 30 * 60_000L
    private const val CHECK_RETRY_MS = 30_000L
    private const val CHECK_RETRY_MAX = 2
    private const val START_WAIT_MS = 60_000L
    private val reconciling = AtomicBoolean(false)
    private val reconcileLock = Any()
    private var reconcileAt = 0L

    /** Blizzard serves China from battlenet.com.cn; its global version hostnames do not answer for that region. */
    internal fun versionsUrl(region: String, product: String): String =
        "https://" + (if (region == CN) "cn.version.battlenet.com.cn" else "$region.version.battle.net") +
            "/v2/products/$product/versions"

    internal val LOCALES = listOf(
        "enUS", "enGB", "esMX", "esES", "ptBR", "ptPT", "frFR", "deDE", "itIT", "ruRU", "jaJP", "koKR", "plPL", "trTR",
        "zhTW", "zhCN", "thTH", "arSA",
    )

    internal val checks = Executors.newSingleThreadExecutor { r -> Thread(r, "battlenet-updates") }
    internal val checkedAt = HashMap<String, Long>()
    private val checkAttempts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val checkRetry = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "battlenet-update-retry").apply { isDaemon = true }
    }

    /** Test seams: the version service and the delayed re-check. */
    internal var fetchVersions: (String) -> String = ::fetch
    internal var scheduleRecheck: (() -> Unit, Long) -> Unit = { body, delay ->
        checkRetry.schedule(Runnable { body() }, delay, TimeUnit.MILLISECONDS)
    }

    val updates = mutableStateMapOf<String, Boolean>()

    fun updateKey(id: String, folder: File?): String = "$id@${folder?.absolutePath ?: ""}"

    fun product(id: String): String? = BattleNet.title(id)?.product

    /** The China client serves StarCraft II, Diablo II and Diablo III from products of their own; anbs_cn shares anbs. */
    private val CN_PRODUCTS = mapOf(
        "osi" to "osic",
        "s2" to "s2c",
        "diablo3" to "d3cn",
    )

    internal fun chinaProduct(id: String): String? = CN_PRODUCTS[id]

    fun headless(item: CatalogItem): Boolean = item.store == Store.BATTLENET && product(item.id) != null

    internal fun locale(locale: Locale): String {
        val language = locale.language.lowercase(Locale.ROOT)
        if (language == "zh") {
            val traditional = locale.script.equals("Hant", true) || locale.country.uppercase(Locale.ROOT) in setOf("TW", "HK", "MO")
            return if (traditional) "zhTW" else "zhCN"
        }
        val exact = language + locale.country.uppercase(Locale.ROOT)
        return LOCALES.firstOrNull { it == exact } ?: LOCALES.firstOrNull { it.startsWith(language) } ?: "enUS"
    }

    internal fun country(locale: Locale): Pair<String, String> {
        val two = locale.country.uppercase(Locale.ROOT)
        val three = runCatching { locale.isO3Country.uppercase(Locale.ROOT) }.getOrDefault("")
        return if (two.matches(Regex("[A-Z]{2}")) && three.matches(Regex("[A-Z]{3}"))) three to two else "USA" to "US"
    }

    internal fun binds(context: Context): List<String> {
        GameStorage.effective(context)?.let { library ->
            if (!File(library.path).isDirectory) throw IllegalStateException(context.getString(R.string.game_sync_err_game_storage))
        }
        return StoreInstallRoot.guestBinds(context)
    }

    internal fun run(context: Context, args: List<String>, cancelled: AtomicBoolean?, onLine: (String) -> Unit): Int =
        GuestCommand.run(
            context, listOf(BattleNet.PROGRAM) + args, logName = "battlenet-agent",
            extraBinds = binds(context), fastPath = true, cancelled = cancelled, onLine = onLine,
        )

    fun enqueue(context: Context, item: CatalogItem, folder: File, update: Boolean = false) {
        val app = context.applicationContext
        val recorded = item.extra[PREEXISTING]
        val tagged = if (recorded == "0" || recorded == "1") item
        else item.copy(extra = item.extra + (PREEXISTING to "pending"))
        val entry = DownloadEntry(
            Store.BATTLENET, tagged.id, tagged.title, cover = tagged.tallImageUrl ?: tagged.imageUrl,
            location = StoreInstallRoot.labelFor(app, folder),
            cleanupKey = "${Store.BATTLENET.id}:${tagged.id}",
        )
        val ownership = Ownership(tagged)
        val accepted = DownloadQueue.enqueue(app, entry, onAccepted = {
            SavedQueue.remember(app, tagged, folder.parentFile?.parentFile)
        }) { BattleNetInstaller(app, tagged, folder, update, ownership) }
        if (!accepted && DownloadQueue.isCancelling(entry.cleanupKey ?: entry.key)) {
            StoresState.post { android.widget.Toast.makeText(app, R.string.bnet_dl_cleaning_up, android.widget.Toast.LENGTH_LONG).show() }
        }
    }

    fun update(context: Context, game: InstalledStoreGame) {
        val app = context.applicationContext
        Thread({
            val uid = installUid(app, game)
            if (uid == null) {
                Log.w(TAG, "no Battle.net install matches ${game.folder}")
                StoresState.logLine("Battle.net: no registration matches ${game.folder.name}; update it from Battle.net")
                StoresState.post { updates.remove(updateKey(game.sidecar.id, game.folder)) }
            } else {
                enqueue(app, updateItem(game, uid), game.folder, update = true)
            }
        }, "battlenet-update").start()
    }

    internal fun updateItem(game: InstalledStoreGame, uid: String) = CatalogItem(
        Store.BATTLENET, game.sidecar.id, game.sidecar.title, game.sidecar.hero, tallImageUrl = game.sidecar.cover, owned = true,
        extra = mapOf(INSTALL_UID to uid, UPDATE_FOLDER to game.folder.absolutePath),
    )

    internal fun updateFolder(item: CatalogItem): File? = item.extra[UPDATE_FOLDER]?.let(::File)

    internal const val INSTALL_UID = "installUid"
    internal const val PREEXISTING = "preexisting"
    internal const val UPDATE_FOLDER = "updateFolder"
    internal const val STALLED = "stalled"

    /** The registration of this folder: games() keeps one copy per launch code, so a second copy is not in it. */
    internal fun installUid(context: Context, game: InstalledStoreGame): String? =
        runCatching { BattleNet.installedRegistrationAt(context, game.sidecar.id, game.folder) }.getOrNull()?.first

    fun uninstall(context: Context, game: InstalledStoreGame): Boolean {
        if (product(game.sidecar.id) == null || !BattleNet.installed(context)) return false
        val uid = installUid(context, game) ?: return false
        val done = agentUninstall(context, uid)
        val gone = registrationsGone(context, game.sidecar.id, game.folder, UNINSTALL_VERIFY_MS)
        if (gone == null || gone.isNotEmpty()) {
            Log.w(TAG, "uninstall $uid: the registration in ${game.folder.path} is still there")
            return false
        }
        if (!done) Log.i(TAG, "uninstall $uid: registration gone after the Agent stopped")
        BattleNetCleanup.clear(context, game.folder)
        StoresState.post { StoresState.notifyLibraryChanged(context.applicationContext) }
        return true
    }

    internal fun registrationsGone(context: Context, id: String, folder: File, timeoutMs: Long): List<String>? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val found = runCatching { BattleNet.registrationsAt(context, id, folder) }.getOrNull() ?: return null
            if (found.isEmpty() || System.currentTimeMillis() >= deadline) return found
            Thread.sleep(250)
        }
    }

    /**
     * Retries the markers a cancelled install leaves when the registration it wrote is still
     * present, or when it wrote one after the cancellation had already looked.
     */
    fun reconcile(context: Context) {
        val app = context.applicationContext
        if (BattleNetCleanup.pending(app).isEmpty()) return
        if (!reconciling.compareAndSet(false, true)) return
        Thread({
            try {
                reconcileNow(app)
            } finally {
                reconciling.set(false)
                scheduleReconcile(app)
            }
        }, "battlenet-cleanup-reconcile").start()
    }

    /** Runs another pass when the earliest outstanding cleanup record falls due, without waiting for an unrelated refresh. */
    internal fun scheduleReconcile(context: Context) {
        val app = context.applicationContext
        val next = BattleNetCleanup.pending(app).minOfOrNull { it.nextAt } ?: return
        val now = System.currentTimeMillis()
        val due = maxOf(next, now + RECONCILE_MIN_DELAY_MS)
        synchronized(reconcileLock) {
            if (reconcileAt > now && reconcileAt <= due) return
            reconcileAt = due
        }
        checkRetry.schedule(Runnable { reconcile(app) }, due - now, TimeUnit.MILLISECONDS)
    }

    internal fun reconcileNow(
        context: Context,
        uninstall: (String) -> Boolean = { agentUninstall(context, it) },
        verifyMs: Long = CLEANUP_VERIFY_MS,
        watchMs: Long = CLEANUP_WATCH_MS,
    ) {
        val now = System.currentTimeMillis()
        var removed = false
        for (pending in BattleNetCleanup.pending(context)) {
            if (pending.nextAt > now) continue
            if (pending.folder.absolutePath in cleanupRunning) continue
            if (StoreInstalls.isDiscarding(pending.folder)) continue
            val key = DownloadEntry(Store.BATTLENET, pending.id, pending.id).key
            if (!DownloadQueue.holdForRemoval(key)) continue
            try {
                val current = BattleNetCleanup.get(context, pending.folder)
                if (current == null || current.stamp != pending.stamp || current.id != pending.id ||
                    current.createdFolder != pending.createdFolder || current.state != pending.state ||
                    current.attempts != pending.attempts || current.nextAt != pending.nextAt
                ) continue
                val found = runCatching { BattleNet.registrationsAt(context, pending.id, pending.folder) }.getOrNull()
                if (found == null) {
                    retry(context, pending, "the registrations could not be read")
                    continue
                }
                if (found.isEmpty()) {
                    val existed = pending.folder.exists()
                    if (pending.createdFolder && existed && (BattleNet.folderHasRegistrations(context, pending.folder) != false || !deleteFolder(pending.folder))) {
                        retry(context, pending, "the folder could not be deleted")
                        continue
                    }
                    if (pending.createdFolder && existed) removed = true
                    if (pending.state == BattleNetCleanup.WATCHING && pending.attempts < CLEANUP_MAX_ATTEMPTS) {
                        BattleNetCleanup.update(context, pending.folder, BattleNetCleanup.WATCHING, pending.attempts + 1, now + watchMs)
                        continue
                    }
                    BattleNetCleanup.clear(context, pending.folder)
                    Log.i(TAG, "cleanup of ${pending.folder.path}: no registration remains")
                    continue
                }
                for (uid in found) uninstall(uid)
                removed = true
                val left = registrationsGone(context, pending.id, pending.folder, verifyMs)
                if (left == null || left.isNotEmpty()) {
                    retry(context, pending, "the registration in ${pending.folder.path} is still there")
                    continue
                }
                if (pending.createdFolder && pending.folder.exists() && (BattleNet.folderHasRegistrations(context, pending.folder) != false || !deleteFolder(pending.folder))) {
                    retry(context, pending, "the folder could not be deleted")
                    continue
                }
                BattleNetCleanup.clear(context, pending.folder)
                Log.i(TAG, "cleanup of ${pending.folder.path}: ${if (pending.createdFolder) "removed" else "registration removed; folder kept"}")
            } finally {
                DownloadQueue.releaseRemoval(key)
            }
        }
        if (removed) StoresState.post { StoresState.notifyLibraryChanged(context.applicationContext) }
    }

    private fun retry(context: Context, pending: BattleNetCleanup.Pending, reason: String) {
        val attempts = pending.attempts + 1
        val delay = if (attempts >= CLEANUP_MAX_ATTEMPTS) 10 * 60_000L else CLEANUP_RETRY_MS
        BattleNetCleanup.update(context, pending.folder, pending.state, attempts, System.currentTimeMillis() + delay)
        Log.w(TAG, "cleanup of ${pending.folder.path} is pending: $reason")
    }

    internal fun deleteFolder(folder: File): Boolean {
        com.droiddeck.launcher.core.FileUtils.delete(folder)
        return !folder.exists()
    }

    internal fun agentUninstall(context: Context, uid: String): Boolean {
        val stop = AtomicBoolean(false)
        val started = AtomicBoolean(false)
        val done = AtomicBoolean(false)
        val guard = Thread({
            try {
                Thread.sleep(START_WAIT_MS)
                if (!started.get()) stop.set(true)
            } catch (_: InterruptedException) {
            }
        }, "battlenet-uninstall-wait").apply { isDaemon = true; start() }
        val code = runCatching {
            run(context, listOf("agent-uninstall", uid), stop) { line ->
                if (line == STATE + "starting") started.set(true)
                if (line.startsWith(DONE)) done.set(true)
            }
        }.onFailure { Log.w(TAG, "uninstall $uid", it) }.getOrDefault(-1)
        guard.interrupt()
        Log.i(TAG, "uninstall $uid: ${if (done.get()) "done" else if (stop.get()) "Battle.net stayed busy" else "exit $code"}")
        return done.get()
    }

    internal fun buildKey(text: String): Pair<String, String>? {
        val rows = text.lines().filter { it.isNotBlank() }
        if (rows.size < 2) return null
        val head = rows[0].split('|').map { it.substringBefore('!') }
        val branch = head.indexOf("Branch")
        val active = head.indexOf("Active")
        val key = head.indexOf("Build Key")
        if (branch < 0 || key < 0) return null
        val row = rows.drop(1).map { it.split('|') }.firstOrNull { active < 0 || it.getOrNull(active) == "1" } ?: return null
        val region = row.getOrNull(branch)?.takeIf { it.matches(Regex("[a-z]{2}")) } ?: return null
        val build = row.getOrNull(key)?.takeIf { it.matches(Regex("[0-9a-f]{32}")) } ?: return null
        return region to build
    }

    internal fun latestBuild(text: String, region: String): String? {
        val rows = text.lines().filter { it.isNotBlank() && !it.startsWith("##") }
        if (rows.isEmpty()) return null
        val head = rows[0].split('|').map { it.substringBefore('!') }
        val at = head.indexOf("Region")
        val key = head.indexOf("BuildConfig")
        if (at < 0 || key < 0) return null
        return rows.drop(1).map { it.split('|') }.firstOrNull { it.getOrNull(at) == region }?.getOrNull(key)
            ?.takeIf { it.matches(Regex("[0-9a-f]{32}")) }
    }

    fun checkUpdate(context: Context, game: InstalledStoreGame, force: Boolean = false) = check(game.sidecar.id, game.folder, force)

    internal fun check(id: String, folder: File, force: Boolean) {
        val product = product(id) ?: return
        val key = updateKey(id, folder)
        val now = System.currentTimeMillis()
        synchronized(checkedAt) {
            if (!force && now - (checkedAt[key] ?: 0L) < CHECK_AGAIN_MS) return
            // A new regular check starts a new retry cycle; a forced re-check does not.
            if (!force) checkAttempts.remove(key)
            checkedAt[key] = now
        }
        fun retryLater(reschedule: Boolean = false, keepResult: Boolean = false) {
            synchronized(checkedAt) { if (checkedAt[key] == now) checkedAt.remove(key) }
            // A failed request does not show the copy is current: keep the last confirmed result for an unchanged build.
            if (!keepResult) StoresState.post { updates.remove(key) }
            if (!reschedule) return
            // A build that changed while the request ran can be checked again, but only a few times.
            val attempt = checkAttempts.merge(key, 1) { old, _ -> old + 1 } ?: 1
            if (attempt > CHECK_RETRY_MAX) return
            scheduleRecheck({
                Log.i(TAG, "$id: the build changed while checking; asking the version service again")
                check(id, folder, force = true)
            }, CHECK_RETRY_MS * attempt)
        }
        checks.execute {
            val local = runCatching { buildKey(File(folder, BUILD_INFO).readText()) }.getOrNull()
                ?: return@execute retryLater()
            val served = if (local.first == CN) chinaProduct(id) ?: product else product
            val latest = runCatching { latestBuild(fetchVersions(versionsUrl(local.first, served)), local.first) }
                .onFailure { Log.w(TAG, "versions of $served: ${it.javaClass.simpleName}") }.getOrNull()
                ?: return@execute retryLater(keepResult = true)
            val current = runCatching { buildKey(File(folder, BUILD_INFO).readText()) }.getOrNull()
                ?: return@execute retryLater()
            if (current != local) return@execute retryLater(reschedule = true)
            val behind = latest != current.second
            Log.i(TAG, "$id: ${if (behind) "update available" else "up to date"}")
            StoresState.post { if (behind) updates[key] = true else updates.remove(key) }
            checkAttempts.remove(key)
        }
    }

    private fun fetch(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 15_000
            setRequestProperty("User-Agent", "DroidDeck")
        }
        try {
            if (conn.responseCode != 200) throw java.io.IOException("HTTP ${conn.responseCode}")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    internal fun failure(context: Context, reason: String?, code: Int): String {
        val detail = when {
            reason == null -> "exit $code"
            reason == "client" -> return context.getString(R.string.bnet_dl_client_first)
            reason == STALLED -> return context.getString(R.string.bnet_dl_stalled)
            reason.startsWith("agent ") -> context.getString(R.string.bnet_dl_agent_error, reason.removePrefix("agent "))
            else -> reason.removePrefix("stopped ")
        }
        return context.getString(R.string.bnet_dl_failed, detail)
    }

    internal fun localeTag(context: Context): String = locale(StoreLanguage.localeFor(null, context))

    internal enum class Step { PREPARING, DOWNLOADING, APPLYING }

    internal fun step(state: Int, phase: Int, current: Long, total: Long): Step = when {
        state == DONE_STATE || phase == APPLY_PHASE || total > 0L && current >= total -> Step.APPLYING
        total > 0L -> Step.DOWNLOADING
        else -> Step.PREPARING
    }

    private const val DONE_STATE = 1004
    private const val APPLY_PHASE = 2000
}

internal class Ownership(item: CatalogItem) {
    @Volatile var known = item.extra[BattleNetInstall.PREEXISTING] in setOf("0", "1")
    @Volatile var preexisting = item.extra[BattleNetInstall.PREEXISTING] == "1"
    val createdFolder = AtomicBoolean(false)
}

internal class BattleNetInstaller(
    private val app: Context,
    private val item: CatalogItem,
    private val folder: File,
    private val update: Boolean,
    private val ownership: Ownership = Ownership(item),
    private val registrationWaitMs: Long = REGISTRATION_WAIT_MS,
    private val cleanupVerifyMs: Long = CLEANUP_VERIFY_MS,
    private val uninstall: (String) -> Boolean = { BattleNetInstall.agentUninstall(app, it) },
    private val registration: () -> List<String>? = {
        BattleNet.registrationsAt(app, item.id, folder)
    },
) : DownloadQueue.DownloadJob {
    private val cancelled = AtomicBoolean(false)
    private val cleanupStarted = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val queueKey = DownloadEntry(Store.BATTLENET, item.id, item.title).key
    private val ended = java.util.concurrent.CountDownLatch(1)

    private var before = 0L
    private var kept = -1L

    override fun run(handle: DownloadQueue.JobHandle): String? {
        if (!cancelled.get() && !ownership.known) {
            val found = runCatching { registration() }.getOrNull()
            if (found == null) {
                // Nothing has been touched yet: without knowing who owns a registration a later cancel could not tell
                // a task-created one from a pre-existing one, so stop here and let a retry establish it.
                ownership.preexisting = true
                ended.countDown()
                throw IllegalStateException(app.getString(R.string.bnet_dl_ownership_unknown))
            }
            ownership.preexisting = found.isNotEmpty()
            ownership.known = true
            SavedQueue.remember(
                app,
                item.copy(extra = item.extra + (BattleNetInstall.PREEXISTING to if (ownership.preexisting) "1" else "0")),
                folder.parentFile?.parentFile,
            )
            // A process stop after the Agent registers must restore the decision made before it did.
            runCatching { DownloadQueue.checkpoint() }.onFailure {
                ended.countDown()
                throw IllegalStateException(app.getString(R.string.bnet_dl_ownership_unknown), it)
            }
        }
        started.set(true)
        try {
            return if (cancelled.get()) null else work(handle)
        } catch (t: Throwable) {
            if (!cancelled.get()) BattleNetCleanup.clearActive(app, folder)
            throw t
        } finally {
            ended.countDown()
        }
    }

    private fun work(handle: DownloadQueue.JobHandle): String? {
        before = DownloadQueue.entry(handle.key)?.bytesTotal ?: 0L
        handle.stage(DownloadStage.MANIFEST, app.getString(R.string.bnet_dl_starting))
        if (!BattleNet.installed(app)) throw IllegalStateException(app.getString(R.string.bnet_dl_client_first))
        val title = BattleNet.title(item.id)
        val product = title?.product ?: throw IllegalStateException(app.getString(R.string.bnet_dl_failed, item.id))
        val uid = item.extra[BattleNetInstall.INSTALL_UID] ?: title.uid
        if (!update && folder.mkdirs()) {
            ownership.createdFolder.set(true)
            BattleNetCleanup.markActive(app, folder, item.id, createdFolder = true)
        }
        val guest = AddedGames.guestPath(app, folder) ?: throw IllegalStateException(app.getString(R.string.bnet_dl_failed, folder.path))
        val (country, region) = BattleNetInstall.country(Locale.getDefault())
        val args = if (update) listOf("agent-update", uid)
        else listOf("agent-install", uid, product, guest, BattleNetInstall.localeTag(app), country, region)
        var done: JSONObject? = null
        var reason: String? = null
        val code = BattleNetInstall.run(app, args, cancelled) { line ->
            when {
                line.startsWith(BattleNetInstall.PROGRESS) ->
                    runCatching { JSONObject(line.removePrefix(BattleNetInstall.PROGRESS)) }.getOrNull()?.let { progress(handle, it) }
                line == BattleNetInstall.STATE + "waiting" -> handle.stage(DownloadStage.MANIFEST, app.getString(R.string.bnet_dl_waiting))
                line == BattleNetInstall.STATE + "queued" -> handle.stage(DownloadStage.MANIFEST, app.getString(R.string.bnet_dl_queued))
                line == BattleNetInstall.STATE + "starting" -> handle.stage(DownloadStage.MANIFEST, app.getString(R.string.bnet_dl_starting))
                line.startsWith(BattleNetInstall.DONE) -> done = runCatching { JSONObject(line.removePrefix(BattleNetInstall.DONE)) }.getOrNull()
                line.startsWith(BattleNetInstall.ERROR) -> reason = line.removePrefix(BattleNetInstall.ERROR)
            }
        }
        if (cancelled.get()) return null
        if (done == null) throw IllegalStateException(BattleNetInstall.failure(app, reason, code))
        handle.log("Battle.net: ${item.title} ${if (update) "updated" else "installed"} ${done?.optString("version").orEmpty()}".trimEnd())
        StoresState.post {
            BattleNetInstall.updates.remove(BattleNetInstall.updateKey(item.id, folder))
            StoresState.notifyLibraryChanged(app)
        }
        BattleNetInstall.check(item.id, folder, force = true)
        // A cancel that arrived meanwhile has written PENDING; only the install's own ACTIVE marker is ours to drop.
        BattleNetCleanup.clearActive(app, folder)
        return folder.absolutePath
    }

    private fun progress(handle: DownloadQueue.JobHandle, status: JSONObject) {
        val current = status.optLong("download_current", 0L)
        val total = status.optLong("download_total", 0L)
        when (BattleNetInstall.step(status.optInt("state", 0), status.optInt("phase", 0), current, total)) {
            BattleNetInstall.Step.PREPARING -> handle.stage(DownloadStage.MANIFEST, app.getString(R.string.stores_stage_checking))
            BattleNetInstall.Step.DOWNLOADING -> {
                if (kept < 0L) kept = (before - total).coerceAtLeast(0L)
                handle.progress(kept + current, kept + total)
            }
            BattleNetInstall.Step.APPLYING -> handle.stage(DownloadStage.INSTALL)
        }
    }

    /**
     * The client writes the install registration a little after the download starts; a cancel
     * right after the request would otherwise read an empty list and leave the registration behind.
     */
    private fun registrationsWaiting(): List<String>? {
        val deadline = System.currentTimeMillis() + registrationWaitMs
        while (true) {
            val found = runCatching { registration() }.getOrNull() ?: return null
            if (found.isNotEmpty() || System.currentTimeMillis() >= deadline) return found
            Thread.sleep(250)
        }
    }

    override fun cancel(deleteFiles: Boolean) {
        cancelled.set(true)
        if (!deleteFiles || update) {
            if (update) DownloadQueue.cleanupFinished(queueKey)
            return
        }
        if (!cleanupStarted.compareAndSet(false, true)) return
        if (!started.get() && !ownership.known) ownership.preexisting = true
        val initialCreated = BattleNetCleanup.get(app, folder)?.createdFolder ?: ownership.createdFolder.get()
        val path = folder.absolutePath
        cleanupRunning.add(path)
        if (!ownership.preexisting) {
            BattleNetCleanup.mark(app, folder, item.id, initialCreated, BattleNetCleanup.PENDING)
        }
        val cleanup = Thread({
            var discarding = false
            try {
                val stopped = !started.get() || ended.await(END_WAIT_S, TimeUnit.SECONDS)
                val createdFolder = ownership.createdFolder.get() || (BattleNetCleanup.get(app, folder)?.createdFolder ?: false)
                if (!ownership.preexisting && createdFolder != initialCreated) {
                    BattleNetCleanup.mark(app, folder, item.id, createdFolder, BattleNetCleanup.PENDING)
                }
                if (ownership.preexisting) {
                    BattleNetCleanup.clear(app, folder)
                    Log.i("BattleNetInstall", "cancelled install left the pre-existing registration in ${folder.path}")
                } else if (!stopped) {
                    pending(createdFolder, "the cancelled install is still stopping")
                } else {
                    StoreInstalls.beginDiscard(folder)
                    discarding = true
                    val created = registrationsWaiting()
                    if (created == null) {
                        pending(createdFolder, "the registrations could not be read")
                    } else if (created.isEmpty()) {
                        if (createdFolder && (BattleNet.folderHasRegistrations(app, folder) != false || !BattleNetInstall.deleteFolder(folder))) {
                            pending(createdFolder, "the folder could not be deleted")
                        } else {
                            BattleNetCleanup.mark(app, folder, item.id, createdFolder, BattleNetCleanup.WATCHING)
                            BattleNetCleanup.update(app, folder, BattleNetCleanup.WATCHING, 0, System.currentTimeMillis() + CLEANUP_WATCH_MS)
                            Log.i("BattleNetInstall", "cancelled install of ${item.id}: no registration yet; watching ${folder.path}")
                        }
                    } else {
                        for (uid in created.distinct()) uninstall(uid)
                        val left = registrationsGoneHere(cleanupVerifyMs)
                        if (left == null || left.isNotEmpty()) {
                            pending(createdFolder, "the registration in ${folder.path} is still there")
                        } else if (createdFolder && (BattleNet.folderHasRegistrations(app, folder) != false || !BattleNetInstall.deleteFolder(folder))) {
                            pending(createdFolder, "the folder could not be deleted")
                        } else {
                            BattleNetCleanup.clear(app, folder)
                            Log.i("BattleNetInstall", "cancelled install of ${created.first()}: ${if (createdFolder) "removed" else "registration removed; folder kept"}")
                        }
                    }
                }
            } finally {
                cleanupRunning.remove(path)
                if (discarding) StoreInstalls.endDiscard(folder)
                DownloadQueue.cleanupFinished(queueKey)
                BattleNetInstall.scheduleReconcile(app)
            }
        }, "battlenet-cancel")
        try {
            cleanup.start()
        } catch (t: Throwable) {
            cleanupRunning.remove(path)
            DownloadQueue.cleanupFinished(queueKey)
            throw t
        }
    }

    private fun pending(createdFolder: Boolean, reason: String) {
        BattleNetCleanup.mark(app, folder, item.id, createdFolder, BattleNetCleanup.PENDING)
        BattleNetCleanup.update(app, folder, BattleNetCleanup.PENDING, 1, System.currentTimeMillis() + CLEANUP_RETRY_MS)
        Log.w("BattleNetInstall", "cleanup of ${folder.path} is pending: $reason")
    }

    private fun registrationsGoneHere(timeoutMs: Long): List<String>? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val found = runCatching { registration() }.getOrNull() ?: return null
            if (found.isEmpty() || System.currentTimeMillis() >= deadline) return found
            Thread.sleep(250)
        }
    }
}

private const val END_WAIT_S = 120L
private const val REGISTRATION_WAIT_MS = 5_000L
private val cleanupRunning = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
private const val RECONCILE_MIN_DELAY_MS = 5_000L
private const val CLEANUP_VERIFY_MS = 30_000L
private const val CLEANUP_WATCH_MS = 15_000L
private const val CLEANUP_RETRY_MS = 60_000L
private const val CLEANUP_MAX_ATTEMPTS = 4
private const val UNINSTALL_VERIFY_MS = 30_000L
