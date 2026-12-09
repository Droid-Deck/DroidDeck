package com.droiddeck.launcher.ports

import android.content.Context
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoresState
import com.droiddeck.launcher.stores.steam.SteamClient
import com.droiddeck.launcher.stores.steam.SteamLibraryFolders
import java.io.File

// Whether the player has the PC game a port needs: installed (with its folder) or only owned in a store.
// A Steam app ID the catalog mentions is matched by ID alone; everything else by title, with Decomp Buddy's rules.
object PortMatch {
    // A game the player owns or has installed. [folder] is set when its files are on this device.
    class Copy(val store: Store, val id: String?, val title: String, val folder: File?, val item: CatalogItem?)

    enum class How { EXACT, TITLE }

    class Found(val copy: Copy, val how: How) {
        val installed get() = copy.folder != null
    }

    fun copies(context: Context): List<Copy> {
        val out = mutableListOf<Copy>()
        val seen = HashSet<String>()
        StoresState.installed.forEach { g ->
            if (seen.add(g.folder.absolutePath)) out += Copy(g.sidecar.store, g.sidecar.id, g.sidecar.title, g.folder, null)
        }
        runCatching {
            SteamLibraryFolders.installed(SteamClient.libraries(context)).forEach { (appId, app) ->
                val dir = app.installDir ?: return@forEach
                val folder = File(app.library.host, "steamapps/common/$dir")
                if (folder.isDirectory && seen.add(folder.absolutePath)) out += Copy(Store.STEAM, appId.toString(), app.name, folder, null)
            }
        }
        StoresState.library.forEach { (store, list) ->
            list.filter { it.accessible }.forEach { out += Copy(store, it.id, it.title, null, it) }
        }
        return out
    }

    // Each copy filed under every title a port could ask for it by, so matching is a map lookup per port title.
    class Index(copies: List<Copy>) {
        val byTitle: Map<String, List<Copy>> = HashMap<String, MutableList<Copy>>().also { m ->
            copies.forEach { c -> keys(c.title).forEach { k -> m.getOrPut(k) { mutableListOf() } += c } }
        }
        val bySteamId: Map<String, List<Copy>> = copies.filter { it.store == Store.STEAM && it.id != null }.groupBy { it.id!! }
    }

    // Best first: installed before owned, an ID match before a title match.
    fun find(port: PortCatalog.Port, index: Index): List<Found> {
        val candidates = port.titles.flatMap { index.byTitle[norm(it)].orEmpty() } + port.steamAppIds.flatMap { index.bySteamId[it].orEmpty() }
        return candidates.distinct().mapNotNull { c -> how(port, c)?.let { Found(c, it) } }
            .sortedWith(compareBy({ !it.installed }, { it.how.ordinal }))
            .distinctBy { "${it.copy.store.id}:${it.copy.id ?: it.copy.title}:${it.installed}" }
    }

    fun find(port: PortCatalog.Port, copies: List<Copy>): List<Found> = find(port, Index(copies))

    internal fun how(port: PortCatalog.Port, copy: Copy): How? {
        if (copy.store == Store.STEAM && port.steamAppIds.isNotEmpty()) return if (copy.id in port.steamAppIds) How.EXACT else null
        val keys = keys(copy.title)
        return if (port.titles.any { norm(it) in keys }) How.TITLE else null
    }

    // Decomp Buddy's rules (src/stores.js): a subtitle after a colon or dash is fine, a leading possessive
    // ("Sid Meier's") is dropped, and only store-edition words may follow the title.
    private val EDITION = Regex(" (?:goty|game of the year|gold|complete|deluxe|definitive|anniversary|enhanced|remastered|classic|steam|gog)(?: edition)?$")
    private val MARKS = Regex("[™®©]")
    private val PARENS = Regex("\\([^)]*\\)")
    private val POSSESSIVE = Regex("^[\\w.]+(?: [\\w.]+)?'s ")
    private val OTHER = Regex("[^a-z0-9:–-]+")
    private val SPACES = Regex("\\s+")
    private val SEPARATORS = listOf(":", " -", " –", " :")

    internal fun norm(title: String): String = title.lowercase().replace(MARKS, "").replace("&", " and ")
        .replace(PARENS, " ").replace(POSSESSIVE, "").replace(OTHER, " ").replace(SPACES, " ").trim()

    // The titles a store title answers to: itself, what comes before each subtitle, and itself without an edition.
    internal fun keys(store: String): Set<String> {
        val n = norm(store)
        val out = mutableSetOf(n)
        for (sep in SEPARATORS) {
            var i = n.indexOf(sep)
            while (i > 0) {
                out += n.substring(0, i)
                i = n.indexOf(sep, i + 1)
            }
        }
        EDITION.find(n)?.let { out += n.substring(0, it.range.first) }
        return out.filterTo(HashSet()) { it.length >= 2 }
    }

    internal fun sameGame(wanted: String, store: String): Boolean = norm(wanted) in keys(store)

    // The file a port names, matched without case, up to 4 folders below [dir].
    // Names come from a remote catalog, so "." and ".." are refused and a match reached through a link that leaves
    // [dir] does not count.
    fun locate(dir: File, name: String): File? {
        val parts = name.replace('\\', '/').split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty() || parts.any { it == "." || it == ".." }) return null
        val base = runCatching { dir.canonicalPath.trimEnd('/') + "/" }.getOrNull() ?: return null
        var level = listOf(dir)
        repeat(5) {
            for (d in level) resolve(d, parts, base)?.let { return it }
            // A linked folder that leads out of [dir] is not searched.
            level = level.flatMap { d -> d.listFiles()?.filter { it.isDirectory && runCatching { it.canonicalPath.startsWith(base) }.getOrDefault(false) }?.sortedBy { it.name }.orEmpty() }
            if (level.size > 400) return null
        }
        return null
    }

    // Each step of the name must stay inside [inside] (a canonical folder path ending in "/"), so no part of the search
    // walks through a link that leads out of it.
    private fun resolve(base: File, parts: List<String>, inside: String): File? {
        var cur = base
        for ((i, part) in parts.withIndex()) {
            val next = File(cur, part).takeIf { it.exists() } ?: cur.listFiles()?.firstOrNull { it.name.equals(part, ignoreCase = true) } ?: return null
            if (!runCatching { next.canonicalPath.startsWith(inside) }.getOrDefault(false)) return null
            if (i < parts.lastIndex && !next.isDirectory) return null
            cur = next
        }
        return cur
    }
}
