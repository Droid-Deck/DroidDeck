package com.droiddeck.launcher.stores.humble

import android.content.Context
import android.content.Intent
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.InstalledStoreGame
import com.droiddeck.launcher.stores.LoginFlows
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreBackend
import com.droiddeck.launcher.stores.StoreFront
import com.droiddeck.launcher.stores.StoreInstallRoot
import com.droiddeck.launcher.stores.StoreLoginActivity
import com.droiddeck.launcher.stores.StoreSizes
import com.droiddeck.launcher.stores.StoresState
import com.droiddeck.launcher.stores.download.DownloadEntry
import com.droiddeck.launcher.stores.download.DownloadQueue
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

object HumbleBackend : StoreBackend {
    override val store: Store = Store.HUMBLE

    private val signOuts = AtomicInteger()

    init {
        LoginFlows.humbleFlow = { agent -> HumbleLogin(agent) }
    }

    override fun signIn(context: Context) {
        context.startActivity(
            Intent(context, StoreLoginActivity::class.java)
                .putExtra(StoreLoginActivity.EXTRA_STORE, store.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    override fun signOut(context: Context) {
        val app = context.applicationContext
        signOuts.incrementAndGet()
        val keep = HumblePrefs.get(app).all.keys.filter { it.startsWith("action_") || it.startsWith("store_front") }
        val prefs = HumblePrefs.get(app)
        prefs.edit().apply { prefs.all.keys.filter { it !in keep }.forEach { remove(it) } }.apply()
        HumbleAuth.clear(app)
        HumbleLibrary.clear(app)
        HumbleUpdates.clear(app)
        StoresState.post {
            StoresState.library.remove(store)
            StoresState.found.remove(store)
            StoresState.problems.remove(store)
            StoresState.status.remove(store)
        }
    }

    override fun syncLibrary(context: Context, force: Boolean) {
        val app = context.applicationContext
        if (force) HumbleLibrary.reset()
        Thread({
            HumbleLibrary.sync(app, force)
            HumbleUpdates.check(app)
            StoresState.shelves[store]?.let { s -> StoresState.post { StoresState.shelves[store] = StoreFront.markOwned(s, StoresState.library[store], ::sameGame) } }
        }, "humble-sync").start()
    }

    override fun loadShelves(context: Context, force: Boolean) {
        val app = context.applicationContext
        val account = signOuts.get()
        val front = HumbleStore.front(app)
        front.cached()?.let { s -> StoresState.post { StoresState.shelves[store] = StoreFront.markOwned(s, StoresState.library[store], ::sameGame) } }
        Thread({
            val shelves = front.shelves(force) ?: return@Thread
            StoresState.post { if (signOuts.get() == account) StoresState.shelves[store] = StoreFront.markOwned(shelves, StoresState.library[store], ::sameGame) }
        }, "humble-shelves").start()
    }

    override fun search(context: Context, query: String): List<CatalogItem> {
        val owned = StoresState.library[store].orEmpty()
        val mine = owned.filter { StoreFront.titleKey(it.title).contains(StoreFront.titleKey(query)) }
        val found = StoreFront.markOwned(HumbleStore.search(context, query), owned, ::sameGame)
        return (mine + found).distinctBy { it.id }
    }

    /** A store card and a library entry are the same game when their titles match once marks and punctuation are gone. */
    fun sameGame(card: CatalogItem, owned: CatalogItem): Boolean = StoreFront.titleKey(card.title) == StoreFront.titleKey(owned.title)

    override fun install(context: Context, item: CatalogItem, root: File) {
        val app = context.applicationContext
        if (!item.owned || item.extra[HumbleLibrary.ITEM_ID].isNullOrBlank()) {
            StoresState.logLine("Humble: \"${item.title}\" is not in the library, opening its page instead")
            return
        }
        val folder = StoreInstallRoot.folderFor(app, store, item.id, item.title, root)
        val entry = DownloadEntry(
            store, item.id, item.title, cover = item.tallImageUrl ?: item.imageUrl, bytesTotal = StoreSizes.size(item),
            location = StoreInstallRoot.labelFor(app, folder),
        )
        DownloadQueue.enqueue(app, entry) { HumbleInstaller(app, item, folder) }
    }

    override fun uninstall(context: Context, game: InstalledStoreGame) {}
}
