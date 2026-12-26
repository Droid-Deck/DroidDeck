package com.droiddeck.launcher.stores

import android.content.Context
import android.util.Log
import androidx.compose.runtime.mutableStateMapOf
import com.droiddeck.launcher.frontend.InstallSize
import com.droiddeck.launcher.stores.amazon.AmazonApiClient
import com.droiddeck.launcher.stores.amazon.AmazonCredentialStore
import com.droiddeck.launcher.stores.amazon.AmazonManifest
import com.droiddeck.launcher.stores.amazon.AmazonPrefs
import com.droiddeck.launcher.stores.epic.EpicApiClient
import com.droiddeck.launcher.stores.epic.EpicCredentialStore
import com.droiddeck.launcher.stores.epic.EpicDownloadManager
import com.droiddeck.launcher.stores.epic.EpicInstallTags
import com.droiddeck.launcher.stores.epic.EpicPrefs
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

object StoreSizes {
    private const val TAG = "StoreSizes"

    val known = mutableStateMapOf<String, Long>()

    private val sizeRequests = ConcurrentHashMap<String, CompletableFuture<Long?>>()
    private val diskRequests = ConcurrentHashMap<String, CompletableFuture<Long?>>()
    private val pool = Executors.newFixedThreadPool(3, com.droiddeck.launcher.stores.download.DownloadQueue.workerFactory("sizes"))

    fun size(item: CatalogItem): Long = known[item.key] ?: item.sizeBytes

    private val NO_REMOTE_SIZE = setOf(Store.GOG, Store.XBOX, Store.BATTLENET, Store.UBISOFT, Store.ROCKSTAR)
    private val settled = mutableStateMapOf<String, Boolean>()

    // A size that can still arrive this session: not known yet, the store can report one, and no lookup came back empty.
    fun coming(item: CatalogItem): Boolean =
        item.accessible && item.sizeBytes <= 0 && item.store !in NO_REMOTE_SIZE && !known.containsKey(item.key) && settled[item.key] != true

    private val caches = ConcurrentHashMap<Store, SizeCache>()
    private fun cache(context: Context, store: Store) = caches.getOrPut(store) { SizeCache.forStore(context.applicationContext.filesDir, store) }

    fun request(context: Context, item: CatalogItem) {
        if (!item.accessible || item.sizeBytes > 0 || item.store == Store.GOG || known.containsKey(item.key)) return
        resolve(context, item).whenComplete { bytes, _ ->
            StoresState.post { if (bytes != null && bytes > 0) known[item.key] = bytes else settled[item.key] = true }
        }
    }

    fun resolve(context: Context, item: CatalogItem): CompletableFuture<Long?> {
        val available = known[item.key] ?: item.sizeBytes.takeIf { it > 0 }
        if (!item.accessible || item.store == Store.GOG || item.sizeBytes > 0) return CompletableFuture.completedFuture(available)
        if (available != null) return CompletableFuture.completedFuture(available)
        val app = context.applicationContext
        val version = item.extra["version"].orEmpty()
        return shared(sizeRequests, item.key) {
            CompletableFuture.supplyAsync({
                val cached = cache(app, item.store).get(item.id, version)
                val bytes = cached ?: runCatching { fetch(app, item) }
                    .onFailure { Log.w(TAG, "${item.key}: ${it.javaClass.simpleName}") }
                    .getOrNull()
                bytes?.takeIf { it > 0 }?.also {
                    cache(app, item.store).put(item.id, version, it)
                    when (item.store) {
                        Store.EPIC -> EpicPrefs.get(app).edit().putLong("size_${item.id}", it).apply()
                        Store.AMAZON -> AmazonPrefs.get(app).edit().putLong("size_${item.id}", it).apply()
                        Store.ITCH, Store.GAMEJOLT, Store.HUMBLE -> {}
                        Store.EA -> com.droiddeck.launcher.stores.ea.EaPrefs.get(app).edit().putLong("size_${item.id}", it).apply()
                        Store.GOG, Store.XBOX, Store.BATTLENET, Store.UBISOFT, Store.ROCKSTAR, Store.STEAM -> {}
                    }
                }
            }, pool).exceptionally { error ->
                Log.w(TAG, "${item.key}: size resolution failed", error)
                null
            }
        }
    }

    internal fun shared(
        requests: ConcurrentHashMap<String, CompletableFuture<Long?>>,
        key: String,
        start: () -> CompletableFuture<Long?>,
    ): CompletableFuture<Long?> {
        var created: CompletableFuture<Long?>? = null
        val shared = requests.computeIfAbsent(key) { CompletableFuture<Long?>().also { created = it } }
        if (created === shared) {
            val source = runCatching(start).getOrElse { failure ->
                CompletableFuture<Long?>().apply { completeExceptionally(failure) }
            }
            shared.whenComplete { _, _ ->
                if (shared.isCancelled) {
                    requests.remove(key, shared)
                    source.cancel(false)
                }
            }
            source.whenComplete { bytes, error ->
                if (bytes == null) requests.remove(key, shared)
                if (error != null) shared.completeExceptionally(error) else shared.complete(bytes)
            }
        }
        return shared
    }

    val onDisk = mutableStateMapOf<String, Long>()
    private val diskVersions = ConcurrentHashMap<String, String>()

    private fun diskVersion(game: InstalledStoreGame) =
        "disk:v2:${game.sidecar.installedAt}:${game.sidecar.installVersion}:${game.folder.absolutePath}"

    fun requestDisk(context: Context, key: String, game: InstalledStoreGame) {
        resolveDisk(context, key, game).thenAccept { bytes ->
            if (bytes != null) StoresState.post {
                if (diskVersions[key] == diskVersion(game)) onDisk[key] = bytes
            }
        }
    }

    fun resolveDisk(context: Context, key: String, game: InstalledStoreGame): CompletableFuture<Long?> {
        val version = diskVersion(game)
        val previous = diskVersions.put(key, version)
        if (previous == version) {
            onDisk[key]?.let { return CompletableFuture.completedFuture(it) }
        } else {
            if (previous != null) diskRequests.remove("$key:$previous")?.cancel(false)
            onDisk.remove(key)
        }
        val app = context.applicationContext
        return shared(diskRequests, "$key:$version") {
            InstallSize.submit { cancelled ->
                val c = cache(app, game.sidecar.store)
                val id = "disk:${game.sidecar.id}"
                c.get(id, version) ?: InstallSize.measure(game.folder, cancelled = cancelled)?.also { c.put(id, version, it) }
            }
        }
    }

    private fun fetch(context: Context, item: CatalogItem): Long { return when (item.store) {
        Store.EPIC -> {
            val token = EpicCredentialStore.getValidAccessToken(context) ?: return 0L
            val ns = item.extra["namespace"].orEmpty()
            val catalogItemId = item.extra["catalogItemId"].orEmpty()
            if (ns.isEmpty() || catalogItemId.isEmpty()) return 0L
            val json = EpicApiClient.getManifestApiJson(token, ns, catalogItemId, item.id) ?: return 0L
            val bytes = EpicDownloadManager.downloadManifest(json, EpicDownloadManager.parseCdnUrls(json)) ?: return 0L
            val manifest = EpicDownloadManager.parseManifest(bytes) ?: return 0L
            EpicDownloadManager.resolveInstallFiles(
                manifest,
                EpicInstallTags.tagsFor(StoreLanguage.localeFor(null, context)),
            ).sumOf { it.fileSize() }
        }
        Store.AMAZON -> {
            val token = AmazonCredentialStore.getValidAccessToken(context) ?: return 0L
            val entitlement = item.extra["entitlementId"].orEmpty().ifEmpty { return 0L }
            val spec = AmazonApiClient.getGameDownload(token, entitlement) ?: return 0L
            val bytes = AmazonApiClient.getBytes(AmazonApiClient.appendPath(spec.downloadUrl, "manifest.proto"), token) ?: return 0L
            AmazonManifest.parse(bytes).totalInstallSize
        }
        Store.EA -> com.droiddeck.launcher.stores.ea.EaSizes.size(context, item)
        Store.GOG, Store.XBOX, Store.BATTLENET, Store.UBISOFT, Store.ROCKSTAR -> 0L
        Store.ITCH -> com.droiddeck.launcher.stores.itch.ItchLibrary.size(context, item)
        Store.GAMEJOLT -> com.droiddeck.launcher.stores.gamejolt.GameJoltBuilds.size(context, item)
        Store.HUMBLE -> com.droiddeck.launcher.stores.humble.HumbleLibrary.size(context, item)
        Store.STEAM -> com.droiddeck.launcher.stores.steam.SteamStore.plannedBytes(context, item)
    } }
}
