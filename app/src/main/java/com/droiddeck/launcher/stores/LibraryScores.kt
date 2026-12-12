package com.droiddeck.launcher.stores

import android.content.Context
import android.util.Log
import androidx.compose.runtime.mutableStateMapOf
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.Executors
import kotlin.math.log10
import kotlin.math.pow

object LibraryScores {
    private const val TAG = "LibraryScores"
    private const val REVIEWS_TTL_MS = 7L * 24 * 60 * 60 * 1000
    private const val BATCH = 100
    private const val PUBLISH_EVERY = 12

    data class Want(val key: String, val title: String, val steamAppId: Long?)

    data class Reviews(val percent: Int, val count: Int) {
        val rating: Double get() = steamRating(percent, count)
    }

    /** Entry key to Metacritic score; 0 when the game has none. */
    val metacritic = mutableStateMapOf<String, Int>()
    /** Entry key to Steam reviews; null when the game has none on Steam. */
    val steam = mutableStateMapOf<String, Reviews?>()

    private val worker = Executors.newSingleThreadExecutor(com.droiddeck.launcher.stores.download.DownloadQueue.workerFactory("scores"))
    private val queued = HashSet<String>()
    private val reviewCache = HashMap<Long, Pair<Reviews?, Long>>()
    private var reviewsLoaded = false

    fun known(key: String): Boolean = metacritic.containsKey(key) && steam.containsKey(key)

    fun request(context: Context, wants: List<Want>) {
        val fresh = synchronized(queued) { wants.filter { !known(it.key) && queued.add(it.key) } }
        if (fresh.isEmpty()) return
        val app = context.applicationContext
        worker.execute {
            runCatching { resolve(app, fresh) }.onFailure { Log.w(TAG, "score lookup failed", it) }
            StoresState.post {
                for (w in fresh) {
                    if (!metacritic.containsKey(w.key)) metacritic[w.key] = 0
                    if (!steam.containsKey(w.key)) steam[w.key] = null
                }
            }
            synchronized(queued) { queued.removeAll(fresh.map { it.key }.toSet()) }
        }
    }

    private fun resolve(context: Context, wants: List<Want>) {
        val apps = HashMap<String, Long?>()
        val scores = HashMap<String, Int>()
        val later = ArrayList<Want>()
        for (w in wants) {
            val app = w.steamAppId ?: when (val c = GameFacts.cachedSteamApp(context, w.title)) {
                is Lookup.Found -> c.value
                Lookup.None -> null
                else -> { later += w; continue }
            }
            apps[w.key] = app
            when (val c = GameFacts.cachedMetacritic(context, w.title)) {
                is Lookup.Found -> scores[w.key] = c.value.score
                Lookup.None -> scores[w.key] = 0
                else -> later += w
            }
        }
        publish(context, wants.filter { it.key in apps }, apps, scores)
        val pending = ArrayList<Want>()
        for (w in later) {
            val app = if (w.key in apps) apps[w.key] else w.steamAppId ?: GameFacts.steamApp(context, w.title)
            apps[w.key] = app
            if (w.key !in scores) scores[w.key] = GameFacts.metacritic(context, w.title, app)?.score ?: 0
            pending += w
            if (pending.size >= PUBLISH_EVERY) { publish(context, pending, apps, scores); pending.clear() }
        }
        publish(context, pending, apps, scores)
    }

    private fun publish(context: Context, wants: List<Want>, apps: Map<String, Long?>, scores: Map<String, Int>) {
        if (wants.isEmpty()) return
        val reviews = reviews(context, wants.mapNotNull { apps[it.key] }.distinct())
        val found = wants.map { w -> Triple(w.key, scores[w.key], apps[w.key]?.let { reviews[it] }) }
        StoresState.post {
            for ((key, score, review) in found) {
                score?.let { metacritic[key] = it }
                steam[key] = review
            }
        }
    }

    private fun reviewFile(context: Context) = File(context.filesDir, "game-facts/steam-reviews.json")

    private fun reviews(context: Context, appIds: List<Long>): Map<Long, Reviews?> {
        loadReviews(context)
        val now = System.currentTimeMillis()
        val stale = appIds.filter { id -> reviewCache[id]?.let { now - it.second < REVIEWS_TTL_MS } != true }
        var changed = false
        for (chunk in stale.chunked(BATCH)) {
            val got = fetchReviews(chunk) ?: continue
            for (id in chunk) reviewCache[id] = got[id] to now
            changed = true
        }
        if (changed) saveReviews(context)
        return appIds.associateWith { reviewCache[it]?.first }
    }

    private fun fetchReviews(appIds: List<Long>): Map<Long, Reviews?>? {
        val ids = org.json.JSONArray().apply { appIds.forEach { put(JSONObject().put("appid", it)) } }
        val input = JSONObject().put("ids", ids)
            .put("context", JSONObject().put("language", "english").put("country_code", "US"))
            .put("data_request", JSONObject().put("include_reviews", true))
        val body = StoreNet.get("https://api.steampowered.com/IStoreBrowseService/GetItems/v1/?input_json=" + URLEncoder.encode(input.toString(), "UTF-8"))
            ?: return null
        return runCatching { parseReviews(body) }.onFailure { Log.w(TAG, "Steam reviews unreadable: ${it.javaClass.simpleName}") }.getOrNull()
    }

    internal fun parseReviews(body: String): Map<Long, Reviews?> {
        val items = JSONObject(body).optJSONObject("response")?.optJSONArray("store_items") ?: return emptyMap()
        val out = HashMap<Long, Reviews?>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val id = item.optLong("appid").takeIf { it > 0 } ?: item.optLong("id").takeIf { it > 0 } ?: continue
            val summary = item.optJSONObject("reviews")?.optJSONObject("summary_filtered")
            out[id] = summary?.let { Reviews(it.optInt("percent_positive"), it.optInt("review_count")) }?.takeIf { it.count > 0 }
        }
        return out
    }

    private fun loadReviews(context: Context) {
        if (reviewsLoaded) return
        reviewsLoaded = true
        val o = runCatching { JSONObject(reviewFile(context).readText()) }.getOrNull() ?: return
        for (k in o.keys()) {
            val id = k.toLongOrNull() ?: continue
            val e = o.optJSONObject(k) ?: continue
            val r = Reviews(e.optInt("p"), e.optInt("n")).takeIf { it.count > 0 }
            reviewCache[id] = r to e.optLong("at")
        }
    }

    private fun saveReviews(context: Context) {
        val o = JSONObject()
        for ((id, v) in reviewCache) o.put(id.toString(), JSONObject().put("p", v.first?.percent ?: 0).put("n", v.first?.count ?: 0).put("at", v.second))
        runCatching {
            val f = reviewFile(context)
            f.parentFile?.mkdirs()
            val tmp = File(f.path + ".tmp")
            tmp.writeText(o.toString())
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        }
    }

    // SteamDB's rating: few reviews pull the score toward 50%, so ten glowing reviews don't outrank ten thousand.
    internal fun steamRating(percent: Int, count: Int): Double {
        if (count <= 0) return -1.0
        val share = percent / 100.0
        return share - (share - 0.5) * 2.0.pow(-log10(count + 1.0))
    }
}
