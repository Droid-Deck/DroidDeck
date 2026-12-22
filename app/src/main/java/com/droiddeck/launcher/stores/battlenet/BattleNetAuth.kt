package com.droiddeck.launcher.stores.battlenet

import android.content.Context
import android.net.Uri
import com.droiddeck.launcher.R
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreAccounts
import com.droiddeck.launcher.stores.WebCookies
import org.json.JSONObject
import java.util.Locale

/**
 * Battle.net's web sign-in. Its login page, opened for a game's code, ends on a redirect to
 * `http://localhost:0/?ST=<region>-<hex>-<account>`: the ticket a Blizzard game takes from the
 * Battle.net app to sign in. A game takes only a ticket made for its own code, and Blizzard makes
 * one only for a login done for that code, so each game is signed in once (its tickets last).
 */
object BattleNetAuth {
    private val TICKET = Regex("^[A-Z]{2}-[0-9a-fA-F]{32}-[0-9]+$")
    const val SIGN_IN_CODE = "WoW"
    private val EU = setOf(
        "AD", "AL", "AT", "BA", "BE", "BG", "BY", "CH", "CY", "CZ", "DE", "DK", "EE", "ES", "FI", "FO", "FR", "GB", "GI", "GR", "HR", "HU",
        "IE", "IS", "IT", "LI", "LT", "LU", "LV", "MC", "MD", "ME", "MK", "MT", "NL", "NO", "PL", "PT", "RO", "RS", "RU", "SE", "SI", "SK",
        "SM", "UA", "VA", "TR", "IL", "SA", "AE", "QA", "KW", "BH", "OM", "JO", "LB", "EG", "MA", "DZ", "TN", "ZA", "NG", "KE",
    )

    /**
     * The game-ticket login's host. Its session is not the account pages' (their login is on
     * `<region>.account.battle.net`), so the sign-in passes both.
     */
    fun host(region: String): String = if (region == "cn") "account.battlenet.com.cn" else "$region.battle.net"

    fun loginUrl(region: String, code: String): String =
        "https://${host(region)}/login/${if (region == "cn") "zh" else "en"}/?externalChallenge=login&app=${Uri.encode(code)}"

    internal fun defaultRegion(locale: Locale = Locale.getDefault()): String = when (locale.country.uppercase(Locale.ROOT)) {
        "CN" -> "cn"
        "KR", "TW", "HK", "MO" -> "kr"
        in EU -> "eu"
        else -> "us"
    }

    /** The one endpoint the login ends on: `http://localhost:0/`. */
    private fun endpoint(url: String): java.net.URI? {
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return null
        return uri.takeIf { it.scheme.equals("http", ignoreCase = true) && it.host.equals("localhost", ignoreCase = true) && it.port == 0 }
    }

    internal fun ticket(url: String): String? {
        val uri = endpoint(url) ?: return null
        return uri.rawQuery.orEmpty().split('&').map { it.split('=', limit = 2) }
            .firstOrNull { it.size == 2 && it[0] == "ST" }?.get(1)?.trim()?.takeIf { TICKET.matches(it) }
    }

    internal fun isRedirect(url: String): Boolean = endpoint(url) != null

    /** The ticket's region prefix, as a version-service region (`us`, `eu`, `kr`, `cn`). */
    internal fun regionOf(ticket: String): String = when (val r = ticket.take(2).lowercase(Locale.ROOT)) {
        "us", "eu", "kr", "cn" -> r
        "tw" -> "kr"
        else -> "us"
    }

    class Account(
        val region: String,
        val accountId: String,
        val battleTag: String,
        val tickets: Map<String, Pair<String, Long>>,
        val email: String = "",
        val country: String = "",
    )

    fun account(context: Context): Account? {
        val json = StoreAccounts.read(context.applicationContext, Store.BATTLENET) ?: return null
        // A write that could not be verified left the game screens' ticket state unsure: they look again once a read answers.
        if (rereadTickets.compareAndSet(true, false)) com.droiddeck.launcher.stores.StoresState.post { saved.intValue++ }
        if (json.optString("kind") != KIND) return null
        val tickets = HashMap<String, Pair<String, Long>>()
        json.optJSONObject("tickets")?.let { t ->
            t.keys().forEach { code -> t.optJSONObject(code)?.let { o -> tickets[code] = o.optString("st") to o.optLong("at") } }
        }
        return Account(
            json.optString("region", "us"), json.optString("account"), json.optString("battle_tag"), tickets,
            json.optString("email"), json.optString("country"),
        )
    }

    fun signedIn(context: Context): Boolean = account(context) != null

    /** Whether a saved login record is a native web sign-in, as opposed to the Windows client's account. */
    internal fun isNative(json: JSONObject?): Boolean = json?.optString("kind") == KIND

    private const val KIND = "web"

    /** Bumped whenever a ticket is kept, so screens that show what is missing look again. */
    val saved = androidx.compose.runtime.mutableIntStateOf(0)

    private val rereadTickets = java.util.concurrent.atomic.AtomicBoolean(false)

    /** A BattleTag whose write could not be read back: its display refresh waits for a read that confirms it. */
    @Volatile private var pendingDisplay: String? = null

    /** The newest sign-in claim stored or overtaken by a sign-out ([com.droiddeck.launcher.stores.StoreLoginActivity.lastClaim]). */
    private var floor = 0L

    /**
     * Counts the account changes (a sign-out, or a sign-in as another account). What was read for one
     * account (its games, its profile) carries the generation it was read under, so it is never kept
     * for the next.
     */
    @Volatile var generation = 0L
        private set

    /**
     * Keeps a ticket. Returns false, keeping nothing, when [claim] is older than a sign-out or a sign-in
     * stored since (a login screen that was closed or replaced finishing late); throws when the ticket
     * could not be stored.
     */
    @Synchronized
    internal fun save(context: Context, ticket: String, code: String, battleTag: String? = null, claim: Long = Long.MAX_VALUE): Boolean {
        if (claim <= floor) return false
        val app = context.applicationContext
        val (read, unreadable) = StoreAccounts.readWithStatus(app, Store.BATTLENET)
        // A saved login that cannot be read right now is not an absent one: replacing it would lose its tickets.
        if (unreadable) throw java.io.IOException("the saved login is temporarily unreadable")
        val old = read?.takeIf { it.optString("kind") == KIND }
        val account = ticket.substringAfterLast('-')
        val sameAccount = old?.optString("account") == account
        val tickets = if (sameAccount) old?.optJSONObject("tickets") ?: JSONObject() else JSONObject()
        tickets.put(code, JSONObject().put("st", ticket).put("at", System.currentTimeMillis()))
        val tag = battleTag ?: old?.optString("battle_tag")?.takeIf { sameAccount && it.isNotEmpty() }.orEmpty()
        val record = JSONObject().put("kind", KIND).put("region", regionOf(ticket)).put("account", account).put("battle_tag", tag)
            .put("display_name", tag.ifEmpty { app.getString(R.string.bnet_name) }).put("tickets", tickets)
        if (sameAccount) for (key in listOf("email", "country")) old?.optString(key)?.takeIf { it.isNotEmpty() }?.let { record.put(key, it) }
        StoreAccounts.write(app, Store.BATTLENET, record)
        val (back, backUnreadable) = StoreAccounts.readWithStatus(app, Store.BATTLENET)
        val kept = back?.optJSONObject("tickets")?.optJSONObject(code)?.optString("st")
        if (kept != ticket) {
            // A read-back that failed for now may be hiding a replacement that was stored: the old account's
            // games must not outlive it. One that read the old file back found nothing replaced.
            if (!sameAccount && backUnreadable) {
                generation++
                com.droiddeck.launcher.stores.StoresState.post { saved.intValue++ }
                com.droiddeck.launcher.stores.StoresState.invalidateLibrary(app, Store.BATTLENET)
            } else if (backUnreadable) {
                rereadTickets.set(true)
                com.droiddeck.launcher.stores.StoresState.post { saved.intValue++ }
            }
            throw java.io.IOException("the ticket could not be stored")
        }
        if (claim != Long.MAX_VALUE) floor = claim
        if (!sameAccount) generation++
        com.droiddeck.launcher.stores.StoresState.post { saved.intValue++ }
        return true
    }

    @Synchronized
    fun signOut(context: Context, done: () -> Unit = {}): Boolean {
        floor = maxOf(floor, com.droiddeck.launcher.stores.StoreLoginActivity.lastClaim())
        generation++
        StoreAccounts.clear(context.applicationContext, Store.BATTLENET)
        // Read under the lock a sign-in saves under: a ticket found later is a new sign-in's, not a failed removal.
        val removed = !StoreAccounts.hasSavedLogin(context.applicationContext, Store.BATTLENET)
        // The game detail's sign-in action follows the saved ticket: tell it the ticket is gone.
        if (removed) com.droiddeck.launcher.stores.StoresState.post { saved.intValue++ }
        forget(done)
        return removed
    }

    private val SIGN_IN_URLS = listOf("https://us.battle.net/login/", "https://eu.battle.net/login/", "https://kr.battle.net/login/",
        "https://account.battle.net/", "https://us.account.battle.net/", "https://eu.account.battle.net/", "https://kr.account.battle.net/",
        "https://oauth.battle.net/", "https://identity.battle.net/", "https://battle.net/")

    /**
     * Clears the game-ticket login's own cookies (its host's, not the account pages'), so its page
     * shows a login for the game's code instead of sending a live session to the account overview.
     */
    internal fun forgetTicketSession(region: String, done: () -> Unit) {
        val host = host(region)
        runCatching { WebCookies.expireOnMain(listOf("https://$host/login/", "https://$host/"), host, listOf("/")) { done() } }.onFailure { done() }
    }

    /**
     * Opens [url] again after the game-ticket login's cookies are gone, unless the sign-in screen has
     * since been closed or replaced by a reload of its own.
     */
    internal fun reopenLogin(view: android.webkit.WebView, flow: com.droiddeck.launcher.stores.StoreLoginActivity.Flow, region: String, url: String) {
        forgetTicketSession(region) {
            view.post {
                val screen = view.context as? com.droiddeck.launcher.stores.StoreLoginActivity
                if (screen != null && screen.isCurrent(flow)) view.loadUrl(url)
            }
        }
    }

    private val CN_SIGN_IN_URLS = listOf("https://account.battlenet.com.cn/", "https://www.battlenet.com.cn/", "https://battlenet.com.cn/")

    internal fun forget(done: () -> Unit) {
        runCatching {
            WebCookies.expireOnMain(SIGN_IN_URLS, ".battle.net", listOf("/")) {
                runCatching { WebCookies.expireOnMain(CN_SIGN_IN_URLS, ".battlenet.com.cn", listOf("/")) { done() } }.onFailure { done() }
            }
        }.onFailure { done() }
    }

    /**
     * Keeps what the account page tells: the BattleTag the account shows as, and the email and
     * country the Battle.net app writes into a game's launch options beside its ticket.
     */
    @Synchronized
    internal fun rememberProfile(context: Context, readUnder: Long, tag: String, email: String, country: String): Boolean {
        if (readUnder != generation) return true
        val app = context.applicationContext
        val (read, unreadable) = StoreAccounts.readWithStatus(app, Store.BATTLENET)
        // Unreadable for now is not gone: the profile is kept for the next read to try again.
        if (unreadable) return false
        val json = read?.takeIf { it.optString("kind") == KIND } ?: return true
        val shown = json.optString("battle_tag")
        if (shown == tag && json.optString("email") == email && json.optString("country") == country) {
            if (tag.isNotEmpty() && pendingDisplay == tag) {
                pendingDisplay = null
                com.droiddeck.launcher.stores.StoresState.post { com.droiddeck.launcher.stores.StoresState.refresh(app) }
            }
            return true
        }
        if (tag.isNotEmpty()) json.put("battle_tag", tag).put("display_name", tag)
        if (email.isNotEmpty()) json.put("email", email)
        if (country.isNotEmpty()) json.put("country", country)
        StoreAccounts.write(app, Store.BATTLENET, json)
        // A failed replacement leaves the old file in place: it is read back, and the caller tries again.
        val kept = StoreAccounts.read(app, Store.BATTLENET)
        val written = kept != null && (tag.isEmpty() || kept.optString("battle_tag") == tag) &&
            (email.isEmpty() || kept.optString("email") == email) && (country.isEmpty() || kept.optString("country") == country)
        if (tag.isNotEmpty() && tag != shown) {
            if (written) com.droiddeck.launcher.stores.StoresState.post { com.droiddeck.launcher.stores.StoresState.refresh(app) }
            else pendingDisplay = tag
        }
        return written
    }

    /** The ticket a launch writes: the one kept for the game's code, else the newest kept. */
    fun launchTicket(context: Context, code: String): String? = account(context)?.let { launchTicket(it, code) }

    /** From an account already read, so a launch never mixes one account's profile with another's ticket. */
    fun launchTicket(account: Account, code: String): String? =
        (account.tickets[code] ?: account.tickets.values.maxByOrNull { it.second })?.first
}
