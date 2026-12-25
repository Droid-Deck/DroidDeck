package com.droiddeck.launcher.stores.steam

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.annotation.StringRes
import com.droiddeck.launcher.R
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.session.ProtonDefault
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

/** Games land in the active client's own libraries, registered as the client does, and only while no session can run the client. */
internal object SteamStore {
    private const val TAG = "SteamStore"
    private const val PREFS = "steam-store"
    internal const val JOURNAL = "steam-store/journal"
    /** Kept in a game folder a download made, to tell it from one put there under the same name. */
    internal const val CLAIM = ".droiddeck-claim"
    private const val CDN = "https://cdn.cloudflare.steamstatic.com/steam/apps/"
    private const val LIBRARY = "library"
    private const val LIBRARY_LABEL = "libraryLabel"
    private val SIGNED_OUT = setOf("no_saved_login", "remember_me_off", "decrypt_failed")
    private val REFUSED = Regex("logon_failed: eresult=(-?\\d+).*")
    /** InvalidPassword, AccessDenied, AccountNotFound, Revoked, Expired, AccountLogonDenied. */
    private val REFUSALS = setOf(5, 15, 18, 26, 27, 63)

    class Plan(
        val installDir: String, val downloadBytes: Long, val installBytes: Long, val buildId: String, val linuxBuild: Boolean,
        val linuxArm64: Boolean = false,
    ) {
        companion object {
            fun of(json: JSONObject): Plan? {
                if (!json.optBoolean("ok")) return null
                val dir = json.optString("installDir").takeIf { SteamStore.validDir(it) } ?: return null
                return Plan(dir, json.optLong("downloadBytes"), json.optLong("installBytes"), json.optString("buildId"), json.optBoolean("linuxBuild"),
                    json.optBoolean("linuxArm64"),
                )
            }
        }
    }

    internal const val LINUX_BUILD = "linux_build"

    /** Each plan with the language it was made for. */
    private val plans = ConcurrentHashMap<Int, Pair<String, Plan>>()
    private val work = Executors.newSingleThreadExecutor { r -> Thread(r, "steam-store") }
    @Volatile private var rejectedThisRun: String? = null
    /** Bumped when the account changes, so a library fetched for the previous one is neither shown nor cached. */
    private val accountGeneration = AtomicInteger()

    internal fun forgetLibrary(context: Context) {
        accountGeneration.incrementAndGet()
        StoreLibraryCache.clear(context, Store.STEAM)
    }

    fun key(appId: Int): String = "${Store.STEAM.id}:$appId"

    /** Whether the queued download of [key] signs in to Steam: an install, or a port's fetch of a Steam build. */
    internal fun signsIn(key: String): Boolean =
        key.removePrefix("${Store.STEAM.id}:").toIntOrNull() != null || key in com.droiddeck.launcher.ports.PortsState.steamFetches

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
            SteamTrouble.isPassing(error) -> context.getString(R.string.steam_store_unreachable)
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
    fun syncAccount(context: Context): Boolean {
        val saved = savedAccount(context)
        val stored = StoreAccounts.read(context, Store.STEAM)
        val storedId = stored?.optString("steam_id").orEmpty()
        if (saved != null && saved.id == storedId) {
            if (saved.name != stored?.optString("display_name")) {
                StoreAccounts.write(context, Store.STEAM, JSONObject().put("display_name", saved.name).put("steam_id", saved.id))
            }
            return false
        }
        if (saved == null && stored == null) return false
        if (saved == null) StoreAccounts.clear(context, Store.STEAM)
        else StoreAccounts.write(context, Store.STEAM, JSONObject().put("display_name", saved.name).put("steam_id", saved.id))
        plans.clear()
        SteamEngine.forget()
        forgetLibrary(context)
        StoresState.post {
            StoresState.library.remove(Store.STEAM)
            StoresState.problems.remove(Store.STEAM)
        }
        Log.i(TAG, if (saved == null) "no saved Steam sign-in" else "Steam sign-in found")
        return true
    }

    internal fun signInFailed(context: Context, error: String) {
        if (!isSignInError(error)) return
        val print = fingerprint(context)
        if (SteamEngine.attempted?.let { it != print } == true) return
        rejectedThisRun = print
        if (error in SIGNED_OUT) prefs(context).edit().putString("rejected", print).apply()
        StoreAccounts.clear(context, Store.STEAM)
        forgetLibrary(context)
        StoresState.logLine("Steam: the saved sign-in was not accepted ($error)")
        StoresState.post {
            StoresState.accounts.remove(Store.STEAM)
            StoresState.library.remove(Store.STEAM)
        }
    }

    fun downloading(): Boolean = StoresState.latestDownloads.any {
        it.store == Store.STEAM && (it.state == DownloadState.RUNNING || it.state == DownloadState.QUEUED)
    }

    /**
     * Pauses the Steam downloads when all they do is wait for a connection, so that Steam can start offline.
     * False when there is none to pause, or one may be writing.
     */
    fun pauseWaiting(): Boolean {
        val active = StoresState.latestDownloads.filter {
            it.store == Store.STEAM && (it.state == DownloadState.RUNNING || it.state == DownloadState.QUEUED)
        }
        if (active.none { it.waitingForNetwork } || active.any { it.state == DownloadState.RUNNING && !it.waitingForNetwork }) return false
        val keys = active.map { it.key }
        DownloadQueue.pauseAll { it.key in keys }
        return true
    }

    /** A Steam store download holds every session that could start the Steam client. */
    fun blocksSession(intent: Intent?): Boolean {
        val mode = intent?.getStringExtra(SessionService.EXTRA_MODE) ?: SessionService.MODE_STEAM
        return mode != SessionService.MODE_RUN && (downloading() || StoresState.uninstalling.keys.any { it.startsWith("${Store.STEAM.id}:") })
    }

    internal fun syncLibrary(context: Context, force: Boolean) {
        val app = context.applicationContext
        if (force) plans.clear()
        work.execute {
            val gen = accountGeneration.get()
            // The engine signs in to Steam before it lists the games, which takes seconds; the last list shows meanwhile.
            StoreLibraryCache.load(app, Store.STEAM)?.let { cached ->
                post(gen) { if (StoresState.library[Store.STEAM] == null) StoresState.library[Store.STEAM] = cached }
            }
            val answer = SteamEngine.library(app)
            if (!answer.optBoolean("ok")) {
                val error = answer.optString("error")
                if (isSignInError(error)) signInFailed(app, error)
                else post(gen) {
                    StoresState.problems[Store.STEAM] = errorText(app, answer)
                    if (StoresState.library[Store.STEAM] == null) StoresState.library[Store.STEAM] = emptyList()
                }
                return@execute
            }
            val art = runCatching { Library.steamLibraryArt(app).toMap() }.getOrDefault(emptyMap())
            val items = items(answer.optJSONArray("games"), art)
            StoresState.logLine("Steam: library has ${items.size} games")
            post(gen) {
                StoresState.problems.remove(Store.STEAM)
                StoresState.library[Store.STEAM] = items
            }
            StoreLibraryCache.save(app, Store.STEAM, items) { accountGeneration.get() == gen }
        }
    }

    private fun post(gen: Int, block: () -> Unit) = StoresState.post { if (accountGeneration.get() == gen) block() }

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
    internal fun plan(
        context: Context,
        appId: Int,
        language: String = SteamClient.language(context),
        stop: java.util.concurrent.atomic.AtomicBoolean? = null,
    ): Pair<Plan?, JSONObject> {
        val plan = plans[appId]?.takeIf { it.first == language }?.second ?: run {
            val answer = SteamEngine.plan(context, appId, language, stop)
            val error = answer.optString("error")
            if (isSignInError(error)) signInFailed(context, error)
            Plan.of(answer)?.also { plans[appId] = language to it } ?: return null to answer
        }
        if (plan.linuxBuild && linuxBuildRoute(context, appId, plan) == LinuxBuildRoute.REFUSE) return null to SteamEngine.failure(LINUX_BUILD)
        return plan to JSONObject().put("ok", true)
    }

    internal enum class LinuxBuildRoute { PROTON, DEFAULT_PROTON, REFUSE }

    /** A per-game request the guest has not applied yet: none, follow the default, or a Proton it lists or does not. */
    internal enum class PendingPick { NONE, DEFAULT, LISTED, UNLISTED }

    /**
     * The engine installs the Windows depots; a game with a Linux build gets those from the client only when it is mapped
     * to a Proton. The arm64 client's mappings are written from the app's per-game requests before the client starts, but
     * a pick of a Proton the guest does not list stays pending and maps nothing, and the guest drops a follow-the-default
     * mapping from a game whose Linux build runs natively on arm64.
     */
    internal fun linuxBuildRoute(mapping: String?, pick: PendingPick, arm64Client: Boolean, arm64Build: Boolean): LinuxBuildRoute = when {
        mapping?.contains("proton", ignoreCase = true) == true -> LinuxBuildRoute.PROTON
        !arm64Client || pick == PendingPick.UNLISTED -> LinuxBuildRoute.REFUSE
        pick == PendingPick.LISTED -> LinuxBuildRoute.PROTON
        arm64Build -> LinuxBuildRoute.REFUSE
        pick == PendingPick.DEFAULT -> LinuxBuildRoute.PROTON
        mapping.isNullOrEmpty() -> LinuxBuildRoute.DEFAULT_PROTON
        else -> LinuxBuildRoute.REFUSE
    }

    private fun linuxBuildRoute(context: Context, appId: Int, plan: Plan): LinuxBuildRoute {
        val config = runCatching { File(SteamClient.root(context), "config/config.vdf").readText() }.getOrNull()
        val mapping = config?.let { SteamStorage.compatMappings(it)[appId.toString()] }
        val arm64 = SteamClient.activeArch(context) != SteamClient.X86_64
        return linuxBuildRoute(mapping, if (arm64) pendingPick(context, appId.toString()) else PendingPick.NONE, arm64, plan.linuxArm64)
    }

    private fun pendingPick(context: Context, scope: String): PendingPick {
        if (!ProtonDefault.hasGameRequest(context, scope)) return PendingPick.NONE
        val choice = ProtonDefault.gameChoice(context, scope) ?: return PendingPick.DEFAULT
        return if (ProtonDefault.listed(ProtonDefault.state(context), choice)) PendingPick.LISTED else PendingPick.UNLISTED
    }

    internal fun keepWindowsBuild(context: Context, appId: Int, plan: Plan, library: File) {
        if (!plan.linuxBuild || installedIn(library, appId) || linuxBuildRoute(context, appId, plan) != LinuxBuildRoute.DEFAULT_PROTON) return
        if (!ProtonDefault.requestDefaultIfAbsent(context, appId.toString())) return
        StoresState.logLine("Steam: $appId also has a Linux build; it goes on the default Proton for the Windows build")
    }

    /** The engine writes no files over an installed build (already installed or left to the client to update), whatever its platform. */
    private fun installedIn(library: File, appId: Int): Boolean {
        val acf = File(library, "steamapps/appmanifest_$appId.acf")
        return acf.isFile && runCatching { SteamStorage.parseManifest(acf, acf.readText())?.installed }.getOrNull() == true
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

    internal val signOuts = java.util.concurrent.atomic.AtomicInteger()

    internal fun restore(context: Context, item: CatalogItem) {
        val app = context.applicationContext
        val appId = item.id.toIntOrNull() ?: return
        val guest = item.extra[LIBRARY] ?: return
        val seen = signOuts.get()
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
                synchronized(signOuts) {
                    // Signed out since this restore began: it waits for the user like the downloads paused then.
                    val held = signOuts.get() != seen
                    if (held) DownloadQueue.holdPaused(key(appId))
                    DownloadQueue.enqueue(app, entry) { SteamInstallJob(app, appId, guest) }
                    if (held) DownloadQueue.dropHeld(key(appId))
                }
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

    /** The folder name and token a download recorded for the game folder it made. */
    private fun claimRecord(context: Context, appId: Int, guest: String): Pair<String, String?>? =
        runCatching { createdMarker(context, appId, guest).readText() }.getOrNull()
            ?.let { it.substringBefore('\n') to it.substringAfter('\n', "").ifEmpty { null } }

    /** False for a folder put there since, even under the recorded name. */
    private fun holds(folder: File, token: String?): Boolean =
        token != null && runCatching { File(folder, CLAIM).readText() == token }.getOrDefault(false)

    /** Creates [folder] as this download's; false when something else put it there first. */
    private fun stamp(folder: File, token: String): Boolean {
        if (!folder.mkdirs()) {
            if (folder.isDirectory) return false
            throw java.io.IOException("could not create $folder")
        }
        try {
            File(folder, CLAIM).writeText(token)
        } catch (e: java.io.IOException) {
            File(folder, CLAIM).delete()
            folder.delete()
            throw e
        }
        return true
    }

    /** Whether this download made [folder]: decided by its first attempt and kept for every resume. */
    internal fun claimFolder(context: Context, appId: Int, guest: String, folder: File): Boolean {
        val marker = createdMarker(context, appId, guest)
        if (marker.isFile) {
            val (name, token) = claimRecord(context, appId, guest) ?: return false
            if (name != folder.name || token == null) return false
            if (!folder.exists()) stamp(folder, token)
            return holds(folder, token)
        }
        if (folder.exists()) return false
        val token = java.util.UUID.randomUUID().toString()
        marker.parentFile?.mkdirs()
        // A download that cannot record its folder fails here: it could neither clean up nor tell its folder on a resume.
        try {
            marker.writeText("${folder.name}\n$token")
            if (stamp(folder, token)) return true
        } catch (e: java.io.IOException) {
            marker.delete()
            throw e
        }
        marker.delete()
        return false
    }

    /**
     * Removes what a cancelled download left; a finished install stays. The game folder goes only when it is still the one
     * this download made and no other installed game uses it.
     */
    internal fun discardPartial(context: Context, appId: Int, guest: String) {
        // An unmounted library keeps its journal and ownership record, so a later cancel can still clean it up.
        val library = runCatching {
            SteamClient.engineLibraries(context).libraries.firstOrNull { SteamClient.sameLibrary(context, it.first, guest) }?.second
        }.getOrNull() ?: return
        val apps = File(library, "steamapps")
        val acf = File(apps, "appmanifest_$appId.acf")
        val manifest = acf.takeIf { it.isFile }?.let { f -> runCatching { SteamStorage.parseManifest(f, f.readText()) }.getOrNull() }
        val record = claimRecord(context, appId, guest)
        val dir = record?.first?.takeIf { validDir(it) }
        val folder = dir?.let { File(apps, "common/$it") }
        val ours = folder != null && holds(folder, record?.second)
        if (manifest?.installed == true) {
            if (ours) File(folder, CLAIM).delete()
            forgetJournal(context, appId, guest)
            return
        }
        val shared = dir != null && apps.listFiles { f -> f.name.startsWith("appmanifest_") && f.name != acf.name }.orEmpty().any { f ->
            runCatching { SteamStorage.parseManifest(f, f.readText()) }.getOrNull()?.installDir == dir
        }
        if (ours) {
            if (shared) File(folder, CLAIM).delete() else StoreInstalls.deleteTree(folder!!)
        }
        StoreInstalls.deleteTree(File(apps, "downloading/$appId"))
        File(apps, "downloading").listFiles { f -> f.name.startsWith("state_${appId}_") && f.name.endsWith(".patch") }?.forEach { it.delete() }
        if (manifest != null) acf.delete()
        forgetJournal(context, appId, guest)
        StoresState.logLine("Steam: removed the unfinished download of $appId")
    }
}

internal object SteamBackend : StoreBackend {
    override val store: Store = Store.STEAM

    override fun signIn(context: Context) {
        StoresState.logLine("Steam: sign in from the Steam client")
    }

    override fun signOut(context: Context) {
        // A waiting job would otherwise sign in again by itself with the Steam client's saved login.
        synchronized(SteamStore.signOuts) {
            SteamStore.signOuts.incrementAndGet()
            DownloadQueue.pauseAll { SteamStore.signsIn(it.key) }
        }
        SteamEngine.forget()
        SteamStore.forgetLibrary(context)
    }

    override fun syncLibrary(context: Context, force: Boolean) = SteamStore.syncLibrary(context, force)

    override fun loadShelves(context: Context, force: Boolean) {}

    override fun search(context: Context, query: String): List<CatalogItem> =
        StoresState.library[store].orEmpty().filter { it.title.contains(query, ignoreCase = true) }

    override fun install(context: Context, item: CatalogItem, root: File) = SteamStore.restore(context, item)

    override fun uninstall(context: Context, game: InstalledStoreGame) {}
}
