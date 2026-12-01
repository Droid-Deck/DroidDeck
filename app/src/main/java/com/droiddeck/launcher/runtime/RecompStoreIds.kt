package com.droiddeck.launcher.runtime

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.core.FileUtils
import com.droiddeck.launcher.stores.Store
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

// None of the recomp catalogs names the store release a PC port needs, but Recomp Launcher's gives each game's
// IGDB slug. Wikidata links IGDB slugs (P5794) to Steam app IDs (P1733), GOG slugs (P2725) and Epic store slugs
// (P6278), and GOG's public products API gives the slug of each GOG product the player owns. Both answers are
// cached, so a game is looked up again only after [MAX_AGE_MS].
object RecompStoreIds {
    private const val TAG = "RecompStoreIds"
    private const val MAX_AGE_MS = 14L * 24 * 60 * 60 * 1000
    private const val BATCH = 150
    private const val GOG_BATCH = 50
    private const val WIKIDATA = "https://query.wikidata.org/sparql"

    class Ids(val steam: Set<String>, val gog: Set<String>, val epic: Set<String>) {
        fun of(store: Store): Set<String> = when (store) {
            Store.STEAM -> steam
            Store.GOG -> gog
            Store.EPIC -> epic
            else -> emptySet()
        }

        val empty get() = steam.isEmpty() && gog.isEmpty() && epic.isEmpty()
    }

    private fun file(context: Context, name: String) = File(File(context.filesDir, "recomps").apply { mkdirs() }, name)

    // IGDB slug -> the store IDs Wikidata has for that game; a slug Wikidata does not know maps to empty IDs.
    fun forGames(context: Context, slugs: Collection<String>, offline: Boolean = false): Map<String, Ids> {
        val cacheFile = file(context, "store-ids.json")
        val cache = runCatching { JSONObject(cacheFile.readText()) }.getOrDefault(JSONObject())
        val now = System.currentTimeMillis()
        val stale = slugs.distinct().filter { now - (cache.optJSONObject(it)?.optLong("at") ?: 0L) > MAX_AGE_MS }
        if (!offline && stale.isNotEmpty()) {
            var changed = false
            for (chunk in stale.chunked(BATCH)) {
                val found = runCatching { query(chunk) }.onFailure { Log.w(TAG, "wikidata: $it") }.getOrNull() ?: break
                for (slug in chunk) {
                    val ids = found[slug] ?: Ids(emptySet(), emptySet(), emptySet())
                    cache.put(slug, JSONObject().put("at", now).put("steam", JSONArray(ids.steam.toList()))
                        .put("gog", JSONArray(ids.gog.toList())).put("epic", JSONArray(ids.epic.toList())))
                }
                changed = true
            }
            if (changed) FileUtils.writeString(cacheFile, cache.toString())
        }
        return slugs.mapNotNull { slug -> cache.optJSONObject(slug)?.let { slug to idsOf(it) } }.toMap()
    }

    private fun idsOf(o: JSONObject): Ids {
        fun set(key: String) = o.optJSONArray(key)?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }.orEmpty()
        return Ids(set("steam"), set("gog"), set("epic"))
    }

    internal fun sparql(slugs: List<String>): String {
        val values = slugs.filter { Regex("[a-z0-9-]+").matches(it) }.joinToString(" ") { "\"$it\"" }
        return "SELECT ?igdb ?steam ?gog ?epic WHERE { VALUES ?igdb { $values } ?item wdt:P5794 ?igdb . " +
            "OPTIONAL { ?item wdt:P1733 ?steam } OPTIONAL { ?item wdt:P2725 ?gog } OPTIONAL { ?item wdt:P6278 ?epic } }"
    }

    private fun query(slugs: List<String>): Map<String, Ids> {
        val body = "query=" + URLEncoder.encode(sparql(slugs), "UTF-8") + "&format=json"
        val conn = (URL(WIKIDATA).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true; connectTimeout = 15_000; readTimeout = 60_000
            setRequestProperty("User-Agent", "DroidDeck (https://github.com/Droid-Deck/DroidDeck)")
            setRequestProperty("Accept", "application/sparql-results+json")
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        }
        return try {
            conn.outputStream.use { it.write(body.toByteArray()) }
            if (conn.responseCode != 200) throw IllegalStateException("HTTP ${conn.responseCode}")
            parseSparql(conn.inputStream.bufferedReader().use { it.readText() })
        } finally {
            conn.disconnect()
        }
    }

    internal fun parseSparql(json: String): Map<String, Ids> {
        val rows = JSONObject(json).getJSONObject("results").getJSONArray("bindings")
        val out = HashMap<String, Triple<MutableSet<String>, MutableSet<String>, MutableSet<String>>>()
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val slug = row.optJSONObject("igdb")?.optString("value") ?: continue
            val (steam, gog, epic) = out.getOrPut(slug) { Triple(HashSet(), HashSet(), HashSet()) }
            row.optJSONObject("steam")?.optString("value")?.takeIf { Regex("[0-9]+").matches(it) }?.let { steam += it }
            row.optJSONObject("gog")?.optString("value")?.let { gogSlug(it) }?.let { gog += it }
            row.optJSONObject("epic")?.optString("value")?.takeIf { it.isNotBlank() }?.let { epic += it.lowercase() }
        }
        return out.mapValues { (_, v) -> Ids(v.first, v.second, v.third) }
    }

    // Wikidata writes GOG IDs as "game/<slug>" (or "movie/<slug>"); GOG's API gives the bare slug.
    internal fun gogSlug(value: String): String? = value.substringAfterLast('/').lowercase().takeIf { Regex("[a-z0-9_]+").matches(it) }

    // GOG product ID -> slug, for the GOG products the player owns. Slugs do not change, so answers are kept.
    fun gogSlugs(context: Context, ids: Collection<String>, offline: Boolean = false): Map<String, String> {
        val cacheFile = file(context, "gog-slugs.json")
        val cache = runCatching { JSONObject(cacheFile.readText()) }.getOrDefault(JSONObject())
        val missing = ids.filter { Regex("[0-9]+").matches(it) && !cache.has(it) }.distinct()
        if (!offline && missing.isNotEmpty()) {
            var changed = false
            for (chunk in missing.chunked(GOG_BATCH)) {
                val body = runCatching { get("https://api.gog.com/products?ids=${chunk.joinToString(",")}&locale=en-US") }
                    .onFailure { Log.w(TAG, "gog: $it") }.getOrNull() ?: break
                val found = parseGogProducts(body)
                for (id in chunk) cache.put(id, found[id] ?: "")
                changed = true
            }
            if (changed) FileUtils.writeString(cacheFile, cache.toString())
        }
        return ids.mapNotNull { id -> cache.optString(id).takeIf { it.isNotEmpty() }?.let { id to it } }.toMap()
    }

    internal fun parseGogProducts(json: String): Map<String, String> {
        val arr = runCatching { JSONArray(json) }.getOrNull() ?: return emptyMap()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = o.opt("id")?.toString() ?: return@mapNotNull null
            o.optString("slug").lowercase().takeIf { it.isNotEmpty() }?.let { id to it }
        }.toMap()
    }

    private fun get(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000; readTimeout = 30_000
            setRequestProperty("User-Agent", "DroidDeck")
        }
        return try {
            if (conn.responseCode != 200) throw IllegalStateException("HTTP ${conn.responseCode}")
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }
}
