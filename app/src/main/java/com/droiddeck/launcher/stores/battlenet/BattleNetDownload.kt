package com.droiddeck.launcher.stores.battlenet

import android.content.Context
import com.droiddeck.launcher.R
import com.droiddeck.launcher.runtime.BattleNet
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import com.droiddeck.launcher.stores.StoreInstalls
import com.droiddeck.launcher.stores.StoresState
import com.droiddeck.launcher.stores.amazon.AmazonNative
import com.droiddeck.launcher.stores.download.DownloadQueue
import com.droiddeck.launcher.stores.download.DownloadStage
import com.droiddeck.launcher.stores.download.StoreDownloadTier
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Installs, updates or repairs a Battle.net game from Blizzard's CDN with the store engine. */
internal class BattleNetDownload(
    private val app: Context,
    private val item: CatalogItem,
    private val folder: File,
) : DownloadQueue.DownloadJob {
    private val cancelled = AtomicBoolean(false)

    /** An update of a folder the Battle.net Agent installed: its files are the player's, whatever happens to this job. */
    // A folder holding a build with no record from this store's engine is the Agent's own install; one the
    // engine began (an INSTALLING record) is its to clean up.
    private val adopting = BattleNetInstall.updateFolder(item) != null ||
        (File(folder, BattleNetInstall.BUILD_INFO).isFile && StoreGameSidecar.read(folder)?.store != Store.BATTLENET)

    private val lock = Any()
    private val stopped = java.util.concurrent.CountDownLatch(1)
    private var started = false
    private var committing = false

    override fun run(handle: DownloadQueue.JobHandle): String? {
        synchronized(lock) {
            // The queue's own flag too: a cancel that came before this job was attached never reached cancel().
            if (cancelled.get() || handle.isCancelled) return null
            started = true
        }
        try {
            return install(handle)
        } finally {
            stopped.countDown()
        }
    }

    private fun install(handle: DownloadQueue.JobHandle): String? {
        val title = BattleNet.title(item.id) ?: throw IllegalStateException(app.getString(R.string.bnet_dl_failed, item.id))
        val product = title.product ?: throw IllegalStateException(app.getString(R.string.bnet_dl_failed, item.id))
        handle.stage(DownloadStage.MANIFEST, app.getString(R.string.bnet_dl_starting))
        val previous = StoreGameSidecar.read(folder)
        val cover = item.tallImageUrl ?: item.imageUrl
        if (previous == null && !adopting) StoreInstalls.begin(folder, Store.BATTLENET, title.uid, item.title, cover, item.imageUrl)
        if (cancelled.get()) return null
        // An update stays on the branch that is installed (the record's, else .build.info's); the account's
        // region is for a new install.
        val installed = previous?.extra?.get(REGION)
            ?: runCatching { BattleNetInstall.branchOf(File(folder, BattleNetInstall.BUILD_INFO).readText()) }.getOrNull()
        if (needsInstalledBranch(item, folder, previous?.isInstalled == true) && installed == null) {
            throw IllegalStateException(app.getString(R.string.bnet_dl_failed, "the installed branch is unknown"))
        }
        val region = installed ?: BattleNetAuth.account(app)?.region ?: BattleNetAuth.defaultRegion()
        // An update keeps the language the game is installed in; only a new install takes the device's.
        val installedLocale = BattleNetInstall.installedLocale(folder, previous?.extra?.get(LOCALE))
        if (needsInstalledBranch(item, folder, previous?.isInstalled == true) && installedLocale == null) {
            throw IllegalStateException(app.getString(R.string.bnet_dl_failed, "the installed language is unknown"))
        }
        val locale = installedLocale ?: BattleNetInstall.localeTag(app)
        val tier = StoreDownloadTier.current(app)
        handle.log("battlenet: \"${item.title}\" product=$product region=$region locale=$locale tier=${tier.id}")
        val request = JSONObject()
            .put("product", product)
            .put("uid", title.uid)
            .put("region", region)
            .put("locale", locale)
            .put("keepLocale", installedLocale != null)
            .put("gameDir", folder.absolutePath)
            .put("maxWorkers", tier.networkWindow.coerceIn(1, 64))
            .put("processWorkers", tier.processWorkers)
            .put("caBundle", "")
        // A folder can hold another game's record (folder names come from titles): that record is never switched or replaced.
        fun ownsRecord(record: StoreGameSidecar) = record.store == Store.BATTLENET && BattleNet.title(record.id)?.code == title.code
        val shown = AtomicLong(-1)
        val downloading = AtomicBoolean(false)
        val listener = object : AmazonNative.InstallListener {
            override fun onStatus(text: String) { handle.stage(DownloadStage.MANIFEST, text) }
            override fun onCheck(doneBytes: Long, totalBytes: Long, files: Int, filesTotal: Int) {
                handle.stageProgress(doneBytes, totalBytes, files, filesTotal, bytes = true)
            }
            override fun onSizes(pendingBytes: Long, totalBytes: Long) { handle.diskSize(totalBytes) }
            override fun onProgress(done: Long, total: Long, files: Int, filesTotal: Int) {
                if (downloading.compareAndSet(false, true)) {
                    handle.stage(DownloadStage.DOWNLOAD)
                    if (previous?.isInstalled == true) runCatching { StoreInstalls.markUpdatingChecked(folder, ::ownsRecord) }
                }
                while (true) {
                    val before = shown.get()
                    if (done < before) return
                    if (shown.compareAndSet(before, done)) break
                }
                handle.progress(done, total, "Downloading ($files/$filesTotal files)")
            }
            override fun onLog(line: String) { handle.log("battlenet: $line") }
            override fun beforeReplace(): Boolean = try {
                // Anything that replaces an existing install, a retry of an interrupted update included, needs its record switched.
                // A game the Agent installed has no record of ours yet: its first native update adopts it, so there is nothing to switch.
                // An update queued against a record of ours stays one if the record has since gone missing.
                val replaces = previous?.let { it.store == Store.BATTLENET && (it.isInstalled || it.state == StoreGameSidecar.STATE_UPDATING) } == true ||
                    BattleNetInstall.isEngineUpdate(item)
                val marked = !replaces || StoreInstalls.markUpdatingChecked(folder, ::ownsRecord)
                if (!marked) handle.log("battlenet: the install record is missing or unreadable, so no file is replaced")
                marked
            } catch (e: Exception) {
                handle.log("battlenet: the install record could not be switched to updating (${e.javaClass.simpleName})")
                false
            }
            override fun onComplete(success: Boolean, cancelled: Boolean, error: String, result: String) = Unit
        }
        val outcome = BattleNetNative.install(request, listener, cancelled)
        if (outcome.cancelled || cancelled.get() && !outcome.success) return null
        if (!outcome.success) throw IllegalStateException(app.getString(R.string.bnet_dl_failed, outcome.error.ifEmpty { "?" }))
        val result = outcome.result ?: JSONObject()
        // One decision, made with the queue: a cancel or pause that came before this point wins and
        // cleans up; after it the queue refuses them, the install is registered and the queue records
        // it as installed. The queue's lock is not taken inside this job's.
        try {
            handle.interruptible(false)
        } catch (_: IllegalStateException) {
            return null
        }
        synchronized(lock) {
            if (cancelled.get()) return null
            committing = true
        }
        handle.stage(DownloadStage.INSTALL, app.getString(R.string.stores_registering))
        // The record names the language that was installed, which a new install may have had to fall back from.
        val sidecar = sidecar(title, result, region, result.optString("locale").ifEmpty { locale }, cover, previous)
        try {
            StoreInstalls.complete(app, folder, sidecar, onStep = { done, steps -> handle.stageProgress(done.toLong(), steps.toLong()) })
        } catch (e: Exception) {
            // The failed attempt must not leave a retry that cannot be paused or cancelled.
            runCatching { handle.interruptible(true) }
            throw e
        }
        StoresState.post {
            BattleNetInstall.updates.remove(title.uid)
            StoresState.notifyLibraryChanged(app)
        }
        return folder.path
    }

    private fun sidecar(title: BattleNet.Title, result: JSONObject, region: String, locale: String, cover: String?, previous: StoreGameSidecar?): StoreGameSidecar {
        val layout = result.optJSONObject("layout") ?: JSONObject()
        val launch = launchOf(title, layout)
        return StoreGameSidecar(
            Store.BATTLENET, title.uid, item.title, exe = launch.exe, workdir = launch.workdir, args = launch.args,
            installVersion = result.optString("version"), installedAt = previous?.installedAt?.takeIf { it > 0 } ?: System.currentTimeMillis(),
            cover = cover ?: previous?.cover, hero = item.imageUrl ?: previous?.hero, cloud = false,
            extra = mapOf(REGION to region, LOCALE to locale, PRODUCT to (title.product ?: ""), BUILD to result.optString("buildConfig"))
                .filterValues { it.isNotEmpty() },
        )
    }

    override fun cancel(deleteFiles: Boolean) {
        val running = synchronized(lock) {
            cancelled.set(true)
            if (committing) return
            started
        }
        if (!deleteFiles || adopting || StoreGameSidecar.read(folder)?.isInstalled == true) return
        // The files go only once the native install has stopped writing them.
        StoreInstalls.discard(app, folder, emptyList(), ready = { if (running) stopped.await(); true })
    }

    class Launch(val exe: String, val workdir: String, val args: List<String>)

    companion object {
        const val REGION = "region"
        const val LOCALE = "locale"
        const val PRODUCT = "product"
        const val BUILD = "buildConfig"

        /** Whether the engine can update this folder without changing its branch or language: they are known, or it is not an update. */
        internal fun installedBranchAndLanguageKnown(item: CatalogItem, folder: File): Boolean {
            val record = StoreGameSidecar.read(folder)
            if (!needsInstalledBranch(item, folder, record?.isInstalled == true)) return true
            val branch = record?.extra?.get(REGION)
                ?: runCatching { BattleNetInstall.branchOf(File(folder, BattleNetInstall.BUILD_INFO).readText()) }.getOrNull()
            return branch != null && BattleNetInstall.installedLocale(folder, record?.extra?.get(LOCALE)) != null
        }

        /** An update, whether named by the request, recorded as installed or shown by a `.build.info`, never falls back to the account's region. */
        internal fun needsInstalledBranch(item: CatalogItem, folder: File, recordedInstalled: Boolean): Boolean =
            recordedInstalled || BattleNetInstall.updateFolder(item) != null || File(folder, BattleNetInstall.BUILD_INFO).isFile

        /** The uid Battle.net passes as `-uid`: the install uid, which for WoW Forever is its product code. */
        fun launchUid(title: BattleNet.Title): String = if (title.product == "wowf") "wowf" else title.uid

        /**
         * How Battle.net starts a game from its product configuration: the sign-on argument first when
         * the configuration has one, WoW's `-launcherlogin`, the binary's own arguments, then `-uid`.
         */
        /** Products whose 64-bit client stops in its ClientSdk.dll under Proton here, while the 32-bit one runs. */
        private val THIRTY_TWO_BIT = setOf("s1")

        fun launchOf(title: BattleNet.Title, layout: JSONObject): Launch {
            val subfolder = layout.optString("subfolder").trim('/')
            val pick = layout.optString("exe32").takeIf { title.product in THIRTY_TWO_BIT && it.isNotEmpty() } ?: layout.optString("exe")
            val exe = pick.replace('\\', '/').trimStart('/')
            val args = ArrayList<String>()
            layout.optString("sso").takeIf { it.isNotEmpty() }?.let(args::add)
            if (title.code.startsWith("WoW")) args.add("-launcherlogin")
            val own = layout.optJSONArray("args") ?: JSONArray()
            for (i in 0 until own.length()) own.optString(i).takeIf { it.isNotEmpty() && it !in args }?.let(args::add)
            if (title.product == "wow_anniversary") args.add("-initialgamemode=bccfresh")
            args.add("-uid")
            args.add(launchUid(title))
            return Launch(if (subfolder.isEmpty()) exe else "$subfolder/$exe", subfolder, args)
        }
    }
}
