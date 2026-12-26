package com.droiddeck.launcher.stores

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.R
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.runtime.WindowsClient
import com.droiddeck.launcher.stores.download.DownloadEntry
import com.droiddeck.launcher.stores.download.DownloadQueue
import com.droiddeck.launcher.stores.download.DownloadStage
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

internal class SetupDownload(
    private val app: Context,
    private val client: WindowsClient,
) : DownloadQueue.DownloadJob {
    private val cancelled = AtomicBoolean(false)
    @Volatile private var connection: HttpURLConnection? = null

    override fun run(handle: DownloadQueue.JobHandle): String? {
        try {
            val result = download(handle)
            settle(app, client, result != null)
            return result
        } catch (t: Throwable) {
            settle(app, client, false)
            throw t
        }
    }

    private fun download(handle: DownloadQueue.JobHandle): String? {
        handle.stage(DownloadStage.DOWNLOAD)
        if (!LinuxRuntime.isInstalled(app)) throw IllegalStateException(app.getString(R.string.epic_client_no_runtime))
        val file = client.setup(app)
        val partial = File(file.path + ".part")
        file.parentFile?.mkdirs()
        var attempt = 0
        while (!cancelled.get()) {
            try {
                fetch(partial, handle)
                if (cancelled.get()) break
                if (!WindowsClient.setupReady(partial)) throw IOException("not a Windows program")
                if (!partial.renameTo(file)) throw IOException("could not keep the installer")
                Log.i(TAG, "${client.store.label}'s installer downloaded")
                client.openFetched()
                StoresState.post { StoresState.notifyLibraryChanged(app) }
                return file.absolutePath
            } catch (e: IOException) {
                partial.delete()
                if (cancelled.get()) break
                attempt++
                handle.log("${client.store.label} installer attempt $attempt: ${e.message ?: e.javaClass.simpleName}")
                if (attempt >= ATTEMPTS) throw IllegalStateException(app.getString(R.string.epic_client_download_failed, e.message ?: e.javaClass.simpleName))
                val until = System.currentTimeMillis() + (2_000L shl (attempt - 1))
                while (System.currentTimeMillis() < until && !cancelled.get()) Thread.sleep(100)
            }
        }
        partial.delete()
        return null
    }

    private fun fetch(partial: File, handle: DownloadQueue.JobHandle) {
        val conn = (URL(client.installerUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "DroidDeck")
        }
        connection = conn
        try {
            if (conn.responseCode != 200) throw IOException("HTTP ${conn.responseCode}")
            if (conn.url.protocol != "https") throw IOException("not served over HTTPS")
            val total = conn.contentLengthLong
            var done = 0L
            conn.inputStream.use { input ->
                FileOutputStream(partial).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (!cancelled.get()) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        handle.progress(done, total)
                    }
                    out.fd.sync()
                }
            }
            if (!cancelled.get() && total > 0 && done != total) throw IOException("the download ended early")
        } finally {
            connection = null
            runCatching { conn.disconnect() }
        }
    }

    override fun cancel(deleteFiles: Boolean) {
        cancelled.set(true)
        runCatching { connection?.disconnect() }
    }

    companion object {
        private const val TAG = "SetupDownload"
        private const val ATTEMPTS = 4

        fun openOrFetch(app: Context, client: WindowsClient, since: Long) {
            client.requestFetch(since)
            if (client.installed(app) || WindowsClient.setupReady(client.setup(app))) {
                client.openFetched()
                settle(app, client, true)
                return
            }
            StoresState.post {
                if (DownloadQueue.isActive(client.downloadKey)) return@post
                val entry = DownloadEntry(
                    client.store, client.downloadId, app.getString(client.nameRes),
                    location = StoreInstallRoot.labelFor(app, client.setup(app)),
                )
                DownloadQueue.enqueue(app, entry) { SetupDownload(app, client) }
                StoresState.openDownloads = true
            }
        }

        internal fun settle(app: Context, client: WindowsClient, success: Boolean) {
            if (client.store == Store.NEXON) {
                if (success) {
                    val saved = try {
                        StoreAccounts.write(app, client.store, org.json.JSONObject().put("display_name", client.store.label))
                    } catch (e: IOException) {
                        false
                    }
                    if (!saved) StoresState.logLine("${client.store.label}: account marker could not be saved")
                } else StoreAccounts.clear(app, client.store)
                StoresState.refresh(app)
            }
        }
    }
}
