package com.droiddeck.launcher.stores.xbox

import android.content.Context
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.Store
import org.json.JSONArray
import org.json.JSONObject

internal object XboxLibraryCache {
    // Caches written before release dates were stored stay usable offline but refresh once online.
    data class Snapshot(val games: List<CatalogItem>, val savedAt: Long, val complete: Boolean = true) {
        fun needsRefresh(force: Boolean, now: Long = System.currentTimeMillis()): Boolean =
            force || !complete || now - savedAt !in 0 until 15 * 60 * 1000L
    }

    private fun prefs(app: Context) = app.getSharedPreferences("xbox", Context.MODE_PRIVATE)
    fun read(app: Context, account: String, market: String): Snapshot? =
        decode(prefs(app).getString("library", null), account, market)

    fun write(app: Context, account: String, market: String, games: List<CatalogItem>) {
        check(prefs(app).edit().putString("library", encode(account, market, games)).commit())
    }

    fun clear(app: Context) { prefs(app).edit().remove("library").commit() }

    internal fun encode(account: String, market: String, games: List<CatalogItem>, now: Long = System.currentTimeMillis()): String =
        JSONObject().put("schema", 2).put("account", account).put("market", market).put("savedAt", now)
            .put("games", JSONArray().apply {
                for (game in games) put(JSONObject().put("id", game.id).put("title", game.title)
                    .put("image", game.imageUrl).put("poster", game.tallImageUrl).put("description", game.description)
                    .put("developer", game.developer).put("publisher", game.publisher).put("releaseDate", game.releaseDate)
                    .put("size", game.sizeBytes)
                    .put("access", if (game.subscription) "gamepass" else if (game.owned) "owned" else "none")
                    .put("pc", game.xboxPc).put("cloud", game.xboxCloud).put("cloudId", game.extra["cloudId"].orEmpty())
                    // The installer picks its subcommand from this; without it a
                    // cached legacy game would fall back to streaming.
                    .put("format", game.extra["format"].orEmpty()))
            }).toString()

    internal fun decode(text: String?, account: String, market: String, now: Long = System.currentTimeMillis()): Snapshot? = runCatching {
        require(text != null && text.length <= 8_000_000)
        val json = JSONObject(text)
        require(json.getInt("schema") == 2 && json.getString("account") == account && json.getString("market") == market)
        val savedAt = json.getLong("savedAt")
        require(savedAt > 0 && savedAt <= now + 60_000)
        val rows = json.getJSONArray("games")
        require(rows.length() <= 10_000)
        var complete = true
        val games = (0 until rows.length()).map { index ->
            val row = rows.getJSONObject(index)
            val id = row.getString("id")
            val title = row.getString("title")
            val access = row.getString("access")
            val cloudId = row.optString("cloudId").takeIf { it.matches(Regex("[A-Z0-9]{12}")) }.orEmpty()
            val format = row.optString("format").takeIf { XboxCatalog.installableFormat(it) }.orEmpty()
            if (!row.has("releaseDate")) complete = false
            val releaseDate = XboxCatalog.isoDate(row.optString("releaseDate")).orEmpty()
            require(id.matches(Regex("[A-Z0-9]{12}")) && title.isNotBlank() && access in setOf("owned", "gamepass"))
            // A title with no legacy format keeps the plain shape a cache written
            // before formats existed has, so a restart round-trips unchanged.
            val extra = linkedMapOf("market" to market, "access" to access,
                "pc" to XboxCatalog.flag(row.getBoolean("pc")), "cloud" to XboxCatalog.flag(row.getBoolean("cloud")), "cloudId" to cloudId)
            if (format.isNotEmpty()) extra["format"] = format
            CatalogItem(Store.XBOX, id, title, row.optString("image").takeIf { it.isNotEmpty() },
                tallImageUrl = row.optString("poster").takeIf { it.isNotEmpty() },
                description = row.optString("description"), developer = row.optString("developer"), publisher = row.optString("publisher"),
                releaseDate = releaseDate,
                sizeBytes = row.optLong("size"), owned = access == "owned", subscription = access == "gamepass",
                storeUrl = "https://www.xbox.com/games/store/$id", extra = extra)
        }
        require(games.map { it.id }.distinct().size == games.size)
        Snapshot(games, savedAt, complete)
    }.getOrNull()
}
