package com.droiddeck.launcher.stores.epic

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.droiddeck.launcher.session.SessionPhase
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SessionState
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

    @Synchronized
    fun pull(context: Context, appName: String, fetch: (String, String) -> String? = ::fetchTotals) {
        if (!steamStopped()) return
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
        if (base != null && epic < base) return
        synchronized(SessionState.startLock) {
            if (!steamStopped()) return
            val text = sync.readConfig() ?: return
            val current = playtime(text, appId)
            val target = epic + (base?.let { (current - it).coerceAtLeast(0L) } ?: 0L)
            if (sync.writeMinutes(text, appId, current, target) != target) return
            prefs.edit().putString(OWNER_PREFIX + key, sync.account).putLong(BASE_PREFIX + key, epic).apply()
        }
    }

    @Synchronized
    fun syncAfterSession(
        context: Context,
        fetch: (String, String) -> String? = ::fetchTotals,
        upload: (String, String, String) -> Boolean = ::uploadSession,
    ) {
        if (!steamStopped()) return
        val sync = open(context) ?: return
        val prefs = sync.prefs
        if (prefs.getString(LAST_SCOPE_KEY, null) != sync.accountFileKey) return
        val artifact = prefs.getString(LAST_ARTIFACT_KEY, null) ?: return
        val appId = prefs.getInt(LAST_APP_ID_KEY, 0).takeIf { it != 0 } ?: return
        val key = sync.shortcutKey(artifact, appId)
        val base = sync.baseMinutes(key) ?: return
        val epic = sync.totalMinutes(artifact, fetch) ?: return
        val minutesPlayed: Long
        val fileValue = synchronized(SessionState.startLock) {
            if (!steamStopped()) return
            val text = sync.readConfig() ?: return
            val current = playtime(text, appId)
            minutesPlayed = (current - base).coerceAtLeast(0L)
            sync.writeMinutes(text, appId, current, maxOf(base, epic) + minutesPlayed)
        }
        val uploaded = minutesPlayed == 0L || upload(sync.account, sync.token, payload(prefs, artifact, minutesPlayed))
        val newBase = if (uploaded) fileValue else fileValue - minutesPlayed
        prefs.edit().putLong(BASE_PREFIX + key, newBase).apply()
        if (minutesPlayed > 0L) {
            Log.i(TAG, "upload app $artifact: $minutesPlayed min (${if (uploaded) "ok" else "failed"})")
        }
    }

    private fun payload(prefs: SharedPreferences, artifact: String, minutes: Long): String {
        val machine = prefs.getString(MACHINE_KEY, null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString(MACHINE_KEY, it).apply()
        }
        val now = System.currentTimeMillis()
        val session = JSONObject()
            .put("machineId", machine)
            .put("artifactId", artifact)
            .put("startTime", iso(now - minutes * 60_000L))
            .put("endTime", iso(now))
        return JSONObject().put("playtimeAddList", JSONArray().put(session)).toString()
    }

    private fun steamStopped(): Boolean =
        !SessionState.running && (SessionState.phase == SessionPhase.IDLE || SessionState.phase == SessionPhase.FAILED)

    private fun playtime(text: String, appId: Int): Long = SteamLocalConfig.appStats(text, appId)?.playtimeMinutes ?: 0L

    private fun parseMinutes(text: String, appName: String): Long? = runCatching {
        val reader = JSONTokener(text)
        val array = reader.nextValue()
        require(array is JSONArray && reader.nextClean() == '\u0000')
        var minutes = 0L
        for (i in 0 until array.length()) {
            val record = array.getJSONObject(i)
            val artifact = record.opt("artifactId") as? String
            val seconds = record.optString("totalTime").toLongOrNull()
            require(!artifact.isNullOrBlank() && seconds != null && seconds >= 0)
            if (artifact == appName) minutes = seconds / 60
        }
        minutes
    }.getOrNull()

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
            fetch(account, token)?.let { parseMinutes(it, artifact) }

        fun readConfig(): String? = runCatching { file.readText() }.getOrNull()

        fun writeMinutes(text: String, appId: Int, current: Long, target: Long): Long {
            if (current == target) return current
            val updated = SteamLocalConfig.setPlaytime(text, appId, target) ?: return current
            return if (SteamLocalConfig.writeConfig(file, text, updated)) target else current
        }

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
        StoreNet.putJson(BULK_URL.format(account), payload, bearer = token, userAgent = USER_AGENT, timeoutMs = PUT_TIMEOUT_MS)

    private fun iso(epochMillis: Long): String = ISO.format(Date(epochMillis))

    private val ISO = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
}
