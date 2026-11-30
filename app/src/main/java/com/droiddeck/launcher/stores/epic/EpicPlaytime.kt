package com.droiddeck.launcher.stores.epic

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SteamLocalConfig
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import com.droiddeck.launcher.stores.StoreInstallRoot
import com.droiddeck.launcher.stores.StoreNet
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Keeps Steam's per-shortcut "Playtime" minutes aligned with the signed-in Epic account's totals,
 * and pushes this device's newly played minutes back to Epic after a session.
 *
 * The Steam value is a projection of the current Epic account: switching accounts rewrites it
 * outright (zeros included), same-account syncs raise it when the server grew, and the minutes
 * played here are uploaded as one session covering everything since the last successful sync.
 */
object EpicPlaytime {
    private const val TAG = "EpicPlaytime"
    private const val ALL_URL = "https://library-service.live.use1a.on.epicgames.com/library/api/public/playtime/account/%s/all"
    private const val BULK_URL = "https://library-service.live.use1a.on.epicgames.com/library/api/public/playtime/account/%s/bulk"
    private const val USER_AGENT = "DroidDeck-epic-playtime/0.2"
    private const val TIMEOUT_MS = 3000
    private const val PUT_TIMEOUT_MS = 10_000
    private const val ACCOUNT_KEY = "playAccount"
    private const val BASE_PREFIX = "playBase"
    private const val LAST_ARTIFACT_KEY = "playLastArtifact"
    private const val LAST_APP_ID_KEY = "playLastAppId"
    private const val MACHINE_KEY = "playMachine"

    /** Called on a background thread before the Steam session starts; [appName] is the Epic app name of the launching game. */
    @Synchronized
    fun pull(context: Context, appName: String) {
        val sync = open(context) ?: return
        val appId = sync.steamAppId(appName) ?: return
        val epic = steamMinutes(sync.totals()?.get(appName) ?: 0L)
        val current = sync.current(appId)
        val baseKey = baseKey(sync.account, appName)
        val prefs = sync.prefs
        val known = prefs.getString(ACCOUNT_KEY, null)
        val plan = syncPlan(switched = known != null && known != sync.account,
            baseKnown = prefs.contains(baseKey), base = prefs.getLong(baseKey, 0L), current = current, epic = epic)
        var fileValue = current
        if (plan.writeMinutes != null && plan.writeMinutes != current) {
            val written = SteamLocalConfig.setPlaytime(sync.root, appId, plan.writeMinutes)
            if (written) fileValue = plan.writeMinutes!!
            Log.i(TAG, "pull app $appName: $current -> ${plan.writeMinutes} min (${if (written) "written" else "write failed"})")
        }
        val editor = prefs.edit().putString(LAST_ARTIFACT_KEY, appName).putInt(LAST_APP_ID_KEY, appId)
        // The base may only move to a value the file actually holds: when the write failed the
        // account marker and the base stay untouched, so the next launch re-runs this exact plan.
        if (fileValue != current || plan.writeMinutes == null) editor.putString(ACCOUNT_KEY, sync.account).putLong(baseKey, plan.newBase)
        editor.apply()
    }

    /** Called on a background thread after the Steam session ended; uploads what this device played since the last sync. */
    @Synchronized
    fun syncAfterSession(context: Context) {
        val sync = open(context) ?: return
        val prefs = sync.prefs
        val artifact = prefs.getString(LAST_ARTIFACT_KEY, null) ?: return
        val appId = prefs.getInt(LAST_APP_ID_KEY, 0).takeIf { it != 0 } ?: return
        val baseKey = baseKey(sync.account, artifact)
        if (!prefs.contains(baseKey)) return
        val epic = steamMinutes(sync.totals()?.get(artifact) ?: 0L)
        val current = sync.current(appId)
        val plan = endPlan(base = prefs.getLong(baseKey, 0L), current = current, epic = epic)
        var fileValue = current
        var uploadOk = true
        if (plan.writeMinutes != null && plan.writeMinutes != current) {
            val written = SteamLocalConfig.setPlaytime(sync.root, appId, plan.writeMinutes)
            if (written) fileValue = plan.writeMinutes!!
            Log.i(TAG, "end app $artifact: adopt server total ${plan.writeMinutes} min (${if (written) "written" else "write failed"})")
        }
        if (plan.uploadMinutes > 0) {
            val machine = prefs.getString(MACHINE_KEY, null) ?: UUID.randomUUID().toString().also { prefs.edit().putString(MACHINE_KEY, it).apply() }
            val now = System.currentTimeMillis()
            val payload = JSONObject().put("playtimeAddList", JSONArray().put(JSONObject()
                .put("machineId", machine)
                .put("artifactId", artifact)
                .put("startTime", iso(now - plan.uploadMinutes * 60_000L))
                .put("endTime", iso(now))))
            uploadOk = StoreNet.putJson(BULK_URL.format(sync.account), payload.toString(), bearer = sync.token, userAgent = USER_AGENT, timeoutMs = PUT_TIMEOUT_MS) != null
        }
        // The base only moves to a value the file actually holds, so a failed upload retries the exact same minutes.
        prefs.edit().putLong(baseKey, if (uploadOk) fileValue else fileValue - plan.uploadMinutes).apply()
        if (!uploadOk) Log.w(TAG, "upload app $artifact: ${plan.uploadMinutes} min failed; base stays at ${fileValue - plan.uploadMinutes}")
        else if (plan.uploadMinutes > 0) Log.i(TAG, "upload app $artifact: ${plan.uploadMinutes} min ok")
    }

    /** Steam minutes to write after a pull, plus the base to remember.
     *  A first sync for this account + game overwrites outright: history the server does not know
     *  about is deliberately ignored, so it can never leak back in as an upload later. */
    internal fun syncPlan(switched: Boolean, baseKnown: Boolean, base: Long, current: Long, epic: Long): SyncPlan = when {
        switched -> SyncPlan(epic, epic)
        !baseKnown -> SyncPlan(epic, epic)
        epic >= base -> SyncPlan((epic + (current - base).coerceAtLeast(0L)).takeIf { it != current }, epic)
        else -> SyncPlan(null, base)
    }

    /** Server adoption plus the minutes to upload for this device's play since the last sync. */
    internal fun endPlan(base: Long, current: Long, epic: Long): EndPlan {
        val ours = (current - base).coerceAtLeast(0L)
        return EndPlan((epic + ours).takeIf { it != current }, ours)
    }

    internal data class SyncPlan(val writeMinutes: Long?, val newBase: Long)
    internal data class EndPlan(val writeMinutes: Long?, val uploadMinutes: Long)

    /** Epic counts seconds; Steam's "Playtime" counts minutes. */
    internal fun steamMinutes(totalSeconds: Long): Long = totalSeconds / 60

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

    /** The signed-in account, its token, and the active Steam side; null when any of them is missing. */
    private fun open(context: Context): Sync? {
        val app = context.applicationContext
        val account = EpicCredentialStore.load(app)?.accountId?.takeIf { it.isNotEmpty() } ?: return null
        val token = EpicCredentialStore.getValidAccessToken(app) ?: return null
        return Sync(app, account, token, SessionPrefs.activeSteamRoot(app), EpicPrefs.get(app))
    }

    private class Sync(val app: Context, val account: String, val token: String, val root: File, val prefs: SharedPreferences) {
        fun totals(): Map<String, Long>? = StoreNet.get(ALL_URL.format(account), bearer = token, userAgent = USER_AGENT, timeoutMs = TIMEOUT_MS)?.let(::parse)
        fun current(appId: Int): Long = SteamLocalConfig.appStats(root, appId)?.playtimeMinutes ?: 0L

        /** The Steam app id DroidDeck assigned to the game, for an Epic sidecar id. */
        fun steamAppId(appName: String): Int? {
            val folder = StoreInstallRoot.gameFolders(app).firstOrNull { f ->
                StoreGameSidecar.read(f)?.let { it.store == Store.EPIC && it.id == appName } == true
            } ?: return null
            return SessionPrefs.addedGameStoredAppId(app, folder.path)?.toInt()
        }
    }

    private fun iso(epochMillis: Long): String = ISO.format(Date(epochMillis))

    private fun baseKey(account: String, artifact: String) = "$BASE_PREFIX:$account:$artifact"

    private val ISO = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
}
