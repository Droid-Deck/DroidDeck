package com.droiddeck.launcher.gameport

import android.content.Context
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.gameport.core.steam.session.KeystoreTokenStore
import com.droiddeck.launcher.gameport.core.steam.session.StoredCredentials
import com.droiddeck.launcher.gameport.core.steam.session.TokenStore
import com.droiddeck.launcher.stores.StoresNative
import com.droiddeck.launcher.stores.steam.SteamClient
import com.droiddeck.launcher.stores.steam.SteamNative
import org.json.JSONArray
import org.json.JSONObject

// The login GamePort's Steam session uses: the one the player made inside GamePort's own sign-in, else the login the Steam
// client in DroidDeck saved ("Remember me"). The client's token is read for each sign-in and kept only in memory.
internal class ClientLoginTokenStore(private val context: Context, private val own: KeystoreTokenStore) : TokenStore {
    override fun load(): StoredCredentials? = own.load() ?: clientLogin()

    override fun save(credentials: StoredCredentials) = own.save(credentials)

    override fun clear() = own.clear()

    private fun clientLogin(): StoredCredentials? {
        if (!StoresNative.ensureLoaded()) return null
        val roots = JSONArray()
            .put(SessionPrefs.steamRoot(context, "arm64").absolutePath)
            .put(SessionPrefs.steamRoot(context, SteamClient.X86_64).absolutePath)
        val registry = SteamClient.registry(context).absolutePath
        val answer = runCatching { JSONObject(SteamNative.nativeSavedLogin(roots.toString(), registry)) }.getOrNull() ?: return null
        if (!answer.optBoolean("ok")) return null
        val account = answer.optString("account")
        val token = answer.optString("token")
        return if (account.isEmpty() || token.isEmpty()) null else StoredCredentials(account, token)
    }
}
