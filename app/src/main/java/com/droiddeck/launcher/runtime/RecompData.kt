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

    // Decomp Buddy's rules (src/stores.js): "Fallout 2: A Post Nuclear Role Playing Game" is Fallout 2, "Fallout 2" is
    // not Fallout, a possessive in front ("Sid Meier's Civilization II") is dropped, and only store editions such as
    // GOTY or Gold may follow the title.
    private val EDITION = Regex("^ (?:goty|game of the year|gold|complete|deluxe|definitive|anniversary|steam)(?: edition)?$")

    internal fun norm(title: String): String = title.lowercase().replace(Regex("[™®©]"), "").replace("&", " and ")
        .replace(Regex("\\([^)]*\\)"), " ").replace(Regex("^[\\w.]+(?: [\\w.]+)?'s "), "")
        .replace(Regex("[^a-z0-9:–-]+"), " ").replace(Regex("\\s+"), " ").trim()

    internal fun sameGame(wanted: String, store: String): Boolean {
        val t = norm(wanted).takeIf { it.isNotEmpty() } ?: return false
        val n = norm(store)
        return n == t || listOf(":", " -", " –", " :").any { n.startsWith(t + it) } || (n.startsWith("$t ") && EDITION.matches(n.substring(t.length)))
    }

    // The folder holding [name] (any case, up to 4 folders down), which is where the port expects to be pointed.
    internal fun folderWith(dir: File, name: String): File? {
        val want = name.lowercase()
        val stack = ArrayDeque(listOf(dir to 0))
        while (stack.isNotEmpty()) {
            val (d, depth) = stack.removeLast()
            val entries = d.listFiles() ?: continue
            if (entries.any { it.name.lowercase() == want }) return d
            if (depth < 4) entries.filter { it.isDirectory }.forEach { stack.addLast(it to depth + 1) }
        }
        return null
    }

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
            val file = entry.data.file
            for (install in inputs.installs.filter { sameGame(entry.game, it.title) }) {
                val dir = if (file == null) install.host else folderWith(install.host, file) ?: continue
                val rel = dir.relativeTo(install.host).invariantSeparatorsPath.trim('/')
                return State.Found(install.store, dir, if (rel.isEmpty()) install.guest else "${install.guest.trimEnd('/')}/$rel")
            }
            inputs.owned.firstOrNull { sameGame(entry.game, it.title) }?.let { return State.Owned(it.store, it.item) }
        }
        return if (entry.data.kind == RecompCatalog.DataKind.NONE) State.NotNeeded else State.BringYourOwn(entry.data)
    }
}
