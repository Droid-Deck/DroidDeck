package com.droiddeck.launcher.stores

import android.content.Context
import java.io.File

internal class StoreJobFolder(private val app: Context, private val item: CatalogItem, private val root: File) {
    private var claimed: File? = null

    fun claim(cancelled: () -> Boolean): File? = StoreGameSidecar.withoutUpdates {
        if (cancelled()) return@withoutUpdates null
        StoreInstallRoot.folderFor(app, item.store, item.id, item.title, root).also {
            StoreInstalls.beginOwn(it, item.store, item.id, item.title, item.tallImageUrl ?: item.imageUrl, item.imageUrl)
            claimed = it
        }
    }

    fun discard() {
        val folder = StoreGameSidecar.withoutUpdates { claimed ?: StoreInstallRoot.recordedFolder(app, item.store, item.id) } ?: return
        StoreInstalls.discard(app, folder, emptyList()) { StoreInstalls.isOwn(folder, item.store, item.id) }
    }
}
