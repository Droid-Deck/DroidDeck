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
import org.json.JSONTokener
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
internal object EpicPlaytime {
    private const val TAG = "EpicPlaytime"
    private const val ALL_URL = "https://library-service.live.use1a.on.epicgames.com/library/api/public/playtime/account/%s/all"
    private const val BULK_URL = "https://library-service.live.use1a.on.epicgames.com/library/api/public/playtime/account/%s/bulk"
    private const val USER_AGENT = "DroidDeck-epic-playtime/0.2"
    private const val TIMEOUT_MS = 3000
    private const val PUT_TIMEOUT_MS = 10_000
    private const val OWNER_PREFIX = "playOwner:"
    private const val BASE_PREFIX = "playFileBase:"
    private const val LAST_ARTIFACT_KEY = "playLastArtifact"
    private const val LAST_APP_ID_KEY = "playLastAppId"
    private const val LAST_SCOPE_KEY = "playLastScope"
    private const val MACHINE_KEY = "playMachine"

    /** Called on a background thread before the Steam session starts; [appName] is the Epic app name of the launching game.
     *  Skipped while a Steam session is up: Steam keeps the file in memory and would overwrite the edit on exit. */
    @Synchronized
    fun pull(context: Context, appName: String, fetch: (String, String) -> String? = ::fetchTotals) {
        if (com.droiddeck.launcher.session.SessionState.phase != com.droiddeck.launcher.session.SessionPhase.IDLE) return
        val sync = open(context) ?: return
        val appId = sync.steamAppId(appName) ?: return
        val key = sync.shortcutKey(appName, appId)
        val prefs = sync.prefs
        val base = sync.baseMinutes(key)
        val editor = prefs.edit().putString(LAST_ARTIFACT_KEY, appName).putInt(LAST_APP_ID_KEY, appId)
            .putString(LAST_SCOPE_KEY, sync.accountFileKey)
        // Play under a different account can advance the old Steam value even if the pull fails.
        if (base == null) editor.remove(OWNER_PREFIX + key).remove(BASE_PREFIX + key)
        editor.apply()

        val epic = sync.totalMinutes(appName, fetch) ?: return
        val current = sync.current(appId) ?: return
        val plan = syncPlan(base, current, epic)
        if (plan.writeMinutes != null) {
            val written = SteamLocalConfig.writePlaytime(sync.file, appId, plan.writeMinutes)
            Log.i(TAG, "pull app $appName: $current -> ${plan.writeMinutes} min (${if (written) "written" else "write failed"})")
            if (!written) return
        }
        prefs.edit().putString(OWNER_PREFIX + key, sync.account).putLong(BASE_PREFIX + key, plan.newBase).apply()
    }

    /** Called on a background thread after the Steam session ended; uploads what this device played since the last sync. */
    @Synchronized
    fun syncAfterSession(
        context: Context,
        fetch: (String, String) -> String? = ::fetchTotals,
        upload: (String, String, String) -> Boolean = ::uploadSession,
    ) {
        val sync = open(context) ?: return
        val prefs = sync.prefs
        if (prefs.getString(LAST_SCOPE_KEY, null) != sync.accountFileKey) return
        val artifact = prefs.getString(LAST_ARTIFACT_KEY, null) ?: return
        val appId = prefs.getInt(LAST_APP_ID_KEY, 0).takeIf { it != 0 } ?: return
        val key = sync.shortcutKey(artifact, appId)
        val base = sync.baseMinutes(key) ?: return
        val epic = sync.totalMinutes(artifact, fetch) ?: return
        val current = sync.current(appId) ?: return
        val plan = endPlan(base, current, epic)
        var fileValue = current
        var uploadOk = true
        if (plan.writeMinutes != null) {
            val written = SteamLocalConfig.writePlaytime(sync.file, appId, plan.writeMinutes)
            if (written) fileValue = plan.writeMinutes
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
            uploadOk = upload(sync.account, sync.token, payload.toString())
        }
        // The base only moves to a value the file actually holds, so a failed upload retries the exact same minutes.
        prefs.edit().putLong(BASE_PREFIX + key, if (uploadOk) fileValue else fileValue - plan.uploadMinutes).apply()
        if (!uploadOk) Log.w(TAG, "upload app $artifact: ${plan.uploadMinutes} min failed; base stays at ${fileValue - plan.uploadMinutes}")
        else if (plan.uploadMinutes > 0) Log.i(TAG, "upload app $artifact: ${plan.uploadMinutes} min ok")
    }

    internal fun syncPlan(base: Long?, current: Long, epic: Long): SyncPlan = when {
        base == null -> SyncPlan(epic.takeIf { it != current }, epic)
        epic >= base -> SyncPlan((epic + (current - base).coerceAtLeast(0L)).takeIf { it != current }, epic)
        else -> SyncPlan(null, base)
    }

    /** Server adoption plus the minutes to upload for this device's play since the last sync. */
    internal fun endPlan(base: Long, current: Long, epic: Long): EndPlan {
        val ours = (current - base).coerceAtLeast(0L)
        return EndPlan((maxOf(base, epic) + ours).takeIf { it != current }, ours)
    }

    internal data class SyncPlan(val writeMinutes: Long?, val newBase: Long)
    internal data class EndPlan(val writeMinutes: Long?, val uploadMinutes: Long)

    /** Epic counts seconds; Steam's "Playtime" counts minutes. */
    internal fun steamMinutes(totalSeconds: Long): Long = totalSeconds / 60

    internal fun parseMinutes(text: String): Map<String, Long>? = runCatching {
        val reader = JSONTokener(text)
        val array = reader.nextValue()
        require(array is JSONArray && reader.nextClean() == '\u0000')
        buildMap(array.length()) {
            for (i in 0 until array.length()) {
                val record = array.getJSONObject(i)
                val artifact = record.opt("artifactId") as? String
                val seconds = record.optString("totalTime").toLongOrNull()
                require(!artifact.isNullOrBlank() && seconds != null && seconds >= 0)
                put(artifact, steamMinutes(seconds))
            }
        }
    }.getOrNull()

    /** The signed-in account, its token, and the active Steam side; null when any of them is missing. */
    private fun open(context: Context): Sync? {
        val app = context.applicationContext
        val token = EpicCredentialStore.getValidAccessToken(app) ?: return null
        val credentials = EpicCredentialStore.load(app)?.takeIf { it.accessToken == token && it.accountId.isNotBlank() } ?: return null
        val file = SteamLocalConfig.configFile(SessionPrefs.activeSteamRoot(app)) ?: return null
        val canonicalFile = runCatching { file.canonicalFile }.getOrNull() ?: return null
        return Sync(app, credentials.accountId, token, canonicalFile, EpicPrefs.get(app))
    }

    private class Sync(val app: Context, val account: String, val token: String, val file: File, val prefs: SharedPreferences) {
        val accountFileKey = "$account:${file.path}"

        fun shortcutKey(artifact: String, appId: Int): String = "${file.path}:$appId:$artifact"

        fun baseMinutes(key: String): Long? = prefs.getLong(BASE_PREFIX + key, -1L)
            .takeIf { it >= 0 && prefs.getString(OWNER_PREFIX + key, null) == account }

        fun totalMinutes(artifact: String, fetch: (String, String) -> String?): Long? =
            fetch(account, token)?.let(::parseMinutes)?.let { it[artifact] ?: 0L }

        fun current(appId: Int): Long? = runCatching { file.readText() }.getOrNull()?.let {
            SteamLocalConfig.appStats(it, appId)?.playtimeMinutes ?: 0L
        }

        /** The Steam app id DroidDeck assigned to the game, for an Epic sidecar id. */
        fun steamAppId(appName: String): Int? {
            val folder = StoreInstallRoot.gameFolders(app).firstOrNull { f ->
                StoreGameSidecar.read(f)?.let { it.store == Store.EPIC && it.id == appName } == true
            } ?: return null
            return SessionPrefs.addedGameStoredAppId(app, folder.path)?.toInt()
        }
    }

    private fun fetchTotals(account: String, token: String): String? =
        StoreNet.get(ALL_URL.format(account), bearer = token, userAgent = USER_AGENT, timeoutMs = TIMEOUT_MS)

    private fun uploadSession(account: String, token: String, payload: String): Boolean =
        StoreNet.putJson(BULK_URL.format(account), payload, bearer = token, userAgent = USER_AGENT, timeoutMs = PUT_TIMEOUT_MS) != null

    private fun iso(epochMillis: Long): String = ISO.format(Date(epochMillis))

    private val ISO = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
}
