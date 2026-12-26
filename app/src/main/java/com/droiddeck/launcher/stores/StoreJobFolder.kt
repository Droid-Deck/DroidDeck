package com.droiddeck.launcher.stores

import android.content.Context
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal class StoreJobFolder(private val app: Context, private val item: CatalogItem, private val root: File) {
    private var claimed: File? = null
    private val writing = ReentrantLock()

    fun <T> whileWriting(block: () -> T): T = writing.withLock(block)

    fun claim(cancelled: () -> Boolean): File? = StoreGameSidecar.withoutUpdates {
        if (cancelled()) return@withoutUpdates null
        StoreInstallRoot.folderFor(app, item.store, item.id, item.title, root).also {
            StoreInstalls.beginOwn(it, item.store, item.id, item.title, item.tallImageUrl ?: item.imageUrl, item.imageUrl)
            claimed = it
        }
    }

    fun discard() {
        val folder = StoreGameSidecar.withoutUpdates { claimed ?: StoreInstallRoot.recordedFolder(app, item.store, item.id, root) } ?: return
        StoreInstalls.discard(app, folder, emptyList()) { whileWriting { StoreInstalls.isOwn(folder, item.store, item.id) } }
    }
}
