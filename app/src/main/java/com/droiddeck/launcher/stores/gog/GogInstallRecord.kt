package com.droiddeck.launcher.stores.gog

import com.droiddeck.launcher.stores.StoreGameSidecar
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

internal enum class GogOperation { UPDATE, REPAIR, PATCH, REFRESH, SWITCH }

internal data class GogInstallRecord(
    val id: String,
    val source: String,
    val generation: Int = 0,
    val build: String = "",
    val version: String = "",
    val branch: String = "",
    val language: String = "en-US",
    val products: List<String> = listOf(id),
    val manifest: JSONObject = JSONObject(),
    val files: JSONArray = JSONArray(),
    val verified: Boolean = true,
    /** The installed build's platform in GOG's terms. Records without one hold a Windows build. */
    val os: String = WINDOWS,
) {
    val isMac: Boolean get() = os == GogMac.OS

    fun json() = JSONObject().put("schema", 1).put("id", id).put("source", source)
        .put("generation", generation).put("build", build).put("version", version).put("branch", branch)
        .put("language", language).put("products", JSONArray(products)).put("manifest", manifest)
        .put("files", files).put("verified", verified).put("os", os)

    fun write(folder: File) = GogFiles.write(File(GogFiles.dir(folder), "installed.json"), json())

    companion object {
        const val WINDOWS = "windows"

        fun parse(o: JSONObject): GogInstallRecord {
            require(o.optInt("schema") == 1) { "Unsupported GOG installation record" }
            return GogInstallRecord(o.getString("id"), o.getString("source"), o.optInt("generation"),
                o.optString("build"), o.optString("version"), o.optString("branch"), o.optString("language", "en-US"),
                o.optJSONArray("products")?.strings().orEmpty().ifEmpty { listOf(o.getString("id")) },
                o.optJSONObject("manifest") ?: JSONObject(), o.optJSONArray("files") ?: JSONArray(), o.optBoolean("verified", true),
                o.optString("os").ifEmpty { WINDOWS })
        }

        fun read(folder: File): GogInstallRecord? = GogFiles.read(File(GogFiles.dir(folder), "installed.json"))?.let(::parse)

        fun authenticBuild(folder: File, id: String): String = GogFiles.read(File(folder, "goggame-$id.id"))?.optString("buildId").orEmpty()
            .ifBlank { GogFiles.read(File(folder, "goggame-$id.info"))?.optString("buildId").orEmpty() }

        fun migrate(folder: File, sidecar: StoreGameSidecar): GogInstallRecord {
            read(folder)?.let { require(it.id == sidecar.id); return it }
            val legacy = GogFiles.read(File(folder, "_gog_manifest.json"))
            val info = GogFiles.read(File(folder, "goggame-${sidecar.id}.info"))
            val build = authenticBuild(folder, sidecar.id).ifBlank { legacy?.optString("buildId").orEmpty().ifBlank { sidecar.installVersion } }
            val ids = folder.listFiles().orEmpty().mapNotNull { Regex("goggame-([0-9]+)\\.info").matchEntire(it.name)?.groupValues?.get(1) }
            return GogInstallRecord(sidecar.id, if (legacy != null || sidecar.installVersion.isNotBlank()) "depot" else "offline",
                legacy?.optInt("generation", if (build.isNotBlank()) 2 else 0) ?: if (build.isNotBlank()) 2 else 0,
                build, info?.optString("versionName").orEmpty(), language = sidecar.extra[com.droiddeck.launcher.stores.StoreLanguage.EXTRA] ?: "en-US",
                products = (listOf(sidecar.id) + ids).distinct(), os = if (sidecar.isMac) GogMac.OS else WINDOWS).also { it.write(folder) }
        }
    }
}

internal object GogFiles {
    private val MD5_HEX = Regex("[a-fA-F0-9]{32}")

    fun isMd5Hex(value: String): Boolean = MD5_HEX.matches(value)

    fun dir(folder: File): File = inside(folder, ".droiddeck-gog").apply { mkdirs() }
    fun journal(folder: File): File = File(dir(folder), "operation.json")

    private fun parts(raw: String): List<String> {
        val path = raw.replace('\\', '/')
        val parts = path.split('/')
        require(path.isNotBlank() && !path.startsWith('/') && ':' !in path && '\u0000' !in path &&
            parts.none { it.isEmpty() || it == "." || it == ".." }) { "Invalid GOG path: $raw" }
        return parts
    }

    fun inside(root: File, raw: String): File {
        val parts = parts(raw)
        val base = root.canonicalFile
        var out = base
        for (part in parts) {
            out = File(out, part)
            require(!Files.isSymbolicLink(out.toPath())) { "GOG path is a symbolic link: $raw" }
        }
        require(out.canonicalFile.toPath().startsWith(base.toPath())) { "GOG path leaves installation" }
        return out
    }

    fun read(file: File): JSONObject? {
        require(!Files.isSymbolicLink(file.toPath())) { "GOG metadata is a symbolic link" }
        return if (!file.exists()) null else JSONObject(file.readText())
    }

    fun write(file: File, value: JSONObject) {
        require(!Files.isSymbolicLink(file.toPath()))
        file.parentFile!!.mkdirs()
        val tmp = File.createTempFile(".gog-", ".stage", file.parentFile)
        try {
            FileOutputStream(tmp).use { it.write(value.toString().toByteArray(Charsets.UTF_8)); it.fd.sync() }
            replace(tmp, file)
        } finally { tmp.delete() }
    }

    fun replace(from: File, to: File) {
        require(!Files.isSymbolicLink(to.toPath()))
        try { Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
        catch (_: java.nio.file.AtomicMoveNotSupportedException) { Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING) }
    }

    fun hash(file: File, algorithm: String = "MD5"): String =
        checkNotNull(hashOrNull(file, algorithm, null))

    fun hashOrNull(file: File, algorithm: String = "MD5", cancelled: AtomicBoolean? = null): String? {
        if (cancelled?.get() == true) return null
        val digest = MessageDigest.getInstance(algorithm)
        file.inputStream().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                if (cancelled?.get() == true) return null
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun matches(folder: File, file: JSONObject, cancelled: AtomicBoolean? = null): Boolean {
        if (cancelled?.get() == true) return false
        val f = inside(folder, file.getString("path"))
        if (!Files.isRegularFile(f.toPath(), LinkOption.NOFOLLOW_LINKS) || f.length() != file.getLong("size")) return false
        val md5 = file.optString("md5")
        if (isMd5Hex(md5)) return hashOrNull(f, "MD5", cancelled)?.equals(md5, true) == true
        val sha = file.optString("sha256")
        if (sha.isNotBlank()) return hashOrNull(f, "SHA-256", cancelled)?.equals(sha, true) == true
        val chunks = file.optJSONArray("chunks")?.objects().orEmpty()
        var offset = 0L
        return chunks.isNotEmpty() && chunks.all { chunk ->
            if (cancelled?.get() == true) return false
            val result = GogEstimate.range(f, offset, chunk.getLong("size"), chunk.getString("md5"), cancelled)
            offset += chunk.getLong("size"); result
        } || f.length() == 0L
    }

    /** [leaving] names what is on disk now and will be gone before [files] arrive. */
    fun validate(files: JSONArray, folder: File, cancelled: AtomicBoolean? = null, leaving: Set<String> = emptySet()) {
        val base = folder.canonicalFile
        val paths = HashSet<String>()
        val components = HashMap<String, String>()
        val listings = HashMap<File, Map<String, List<String>>?>()
        val exists = HashMap<File, Boolean>().apply { put(base, true) }
        for (file in files.objects()) {
            if (cancelled?.get() == true) return
            val path = file.getString("path").replace('\\', '/')
            val parts = parts(path)
            require(!path.startsWith(".droiddeck-", true) && path != StoreGameSidecar.FILE_NAME) { "GOG content overlaps launcher metadata" }
            require(paths.add(path.lowercase(Locale.ROOT))) { "GOG paths differ only by case: $path" }
            var parent = base
            var relative = ""
            for (part in parts) {
                relative = if (relative.isEmpty()) part else "$relative/$part"
                val child = File(parent, part)
                val previous = components.putIfAbsent(relative.lowercase(Locale.ROOT), relative)
                require(previous == null || previous == relative) { "GOG directory paths differ only by case: $path" }
                if (previous == null) {
                    val parentPresent = exists[parent] == true
                    val childPresent = if (parentPresent) {
                        val existing = listings.getOrPut(parent) { parent.list()?.groupBy { it.lowercase(Locale.ROOT) } }
                        if (existing != null) {
                            val above = relative.dropLast(part.length)
                            val matched = existing[part.lowercase(Locale.ROOT)].orEmpty().filter { it == part || above + it !in leaving }
                            require(matched.all { it == part }) { "An existing path differs only by case: $path" }
                            if (matched.isNotEmpty()) require(!Files.isSymbolicLink(child.toPath())) { "GOG path is a symbolic link: $path" }
                            matched.isNotEmpty()
                        } else {
                            // Directory listing failed (e.g. mode 0300); still check lstat so symlinks cannot bypass preflight.
                            require(!Files.isSymbolicLink(child.toPath())) { "GOG path is a symbolic link: $path" }
                            Files.exists(child.toPath(), LinkOption.NOFOLLOW_LINKS)
                        }
                    } else false
                    // A file where a folder has to be, or the reverse, can only be replaced if it is leaving.
                    val folderWanted = relative.length < path.length || file.optBoolean("directory")
                    val clash = childPresent && child.isDirectory != folderWanted
                    require(!clash || relative in leaving) { "An existing file or folder is in the way: $path" }
                    exists[child] = childPresent && !clash
                }
                parent = child
            }
        }
    }
}

internal fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }
internal fun JSONArray.strings(): List<String> = (0 until length()).map { optString(it) }

internal data class GogBuild(val id: String, val version: String, val generation: Int, val branch: String, val link: String) {
    companion object {
        fun select(builds: JSONObject, pinned: String = "", branch: String = "", os: String = GogInstallRecord.WINDOWS): GogBuild? {
            val items = builds.optJSONArray("items")?.objects().orEmpty().filter { it.optString("os", GogInstallRecord.WINDOWS) == os }
            val item = if (pinned.isNotBlank()) items.firstOrNull { it.optString("build_id") == pinned || it.optString("legacy_build_id") == pinned }
                else items.firstOrNull { it.optString("branch").let { b -> (if (b == "null") "" else b) == branch } }
            return item?.let { GogBuild(it.optString("build_id"), it.optString("version_name"), it.optInt("generation", 2),
                it.optString("branch").let { b -> if (b == "null") "" else b },
                it.optString("link").ifBlank { it.optString("meta_url").ifBlank { it.optJSONArray("urls")?.optJSONObject(0)?.optString("url").orEmpty() } }) }
        }
    }
}

internal data class GogOfflinePart(val id: String, val name: String, val url: String, val size: Long, val md5: String)
internal data class GogOfflineDownload(val id: String, val name: String, val version: String, val language: String, val parts: List<GogOfflinePart>) {
    val size: Long get() = parts.sumOf { it.size }
    companion object {
        fun parse(downloads: JSONObject, kind: String): List<GogOfflineDownload> = downloads.optJSONArray(kind)?.objects().orEmpty()
            .filter { it.optString("os") == "windows" }.mapNotNull { entry ->
                val files = entry.optJSONArray("files")?.objects().orEmpty()
                val parts = files.mapNotNull { f ->
                    val url = f.optString("downlink").ifBlank { f.optString("manualUrl") }
                    if (url.isBlank()) null else GogOfflinePart(f.optString("id"), f.optString("filename"), url, f.optLong("size"), f.optString("md5"))
                }
                if (parts.isEmpty()) null else GogOfflineDownload(entry.optString("id").ifBlank { parts.first().id },
                    entry.optString("name", "GOG download"), entry.optString("version"), entry.optString("language"), parts)
            }
    }
}
