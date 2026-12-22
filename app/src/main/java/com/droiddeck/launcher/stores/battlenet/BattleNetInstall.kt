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
import com.droiddeck.launcher.stores.StoreLanguage
import com.droiddeck.launcher.stores.StoresState
import com.droiddeck.launcher.stores.download.DownloadEntry
import com.droiddeck.launcher.stores.download.DownloadQueue
import com.droiddeck.launcher.stores.download.DownloadStage
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object BattleNetInstall {
    private const val TAG = "BattleNetInstall"
    internal const val PROGRESS = "BNET_PROGRESS "
    internal const val STATE = "BNET_STATE "
    internal const val DONE = "BNET_DONE "
    internal const val ERROR = "BNET_ERROR "
    private const val CN = "cn"
    internal const val BUILD_INFO = ".build.info"
    private const val CHECK_AGAIN_MS = 30 * 60_000L
    private const val START_WAIT_MS = 60_000L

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

    val updates = mutableStateMapOf<String, Boolean>()

    /** Uids of installs DroidDeck asked the Agent for that have not finished; only those may be removed on cancel. Saved, as the download queue is. */
    private fun agentInstalls(context: Context) = context.applicationContext.getSharedPreferences("battlenet_agent_installs", Context.MODE_PRIVATE)

    internal fun agentInstalling(context: Context, uid: String): Boolean = agentInstalls(context).contains(uid)

    internal fun setAgentInstalling(context: Context, uid: String, on: Boolean) =
        agentInstalls(context).edit().apply { if (on) putBoolean(uid, true) else remove(uid) }.apply()

    fun product(id: String): String? = BattleNet.title(id)?.product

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
        val entry = DownloadEntry(
            Store.BATTLENET, item.id, item.title, cover = item.tallImageUrl ?: item.imageUrl,
            location = StoreInstallRoot.labelFor(app, folder),
        )
        DownloadQueue.enqueue(app, entry) { BattleNetInstaller(app, item, folder, update) }
    }

    /** The folder holding `.build.info`: an Agent install lists a WoW flavor's own folder, one level down. */
    fun gameRoot(folder: File): File =
        generateSequence(folder) { it.parentFile }.take(2).firstOrNull { File(it, BUILD_INFO).isFile } ?: folder

    /**
     * Whether more than one product is installed in a root (WoW's retail and Classic share one). The
     * store engine adopts a root as one game, with one sidecar, one listing and one uninstall, so a
     * shared root stays with the Agent.
     */
    internal fun sharedRoot(root: File): Boolean {
        val file = File(root, BUILD_INFO)
        if (!file.exists()) return false
        // A table that cannot be read or does not name its products is not proof of a single product.
        val rows = runCatching { file.readLines() }.getOrNull()?.filter { it.isNotBlank() && !it.startsWith("#") } ?: return true
        if (rows.isEmpty()) return true
        val product = rows[0].split('|').map { it.substringBefore('!') }.indexOf("Product")
        if (product < 0) return true
        val named = rows.drop(1).map { it.split('|').getOrNull(product).orEmpty() }
        // A row that names no product, or no row at all, is an unknown state, not a single product.
        if (named.any(String::isEmpty)) return true
        return named.distinct().size != 1
    }

    /** The language (`enUS`, `deDE`, …) a `.build.info` lists in its active row's tags; null when it names none. */
    internal fun localeOf(text: String): String? {
        val rows = text.lines().filter { it.isNotBlank() && !it.startsWith("#") }
        if (rows.size < 2) return null
        val head = rows[0].split('|').map { it.substringBefore('!') }
        val tags = head.indexOf("Tags")
        val active = head.indexOf("Active")
        if (tags < 0) return null
        val row = rows.drop(1).map { it.split('|') }.firstOrNull { active < 0 || it.getOrNull(active) == "1" } ?: return null
        return Regex("(?<![A-Za-z])[a-z]{2}[A-Z]{2}(?![A-Za-z])").find(row.getOrNull(tags).orEmpty())?.value
    }

    /** The language a folder's game is installed in: its record's, else its `.build.info`'s (in the folder or the root above it). */
    internal fun installedLocale(folder: File, recorded: String?): String? =
        recorded?.takeIf { it.isNotEmpty() }
            ?: listOf(folder, gameRoot(folder)).distinct().firstNotNullOfOrNull { dir ->
                runCatching { localeOf(File(dir, BUILD_INFO).readText()) }.getOrNull()
            }

    /** The branch (`us`, `eu`, …) a `.build.info` lists, read on its own: it does not need a valid build key. */
    internal fun branchOf(text: String): String? {
        val rows = text.lines().filter { it.isNotBlank() && !it.startsWith("#") }
        if (rows.size < 2) return null
        val head = rows[0].split('|').map { it.substringBefore('!') }
        val branch = head.indexOf("Branch")
        val active = head.indexOf("Active")
        if (branch < 0) return null
        val row = rows.drop(1).map { it.split('|') }.firstOrNull { active < 0 || it.getOrNull(active) == "1" } ?: return null
        return row.getOrNull(branch)?.takeIf { it.matches(Regex("[a-z]{2}")) }
    }

    fun update(context: Context, game: InstalledStoreGame) {
        val app = context.applicationContext
        if (BattleNetNative.ready() && !sharedRoot(gameRoot(game.folder)) &&
            BattleNetDownload.installedBranchAndLanguageKnown(updateItem(game, game.sidecar.id), gameRoot(game.folder))) {
            val item = updateItem(game, game.sidecar.id)
            val root = gameRoot(game.folder)
            game.folder.parentFile?.parentFile?.let { com.droiddeck.launcher.stores.download.SavedQueue.remember(app, item, it) }
            val entry = DownloadEntry(Store.BATTLENET, item.id, item.title, cover = item.tallImageUrl ?: item.imageUrl, location = StoreInstallRoot.labelFor(app, root))
            DownloadQueue.enqueue(app, entry) { BattleNetDownload(app, item, root) }
            return
        }
        Thread({
            val item = updateItem(game, installUid(app, game))
            game.folder.parentFile?.parentFile?.let { com.droiddeck.launcher.stores.download.SavedQueue.remember(app, item, it) }
            enqueue(app, item, game.folder, update = true)
        }, "battlenet-update").start()
    }

    internal fun updateItem(game: InstalledStoreGame, uid: String) = CatalogItem(
        Store.BATTLENET, game.sidecar.id, game.sidecar.title, game.sidecar.hero, tallImageUrl = game.sidecar.cover, owned = true,
        // Taken from the entry the update was started from, not the disk: a record of ours that is later missing is then a failure, not an adoption.
        extra = mapOf(INSTALL_UID to uid, UPDATE_FOLDER to game.folder.absolutePath) +
            (if (!game.sidecar.extra[BattleNetDownload.PRODUCT].isNullOrEmpty()) mapOf(ENGINE_UPDATE to "1") else emptyMap()),
    )

    internal fun updateFolder(item: CatalogItem): File? = item.extra[UPDATE_FOLDER]?.let(::File)

    internal fun isEngineUpdate(item: CatalogItem): Boolean = item.extra[ENGINE_UPDATE] == "1"

    internal const val ENGINE_UPDATE = "engineUpdate"
    internal const val INSTALL_UID = "installUid"
    internal const val UPDATE_FOLDER = "updateFolder"
    internal const val STALLED = "stalled"

    internal fun registered(context: Context, id: String): BattleNet.Game? {
        val product = BattleNet.title(id)?.product
        return runCatching {
            BattleNet.games(context).firstOrNull { if (product != null) it.title.product == product else it.uid == id }
        }.getOrNull()
    }

    internal fun agentInstallUid(item: CatalogItem, title: BattleNet.Title? = BattleNet.title(item.id)): String? =
        item.extra[INSTALL_UID] ?: title?.agentInstallUid

    internal fun installUid(context: Context, game: InstalledStoreGame): String =
        registered(context, game.sidecar.id)?.installUid ?: game.sidecar.id

    fun uninstall(context: Context, game: InstalledStoreGame): Boolean {
        if (product(game.sidecar.id) == null || !BattleNet.installed(context)) return false
        val done = agentUninstall(context, installUid(context, game))
        if (done) StoresState.post { StoresState.notifyLibraryChanged(context.applicationContext) }
        return done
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
        val now = System.currentTimeMillis()
        synchronized(checkedAt) {
            if (!force && now - (checkedAt[id] ?: 0L) < CHECK_AGAIN_MS) return
            checkedAt[id] = now
        }
        fun retryLater() = synchronized(checkedAt) { if (checkedAt[id] == now) checkedAt.remove(id) }
        checks.execute {
            val local = runCatching { buildKey(File(folder, BUILD_INFO).readText()) }.getOrNull()
                ?: return@execute retryLater()
            val latest = runCatching { latestBuild(fetch(versionsUrl(local.first, product)), local.first) }
                .onFailure { Log.w(TAG, "versions of $product: ${it.javaClass.simpleName}") }.getOrNull()
                ?: return@execute retryLater()
            val behind = latest != local.second
            Log.i(TAG, "$id: ${if (behind) "update available" else "up to date"}")
            StoresState.post { if (behind) updates[id] = true else updates.remove(id) }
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
            reason == "agent 703" || reason?.contains("(error 703)") == true -> return context.getString(R.string.bnet_dl_folder_access)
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

internal class BattleNetInstaller(
    private val app: Context,
    private val item: CatalogItem,
    private val folder: File,
    private val update: Boolean,
    private val agentUninstall: (Context, String) -> Boolean = BattleNetInstall::agentUninstall,
) : DownloadQueue.DownloadJob {
    private val cancelled = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val ended = java.util.concurrent.CountDownLatch(1)
    private var before = 0L
    private var kept = -1L
    @Volatile private var registered: BattleNet.Game? = null

    override fun run(handle: DownloadQueue.JobHandle): String? {
        started.set(true)
        try {
            return if (cancelled.get()) null else work(handle)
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
        val registered = (if (update) null else BattleNetInstall.registered(app, title.uid)).also { this.registered = it }
        val updating = update || registered != null
        val target = registered?.folder ?: folder
        val requested = BattleNetInstall.agentInstallUid(item, title)
            ?: throw IllegalStateException(app.getString(R.string.bnet_dl_failed, item.id))
        val uid = registered?.installUid ?: requested
        val args = if (updating) listOf("agent-update", uid)
        else {
            folder.mkdirs()
            val guest = AddedGames.guestPath(app, folder) ?: throw IllegalStateException(app.getString(R.string.bnet_dl_failed, folder.path))
            val (country, region) = BattleNetInstall.country(Locale.getDefault())
            BattleNetInstall.setAgentInstalling(app, uid, true)
            listOf("agent-install", uid, product, guest, BattleNetInstall.localeTag(app), country, region)
        }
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
        BattleNetInstall.setAgentInstalling(app, requested, false)
        handle.log("Battle.net: ${item.title} ${if (updating) "updated" else "installed"} ${done?.optString("version").orEmpty()}".trimEnd())
        StoresState.post {
            BattleNetInstall.updates.remove(item.id)
            StoresState.notifyLibraryChanged(app)
        }
        BattleNetInstall.check(item.id, target, force = true)
        return target.absolutePath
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

    override fun cancel(deleteFiles: Boolean) {
        cancelled.set(true)
        if (!deleteFiles || update) return
        val uid = BattleNetInstall.agentInstallUid(item) ?: return
        Thread({
            if (started.get() && !ended.await(END_WAIT_S, TimeUnit.SECONDS)) Log.w("BattleNetInstall", "the cancelled install of $uid is still stopping")
            val existing = registered
            val ours = BattleNetInstall.agentInstalling(app, uid)
            val gone = ours && agentUninstall(app, uid)
            if (gone) BattleNetInstall.setAgentInstalling(app, uid, false)
            if (folder.isDirectory && (gone || folder.list().isNullOrEmpty())) com.droiddeck.launcher.core.FileUtils.delete(folder)
            Log.i("BattleNetInstall", "cancelled install of $uid: " + when {
                gone -> "removed"
                ours -> "left for Battle.net to remove"
                existing != null -> "Battle.net already had it in ${existing.folder}"
                else -> "Battle.net was never asked to install it"
            })
        }, "battlenet-cancel").start()
    }
}

private const val END_WAIT_S = 120L
