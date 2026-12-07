package com.droiddeck.launcher.frontend

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.session.SteamWebLogin
import com.droiddeck.launcher.stores.steam.SteamAccount
import com.droiddeck.launcher.stores.steam.SteamBackend
import com.droiddeck.launcher.stores.steam.SteamClientSignIn
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreAccounts
import com.droiddeck.launcher.stores.StoresState
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID

object SteamOwnedLibrary {
    private const val TAG = "SteamOwnedLibrary"
    private const val CACHE = "steam-owned-library.json"
    private const val PREFS = "steam-owned-library"
    private const val CLIENT_IMPORT_BLOCKED = "client-import-blocked"
    private const val BLOCKED_COOKIE_FINGERPRINT = "blocked-cookie-fingerprint"
    private const val REFRESH_MS = 15 * 60 * 1000L
    private const val OWNED_URL = "https://store.steampowered.com/dynamicstore/userdata/?v=1"
    private val stateLock = Any()
    private val clientImportBlockLock = Any()
    private var generation = 0L
    private var accountId: String? = null
    private val syncLock = Any()
    private val callbacksLock = Any()
    private val activeCallbacks = mutableListOf<PendingCallback>()
    private val forcedCallbacks = mutableListOf<PendingCallback>()
    private var asyncRunning = false
    private var forceAfterActive = false
    private val main = Handler(Looper.getMainLooper())

    var games by mutableStateOf<List<Library.SteamGame>>(emptyList())
        private set

    internal data class Saved(
        val steamId: String,
        val syncedAt: Long,
        val games: List<Pair<Int, String>>,
        val confirmedOwnedIds: Set<Int>?,
        val metadataComplete: Boolean = true,
    )
    private data class Session(val steamId: String, val cookie: String)
    internal data class SyncResult(
        val generation: Long,
        val steamId: String?,
        val games: List<Library.SteamGame>,
        val available: Boolean,
        val confirmedOwnedIds: Set<Int> = emptySet(),
        val metadataComplete: Boolean = true,
        val cachedSnapshot: Boolean = false,
    )
    private data class PendingCallback(
        val generation: Long,
        val steamId: String?,
        val callback: (SyncResult) -> Unit,
    )

    fun syncAsync(
        context: Context,
        force: Boolean = false,
        onResult: (steamId: String?, games: List<Library.SteamGame>) -> Unit = { _, _ -> },
    ) = syncAsyncResult(context, force) { result -> onResult(result.steamId, result.games) }

    internal fun syncAsyncResult(
        context: Context,
        force: Boolean = false,
        onResult: (SyncResult) -> Unit = {},
    ) {
        val (requestGeneration, requestSteamId) = accountSnapshot()
        val pending = PendingCallback(requestGeneration, requestSteamId, onResult)
        var start = false
        synchronized(callbacksLock) {
            if (!asyncRunning) {
                asyncRunning = true
                activeCallbacks += pending
                start = true
            } else if (force) {
                forcedCallbacks += pending
                forceAfterActive = true
            } else {
                activeCallbacks += pending
            }
        }
        if (!start) return

        val app = context.applicationContext
        Thread({
            var forcePass = force
            while (true) {
                val result = runCatching { syncForCurrentAccount(app, forcePass) }.getOrElse {
                    Log.w(TAG, "Steam library sync failed (${it.javaClass.simpleName})")
                    val (currentGeneration, currentSteamId) = accountSnapshot()
                    val saved = currentSteamId?.let { id -> readSaved(app)?.takeIf { it.steamId == id } }
                    SyncResult(
                        currentGeneration,
                        currentSteamId,
                        saved?.games.toSteamGames(),
                        ownedLibraryAvailable(
                            currentSteamId, fetched = false, cachedSteamId = saved?.steamId,
                            cachedOwnershipComplete = saved?.confirmedOwnedIds != null,
                        ),
                        saved?.confirmedOwnedIds.orEmpty(),
                        metadataComplete = saved?.metadataComplete == true,
                        cachedSnapshot = saved?.confirmedOwnedIds != null && saved?.metadataComplete == false,
                    )
                }
                val currentAccount = accountSnapshot()
                val (completed, runForcedPass) = synchronized(callbacksLock) {
                    val done = activeCallbacks.filter {
                        steamSyncCallbackMatches(it.generation, it.steamId, result.generation, result.steamId, currentAccount.first, currentAccount.second)
                    }
                    val stale = activeCallbacks.filterNot {
                        steamSyncCallbackMatches(it.generation, it.steamId, result.generation, result.steamId, currentAccount.first, currentAccount.second)
                    }
                    val (completed, followUp) = steamSyncCallbacksForNextPass(done, stale, forcedCallbacks.toList(), forceAfterActive)
                    activeCallbacks.clear()
                    if (followUp.isNotEmpty()) {
                        activeCallbacks += followUp.map { it.copy(generation = currentAccount.first, steamId = currentAccount.second) }
                        forcedCallbacks.clear()
                        forceAfterActive = false
                        true
                    } else {
                        publish(result, completed)
                        asyncRunning = false
                        false
                    }.let { completed to it }
                }
                if (runForcedPass) publish(result, completed)
                if (!runForcedPass) break
                forcePass = true
            }
        }, "steam-owned-library").start()
    }

    fun sync(context: Context, force: Boolean = false): List<Library.SteamGame> = syncResult(context, force).games

    internal fun syncResult(context: Context, force: Boolean = false): SyncResult {
        val app = context.applicationContext
        val result = syncForCurrentAccount(app, force)
        return if (result.steamId == null || accountStillCurrent(app, result.generation, result.steamId)) {
            result
        } else {
            result.copy(
                steamId = null, games = emptyList(), available = false, confirmedOwnedIds = emptySet(),
                metadataComplete = false, cachedSnapshot = false,
            )
        }
    }

    internal fun belongsToCurrentAccount(context: Context, result: SyncResult): Boolean =
        result.steamId?.let { steamId ->
            val current = accountStillCurrent(context.applicationContext, result.generation, steamId)
            val (currentGeneration, currentSteamId) = accountSnapshot()
            current && ownedGamesBelongToAccount(result, currentGeneration, currentSteamId)
        } == true

    private fun syncForCurrentAccount(app: Context, force: Boolean): SyncResult = synchronized(syncLock) {
        val credentialGeneration = accountSnapshot().first
        val accountSession = SteamAccount.read(app)?.let { Session(it.steamId, it.cookieHeader) }
        val clientWebSession = readClientSessionOrNull(app)
        val clientSession = clientWebSession?.let { Session(it.steamId, it.cookieHeader) }
        val session = clientSession ?: accountSession
        if (session == null) {
            val (runGeneration, currentSteamId) = accountSnapshot()
            val saved = currentSteamId?.let { id -> readSaved(app)?.takeIf { it.steamId == id } }
            return@synchronized SyncResult(
                runGeneration,
                currentSteamId,
                saved?.games.toSteamGames(),
                ownedLibraryAvailable(
                    currentSteamId, fetched = false, cachedSteamId = saved?.steamId,
                    cachedOwnershipComplete = saved?.confirmedOwnedIds != null,
                ),
                saved?.confirmedOwnedIds.orEmpty(),
                metadataComplete = saved?.metadataComplete == true,
                cachedSnapshot = saved?.confirmedOwnedIds != null && saved?.metadataComplete == false,
            )
        }
        val runGeneration = bindAccount(session.steamId, credentialGeneration) ?: run {
            val (currentGeneration, currentSteamId) = accountSnapshot()
            return@synchronized SyncResult(
                currentGeneration, currentSteamId, emptyList(), available = false,
                confirmedOwnedIds = emptySet(), metadataComplete = false,
            )
        }
        val saved = readSaved(app)
        val cacheIsFresh = !force && saved != null && saved.steamId == session.steamId && saved.confirmedOwnedIds != null &&
            System.currentTimeMillis() - saved.syncedAt < REFRESH_MS
        val clientNeedsAuthentication = clientSession != null && accountSession?.cookie != clientSession.cookie
        if (cacheIsFresh && !clientNeedsAuthentication && accountStillCurrent(app, runGeneration, session.steamId)) {
            return@synchronized SyncResult(
                runGeneration, session.steamId, saved!!.games.toSteamGames(), available = true,
                confirmedOwnedIds = saved.confirmedOwnedIds.orEmpty(),
                metadataComplete = saved.metadataComplete,
                cachedSnapshot = !saved.metadataComplete,
            )
        }

        var authenticatedClient = false
        val ids = try {
            ownedApps(session.cookie).also { authenticatedClient = clientSession != null }
        } catch (primaryError: Exception) {
            val fallback = accountSession?.takeIf {
                it.steamId == session.steamId && it.cookie != session.cookie
            }
            if (fallback == null) {
                Log.w(TAG, "Steam library refresh failed (${primaryError.javaClass.simpleName})")
                val current = accountStillCurrent(app, runGeneration, session.steamId)
                val cached = saved?.takeIf { it.steamId == session.steamId }
                return@synchronized SyncResult(
                    runGeneration,
                    session.steamId.takeIf { current },
                    if (current) cached?.games.toSteamGames() else emptyList(),
                    ownedLibraryAvailable(
                        session.steamId.takeIf { current }, fetched = false, cachedSteamId = cached?.steamId,
                        cachedOwnershipComplete = cached?.confirmedOwnedIds != null,
                    ),
                    if (current) cached?.confirmedOwnedIds.orEmpty() else emptySet(),
                    metadataComplete = cached?.metadataComplete == true,
                    cachedSnapshot = current && cached?.confirmedOwnedIds != null && cached.metadataComplete == false,
                )
            }
            try {
                ownedApps(fallback.cookie)
            } catch (fallbackError: Exception) {
                Log.w(TAG, "Steam library refresh failed (${fallbackError.javaClass.simpleName})")
                val current = accountStillCurrent(app, runGeneration, session.steamId)
                val cached = saved?.takeIf { it.steamId == session.steamId }
                return@synchronized SyncResult(
                    runGeneration,
                    session.steamId.takeIf { current },
                    if (current) cached?.games.toSteamGames() else emptyList(),
                    ownedLibraryAvailable(
                        session.steamId.takeIf { current }, fetched = false, cachedSteamId = cached?.steamId,
                        cachedOwnershipComplete = cached?.confirmedOwnedIds != null,
                    ),
                    if (current) cached?.confirmedOwnedIds.orEmpty() else emptySet(),
                    metadataComplete = cached?.metadataComplete == true,
                    cachedSnapshot = current && cached?.confirmedOwnedIds != null && cached.metadataComplete == false,
                )
            }
        }

        if (authenticatedClient && clientWebSession != null) {
            val previousStoreSteamId = StoreAccounts.read(app, Store.STEAM)?.optString("steam_id")?.takeIf { it.isNotBlank() }
            val sessionStillCurrent = accountStillCurrent(app, runGeneration, session.steamId)
            var saveFailed = false
            val savedClientSession = synchronized(stateLock) {
                if (!sessionStillCurrent || generation != runGeneration || accountId != session.steamId) false else {
                    if (!SteamAccount.save(app, clientWebSession)) {
                        saveFailed = true
                        false
                    } else true
                }
            }
            if (!savedClientSession) {
                if (saveFailed) StoresState.post {
                    StoresState.problems[Store.STEAM] = app.getString(com.droiddeck.launcher.R.string.stores_login_error_generic)
                }
                return@synchronized SyncResult(
                    runGeneration,
                    session.steamId.takeIf { saveFailed },
                    emptyList(),
                    available = false,
                    confirmedOwnedIds = emptySet(),
                    metadataComplete = false,
                )
            }
            SteamClientSignIn.consumeClientAccountSwitchAuthorization(app)
            StoresState.markSignInValid(Store.STEAM)
            StoresState.refresh(app)
            if (steamOwnedLibraryAccountHandoffNeedsCatalogRefresh(previousStoreSteamId, session.steamId)) {
                SteamBackend.syncLibrary(app, force = true)
            }
        }

        val infoByAppId = SteamAppInfo.infoBatch(app, ids.toList())
        var metadataIncomplete = false
        val freshGames = ids.sorted().mapNotNull { id ->
            val info = infoByAppId[id]
            if (steamOwnedMetadataIncomplete(info)) {
                metadataIncomplete = true
                return@mapNotNull null
            }
            if (info == null) return@mapNotNull null
            if (!info.type.equals("game", ignoreCase = true)) return@mapNotNull null
            id to info.name
        }
        val usableSaved = saved?.takeIf { it.steamId == session.steamId && it.confirmedOwnedIds != null }
        val sessionStillCurrent = accountStillCurrent(app, runGeneration, session.steamId)
        var cachedSnapshotSaved = false
        val stillCurrent = synchronized(stateLock) {
            if (!sessionStillCurrent || generation != runGeneration || accountId != session.steamId) {
                false
            } else {
                if (!metadataIncomplete) {
                    writeSaved(app, Saved(session.steamId, System.currentTimeMillis(), freshGames, ids.toSet()))
                } else {
                    val filteredCachedGames = cachedSteamGamesForOwnedIds(usableSaved?.games.orEmpty(), ids)
                    val partialGames = (freshGames + filteredCachedGames).distinctBy { it.first }
                    cachedSnapshotSaved = writeSaved(
                        app,
                        Saved(session.steamId, System.currentTimeMillis(), partialGames, ids.toSet(), metadataComplete = false),
                    )
                    if (!cachedSnapshotSaved && steamOwnedCacheShouldInvalidateForIncompleteRefresh(
                            usableSaved?.steamId, session.steamId, usableSaved?.confirmedOwnedIds, ids.toSet(),
                        )) {
                        AtomicFile(File(app.filesDir, CACHE)).delete()
                    }
                }
                true
            }
        }
        val cachedSnapshot = metadataIncomplete && steamOwnedPartialSnapshotUsable(cachedSnapshotSaved, usableSaved != null)
        val visibleGames = if (metadataIncomplete) {
            (freshGames + cachedSteamGamesForOwnedIds(usableSaved?.games.orEmpty(), ids)).distinctBy { it.first }.toSteamGames()
        } else freshGames.toSteamGames()
        SyncResult(
            runGeneration,
            session.steamId.takeIf { stillCurrent },
            if (stillCurrent) visibleGames else emptyList(),
            stillCurrent && ownedLibraryAvailable(session.steamId, fetched = true, cachedSteamId = saved?.steamId),
            if (stillCurrent) ids.toSet() else emptySet(),
            !metadataIncomplete,
            cachedSnapshot = stillCurrent && cachedSnapshot,
        )
    }

    fun clear(context: Context, blockClientImport: Boolean = true) {
        val app = context.applicationContext
        val cookie = SteamAccount.read(app)?.cookieHeader
        val clearedGeneration = synchronized(stateLock) {
            generation += 1
            accountId = null
            if (blockClientImport) blockClientSessionImport(app, cookie)
            SteamAccount.clear(app)
            File(app.filesDir, CACHE).delete()
            generation
        }
        main.post {
            synchronized(stateLock) {
                if (generation == clearedGeneration) games = emptyList()
            }
        }
    }

    internal fun accountChanged(steamId: String?) {
        val changedGeneration = synchronized(stateLock) {
            if (accountId == steamId) return
            accountId = steamId
            ++generation
        }
        clearPublishedGames(changedGeneration, steamId)
    }

    fun allowClientSessionImport(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(CLIENT_IMPORT_BLOCKED)
            .remove(BLOCKED_COOKIE_FINGERPRINT)
            .apply()
    }

    internal fun blockClientSessionImport(context: Context, cookieHeader: String?) {
        synchronized(clientImportBlockLock) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val wasBlocked = prefs.getBoolean(CLIENT_IMPORT_BLOCKED, false)
            val edit = prefs.edit().putBoolean(CLIENT_IMPORT_BLOCKED, true)
            if (cookieHeader != null) edit.putString(BLOCKED_COOKIE_FINGERPRINT, cookieFingerprint(cookieHeader))
            else if (!wasBlocked) edit.remove(BLOCKED_COOKIE_FINGERPRINT)
            edit.commit()
        }
    }

    internal fun blockCurrentClientSessionAtSignOut(context: Context) {
        val app = context.applicationContext
        val cookie = if (LinuxRuntime.isInstalled(app)) {
            runCatching { readClientSession(app)?.cookieHeader }.onFailure {
                Log.w(TAG, "Steam web session is unavailable during sign-out (${it.javaClass.simpleName})")
            }.getOrNull()
        } else null
        blockClientSessionAtSignOut(app, cookie)
    }

    internal fun blockClientSessionAtSignOut(context: Context, cookieHeader: String?) {
        val app = context.applicationContext
        synchronized(clientImportBlockLock) {
            val edit = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(CLIENT_IMPORT_BLOCKED, true)
            if (cookieHeader == null) edit.remove(BLOCKED_COOKIE_FINGERPRINT)
            else edit.putString(BLOCKED_COOKIE_FINGERPRINT, cookieFingerprint(cookieHeader))
            edit.commit()
        }
    }

    private fun publish(result: SyncResult, callbacks: List<PendingCallback>) {
        main.post {
            val deliveries = synchronized(stateLock) {
                val current = generation == result.generation && accountId == result.steamId
                if (current) games = result.games
                val deliveries = callbacks.map { pending ->
                    val accepted = current && steamSyncCallbackMatches(
                        pending.generation, pending.steamId, result.generation, result.steamId, generation, accountId,
                    )
                    val callbackResult = if (accepted) result else result.copy(
                        steamId = null,
                        games = emptyList(),
                        available = false,
                        confirmedOwnedIds = emptySet(),
                        metadataComplete = false,
                        cachedSnapshot = false,
                    )
                    pending.callback to callbackResult
                }
                if (!current && generation == result.generation && accountId == null) games = emptyList()
                deliveries
            }
            deliveries.forEach { (callback, callbackResult) -> runCatching { callback(callbackResult) } }
        }
    }

    private fun accountSnapshot(): Pair<Long, String?> = synchronized(stateLock) { generation to accountId }

    private fun bindAccount(steamId: String, expectedGeneration: Long): Long? {
        var changed = false
        val boundGeneration = synchronized(stateLock) {
            val binding = steamAccountBinding(expectedGeneration, generation, accountId, steamId) ?: return@synchronized null
            changed = accountId != steamId
            generation = binding.generation
            accountId = binding.accountId
            binding.generation
        } ?: return null
        if (changed) clearPublishedGames(boundGeneration, steamId)
        return boundGeneration
    }

    private fun clearPublishedGames(expectedGeneration: Long, expectedSteamId: String?) {
        main.post {
            synchronized(stateLock) {
                if (generation == expectedGeneration && accountId == expectedSteamId) games = emptyList()
            }
        }
    }

    private fun accountStillCurrent(context: Context, expectedGeneration: Long, expectedSteamId: String): Boolean {
        val latestSteamId = readClientSessionOrNull(context)?.steamId ?: SteamAccount.read(context)?.steamId
        var changed: Pair<Long, String>? = null
        val isCurrent = synchronized(stateLock) {
            val observed = observeSteamAccount(expectedGeneration, generation, accountId, expectedSteamId, latestSteamId)
            if (observed.generation != generation) {
                generation = observed.generation
                accountId = observed.accountId
                observed.accountId?.let { changed = observed.generation to it }
            }
            observed.isExpectedAccount
        }
        changed?.let { clearPublishedGames(it.first, it.second) }
        return isCurrent
    }

    private fun readClientSessionOrNull(context: Context): com.droiddeck.launcher.stores.steam.SteamWebSession? {
        if (!LinuxRuntime.isInstalled(context)) return null
        val session = runCatching { readClientSession(context) }.getOrElse {
            Log.w(TAG, "Steam web session is unavailable (${it.javaClass.simpleName})")
            null
        }?.takeUnless { isClientSessionBlocked(context, it.cookieHeader) }
        val storedWebSteamId = SteamAccount.read(context)?.steamId
        return session?.takeIf {
            com.droiddeck.launcher.stores.steam.canUseSteamClientWebSession(
                storedWebSteamId,
                it.steamId,
                SteamClientSignIn.clientAccountSwitchAuthorized(context),
            )
        }
    }

    internal fun clientSessionImportBlocked(context: Context): Boolean {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(CLIENT_IMPORT_BLOCKED, false)) return false
        val clientSession = if (LinuxRuntime.isInstalled(app)) {
            runCatching { readClientSession(app) }.getOrNull()
        } else {
            null
        }
        return isClientSessionBlocked(app, clientSession?.cookieHeader)
    }

    internal fun isClientSessionBlocked(context: Context, cookieHeader: String?): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(CLIENT_IMPORT_BLOCKED, false)) return false
        val blockedFingerprint = prefs.getString(BLOCKED_COOKIE_FINGERPRINT, null)
        if (blockedFingerprint == null || cookieHeader == null || blockedFingerprint == cookieFingerprint(cookieHeader)) return true
        prefs.edit().remove(CLIENT_IMPORT_BLOCKED).remove(BLOCKED_COOKIE_FINGERPRINT).apply()
        return false
    }

    private fun cookieFingerprint(cookieHeader: String): String =
        android.util.Base64.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(cookieHeader.toByteArray(Charsets.UTF_8)),
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING,
        )

    private fun readClientSession(context: Context): com.droiddeck.launcher.stores.steam.SteamWebSession? {
        val scratch = File(context.cacheDir, "steam-owned-library-cookies-${UUID.randomUUID()}")
        check(scratch.mkdirs()) { "could not create Steam cookie scratch directory" }
        return try {
            val cookies = SteamWebLogin.read(
                LinuxRuntime.rootDir(context), SessionState.steamClientArch,
                scratch,
                SteamWebLogin.HOSTS + SteamWebLogin.STORE_HOSTS,
            )
            SteamAccount.fromWebCookies(cookies)
        } finally {
            scratch.deleteRecursively()
        }
    }

    private fun ownedApps(cookie: String): Set<Int> {
        val connection = URL(OWNED_URL).openConnection() as HttpURLConnection
        connection.connectTimeout = 12_000
        connection.readTimeout = 20_000
        connection.requestMethod = "GET"
        connection.setRequestProperty("Accept", "application/json")
        connection.setRequestProperty("Cookie", cookie)
        connection.setRequestProperty("Referer", "https://store.steampowered.com/")
        connection.setRequestProperty("User-Agent", "Mozilla/5.0 DroidDeck/0.7")
        try {
            val status = connection.responseCode
            if (status !in 200..299) throw java.io.IOException("Steam returned HTTP $status")
            val json = connection.inputStream.bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
            return parseSteamOwnedApps(json)
        } finally {
            connection.disconnect()
        }
    }

    private fun List<Pair<Int, String>>?.toSteamGames(): List<Library.SteamGame> = this.orEmpty().map { (id, name) ->
        Library.SteamGame(
            appId = id,
            name = name,
            art = null,
            library = Library.NOT_INSTALLED,
            installed = false,
            remoteArt = "https://cdn.cloudflare.steamstatic.com/steam/apps/$id/library_600x900.jpg",
            remoteHero = "https://cdn.cloudflare.steamstatic.com/steam/apps/$id/library_hero.jpg",
        )
    }

    internal fun readSaved(context: Context): Saved? = runCatching {
        val json = JSONObject(AtomicFile(File(context.filesDir, CACHE)).readFully().toString(Charsets.UTF_8))
        val games = json.optJSONArray("games") ?: JSONArray()
        val ownedIds = json.optJSONArray("ownedIds")?.let { values ->
            (0 until values.length()).mapNotNull { values.optInt(it).takeIf { id -> id > 0 } }.toSet()
        }
        Saved(
            steamId = json.optString("steamId"),
            syncedAt = json.optLong("syncedAt"),
            games = (0 until games.length()).mapNotNull { index ->
                val item = games.optJSONObject(index) ?: return@mapNotNull null
                val id = item.optInt("appId").takeIf { it > 0 } ?: return@mapNotNull null
                item.optString("name").takeIf { it.isNotBlank() }?.let { id to it }
            },
            confirmedOwnedIds = ownedIds,
            metadataComplete = json.optBoolean("metadataComplete", true),
        )
    }.getOrNull()

    internal fun writeSaved(context: Context, saved: Saved): Boolean {
        val confirmedOwnedIds = saved.confirmedOwnedIds ?: return false
        val games = JSONArray().apply { saved.games.forEach { (id, name) -> put(JSONObject().put("appId", id).put("name", name)) } }
        val ownedIds = JSONArray().apply { confirmedOwnedIds.sorted().forEach(::put) }
        val json = JSONObject().put("steamId", saved.steamId).put("syncedAt", saved.syncedAt)
            .put("games", games).put("ownedIds", ownedIds).put("metadataComplete", saved.metadataComplete)
        val file = AtomicFile(File(context.filesDir, CACHE))
        val out = try {
            file.startWrite()
        } catch (e: Exception) {
            Log.w(TAG, "could not open Steam library cache (${e.javaClass.simpleName})")
            return false
        }
        try {
            out.write(json.toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(out)
            return true
        } catch (e: Exception) {
            file.failWrite(out)
            Log.w(TAG, "could not save Steam library (${e.javaClass.simpleName})")
            return false
        }
    }
}

internal fun parseSteamOwnedApps(json: JSONObject): Set<Int> {
    val apps = json.opt("rgOwnedApps")
    val ids = when (apps) {
        is JSONArray -> (0 until apps.length()).mapNotNull { apps.optInt(it).takeIf { id -> id > 0 } }
        is JSONObject -> apps.keys().asSequence().mapNotNull { it.toIntOrNull()?.takeIf { id -> id > 0 } }.toList()
        else -> throw java.io.IOException("Steam did not return a valid owned game list")
    }
    return ids.toSet()
}

internal fun ownedLibraryAvailable(
    steamId: String?,
    fetched: Boolean,
    cachedSteamId: String?,
    cachedOwnershipComplete: Boolean = false,
): Boolean = steamId != null && (fetched || (steamId == cachedSteamId && cachedOwnershipComplete))

internal fun steamOwnedMetadataIncomplete(info: SteamAppInfo.Info?): Boolean =
    info == null || info.type.isBlank() || (info.type.equals("game", ignoreCase = true) && info.name.isBlank())

internal fun steamOwnedPartialSnapshotUsable(snapshotSaved: Boolean, cachedFallbackAvailable: Boolean): Boolean =
    snapshotSaved || cachedFallbackAvailable

internal fun steamOwnedCacheShouldInvalidateForIncompleteRefresh(
    cachedSteamId: String?,
    currentSteamId: String,
    cachedOwnedIds: Set<Int>?,
    currentOwnedIds: Set<Int>,
): Boolean = cachedSteamId == currentSteamId && cachedOwnedIds != null && cachedOwnedIds != currentOwnedIds

internal data class SteamAccountObservation(
    val generation: Long,
    val accountId: String?,
    val isExpectedAccount: Boolean,
)

internal fun steamAccountBinding(
    expectedGeneration: Long,
    currentGeneration: Long,
    currentAccountId: String?,
    steamId: String,
): SteamAccountObservation? {
    if (expectedGeneration != currentGeneration) return null
    val nextGeneration = if (currentAccountId == steamId) currentGeneration else currentGeneration + 1
    return SteamAccountObservation(nextGeneration, steamId, isExpectedAccount = true)
}

internal fun observeSteamAccount(
    expectedGeneration: Long,
    currentGeneration: Long,
    currentAccountId: String?,
    expectedSteamId: String,
    latestSteamId: String?,
): SteamAccountObservation {
    if (currentGeneration != expectedGeneration) {
        return SteamAccountObservation(currentGeneration, currentAccountId, false)
    }
    if (latestSteamId != null && latestSteamId != expectedSteamId) {
        return SteamAccountObservation(currentGeneration + 1, latestSteamId, false)
    }
    return SteamAccountObservation(currentGeneration, currentAccountId, currentAccountId == expectedSteamId)
}

internal fun ownedGamesBelongToAccount(
    result: SteamOwnedLibrary.SyncResult,
    currentGeneration: Long,
    currentSteamId: String?,
): Boolean = result.available && result.generation == currentGeneration &&
    result.steamId != null && result.steamId == currentSteamId

internal fun ownedLibraryCompleteForExport(result: SteamOwnedLibrary.SyncResult): Boolean =
    result.available && result.metadataComplete

internal fun ownedLibraryUsableForCatalog(result: SteamOwnedLibrary.SyncResult): Boolean =
    result.available && (result.metadataComplete || result.cachedSnapshot)

internal fun steamOwnedLibraryAccountHandoffNeedsCatalogRefresh(previousSteamId: String?, currentSteamId: String?): Boolean =
    !currentSteamId.isNullOrBlank() && previousSteamId != currentSteamId

internal fun cachedSteamGamesForOwnedIds(
    cachedGames: List<Pair<Int, String>>, confirmedOwnedIds: Set<Int>,
): List<Pair<Int, String>> = cachedGames.filter { (appId, _) -> appId in confirmedOwnedIds }

internal fun <T> steamSyncCallbacksForNextPass(
    matching: List<T>, stale: List<T>, forced: List<T>, forceAfterActive: Boolean,
): Pair<List<T>, List<T>> {
    val retry = forceAfterActive || stale.isNotEmpty() || forced.isNotEmpty()
    if (!retry) return matching to emptyList()
    val deliverNow = if (forceAfterActive) emptyList() else matching
    val followUp = (if (forceAfterActive) matching + stale else stale) + forced
    return deliverNow to followUp
}

internal fun steamSyncCallbackMatches(
    pendingGeneration: Long,
    pendingSteamId: String?,
    resultGeneration: Long,
    resultSteamId: String?,
    currentGeneration: Long,
    currentSteamId: String?,
): Boolean = (pendingGeneration == resultGeneration && pendingSteamId == resultSteamId) ||
    (pendingSteamId == null && resultSteamId != null && resultGeneration == pendingGeneration + 1 &&
        currentGeneration == resultGeneration && currentSteamId == resultSteamId)
