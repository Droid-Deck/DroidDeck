package com.droiddeck.launcher.stores.epic

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.droiddeck.launcher.frontend.AddedGames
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

    /** Called on a background thread before the Steam session starts; [appName] is the Epic app name of the launching game. */
    @Synchronized
    fun pull(context: Context, appName: String) {
        val app = context.applicationContext
        val account = EpicCredentialStore.load(app)?.accountId?.takeIf { it.isNotEmpty() } ?: return
        val token = EpicCredentialStore.getValidAccessToken(app) ?: return
        val root = SessionPrefs.activeSteamRoot(app)
        val dirKey = steamDirKey(root) ?: return
        val appId = steamAppId(app, appName) ?: return
        val totals = fetchTotals(token, account) ?: return
        val epic = steamMinutes(totals[appName] ?: 0L)
        val current = SteamLocalConfig.appStats(root, appId)?.playtimeMinutes ?: 0L

        val prefs = EpicPrefs.get(app)
        val baseKey = baseKey(dirKey, account, appName)
        val plan = syncPlan(switched = knownAccount(prefs, dirKey) != null && knownAccount(prefs, dirKey) != account,
            baseKnown = prefs.contains(baseKey), base = prefs.getLong(baseKey, 0L), current = current, epic = epic)
        val needWrite = plan.writeMinutes != null && plan.writeMinutes != current
        var writeOk = !needWrite
        if (needWrite) {
            writeOk = SteamLocalConfig.setPlaytime(root, appId, plan.writeMinutes)
            Log.i(TAG, "pull app $appName: $current -> ${plan.writeMinutes} min (${if (writeOk) "written" else "write failed"})")
        }
        val editor = prefs.edit()
            .putString(lastArtifactKey(dirKey), appName)
            .putInt(lastAppIdKey(dirKey), appId)
        // The base may only move to a value the file actually holds: when the write failed the
        // account marker and the base stay untouched, so the next launch re-runs this exact plan.
        if (writeOk) editor.putString(accountKey(dirKey), account).putLong(baseKey, plan.newBase)
        editor.apply()
    }

    /** Called on a background thread after the Steam session ended; uploads what this device played since the last sync. */
    @Synchronized
    fun syncAfterSession(context: Context) {
        val app = context.applicationContext
        val account = EpicCredentialStore.load(app)?.accountId?.takeIf { it.isNotEmpty() } ?: return
        val token = EpicCredentialStore.getValidAccessToken(app) ?: return
        val root = SessionPrefs.activeSteamRoot(app)
        val dirKey = steamDirKey(root) ?: return
        val prefs = EpicPrefs.get(app)
        val artifact = prefs.getString(lastArtifactKey(dirKey), null) ?: return
        val appId = prefs.getInt(lastAppIdKey(dirKey), 0).takeIf { it != 0 } ?: return
        val baseKey = baseKey(dirKey, account, artifact)
        if (!prefs.contains(baseKey)) return
        val totals = fetchTotals(token, account) ?: return
        val epic = steamMinutes(totals[artifact] ?: 0L)
        val current = SteamLocalConfig.appStats(root, appId)?.playtimeMinutes ?: 0L
        val plan = endPlan(baseKnown = true, base = prefs.getLong(baseKey, 0L), current = current, epic = epic)
        val needWrite = plan.writeMinutes != null && plan.writeMinutes != current
        var fileValue = current
        var writeOk = !needWrite
        if (needWrite) {
            writeOk = SteamLocalConfig.setPlaytime(root, appId, plan.writeMinutes)
            if (writeOk) fileValue = plan.writeMinutes!!
            Log.i(TAG, "end app $artifact: adopt server total ${plan.writeMinutes} min (${if (writeOk) "written" else "write failed"})")
        }
        if (plan.uploadMinutes <= 0) {
            // the file may have been restored from the server's total; remember that level
            if (writeOk) prefs.edit().putLong(baseKey, fileValue).apply()
            return
        }
        val machine = prefs.getString(MACHINE_KEY, null) ?: UUID.randomUUID().toString().also { prefs.edit().putString(MACHINE_KEY, it).apply() }
        val now = System.currentTimeMillis()
        val payload = JSONObject().put("playtimeAddList", JSONArray().put(JSONObject()
            .put("machineId", machine)
            .put("artifactId", artifact)
            .put("startTime", iso(now - plan.uploadMinutes * 60_000L))
            .put("endTime", iso(now))))
        val answer = StoreNet.putJson(BULK_URL.format(account), payload.toString(), bearer = token, userAgent = USER_AGENT, timeoutMs = PUT_TIMEOUT_MS)
        // The base only moves to a value the file actually holds, so a failed upload retries the
        // exact same minutes and a failed adoption leaves the previous base untouched.
        val nextBase = when {
            answer != null -> fileValue
            writeOk -> fileValue - plan.uploadMinutes
            else -> prefs.getLong(baseKey, 0L)
        }
        prefs.edit().putLong(baseKey, nextBase).apply()
        if (answer == null) Log.w(TAG, "upload app $artifact: ${plan.uploadMinutes} min failed; base stays at $nextBase")
        else Log.i(TAG, "upload app $artifact: ${plan.uploadMinutes} min ok")
    }

    /** Steam minutes to write after a pull, plus the base to remember.
     *  A first sync for this account + game overwrites outright: history that the server does not
     *  know about is deliberately ignored, so it can never leak back in as an upload later. */
    internal fun syncPlan(switched: Boolean, baseKnown: Boolean, base: Long, current: Long, epic: Long): SyncPlan = when {
        switched -> SyncPlan(epic, epic)
        !baseKnown -> SyncPlan(epic, epic)
        epic >= base -> SyncPlan((epic + (current - base).coerceAtLeast(0L)).takeIf { it != current }, epic)
        else -> SyncPlan(null, base)
    }

    /** Server adoption, plus the minutes to upload for this device's play since the last sync. */
    internal fun endPlan(baseKnown: Boolean, base: Long, current: Long, epic: Long): EndPlan = when {
        !baseKnown -> EndPlan(if (epic > current) epic else null, epic, 0L)
        epic >= base -> {
            val target = epic + (current - base).coerceAtLeast(0L)
            EndPlan(target.takeIf { it != current }, epic, (current - base).coerceAtLeast(0L))
        }
        else -> EndPlan(null, base, (current - base).coerceAtLeast(0L))
    }

    internal data class SyncPlan(val writeMinutes: Long?, val newBase: Long)
    internal data class EndPlan(val writeMinutes: Long?, val newBase: Long, val uploadMinutes: Long)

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

    private fun fetchTotals(bearer: String, accountId: String): Map<String, Long>? =
        StoreNet.get(ALL_URL.format(accountId), bearer = bearer, userAgent = USER_AGENT, timeoutMs = TIMEOUT_MS)?.let(::parse)

    private fun steamAppId(app: Context, appName: String): Int? {
        val folder = StoreInstallRoot.gameFolders(app).firstOrNull { f ->
            StoreGameSidecar.read(f)?.let { it.store == Store.EPIC && it.id == appName } == true
        } ?: return null
        return SessionPrefs.addedGameStoredAppId(app, folder.path)?.toInt()
    }

    /** The userdata directory of the active Steam account, so the sync marker follows Steam account switches too. */
    private fun steamDirKey(root: File): String? = AddedGames.accountConfig(root)?.parentFile?.name

    private fun knownAccount(prefs: SharedPreferences, dirKey: String): String? = prefs.getString(accountKey(dirKey), null)

    private fun iso(epochMillis: Long): String = ISO.format(Date(epochMillis))

    private fun accountKey(dirKey: String) = "playAccount:$dirKey"
    private fun baseKey(dirKey: String, account: String, artifact: String) = "playBase:$dirKey:$account:$artifact"
    private fun lastArtifactKey(dirKey: String) = "playLastArtifact:$dirKey"
    private fun lastAppIdKey(dirKey: String) = "playLastAppId:$dirKey"

    private val ISO = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }

    private const val MACHINE_KEY = "playMachine"
}
