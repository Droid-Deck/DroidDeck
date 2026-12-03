package com.droiddeck.launcher.stores.nexon

import android.content.Context
import com.droiddeck.launcher.runtime.Nexon
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.InstalledStoreGame
import com.droiddeck.launcher.stores.SetupDownload
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreAccounts
import com.droiddeck.launcher.stores.StoreBackend
import com.droiddeck.launcher.stores.StoreShelves
import com.droiddeck.launcher.stores.StoresState
import org.json.JSONObject
import java.io.File

object NexonBackend : StoreBackend {
    override val store: Store = Store.NEXON

    override fun signIn(context: Context) {
        val app = context.applicationContext
        Thread({
            StoreAccounts.write(app, store, JSONObject().put("display_name", store.label))
            StoresState.refresh(app)
            SetupDownload.openOrFetch(app, Nexon.CLIENT)
        }, "nexon-sign-in").start()
    }

    override fun signOut(context: Context) {
        StoreAccounts.clear(context, store)
        StoresState.post { StoresState.shelves.remove(store); StoresState.found.remove(store) }
    }

    override fun syncLibrary(context: Context, force: Boolean) {
        StoresState.post { StoresState.library[store] = emptyList() }
    }

    override fun loadShelves(context: Context, force: Boolean) {
        StoresState.post { StoresState.shelves[store] = StoreShelves() }
    }

    override fun install(context: Context, item: CatalogItem, root: File) = Nexon.CLIENT.open()

    override fun uninstall(context: Context, game: InstalledStoreGame) = Nexon.CLIENT.open()
}
