package com.droiddeck.launcher.nexus

import com.droiddeck.launcher.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Nexus Mods' public API: GraphQL v2 for browsing, which needs no account, and v1 REST for the account and downloads. */
object NexusApi {
    const val SITE = "https://www.nexusmods.com"
    private const val GRAPHQL = "https://api.nexusmods.com/v2/graphql"
    private const val V1 = "https://api.nexusmods.com/v1"

    class HttpError(val code: Int, message: String) : IOException(message)

    /** Runs a GraphQL query and returns its `data`, or throws with the first error Nexus gave. */
    fun graphql(query: String, variables: JSONObject = JSONObject()): JSONObject {
        val body = JSONObject().put("query", query).put("variables", variables).toString()
        val json = JSONObject(request(GRAPHQL, null, body))
        json.optJSONArray("errors")?.optJSONObject(0)?.let { throw IOException(it.optString("message", "Nexus Mods error")) }
        return json.getJSONObject("data")
    }

    fun get(path: String, key: String, query: Map<String, String> = emptyMap()): String {
        val q = query.entries.joinToString("&") { (k, v) -> "$k=" + URLEncoder.encode(v, "UTF-8") }
        return request(V1 + path + (if (q.isEmpty()) "" else "?$q"), key, null)
    }

    data class User(val name: String, val premium: Boolean, val avatar: String?)

    fun validate(key: String): User {
        val json = JSONObject(get("/users/validate.json", key))
        return User(json.getString("name"), json.optBoolean("is_premium"), json.optString("profile_url").ifEmpty { null })
    }

    /**
     * The CDN address of a file. A free account needs the [linkKey] and [expires] of an nxm link from the site's mod
     * manager download button; a premium account can omit them.
     */
    fun downloadLink(key: String, domain: String, modId: Int, fileId: Int, linkKey: String? = null, expires: Long? = null): String {
        val query = buildMap { if (linkKey != null && expires != null) { put("key", linkKey); put("expires", expires.toString()) } }
        val links = JSONArray(get("/games/$domain/mods/$modId/files/$fileId/download_link.json", key, query))
        require(links.length() > 0) { "Nexus Mods gave no download link" }
        return links.getJSONObject(0).getString("URI")
    }

    private fun request(url: String, key: String?, body: String?): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        // Nexus asks every client to name itself and its version.
        connection.setRequestProperty("Application-Name", "DroidDeck")
        connection.setRequestProperty("Application-Version", BuildConfig.VERSION_NAME)
        connection.setRequestProperty("Accept", "application/json")
        if (key != null) connection.setRequestProperty("apikey", key)
        try {
            if (body != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = connection.responseCode
            val text = (if (code in 200..299) connection.inputStream else connection.errorStream)?.use { it.readBytes().decodeToString() }.orEmpty()
            if (code !in 200..299) {
                val message = runCatching { JSONObject(text).optString("message") }.getOrNull()?.ifEmpty { null }
                throw HttpError(code, message ?: "Nexus Mods answered $code")
            }
            return text
        } finally {
            connection.disconnect()
        }
    }
}
