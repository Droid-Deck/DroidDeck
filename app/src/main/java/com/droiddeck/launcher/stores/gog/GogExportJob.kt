package com.droiddeck.launcher.stores.gog

import android.content.Context
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.StoreLanguage
import com.droiddeck.launcher.stores.download.DownloadQueue
import com.droiddeck.launcher.stores.download.DownloadStage
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Downloads an owned GOG game straight into [folder] for a port that reads its files from there, instead of installing
 * it in a store library and copying it. Nothing is registered: no sidecar, no launcher, no Library entry. The chunk
 * cache GOG's installer keeps in the folder is removed once the game is complete.
 */
internal class GogExportJob(private val app: Context, private val item: CatalogItem, private val folder: File, private val starting: () -> Unit = {}) : DownloadQueue.DownloadJob {
    private val cancelled = AtomicBoolean(false)
    @Volatile var writtenPaths: List<String> = emptyList()
        private set

    override fun run(handle: DownloadQueue.JobHandle): String? {
        writtenPaths = emptyList()
        handle.stage(DownloadStage.MANIFEST)
        val fresh = folder.list().isNullOrEmpty()
        if (!folder.isDirectory && !folder.mkdirs()) throw IllegalStateException("could not create $folder")
        val game = GogGame(item.id, item.title, item.imageUrl ?: "", item.description, item.developer, item.tags, 2, item.tallImageUrl, item.releaseDate, item.publisher)
        val language = item.extra[StoreLanguage.EXTRA] ?: StoreLanguage.preferredCode(app)
        var downloading = false
        val writing = AtomicBoolean(false)
        fun write() { if (!writing.get()) { starting(); writing.set(true) } }
        if (fresh) write()
        val result = GogDownloadManager.install(app, game, folder, object : GogDownloadManager.Callback {
            override fun onProgress(message: String, pct: Int) {
                when {
                    message.startsWith("Finishing") || message.startsWith("Extracting") -> { write(); handle.stage(DownloadStage.INSTALL, message) }
                    message.startsWith("Downloading") || message.startsWith("Verified") || message.startsWith("Resuming") -> {
                        write()
                        if (!downloading) { downloading = true; handle.stage(DownloadStage.DOWNLOAD, message) } else handle.progress(-1, -1, message)
                    }
                    else -> handle.stage(DownloadStage.MANIFEST, message)
                }
            }
            override fun onBytes(done: Long, total: Long, speedBps: Long) { write(); handle.progress(done, total, null, speedBps) }
            override fun onLog(line: String) { handle.log(line) }
            override fun onSizes(downloadBytes: Long, diskBytes: Long) { write(); handle.diskSize(diskBytes) }
            override fun onStage(stage: String, done: Long, total: Long, items: Int, itemsTotal: Int) {
                write()
                handle.stage(when (stage) { "check" -> DownloadStage.MANIFEST; "verify" -> DownloadStage.VERIFY; else -> DownloadStage.INSTALL })
                handle.stageProgress(done, total, items, itemsTotal, bytes = stage == "install")
            }
        }, cancelled, language) ?: return null
        if (cancelled.get()) return null
        File(folder, ".gog_chunks").deleteRecursively()
        writtenPaths = result.writtenPaths
        return folder.path
    }

    override fun cancel(deleteFiles: Boolean) {
        cancelled.set(true)
    }
}
