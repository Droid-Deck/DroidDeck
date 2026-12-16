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
import java.nio.file.Files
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
        internal set
    var progress by mutableFloatStateOf(-1f)
        private set
    var note by mutableStateOf<String?>(null)
        private set

    /** Lets the user put away the last result once it has stopped being useful. */
    fun dismissNote() { note = null }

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
        if (System.currentTimeMillis() - o.optLong("at") > PENDING_MS || o.optBoolean("superseded")) return null
        return Target(o.getLong("key"), o.getString("name"), File(o.getString("dir")), o.optString("prefix").ifEmpty { null }?.let(::File))
    }

    /** Marks the site requests for [modId] in game [key] as answered by a file the user installed, so a link that returns for one installs nothing. */
    @Synchronized
    private fun supersedeWaiting(context: Context, domain: String, modId: Int, key: Long) {
        val all = runCatching { JSONObject(pending(context).readText()) }.getOrNull() ?: return
        var changed = false
        all.keys().asSequence().toList().forEach { k ->
            val o = all.optJSONObject(k) ?: return@forEach
            if (k.startsWith("$domain/$modId/") && o.optLong("key") == key) { o.put("superseded", true); changed = true }
        }
        if (changed) write(pending(context), all.toString())
    }

    /** True, once, for a link whose request a file install answered; the link is then not installed. */
    @Synchronized
    fun takeSuperseded(context: Context, link: Link): Boolean {
        val id = "${link.domain}/${link.modId}/${link.fileId}"
        val all = runCatching { JSONObject(pending(context).readText()) }.getOrNull() ?: return false
        if (all.optJSONObject(id)?.optBoolean("superseded") != true) return false
        all.remove(id)
        write(pending(context), all.toString())
        return true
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
        return job(app, target.key) {
            var asked: Request? = null
            try {
                val r = request().also { asked = it }
                run(app, target, r, link).also { if (link != null) rememberWaiting(app, "${r.game.domain}/${r.modId}/${r.fileId}", null) }
            } catch (e: NeedsSite) {
                asked?.let { r -> rememberWaiting(app, "${r.game.domain}/${r.modId}/${r.fileId}", target) }
                main.post { app.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(e.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                app.getString(R.string.nexus_free_download)
            }
        }
    }

    /**
     * Installs [source], an archive the user downloaded from the site themselves, as [modName], mod [modId] of [domain].
     * Asks Nexus Mods nothing, so it works without the app's own access to its API. [source] is copied, as unpacking
     * deletes its archive and the user's download stays theirs.
     */
    fun installFile(context: Context, target: Target, domain: String, modId: Int, modName: String, source: File): Boolean {
        val app = context.applicationContext
        return job(app, target.key) {
            if (!source.isFile) throw java.io.FileNotFoundException(source.path)
            val name = source.name
            val size = source.length()
            roomFor(app, target, modName, size)
            StoreArchiveUnpacker.deleteTree(File(app.cacheDir, "nexus"))
            val work = File(app.cacheDir, "nexus/file-$modId-${System.currentTimeMillis()}")
            work.mkdirs()
            try {
                val archive = File(work, name)
                busy = app.getString(R.string.nexus_unpacking, modName)
                cancellable = true
                copyIn(source, archive, size)
                progress = -1f
                val mod = Installed(target.key, domain, 0, modId, 0, modName, name, "", emptyList(), 0, 0)
                installArchive(app, target, mod, archive, File(work, "files"))
                supersedeWaiting(app, domain, modId, target.key)
                app.getString(R.string.nexus_installed, modName, target.name)
            } catch (e: Choosing) {
                app.getString(R.string.nexus_fomod_choose, modName)
            } finally {
                if (choosing?.staged?.startsWith(work) != true) StoreArchiveUnpacker.deleteTree(work)
            }
        }
    }

    private fun copyIn(source: File, archive: File, size: Long) {
        source.inputStream().use { from ->
            archive.outputStream().use { to ->
                val buffer = ByteArray(256 * 1024)
                var done = 0L
                while (true) {
                    if (stop.get()) throw Cancelled()
                    val n = from.read(buffer)
                    if (n < 0) break
                    to.write(buffer, 0, n)
                    done += n
                    if (size > 0) progress = (done.toFloat() / size).coerceAtMost(1f)
                }
            }
        }
    }

    /** Runs [body] as the installer's one job, for game [key]; false when another is running or waiting for choices. */
    private fun job(app: Context, key: Long, body: () -> String): Boolean {
        synchronized(this) {
            if (busy != null || choosing != null) return false
            busy = app.getString(R.string.nexus_working)
        }
        progress = -1f
        note = null
        noteFor = key
        stop.set(false)
        scope.launch {
            note = try {
                body()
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

    fun remove(context: Context, mod: Installed, dir: File? = null): Boolean = remove(context, listOf(mod), dir)

    /** Takes [mods] out of one game, newest first, so files a newer install took over go with it. */
    fun remove(context: Context, mods: List<Installed>, dir: File? = null): Boolean {
        val mod = mods.firstOrNull() ?: return false
        val app = context.applicationContext
        synchronized(this) {
            if (busy != null || choosing != null) return false
            busy = app.getString(R.string.nexus_removing, mod.modName)
        }
        note = null
        noteFor = mod.key
        scope.launch {
            note = try {
                for (m in mods.sortedByDescending { it.at }) uninstall(app, m, dir)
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
        val credential = NexusAccount.credential(context) ?: throw IllegalStateException(context.getString(R.string.nexus_sign_in_first))
        val detail = NexusMods.detail(game.id, modId)
        val file = detail.files.firstOrNull { it.fileId == fileId } ?: throw IllegalStateException(context.getString(R.string.nexus_file_gone))
        roomFor(context, target, detail.mod.name, file.size)
        busy = context.getString(R.string.nexus_downloading, detail.mod.name)
        val url = try {
            NexusApi.downloadLink(credential, game.domain, modId, fileId, link?.key, link?.expires)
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

    /** Unpacks a downloaded [archive] into [staged] and puts its files in the game, as [mod]. */
    internal fun installArchive(context: Context, target: Target, mod: Installed, archive: File, staged: File) {
        staged.mkdirs()
        StoreArchiveUnpacker(context, stop, "Nexus Mods", R.string.stores_itch_archive, R.string.stores_itch_extract_failed, "nexus-unpack")
            .apply { this.work = staged }
            .unpack(archive, archive.name, { done, total -> if (total > 0) progress = done.toFloat() / total }, { Log.i(TAG, it) })
        if (stop.get()) throw Cancelled()
        cancellable = false
        archive.delete()
        val paths = staged.walkTopDown().filter { it.isFile }.map { it.relativeTo(staged).invariantSeparatorsPath }.toList()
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
        val files = choice.staged.walkTopDown().filter { it.isFile }.map { it.relativeTo(choice.staged).invariantSeparatorsPath }
            .filter { it.startsWith(choice.root) }.map { it.substring(choice.root.length) }.toList()
        val placed = NexusFomod.place(choice.session.entries(), files, base).map { (from, to) -> choice.root + from to to }
        check(placed.isNotEmpty()) { context.getString(R.string.nexus_empty, choice.mod.fileName) }
        place(context, choice.target, choice.mod, choice.staged, placed, if (base.isEmpty()) emptyList() else NexusFomod.plugins(placed, base))
        // A file the user picked has no Nexus file id, and answers any site request for that mod.
        if (choice.mod.fileId == 0) supersedeWaiting(context, choice.mod.domain, choice.mod.modId, choice.target.key)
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
            // A newer file of the same name replaces the one installed before it, and a retry replaces an install cut short.
            // A file the user picked has no Nexus file id (0), so only its name says which earlier install it replaces.
            ledger.layers.filter { it.mod.optInt("modId") == mod.modId &&
                ((mod.fileId != 0 && it.mod.optInt("fileId") == mod.fileId) || it.mod.optString("fileName") == mod.fileName) }
                .forEach { takeOut(ledger, it) }
            val at = System.currentTimeMillis()
            val json = JSONObject().put("domain", mod.domain).put("gameId", mod.gameId).put("modId", mod.modId).put("fileId", mod.fileId)
                .put("modName", mod.modName).put("fileName", mod.fileName).put("version", mod.version).put("at", at)
                .put("plugins", JSONArray(plugins)).put("list", list?.path ?: "")
            val layer = ledger.begin("${mod.modId}-${mod.fileId}-$at", json)
            // An installer can put one archive file in several places; only its last use may move it.
            val lastUse = placed.withIndex().associate { it.value.first to it.index }
            for ((i, pair) in placed.withIndex()) {
                val source = File(staged, pair.first)
                ledger.write(layer, pair.second) { out ->
                    if (lastUse[pair.first] != i || !source.renameTo(out)) source.copyTo(out, overwrite = true)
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
