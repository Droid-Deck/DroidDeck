package com.droiddeck.launcher.frontend

import android.app.ActivityManager
import android.content.Context
import com.droiddeck.launcher.frontend.SteamAppInfo.ControllerSupport
import com.droiddeck.launcher.input.InputLibraries
import com.droiddeck.launcher.input.InputLibrary
import com.droiddeck.launcher.input.InputProfile
import com.droiddeck.launcher.input.InputProfiles
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreSizes
import com.droiddeck.launcher.stores.StoresState

internal object GameContextHints {
    private const val GIB = 1L shl 30

    fun controller(
        context: Context, game: Library.SteamGame,
        lookup: (java.io.File, Int) -> ControllerSupport? = SteamAppInfo::controllerSupport,
    ): ControllerSupport? {
        if (!Library.fromSteamClient(game) || game.soundtrack || game.appId <= 0) return null
        if (!followsDefault(InputLibraries.read(context), game.profileKey)) return null
        return lookup(SteamAppInfo.appinfoFile(context), game.appId)
    }

    internal fun followsDefault(library: InputLibrary, scope: String): Boolean {
        val selection = library.selection(false)
        return scope !in library.games && "game:$scope" !in library.games &&
            selection.profile == InputProfiles.AUTO && selection.parts.isEmpty() && library.steam == InputProfile.GAME
    }

    fun totalMemory(context: Context): Long {
        val info = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(info)
        return info.totalMem
    }

    fun largeForMemory(bytes: Long?, ram: Long): Boolean = when {
        bytes == null || ram <= 0 -> false
        ram <= 8 * GIB -> bytes >= 25 * GIB
        ram <= 12 * GIB -> bytes >= 60 * GIB
        else -> false
    }

    private class Install(val ram: Long, val path: String, val storeKey: String?) {
        fun guarded() = largeForMemory(storeKey?.let { StoreSizes.onDisk[it] } ?: FolderSizes.known[path], ram)
    }

    // A new game can be queued while the previous one is still playing.
    private val launches = LinkedHashMap<String, Install>()
    private var activeScope: String? = null

    fun setActive(scope: String?) {
        synchronized(launches) { activeScope = scope }
    }

    fun prepare(context: Context, game: Library.SteamGame) {
        val ram = totalMemory(context)
        if (ram !in 1..12 * GIB) return
        val installed = game.storeId?.let { id -> Store.byId(game.source)?.let { StoresState.installedGame(it, id) } }
        val folder = installed?.folder ?: game.gameFiles ?: return
        if (installed != null) StoreSizes.requestDisk(context, installed.key, installed)
        else {
            FolderSizes.load(context)
            FolderSizes.request(folder)
        }
        val install = Install(ram, folder.path, installed?.key)
        synchronized(launches) {
            launches.remove(game.hintKey)
            launches[game.hintKey] = install
            if (launches.size > 8) launches.remove(launches.keys.first { it != activeScope })
        }
    }

    fun guarded(scope: String?): Boolean = scope != null && synchronized(launches) { launches[scope] }?.guarded() == true
}
