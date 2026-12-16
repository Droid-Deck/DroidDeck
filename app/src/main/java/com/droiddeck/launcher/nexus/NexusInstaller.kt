package com.droiddeck.launcher.nexus

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.format.Formatter
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.droiddeck.launcher.R
import com.droiddeck.launcher.companion.CompanionGameFiles
import com.droiddeck.launcher.companion.GameFolderLock
import com.droiddeck.launcher.stores.StoreArchiveUnpacker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Installs Nexus Mods files into game folders, one at a time. Each game's mods are layers of a [NexusLedger], so removing
 * any of them leaves the game, and the other mods, as they were.
 */
object NexusInstaller {
    private const val TAG = "NexusInstaller"
    private const val PENDING_MS = 24L * 3600 * 1000

    /** A game folder to install into; [prefix] is its Proton prefix, where Bethesda games keep their plugin list. */
    data class Target(val key: Long, val name: String, val dir: File, val prefix: File?)

    data class Installed(
        val key: Long, val domain: String, val gameId: Int, val modId: Int, val fileId: Int, val modName: String,
        val fileName: String, val version: String, val plugins: List<String>, val files: Int, val at: Long,
        /** False when the install was cut short; Remove still takes out what it wrote. */
        val complete: Boolean = true,
        /** Masters its plugins name that are not in the game's Data folder. */
        val missing: List<String> = emptyList(),
        internal val layer: String = "",
    )

    /** The `key` and `expires` of a link from the site's mod manager download button, which lets a free account download. */
    data class Link(val domain: String, val modId: Int, val fileId: Int, val key: String, val expires: Long)

    /** What to download, worked out on the installer's own thread, as it may need to ask Nexus. */
    data class Request(val game: NexusGames.Game, val modId: Int, val fileId: Int)

    var busy by mutableStateOf<String?>(null)
        private set
    var progress by mutableFloatStateOf(-1f)
        private set
    var note by mutableStateOf<String?>(null)
        private set

    /** The game [note] is about, so another game's page does not show it. */
    var noteFor by mutableStateOf<Long?>(null)
        private set

    /** True while the running job is downloading or unpacking, which [cancel] can stop. */
    var cancellable by mutableStateOf(false)
        private set
    val revision = mutableIntStateOf(0)

    /** A link the site handed over that waits for the Nexus tab to pick its game. */
    var incoming by mutableStateOf<Link?>(null)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private val stop = AtomicBoolean()

    private fun root(context: Context) = File(context.filesDir, "nexus")
    private fun games(context: Context) = File(root(context), "games")
    private fun pending(context: Context) = File(root(context), "pending.json")

    private class Cancelled : Exception()
    private class NeedsSite(val url: String) : Exception()

    fun installed(context: Context): List<Installed> = NexusLedger.keys(games(context)).flatMap { key ->
        val ledger = runCatching { NexusLedger.open(games(context), key, null) }.getOrNull() ?: return@flatMap emptyList()
        ledger.layers.mapNotNull { layer -> runCatching { installed(key, layer) }.getOrNull() }
    }

    private fun installed(key: Long, layer: NexusLedger.Layer): Installed {
        val m = layer.mod
        fun list(name: String) = m.optJSONArray(name)?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()
        return Installed(key, m.getString("domain"), m.getInt("gameId"), m.getInt("modId"), m.getInt("fileId"), m.getString("modName"),
            m.optString("fileName"), m.optString("version"), list("plugins"), layer.files.size, m.optLong("at"), layer.complete, list("missing"), layer.id)
    }

    /** The paths, lowercased, that Nexus mods wrote into game [key]'s folder, each with the mod's name. */
    fun owners(context: Context, key: Long): Map<String, String> {
        val ledger = runCatching { NexusLedger.open(games(context), key, null) }.getOrNull() ?: return emptyMap()
        return ledger.layers.flatMap { l -> l.files.map { it.lowercase() to l.mod.optString("modName") } }.toMap()
    }

    /** Reads an `nxm://` link from the site. Returns null when it is not one. */
    fun parseLink(uri: Uri): Link? {
        if (uri.scheme != "nxm") return null
        val parts = uri.pathSegments
        // nxm://<game>/mods/<mod>/files/<file>?key=…&expires=…&user_id=…
        if (parts.size < 4 || parts[0] != "mods" || parts[2] != "files") return null
        val key = uri.getQueryParameter("key") ?: return null
        return Link(uri.host ?: return null, parts[1].toIntOrNull() ?: return null, parts[3].toIntOrNull() ?: return null, key,
            uri.getQueryParameter("expires")?.toLongOrNull() ?: return null)
    }

    /**
     * The game a site link is for, when DroidDeck sent the user to the site for it. Kept on disk, without the link's key,
     * as Android may stop DroidDeck while the user is in the browser.
     */
    @Synchronized
    fun waitingFor(context: Context, link: Link): Target? {
        val o = runCatching { JSONObject(pending(context).readText()) }.getOrNull()?.optJSONObject("${link.domain}/${link.modId}/${link.fileId}") ?: return null
        if (System.currentTimeMillis() - o.optLong("at") > PENDING_MS) return null
        return Target(o.getLong("key"), o.getString("name"), File(o.getString("dir")), o.optString("prefix").ifEmpty { null }?.let(::File))
    }

    @Synchronized
    private fun rememberWaiting(context: Context, id: String, target: Target?) {
        val now = System.currentTimeMillis()
        val all = runCatching { JSONObject(pending(context).readText()) }.getOrDefault(JSONObject())
        all.keys().asSequence().toList().forEach { k -> if (now - (all.optJSONObject(k)?.optLong("at") ?: 0) > PENDING_MS) all.remove(k) }
        if (target == null) all.remove(id)
        else all.put(id, JSONObject().put("key", target.key).put("name", target.name).put("dir", target.dir.path)
            .put("prefix", target.prefix?.path ?: "").put("at", now))
        write(pending(context), all.toString())
    }

    /**
     * Starts installing what [request] names into [target]. Returns false, starting nothing, while another job runs; the
     * caller keeps its request and can offer it again.
     */
    fun install(context: Context, target: Target, link: Link? = null, request: () -> Request): Boolean {
        val app = context.applicationContext
        synchronized(this) {
            if (busy != null || choosing != null) return false
            busy = app.getString(R.string.nexus_working)
        }
        progress = -1f
        note = null
        noteFor = target.key
        stop.set(false)
        scope.launch {
            var asked: Request? = null
            note = try {
                val r = request().also { asked = it }
                run(app, target, r, link).also { if (link != null) rememberWaiting(app, "${r.game.domain}/${r.modId}/${r.fileId}", null) }
            } catch (e: NeedsSite) {
                asked?.let { r -> rememberWaiting(app, "${r.game.domain}/${r.modId}/${r.fileId}", target) }
                main.post { app.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(e.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                app.getString(R.string.nexus_free_download)
            } catch (e: Cancelled) {
                app.getString(R.string.nexus_cancelled)
            } catch (e: Exception) {
                Log.w(TAG, "install failed", e)
                e.message ?: e.javaClass.simpleName
            } finally {
                cancellable = false
                progress = -1f
                busy = null
            }
        }
        return true
    }

    /** Stops the running download or unpacking; placing files, once begun, finishes so the record stays whole. */
    fun cancel() {
        if (cancellable) stop.set(true)
    }

    fun remove(context: Context, mod: Installed, dir: File? = null): Boolean {
        val app = context.applicationContext
        synchronized(this) {
            if (busy != null || choosing != null) return false
            busy = app.getString(R.string.nexus_removing, mod.modName)
        }
        note = null
        noteFor = mod.key
        scope.launch {
            note = try {
                uninstall(app, mod, dir)
                app.getString(R.string.nexus_removed, mod.modName)
            } catch (e: Exception) {
                Log.w(TAG, "remove failed", e)
                e.message ?: e.javaClass.simpleName
            } finally {
                busy = null
            }
        }
        return true
    }

    private fun run(context: Context, target: Target, request: Request, link: Link?): String {
        val (game, modId, fileId) = request
        val key = NexusAccount.key(context) ?: throw IllegalStateException(context.getString(R.string.nexus_sign_in_first))
        val detail = NexusMods.detail(game.id, modId)
        val file = detail.files.firstOrNull { it.fileId == fileId } ?: throw IllegalStateException(context.getString(R.string.nexus_file_gone))
        roomFor(context, target, detail.mod.name, file.size)
        busy = context.getString(R.string.nexus_downloading, detail.mod.name)
        val url = try {
            NexusApi.downloadLink(key, game.domain, modId, fileId, link?.key, link?.expires)
        } catch (e: NexusApi.HttpError) {
            // Nexus gives free accounts no API download links; the site's download button hands one back as an nxm link.
            if (e.code == 403 && link == null) throw NeedsSite("${NexusApi.SITE}/${game.domain}/mods/$modId?tab=files&file_id=$fileId&nmm=1")
            throw e
        }
        val name = URLDecoder.decode(Uri.parse(url).lastPathSegment ?: "mod-$fileId", "UTF-8").substringAfterLast('/')
        // No installer's options can be waiting when a job starts, so anything unpacked earlier (a picker the process
        // died with) is left over.
        StoreArchiveUnpacker.deleteTree(File(context.cacheDir, "nexus"))
        val work = File(context.cacheDir, "nexus/$fileId-${System.currentTimeMillis()}")
        work.mkdirs()
        try {
            val archive = File(work, name)
            cancellable = true
            download(url, archive, file.size)
            busy = context.getString(R.string.nexus_unpacking, detail.mod.name)
            progress = -1f
            val mod = Installed(target.key, game.domain, game.id, modId, fileId, detail.mod.name, file.name, file.version, emptyList(), 0, 0)
            installArchive(context, target, mod, archive, File(work, "files"))
            return context.getString(R.string.nexus_installed, detail.mod.name, target.name)
        } catch (e: Choosing) {
            return context.getString(R.string.nexus_fomod_choose, detail.mod.name)
        } finally {
            if (choosing?.staged?.startsWith(work) != true) StoreArchiveUnpacker.deleteTree(work)
        }
    }

    /** Refuses before downloading when the archive, its unpacked files and the copy in the game cannot fit. */
    private fun roomFor(context: Context, target: Target, name: String, size: Long) {
        if (size <= 0) return
        // Archives usually unpack to about twice their size; the download and its unpacked files share the cache.
        val cache = context.cacheDir.usableSpace
        val game = target.dir.usableSpace
        val short = when {
            cache < size * 3 -> size * 3
            game < size * 2 -> size * 2
            else -> return
        }
        throw IllegalStateException(context.getString(R.string.nexus_no_space, name, Formatter.formatShortFileSize(context, short)))
    }

    /**
     * What was unpacked under a folder: its [files], without descending into folder aliases, and those [aliases] as the
     * folder each one leads to, all relative to the folder. The unpacker keeps only aliases that lead further down inside
     * the archive's folder. Following them while listing would repeat a subtree once per alias, which nests exponentially.
     */
    internal class Staged(val files: List<String>, val aliases: Map<String, String>) {
        /**
         * [files] plus the paths a FOMOD [entries] names through an alias, so it finds them; [root] is the installer's
         * folder, and all paths are relative to it. Only named entries are expanded, so the list stays bounded.
         */
        fun named(entries: List<NexusFomod.Entry>, root: String): List<String> {
            val inRoot = files.filter { it.startsWith(root) }.map { it.substring(root.length) }
            val lower = aliases.entries.associate { (from, to) -> from.lowercase() to to }
            val known = inRoot.mapTo(HashSet()) { it.lowercase() }
            val extra = LinkedHashSet<String>()
            for (e in entries) {
                if (e.source.isEmpty()) continue
                val named = root + e.source
                val real = real(named, lower) ?: continue
                if (e.folder) {
                    val prefix = "$real/".lowercase()
                    for (f in files) if (f.lowercase().startsWith(prefix)) extra += e.source + "/" + f.substring(prefix.length)
                } else if (files.any { it.equals(real, true) }) extra += e.source
            }
            return inRoot + extra.filter { it.lowercase() !in known }
        }

        /** [path] with every alias on it replaced by where it leads, or null when it passes through none. */
        private fun real(path: String, lower: Map<String, String>): String? {
            var p = path
            // Each step swaps one alias, and the last finds none left; more steps than that means a loop.
            repeat(lower.size + 1) {
                val parts = p.split('/')
                val at = (parts.size downTo 1).firstOrNull { parts.subList(0, it).joinToString("/").lowercase() in lower } ?: return p.takeIf { it != path }
                p = (listOf(lower.getValue(parts.subList(0, at).joinToString("/").lowercase())) + parts.drop(at)).joinToString("/")
            }
            return null
        }
    }

    internal fun staged(root: File): Staged {
        val base = root.toPath()
        val real = runCatching { base.toRealPath() }.getOrNull() ?: return Staged(emptyList(), emptyMap())
        val files = ArrayList<String>()
        val aliases = HashMap<String, String>()
        Files.walkFileTree(base, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (stop.get()) return FileVisitResult.TERMINATE
                val rel = base.relativize(file).joinToString("/")
                if (attrs.isSymbolicLink) {
                    val target = runCatching { file.toRealPath() }.getOrNull()
                    when {
                        target == null || !target.startsWith(real) -> Unit
                        Files.isDirectory(target) -> aliases[rel] = real.relativize(target).joinToString("/")
                        Files.isRegularFile(target) -> files += rel
                    }
                } else if (attrs.isRegularFile) files += rel
                return FileVisitResult.CONTINUE
            }
        })
        if (stop.get()) throw Cancelled()
        return Staged(files, aliases)
    }

    /** Unpacks a downloaded [archive] into [staged] and puts its files in the game, as [mod]. */
    internal fun installArchive(context: Context, target: Target, mod: Installed, archive: File, staged: File) {
        staged.mkdirs()
        StoreArchiveUnpacker(context, stop, "Nexus Mods", R.string.stores_itch_archive, R.string.stores_itch_extract_failed, "nexus-unpack")
            .apply { this.work = staged }
            .unpack(archive, archive.name, { done, total -> if (total > 0) progress = done.toFloat() / total }, { Log.i(TAG, it) })
        if (stop.get()) throw Cancelled()
        val paths = staged(staged).files
        cancellable = false
        archive.delete()
        val plan = NexusLayout.plan(mod.domain, paths, archive.name)
        if (plan is NexusLayout.Plan.Choices) return offerChoices(context, target, mod, staged, paths)
        plan as NexusLayout.Plan.Files
        check(plan.files.isNotEmpty()) { context.getString(R.string.nexus_empty, archive.name) }
        place(context, target, mod, staged, plan.files.toList(), plan.plugins(NexusLayout.bethesda(mod.domain)?.data ?: "Data"))
    }

    /** A FOMOD installer that waits for the user's picks, with its unpacked files. */
    class Choice internal constructor(
        val target: Target, val mod: Installed, internal val staged: File, internal val root: String, internal val session: NexusFomod.Session,
    ) {
        /** An image the installer shows, as a file in its unpacked archive. */
        fun image(path: String?): File? {
            val file = File(staged, root + (path ?: return null)).canonicalFile
            return file.takeIf { it.path.startsWith(staged.canonicalPath + File.separator) && it.isFile }
        }
    }

    /** The installer options waiting for the user, shown by [NexusStatus][com.droiddeck.launcher.ui.NexusStatus]. */
    var choosing by mutableStateOf<Choice?>(null)
        private set

    private class Choosing : Exception()

    private fun offerChoices(context: Context, target: Target, mod: Installed, staged: File, paths: List<String>) {
        val root = NexusFomod.root(paths) ?: throw IllegalStateException(context.getString(R.string.nexus_empty, mod.fileName))
        val config = File(staged, root + paths.first { it.equals(root + "fomod/ModuleConfig.xml", true) }.substring(root.length))
        val fomod = try {
            NexusFomod.parse(config)
        } catch (e: Exception) {
            throw IllegalStateException(context.getString(R.string.nexus_fomod_broken, mod.modName, e.message ?: e.javaClass.simpleName))
        }
        val session = NexusFomod.Session(fomod, fileState(target, mod.domain))
        check(fomod.condition.test(session.state())) { context.getString(R.string.nexus_fomod_unmet, mod.modName) }
        val choice = Choice(target, mod, staged, root, session)
        if (session.first() == null) return placeChoice(context, choice)
        choosing = choice
        throw Choosing()
    }

    /** Installs [choice] with the options picked in its session. Returns false while another job runs. */
    fun choose(context: Context, choice: Choice): Boolean {
        val app = context.applicationContext
        synchronized(this) {
            if (busy != null || choosing !== choice) return false
            busy = app.getString(R.string.nexus_installing, choice.mod.modName, choice.target.name)
            choosing = null
        }
        noteFor = choice.target.key
        scope.launch {
            note = try {
                placeChoice(app, choice)
                app.getString(R.string.nexus_installed, choice.mod.modName, choice.target.name)
            } catch (e: Exception) {
                Log.w(TAG, "install failed", e)
                e.message ?: e.javaClass.simpleName
            } finally {
                StoreArchiveUnpacker.deleteTree(choice.staged)
                busy = null
            }
        }
        return true
    }

    fun dismissChoice() {
        val choice = choosing ?: return
        choosing = null
        note = null
        // Each download unpacks into a folder of its own, so a retry never shares this one.
        scope.launch { StoreArchiveUnpacker.deleteTree(choice.staged) }
    }

    internal fun placeChoice(context: Context, choice: Choice) {
        val base = NexusLayout.bethesda(choice.mod.domain)?.let { it.data + "/" } ?: ""
        val entries = choice.session.entries()
        val files = staged(choice.staged).named(entries, choice.root)
        val placed = NexusFomod.place(entries, files, base).map { (from, to) -> choice.root + from to to }
        check(placed.isNotEmpty()) { context.getString(R.string.nexus_empty, choice.mod.fileName) }
        place(context, choice.target, choice.mod, choice.staged, placed, if (base.isEmpty()) emptyList() else NexusFomod.plugins(placed, base))
    }

    /** What a FOMOD condition sees of a file in the game: missing, or present and on or off in the plugin list. */
    private fun fileState(target: Target, domain: String): (String) -> NexusFomod.FileState {
        val bethesda = NexusLayout.bethesda(domain)
        val base = bethesda?.let { it.data + "/" } ?: ""
        val list = bethesda?.let { pluginList(target, domain, it) }?.takeIf { it.isFile }?.readText(Charsets.ISO_8859_1).orEmpty()
        val implicit = bethesda?.let { NexusLayout.implicitPlugins(target.dir, it) }.orEmpty()
        return { path ->
            val cache = HashMap<String, String>()
            val file = File(target.dir, matchCase(target.dir, base + path, cache))
            val plugin = bethesda?.pluginsDir != null && '/' !in path && NexusLayout.isPlugin(path)
            when {
                !file.exists() -> NexusFomod.FileState.MISSING
                !plugin -> NexusFomod.FileState.ACTIVE
                // A plugin is on only when its list turns it on, or the game loads it without one.
                NexusLayout.pluginState(list, path, bethesda!!.starred) == NexusLedger.Before.ACTIVE -> NexusFomod.FileState.ACTIVE
                implicit.any { it.equals(path, true) } -> NexusFomod.FileState.ACTIVE
                else -> NexusFomod.FileState.INACTIVE
            }
        }
    }

    internal fun place(context: Context, target: Target, mod: Installed, staged: File, files: List<Pair<String, String>>, plugins: List<String>) {
        val bethesda = NexusLayout.bethesda(mod.domain)
        val list = bethesda?.let { pluginList(target, mod.domain, it) }
        if (plugins.isNotEmpty() && bethesda?.pluginsDir != null && list == null)
            throw IllegalStateException(context.getString(R.string.nexus_needs_prefix, target.name))
        busy = context.getString(R.string.nexus_installing, mod.modName, target.name)
        // The page lists what the record holds, which changes even when an install stops partway.
        try { synchronized(GameFolderLock.of(target.key)) {
            val ledger = NexusLedger.open(games(context), target.key, target.dir)!!
            check(ledger.root == target.dir.canonicalFile) { context.getString(R.string.nexus_game_moved, target.name, ledger.root.path) }
            val cache = HashMap<String, String>()
            val placed = files.map { (from, to) -> from to matchCase(target.dir, to, cache) }
            val companion = CompanionGameFiles.owners(context, target.key)
            placed.map { it.second }.firstOrNull { it.lowercase() in companion }?.let { path ->
                throw IllegalStateException(context.getString(R.string.nexus_companion_conflict, mod.modName, companion.getValue(path.lowercase())))
            }
            // An installer can put one archive file in several places, also through an alias of its folder; only the last
            // use of the file itself may move it, and a path through an alias is copied, so the game gets bytes, not a link.
            // Resolved before the old layer goes, so a missing source leaves it in place.
            val root = staged.toPath().toRealPath().toFile()
            val real = placed.map { (from, _) ->
                runCatching { File(staged, from).toPath().toRealPath().toFile() }.getOrNull()?.takeIf { it.isFile }
                    ?: throw IllegalStateException(context.getString(R.string.nexus_empty, mod.fileName))
            }
            val lastUse = real.withIndex().associate { it.value to it.index }
            // A newer file of the same name replaces the one installed before it, and a retry replaces an install cut short.
            ledger.layers.filter { it.mod.optInt("modId") == mod.modId && (it.mod.optInt("fileId") == mod.fileId || it.mod.optString("fileName") == mod.fileName) }
                .forEach { takeOut(ledger, it) }
            val at = System.currentTimeMillis()
            val json = JSONObject().put("domain", mod.domain).put("gameId", mod.gameId).put("modId", mod.modId).put("fileId", mod.fileId)
                .put("modName", mod.modName).put("fileName", mod.fileName).put("version", mod.version).put("at", at)
                .put("plugins", JSONArray(plugins)).put("list", list?.path ?: "")
            val layer = ledger.begin("${mod.modId}-${mod.fileId}-$at", json)
            for ((i, pair) in placed.withIndex()) {
                val source = real[i]
                val direct = File(root, pair.first) == source
                ledger.write(layer, pair.second) { out ->
                    if (!direct || lastUse[source] != i || !source.renameTo(out)) source.copyTo(out, overwrite = true)
                }
            }
            if (list != null && plugins.isNotEmpty()) {
                val starred = bethesda.starred
                var text = if (list.isFile) list.readText(Charsets.ISO_8859_1) else ""
                for (p in plugins) layer.plugins[p] = NexusLayout.pluginState(text, p, starred)
                ledger.save()
                for (p in plugins) text = NexusLayout.withPluginState(text, p, NexusLedger.Before.ACTIVE, starred)
                list.parentFile?.mkdirs()
                write(list, text, Charsets.ISO_8859_1)
            }
            checkMasters(ledger, mod.domain)
            ledger.finish(layer)
        } } finally {
            main.post { revision.intValue++ }
        }
    }

    /**
     * Takes [mod] out of its game, whose folder is now [dir] when known (a game moved to another library takes its mods
     * with it). When the game's folder is gone but the storage it was on is there, the game was deleted and the record is
     * dropped; when the storage is missing too (an SD card taken out), nothing changes.
     */
    internal fun uninstall(context: Context, mod: Installed, dir: File? = null): Unit = try {
        synchronized(GameFolderLock.of(mod.key)) {
            val ledger = NexusLedger.open(games(context), mod.key, dir?.takeIf { it.isDirectory }) ?: return
            val layer = ledger.layers.firstOrNull { it.id == mod.layer } ?: return
            if (!ledger.root.isDirectory) {
                check(ledger.root.parentFile?.isDirectory == true) { context.getString(R.string.nexus_storage_missing, mod.modName) }
                ledger.forget(layer)
            } else {
                takeOut(ledger, layer)
                checkMasters(ledger, mod.domain)
                ledger.save()
            }
        }
    } finally {
        main.post { revision.intValue++ }
    }

    private fun takeOut(ledger: NexusLedger, layer: NexusLedger.Layer) {
        val list = layer.mod.optString("list").ifEmpty { null }?.let(::File)
        val starred = NexusLayout.bethesda(layer.mod.optString("domain"))?.starred ?: false
        ledger.remove(layer) { restore ->
            if (list != null && (list.isFile || restore.values.any { it != NexusLedger.Before.ABSENT })) {
                var text = if (list.isFile) list.readText(Charsets.ISO_8859_1) else ""
                for ((p, state) in restore) text = NexusLayout.withPluginState(text, p, state, starred)
                list.parentFile?.mkdirs()
                write(list, text, Charsets.ISO_8859_1)
            }
        }
    }

    /** Notes, on every layer with plugins, which of their masters the game's Data folder lacks. */
    private fun checkMasters(ledger: NexusLedger, domain: String) {
        val name = NexusLayout.bethesda(domain)?.data ?: return
        val data = ledger.root.listFiles()?.firstOrNull { it.isDirectory && it.name.equals(name, true) } ?: return
        for (layer in ledger.layers) {
            val plugins = layer.mod.optJSONArray("plugins")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()
            if (plugins.isEmpty()) continue
            layer.mod.put("missing", JSONArray(NexusPlugins.missing(data, plugins, oblivion = domain == "oblivion")))
        }
    }

    /** The game's Plugins.txt, or null before the game's first start has made its Proton prefix. */
    private fun pluginList(target: Target, domain: String, game: NexusLayout.Bethesda): File? {
        val prefix = target.prefix?.takeIf { it.isDirectory } ?: return null
        val local = File(prefix, "drive_c/users/steamuser/AppData/Local")
        // The GOG release of Skyrim Special Edition keeps its settings in a folder of its own; it ships the Galaxy library.
        val gog = "Skyrim Special Edition GOG"
        val dir = if (domain == "skyrimspecialedition" && (File(local, gog).isDirectory || File(target.dir, "Galaxy64.dll").isFile)) gog
            else game.pluginsDir ?: return null
        return File(local, "$dir/Plugins.txt")
    }

    /** Game folders come from Windows, where names ignore case; an existing folder keeps its spelling so files do not split across two. */
    private fun matchCase(root: File, rel: String, cache: HashMap<String, String>): String {
        val parts = rel.split('/')
        var dir = root
        var path = ""
        for ((i, part) in parts.withIndex()) {
            val key = (if (path.isEmpty()) "" else "$path/") + part.lowercase()
            val name = cache.getOrPut(key) { dir.list()?.firstOrNull { it.equals(part, true) } ?: part }
            path = if (path.isEmpty()) name else "$path/$name"
            if (i < parts.size - 1) dir = File(dir, name)
        }
        return path
    }

    private fun write(file: File, text: String, charset: java.nio.charset.Charset = Charsets.UTF_8) {
        file.parentFile?.mkdirs()
        val partial = File(file.path + ".part")
        partial.writeText(text, charset)
        Files.move(partial.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun download(url: String, out: File, expected: Long) {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 60_000
        connection.instanceFollowRedirects = true
        try {
            check(connection.responseCode == 200) { "Nexus Mods download answered ${connection.responseCode}" }
            val total = connection.contentLengthLong.takeIf { it > 0 } ?: expected
            connection.inputStream.use { input ->
                out.outputStream().use { sink ->
                    val buffer = ByteArray(256 * 1024)
                    var done = 0L
                    while (true) {
                        if (stop.get()) throw Cancelled()
                        val n = input.read(buffer)
                        if (n < 0) break
                        sink.write(buffer, 0, n)
                        done += n
                        if (total > 0) progress = (done.toFloat() / total).coerceAtMost(1f)
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
    }
}
