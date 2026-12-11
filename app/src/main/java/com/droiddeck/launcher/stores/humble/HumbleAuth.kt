package com.droiddeck.launcher.stores.humble

import android.content.Context
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreAccounts
import com.droiddeck.launcher.stores.StoreNet
import org.json.JSONObject

/**
 * The Humble sign-in is the web session's cookies, kept in the store's encrypted account file and sent with every request.
 * Humble's Ory/Kratos session cookie has no expiry of its own, so it is kept here rather than in the WebView.
 */
internal object HumbleAuth {
    private val lock = Any()
    @Volatile private var jar: LinkedHashMap<String, String>? = null

    private fun account(context: Context): JSONObject? = StoreAccounts.read(context.applicationContext, Store.HUMBLE)

    private fun jar(context: Context): LinkedHashMap<String, String> = synchronized(lock) {
        jar ?: LinkedHashMap<String, String>().also { map ->
            account(context)?.optString("access_token")?.let { runCatching { JSONObject(it) }.getOrNull() }?.let { o ->
                for (k in o.keys()) map[k] = o.optString(k)
            }
            jar = map
        }
    }

    fun cookies(context: Context): String = jar(context).entries.joinToString("; ") { "${it.key}=${it.value}" }

    fun signedIn(context: Context): Boolean = jar(context).isNotEmpty()

    fun userAgent(context: Context): String = account(context)?.optString("user_agent")?.takeIf { it.isNotBlank() } ?: StoreNet.BROWSER_UA

    fun email(context: Context): String = account(context)?.optString("username").orEmpty()

    fun parse(header: String): Map<String, String> = header.split(';').mapNotNull { part ->
        val eq = part.indexOf('=')
        if (eq <= 0) null else part.substring(0, eq).trim() to part.substring(eq + 1).trim()
    }.filter { it.first.isNotEmpty() }.toMap()

    fun save(context: Context, cookies: Map<String, String>, email: String, userAgent: String) {
        synchronized(lock) {
            jar = LinkedHashMap(cookies)
            StoreAccounts.write(
                context.applicationContext, Store.HUMBLE,
                JSONObject().put("access_token", JSONObject(cookies as Map<*, *>).toString()).put("username", email)
                    .put("display_name", StoreAccounts.maskEmail(email)).put("user_agent", userAgent),
            )
        }
    }

    /** Takes the cookies a response sets, so a session the site refreshes stays current. */
    fun absorb(context: Context, setCookies: List<String>) {
        if (setCookies.isEmpty()) return
        synchronized(lock) {
            val map = jar(context)
            if (map.isEmpty()) return
            var changed = false
            for (header in setCookies) {
                val first = header.substringBefore(';')
                val eq = first.indexOf('=')
                if (eq <= 0) continue
                val name = first.substring(0, eq).trim()
                val value = first.substring(eq + 1).trim()
                val attrs = header.lowercase()
                val gone = value.isEmpty() || attrs.contains("max-age=0") || attrs.contains("expires=thu, 01 jan 1970")
                if (gone) { if (map.remove(name) != null) changed = true }
                else if (map[name] != value) { map[name] = value; changed = true }
            }
            if (!changed) return
            val acct = account(context) ?: return
            StoreAccounts.write(context.applicationContext, Store.HUMBLE, acct.put("access_token", JSONObject(map as Map<*, *>).toString()))
        }
    }

    /** The signed-in account's email, or null when the session is gone. */
    fun whoami(context: Context?, cookieHeader: String? = null, userAgent: String? = null): String? {
        val headers = HashMap<String, String>()
        headers["Accept"] = "application/json"
        cookieHeader?.let { headers["Cookie"] = it }
        userAgent?.let { headers["User-Agent"] = it }
        val answer = HumbleApi.request(context, "${HumbleApi.AUTH}/sessions/whoami", headers = headers)
        if (!answer.ok) return null
        val o = runCatching { JSONObject(answer.text) }.getOrNull() ?: return null
        if (o.has("active") && !o.optBoolean("active")) return null
        return o.optJSONObject("identity")?.optJSONObject("traits")?.optString("email")?.takeIf { it.isNotBlank() }
    }

    fun clear(context: Context) {
        synchronized(lock) { jar = null }
        StoreAccounts.clear(context.applicationContext, Store.HUMBLE)
    }
}
