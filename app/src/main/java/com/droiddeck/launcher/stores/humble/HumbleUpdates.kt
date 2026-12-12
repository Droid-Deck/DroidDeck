package com.droiddeck.launcher.stores.humble

import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.droiddeck.launcher.R
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.InstalledStoreGame
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import com.droiddeck.launcher.stores.StoresState
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/** A newer file for an installed game, found by its MD5 no longer matching the one Humble lists. */
internal class HumbleUpdate(val buildId: String, val md5: String, val filename: String, val size: Long)

internal object HumbleUpdates {
    private const val KEY_AT = "updates_checked_at"
    private const val KEY_FOUND = "updates_found"
    private const val THROTTLE_MS = 6 * 60 * 60 * 1000L
    private const val GAP_MS = 1_000L

    val available = mutableStateMapOf<String, HumbleUpdate>()
    var checkingKey by mutableStateOf<String?>(null)
        private set

    private val running = AtomicBoolean(false)
    private val restored = AtomicBoolean(false)
    @Volatile private var generation = 0

    internal fun evaluate(variants: List<HumbleVariant>?, sidecar: StoreGameSidecar): HumbleUpdate? {
        if (variants.isNullOrEmpty()) return null
        val platform = if (sidecar.extra[StoreGameSidecar.PLATFORM] == StoreGameSidecar.LINUX) "linux" else "windows"
        val next = HumbleBuilds.successor(variants, platform, sidecar.extra["variant"].orEmpty(), sidecar.extra["file"].orEmpty()) ?: return null
        val have = sidecar.extra["md5"].orEmpty().ifBlank { sidecar.installVersion }
        if (next.file.md5.isBlank() || next.file.md5.equals(have, ignoreCase = true)) return null
        return HumbleUpdate(next.id, next.file.md5, next.file.filename, next.file.size)
    }

    internal fun encode(found: Map<String, HumbleUpdate>): String = JSONObject().also { out ->
        for ((key, u) in found) out.put(key, JSONObject().put("buildId", u.buildId).put("md5", u.md5).put("filename", u.filename).put("size", u.size))
    }.toString()

    internal fun decode(raw: String?): Map<String, HumbleUpdate> {
        val json = runCatching { JSONObject(raw.orEmpty()) }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<String, HumbleUpdate>()
        for (key in json.keys()) {
            val u = json.optJSONObject(key) ?: continue
            val id = u.optString("buildId")
            if (id.isBlank()) continue
            out[key] = HumbleUpdate(id, u.optString("md5"), u.optString("filename"), u.optLong("size"))
        }
        return out
    }

    private fun restore(app: Context) {
        if (!restored.compareAndSet(false, true)) return
        val started = generation
        val saved = decode(HumblePrefs.get(app).getString(KEY_FOUND, null))
        StoresState.post {
            if (started != generation) return@post
            for ((k, v) in saved) if (k !in available) available[k] = v
        }
    }

    private fun save(app: Context) {
        HumblePrefs.get(app).edit().putString(KEY_FOUND, encode(available.toMap())).apply()
    }

    private fun snapshot(game: InstalledStoreGame): String = game.sidecar.installVersion + "|" + game.sidecar.extra[HumbleLibrary.BUILD].orEmpty()

    fun check(context: Context) {
        val app = context.applicationContext
        if (!running.compareAndSet(false, true)) return
        val started = generation
        val account = HumbleAuth.generation
        Thread({
            try {
                restore(app)
                val prefs = HumblePrefs.get(app)
                if (System.currentTimeMillis() - prefs.getLong(KEY_AT, 0L) < THROTTLE_MS) return@Thread
                if (!HumbleAuth.signedIn(app)) return@Thread
                val games = StoresState.installed.toList().filter { it.sidecar.store == Store.HUMBLE && it.sidecar.isInstalled }
                val found = LinkedHashMap<String, HumbleUpdate>()
                val answered = HashSet<String>()
                val seen = HashMap<String, String>()
                var failed = false
                games.forEachIndexed { i, game ->
                    if (i > 0) Thread.sleep(GAP_MS)
                    seen[game.key] = snapshot(game)
                    val itemId = game.sidecar.extra[HumbleLibrary.ITEM_ID].orEmpty()
                    val variants = if (itemId.isBlank()) null else HumbleLibrary.refresh(app, itemId)
                    if (variants == null) failed = true
                    else {
                        answered += game.key
                        evaluate(variants, game.sidecar)?.let { found[game.key] = it }
                    }
                }
                if (started != generation || account != HumbleAuth.generation) return@Thread
                StoresState.post {
                    if (started != generation || account != HumbleAuth.generation) return@post
                    for (k in answered) {
                        val now = StoresState.installed.firstOrNull { it.key == k } ?: continue
                        if (seen[k] != snapshot(now)) continue
                        val u = found[k]
                        if (u != null) available[k] = u else available.remove(k)
                    }
                    save(app)
                }
                if (!failed && started == generation && account == HumbleAuth.generation) prefs.edit().putLong(KEY_AT, System.currentTimeMillis()).apply()
                StoresState.logLine("Humble: checked ${games.size} installed games, ${found.size} with updates")
            } finally {
                running.set(false)
            }
        }, "humble-updates").start()
    }

    fun checkGame(context: Context, game: InstalledStoreGame) {
        val app = context.applicationContext
        if (checkingKey != null) return
        checkingKey = game.key
        val started = generation
        val account = HumbleAuth.generation
        val before = snapshot(game)
        Thread({
            try {
                val itemId = game.sidecar.extra[HumbleLibrary.ITEM_ID].orEmpty()
                val variants = if (itemId.isBlank()) null else HumbleLibrary.refresh(app, itemId)
                val found = evaluate(variants, game.sidecar)
                StoresState.post {
                    if (started != generation || account != HumbleAuth.generation) return@post
                    val now = StoresState.installed.firstOrNull { it.key == game.key }
                    if (variants != null && now != null && snapshot(now) == before) {
                        if (found != null) available[game.key] = found else available.remove(game.key)
                        save(app)
                    }
                    val text = when {
                        variants == null -> app.getString(R.string.stores_sync_failed)
                        found != null -> app.getString(R.string.stores_itch_updates_found, 1)
                        else -> app.getString(R.string.upd_current_status)
                    }
                    Toast.makeText(app, text, Toast.LENGTH_SHORT).show()
                }
                StoresState.logLine("Humble: checked ${game.sidecar.title}, ${if (found != null) "update available" else "up to date"}")
            } finally {
                StoresState.post { checkingKey = null }
            }
        }, "humble-update-check").start()
    }

    fun start(context: Context, game: InstalledStoreGame, update: HumbleUpdate) {
        val app = context.applicationContext
        if (StoresState.uninstalling.containsKey(game.key)) return
        val root = game.folder.parentFile?.parentFile ?: return
        StoresState.install(app, itemFor(game, update.buildId), root)
    }

    /** The library card an installed game is reinstalled from, falling back to its install record. */
    fun itemFor(game: InstalledStoreGame, buildId: String): CatalogItem {
        val s = game.sidecar
        val known = StoresState.library[Store.HUMBLE].orEmpty().firstOrNull { it.id == s.id }
        val base = known ?: CatalogItem(Store.HUMBLE, s.id, s.title, s.hero, tallImageUrl = s.cover, owned = true,
            extra = mapOf(HumbleLibrary.ITEM_ID to s.extra[HumbleLibrary.ITEM_ID].orEmpty()))
        return base.copy(extra = base.extra + (HumbleLibrary.BUILD to buildId))
    }

    fun applied(context: Context, key: String) {
        val app = context.applicationContext
        StoresState.post {
            available.remove(key)
            save(app)
        }
    }

    fun clear(context: Context) {
        val app = context.applicationContext
        generation++
        HumblePrefs.get(app).edit().remove(KEY_AT).remove(KEY_FOUND).apply()
        StoresState.post { available.clear() }
    }
}
