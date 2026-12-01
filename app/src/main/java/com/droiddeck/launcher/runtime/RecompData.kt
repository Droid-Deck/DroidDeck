package com.droiddeck.launcher.runtime

import android.content.Context
import com.droiddeck.launcher.core.FileUtils
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreInstallRoot
import com.droiddeck.launcher.stores.StoresState
import com.droiddeck.launcher.stores.steam.SteamClient
import com.droiddeck.launcher.stores.steam.SteamLibraryFolders
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.zip.CRC32

// Whether the player already has the PC game a port needs. A store whose release IDs are known for the game
// (RecompStoreIds) is matched by ID only; any other store by title. A match counts once the file the catalog
// names is in the install, and is the right version when a catalog gives its hash or size.
object RecompData {
    sealed class State {
        object NotNeeded : State()
        class BringYourOwn(val data: RecompCatalog.Data) : State()
        class Found(val store: Store, val host: File, val guest: String, val exact: Boolean, val checked: Boolean) : State()
        class Incomplete(val store: Store, val host: File, val file: String, val wrongVersion: Boolean) : State()
        class Owned(val store: Store, val item: CatalogItem?, val exact: Boolean) : State()
    }

    class Install(val store: Store, val id: String?, val title: String, val host: File, val guest: String)

    class Owner(val store: Store, val id: String?, val title: String, val item: CatalogItem?)

    class Inputs(
        val installs: List<Install>, val owned: List<Owner>,
        val ids: Map<String, RecompStoreIds.Ids> = emptyMap(), val gogSlugs: Map<String, String> = emptyMap(),
        val hasher: (File, String) -> String? = ::hashOf, val done: () -> Unit = {}, val cachedOnly: Boolean = false,
    )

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

    enum class Match { EXACT, TITLE }

    internal fun match(entry: RecompCatalog.Entry, inputs: Inputs, store: Store, id: String?, title: String): Match? {
        val known = entry.igdb?.let { inputs.ids[it] }?.of(store).orEmpty()
        if (known.isEmpty()) return if (sameGame(entry.game, title)) Match.TITLE else null
        val key = when (store) {
            Store.STEAM -> id
            Store.GOG -> id?.let { inputs.gogSlugs[it] }
            else -> null
        } ?: return if (store == Store.EPIC && sameGame(entry.game, title)) Match.TITLE else null
        return if (key.lowercase() in known) Match.EXACT else null
    }

    // The file a catalog names, as a relative path matched without case, up to 4 folders below [dir].
    internal fun locate(dir: File, path: String): File? {
        val parts = path.split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        var level = listOf(dir)
        repeat(5) {
            for (d in level) resolve(d, parts)?.let { return it }
            level = level.flatMap { d -> d.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }.orEmpty() }
        }
        return null
    }

    private fun resolve(base: File, parts: List<String>): File? {
        var cur = base
        for ((i, part) in parts.withIndex()) {
            val next = File(cur, part).takeIf { it.exists() } ?: cur.listFiles()?.firstOrNull { it.name.equals(part, ignoreCase = true) } ?: return null
            if (i < parts.lastIndex && !next.isDirectory) return null
            cur = next
        }
        return cur.takeIf { it.isFile }
    }

    private fun folderOf(found: File, path: String): File {
        var dir = found.parentFile!!
        repeat(path.split('/').filter { it.isNotEmpty() }.size - 1) { dir = dir.parentFile ?: dir }
        return dir
    }

    // null: a hash is needed but not known yet (the bulk pass reads only hashes already cached).
    private fun rightVersion(data: RecompCatalog.Data, file: File, inputs: Inputs): Boolean? {
        if (data.size > 0 && file.length() != data.size) return false
        if (data.hashes.isEmpty()) return true
        var unknown = false
        for (h in data.hashes) {
            val got = inputs.hasher(file, h.algo)
            if (got == null) unknown = true else if (got.equals(h.value, ignoreCase = true)) return true
        }
        return if (unknown && inputs.cachedOnly) null else false
    }

    fun resolve(entry: RecompCatalog.Entry, inputs: Inputs): State {
        if (entry.pc) {
            val file = entry.data.file
            var incomplete: State.Incomplete? = null
            val installs = inputs.installs.mapNotNull { i -> match(entry, inputs, i.store, i.id, i.title)?.let { i to it } }
                .sortedBy { it.second.ordinal }
            for ((install, how) in installs) {
                if (file == null) return State.Found(install.store, install.host, install.guest, how == Match.EXACT, checked = false)
                val found = locate(install.host, file)
                if (found == null) {
                    incomplete = incomplete ?: State.Incomplete(install.store, install.host, file, wrongVersion = false)
                    continue
                }
                val right = rightVersion(entry.data, found, inputs)
                if (right == false) {
                    incomplete = State.Incomplete(install.store, install.host, file, wrongVersion = true)
                    continue
                }
                val dir = folderOf(found, file)
                val rel = dir.relativeTo(install.host).invariantSeparatorsPath.trim('/')
                return State.Found(install.store, dir, if (rel.isEmpty() || rel == ".") install.guest else "${install.guest.trimEnd('/')}/$rel",
                    how == Match.EXACT, checked = right == true)
            }
            incomplete?.let { return it }
            inputs.owned.mapNotNull { o -> match(entry, inputs, o.store, o.id, o.title)?.let { o to it } }.minByOrNull { it.second.ordinal }
                ?.let { (o, how) -> return State.Owned(o.store, o.item, how == Match.EXACT) }
        }
        return if (entry.data.kind == RecompCatalog.DataKind.NONE) State.NotNeeded else State.BringYourOwn(entry.data)
    }

    fun inputs(
        context: Context, steamOwned: Collection<Pair<Int, String>>, entries: List<RecompCatalog.Entry>, offline: Boolean = false,
        cachedOnly: Boolean = false,
    ): Inputs {
        val root = LinuxRuntime.rootDir(context)
        val installs = mutableListOf<Install>()
        StoresState.installed.forEach { game ->
            installs += Install(game.sidecar.store, game.sidecar.id, game.sidecar.title, game.folder, guestPath(context, root, game.folder))
        }
        runCatching {
            SteamLibraryFolders.installed(SteamClient.libraries(context)).forEach { (appId, app) ->
                val dir = app.installDir ?: return@forEach
                installs += Install(Store.STEAM, appId.toString(), app.name, File(app.library.host, "steamapps/common/$dir"),
                    "${app.library.guest.trimEnd('/')}/steamapps/common/$dir")
            }
        }
        val owned = StoresState.library.flatMap { (store, list) -> list.filter { it.accessible }.map { Owner(store, it.id, it.title, it) } } +
            steamOwned.map { (appId, name) -> Owner(Store.STEAM, appId.toString(), name, null) }
        val ids = runCatching { RecompStoreIds.forGames(context, entries.filter { it.pc }.mapNotNull { it.igdb }, offline) }.getOrDefault(emptyMap())
        val gogIds = installs.filter { it.store == Store.GOG }.mapNotNull { it.id } + owned.filter { it.store == Store.GOG }.mapNotNull { it.id }
        val gogSlugs = if (ids.values.any { it.gog.isNotEmpty() }) runCatching { RecompStoreIds.gogSlugs(context, gogIds, offline) }.getOrDefault(emptyMap()) else emptyMap()
        val hashes = HashCache(File(File(context.filesDir, "recomps"), "hashes.json"))
        return Inputs(installs, owned, ids, gogSlugs, { f, algo -> if (cachedOnly) hashes.cached(f, algo) else hashes.get(f, algo) }, hashes::save, cachedOnly)
    }

    private fun guestPath(context: Context, root: File, host: File): String {
        val r = root.absolutePath.trimEnd('/')
        val h = host.absolutePath
        return if (h.startsWith("$r/")) h.removePrefix(r) else StoreInstallRoot.guestPath(context, host)
    }

    internal fun hashOf(file: File, algo: String): String? = runCatching {
        if (algo == "crc32") {
            val crc = CRC32()
            file.inputStream().buffered(1 shl 16).use { input -> val buf = ByteArray(1 shl 16); while (true) { val n = input.read(buf); if (n < 0) break; crc.update(buf, 0, n) } }
            "%08x".format(crc.value)
        } else {
            val md = MessageDigest.getInstance(when (algo) { "sha1" -> "SHA-1"; "sha256" -> "SHA-256"; "md5" -> "MD5"; else -> return@runCatching null })
            file.inputStream().buffered(1 shl 16).use { input -> val buf = ByteArray(1 shl 16); while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) } }
            md.digest().joinToString("") { "%02x".format(it) }
        }
    }.getOrNull()

    // Hashing a large game file is slow, so each answer is kept until the file's size or modified time changes.
    private class HashCache(private val file: File) {
        private val json = runCatching { JSONObject(file.readText()) }.getOrDefault(JSONObject())
        private var dirty = false

        fun cached(f: File, algo: String): String? = json.optString("${f.absolutePath}|${f.length()}|${f.lastModified()}|$algo").takeIf { it.isNotEmpty() }

        fun get(f: File, algo: String): String? {
            val key = "${f.absolutePath}|${f.length()}|${f.lastModified()}|$algo"
            json.optString(key).takeIf { it.isNotEmpty() }?.let { return it }
            return hashOf(f, algo)?.also { json.put(key, it); dirty = true }
        }

        fun save() {
            if (dirty) runCatching { file.parentFile?.mkdirs(); FileUtils.writeString(file, json.toString()) }
        }
    }
}
