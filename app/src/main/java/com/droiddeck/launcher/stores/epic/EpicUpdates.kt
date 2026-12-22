package com.droiddeck.launcher.stores.epic

import android.content.Context
import android.os.Looper
import androidx.compose.runtime.mutableStateMapOf
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.InstalledStoreGame
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import com.droiddeck.launcher.stores.StoreLanguage
import com.droiddeck.launcher.stores.StoresState
import com.droiddeck.launcher.stores.download.DownloadQueue
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

internal class EpicUpdate(val buildVersion: String)

internal object EpicUpdates {
    private const val RECHECK_MS = 30 * 60_000L
    private const val GAP_MS = 1_000L

    val available = mutableStateMapOf<String, EpicUpdate>()
    private val checked = ConcurrentHashMap<String, Pair<String, Long>>()
    private val checkLock = Any()
    private var running = false
    private var pending = false
    private var pendingForce = false
    private val inFlightLock = Any()
    private val inFlight = HashSet<String>()
    private val pendingGame = HashMap<String, Pair<InstalledStoreGame, Boolean>>()
    private val keyGeneration = HashMap<String, Int>()
    @Volatile private var generation = 0

    internal fun evaluate(buildVersion: String, installVersion: String): EpicUpdate? {
        if (buildVersion.isBlank() || installVersion.isBlank()) return null
        return if (buildVersion == installVersion) null else EpicUpdate(buildVersion)
    }

    fun check(context: Context, force: Boolean = false) {
        val app = context.applicationContext
        if (!tryStartOrQueueBulk(force)) return
        Thread({
            runBulkLoop(force) { passForce ->
                val games = StoresState.installed.filter { eligible(it.sidecar) }
                val found = checkGames(app, games, passForce)
                StoresState.logLine("Epic: checked ${games.size} installed games, $found with updates")
            }
        }, "epic-updates").start()
    }

    internal fun checkGames(
        app: Context,
        games: List<InstalledStoreGame>,
        force: Boolean,
        sleepGap: () -> Unit = { try { Thread.sleep(GAP_MS) } catch (_: InterruptedException) {} },
        runOne: (InstalledStoreGame, () -> Unit) -> Boolean = { game, beforeFetch ->
            checkOne(app, game, force, beforeFetch = beforeFetch)
        },
    ): Int {
        var needGap = false
        var found = 0
        for (game in games) {
            if (runOne(game) {
                    if (needGap) sleepGap()
                    needGap = true
                }
            ) {
                found++
            }
        }
        return found
    }

    internal fun tryStartOrQueueBulk(force: Boolean): Boolean = synchronized(checkLock) {
        if (running) {
            pending = true
            if (force) pendingForce = true
            false
        } else {
            running = true
            true
        }
    }

    internal fun runBulkLoop(force: Boolean, runPass: (Boolean) -> Unit) {
        var nextForce = force
        var finished = false
        try {
            while (true) {
                runPass(nextForce)
                synchronized(checkLock) {
                    if (!pending) {
                        running = false
                        finished = true
                        return
                    }
                    nextForce = pendingForce
                    pending = false
                    pendingForce = false
                }
            }
        } finally {
            if (!finished) {
                synchronized(checkLock) {
                    running = false
                    pending = false
                    pendingForce = false
                }
            }
        }
    }

    fun checkGame(context: Context, game: InstalledStoreGame, force: Boolean = false) {
        Thread({ checkOne(context.applicationContext, game, force) }, "epic-update-check").start()
    }

    fun start(context: Context, game: InstalledStoreGame) {
        val app = context.applicationContext
        val sidecar = game.sidecar
        if (!eligible(sidecar) || StoresState.uninstalling.containsKey(game.key)) return
        val root = game.folder.parentFile?.parentFile ?: return
        val language = sidecar.extra[StoreLanguage.EXTRA]
        val item = itemForStart(app, sidecar)
        invalidate(game.key)
        StoresState.install(app, item, root, language)
    }

    internal fun invalidate(key: String) {
        synchronized(inFlightLock) {
            keyGeneration[key] = (keyGeneration[key] ?: 0) + 1
            checked.remove(key)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) available.remove(key)
        else StoresState.post { available.remove(key) }
    }

    internal fun itemForStart(app: Context, sidecar: StoreGameSidecar): CatalogItem {
        val known = EpicLibrary.cached(app).firstOrNull {
            it.appName == sidecar.id && it.namespace.isNotBlank() && it.catalogItemId.isNotBlank()
        }
        return known?.let { EpicLibrary.toCatalogItem(app, it) } ?: CatalogItem(
            Store.EPIC, sidecar.id, sidecar.title, sidecar.hero, tallImageUrl = sidecar.cover,
            owned = true, extra = sidecar.extra, logoUrl = sidecar.logo,
        )
    }

    fun applied(context: Context, key: String) {
        checked.remove(key)
        StoresState.post { available.remove(key) }
    }

    fun clear() {
        synchronized(inFlightLock) {
            generation++
            keyGeneration.clear()
            pendingGame.clear()
            checked.clear()
        }
        synchronized(checkLock) {
            pending = false
            pendingForce = false
        }
        StoresState.post { available.clear() }
    }

    private fun eligible(sidecar: StoreGameSidecar): Boolean = sidecar.store == Store.EPIC &&
        sidecar.extra["clientManaged"] != "true" &&
        sidecar.extra["namespace"]?.isNotEmpty() == true &&
        sidecar.extra["catalogItemId"]?.isNotEmpty() == true

    /** true when the game has an update (or an interrupted one to resume). */
    internal fun checkOne(
        app: Context,
        game: InstalledStoreGame,
        force: Boolean,
        beforeFetch: () -> Unit = {},
        runCheck: (Context, InstalledStoreGame, Boolean) -> Boolean = { a, g, f ->
            checkOneReserved(a, g, f, beforeFetch = beforeFetch)
        },
    ): Boolean {
        synchronized(inFlightLock) {
            if (!inFlight.add(game.key)) {
                val prev = pendingGame[game.key]
                pendingGame[game.key] = game to ((prev?.second ?: false) || force)
                return game.key in available
            }
        }
        var currentGame = game
        var currentForce = force
        var released = false
        try {
            while (true) {
                val result = try {
                    runCheck(app, currentGame, currentForce)
                } catch (e: Exception) {
                    StoresState.logLine("Epic: update check failed for ${currentGame.sidecar.title}: ${e.message ?: e.javaClass.simpleName}")
                    false
                }
                val next = synchronized(inFlightLock) {
                    val queued = pendingGame.remove(game.key)
                    if (queued == null) {
                        inFlight.remove(game.key)
                        released = true
                        null
                    } else {
                        queued
                    }
                }
                if (next == null) return result
                currentGame = next.first
                currentForce = next.second
            }
        } finally {
            if (!released) {
                synchronized(inFlightLock) {
                    inFlight.remove(game.key)
                    pendingGame.remove(game.key)
                }
            }
        }
    }

    internal fun checkOneReserved(
        app: Context,
        game: InstalledStoreGame,
        force: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        isLoggedIn: (Context) -> Boolean = EpicCredentialStore::isLoggedIn,
        accessToken: (Context) -> String? = EpicCredentialStore::getValidAccessToken,
        currentSidecar: (String) -> StoreGameSidecar? = { k -> StoresState.installed.firstOrNull { it.key == k }?.sidecar },
        beforeFetch: () -> Unit = {},
        fetchManifest: (String, String, String, String) -> JSONObject? = { token, ns, itemId, appName ->
            EpicApiClient.getManifestApiJson(token, ns, itemId, appName)
                ?.let { text -> runCatching { JSONObject(text) }.getOrNull() }
        },
    ): Boolean {
        val key = game.key
        val sidecar = game.sidecar
        if (!eligible(sidecar)) return key in available
        if (StoresState.uninstalling.containsKey(key) || DownloadQueue.isActive(key)) return key in available
        val snapshot = sidecar.installVersion
        val prior = checked[key]
        if (!force && prior != null && prior.first == snapshot && nowMs - prior.second < RECHECK_MS) return key in available
        val (started, startedKey) = synchronized(inFlightLock) {
            generation to (keyGeneration[key] ?: 0)
        }
        val stillValidLocked = { started == generation && (keyGeneration[key] ?: 0) == startedKey }
        val stillValid = { synchronized(inFlightLock) { stillValidLocked() } }
        if (!isLoggedIn(app)) return key in available
        if (sidecar.state == StoreGameSidecar.STATE_UPDATING) {
            StoresState.post {
                if (stillValid() && currentSidecar(key)?.state == StoreGameSidecar.STATE_UPDATING) {
                    available[key] = EpicUpdate("")
                }
            }
            return true
        }
        if (snapshot.isBlank()) return false
        val token = accessToken(app)
        var info: JSONObject? = null
        if (token != null && stillValid()) {
            beforeFetch()
            if (isLoggedIn(app) && stillValid()) {
                info = fetchManifest(token, sidecar.extra["namespace"].orEmpty(), sidecar.extra["catalogItemId"].orEmpty(), sidecar.id)
            }
        }
        val manifest = info ?: run {
            synchronized(inFlightLock) {
                if (stillValidLocked()) checked.remove(key)
            }
            return false
        }
        val stale = synchronized(inFlightLock) {
            if (!stillValidLocked()) return@synchronized true
            if (currentSidecar(key)?.installVersion == snapshot) {
                checked[key] = snapshot to nowMs
            }
            false
        }
        if (stale) return false
        val update = evaluate(manifest.optString("buildVersion"), snapshot)
        StoresState.post {
            val current = currentSidecar(key)
            if (stillValid() && current != null && current.installVersion == snapshot) {
                if (update != null) available[key] = update else available.remove(key)
            }
        }
        return update != null
    }
}
