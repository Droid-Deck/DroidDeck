package com.droiddeck.launcher.stores.xbox

import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreNet
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

internal object XboxCatalog {
    /** Package identity prefix of Microsoft's original Xbox releases for PC. */
    internal const val BACK_COMPAT_IDENTITY = "Xbox360BackwardCompatibil"

    private val productId = Regex("[A-Z0-9]{12}")
    private val plans = setOf("CFQ7TTC0KGQ8", "CFQ7TTC0KHS0", "CFQ7TTC0P85B", "CFQ7TTC0K5DJ", "CFQ7TTC0K6L8", "CFQ7TTC10QFD")
    private val pcPlans = mapOf(
        "CFQ7TTC0KGQ8" to "PC Game Pass",
        "CFQ7TTC0KHS0" to "Game Pass Ultimate",
        "CFQ7TTC0P85B" to "Xbox Game Pass Premium",
        "CFQ7TTC0K5DJ" to "Xbox Game Pass Essential",
        "CFQ7TTC10QFD" to "Xbox Game Pass (Starter Edition)",
    )

    /**
     * The formats the installer can put on disk, so the catalogue never lists a
     * title it cannot install. `MSIXVC` streams in place; an EAppx container is a
     * legacy package that takes `legacy-install` instead.
     */
    internal fun installableFormat(format: String): Boolean =
        format.equals("MSIXVC", true) || format.equals("EAPPX", true) || format.equals("EAPPXBUNDLE", true)

    fun access(json: JSONObject, account: String, market: String, now: Instant = Instant.now(), report: (String) -> Unit = {}): Map<String, String> {
        require(json.getInt("schema") == 1 && json.getString("account") == account && json.getString("market") == market)
        val age = java.time.Duration.between(timestamp(json.getString("checkedAt")), now).seconds
        require(age in -60..299)
        val memberships: Set<String>? = if (json.has("subscriptions")) {
            val subscriptions = json.getJSONArray("subscriptions")
            require(subscriptions.length() <= plans.size)
            val seen = HashSet<String>()
            buildSet {
                for (i in 0 until subscriptions.length()) {
                    val row = subscriptions.getJSONObject(i)
                    val id = row.getString("productId")
                    require(id in plans && seen.add(id))
                    val status = row.getString("status")
                    val expiry = timestamp(row.getString("endDate"))
                    if (status == "Active" && expiry.isAfter(now)) add(id)
                }
            }
        } else null
        val array = json.getJSONArray("entitlements")
        require(array.length() <= 10_000)
        val rows = LinkedHashMap<String, JSONObject>()
        val blocked = HashSet<String>()
        for (i in 0 until array.length()) {
            val row = array.optJSONObject(i) ?: continue
            val id = row.optString("productId")
            if (!productId.matches(id)) continue
            val valid = row.opt("status") is String && row.opt("isTrial") is Boolean && row.opt("special") is Boolean &&
                row.opt("sharingSource") is String && runCatching { timestamp(row.getString("endDate")) }.isSuccess &&
                (row.isNull("satisfiedByProductId") || productId.matches(row.optString("satisfiedByProductId")))
            if (!valid || id in rows || id in blocked) { blocked.add(id); rows.remove(id) } else rows[id] = row
        }
        fun active(row: JSONObject) = row.getString("status") == "Active" && !row.getBoolean("isTrial") && !row.getBoolean("special") &&
            row.getString("sharingSource") == "None" && timestamp(row.getString("endDate")).isAfter(now)
        fun activePlan(id: String) = rows[id]?.let(::active) ?: (id in memberships.orEmpty())
        fun kind(id: String, visited: Set<String> = emptySet()): String? {
            if (id in blocked || id in visited || visited.size >= 16) return null
            val row = rows[id] ?: return null
            if (!active(row)) return null
            val parent = row.optString("satisfiedByProductId").takeUnless { it.isBlank() || it == "null" }
            if (parent == null) return if (id in plans) null else "owned"
            if (parent in blocked) return null
            if (parent in plans) return if (activePlan(parent)) "gamepass" else null
            return kind(parent, visited + id)
        }
        val result = rows.keys.mapNotNull { id -> kind(id)?.let { id to it } }.toMap()
        val missingPlan = rows.values.count { row -> row.optString("satisfiedByProductId").let { it in plans && !activePlan(it) } }
        val unlistedParent = rows.values.count { row -> active(row) &&
            row.optString("satisfiedByProductId").let { productId.matches(it) && it !in rows && it !in plans && it !in blocked } }
        report("library entitlements=${array.length()} invalid=${array.length() - rows.size} restricted=${rows.values.count { !active(it) }} " +
            "unverified-plan=$missingPlan owned=${result.values.count { it == "owned" }} gamepass=${result.values.count { it == "gamepass" }} " +
            "plan-rows=${rows.keys.count { it in plans }} unlisted-parent=$unlistedParent")
        return result
    }

    private fun timestamp(value: String): Instant = java.time.OffsetDateTime.parse(value).toInstant()

    fun products(ids: List<String>, access: Map<String, String> = emptyMap(), market: String = Xodus.market()): List<CatalogItem> {
        return rawProducts(ids, market).mapNotNull { product(it, access) }
    }

    fun launchArt(id: String, market: String = Xodus.market()): List<String> =
        rawProducts(listOf(id.uppercase()), market).firstOrNull()?.let(::launchArtUrls).orEmpty()

    internal fun launchArtUrls(json: JSONObject): List<String> {
        val images = objects(objects(json.optJSONArray("LocalizedProperties")).firstOrNull()?.optJSONArray("Images"))
        val order = listOf("SuperHeroArt", "TitledHeroArt", "Screenshot", "Hero")
        return images.filter { it.optString("ImagePurpose") in order }
            .sortedBy { order.indexOf(it.optString("ImagePurpose")) }
            .mapNotNull { image ->
                val raw = image.optString("Uri")
                val url = if (raw.startsWith("//")) "https:$raw" else raw
                runCatching { java.net.URI(url) }.getOrNull()?.takeIf {
                    it.scheme == "https" && it.host in setOf("store-images.s-microsoft.com", "store-images.microsoft.com") && it.userInfo == null && it.port == -1
                }?.toString()
            }.distinct().take(12)
    }

    fun rawProducts(ids: List<String>, market: String = Xodus.market()): List<JSONObject> = productBatches(ids, market) { it }

    // 25 ids per request, up to 4 requests at a time; each batch is mapped as it arrives (a whole library of raw entries is large).
    fun <T> productBatches(ids: List<String>, market: String = Xodus.market(), map: (List<JSONObject>) -> List<T>): List<T> {
        val batches = ids.map { it.uppercase() }.filter { productId.matches(it) }.distinct().chunked(25)
        fun fetchBatch(batch: List<String>): List<T> {
            val body = get("https://displaycatalog.mp.microsoft.com/v7.0/products?bigIds=${batch.joinToString(",")}&market=$market&languages=en-us,neutral")
            return map(objects(body.optJSONArray("Products")).filter { it.optString("ProductId").uppercase() in batch })
        }
        if (batches.size <= 1) return batches.flatMap(::fetchBatch)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        try {
            val tasks = batches.map { batch -> pool.submit(java.util.concurrent.Callable { fetchBatch(batch) }) }
            return tasks.flatMap { task ->
                try { task.get(60, java.util.concurrent.TimeUnit.SECONDS) }
                catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    fun search(query: String, access: Map<String, String>): List<CatalogItem> {
        if (productId.matches(query.uppercase())) return products(listOf(query.uppercase()), access)
        if (query.length !in 2..100) return emptyList()
        val q = java.net.URLEncoder.encode(query, "UTF-8")
        val body = get("https://apps.microsoft.com/api/products/search?query=$q&mediaType=games&age=all&price=all&category=all&subscription=all&gl=${Xodus.market()}&hl=en-us")
        val ids = objects(body.optJSONArray("productsList")).map { it.optString("productId") }.take(60)
        return products(ids, access)
    }

    fun featured(access: Map<String, String>): List<CatalogItem> {
        val body = get("https://apps.microsoft.com/api/Reco/GetComputedProductsList?listName=TopTrending&pgNo=1&noItems=12&filteredCategories=AllProducts&mediaType=Games&gl=${Xodus.market()}&hl=en-us&exp=0")
        return products(objects(body.optJSONArray("productsList")).map { it.optString("productId") }.take(24), access)
    }

    internal fun product(json: JSONObject, access: Map<String, String>, cloud: XboxCloudCatalog? = null,
                         dropped: (String) -> Unit = {}): CatalogItem? {
        val id = json.optString("ProductId").uppercase()
        if (!productId.matches(id) || json.optString("ProductType") != "Game") return null.also { dropped("not-game") }
        val localized = objects(json.optJSONArray("LocalizedProperties")).firstOrNull() ?: return null.also { dropped("no-title") }
        val title = localized.optString("ProductTitle").takeIf { it.isNotBlank() } ?: return null.also { dropped("no-title") }
        val skuObjects = objects(json.optJSONArray("DisplaySkuAvailabilities"))
            .mapNotNull { it.optJSONObject("Sku") }
            .filter { sku ->
                val props = sku.optJSONObject("Properties")
                props != null && props.opt("IsTrial") != true && props.opt("IsPreOrder") != true
            }
        val skus = skuObjects.mapNotNull { it.optJSONObject("Properties") }
        val packages = skus.flatMap { objects(it.optJSONArray("Packages")) }
        val pc = packages.filter { pkg -> objects(pkg.optJSONArray("PlatformDependencies")).any { it.optString("PlatformName") == "Windows.Desktop" } }
        val installable = pc.any { installableFormat(it.optString("PackageFormat")) }
        // An original Xbox game: its PC package is only Microsoft's emulator and an
        // index; the game data comes from the console package, so that is its size.
        val backCompat = pc.any { it.optString("PackageFamilyName").startsWith(BACK_COMPAT_IDENTITY, ignoreCase = true) }
        val console = packages.filter { pkg ->
            pkg.optString("PackageFormat").equals("XVC", true) ||
                objects(pkg.optJSONArray("PlatformDependencies")).any { it.optString("PlatformName") == "Windows.Xbox" }
        }
        // The installer needs the format, not just the fact that one exists: a
        // legacy container takes a different subcommand from a streamed package.
        val format = pc.firstOrNull { installableFormat(it.optString("PackageFormat")) }?.optString("PackageFormat").orEmpty()
        val streams = cloud?.streams(id, access[id].orEmpty()) == true
        if (!installable && !streams) return null.also { dropped(when {
            pc.isNotEmpty() -> "pc-format"
            packages.isNotEmpty() -> "console-only"
            skus.any { it.opt("IsBundle") == true } -> "bundle"
            else -> "no-package"
        }) }
        val images = objects(localized.optJSONArray("Images"))
        fun image(vararg kinds: String): String? = kinds.firstNotNullOfOrNull { purpose ->
            images.firstOrNull { it.optString("ImagePurpose") == purpose }?.optString("Uri")?.let { raw ->
                val url = if (raw.startsWith("//")) "https:$raw" else raw
                runCatching { java.net.URI(url) }.getOrNull()?.takeIf {
                    it.scheme == "https" && it.host in setOf("store-images.s-microsoft.com", "store-images.microsoft.com") && it.userInfo == null && it.port == -1
                }?.toString()
            }
        }
        val kind = access[id]
        val includedWith = objects(localized.optJSONObject("EligibilityProperties")?.optJSONArray("Affirmations"))
            .mapNotNull { pcPlans[it.optString("AffirmationProductId")] }
            .firstOrNull().orEmpty()
        return CatalogItem(Store.XBOX, id, title, image("SuperHeroArt", "Hero", "BoxArt"),
            tallImageUrl = image("TitledPoster", "Poster", "BoxArt"),
            owned = kind == "owned", subscription = kind == "gamepass", includedWith = includedWith,
            storeUrl = "https://www.xbox.com/games/store/$id",
            publisher = localized.optString("PublisherName"), developer = localized.optString("DeveloperName"),
            releaseDate = releaseDate(json, skuObjects),
            description = localized.optString("ProductDescription"),
            sizeBytes = if (!installable) 0L else (if (backCompat) console.maxOfOrNull { it.optLong("MaxDownloadSizeInBytes") } else null)
                ?.takeIf { it > 0 } ?: pc.maxOfOrNull { it.optLong("MaxDownloadSizeInBytes") } ?: 0L,
            extra = mapOf("market" to Xodus.market(), "access" to kind.orEmpty(), "pc" to flag(installable),
                "cloud" to flag(streams), "format" to format),
        )
    }

    private fun releaseDate(json: JSONObject, skus: List<JSONObject>): String {
        val marketDates = objects(json.optJSONArray("MarketProperties")).map { it.optString("OriginalReleaseDate") }
        val skuDates = skus.flatMap { objects(it.optJSONArray("MarketProperties")) }.map { it.optString("FirstAvailableDate") }
        return (marketDates + skuDates).firstNotNullOfOrNull(::isoDate).orEmpty()
    }

    // DisplayCatalog uses sentinel years like 0001 and 2799/9999 for undated or placeholder titles.
    internal fun isoDate(raw: String): String? {
        val day = raw.trim().take(10)
        if (day.length != 10) return null
        val date = runCatching { java.time.LocalDate.parse(day) }.getOrNull() ?: return null
        return date.takeIf { it.year in 1970..2098 }?.toString()
    }

    private const val CLOUD_GAME_PASS = "29a81209-df6f-41fd-a528-2ae6b91f719c"
    private const val CLOUD_ALL = "ce573635-7c18-4d0c-9d68-90b932393470"

    fun cloudCatalog(market: String = Xodus.market()): XboxCloudCatalog =
        XboxCloudCatalog(cloudList(CLOUD_GAME_PASS, market), cloudList(CLOUD_ALL, market))

    private fun cloudList(id: String, market: String): Set<String> {
        val body = JSONArray(StoreNet.get("https://catalog.gamepass.com/sigls/v2?id=$id&language=en-us&market=$market") ?: error("Xbox cloud list unavailable"))
        return (0 until body.length()).mapNotNull { body.optJSONObject(it)?.optString("id")?.uppercase()?.takeIf(productId::matches) }.toSet()
    }

    fun cloudUrl(id: String, title: String, cloudId: String = id): String =
        "https://www.xbox.com/play/launch/${title.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifEmpty { "game" }}/$cloudId"

    internal fun flag(value: Boolean) = if (value) "1" else "0"

    fun objects(array: JSONArray?): List<JSONObject> = if (array == null) emptyList() else
        (0 until array.length()).mapNotNull { array.optJSONObject(it) }

    private fun get(url: String): JSONObject = JSONObject(StoreNet.get(url) ?: error("Microsoft Store could not be reached. Try again."))
}

internal data class XboxCloudCatalog(val gamePass: Set<String>, val all: Set<String>) {
    fun streams(id: String, access: String): Boolean = when (access) {
        "gamepass" -> id in gamePass
        "owned" -> id in all || id in gamePass
        else -> false
    }
}

val CatalogItem.xboxPc: Boolean get() = extra["pc"] != "0"
val CatalogItem.xboxCloud: Boolean get() = extra["cloud"] == "1"
val CatalogItem.xboxCloudId: String get() = extra["cloudId"]?.takeIf { it.isNotEmpty() } ?: id

// One card per title: a cloud-only edition folds into the PC card (which then streams, and counts as owned when
// the cloud edition is); cloud-only editions with the same title become one card, owned first.
internal fun mergeEditions(games: List<CatalogItem>): List<CatalogItem> {
    fun key(title: String): String {
        val lower = title.lowercase()
        val letters = StringBuilder().apply { lower.codePoints().filter { Character.isLetterOrDigit(it) }.forEach { appendCodePoint(it) } }
        return letters.toString().ifEmpty { lower.trim() }
    }
    val pcKeys = games.filter { it.xboxPc }.map { key(it.title) }.toSet()
    val cloudOnly = games.filter { !it.xboxPc && it.xboxCloud }.groupBy { key(it.title) }
        .mapValues { (_, list) -> list.sortedByDescending { it.owned }.first() }
    return games.mapNotNull { game ->
        val console = cloudOnly[key(game.title)]
        when {
            !game.xboxPc -> game.takeIf { key(game.title) !in pcKeys && (console == null || console === game) }
            console == null -> game
            else -> {
                val cloudId = if (game.xboxCloud) game.extra["cloudId"].orEmpty() else console.id
                val merged = game.copy(
                    releaseDate = game.releaseDate.ifBlank { console.releaseDate },
                    extra = game.extra + mapOf("cloud" to "1", "cloudId" to cloudId),
                )
                if (console.owned && !game.owned) merged.copy(owned = true, subscription = false, extra = merged.extra + ("access" to "owned"))
                else merged
            }
        }
    }
}
