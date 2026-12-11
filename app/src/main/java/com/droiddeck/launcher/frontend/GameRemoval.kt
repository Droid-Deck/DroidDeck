package com.droiddeck.launcher.frontend

import com.droiddeck.launcher.storage.SteamStorage
import com.droiddeck.launcher.stores.InstalledStoreGame
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import com.droiddeck.launcher.stores.StoreInstalls
import com.droiddeck.launcher.stores.StoresState
import java.io.File

object GameRemoval {
    enum class Kind { STORE, SHORTCUT, LAUNCHER }

    fun kind(game: Library.SteamGame): Kind = when {
        game.library == Library.EPIC_LAUNCHER || game.library == Library.BATTLENET_LAUNCHER -> Kind.LAUNCHER
        game.library == Library.ADDED && game.source == Library.ADDED -> Kind.SHORTCUT
        else -> Kind.STORE
    }

    class SteamFiles(val dir: File, val manifest: File, val partial: File?)

    fun steamFiles(game: Library.SteamGame): SteamFiles? {
        val dir = game.gameFiles ?: return null
        val common = dir.parentFile ?: return null
        if (common.name != (if (game.soundtrack) "music" else "common")) return null
        val steamapps = common.parentFile ?: return null
        if (steamapps.name != "steamapps") return null
        val manifest = File(steamapps, "appmanifest_${game.appId}.acf")
        if (!manifest.isFile) return null
        if (!declares(manifest, game.appId)) return null
        return SteamFiles(dir, manifest, File(steamapps, "downloading/${game.appId}"))
    }

    private val deleteLock = Any()

    fun delete(target: SteamFiles): Boolean {
        synchronized(deleteLock) {
            if (!sharedInstallDir(target.manifest, target.dir.name)) {
                val dirs = matchingDirs(target.dir) ?: return false
                for (dir in dirs) {
                    StoreInstalls.deleteTree(dir)
                    if (dir.exists()) return false
                }
            }
            target.partial?.let { StoreInstalls.deleteTree(it) }
            target.manifest.delete()
            return !target.manifest.exists()
        }
    }

    private fun matchingDirs(targetDir: File): List<File>? {
        val parent = targetDir.parentFile ?: return if (targetDir.exists()) listOf(targetDir) else emptyList()
        if (!parent.exists()) return if (targetDir.exists()) listOf(targetDir) else emptyList()
        val want = targetDir.name.trim()
        val entries = parent.listFiles() ?: return null
        val matches = entries.filter { f ->
            f.name.trim().equals(want, ignoreCase = true) && (f.name == targetDir.name || f.isDirectory)
        }
        return if (matches.isNotEmpty()) matches else if (targetDir.exists()) listOf(targetDir) else emptyList()
    }

    internal fun sharedInstallDir(manifest: File, installDir: String): Boolean {
        val apps = manifest.parentFile ?: return true
        val want = installDir.trim()
        val others = apps.listFiles { f ->
            f.name.startsWith("appmanifest_") && f.name.endsWith(".acf") && f.name != manifest.name
        } ?: return true
        return others.any { f ->
            val parsed = runCatching { SteamStorage.parseManifest(f, f.readText()) }.getOrNull()
            parsed?.installDir?.trim()?.equals(want, ignoreCase = true) ?: true
        }
    }

    fun storeGame(game: Library.SteamGame): InstalledStoreGame? {
        val folder = game.gameFiles ?: return null
        val store = Store.byId(game.source)
        val id = game.storeId
        if (store != null && id != null) StoresState.installedGame(store, id)?.let { return it }
        val sidecar = StoreGameSidecar.read(folder)?.takeIf { it.isInstalled } ?: return null
        return InstalledStoreGame(sidecar, folder)
    }

    private fun declares(manifest: File, appId: Int): Boolean =
        runCatching { manifest.readText() }.getOrNull()?.let { Regex("\"appid\"\\s+\"$appId\"").containsMatchIn(it) } == true
}
