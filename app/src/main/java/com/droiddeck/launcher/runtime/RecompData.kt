package com.droiddeck.launcher.runtime

import android.content.Context
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreInstallRoot
import com.droiddeck.launcher.stores.StoresState
import com.droiddeck.launcher.stores.steam.SteamClient
import com.droiddeck.launcher.stores.steam.SteamLibraryFolders
import java.io.File

// The catalogs name the game a PC port needs but not its store ids, so ownership is matched by title against
// the player's own libraries. Console recomps need a dump, which no store sells, and are never matched.
object RecompData {
    sealed class State {
        object NotNeeded : State()
        class BringYourOwn(val data: RecompCatalog.Data) : State()
        class Found(val store: Store, val host: File, val guest: String) : State()
        class Owned(val store: Store, val item: CatalogItem?) : State()
    }

    class Install(val store: Store, val title: String, val host: File, val guest: String)

    class Owner(val store: Store, val title: String, val item: CatalogItem?)

    class Inputs(val installs: List<Install>, val owned: List<Owner>)

    private val EDITION = Regex(
        "\\b(game of the year|goty|definitive|enhanced|complete|classic|gold|anniversary|special|deluxe|ultimate|remastered)( edition)?\\b|\\bedition\\b",
    )

    internal fun titleKey(title: String): String =
        title.lowercase().replace(Regex("[™®©]"), "").replace(Regex("[:\\-–—_'’.,!?&()\\[\\]]"), " ")
            .replace(EDITION, " ").replace(Regex("^the "), "").filter { it.isLetterOrDigit() }

    fun inputs(context: Context, steamOwned: Collection<Pair<Int, String>>): Inputs {
        val root = LinuxRuntime.rootDir(context)
        val installs = mutableListOf<Install>()
        StoresState.installed.forEach { game ->
            installs += Install(game.sidecar.store, game.sidecar.title, game.folder, guestPath(context, root, game.folder))
        }
        runCatching {
            SteamLibraryFolders.installed(SteamClient.libraries(context)).forEach { (_, app) ->
                val dir = app.installDir ?: return@forEach
                installs += Install(Store.STEAM, app.name, File(app.library.host, "steamapps/common/$dir"),
                    "${app.library.guest.trimEnd('/')}/steamapps/common/$dir")
            }
        }
        val owned = StoresState.library.flatMap { (store, list) -> list.filter { it.accessible }.map { Owner(store, it.title, it) } } +
            steamOwned.map { (_, name) -> Owner(Store.STEAM, name, null) }
        return Inputs(installs, owned)
    }

    private fun guestPath(context: Context, root: File, host: File): String {
        val r = root.absolutePath.trimEnd('/')
        val h = host.absolutePath
        return if (h.startsWith("$r/")) h.removePrefix(r) else StoreInstallRoot.guestPath(context, host)
    }

    fun resolve(entry: RecompCatalog.Entry, inputs: Inputs): State {
        if (entry.pc) {
            val key = titleKey(entry.game).takeIf { it.length >= 3 }
            if (key != null) {
                inputs.installs.firstOrNull { titleKey(it.title) == key }?.let { return State.Found(it.store, it.host, it.guest) }
                inputs.owned.firstOrNull { titleKey(it.title) == key }?.let { return State.Owned(it.store, it.item) }
            }
        }
        return if (entry.data.kind == RecompCatalog.DataKind.NONE) State.NotNeeded else State.BringYourOwn(entry.data)
    }
}
