package com.droiddeck.launcher.stores.battlenet

import android.content.Context
import android.net.Uri
import android.util.Log
import com.droiddeck.launcher.R
import com.droiddeck.launcher.frontend.AddedGames
import com.droiddeck.launcher.runtime.BattleNet
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.session.GameStorage
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.InstalledStoreGame
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreAccounts
import com.droiddeck.launcher.stores.StoreBackend
import com.droiddeck.launcher.stores.StoreGameSidecar
import com.droiddeck.launcher.stores.StoreInstallRoot
import com.droiddeck.launcher.stores.StoreShelves
import com.droiddeck.launcher.stores.StoresState
import com.droiddeck.launcher.stores.download.DownloadEntry
import com.droiddeck.launcher.stores.download.DownloadQueue
import com.droiddeck.launcher.stores.download.DownloadStage
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

object BattleNetClient {
    private const val TAG = "BattleNetClient"
    const val DOWNLOAD_ID = "battlenet-client"
    const val DOWNLOAD_KEY = "battlenet:$DOWNLOAD_ID"
    const val REQUEST = "battlenet-request"
    internal const val INSTALLER_URL = "https://downloader.battle.net/download/getInstallerForGame?os=win&gameProgram=BATTLENET_APP&version=Live"
    private const val SETUP = "root/.cache/droiddeck/battlenet/Battle.net-Setup.exe"
    private const val CONFIG = "pfx/drive_c/users/steamuser/AppData/Roaming/Battle.net/Battle.net.config"
    internal const val MIN_SETUP = 1L shl 20
    private val work = Executors.newSingleThreadExecutor { r -> Thread(r, "battlenet-client") }

    private val sequence = AtomicLong()

    @Volatile var opener: ((List<String>) -> Unit)? = null

    fun setup(context: Context): File = File(LinuxRuntime.rootDir(context), SETUP)

    internal fun setupReady(file: File): Boolean = runCatching {
        file.length() >= MIN_SETUP && file.inputStream().use { input ->
            val head = ByteArray(2)
            input.read(head) == 2 && head[0] == 'M'.code.toByte() && head[1] == 'Z'.code.toByte()
        }
    }.getOrDefault(false)

    internal fun account(config: String?): String? {
        val client = runCatching { JSONObject(config ?: return null).optJSONObject("Client") }.getOrNull() ?: return null
        if (client.optString("AutoLogin") != "true") return null
        return client.optString("SavedAccountNames").split(',').map { it.trim() }.firstOrNull { it.isNotEmpty() }
    }

    private fun config(context: Context) = File(BattleNet.prefix(context), CONFIG)

    fun signedInAs(context: Context): String? =
        if (!BattleNet.installed(context)) null
        else account(runCatching { config(context).readText() }.getOrNull())?.let(StoreAccounts::maskEmail)

    /** Held with [BattleNetAuth]'s lock, so a client refresh cannot clear or replace a ticket a sign-in is saving. */
    fun syncAccount(context: Context): Boolean = synchronized(BattleNetAuth) {
        // One read decides: a native login that cannot be read right now is not a missing one, and the client's
        // account must not replace it or clear its tickets.
        val (saved, unreadable) = StoreAccounts.readWithStatus(context, Store.BATTLENET)
        if (unreadable || BattleNetAuth.isNative(saved)) return@synchronized false
        val name = signedInAs(context)
        if (name == saved?.optString("display_name")?.takeIf { it.isNotBlank() }) return@synchronized false
        if (name == null) StoreAccounts.clear(context, Store.BATTLENET)
        else StoreAccounts.write(context, Store.BATTLENET, JSONObject().put("display_name", name))
        Log.i(TAG, if (name == null) "Battle.net is signed out" else "Battle.net is signed in")
        true
    }

    fun refresh(context: Context) {
        val app = context.applicationContext
        work.execute {
            if (runCatching { syncAccount(app) }.getOrDefault(false)) StoresState.notifyLibraryChanged(app)
        }
    }

    fun signIn(context: Context) {
        val app = context.applicationContext
        work.execute {
            if (BattleNet.installed(app) || setupReady(setup(app))) {
                open(emptyList())
                return@execute
            }
            StoresState.post {
                if (DownloadQueue.isActive(DOWNLOAD_KEY)) return@post
                val entry = DownloadEntry(
                    Store.BATTLENET, DOWNLOAD_ID, app.getString(R.string.bnet_name),
                    location = StoreInstallRoot.labelFor(app, setup(app)),
                )
                DownloadQueue.enqueue(app, entry) { SetupDownload(app) }
                StoresState.openDownloads = true
            }
        }
    }

    fun signOut(context: Context) {
        val file = config(context)
        runCatching {
            val json = JSONObject(file.readText())
            json.optJSONObject("Client")?.put("AutoLogin", "false") ?: return@runCatching
            val staged = File(file.path + ".droiddeck")
            staged.writeText(json.toString(4))
            check(staged.renameTo(file))
            Log.i(TAG, "Battle.net will ask for a sign-in at its next start")
        }.onFailure { Log.w(TAG, "Battle.net's sign-in kept: ${it.javaClass.simpleName}") }
    }

    fun request(sessionRoot: File, args: List<String>): Boolean = runCatching {
        require(args.none { '\n' in it })
        val now = System.nanoTime()
        val name = "$REQUEST.%020d".format(java.util.Locale.ROOT, sequence.updateAndGet { maxOf(it + 1, now) })
        val staged = File(sessionRoot, "$name.tmp")
        staged.writeText(args.joinToString("\n") + "\n")
        check(staged.renameTo(File(sessionRoot, name)))
        Log.i(TAG, "handed ${args.firstOrNull()} to the open Battle.net")
    }.onFailure { Log.w(TAG, "Battle.net request not left: ${it.javaClass.simpleName}") }.isSuccess

    fun clearRequests(sessionRoot: File) {
        sessionRoot.listFiles { file -> file.name == REQUEST || file.name.startsWith("$REQUEST.") }?.forEach { it.delete() }
    }

    fun open(args: List<String>) {
        StoresState.post { opener?.invoke(args) }
    }

    fun library(context: Context, root: File? = preferred(context)): List<String> =
        root?.let { AddedGames.guestPath(context, StoreInstallRoot.storeDir(it, Store.BATTLENET)) }?.let { listOf("--library", it) }.orEmpty()

    internal fun preferred(context: Context): File? {
        val second = StoreInstallRoot.libraryRoot(context)?.absolutePath
        return StoreInstallRoot.targets(context).firstOrNull { it.root.absolutePath == second && (it.root.isDirectory || it.root.mkdirs()) }?.root
            ?: StoreInstallRoot.internalRoot(context).takeIf { second == null && !GameStorage.disconnected(context) }
    }

    fun installGame(context: Context, uid: String, root: File) {
        val app = context.applicationContext
        work.execute { open(library(app, root) + listOf("install-game", uid)) }
    }

    internal fun downloaded(context: Context) {
        Log.i(TAG, "Battle.net's installer downloaded from Blizzard")
        open(emptyList())
        StoresState.post { StoresState.notifyLibraryChanged(context) }
    }
}

object BattleNetBackend : StoreBackend {
    override val store: Store = Store.BATTLENET

    /** The sign-in flow for a game's [code] (null: the account sign-in) in [region] (null: the account's, else the device's). */
    internal fun loginFlow(code: String?, region: String?, userAgent: String): com.droiddeck.launcher.stores.StoreLoginActivity.Flow {
        val where = region?.takeIf { it in setOf("us", "eu", "kr", "cn") } ?: BattleNetAuth.defaultRegion()
        return if (code != null) BattleNetTicketLogin(where, code, userAgent) else BattleNetLogin(where, userAgent)
    }

    /** Whether a game installed by the store engine still needs its own ticket. */
    fun needsTicket(context: Context, game: InstalledStoreGame): Boolean {
        if (game.sidecar.extra[BattleNetDownload.PRODUCT].isNullOrEmpty()) return false
        val code = BattleNet.title(game.sidecar.id)?.code ?: return false
        val account = BattleNetAuth.account(context) ?: return true
        return code !in account.tickets
    }

    fun signInFor(context: Context, game: InstalledStoreGame) {
        val code = BattleNet.title(game.sidecar.id)?.code ?: return
        open(context, code)
    }

    override fun signIn(context: Context) {
        if (!BattleNetNative.ready()) return BattleNetClient.signIn(context)
        open(context, null)
    }

    private fun open(context: Context, code: String?) {
        val region = BattleNetAuth.account(context)?.region ?: BattleNetAuth.defaultRegion()
        context.startActivity(
            android.content.Intent(context, com.droiddeck.launcher.stores.StoreLoginActivity::class.java)
                .putExtra(com.droiddeck.launcher.stores.StoreLoginActivity.EXTRA_STORE, store.id)
                .putExtra(com.droiddeck.launcher.stores.StoreLoginActivity.EXTRA_BNET_REGION, region)
                .apply { code?.let { putExtra(com.droiddeck.launcher.stores.StoreLoginActivity.EXTRA_BNET_CODE, it) } }
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    override fun signOut(context: Context) {
        signOutChecked(context)
    }

    /** Signs out; false when the saved ticket could not be removed (read under the lock that clears it). */
    fun signOutChecked(context: Context): Boolean {
        // The sign-out clears the account under the claim lock, once; it ends when the web cookies are gone.
        val cookies = java.util.concurrent.CountDownLatch(1)
        val removed = BattleNetAuth.signOut(context) { cookies.countDown() }
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            var cleared = runCatching { cookies.await(10, java.util.concurrent.TimeUnit.SECONDS) }.getOrDefault(false)
            if (!cleared) {
                // Expire them once more and wait longer; the next sign-in also clears the web session before it opens.
                val again = java.util.concurrent.CountDownLatch(1)
                BattleNetAuth.forget { again.countDown() }
                cleared = runCatching { again.await(30, java.util.concurrent.TimeUnit.SECONDS) }.getOrDefault(false)
            }
            if (!cleared) StoresState.logLine("Battle.net: the web session could not be cleared in time; the next sign-in clears it first")
        }
        BattleNetClient.signOut(context)
        StoresState.post { StoresState.shelves.remove(store); StoresState.found.remove(store) }
        return removed
    }

    override fun syncLibrary(context: Context, force: Boolean) {
        val app = context.applicationContext
        Thread({
            val generation = BattleNetAuth.generation
            val owned = ownedFor(app, force)
            publishLibrary(app, generation, owned)
        }, "battlenet-library").start()
    }

    /**
     * What the account owns. A Windows-client account has no ownership list on the web, but the games installed
     * here are still its library, so it gets an empty one; a web account whose read failed gets null, which keeps what was last published.
     */
    private fun ownedFor(app: Context, force: Boolean): List<BattleNet.Title>? {
        runCatching { BattleNetLibrary.owned(app, force) }.getOrNull()?.let { return it }
        val (saved, unreadable) = StoreAccounts.readWithStatus(app, store)
        return if (!unreadable && saved != null && !BattleNetAuth.isNative(saved)) emptyList() else null
    }

    /**
     * Publishes the library built for the account read under [generation]. A result for an account
     * that has since changed or signed out is dropped. [owned] is null when the read failed and
     * nothing was read before: the library is then left as it is (absent, so it is asked for again).
     */
    private fun publishLibrary(app: Context, generation: Long, owned: List<BattleNet.Title>?, alsoShelves: StoreShelves? = null) {
        val full = owned?.let { runCatching { libraryItems(app, it) }.getOrDefault(emptyList()) }
        StoresState.post {
            alsoShelves?.let { StoresState.shelves[store] = it }
            if (generation == BattleNetAuth.generation && full != null) StoresState.library[store] = full
            if (alsoShelves != null) StoresState.notifyLibraryChanged(app)
        }
    }

    /** What the library lists: the games the account owns and every game installed here, by either installer. */
    private fun libraryItems(context: Context, owned: List<BattleNet.Title>): List<CatalogItem> {
        val have = (installed(context).map { it.title } + nativeInstalls(context).mapNotNull { BattleNet.title(it.sidecar.id) } + owned)
            .distinctBy { it.code }
        return have.map { item(context, it, owned = true) }
    }

    private fun nativeInstalls(context: Context): List<InstalledStoreGame> =
        (StoreInstallRoot.gameFolders(context).mapNotNull { folder ->
            // An update in progress still lists the game; one that never finished (INSTALLING) does not.
            StoreGameSidecar.read(folder)?.takeIf { it.store == store && (it.isInstalled || it.state == StoreGameSidecar.STATE_UPDATING) }?.let { InstalledStoreGame(it, folder) }
        } + adoptedInstalls(context)).distinctBy { it.folder.absolutePath }

    /** The sidecar the store engine keeps for a game the Agent lists, and its folder: the game's own or the root above. */
    private fun adoption(game: BattleNet.Game): Pair<StoreGameSidecar, java.io.File>? =
        generateSequence(game.folder) { it.parentFile }.take(2).firstNotNullOfOrNull { folder ->
            // The one rule for hiding the Agent's entry and for publishing the engine's: a finished
            // or updating record of this game. A record of an install that never finished hides nothing.
            StoreGameSidecar.read(folder)?.takeIf {
                it.store == store && BattleNet.title(it.id)?.code == game.title.code && (it.isInstalled || it.state == StoreGameSidecar.STATE_UPDATING)
            }?.let { it to folder }
        }

    /** Whether the store engine installed or adopted this game the Agent lists (its sidecar names this game, not just the store). */
    internal fun adopted(game: BattleNet.Game): Boolean = adoption(game) != null

    internal fun adoptedFolder(game: BattleNet.Game): java.io.File? = adoption(game)?.second

    /** Adopted games live where the Agent put them, outside the store folders the folder scans walk. */
    internal fun adoptedInstalls(context: Context): List<InstalledStoreGame> {
        if (!BattleNet.installed(context)) return emptyList()
        return BattleNet.games(context).mapNotNull(::adoption).map { (sidecar, folder) -> InstalledStoreGame(sidecar, folder) }
    }

    override fun loadShelves(context: Context, force: Boolean) {
        val app = context.applicationContext
        Thread({
            val known = shelves(app)
            StoresState.post { StoresState.shelves[store] = known }
            if (runCatching { BattleNet.fetchCovers(app) }.getOrDefault(false)) {
                val generation = BattleNetAuth.generation
                val covered = shelves(app)
                val owned = ownedFor(app, false)
                publishLibrary(app, generation, owned, alsoShelves = covered)
            }
        }, "battlenet-shelves").start()
    }

    override fun search(context: Context, query: String): List<CatalogItem> =
        BattleNet.STORE.filter { it.name.contains(query, ignoreCase = true) }.map { item(context, it) }

    override fun install(context: Context, item: CatalogItem, root: File) {
        if (!BattleNetInstall.headless(item)) return BattleNetClient.installGame(context, item.id, root)
        val app = context.applicationContext
        // The folder the install would write into, resolved first: a catalog install can land in an
        // Agent folder of the same name, and one holding several products stays with the Agent.
        val resolved = BattleNetInstall.updateFolder(item)?.let(BattleNetInstall::gameRoot)
            ?: StoreInstallRoot.folderFor(app, store, BattleNet.title(item.id)?.uid ?: item.id, item.title, root)
        // An update whose installed branch or language cannot be read stays with the Agent rather than change either.
        if (BattleNetNative.ready() && !BattleNetInstall.sharedRoot(BattleNetInstall.gameRoot(resolved)) &&
            BattleNetDownload.installedBranchAndLanguageKnown(item, resolved)) {
            val folder = resolved
            val entry = DownloadEntry(
                store, item.id, item.title, cover = item.tallImageUrl ?: item.imageUrl,
                location = StoreInstallRoot.labelFor(app, folder),
            )
            DownloadQueue.enqueue(app, entry) { BattleNetDownload(app, item, folder) }
            return
        }
        BattleNetInstall.updateFolder(item)?.let { return BattleNetInstall.enqueue(app, item, it, update = true) }
        BattleNetInstall.enqueue(app, item, StoreInstallRoot.folderFor(app, store, item.id, item.title, root))
    }

    /** The one rule for who owns a folder: the engine does when it holds a finished or updating record of this store; anything else is the Agent's. */
    internal fun engineOwned(folder: File, gameId: String): Boolean {
        val code = BattleNet.title(gameId)?.code ?: return false
        return StoreGameSidecar.read(folder)?.let {
            it.store == store && BattleNet.title(it.id)?.code == code && (it.isInstalled || it.state == StoreGameSidecar.STATE_UPDATING)
        } == true
    }

    override fun uninstall(context: Context, game: InstalledStoreGame) {
        if (engineOwned(game.folder, game.sidecar.id)) return
        if (!BattleNetInstall.uninstall(context, game)) BattleNetClient.open(emptyList())
    }

    fun installed(context: Context): List<BattleNet.Game> =
        if (BattleNet.installed(context)) BattleNet.games(context).filterNot(::adopted) else emptyList()

    fun installedGames(context: Context): List<InstalledStoreGame> = installed(context).map { game ->
        val art = BattleNet.art(context, game.title)
        val cover = art.cover?.let { Uri.fromFile(it).toString() }
        InstalledStoreGame(StoreGameSidecar(store, game.title.uid, game.name, "", installedAt = game.folder.lastModified(),
            cover = cover, hero = art.header?.let { Uri.fromFile(it).toString() } ?: cover), game.folder)
    }

    private fun shelves(context: Context): StoreShelves {
        val items = BattleNet.STORE.map { item(context, it) }
        return StoreShelves(trending = items, art = items.mapNotNull { it.tallImageUrl })
    }

    private fun item(context: Context, title: BattleNet.Title, owned: Boolean = false): CatalogItem {
        val art = BattleNet.art(context, title)
        return CatalogItem(
            store, title.uid, title.name,
            imageUrl = (art.header ?: art.cover)?.let { Uri.fromFile(it).toString() },
            tallImageUrl = art.cover?.let { Uri.fromFile(it).toString() },
            storeUrl = title.shop?.takeIf { it.isNotBlank() }?.let { "https://us.shop.battle.net/en-us/product/$it" }.orEmpty(),
            owned = owned,
        )
    }
}

internal class SetupDownload(private val app: Context) : DownloadQueue.DownloadJob {
    private val cancelled = AtomicBoolean(false)
    @Volatile private var connection: HttpURLConnection? = null

    override fun run(handle: DownloadQueue.JobHandle): String? {
        handle.stage(DownloadStage.DOWNLOAD)
        if (!LinuxRuntime.isInstalled(app)) throw IllegalStateException(app.getString(R.string.epic_client_no_runtime))
        val file = BattleNetClient.setup(app)
        val partial = File(file.path + ".part")
        file.parentFile?.mkdirs()
        var attempt = 0
        while (!cancelled.get()) {
            try {
                fetch(partial, handle)
                if (cancelled.get()) break
                if (!BattleNetClient.setupReady(partial)) throw IOException("not a Windows program")
                if (!partial.renameTo(file)) throw IOException("could not keep the installer")
                BattleNetClient.downloaded(app)
                return file.absolutePath
            } catch (e: IOException) {
                partial.delete()
                if (cancelled.get()) break
                attempt++
                handle.log("Battle.net installer attempt $attempt: ${e.message ?: e.javaClass.simpleName}")
                if (attempt >= ATTEMPTS) throw IllegalStateException(app.getString(R.string.epic_client_download_failed, e.message ?: e.javaClass.simpleName))
                val until = System.currentTimeMillis() + (2_000L shl (attempt - 1))
                while (System.currentTimeMillis() < until && !cancelled.get()) Thread.sleep(100)
            }
        }
        partial.delete()
        return null
    }

    private fun fetch(partial: File, handle: DownloadQueue.JobHandle) {
        val conn = (URL(BattleNetClient.INSTALLER_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "DroidDeck")
        }
        connection = conn
        try {
            if (conn.responseCode != 200) throw IOException("HTTP ${conn.responseCode}")
            if (conn.url.protocol != "https") throw IOException("not served over HTTPS")
            val total = conn.contentLengthLong
            var done = 0L
            conn.inputStream.use { input ->
                FileOutputStream(partial).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (!cancelled.get()) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        handle.progress(done, total)
                    }
                    out.fd.sync()
                }
            }
            if (!cancelled.get() && total > 0 && done != total) throw IOException("the download ended early")
        } finally {
            connection = null
            runCatching { conn.disconnect() }
        }
    }

    override fun cancel(deleteFiles: Boolean) {
        cancelled.set(true)
        runCatching { connection?.disconnect() }
    }

    private companion object {
        const val ATTEMPTS = 4
    }
}
