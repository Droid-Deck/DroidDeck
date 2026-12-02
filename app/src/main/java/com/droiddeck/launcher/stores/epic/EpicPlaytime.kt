package com.droiddeck.launcher.stores.epic

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.droiddeck.launcher.frontend.AddedGames
import com.droiddeck.launcher.session.SessionPhase
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.session.SteamLocalConfig
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import com.droiddeck.launcher.stores.StoreInstallRoot
import com.droiddeck.launcher.stores.StoreNet
import com.droiddeck.launcher.stores.StoreNet.PutResult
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
 * Keeps Epic's playtime and Steam's display in step, all at session end: Steam's own counter says what was played,
 * the difference goes up to Epic, and the server's total comes back down into the shortcut's stats.
 * Nothing here talks to Epic while a session starts.
 */
internal object EpicPlaytime {
    private const val TAG = "EpicPlaytime"
    private const val ALL_URL = "https://library-service.live.use1a.on.epicgames.com/library/api/public/playtime/account/%s/all"
    private const val BULK_URL = "https://library-service.live.use1a.on.epicgames.com/library/api/public/playtime/account/%s/bulk"
    private const val USER_AGENT = "DroidDeck-epic-playtime/0.3"
    private const val TIMEOUT_MS = 3000
    private const val PUT_TIMEOUT_MS = 10_000
    private const val PENDING_PREFIX = "playPending:"
    private val RETIRED_PREFIXES = listOf("playOwner:", "playFileBase:")
    private const val MACHINE_KEY = "playMachine"

    internal class Game(val artifact: String, val appId: Int)

    /** The signed-in account, its Steam config file and each installed Epic game's Steam minutes when the guest started. */
    internal class Start(val account: String, val file: File, val minutes: Map<Game, Long>)

    @Volatile private var start: Start? = null

    /** Reads local files only, so starting a session costs nothing on the network. */
    fun sessionStarted(context: Context) {
        val app = context.applicationContext
        start = runCatching {
            val account = EpicCredentialStore.load(app)?.accountId?.takeIf { it.isNotBlank() } ?: return@runCatching null
            val file = SteamLocalConfig.configFile(SessionPrefs.activeSteamRoot(app))?.canonicalFile ?: return@runCatching null
            val shown = SteamLocalConfig.playtimes(file.readText())
            Start(account, file, installedGames(app).associateWith { (shown[it.appId] ?: 0L).coerceAtLeast(0L) })
        }.getOrNull()
    }

    /** Takes the snapshot of the session that just stopped, so its end worker settles that session and no later one. */
    fun takeStarted(): Start? {
        val taken = start
        start = null
        return taken
    }

    /**
     * Settles one stopped session once Steam has exited. Every Epic game Steam counted up since it started is pushed
     * to Epic, and the server's total, plus whatever is still waiting to go up, is written back for those games only.
     * A session that moved no Epic game makes no request at all.
     */
    @Synchronized
    fun sessionEnded(
        context: Context,
        started: Start?,
        fetch: (String, String) -> String? = ::fetchTotals,
        upload: (String, String, String) -> PutResult = ::uploadSession,
    ) {
        val app = context.applicationContext
        started ?: return
        val prefs = EpicPrefs.get(app)
        if (EpicCredentialStore.load(app)?.accountId != started.account) return
        val now = runCatching { SteamLocalConfig.playtimes(started.file.readText()) }.getOrNull() ?: return
        val played = started.minutes.mapNotNull { (game, was) -> now[game.appId]?.takeIf { it > was }?.let { game to (it - was) } }
        prefs.edit().apply {
            for (key in prefs.all.keys) when {
                RETIRED_PREFIXES.any(key::startsWith) -> remove(key)
                key.startsWith(PENDING_PREFIX) && !key.startsWith(PENDING_PREFIX + started.account + ":") -> remove(key)
            }
        }.apply()
        val pending = pendingMinutes(prefs, started.account).toMutableMap()
        for ((game, gain) in played) pending[game.artifact] = (pending[game.artifact] ?: 0L) + gain
        if (pending.isEmpty()) return
        val editor = prefs.edit()
        for ((artifact, minutes) in pending) editor.putLong(PENDING_PREFIX + started.account + ":" + artifact, minutes)
        editor.apply()
        // Sought only once the minutes are safe: without a token they wait for the next session end.
        val token = EpicCredentialStore.getValidAccessToken(app) ?: return
        var totals = fetch(started.account, token)?.let(::parseMinutes) ?: return
        for (artifact in pending.keys.toList()) {
            val minutes = pending.getValue(artifact)
            val before = totals[artifact] ?: 0L
            val landed = when (upload(started.account, token, payload(prefs, artifact, minutes))) {
                PutResult.ACCEPTED -> { totals[artifact] = before + minutes; true }
                PutResult.REJECTED -> false
                PutResult.UNKNOWN -> {
                    // The request went out but no answer came back, so the server may have counted it. Only a total
                    // that grew by the whole upload says it did; with no second answer there is no telling, so it is
                    // let go rather than counted twice, and the display keeps the last total the server did report.
                    val after = fetch(started.account, token)?.let(::parseMinutes)
                    if (after != null) totals = after
                    after == null || (after[artifact] ?: 0L) - before >= minutes
                }
            }
            if (landed) {
                pending.remove(artifact)
                prefs.edit().remove(PENDING_PREFIX + started.account + ":" + artifact).apply()
            } else {
                Log.w(TAG, "upload app $artifact: $minutes min not confirmed; retries with the next session")
            }
        }
        show(started.file, played.map { it.first }, totals, pending)
    }

    /** Shows the server's total, plus the minutes still waiting to go up, for the games this session played. */
    private fun show(file: File, played: Collection<Game>, totals: Map<String, Long>, pending: Map<String, Long>) {
        synchronized(SessionState.startLock) {
            if (!steamStopped()) return
            val text = runCatching { file.readText() }.getOrNull() ?: return
            val shown = SteamLocalConfig.playtimes(text)
            var updated = text
            for (game in played) {
                val target = maxOf(shown[game.appId] ?: 0L, (totals[game.artifact] ?: 0L) + (pending[game.artifact] ?: 0L))
                if (target != shown[game.appId]) updated = SteamLocalConfig.setPlaytime(updated, game.appId, target) ?: continue
            }
            if (updated != text) SteamLocalConfig.writeConfig(file, text, updated)
        }
    }

    /** Minutes of this account that Epic has not taken yet, by artifact. */
    private fun pendingMinutes(prefs: SharedPreferences, account: String): Map<String, Long> {
        val prefix = PENDING_PREFIX + account + ":"
        return buildMap { for ((key, value) in prefs.all) if (key.startsWith(prefix)) (value as? Long)?.let { put(key.removePrefix(prefix), it) } }
    }

    private fun steamStopped(): Boolean =
        !SessionState.running && (SessionState.phase == SessionPhase.IDLE || SessionState.phase == SessionPhase.FAILED)

    /** Installed Epic games that have a Steam shortcut; one without one has nowhere to show a playtime. */
    private fun installedGames(app: Context): List<Game> = StoreInstallRoot.gameFolders(app).mapNotNull { folder ->
        val sidecar = StoreGameSidecar.read(folder)?.takeIf { it.store == Store.EPIC } ?: return@mapNotNull null
        val appId = SessionPrefs.addedGameStoredAppId(app, folder.path)?.takeIf { AddedGames.inSteam(app, it) }?.toInt() ?: return@mapNotNull null
        Game(sidecar.id, appId)
    }.distinctBy { it.appId }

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

    private fun parseMinutes(text: String): MutableMap<String, Long>? = runCatching {
        val reader = JSONTokener(text)
        val array = reader.nextValue()
        require(array is JSONArray && reader.nextClean() == '\u0000')
        buildMap<String, Long>(array.length()) {
            for (i in 0 until array.length()) {
                val record = array.getJSONObject(i)
                val artifact = record.opt("artifactId") as? String
                val seconds = record.optString("totalTime").toLongOrNull()
                require(!artifact.isNullOrBlank() && seconds != null && seconds >= 0)
                put(artifact, seconds / 60)
            }
        }.toMutableMap()
    }.getOrNull()

    private fun fetchTotals(account: String, token: String): String? =
        StoreNet.get(ALL_URL.format(account), bearer = token, userAgent = USER_AGENT, timeoutMs = TIMEOUT_MS)

    private fun uploadSession(account: String, token: String, payload: String): PutResult =
        StoreNet.putJson(BULK_URL.format(account), payload, bearer = token, userAgent = USER_AGENT, timeoutMs = PUT_TIMEOUT_MS)

    private fun iso(epochMillis: Long): String = ISO.format(Date(epochMillis))

    private val ISO = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
}
