package com.droiddeck.launcher.companion

import android.content.Context
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.input.KeyValues
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * Copies a package's game-side files into the game's folder and takes them out again. Every written file is recorded,
 * and a game file it replaced is kept aside, so turning the companion off leaves the game as it was.
 */
object CompanionGameFiles {
    private const val STATE = "games"

    /** The Steam install folder of [appId] in any library DroidDeck knows. */
    fun gameDir(context: Context, appId: Long): File? = Library.steamLibraries(context).firstNotNullOfOrNull { (library, _) ->
        val manifest = File(library, "steamapps/appmanifest_$appId.acf").takeIf { it.isFile } ?: return@firstNotNullOfOrNull null
        val dir = runCatching { KeyValues.parse(manifest.readText()).let { it.child("AppState") ?: it }.string("installdir") }.getOrNull()
        dir?.takeIf { it.isNotEmpty() && '/' !in it }?.let { File(library, "steamapps/common/$it") }?.takeIf { it.isDirectory }
    }

    private fun stateDir(context: Context) = File(CompanionStore.root(context), STATE)

    fun apply(context: Context, pkg: CompanionStore.Installed, appId: Long) {
        val game = gameDir(context, appId) ?: throw IllegalStateException("${pkg.manifest.name}: the game is not installed")
        apply(pkg, game, stateDir(context), appId.toString(), File(context.cacheDir, "companion-downloads"))
    }

    fun remove(context: Context, appId: Long) {
        val game = gameDir(context, appId)
        remove(game, stateDir(context), appId.toString())
    }

    internal fun apply(pkg: CompanionStore.Installed, game: File, state: File, key: String, downloads: File, fetch: (String, File) -> Unit = ::download) {
        val record = Record(pkg.manifest.id, game.canonicalFile, File(state, "$key.backup"))
        try {
            for (copy in pkg.manifest.install.files) {
                val source = File(pkg.dir, copy.from)
                if (source.isFile) record.write(copy.to) { source.inputStream().use { input -> it.outputStream().use(input::copyTo) } }
                else source.walkTopDown().filter { it.isFile }.forEach { file ->
                    record.write("${copy.to}/${file.relativeTo(source).invariantSeparatorsPath}") { out -> file.inputStream().use { i -> out.outputStream().use(i::copyTo) } }
                }
            }
            for (item in pkg.manifest.install.downloads) {
                if (item.ifMissing != null && record.resolve(item.ifMissing).exists()) continue
                downloads.mkdirs()
                val file = File(downloads, item.sha256)
                if (!file.isFile || sha256(file) != item.sha256) {
                    val partial = File(downloads, item.sha256 + ".part")
                    fetch(item.url, partial)
                    val got = sha256(partial)
                    if (got != item.sha256) {
                        partial.delete()
                        throw IllegalStateException("${item.url} does not match its sha256 (got $got)")
                    }
                    check(partial.renameTo(file))
                }
                if (item.unzip) unzipInto(file, item.to, record)
                else record.write(item.to) { out -> file.inputStream().use { i -> out.outputStream().use(i::copyTo) } }
            }
        } finally {
            state.mkdirs()
            File(state, "$key.json").writeText(record.json().toString())
        }
    }

    internal fun remove(game: File?, state: File, key: String) {
        val file = File(state, "$key.json")
        if (!file.isFile) return
        val json = JSONObject(file.readText())
        val backups = File(state, "$key.backup")
        if (game != null) {
            val root = game.canonicalFile
            val written = json.getJSONArray("files")
            for (i in written.length() - 1 downTo 0) {
                val rel = written.getString(i)
                val target = File(root, rel)
                target.delete()
                val kept = File(backups, rel)
                if (kept.isFile) {
                    target.parentFile?.mkdirs()
                    kept.renameTo(target)
                } else {
                    var dir = target.parentFile
                    while (dir != null && dir != root && dir.path.startsWith(root.path) && dir.list()?.isEmpty() == true) {
                        dir.delete()
                        dir = dir.parentFile
                    }
                }
            }
        }
        backups.deleteRecursively()
        file.delete()
    }

    private fun unzipInto(zipFile: File, to: String, record: Record) {
        ZipInputStream(zipFile.inputStream().buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                val name = CompanionManifest.relative(entry.name, "download entry")
                record.write("$to/$name") { out -> out.outputStream().use { zip.copyTo(it) } }
            }
        }
    }

    private class Record(val id: String, val root: File, val backups: File) {
        val files = ArrayList<String>()

        fun resolve(rel: String): File {
            val file = File(root, CompanionManifest.relative(rel, "game path")).canonicalFile
            require(file.path.startsWith(root.path + File.separator)) { "$rel leaves the game folder" }
            return file
        }

        fun write(rel: String, body: (File) -> Unit) {
            val target = resolve(rel)
            val clean = target.relativeTo(root).invariantSeparatorsPath
            if (target.exists() && clean !in files) {
                val kept = File(backups, clean)
                if (!kept.exists()) {
                    kept.parentFile!!.mkdirs()
                    target.copyTo(kept, overwrite = true)
                }
            }
            target.parentFile!!.mkdirs()
            files += clean
            body(target)
        }

        fun json() = JSONObject().put("id", id).put("files", JSONArray(files))
    }

    private fun download(url: String, out: File) {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        connection.instanceFollowRedirects = true
        try {
            check(connection.responseCode == 200) { "$url answered ${connection.responseCode}" }
            connection.inputStream.use { input -> out.outputStream().use { input.copyTo(it) } }
        } finally {
            connection.disconnect()
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
