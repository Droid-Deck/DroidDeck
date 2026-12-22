package com.droiddeck.launcher.stores.gog

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.droiddeck.launcher.R
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreNet
import com.droiddeck.launcher.stores.StoresState
import com.droiddeck.launcher.stores.cleanStoreText
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

object GogLibrary {
    private const val TAG = "GogLibrary"
    private const val CACHE_KEY = "library_cache_v2"
    private const val LAST_SYNC_KEY = "library_synced_at"
    private const val SKIPPED_KEY = "library_skipped"
    private const val THROTTLE_MS = 6L * 60L * 60L * 1000L
    private const val LIST_URL = "https://embed.gog.com/account/getFilteredProducts?mediaType=1&hiddenFlag=0&sortBy=title"
    private const val LIST_MAX_PAGES = 100
    private const val COVER_SUFFIX = "_glx_vertical_cover.webp"
    private const val OWNED_URL = "https://embed.gog.com/user/data/games"

    private val syncing = AtomicBoolean(false)

    sealed interface SyncResult {
        class Ok(val games: List<GogGame>, val fetched: Int) : SyncResult
        class Failed(val message: String) : SyncResult
        object NotLoggedIn : SyncResult
        object Busy : SyncResult
    }

    fun cached(context: Context): List<GogGame> {
        val json = GogPrefs.get(context).getString(CACHE_KEY, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(json)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                GogGame(o.optString("gameId", ""), o.optString("title", ""), o.optString("imageUrl", ""), cleanStoreText(o.optString("description", "")),
                    o.optString("developer", ""), o.optString("category", ""), o.optInt("generation", 1), o.optString("verticalCover", "").ifEmpty { null },
                    o.optString("releaseDate", ""), o.optString("publisher", ""), o.optString("slug", ""))
            }.filter { it.gameId.isNotEmpty() }.sortedBy { it.title.lowercase() }
        }.getOrDefault(emptyList())
    }

    fun sizeOf(context: Context, gameId: String): Long = GogPrefs.get(context).getLong("size_$gameId", 0L)

    fun sync(context: Context, force: Boolean = false, onStatus: (String) -> Unit = {}, onList: (List<GogGame>) -> Unit = {}, onItems: (List<GogGame>) -> Unit = {}): SyncResult {
        if (!syncing.compareAndSet(false, true)) return SyncResult.Busy
        try {
            val app = context.applicationContext
            val p = GogPrefs.get(app)
            val token = GogAuth.validToken(app) ?: return SyncResult.NotLoggedIn
            onStatus(app.getString(R.string.stores_sync_game_list))
            val listing = ownedListing(token)
            val account = ownedIds(token)
            val listed: List<GogGame> = listing?.games
                ?: account?.map { GogGame(it, "", "", "", "", "", 1, null, "", "") }
                ?: return SyncResult.Failed(app.getString(R.string.stores_sync_gog_unreachable))
            val named = listing != null
            val cachedList = cached(app)
            val cachedIds = cachedList.mapTo(HashSet()) { it.gameId }
            val ownedSet = ownedSet(listing?.owned ?: listed.mapTo(HashSet()) { it.gameId }, account, cachedIds)
            StoresState.logLine(if (named) "GOG: listing ${listed.size} games, ${ownedSet.size} owned ids" else "GOG: listing unreadable, ${listed.size} owned ids")
            val stale = System.currentTimeMillis() - p.getLong(LAST_SYNC_KEY, 0L) >= THROTTLE_MS
            val heavy = force || cachedList.isEmpty() || stale
            val skipped = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())
            skipped.addAll(p.getStringSet(SKIPPED_KEY, emptySet()).orEmpty())
            val idsToFetch = if (heavy) ownedSet.toList() else ownedSet.filter { it !in cachedIds && it !in skipped }
            val merged = LinkedHashMap<String, GogGame>()
            for (g in cachedList) if (g.gameId in ownedSet && g.gameId !in skipped) merged[g.gameId] = g
            for (g in listed) if (g.gameId !in skipped) {
                val existing = merged[g.gameId]
                if (existing == null) merged[g.gameId] = g
                else if (existing.slug.isEmpty() && g.slug.isNotEmpty()) merged[g.gameId] = existing.withSlug(g.slug)
            }
            val detailed = HashSet(cachedIds)
            if (named) onList(sorted(merged))
            if (idsToFetch.isEmpty()) {
                val list = merged.values.toList()
                skipped.retainAll(ownedSet)
                p.edit().putStringSet(SKIPPED_KEY, HashSet(skipped)).apply()
                saveCache(p, list.filter { it.gameId in detailed })
                return SyncResult.Ok(sorted(merged), 0)
            }
            onStatus(app.resources.getQuantityString(R.plurals.stores_sync_games, idsToFetch.size, idsToFetch.size))
            val pool = Executors.newFixedThreadPool(5)
            val futures = idsToFetch.map { id -> pool.submit(Callable<GogGame?> { fetchGame(p, id, token, skipped) }) }
            pool.shutdown()
            var fetched = 0
            for ((idx, f) in futures.withIndex()) {
                val g = runCatching { f.get() }.getOrNull()
                if (g != null) {
                    val prev = merged[g.gameId]
                    val filled = g.withCover(prev?.verticalCover).withSlug(prev?.slug)
                    merged[g.gameId] = filled; detailed.add(g.gameId); fetched++; skipped.remove(g.gameId); onItems(listOf(filled))
                }
                if ((idx + 1) % 5 == 0) onStatus(app.getString(R.string.stores_sync_progress, idx + 1, futures.size))
                if ((idx + 1) % 20 == 0) saveCache(p, merged.values.filter { it.gameId in detailed })
            }
            for (id in skipped) merged.remove(id)
            val finalList = merged.values.toList()
            saveCache(p, finalList.filter { it.gameId in detailed })
            skipped.retainAll(ownedSet)
            p.edit().putStringSet(SKIPPED_KEY, HashSet(skipped)).apply()
            if (heavy) p.edit().putLong(LAST_SYNC_KEY, System.currentTimeMillis()).apply()
            Log.i(TAG, "sync: owned=${ownedSet.size} fetched=$fetched cached=${finalList.size} heavy=$heavy")
            return SyncResult.Ok(sorted(merged), fetched)
        } catch (e: Exception) {
            Log.w(TAG, "sync failed: ${e.message}")
            return SyncResult.Failed(e.message ?: context.getString(R.string.stores_sync_failed))
        } finally {
            syncing.set(false)
        }
    }

    private fun ownedListing(token: String): Listing? {
        val all = ArrayList<GogGame>()
        val owned = HashSet<String>()
        var page = 1
        var pages = 1
        while (page <= pages && page <= LIST_MAX_PAGES) {
            val listed = StoreNet.get("$LIST_URL&page=$page", bearer = token, userAgent = GogAuth.GALAXY_UA)?.let { parseListing(it) }
            if (listed == null) {
                StoresState.logLine("GOG: listing page $page of $pages unreadable")
                owned.addAll(ownedIds(token) ?: return null)
                break
            }
            all.addAll(listed.games)
            owned.addAll(listed.games.map { it.gameId })
            pages = listed.totalPages
            page++
        }
        return all.ifEmpty { null }?.let { Listing(it, owned) }
    }

    fun ownedSet(listed: Set<String>, account: List<String>?, cached: Set<String> = emptySet()): Set<String> =
        if (account == null) listed + cached else listed + account

    private fun ownedIds(token: String): List<String>? {
        val json = StoreNet.get(OWNED_URL, bearer = token, userAgent = GogAuth.GALAXY_UA) ?: return null
        val owned = runCatching { JSONObject(json).optJSONArray("owned") }.getOrNull() ?: return null
        val ids = ArrayList<String>(owned.length())
        for (i in 0 until owned.length()) {
            val id = owned.optLong(i).toString()
            if (id != "1801418160" && id != "0") ids.add(id)
        }
        return ids
    }

    fun parseListing(json: String): ListingPage? = runCatching {
        val root = JSONObject(json)
        val arr = root.optJSONArray("products") ?: return@runCatching null
        val games = ArrayList<GogGame>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optLong("id", 0L).toString()
            if (id == "0" || id == "1801418160") continue
            if (o.optBoolean("isMovie", false) || !o.optBoolean("isGame", true)) continue
            val title = o.optString("title", "").trim()
            if (title.isEmpty()) continue
            val worksOn = o.optJSONObject("worksOn")
            if (worksOn != null && !worksOn.optBoolean("Windows", true)) continue
            val released = o.optJSONObject("releaseDate")?.optString("date", "").orEmpty().substringBefore(' ')
            val image = o.optString("image", "").ifBlank { null }
            val slug = cleanSlug(o.optString("slug", "")).ifEmpty { slugFromUrl(o.optString("url", "")) }
            games.add(GogGame(id, title, "", "", "", o.optString("category", ""), 1,
                image?.let { GogStoreCatalog.absolutize(it + COVER_SUFFIX) }, released, "", slug))
        }
        ListingPage(games, maxOf(1, root.optInt("totalPages", 1)))
    }.getOrNull()

    class ListingPage(val games: List<GogGame>, val totalPages: Int)

    private class Listing(val games: List<GogGame>, val owned: Set<String>)

    private fun sorted(merged: Map<String, GogGame>): List<GogGame> = merged.values.sortedBy { it.title.lowercase() }

    private fun fetchGame(prefs: SharedPreferences, id: String, token: String, skipped: MutableSet<String>): GogGame? {
        fun skip(): GogGame? { skipped.add(id); return null }
        try {
            val productJson = StoreNet.get("https://api.gog.com/products/$id?expand=downloads,description", bearer = token) ?: return null
            val prod = JSONObject(productJson)
            if (prod.optBoolean("is_secret", false)) return skip()
            val gameType = prod.optString("game_type", "")
            if (gameType.isNotEmpty() && gameType != "game" && gameType != "pack") return skip()
            var title = prod.optJSONObject("title")?.optString("*")
            if (title.isNullOrEmpty()) title = prod.optString("title")
            if (title.isNullOrEmpty()) return skip()
            val images = prod.optJSONObject("images")
            var imageUrl = ""
            var boxArt = ""
            val v2 = runCatching { StoreNet.get("https://api.gog.com/v2/games/$id?locale=en-US")?.let { JSONObject(it) } }.getOrNull()
            v2?.optJSONObject("_links")?.let { links ->
                imageUrl = links.optJSONObject("galaxyBackgroundImage")?.optString("href", "").orEmpty()
                boxArt = links.optJSONObject("boxArtImage")?.optString("href", "").orEmpty()
            }
            if (imageUrl.isEmpty()) imageUrl = images?.optString("logo2x", "") ?: ""
            if (imageUrl.isEmpty()) imageUrl = images?.optString("icon", "") ?: ""
            val desc = cleanStoreText(prod.optJSONObject("description")?.optString("lead", ""))
                .ifEmpty { cleanStoreText(v2?.optString("overview", "")) }
                .ifEmpty { cleanStoreText(v2?.optString("description", "")) }
            val embedded = v2?.optJSONObject("_embedded")
            fun names(key: String) = embedded?.optJSONArray(key)
                ?.let { arr -> (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("name")?.takeIf(String::isNotBlank) } }
                ?.joinToString(", ").orEmpty()
            val developer = names("developers")
            val publisher = embedded?.optJSONObject("publisher")?.optString("name")?.takeIf(String::isNotBlank) ?: names("publishers")
            val releaseDate = listOf(embedded?.optJSONObject("product")?.optString("globalReleaseDate"), prod.optString("release_date"))
                .firstOrNull { !it.isNullOrBlank() && it != "null" }.orEmpty()
            val genres = prod.optJSONArray("genres")
            val category = if (genres != null && genres.length() > 0) genres.optJSONObject(0)?.optString("name", "") ?: "" else ""

            var generation = 1
            var hasWindowsBuild = false
            runCatching {
                val buildsJson = StoreNet.get("https://content-system.gog.com/products/$id/os/windows/builds?generation=2", bearer = token, userAgent = GogAuth.GALAXY_UA)
                val items = buildsJson?.let { JSONObject(it).optJSONArray("items") }
                if (items != null && items.length() > 0) {
                    hasWindowsBuild = true
                    var maxGen = 0
                    for (bi in 0 until items.length()) maxGen = maxOf(maxGen, items.optJSONObject(bi)?.optInt("generation", 0) ?: 0)
                    if (maxGen > 0) generation = maxGen
                }
            }
            prefs.edit().putInt("gen_$id", generation).apply()
            if (prefs.getLong("size_$id", -1L) <= 0) {
                val size = GogDownloadManager.fetchInstallSizeBytes(id, token)
                if (size > 0) prefs.edit().putLong("size_$id", size).apply()
            }
            var hasWindowsInstaller = false
            prod.optJSONObject("downloads")?.optJSONArray("installers")?.let { arr ->
                for (di in 0 until arr.length()) if (arr.optJSONObject(di)?.optString("os", "") == "windows") { hasWindowsInstaller = true; break }
            }
            if (!hasWindowsBuild && !hasWindowsInstaller) return skip()

            var verticalCover: String? = boxArt.ifEmpty { prefs.getString("vcover_$id", null) }
            if (verticalCover.isNullOrEmpty()) {
                verticalCover = fetchVerticalCover(id).ifEmpty { StoreNet.sgdbPoster(title) }
            }
            if (!verticalCover.isNullOrEmpty()) prefs.edit().putString("vcover_$id", verticalCover).apply()
            val slug = slugOf(prod, v2)
            return GogGame(id, title, GogStoreCatalog.absolutize(imageUrl), desc, developer, category, generation, verticalCover?.ifEmpty { null }, releaseDate, publisher, slug)
        } catch (_: Exception) {
            return null
        }
    }

    private fun fetchVerticalCover(productId: String): String = try {
        val extJson = StoreNet.get("https://gamesdb.gog.com/platforms/gog/external_releases/$productId")
        val gameId = extJson?.let { JSONObject(it).optString("game_id", "") }.orEmpty()
        if (gameId.isEmpty()) "" else {
            val gameJson = StoreNet.get("https://gamesdb.gog.com/games/$gameId")
            val fmt = gameJson?.let { JSONObject(it).optJSONObject("vertical_cover") }?.optString("url_format", "").orEmpty()
            if (fmt.isEmpty()) "" else fmt.replace("{formatter}", "").replace("{ext}", "webp")
        }
    } catch (_: Exception) { "" }

    private fun saveCache(prefs: SharedPreferences, games: List<GogGame>) {
        runCatching {
            val arr = JSONArray()
            for (g in games) {
                arr.put(JSONObject().put("gameId", g.gameId).put("title", g.title).put("imageUrl", g.imageUrl).put("description", g.description)
                    .put("developer", g.developer).put("category", g.category).put("generation", g.generation).put("releaseDate", g.releaseDate).put("publisher", g.publisher)
                    .apply {
                        if (!g.verticalCover.isNullOrEmpty()) put("verticalCover", g.verticalCover)
                        if (g.slug.isNotEmpty()) put("slug", g.slug)
                    })
            }
            prefs.edit().putString(CACHE_KEY, arr.toString()).apply()
        }
    }

    private fun GogGame.withCover(cover: String?): GogGame =
        if (cover.isNullOrBlank() || cover == verticalCover) this
        else GogGame(gameId, title, imageUrl, description, developer, category, generation, cover, releaseDate, publisher, slug)

    private fun GogGame.withSlug(fallback: String?): GogGame =
        if (slug.isNotEmpty() || fallback.isNullOrBlank()) this
        else GogGame(gameId, title, imageUrl, description, developer, category, generation, verticalCover, releaseDate, publisher, fallback)

    internal fun cleanSlug(raw: String?): String {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty() || s.all(Char::isDigit)) return ""
        if (s.any { it.isISOControl() || it.isWhitespace() || it == '/' || it == '\\' || it == '?' || it == '#' }) return ""
        return s
    }

    internal fun slugFromUrl(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        val path = trimmed.substringBefore('?').substringBefore('#')
        val segments = path.split('/').filter { it.isNotEmpty() }
        val gameIdx = segments.indexOfFirst { it.equals("game", ignoreCase = true) }
        if (gameIdx < 0) return ""
        return cleanSlug(segments.getOrNull(gameIdx + 1))
    }

    internal fun slugOf(prod: JSONObject?, v2: JSONObject?): String {
        val fromV2 = slugFromUrl(v2?.optJSONObject("_links")?.optJSONObject("store")?.optString("href"))
        if (fromV2.isNotEmpty()) return fromV2
        val fromProd = cleanSlug(prod?.optString("slug"))
        if (fromProd.isNotEmpty()) return fromProd
        return slugFromUrl(prod?.optJSONObject("links")?.optString("product_card"))
    }

    fun resolveStoreUrl(context: Context, gameId: String): String? {
        val id = gameId.trim()
        if (id.isEmpty()) return null
        val prefs = GogPrefs.get(context)
        cleanSlug(prefs.getString("slug_$id", null)).takeIf { it.isNotEmpty() }?.let { return "https://www.gog.com/en/game/$it" }
        cached(context).firstOrNull { it.gameId == id }?.slug?.let(::cleanSlug)?.takeIf { it.isNotEmpty() }
            ?.let { return "https://www.gog.com/en/game/$it" }
        val v2 = runCatching { StoreNet.get("https://api.gog.com/v2/games/$id?locale=en-US")?.let(::JSONObject) }.getOrNull()
        var slug = slugOf(null, v2)
        if (slug.isEmpty()) {
            val prod = runCatching { StoreNet.get("https://api.gog.com/products/$id")?.let(::JSONObject) }.getOrNull()
            slug = slugOf(prod, null)
        }
        if (slug.isEmpty()) return null
        prefs.edit().putString("slug_$id", slug).apply()
        return "https://www.gog.com/en/game/$slug"
    }

    fun toCatalogItem(context: Context, g: GogGame): CatalogItem {
        val slug = cleanSlug(g.slug).ifEmpty { cleanSlug(GogPrefs.get(context).getString("slug_${g.gameId}", null)) }
        return CatalogItem(
            store = Store.GOG, id = g.gameId, title = g.title,
            imageUrl = GogStoreCatalog.absolutize(g.imageUrl).ifBlank { null },
            tallImageUrl = GogStoreCatalog.absolutize(g.verticalCover ?: g.imageUrl).ifBlank { null },
            tags = g.category, developer = g.developer, publisher = g.publisher, description = g.description, owned = true,
            releaseDate = g.releaseDate.ifEmpty { GogPrefs.get(context).getString("release_${g.gameId}", "").orEmpty() },
            sizeBytes = sizeOf(context, g.gameId),
            storeUrl = if (slug.isNotEmpty()) "https://www.gog.com/en/game/$slug" else "",
        )
    }
}
