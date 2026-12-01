package com.droiddeck.launcher.runtime

import android.content.Context
import android.system.Os
import com.droiddeck.launcher.R
import com.droiddeck.launcher.core.Downloader
import com.droiddeck.launcher.core.FileUtils
import com.droiddeck.launcher.core.Hashes
import com.droiddeck.launcher.frontend.AddedGames
import com.droiddeck.launcher.frontend.GameExePicker
import com.droiddeck.launcher.stores.StoreInstallRoot
import org.json.JSONArray
import java.io.File
import java.io.RandomAccessFile

object RecompInstaller {
    const val META_ID = "recomp-id"
    const val META_TAG = "recomp-tag"
    const val META_PUBLISHED = "recomp-published"
    const val META_PLATFORM = "recomp-platform"
    const val META_DATA = "recomp-data"
    const val WRAPPER = "droiddeck-recomp"
    private const val WINDOWS_DIR = "Recomps"
    private const val NESTED_LIMIT = 2
    private val ARCHIVE = Regex("\\.(zip|7z|tar|tgz|tar\\.(gz|xz|bz2|zst))$", RegexOption.IGNORE_CASE)

    class Release(val tag: String, val published: String, val asset: String, val url: String, val sha256: String?)

    class Installed(val id: String, val appKey: String, val tag: String?, val published: String?, val platform: String?, val dir: File)

    fun installed(context: Context): Map<String, Installed> {
        val out = HashMap<String, Installed>()
        fun scan(root: File, prefix: String) = root.listFiles()?.forEach { dir ->
            val id = FileUtils.readString(File(dir, META_ID))?.trim()?.takeIf { it.isNotEmpty() } ?: return@forEach
            out[id] = Installed(id, "$prefix:${dir.name}", read(dir, META_TAG), read(dir, META_PUBLISHED), read(dir, META_PLATFORM), dir)
        }
        scan(UserApps.root(context), "script")
        AppImageManager.dir(context, "").parentFile?.let { scan(it, "appimage") }
        windowsRoots(context).forEach { scan(it, "added") }
        return out
    }

    private fun windowsRoots(context: Context): List<File> =
        (AddedGames.roots(context).map { it.host } + StoreInstallRoot.installRoot(context)).map { File(it, WINDOWS_DIR) }.distinct()

    private fun windowsTarget(context: Context, entry: RecompCatalog.Entry): File =
        File(AddedGames.roots(context).firstOrNull()?.host?.takeIf { it.canWrite() } ?: StoreInstallRoot.installRoot(context), "$WINDOWS_DIR/${entry.id}")

    fun remove(context: Context, installed: Installed) {
        AddedGames.remove(context, installed.dir)
        FileUtils.delete(installed.dir)
    }

    private fun read(dir: File, name: String) = FileUtils.readString(File(dir, name))?.trim()?.takeIf { it.isNotEmpty() }

    // The wrapper reads the linked folder at launch, so relinking a store install never needs a reinstall.
    fun link(installed: Installed, guest: String?) {
        val file = File(installed.dir, META_DATA)
        if (guest == null) file.delete() else if (read(installed.dir, META_DATA) != guest) FileUtils.writeString(file, guest)
    }

    // The catalog pins a release so installs download straight from the release, which GitHub does not
    // rate-limit; the releases API, limited to 60 unauthenticated calls an hour per address, only finds newer ones.
    fun pinned(entry: RecompCatalog.Entry, build: RecompCatalog.Build): Release? {
        val tag = entry.tagFor(build.platform) ?: return null
        val file = build.file ?: return null
        val url = build.url ?: "https://github.com/${entry.repo}/releases/download/${android.net.Uri.encode(tag)}/${android.net.Uri.encode(file)}"
        return Release(tag, entry.publishedFor(build.platform), file, url, build.sha256)
    }

    fun latest(entry: RecompCatalog.Entry, build: RecompCatalog.Build): Release? {
        val body = Downloader.downloadString("https://api.github.com/repos/${entry.repo}/releases?per_page=15") ?: return null
        return pickRelease(body, build.asset, entry.prerelease)
    }

    internal fun pickRelease(body: String, asset: Regex, prerelease: Boolean): Release? {
        val releases = runCatching { JSONArray(body) }.getOrNull() ?: return null
        val candidates = (0 until releases.length()).mapNotNull { i ->
            val r = releases.getJSONObject(i)
            if (r.optBoolean("draft")) return@mapNotNull null
            val assets = r.optJSONArray("assets") ?: return@mapNotNull null
            val a = (0 until assets.length()).map { assets.getJSONObject(it) }.firstOrNull { asset.containsMatchIn(it.getString("name")) }
                ?: return@mapNotNull null
            r.optBoolean("prerelease") to Release(r.optString("tag_name"), r.optString("published_at"), a.getString("name"),
                a.getString("browser_download_url"), Hashes.githubSha256(a.optString("digest")))
        }
        return (candidates.firstOrNull { prerelease || !it.first } ?: candidates.firstOrNull())?.second
    }

    fun isNewer(release: Release, installed: Installed): Boolean =
        installed.tag != null && release.tag != installed.tag && isAfter(release, installed)

    private fun isAfter(release: Release, installed: Installed): Boolean =
        if (!installed.published.isNullOrEmpty() && release.published.isNotEmpty()) release.published > installed.published
        else release.tag != installed.tag

    fun install(
        context: Context, entry: RecompCatalog.Entry, build: RecompCatalog.Build, wanted: Release?, onProgress: (String, Int) -> Unit,
    ): String? {
        val android = build.platform == RecompCatalog.Platform.ANDROID
        if (!android && !LinuxRuntime.isInstalled(context)) return context.getString(R.string.user_apps_runtime_required)
        val release = wanted ?: pinned(entry, build) ?: run {
            onProgress(context.getString(R.string.user_apps_github_checking, entry.repo), -1)
            val body = Downloader.downloadString("https://api.github.com/repos/${entry.repo}/releases?per_page=15")
                ?: return context.getString(R.string.user_apps_github_unreachable, entry.repo)
            pickRelease(body, build.asset, entry.prerelease) ?: return context.getString(R.string.recomps_no_build, entry.repo)
        }
        val work = File(context.cacheDir, "recomps").apply { mkdirs() }
        val download = File(work, release.asset)
        val stage = File(work, "stage-${entry.id}")
        try {
            val label = context.getString(R.string.user_apps_downloading, release.asset)
            val ok = Downloader.downloadFile(release.url, download, true, release.sha256) { f -> onProgress(label, if (f < 0) -1 else Math.round(f * 100f)) }
            if (!ok) return context.getString(R.string.user_apps_download_failed)
            val meta = mapOf(META_ID to entry.id, META_TAG to release.tag, META_PUBLISHED to release.published, META_PLATFORM to build.platform.key)
            if (android) return RecompAndroid.install(context, entry, build, release, download)
            val previous = installed(context)[entry.id]
            val problem = if (build.platform == RecompCatalog.Platform.WINDOWS_X64) {
                installWindows(context, entry, build, download, meta, previous, onProgress)
            } else if (download.name.endsWith(".appimage", ignoreCase = true)) {
                AppImageManager.import(context, download, entry.name, null, meta) { onProgress(it, -1) }
            } else {
                FileUtils.delete(stage)
                stage.mkdirs()
                onProgress(context.getString(R.string.recomps_unpacking, release.asset), -1)
                unpack(context, download, stage)
                val found = (if (build.entry.isEmpty()) guessEntry(stage, entry) else findEntry(stage, build.entry))
                    ?: return context.getString(R.string.recomps_entry_missing, build.entry.ifEmpty { entry.name })
                if (found.name.endsWith(".appimage", ignoreCase = true)) {
                    AppImageManager.import(context, found, entry.name, null, meta) { onProgress(it, -1) }
                } else {
                    UserApps.addPrepared(context, entry.name, null, meta) { dir ->
                        val files = File(dir, "files")
                        if (!stage.renameTo(files)) throw IllegalStateException(context.getString(R.string.user_apps_failed))
                        markExecutables(files)
                        val rel = found.relativeTo(stage).invariantSeparatorsPath
                        FileUtils.writeString(File(files, WRAPPER), wrapper(rel, build))
                        File(files, WRAPPER).setExecutable(true, false)
                        WRAPPER
                    }
                }
            }
            if (problem == null && previous != null && previous.dir != windowsTarget(context, entry)) {
                val data = read(previous.dir, META_DATA)
                FileUtils.delete(previous.dir)
                installed(context)[entry.id]?.let { link(it, data) }
            }
            return problem
        } catch (e: Exception) {
            return e.message ?: context.getString(R.string.user_apps_failed)
        } finally {
            download.delete()
            FileUtils.delete(stage)
        }
    }

    private fun installWindows(
        context: Context, entry: RecompCatalog.Entry, build: RecompCatalog.Build, download: File, meta: Map<String, String>,
        previous: Installed?, onProgress: (String, Int) -> Unit,
    ): String? {
        val target = windowsTarget(context, entry)
        if (previous?.dir == target) AddedGames.remove(context, target)
        FileUtils.delete(target)
        target.mkdirs()
        onProgress(context.getString(R.string.recomps_unpacking, download.name), -1)
        if (download.name.endsWith(".exe", ignoreCase = true)) download.copyTo(File(target, download.name), true)
        else unpack(context, download, target)
        val exe = (if (build.entry.isNotEmpty()) findEntry(target, build.entry) else GameExePicker.rank(target).exes.firstOrNull())
            ?: return context.getString(R.string.recomps_entry_missing, build.entry.ifEmpty { entry.name })
        meta.forEach { (k, v) -> FileUtils.writeString(File(target, k), v) }
        return when (AddedGames.addExe(context, exe)) {
            is AddedGames.AddResult.Added, is AddedGames.AddResult.Existing, is AddedGames.AddResult.Switched -> null
            else -> context.getString(R.string.recomps_add_failed)
        }
    }

    private fun unpack(context: Context, archive: File, into: File) {
        var file = archive
        val binds = if (listOf(context.filesDir, context.cacheDir).any { into.absolutePath.startsWith(it.absolutePath + "/") }) null
            else listOf(into.absolutePath)
        repeat(NESTED_LIMIT) { depth ->
            val tail = ArrayDeque<String>()
            val code = GuestCommand.run(context, listOf("/usr/bin/bsdtar", "-xf", file.absolutePath, "-C", into.absolutePath),
                logName = "recomps", extraBinds = binds, fastPath = true) { line ->
                if (!line.startsWith("proot ")) { if (tail.size == 4) tail.removeFirst(); tail.addLast(line) }
            }
            if (code != 0) throw IllegalStateException(context.getString(R.string.recomps_unpack_failed, code) + tail.joinToString(" | ", ": "))
            if (depth > 0) file.delete()
            val only = into.listFiles()?.singleOrNull()?.takeIf { it.isFile && ARCHIVE.containsMatchIn(it.name) } ?: return
            file = only
        }
    }

    // Catalogs that do not name the program: an AppImage if there is one, else the executable ELF (not a
    // shared library) whose name is closest to the project's, nearest the top, then the largest.
    internal fun guessEntry(root: File, entry: RecompCatalog.Entry): File? {
        val files = root.walkTopDown().maxDepth(4).filter { it.isFile && !java.nio.file.Files.isSymbolicLink(it.toPath()) }.toList()
        files.filter { it.name.endsWith(".appimage", ignoreCase = true) }.minByOrNull { it.path.length }?.let { return it }
        val words = listOf(entry.id, entry.name, entry.repo.substringAfter('/')).map { key(it) }.filter { it.isNotEmpty() }
        return files.filter { !Regex("\\.so(\\.|$)").containsMatchIn(it.name) && isElf(it) && elfType(it) != SHARED_OBJECT_ONLY }
            .sortedWith(compareByDescending<File> { f -> val n = key(f.name); words.count { w -> n.isNotEmpty() && (w.contains(n) || n.contains(w)) } }
                .thenBy { it.relativeTo(root).path.count { c -> c == '/' } }
                .thenByDescending { it.length() })
            .firstOrNull()
    }

    private const val SHARED_OBJECT_ONLY = -1

    private fun key(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    // ET_DYN libraries without a program interpreter are shared objects, not programs.
    private fun elfType(f: File): Int = runCatching {
        RandomAccessFile(f, "r").use { raf ->
            val head = ByteArray(64)
            if (raf.read(head) < 64) return@use 0
            val little = head[5].toInt() == 1
            fun u16(o: Int) = if (little) (head[o].toInt() and 0xff) or ((head[o + 1].toInt() and 0xff) shl 8) else ((head[o].toInt() and 0xff) shl 8) or (head[o + 1].toInt() and 0xff)
            val type = u16(16)
            if (type != 3) return@use type
            val bytes = raf.length().coerceAtMost(1L shl 16).toInt()
            raf.seek(0)
            val buf = ByteArray(bytes)
            raf.readFully(buf)
            if (String(buf, Charsets.ISO_8859_1).contains("/ld-linux")) type else SHARED_OBJECT_ONLY
        }
    }.getOrDefault(0)

    internal fun findEntry(root: File, name: String): File? {
        if (name.isEmpty()) return null
        var level = listOf(root)
        repeat(4) {
            level.forEach { dir -> dir.listFiles()?.firstOrNull { it.isFile && it.name == name }?.let { return it } }
            level.forEach { dir -> dir.listFiles()?.firstOrNull { it.isFile && it.name.equals(name, ignoreCase = true) }?.let { return it } }
            level = level.flatMap { dir -> dir.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }.orEmpty() }
        }
        return null
    }

    private fun markExecutables(root: File) {
        root.walkTopDown().maxDepth(6).filter { it.isFile && !java.nio.file.Files.isSymbolicLink(it.toPath()) && isElf(it) }
            .forEach { runCatching { Os.chmod(it.path, 0b111_101_101) } }
    }

    private fun isElf(f: File): Boolean = runCatching {
        RandomAccessFile(f, "r").use { val b = ByteArray(4); it.read(b) == 4 && b[0] == 0x7f.toByte() && b[1] == 'E'.code.toByte() && b[2] == 'L'.code.toByte() && b[3] == 'F'.code.toByte() }
    }.getOrDefault(false)

    private fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"

    internal fun wrapper(entry: String, build: RecompCatalog.Build): String {
        val program = "\"\$here\"/" + quote(entry)
        val args = build.args.joinToString(" ") { arg ->
            if ("{data}" in arg) arg.split("{data}").joinToString("\"\$data\"") { if (it.isEmpty()) "" else quote(it) } else quote(arg)
        }
        val enter = if (build.inData) "  cd \"\$data\" || exit 1\n" else ""
        return "#!/bin/sh\nhere=\$PWD\ndata=\$(cat ../$META_DATA 2>/dev/null)\n" +
            "if [ -n \"\$data\" ]; then\n$enter  exec $program${if (args.isEmpty()) "" else " $args"} \"\$@\"\nfi\n" +
            "exec $program \"\$@\"\n"
    }
}
