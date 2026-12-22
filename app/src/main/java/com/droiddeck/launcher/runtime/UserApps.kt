package com.droiddeck.launcher.runtime

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.system.Os
import android.util.Log
import com.caverock.androidsvg.SVG
import com.droiddeck.launcher.R
import com.droiddeck.launcher.core.Downloader
import com.droiddeck.launcher.core.FileUtils
import com.droiddeck.launcher.core.Hashes
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SessionSnapshots
import com.droiddeck.launcher.store.FlathubApi
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile

object UserApps {
    private const val TAG = "UserApps"
    const val GUEST_DIR = "/opt/droiddeck-apps"
    const val SCRIPT_LAUNCHER = "/usr/local/bin/droiddeck-script-run"
    const val DESKTOP_IMPORT = "desktop-import"
    private const val FLATPAK_OVERRIDES = ".flatpak"
    private const val ICON_SIZE = 256
    private const val ELF_SCAN_LIMIT = 4000
    private const val ICON_SUGGESTIONS = 7
    private const val ICON_FILE_LIMIT = 2L shl 20
    private val ICON_TYPES = setOf("png", "jpg", "jpeg", "webp")
    private val IGNORED_DIRS = Regex("(^|/)(node_modules|vendor|third[_-]?party|external|tests?|docs?/screenshots)/", RegexOption.IGNORE_CASE)
    private const val GITHUB_REPO = "github-repo"
    private const val GITHUB_TAG = "github-tag"
    private const val GITHUB_PUBLISHED = "github-published"
    private const val GITHUB_ASSET = "github-asset"
    private const val FEED = "update-feed"
    private const val MIGRATE_ASKED = "migrate-asked"

    enum class Kind { SCRIPT, APPIMAGE, FLATPAK }

    class App(
        val key: String, val kind: Kind, val name: String, val icon: Any?, val detail: String?,
        val program: String, val args: List<String>, val copied: Boolean = false,
        val repo: String? = null, val version: String? = null,
        val fex: String = LinuxFex.AUTO, val arch: String? = null, val feed: String? = null,
        val migratable: Boolean = false, val migrateAsked: Boolean = false, val instance: String? = null,
    ) {
        val updatable get() = repo != null || feed != null
    }

    class Release(
        val tag: String, val published: String, val asset: String, val url: String,
        val sha256: String? = null, val sha512: String? = null,
        /** The image the app had when this was found to be newer (AppImageManager.imageState). */
        val seen: String? = null,
    ) {
        /** Whether installing [other] is what the user agreed to when shown this one. */
        internal fun isSame(other: Release) = tag == other.tag && published == other.published && asset == other.asset &&
            url == other.url && sha256 == other.sha256 && sha512 == other.sha512
    }

    /** The release that was picked is no longer the one to install: [found] is, once the user picks it. */
    class OtherRelease(val found: UpdateCheck.Available) : Exception()

    sealed class UpdateCheck {
        class Current(val tag: String) : UpdateCheck()
        class Available(val release: Release) : UpdateCheck()
        class Failed(val message: String) : UpdateCheck()
    }

    sealed class Source {
        class Script(val file: File) : Source()
        class AppImage(val file: File) : Source()
        class GitHub(val repo: String, val asset: String? = null) : Source()
        class Feed(val url: String) : Source()
        class Flatpak(val id: String) : Source()
        class FlatpakBundle(val file: File) : Source()
    }

    class Request(val source: Source, val name: String?, val icon: String?, val meta: Map<String, String> = emptyMap())

    class ScriptPlan(val folder: File, val copy: Boolean, val bytes: Long)

    // held while a script's folder is edited or removed
    private val scripts = Any()

    private fun root(context: Context) = File(LinuxRuntime.rootDir(context), GUEST_DIR.substring(1))

    private fun overrides(context: Context, flatpakId: String) = File(root(context), "$FLATPAK_OVERRIDES/$flatpakId")

    private fun menuEntry(context: Context, id: String) =
        File(LinuxRuntime.rootDir(context), "usr/local/share/applications/droiddeck-app-$id.desktop")

    fun isImport(key: String): Boolean = key.startsWith("appimage:")

    /** The import that has [key] now, null when there is none or that cannot be recorded. */
    fun instanceOf(context: Context, key: String): String? =
        key.substringAfter(':').takeIf { isImport(key) && AppImageManager.isId(it) }?.let { AppImageManager.instance(AppImageManager.dir(context, it)) }

    fun launches(program: String?): Boolean =
        program == SCRIPT_LAUNCHER || program == AppImageManager.LAUNCHER || program == FlatpakManager.LAUNCHER

    fun list(context: Context): List<App> {
        val scripts = root(context).listFiles()?.filter { File(it, "entry").isFile }?.map { dir ->
            App(
                "script:${dir.name}", Kind.SCRIPT, readName(dir) ?: dir.name, File(dir, "icon.png").takeIf { it.isFile },
                FileUtils.readString(File(dir, "source"))?.trim(), SCRIPT_LAUNCHER, listOf("$GUEST_DIR/${dir.name}"),
                copied = !java.nio.file.Files.isSymbolicLink(File(dir, "files").toPath()),
                fex = LinuxFex.mode(dir),
            )
        }.orEmpty()
        val images = AppImageManager.list(context).map { item ->
            val dir = AppImageManager.dir(context, item.id)
            val release = AppImageManager.recorded(dir, GITHUB_REPO, GITHUB_TAG, FEED)
            App(
                "appimage:${item.id}", Kind.APPIMAGE, item.name, item.icon, item.comment, AppImageManager.LAUNCHER, listOf(item.guestDir),
                repo = release[GITHUB_REPO], version = release[GITHUB_TAG],
                fex = LinuxFex.mode(dir), arch = FileUtils.readString(File(dir, "arch"))?.trim()?.takeIf { it.isNotEmpty() },
                feed = release[FEED],
                migratable = !File(dir, AppImageManager.IMAGE).isFile && File(dir, GITHUB_ASSET).isFile &&
                    (File(dir, GITHUB_REPO).isFile || File(dir, FEED).isFile),
                migrateAsked = File(dir, MIGRATE_ASKED).exists(),
                instance = item.instance,
            )
        }
        val flatpaks = FlatpakManager.installedApps(context).map { app ->
            val custom = overrides(context, app.id)
            App(
                "flatpak:${app.id}", Kind.FLATPAK, readName(custom) ?: app.name,
                File(custom, "icon.png").takeIf { it.isFile } ?: app.icon ?: FlathubApi.iconUrl(app.id),
                app.summary, FlatpakManager.LAUNCHER, FlatpakManager.launchArgs(app),
                arch = app.arch.takeIf { FlatpakManager.foreign(app) },
            )
        }
        return (scripts + images + flatpaks).sortedBy { it.name.lowercase() }
    }

    private fun readName(dir: File) = FileUtils.readString(File(dir, "name"))?.trim()?.takeIf { it.isNotEmpty() }

    fun add(context: Context, request: Request, onProgress: (String, Int) -> Unit): String? {
        if (!LinuxRuntime.isInstalled(context)) return context.getString(R.string.user_apps_runtime_required)
        val name = request.name?.trim()?.takeIf { it.isNotEmpty() }
        return withIcon(context, request.icon) { icon ->
            when (val s = request.source) {
                is Source.Script -> addScript(context, s.file, name, icon, request.meta, onProgress)
                is Source.AppImage -> AppImageManager.import(context, s.file, name, icon, request.meta) { onProgress(it, -1) }
                is Source.GitHub -> addFromGitHub(context, s.repo, s.asset, name, icon, onProgress)
                is Source.Feed -> addFromFeed(context, s.url, name, icon, onProgress)
                is Source.Flatpak -> addFlatpak(context, s.id, name, icon, onProgress)
                is Source.FlatpakBundle -> addFlatpakBundle(context, s.file, name, icon, onProgress)
            }
        }
    }

    private inline fun <T> withIcon(context: Context, icon: String?, use: (File?) -> T): T {
        if (icon == null || !icon.startsWith("https://")) return use(icon?.let(::File))
        val download = File(context.cacheDir, "icon-${System.nanoTime()}")
        try {
            return use(download.takeIf { Downloader.downloadFile(icon, it, false) { } })
        } finally {
            download.delete()
        }
    }

    fun edit(context: Context, app: App, name: String, icon: String?, fex: String? = null): String? {
        val id = app.key.substringAfter(':')
        if (id.isEmpty() || '/' in id || id.startsWith(".")) return null
        val dir = when (app.kind) {
            Kind.SCRIPT -> File(root(context), id)
            Kind.APPIMAGE -> AppImageManager.dir(context, id)
            Kind.FLATPAK -> overrides(context, id).apply { mkdirs() }
        }
        fun save(file: File?): String {
            if (!FileUtils.replaceString(File(dir, "name"), name.trim())) return context.getString(R.string.user_apps_failed)
            val target = File(dir, "icon.png")
            when {
                icon == null -> {}
                icon.isEmpty() -> if (app.kind == Kind.APPIMAGE) AppImageManager.restoreIcon(dir) else target.delete()
                file == null || !saveIcon(file, target) -> return context.getString(R.string.user_apps_icon_failed)
            }
            if (fex != null && app.kind != Kind.FLATPAK && !LinuxFex.setMode(dir, fex)) return context.getString(R.string.user_apps_failed)
            when (app.kind) {
                Kind.SCRIPT -> writeScriptEntry(context, dir)
                Kind.APPIMAGE -> if (!AppImageManager.writeMenuEntry(context, dir)) return context.getString(R.string.user_apps_failed)
                Kind.FLATPAK -> {}
            }
            return ""
        }
        return withIcon(context, icon?.takeIf { it.isNotEmpty() }) { file ->
            when (app.kind) {
                // removed, or another import, while the icon was downloaded
                Kind.APPIMAGE -> AppImageManager.change(dir, app.instance) { save(file) } ?: context.getString(R.string.appimg_gone)
                Kind.SCRIPT -> synchronized(scripts) { if (File(dir, "entry").isFile) save(file) else context.getString(R.string.user_apps_file_gone) }
                Kind.FLATPAK -> save(file)
            }
        }.ifEmpty { null }
    }

    /** [removed] runs when the app is gone and its key is not another's. */
    fun remove(context: Context, app: App, removed: () -> Unit = {}, onProgress: (String, Int) -> Unit): String? {
        val id = app.key.substringAfter(':')
        if (id.isEmpty() || '/' in id || id.startsWith(".")) return null
        return when (app.kind) {
            Kind.SCRIPT -> {
                synchronized(scripts) {
                    val dir = File(root(context), id)
                    File(dir, "files").delete()
                    FileUtils.delete(dir)
                    menuEntry(context, id).delete()
                    removed()
                }
                null
            }
            Kind.APPIMAGE -> when {
                AppImageManager.remove(context, id, app.instance, removed) -> null
                SessionSnapshots.needsFiles(context) -> context.getString(R.string.appimg_in_use)
                else -> context.getString(R.string.gfiles_remove_failed, app.name)
            }
            Kind.FLATPAK -> FlatpakManager.uninstall(context, id, onProgress).also {
                if (it == null) {
                    FileUtils.delete(overrides(context, id))
                    removed()
                }
            }
        }
    }

    fun binds(context: Context): List<String> {
        val internal = Environment.getExternalStorageDirectory().canonicalPath
        val mounted = SessionPrefs.mountSharedStorage(context)
        return root(context).listFiles().orEmpty().mapNotNull { dir ->
            val target = runCatching { Os.readlink(File(dir, "files").path) }.getOrNull() ?: return@mapNotNull null
            target.takeIf { !(mounted && it.startsWith("$internal/")) && File(it).isDirectory }
        }.distinct()
    }

    /** What the desktop was given for [key]: a copied folder, or an AppImage, whose earlier imports are then removed. */
    fun desktopImport(context: Context, key: String, path: String, file: File, folder: Boolean): String? {
        if (folder) return root(context).listFiles()?.firstOrNull { dir ->
            File(dir, "entry").isFile && FileUtils.readString(File(dir, DESKTOP_IMPORT))?.lineSequence()?.firstOrNull() == key
        }?.let { "$GUEST_DIR/${it.name}" }
        return AppImageManager.desktopImport(context, key, path, file)?.let { "${AppImageManager.GUEST_DIR}/$it" }
    }

    fun planScript(script: File): ScriptPlan {
        val folder = script.canonicalFile.parentFile ?: script.parentFile!!
        var scanned = 0
        val copy = folder.walkTopDown().maxDepth(4).filter { it.isFile }.takeWhile { scanned++ < ELF_SCAN_LIMIT }.any(::isElf)
        val bytes = if (copy) folder.walkTopDown().filter { it.isFile }.sumOf { it.length() } else 0L
        return ScriptPlan(folder, copy, bytes)
    }

    private fun isElf(f: File): Boolean = try {
        RandomAccessFile(f, "r").use { val b = ByteArray(4); it.read(b) == 4 && b[0] == 0x7f.toByte() && b[1] == 'E'.code.toByte() && b[2] == 'L'.code.toByte() && b[3] == 'F'.code.toByte() }
    } catch (e: Exception) { false }

    private fun addScript(
        context: Context, script: File, name: String?, icon: File?, meta: Map<String, String>, onProgress: (String, Int) -> Unit,
    ): String? {
        if (!script.isFile) return context.getString(R.string.user_apps_file_gone)
        val plan = planScript(script)
        val base = root(context).apply { mkdirs() }
        if (plan.copy && StatFs(base.path).availableBytes < plan.bytes + (64L shl 20)) {
            return context.getString(R.string.user_apps_no_space, FileUtils.sizeToString(plan.bytes))
        }
        val title = name ?: script.nameWithoutExtension
        val id = AppImageManager.idFor(title, base.list()?.toSet() ?: emptySet())
        val dir = File(base, id)
        try {
            dir.mkdirs()
            val files = File(dir, "files")
            if (plan.copy) {
                onProgress(context.getString(R.string.user_apps_copying, plan.folder.name), -1)
                copyTree(plan.folder, files)
            } else {
                Os.symlink(plan.folder.path, files.path)
            }
            FileUtils.writeString(File(dir, "entry"), script.name)
            FileUtils.writeString(File(dir, "name"), title)
            FileUtils.writeString(File(dir, "source"), script.canonicalPath)
            if (icon != null && !saveIcon(icon, File(dir, "icon.png"))) Log.w(TAG, "icon ${icon.path} could not be read")
            meta.forEach { (k, v) -> FileUtils.writeString(File(dir, k), v) }
            writeScriptEntry(context, dir)
            return null
        } catch (e: Exception) {
            Log.e(TAG, "script ${script.path}", e)
            File(dir, "files").takeIf { !plan.copy }?.delete()
            FileUtils.delete(dir)
            return e.message ?: context.getString(R.string.user_apps_failed)
        }
    }

    private fun writeScriptEntry(context: Context, dir: File) {
        val id = dir.name
        val icon = if (File(dir, "icon.png").isFile) "$GUEST_DIR/$id/icon.png" else "utilities-terminal"
        FileUtils.writeString(menuEntry(context, id),
            "[Desktop Entry]\nType=Application\nName=${readName(dir) ?: id}\nExec=$SCRIPT_LAUNCHER $GUEST_DIR/$id\nIcon=$icon\n" +
            "Terminal=false\nCategories=Game;\nX-DroidDeck-App=$id\n")
    }

    private fun copyTree(from: File, to: File) {
        from.walkTopDown().forEach { src ->
            val dst = File(to, src.relativeTo(from).path)
            if (src.isDirectory) dst.mkdirs()
            else {
                src.inputStream().use { input -> dst.outputStream().use { FileUtils.copy(input, it) } }
                if (isElf(dst) || dst.extension == "sh") dst.setExecutable(true, false)
            }
        }
    }

    internal fun saveIcon(source: File, target: File): Boolean {
        val bitmap = (if (isSvg(source)) renderSvg(source) else decodeScaled(source)) ?: return false
        val part = File(target.parentFile, ".${target.name}.${java.util.UUID.randomUUID()}.part")
        return try {
            target.parentFile?.mkdirs()
            part.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } && part.renameTo(target)
        } catch (e: Exception) {
            Log.w(TAG, "icon ${source.path}", e); false
        } finally {
            part.delete()
            bitmap.recycle()
        }
    }

    private fun decodeScaled(source: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= ICON_SIZE) sample *= 2
        val decoded = BitmapFactory.decodeFile(source.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val scale = ICON_SIZE.toFloat() / maxOf(decoded.width, decoded.height)
        if (scale >= 1f) return decoded
        val scaled = Bitmap.createScaledBitmap(decoded, (decoded.width * scale).toInt().coerceAtLeast(1), (decoded.height * scale).toInt().coerceAtLeast(1), true)
        if (scaled !== decoded) decoded.recycle()
        return scaled
    }

    private fun isSvg(f: File): Boolean = try {
        f.inputStream().use { val head = ByteArray(1024); val n = it.read(head); n > 0 && String(head, 0, n).contains("<svg") }
    } catch (e: Exception) { false }

    private fun renderSvg(source: File): Bitmap? = try {
        val svg = source.inputStream().use { SVG.getFromInputStream(it) }
        if (svg.documentViewBox == null && svg.documentWidth > 0 && svg.documentHeight > 0) {
            svg.setDocumentViewBox(0f, 0f, svg.documentWidth, svg.documentHeight)
        }
        svg.setDocumentWidth("100%")
        svg.setDocumentHeight("100%")
        Bitmap.createBitmap(ICON_SIZE, ICON_SIZE, Bitmap.Config.ARGB_8888).also { svg.renderToCanvas(Canvas(it)) }
    } catch (e: Exception) {
        Log.w(TAG, "svg ${source.path}", e); null
    }

    fun githubRepo(input: String): String? {
        val t = input.trim()
        val m = Regex("^(?:https?://)?(?:www\\.)?github\\.com[/:]([\\w.-]+)/([\\w.-]+)", RegexOption.IGNORE_CASE).find(t)
            ?: Regex("^git@github\\.com:([\\w.-]+)/([\\w.-]+)", RegexOption.IGNORE_CASE).find(t)
            ?: Regex("^([\\w.-]+)/([\\w.-]+)/?$").find(t) ?: return null
        val repo = m.groupValues[2].removeSuffix(".git")
        return if (repo.isEmpty() || repo == "." || repo == "..") null else "${m.groupValues[1]}/$repo"
    }

    fun githubAsset(input: String): String? =
        Regex("github\\.com/[\\w.-]+/[\\w.-]+/releases/(?:download/[^/]+|latest/download)/([^/?#]+\\.appimage)(?:[?#].*)?$", RegexOption.IGNORE_CASE)
            .find(input.trim())?.groupValues?.get(1)?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrNull() }

    private fun assetVariant(name: String): Set<String> =
        name.lowercase().replace(Regex("x86[_-]64|amd64"), "x64").replace(Regex("x86[_-]32|i[36]86"), "x32")
            .split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() && !Regex("[0-9a-f]{7,}|v?[0-9]+").matches(it) }.toSet()

    internal fun pickAsset(names: List<String>, wanted: String? = null): String? {
        val images = names.filter { it.endsWith(".appimage", ignoreCase = true) }
        if (wanted != null) {
            images.firstOrNull { it == wanted }?.let { return it }
            images.firstOrNull { assetVariant(it) == assetVariant(wanted) }?.let { return it }
        }
        return images.firstOrNull { Regex("aarch64|arm64", RegexOption.IGNORE_CASE).containsMatchIn(it) }
            ?: images.firstOrNull { !Regex("x86_64|x86-64|amd64|x64|i[36]86|armhf|armv7", RegexOption.IGNORE_CASE).containsMatchIn(it) }
            ?: images.firstOrNull { Regex("x86_64|x86-64|amd64|x64", RegexOption.IGNORE_CASE).containsMatchIn(it) }
    }

    private fun latestRelease(context: Context, repo: String, wanted: String? = null): Pair<Release?, String?> {
        val body = Downloader.downloadString("https://api.github.com/repos/$repo/releases?per_page=15")
        val releases = body?.let { runCatching { JSONArray(it) }.getOrNull() }
            ?: return null to context.getString(R.string.user_apps_github_unreachable, repo)
        val candidates = (0 until releases.length()).mapNotNull { i ->
            val r = releases.getJSONObject(i)
            if (r.optBoolean("draft")) return@mapNotNull null
            val assets = r.optJSONArray("assets") ?: return@mapNotNull null
            val byName = (0 until assets.length()).associate { j -> assets.getJSONObject(j).let { it.getString("name") to it } }
            pickAsset(byName.keys.toList(), wanted)?.let { asset ->
                r.optBoolean("prerelease") to byName.getValue(asset).let { a ->
                    Release(r.optString("tag_name", asset), r.optString("published_at"), asset, a.getString("browser_download_url"),
                        Hashes.githubSha256(a.optString("digest")))
                }
            }
        }
        val pick = (candidates.firstOrNull { !it.first } ?: candidates.firstOrNull())?.second
        return pick to if (pick == null) context.getString(R.string.user_apps_github_no_appimage, repo) else null
    }

    private fun withDownload(context: Context, release: Release, onProgress: (String, Int) -> Unit, use: (File) -> String?): String? {
        val download = File(File(context.cacheDir, "user-apps").apply { mkdirs() }, release.asset)
        try {
            val label = context.getString(R.string.user_apps_downloading, release.asset)
            val ok = Downloader.downloadFile(release.url, download, false, release.sha256) { f -> onProgress(label, if (f < 0) -1 else Math.round(f * 100f)) }
            if (!ok) return context.getString(R.string.user_apps_download_failed)
            if (release.sha512 != null && !Hashes.sha512(download).equals(release.sha512, ignoreCase = true)) {
                return context.getString(R.string.selfinst_checksum_mismatch)
            }
            return use(download)
        } finally {
            download.delete()
        }
    }

    private fun githubMeta(repo: String, release: Release) =
        mapOf(GITHUB_REPO to repo, GITHUB_TAG to release.tag, GITHUB_PUBLISHED to release.published, GITHUB_ASSET to release.asset)

    private fun addFromGitHub(context: Context, repo: String, asset: String?, name: String?, icon: File?, onProgress: (String, Int) -> Unit): String? {
        onProgress(context.getString(R.string.user_apps_github_checking, repo), -1)
        val (release, problem) = latestRelease(context, repo, asset)
        if (release == null) return problem
        return withDownload(context, release, onProgress) { file ->
            AppImageManager.import(context, file, name ?: repo.substringAfter('/'), icon, githubMeta(repo, release)) { onProgress(it, -1) }
        }
    }

    fun githubIcons(repo: String): List<String> {
        val info = Downloader.downloadString("https://api.github.com/repos/$repo")?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return emptyList()
        val branch = info.optString("default_branch").ifEmpty { return emptyList() }
        val avatar = info.optJSONObject("owner")?.optString("avatar_url")?.takeIf { it.startsWith("https://") }
        val tree = Downloader.downloadString("https://api.github.com/repos/$repo/git/trees/${Uri.encode(branch)}?recursive=1")
            ?.let { runCatching { JSONObject(it).optJSONArray("tree") }.getOrNull() }
        val project = repo.substringAfter('/').lowercase().replace(Regex("[^a-z0-9]"), "")
        val images = (0 until (tree?.length() ?: 0)).mapNotNull { i ->
            val entry = tree!!.getJSONObject(i)
            val path = entry.optString("path")
            val size = entry.optLong("size")
            val file = path.substringAfterLast('/').lowercase()
            val stem = file.substringBeforeLast('.').replace(Regex("[^a-z0-9]"), "")
            if (entry.optString("type") != "blob" || size !in 512..ICON_FILE_LIMIT || file.substringAfterLast('.') !in ICON_TYPES) return@mapNotNull null
            if (IGNORED_DIRS.containsMatchIn(path)) return@mapNotNull null
            val score = listOf("icon" in stem, "logo" in stem, project.isNotEmpty() && project in stem, "icon" in path.lowercase()).count { it }
            if (score == 0) null else Triple(path, score, size)
        }.sortedWith(compareByDescending<Triple<String, Int, Long>> { it.second }.thenByDescending { it.third })
        val urls = images.take(ICON_SUGGESTIONS).map { (path, _, _) ->
            "https://raw.githubusercontent.com/$repo/${Uri.encode(branch)}/" + path.split('/').joinToString("/") { Uri.encode(it) }
        }
        return urls + listOfNotNull(avatar)
    }

    internal fun parseFeed(feed: String, body: String): Release? {
        val top = body.lineSequence().filter { it.isNotEmpty() && !it[0].isWhitespace() && ':' in it }
            .associate { it.substringBefore(':').trim() to it.substringAfter(':').trim().trim('\'', '"') }
        val version = top["version"]?.takeIf { it.isNotEmpty() } ?: return null
        val path = top["path"]?.takeIf { it.endsWith(".AppImage", ignoreCase = true) && '/' !in it && ".." !in it } ?: return null
        val sha512 = top["sha512"]?.let { runCatching { java.util.Base64.getDecoder().decode(it) }.getOrNull() }
            ?.takeIf { it.size == 64 }?.joinToString("") { "%02x".format(it) } ?: return null
        val base = feed.substringBeforeLast('/', "").takeIf { it.startsWith("https://") } ?: return null
        return Release(version, top["releaseDate"].orEmpty(), path, "$base/$path", sha512 = sha512)
    }

    private fun feedRelease(context: Context, feed: String): Release? =
        Downloader.downloadString(feed)?.let { parseFeed(feed, it) }

    private fun feedMeta(feed: String, release: Release) =
        mapOf(FEED to feed, GITHUB_TAG to release.tag, GITHUB_PUBLISHED to release.published, GITHUB_ASSET to release.asset)

    private fun addFromFeed(context: Context, feed: String, name: String?, icon: File?, onProgress: (String, Int) -> Unit): String? {
        onProgress(context.getString(R.string.user_apps_github_checking, name ?: feed), -1)
        val release = feedRelease(context, feed) ?: return context.getString(R.string.user_apps_update_failed)
        return withDownload(context, release, onProgress) { file ->
            AppImageManager.import(context, file, name ?: release.asset.substringBefore('-'), icon, feedMeta(feed, release)) { onProgress(it, -1) }
        }
    }

    internal fun isNewer(release: Release, published: String, installed: String?): Boolean =
        if (published.isNotEmpty() && release.published.isNotEmpty()) {
            val feed = runCatching { java.time.Instant.parse(release.published) }.getOrNull()
            val have = runCatching { java.time.Instant.parse(published) }.getOrNull()
            if (feed != null && have != null) feed > have else release.published > published
        } else release.tag != installed

    fun checkUpdate(context: Context, app: App): UpdateCheck {
        val dir = AppImageManager.dir(context, app.key.substringAfter(':'))
        // before the release is looked up: an update the app makes meanwhile is then noticed
        val seen = AppImageManager.imageState(dir)
        fun compared(release: Release): UpdateCheck {
            val installed = AppImageManager.recorded(dir, GITHUB_PUBLISHED, GITHUB_TAG)
            val published = installed[GITHUB_PUBLISHED].orEmpty()
            val version = installed[GITHUB_TAG]
            return if (!isNewer(release, published, version)) UpdateCheck.Current(version ?: release.tag)
            else UpdateCheck.Available(Release(release.tag, release.published, release.asset, release.url, release.sha256, release.sha512, seen))
        }
        app.feed?.let { feed ->
            val release = feedRelease(context, feed) ?: return UpdateCheck.Failed(context.getString(R.string.user_apps_update_failed))
            if (selfUpdatedTo(context, app, release, feedMeta(feed, release))) return UpdateCheck.Current(release.tag)
            return compared(release)
        }
        val repo = app.repo ?: return UpdateCheck.Failed(context.getString(R.string.user_apps_update_failed))
        val (release, problem) = latestRelease(context, repo, AppImageManager.recorded(dir, GITHUB_ASSET)[GITHUB_ASSET])
        if (release == null) return UpdateCheck.Failed(problem ?: context.getString(R.string.user_apps_update_failed))
        if (selfUpdatedTo(context, app, release, githubMeta(repo, release))) return UpdateCheck.Current(release.tag)
        return compared(release)
    }

    private fun selfUpdatedTo(context: Context, app: App, release: Release, meta: Map<String, String>): Boolean {
        val dir = AppImageManager.dir(context, app.key.substringAfter(':'))
        AppImageManager.replacedImage(dir) ?: return false
        val (algorithm, digest) = release.sha256?.let { "SHA-256" to it } ?: release.sha512?.let { "SHA-512" to it } ?: return false
        return AppImageManager.adoptImage(dir, app.instance, meta) { Hashes.hex(it, algorithm).equals(digest, ignoreCase = true) }
    }

    /** Throws [OtherRelease] when another release than [release] turns out to be the one to install. */
    fun update(
        context: Context, app: App, release: Release, check: () -> UpdateCheck = { checkUpdate(context, app) }, onProgress: (String, Int) -> Unit,
    ): String? {
        val id = app.key.substringAfter(':')
        var wanted = release
        while (true) {
            if (AppImageManager.imageState(AppImageManager.dir(context, id)) != wanted.seen) {
                // the app has updated itself since the check, maybe past the release that was found
                when (val now = check()) {
                    is UpdateCheck.Current -> return null
                    is UpdateCheck.Failed -> return now.message
                    is UpdateCheck.Available -> wanted = now.release.takeIf(release::isSame) ?: throw OtherRelease(now)
                }
            }
            val meta = app.feed?.let { feedMeta(it, wanted) }
                ?: app.repo?.let { githubMeta(it, wanted) } ?: return context.getString(R.string.user_apps_update_failed)
            try {
                return withDownload(context, wanted, onProgress) { file ->
                    AppImageManager.replace(context, id, app.instance, file, meta, wanted.seen) { onProgress(it, -1) }
                }
            } catch (e: AppImageManager.ImageChanged) {
                Log.i(TAG, "$id has another image now")
            }
        }
    }

    fun markMigrationAsked(context: Context, app: App) {
        AppImageManager.mark(AppImageManager.dir(context, app.key.substringAfter(':')), app.instance, MIGRATE_ASKED)
    }

    /**
     * Imports from before images were kept: download the release again so the app can update itself in place. Throws
     * [OtherRelease] when only another one than it has can be downloaded.
     */
    fun migrate(context: Context, app: App, onProgress: (String, Int) -> Unit): String? {
        val dir = AppImageManager.dir(context, app.key.substringAfter(':'))
        val asset = AppImageManager.recorded(dir, GITHUB_ASSET)[GITHUB_ASSET]
        onProgress(context.getString(R.string.user_apps_github_checking, app.name), -1)
        val (release, meta) = app.feed?.let { feed ->
            val release = feedRelease(context, feed) ?: return context.getString(R.string.user_apps_update_failed)
            release to feedMeta(feed, release)
        } ?: run {
            val repo = app.repo ?: return context.getString(R.string.user_apps_update_failed)
            val (release, problem) = app.version?.let { taggedRelease(context, repo, it, asset) } ?: (null to null)
            val pick = release ?: latestRelease(context, repo, asset).let { (latest, latestProblem) ->
                latest ?: return problem ?: latestProblem ?: context.getString(R.string.user_apps_update_failed)
            }
            pick to githubMeta(repo, pick)
        }
        requireInstalled(app, release)
        return withDownload(context, release, onProgress) { file ->
            try {
                AppImageManager.replace(context, app.key.substringAfter(':'), app.instance, file, meta, null) { onProgress(it, -1) }
            } catch (e: AppImageManager.ImageChanged) {
                // it keeps its image already
                null
            }
        }
    }

    internal fun requireInstalled(app: App, release: Release) {
        if (release.tag != app.version) throw OtherRelease(UpdateCheck.Available(release))
    }

    private fun taggedRelease(context: Context, repo: String, tag: String, wanted: String?): Pair<Release?, String?> {
        val body = Downloader.downloadString("https://api.github.com/repos/$repo/releases/tags/${Uri.encode(tag)}")
        val r = body?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?: return null to context.getString(R.string.user_apps_github_unreachable, repo)
        val assets = r.optJSONArray("assets") ?: return null to null
        val byName = (0 until assets.length()).associate { j -> assets.getJSONObject(j).let { it.getString("name") to it } }
        val asset = pickAsset(byName.keys.toList(), wanted) ?: return null to null
        val a = byName.getValue(asset)
        return Release(r.optString("tag_name", tag), r.optString("published_at"), asset, a.getString("browser_download_url"),
            Hashes.githubSha256(a.optString("digest"))) to null
    }

    fun flatpakId(input: String): String? {
        val t = input.trim().removeSuffix("/").substringAfterLast('/')
        return t.takeIf { Regex("^[A-Za-z][\\w-]*(\\.[A-Za-z0-9_][\\w-]*){2,}$").matches(it) }
    }

    private fun addFlatpak(context: Context, id: String, name: String?, icon: File?, onProgress: (String, Int) -> Unit): String? {
        if (!FlatpakManager.ready(context)) FlatpakManager.setup(context, onProgress)?.let { return it }
        FlatpakManager.install(context, id, onProgress)?.let { return it }
        customiseFlatpak(context, id, name, icon)
        return null
    }

    private fun addFlatpakBundle(context: Context, file: File, name: String?, icon: File?, onProgress: (String, Int) -> Unit): String? {
        if (!file.isFile) return context.getString(R.string.user_apps_file_gone)
        if (!FlatpakManager.ready(context)) FlatpakManager.setup(context, onProgress)?.let { return it }
        val shared = Environment.getExternalStorageDirectory().canonicalPath
        val copy = File(LinuxRuntime.rootDir(context), "tmp/droiddeck-bundle.flatpak")
            .takeIf { !SessionPrefs.mountSharedStorage(context) || !file.canonicalPath.startsWith("$shared/") }
        try {
            if (copy != null) {
                onProgress(context.getString(R.string.user_apps_copying, file.name), -1)
                file.copyTo(copy.apply { parentFile?.mkdirs() }, overwrite = true)
            }
            val (id, problem) = FlatpakManager.installBundle(context, copy?.let { "/tmp/${it.name}" } ?: file.canonicalPath, onProgress)
            problem?.let { return it }
            if (id != null) customiseFlatpak(context, id, name, icon)
            return null
        } catch (e: Exception) {
            Log.e(TAG, "bundle ${file.path}", e)
            return e.message ?: context.getString(R.string.user_apps_failed)
        } finally {
            copy?.delete()
        }
    }

    private fun customiseFlatpak(context: Context, id: String, name: String?, icon: File?) {
        val custom = overrides(context, id)
        if (name != null) FileUtils.writeString(File(custom.apply { mkdirs() }, "name"), name)
        if (icon != null && !saveIcon(icon, File(custom.apply { mkdirs() }, "icon.png"))) Log.w(TAG, "icon ${icon.path} could not be read")
    }
}
