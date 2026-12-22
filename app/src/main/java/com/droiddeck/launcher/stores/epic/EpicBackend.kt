package com.droiddeck.launcher.stores.epic

import android.content.Context
import android.content.Intent
import com.droiddeck.launcher.R
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.EpicLaunchSupport
import com.droiddeck.launcher.stores.InstalledStoreGame
import com.droiddeck.launcher.stores.LoginFlows
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreBackend
import com.droiddeck.launcher.stores.StoreGameSidecar
import com.droiddeck.launcher.stores.StoreInstallRoot
import com.droiddeck.launcher.stores.StoreLoginActivity
import com.droiddeck.launcher.stores.StoresState
import com.droiddeck.launcher.stores.download.DownloadEntry
import com.droiddeck.launcher.stores.download.DownloadQueue
import com.droiddeck.launcher.stores.mergeItems
import java.io.File

object EpicBackend : StoreBackend, EpicLaunchSupport {
    override val store: Store = Store.EPIC

    init {
        LoginFlows.epicFlow = { EpicLogin.create() }
    }

    override fun signIn(context: Context) {
        context.startActivity(
            Intent(context, StoreLoginActivity::class.java)
                .putExtra(StoreLoginActivity.EXTRA_STORE, store.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    override fun signOut(context: Context) {
        runCatching { EpicLibrary.forget(context) }
        runCatching { EpicClient.signOut(context) }
        EpicClient.forgetWebSignIn()
    }

    override fun syncLibrary(context: Context, force: Boolean) {
        val app = context.applicationContext
        Thread({
            val cached = EpicLibrary.cached(app).map { EpicLibrary.toCatalogItem(app, it) }
            val quiet = cached.isNotEmpty() && !force
            StoresState.post {
                if (cached.isNotEmpty()) StoresState.library[store] = mergeItems(StoresState.library[store], cached)
                if (!quiet) StoresState.status[store] = app.getString(R.string.stores_sync_library)
            }
            val result = EpicLibrary.sync(app, force) { line -> if (!quiet) StoresState.post { StoresState.status[store] = line } }
            val fresh = if (result == EpicLibrary.SyncResult.Throttled) EpicLibrary.cached(app).map { EpicLibrary.toCatalogItem(app, it) } else cached
            StoresState.post {
                StoresState.status.remove(store)
                when (result) {
                    is EpicLibrary.SyncResult.Ok -> {
                        StoresState.library[store] = mergeItems(StoresState.library[store], result.games.map { EpicLibrary.toCatalogItem(app, it) })
                        StoresState.problems.remove(store)
                    }
                    is EpicLibrary.SyncResult.Failed -> StoresState.problems[store] = result.message
                    EpicLibrary.SyncResult.NotLoggedIn -> StoresState.problems[store] = StoresState.notSignedInLine(store)
                    EpicLibrary.SyncResult.Throttled -> if (fresh.isNotEmpty()) StoresState.library[store] = mergeItems(StoresState.library[store], fresh)
                    EpicLibrary.SyncResult.Busy -> {}
                }
            }
        }, "epic-sync").start()
    }

    override fun loadShelves(context: Context, force: Boolean) {
        val app = context.applicationContext
        EpicShelves.cached(app)?.let { s -> StoresState.post { StoresState.shelves[store] = EpicShelves.markOwned(s, StoresState.library[store]) } }
        Thread({
            val shelves = runCatching { EpicShelves.featured(app, force) }.getOrNull()
            if (shelves != null) StoresState.post { StoresState.shelves[store] = EpicShelves.markOwned(shelves, StoresState.library[store]) }
        }, "epic-shelves").start()
    }

    override fun resolveStoreUrl(context: Context, item: CatalogItem): String? = EpicLibrary.resolveStoreUrl(context, item)

    override fun install(context: Context, item: CatalogItem, root: java.io.File) {
        val app = context.applicationContext
        if (item.extra["namespace"].isNullOrEmpty() || item.extra["catalogItemId"].isNullOrEmpty()) {
            StoresState.logLine("Epic: \"${item.title}\" is not in your library")
            return
        }
        val folder = StoreInstallRoot.folderFor(app, Store.EPIC, item.id, item.title, root)
        val entry = DownloadEntry(
            Store.EPIC, item.id, item.title, cover = item.imageUrl, bytesTotal = item.sizeBytes,
            location = StoreInstallRoot.labelFor(app, folder),
        )
        val launcher = item.extra["thirdPartyManagedApp"].orEmpty()
        if (launcher.isNotBlank()) {
            DownloadQueue.recordFailed(app, entry, app.getString(R.string.epic_third_party_managed, launcher))
            return
        }
        DownloadQueue.enqueue(app, entry) { EpicInstaller(app, item, folder) }
    }

    override fun uninstall(context: Context, game: InstalledStoreGame) {
        epicInstallFileList(context.applicationContext, game.sidecar.id).delete()
    }

    override fun exchangeCode(context: Context): String? {
        val token = EpicCredentialStore.getValidAccessToken(context) ?: return null
        return EpicApiClient.exchangeCode(token)
    }

    override fun requiresOwnershipToken(context: Context, namespace: String, catalogItemId: String): Boolean? {
        val token = EpicCredentialStore.getValidAccessToken(context) ?: return null
        return EpicApiClient.requiresOwnershipToken(token, namespace, catalogItemId)
    }

    override fun ownershipToken(context: Context, namespace: String, catalogItemId: String): ByteArray? {
        val token = EpicCredentialStore.getValidAccessToken(context) ?: return null
        val account = EpicCredentialStore.load(context)?.accountId?.ifEmpty { null } ?: return null
        return EpicApiClient.ownershipToken(token, account, namespace, catalogItemId)
    }

    override fun launchArgsKnown(sidecar: StoreGameSidecar): Boolean = EpicClientLibrary.launchArgsKnown(sidecar)

    override fun launchArgs(context: Context, folder: File, sidecar: StoreGameSidecar): StoreGameSidecar? {
        val args = EpicClientLibrary.launchArgs(folder, sidecar) { EpicCredentialStore.getValidAccessToken(context) }
        StoresState.logLine("Epic: launch arguments for ${sidecar.id}: ${args?.size ?: "not read"}")
        if (args == null) return null
        return StoreGameSidecar.update(folder) { current ->
            current.takeIf { it.store == Store.EPIC && it.id == sidecar.id }?.let { EpicClientLibrary.withLaunchArgsOf(sidecar, it, args) }
        }
    }

    override fun signInExpired(context: Context): Boolean = EpicCredentialStore.expired(context)
}
