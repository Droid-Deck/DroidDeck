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
    // Keys the Library currently shows; a batch skips the rest between lookups, so an old tab's scan ends early.
    @Volatile private var demand: Set<String> = emptySet()
    private var generation = 0

    fun known(key: String): Boolean = metacritic.containsKey(key) && steam.containsKey(key)

    /**
     * Looks up the scores [wants] still lack and makes them the current demand. Failed lookups stay unknown, so calling
     * again later retries them. Returns a token for [release].
     */
    fun request(context: Context, wants: List<Want>): Int {
        val (token, fresh) = synchronized(queued) {
            demand = wants.mapTo(HashSet()) { it.key }
            ++generation to wants.filter { !known(it.key) && queued.add(it.key) }
        }
        if (fresh.isEmpty()) return token
        val app = context.applicationContext
        worker.execute {
            runCatching { resolve(app, fresh) }.onFailure { Log.w(TAG, "score lookup failed", it) }
            synchronized(queued) { queued.removeAll(fresh.map { it.key }.toSet()) }
        }
        return token
    }

    /** Ends the demand of the [request] that returned [token], unless a newer request replaced it. */
    fun release(token: Int) {
        synchronized(queued) { if (token == generation) demand = emptySet() }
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
            if (w.key !in demand) continue
            if (w.key !in apps) {
                val app = GameFacts.steamApp(context, w.title)
                // A null answer is "no Steam match" only when it was remembered; otherwise the lookup failed.
                if (app == null && GameFacts.cachedSteamApp(context, w.title) != Lookup.None) continue
                apps[w.key] = app
            }
            if (w.key !in scores) {
                val score = GameFacts.metacritic(context, w.title, apps[w.key])?.score
                    ?: (if (GameFacts.cachedMetacritic(context, w.title) == Lookup.None) 0 else null)
                if (score != null) scores[w.key] = score
            }
            pending += w
            if (pending.size >= PUBLISH_EVERY) { publish(context, pending, apps, scores); pending.clear() }
        }
        publish(context, pending, apps, scores)
    }

    /** Posts what is remembered straight away, then refreshes stale Steam reviews and posts again. */
    private fun publish(context: Context, wants: List<Want>, apps: Map<String, Long?>, scores: Map<String, Int>) {
        if (wants.isEmpty()) return
        loadReviews(context)
        post(wants, apps, scores)
        val shown = { wants.filter { it.key in demand }.mapNotNullTo(HashSet()) { apps[it.key] } }
        if (refreshReviews(context, wants.mapNotNull { apps[it.key] }.distinct(), shown)) post(wants, apps, scores)
    }

    private fun post(wants: List<Want>, apps: Map<String, Long?>, scores: Map<String, Int>) {
        // A game with no Steam app has no reviews; one whose reviews never loaded stays unknown.
        val found = wants.map { w ->
            val app = apps[w.key]
            Triple(w.key, scores[w.key], if (app == null) (w.key in apps) to null else reviewCache[app]?.let { true to it.first } ?: (false to null))
        }
        StoresState.post {
            for ((key, score, review) in found) {
                score?.let { metacritic[key] = it }
                if (review.first) steam[key] = review.second
            }
        }
    }

    private fun reviewFile(context: Context) = File(context.filesDir, "game-facts/steam-reviews.json")

    /**
     * Fetches the reviews that are missing or older than a week, for the apps the Library still [shown]; true when any
     * arrived. A failed request ends the round: the next request from the Library tries again a minute later.
     */
    private fun refreshReviews(context: Context, appIds: List<Long>, shown: () -> Set<Long>): Boolean {
        val now = System.currentTimeMillis()
        val stale = appIds.filter { id -> reviewCache[id]?.let { now - it.second < REVIEWS_TTL_MS } != true }
        var changed = false
        for (all in stale.chunked(BATCH)) {
            val wanted = shown()
            val chunk = all.filter { it in wanted }
            if (chunk.isEmpty()) continue
            val got = fetchReviews(chunk) ?: break
            for (id in chunk) reviewCache[id] = got[id] to now
            changed = true
        }
        if (changed) saveReviews(context)
        return changed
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
