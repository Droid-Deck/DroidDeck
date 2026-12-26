package com.droiddeck.launcher.stores.humble

import android.content.Context
import com.droiddeck.launcher.stores.StoreNet
import com.droiddeck.launcher.stores.StoresState
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Humble's library and store are a Next.js app: the library list, a game's downloads and the store search are server
 * actions whose ids are found in the page's script chunks. The approach is Heroic Games Launcher's
 * (`humble_bundle/api.ts`, GPL-3.0).
 */
internal object HumbleApi {
    const val SITE = "https://www.humblebundle.com"
    const val AUTH = "https://auth.humblebundle.com"
    const val LIBRARY = "$SITE/home/library"
    const val STORE = "$SITE/store"
    const val LOGIN = "$AUTH/self-service/login/browser?return_to=https%3A%2F%2Fwww.humblebundle.com%2Fhome%2Flibrary"

    private const val FILTER_ACTION = "filterUserLibrary"
    private const val SIGNED_ACTION = "getSignedUrlsForEntitlements"
    private const val SEARCH_ACTION = "searchProducts"
    private const val ACTION_TTL_MS = 12 * 60 * 60 * 1000L
    private const val PAGE_SIZE = 500

    class Answer(val code: Int, val text: String, val challenged: Boolean = false) {
        val ok: Boolean get() = code in 200..299
        val described: String get() = if (challenged) "$code (browser check)" else code.toString()
    }

    class BrowserCheck(message: String) : IllegalStateException(message)

    class SessionExpired : IllegalStateException("Humble session expired")

    class AccountChanged(name: String) : IllegalStateException("Humble action $name stopped: the account changed")

    fun request(context: Context?, url: String, method: String = "GET", body: ByteArray? = null, contentType: String? = null,
                headers: Map<String, String> = emptyMap(), timeoutMs: Int = 30_000, quiet: Boolean = false): Answer {
        var conn: HttpURLConnection? = null
        val session = HumbleAuth.generation
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", context?.let { HumbleAuth.userAgent(it) } ?: StoreNet.BROWSER_UA)
                setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                context?.let { HumbleAuth.cookies(it) }?.takeIf { it.isNotBlank() }?.let { setRequestProperty("Cookie", it) }
                for ((k, v) in headers) setRequestProperty(k, v)
                if (body != null) {
                    doOutput = true
                    contentType?.let { setRequestProperty("Content-Type", it) }
                    outputStream.use { it.write(body) }
                }
            }
            val code = conn.responseCode
            context?.let { HumbleAuth.absorb(it, session, conn.headerFields["Set-Cookie"].orEmpty()) }
            val challenged = conn.getHeaderField("cf-mitigated") == "challenge"
            val body = if (code in 200..399) conn.inputStream.use { it.readBytes() } else try {
                conn.errorStream?.use { it.readBytes() }
            } catch (_: java.io.IOException) {
                null
            }
            Answer(code, body?.toString(Charsets.UTF_8).orEmpty(), challenged)
        } catch (e: java.io.IOException) {
            if (!quiet && !Thread.currentThread().isInterrupted) StoresState.logLine("Humble: ${method} ${com.droiddeck.launcher.stores.StoreLog.redactUrl(url)} failed: ${e.javaClass.simpleName}")
            Answer(0, "")
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun text(context: Context?, url: String, quiet: Boolean = false): String {
        val answer = request(context, url, quiet = quiet)
        if (!answer.ok) throw IllegalStateException("Humble answered ${answer.described} for ${com.droiddeck.launcher.stores.StoreLog.redactUrl(url)}")
        return answer.text
    }

    internal fun requireAccepted(answer: Answer, what: String, signedOut: () -> Boolean) {
        if (answer.ok) return
        if (!answer.challenged && (answer.code == 401 || (answer.code == 403 && signedOut()))) throw SessionExpired()
        val refusal = "Humble answered ${answer.described} for $what"
        if (answer.challenged) throw BrowserCheck(refusal)
        if (answer.code == 403) throw IllegalStateException(refusal)
    }

    internal fun signedOut(context: Context, session: Int): Boolean =
        session == HumbleAuth.generation && HumbleAuth.check(context).let { it.reached && it.email == null }

    // ---- server action ids

    private fun discover(html: String, name: String): String {
        val chunks = HumbleFlight.chunkUrls(html)
        val pool = Executors.newFixedThreadPool(6)
        try {
            val futures = chunks.map { url -> pool.submit<String?> { runCatching { HumbleFlight.actionId(text(null, url, quiet = true), name) }.getOrNull() } }
            for (f in futures) runCatching { f.get(60, TimeUnit.SECONDS) }.getOrNull()?.let { return it }
        } finally {
            pool.shutdownNow()
        }
        throw IllegalStateException("Humble action not found: $name (${chunks.size} chunks)")
    }

    private fun actionId(context: Context, name: String, page: () -> String): String {
        val prefs = HumblePrefs.get(context)
        val cached = prefs.getString("action_$name", null)
        val at = prefs.getLong("action_${name}_at", 0L)
        if (!cached.isNullOrBlank() && System.currentTimeMillis() - at in 0 until ACTION_TTL_MS) return cached
        val id = discover(page(), name)
        prefs.edit().putString("action_$name", id).putLong("action_${name}_at", System.currentTimeMillis()).apply()
        return id
    }

    private fun forget(context: Context, name: String) {
        HumblePrefs.get(context).edit().remove("action_$name").remove("action_${name}_at").apply()
    }

    /** Runs a server action, finding its id again once when the cached one is refused (a site update renames them). */
    private fun withAction(context: Context, name: String, session: Int?, page: () -> String, call: (String) -> Answer, read: (Answer) -> JSONObject?): JSONObject =
        retried(name, { actionId(context, name, page) }, { forget(context, name) }, { session == null || session == HumbleAuth.generation }, call, read)

    internal fun <T> withCurrentSession(generation: () -> Int, request: (Int) -> T): T {
        repeat(2) {
            val session = generation()
            try {
                return request(session)
            } catch (e: IllegalStateException) {
                if (session == generation()) throw e
            }
        }
        return request(generation())
    }

    internal fun retried(name: String, id: () -> String, forget: () -> Unit, current: () -> Boolean, call: (String) -> Answer, read: (Answer) -> JSONObject?): JSONObject {
        fun requireCurrent() {
            if (!current()) throw AccountChanged(name)
        }
        fun send(id: String): Answer {
            requireCurrent()
            return call(id).also { requireCurrent() }
        }
        val first = send(id())
        if (first.ok || first.challenged) read(first)?.let { return it }
        if (first.challenged) throw actionFailed(name, first)
        forget()
        val fresh = try { id() } catch (e: IllegalStateException) {
            if (first.ok || first.code == 0) throw e
            read(first)
            throw actionFailed(name, first, e)
        }
        val answer = send(fresh)
        return read(answer) ?: throw actionFailed(name, answer)
    }

    internal fun actionFailed(name: String, answer: Answer, cause: Throwable? = null) =
        IllegalStateException("Humble action $name failed" + if (answer.ok || answer.code == 0) "" else " (${answer.described})", cause)

    private fun multipart(fields: List<Pair<String, String>>): Pair<ByteArray, String> {
        val boundary = "----DroidDeck" + UUID.randomUUID().toString().replace("-", "")
        val out = ByteArrayOutputStream()
        for ((k, v) in fields) {
            out.write("--$boundary\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n".toByteArray())
            out.write(v.toByteArray())
            out.write("\r\n".toByteArray())
        }
        out.write("--$boundary--\r\n".toByteArray())
        return out.toByteArray() to "multipart/form-data; boundary=$boundary"
    }

    /** A server action whose single argument is a FormData (React encodes it as `_1_<field>` beside the argument list). */
    private fun formAction(context: Context?, url: String, actionId: String, state: Any, fields: List<Pair<String, String>>): Answer {
        val (body, type) = multipart(fields.map { "_1_${it.first}" to it.second } + ("0" to JSONArray().put(state).put("\$K1").toString()))
        return request(context, url, "POST", body, type, mapOf("Next-Action" to actionId, "Accept" to "text/x-component"))
    }

    // ---- library

    /** Every library entry Humble delivers as a download; their downloads are read per entry by [downloads]. */
    fun libraryItems(context: Context): List<HumbleEntry> {
        val session = HumbleAuth.generation
        val out = ArrayList<HumbleEntry>()
        var page = 1
        var pages = 1
        while (page <= pages && page <= 20) {
            val state = JSONObject().put("results", JSONArray()).put("pagination", JSONObject().put("page", 1).put("totalPages", 1).put("totalDocs", 0)).put("success", true)
            val fields = listOf(
                "requestId" to page.toString(), "query" to "", "sort" to "mostRecent", "cursor" to ((page - 1) * PAGE_SIZE).toString(),
                "page" to page.toString(), "limit" to PAGE_SIZE.toString(), "hideRevealed" to "false", "hideExpired" to "false", "dateExpires" to "",
            )
            val payload = withAction(context, FILTER_ACTION, session, { text(context, LIBRARY) }, { id -> formAction(context, LIBRARY, id, state, fields) }) { answer ->
                requireAccepted(answer, "the library") { signedOut(context, session) }
                (HumbleFlight.payload(answer.text) as? JSONObject)?.takeIf { it.has("results") }
            }
            val results = payload.optJSONArray("results") ?: break
            if (page == 1) dumpSample(context, "library", results.optJSONObject(0))
            for (i in 0 until results.length()) HumbleEntry.from(results.optJSONObject(i))?.let(out::add)
            pages = payload.optJSONObject("pagination")?.optInt("totalPages", 1) ?: 1
            page++
        }
        return out.distinctBy { it.itemId }
    }

    class Details(val variants: List<HumbleVariant>, val item: JSONObject?)

    /** A library entry's downloads, from its page's server-rendered data. */
    fun downloads(context: Context, itemId: String, session: Int = HumbleAuth.generation, signedOut: () -> Boolean = { signedOut(context, session) }): Details {
        val answer = request(context, "$LIBRARY/content/$itemId")
        requireAccepted(answer, "an item page", signedOut)
        if (!answer.ok) throw IllegalStateException("Humble answered ${answer.described} for an item page")
        val item = HumbleFlight.objectAfter(HumbleFlight.pageData(answer.text), "\"userLibraryItem\":")
        val variants = HumbleVariant.fromItem(item)
        if (variants.isNotEmpty()) runCatching { actionId(context, SIGNED_ACTION) { answer.text } }
        return Details(variants, item)
    }

    /** Signed links for an entry's files: product, then variant key, then the file's web path. */
    fun signedUrls(context: Context, itemId: String, session: Int): JSONObject {
        val url = "$LIBRARY/content/$itemId"
        val payload = withAction(context, SIGNED_ACTION, session, { text(context, url) }, { id ->
            request(context, url, "POST", JSONArray().put(JSONArray().put(itemId)).toString().toByteArray(), "text/plain;charset=UTF-8",
                mapOf("Next-Action" to id, "Accept" to "text/x-component"))
        }) { answer ->
            requireAccepted(answer, "download links") { signedOut(context, session) }
            (HumbleFlight.payload(answer.text) as? JSONObject)?.takeIf { it.has("ok") || it.has("code") }
        }
        if (payload.optString("code") == "not_authenticated") throw SessionExpired()
        return payload.optJSONObject("data")?.optJSONObject("signedUrls")?.takeIf { payload.optBoolean("ok") }
            ?: throw IllegalStateException("Humble did not return download links (${payload.optString("code").ifBlank { "no code" }})")
    }

    fun signedUrl(context: Context, itemId: String, variantKey: String, web: String, session: Int): String? {
        val all = signedUrls(context, itemId, session)
        for (product in all.keys()) {
            val link = all.optJSONObject(product)?.optJSONObject(variantKey)?.optString(web).orEmpty()
            if (link.startsWith("https://")) return link
        }
        return null
    }

    // ---- store

    class SearchPage(val products: List<JSONObject>, val totalPages: Int)

    /** The store's own search. Anyone may call it; [drmFree] keeps games delivered as Humble downloads for Windows or Linux. */
    fun search(context: Context, query: String, page: Int, sort: String? = null, drmFree: Boolean = true, perPage: Int = 40): SearchPage? {
        val fields = ArrayList<Pair<String, String>>()
        fields += "query" to query
        fields += "page" to page.toString()
        fields += "hitsPerPage" to perPage.toString()
        if (drmFree) fields += "filters" to JSONObject().put("refinementList", JSONObject()
            .put("deliveryMethods", JSONArray().put("download")).put("platforms", JSONArray().put("windows").put("linux"))).toString()
        if (sort != null && sort != "bestselling") fields += "sort" to sort
        val payload = runCatching {
            withAction(context, SEARCH_ACTION, null, { text(null, STORE) }, { id -> formAction(null, STORE, id, JSONObject().put("success", false), fields) }) { answer ->
                requireAccepted(answer, "the store search") { false }
                (HumbleFlight.payload(answer.text) as? JSONObject)?.takeIf { it.optBoolean("success") }
            }
        }.onFailure { StoresState.logLine("Humble: store search failed: ${it.javaClass.simpleName} ${it.message.orEmpty().take(120)}") }.getOrNull() ?: return null
        val products = payload.optJSONArray("products") ?: return null
        return SearchPage((0 until products.length()).mapNotNull { products.optJSONObject(it) }, payload.optJSONObject("pagination")?.optInt("totalPages") ?: 1)
    }

    /** Logs the keys of one sample record once, so a change in Humble's data shows in the store log. */
    private fun dumpSample(context: Context, what: String, sample: JSONObject?) {
        if (sample == null) return
        StoresState.logLine("Humble: $what record keys: ${sample.keys().asSequence().joinToString(",")}")
    }
}
