package com.droiddeck.launcher.stores.xbox

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.droiddeck.launcher.stores.*
import org.json.JSONObject
import java.io.File

internal object XboxContent {
    private const val LOOKUP_IDS = 100
    data class Offer(val item: CatalogItem, val installed: Boolean)
    data class Plan(val base: InstalledStoreGame, val offers: List<Offer>, val error: String? = null)
    var plan by mutableStateOf<Plan?>(null)
        private set
    private val request = java.util.concurrent.atomic.AtomicInteger()
    fun dismiss() { begin(); plan = null }
    internal fun begin(): Int = request.incrementAndGet()
    internal fun current(asked: Int): Boolean = request.get() == asked
    internal fun show(asked: Int, answer: Plan) { if (current(asked)) plan = answer }

    fun manage(context: Context, base: InstalledStoreGame) {
        val app = context.applicationContext
        val asked = begin()
        Thread({
            try {
                val manifest = XboxManifest.read(base.folder)
                check(manifest.storeId.matches(Regex("[A-Z0-9]{12}"))) { "The package has no valid Store ID." }
                val account = StoreAccounts.signedInAs(app, Store.XBOX) ?: error("Sign in to Xbox first.")
                val market = base.sidecar.extra["market"] ?: Xodus.market()
                val licenses = XboxCatalog.access(Xodus.run(app, listOf("library", "--json", "--market", market)), account, market)
                val listed = XboxCatalog.rawProducts(listOf(manifest.storeId) + manifest.related, market)
                val games = XboxLibraryCache.read(app, account, market)?.games.orEmpty().map { it.id }.toSet()
                val unlisted = licenses.keys - games - manifest.related.toSet() - manifest.storeId
                val publish = { found: List<JSONObject> ->
                    val known = offers(base, manifest, listed + found, licenses, market)
                    if (known.isNotEmpty()) StoresState.post { show(asked, Plan(base, known)) }
                }
                publish(emptyList())
                val addOns = collect(unlisted.toList(), { current(asked) }, publish) { ids, keep ->
                    XboxCatalog.productBatches(ids, market) { batch -> batch.filter { addOnOf(it, manifest.storeId) }.also(keep) }
                }
                val offers = offers(base, manifest, listed + addOns, licenses, market)
                StoresState.logLine("Xbox: content related=${manifest.related.size} checked=${unlisted.size} add-ons=${addOns.size} offered=${offers.size}")
                StoresState.post { show(asked, Plan(base, offers)) }
            } catch (e: Exception) { StoresState.post { show(asked, Plan(base, emptyList(), e.message ?: "Xbox content could not be loaded.")) } }
        }, "xbox-content").start()
    }

    internal fun collect(ids: List<String>, wanted: () -> Boolean, answered: (List<JSONObject>) -> Unit,
                         lookUp: (List<String>, (List<JSONObject>) -> Unit) -> Unit): List<JSONObject> {
        val found = mutableListOf<JSONObject>()
        var open = true
        for (group in ids.chunked(LOOKUP_IDS)) {
            if (!wanted()) break
            try {
                lookUp(group) { batch -> synchronized(found) { if (open && batch.isNotEmpty()) { found += batch; answered(found.toList()) } } }
            } catch (e: Exception) {
                StoresState.logLine("Xbox: add-ons could not all be looked up (${e.javaClass.simpleName})")
                break
            }
        }
        return synchronized(found) { open = false; found.toList() }
    }

    internal fun offers(base: InstalledStoreGame, manifest: XboxManifest.Info, products: List<JSONObject>,
                        licenses: Map<String, String>, market: String): List<Offer> {
        val baseProduct = products.singleOrNull { it.optString("ProductId") == manifest.storeId }
        val families = packages(baseProduct).map { it.optString("PackageFamilyName") }.filter { it.startsWith(manifest.name + "_") }.toSet()
        return products.filter { it.optString("ProductType") == "Durable" }.mapNotNull { product ->
            val id = product.getString("ProductId")
            val access = licenses[id] ?: return@mapNotNull null
            val parent = manifest.storeId.takeIf { addOnOf(product, it) }.orEmpty()
            val packages = packages(product).filter { it.optString("MainPackageFamilyNameForDlc") in families }
                .distinctBy { it.optString("ContentId") }
            if (packages.size != 1) return@mapNotNull null
            val pkg = packages.single()
            val cid = pkg.optString("ContentId")
            if (!cid.matches(Regex("[0-9a-fA-F-]{36}"))) return@mapNotNull null
            val localized = XboxCatalog.objects(product.optJSONArray("LocalizedProperties")).firstOrNull()
            val item = CatalogItem(Store.XBOX, id, localized?.optString("ProductTitle")?.ifBlank { id } ?: id,
                imageUrl = base.sidecar.cover, owned = access == "owned", subscription = access == "gamepass",
                sizeBytes = pkg.optLong("MaxDownloadSizeInBytes"),
                extra = mapOf("baseId" to base.sidecar.id, "contentId" to cid, "market" to market,
                    "family" to pkg.getString("PackageFamilyName"), "format" to pkg.optString("PackageFormat"), "addOnParent" to parent))
            if (!belongs(item, manifest)) return@mapNotNull null
            Offer(item, File(base.folder, ".xbox-content/$id/.droiddeck-content.json").isFile)
        }
    }

    internal fun addOnOf(product: JSONObject, storeId: String): Boolean =
        XboxCatalog.objects(product.optJSONArray("MarketProperties")).flatMap { XboxCatalog.objects(it.optJSONArray("RelatedProducts")) }
            .any { it.optString("RelationshipType").equals("addOnParent", true) && it.optString("RelatedProductId").equals(storeId, true) }

    internal fun belongs(item: CatalogItem, base: XboxManifest.Info): Boolean =
        item.id in base.related || (base.storeId.isNotEmpty() && item.extra["addOnParent"] == base.storeId)

    private fun packages(product: JSONObject?): List<JSONObject> = XboxCatalog.objects(product?.optJSONArray("DisplaySkuAvailabilities"))
        .filter { it.optJSONObject("Sku")?.optJSONObject("Properties")?.optBoolean("IsTrial", true) == false }
        .flatMap { XboxCatalog.objects(it.optJSONObject("Sku")?.optJSONObject("Properties")?.optJSONArray("Packages")) }
        .filter { pkg -> XboxCatalog.installableFormat(pkg.optString("PackageFormat")) &&
            XboxCatalog.objects(pkg.optJSONArray("PlatformDependencies")).any { it.optString("PlatformName") == "Windows.Desktop" } }

    private val parents = java.util.concurrent.ConcurrentHashMap<String, String>()
    fun busy(base: String): Boolean = StoresState.latestDownloads.any { it.isActive && parents[it.id] == base }

    fun install(context: Context, item: CatalogItem, xboxStarted: Boolean = false) {
        if (plan != null) dismiss()
        val base = runCatching { base(context, item) }.getOrElse { error ->
            StoresState.post { StoresState.problems[Store.XBOX] = error.message ?: "The base game is not available." }
            return
        }
        if (XboxRuntime.isActive(base.sidecar.id)) {
            StoresState.post { StoresState.problems[Store.XBOX] = "Close the Xbox game before changing its content." }
            return
        }
        parents[item.id] = base.sidecar.id
        val folder = File(base.folder, ".xbox-content/${item.id}")
        if (folder.canonicalPath != base.folder.canonicalPath + "/.xbox-content/${item.id}") {
            StoresState.post { StoresState.problems[Store.XBOX] = "The Xbox content folder contains a link outside this game." }
            return
        }
        val root = base.folder.parentFile!!.parentFile!!
        val attempt = XboxInstallReceipt.Attempt(xboxStarted)
        com.droiddeck.launcher.stores.download.DownloadQueue.enqueue(context,
            com.droiddeck.launcher.stores.download.DownloadEntry(Store.XBOX, item.id, item.title, cover = item.imageUrl, bytesTotal = item.sizeBytes),
            { com.droiddeck.launcher.stores.download.SavedQueue.remember(context, item, root, attempt) }) {
            XboxInstaller(context.applicationContext, item, folder, attempt)
        }
    }

    fun base(context: Context, item: CatalogItem): InstalledStoreGame {
        require(item.id.matches(Regex("[A-Z0-9]{12}")))
        val id = item.extra["baseId"] ?: error("Missing Xbox base game")
        val folder = StoreInstallRoot.gameFolders(context).firstOrNull { StoreGameSidecar.read(it)?.let { s -> s.store == Store.XBOX && s.id == id && s.isInstalled } == true }
            ?: error("The Xbox base game is not installed.")
        return InstalledStoreGame(StoreGameSidecar.read(folder)!!, folder)
    }

    fun complete(context: Context, item: CatalogItem, folder: File) {
        val base = base(context, item)
        val parent = XboxManifest.read(base.folder)
        val content = XboxManifest.read(folder)
        check(belongs(item, parent) && content.storeId == item.id && content.dependency == parent.name && content.publisher == parent.publisher && item.extra["family"].orEmpty().startsWith(content.name + "_")) {
            "The downloaded content does not belong to this Xbox game."
        }
        require(folder.canonicalPath == base.folder.canonicalPath + "/.xbox-content/${item.id}")
        val marker = File(folder, ".droiddeck-content.json")
        val temporary = File(folder, marker.name + ".tmp")
        temporary.writeText(JSONObject().put("productId", item.id).put("parent", base.sidecar.id)
            .put("contentId", item.extra["contentId"]).put("version", content.version).toString())
        check(temporary.renameTo(marker))
    }
}
