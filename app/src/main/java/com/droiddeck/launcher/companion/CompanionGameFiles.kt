package com.droiddeck.launcher.companion

import android.content.Context
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.input.KeyValues
import com.droiddeck.launcher.nexus.NexusInstaller
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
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
    private const val MAX_DOWNLOAD = 512L * 1024 * 1024
    private const val MAX_UNZIPPED = 2048L * 1024 * 1024
    private const val MAX_UNZIP_ENTRIES = 20_000

    /** The Steam install folder of [appId] in any library DroidDeck knows. */
    fun gameDir(context: Context, appId: Long): File? = Library.steamLibraries(context).firstNotNullOfOrNull { (library, _) ->
        val manifest = File(library, "steamapps/appmanifest_$appId.acf").takeIf { it.isFile } ?: return@firstNotNullOfOrNull null
        val dir = runCatching { KeyValues.parse(manifest.readText()).let { it.child("AppState") ?: it }.string("installdir") }.getOrNull()
        dir?.takeIf { it.isNotEmpty() && '/' !in it }?.let { File(library, "steamapps/common/$it") }?.takeIf { it.isDirectory }
    }

    /** [appId]'s name from its Steam manifest in any library DroidDeck knows, or null when it is not installed. */
    fun gameName(context: Context, appId: Long): String? = Library.steamLibraries(context).firstNotNullOfOrNull { (library, _) ->
        val manifest = File(library, "steamapps/appmanifest_$appId.acf").takeIf { it.isFile } ?: return@firstNotNullOfOrNull null
        runCatching { KeyValues.parse(manifest.readText()).let { it.child("AppState") ?: it }.string("name") }.getOrNull()?.ifEmpty { null }
    }

    private fun stateDir(context: Context) = File(CompanionStore.root(context), STATE)

    /** Whether files a package put in [appId]'s folder are still recorded there. */
    fun hasRecord(context: Context, appId: Long): Boolean = File(stateDir(context), "$appId.json").isFile

    /** The paths, lowercased, that a package wrote into [appId]'s folder, each with the package's id. */
    fun owners(context: Context, appId: Long): Map<String, String> = runCatching {
        val json = JSONObject(File(stateDir(context), "$appId.json").readText())
        val files = json.getJSONArray("files")
        (0 until files.length()).associate { files.getString(it).lowercase() to json.optString("id") }
    }.getOrDefault(emptyMap())

    fun apply(context: Context, pkg: CompanionStore.Installed, appId: Long) {
        val game = gameDir(context, appId) ?: throw IllegalStateException("${pkg.manifest.name}: the game is not installed")
        synchronized(GameFolderLock.of(appId)) {
            apply(pkg, game, stateDir(context), appId.toString(), File(context.cacheDir, "companion-downloads"), NexusInstaller.owners(context, appId))
        }
    }

    /**
     * Takes the package's files out of [appId]'s folder. When the folder cannot be found and its library is missing too
     * (an SD card taken out), the record and backups stay so turning it off can be retried once the storage is back.
     */
    fun remove(context: Context, appId: Long) {
        val state = stateDir(context)
        val key = appId.toString()
        val game = gameDir(context, appId) ?: recordedRoot(state, key)?.let { root ->
            val library = root.parentFile?.parentFile?.parentFile
            check(library == null || library.isDirectory) { "The game's storage is not available" }
            root.takeIf { it.isDirectory }
        }
        synchronized(GameFolderLock.of(appId)) { remove(game, state, key) }
    }

    internal fun apply(pkg: CompanionStore.Installed, game: File, state: File, key: String, downloads: File, blocked: Map<String, String> = emptyMap(), fetch: (String, File) -> Unit = ::download) {
        if (File(state, "$key.json").isFile) remove(game, state, key)
        // Backups left by a removal cut short after its record was retired belong to no install.
        File(state, "$key.backup").deleteRecursively()
        val record = Record(pkg.manifest.id, game.canonicalFile, File(state, "$key.backup"), File(state, "$key.json"), blocked)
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
                try {
                    fetch(item.url, partial)
                    val got = sha256(partial)
                    check(got == item.sha256) { "${item.url} does not match its sha256 (got $got)" }
                    check(partial.renameTo(file))
                } finally {
                    partial.delete()
                }
            }
            if (item.unzip) unzipInto(file, item.to, item.from, record)
            else record.write(item.to) { out -> file.inputStream().use { i -> out.outputStream().use(i::copyTo) } }
        }
        for (copy in pkg.manifest.install.copies) {
            if (copy.ifMissing != null && record.resolve(copy.ifMissing).exists()) continue
            val source = record.resolve(copy.from)
            check(source.isFile) { "${pkg.manifest.name}: the game has no ${copy.from}" }
            record.write(copy.to) { out -> source.inputStream().use { i -> out.outputStream().use(i::copyTo) } }
        }
    }

    /** Undoes a recorded install. [game] null means the game is gone, so only the record is dropped. */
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
                val kept = File(backups, rel)
                if (kept.isFile) {
                    target.parentFile?.mkdirs()
                    // Backups live in app storage and the game may be on an SD card, where a rename cannot reach. They are
                    // deleted only once every file is back, so a removal that fails halfway can run again.
                    kept.copyTo(target, overwrite = true)
                } else {
                    check(!target.exists() || target.delete()) { "Could not delete $rel" }
                    var dir = target.parentFile
                    while (dir != null && dir != root && dir.path.startsWith(root.path) && dir.list()?.isEmpty() == true) {
                        dir.delete()
                        dir = dir.parentFile
                    }
                }
            }
        }
        // The record goes first: once the files are back, a backup without a record is never restored again.
        check(file.delete()) { "Could not retire the companion record" }
        backups.deleteRecursively()
    }

    private fun recordedRoot(state: File, key: String): File? =
        runCatching { JSONObject(File(state, "$key.json").readText()).optString("root").takeIf { it.isNotEmpty() }?.let(::File) }.getOrNull()

    private fun unzipInto(zipFile: File, to: String, from: String?, record: Record) {
        var total = 0L
        var count = 0
        var found = from == null
        fun extract(zip: ZipInputStream, pick: (String) -> String?) {
            while (true) {
                val entry = zip.nextEntry ?: break
                // Zips made by some Windows tools separate folders with backslashes, folder entries included.
                val raw = entry.name.replace('\\', '/')
                if (raw.endsWith('/')) continue
                val name = CompanionManifest.relative(raw, "download entry")
                if (name == from) {
                    found = true
                    // The inner zip is read straight from the outer one, which must stay open for the entries after it.
                    extract(ZipInputStream(object : java.io.FilterInputStream(zip) { override fun close() {} })) { it }
                    continue
                }
                val rel = pick(name) ?: continue
                found = true
                check(++count <= MAX_UNZIP_ENTRIES) { "${zipFile.name} has too many files" }
                record.write(if (to.isEmpty()) rel else "$to/$rel") { out ->
                    out.outputStream().use { sink ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val n = zip.read(buffer)
                            if (n < 0) break
                            total += n
                            check(total <= MAX_UNZIPPED) { "$to unpacks to more than ${MAX_UNZIPPED / (1024 * 1024)} MiB" }
                            sink.write(buffer, 0, n)
                        }
                    }
                }
            }
        }
        ZipInputStream(zipFile.inputStream().buffered()).use { zip ->
            extract(zip) { name -> if (from == null) name else name.removePrefix("$from/").takeIf { it != name } }
        }
        check(found) { "${zipFile.name} has no $from" }
    }

    /** Saves itself before each change to the game folder, so a process killed halfway can still be undone. */
    internal class Record(val id: String, val root: File, val backups: File, val journal: File, private val blocked: Map<String, String> = emptyMap()) {
        val files = LinkedHashSet<String>()

        fun resolve(rel: String): File {
            val file = File(root, CompanionManifest.relative(rel, "game path")).canonicalFile
            require(file.path.startsWith(root.path + File.separator)) { "$rel leaves the game folder" }
            return file
        }

        fun write(rel: String, body: (File) -> Unit) {
            val target = resolve(rel)
            val clean = target.relativeTo(root).invariantSeparatorsPath
            blocked[clean.lowercase()]?.let { owner -> throw IllegalStateException("$clean belongs to the Nexus mod $owner; remove it on the Nexus Mods tab first") }
            if (clean !in files) {
                if (target.exists()) {
                    val kept = File(backups, clean)
                    if (!kept.exists()) {
                        kept.parentFile!!.mkdirs()
                        val partial = File(backups.path + ".part")
                        target.copyTo(partial, overwrite = true)
                        check(partial.renameTo(kept)) { "Could not keep $clean aside" }
                    }
                }
                files += clean
                save()
            }
            target.parentFile!!.mkdirs()
            body(target)
        }

        private fun save() {
            journal.parentFile!!.mkdirs()
            val partial = File(journal.path + ".part")
            java.io.FileOutputStream(partial).use { out ->
                out.write(JSONObject().put("id", id).put("root", root.path).put("files", JSONArray(files.toList())).toString().toByteArray())
                out.fd.sync()
            }
            Files.move(partial.toPath(), journal.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
    }

    private fun download(url: String, out: File) {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        connection.instanceFollowRedirects = true
        try {
            check(connection.responseCode == 200) { "$url answered ${connection.responseCode}" }
            check(connection.contentLengthLong <= MAX_DOWNLOAD) { "$url is larger than ${MAX_DOWNLOAD / (1024 * 1024)} MiB" }
            connection.inputStream.use { input ->
                out.outputStream().use { sink ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        check(total <= MAX_DOWNLOAD) { "$url is larger than ${MAX_DOWNLOAD / (1024 * 1024)} MiB" }
                        sink.write(buffer, 0, n)
                    }
                }
            }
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
