package com.droiddeck.launcher.stores

import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

internal object StoreNet {
    private const val TAG = "StoreNet"

    const val BROWSER_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"

    fun get(url: String, bearer: String? = null, userAgent: String = BROWSER_UA, timeoutMs: Int = 20_000, headers: Map<String, String> = emptyMap()): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", userAgent)
                setRequestProperty("Accept", "application/json, text/plain, */*")
                if (bearer != null) setRequestProperty("Authorization", "Bearer $bearer")
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            val code = conn.responseCode
            if (code !in 200..299) { StoresState.logLine("GET $code ${StoreLog.redactUrl(url)}"); null } else readAll(conn)
        } catch (e: Exception) {
            Log.w(TAG, "GET failed ${StoreLog.redactUrl(url)}: ${e.javaClass.simpleName}")
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /** How a PUT ended. The server may have counted an [UNKNOWN] one, so only its total can tell. */
    enum class PutResult { ACCEPTED, REJECTED, UNKNOWN }

    fun postJson(url: String, body: String, bearer: String? = null, userAgent: String = BROWSER_UA, timeoutMs: Int = 25_000, headers: Map<String, String> = emptyMap()): String? =
        sendJson("POST", url, body, bearer, userAgent, timeoutMs, headers).let { if (it.result == PutResult.ACCEPTED) it.body else null }

    fun putJson(url: String, body: String, bearer: String?, userAgent: String, timeoutMs: Int): PutResult =
        sendJson("PUT", url, body, bearer, userAgent, timeoutMs, emptyMap()).result

    private class Reply(val body: String?, val result: PutResult)

    private fun sendJson(method: String, url: String, body: String, bearer: String?, userAgent: String, timeoutMs: Int, headers: Map<String, String>): Reply {
        var conn: HttpURLConnection? = null
        var sent = false
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                requestMethod = method
                doOutput = true
                setRequestProperty("User-Agent", userAgent)
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json")
                if (bearer != null) setRequestProperty("Authorization", "Bearer $bearer")
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            OutputStreamWriter(conn.outputStream, "UTF-8").use { it.write(body) }
            sent = true
            val code = conn.responseCode
            when {
                code !in 200..299 -> {
                    Log.w(TAG, "$method $code ${StoreLog.redactUrl(url)}")
                    // -1 is a response that is not HTTP at all: the request is out, so the server may have taken it.
                    Reply(null, if (code == 408 || code >= 500 || code < 0) PutResult.UNKNOWN else PutResult.REJECTED)
                }
                method == "PUT" || code == 204 || code == 205 -> Reply("", PutResult.ACCEPTED)
                else -> Reply(readAll(conn), PutResult.ACCEPTED)
            }
        } catch (e: Exception) {
            Log.w(TAG, "$method failed ${StoreLog.redactUrl(url)}: ${e.javaClass.simpleName}")
            // Once the body has gone out, a failure says nothing about whether the server counted it.
            Reply(null, if (sent) PutResult.UNKNOWN else PutResult.REJECTED)
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    fun sgdbPoster(title: String): String = sgdbPosterLookup(title).orEmpty()

    /** A SteamGridDB poster: its URL, "" when SteamGridDB answered that it has none, null when it could not be asked. */
    fun sgdbPosterLookup(title: String): String? = try {
        val enc = java.net.URLEncoder.encode(title, "UTF-8")
        val search = get("https://www.steamgriddb.com/api/v2/search/autocomplete/$enc", bearer = SGDB_KEY) ?: return null
        val data = org.json.JSONObject(search).optJSONArray("data") ?: return null
        if (data.length() == 0) "" else {
            val gameId = data.getJSONObject(0).getInt("id")
            val grids = get("https://www.steamgriddb.com/api/v2/grids/game/$gameId?dimensions=600x900&mimes=image/jpeg,image/png&limit=1", bearer = SGDB_KEY)
                ?: return null
            val list = org.json.JSONObject(grids).optJSONArray("data") ?: return null
            if (list.length() == 0) "" else list.getJSONObject(0).optString("url").takeIf { it.startsWith("https://") }
        }
    } catch (_: Exception) { null }

    private const val SGDB_KEY = "cf89227f12c773bb1117b6b109ae1659"

    private fun readAll(conn: HttpURLConnection): String {
        val sb = StringBuilder()
        BufferedReader(InputStreamReader(conn.inputStream, "UTF-8")).use { br ->
            val buf = CharArray(8192)
            var n: Int
            while (br.read(buf).also { n = it } > 0) sb.append(buf, 0, n)
        }
        return sb.toString()
    }
}

object StoreLog {
    @JvmStatic
    fun redactUrl(url: String?): String? {
        if (url == null) return null
        return try {
            var out: String = url
            val hash = out.indexOf('#')
            if (hash >= 0) out = out.substring(0, hash)
            val q = out.indexOf('?')
            if (q >= 0) out = out.substring(0, q)
            val scheme = out.indexOf("://")
            if (scheme >= 0) {
                val authStart = scheme + 3
                val pathStart = out.indexOf('/', authStart)
                val authority = if (pathStart >= 0) out.substring(authStart, pathStart) else out.substring(authStart)
                val at = authority.lastIndexOf('@')
                if (at >= 0) out = out.substring(0, authStart) + authority.substring(at + 1) + (if (pathStart >= 0) out.substring(pathStart) else "")
            }
            out.ifEmpty { "[url]" }
        } catch (e: Exception) {
            "[url]"
        }
    }

    @JvmStatic
    fun redactLine(text: String): String =
        com.droiddeck.launcher.core.SecretScrub.scrub(text, com.droiddeck.launcher.core.SecretScrub.Urls.SHORT, "…")
}
