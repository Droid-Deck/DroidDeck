package com.droiddeck.launcher.frontend

import com.droiddeck.launcher.stores.InstalledStoreGame
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import com.droiddeck.launcher.stores.StoreInstalls
import com.droiddeck.launcher.stores.StoresState
import java.io.File

object GameRemoval {
    enum class Kind { STORE, SHORTCUT, LAUNCHER, FOREIGN }

    fun kind(game: Library.SteamGame): Kind = when {
        game.library == Library.EPIC_LAUNCHER || game.library == Library.BATTLENET_LAUNCHER -> Kind.LAUNCHER
        game.library == Library.STEAM_SHORTCUT -> Kind.FOREIGN
        game.library == Library.ADDED && game.source == Library.ADDED -> Kind.SHORTCUT
        else -> Kind.STORE
    }

    class SteamFiles(val dir: File?, val manifest: File, val partial: File?)

    fun steamFiles(game: Library.SteamGame): SteamFiles? {
        val dir = game.gameFiles ?: return leftover(game)
        val common = dir.parentFile ?: return null
        if (common.name != (if (game.soundtrack) "music" else "common")) return null
        val steamapps = common.parentFile ?: return null
        if (steamapps.name != "steamapps") return null
        val manifest = File(steamapps, "appmanifest_${game.appId}.acf")
        if (!manifest.isFile) return null
        if (!declares(manifest, game.appId)) return null
        return SteamFiles(dir, manifest, File(steamapps, "downloading/${game.appId}"))
    }

    fun delete(target: SteamFiles): Boolean {
        target.dir?.let { dir ->
            StoreInstalls.deleteTree(dir)
            if (dir.exists()) return false
        }
        target.partial?.let { StoreInstalls.deleteTree(it) }
        target.manifest.delete()
        return !target.manifest.exists()
    }

    fun storeGame(game: Library.SteamGame): InstalledStoreGame? {
        val folder = game.gameFiles ?: return null
        val store = Store.byId(game.source)
        val id = game.storeId
        if (store != null && id != null) StoresState.installedGame(store, id)?.let { return it }
        val sidecar = StoreGameSidecar.read(folder)?.takeIf { it.isInstalled } ?: return null
        return InstalledStoreGame(sidecar, folder)
    }

    private fun leftover(game: Library.SteamGame): SteamFiles? {
        val manifest = game.manifest?.takeIf(File::isFile) ?: return null
        val text = runCatching { manifest.readText() }.getOrNull() ?: return null
        if (!declares(text, game.appId) || Library.installDir(text) == Library.seededInstallDir(game.appId)) return null
        val steamapps = manifest.parentFile ?: return null
        return SteamFiles(null, manifest, File(steamapps, "downloading/${game.appId}"))
    }

    private fun declares(manifest: File, appId: Int): Boolean =
        runCatching { manifest.readText() }.getOrNull()?.let { declares(it, appId) } == true

    private fun declares(manifestText: String, appId: Int): Boolean =
        Regex("\"appid\"\\s+\"$appId\"").containsMatchIn(manifestText)
}
