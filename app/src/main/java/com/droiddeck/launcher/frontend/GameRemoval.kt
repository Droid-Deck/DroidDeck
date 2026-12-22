package com.droiddeck.launcher.frontend

import com.droiddeck.launcher.storage.SteamStorage
import com.droiddeck.launcher.stores.InstalledStoreGame
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import com.droiddeck.launcher.stores.StoreInstalls
import com.droiddeck.launcher.stores.StoresState
import java.io.File
import java.util.Locale

object GameRemoval {
    enum class Kind { STORE, SHORTCUT, LAUNCHER, FOREIGN }

    fun kind(game: Library.SteamGame): Kind = when {
        game.library == Library.EPIC_LAUNCHER || com.droiddeck.launcher.runtime.WindowsClient.byLibrary(game.library) != null -> Kind.LAUNCHER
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

    private val deleteLock = Any()

    fun delete(target: SteamFiles): Boolean {
        synchronized(deleteLock) {
            target.dir?.takeUnless { sharedInstallDir(target.manifest, it) }?.let { installed ->
                val dirs = matchingDirs(installed) ?: return false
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

    private fun foldCase(name: String): String = name.trim().lowercase(Locale.ROOT).uppercase(Locale.ROOT)

    private fun matchingDirs(targetDir: File): List<File>? {
        val parent = targetDir.parentFile ?: return if (targetDir.exists()) listOf(targetDir) else emptyList()
        if (!parent.exists()) return if (targetDir.exists()) listOf(targetDir) else emptyList()
        val want = foldCase(targetDir.name)
        val entries = parent.listFiles() ?: return null
        val matches = entries.filter { f ->
            foldCase(f.name) == want && (f.name == targetDir.name || f.isDirectory)
        }
        return if (matches.isNotEmpty()) matches else if (targetDir.exists()) listOf(targetDir) else emptyList()
    }

    internal fun sharedInstallDir(manifest: File, targetDir: File): Boolean {
        val apps = manifest.parentFile ?: return true
        val targetNamespace = targetDir.parentFile?.name ?: return true
        val want = foldCase(targetDir.name)
        val others = apps.listFiles { f ->
            f.name.startsWith("appmanifest_") && f.name.endsWith(".acf") && f.name != manifest.name
        } ?: return true
        return others.any { f ->
            val dir = runCatching { SteamStorage.parseManifest(f, f.readText()) }.getOrNull()?.installDir
                ?: return@any true
            if (foldCase(dir) != want) return@any false
            val ns = siblingNamespace(apps, dir)
            ns == null || ns == targetNamespace
        }
    }

    // Steam appmanifest_*.acf files do not record common vs music, so ambiguous matches return null to preserve files.
    private fun siblingNamespace(apps: File, installDir: String): String? {
        val commonDir = File(apps, "common")
        val musicDir = File(apps, "music")
        val exactCommon = hasDirEntry(commonDir, installDir, exactOnly = true) ?: return null
        val exactMusic = hasDirEntry(musicDir, installDir, exactOnly = true) ?: return null
        if (exactCommon != exactMusic) return if (exactCommon) "common" else "music"
        if (exactCommon) return null
        val aliasCommon = hasDirEntry(commonDir, installDir, exactOnly = false) ?: return null
        val aliasMusic = hasDirEntry(musicDir, installDir, exactOnly = false) ?: return null
        return when {
            aliasCommon && !aliasMusic -> "common"
            aliasMusic && !aliasCommon -> "music"
            else -> null
        }
    }

    private fun hasDirEntry(parent: File, installDir: String, exactOnly: Boolean): Boolean? {
        if (!parent.exists() || !parent.isDirectory) return false
        val entries = parent.listFiles() ?: return null
        val want = foldCase(installDir)
        return entries.any { f ->
            f.isDirectory && if (exactOnly) f.name == installDir else foldCase(f.name) == want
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
