package com.droiddeck.launcher.session

import android.content.Context
import android.os.StatFs
import android.util.Log
import com.droiddeck.launcher.core.Downloader
import com.droiddeck.launcher.core.Hashes
import com.droiddeck.launcher.R
import com.droiddeck.launcher.artifact.RepositorySources
import com.droiddeck.launcher.runtime.LinuxRuntime
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFilePermission
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.zip.ZipFile
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.zip.ZipFile as CommonsZipFile
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import org.json.JSONArray
import org.json.JSONObject

object ExperimentalProtons {
    private const val TAG = "ExperimentalProtons"
    const val PREFIX = "Experimental-"
    private const val MARKER = ".droiddeck-experimental.json"
    private const val STAGING = ".droiddeck-experimental"
    private const val BACKUPS = ".droiddeck-experimental-old"
    private const val INCOMING = ".droiddeck-experimental-new"
    private const val REMOTE_STAGING = ".droiddeck-experimental-remote"
    private const val SPLIT = ".droiddeck-experimental-split"
    private const val REMOVED = ".droiddeck-experimental-gone"
    private const val GUEST_TOOLS = "/root/.local/share/Steam/compatibilitytools.d"
    private const val NEED_BYTES = 4L * 1024 * 1024 * 1024
    private const val USER_SETTINGS = "user_settings.py"
    internal val TARBALL = Regex("(?i)\\.tar(\\.(gz|xz|zst|bz2))?$")
    internal val FOREIGN_ARCH = Regex("(?i)(^|[^a-z0-9])(x86|x64|amd64|i[3-6]86)([^a-z0-9]|$)")
    private val DOWNLOAD_PREFIX = "droiddeck-"

    private val refreshLock = Any()
    private val downloadLock = Any()
    private val activeArchives = HashSet<File>()

    data class Installed(val dir: String, val label: String, val source: String, val releaseTag: String? = null)
    data class Release(val tag: String, val asset: String, val url: String, val sha512: String?, val size: Long, val name: String = tag,
                       val sourceGeneration: Long? = null, val source: RepositorySources.Source? = null)
    enum class ArchiveType { ZIP, SEVEN_Z, TAR, UNKNOWN }

    private fun toolsDir(context: Context) = File(LinuxRuntime.rootDir(context), GUEST_TOOLS.removePrefix("/"))

    fun installed(context: Context): List<Installed> =
        toolsDir(context).listFiles()
            ?.filter { it.isDirectory && File(it, MARKER).isFile }
            ?.map { dir ->
                val info = runCatching { JSONObject(File(dir, MARKER).readText()) }.getOrDefault(JSONObject())
                Installed(dir.name, info.optString("label").ifEmpty { dir.name }, info.optString("source"), info.optString("releaseTag").ifEmpty { null })
            }
            ?.sortedBy { it.dir }
            ?: emptyList()

    fun remove(context: Context, dir: String): Boolean = remove(context, dir, { true }, {})

    @Synchronized
    private fun remove(context: Context, dir: String, current: () -> Boolean, onRemoved: () -> Unit): Boolean {
        if (!current()) return false
        val tools = toolsDir(context)
        val target = File(tools, dir)
        if (!File(target, MARKER).isFile) return false
        val doomed = File(File(tools, REMOVED).apply { mkdirs() }, dir)
        if (!deleteTree(doomed)) return false
        val detached = synchronized(SessionState.startLock) { !SessionState.running && current() && target.renameTo(doomed) }
        if (!detached) return false
        try {
            ComponentsManager.forgetProton(context, dir)
            deleteTree(doomed)
            deleteTree(File(File(tools, BACKUPS), dir))
            deleteTree(File(File(tools, INCOMING), dir))
            return true
        } finally {
            // The directory was detached even if a newer request supersedes this refresh.
            onRemoved()
        }
    }

    internal fun dirName(tree: String, label: String?): String {
        val base = ComponentsManager.safeName(tree)
        val tag = label?.let(ComponentsManager::safeName)?.takeIf { it != "unnamed" && !base.contains(it, ignoreCase = true) }
        return PREFIX + base + (tag?.let { "-$it" } ?: "")
    }

    /** DroidDeck-Bionic test builds are prereleases of the same repository and have their own row in the Proton list. */
    internal fun listed(assets: List<ProtonExtras.Asset>): List<ProtonExtras.Asset> {
        val bionic = ProtonExtras.tools.first { it.id == ProtonExtras.BIONIC }
        return assets.filterNot { bionic.assetPattern.containsMatchIn(it.name) }
    }

    fun refresh(context: Context, requested: () -> Boolean = { true }): List<Release>? =
        refresh(context, requested, {})

    internal fun refresh(context: Context, requested: () -> Boolean, onRemoved: () -> Unit): List<Release>? = synchronized(refreshLock) {
        if (!requested()) return@synchronized null
        val generation = ProtonExtras.sourceGeneration(context)
        val source = ProtonExtras.ownBoundSource(context, generation) ?: return@synchronized null
        val repositoryId = source.repositoryId ?: return@synchronized null
        val tool = ProtonExtras.availableTools(context).firstOrNull { it.id == ProtonExtras.OWN } ?: return@synchronized emptyList()
        val current = { requested() && ProtonExtras.ownSourceCurrent(context, source) }
        if (!current()) return@synchronized null
        val fetched = ProtonExtras.releasesForRemoval(tool, repositoryId) ?: return@synchronized null
        if (!current()) return@synchronized null
        val assets = listed(ProtonExtras.assets(tool, fetched.releases, prerelease = true))
        val rows = assets.map {
            Release(it.tag, it.name, it.url, it.sha512, it.size, it.releaseName, generation, source)
        }.distinctBy { it.tag }
        if (!SessionState.running) {
            reconcile(context, fetched, current = current, onRemoved = onRemoved) { tag -> ProtonExtras.releaseGone(repositoryId, tag) }
            if (fetched.complete && current()) removeStaleDownloads(context, fetched.releases.tags())
        }
        rows.takeIf { current() }
    }

    private fun JSONArray.tags(): Set<String> = (0 until length()).mapNotNull { optJSONObject(it)?.optString("tag_name")?.takeIf(String::isNotEmpty) }.toSet()

    internal fun claimArchive(archive: File): Boolean = synchronized(downloadLock) { activeArchives.add(archive) }

    internal fun releaseArchive(archive: File) = synchronized(downloadLock) { activeArchives.remove(archive) }

    internal fun removeStaleDownloads(context: Context, availableTags: Set<String>) = synchronized(downloadLock) {
        val downloads = File(context.filesDir, "proton-downloads")
        val availablePrefixes = availableTags.map { "$DOWNLOAD_PREFIX${ComponentsManager.safeName(it)}-" }
        downloads.listFiles().orEmpty().asSequence().filter(File::isFile)
            .map { it.name.removeSuffix(".resume.properties") }.distinct()
            .filter { name -> name.startsWith(DOWNLOAD_PREFIX) && availablePrefixes.none(name::startsWith) }
            .map { File(downloads, it) }.filterNot(activeArchives::contains).forEach(Downloader::clearPartial)
    }

    internal fun available(releases: List<Release>, installed: List<Installed>): List<Release> =
        releases.filter { release -> installed.none { it.releaseTag == release.tag } }

    internal fun shouldRemove(installedReleaseTag: String?, fetched: ProtonExtras.ReleaseFetch, gone: (String) -> Boolean): Boolean {
        val tag = installedReleaseTag ?: return false
        val release = (0 until fetched.releases.length()).asSequence()
            .mapNotNull { fetched.releases.optJSONObject(it) }
            .firstOrNull { it.optString("tag_name") == tag }
        return if (release != null) !release.optBoolean("prerelease", false) else fetched.complete && gone(tag)
    }

    internal fun reconcile(
        context: Context,
        fetched: ProtonExtras.ReleaseFetch,
        current: () -> Boolean = { true },
        onRemoved: () -> Unit = {},
        gone: (String) -> Boolean = { false },
    ) {
        for (build in installed(context)) {
            if (SessionState.running || !current()) return
            if (shouldRemove(build.releaseTag, fetched, gone)) remove(context, build.dir, current, onRemoved)
        }
    }

    internal fun compatVdf(name: String): String = """"compatibilitytools"
{
	"compat_tools"
	{
		"$name"
		{
			"install_path" "."
			"display_name" "$name"
			"from_oslist" "windows"
			"to_oslist" "linux"
		}
	}
}
"""

    fun installFromFile(context: Context, file: File, onProgress: (String, Int) -> Unit): String? {
        preflight(context)?.let { return it }
        if (StatFs(LinuxRuntime.rootDir(context).path).availableBytes < NEED_BYTES + file.length()) {
            return context.getString(R.string.xproton_no_space)
        }
        return install(context, file, fileLabel(file.name), file.name, null, onProgress, false)
    }

    internal fun fileLabel(name: String): String =
        if (TARBALL.containsMatchIn(name)) name.replace(TARBALL, "") else name.substringBeforeLast('.')

    fun installRelease(context: Context, release: Release, onProgress: (String, Int) -> Unit): String? {
        val generation = release.sourceGeneration ?: ProtonExtras.sourceGeneration(context)
        val source = release.source ?: ProtonExtras.sources(context).singleOrNull { it.id == ProtonExtras.ownSourceId && !it.hidden }
            ?: return context.getString(R.string.pextra_no_release, "DroidDeck-Proton", "ARM64")
        val cancelled = Downloader.Cancellation {
            !ProtonExtras.ownSourceCurrent(context, source) ||
                (release.source == null && !ProtonExtras.ownSourceCurrent(context, generation))
        }
        if (cancelled.asBoolean) return context.getString(R.string.pextra_no_release, "DroidDeck-Proton", "ARM64")
        preflight(context)?.let { return it }
        val downloads = File(context.filesDir, "proton-downloads").apply { mkdirs() }
        val archive = File(downloads, "droiddeck-${ComponentsManager.safeName(release.tag)}-${release.asset}")
        if (!claimArchive(archive)) return context.getString(R.string.pextra_busy)
        return try {
            installFromReleaseArchive(context, release.copy(source = source), archive, cancelled, onProgress)
        } finally {
            releaseArchive(archive)
        }
    }

    private fun installFromReleaseArchive(
        context: Context, release: Release, archive: File, cancelled: Downloader.Cancellation, onProgress: (String, Int) -> Unit,
    ): String? {
        if (release.size > 0 && archive.length() > release.size) archive.delete()
        val missing = (release.size - archive.length()).coerceAtLeast(0L)
        val copyBytes = if (sameFileStore(archive, toolsDir(context))) 0L else release.size
        if (StatFs(LinuxRuntime.rootDir(context).path).availableBytes < NEED_BYTES + missing + copyBytes) return context.getString(R.string.xproton_no_space)
        val title = context.getString(R.string.pextra_downloading, "Proton", release.tag)
        onProgress(title, 0)
        if (!Downloader.downloadFile(release.url, archive, true, null, cancelled) { fraction ->
                onProgress(title, if (fraction < 0) -1 else (fraction * 100f).toInt().coerceIn(0, 100))
            }) {
            if (cancelled.asBoolean) Downloader.clearPartial(archive)
            return context.getString(if (cancelled.asBoolean) R.string.pextra_interrupted else R.string.pextra_download_failed)
        }
        if (release.size > 0 && archive.length() != release.size) return context.getString(R.string.pextra_incomplete)
        if (release.sha512 != null) {
            val expected = Downloader.downloadDirect(release.sha512, cancelled)?.let(::checksumIn)
                ?: run {
                    if (cancelled.asBoolean) Downloader.clearPartial(archive)
                    return context.getString(if (cancelled.asBoolean) R.string.pextra_interrupted else R.string.pextra_checksum_unreadable)
                }
            if (!expected.equals(Hashes.sha512(archive), true)) {
                archive.delete()
                return context.getString(R.string.pextra_checksum_mismatch)
            }
        }
        return try {
            if (cancelled.asBoolean) context.getString(R.string.pextra_interrupted)
            else install(context, archive, release.tag, release.tag, release.tag, onProgress, true, cancelled, release.source)
        }
        finally { archive.delete() }
    }

    private fun sameFileStore(file: File, directory: File): Boolean = runCatching {
        directory.mkdirs()
        Files.getFileStore((file.takeIf(File::exists) ?: file.parentFile).toPath()) == Files.getFileStore(directory.toPath())
    }.getOrDefault(false)

    private fun preflight(context: Context): String? = when {
        SessionState.running -> context.getString(R.string.pextra_stop_session)
        !LinuxRuntime.isInstalled(context) -> context.getString(R.string.user_apps_runtime_required)
        else -> null
    }

    @Synchronized
    private fun install(context: Context, archive: File, label: String, source: String, releaseTag: String?, onProgress: (String, Int) -> Unit, downloaded: Boolean,
                        cancelled: java.util.function.BooleanSupplier? = null,
                        remoteSource: RepositorySources.Source? = null): String? {
        val tools = toolsDir(context).apply { mkdirs() }
        val staging = File(tools, STAGING)
        val forget = { name: String -> ComponentsManager.forgetReplacedProton(context, name) }
        try {
            restoreInterrupted(context, tools, forget)
        } catch (error: IOException) {
            Log.w(TAG, "recover interrupted Proton placements", error)
            return context.getString(R.string.xproton_place_failed)
        }
        deleteTree(staging)
        staging.mkdirs()
        try {
            LinuxRuntime.writeAccounts(context)
            SessionFiles.stage(context, LinuxRuntime.rootDir(context))
            onProgress(context.getString(R.string.xproton_unpacking), -1)
            val unpacked = File(staging, "unpacked").apply { mkdirs() }
            val type = archiveType(archive)
            if (SessionState.running) return context.getString(R.string.pextra_session_started)

            onProgress(context.getString(R.string.xproton_unpacking), -1)
            when (type) {
                ArchiveType.ZIP -> {
                    val tarball = extractTarball(archive, staging)
                    if (tarball == null) {
                        extractDirect(archive, unpacked, ArchiveType.ZIP)
                    } else {
                        val status = runGuest(context, listOf("tar", "-xf", "$GUEST_TOOLS/$STAGING/${tarball.name}", "-C", "$GUEST_TOOLS/$STAGING/unpacked"))
                        tarball.delete()
                        if (status != 0) return context.getString(R.string.xproton_untar_failed, status)
                    }
                }
                ArchiveType.SEVEN_Z -> extractDirect(archive, unpacked, ArchiveType.SEVEN_Z)
                ArchiveType.TAR -> {
                    val stagedArchive = File(staging, archive.name)
                    if (!archive.canonicalFile.equals(stagedArchive.canonicalFile) && !(downloaded && archive.renameTo(stagedArchive))) {
                        archive.copyTo(stagedArchive, overwrite = true)
                    }
                    val status = runGuest(context, listOf("tar", "-xf", "$GUEST_TOOLS/$STAGING/${stagedArchive.name}", "-C", "$GUEST_TOOLS/$STAGING/unpacked"))
                    if (status != 0) return context.getString(R.string.xproton_untar_failed, status)
                }
                ArchiveType.UNKNOWN -> return context.getString(R.string.xproton_archive_invalid)
            }

            val tree = buildTree(unpacked) ?: return context.getString(R.string.xproton_no_tree)
            val name = prepareTree(tree, tools, label, source, releaseTag)
            val final = File(tools, name)
            val settings = File(final, USER_SETTINGS)
            if (!downloaded && Files.isRegularFile(settings.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                settings.copyTo(ownFile(tree, USER_SETTINGS))
            }
            if (cancelled?.asBoolean == true) return context.getString(R.string.pextra_interrupted)
            val placed = placeTreeIfSourceCurrent(context, remoteSource, tree, tools, name, forget)
                ?: return context.getString(R.string.pextra_no_release, "DroidDeck-Proton", "ARM64")
            if (!placed) return context.getString(R.string.xproton_place_failed)

            onProgress(context.getString(R.string.pextra_installing, name), -1)
            runGuest(context, listOf("steam-compatibility", "/root/.local/share/Steam"))
            return null
        } catch (e: Exception) {
            Log.e(TAG, "install $source", e)
            return if (e is UnsafeArchiveException) context.getString(R.string.xproton_archive_unsafe) else context.getString(R.string.xproton_archive_invalid)
        } finally {
            deleteTree(staging)
        }
    }

    internal fun buildTree(unpacked: File): File? {
        val root = unpacked.canonicalFile
        return unpacked.listFiles()?.sortedBy { it.name }?.firstOrNull {
            !Files.isSymbolicLink(it.toPath()) && it.isDirectory && it.canonicalFile.parentFile == root &&
                Files.isRegularFile(File(it, "toolmanifest.vdf").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
                ComponentsManager.isProtonTree(it)
        }
    }

    @OptIn(ExperimentalPathApi::class)
    internal fun deleteTree(dir: File): Boolean =
        runCatching { dir.toPath().deleteRecursively() }.onFailure { Log.w(TAG, "delete $dir", it) }.isSuccess && !Files.exists(dir.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)

    internal fun ownFile(tree: File, name: String): File {
        val file = File(tree, name)
        Files.deleteIfExists(file.toPath())
        return file
    }

    private fun availableName(tools: File, preferred: String): String {
        // safeName is ASCII. Leave room for a suffix even when a tag fills the filesystem's name limit.
        var number = 0
        while (true) {
            val suffix = when (number) {
                0 -> ""
                1 -> "-download"
                else -> "-download-$number"
            }
            val name = preferred.take(255 - suffix.length) + suffix
            if (!Files.exists(File(tools, name).toPath(), LinkOption.NOFOLLOW_LINKS) &&
                !Files.exists(File(File(tools, BACKUPS), name).toPath(), LinkOption.NOFOLLOW_LINKS)) return name
            number++
        }
    }

    internal fun prepareTree(tree: File, tools: File, label: String, source: String, releaseTag: String?): String {
        val preferred = dirName(tree.name, label)
        val name = if (releaseTag == null) preferred else availableName(tools, preferred)
        val info = JSONObject().put("source", source).putOpt("releaseTag", releaseTag).put("at", System.currentTimeMillis() / 1000)
        writeIdentity(tree, name, info)
        return name
    }

    private fun writeIdentity(tree: File, name: String, info: JSONObject) {
        // Never truncate the marker a retry needs to finish an interrupted legacy split.
        fun replace(file: String, text: String) {
            val staged = File.createTempFile(".identity-", ".tmp", tree)
            try {
                staged.writeText(text)
                if (!staged.renameTo(File(tree, file))) throw IOException("Could not write $file for $name")
            } finally {
                staged.delete()
            }
        }
        replace("compatibilitytool.vdf", compatVdf(name))
        replace(MARKER, info.put("label", name).toString())
    }

    internal fun placeTree(tree: File, tools: File, name: String, forget: (String) -> Boolean): Boolean {
        if (!stageTree(tree, tools, name)) return false
        return finishPlacing(tools, name, forget)
    }

    private fun stageTree(tree: File, tools: File, name: String): Boolean {
        val incoming = File(File(tools, INCOMING).apply { mkdirs() }, name)
        return deleteTree(incoming) && tree.renameTo(incoming)
    }

    internal fun placeTreeIfSourceCurrent(
        context: Context,
        source: RepositorySources.Source?,
        tree: File,
        tools: File,
        name: String,
        forget: (String) -> Boolean,
    ): Boolean? {
        if (source == null) return placeTree(tree, tools, name, forget)
        // The archive is already inside private staging. Publishing it must never replace another tool.
        val result = try {
            ComponentsManager.withLock {
                ProtonExtras.whileOwnSourceCurrent(context, source) {
                    val destination = File(tools, name)
                    try {
                        Files.move(tree.toPath(), destination.toPath())
                        true
                    } catch (error: IOException) {
                        Log.w(TAG, "publish $name", error)
                        false
                    }
                }
            }
        } catch (_: IOException) {
            null
        }
        if (result != true) deleteTree(tree)
        return result
    }

    private data class PlacementResult(val placed: Boolean, val cleanup: List<File>)

    private fun finishPlacing(tools: File, name: String, forget: (String) -> Boolean): Boolean {
        val result = commitPlacement(tools, name, forget)
        result.cleanup.forEach(::deleteTree)
        return result.placed
    }

    private fun commitPlacement(tools: File, name: String, forget: (String) -> Boolean): PlacementResult {
        val incoming = File(File(tools, INCOMING), name)
        val final = File(tools, name)
        val backup = File(File(tools, BACKUPS).apply { mkdirs() }, name)
        if (final.exists() && backup.exists()) return PlacementResult(false, listOf(incoming, backup))
        val moved = !final.exists() || final.renameTo(backup)
        val placed = moved && (!backup.exists() || try {
            forget(name)
        } catch (error: Exception) {
            Log.w(TAG, "retire components of $name", error)
            false
        }) && incoming.renameTo(final)
        if (!placed) {
            if (!final.exists()) backup.renameTo(final)
        }
        val cleanup = buildList {
            if (incoming.exists()) add(incoming)
            if (final.exists() && backup.exists()) add(backup)
        }
        return PlacementResult(placed, cleanup)
    }

    internal fun restoreInterrupted(context: Context, tools: File, forget: (String) -> Boolean) {
        deleteTree(File(tools, REMOVED))
        deleteTree(File(tools, REMOTE_STAGING))
        File(tools, INCOMING).listFiles()?.forEach { incoming ->
            val info = runCatching { JSONObject(File(incoming, MARKER).readText()) }.getOrDefault(JSONObject())
            if (info.optString("releaseTag").isNotEmpty()) deleteTree(incoming)
            else finishPlacing(tools, incoming.name, forget)
        }
        File(tools, BACKUPS).listFiles()?.forEach { backup ->
            val final = File(tools, backup.name)
            val cleanup = ComponentsManager.withLock {
                if (!Files.exists(final.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    backup.renameTo(final)
                    return@withLock false
                }
                if (!Files.isDirectory(final.toPath(), LinkOption.NOFOLLOW_LINKS)) return@withLock false
                // Old remote installers published before retiring the previous tool. Only split a
                // pair when the saved choices demonstrably belong to its predecessor.
                val marker = File(final, MARKER)
                val info = runCatching { JSONObject(marker.readText()) }.getOrNull()
                if (info?.optString("releaseTag").isNullOrEmpty() ||
                    !ComponentsManager.hasOlderProtonState(context, backup.name, marker.lastModified())) {
                    return@withLock true
                }
                val split = File(File(tools, SPLIT).apply { mkdirs() }, backup.name)
                if (!Files.exists(split.toPath(), LinkOption.NOFOLLOW_LINKS) && final.renameTo(split)) {
                    if (!backup.renameTo(final)) split.renameTo(final)
                }
                false
            }
            // A local replacement retires its predecessor before publication. Retrying cleanup
            // must never clear selections made for the live tool.
            if (cleanup) deleteTree(backup)
        }
        File(tools, SPLIT).listFiles()?.forEach { split ->
            if (!Files.isDirectory(split.toPath(), LinkOption.NOFOLLOW_LINKS) ||
                File(File(tools, BACKUPS), split.name).exists()) return@forEach
            val info = runCatching { JSONObject(File(split, MARKER).readText()) }.getOrNull() ?: return@forEach
            val name = availableName(tools, ComponentsManager.safeName(split.name))
            writeIdentity(split, name, info)
            Files.move(split.toPath(), File(tools, name).toPath())
        }
    }

    internal fun archiveType(file: File): ArchiveType {
        val head = runCatching { file.inputStream().use { ByteArray(300).also { b -> it.read(b) } } }.getOrNull() ?: return ArchiveType.UNKNOWN
        fun at(i: Int, vararg bytes: Int) = bytes.indices.all { head.getOrNull(i + it) == bytes[it].toByte() }
        return when {
            at(0, 0x50, 0x4B) -> ArchiveType.ZIP
            at(0, 0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C) -> ArchiveType.SEVEN_Z
            at(0, 0x1F, 0x8B) || at(0, 0x42, 0x5A, 0x68) || at(0, 0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00) || at(0, 0x28, 0xB5, 0x2F, 0xFD) || at(257, 0x75, 0x73, 0x74, 0x61, 0x72) -> ArchiveType.TAR
            else -> ArchiveType.UNKNOWN
        }
    }

    private fun extractTarball(zip: File, into: File): File? = ZipFile(zip).use { z ->
        val entries = z.entries().toList().filter { !it.isDirectory }
        val entry = entries.filter { TARBALL.containsMatchIn(it.name) }.maxByOrNull { it.size } ?: return null
        val name = File(entry.name).name
        val sums = checksumEntry(entries.map { it.name }, name)?.let { checksumName -> entries.first { it.name == checksumName } }
        val expected = sums?.let { e ->
            z.getInputStream(e).use { checksumIn(it.readBytes().decodeToString()) }
                ?: throw IllegalStateException("${File(e.name).name} holds no SHA-512 checksum")
        }
        val out = File(into, name)
        val digest = MessageDigest.getInstance("SHA-512")
        z.getInputStream(entry).use { input -> DigestOutputStream(FileOutputStream(out), digest).use { input.copyTo(it, 1 shl 16) } }
        if (expected != null && !expected.equals(digest.digest().joinToString("") { "%02x".format(it) }, ignoreCase = true)) {
            out.delete()
            throw IllegalStateException("Checksum mismatch in $name")
        }
        out
    }

    internal class UnsafeArchiveException : Exception()

    internal fun extractDirect(archive: File, into: File, type: ArchiveType) {
        val root = into.toPath().toAbsolutePath().normalize()
        fun target(name: String): File {
            val clean = name.replace('\\', '/')
            val parts = clean.split('/')
            if (clean.startsWith('/') || parts.any { it == ".." }) throw UnsafeArchiveException()
            val path = root.resolve(clean).normalize()
            if (!path.startsWith(root)) throw UnsafeArchiveException()
            var parent = path.parent
            while (parent != null && parent.startsWith(root) && parent != root) {
                if (Files.isSymbolicLink(parent)) throw UnsafeArchiveException()
                parent = parent.parent
            }
            return path.toFile()
        }
        fun applyMode(file: File, mode: Int) {
            val permissions = mutableSetOf<PosixFilePermission>()
            if (mode and 0x100 != 0) permissions += PosixFilePermission.OWNER_READ
            if (mode and 0x80 != 0) permissions += PosixFilePermission.OWNER_WRITE
            if (mode and 0x40 != 0) permissions += PosixFilePermission.OWNER_EXECUTE
            if (mode and 0x20 != 0) permissions += PosixFilePermission.GROUP_READ
            if (mode and 0x10 != 0) permissions += PosixFilePermission.GROUP_WRITE
            if (mode and 0x08 != 0) permissions += PosixFilePermission.GROUP_EXECUTE
            if (mode and 0x04 != 0) permissions += PosixFilePermission.OTHERS_READ
            if (mode and 0x02 != 0) permissions += PosixFilePermission.OTHERS_WRITE
            if (mode and 0x01 != 0) permissions += PosixFilePermission.OTHERS_EXECUTE
            if (permissions.isNotEmpty()) Files.setPosixFilePermissions(file.toPath(), permissions)
        }
        val directoryModes = mutableListOf<Pair<File, Int>>()
        fun place(name: String, mode: Int, directory: Boolean, content: () -> InputStream) {
            val file = target(name)
            when {
                mode and 0xF000 == 0xA000 -> {
                    val link = content().use { it.readBytes().decodeToString() }
                    val parent = file.parentFile ?: throw UnsafeArchiveException()
                    val climbsLater = link.split('/').filter { it != "." }.dropWhile { it == ".." }.any { it == ".." }
                    if (link.startsWith('/') || climbsLater || !parent.toPath().resolve(link).normalize().startsWith(root)) throw UnsafeArchiveException()
                    parent.mkdirs()
                    Files.deleteIfExists(file.toPath())
                    Files.createSymbolicLink(file.toPath(), java.nio.file.Paths.get(link))
                }
                directory -> {
                    file.mkdirs()
                    directoryModes += file to mode
                }
                else -> {
                    if (Files.isSymbolicLink(file.toPath())) throw UnsafeArchiveException()
                    file.parentFile?.mkdirs()
                    content().use { input -> file.outputStream().use { output -> input.copyTo(output, 1 shl 16) } }
                    applyMode(file, mode)
                }
            }
        }
        when (type) {
            ArchiveType.ZIP -> CommonsZipFile.builder().setFile(archive).get().use { zip ->
                for (entry in zip.entries) place(entry.name, entry.unixMode, entry.isDirectory) { zip.getInputStream(entry) }
            }
            ArchiveType.SEVEN_Z -> Files.newByteChannel(archive.toPath()).use { channel ->
                SevenZFile.builder().setSeekableByteChannel(channel).get().use { seven ->
                    for (entry in seven.entries) {
                        val unix = entry.hasWindowsAttributes && entry.windowsAttributes and 0x8000 != 0
                        place(entry.name, if (unix) entry.windowsAttributes ushr 16 else 0, entry.isDirectory) { seven.getInputStream(entry) }
                    }
                }
            }
            else -> error("Unsupported direct archive")
        }
        directoryModes.sortedByDescending { it.first.path.length }.forEach { (directory, mode) -> applyMode(directory, mode) }
    }

    internal fun checksumIn(text: String): String? = Regex("(?i)\\b[0-9a-f]{128}\\b").find(text)?.value

    internal fun checksumEntry(entries: List<String>, tarball: String): String? {
        val stem = tarball.substringBefore(".tar")
        return entries.firstOrNull {
            val name = File(it).name
            !TARBALL.containsMatchIn(name) && (name.startsWith("$tarball.") || name.startsWith("$stem.")) && name.contains("sha512", true)
        }
    }

    private fun runGuest(context: Context, command: List<String>): Int {
        val guest = listOf(
            "/usr/bin/env", "-i", "HOME=/root", "USER=root", "PATH=/usr/local/bin:/usr/bin:/bin",
            "LANG=C.UTF-8", "XDG_DATA_HOME=/root/.local/share",
        ) + command
        val child = ProtonExtras.guestProcess(context, guest).start()
        child.inputStream.bufferedReader().useLines { lines -> lines.forEach { Log.i(TAG, it) } }
        return child.waitFor()
    }
}
