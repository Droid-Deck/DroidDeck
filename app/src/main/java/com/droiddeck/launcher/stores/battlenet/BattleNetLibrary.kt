package com.droiddeck.launcher.stores.battlenet

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import android.webkit.WebViewClient
import com.droiddeck.launcher.runtime.BattleNet
import com.droiddeck.launcher.stores.StoreLoginActivity
import com.droiddeck.launcher.stores.StoresState
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The signed-in account's BattleTag and games, from Blizzard's account pages. Those keep their own
 * session: the account page's OAuth entry signs it in from the Battle.net login's cookies, and the
 * page's API then answers requests made from inside the page.
 */
object BattleNetLibrary {
    const val START = "https://account.battle.net/oauth2/authorization/account-settings"

    /**
     * Whether a page is the account page itself, past its OAuth hops and its login form. The bare
     * root counts only with [root]: the sign-in is through by then, but its API still answers as
     * signed out until the page has moved itself on (in place, without a page load) to the overview.
     */
    fun onAccountPage(url: String?, root: Boolean = false): Boolean {
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
        val path = uri.path.orEmpty()
        return uri.host == "account.battle.net" && (root || path.length > 1) && !path.startsWith("/oauth2") &&
            !path.startsWith("/callback") && !path.contains("/login")
    }

    private const val WAIT_S = 40L
    private const val KEEP_MS = 6 * 3600_000L
    private const val READ_TRIES = 60
    private const val SETTLE_TRIES = 20
    private const val READ_EVERY_MS = 500L

    /** Runs in the account page, as its own scripts do; the answer is left on `window` for polling. */
    private const val SCRIPT = """(function(){
  window.__ddAccount = null;
  (async function(){
    const out = {};
    try {
      const auth = await fetch('/api/', { method: 'POST', credentials: 'include' });
      const state = await auth.json();
      out.authenticated = !!state.authenticated;
      if (out.authenticated) {
        const headers = { 'Content-Type': 'application/json' };
        const xsrf = document.cookie.match(/XSRF-TOKEN=([^;]+)/);
        if (xsrf) headers['X-XSRF-TOKEN'] = xsrf[1];
        const get = async (p) => { const r = await fetch(p, { credentials: 'include', headers }); return r.ok ? await r.json() : { status: r.status }; };
        const details = await get('/api/details');
        out.battleTag = details.battleTag || '';
        out.email = details.email || '';
        out.country = (state.accountCompletion && state.accountCompletion.accountCountry) || details.country || '';
        out.games = await get('/api/games-and-subs');
        out.classic = await get('/api/classic-games');
      }
    } catch (e) { out.error = String(e); }
    window.__ddAccount = JSON.stringify(out);
  })();
  return 'started';
})()"""

    class Account(val battleTag: String, val titles: List<BattleNet.Title>)

    /** What was read, when, and under which account ([BattleNetAuth.generation]). */
    private class Read(val at: Long, val account: Account, val generation: Long, val email: String, val country: String) {
        /** Whether the profile (BattleTag, email, country) is on disk; a read answered from the cache tries again until it is. */
        @Volatile var profiled = false
    }

    @Volatile private var cached: Read? = null

    private fun current(context: Context, maxAge: Long): Account? {
        val read = cached?.takeIf { it.generation == BattleNetAuth.generation && System.currentTimeMillis() - it.at < maxAge } ?: return null
        if (!read.profiled) read.profiled = BattleNetAuth.rememberProfile(context, read.generation, read.account.battleTag, read.email, read.country)
        return read.account
    }

    fun owned(context: Context, force: Boolean): List<BattleNet.Title>? {
        if (!BattleNetAuth.signedIn(context)) return null
        if (!force) current(context, KEEP_MS)?.let { return it.titles }
        // A read that fails keeps what was last read for this account; with nothing read yet it is null, so the caller can ask again.
        return account(context, force)?.titles ?: cached?.takeIf { it.generation == BattleNetAuth.generation }?.account?.titles
    }

    private const val FRESH_MS = 30_000L

    /** Reads the account pages; null when they do not answer or the account page is signed out. */
    @Synchronized
    fun account(context: Context, force: Boolean = false): Account? {
        if (!force) current(context, FRESH_MS)?.let { return it }
        val generation = BattleNetAuth.generation
        val body = read(context.applicationContext) ?: return null
        if (generation != BattleNetAuth.generation) return null
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return null
        if (!json.optBoolean("authenticated")) {
            StoresState.logLine("battlenet: the account page is signed out${json.optString("error").takeIf { it.isNotEmpty() }?.let { " ($it)" }.orEmpty()}")
            return null
        }
        val games = json.optJSONObject("games")?.optJSONArray("gameAccounts")
        val classic = json.optJSONObject("classic")
        // A page that answered without its lists (a 503 in their place) is not an empty account: the
        // last good read of the same account stays, and nothing partial is cached.
        val classicList = classic?.optJSONArray("classicGames")
        if (games == null || classicList == null) {
            StoresState.logLine("battlenet: the account pages did not return the game lists; keeping the last read")
            val last = cached?.takeIf { it.generation == generation }?.account
            if (last != null || games == null) return last
            // Only the Classic list is missing and nothing earlier is kept: the games list stands for this call, uncached.
            return Account(json.optString("battleTag"), titles(names(games)))
        }
        val names = names(games) + names(classicList)
        val titles = titles(names)
        val unknown = names.filter { n -> titles.none { matches(it, n) } }.distinct()
        StoresState.logLine("battlenet: ${titles.size} installable game(s) on the account" + if (unknown.isEmpty()) "" else "; also ${unknown.joinToString()}")
        val account = Account(json.optString("battleTag"), titles)
        val read = Read(System.currentTimeMillis(), account, generation, json.optString("email"), json.optString("country"))
        cached = read
        read.profiled = BattleNetAuth.rememberProfile(context, generation, account.battleTag, read.email, read.country)
        return account
    }

    private fun names(list: JSONArray?): List<String> =
        (0 until (list?.length() ?: 0)).mapNotNull { list?.optJSONObject(it)?.optString("localizedGameName")?.takeIf { n -> n.isNotBlank() } }

    /** Names the account pages use that differ from the title's. */
    private val ALIASES = mapOf("pro" to listOf("overwatch"))

    private fun matches(title: BattleNet.Title, name: String): Boolean {
        val have = name.lowercase().replace("®", "").replace("™", "").trim()
        return (listOf(title.name.lowercase()) + ALIASES[title.product].orEmpty()).any { want ->
            have == want || have.startsWith("$want:") || have.startsWith("$want (")
        }
    }

    /** Every game the account can own, whatever the storefront lists: its Classic entitlement is not a storefront card. */
    private val OWNABLE get() = BattleNet.TITLES.distinctBy { it.code }.filter { it.uid != "d3cn" }

    internal fun titles(names: List<String>): List<BattleNet.Title> {
        val owned = OWNABLE.filter { it.product != null }
        // A name that is exactly a title's own belongs to that title alone: "World of Warcraft: Forever"
        // is not also Retail's "World of Warcraft:" prefix match.
        val matched = names.flatMap { name ->
            val exact = owned.filter { exactly(it, name) }
            exact.ifEmpty { owned.filter { matches(it, name) } }
        }.toSet()
        return owned.filter { it in matched }
    }

    private fun exactly(title: BattleNet.Title, name: String): Boolean {
        val have = name.lowercase().replace("®", "").replace("™", "").trim()
        return (listOf(title.name.lowercase()) + ALIASES[title.product].orEmpty()).any { have == it }
    }

    internal fun titles(body: String): List<BattleNet.Title> {
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        return titles(names(json.optJSONArray("gameAccounts")) + names(json.optJSONArray("classicGames")))
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun read(app: Context): String? {
        val main = Handler(Looper.getMainLooper())
        val result = AtomicReference<String?>(null)
        val done = CountDownLatch(1)
        val view = AtomicReference<WebView?>(null)
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        main.post {
            if (cancelled.get()) return@post
            runCatching {
                val web = WebView(app)
                view.set(web)
                web.settings.javaScriptEnabled = true
                web.settings.domStorageEnabled = true
                web.settings.userAgentString = StoreLoginActivity.chromeUserAgent(web.settings.userAgentString)
                android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
                var started = false
                web.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(v: WebView, url: String) {
                        if (cancelled.get()) return
                        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return
                        val path = uri.path.orEmpty()
                        if (path.startsWith("/login") || path.contains("/login/")) {
                            main.postDelayed({ if (!cancelled.get() && !started && v.url == url) { result.set("{\"authenticated\":false}"); done.countDown() } }, 3000)
                            return
                        }
                        if (!onAccountPage(url, root = true) || started) return
                        started = true
                        settle(v, SETTLE_TRIES)
                    }

                    /** Waits for the page to move itself past the bare root, which it does without a page load. */
                    fun settle(v: WebView, left: Int) {
                        if (cancelled.get()) return
                        if (onAccountPage(v.url) || left == 0) v.evaluateJavascript(SCRIPT) { poll(main, v, READ_TRIES, result, done, cancelled) }
                        else main.postDelayed({ settle(v, left - 1) }, READ_EVERY_MS)
                    }
                }
                web.loadUrl(START)
            }.onFailure {
                StoresState.logLine("battlenet: account page not opened (${it.javaClass.simpleName})")
                done.countDown()
            }
        }
        try {
            if (!done.await(WAIT_S, TimeUnit.SECONDS)) StoresState.logLine("battlenet: the account page did not answer in ${WAIT_S}s")
        } finally {
            // Success, timeout or interruption: no queued callback touches the view after this.
            cancelled.set(true)
            main.post { view.getAndSet(null)?.let { it.stopLoading(); it.destroy() } }
        }
        return result.get()
    }

    /** Off screen, the WebView's own post queue never runs, so retries go through the main handler. */
    private fun poll(main: Handler, view: WebView, left: Int, result: AtomicReference<String?>, done: CountDownLatch, cancelled: java.util.concurrent.atomic.AtomicBoolean) {
        if (cancelled.get()) return
        view.evaluateJavascript("window.__ddAccount") { value ->
            if (cancelled.get()) return@evaluateJavascript
            val text = runCatching { JSONArray("[$value]").optString(0) }.getOrNull()
            when {
                !text.isNullOrEmpty() && text != "null" -> { result.set(text); done.countDown() }
                left > 0 -> main.postDelayed({ poll(main, view, left - 1, result, done, cancelled) }, READ_EVERY_MS)
                else -> done.countDown()
            }
        }
    }
}
