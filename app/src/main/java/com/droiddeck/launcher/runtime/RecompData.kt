package com.droiddeck.launcher.runtime

import android.content.Context
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreInstallRoot
import com.droiddeck.launcher.stores.StoresState
import com.droiddeck.launcher.stores.steam.SteamClient
import com.droiddeck.launcher.stores.steam.SteamLibraryFolders
import java.io.File

object RecompData {
    private const val PROBE_DEPTH = 3

    sealed class State {
        object NotNeeded : State()
        class BringYourOwn(val data: RecompCatalog.Data) : State()
        class Found(val store: Store, val host: File, val guest: String) : State()
        class Owned(val store: Store, val item: CatalogItem?) : State()
        class Missing(val refs: List<RecompCatalog.StoreRef>) : State()
        class Incomplete(val store: Store, val host: File) : State()
    }

    class Install(val store: Store, val id: String, val host: File, val guest: String)

    class Inputs(val installs: List<Install>, val owned: Set<String>, val items: Map<String, CatalogItem>)

    fun key(store: Store, id: String) = "${store.name}:$id"

    // Scans the folders that the store installs and the Steam client libraries cover; called off the main thread.
    fun inputs(context: Context, steamOwned: Collection<Int>): Inputs {
        val root = LinuxRuntime.rootDir(context)
        val installs = mutableListOf<Install>()
        StoresState.installed.forEach { game ->
            installs += Install(game.sidecar.store, game.sidecar.id, game.folder, guestPath(context, root, game.folder))
        }
        runCatching {
            SteamLibraryFolders.installed(SteamClient.libraries(context)).forEach { (appId, app) ->
                val dir = app.installDir ?: return@forEach
                installs += Install(Store.STEAM, appId.toString(), File(app.library.host, "steamapps/common/$dir"),
                    "${app.library.guest.trimEnd('/')}/steamapps/common/$dir")
            }
        }
        val items = StoresState.library.flatMap { (store, list) -> list.filter { it.accessible }.map { key(store, it.id) to it } }.toMap()
        val owned = items.keys + steamOwned.map { key(Store.STEAM, it.toString()) }
        return Inputs(installs, owned, items)
    }

    private fun guestPath(context: Context, root: File, host: File): String {
        val r = root.absolutePath.trimEnd('/')
        val h = host.absolutePath
        return if (h.startsWith("$r/")) h.removePrefix(r) else StoreInstallRoot.guestPath(context, host)
    }

    fun resolve(entry: RecompCatalog.Entry, inputs: Inputs, probe: (File, String) -> File? = ::probeDir): State {
        val data = entry.data
        return when (data.kind) {
            RecompCatalog.DataKind.NONE -> State.NotNeeded
            RecompCatalog.DataKind.ROM, RecompCatalog.DataKind.DUMP -> State.BringYourOwn(data)
            RecompCatalog.DataKind.STORE -> {
                var incomplete: State.Incomplete? = null
                for (ref in data.stores) {
                    val install = inputs.installs.firstOrNull { it.store == ref.store && it.id == ref.id } ?: continue
                    val pattern = data.probe ?: return State.Found(ref.store, install.host, install.guest)
                    val dir = probe(install.host, pattern)
                    if (dir != null) {
                        val rel = dir.relativeTo(install.host).invariantSeparatorsPath.trim('/')
                        return State.Found(ref.store, dir, if (rel.isEmpty()) install.guest else "${install.guest.trimEnd('/')}/$rel")
                    }
                    incomplete = incomplete ?: State.Incomplete(ref.store, install.host)
                }
                incomplete?.let { return it }
                data.stores.firstOrNull { key(it.store, it.id) in inputs.owned }?.let { ref ->
                    return State.Owned(ref.store, inputs.items[key(ref.store, ref.id)])
                }
                State.Missing(data.stores)
            }
        }
    }

    // Returns the shallowest folder under [root] that holds [relative], matching each path part without case,
    // because Windows store builds ship names such as PAK0.PAK or DIABDAT.MPQ in any case.
    fun probeDir(root: File, relative: String): File? {
        val parts = relative.split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        var level = listOf(root)
        repeat(PROBE_DEPTH + 1) {
            level.firstOrNull { resolveParts(it, parts) != null }?.let { return it }
            level = level.flatMap { dir -> dir.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }.orEmpty() }
        }
        return null
    }

    private fun resolveParts(base: File, parts: List<String>): File? {
        var cur = base
        for ((i, part) in parts.withIndex()) {
            val next = File(cur, part).takeIf { it.exists() }
                ?: cur.listFiles()?.firstOrNull { it.name.equals(part, ignoreCase = true) } ?: return null
            if (i < parts.lastIndex && !next.isDirectory) return null
            cur = next
        }
        return cur
    }
}
