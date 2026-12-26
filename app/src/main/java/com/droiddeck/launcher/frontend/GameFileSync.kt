package com.droiddeck.launcher.frontend

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.R
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.session.GameStorage
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SteamLibraries
import com.droiddeck.launcher.stores.StoreInstallRoot
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object GameFileSync {
    private const val SHOWN_SKIPPED = 5
    private val worker = Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "game-file-sync").apply { isDaemon = true } }
    private fun prefs(context: Context) = context.getSharedPreferences("game_files", Context.MODE_PRIVATE)
    fun folder(context: Context): String? = prefs(context).getString("folder", null)

    fun start(context: Context) {
        val app = context.applicationContext
        worker.scheduleWithFixedDelay({
            runCatching { syncConfigured(app) }.onFailure { Log.w("GameFileSync", "Sync failed: ${it.message}") }
        }, 0, 30, TimeUnit.SECONDS)
    }

    /** Games the last sync left alone because their storage was not there. */
    fun skipped(context: Context): List<String> = prefs(context).getString("skipped", null)?.split('/').orEmpty()

    fun skippedMessage(context: Context, games: List<String>): String? {
        if (games.isEmpty()) return null
        val more = games.size - SHOWN_SKIPPED
        val names = games.take(SHOWN_SKIPPED).joinToString() + if (more > 0) ", +$more" else ""
        return context.getString(R.string.game_sync_skipped, names)
    }

    @Synchronized internal fun syncConfigured(context: Context) {
        val path = folder(context) ?: return
        sync(context, File(path))
    }

    @Synchronized fun enable(context: Context, folder: File): List<String> {
        // Someone is looking: say that a library cannot be read rather than leave its games out unmentioned.
        val skipped = sync(context, folder, everyLibrary = true)
        prefs(context).edit().putString("folder", folder.absolutePath).apply()
        return skipped
    }

    @Synchronized fun disable(context: Context) {
        prefs(context).edit().remove("folder").remove("skipped").apply()
    }

    @Synchronized private fun sync(context: Context, folder: File, everyLibrary: Boolean = false): List<String> {
        check(LinuxRuntime.isInstalled(context)) { context.getString(R.string.game_sync_err_runtime) }
        check(File(SessionPrefs.activeSteamRoot(context), "steamapps").isDirectory) { context.getString(R.string.game_sync_err_steam_library) }
        val storage = GameStorage.effective(context)
        val unreadable = HashSet<String>()
        val games = Library.launchableGames(context, strictRead = true, unreadable = unreadable.takeUnless { everyLibrary })
        fun unavailable(library: String) = missing(library) || SteamLibraries.canonical(File(library)) in unreadable
        // Inventories written before libraries were recorded only have the last synced card to go by.
        val unrecorded = (listOfNotNull(prefs(context).getString("storagePath", null)) +
            SteamLibraries.list(context).map { it.path }).firstOrNull(::unavailable)
        val roots = listOfNotNull(storage?.let { File(it.path) }) + SteamLibraries.list(context).map { it.host } +
            AddedGames.roots(context).map { it.host } + StoreInstallRoot.roots(context)
        val skipped = GameFiles.sync(
            context, folder, games, unmounted = AddedGames.unmountedShortcuts(context, games),
            library = { libraryOf(it, roots) }, unrecorded = unrecorded, missing = ::unavailable,
        )
        prefs(context).edit().putString("storagePath", storage?.path).putString("skipped", skipped.joinToString("/").ifEmpty { null }).apply()
        return skipped
    }

    private fun libraryOf(game: Library.SteamGame, roots: List<File>): String? =
        game.manifest?.parentFile?.parentFile?.path ?: game.gameFiles?.let { files ->
            roots.filter { files.toPath().startsWith(it.toPath()) }.maxByOrNull { it.path.length }?.path
        }

    private fun missing(path: String): Boolean = File(path).let { !GameStorage.attached(it) || !libraryReadable(it) }

    internal fun libraryReadable(dir: File): Boolean =
        dir.listFiles() != null || (!dir.exists() && dir.parentFile?.isDirectory == true)
}
