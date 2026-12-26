package com.droiddeck.launcher.stores.humble

import android.content.Context
import com.droiddeck.launcher.R
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreLibraryCache
import com.droiddeck.launcher.stores.StoreNet
import com.droiddeck.launcher.stores.StoresState
import com.droiddeck.launcher.stores.mergeItems
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The account's DRM-free games. Humble's library list does not say which entries are games, so each entry's page is read
 * once for its downloads (as Heroic does) and kept in [detailsFile]; later syncs read only entries not seen before.
 */
internal object HumbleLibrary {
    private const val THROTTLE_MS = 10 * 60 * 1000L
    private const val REFRESH_MS = 7 * 24 * 60 * 60 * 1000L
    private const val WORKERS = 4

    const val ITEM_ID = "itemId"
    const val DOWNLOADS = "downloads"
    const val BUILD = "build"

    private val runLock = Any()
    private var running = false
    private var pending = false
    private var pendingForced = false
    @Volatile private var syncedAt = 0L
    private val lock = Any()

    class Cached(val at: Long, val variants: List<HumbleVariant>, val image: String, val poster: String)

    private fun detailsFile(context: Context) = File(context.filesDir, "store-library/humble-details.json")

    fun loadDetails(context: Context): MutableMap<String, Cached> = readDetailsFile(context) ?: LinkedHashMap()

    /** The cached download lists; null when the file exists but could not be read, so callers can keep what they know. */
    private fun readDetailsFile(context: Context): MutableMap<String, Cached>? = synchronized(lock) {
        val out = LinkedHashMap<String, Cached>()
        val f = detailsFile(context)
        if (!f.exists()) return out
        val o = runCatching { JSONObject(f.readText()) }.getOrNull() ?: return null
        for (k in o.keys()) {
            val e = o.optJSONObject(k) ?: continue
            out[k] = Cached(e.optLong("at"), HumbleVariant.decode(e.optJSONArray("variants")?.toString()), e.optString("image"), e.optString("poster"))
        }
        out
    }

    /** Best effort: a cache that cannot be written (storage full) only means those pages are read again. */
    internal fun saveDetails(context: Context, details: Map<String, Cached>, session: Int) = synchronized(lock) {
        if (session != HumbleAuth.generation) return@synchronized
        runCatching { writeDetails(context, details) }.onFailure { StoresState.logLine("Humble: could not keep the download lists: ${it.javaClass.simpleName}") }
    }

    /**
     * Writes [updates] into the latest cached download lists under the details lock, keeping a newer record a [refresh]
     * wrote meanwhile (and any poster already found). Returns the merged lists, also when they could not be written.
     */
    internal fun mergeDetails(context: Context, updates: Map<String, Cached>, session: Int, base: Map<String, Cached> = emptyMap()): Map<String, Cached> = synchronized(lock) {
        val latest = readDetailsFile(context) ?: LinkedHashMap(base)
        for ((id, c) in updates) {
            val old = latest[id]
            if (old != null && old.at >= c.at) continue
            latest[id] = Cached(c.at, c.variants, c.image.ifBlank { old?.image.orEmpty() }, old?.poster?.takeIf { it.isNotEmpty() } ?: c.poster)
        }
        saveDetails(context, latest, session)
        latest
    }

    private const val RETRY = "retry_items"

    private fun retrying(context: Context): Set<String> = HumblePrefs.get(context).getStringSet(RETRY, null).orEmpty()

    private fun setRetrying(context: Context, ids: Set<String>, session: Int) = synchronized(lock) {
        if (session == HumbleAuth.generation) HumblePrefs.get(context).edit().putStringSet(RETRY, ids).commit()
    }

    /** Tests only: runs inside the details lock just before a write, to hold a write in progress. */
    @Volatile internal var beforeWrite: (() -> Unit)? = null

    /** Tests only: runs when an account switch starts dropping the old library, before it takes the details lock. */
    @Volatile internal var beforeForget: (() -> Unit)? = null

    private fun writeDetails(context: Context, details: Map<String, Cached>) {
        beforeWrite?.invoke()
        val o = JSONObject()
        for ((k, c) in details) o.put(k, JSONObject().put("at", c.at).put("variants", org.json.JSONArray(HumbleVariant.encode(c.variants))).put("image", c.image).put("poster", c.poster))
        val f = detailsFile(context)
        f.parentFile?.mkdirs()
        val tmp = File(f.path + ".tmp")
        tmp.writeText(o.toString())
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
    }

    fun clear(context: Context) {
        reset()
        synchronized(lock) { detailsFile(context).delete() }
    }

    /**
     * Drops another account's library after a sign-in replaced it, for the session that sign-in started only: a later
     * sign-in makes this a no-op, so a delayed cleanup never removes a newer account's data. It runs under the lock the
     * writers check the session under, so a write of the old account either lands before this or not at all.
     */
    fun forgetAccount(context: Context, session: Int) {
        beforeForget?.invoke()
        synchronized(lock) {
            if (session != HumbleAuth.generation) return
            reset()
            detailsFile(context).delete()
            HumblePrefs.get(context).edit().remove(RETRY).commit()
            StoreLibraryCache.clear(context, Store.HUMBLE)
        }
        HumbleUpdates.clear(context, session)
        StoresState.post {
            if (session != HumbleAuth.generation) return@post
            StoresState.library.remove(Store.HUMBLE)
            HumbleAuth.cleaned(session)
        }
    }

    fun reset() {
        syncedAt = 0L
    }

    /** One sync at a time; a request that arrives meanwhile runs once the current one ends, never lost between the two. */
    fun sync(context: Context, force: Boolean) {
        val app = context.applicationContext
        synchronized(runLock) {
            if (running) {
                pending = true
                pendingForced = pendingForced || force
                return
            }
            running = true
        }
        var next = force
        while (true) {
            runCatching { syncOnce(app, next) }.onFailure { StoresState.logLine("Humble: sync failed: ${it.javaClass.simpleName}") }
            synchronized(runLock) {
                if (!pending) {
                    running = false
                    return
                }
                next = pendingForced
                pending = false
                pendingForced = false
            }
        }
    }

    private enum class Details { COMPLETE, INCOMPLETE, EXPIRED }

    private fun syncOnce(app: Context, force: Boolean) {
        val session = HumbleAuth.generation
        fun current() = session == HumbleAuth.generation
        if (!HumbleAuth.signedIn(app)) {
            StoresState.post {
                if (!current()) return@post
                StoresState.status.remove(Store.HUMBLE)
                StoresState.problems[Store.HUMBLE] = app.getString(R.string.stores_sync_sign_in)
            }
            return
        }
        if (StoresState.library[Store.HUMBLE].isNullOrEmpty()) {
            StoreLibraryCache.load(app, Store.HUMBLE)?.takeIf { it.isNotEmpty() }?.let { cached ->
                StoresState.post { if (current() && StoresState.library[Store.HUMBLE].isNullOrEmpty()) StoresState.library[Store.HUMBLE] = cached }
            }
        }
        val have = StoresState.library[Store.HUMBLE].orEmpty()
        if (!force && have.isNotEmpty() && System.currentTimeMillis() - syncedAt < THROTTLE_MS) return
        StoresState.logLine("Humble: syncing the library (force=$force, ${have.size} games shown)")
        if (have.isEmpty()) StoresState.post { if (current()) StoresState.status[Store.HUMBLE] = app.getString(R.string.stores_sync_game_list) }
        val entries = try {
            HumbleApi.libraryItems(app)
        } catch (e: HumbleApi.SessionExpired) {
            expired(app, session)
            return
        } catch (e: Exception) {
            StoresState.logLine("Humble: library list failed: ${e.javaClass.simpleName} ${e.message.orEmpty().take(160)}")
            if (!current()) return
            val check = HumbleAuth.check(app)
            if (check.reached && check.email == null) expired(app, session) else failed(app, session)
            return
        }
        val cached = loadDetails(app)
        val now = System.currentTimeMillis()
        val retry = retrying(app)
        val stale = entries.filter { e ->
            val c = cached[e.itemId] ?: return@filter true
            e.itemId in retry || (force && now - c.at > REFRESH_MS)
        }
        val read = if (stale.isEmpty()) null else readDetails(app, entries, stale, cached, session)
        val outcome = read?.first ?: Details.COMPLETE
        if (outcome == Details.EXPIRED || !current()) return
        val details = read?.second ?: cached
        val items = items(entries, details)
        if (outcome == Details.INCOMPLETE) {
            syncedAt = 0L
            StoresState.logLine("Humble: some download lists could not be read; ${items.size} games so far, keeping the last full list")
            StoresState.post {
                if (!current()) return@post
                if (StoresState.library[Store.HUMBLE].isNullOrEmpty() && items.isNotEmpty()) StoresState.library[Store.HUMBLE] = items
                StoresState.status.remove(Store.HUMBLE)
                StoresState.problems[Store.HUMBLE] = app.getString(R.string.stores_sync_failed)
            }
            return
        }
        syncedAt = System.currentTimeMillis()
        StoresState.post {
            if (!current()) return@post
            StoresState.status.remove(Store.HUMBLE)
            StoresState.problems.remove(Store.HUMBLE)
            StoresState.library[Store.HUMBLE] = mergeItems(StoresState.library[Store.HUMBLE], items)
        }
        StoreLibraryCache.save(app, Store.HUMBLE, items) { current() }
        StoresState.logLine("Humble: ${entries.size} DRM-free entries, ${items.size} games")
        posters(app, items, details, session)
    }

    private fun failed(app: Context, session: Int) {
        StoresState.post {
            if (session != HumbleAuth.generation) return@post
            StoresState.status.remove(Store.HUMBLE)
            StoresState.problems[Store.HUMBLE] = app.getString(R.string.stores_sync_failed)
        }
    }

    private fun expired(app: Context, session: Int) {
        if (session != HumbleAuth.generation) return
        StoresState.logLine("Humble: the session has expired")
        HumbleAuth.markExpired(session)
        StoresState.post {
            if (session != HumbleAuth.generation) return@post
            StoresState.status.remove(Store.HUMBLE)
            StoresState.problems[Store.HUMBLE] = app.getString(R.string.stores_sync_sign_in)
        }
    }

    /**
     * Reads the stale entries' pages into [details]. COMPLETE only when every page was read; a refused session stops the
     * sync (EXPIRED), and a page that failed or a pool that ran out of time leaves the sync INCOMPLETE.
     */
    private fun readDetails(
        app: Context, entries: List<HumbleEntry>, stale: List<HumbleEntry>, cached: Map<String, Cached>, session: Int,
    ): Pair<Details, Map<String, Cached>> {
        val done = AtomicInteger()
        val expired = AtomicBoolean(false)
        val stopped = AtomicBoolean(false)
        val fetched = java.util.concurrent.ConcurrentHashMap<String, Cached>()
        val failed = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        fun usable() = !expired.get() && !stopped.get() && session == HumbleAuth.generation
        fun view(): Map<String, Cached> = cached + fetched
        val signedOut by lazy { HumbleApi.signedOut(app, session) }
        val pool = Executors.newFixedThreadPool(WORKERS)
        try {
            for (e in stale) pool.submit {
                if (!usable()) return@submit
                try {
                    val d = HumbleApi.downloads(app, e.itemId, session) { signedOut }
                    val image = e.image.ifBlank { d.item?.let(HumbleEntry::image).orEmpty() }
                    if (usable()) fetched[e.itemId] = Cached(System.currentTimeMillis(), d.variants, image, cached[e.itemId]?.poster.orEmpty())
                } catch (x: HumbleApi.SessionExpired) {
                    expired.set(true)
                } catch (x: Exception) {
                    failed.add(e.itemId)
                    if (x is HumbleApi.BrowserCheck) stopped.set(true)
                    StoresState.logLine("Humble: could not read the downloads of ${e.title}: ${x.javaClass.simpleName} ${x.message.orEmpty().take(120)}")
                }
                val n = done.incrementAndGet()
                if ((n % 10 == 0 || n == stale.size) && usable()) {
                    val partial = items(entries, view())
                    StoresState.post {
                        if (!usable()) return@post
                        StoresState.status[Store.HUMBLE] = app.getString(R.string.stores_sync_details, n, stale.size)
                        if (partial.isNotEmpty() && StoresState.library[Store.HUMBLE].isNullOrEmpty()) StoresState.library[Store.HUMBLE] = partial
                    }
                    if (usable()) mergeDetails(app, HashMap(fetched), session, cached)
                }
            }
            pool.shutdown()
            if (!pool.awaitTermination(2, TimeUnit.HOURS)) stopped.set(true)
        } finally {
            if (pool.shutdownNow().isNotEmpty()) stopped.set(true)
        }
        if (expired.get()) {
            expired(app, session)
            return Details.EXPIRED to cached
        }
        val merged = if (session == HumbleAuth.generation) mergeDetails(app, HashMap(fetched), session, cached) else view()
        val unread = stale.map { it.itemId }.filter { !fetched.containsKey(it) }.toSet()
        setRetrying(app, (retrying(app) - fetched.keys) + unread, session)
        val outcome = if (stopped.get() || failed.isNotEmpty() || unread.isNotEmpty()) Details.INCOMPLETE else Details.COMPLETE
        return outcome to merged
    }

    /** Rereads one entry's downloads, for an install or an update check; null when they could not be read for this session. */
    fun refresh(context: Context, itemId: String): List<HumbleVariant>? {
        val app = context.applicationContext
        val session = HumbleAuth.generation
        val d = try {
            HumbleApi.downloads(app, itemId)
        } catch (e: HumbleApi.SessionExpired) {
            HumbleAuth.markExpired(session)
            return null
        } catch (e: Exception) {
            StoresState.logLine("Humble: could not reread an item's downloads: ${e.javaClass.simpleName} ${e.message.orEmpty().take(120)}")
            return null
        }
        if (session != HumbleAuth.generation) return null
        synchronized(lock) {
            val details = loadDetails(app)
            val old = details[itemId]
            details[itemId] = Cached(System.currentTimeMillis(), d.variants, old?.image.orEmpty(), old?.poster.orEmpty())
            saveDetails(app, details, session)
        }
        return d.variants
    }

    fun items(entries: List<HumbleEntry>, details: Map<String, Cached>): List<CatalogItem> =
        entries.mapNotNull { e -> details[e.itemId]?.let { item(e, it) } }.distinctBy { it.id }.sortedBy { it.title.lowercase() }

    fun item(e: HumbleEntry, c: Cached): CatalogItem? {
        if (!HumbleBuilds.hasGame(c.variants)) return null
        val preferred = HumbleBuilds.preferred(c.variants)
        val wide = c.image.ifBlank { e.image }.ifBlank { null }
        val poster = c.poster.takeIf { it.startsWith("https://") }
        return CatalogItem(
            store = Store.HUMBLE, id = e.contentId, title = e.title,
            imageUrl = wide ?: poster, tallImageUrl = poster,
            tags = HumbleBuilds.platforms(c.variants).joinToString(","), owned = true,
            storeUrl = "${HumbleApi.LIBRARY}/content/${e.itemId}", description = e.subTitle,
            sizeBytes = preferred?.file?.size ?: 0L,
            extra = mapOf(ITEM_ID to e.itemId, DOWNLOADS to HumbleVariant.encode(c.variants)),
        )
    }

    /**
     * Stores found posters into the latest cached entries, so a poster lookup that ran alongside a [refresh] keeps the
     * newer download list and its time.
     */
    internal fun savePosters(context: Context, posters: Map<String, String>, session: Int) = synchronized(lock) {
        if (posters.isEmpty() || session != HumbleAuth.generation) return@synchronized
        val latest = loadDetails(context)
        for ((itemId, poster) in posters) latest[itemId]?.let { c -> latest[itemId] = Cached(c.at, c.variants, c.image, poster) }
        saveDetails(context, latest, session)
    }

    private const val POSTER_RETRY_MS = 6 * 60 * 60 * 1000L

    /** Games whose cover lookup failed, and when; they wait [POSTER_RETRY_MS] so the next ones in line get their turn. */
    private val posterFailed = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Tall covers from SteamGridDB for games without one, a few at a time after the list is shown. */
    private fun posters(app: Context, items: List<CatalogItem>, details: Map<String, Cached>, session: Int) {
        val now = System.currentTimeMillis()
        val missing = items.filter { item ->
            val id = item.extra[ITEM_ID] ?: return@filter false
            item.tallImageUrl == null && details[id]?.poster.isNullOrEmpty() && now - (posterFailed[id] ?: 0L) >= POSTER_RETRY_MS
        }.take(80)
        if (missing.isEmpty()) return
        val found = LinkedHashMap<String, String>()
        for (item in missing) {
            val itemId = item.extra[ITEM_ID] ?: continue
            val c = details[itemId] ?: continue
            if (c.poster.isNotEmpty()) continue
            if (session != HumbleAuth.generation) return
            val poster = StoreNet.sgdbPosterLookup(item.title)
            if (poster == null) {
                posterFailed[itemId] = System.currentTimeMillis()
                continue
            }
            posterFailed.remove(itemId)
            found[itemId] = poster.ifBlank { "-" }
        }
        if (found.isEmpty() || session != HumbleAuth.generation) return
        savePosters(app, found, session)
        val patched = items.map { item ->
            val poster = found[item.extra[ITEM_ID]]?.takeIf { it.startsWith("https://") } ?: return@map item
            item.copy(tallImageUrl = poster, imageUrl = item.imageUrl ?: poster)
        }
        StoreLibraryCache.save(app, Store.HUMBLE, patched) { session == HumbleAuth.generation }
        StoresState.post { if (session == HumbleAuth.generation) StoresState.library[Store.HUMBLE] = mergeItems(StoresState.library[Store.HUMBLE], patched) }
    }

    fun variants(item: CatalogItem): List<HumbleVariant> = HumbleVariant.decode(item.extra[DOWNLOADS])

    fun size(context: Context, item: CatalogItem): Long {
        val variants = variants(item)
        val chosen = item.extra[BUILD]?.let { HumbleBuilds.byId(variants, it) } ?: HumbleBuilds.preferred(variants)
        return chosen?.file?.size ?: 0L
    }
}
