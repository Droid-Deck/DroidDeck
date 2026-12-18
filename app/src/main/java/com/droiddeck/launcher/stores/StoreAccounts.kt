package com.droiddeck.launcher.stores

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import org.json.JSONObject
import java.io.File

object StoreAccounts {
    private const val TAG = "StoreAccounts"
    private const val FILE = "credentials.json"

    @VisibleForTesting
    @Volatile
    internal var keys: CredentialCipher.KeyProvider = CredentialCipher.Keystore

    @VisibleForTesting
    @Volatile
    internal var keystoreFailed = false

    fun dir(context: Context, store: Store): File = File(File(context.filesDir, "stores"), store.id).apply { mkdirs() }

    fun credentialsFile(context: Context, store: Store): File = File(dir(context, store), FILE)

    private val unavailable = java.util.concurrent.ConcurrentHashMap.newKeySet<Store>()

    @Volatile
    private var unavailableLogged = false

    @Synchronized
    fun read(context: Context, store: Store): JSONObject? {
        val f = credentialsFile(context, store)
        if (!f.isFile) { unavailable.remove(store); return null }
        val text = try { f.readText() } catch (e: Exception) { return markUnavailable(store, e) }
        val json = try { JSONObject(text) } catch (e: Exception) { return unreadable(f, store, e) }
        if (!CredentialCipher.isEnvelope(json)) {
            unavailable.remove(store)
            seal(f, json)?.let { Log.i(TAG, "stores: credentials encrypted ${store.id}") }
            return json
        }
        return try {
            JSONObject(CredentialCipher.open(json, keys)).also { unavailable.remove(store) }
        } catch (e: Exception) {
            if (CredentialCipher.isPermanent(e)) unreadable(f, store, e) else markUnavailable(store, e)
        }
    }

    fun isUnavailable(store: Store): Boolean = store in unavailable

    /**
     * The credentials and whether a null answer means they cannot be read right now (rather than are
     * absent), taken together: no other read can change the status between the two.
     */
    @Synchronized
    fun readWithStatus(context: Context, store: Store): Pair<JSONObject?, Boolean> {
        val json = read(context, store)
        return json to (json == null && isUnavailable(store))
    }

    private fun unreadable(f: File, store: Store, e: Exception): JSONObject? {
        Log.w(TAG, "stores: credentials for ${store.id} cannot be opened (${e.javaClass.simpleName}); signed out")
        f.delete()
        unavailable.remove(store)
        return null
    }

    private fun markUnavailable(store: Store, e: Exception): JSONObject? {
        unavailable.add(store)
        if (!unavailableLogged) {
            unavailableLogged = true
            Log.w(TAG, "stores: credentials unreadable this start (${e.javaClass.simpleName})")
        }
        return null
    }

    @Synchronized
    fun write(context: Context, store: Store, json: JSONObject) {
        unavailable.remove(store)
        val f = credentialsFile(context, store)
        val sealedOnly = store == Store.XBOX || store == Store.ROCKSTAR || store == Store.HUMBLE
        if (seal(f, json, retry = sealedOnly, required = sealedOnly) == null) {
            check(!sealedOnly) { "Android Keystore is unavailable for ${store.label} credentials" }
            put(f, json.toString())
        }
    }

    /** Whether a saved login is still on disk for the store. */
    fun hasSavedLogin(context: Context, store: Store): Boolean = credentialsFile(context, store).exists()

    @Synchronized
    fun clear(context: Context, store: Store) {
        unavailable.remove(store)
        credentialsFile(context, store).delete()
        File(credentialsFile(context, store).path + ".tmp").delete()
    }

    fun encryptAll(context: Context) {
        Store.entries.forEach { store ->
            File(credentialsFile(context, store).path + ".tmp").delete()
            read(context, store)
        }
    }

    sealed class AccountState {
        data class SignedIn(val name: String) : AccountState()
        object Unavailable : AccountState()
        object SignedOut : AccountState()
    }

    @Synchronized
    fun accountState(context: Context, store: Store): AccountState {
        val json = read(context, store) ?: return if (isUnavailable(store)) AccountState.Unavailable else AccountState.SignedOut
        val name = when {
            store == Store.XBOX -> json.optString("username").takeIf { it.isNotBlank() }
            store == Store.BATTLENET || store == Store.STEAM -> json.optString("display_name").takeIf { it.isNotBlank() }
            json.optString("access_token", "").isEmpty() -> null
            else -> json.optString("display_name", "").ifEmpty { json.optString("username", "") }.ifEmpty { store.label }
        }
        return if (name != null) AccountState.SignedIn(name) else AccountState.SignedOut
    }

    fun signedInAs(context: Context, store: Store): String? = when (val state = accountState(context, store)) {
        is AccountState.SignedIn -> state.name
        AccountState.Unavailable -> store.label
        AccountState.SignedOut -> null
    }

    @Synchronized
    fun displayName(context: Context, store: Store): String? {
        if (store != Store.XBOX) return signedInAs(context, store)
        val json = read(context, store) ?: return if (isUnavailable(store)) store.label else null
        val signedIn = json.optString("username").takeIf { it.isNotBlank() } ?: return null
        json.optString("gamertag").takeIf { it.isNotBlank() }?.let { return it }
        return maskEmail(signedIn)
    }

    internal fun maskEmail(name: String): String {
        val at = name.indexOf('@')
        return if (at <= 0) name.take(1) + "•••" else name.take(1) + "•••" + name.substring(at)
    }

    private fun seal(f: File, json: JSONObject, retry: Boolean = false, required: Boolean = false): File? {
        if (keystoreFailed && !retry) return null
        val text = json.toString()
        val envelope = try {
            CredentialCipher.seal(text, keys).also { check(CredentialCipher.open(it, keys) == text) { "check failed" } }
        } catch (e: Exception) {
            keystoreFailed = true
            Log.w(TAG, "stores: keystore unavailable (${e.javaClass.simpleName})")
            return null
        }
        val placed = put(f, envelope.toString())
        check(placed || !required) { "the credentials file could not be replaced" }
        return f
    }

    private fun put(f: File, text: String): Boolean {
        val tmp = File(f.path + ".tmp")
        tmp.writeText(text)
        tmp.setReadable(false, false); tmp.setReadable(true, true)
        tmp.setWritable(false, false); tmp.setWritable(true, true)
        return try {
            replace(tmp, f)
            true
        } catch (e: java.io.IOException) {
            tmp.delete()
            false
        }
    }

    /** One rename(2) over the old file: it is replaced whole or, on failure, left as it was (a non-atomic move deletes it first). */
    @Volatile internal var replace: (File, File) -> Unit = { from, to ->
        java.nio.file.Files.move(from.toPath(), to.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    }
}
