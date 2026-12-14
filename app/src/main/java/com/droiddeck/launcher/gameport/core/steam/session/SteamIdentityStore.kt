package com.droiddeck.launcher.gameport.core.steam.session

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/steam/session/SteamIdentityStore.kt

import android.content.Context
import com.droiddeck.launcher.gameport.di.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** Who was last signed in, kept so GamePort can show the library and start games without reaching Steam. */
data class CachedIdentity(val steamId: Long, val displayName: String) {
    /** The account id the library cache is keyed by: the lower 32 bits of the SteamID. */
    val accountId: Long get() = steamId and 0xFFFFFFFFL
}

/** The last signed-in identity. */
@Singleton
class SteamIdentityStore @Inject constructor(
    @ApplicationContext context: Context,
) {
    private val prefs = context.getSharedPreferences("gameport_steam_identity", Context.MODE_PRIVATE)

    fun identity(): CachedIdentity? {
        val steamId = prefs.getLong(KEY_STEAM_ID, 0L).takeIf { it != 0L } ?: return null
        return CachedIdentity(steamId, prefs.getString(KEY_NAME, "").orEmpty())
    }

    fun save(identity: CachedIdentity) {
        prefs.edit().putLong(KEY_STEAM_ID, identity.steamId).putString(KEY_NAME, identity.displayName).apply()
    }

    private companion object {
        const val KEY_STEAM_ID = "steam_id"
        const val KEY_NAME = "display_name"
    }
}
