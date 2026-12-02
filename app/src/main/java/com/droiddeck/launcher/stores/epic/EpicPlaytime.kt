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
    private const val MACHINE_KEY = "playMachine"

    /** Refreshes every installed Epic game's Steam playtime from the server: one request, one read, one write. */
    @Synchronized
    fun pull(context: Context, fetch: (String, String) -> String? = ::fetchTotals) {
        if (!steamStopped()) return
        val sync = open(context) ?: return
        val games = sync.installedGames()
        if (games.isEmpty()) return
        // A record this account does not own is void, and has to go before anything can fail: play under
        // another account can have advanced the old Steam value, so its base must never authorize an upload.
        sync.prefs.edit().apply {
            for (game in games) if (sync.baseMinutes(game) == null) remove(OWNER_PREFIX + sync.shortcutKey(game)).remove(BASE_PREFIX + sync.shortcutKey(game))
        }.apply()
        val totals = sync.totals(fetch) ?: return
        synchronized(SessionState.startLock) {
            if (!steamStopped()) return
            var text = sync.readConfig() ?: return
            val after = mutableListOf<Pair<Game, Long>>()
            for (game in games) {
                val base = sync.baseMinutes(game)
                val epic = totals[game.artifact] ?: 0L
                // Play under a different account can advance the old Steam value even if this pull fails.
                if (base != null && epic < base) continue
                val current = playtime(text, game.appId)
                val target = epic + (base?.let { (current - it).coerceAtLeast(0L) } ?: 0L)
                if (current != target) text = SteamLocalConfig.setPlaytime(text, game.appId, target) ?: continue
                after += game to epic
            }
            if (!sync.writeConfig(text)) return
            val editor = sync.prefs.edit()
            for ((game, epic) in after) sync.markOwned(editor, game, epic)
            editor.apply()
        }
    }

    /** Uploads what each installed Epic game gained since its last sync; games that gained nothing send no request. */
    @Synchronized
    fun syncAfterSession(
        context: Context,
        fetch: (String, String) -> String? = ::fetchTotals,
        upload: (String, String, String) -> Boolean = ::uploadSession,
    ) {
        if (!steamStopped()) return
        val sync = open(context) ?: return
        val games = sync.installedGames()
        if (games.isEmpty()) return
        val totals = sync.totals(fetch) ?: return
        // per game: the file value once the server's total (or the local value when it is ahead) is in place
        val settled = mutableListOf<Pair<Game, Long>>()
        val uploads = mutableListOf<Triple<Game, Long, Long>>()   // game, server total, minutes the server lacks
        synchronized(SessionState.startLock) {
            if (!steamStopped()) return
            var text = sync.readConfig() ?: return
            for (game in games) {
                val base = sync.baseMinutes(game) ?: continue
                val epic = totals[game.artifact] ?: 0L
                val current = playtime(text, game.appId)
                // What the server lacks: everything above the higher of the last aligned value and the
                // server total. A timed-out upload that the server did process therefore never resends.
                val ours = (current - maxOf(base, epic)).coerceAtLeast(0L)
                val target = maxOf(current, epic)
                if (target != current) text = SteamLocalConfig.setPlaytime(text, game.appId, target) ?: continue
                settled += game to target
                if (ours > 0L) uploads += Triple(game, epic, ours)
            }
            if (!sync.writeConfig(text)) return
            val editor = sync.prefs.edit()
            // The base lands on the file's value once the server has everything; a game with unuploaded
            // minutes keeps its base on the server total, so the retry sends exactly what is missing.
            for ((game, target) in settled) {
                val ours = uploads.lastOrNull { it.first == game }?.third ?: 0L
                sync.markOwned(editor, game, target - ours)
            }
            editor.apply()
        }
        for ((game, epic, ours) in uploads) {
            val uploaded = upload(sync.account, sync.token, payload(sync.prefs, game.artifact, ours))
            if (uploaded) {
                sync.prefs.edit().putLong(BASE_PREFIX + sync.shortcutKey(game), epic + ours).apply()
                Log.i(TAG, "upload app ${game.artifact}: $ours min ok")
            } else {
                Log.w(TAG, "upload app ${game.artifact}: $ours min failed; retries with the next session")
            }
        }
    }

    /** Drops sync records the signed-in account does not own, so another account's play can never be
     *  uploaded here. Network-free; called on Epic launches that write no exchange code. */
    @Synchronized
    fun invalidate(context: Context) {
        val app = context.applicationContext
        val account = EpicCredentialStore.load(app)?.accountId?.takeIf { it.isNotBlank() }
        val prefs = EpicPrefs.get(app)
        val editor = prefs.edit()
        for ((key, owner) in prefs.all) {
            if (!key.startsWith(OWNER_PREFIX) || owner as? String == account) continue
            editor.remove(key).remove(BASE_PREFIX + key.removePrefix(OWNER_PREFIX))
        }
        editor.apply()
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

    private fun parseMinutes(text: String): Map<String, Long>? = runCatching {
        val reader = JSONTokener(text)
        val array = reader.nextValue()
        require(array is JSONArray && reader.nextClean() == '\u0000')
        buildMap(array.length()) {
            for (i in 0 until array.length()) {
                val record = array.getJSONObject(i)
                val artifact = record.opt("artifactId") as? String
                val seconds = record.optString("totalTime").toLongOrNull()
                require(!artifact.isNullOrBlank() && seconds != null && seconds >= 0)
                put(artifact, seconds / 60)
            }
        }
    }.getOrNull()

    private fun open(context: Context): Sync? {
        val app = context.applicationContext
        val token = EpicCredentialStore.getValidAccessToken(app) ?: return null
        val credentials = EpicCredentialStore.load(app)?.takeIf { it.accessToken == token && it.accountId.isNotBlank() } ?: return null
        val file = SteamLocalConfig.configFile(SessionPrefs.activeSteamRoot(app)) ?: return null
        val canonicalFile = runCatching { file.canonicalFile }.getOrNull() ?: return null
        return Sync(app, credentials.accountId, token, canonicalFile, EpicPrefs.get(app))
    }

    private class Game(val artifact: String, val appId: Int)

    private class Sync(val app: Context, val account: String, val token: String, val file: File, val prefs: SharedPreferences) {
        /** The config as last read, so a write can prove the file did not change underneath it. */
        private var read: String? = null

        fun shortcutKey(game: Game): String = "${file.path}:${game.appId}:${game.artifact}"

        fun baseMinutes(game: Game): Long? = prefs.getLong(BASE_PREFIX + shortcutKey(game), -1L)
            .takeIf { it >= 0 && prefs.getString(OWNER_PREFIX + shortcutKey(game), null) == account }

        fun markOwned(editor: SharedPreferences.Editor, game: Game, base: Long) {
            editor.putString(OWNER_PREFIX + shortcutKey(game), account).putLong(BASE_PREFIX + shortcutKey(game), base)
        }

        /** Installed Epic games that have a Steam shortcut; one without one has nowhere to show a playtime. */
        fun installedGames(): List<Game> = StoreInstallRoot.gameFolders(app).mapNotNull { folder ->
            val sidecar = StoreGameSidecar.read(folder)?.takeIf { it.store == Store.EPIC } ?: return@mapNotNull null
            val appId = SessionPrefs.addedGameStoredAppId(app, folder.path)?.takeIf { AddedGames.inSteam(app, it) }?.toInt() ?: return@mapNotNull null
            Game(sidecar.id, appId)
        }.distinctBy { it.appId }

        fun totals(fetch: (String, String) -> String?): Map<String, Long>? = fetch(account, token)?.let(::parseMinutes)

        fun readConfig(): String? = runCatching { file.readText() }.getOrNull()?.also { read = it }

        fun writeConfig(text: String): Boolean {
            val original = read ?: return false
            return SteamLocalConfig.writeConfig(file, original, text)
        }
    }

    private fun fetchTotals(account: String, token: String): String? =
        StoreNet.get(ALL_URL.format(account), bearer = token, userAgent = USER_AGENT, timeoutMs = TIMEOUT_MS)

    private fun uploadSession(account: String, token: String, payload: String): Boolean =
        StoreNet.putJson(BULK_URL.format(account), payload, bearer = token, userAgent = USER_AGENT, timeoutMs = PUT_TIMEOUT_MS)

    private fun iso(epochMillis: Long): String = ISO.format(Date(epochMillis))

    private val ISO = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
}
