package com.droiddeck.launcher.stores

import android.content.Context
import android.util.Log
import android.util.AtomicFile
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

    @Synchronized
    fun credentialsFile(context: Context, store: Store): File {
        val current = File(dir(context, store), FILE)
        if (store == Store.STEAM && !current.exists()) {
            val previous = legacySteamCredentials(context)
            if (previous.isFile) runCatching { migrate(previous, current) }
        }
        return current
    }

    private fun legacySteamCredentials(context: Context) = File(File(File(context.filesDir, "stores"), "steam-account"), FILE)

    private fun migrate(previous: File, current: File) {
        val contents = previous.readBytes()
        val atomic = AtomicFile(current)
        val output = atomic.startWrite()
        try {
            output.write(contents)
            atomic.finishWrite(output)
            previous.delete()
        } catch (error: Exception) {
            atomic.failWrite(output)
            throw error
        }
    }

    private val unavailable = java.util.concurrent.ConcurrentHashMap.newKeySet<Store>()
    private val revisions = HashMap<Store, Long>()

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
        val f = credentialsFile(context, store)
        val sealed = seal(f, json, retry = store == Store.XBOX || store == Store.ROCKSTAR)
        if (sealed == null) {
            check(store != Store.XBOX && store != Store.ROCKSTAR &&
                !(store == Store.STEAM && (json.has("steam_login_secure") || json.has("session_id")))) {
                "Android Keystore is unavailable for ${store.label} credentials"
            }
            put(f, json.toString())
        }
        unavailable.remove(store)
        revisions[store] = (revisions[store] ?: 0L) + 1
    }

    @Synchronized
    internal fun writeEncrypted(context: Context, store: Store, json: JSONObject): Boolean {
        val f = credentialsFile(context, store)
        if (seal(f, json) == null) return false
        unavailable.remove(store)
        revisions[store] = (revisions[store] ?: 0L) + 1
        return true
    }

    @Synchronized
    internal fun revision(store: Store): Long = revisions[store] ?: 0L

    @Synchronized
    internal fun ifRevisionUnchanged(store: Store, expected: Long, action: () -> Unit): Boolean {
        if ((revisions[store] ?: 0L) != expected) return false
        action()
        return true
    }

    @Synchronized
    fun updateIf(
        context: Context,
        store: Store,
        matches: (JSONObject) -> Boolean,
        transform: (JSONObject) -> JSONObject,
    ): Boolean {
        val current = read(context, store) ?: return false
        if (!matches(current)) return false
        val updated = transform(current)
        if (store == Store.STEAM &&
            (current.has("steam_login_secure") || current.has("session_id") ||
                updated.has("steam_login_secure") || updated.has("session_id"))) {
            if (!writeEncrypted(context, store, updated)) {
                Log.w(TAG, "stores: skipped Steam account update because secure storage is unavailable")
                return false
            }
        } else {
            write(context, store, updated)
        }
        return true
    }

    @Synchronized
    fun clear(context: Context, store: Store) {
        unavailable.remove(store)
        val current = File(dir(context, store), FILE)
        val files = mutableListOf(current)
        if (store == Store.STEAM) files += legacySteamCredentials(context)
        files.forEach { file ->
            file.delete()
            File(file.path + ".tmp").delete()
            File(file.path + ".bak").delete()
            File(file.path + ".new").delete()
        }
        revisions[store] = (revisions[store] ?: 0L) + 1
    }

    @Synchronized
    fun encryptAll(context: Context) {
        Store.entries.forEach { store ->
            File(credentialsFile(context, store).path + ".tmp").delete()
            read(context, store)
        }
    }

    fun signedInAs(context: Context, store: Store): String? {
        val json = read(context, store) ?: return if (isUnavailable(store)) store.label else null
        if (store == Store.STEAM) return json.optString("steam_id").takeIf { it.isNotBlank() }?.let { json.optString("display_name").ifBlank { "Steam $it" } }
        if (store == Store.XBOX) return json.optString("username").takeIf { it.isNotBlank() }
        if (store == Store.BATTLENET || store == Store.STEAM) return json.optString("display_name").takeIf { it.isNotBlank() }
        if (json.optString("access_token", "").isEmpty()) return null
        return json.optString("display_name", "").ifEmpty { json.optString("username", "") }.ifEmpty { store.label }
    }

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

    private fun seal(f: File, json: JSONObject, retry: Boolean = false): File? {
        if (keystoreFailed && !retry) return null
        val text = json.toString()
        val envelope = try {
            CredentialCipher.seal(text, keys).also { check(CredentialCipher.open(it, keys) == text) { "check failed" } }
        } catch (e: Exception) {
            keystoreFailed = true
            Log.w(TAG, "stores: keystore unavailable (${e.javaClass.simpleName})")
            return null
        }
        put(f, envelope.toString())
        return f
    }

    private fun put(f: File, text: String) {
        val tmp = File(f.path + ".tmp")
        tmp.writeText(text)
        tmp.setReadable(false, false); tmp.setReadable(true, true)
        tmp.setWritable(false, false); tmp.setWritable(true, true)
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
    }
}
