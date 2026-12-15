package com.droiddeck.launcher.nexus

import android.content.Context
import android.util.Log
import androidx.compose.runtime.mutableStateOf
import com.droiddeck.launcher.stores.CredentialCipher
import org.json.JSONObject
import java.io.File

/** The user's Nexus Mods API key, kept encrypted on the device, and the account it belongs to. */
object NexusAccount {
    private const val TAG = "NexusAccount"
    internal var keys: CredentialCipher.KeyProvider = CredentialCipher.Keystore

    /** The page where an account holder creates their personal API key. */
    const val KEY_PAGE = "${NexusApi.SITE}/users/myaccount?tab=api"

    /** The signed-in account, or null; read on the main thread, written after each check. */
    val user = mutableStateOf<NexusApi.User?>(null)

    private fun file(context: Context) = File(context.filesDir, "nexus/account.json")

    @Synchronized
    fun key(context: Context): String? {
        val f = file(context)
        if (!f.isFile) return null
        return try {
            val json = JSONObject(f.readText())
            if (user.value == null) json.optJSONObject("user")?.let { u ->
                user.value = NexusApi.User(u.getString("name"), u.optBoolean("premium"), u.optString("avatar").ifEmpty { null })
            }
            CredentialCipher.open(json.getJSONObject("key"), keys)
        } catch (e: Exception) {
            if (CredentialCipher.isPermanent(e)) f.delete()
            Log.w(TAG, "the saved key cannot be read (${e.javaClass.simpleName})")
            null
        }
    }

    /** Checks [key] with Nexus Mods and keeps it; throws when Nexus refuses it. */
    fun signIn(context: Context, key: String): NexusApi.User {
        val value = key.trim()
        val checked = NexusApi.validate(value)
        save(context, value, checked)
        return checked
    }

    /** Rereads the account, so a lapsed premium or a revoked key shows. */
    fun refresh(context: Context) {
        val key = key(context) ?: return
        try {
            save(context, key, NexusApi.validate(key))
        } catch (e: NexusApi.HttpError) {
            if (e.code == 401) signOut(context)
        } catch (e: Exception) {
            Log.w(TAG, "could not check the account: ${e.message}")
        }
    }

    @Synchronized
    fun signOut(context: Context) {
        file(context).delete()
        user.value = null
    }

    @Synchronized
    private fun save(context: Context, key: String, checked: NexusApi.User) {
        val f = file(context)
        f.parentFile?.mkdirs()
        val account = JSONObject().put("key", CredentialCipher.seal(key, keys))
            .put("user", JSONObject().put("name", checked.name).put("premium", checked.premium).put("avatar", checked.avatar ?: ""))
        val tmp = File(f.path + ".tmp")
        tmp.writeText(account.toString())
        tmp.setReadable(false, false); tmp.setReadable(true, true)
        if (!tmp.renameTo(f)) { f.delete(); check(tmp.renameTo(f)) { "Could not save the Nexus Mods key" } }
        user.value = checked
    }
}
