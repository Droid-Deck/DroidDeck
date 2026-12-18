package com.droiddeck.launcher.nexus

import android.content.Context
import android.util.Log
import androidx.compose.runtime.mutableStateOf
import com.droiddeck.launcher.stores.CredentialCipher
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The user's Nexus Mods sign-in, kept encrypted on the device: a personal API key, or the tokens of a sign-in through
 * the site, and the account it belongs to.
 */
object NexusAccount {
    private const val TAG = "NexusAccount"
    internal var keys: CredentialCipher.KeyProvider = CredentialCipher.Keystore

    /** The page where an account holder creates their personal API key. */
    const val KEY_PAGE = "${NexusApi.SITE}/users/myaccount?tab=api"

    /** An access token is renewed this long before it runs out, so a request never carries one that expires on the way. */
    private const val EARLY_MS = 60_000L

    /** The signed-in account, or null; read on the main thread, written after each check. */
    val user = mutableStateOf<NexusApi.User?>(null)

    /** Bumped by every sign-in and sign-out, so a check that started before one cannot undo it. */
    private var generation = 0

    /** Held while an access token is renewed: Nexus may accept each refresh token only once. */
    private val renewing = Any()

    /** The tokens of a sign-in through the site; [expiresAt] in epoch milliseconds. */
    class Tokens(val access: String, val refresh: String?, val expiresAt: Long)

    private sealed class Saved {
        class Key(val key: String) : Saved()
        class OAuth(val tokens: Tokens) : Saved()
    }

    internal var clock: () -> Long = System::currentTimeMillis
    internal var renew: (String) -> Tokens = { NexusOAuth.refresh(it) }
    internal var whoAmI: (String) -> NexusApi.User = NexusApi::userInfo

    private fun file(context: Context) = File(context.filesDir, "nexus/account.json")

    @Synchronized
    private fun read(context: Context): Saved? {
        val f = file(context)
        if (!f.isFile) return null
        return try {
            val json = JSONObject(f.readText())
            val saved = json.optJSONObject("oauth")?.let { sealed ->
                val t = JSONObject(CredentialCipher.open(sealed, keys))
                Saved.OAuth(Tokens(t.getString("access"), t.optString("refresh").ifEmpty { null }, t.getLong("expiresAt")))
            } ?: Saved.Key(CredentialCipher.open(json.getJSONObject("key"), keys))
            if (user.value == null) json.optJSONObject("user")?.let { u ->
                user.value = NexusApi.User(u.getString("name"), u.optBoolean("premium"), u.optString("avatar").ifEmpty { null })
            }
            saved
        } catch (e: Exception) {
            if (CredentialCipher.isPermanent(e)) {
                f.delete()
                user.value = null
            }
            Log.w(TAG, "the saved sign-in cannot be read (${e.javaClass.simpleName})")
            null
        }
    }

    /** Whether a sign-in is saved. Reads no network, so the main thread may ask; it also loads [user]. */
    fun signedIn(context: Context): Boolean = read(context) != null

    /**
     * What to sign requests with, renewing an expired sign-in through the site first; null when signed out. Throws when
     * the renewal fails; a renewal Nexus Mods refuses also signs out.
     */
    fun credential(context: Context): NexusApi.Credential? {
        val (saved, started) = synchronized(this) { (read(context) ?: return null) to generation }
        return when (saved) {
            is Saved.Key -> NexusApi.Credential.Key(saved.key)
            is Saved.OAuth -> NexusApi.Credential.Bearer(
                if (saved.tokens.expiresAt - EARLY_MS > clock()) saved.tokens.access else fresh(context, started).access)
        }
    }

    private fun fresh(context: Context, started: Int): Tokens = synchronized(renewing) {
        // A request keeps the account it started with; one that changed meanwhile is not handed over.
        val current = (synchronized(this) { read(context).takeIf { generation == started } } as? Saved.OAuth)?.tokens
            ?: throw NexusApi.HttpError(401, "signed out")
        // Another request may have renewed it while this one waited for the lock.
        if (current.expiresAt - EARLY_MS > clock()) return current
        val refresh = current.refresh ?: run {
            signOutIf(context, started)
            throw NexusApi.HttpError(401, "the sign-in ran out")
        }
        val renewed = try {
            renew(refresh)
        } catch (e: NexusApi.HttpError) {
            if (e.code == 400 || e.code == 401) signOutIf(context, started)
            throw e
        }
        synchronized(this) {
            if (generation != started) throw NexusApi.HttpError(401, "signed out")
            save(context, oauth(renewed), user.value)
        }
        renewed
    }

    /** Checks [key] with Nexus Mods and keeps it; throws when Nexus refuses it. */
    fun signIn(context: Context, key: String): NexusApi.User {
        val value = key.trim()
        val started = synchronized(this) { ++generation }
        val checked = NexusApi.validate(value)
        synchronized(this) {
            if (generation != started) return@synchronized
            save(context, JSONObject().put("key", CredentialCipher.seal(value, keys)), checked)
            // A renewal that began while the key was being checked must not write the old sign-in back over it.
            generation++
        }
        return checked
    }

    /** Keeps the tokens of a sign-in through the site, for [account]. */
    fun signIn(context: Context, tokens: Tokens, account: NexusApi.User) = synchronized(this) {
        generation++
        save(context, oauth(tokens), account)
    }

    /** Rereads the account, so a lapsed premium or a revoked sign-in shows. */
    fun refresh(context: Context) {
        val (saved, started) = synchronized(this) { (read(context) ?: return) to generation }
        try {
            val checked = when (saved) {
                is Saved.Key -> NexusApi.validate(saved.key)
                is Saved.OAuth -> whoAmI((credential(context) as? NexusApi.Credential.Bearer ?: return).token)
            }
            synchronized(this) {
                if (generation != started) return
                val json = runCatching { JSONObject(file(context).readText()) }.getOrNull() ?: return
                json.remove("user")
                save(context, json, checked)
            }
        } catch (e: NexusApi.HttpError) {
            if (e.code == 401) signOutIf(context, started)
        } catch (e: Exception) {
            Log.w(TAG, "could not check the account: ${e.message}")
        }
    }

    @Synchronized
    fun signOut(context: Context) {
        generation++
        file(context).delete()
        user.value = null
    }

    @Synchronized
    private fun signOutIf(context: Context, started: Int) {
        if (generation == started) signOut(context)
    }

    private fun oauth(tokens: Tokens) = JSONObject().put("oauth", CredentialCipher.seal(
        JSONObject().put("access", tokens.access).put("refresh", tokens.refresh ?: "").put("expiresAt", tokens.expiresAt).toString(), keys))

    /** Writes [credential] (a `key` or `oauth` entry) with [checked] as the account. */
    @Synchronized
    private fun save(context: Context, credential: JSONObject, checked: NexusApi.User?) {
        val f = file(context)
        f.parentFile?.mkdirs()
        if (checked != null) credential.put("user", JSONObject().put("name", checked.name).put("premium", checked.premium).put("avatar", checked.avatar ?: ""))
        val tmp = File(f.path + ".tmp")
        tmp.writeText(credential.toString())
        tmp.setReadable(false, false); tmp.setReadable(true, true)
        Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        if (checked != null) user.value = checked
    }
}
