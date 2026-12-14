package com.droiddeck.launcher.stores.download

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoresState
import com.droiddeck.launcher.stores.xbox.XboxInstallReceipt
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future

object SavedQueue {
    private const val TAG = "StoreDownloads"
    private const val FILE = "store-queue.json"

    private class Wanted(val item: CatalogItem, val root: File?, val xboxAttempt: XboxInstallReceipt.Attempt?)
    private data class Restored(val item: CatalogItem, val root: File?, val paused: Boolean, val xboxStarted: Boolean)

    private val wanted = HashMap<String, Wanted>()
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "store-queue-save") }
    @Volatile private var app: Context? = null
    private var restored = false

    private fun key(item: CatalogItem) = "${item.store.id}:${item.id}"

    fun remember(context: Context, item: CatalogItem, root: File?) = remember(context, item, root, null)

    @Synchronized
    internal fun remember(context: Context, item: CatalogItem, root: File?, xboxAttempt: XboxInstallReceipt.Attempt?) {
        app = context.applicationContext
        wanted[key(item)] = Wanted(item, root, xboxAttempt)
    }

    internal fun remembered(key: String): CatalogItem? = synchronized(this) { wanted[key]?.item }

    internal fun resetForTest() {
        synchronized(this) {
            restored = false
            wanted.clear()
            app = null
        }
    }

    internal fun save(entries: List<DownloadEntry>): Future<Boolean>? {
        val context = app ?: return null
        val rows = synchronized(this) {
            entries.filter { it.isActive }.mapNotNull { e -> wanted[e.key]?.let { e to it } }
        }
        val out = JSONArray()
        for ((e, w) in rows) out.put(JSONObject().apply {
            put("paused", e.state == DownloadState.PAUSED)
            put("root", w.root?.absolutePath ?: "")
            put("item", itemJson(w.item))
            if (w.xboxAttempt?.started == true) put("xboxStarted", true)
        })
        return writer.submit(Callable {
            runCatching {
                val f = File(context.filesDir, FILE)
                val tmp = File(context.filesDir, "$FILE.tmp")
                tmp.writeText(out.toString())
                java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }.onFailure { Log.w(TAG, "could not save the queue", it) }.isSuccess
        })
    }

    fun restore(context: Context) {
        synchronized(this) { if (restored) return; restored = true }
        val app = context.applicationContext
        val rows = runCatching { JSONArray(File(app.filesDir, FILE).readText()) }.getOrNull()
        this.app = app
        rows ?: return
        Thread({
            val back = (0 until rows.length()).mapNotNull { i ->
                runCatching {
                    val o = rows.getJSONObject(i)
                    Restored(itemOf(o.getJSONObject("item")), o.optString("root").takeIf { it.isNotEmpty() }?.let(::File),
                        o.optBoolean("paused"), o.optBoolean("xboxStarted"))
                }.getOrNull()
            }
            if (back.isEmpty()) return@Thread
            StoresState.post {
                for ((item, root, paused, xboxStarted) in back) {
                    if (DownloadQueue.entry(key(item)) != null) continue
                    if (paused) DownloadQueue.holdPaused(key(item))
                    if (item.store == Store.GOG && item.extra.containsKey(com.droiddeck.launcher.stores.gog.GogMaintenance.OPERATION)) {
                        Thread({
                            runCatching { com.droiddeck.launcher.stores.gog.GogMaintenance.restore(app, item) }
                                .onFailure { DownloadQueue.recordFailed(app, DownloadEntry(item.store, item.id, item.title), it.message ?: "GOG recovery failed") }
                        }, "gog-restore").start()
                    } else StoresState.install(app, item, root, xboxStarted = xboxStarted)
                }
            }
        }, "store-queue-restore").start()
    }

    private fun itemJson(i: CatalogItem) = JSONObject().apply {
        put("store", i.store.id); put("id", i.id); put("title", i.title)
        put("image", i.imageUrl ?: ""); put("tall", i.tallImageUrl ?: "")
        i.logoUrl?.let { put("logo", it) }
        put("tags", i.tags); put("developer", i.developer); put("description", i.description)
        put("size", i.sizeBytes); put("owned", i.owned); put("subscription", i.subscription); put("free", i.isFree)
        put("extra", JSONObject(i.extra))
    }

    private fun itemOf(o: JSONObject): CatalogItem {
        val extra = o.optJSONObject("extra")
        return CatalogItem(
            store = Store.byId(o.getString("store")) ?: error("unknown store"),
            id = o.getString("id"), title = o.getString("title"),
            imageUrl = o.optString("image").ifEmpty { null }, tallImageUrl = o.optString("tall").ifEmpty { null },
            tags = o.optString("tags"), developer = o.optString("developer"), description = o.optString("description"),
            owned = o.optBoolean("owned", true), subscription = o.optBoolean("subscription"), isFree = o.optBoolean("free"), sizeBytes = o.optLong("size"),
            extra = extra?.keys()?.asSequence()?.associateWith { extra.getString(it) } ?: emptyMap(),
            logoUrl = o.optString("logo").ifEmpty { null },
        )
    }
}
