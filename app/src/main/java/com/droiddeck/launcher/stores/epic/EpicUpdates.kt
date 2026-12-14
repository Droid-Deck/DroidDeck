package com.droiddeck.launcher.stores.epic

import android.content.Context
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
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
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
                var found = 0
                games.forEachIndexed { i, game ->
                    if (i > 0) {
                        try { Thread.sleep(GAP_MS) } catch (_: InterruptedException) {}
                    }
                    if (checkOne(app, game, passForce)) found++
                }
                StoresState.logLine("Epic: checked ${games.size} installed games, $found with updates")
            }
        }, "epic-updates").start()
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
        val known = EpicLibrary.cached(app).firstOrNull { it.appName == sidecar.id }
        val item = known?.let { EpicLibrary.toCatalogItem(app, it) } ?: CatalogItem(
            Store.EPIC, sidecar.id, sidecar.title, sidecar.hero, tallImageUrl = sidecar.cover,
            owned = true, extra = sidecar.extra, logoUrl = sidecar.logo,
        )
        available.remove(game.key)
        checked.remove(game.key)
        StoresState.install(app, item, root, language)
    }

    fun applied(context: Context, key: String) {
        checked.remove(key)
        StoresState.post { available.remove(key) }
    }

    fun clear() {
        generation++
        synchronized(checkLock) {
            pending = false
            pendingForce = false
        }
        checked.clear()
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
        runCheck: (Context, InstalledStoreGame, Boolean) -> Boolean = { a, g, f -> checkOneReserved(a, g, f) },
    ): Boolean {
        if (!inFlight.add(game.key)) return game.key in available
        return try {
            runCheck(app, game, force)
        } catch (e: Exception) {
            StoresState.logLine("Epic: update check failed for ${game.sidecar.title}: ${e.message ?: e.javaClass.simpleName}")
            false
        } finally {
            inFlight.remove(game.key)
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
        val started = generation
        if (!isLoggedIn(app)) return key in available
        if (sidecar.state == StoreGameSidecar.STATE_UPDATING) {
            StoresState.post {
                if (started == generation && currentSidecar(key)?.state == StoreGameSidecar.STATE_UPDATING) {
                    available[key] = EpicUpdate("")
                }
            }
            return true
        }
        if (snapshot.isBlank()) return false
        val token = accessToken(app)
        val info = token?.let {
            fetchManifest(it, sidecar.extra["namespace"].orEmpty(), sidecar.extra["catalogItemId"].orEmpty(), sidecar.id)
        }
        if (started != generation) return false
        if (info == null) {
            checked.remove(key)
            return false
        }
        if (currentSidecar(key)?.installVersion == snapshot) {
            checked[key] = snapshot to nowMs
        }
        val update = evaluate(info.optString("buildVersion"), snapshot)
        StoresState.post {
            val current = currentSidecar(key)
            if (started == generation && current != null && current.installVersion == snapshot) {
                if (update != null) available[key] = update else available.remove(key)
            }
        }
        return update != null
    }
}
