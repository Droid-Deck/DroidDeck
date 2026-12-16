package com.droiddeck.launcher.nexus

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.compose.runtime.mutableStateOf
import com.droiddeck.launcher.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Signing in through the Nexus Mods site: OAuth 2.0 with PKCE. The site sends the browser back to `nxm://oauth/callback`,
 * which Android hands to DroidDeck, and DroidDeck trades the code it carries for tokens.
 */
object NexusOAuth {
    private const val TAG = "NexusOAuth"

    /** The client ID Nexus Mods issues to a registered app. Sign-in through the site stays off without one. */
    internal var client: String = BuildConfig.NEXUS_OAUTH_CLIENT

    val available: Boolean get() = client.isNotEmpty()

    /** Where the site sends the browser back to; Nexus Mods accepts only the addresses registered with [client]. */
    val REDIRECT: String = BuildConfig.NEXUS_OAUTH_REDIRECT
    private const val BASE = "${NexusApi.USERS}/oauth"
    private const val SCOPE = "openid profile email"

    /** How long a request waits for the browser; a callback after that is refused. */
    private const val PENDING_MS = 10 * 60_000L

    sealed class Status {
        object Idle : Status()
        object Waiting : Status()
        class Failed(val message: String) : Status()
    }

    /** Where the sign-in stands, for the account page; the callback arrives on another path than the button. */
    val status = mutableStateOf<Status>(Status.Idle)

    internal var post: (String, Map<String, String>) -> String = NexusApi::postForm
    internal var whoAmI: (String) -> NexusApi.User = NexusApi::userInfo
    internal var clock: () -> Long = System::currentTimeMillis

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The state of the sign-in the user still wants; a cancel or a newer sign-in clears it, and its result is dropped. */
    private var current: String? = null
    private val random = SecureRandom()

    private fun pendingFile(context: Context) = File(context.filesDir, "nexus/oauth-pending.json")

    fun isCallback(uri: Uri): Boolean {
        val redirect = Uri.parse(REDIRECT)
        return uri.scheme == redirect.scheme && uri.host == redirect.host && uri.path.orEmpty().trimEnd('/') == redirect.path.orEmpty().trimEnd('/')
    }

    /**
     * Starts a sign-in and returns the page to open. The PKCE verifier and state are kept on disk, as Android may stop
     * DroidDeck while the user is in the browser.
     */
    @Synchronized
    fun start(context: Context): String {
        val verifier = base64Url(ByteArray(32).also(random::nextBytes))
        val state = base64Url(ByteArray(16).also(random::nextBytes))
        val f = pendingFile(context)
        f.parentFile?.mkdirs()
        f.writeText(JSONObject().put("verifier", verifier).put("state", state).put("at", clock()).toString())
        f.setReadable(false, false); f.setReadable(true, true)
        current = state
        status.value = Status.Waiting
        return authorizeUrl(challenge(verifier), state)
    }

    @Synchronized
    fun cancel(context: Context) {
        pendingFile(context).delete()
        current = null
        status.value = Status.Idle
    }

    internal fun authorizeUrl(challenge: String, state: String): String {
        val query = linkedMapOf(
            "response_type" to "code", "scope" to SCOPE, "code_challenge_method" to "S256", "client_id" to client,
            "redirect_uri" to REDIRECT, "code_challenge" to challenge, "state" to state,
        )
        return "$BASE/authorize?" + query.entries.joinToString("&") { (k, v) -> k + "=" + URLEncoder.encode(v, "UTF-8").replace("+", "%20") }
    }

    /** RFC 7636's S256: the URL-safe Base64 of the verifier's SHA-256, unpadded. */
    internal fun challenge(verifier: String): String =
        base64Url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

    private fun base64Url(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    /** Finishes a sign-in from the browser's callback, off the main thread. */
    fun receive(context: Context, uri: Uri) {
        val app = context.applicationContext
        scope.launch { complete(app, uri) }
    }

    private sealed class Pending {
        class Taken(val verifier: String) : Pending()
        object Other : Pending()
        object Expired : Pending()
        object None : Pending()
    }

    /** Takes the waiting request that [state] answers; a request [state] does not match stays waiting. */
    @Synchronized
    private fun takePending(context: Context, state: String): Pending {
        val f = pendingFile(context)
        val json = runCatching { JSONObject(f.readText()) }.getOrNull() ?: return Pending.None
        if (json.optString("state") != state) return Pending.Other
        f.delete()
        // A request still on disk was not cancelled; after a restart only the disk remembers it was the user's latest.
        current = state
        if (clock() - json.optLong("at") !in 0..PENDING_MS) return Pending.Expired
        return Pending.Taken(json.getString("verifier"))
    }

    internal fun complete(context: Context, uri: Uri) {
        val state = uri.getQueryParameter("state").orEmpty()
        // A callback is honoured only for a request this device started, and only once.
        val verifier = when (val pending = takePending(context, state)) {
            is Pending.Taken -> pending.verifier
            Pending.Other -> {
                Log.w(TAG, "ignored an answer for an earlier sign-in")
                return
            }
            Pending.Expired -> return fail(state, "the sign-in waited too long")
            // Nothing waits after a cancel, or while a repeated callback's sign-in is still being finished.
            Pending.None -> {
                Log.w(TAG, "ignored an answer with no sign-in waiting")
                return
            }
        }
        try {
            uri.getQueryParameter("error")?.let { throw IOException(uri.getQueryParameter("error_description") ?: it) }
            val code = uri.getQueryParameter("code")?.ifEmpty { null } ?: throw IOException("Nexus Mods sent no code")
            val tokens = exchange(code, verifier)
            val account = whoAmI(tokens.access)
            synchronized(this) {
                if (current != state) return
                NexusAccount.signIn(context, tokens, account)
                current = null
                status.value = Status.Idle
            }
        } catch (e: Exception) {
            fail(state, e.message ?: e.javaClass.simpleName)
        }
    }

    /** Shows [message], unless the user cancelled sign-in [state] or started another one meanwhile. */
    @Synchronized
    private fun fail(state: String, message: String) {
        Log.w(TAG, "sign-in failed: $message")
        if (current != state) return
        current = null
        status.value = Status.Failed(message)
    }

    internal fun exchange(code: String, verifier: String): NexusAccount.Tokens = tokens(post("$BASE/token", mapOf(
        "grant_type" to "authorization_code", "client_id" to client, "redirect_uri" to REDIRECT, "code" to code, "code_verifier" to verifier,
    )), null)

    /** Trades [refresh] for new tokens; keeps [refresh] when Nexus does not send a new one. */
    fun refresh(refresh: String): NexusAccount.Tokens = tokens(post("$BASE/token", mapOf(
        "grant_type" to "refresh_token", "client_id" to client, "refresh_token" to refresh,
    )), refresh)

    private fun tokens(text: String, previousRefresh: String?): NexusAccount.Tokens {
        val json = JSONObject(text)
        val access = json.optString("access_token").ifEmpty { null } ?: throw IOException("Nexus Mods sent no access token")
        val lifetime = json.optLong("expires_in", 0L).takeIf { it > 0 } ?: 3600L
        return NexusAccount.Tokens(access, json.optString("refresh_token").ifEmpty { null } ?: previousRefresh, clock() + lifetime * 1000)
    }
}
