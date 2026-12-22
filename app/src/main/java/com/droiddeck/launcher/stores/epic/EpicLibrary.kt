package com.droiddeck.launcher.stores.epic

import android.content.Context
import com.droiddeck.launcher.R
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.cleanStoreText
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean

data class EpicGame(
    val appName: String,
    val namespace: String,
    val catalogItemId: String,
    val title: String,
    val artCover: String = "",
    val artSquare: String = "",
    val developer: String = "",
    val description: String = "",
    val version: String = "",
    val installSize: Long = 0L,
    val canRunOffline: Boolean = true,
    val releaseDate: String = "",
    val publisher: String = "",
    val isDlc: Boolean = false,
    val artLogo: String = "",
    val thirdPartyManagedApp: String = "",
    val catalogTitleKnown: Boolean = title.isNotBlank() && title != appName,
)

object EpicLibrary {
    const val KEY_CACHE = "library_cache"
    const val KEY_SYNCED_AT = "library_synced_at"
    private const val THROTTLE_MS = 6 * 60 * 60 * 1000L
    private const val INCOMPLETE_RETRY_MS = 30 * 60 * 1000L
    private const val MAX_SIZE = 1L shl 40
    private val OPAQUE_APP_NAME = Regex("[0-9a-fA-F]{32}")

    sealed class SyncResult {
        class Ok(val games: List<EpicGame>) : SyncResult()
        class Failed(val message: String) : SyncResult()
        object NotLoggedIn : SyncResult()
        object Throttled : SyncResult()
        object Busy : SyncResult()
    }

    private val running = AtomicBoolean(false)

    fun toCacheJson(games: List<EpicGame>): String = JSONArray().apply {
        for (g in games) put(
            JSONObject()
                .put("appName", g.appName).put("namespace", g.namespace).put("catalogItemId", g.catalogItemId)
                .put("title", g.title).put("catalogTitleKnown", g.catalogTitleKnown).put("artCover", g.artCover).put("artSquare", g.artSquare)
                .put("developer", g.developer).put("description", g.description).put("version", g.version)
                .put("installSize", g.installSize).put("canRunOffline", g.canRunOffline)
                .put("releaseDate", g.releaseDate).put("publisher", g.publisher)
                .apply {
                    if (g.artLogo.isNotEmpty()) put("artLogo", g.artLogo)
                    if (g.thirdPartyManagedApp.isNotEmpty()) put("thirdPartyManagedApp", g.thirdPartyManagedApp)
                },
        )
    }.toString()

    fun fromCacheJson(text: String?): List<EpicGame> {
        if (text.isNullOrBlank()) return emptyList()
        val array = runCatching { JSONArray(text) }.getOrNull() ?: return emptyList()
        val games = (0 until array.length()).mapNotNull { array.optJSONObject(it) }.mapNotNull { o ->
            val appName = o.optString("appName", "").ifEmpty { return@mapNotNull null }
            val title = o.optString("title", "")
            val knownTitle = o.optBoolean("catalogTitleKnown", legacyTitleKnown(title, appName))
            EpicGame(
                appName = appName,
                namespace = o.optString("namespace", ""),
                catalogItemId = o.optString("catalogItemId", ""),
                title = title.ifEmpty { appName },
                catalogTitleKnown = knownTitle,
                artCover = o.optString("artCover", ""),
                artSquare = o.optString("artSquare", ""),
                developer = o.optString("developer", ""),
                description = o.optString("description", ""),
                version = o.optString("version", ""),
                installSize = o.optLong("installSize", 0L).takeIf { it in 0..MAX_SIZE } ?: 0L,
                canRunOffline = o.optBoolean("canRunOffline", true),
                releaseDate = o.optString("releaseDate", ""),
                publisher = o.optString("publisher", ""),
                artLogo = o.optString("artLogo", ""),
                thirdPartyManagedApp = o.optString("thirdPartyManagedApp", ""),
            )
        }
        return tidy(games.filter { it.catalogTitleKnown })
    }

    internal fun legacyTitleKnown(title: String, appName: String): Boolean =
        title.isNotBlank() && (title != appName || !appName.matches(OPAQUE_APP_NAME))

    private fun tidy(games: List<EpicGame>): List<EpicGame> =
        games.distinctBy { it.appName }.sortedBy { it.title.lowercase() }

    fun cached(context: Context): List<EpicGame> = fromCacheJson(EpicPrefs.get(context).getString(KEY_CACHE, null))

    fun forget(context: Context) {
        EpicPrefs.get(context).edit().remove(KEY_CACHE).remove(KEY_SYNCED_AT).apply()
    }

    fun toCatalogItem(context: Context, game: EpicGame): CatalogItem {
        val prefs = EpicPrefs.get(context)
        val wide = game.artSquare.ifEmpty { null }
        val tall = game.artCover.ifEmpty { null }
        val title = game.title.ifEmpty { game.appName }
        val resolvedUrl = prefs.getString("url_${game.appName}", "").orEmpty()
            .ifEmpty { EpicShelves.cachedStoreUrl(context, game.catalogItemId).orEmpty() }
        return CatalogItem(
            store = Store.EPIC,
            id = game.appName,
            title = title,
            imageUrl = wide ?: tall,
            tallImageUrl = tall ?: wide,
            developer = game.developer,
            publisher = game.publisher,
            releaseDate = game.releaseDate.ifEmpty { prefs.getString("release_${game.appName}", "").orEmpty() },
            description = cleanStoreText(game.description),
            owned = true,
            sizeBytes = prefs.getLong("size_${game.appName}", 0L).takeIf { it > 0 } ?: game.installSize,
            storeUrl = resolvedUrl.ifEmpty { "https://store.epicgames.com/en-US/browse?q=" + URLEncoder.encode(title, "UTF-8") },
            extra = mapOf(
                "namespace" to game.namespace,
                "catalogItemId" to game.catalogItemId,
                "version" to game.version,
                "thirdPartyManagedApp" to game.thirdPartyManagedApp,
            ),
            logoUrl = game.artLogo.ifEmpty { null },
        )
    }

    fun resolveStoreUrl(context: Context, item: CatalogItem): String? {
        val prefs = EpicPrefs.get(context)
        prefs.getString("url_${item.id}", null)?.takeIf { it.contains("/p/") }?.let { return it }
        val cachedGame = cached(context).firstOrNull { it.appName == item.id }
        val namespace = item.extra["namespace"].orEmpty().ifEmpty { cachedGame?.namespace.orEmpty() }
        val catalogItemId = item.extra["catalogItemId"].orEmpty().ifEmpty { cachedGame?.catalogItemId.orEmpty() }
        EpicShelves.cachedStoreUrl(context, catalogItemId)?.let { url ->
            prefs.edit().putString("url_${item.id}", url).apply()
            return url
        }
        if (namespace.isBlank()) return null
        val country = java.util.Locale.getDefault().country.takeIf { it.length == 2 && it.all(Char::isLetter) }?.uppercase() ?: "US"
        val url = EpicApiClient.storeUrl(namespace, catalogItemId, country)?.takeIf { it.contains("/p/") } ?: return null
        prefs.edit().putString("url_${item.id}", url).apply()
        return url
    }

    internal fun gameFrom(record: JSONObject, details: JSONObject?, before: EpicGame?): EpicGame {
        val appName = record.optString("appName")
        val d = details ?: JSONObject()
        fun pick(key: String, fallback: String) = d.optString(key, "").ifEmpty { fallback }
        return EpicGame(
            appName = appName,
            namespace = record.optString("namespace"),
            catalogItemId = record.optString("catalogItemId"),
            title = d.optString("title", "").takeIf { it.isNotBlank() } ?: before?.takeIf { it.catalogTitleKnown }?.title ?: appName,
            catalogTitleKnown = hasCatalogTitle(details, before),
            artCover = pick("tall", before?.artCover.orEmpty()),
            artSquare = pick("wide", before?.artSquare.orEmpty()),
            developer = pick("developer", before?.developer.orEmpty()),
            description = pick("description", before?.description.orEmpty()),
            version = before?.version.orEmpty(),
            installSize = before?.installSize ?: 0L,
            canRunOffline = if (details != null) d.optBoolean("canRunOffline", true) else before?.canRunOffline ?: true,
            releaseDate = pick("releaseDate", before?.releaseDate.orEmpty()),
            publisher = pick("publisher", before?.publisher.orEmpty()),
            isDlc = d.optBoolean("dlc", false),
            artLogo = pick("logo", before?.artLogo.orEmpty()),
            thirdPartyManagedApp = details?.optString("thirdPartyManagedApp", "") ?: before?.thirdPartyManagedApp.orEmpty(),
        )
    }

    internal fun visible(games: List<EpicGame>): List<EpicGame> {
        val base = games.filterNot { it.isDlc }
        return tidy(if (base.isEmpty()) games else base)
    }

    internal fun hasCatalogTitle(details: JSONObject?, before: EpicGame?): Boolean =
        details?.optString("title", "")?.isNotBlank() == true ||
            before?.catalogTitleKnown == true

    /** [complete] is false when a failed lookup left a record without a title to list it under. */
    internal class Listing(val games: List<EpicGame>, val complete: Boolean)

    internal fun listing(records: JSONArray, before: Map<String, EpicGame>, lookUp: (Int, JSONObject) -> JSONObject?): Listing {
        val games = ArrayList<EpicGame>(records.length())
        var complete = true
        for (i in 0 until records.length()) {
            val record = records.optJSONObject(i) ?: continue
            val details = lookUp(i, record)
            val previous = before[record.optString("appName")]
            if (hasCatalogTitle(details, previous)) games += gameFrom(record, details?.takeIf { it.length() > 0 }, previous)
            else if (details == null) complete = false
        }
        return Listing(visible(games), complete)
    }

    fun sync(context: Context, force: Boolean, status: (String) -> Unit): SyncResult {
        if (!running.compareAndSet(false, true)) return SyncResult.Busy
        try {
            val app = context.applicationContext
            val prefs = EpicPrefs.get(app)
            val cache = cached(app)
            status(app.getString(R.string.stores_sync_sign_in))
            if (!EpicCredentialStore.isLoggedIn(app)) return SyncResult.NotLoggedIn
            val syncedAt = prefs.getLong(KEY_SYNCED_AT, 0L)
            if (!force && cache.isNotEmpty() && System.currentTimeMillis() - syncedAt in 0 until THROTTLE_MS) return SyncResult.Throttled
            val token = EpicCredentialStore.getValidAccessToken(app) ?: return SyncResult.NotLoggedIn

            status(app.getString(R.string.stores_sync_game_list))
            val answer = EpicNative.call("library.owned", JSONObject().put("accessToken", token))
                ?: return SyncResult.Failed(app.getString(R.string.stores_sync_failed))
            if (answer.optBoolean("signIn", false)) return SyncResult.NotLoggedIn
            if (answer.has("error")) return SyncResult.Failed(answer.optString("error").ifEmpty { app.getString(R.string.stores_sync_failed) })
            val records = answer.optJSONArray("records") ?: JSONArray()
            if (records.length() == 0) {
                return if (cache.isNotEmpty()) SyncResult.Ok(cache)
                else SyncResult.Failed(app.getString(R.string.stores_sync_no_games, Store.EPIC.label))
            }

            val before = cache.associateBy { it.appName }
            val total = records.length()
            val listed = listing(records, before) { i, record ->
                if (i % 5 == 0) status(app.getString(R.string.stores_sync_details, i, total))
                EpicApiClient.catalogDetails(token, record.optString("namespace"), record.optString("catalogItemId"))
            }
            val shown = listed.games
            if (!listed.complete && shown.isEmpty()) return SyncResult.Failed(app.getString(R.string.stores_sync_failed))
            val syncedAgo = if (listed.complete) 0L else THROTTLE_MS - INCOMPLETE_RETRY_MS
            prefs.edit().putString(KEY_CACHE, toCacheJson(shown)).putLong(KEY_SYNCED_AT, System.currentTimeMillis() - syncedAgo).apply()
            return SyncResult.Ok(shown)
        } catch (e: Exception) {
            return SyncResult.Failed(e.message ?: context.getString(R.string.stores_sync_failed))
        } finally {
            running.set(false)
        }
    }
}
