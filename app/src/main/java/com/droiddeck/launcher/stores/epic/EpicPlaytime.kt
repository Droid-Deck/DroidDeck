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
 * Keeps Epic's playtime and Steam's display in step at session end, and seeds the server total once when an Epic
 * game finishes installing: Steam's own counter says what was played, the difference goes up to Epic, and the
 * server's total comes back down into the shortcut's stats. Nothing here talks to Epic while a session starts.
 */
internal object EpicPlaytime {
    private const val TAG = "EpicPlaytime"
    private const val ALL_URL = "https://library-service.live.use1a.on.epicgames.com/library/api/public/playtime/account/%s/all"
    private const val BULK_URL = "https://library-service.live.use1a.on.epicgames.com/library/api/public/playtime/account/%s/bulk"
    private const val USER_AGENT = "DroidDeck-epic-playtime/0.3"
    private const val TIMEOUT_MS = 3000
    private const val PUT_TIMEOUT_MS = 10_000
    private const val PENDING_PREFIX = "playPending:"
    private const val PENDING_TARGET_PREFIX = "playPendingTarget:"
    private val RETIRED_PREFIXES = listOf("playOwner:", "playFileBase:")
    private const val MACHINE_KEY = "playMachine"

    private data class DisplayGame(val account: String, val file: File, val appId: Int)
    private class DisplayTotal(val artifact: String, val minutes: Long)
    private val waitingToShow = mutableMapOf<DisplayGame, DisplayTotal>()

    internal class Game(val artifact: String, val appId: Int)

    /** The signed-in account, its Steam config file, and each installed Epic game's Steam minutes when the guest
     *  started. A game whose counter could not be read has no entry and is never settled for that session. */
    internal class Start(val account: String, val file: File, val minutes: Map<Game, Long>)

    /** What one stopped session added, frozen before a later session can touch the same file. */
    internal class Gains(val account: String, val file: File, val gains: Map<Game, Long>)

    /** Reads local files only, so starting a session costs nothing on the network. With [includeLaunchListing], a game
     *  the guest's listing hands to Steam for the first time counts too, before it has a shortcut record of its own. */
    fun sessionStarted(context: Context, includeLaunchListing: Boolean = false): Start? {
        val app = context.applicationContext
        return runCatching {
            val account = EpicCredentialStore.load(app)?.accountId?.takeIf { it.isNotBlank() } ?: return@runCatching null
            val file = SteamLocalConfig.configFile(SessionPrefs.activeSteamRoot(app))?.canonicalFile ?: return@runCatching null
            val listed = if (includeLaunchListing) AddedGames.listed(app).orEmpty().mapTo(HashSet()) { it.appId } else emptySet()
            Start(account, file, playable(installedGames(app, listed), SteamLocalConfig.playtimes(file.readText())))
        }.getOrNull()
    }

    /** Only games with no counter yet or a readable one: an unreadable counter says nothing about what was played. */
    private fun playable(games: List<Game>, shown: Map<Int, Long?>): Map<Game, Long> = games.mapNotNull { game ->
        // Absent means never counted, so it starts from zero; present but unreadable is left out of the session.
        (if (game.appId in shown) shown[game.appId] else 0L)?.takeIf { it >= 0L }?.let { game to it }
    }.toMap()

    /** Freezes what the stopped session added from local files only, before a later session can touch the same file. */
    fun sessionStopped(started: Start?): Gains? {
        started ?: return null
        val now = runCatching { SteamLocalConfig.playtimes(started.file.readText()) }.getOrNull() ?: return null
        val played = started.minutes.mapNotNull { (game, was) -> now[game.appId]?.takeIf { it > was }?.let { game to (it - was) } }.toMap()
        return Gains(started.account, started.file, played)
    }

    /**
     * Settles one stopped session once Steam has exited. Every Epic game Steam counted up since it started is pushed
     * to Epic, and the server's total, plus whatever is still waiting to go up, is written back for those games only.
     * A session with no new Epic minutes and nothing waiting to go up makes no request at all.
     */
    @Synchronized
    fun sessionEnded(
        context: Context,
        gains: Gains?,
        fetch: (String, String) -> String? = ::fetchTotals,
        upload: (String, String, String) -> PutResult = ::uploadSession,
    ) {
        val app = context.applicationContext
        try {
            if (gains != null) settle(app, gains, fetch, upload)
        } finally {
            show(app)
        }
    }

    private fun settle(
        app: Context,
        gains: Gains,
        fetch: (String, String) -> String?,
        upload: (String, String, String) -> PutResult,
    ) {
        val played = gains.gains
        val prefs = EpicPrefs.get(app)
        if (EpicCredentialStore.load(app)?.accountId != gains.account) return
        prefs.edit().apply {
            for (key in prefs.all.keys) when {
                RETIRED_PREFIXES.any(key::startsWith) -> remove(key)
                key.startsWith(PENDING_PREFIX) && !key.startsWith(PENDING_PREFIX + gains.account + ":") -> remove(key)
                key.startsWith(PENDING_TARGET_PREFIX) && !key.startsWith(PENDING_TARGET_PREFIX + gains.account + ":") -> remove(key)
            }
        }.apply()
        val pending = pendingMinutes(prefs, gains.account).toMutableMap()
        for ((game, gain) in played) pending[game.artifact] = (pending[game.artifact] ?: 0L) + gain
        if (pending.isEmpty()) return
        val editor = prefs.edit()
        for ((artifact, minutes) in pending) editor.putLong(PENDING_PREFIX + gains.account + ":" + artifact, minutes)
        for (game in played.keys) editor.putString(PENDING_TARGET_PREFIX + gains.account + ":" + game.artifact, "${gains.file.path}\n${game.appId}")
        editor.apply()
        // Sought only once the minutes are safe: without a token they wait for the next session end.
        val token = EpicCredentialStore.getValidAccessToken(app) ?: return
        var totals = fetch(gains.account, token)?.let(::parseMinutes) ?: return
        val retried = ArrayList<Pair<String, DisplayGame>>()
        for (artifact in pending.keys.toList()) {
            val minutes = pending.getValue(artifact)
            val before = totals[artifact] ?: 0L
            val landed = when (upload(gains.account, token, payload(prefs, artifact, minutes))) {
                PutResult.ACCEPTED -> { totals[artifact] = before + minutes; true }
                PutResult.REJECTED -> false
                PutResult.UNKNOWN -> {
                    // The request went out but no answer came back, so the server may have counted it. Only a total
                    // that grew by the whole upload says it did; with no second answer there is no telling, so it is
                    // let go rather than counted twice, and the display keeps the last total the server did report.
                    val after = fetch(gains.account, token)?.let(::parseMinutes)
                    if (after != null) totals = after
                    after == null || (after[artifact] ?: 0L) - before >= minutes
                }
            }
            if (landed) {
                pending.remove(artifact)
                pendingTarget(prefs, gains.account, artifact)?.let { retried += artifact to it }
                prefs.edit()
                    .remove(PENDING_PREFIX + gains.account + ":" + artifact)
                    .remove(PENDING_TARGET_PREFIX + gains.account + ":" + artifact)
                    .apply()
            } else {
                Log.w(TAG, "upload app $artifact: $minutes min not confirmed; retries with the next session")
            }
        }
        fun target(artifact: String) = DisplayTotal(artifact, totals[artifact] ?: 0L)
        waitingToShow.replaceAll { game, old -> if (game.account == gains.account) target(old.artifact) else old }
        for ((artifact, display) in retried) waitingToShow[display] = target(artifact)
        for (game in played.keys) waitingToShow[DisplayGame(gains.account, gains.file, game.appId)] = target(game.artifact)
    }

    /**
     * Seeds Epic's server playtime right after an Epic game finishes installing, when Steam is stopped,
     * localconfig.vdf already exists, and this shortcut has no Playtime counter yet. Best-effort: if anything
     * is missing or Steam is active, skips and lets the first session end catch up.
     */
    @Synchronized
    fun downloaded(
        context: Context,
        folder: File,
        fetch: (String, String) -> String? = ::fetchTotals,
    ) {
        val app = context.applicationContext
        if (!steamStopped()) return
        // The shortcut record is written by the guest only when Steam starts, so a game that has never run
        // there yet has none; the listing gives it one at the next start, which makes the block usable.
        val sidecar = StoreGameSidecar.read(folder)?.takeIf { it.store == Store.EPIC && it.isInstalled } ?: return
        val appId = SessionPrefs.addedGameStoredAppId(app, folder.path)?.toInt() ?: return
        val game = Game(sidecar.id, appId)
        val file = SteamLocalConfig.configFile(SessionPrefs.activeSteamRoot(app))?.canonicalFile ?: return
        if (!file.isFile) return
        val initial = runCatching { SteamLocalConfig.playtimes(file.readText()) }.getOrNull() ?: return
        if (game.appId in initial) return
        val account = EpicCredentialStore.load(app)?.accountId?.takeIf { it.isNotBlank() } ?: return
        val token = EpicCredentialStore.getValidAccessToken(app) ?: return
        val totals = fetch(account, token)?.let(::parseMinutes) ?: return
        editLocalConfig(file) { text, shown ->
            if (activeConfig(app) != file) return@editLocalConfig null
            if (game.appId in shown) return@editLocalConfig null
            if (EpicCredentialStore.load(app)?.accountId != account) return@editLocalConfig null
            val server = totals[game.artifact] ?: return@editLocalConfig null
            val target = server + (pendingMinutes(EpicPrefs.get(app), account)[game.artifact] ?: 0L)
            if (target <= 0L) return@editLocalConfig null
            SteamLocalConfig.setPlaytime(text, game.appId, target)
        }
    }

    private fun show(app: Context) {
        if (waitingToShow.isEmpty() || !steamStopped()) return
        val file = activeConfig(app) ?: return
        val applied = ArrayList<DisplayGame>()
        val saved = editLocalConfig(file) { text, shown ->
            val account = EpicCredentialStore.load(app)?.accountId ?: return@editLocalConfig null
            if (activeConfig(app) != file) return@editLocalConfig null
            val pending = pendingMinutes(EpicPrefs.get(app), account)
            var updated = text
            for ((game, total) in waitingToShow) {
                if (game.account != account || game.file != file) continue
                val was = shown[game.appId] ?: continue
                val target = total.minutes + (pending[total.artifact] ?: 0L)
                if (target > was) updated = SteamLocalConfig.setPlaytime(updated, game.appId, target) ?: continue
                applied += game
            }
            updated
        }
        if (saved) applied.forEach { waitingToShow.remove(it) }
    }

    private fun activeConfig(app: Context): File? =
        SteamLocalConfig.configFile(SessionPrefs.activeSteamRoot(app))?.canonicalFile

    private inline fun editLocalConfig(file: File, update: (String, Map<Int, Long?>) -> String?): Boolean {
        synchronized(SessionState.startLock) {
            if (!steamStopped()) return false
            val text = runCatching { file.readText() }.getOrNull() ?: return false
            val updated = update(text, SteamLocalConfig.playtimes(text)) ?: return false
            return updated == text || SteamLocalConfig.writeConfig(file, text, updated)
        }
    }

    /** Minutes of this account that Epic has not taken yet, by artifact. */
    private fun pendingMinutes(prefs: SharedPreferences, account: String): Map<String, Long> {
        val prefix = PENDING_PREFIX + account + ":"
        return buildMap { for ((key, value) in prefs.all) if (key.startsWith(prefix)) (value as? Long)?.let { put(key.removePrefix(prefix), it) } }
    }

    private fun pendingTarget(prefs: SharedPreferences, account: String, artifact: String): DisplayGame? {
        val raw = prefs.getString(PENDING_TARGET_PREFIX + account + ":" + artifact, null) ?: return null
        val split = raw.lastIndexOf('\n')
        if (split <= 0) return null
        val appId = raw.substring(split + 1).toIntOrNull() ?: return null
        return DisplayGame(account, File(raw.substring(0, split)), appId)
    }

    private fun steamStopped(): Boolean =
        !SessionState.running && (SessionState.phase == SessionPhase.IDLE || SessionState.phase == SessionPhase.FAILED)

    private fun epicGame(app: Context, folder: File): Game? {
        val sidecar = StoreGameSidecar.read(folder)?.takeIf { it.store == Store.EPIC && it.isInstalled } ?: return null
        val appId = SessionPrefs.addedGameStoredAppId(app, folder.path) ?: return null
        return Game(sidecar.id, appId.toInt())
    }

    /** Installed Epic games Steam can show a playtime for: ones it already wrote a shortcut record for, or ones the
     *  listing gives it in this session. A record-less game with no listing entry has nowhere to show a playtime. */
    private fun installedGames(app: Context, listed: Set<Long>): List<Game> =
        StoreInstallRoot.gameFolders(app).mapNotNull { folder ->
            val game = epicGame(app, folder) ?: return@mapNotNull null
            val id = game.appId.toLong() and 0xFFFFFFFFL
            game.takeIf { id in listed || AddedGames.inSteam(app, id) }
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
