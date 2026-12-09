package com.droiddeck.launcher.stores.steam

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.annotation.StringRes
import com.droiddeck.launcher.R
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.frontend.SteamOwnedLibrary
import com.droiddeck.launcher.frontend.ownedLibraryUsableForCatalog
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.storage.SteamStorage
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.InstalledStoreGame
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreAccounts
import com.droiddeck.launcher.stores.StoreBackend
import com.droiddeck.launcher.stores.StoreInstallRoot
import com.droiddeck.launcher.stores.StoreInstalls
import com.droiddeck.launcher.stores.StoreLibraryCache
import com.droiddeck.launcher.stores.StoreSizes
import com.droiddeck.launcher.stores.StoresState
import com.droiddeck.launcher.stores.download.DownloadEntry
import com.droiddeck.launcher.stores.download.DownloadQueue
import com.droiddeck.launcher.stores.download.DownloadState
import com.droiddeck.launcher.stores.download.SavedQueue
import com.droiddeck.launcher.stores.formatBytes
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Games land in the active client's own libraries, registered as the client does, and only while no session can run the client. */
internal object SteamStore {
    private const val TAG = "SteamStore"
    private const val PREFS = "steam-store"
    private val accountSyncLock = Any()
    internal const val JOURNAL = "steam-store/journal"
    private const val CDN = "https://cdn.cloudflare.steamstatic.com/steam/apps/"
    private const val LIBRARY = "library"
    private const val LIBRARY_LABEL = "libraryLabel"
    private val SIGNED_OUT = setOf("no_saved_login", "remember_me_off", "decrypt_failed")
    private val REFUSED = Regex("logon_failed: eresult=(-?\\d+).*")
    /** InvalidPassword, AccessDenied, AccountNotFound, Revoked, Expired, AccountLogonDenied. */
    private val REFUSALS = setOf(5, 15, 18, 26, 27, 63)

    class Plan(val installDir: String, val downloadBytes: Long, val installBytes: Long, val buildId: String, val linuxBuild: Boolean) {
        companion object {
            fun of(json: JSONObject): Plan? {
                if (!json.optBoolean("ok")) return null
                val dir = json.optString("installDir").takeIf { SteamStore.validDir(it) } ?: return null
                return Plan(dir, json.optLong("downloadBytes"), json.optLong("installBytes"), json.optString("buildId"), json.optBoolean("linuxBuild"))
            }
        }
    }

    internal const val LINUX_BUILD = "linux_build"

    /** Each plan with the language it was made for. */
    private val plans = ConcurrentHashMap<Int, Pair<String, Plan>>()
    private val work = Executors.newSingleThreadExecutor { r -> Thread(r, "steam-store") }
    private val nativeLibraryLock = Any()
    private val syncGeneration = AtomicLong()
    private val accountGeneration = AtomicInteger()
    @Volatile private var rejectedThisRun: String? = null

    internal fun forgetLibrary(context: Context) {
        accountGeneration.incrementAndGet()
        StoreLibraryCache.clear(context, Store.STEAM)
    }

    fun key(appId: Int): String = "${Store.STEAM.id}:$appId"

    private fun validDir(dir: String) = dir.isNotBlank() && dir != "." && dir != ".." && '/' !in dir && '\\' !in dir

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun toast(context: Context, @StringRes text: Int) {
        val app = context.applicationContext
        StoresState.post { Toast.makeText(app, text, Toast.LENGTH_LONG).show() }
    }

    /** Steam refusing the saved login; a connection failure or a throttled logon leaves the account as it is. */
    internal fun isSignInError(error: String) =
        error in SIGNED_OUT || REFUSED.matchEntire(error)?.groupValues?.get(1)?.toIntOrNull() in REFUSALS

    internal fun errorText(context: Context, answer: JSONObject): String {
        val error = answer.optString("error")
        return when {
            error == SteamEngine.MISSING -> SteamEngine.MISSING_TEXT
            error == LINUX_BUILD -> context.getString(R.string.steam_store_linux_build)
            isSignInError(error) -> context.getString(R.string.stores_login_title, Store.STEAM.label)
            error.isBlank() -> "Steam: install failed"
            else -> error
        }
    }

    internal fun fingerprint(context: Context): String {
        val users = SteamClient.loginUsers(context)
        val registry = SteamClient.registry(context)
        return "${SteamClient.activeArch(context)}:${users.lastModified()}:${users.length()}:${registry.lastModified()}:${registry.length()}"
    }

    private fun savedAccount(context: Context): SteamLibraryFolders.SavedAccount? {
        val print = fingerprint(context)
        if (print == rejectedThisRun || print == prefs(context).getString("rejected", null)) return null
        val registry = runCatching { SteamClient.registry(context).readText() }.getOrDefault("")
        return runCatching { SteamLibraryFolders.savedLogin(SteamClient.loginUsers(context).readText(), registry) }.getOrNull()
    }

    /** Mirrors the client's saved sign-in into the store account; reads storage. A new name for the same account only relabels it. */
    fun syncAccount(context: Context): Boolean = synchronized(accountSyncLock) {
        if (SteamBackend.isSigningOut()) return@synchronized false
        syncAccountLocked(context)
    }

    private fun syncAccountLocked(context: Context): Boolean {
        val saved = savedAccount(context).takeUnless { SteamOwnedLibrary.clientSessionImportBlocked(context) }
        val stored = StoreAccounts.read(context, Store.STEAM)
        val storedId = stored?.optString("steam_id").orEmpty()
        val webSession = SteamAccount.read(context)
        if (saved != null && (SteamBackend.isSigningOut() || SteamOwnedLibrary.clientSessionImportBlocked(context))) {
            return false
        }
        val keepWebAccount = shouldKeepStoredSteamWebAccount(storedId, webSession?.steamId, saved?.id)
        val currentSteamId = if (keepWebAccount) storedId else saved?.id ?: storedId.takeIf { it.isNotBlank() }
        if (SteamBackend.accountChanged(currentSteamId)) forgetLibrary(context)
        if (keepWebAccount) {
            val ownedSteamId = saved?.id?.takeIf { SteamClientSignIn.clientAccountSwitchAuthorized(context) } ?: storedId
            SteamOwnedLibrary.accountChanged(ownedSteamId)
            plans.clear()
            return false
        }
        if (saved != null && saved.id == storedId) {
            if (saved.name != stored?.optString("display_name")) {
                StoreAccounts.updateIf(context, Store.STEAM, { it.optString("steam_id") == saved.id }) {
                    updateSteamClientAccount(it, saved.name, saved.id)
                }
            }
            return false
        }
        if (saved == null && stored == null) {
            SteamOwnedLibrary.accountChanged(null)
            return false
        }
        if (saved == null && !stored?.optString("steam_login_secure").isNullOrBlank()) {
            SteamOwnedLibrary.accountChanged(stored?.optString("steam_id")?.takeIf { it.isNotBlank() })
            plans.clear()
            Log.i(TAG, "Steam client sign-in unavailable; keeping the valid web session")
            return true
        }
        if (saved == null) {
            StoreAccounts.clear(context, Store.STEAM)
            SteamOwnedLibrary.accountChanged(null)
        } else {
            SteamOwnedLibrary.accountChanged(saved.id)
            StoreAccounts.write(context, Store.STEAM, JSONObject().put("display_name", saved.name).put("steam_id", saved.id))
        }
        plans.clear()
        forgetLibrary(context)
        SteamBackend.resetCatalog(forgetEngine = true)
        StoresState.post {
            StoresState.library.remove(Store.STEAM)
            StoresState.problems.remove(Store.STEAM)
        }
        Log.i(TAG, if (saved == null) "no saved Steam sign-in" else "Steam sign-in found")
        return true
    }

    internal fun signInFailed(context: Context, error: String, request: Long? = null) {
        if (!isSignInError(error)) return
        val print = fingerprint(context)
        if (SteamEngine.attempted?.let { it != print } == true) return
        val app = context.applicationContext
        val credentialRevision = StoreAccounts.revision(Store.STEAM)
        val hasWebSession = SteamAccount.read(app) != null
        val reject = {
            rejectedThisRun = print
            if (error in SIGNED_OUT) prefs(app).edit().putString("rejected", print).apply()
            forgetLibrary(app)
            if (!hasWebSession) StoresState.post {
                StoreAccounts.ifRevisionUnchanged(Store.STEAM, credentialRevision) {
                    StoresState.expired[Store.STEAM] = true
                }
            }
        }
        if (request == null) {
            reject()
            SteamBackend.resetClientCatalog(forgetEngine = true, preserveOwnedRefresh = true)
        } else if (!SteamBackend.clientSignInFailed(request, reject)) {
            return
        }
        StoresState.logLine("Steam: the saved sign-in was not accepted ($error)")
    }

    internal fun clearAccountForSignOut(context: Context) = synchronized(accountSyncLock) {
        val app = context.applicationContext
        SteamOwnedLibrary.blockClientSessionImport(app, SteamAccount.read(app)?.cookieHeader)
        SteamClientSignIn.clear(app)
        StoreAccounts.clear(app, Store.STEAM)
    }

    fun downloading(): Boolean = StoresState.latestDownloads.any {
        it.store == Store.STEAM && (it.state == DownloadState.RUNNING || it.state == DownloadState.QUEUED)
    }

    /** A Steam store download holds every session that could start the Steam client. */
    fun blocksSession(intent: Intent?): Boolean {
        val mode = intent?.getStringExtra(SessionService.EXTRA_MODE) ?: SessionService.MODE_STEAM
        return mode != SessionService.MODE_RUN && (downloading() || StoresState.uninstalling.keys.any { it.startsWith("${Store.STEAM.id}:") })
    }

    internal fun syncLibrary(
        context: Context,
        force: Boolean,
        expectedSteamId: String?,
        request: Long,
        onCached: (List<CatalogItem>) -> Unit = {},
        onResult: (List<CatalogItem>?, String?) -> Unit,
    ) {
        val app = context.applicationContext
        if (force) plans.clear()
        work.execute {
            val cacheGeneration = accountGeneration.get()
            if (clientRequestStillAuthorized(app, expectedSteamId, request, syncGeneration.get())) {
                StoreLibraryCache.loadSteam(app, expectedSteamId)?.let { cached ->
                    if (accountGeneration.get() == cacheGeneration &&
                        clientRequestStillAuthorized(app, expectedSteamId, request, syncGeneration.get())) {
                        onCached(cached)
                    }
                }
            }
            val generation = syncGeneration.get()
            val answer = synchronized(nativeLibraryLock) {
                val storedSteamId = StoreAccounts.read(app, Store.STEAM)?.optString("steam_id")?.takeIf { it.isNotBlank() }
                if (syncGeneration.get() != generation || !SteamBackend.clientLibraryRequestCurrent(request) ||
                    !steamClientLibraryRequestAuthorized(expectedSteamId, storedSteamId)) null
                else SteamEngine.library(app)
            }
            if (answer == null || !clientRequestStillAuthorized(app, expectedSteamId, request, generation)) {
                onResult(null, null)
                return@execute
            }
            if (!answer.optBoolean("ok")) {
                val error = answer.optString("error")
                if (isSignInError(error)) signInFailed(app, error, request)
                onResult(null, errorText(app, answer))
                return@execute
            }
            val answerSteamId = answer.optString("steamId").takeIf { it.isNotBlank() }
            if (!steamLibraryBelongsToAccount(expectedSteamId, answerSteamId)) {
                onResult(null, "Steam account changed while its library was loading")
                return@execute
            }
            val art = runCatching { Library.steamLibraryArt(app).toMap() }.getOrDefault(emptyMap())
            val items = items(answer.optJSONArray("games"), art)
            if (!clientRequestStillAuthorized(app, expectedSteamId, request, generation)) {
                onResult(null, null)
                return@execute
            }
            StoresState.logLine("Steam: library has ${items.size} games")
            if (expectedSteamId != null) {
                StoreLibraryCache.saveSteam(app, expectedSteamId, items) {
                    accountGeneration.get() == cacheGeneration &&
                        clientRequestStillAuthorized(app, expectedSteamId, request, generation)
                }
            }
            onResult(items, null)
        }
    }

    private fun clientRequestStillAuthorized(context: Context, expectedSteamId: String?, request: Long, generation: Long): Boolean =
        synchronized(nativeLibraryLock) {
            val storedSteamId = StoreAccounts.read(context, Store.STEAM)?.optString("steam_id")?.takeIf { it.isNotBlank() }
            syncGeneration.get() == generation && SteamBackend.clientLibraryRequestCurrent(request) &&
                steamClientLibraryRequestAuthorized(expectedSteamId, storedSteamId)
        }

    internal fun cancelLibrarySync(forgetEngine: Boolean = false) {
        syncGeneration.incrementAndGet()
        if (forgetEngine) {
            work.execute {
                synchronized(nativeLibraryLock) { SteamEngine.forget() }
            }
        }
    }

    private fun items(games: JSONArray?, art: Map<Int, File>): List<CatalogItem> {
        val out = ArrayList<CatalogItem>()
        for (i in 0 until (games?.length() ?: 0)) {
            val game = games?.optJSONObject(i) ?: continue
            val id = game.optInt("appId").takeIf { it > 0 } ?: continue
            val type = game.optString("type").lowercase()
            if (type.isNotEmpty() && type != "game") continue
            val name = game.optString("name").takeIf { it.isNotBlank() } ?: continue
            out += CatalogItem(
                Store.STEAM, id.toString(), name,
                imageUrl = "$CDN$id/header.jpg",
                tallImageUrl = art[id]?.let { Uri.fromFile(it).toString() } ?: "$CDN$id/library_600x900.jpg",
                isFree = game.optBoolean("free"),
                storeUrl = "https://store.steampowered.com/app/$id/",
                owned = true,
            )
        }
        return out.distinctBy { it.id }.sortedBy { it.title.lowercase() }
    }

    /** Reaches the network; call off the main thread. */
    internal fun plan(context: Context, appId: Int, language: String = SteamClient.language(context)): Pair<Plan?, JSONObject> {
        val plan = plans[appId]?.takeIf { it.first == language }?.second ?: run {
            val answer = SteamEngine.plan(context, appId, language)
            val error = answer.optString("error")
            if (isSignInError(error)) signInFailed(context, error)
            Plan.of(answer)?.also { plans[appId] = language to it } ?: return null to answer
        }
        if (plan.linuxBuild && !protonMapped(context, appId)) return null to SteamEngine.failure(LINUX_BUILD)
        return plan to JSONObject().put("ok", true)
    }

    /** The engine installs the Windows depots; a game with a Linux build gets those from the client only when it is mapped to a Proton. */
    private fun protonMapped(context: Context, appId: Int): Boolean {
        val config = runCatching { File(SteamClient.root(context), "config/config.vdf").readText() }.getOrNull() ?: return false
        return SteamStorage.compatMappings(config)[appId.toString()]?.contains("proton", ignoreCase = true) == true
    }

    internal fun plannedBytes(context: Context, item: CatalogItem): Long =
        item.id.toIntOrNull()?.let { plan(context, it).first?.installBytes } ?: 0L

    fun requestInstall(context: Context, item: CatalogItem) {
        if (SteamClient.clientMayRun()) {
            toast(context, R.string.steam_store_close_steam)
            return
        }
        StoresState.steamPicking = item
    }

    fun install(context: Context, item: CatalogItem, target: SteamClient.Target) {
        val app = context.applicationContext
        val appId = item.id.toIntOrNull() ?: return
        if (SteamClient.clientMayRun()) {
            toast(app, R.string.steam_store_close_steam)
            return
        }
        val plan = plans[appId]?.second
        val needed = plan?.installBytes ?: 0L
        val tagged = item.copy(extra = item.extra + mapOf(LIBRARY to target.library.guest, LIBRARY_LABEL to target.label))
        val entry = DownloadEntry(
            Store.STEAM, item.id, item.title, cover = item.imageUrl,
            bytesTotal = plan?.downloadBytes ?: 0L, location = target.label,
        )
        SavedQueue.remember(app, tagged, target.library.host)
        if (StoreInstallRoot.insufficientSpace(needed, target.freeBytes)) {
            val error = app.getString(R.string.stores_storage_insufficient, formatBytes(needed), formatBytes(target.freeBytes))
            DownloadQueue.recordFailed(app, entry, error) { requestInstall(app, item) }
            return
        }
        DownloadQueue.enqueue(app, entry) { SteamInstallJob(app, appId, target.library.guest) }
    }

    internal fun restore(context: Context, item: CatalogItem) {
        val app = context.applicationContext
        val appId = item.id.toIntOrNull() ?: return
        val guest = item.extra[LIBRARY] ?: return
        work.execute {
            // Either client may have finished the install from where this download was paused.
            if (installedByAClient(app, appId)) {
                DownloadQueue.dropHeld(key(appId))
                StoresState.logLine("Steam: \"${item.title}\" was finished by Steam; its saved download is dropped")
                return@execute
            }
            StoresState.post {
                SavedQueue.remember(app, item, null)
                val entry = DownloadEntry(Store.STEAM, item.id, item.title, cover = item.imageUrl, location = item.extra[LIBRARY_LABEL].orEmpty())
                DownloadQueue.enqueue(app, entry) { SteamInstallJob(app, appId, guest) }
            }
        }
    }

    private fun installedByAClient(context: Context, appId: Int): Boolean = listOf("arm64", SteamClient.X86_64).any { arch ->
        runCatching { appId in SteamLibraryFolders.installed(SteamClient.libraries(context, arch)) }.getOrDefault(false)
    }

    /** Removes a game like the client does; [fallback] deletes it when the engine cannot (no engine, or a library it does not map). */
    fun uninstall(context: Context, appId: Int, manifest: File?, fallback: () -> Boolean, onDone: () -> Unit = {}) {
        val app = context.applicationContext
        if (SteamClient.clientMayRun()) {
            toast(app, R.string.steam_store_close_steam)
            return
        }
        val key = key(appId)
        if (key in StoresState.uninstalling) return
        StoresState.uninstalling[key] = 0f
        Thread({
            if (!DownloadQueue.stopForRemoval(app, key)) {
                StoresState.logLine("Steam: kept $appId, its download is still running")
                StoresState.post { StoresState.uninstalling.remove(key); onDone() }
                return@Thread
            }
            val answer = try { runCatching {
                val apps = manifest?.parentFile?.let(::canonical)
                // The game may sit in the other client's library; that client's files are the ones to update.
                val active = SteamClient.activeArch(app)
                val found = listOf(active, if (active == SteamClient.X86_64) "arm64" else SteamClient.X86_64).firstNotNullOfOrNull { arch ->
                    val libraries = SteamClient.libraries(app, arch)
                    val chosen = if (apps == null) libraries else libraries.filter { canonical(File(it.host, "steamapps")) == apps }
                    SteamLibraryFolders.installed(chosen)[appId]?.let { arch to it }
                }
                val answer = if (found == null) SteamEngine.failure(SteamEngine.MISSING) else {
                    val (arch, game) = found
                    val engine = SteamClient.engineLibraries(app, arch)
                    SteamEngine.uninstall(appId, SteamClient.root(app, arch).absolutePath, engine.hostOf(game.library).absolutePath, game.library.guest, engine.json)
                }
                when {
                    answer.optString("error") != SteamEngine.MISSING -> answer
                    fallback() -> JSONObject().put("ok", true)
                    else -> SteamEngine.failure("remove_failed")
                }
            }.getOrElse { SteamEngine.failure(it.javaClass.simpleName) } } finally { DownloadQueue.releaseRemoval(key) }
            val ok = answer.optBoolean("ok")
            StoresState.logLine(if (ok) "Steam: uninstalled $appId" else "Steam: uninstall of $appId failed: ${answer.optString("error")}")
            StoresState.post {
                StoresState.uninstalling.remove(key)
                if (ok) StoreSizes.onDisk.remove(key)
                else Toast.makeText(app, errorText(app, answer), Toast.LENGTH_LONG).show()
                onDone()
            }
        }, "steam-uninstall").start()
    }

    private fun canonical(file: File): String = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)

    /** The engine keys an app's resume journal by library as `<journal>/<appId>/<appId>/<crc32 of the guest path>`. */
    private fun libraryKey(guest: String): String =
        "%08x".format(java.util.zip.CRC32().apply { update(guest.trimEnd('/').toByteArray()) }.value)

    private fun createdMarker(context: Context, appId: Int, guest: String) =
        File(context.filesDir, "$JOURNAL/$appId/created-${libraryKey(guest)}")

    /** Drops the resume state of one app in one library; other libraries' downloads of the app keep theirs. */
    internal fun forgetJournal(context: Context, appId: Int, guest: String, engineGuest: String? = null) {
        val app = File(context.filesDir, "$JOURNAL/$appId")
        val spelled = engineGuest ?: runCatching {
            SteamClient.engineLibraries(context).libraries.firstOrNull { SteamClient.sameLibrary(context, it.first, guest) }?.first?.guest
        }.getOrNull() ?: guest
        File(app, "$appId/${libraryKey(spelled)}").deleteRecursively()
        createdMarker(context, appId, guest).delete()
        File(app, "$appId").delete()
        app.delete()
    }

    /** Whether this install made the game folder in that library: decided by its first attempt and kept for every resume. */
    internal fun claimFolder(context: Context, appId: Int, guest: String, folder: File): Boolean {
        val marker = createdMarker(context, appId, guest)
        if (marker.isFile) return true
        if (folder.exists()) return false
        marker.parentFile?.mkdirs()
        return runCatching { marker.writeText(folder.name); true }.getOrDefault(false)
    }

    internal fun createdFolder(context: Context, appId: Int, guest: String): Boolean = createdMarker(context, appId, guest).isFile

    /**
     * Removes what a cancelled download left; a finished install stays. The game folder goes only when this download made it
     * ([createdDir]) and no other installed game uses it.
     */
    internal fun discardPartial(context: Context, appId: Int, guest: String, installDir: String?, createdDir: Boolean) {
        // An unmounted library keeps its journal and ownership record, so a later cancel can still clean it up.
        val library = runCatching {
            SteamClient.engineLibraries(context).libraries.firstOrNull { SteamClient.sameLibrary(context, it.first, guest) }?.second
        }.getOrNull() ?: return
        val apps = File(library, "steamapps")
        val acf = File(apps, "appmanifest_$appId.acf")
        val manifest = acf.takeIf { it.isFile }?.let { f -> runCatching { SteamStorage.parseManifest(f, f.readText()) }.getOrNull() }
        if (manifest?.installed == true) { forgetJournal(context, appId, guest); return }
        val claimed = runCatching { createdMarker(context, appId, guest).readText() }.getOrNull()?.ifEmpty { null }
        val dir = (installDir ?: claimed ?: manifest?.installDir ?: plans[appId]?.second?.installDir)?.takeIf { validDir(it) }
        val shared = dir != null && apps.listFiles { f -> f.name.startsWith("appmanifest_") && f.name != acf.name }.orEmpty().any { f ->
            runCatching { SteamStorage.parseManifest(f, f.readText()) }.getOrNull()?.installDir == dir
        }
        if (dir != null && createdDir && !shared) StoreInstalls.deleteTree(File(apps, "common/$dir"))
        StoreInstalls.deleteTree(File(apps, "downloading/$appId"))
        File(apps, "downloading").listFiles { f -> f.name.startsWith("state_${appId}_") && f.name.endsWith(".patch") }?.forEach { it.delete() }
        if (manifest != null) acf.delete()
        forgetJournal(context, appId, guest)
        StoresState.logLine("Steam: removed the unfinished download of $appId")
    }
}

internal object SteamBackend : StoreBackend {
    private const val TAG = "SteamBackend"
    private val catalogLock = Any()
    private val syncSequence = AtomicLong()
    private val syncPreparationSequence = AtomicLong()
    private val syncPreparation = Executors.newSingleThreadExecutor { r -> Thread(r, "steam-store-account-sync") }
    @Volatile private var signingOut = false
    private var forcedSyncPreparationPending = false
    private var catalogRevision = 0L
    private var catalogSteamId: String? = null
    private var clientCatalogSteamId: String? = null
    private var publishedCatalogSteamId: String? = null
    private var selectedSteamId: String? = null
    private var clientCatalogGeneration = 0L
    private var clientItems = emptyList<CatalogItem>()
    private var ownedItems = emptyList<CatalogItem>()
    private var hasClientCatalog = false
    private var hasOwnedCatalog = false

    override val store: Store = Store.STEAM

    override fun signIn(context: Context) {
        SteamClientSignIn.open(context)
    }

    override fun signOut(context: Context) {
        val app = context.applicationContext
        val request = synchronized(catalogLock) {
            signingOut = true
            syncPreparationSequence.incrementAndGet()
            forcedSyncPreparationPending = false
            val request = syncSequence.incrementAndGet()
            clientCatalogGeneration++
            catalogSteamId = null
            clientCatalogSteamId = null
            selectedSteamId = null
            clientItems = emptyList()
            ownedItems = emptyList()
            hasClientCatalog = false
            hasOwnedCatalog = false
            SteamStore.cancelLibrarySync(forgetEngine = true)
            ++catalogRevision
            request
        }
        SteamStore.forgetLibrary(app)
        try {
            SteamStore.clearAccountForSignOut(app)
        } finally {
            try {
                SteamOwnedLibrary.blockCurrentClientSessionAtSignOut(app)
                SteamOwnedLibrary.clear(app, blockClientImport = false)
            } finally {
                synchronized(catalogLock) { signingOut = false }
            }
        }
        StoresState.post {
            synchronized(catalogLock) {
                clearPublishedCatalogIfWrongAccountLocked()
                if (syncSequence.get() == request) {
                    StoresState.status.remove(store)
                    StoresState.problems.remove(store)
                }
            }
        }
        Handler(Looper.getMainLooper()).post {
            com.droiddeck.launcher.stores.WebCookies.expire(
                listOf("https://store.steampowered.com/", "https://steamcommunity.com/"),
                ".steampowered.com",
                listOf("/", "/login"),
            ) {}
            com.droiddeck.launcher.stores.WebCookies.expire(
                listOf("https://steamcommunity.com/"),
                ".steamcommunity.com",
                listOf("/", "/login"),
            ) {}
        }
    }

    override fun syncLibrary(context: Context, force: Boolean) {
        val app = context.applicationContext
        val preparation = synchronized(catalogLock) {
            if (signingOut) return
            forcedSyncPreparationPending = steamSyncForceForPreparation(forcedSyncPreparationPending, force)
            syncPreparationSequence.incrementAndGet()
        }
        syncPreparation.execute {
            if (!steamSyncPreparationIsCurrent(preparation, syncPreparationSequence.get(), signingOut)) return@execute
            val prepared = runCatching {
                SteamStore.syncAccount(app)
                synchronized(catalogLock) {
                    if (!steamSyncPreparationIsCurrent(preparation, syncPreparationSequence.get(), signingOut)) return@synchronized null
                    val steamId = StoreAccounts.read(app, Store.STEAM)?.optString("steam_id")?.takeIf { it.isNotBlank() }
                    val preparedForce = forcedSyncPreparationPending
                    forcedSyncPreparationPending = false
                    Triple(
                        syncSequence.incrementAndGet(),
                        steamId,
                        preparedForce,
                    )
                }
            }
            val (request, clientSteamId, preparedForce) = prepared.getOrNull() ?: run {
                val error = prepared.exceptionOrNull()
                if (error != null) {
                    Log.w(TAG, "Steam account sync could not be prepared", error)
                    StoresState.post {
                        synchronized(catalogLock) {
                            if (steamSyncPreparationIsCurrent(preparation, syncPreparationSequence.get(), signingOut)) {
                                StoresState.problems[store] = app.getString(R.string.stores_sync_failed)
                            }
                        }
                    }
                }
                return@execute
            }
            val pending = AtomicInteger(2)
            val clientGeneration = synchronized(catalogLock) { clientCatalogGeneration }
            StoresState.post {
                synchronized(catalogLock) {
                    if (syncSequence.get() == request) StoresState.status[store] = app.getString(R.string.stores_sync_library)
                }
            }
            SteamStore.syncLibrary(app, preparedForce, clientSteamId, request, onCached = { cached ->
                updateClientCatalog(request, clientGeneration, clientSteamId, cached)
            }) { items, error ->
                if (items != null) updateClientCatalog(request, clientGeneration, clientSteamId, items)
                else if (error != null) StoresState.post {
                    synchronized(catalogLock) {
                        if (syncSequence.get() == request && !hasOwnedCatalog) StoresState.problems[store] = error
                    }
                }
                finishSync(request, pending)
            }
            SteamOwnedLibrary.syncAsyncResult(app, preparedForce) { result ->
                if (ownedLibraryUsableForCatalog(result) && result.steamId != null) {
                    val items = result.games.map { game ->
                        CatalogItem(
                            store = store,
                            id = game.appId.toString(),
                            title = game.name,
                            imageUrl = game.remoteHero,
                            tallImageUrl = game.remoteArt,
                            storeUrl = "https://store.steampowered.com/app/${game.appId}/",
                            owned = true,
                        )
                    }
                    updateOwnedCatalog(request, result.steamId, items)
                }
                finishSync(request, pending)
            }
        }
    }

    private fun updateClientCatalog(request: Long, expectedClientGeneration: Long, steamId: String?, items: List<CatalogItem>) = synchronized(catalogLock) {
        if (syncSequence.get() != request) return@synchronized
        if (!steamClientCatalogResultCurrent(expectedClientGeneration, clientCatalogGeneration)) return@synchronized
        if (!steamCatalogResultMatchesSelection(selectedSteamId, steamId)) return@synchronized
        clientCatalogSteamId = steamId
        if (catalogSteamId != null && catalogSteamId != steamId) {
            clientItems = emptyList()
            hasClientCatalog = false
            publishCatalogLocked(request)
            return@synchronized
        }
        clientItems = items
        hasClientCatalog = true
        publishCatalogLocked(request)
    }

    private fun updateOwnedCatalog(request: Long, steamId: String, items: List<CatalogItem>) = synchronized(catalogLock) {
        if (syncSequence.get() != request) return@synchronized
        if (!steamCatalogResultMatchesSelection(selectedSteamId, steamId)) return@synchronized
        if (hasClientCatalog && clientCatalogSteamId != steamId) {
            clientItems = emptyList()
            hasClientCatalog = false
        }
        if (catalogSteamId != null && catalogSteamId != steamId) {
            clientItems = emptyList()
            hasClientCatalog = false
        }
        catalogSteamId = steamId
        ownedItems = items
        hasOwnedCatalog = true
        publishCatalogLocked(request)
    }

    private fun publishCatalogLocked(request: Long) {
        if (!hasClientCatalog && !hasOwnedCatalog) return
        val publishedSteamId = selectedSteamId ?: return
        if (hasClientCatalog && !steamCatalogResultMatchesSelection(publishedSteamId, clientCatalogSteamId)) return
        if (hasOwnedCatalog && !steamCatalogResultMatchesSelection(publishedSteamId, catalogSteamId)) return
        val merged = combineSteamCatalog(ownedItems, clientItems)
        val revision = ++catalogRevision
        StoresState.post {
            synchronized(catalogLock) {
                if (syncSequence.get() != request || catalogRevision != revision) return@synchronized
                StoresState.problems.remove(store)
                StoresState.library[store] = merged
                publishedCatalogSteamId = publishedSteamId
            }
        }
    }

    private fun finishSync(request: Long, pending: AtomicInteger) {
        if (pending.decrementAndGet() == 0) {
            StoresState.post {
                synchronized(catalogLock) {
                    if (syncSequence.get() == request) StoresState.status.remove(store)
                }
            }
        }
    }

    internal fun resetCatalog(forgetEngine: Boolean = false) {
        val (request, revision) = synchronized(catalogLock) {
            val request = syncSequence.incrementAndGet()
            clientCatalogGeneration++
            catalogSteamId = null
            clientCatalogSteamId = null
            clientItems = emptyList()
            ownedItems = emptyList()
            hasClientCatalog = false
            hasOwnedCatalog = false
            SteamStore.cancelLibrarySync(forgetEngine)
            request to ++catalogRevision
        }
        StoresState.post {
            synchronized(catalogLock) {
                clearPublishedCatalogIfWrongAccountLocked()
                if (syncSequence.get() == request && catalogRevision == revision) {
                    StoresState.status.remove(store)
                    StoresState.problems.remove(store)
                }
            }
        }
    }

    internal fun resetClientCatalog(forgetEngine: Boolean = false, preserveOwnedRefresh: Boolean = false) {
        val (request, revision) = synchronized(catalogLock) {
            val currentRequest = syncSequence.get()
            val request = steamCatalogRequestAfterClientReset(currentRequest, preserveOwnedRefresh)
            if (!preserveOwnedRefresh) syncSequence.incrementAndGet()
            clientCatalogGeneration++
            clientItems = emptyList()
            hasClientCatalog = false
            clientCatalogSteamId = null
            SteamStore.cancelLibrarySync(forgetEngine)
            ++catalogRevision
            if (hasOwnedCatalog) publishCatalogLocked(request)
            request to catalogRevision
        }
        StoresState.post {
            synchronized(catalogLock) {
                if (syncSequence.get() == request) {
                    StoresState.status.remove(store)
                }
                if (catalogRevision == revision) {
                    if (!hasClientCatalog && !hasOwnedCatalog) clearPublishedCatalogLocked()
                    else clearPublishedCatalogIfWrongAccountLocked()
                }
            }
        }
    }

    internal fun clientSignInFailed(request: Long, onCurrentFailure: () -> Unit): Boolean {
        val revision = synchronized(catalogLock) {
            if (syncSequence.get() != request || signingOut) return false
            onCurrentFailure()
            clientCatalogGeneration++
            clientItems = emptyList()
            hasClientCatalog = false
            clientCatalogSteamId = null
            SteamStore.cancelLibrarySync(forgetEngine = true)
            if (hasOwnedCatalog) publishCatalogLocked(request) else catalogRevision++
            catalogRevision
        }
        StoresState.post {
            synchronized(catalogLock) {
                if (syncSequence.get() != request || catalogRevision != revision) return@synchronized
                if (!hasClientCatalog && !hasOwnedCatalog) clearPublishedCatalogLocked()
                else clearPublishedCatalogIfWrongAccountLocked()
            }
        }
        return true
    }

    internal fun accountChanged(steamId: String?): Boolean {
        val (request, forgetCachedLibrary) = synchronized(catalogLock) {
            if (steamCatalogSelectionMatches(selectedSteamId, catalogSteamId, clientCatalogSteamId, steamId)) return false
            val previousSteamId = selectedSteamId
            selectedSteamId = steamId
            val request = syncSequence.incrementAndGet()
            catalogSteamId = null
            clientCatalogSteamId = null
            clientCatalogGeneration++
            clientItems = emptyList()
            ownedItems = emptyList()
            hasClientCatalog = false
            hasOwnedCatalog = false
            SteamStore.cancelLibrarySync(
                forgetEngine = steamEngineShouldResetForAccountChange(
                    previousSteamId, steamId, SteamEngine.signedInAccountId(), SteamEngine.isSigningIn(),
                ),
            )
            ++catalogRevision
            request to steamAccountChangeShouldForgetCache(previousSteamId, steamId)
        }
        StoresState.post {
            synchronized(catalogLock) {
                if (syncSequence.get() == request) StoresState.status.remove(store)
                clearPublishedCatalogIfWrongAccountLocked()
            }
        }
        return forgetCachedLibrary
    }

    internal fun canUseDroidDeckInstaller(): Boolean = synchronized(catalogLock) {
        steamNativeInstallAvailable(signingOut, selectedSteamId, SteamEngine.signedInAccountId())
    }

    internal fun isSigningOut(): Boolean = signingOut

    override fun loadShelves(context: Context, force: Boolean) {}

    override fun search(context: Context, query: String): List<CatalogItem> = synchronized(catalogLock) {
        if (!steamPublishedCatalogMatchesSelection(publishedCatalogSteamId, selectedSteamId)) emptyList()
        else StoresState.library[store].orEmpty().filter { it.title.contains(query, ignoreCase = true) }
    }

    private fun clearPublishedCatalogIfWrongAccountLocked() {
        if (steamPublishedCatalogMatchesSelection(publishedCatalogSteamId, selectedSteamId)) return
        StoresState.library.remove(store)
        publishedCatalogSteamId = null
    }

    private fun clearPublishedCatalogLocked() {
        StoresState.library.remove(store)
        publishedCatalogSteamId = null
    }

    override fun install(context: Context, item: CatalogItem, root: File) = SteamStore.restore(context, item)

    override fun uninstall(context: Context, game: InstalledStoreGame) {}

    internal fun clientLibraryRequestCurrent(request: Long): Boolean = !signingOut && syncSequence.get() == request
}

internal fun combineSteamCatalog(owned: List<CatalogItem>, client: List<CatalogItem>): List<CatalogItem> =
    (client + owned).distinctBy { it.id }.sortedBy { it.title.lowercase() }

internal fun steamLibraryBelongsToAccount(expectedSteamId: String?, answerSteamId: String?): Boolean =
    expectedSteamId != null && expectedSteamId == answerSteamId

internal fun steamClientLibraryRequestAuthorized(expectedSteamId: String?, storedSteamId: String?): Boolean =
    expectedSteamId != null && expectedSteamId == storedSteamId

internal fun steamCatalogResultMatchesSelection(selectedSteamId: String?, resultSteamId: String?): Boolean =
    !selectedSteamId.isNullOrBlank() && selectedSteamId == resultSteamId

internal fun steamPublishedCatalogMatchesSelection(publishedSteamId: String?, selectedSteamId: String?): Boolean =
    !publishedSteamId.isNullOrBlank() && publishedSteamId == selectedSteamId

internal fun steamCatalogRequestAfterClientReset(currentRequest: Long, preserveOwnedRefresh: Boolean): Long =
    if (preserveOwnedRefresh) currentRequest else currentRequest + 1

internal fun steamClientCatalogResultCurrent(expectedGeneration: Long, currentGeneration: Long): Boolean =
    expectedGeneration == currentGeneration

internal fun steamSyncPreparationIsCurrent(expected: Long, current: Long, signingOut: Boolean): Boolean =
    !signingOut && expected == current

internal fun steamSyncForceForPreparation(pendingForce: Boolean, requestedForce: Boolean): Boolean =
    pendingForce || requestedForce

internal fun steamCatalogAccountMatches(ownedSteamId: String?, clientSteamId: String?, selectedSteamId: String?): Boolean =
    (ownedSteamId == null || ownedSteamId == selectedSteamId) &&
        (clientSteamId == null || clientSteamId == selectedSteamId)

internal fun steamCatalogSelectionMatches(
    previousSteamId: String?, ownedSteamId: String?, clientSteamId: String?, selectedSteamId: String?,
): Boolean = previousSteamId == selectedSteamId && steamCatalogAccountMatches(ownedSteamId, clientSteamId, selectedSteamId)

internal fun steamAccountChangeShouldForgetCache(previousSteamId: String?, selectedSteamId: String?): Boolean =
    previousSteamId != null && previousSteamId != selectedSteamId

internal fun steamEngineShouldResetForAccountChange(
    previousSteamId: String?, selectedSteamId: String?, engineSteamId: String?, signingIn: Boolean = false,
): Boolean = previousSteamId != selectedSteamId &&
    (signingIn || (engineSteamId != null && engineSteamId != selectedSteamId))

internal fun steamNativeInstallAvailable(signingOut: Boolean, selectedSteamId: String?, engineSteamId: String?): Boolean =
    !signingOut && !selectedSteamId.isNullOrBlank() && selectedSteamId == engineSteamId

internal fun updateSteamClientAccount(stored: JSONObject?, displayName: String, steamId: String): JSONObject {
    val updated = stored?.let { JSONObject(it.toString()) } ?: JSONObject()
    updated.put("display_name", displayName)
    updated.put("steam_id", steamId)
    return updated
}
