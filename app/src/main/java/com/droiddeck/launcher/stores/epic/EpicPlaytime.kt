package com.droiddeck.launcher.stores.epic

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SteamLocalConfig
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import com.droiddeck.launcher.stores.StoreInstallRoot
import com.droiddeck.launcher.stores.StoreNet
import org.json.JSONArray
import java.io.File

/**
 * Pulls playtime totals from Epic's library service into Steam's per-shortcut "Playtime" minutes,
 * so the Steam library shows the account's totals recorded outside this device too.
 * Read-only towards Epic; uploading this device's sessions is a later step.
 */
object EpicPlaytime {
    private const val TAG = "EpicPlaytime"
    private const val ALL_URL = "https://library-service.live.use1a.on.epicgames.com/library/api/public/playtime/account/%s/all"
    private const val USER_AGENT = "DroidDeck-epic-playtime/0.1"
    private const val TIMEOUT_MS = 3000

    /** Called from a background thread before the Steam session starts. */
    fun pull(context: Context) {
        val app = context.applicationContext
        val account = EpicCredentialStore.load(app)?.accountId?.takeIf { it.isNotEmpty() } ?: return
        val token = EpicCredentialStore.getValidAccessToken(app) ?: return
        val totals = runCatching { totals(token, account) }.onFailure {
            Log.w(TAG, "totals fetch failed: ${it.javaClass.simpleName}")
        }.getOrNull() ?: return
        var written = 0
        for (folder in StoreInstallRoot.gameFolders(app)) {
            val sidecar = StoreGameSidecar.read(folder)?.takeIf { it.store == Store.EPIC } ?: continue
            val minutes = totals[sidecar.id] ?: continue
            val appId = SessionPrefs.addedGameStoredAppId(app, folder.path)?.toInt() ?: continue
            if (merge(SessionPrefs.activeSteamRoot(app), appId, minutes)) written++
        }
        if (written > 0) Log.i(TAG, "merged Epic totals into $written Steam shortcut(s)")
    }

    private fun totals(bearer: String, accountId: String): Map<String, Long> =
        parse(StoreNet.get(ALL_URL.format(accountId), bearer = bearer, userAgent = USER_AGENT, timeoutMs = TIMEOUT_MS).orEmpty())

    internal fun parse(text: String): Map<String, Long> = runCatching {
        val array = JSONArray(text)
        buildMap(array.length()) {
            for (i in 0 until array.length()) {
                val record = array.optJSONObject(i) ?: continue
                val artifact = record.optString("artifactId").takeIf { it.isNotEmpty() } ?: continue
                put(artifact, steamMinutes(record.optLong("totalTime")))
            }
        }
    }.getOrDefault(emptyMap())

    /** Epic counts seconds; Steam's "Playtime" counts minutes. */
    internal fun steamMinutes(totalSeconds: Long): Long = totalSeconds / 60

    /** Raises Steam's value to Epic's total; values below Steam's own wait until uploading exists. */
    private fun merge(steamRoot: File, appId: Int, epicMinutes: Long): Boolean {
        if (epicMinutes <= 0) return false
        val current = SteamLocalConfig.appStats(steamRoot, appId)?.playtimeMinutes ?: 0L
        if (epicMinutes <= current) return false
        val written = SteamLocalConfig.setPlaytime(steamRoot, appId, epicMinutes)
        Log.i(TAG, "playtime merge app $appId: $current -> $epicMinutes min (${if (written) "written" else "write failed"})")
        return written
    }
}
