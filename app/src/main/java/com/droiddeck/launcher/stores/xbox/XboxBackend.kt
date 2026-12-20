package com.droiddeck.launcher.stores.xbox

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.droiddeck.launcher.stores.*
import com.droiddeck.launcher.stores.download.DownloadEntry
import com.droiddeck.launcher.stores.download.DownloadQueue
import com.droiddeck.launcher.stores.download.SavedQueue
import java.io.File

object XboxBackend : StoreBackend {
    override val store = Store.XBOX
    @Volatile private var access: Map<String, String> = emptyMap()
    @Volatile private var generation = 0
    private var syncing: Int? = null

    override fun signIn(context: Context) {
        context.startActivity(Intent(context, XboxLoginActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    override fun signOut(context: Context) {
        XboxCredentials.invalidate(context) {
            synchronized(this) {
                generation++
                access = emptyMap()
            }
            XboxLibraryCache.clear(context)
            XboxCloudSession.clear()
            XboxCloudActivity.clearWebSignIn(context)
            XboxRuntime.stop()
        }
        StoresState.post { packageChoice = null; StoresState.shelves.remove(store); StoresState.found.remove(store) }
    }

    @Synchronized override fun syncLibrary(context: Context, force: Boolean) {
        val app = context.applicationContext
        val current = generation
        if (syncing == current) return
        syncing = current
        Thread({
            try {
                val account = StoreAccounts.signedInAs(app, store) ?: error("Sign in to Xbox first.")
                val market = Xodus.market()
                val cached = XboxLibraryCache.read(app, account, market)
                synchronized(this) {
                    if (current != generation) return@Thread
                    if (cached != null) access = cached.games.associate { it.id to it.extra.getValue("access") }
                }
                StoresState.post {
                    if (current == generation) {
                        if (cached != null) StoresState.library[store] = mergeItems(StoresState.library[store], cached.games)
                        StoresState.problems.remove(store)
                        if (cached == null || force) StoresState.status[store] = app.getString(com.droiddeck.launcher.R.string.stores_sync_library)
                        else StoresState.status.remove(store)
                    }
                }
                if (cached != null && !cached.needsRefresh(force)) { XboxGamertag.ensure(app); return@Thread }
                val response = Xodus.run(app, listOf("library", "--json", "--market", market))
                val licenses = XboxCatalog.access(response, account, market, report = { StoresState.logLine("Xbox: $it") })
                val cloud = runCatching { XboxCatalog.cloudCatalog(market) }
                    .onFailure { StoresState.logLine("Xbox: cloud lists unavailable (${it.javaClass.simpleName})") }.getOrNull()
                // The PC entitlement list leaves out console purchases and free games; the streaming service lists them.
                val titles = runCatching { XboxCloudSession.titleList(XboxCloudSession.get(app, account), fresh = true) }
                    .onFailure { StoresState.logLine("Xbox: cloud titles unavailable (${it.javaClass.simpleName})") }.getOrNull()
                // Without the Game Pass lists an entitled title cannot be told apart from a purchase, so none are added.
                val added = if (cloud == null) emptyMap<String, String>() else titles?.entitled.orEmpty().filter { it !in licenses }
                    .associateWith { if (it in cloud.gamePass) "gamepass" else "owned" }
                StoresState.logLine("Xbox: cloud titles=${titles?.ids?.size ?: -1} entitled=${titles?.entitled?.size ?: -1} " +
                    "added=${added.size} (owned ${added.values.count { it == "owned" }}, gamepass ${added.values.count { it == "gamepass" }})")
                val entitlements = licenses + added
                val returned = java.util.concurrent.atomic.AtomicInteger()
                val drops = java.util.TreeMap<String, Int>()
                val supported = XboxCatalog.productBatches(entitlements.keys.toList(), market) { batch ->
                    returned.addAndGet(batch.size)
                    batch.mapNotNull { product ->
                        XboxCatalog.product(product, entitlements, cloud) { reason ->
                            synchronized(drops) { drops[reason] = (drops[reason] ?: 0) + 1 }
                        }
                    }
                }
                val games = mergeEditions(supported).sortedBy { it.title.lowercase() }
                StoresState.logLine("Xbox: library catalog requested=${entitlements.size} returned=${returned.get()} supported=${supported.size} " +
                    "shown=${games.size} backend-skipped=${response.optInt("skippedEntitlements")} " +
                    "pc=${games.count { it.xboxPc }} cloud=${games.count { it.xboxCloud }} cloud-only=${games.count { !it.xboxPc }} " +
                    "cloud-lists=${cloud?.gamePass?.size ?: -1}/${cloud?.all?.size ?: -1} folded=${supported.size - games.size}" +
                    drops.entries.joinToString("") { " ${it.key}=${it.value}" })
                synchronized(this) {
                    if (current != generation || StoreAccounts.signedInAs(app, store) != account) return@Thread
                    access = entitlements
                    runCatching { XboxLibraryCache.write(app, account, market, games) }
                        .onFailure { StoresState.logLine("Xbox: library cache could not be saved") }
                }
                StoresState.post {
                    if (current == generation) {
                        StoresState.library[store] = mergeItems(StoresState.library[store], games)
                        StoresState.status.remove(store)
                        StoresState.problems.remove(store)
                    }
                }
                if (current == generation) XboxGamertag.ensure(app)
            } catch (e: Exception) {
                StoresState.post {
                    if (current == generation) {
                        StoresState.status.remove(store)
                        StoresState.problems[store] = e.message ?: "Xbox library could not be loaded."
                    }
                }
            } finally {
                synchronized(this) { if (syncing == current) syncing = null }
            }
        }, "xbox-library").start()
    }

    override fun loadShelves(context: Context, force: Boolean) {
        val current = generation
        Thread({
            runCatching { XboxCatalog.featured(access) }.onSuccess { games ->
                if (current == generation) StoresState.post { StoresState.shelves[store] = StoreShelves(trending = games) }
            }.onFailure { if (current == generation) StoresState.post { StoresState.problems[store] = "Microsoft Store could not be reached. Try again." } }
        }, "xbox-store").start()
    }

    override fun search(context: Context, query: String): List<CatalogItem> = XboxCatalog.search(query, access)

    class PackageChoice(val item: CatalogItem, val root: File, val choices: List<org.json.JSONObject>)
    var packageChoice by androidx.compose.runtime.mutableStateOf<PackageChoice?>(null)
        private set

    fun dismissPackages() { packageChoice = null }
    fun selectPackage(context: Context, choice: org.json.JSONObject) {
        val pending = packageChoice ?: return
        packageChoice = null
        val item = pending.item.chosen(choice)
        enqueue(context.applicationContext, item, pending.root)
    }

    /**
     * The picker can offer a package in a different container format than the
     * catalogue listed, and the installer dispatches on that format, so the
     * choice decides it and the catalogue value only fills a missing one.
     */
    private fun CatalogItem.chosen(choice: org.json.JSONObject): CatalogItem {
        val format = choice.optString("packageFormat").takeIf { it.isNotBlank() } ?: extra["format"].orEmpty()
        return copy(extra = extra + mapOf("contentId" to choice.getString("contentId"), "format" to format))
    }

    override fun install(context: Context, item: CatalogItem, root: File) =
        install(context, item, root, xboxStarted = false)

    internal fun install(context: Context, item: CatalogItem, root: File, xboxStarted: Boolean) {
        val app = context.applicationContext
        if (!item.extra["baseId"].isNullOrBlank()) { XboxContent.install(app, item, xboxStarted); return }
        if (!item.extra["contentId"].isNullOrBlank()) { enqueue(app, item, root, xboxStarted); return }
        Thread({
            try {
                val plan = Xodus.run(app, listOf("resolve-package", item.id, "--json", "--market", item.extra["market"] ?: Xodus.market()))
                require(plan.getInt("schema") == 1 && plan.getString("rootProductId") == item.id)
                val choices = XboxCatalog.objects(plan.getJSONArray("choices")).filter { it.optBoolean("supported") && it.optString("kind") == "Game" }
                check(choices.isNotEmpty()) { "This offer has no supported PC package." }
                if (plan.getString("status") == "ready" && choices.size == 1) {
                    val selected = item.chosen(choices.single())
                    enqueue(app, selected, root, xboxStarted)
                } else StoresState.post { packageChoice = PackageChoice(item, root, choices) }
            } catch (e: Exception) {
                DownloadQueue.recordFailed(app, DownloadEntry(store, item.id, item.title), e.message ?: "Xbox package could not be resolved.") { install(app, item, root, xboxStarted) }
            }
        }, "xbox-package").start()
    }

    fun update(context: Context, game: InstalledStoreGame) {
        check(!XboxRuntime.isActive(game.sidecar.id)) { "Close this Xbox game before updating it." }
        val sidecar = game.sidecar
        val item = CatalogItem(store, sidecar.id, sidecar.title, sidecar.hero, tallImageUrl = sidecar.cover,
            owned = sidecar.extra["access"] == "owned", subscription = sidecar.extra["access"] == "gamepass", extra = sidecar.extra)
        val root = game.folder.parentFile!!.parentFile!!
        enqueue(context, item, root)
    }

    private fun enqueue(context: Context, item: CatalogItem, root: File, xboxStarted: Boolean = false) {
        val app = context.applicationContext
        val folder = StoreInstallRoot.folderFor(app, store, item.id, item.title, root)
        val entry = DownloadEntry(store, item.id, item.title, cover = item.imageUrl, bytesTotal = item.sizeBytes,
            location = StoreInstallRoot.labelFor(app, folder))
        val attempt = XboxInstallReceipt.Attempt(xboxStarted)
        DownloadQueue.enqueue(app, entry, { SavedQueue.remember(app, item, root, attempt) }) {
            XboxInstaller(app, item, folder, attempt)
        }
    }

    override fun uninstall(context: Context, game: InstalledStoreGame) {}
}
