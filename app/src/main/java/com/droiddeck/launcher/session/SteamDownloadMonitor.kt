package com.droiddeck.launcher.session

import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

internal class SteamDownloadMonitor(
    private val wallClock: () -> Long = System::currentTimeMillis,
) {
    private data class ManifestState(
        val bytesDownloaded: Long,
        val incomplete: Boolean,
    )

    private data class FileStamp(
        val fileKey: Any?,
        val size: Long,
        val lastModifiedTime: FileTime,
    )

    private data class CachedManifest(
        val stamp: FileStamp,
        val state: ManifestState,
        val cacheable: Boolean,
    )

    private data class CachedLibraryPaths(
        val stamp: FileStamp,
        val paths: List<String>,
        val cacheable: Boolean,
    )

    private var previous = emptyMap<String, ManifestState>()
    private val manifestCache = HashMap<String, CachedManifest>()
    private val libraryPathsCache = HashMap<String, CachedLibraryPaths>()
    private var lastProgressAt = 0L
    private var contentLogOffset = 0L
    private var contentLogFileKey: Any? = null
    private var contentLog: File? = null
    private val activeContentUpdates = mutableSetOf<String>()
    private var lastContentActivityAt = 0L
    private var lastReceivedBytes = -1L
    private var lastReceivedAt = 0L

    internal var manifestReads = 0
        private set
    internal var libraryVdfReads = 0
        private set
    internal var contentLogOpens = 0
        private set

    fun poll(runtimeRoot: File, now: Long = System.currentTimeMillis(), receivedBytes: Long = -1L, client: String? = null,
             mounts: Map<String, File> = emptyMap()): Boolean {
        val wallNow = wallClock()
        val files = manifestsCached(runtimeRoot, mounts, wallNow)
        val current = HashMap<String, ManifestState>(files.size * 2 + 1)
        for (file in files) {
            current[file.path] = readCached(file, wallNow)
        }
        manifestCache.keys.retainAll(current.keys)
        val progressed = current.any { (path, state) ->
            state.incomplete && state.bytesDownloaded > (previous[path]?.bytesDownloaded ?: state.bytesDownloaded)
        }
        if (progressed) lastProgressAt = now
        previous = current
        val manifestActive = progressed || lastProgressAt > 0L && now - lastProgressAt <= MANIFEST_PROGRESS_GRACE_MS &&
            current.values.any { it.incomplete }
        if (receiving(receivedBytes, now)) lastContentActivityAt = now
        return manifestActive || readContentActivity(runtimeRoot, now, client)
    }

    private fun receiving(receivedBytes: Long, now: Long): Boolean {
        val previousBytes = lastReceivedBytes
        val previousAt = lastReceivedAt
        lastReceivedBytes = receivedBytes
        lastReceivedAt = now
        if (receivedBytes < 0L || previousBytes < 0L || receivedBytes < previousBytes || now <= previousAt) return false
        return (receivedBytes - previousBytes) * 1000L / (now - previousAt) >= MIN_RECEIVE_BYTES_PER_SEC
    }

    fun reset() {
        previous = emptyMap()
        manifestCache.clear()
        libraryPathsCache.clear()
        lastProgressAt = 0L
        contentLogOffset = 0L
        contentLogFileKey = null
        contentLog = null
        activeContentUpdates.clear()
        lastContentActivityAt = 0L
        lastReceivedBytes = -1L
        lastReceivedAt = 0L
    }

    private fun manifestsCached(runtimeRoot: File, mounts: Map<String, File>, wallNow: Long): List<File> {
        val steamRoots = linkedSetOf<File>()
        val seenVdfs = HashSet<String>(STEAM_HOMES.size * 2)
        for (home in STEAM_HOMES) {
            val primary = File(runtimeRoot, home)
            steamRoots += primary
            val libraryFolders = File(primary, "steamapps/libraryfolders.vdf")
            seenVdfs += libraryFolders.path
            for (guest in readLibraryPathsCached(libraryFolders, wallNow)) {
                steamRoots += hostPath(runtimeRoot, guest, mounts)
            }
        }
        libraryPathsCache.keys.retainAll(seenVdfs)
        val out = ArrayList<File>()
        for (root in steamRoots) {
            File(root, "steamapps").listFiles { file ->
                file.isFile && file.name.startsWith("appmanifest_") && file.name.endsWith(".acf")
            }?.forEach { out.add(it) }
        }
        return out
    }

    private fun readLibraryPathsCached(file: File, wallNow: Long): List<String> {
        val stamp = readStamp(file) ?: run {
            libraryPathsCache.remove(file.path)
            return emptyList()
        }
        val cached = libraryPathsCache[file.path]
        if (cached != null && cached.cacheable && cached.stamp == stamp) return cached.paths
        libraryVdfReads++
        val text = runCatching { file.readText() }.getOrNull() ?: run {
            libraryPathsCache.remove(file.path)
            return emptyList()
        }
        val paths = PATH.findAll(text).map { it.groupValues[1] }.toList()
        libraryPathsCache[file.path] = CachedLibraryPaths(
            stamp = stamp,
            paths = paths,
            cacheable = wallNow - stamp.lastModifiedTime.toMillis() >= RACY_CLEAN_MS,
        )
        return paths
    }

    private fun readCached(file: File, wallNow: Long): ManifestState {
        val stamp = readStamp(file)
        if (stamp != null) {
            val cached = manifestCache[file.path]
            if (cached != null && cached.cacheable && cached.stamp == stamp) return cached.state
        }
        manifestReads++
        val text = runCatching { file.readText() }.getOrNull()
        if (text == null) {
            manifestCache.remove(file.path)
            return ManifestState(0L, true)
        }
        val state = parseManifest(text)
        if (stamp != null) {
            manifestCache[file.path] = CachedManifest(
                stamp = stamp,
                state = state,
                cacheable = !state.incomplete && wallNow - stamp.lastModifiedTime.toMillis() >= RACY_CLEAN_MS,
            )
        } else {
            manifestCache.remove(file.path)
        }
        return state
    }

    private fun readContentActivity(runtimeRoot: File, now: Long, client: String?): Boolean {
        val homes = client?.let { listOf(if (it == "x86_64") STEAM_HOMES[1] else STEAM_HOMES[0]) } ?: STEAM_HOMES
        val log = homes.map { File(runtimeRoot, "$it/logs/content_log.txt") }.maxByOrNull { it.lastModified() }!!
        val stamp = readStamp(log) ?: return false
        if (log != contentLog || stamp.fileKey != contentLogFileKey || stamp.size < contentLogOffset) {
            contentLog = log
            contentLogFileKey = stamp.fileKey
            contentLogOffset = 0L
            activeContentUpdates.clear()
            lastContentActivityAt = 0L
        }
        if (stamp.size > contentLogOffset) {
            contentLogOpens++
            runCatching {
                FileInputStream(log).use { input ->
                    input.channel.position(contentLogOffset)
                    val reader = input.bufferedReader(Charsets.ISO_8859_1)
                    while (true) {
                        val line = reader.readLine() ?: break
                        when {
                            "Client version:" in line -> {
                                activeContentUpdates.clear()
                                lastContentActivityAt = 0L
                            }
                            " update changed : " in line && CONTENT_UPDATE.find(line)?.let { match ->
                                val appId = match.groupValues[1]
                                val updateType = match.groupValues[2]
                                val state = match.groupValues[3]
                                val updateId = "$updateType:$appId"
                                if ("Running Update" in state && "Stopping" !in state) {
                                    activeContentUpdates += updateId
                                    lastContentActivityAt = now
                                } else {
                                    activeContentUpdates -= updateId
                                }
                                true
                            } == true -> Unit
                            "Current download rate: " in line &&
                                CURRENT_RATE.find(line)?.groupValues?.get(1)?.toDoubleOrNull()?.let { it > 0.0 } == true ->
                                lastContentActivityAt = now
                            "Downloading " in line && " chunks for depot " in line ->
                                lastContentActivityAt = now
                        }
                        if (activeContentUpdates.isNotEmpty()) lastContentActivityAt = now
                    }
                    contentLogOffset = input.channel.position()
                }
            }
        }
        return activeContentUpdates.isNotEmpty() && lastContentActivityAt > 0L &&
            now - lastContentActivityAt <= CONTENT_ACTIVITY_GRACE_MS
    }

    private fun parseManifest(text: String): ManifestState {
        val flags = value(text, "StateFlags")?.toLongOrNull() ?: 0L
        val downloaded = value(text, "BytesDownloaded")?.toLongOrNull() ?: 0L
        val total = value(text, "BytesToDownload")?.toLongOrNull() ?: 0L
        return ManifestState(downloaded, flags != 4L && (total <= 0L || downloaded < total))
    }

    companion object {
        fun clientInstallPending(runtimeRoot: File): Boolean {
            val home = File(runtimeRoot, "root")
            val steam = File(home, ".local/share/Steam")
            val stamped = File(steam, "package/droiddeck-installed").isFile ||
                File(steam, "package/bannerlator-installed").isFile
            return !(stamped && File(steam, "steamrtarm64/steam").isFile) || File(home, ".dd-steam-repair").exists()
        }

        internal fun manifests(runtimeRoot: File, mounts: Map<String, File>): List<File> {
            val steamRoots = linkedSetOf<File>()
            for (home in STEAM_HOMES) {
                val primary = File(runtimeRoot, home)
                steamRoots += primary
                val libraryFolders = File(primary, "steamapps/libraryfolders.vdf")
                runCatching {
                    PATH.findAll(libraryFolders.readText()).forEach { match ->
                        steamRoots += hostPath(runtimeRoot, match.groupValues[1], mounts)
                    }
                }
            }
            return steamRoots.flatMap { root ->
                File(root, "steamapps").listFiles { file ->
                    file.isFile && file.name.startsWith("appmanifest_") && file.name.endsWith(".acf")
                }.orEmpty().toList()
            }
        }

        private fun hostPath(runtimeRoot: File, guest: String, mounts: Map<String, File>): File {
            val path = guest.trimEnd('/')
            for ((mount, host) in mounts) {
                if (path == mount) return host
                if (path.startsWith("$mount/")) return File(host, path.removePrefix("$mount/"))
            }
            return File(runtimeRoot, path.removePrefix("/"))
        }

        private fun readStamp(file: File): FileStamp? = try {
            val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
            if (!attrs.isRegularFile) {
                null
            } else {
                FileStamp(
                    fileKey = attrs.fileKey(),
                    size = attrs.size(),
                    lastModifiedTime = attrs.lastModifiedTime(),
                )
            }
        } catch (_: Throwable) {
            null
        }

        internal fun value(text: String, key: String): String? {
            val keyLen = key.length
            val textLen = text.length
            var searchFrom = 0
            while (searchFrom < textLen) {
                val openQuote = text.indexOf('"', searchFrom)
                if (openQuote < 0 || openQuote + keyLen + 4 >= textLen) return null
                val closeKey = openQuote + 1 + keyLen
                if (text[closeKey] == '"' && text.regionMatches(openQuote + 1, key, 0, keyLen)) {
                    var i = closeKey + 1
                    while (i < textLen && isRegexSpace(text[i])) i++
                    if (i > closeKey + 1 && i < textLen && text[i] == '"') {
                        val valueStart = i + 1
                        val valueEnd = text.indexOf('"', valueStart)
                        return if (valueEnd >= 0) text.substring(valueStart, valueEnd) else null
                    }
                }
                searchFrom = openQuote + 1
            }
            return null
        }

        private fun isRegexSpace(c: Char): Boolean =
            c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000B' || c == '\u000C'

        private const val RACY_CLEAN_MS = 2_000L
        private const val MANIFEST_PROGRESS_GRACE_MS = 8_000L
        private const val CONTENT_ACTIVITY_GRACE_MS = 90_000L
        private const val MIN_RECEIVE_BYTES_PER_SEC = 64L * 1024L
        private val PATH = Regex("\"path\"\\s+\"([^\"]+)\"")
        internal val STEAM_HOMES = listOf("root/.local/share/Steam", "root/.droiddeck-x64/.local/share/Steam")
        internal val CONTENT_UPDATE = Regex("""AppID (\d+) (App|Workshop|Shader) update changed : (.*)""")
        private val CURRENT_RATE = Regex("""Current download rate: ([\d.]+) Mbps""")
    }
}
