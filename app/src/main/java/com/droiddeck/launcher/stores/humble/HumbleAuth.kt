package com.droiddeck.launcher.stores.humble

import android.content.Context
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreAccounts
import com.droiddeck.launcher.stores.StoreNet
import com.droiddeck.launcher.stores.StoresState
import org.json.JSONObject

/**
 * The Humble sign-in is the web session's cookies, kept in the store's encrypted account file and sent with every request.
 * Humble's Ory/Kratos session cookie has no expiry of its own, so it is kept here rather than in the WebView.
 */
internal object HumbleAuth {
    private val lock = Any()
    @Volatile private var jar: LinkedHashMap<String, String>? = null

    /** Changes on every sign-in and sign-out, so work started for one session never writes into another. */
    @Volatile var generation = 0
        private set

    /** A replaced account whose library has not been dropped yet; carried to the next sign-in until a cleanup finishes. */
    private var cleanupPending = false

    /**
     * Called by the cleanup of [session] in its last step on the main thread, after the update offers and the visible
     * library are gone; until then a newer sign-in still reports a replacement and runs its own cleanup.
     */
    fun cleaned(session: Int) = synchronized(lock) { if (session == generation) cleanupPending = false }

    /** The newest sign-in claim stored or overtaken by a sign-out ([com.droiddeck.launcher.stores.StoreLoginActivity.lastClaim]). */
    private var floor = 0L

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

    private fun record(cookies: Map<String, String>, email: String, userAgent: String) =
        JSONObject().put("access_token", JSONObject(cookies as Map<*, *>).toString()).put("username", email)
            .put("display_name", StoreAccounts.maskEmail(email)).put("user_agent", userAgent)

    /** A stored sign-in: whether it replaced another account, and the session ([generation]) it started. */
    class Saved(val replaced: Boolean, val session: Int)

    /**
     * Keeps a new sign-in; throws, keeping nothing, when it cannot be stored encrypted. Returns null when [claim] is older
     * than a sign-in already stored or a sign-out (nothing is stored then). A replaced account's library is dropped here,
     * or by the caller after it releases its own locks when [forgetOld] is false, scoped to the returned session.
     */
    fun save(context: Context, cookies: Map<String, String>, email: String, userAgent: String, forgetOld: Boolean = true, claim: Long = Long.MAX_VALUE): Saved? {
        val saved = synchronized(lock) {
            if (claim <= floor) return null
            if (claim != Long.MAX_VALUE) floor = claim
            val before = account(context)?.optString("username").orEmpty()
            StoreAccounts.write(context.applicationContext, Store.HUMBLE, record(cookies, email, userAgent))
            generation++
            jar = LinkedHashMap(cookies)
            StoresState.post { StoresState.expired.remove(Store.HUMBLE) }
            if (!before.equals(email, ignoreCase = true)) cleanupPending = true
            Saved(cleanupPending, generation)
        }
        if (saved.replaced && forgetOld) HumbleLibrary.forgetAccount(context.applicationContext, saved.session)
        return saved
    }

    /** Takes the cookies a response sets, so a session the site refreshes stays current; [session] is the request's [generation]. */
    fun absorb(context: Context, session: Int, setCookies: List<String>) {
        if (setCookies.isEmpty()) return
        synchronized(lock) {
            if (session != generation) return
            val map = LinkedHashMap(jar(context))
            if (map.isEmpty()) return
            var changed = false
            for (header in setCookies) {
                val first = header.substringBefore(';')
                val eq = first.indexOf('=')
                if (eq <= 0) continue
                val name = first.substring(0, eq).trim()
                val value = first.substring(eq + 1).trim()
                val gone = value.isEmpty() || removes(header)
                if (gone) { if (map.remove(name) != null) changed = true }
                else if (map[name] != value) { map[name] = value; changed = true }
            }
            if (!changed) return
            val acct = account(context) ?: return
            try {
                StoreAccounts.write(context.applicationContext, Store.HUMBLE, acct.put("access_token", JSONObject(map as Map<*, *>).toString()))
                jar = map
            } catch (e: Exception) {
                StoresState.logLine("Humble: could not keep the refreshed session: ${e.javaClass.simpleName}")
            }
        }
    }

    /** Whether a `Set-Cookie` header deletes its cookie: a `Max-Age` of zero or less, or the 1970 expiry. */
    internal fun removes(header: String): Boolean {
        for (part in header.split(';').drop(1)) {
            val name = part.substringBefore('=').trim()
            val value = part.substringAfter('=', "").trim()
            if (name.equals("max-age", ignoreCase = true)) value.toLongOrNull()?.let { return it <= 0 }
            if (name.equals("expires", ignoreCase = true) && value.contains("1970")) return true
        }
        return false
    }

    /** What `whoami` said: [email] when signed in; [reached] false when Humble could not be asked (offline, server error). */
    class Check(val email: String?, val reached: Boolean)

    fun check(context: Context?, cookieHeader: String? = null, userAgent: String? = null): Check {
        val headers = HashMap<String, String>()
        headers["Accept"] = "application/json"
        cookieHeader?.let { headers["Cookie"] = it }
        userAgent?.let { headers["User-Agent"] = it }
        val answer = HumbleApi.request(context, "${HumbleApi.AUTH}/sessions/whoami", headers = headers)
        if (!answer.ok && answer.code != 0) StoresState.logLine("Humble answered ${answer.described} for the account check")
        return read(answer)
    }

    internal fun read(answer: HumbleApi.Answer): Check {
        if (!answer.ok) return Check(null, answer.code == 401 && !answer.challenged)
        val o = runCatching { JSONObject(answer.text) }.getOrNull() ?: return Check(null, false)
        if (o.has("active") && !o.optBoolean("active")) return Check(null, true)
        return Check(o.optJSONObject("identity")?.optJSONObject("traits")?.optString("email")?.takeIf { it.isNotBlank() }, true)
    }

    /**
     * Marks the sign-in expired for the session [session] only. A sign-in bumps [generation] before it queues clearing the
     * flag, so a mark queued for an older session either runs first and is cleared, or runs later and is refused.
     */
    fun markExpired(session: Int) {
        StoresState.post { if (session == generation) StoresState.expired[Store.HUMBLE] = true }
    }

    fun clear(context: Context) {
        synchronized(lock) {
            floor = maxOf(floor, com.droiddeck.launcher.stores.StoreLoginActivity.lastClaim())
            cleanupPending = false
            generation++
            jar = null
            StoreAccounts.clear(context.applicationContext, Store.HUMBLE)
        }
    }
}
