package com.droiddeck.launcher.runtime

import com.droiddeck.launcher.core.Hashes
import android.content.Context
import android.util.Log
import com.droiddeck.launcher.R
import com.droiddeck.launcher.core.Downloader
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.core.ArchivePaths
import java.io.BufferedInputStream
import java.io.FileOutputStream
import java.io.File
import java.io.FileInputStream
import java.util.UUID
import java.util.zip.ZipInputStream
import org.json.JSONArray
import org.json.JSONObject

object DeckyManager {
    private const val TAG = "DeckyManager"
    const val REPOSITORY = "SteamDeckHomebrew/decky-loader"
    private const val RELEASES = "https://api.github.com/repos/$REPOSITORY/releases?per_page=30"
    private const val PATH = "root/homebrew/services/PluginLoader"
    private const val VERSION = "root/homebrew/services/.droiddeck-decky-version"
    private const val SETTINGS = "root/homebrew/settings/loader.json"
    private val CEF_REMOTE_DEBUG_MARKERS = listOf(
        "root/.local/share/Steam/.cef-enable-remote-debugging",
        "root/.droiddeck-x64/.local/share/Steam/.cef-enable-remote-debugging",
    )

    @Volatile var downloadingBinary = false
        private set

    data class Release(val tag: String, val prerelease: Boolean, val asset: String, val url: String, val digest: String?, val shaUrl: String?, val size: Long, val machine: Int)
    data class ReleaseChannels(val stable: List<Release>, val prerelease: List<Release>, val all: List<Release> = stable + prerelease)

    const val BRANCH_STABLE = 0
    const val BRANCH_PRERELEASE = 1
    const val BRANCH_TESTING = 2

    private fun settingsFile(context: Context) = File(LinuxRuntime.rootDir(context), SETTINGS)

    fun branch(context: Context): Int {
        val saved = runCatching { JSONObject(settingsFile(context).readText()).optInt("branch", -1) }.getOrDefault(-1)
        if (saved >= 0) return saved
        val version = File(LinuxRuntime.rootDir(context), VERSION).takeIf { it.isFile }?.readText()?.trim().orEmpty()
        return if (version.startsWith("v") && "-pre" in version) BRANCH_PRERELEASE else BRANCH_STABLE
    }

    fun setBranch(context: Context, branch: Int) {
        val file = settingsFile(context)
        val settings = runCatching { JSONObject(file.readText()) }.getOrDefault(JSONObject())
        settings.put("branch", branch)
        file.parentFile?.mkdirs()
        val staged = File(file.parentFile, "${file.name}.tmp")
        staged.writeText(settings.toString(4))
        check(staged.renameTo(file)) { "cannot write ${file.path}" }
    }

    private const val FIRST_UNSUPPORTED_MAJOR = 4

    fun supportsSteamClient(tag: String): Boolean {
        val major = tag.removePrefix("v").substringBefore('.').toIntOrNull() ?: return true
        return major < FIRST_UNSUPPORTED_MAJOR
    }

    fun shouldInstall(installed: String?, candidate: String): Boolean {
        if (installed == null) return true
        if (installed == candidate) return false
        if (isUpgrade(installed, candidate)) return true
        return !supportsSteamClient(installed)
    }

    fun isUpgrade(installed: String, candidate: String): Boolean {
        if (installed == candidate) return false
        val a = versionParts(installed)
        val b = versionParts(candidate)
        if (a.isEmpty() || b.isEmpty()) return true
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return y > x
        }
        return preRank(candidate) > preRank(installed)
    }

    private fun preRank(tag: String): Int {
        val pre = tag.substringAfter('-', "")
        if (pre.isEmpty()) return Int.MAX_VALUE
        return Regex("\\d+").find(pre)?.value?.toIntOrNull() ?: 0
    }

    private fun versionParts(tag: String): List<Int> =
        Regex("\\d+").findAll(tag.removePrefix("v").substringBefore('-')).mapNotNull { it.value.toIntOrNull() }.toList()

    fun latest(channels: ReleaseChannels, branch: Int): Release? =
        if (branch == BRANCH_STABLE) channels.stable.firstOrNull() else channels.all.firstOrNull()

    fun installed(context: Context): String? {
        val loader = loader(context)
        if (!loader.isFile || !loader.canExecute()) return null
        return File(LinuxRuntime.rootDir(context), VERSION).takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() } ?: context.getString(R.string.setup_installed)
    }

    fun loader(context: Context) = File(LinuxRuntime.rootDir(context), PATH)
    fun supervisorEnabled(context: Context) = File(LinuxRuntime.rootDir(context), "root/.droiddeck-decky-enabled").isFile

    private fun cefMarkers(context: Context, creating: Boolean = false) =
        CEF_REMOTE_DEBUG_MARKERS.map { File(LinuxRuntime.rootDir(context), it) }.filter { marker ->
            !creating || !marker.path.contains("/.droiddeck-x64/") ||
                com.droiddeck.launcher.storage.SteamStorage.x64ClientPresent(marker.parentFile ?: marker)
        }

    fun syncCefMarker(context: Context) {
        if (!supervisorEnabled(context)) {
            cefMarkers(context).forEach { it.delete() }
            return
        }
        for (marker in cefMarkers(context, creating = true)) {
            runCatching {
                marker.parentFile?.mkdirs()
                marker.createNewFile()
            }
        }
    }

    fun setSupervisorEnabled(context: Context, enabled: Boolean) {
        val marker = File(LinuxRuntime.rootDir(context), "root/.droiddeck-decky-enabled")
        if (enabled) {
            marker.parentFile?.mkdirs()
            marker.writeText("enabled\n")
            cefMarkers(context, creating = true).forEach { it.parentFile?.mkdirs(); it.createNewFile() }
        } else {
            marker.delete()
            cefMarkers(context).forEach { it.delete() }
        }
    }

    fun releaseChannels(context: Context): ReleaseChannels {
        val body = Downloader.downloadString(RELEASES) ?: return ReleaseChannels(emptyList(), emptyList())
        return parseReleases(body, LinuxFex.ready(context))
    }

    internal fun parseReleases(body: String, fexReady: Boolean): ReleaseChannels {
        return try {
            val array = JSONArray(body)
            val stable = mutableListOf<Release>()
            val prerelease = mutableListOf<Release>()
            val all = mutableListOf<Release>()
            for (i in 0 until array.length()) {
                val release = array.getJSONObject(i)
                if (release.optBoolean("draft", false)) continue
                val isPrerelease = release.optBoolean("prerelease", false)
                val assets = release.optJSONArray("assets") ?: continue
                val rows = (0 until assets.length()).map { assets.getJSONObject(it) }
                val arm = rows.firstOrNull { it.optString("name") == "PluginLoader-arm64" }
                val binary = arm ?: if (fexReady) rows.firstOrNull { it.optString("name") == "PluginLoader" } else null
                val name = binary?.optString("name") ?: continue
                val url = binary.optString("browser_download_url").takeIf { it.startsWith("https://") } ?: continue
                val checksum = rows.firstOrNull {
                    val n = it.optString("name")
                    (n == "$name.sha256" || n == "$name.sha256sum" || n == "$name.sha256.txt") && it.optString("browser_download_url").startsWith("https://")
                }?.optString("browser_download_url")?.takeIf { it.startsWith("https://") }
                val digest = binary.optString("digest").takeIf { Hashes.isGithubSha256(it) }
                if (digest == null && checksum == null) continue
                val size = binary.optLong("size", 0)
                if (size <= 0) continue
                val row = Release(release.optString("tag_name", "unknown"), isPrerelease, name, url, digest, checksum, size, if (name == "PluginLoader-arm64") 183 else 62)
                if (!row.tag.startsWith("v") || !supportsSteamClient(row.tag)) continue
                all.add(row)
                (if (isPrerelease || "-pre" in row.tag) prerelease else stable).add(row)
            }
            ReleaseChannels(stable, prerelease, all)
        } catch (e: Exception) { Log.w(TAG, "release metadata", e); ReleaseChannels(emptyList(), emptyList()) }
    }

    fun install(context: Context, release: Release, progress: (String, Int) -> Unit): String? {
        if (SessionState.running) return context.getString(R.string.deckymgr_stop_session_loader)
        val target = loader(context)
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, "PluginLoader.download")
        val downloading = context.getString(R.string.user_apps_downloading, release.tag)
        val ok = Downloader.downloadFile(release.url, temp, true, release.digest?.substringAfter(':')) { f -> progress(downloading, if (f < 0) -1 else (f * 100).toInt().coerceIn(0, 100)) }
        if (!ok) { temp.delete(); return context.getString(R.string.deckymgr_download_failed) }
        if (temp.length() != release.size) { temp.delete(); return context.getString(R.string.deckymgr_size_mismatch) }
        val expected = release.digest?.substringAfter(':') ?: release.shaUrl?.let { checksumUrl ->
            val checksumBody = Downloader.downloadDirect(checksumUrl) ?: run { temp.delete(); return context.getString(R.string.deckymgr_checksum_download_failed) }
            Regex("(?i)\\b[0-9a-f]{64}\\b").find(checksumBody)?.value
        } ?: run { temp.delete(); return context.getString(R.string.deckymgr_checksum_missing) }
        if (!expected.matches(Regex("(?i)[0-9a-f]{64}"))) { temp.delete(); return context.getString(R.string.deckymgr_checksum_invalid) }
        if (!expected.equals(Hashes.sha256(temp), true)) { temp.delete(); return context.getString(R.string.deckymgr_checksum_mismatch) }
        if (!validElf(temp, release.machine)) { temp.delete(); return context.getString(R.string.deckymgr_not_elf) }
        if (SessionState.running) { temp.delete(); return context.getString(R.string.deckymgr_session_started_loader) }
        if (!temp.setExecutable(true, false)) { temp.delete(); return context.getString(R.string.deckymgr_loader_not_executable) }
        val cefReady = !supervisorEnabled(context) || cefMarkers(context, creating = true).all { cefMarker ->
            cefMarker.isFile || runCatching {
                cefMarker.parentFile?.mkdirs()
                cefMarker.createNewFile() || cefMarker.isFile
            }.getOrDefault(false)
        }
        if (!cefReady) { temp.delete(); return context.getString(R.string.deckymgr_cef_failed) }
        val staged = File(target.parentFile, "PluginLoader.new")
        staged.delete()
        if (!temp.renameTo(staged)) { temp.delete(); return context.getString(R.string.deckymgr_stage_failed) }
        val old = File(target.parentFile, "PluginLoader.old")
        old.delete()
        if (target.exists() && !target.renameTo(old)) { staged.delete(); return context.getString(R.string.deckymgr_loader_preserve_failed) }
        if (!staged.renameTo(target)) {
            if (old.exists()) old.renameTo(target)
            staged.delete()
            return context.getString(R.string.deckymgr_loader_activate_failed)
        }
        old.delete()
        File(target.parentFile, ".droiddeck-decky-version").writeText(release.tag + "\n")
        File(target.parentFile, ".droiddeck-decky-arch").writeText(if (release.machine == 183) "arm64\n" else "x86_64\n")
        if (!supervisorEnabled(context)) cefMarkers(context).forEach { it.delete() }
        return null
    }

    fun installPluginZip(context: Context, archive: File, progress: (String, Int) -> Unit): String? {
        if (SessionState.running) return context.getString(R.string.deckymgr_stop_session_plugin)
        if (installed(context) == null) return context.getString(R.string.deckymgr_loader_required)
        if (!archive.isFile || !archive.canRead()) return context.getString(R.string.deckymgr_zip_unreadable)

        val plugins = File(LinuxRuntime.rootDir(context), "root/homebrew/plugins")
        if (!plugins.exists() && !plugins.mkdirs()) return context.getString(R.string.deckymgr_plugins_dir_failed)
        val staging = File(plugins, ".droiddeck-import-${UUID.randomUUID()}")
        val backupSuffix = ".droiddeck-backup-${UUID.randomUUID()}"
        try {
            staging.mkdirs()
            progress(context.getString(R.string.deckymgr_extracting_zip), -1)
            extractPluginZip(context, archive, staging)
            val roots = staging.listFiles()?.filter { it.isDirectory } ?: emptyList()
            if (roots.size != 1 || staging.listFiles()?.size != 1) return context.getString(R.string.deckymgr_zip_one_folder)
            val plugin = roots.single()
            if (!File(plugin, "plugin.json").isFile || !File(plugin, "package.json").isFile || !File(plugin, "dist/index.js").isFile) {
                return context.getString(R.string.deckymgr_zip_missing_files)
            }
            val name = JSONObject(File(plugin, "plugin.json").readText()).getString("name")
            require(name.isNotBlank()) { context.getString(R.string.deckymgr_plugin_name_missing) }
            val metadata = JSONObject(File(plugin, "package.json").readText())
            downloadRemoteBinaries(context, metadata, plugin, progress)
            if (SessionState.running) return context.getString(R.string.deckymgr_session_started_plugin)

            DeckyPluginInstall.activate(plugin, plugins, name,
                File(plugins.parentFile, "settings/loader.json"), backupSuffix)
            progress(context.getString(R.string.deckymgr_plugin_installed), 100)
            return null
        } catch (e: Exception) {
            Log.w(TAG, "plugin ZIP import", e)
            if (e is DeckyPluginInstall.Failure) return context.getString(e.text)
            return e.message?.takeIf { it.isNotBlank() } ?: context.getString(R.string.deckymgr_plugin_install_failed)
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun extractPluginZip(context: Context, archive: File, destination: File) {
        var totalBytes = 0L
        var entries = 0
        val seen = HashSet<String>()
        ZipInputStream(BufferedInputStream(FileInputStream(archive))).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries++
                require(entries <= 10_000) { context.getString(R.string.deckymgr_zip_too_many) }
                val relative = entry.name.replace('\\', '/')
                require(relative.isNotBlank() && !relative.startsWith('/')) { context.getString(R.string.deckymgr_zip_invalid_path) }
                require(seen.add(relative)) { context.getString(R.string.deckymgr_zip_duplicate_paths) }
                val output = ArchivePaths.inside(destination, relative)
                    ?: throw IllegalArgumentException(context.getString(R.string.deckymgr_zip_unsafe_path))
                if (entry.isDirectory) {
                    require(output.mkdirs() || output.isDirectory) { context.getString(R.string.deckymgr_folder_failed) }
                } else {
                    require(output.parentFile?.let { it.mkdirs() || it.isDirectory } == true) { context.getString(R.string.deckymgr_folder_failed) }
                    FileOutputStream(output).use { out ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = zip.read(buffer)
                            if (read < 0) break
                            totalBytes += read
                            require(totalBytes <= MAX_PLUGIN_ZIP_BYTES) { context.getString(R.string.deckymgr_zip_too_large) }
                            out.write(buffer, 0, read)
                        }
                    }
                    if (relative.split('/').dropLast(1).any { it == "bin" } && !output.setExecutable(true, false)) {
                        throw IllegalStateException(context.getString(R.string.deckymgr_bundled_not_executable))
                    }
                }
                zip.closeEntry()
            }
        }
    }

    private fun downloadRemoteBinaries(context: Context, metadata: JSONObject, plugin: File, progress: (String, Int) -> Unit) {
        val binaries = metadata.optJSONArray("remote_binary") ?: return
        val bin = File(plugin, "bin")
        for (i in 0 until binaries.length()) {
            val binary = binaries.optJSONObject(i) ?: throw IllegalArgumentException(context.getString(R.string.deckymgr_remote_entry_invalid))
            val name = binary.optString("name")
            val url = binary.optString("url")
            val hash = binary.optString("sha256hash")
            require(name.isNotBlank() && name != "." && name != ".." && !name.contains('/') && !name.contains('\\')) { context.getString(R.string.deckymgr_remote_name_invalid) }
            require(url.startsWith("https://")) { context.getString(R.string.deckymgr_remote_url_https) }
            require(hash.matches(Regex("(?i)[0-9a-f]{64}"))) { context.getString(R.string.deckymgr_remote_hash_invalid, name) }
            require(bin.mkdirs() || bin.isDirectory) { context.getString(R.string.deckymgr_bin_dir_failed) }
            val temp = File(bin, ".$name.download")
            val downloading = context.getString(R.string.deckymgr_downloading_binary, name)
            downloadingBinary = true
            progress(downloading, -1)
            val downloaded = try {
                Downloader.downloadFile(url, temp, true, hash) { fraction ->
                    progress(downloading, if (fraction < 0) -1 else (fraction * 100).toInt().coerceIn(0, 100))
                }
            } finally {
                downloadingBinary = false
            }
            if (!downloaded) {
                temp.delete()
                throw IllegalStateException(context.getString(R.string.deckymgr_binary_download_failed, name))
            }
            if (!hash.equals(Hashes.sha256(temp), ignoreCase = true)) {
                temp.delete()
                throw IllegalStateException(context.getString(R.string.deckymgr_binary_checksum_mismatch, name))
            }
            if (!temp.setExecutable(true, false)) {
                temp.delete()
                throw IllegalStateException(context.getString(R.string.deckymgr_binary_not_executable, name))
            }
            val target = File(bin, name)
            if (target.exists() && !target.delete()) {
                temp.delete()
                throw IllegalStateException(context.getString(R.string.deckymgr_binary_replace_failed, name))
            }
            if (!temp.renameTo(target)) {
                temp.delete()
                throw IllegalStateException(context.getString(R.string.deckymgr_binary_install_failed, name))
            }
        }
    }

    fun uninstall(context: Context, wipeData: Boolean) {
        val root = LinuxRuntime.rootDir(context)
        setSupervisorEnabled(context, false)
        File(root, PATH).delete()
        File(root, VERSION).delete()
        File(root, "root/homebrew/services/.droiddeck-decky-arch").delete()
        CEF_REMOTE_DEBUG_MARKERS.forEach { File(root, it).delete() }
        if (wipeData) File(root, "root/homebrew").deleteRecursively()
    }

    private fun validElf(file: File, machine: Int): Boolean = runCatching {
        file.inputStream().use { input ->
            val h = ByteArray(20)
            if (input.read(h) != h.size) return false
            h[0] == 0x7f.toByte() && h[1] == 'E'.code.toByte() && h[2] == 'L'.code.toByte() && h[3] == 'F'.code.toByte() &&
                h[4] == 2.toByte() && h[5] == 1.toByte() && (h[18].toInt() and 255) + ((h[19].toInt() and 255) shl 8) == machine
        }
    }.getOrDefault(false)

    private const val MAX_PLUGIN_ZIP_BYTES = 1024L * 1024L * 1024L
}
