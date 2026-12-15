package com.droiddeck.launcher.nexus

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.droiddeck.launcher.R
import com.droiddeck.launcher.companion.CompanionGameFiles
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
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Installs Nexus Mods files into game folders, one at a time. Every file written is recorded and a game file it replaced
 * is kept aside, so removing the mod leaves the game as it was.
 */
object NexusInstaller {
    private const val TAG = "NexusInstaller"

    /** A game folder to install into; [prefix] is its Proton prefix, where Bethesda games keep their plugin list. */
    data class Target(val key: Long, val name: String, val dir: File, val prefix: File?)

    data class Installed(
        val key: Long, val domain: String, val gameId: Int, val modId: Int, val fileId: Int, val modName: String,
        val fileName: String, val version: String, val plugins: List<String>, val files: Int, val at: Long,
    ) {
        internal val journal get() = "$key-$modId-$fileId"
    }

    /** The `key` and `expires` of a link from the site's mod manager download button, which lets a free account download. */
    data class Link(val domain: String, val modId: Int, val fileId: Int, val key: String, val expires: Long)

    var busy by mutableStateOf<String?>(null)
        private set
    var progress by mutableFloatStateOf(-1f)
        private set
    var note by mutableStateOf<String?>(null)
        private set

    /** The game [note] is about, so another game's page does not show it. */
    var noteFor by mutableStateOf<Long?>(null)
        private set
    val revision = mutableIntStateOf(0)

    /** A link the site handed over that waits for the Nexus tab to pick its game. */
    var incoming by mutableStateOf<Link?>(null)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val waiting = HashMap<String, Target>()
    private val main = Handler(Looper.getMainLooper())

    private fun root(context: Context) = File(context.filesDir, "nexus")
    private fun index(context: Context) = File(root(context), "installed.json")
    private fun journals(context: Context) = File(root(context), "journal")

    @Synchronized
    fun installed(context: Context): List<Installed> {
        val array = runCatching { JSONArray(index(context).readText()) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { i ->
            runCatching {
                val o = array.getJSONObject(i)
                val plugins = o.optJSONArray("plugins")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()
                Installed(o.getLong("key"), o.getString("domain"), o.getInt("gameId"), o.getInt("modId"), o.getInt("fileId"), o.getString("modName"),
                    o.getString("fileName"), o.optString("version"), plugins, o.optInt("files"), o.optLong("at"))
            }.getOrNull()
        }
    }

    @Synchronized
    private fun save(context: Context, list: List<Installed>) {
        val array = JSONArray()
        for (m in list) array.put(JSONObject().put("key", m.key).put("domain", m.domain).put("gameId", m.gameId).put("modId", m.modId)
            .put("fileId", m.fileId).put("modName", m.modName).put("fileName", m.fileName).put("version", m.version)
            .put("plugins", JSONArray(m.plugins)).put("files", m.files).put("at", m.at))
        val f = index(context)
        f.parentFile?.mkdirs()
        val tmp = File(f.path + ".tmp")
        tmp.writeText(array.toString())
        if (!tmp.renameTo(f)) { f.delete(); check(tmp.renameTo(f)) { "Could not save the installed mods" } }
        main.post { revision.intValue++ }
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

    /** The install a site link belongs to, when DroidDeck sent the user there for it. */
    @Synchronized
    fun waitingFor(link: Link): Target? = waiting["${link.domain}/${link.modId}/${link.fileId}"]

    fun install(context: Context, target: Target, game: NexusGames.Game, modId: Int, fileId: Int, link: Link? = null) {
        if (busy != null) return
        val app = context.applicationContext
        busy = app.getString(R.string.nexus_working)
        progress = -1f
        note = null
        noteFor = target.key
        scope.launch {
            note = try {
                run(app, target, game, modId, fileId, link)
            } catch (e: NeedsSite) {
                synchronized(this@NexusInstaller) { waiting["${game.domain}/$modId/$fileId"] = target }
                main.post { app.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(e.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                app.getString(R.string.nexus_free_download)
            } catch (e: Exception) {
                Log.w(TAG, "install failed", e)
                e.message ?: e.javaClass.simpleName
            } finally {
                busy = null
                progress = -1f
            }
        }
    }

    fun remove(context: Context, mod: Installed, target: Target?) {
        if (busy != null) return
        val app = context.applicationContext
        busy = app.getString(R.string.nexus_removing, mod.modName)
        note = null
        noteFor = mod.key
        scope.launch {
            note = try {
                uninstall(app, mod, target)
                app.getString(R.string.nexus_removed, mod.modName)
            } catch (e: Exception) {
                Log.w(TAG, "remove failed", e)
                e.message ?: e.javaClass.simpleName
            } finally {
                busy = null
            }
        }
    }

    private class NeedsSite(val url: String) : Exception()

    private fun run(context: Context, target: Target, game: NexusGames.Game, modId: Int, fileId: Int, link: Link?): String {
        val key = NexusAccount.key(context) ?: throw IllegalStateException(context.getString(R.string.nexus_sign_in_first))
        val detail = NexusMods.detail(game.id, modId)
        val file = detail.files.firstOrNull { it.fileId == fileId } ?: throw IllegalStateException(context.getString(R.string.nexus_file_gone))
        busy = context.getString(R.string.nexus_downloading, detail.mod.name)
        val url = try {
            NexusApi.downloadLink(key, game.domain, modId, fileId, link?.key, link?.expires)
        } catch (e: NexusApi.HttpError) {
            // Nexus gives free accounts no API download links; the site's download button hands one back as an nxm link.
            if (e.code == 403 && link == null) throw NeedsSite("${NexusApi.SITE}/${game.domain}/mods/$modId?tab=files&file_id=$fileId&nmm=1")
            throw e
        }
        val name = URLDecoder.decode(Uri.parse(url).lastPathSegment ?: "mod-$fileId", "UTF-8").substringAfterLast('/')
        val work = File(context.cacheDir, "nexus/$fileId")
        work.deleteRecursively()
        work.mkdirs()
        try {
            val archive = File(work, name)
            download(url, archive, file.size)
            busy = context.getString(R.string.nexus_unpacking, detail.mod.name)
            progress = -1f
            val mod = Installed(target.key, game.domain, game.id, modId, fileId, detail.mod.name, file.name, file.version, emptyList(), 0, 0)
            installArchive(context, target, mod, archive, File(work, "files"))
            return context.getString(R.string.nexus_installed, detail.mod.name, target.name)
        } finally {
            work.deleteRecursively()
        }
    }

    /** Unpacks a downloaded [archive] into [staged] and puts its files in the game, as [mod]. */
    internal fun installArchive(context: Context, target: Target, mod: Installed, archive: File, staged: File) {
        staged.mkdirs()
        StoreArchiveUnpacker(context, AtomicBoolean(), "Nexus Mods", R.string.stores_itch_archive, R.string.stores_itch_extract_failed, "nexus-unpack")
            .apply { this.work = staged }
            .unpack(archive, archive.name, { done, total -> if (total > 0) progress = done.toFloat() / total }, { Log.i(TAG, it) })
        archive.delete()
        val paths = staged.walkTopDown().filter { it.isFile }.map { it.relativeTo(staged).invariantSeparatorsPath }.toList()
        val plan = NexusLayout.plan(mod.domain, paths, archive.name)
        if (plan !is NexusLayout.Plan.Files) throw IllegalStateException(context.getString(R.string.nexus_has_choices, mod.modName))
        check(plan.files.isNotEmpty()) { context.getString(R.string.nexus_empty, archive.name) }
        busy = context.getString(R.string.nexus_installing, mod.modName, target.name)
        // A newer file of the same name replaces the one installed before it.
        installed(context).filter { it.key == target.key && it.modId == mod.modId && (it.fileId == mod.fileId || it.fileName == mod.fileName) }
            .forEach { uninstall(context, it, target) }
        val record = mod.copy(plugins = plan.plugins(), files = plan.files.size, at = System.currentTimeMillis())
        place(context, target, record, staged, plan.files)
        NexusLayout.bethesda(mod.domain)?.let { b -> if (record.plugins.isNotEmpty()) plugins(target, b) { NexusLayout.withPlugins(it, record.plugins, b.starred) } }
        save(context, installed(context) + record)
    }

    private fun place(context: Context, target: Target, mod: Installed, staged: File, files: Map<String, String>) {
        val journals = journals(context)
        val record = CompanionGameFiles.Record("nexus:${mod.modId}", target.dir.canonicalFile, File(journals, "${mod.journal}.backup"),
            File(journals, "${mod.journal}.json"))
        val cased = HashMap<String, String>()
        for ((from, to) in files) {
            val source = File(staged, from)
            record.write(matchCase(target.dir, to, cased)) { out -> if (!source.renameTo(out)) source.copyTo(out, overwrite = true) }
        }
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

    internal fun uninstall(context: Context, mod: Installed, target: Target?) {
        val dir = target?.dir?.takeIf { it.isDirectory }
        CompanionGameFiles.remove(dir, journals(context), mod.journal)
        val others = installed(context).filter { it.journal != mod.journal }
        val plugins = mod.plugins.filter { p -> others.none { o -> o.key == mod.key && o.plugins.any { it.equals(p, true) } } }
        if (target != null && plugins.isNotEmpty()) NexusLayout.bethesda(mod.domain)?.let { b -> plugins(target, b) { NexusLayout.withoutPlugins(it, plugins) } }
        save(context, others)
    }

    private fun plugins(target: Target, game: NexusLayout.Bethesda, change: (String) -> String) {
        val dir = game.pluginsDir ?: return
        val prefix = target.prefix ?: return
        val file = File(prefix, "drive_c/users/steamuser/AppData/Local/$dir/Plugins.txt")
        val before = if (file.isFile) file.readText(Charsets.ISO_8859_1) else ""
        file.parentFile?.mkdirs()
        file.writeText(change(before), Charsets.ISO_8859_1)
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
