package com.droiddeck.launcher.stores

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import com.droiddeck.launcher.frontend.SteamAppInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil
import kotlin.math.roundToInt

object GameFacts {
    private const val TAG = "GameFacts"
    private const val HIT_TTL_MS = 14L * 24 * 60 * 60 * 1000
    private const val MISS_TTL_MS = 2L * 24 * 60 * 60 * 1000
    private const val TIMEOUT_MS = 10_000

    data class Metacritic(val score: Int, val url: String)

    data class Hltb(val main: Int, val extras: Int, val completionist: Int, val url: String) {
        val isEmpty: Boolean get() = main <= 0 && extras <= 0 && completionist <= 0
    }

    enum class ControllerSupport { FULL, PARTIAL, NONE }

    enum class RamFit { OK, TIGHT, LOW }

    data class Compatibility(val controller: ControllerSupport?, val minRamMb: Int?) {
        val isEmpty: Boolean get() = controller == null && minRamMb == null
    }

    private class Entry<T>(val value: T?, val at: Long) {
        fun fresh(now: Long) = now - at < if (value != null) HIT_TTL_MS else MISS_TTL_MS
    }

    private val memory = ConcurrentHashMap<String, Entry<*>>()
    private val localCompatFallback = ConcurrentHashMap<String, Compatibility>()
    @Volatile private var cachedTotalRamBytes: Long = -1L

    fun peekMetacritic(title: String): Lookup<Metacritic>? = peek("metacritic", title)
    fun peekHltb(title: String): Lookup<Hltb>? = peek("hltb", title)
    @Suppress("UNCHECKED_CAST")
    fun peekCompatibility(title: String, steamAppId: Int? = null): Lookup<Compatibility>? {
        val k = key("compat", compatCacheKey(title, steamAppId))
        val e = memory[k] as Entry<Compatibility>? ?: return null
        if (!e.fresh(System.currentTimeMillis())) return null
        val effective = e.value ?: localCompatFallback[k]
        return effective?.let { Lookup.Found(it) } ?: Lookup.None
    }

    internal fun seedCompatibilityCacheForTest(
        title: String,
        steamAppId: Int? = null,
        value: Compatibility?,
        at: Long,
        fallback: Compatibility? = null,
    ) {
        val k = key("compat", compatCacheKey(title, steamAppId))
        memory[k] = Entry(value, at)
        if (fallback != null) localCompatFallback[k] = fallback else localCompatFallback.remove(k)
    }

    internal fun clearCompatibilityCacheForTest() {
        memory.keys.removeIf { it.startsWith("compat:") }
        localCompatFallback.clear()
    }

    fun metacritic(context: Context, title: String): Metacritic? =
        remembered(context, "metacritic", title,
            read = { o -> o.optInt("score").takeIf { it > 0 }?.let { Metacritic(it, o.optString("url").ifEmpty { metacriticSearch(title) }) } },
            write = { o, v -> o.put("score", v.score).put("url", v.url) },
        ) { searchSteamScore(title) }

    fun hltb(context: Context, title: String): Hltb? =
        remembered(context, "hltb", title,
            read = { o -> Hltb(o.optInt("main"), o.optInt("extras"), o.optInt("completionist"), o.optString("url").ifEmpty { hltbSearch(title) }).takeUnless { it.isEmpty } },
            write = { o, v -> o.put("main", v.main).put("extras", v.extras).put("completionist", v.completionist).put("url", v.url) },
        ) { searchHltb(title) }

    fun compatibility(context: Context, title: String, steamAppId: Int? = null): Compatibility? {
        val validAppId = steamAppId?.takeIf { it > 0 }
        val cacheName = compatCacheKey(title, validAppId)
        val memKey = key("compat", cacheName)
        val found = remembered(context, "compat", cacheName,
            read = { o ->
                val ctrl = o.optString("controller").takeIf { it.isNotEmpty() }?.let { runCatching { ControllerSupport.valueOf(it) }.getOrNull() }
                val ram = o.optInt("minRamMb", 0).takeIf { it > 0 }
                Compatibility(ctrl, ram).takeUnless { it.isEmpty }
            },
            write = { o, v ->
                v.controller?.let { o.put("controller", it.name) }
                v.minRamMb?.let { o.put("minRamMb", it) }
            },
        ) { fetchSteamCompatibility(title, validAppId) }
        if (found != null) {
            localCompatFallback.remove(memKey)
            return found
        }
        if (validAppId != null) {
            val localCtrl = parseControllerLabel(SteamAppInfo.info(context, validAppId)?.controllerSupport)
            if (localCtrl != null) {
                return Compatibility(localCtrl, null).also { localCompatFallback[memKey] = it }
            }
        }
        localCompatFallback.remove(memKey)
        return null
    }

    private fun compatCacheKey(title: String, steamAppId: Int?): String =
        steamAppId?.takeIf { it > 0 }?.let { "steamapp$it" } ?: title

    private fun metacriticSearch(title: String) = "https://www.metacritic.com/search/${encodePath(TitleMatch.searchTerm(title))}/?category=13"
    private fun hltbSearch(title: String) = "$HLTB/?q=${URLEncoder.encode(TitleMatch.searchTerm(title), "UTF-8")}"
    private fun encodePath(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    @Suppress("UNCHECKED_CAST")
    private fun <T> peek(kind: String, title: String): Lookup<T>? {
        val e = memory[key(kind, title)] as Entry<T>? ?: return null
        return e.value?.let { Lookup.Found(it) } ?: Lookup.None
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> remembered(
        context: Context, kind: String, title: String,
        read: (JSONObject) -> T?, write: (JSONObject, T) -> Unit, fetch: () -> Fetched<T>,
    ): T? {
        val now = System.currentTimeMillis()
        val k = key(kind, title)
        (memory[k] as Entry<T>?)?.takeIf { it.fresh(now) }?.let { return it.value }
        val file = File(context.filesDir, "game-facts/$kind/${fileName(title)}.json")
        val disk = runCatching { JSONObject(file.readText()) }.getOrNull()
            ?.let { o -> Entry(if (o.optBoolean("none")) null else read(o), o.optLong("at")) }
        if (disk != null && disk.fresh(now)) { memory[k] = disk; return disk.value }
        return when (val got = fetch()) {
            is Fetched.Failed -> disk?.value
            is Fetched.Answer -> {
                val entry = Entry(got.value, now)
                memory[k] = entry
                runCatching {
                    file.parentFile?.mkdirs()
                    val o = JSONObject().put("at", now)
                    if (got.value != null) write(o, got.value) else o.put("none", true)
                    file.writeText(o.toString())
                }
                got.value
            }
        }
    }

    private sealed interface Fetched<out T> {
        object Failed : Fetched<Nothing>
        class Answer<T>(val value: T?) : Fetched<T>
    }

    private fun key(kind: String, title: String) = "$kind:${TitleMatch.normalize(title)}"

    private fun fileName(title: String) = TitleMatch.normalize(title).take(80).ifEmpty { "_" + title.hashCode().toUInt() }

    private fun searchSteamScore(title: String): Fetched<Metacritic> {
        val term = URLEncoder.encode(TitleMatch.searchTerm(title), "UTF-8")
        val body = StoreNet.get("https://store.steampowered.com/api/storesearch/?l=english&cc=US&term=$term", timeoutMs = TIMEOUT_MS)
            ?: return Fetched.Failed
        return runCatching {
            val items = JSONObject(body).optJSONArray("items") ?: JSONArray()
            val scored = (0 until items.length()).mapNotNull { items.optJSONObject(it) }
                .filter { it.optString("type") == "app" && (it.optString("metascore").toIntOrNull() ?: 0) > 0 }
            val best = TitleMatch.pick(title, scored) { listOf(it.optString("name")) }
            val score = best?.optString("metascore")?.toIntOrNull() ?: return Fetched.Answer(null)
            Fetched.Answer(Metacritic(score, metacriticPage(best.optLong("id")) ?: metacriticSearch(title)))
        }.getOrElse { Fetched.Failed }
    }

    private fun metacriticPage(appId: Long): String? {
        if (appId <= 0) return null
        val body = StoreNet.get("https://store.steampowered.com/api/appdetails?appids=$appId&filters=metacritic", timeoutMs = TIMEOUT_MS) ?: return null
        return runCatching {
            JSONObject(body).optJSONObject("$appId")?.optJSONObject("data")?.optJSONObject("metacritic")?.optString("url")
                ?.substringBefore('?')?.takeIf { it.startsWith("https://") }
        }.getOrNull()
    }

    private fun fetchSteamCompatibility(title: String, steamAppId: Int?): Fetched<Compatibility> {
        val appId = steamAppId?.toLong() ?: when (val found = findSteamAppId(title)) {
            is Fetched.Failed -> return Fetched.Failed
            is Fetched.Answer -> found.value ?: return Fetched.Answer(null)
        }
        val body = StoreNet.get("https://store.steampowered.com/api/appdetails?appids=$appId&filters=basic,categories&l=english", timeoutMs = TIMEOUT_MS)
            ?: return Fetched.Failed
        return runCatching {
            val root = JSONObject(body).optJSONObject("$appId") ?: return Fetched.Answer(null)
            if (!root.optBoolean("success", false)) return Fetched.Answer(null)
            val data = root.optJSONObject("data") ?: return Fetched.Answer(null)
            Fetched.Answer(parseCompatibility(data).takeUnless { it.isEmpty })
        }.getOrElse { Fetched.Failed }
    }

    private fun findSteamAppId(title: String): Fetched<Long> {
        val term = URLEncoder.encode(TitleMatch.searchTerm(title), "UTF-8")
        val body = StoreNet.get("https://store.steampowered.com/api/storesearch/?l=english&cc=US&term=$term", timeoutMs = TIMEOUT_MS)
            ?: return Fetched.Failed
        return runCatching {
            val items = JSONObject(body).optJSONArray("items") ?: JSONArray()
            val apps = (0 until items.length()).mapNotNull { items.optJSONObject(it) }
                .filter { it.optString("type") == "app" }
            Fetched.Answer(TitleMatch.pick(title, apps, minScore = 2) { listOf(it.optString("name")) }?.optLong("id")?.takeIf { it > 0 })
        }.getOrElse { Fetched.Failed }
    }

    internal fun parseControllerLabel(raw: String?): ControllerSupport? = when (raw?.trim()?.lowercase()) {
        "full" -> ControllerSupport.FULL
        "partial" -> ControllerSupport.PARTIAL
        "none" -> ControllerSupport.NONE
        else -> null
    }

    internal fun resolveController(categoryIds: Set<Int>?, label: String?): ControllerSupport? {
        val parsed = parseControllerLabel(label)
        return when {
            categoryIds != null && 28 in categoryIds -> ControllerSupport.FULL
            parsed == ControllerSupport.FULL -> ControllerSupport.FULL
            categoryIds != null && 18 in categoryIds -> ControllerSupport.PARTIAL
            parsed == ControllerSupport.PARTIAL -> ControllerSupport.PARTIAL
            categoryIds != null -> ControllerSupport.NONE
            else -> parsed
        }
    }

    internal fun parseCompatibility(data: JSONObject): Compatibility {
        val categories = data.optJSONArray("categories")
        val ids = if (categories != null) {
            (0 until categories.length()).mapNotNull { categories.optJSONObject(it)?.optInt("id") }.toSet()
        } else null
        val controller = resolveController(ids, data.optString("controller_support"))
        val minHtml = data.optJSONObject("pc_requirements")?.optString("minimum").orEmpty()
        return Compatibility(controller, parseMinRamMb(minHtml))
    }

    private val HTML_TAG = Regex("<[^>]+>")
    private val MEM_LABEL = Regex("""(?i)\b(?:memory|ram)\b""")
    private val NON_SYS_RAM = Regex("""(?i)\b(?:video|vram|graphics|gpu|sound|hard\s*drive|storage|disk)\b""")
    private val RAM_AMOUNT = Regex("""(?i)(\d+(?:[.,]\d+)?)\s*(gb|mb)\b""")
    private val RAM_TIERS_GB = intArrayOf(2, 3, 4, 6, 8, 12, 16, 24, 32, 48, 64)

    internal fun parseMinRamMb(html: String): Int? {
        if (html.isBlank()) return null
        val lines = html.replace("&nbsp;", " ", ignoreCase = true)
            .replace(HTML_TAG, "\n")
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        for (i in lines.indices) {
            val line = lines[i]
            if (!MEM_LABEL.containsMatchIn(line) || NON_SYS_RAM.containsMatchIn(line)) continue
            val candidate = if (RAM_AMOUNT.containsMatchIn(line)) line
            else if (i + 1 < lines.size) {
                val next = lines[i + 1]
                if (NON_SYS_RAM.containsMatchIn(next)) continue
                "$line $next"
            } else line
            val maxMb = RAM_AMOUNT.findAll(candidate).mapNotNull { m ->
                val value = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return@mapNotNull null
                val mb = if (m.groupValues[2].equals("gb", ignoreCase = true)) (value * 1024.0).roundToInt() else value.roundToInt()
                mb.takeIf { it in 128..(512 * 1024) }
            }.maxOrNull()
            if (maxMb != null) return maxMb
        }
        return null
    }

    fun deviceTotalRamBytes(context: Context): Long {
        cachedTotalRamBytes.takeIf { it > 0L }?.let { return it }
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return 0L
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        return mi.totalMem.also { if (it > 0L) cachedTotalRamBytes = it }
    }

    internal fun nominalRamMb(totalBytes: Long): Int {
        if (totalBytes <= 0L) return 0
        val totalGb = totalBytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
        val tierGb = RAM_TIERS_GB.firstOrNull { totalGb in (it * 0.85)..(it + 0.25) } ?: ceil(totalGb).toInt()
        return tierGb * 1024
    }

    fun ramFit(minRamMb: Int, deviceTotalBytes: Long): RamFit {
        val nominalMb = nominalRamMb(deviceTotalBytes)
        if (nominalMb <= 0 || minRamMb <= 0) return RamFit.OK
        return when {
            minRamMb > nominalMb -> RamFit.LOW
            minRamMb * 100 > nominalMb * 70 -> RamFit.TIGHT
            else -> RamFit.OK
        }
    }

    fun formatRam(mb: Int): String = when {
        mb < 1024 -> "$mb MB"
        mb % 1024 == 0 -> "${mb / 1024} GB"
        else -> String.format(Locale.US, "%.1f GB", mb / 1024.0)
    }

    private const val HLTB = "https://howlongtobeat.com"
    private val hltbHeaders = mapOf("Referer" to "$HLTB/", "Origin" to HLTB)
    @Volatile private var hltbToken: Pair<String, Long>? = null

    private fun hltbToken(renew: Boolean): String? {
        val now = System.currentTimeMillis()
        hltbToken?.takeIf { !renew && now - it.second < 10 * 60 * 1000 }?.let { return it.first }
        val body = StoreNet.get("$HLTB/api/search/site/init?t=$now", timeoutMs = TIMEOUT_MS, headers = hltbHeaders) ?: return null
        val token = runCatching { JSONObject(body).optString("token") }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
        hltbToken = token to now
        return token
    }

    private fun searchHltb(title: String): Fetched<Hltb> {
        val terms = JSONArray().apply { TitleMatch.searchTerm(title).split(' ').filter { it.isNotBlank() }.forEach { put(it) } }
        val request = JSONObject()
            .put("searchType", "games").put("searchTerms", terms).put("searchPage", 1).put("size", 20)
            .put("searchOptions", JSONObject()
                .put("games", JSONObject().put("userId", 0).put("platform", "").put("sortCategory", "popular").put("rangeCategory", "main")
                    .put("rangeTime", JSONObject().put("min", 0).put("max", 0))
                    .put("gameplay", JSONObject().put("perspective", "").put("flow", "").put("genre", ""))
                    .put("year", "").put("modifier", ""))
                .put("users", JSONObject().put("sortCategory", "postcount"))
                .put("lists", JSONObject().put("sortCategory", "follows"))
                .put("filter", "").put("sort", 0).put("randomizer", 0))
            .put("useCache", true)
            .toString()
        var body: String? = null
        for (renew in listOf(false, true)) {
            val token = hltbToken(renew) ?: return Fetched.Failed
            body = StoreNet.postJson("$HLTB/api/search/site", request, timeoutMs = TIMEOUT_MS, headers = hltbHeaders + ("x-auth-token" to token))
            if (body != null) break
        }
        if (body == null) return Fetched.Failed
        return runCatching {
            val data = JSONObject(body).optJSONArray("data") ?: JSONArray()
            val games = (0 until data.length()).mapNotNull { data.optJSONObject(it) }
                .sortedByDescending { it.optString("game_type") == "game" }
            val best = TitleMatch.pick(title, games) { g -> listOf(g.optString("game_name")) + g.optString("game_alias").split(',') }
            Fetched.Answer(best?.let {
                val page = it.optInt("game_id").takeIf { id -> id > 0 }?.let { id -> "$HLTB/game/$id" } ?: hltbSearch(title)
                Hltb(it.optInt("comp_main"), it.optInt("comp_plus"), it.optInt("comp_100"), page)
            }?.takeUnless { it.isEmpty })
        }.getOrElse {
            Log.w(TAG, "HowLongToBeat answer unreadable: ${it.javaClass.simpleName}")
            Fetched.Failed
        }
    }

    fun releaseLabel(raw: String): String? {
        val m = Regex("""^(\d{4})[.\-/](\d{2})[.\-/](\d{2})""").find(raw.trim()) ?: return null
        val (y, mo, d) = m.destructured
        val date = runCatching { LocalDate.of(y.toInt(), mo.toInt(), d.toInt()) }.getOrNull()?.takeIf { it.year in 1970..2098 } ?: return null
        return date.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))
    }

    fun hours(seconds: Int): String? {
        if (seconds < 3600) return null
        val halves = Math.round(seconds / 1800.0).toInt()
        return "${halves / 2}" + if (halves % 2 == 1) "½" else ""
    }
}

sealed interface Lookup<out T> {
    object Pending : Lookup<Nothing>
    object None : Lookup<Nothing>
    data class Found<T>(val value: T) : Lookup<T>
}

internal object TitleMatch {
    private val MARKS = Regex("[™®©]")
    private val EDITION = Regex(
        "(?i)[\\s:\\-–—]*\\b(?:(?:complete|definitive|legendary|deluxe|ultimate|enhanced|gold|premium|standard|special|anniversary|collector'?s|digital deluxe|game of the year|goty)\\s+edition|goty|director'?s cut)\\b",
    )
    private val SUBTITLE = Regex("\\s*[:–—]\\s*|\\s+-\\s+|\\s*\\(")

    fun normalize(s: String): String = s.lowercase().replace(MARKS, "").replace("&", "and").replace(Regex("[^\\p{L}\\p{N}]"), "")

    fun stripEdition(s: String): String = s.replace(EDITION, " ").trim().ifEmpty { s }

    fun searchTerm(title: String): String =
        stripEdition(title.replace(MARKS, "")).replace(Regex("\\s+[-–—]\\s+|[:–—()\\[\\]]"), " ").replace(Regex("\\s+"), " ").trim()

    fun score(want: String, got: String): Int {
        val w = normalize(want)
        val g = normalize(got)
        if (w.isEmpty() || g.isEmpty()) return 0
        if (w == g) return 3
        val ws = normalize(stripEdition(want))
        val gs = normalize(stripEdition(got))
        if (ws == gs || ws == g || w == gs) return 2
        if (ws in heads(got) || gs in heads(want)) return 1
        return 0
    }

    private fun heads(title: String): Set<String> =
        SUBTITLE.findAll(title).map { normalize(title.substring(0, it.range.first)) }.filter { it.isNotEmpty() }.toSet()

    fun <T> pick(want: String, items: List<T>, minScore: Int = 1, names: (T) -> List<String>): T? {
        var best: T? = null
        var bestScore = minScore - 1
        for (item in items) {
            val s = names(item).filter { it.isNotBlank() }.maxOfOrNull { score(want, it.trim()) } ?: 0
            if (s > bestScore) { best = item; bestScore = s }
        }
        return best
    }
}
