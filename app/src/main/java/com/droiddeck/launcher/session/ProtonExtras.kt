package com.droiddeck.launcher.session

import com.droiddeck.launcher.core.Hashes
import com.droiddeck.launcher.R
import android.content.Context
import android.os.StatFs
import android.util.Log
import com.droiddeck.launcher.core.Downloader
import com.droiddeck.launcher.core.FileUtils
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.runtime.NativeGuest
import com.droiddeck.launcher.storage.SteamStorage
import com.droiddeck.launcher.stores.steam.SteamClient
import java.io.File
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

object ProtonExtras {
    private const val TAG = "ProtonExtras"
    internal const val REMOVED = ".droiddeck-proton-gone"
    private const val NEED_BYTES = 4L * 1024 * 1024 * 1024
    private const val RELEASE_PAGE_SIZE = 15
    private const val RELEASES = "https://api.github.com/repos/%s/releases?per_page=$RELEASE_PAGE_SIZE&page=%d"
    private const val RELEASE_PAGES = 5
    private const val RELEASE_TAG = "https://api.github.com/repos/%s/releases/tags/%s"
    const val CHECK_EVERY_MS = 60L * 60 * 1000
    @Volatile
    var installInProgress = false
        private set
    private val installLock = java.util.concurrent.locks.ReentrantLock()
    private val removeLock = java.util.concurrent.locks.ReentrantLock()
    @Volatile var prefetching = false
        private set
    @Volatile private var checkedArchive: Triple<String, Long, Long>? = null
    @Volatile private var checkedDigest: String? = null
    @Volatile private var prefetchedAsset: Pair<String, Asset>? = null

    private fun fingerprint(archive: File) = Triple(archive.path, archive.length(), archive.lastModified())
    @Volatile
    private var replacing = false

    class Tool(val id: String, val name: String, val prefix: String, val repo: String, val assetPattern: Regex,
               val prereleases: Boolean = false, val x86_64: Boolean = false, val label: Int = 0) {
        val arch: String get() = if (x86_64) "x86-64" else "ARM64"
    }

    internal data class Asset(val tag: String, val name: String, val url: String, val sha512: String?, val size: Long,
                             val sha256: String? = null, val releaseName: String = tag)
    internal data class ReleaseFetch(val releases: JSONArray, val complete: Boolean)

    const val OWN = "droiddeck"
    const val BIONIC = "bionic"
    const val ANTICHEAT = "anticheat"

    val tools = listOf(
        Tool("ge", "GE-Proton", "GE-Proton", "GloriousEggroll/proton-ge-custom", Regex("aarch64\\.tar\\.(gz|xz)$")),
        Tool("cachyos", "proton-cachyos", "proton-cachyos", "CachyOS/proton-cachyos", Regex("arm64\\.tar\\.(gz|xz)$")),
        Tool("droiddeck", "DroidDeck-Proton", "DroidDeck-Proton", "Droid-Deck/DroidDeck-Proton", Regex("^DroidDeck-Proton-.*aarch64\\.tar\\.(gz|xz)$")),
        Tool(ANTICHEAT, "DroidDeck-Proton x86-64", "DroidDeck-Proton", "Droid-Deck/DroidDeck-Proton", Regex("^DroidDeck-Proton-.*x86_64\\.tar\\.(gz|xz)$"), x86_64 = true, label = R.string.pextra_anticheat),
        // Bionic (Android libc) Proton started outside the Linux userland; test builds are prereleases. No-proot only.
        Tool(BIONIC, "DroidDeck-Bionic", "DroidDeck-Bionic", "Droid-Deck/DroidDeck-Proton", Regex("^DroidDeck-Bionic-.*aarch64\\.tar\\.(gz|xz)$"), prereleases = true),
    )

    /** The sources offered on this device: DroidDeck-Bionic only with Run without proot on. */
    fun offered(context: Context): List<Tool> = tools.filter { it.id != BIONIC || NativeGuest.enabled(context) }

    private fun home(context: Context) = File(LinuxRuntime.rootDir(context), "root")
    private fun requests(context: Context) = File(home(context), ".dd-proton-extra")
    private fun toolsDir(context: Context) = File(home(context), ".local/share/Steam/compatibilitytools.d")
    private fun releasesFile(context: Context) = File(context.filesDir, "proton-extras.json")
    private fun latestFile(context: Context) = File(context.filesDir, "proton-latest.json")

    fun installed(context: Context, tool: Tool): String? = installedIn(toolsDir(context), tool).lastOrNull()

    fun installedAll(context: Context, tool: Tool): List<String> = installedIn(toolsDir(context), tool)

    internal fun installedByApp(context: Context, tool: Tool): List<String> {
        val recorded = readJson(releasesFile(context))
        val dir = toolsDir(context)
        return installedIn(dir, tool).filter { recorded.has(it) && !java.nio.file.Files.isSymbolicLink(File(dir, it).toPath()) }
    }

    /** The newest ARM64 DroidDeck-Proton folder: steam-compatibility's pick for its own Proton. */
    fun newestOwn(context: Context): String? = installed(context, tools.first { it.id == OWN })

    /** Every installed ARM64 DroidDeck-Proton build folder. */
    fun ownBuildDirs(context: Context): List<File> =
        installedAll(context, tools.first { it.id == OWN }).map { File(toolsDir(context), it) }

    /** DroidDeck-Bionic counts only without proot: with proot its launches fall back to DroidDeck-Proton. */
    fun ownProtonInstalled(context: Context): Boolean =
        installedAll(context, tools.first { it.id == OWN }).isNotEmpty() ||
            NativeGuest.enabled(context) && installedAll(context, tools.first { it.id == BIONIC }).isNotEmpty()

    internal fun installedIn(dir: File, tool: Tool): List<String> =
        dir.listFiles()
            ?.filter { it.isDirectory && it.name.startsWith(tool.prefix) && x86_64Build(it) == tool.x86_64 && usable(it) }
            ?.map { it.name }
            ?.sortedWith { a, b -> compareVersions(a, b) }
            ?: emptyList()

    internal fun x86_64Build(dir: File): Boolean =
        File(dir, "files/lib/wine/x86_64-unix").isDirectory && !File(dir, "files/bin-arm64").isDirectory

    private fun usable(dir: File): Boolean {
        val manifest = runCatching { File(dir, "toolmanifest.vdf").readText() }.getOrNull() ?: return false
        val command = Regex("\\\"commandline\\\"\\s+\\\"/?([^\\\" ]+)").find(manifest)?.groupValues?.getOrNull(1) ?: return false
        val compat = runCatching { File(dir, "compatibilitytool.vdf").readText() }.getOrNull() ?: return false
        return Regex("\\\"from_oslist\\\"\\s+\\\"[^\\\"]*windows", RegexOption.IGNORE_CASE).containsMatchIn(compat) &&
            File(dir, command).isFile && File(dir, command).canExecute()
    }

    private val ARCH = Regex("(?i)aarch64|arm64|x86_64|x86-64|amd64")
    private val NUMBER = Regex("\\d+")

    internal fun versionKey(name: String): List<Long> =
        NUMBER.findAll(ARCH.replace(name, " ")).mapNotNull { it.value.toLongOrNull() }.toList()

    internal fun compareVersions(a: String, b: String): Int {
        val x = versionKey(a)
        val y = versionKey(b)
        for (i in 0 until minOf(x.size, y.size)) if (x[i] != y[i]) return x[i].compareTo(y[i])
        return if (x.size != y.size) x.size.compareTo(y.size) else a.compareTo(b)
    }

    internal fun updateFor(installed: List<String>, latest: String?): String? {
        if (latest == null || installed.isEmpty()) return null
        val newest = installed.maxWithOrNull { a, b -> compareVersions(a, b) } ?: return null
        val x = versionKey(latest)
        val y = versionKey(newest)
        for (i in 0 until minOf(x.size, y.size)) if (x[i] != y[i]) return if (x[i] > y[i]) latest else null
        return if (x.size > y.size) latest else null
    }

    fun installedTags(context: Context, tool: Tool): List<String> {
        val recorded = readJson(releasesFile(context))
        return installedAll(context, tool).map { recorded.optString(it).ifEmpty { it } }
    }

    fun update(context: Context, tool: Tool): String? = updateFor(installedTags(context, tool), cachedLatest(context, tool))

    fun missing(context: Context, tool: Tool): String? = missing(context, tool) { antiCheatRuntimeInstalled(context) }

    internal fun missing(context: Context, tool: Tool, antiCheat: () -> Boolean): String? = when {
        declined(context, tool.id) || installedAll(context, tool).isNotEmpty() -> null
        tool.id == OWN || tool.id == ANTICHEAT && (queued(context, tool) || antiCheat()) ->
            cachedLatest(context, tool) ?: lastKnown(context, tool)?.tag
        else -> null
    }

    private fun antiCheatRuntimeInstalled(context: Context): Boolean =
        antiCheatRuntimeIn(listOf("arm64", SteamClient.X86_64).flatMap { arch ->
            runCatching { SteamClient.libraries(context, arch).map { it.host } }.getOrDefault(emptyList())
        } + listOfNotNull(GameStorage.effective(context)?.let { File(it.path) }, GameStorage.x64CardLibrary(context)))

    internal fun antiCheatRuntimeIn(libraries: List<File>): Boolean = libraries.any { library ->
        ANTICHEAT_RUNTIMES.any { File(library, "steamapps/appmanifest_$it.acf").isFile }
    }

    private val ANTICHEAT_RUNTIMES = listOf(SteamStorage.EAC_RUNTIME, SteamStorage.BATTLEYE_RUNTIME)

    private fun choices(context: Context) = context.getSharedPreferences("proton-auto-updates", Context.MODE_PRIVATE)

    fun declined(context: Context, id: String = OWN): Boolean = choices(context).getBoolean("$id.declined", false)

    fun setDeclined(context: Context, declined: Boolean, id: String = OWN) {
        choices(context).edit().putBoolean("$id.declined", declined).apply()
    }

    fun cachedLatest(context: Context, tool: Tool): String? = synchronized(checkLock) {
        readJson(latestFile(context)).optJSONObject(tool.id)?.optString("tag")?.ifEmpty { null }
    }

    private val checkLock = Any()
    private const val RETRY_MS = 15L * 60 * 1000
    private const val USER_SETTINGS = "user_settings.py"
    private var lastAttempt = 0L
    private var discoverySeq = 0L
    private val lastDiscovery = HashMap<String, Long>()
    private val prefetchEpoch = HashMap<String, Long>()

    private fun nextDiscovery(): Long = synchronized(checkLock) { ++discoverySeq }

    fun checkLatest(context: Context, force: Boolean = false, now: Long = System.currentTimeMillis()): Boolean =
        checkLatest(context, force, now) { releases(it) }

    internal fun checkLatest(
        context: Context,
        force: Boolean = false,
        now: Long = System.currentTimeMillis(),
        fetch: (Tool) -> JSONArray?,
    ): Boolean {
        cleanRemoved(toolsDir(context))
        forgetDeleted(context)
        keepBionicCurrent(context)
        val file = latestFile(context)
        val due: List<Tool>
        synchronized(checkLock) {
            val cache = readJson(file)
            due = offered(context).filter { tool ->
                val at = cache.optJSONObject(tool.id)?.optLong("at", 0L) ?: 0L
                force || (now - at) !in 0 until CHECK_EVERY_MS
            }
            if (due.isEmpty() || !force && (now - lastAttempt) in 0 until RETRY_MS) return false
            lastAttempt = now
        }
        val fetched = due.map { tool ->
            val (seq, seenTag) = synchronized(checkLock) {
                ++discoverySeq to readJson(file).optJSONObject(tool.id)?.optString("tag")?.ifEmpty { null }
            }
            Triple(tool, seq to seenTag, fetch(tool))
        }
        synchronized(checkLock) {
            val cache = readJson(file)
            for ((tool, marker, array) in fetched) {
                if (array == null) continue
                val (seq, seenTag) = marker
                val picked = pickAsset(tool, array)
                val currentTag = cache.optJSONObject(tool.id)?.optString("tag")?.ifEmpty { null }
                val latestSeq = lastDiscovery[tool.id] ?: 0L
                if (seq > latestSeq && currentTag == seenTag) {
                    lastDiscovery[tool.id] = maxOf(latestSeq, seq)
                    updateLatest(cache, tool, array, now)
                    remember(context, tool, picked, seq)
                } else if (picked != null && recordLatest(cache, tool, picked.tag, now)) {
                    remember(context, tool, picked)
                } else {
                    val stored = remembered(readJson(assetsFile(context)), tool)
                    if (stored != picked || (prefetchedAsset?.first == tool.id && prefetchedAsset?.second != picked)) {
                        prefetchEpoch[tool.id] = ++discoverySeq
                        if (prefetchedAsset?.first == tool.id) clearPrefetch()
                    }
                }
            }
            runCatching { file.writeText(cache.toString()) }
        }
        return true
    }

    internal fun recordLatest(latest: JSONObject, tool: Tool, tag: String, now: Long): Boolean {
        val entry = latest.optJSONObject(tool.id)
        val known = entry?.optString("tag")
        if (!known.isNullOrEmpty() && compareVersions(tag, known) < 0) return false
        latest.put(tool.id, JSONObject().put("tag", tag).put("at", now))
        return true
    }

    internal fun record(context: Context, tool: Tool, dir: String?, tag: String) {
        runCatching {
            synchronized(checkLock) {
                val latest = readJson(latestFile(context))
                if (recordLatest(latest, tool, tag, System.currentTimeMillis())) {
                    lastDiscovery[tool.id] = ++discoverySeq
                    latestFile(context).writeText(latest.toString())
                }
            }
            if (dir != null) synchronized(releasesLock) {
                val releases = readJson(releasesFile(context))
                dropMissing(context, releases)
                releasesFile(context).writeText(releases.put(dir, tag).toString())
                publishBuilds(context)
            }
        }.onFailure { Log.w(TAG, "record ${tool.id} $tag", it) }
    }

    private val releasesLock = Any()

    private fun dropMissing(context: Context, releases: JSONObject): Boolean {
        val present = toolsDir(context).list()?.toSet() ?: return false
        val gone = releases.keys().asSequence().filter { it !in present }.toList()
        gone.forEach { releases.remove(it) }
        return gone.isNotEmpty()
    }

    private fun publishBuilds(context: Context) = synchronized(releasesLock) {
        if (toolsDir(context).list() != null) ProtonDefault.writeBuilds(context, tools.filter { it.id in REPLACED }.flatMap { installedByApp(context, it) })
    }

    internal fun forgetDeleted(context: Context) {
        runCatching {
            synchronized(releasesLock) {
                val file = releasesFile(context)
                val releases = if (file.exists()) JSONObject(file.readText()) else JSONObject()
                if (dropMissing(context, releases)) file.writeText(releases.toString())
                if (releases.length() > 0 || ProtonDefault.buildsPublished(context)) publishBuilds(context)
            }
        }.onFailure { Log.w(TAG, "forget deleted builds", it) }
    }

    private fun readJson(file: File): JSONObject =
        runCatching { JSONObject(FileUtils.readString(file) ?: "{}") }.getOrDefault(JSONObject())

    fun queued(context: Context, tool: Tool): Boolean =
        requestLines(context).any { it.trim() == tool.id || it.trim().startsWith(tool.id + " ") }

    fun dropDeclinedRequests(context: Context) {
        tools.filter { declined(context, it.id) && queued(context, it) }.forEach { unqueue(context, it) }
    }

    fun unqueue(context: Context, tool: Tool) {
        val lines = requestLines(context).filterNot { it.trim() == tool.id || it.trim().startsWith(tool.id + " ") }
        val file = requests(context)
        if (lines.isEmpty()) file.delete()
        else file.writeText(lines.joinToString("\n") + "\n")
    }

    fun remove(context: Context, tool: Tool, dir: String? = null) {
        val name = if (dir != null) dir.takeIf { it in installedAll(context, tool) } ?: return else installed(context, tool) ?: return
        deleteTool(context, name)
    }

    internal fun cleanRemoved(tools: File, cancelled: java.util.function.BooleanSupplier? = null) {
        if (SessionState.running || cancelled?.asBoolean == true) return
        if (!acquireProtonInstallLock(removeLock, cancelled)) return
        try {
            if (SessionState.running || cancelled?.asBoolean == true) return
            deleteTree(File(tools, REMOVED), cancelled)
        } finally {
            removeLock.unlock()
        }
    }

    private fun deleteTree(file: File, cancelled: java.util.function.BooleanSupplier?) {
        if (cancelled?.asBoolean == true) return
        val symlink = runCatching { java.nio.file.Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)
        if (!file.exists() && !symlink) return
        if (file.isDirectory && !symlink) {
            val children = file.listFiles()
            if (children != null) {
                for (child in children) {
                    if (cancelled?.asBoolean == true) return
                    deleteTree(child, cancelled)
                }
            }
            if (cancelled?.asBoolean == true) return
        }
        file.delete()
    }

    // Move the build out of compatibilitytools.d before deleting so an interrupted removal never leaves a half-deleted
    // tool registered. FileUtils.delete removes symlinks (such as dosdevices/z: -> /) without following them.
    internal fun deleteTool(context: Context, name: String, delete: (File) -> Unit = FileUtils::delete): Boolean {
        val tools = toolsDir(context)
        val dir = File(tools, name)
        removeLock.lock()
        return try {
            if (!dir.exists() && !java.nio.file.Files.isSymbolicLink(dir.toPath())) return true
            val trash = File(tools, REMOVED)
            if (java.nio.file.Files.isSymbolicLink(trash.toPath())) return false
            if (!trash.isDirectory && !trash.mkdirs()) return false
            val doomed = File(trash, name)
            if (doomed.exists() || java.nio.file.Files.isSymbolicLink(doomed.toPath())) {
                delete(doomed)
                if (doomed.exists() || java.nio.file.Files.isSymbolicLink(doomed.toPath())) return false
            }
            val detached = synchronized(SessionState.startLock) { !SessionState.running && dir.renameTo(doomed) }
            if (!detached) return false
            ComponentsManager.forgetProton(context, name)
            forgetDeleted(context)
            delete(doomed)
            if (trash.list()?.isEmpty() == true) trash.delete()
            true
        } finally {
            removeLock.unlock()
        }
    }

    fun removeOlder(context: Context, tool: Tool) {
        installedAll(context, tool).dropLast(1).forEach { deleteTool(context, it) }
    }

    // DroidDeck-Bionic: the default and the game picks name the installed build, also when they were left on one an
    // older app deleted without moving them.
    private fun keepBionicCurrent(context: Context) {
        if (SessionState.running) return
        val tool = tools.firstOrNull { it.id == BIONIC } ?: return
        val newest = installedAll(context, tool).lastOrNull() ?: return
        runCatching { ProtonDefault.keepBionicCurrent(context, tool.prefix, newest) }.onFailure { Log.w(TAG, "bionic default and picks", it) }
    }

    // A saved session's programs have their Proton build's files mapped by path and find them again when it is
    // thawed (as ComponentsManager.inUse): while one is saved, or a save is putting its slot in place, no build is
    // replaced or deleted automatically. The next tidy once the saves are gone removes the older builds.
    fun heldBySave(context: Context): Boolean = SessionState.savingSnapshot || SessionSnapshots.any(context)

    internal fun settleLatest(context: Context, tool: Tool, tag: String) {
        runCatching {
            synchronized(checkLock) {
                lastDiscovery[tool.id] = ++discoverySeq
                val latest = readJson(latestFile(context))
                latestFile(context).writeText(latest.put(tool.id, JSONObject().put("tag", tag).put("at", System.currentTimeMillis())).toString())
            }
        }.onFailure { Log.w(TAG, "latest ${tool.id}", it) }
    }

    internal fun installedAlready(context: Context, tool: Tool, tag: String): Boolean =
        versionKey(tag).let { wanted -> installedTags(context, tool).any { if (wanted.isEmpty()) it == tag else versionKey(it) == wanted } }

    private fun replaceOlder(context: Context, tool: Tool) {
        if (heldBySave(context)) return
        val all = installedByApp(context, tool)
        val newest = all.lastOrNull() ?: return
        val older = all.dropLast(1)
        if (older.isEmpty()) return
        replacing = true
        try {
            if (runCatching { publishBuilds(context) }
                    .onFailure { Log.w(TAG, "installed builds", it) }.isFailure) return
            for (old in older.asReversed()) {
                if (SessionState.running || heldBySave(context)) break
                if (runCatching { ComponentsManager.carryOver(context, old, newest) }.onFailure { Log.w(TAG, "components of $old", it) }.isFailure) continue
                if (!runCatching { ComponentUpdater.carryPicks(context, old, newest) }.onFailure { Log.w(TAG, "component picks of $old", it) }.getOrDefault(false)) continue
                if (runCatching { keepUserSettings(context, old, newest) }.onFailure { Log.w(TAG, "user settings of $old", it) }.isFailure) continue
                if (runCatching { ProtonDefault.moveGames(context, setOf(old), newest) }.onFailure { Log.w(TAG, "per-game picks of $old", it) }.isFailure) continue
                // the guest finds no default for a deleted build and falls back to DroidDeck-Proton
                if (runCatching { ProtonDefault.moveDefault(context, setOf(old), newest) }.onFailure { Log.w(TAG, "default pick of $old", it) }.isFailure) continue
                if (!deleteTool(context, old)) Log.w(TAG, "could not remove $old")
            }
        } finally {
            replacing = false
        }
    }

    private fun keepUserSettings(context: Context, old: String, newest: String) {
        val from = File(File(toolsDir(context), old), USER_SETTINGS)
        val to = File(File(toolsDir(context), newest), USER_SETTINGS)
        if (from.isFile && !to.exists()) from.copyTo(to)
    }

    // The families an install replaces the older builds of (installNow); an update made while a session was saved
    // leaves them for this.
    private val REPLACED = setOf(OWN, BIONIC, ANTICHEAT)

    /** The older builds an install left in place, which [tidy] removes. */
    fun untidy(context: Context): Set<String> =
        tools.filter { it.id in REPLACED }.flatMapTo(HashSet()) { installedByApp(context, it).dropLast(1) }

    fun tidy(context: Context) {
        cleanRemoved(toolsDir(context))
        for (tool in tools.filter { it.id in REPLACED }) replaceOlder(context, tool)
    }

    fun awaitReplacement(timeoutMs: Long) {
        val until = System.currentTimeMillis() + timeoutMs
        while (replacing && System.currentTimeMillis() < until) {
            try { Thread.sleep(50) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return }
        }
    }

    fun install(context: Context, tool: Tool, cancelled: java.util.function.BooleanSupplier? = null,
                startingSession: Boolean = false, onProgress: (String, Int) -> Unit): String? {
        if (!acquireProtonInstallLock(installLock, cancelled)) return context.getString(R.string.pextra_interrupted)
        var attempted = false
        try {
            return try {
                if (installInProgress || prefetching) return context.getString(R.string.pextra_busy)
                if (startingSession && installed(context, tool) != null) return null
                installInProgress = true
                attempted = true
                try { installNow(context, tool, cancelled, startingSession, onProgress) } finally { installInProgress = false }
            } finally {
                installLock.unlock()
            }
        } finally {
            // An in-game upscaler move to DroidDeck-Bionic may have waited for this install to end, failed or not.
            if (attempted && !startingSession) runCatching { UpscaleRunner.retryIfFree(context) }
        }
    }

    /** The last archive fetched was missing or not the published file, so fetching it again soon would not help. */
    @Volatile var archiveRejected = false
        private set

    private fun fetchArchive(context: Context, tool: Tool, asset: Asset, archive: File, onProgress: (String, Int) -> Unit,
                             cancelled: java.util.function.BooleanSupplier? = null): String? {
        val downloading = context.getString(R.string.pextra_downloading, tool.name, asset.tag)
        var percent = if (asset.size > 0) (Downloader.completedBytes(archive, asset.sha256) * 100 / asset.size).toInt().coerceIn(0, 100) else 0
        onProgress(downloading, percent)
        var downloaded = false
        for (attempt in 0 until 5) {
            downloaded = Downloader.downloadFile(asset.url, archive, true, asset.sha256, cancelled) { fraction ->
                if (fraction >= 0) percent = (fraction * 100f).toInt().coerceIn(0, 100)
                onProgress(downloading, if (fraction < 0) -1 else percent)
            }
            if (downloaded) break
            if (cancelled?.asBoolean == true) return context.getString(R.string.pextra_interrupted)
            archiveRejected = Downloader.lastRejected()
            if (archiveRejected) break
            if (attempt < 4) {
                onProgress(context.getString(R.string.pextra_retrying, attempt + 2, 5), percent)
                try { Thread.sleep(3_000) } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return context.getString(R.string.pextra_interrupted)
                }
            }
        }
        if (!downloaded) return context.getString(R.string.pextra_download_failed)
        return null
    }

    /** Whether an interrupted download of build [tag] is waiting to be resumed. */
    fun partlyDownloaded(context: Context, tool: Tool, tag: String): Boolean =
        lastKnown(context, tool)?.takeIf { it.tag == tag }
            ?.let { File(context.filesDir, "proton-downloads/${tool.id}-${it.name}.resume.properties").isFile } == true

    private fun assetsFile(context: Context) = File(context.filesDir, "proton-assets.json")

    /** The newest build, or the last one GitHub named when it does not answer, as when its hourly request limit is used up. */
    internal fun newestAsset(context: Context, tool: Tool, fetch: () -> JSONArray? = { releases(tool) }): Asset? =
        newestAssetWithEpoch(context, tool, fetch)?.first

    private fun newestAssetWithEpoch(
        context: Context,
        tool: Tool,
        fetch: () -> JSONArray? = { releases(tool) },
    ): Pair<Asset, Long?>? {
        val seq = nextDiscovery()
        val array = fetch() ?: return synchronized(checkLock) {
            lastKnown(context, tool)?.let { it to (prefetchEpoch[tool.id] ?: 0L) }
        }
        val picked = pickAsset(tool, array)
        val epoch = remember(context, tool, picked, seq)
        return picked?.let { it to epoch }
    }

    /** Never a build older than the one the last check settled on. */
    private fun lastKnown(context: Context, tool: Tool): Asset? = synchronized(checkLock) {
        val latest = cachedLatest(context, tool)
        remembered(readJson(assetsFile(context)), tool)?.takeIf { latest == null || compareVersions(it.tag, latest) >= 0 }
    }

    private fun remember(context: Context, tool: Tool, asset: Asset?, seq: Long? = null): Long? {
        synchronized(checkLock) {
            val latestSeq = lastDiscovery[tool.id] ?: 0L
            val stored = remembered(readJson(assetsFile(context)), tool)
            if (seq != null && seq < latestSeq) {
                if (stored != asset || (prefetchedAsset?.first == tool.id && prefetchedAsset?.second != asset)) {
                    prefetchEpoch[tool.id] = ++discoverySeq
                    if (prefetchedAsset?.first == tool.id) clearPrefetch()
                }
                return null
            }
            val nextSeq = seq ?: ++discoverySeq
            lastDiscovery[tool.id] = maxOf(latestSeq, nextSeq)
            val current = prefetchedAsset
            if (stored != asset || (current != null && current.first == tool.id && (asset == null || current.second != asset))) {
                prefetchEpoch[tool.id] = ++discoverySeq
                if (current != null && current.first == tool.id && (asset == null || current.second != asset)) {
                    clearPrefetch()
                }
            }
            val cache = readJson(assetsFile(context))
            if (asset == null) cache.remove(tool.id)
            else cache.put(tool.id, JSONObject()
                .put("tag", asset.tag).put("name", asset.name).put("url", asset.url).put("sha512", asset.sha512)
                .put("size", asset.size).put("sha256", asset.sha256).put("release", asset.releaseName))
            runCatching { com.droiddeck.launcher.runtime.LinuxNetworkLinkComponent.replace(assetsFile(context), cache.toString()) }
                .onFailure { Log.w(TAG, "remember ${tool.id}", it) }
            return prefetchEpoch[tool.id] ?: 0L
        }
    }

    private fun remembered(cache: JSONObject, tool: Tool): Asset? = cache.optJSONObject(tool.id)?.let { a ->
        fun text(key: String) = a.optString(key).ifEmpty { null }
        Asset(text("tag") ?: return null, text("name") ?: return null, text("url") ?: return null, text("sha512"),
            a.optLong("size"), text("sha256"), a.optString("release"))
    }

    /** Downloads the newest build of [tool] ahead of the runtime it installs into; [install] verifies and unpacks it later. */
    fun prefetch(context: Context, tool: Tool, onProgress: (String, Int) -> Unit): String? {
        installLock.lock()
        return try {
            if (installInProgress || prefetching) return context.getString(R.string.pextra_busy)
            prefetching = true
            try { prefetchNow(context, tool, onProgress) } finally { prefetching = false }
        } finally {
            installLock.unlock()
        }
    }

    internal fun removeSuperseded(downloads: File, tool: Tool, current: File) {
        downloads.listFiles().orEmpty().forEach { file ->
            val archive = file.name.removeSuffix(".tmp").removeSuffix(".resume.properties")
            val asset = archive.removePrefix("${tool.id}-")
            if (file.isFile && archive != current.name && asset != archive && tool.assetPattern.containsMatchIn(asset) &&
                asset.startsWith(tool.prefix) && asset.lastIndexOf(tool.prefix) == 0 &&
                compareVersions(archive, current.name) < 0) file.delete()
        }
    }

    private fun prefetchNow(context: Context, tool: Tool, onProgress: (String, Int) -> Unit): String? {
        archiveRejected = false
        val discovered = newestAssetWithEpoch(context, tool) ?: return context.getString(R.string.pextra_no_release, tool.name, tool.arch)
        val (asset, epoch) = discovered
        runCatching {
            synchronized(checkLock) {
                val latest = readJson(latestFile(context))
                if (recordLatest(latest, tool, asset.tag, System.currentTimeMillis())) latestFile(context).writeText(latest.toString())
            }
        }
        val downloads = File(context.filesDir, "proton-downloads").apply { mkdirs() }
        val archive = File(downloads, "${tool.id}-${asset.name}")
        removeSuperseded(downloads, tool, archive)
        if (asset.size > 0 && archive.length() > asset.size) archive.delete()
        val missing = (asset.size - Downloader.completedBytes(archive, asset.sha256)).coerceAtLeast(0L)
        if (StatFs(context.filesDir.path).availableBytes < NEED_BYTES + missing) return context.getString(R.string.pextra_no_space, tool.name)
        val problem = fetchArchive(context, tool, asset, archive, onProgress)
        if (problem == null && epoch != null) rememberPrefetch(tool.id, asset, archive, epoch) else clearPrefetch()
        return problem
    }

    internal fun rememberPrefetch(toolId: String, asset: Asset, archive: File, expectedEpoch: Long? = null) {
        synchronized(checkLock) {
            if (expectedEpoch != null && (prefetchEpoch[toolId] ?: 0L) != expectedEpoch) {
                if (prefetchedAsset?.first == toolId) clearPrefetch()
                return
            }
            val valid = asset.sha256 != null && asset.size > 0 && archive.length() == asset.size
            checkedArchive = if (valid) fingerprint(archive) else null
            checkedDigest = if (valid) asset.sha256 else null
            prefetchedAsset = toolId to asset
        }
    }

    internal fun clearPrefetch() {
        synchronized(checkLock) {
            prefetchedAsset = null
            checkedArchive = null
            checkedDigest = null
        }
    }

    internal fun usablePrefetch(
        context: Context,
        tool: Tool,
        downloads: File = File(context.filesDir, "proton-downloads"),
    ): Asset? = synchronized(checkLock) {
        val asset = prefetchedAsset?.takeIf { it.first == tool.id }?.second ?: return null
        val known = cachedLatest(context, tool)
        if (known != null && known != asset.tag) {
            clearPrefetch()
            return null
        }
        val file = assetsFile(context)
        val rememberedAsset = if (file.isFile) remembered(readJson(file), tool) else asset
        if (rememberedAsset != asset) {
            clearPrefetch()
            return null
        }
        val f = File(downloads, "${tool.id}-${asset.name}")
        if (asset.sha256 == null || asset.size <= 0 || checkedArchive != fingerprint(f) ||
            !checkedDigest.equals(asset.sha256, ignoreCase = true)) {
            return null
        }
        asset
    }

    private fun installNow(context: Context, tool: Tool, cancelled: java.util.function.BooleanSupplier?,
                           startingSession: Boolean, onProgress: (String, Int) -> Unit): String? {
        archiveRejected = false
        if (SessionState.running) return context.getString(R.string.pextra_stop_session)
        if (!LinuxRuntime.isInstalled(context)) return context.getString(R.string.user_apps_runtime_required)
        val tools = toolsDir(context)
        restoreBackups(tools)
        cleanRemoved(tools, cancelled)
        if (cancelled?.asBoolean == true) return context.getString(R.string.pextra_interrupted)

        val downloads = File(context.filesDir, "proton-downloads").apply { mkdirs() }
        val cachedPrefetch = usablePrefetch(context, tool, downloads)
        val asset = cachedPrefetch ?: newestAsset(context, tool) { releases(tool, cancelled) }
        if (cancelled?.asBoolean == true) return context.getString(R.string.pextra_interrupted)
        if (asset == null) return context.getString(R.string.pextra_no_release, tool.name, tool.arch)
        val archive = File(downloads, "${tool.id}-${asset.name}")
        removeSuperseded(downloads, tool, archive)
        if (installedAlready(context, tool, asset.tag)) {
            if (prefetchedAsset?.first == tool.id) {
                prefetchedAsset?.second?.let { prefetched ->
                    val prefetchedFile = File(downloads, "${tool.id}-${prefetched.name}")
                    if (checkedArchive == fingerprint(prefetchedFile)) {
                        checkedArchive = null
                        checkedDigest = null
                    }
                    prefetchedFile.delete()
                }
                prefetchedAsset = null
            }
            settleLatest(context, tool, asset.tag)
            return null
        }
        if (asset.size > 0 && archive.length() > asset.size) archive.delete()
        val missing = (asset.size - Downloader.completedBytes(archive, asset.sha256)).coerceAtLeast(0L)
        if (StatFs(LinuxRuntime.rootDir(context).path).availableBytes < NEED_BYTES + missing) {
            return context.getString(R.string.pextra_no_space, tool.name)
        }

        val checked = asset.sha256 != null && asset.size > 0 && checkedArchive == fingerprint(archive) &&
            checkedDigest.equals(asset.sha256, ignoreCase = true)
        if (!checked) fetchArchive(context, tool, asset, archive, onProgress, cancelled)?.let { return it }
        if (asset.size > 0 && archive.length() != asset.size) {
            if (archive.length() > asset.size) {
                archive.delete()
                return context.getString(R.string.pextra_too_big)
            }
            return context.getString(R.string.pextra_incomplete)
        }

        onProgress(context.getString(R.string.pextra_verifying), -1)
        val verified = when {
            checked -> true
            asset.sha256 != null -> asset.sha256.equals(Hashes.sha256(archive), ignoreCase = true)
            asset.sha512 != null -> {
                val expected = Downloader.downloadDirect(asset.sha512, cancelled)?.let { Regex("(?i)\\b[0-9a-f]{128}\\b").find(it)?.value }
                if (cancelled?.asBoolean == true) return context.getString(R.string.pextra_interrupted)
                if (expected == null) return context.getString(R.string.pextra_checksum_unreadable)
                expected.equals(Hashes.sha512(archive), ignoreCase = true)
            }
            else -> {
                archive.delete()
                return context.getString(R.string.pextra_no_checksum, tool.name, asset.tag)
            }
        }
        if (!verified) {
            archive.delete()
            return context.getString(R.string.pextra_checksum_mismatch)
        }

        // Stop can arrive during archive verification; keep the archive for retry.
        if (cancelled?.asBoolean == true) return context.getString(R.string.pextra_interrupted)
        if (SessionState.running) return context.getString(R.string.pextra_session_started)
        val installing = context.getString(R.string.pextra_installing, tool.name)
        onProgress(installing, -1)
        return try {
            val root = LinuxRuntime.rootDir(context)
            LinuxRuntime.writeAccounts(context)
            com.droiddeck.launcher.session.SessionFiles.stage(context, root)
            tools.mkdirs()
            val nativePlaced: PlacedProton? = runCatching {
                extractProtonArchive(archive, tools, cancelled) { pct -> onProgress(installing, pct) }
            }.onFailure {
                if (cancelled?.asBoolean != true) {
                    Log.w(TAG, "native Proton extraction failed for ${tool.id}; falling back to guest tar", it)
                }
            }.getOrNull()
            if (nativePlaced == null && cancelled?.asBoolean == true) return context.getString(R.string.pextra_interrupted)
            var placed: String? = nativePlaced?.dirName
            var status = 0
            if (nativePlaced != null) {
                val compatGuest = listOf(
                    "/usr/bin/env", "-i", "HOME=/root", "USER=root", "PATH=/usr/local/bin:/usr/bin:/bin",
                    "LANG=C.UTF-8", "XDG_DATA_HOME=/root/.local/share",
                    "/usr/local/bin/steam-compatibility", "/root/.local/share/Steam",
                )
                status = finalizeNativeInstall(tools, nativePlaced) {
                    val child = guestProcess(context, compatGuest).start()
                    child.inputStream.bufferedReader().useLines { lines -> lines.forEach { Log.i(TAG, it) } }
                    child.waitFor()
                }
            } else {
                val guest = listOf(
                    "/usr/bin/env", "-i", "HOME=/root", "USER=root", "PATH=/usr/local/bin:/usr/bin:/bin",
                    "LANG=C.UTF-8", "XDG_DATA_HOME=/root/.local/share",
                    "/usr/local/bin/droiddeck-proton-extra", "/root/.local/share/Steam", archive.absolutePath,
                )
                val process = guestProcess(context, guest)
                val child = process.start()
                child.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        Log.i(TAG, line)
                        line.substringAfter("droiddeck-proton-extra: installed ", "").takeIf { it.isNotEmpty() }?.let { placed = it }
                        if (line.contains("unpacking", ignoreCase = true) || line.contains("adopted", ignoreCase = true)) {
                            onProgress(installing, -1)
                        }
                    }
                }
                status = child.waitFor()
                if (status == 0) placed?.let { discardBackupFor(tools, it) }
            }
            if (status != 0) context.getString(R.string.pextra_install_failed, tool.name, status)
            else {
                archive.delete()
                if (prefetchedAsset?.first == tool.id) prefetchedAsset = null
                unqueue(context, tool)
                record(context, tool, placed, asset.tag)
                if (tool.id in REPLACED) replaceOlder(context, tool)
                if (tool.id == OWN) ProtonOnCard.follow(context)
                // SessionService fetches these in the background once startup reaches the service.
                // The optional network fetch should not hold the startup worker or its install lock.
                if (!startingSession && EsyncPacks.enabled(context)) EsyncPacks.fetchInBackground(context, root)
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "install ${tool.id}", e)
            e.message ?: context.getString(R.string.pextra_could_not_install, tool.name)
        }
    }

    private fun safeTarPath(basePath: java.nio.file.Path, raw: String): java.nio.file.Path? {
        var clean = raw
        while (clean.startsWith("/")) clean = clean.substring(1)
        if (clean.isEmpty()) return null
        val resolved = basePath.resolve(clean).normalize()
        return if (resolved.startsWith(basePath) && resolved != basePath) resolved else null
    }

    internal data class PlacedProton(val dirName: String, val backup: File?)

    private fun deleteTreeWritable(file: File) {
        val path = file.toPath()
        if (!java.nio.file.Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
        if (java.nio.file.Files.isDirectory(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            file.setReadable(true, true)
            file.setWritable(true, true)
            file.setExecutable(true, true)
            file.listFiles()?.forEach(::deleteTreeWritable)
        }
        java.nio.file.Files.deleteIfExists(path)
    }

    private fun discardBackup(backup: File) {
        val path = backup.toPath()
        if (!java.nio.file.Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
        val backupsDir = backup.parentFile
        val staging = backupsDir?.parentFile
        val trashDir = staging?.let { File(it, "discard").apply { mkdirs() } }
        val trash = trashDir?.let { File(it, "${backup.name}-${System.nanoTime()}") }
        val target = if (trash != null && backup.renameTo(trash)) trash else backup
        deleteTreeWritable(target)
        if (trashDir?.listFiles()?.isEmpty() == true) trashDir.delete()
        if (backupsDir?.listFiles()?.isEmpty() == true) backupsDir.delete()
    }

    internal fun restoreBackups(toolsDir: File) {
        val staging = File(toolsDir, ".droiddeck-download")
        deleteTreeWritable(File(staging, "discard"))
        val pendingDir = File(staging, "pending")
        pendingDir.listFiles()?.forEach { marker ->
            detachAndDelete(toolsDir, File(toolsDir, marker.name))
            marker.delete()
        }
        if (pendingDir.listFiles()?.isEmpty() == true) pendingDir.delete()
        val backupsDir = File(staging, "replaced")
        backupsDir.listFiles()?.forEach { backup ->
            val target = File(toolsDir, backup.name)
            deleteTreeWritable(target)
            if (!target.exists() && !java.nio.file.Files.isSymbolicLink(target.toPath())) {
                backup.renameTo(target)
            }
        }
        if (backupsDir.listFiles()?.isEmpty() == true) backupsDir.delete()
    }

    private fun clearPendingMarker(toolsDir: File, dirName: String) {
        val pendingDir = File(File(toolsDir, ".droiddeck-download"), "pending")
        File(pendingDir, dirName).delete()
        if (pendingDir.listFiles()?.isEmpty() == true) pendingDir.delete()
    }

    internal fun discardBackupFor(toolsDir: File, dirName: String) {
        clearPendingMarker(toolsDir, dirName)
        val backupsDir = File(File(toolsDir, ".droiddeck-download"), "replaced")
        discardBackup(File(backupsDir, dirName))
    }

    internal fun discardPlacedBackup(toolsDir: File, placed: PlacedProton) {
        clearPendingMarker(toolsDir, placed.dirName)
        placed.backup?.let(::discardBackup)
    }

    internal fun discardPlacedBackup(placed: PlacedProton) {
        placed.backup?.let(::discardBackup)
    }

    private fun detachAndDelete(toolsDir: File, target: File) {
        val path = target.toPath()
        if (!java.nio.file.Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
        val trashDir = File(File(toolsDir, ".droiddeck-download"), "discard").apply { mkdirs() }
        val trash = File(trashDir, "${target.name}-${System.nanoTime()}")
        val doomed = if (target.renameTo(trash)) trash else target
        deleteTreeWritable(doomed)
        if (trashDir.listFiles()?.isEmpty() == true) trashDir.delete()
    }

    internal fun restorePlacedBackup(toolsDir: File, placed: PlacedProton) {
        val finalDir = File(toolsDir, placed.dirName)
        val backup = placed.backup
        if (backup == null) {
            detachAndDelete(toolsDir, finalDir)
            clearPendingMarker(toolsDir, placed.dirName)
            return
        }
        if (!backup.exists() && !java.nio.file.Files.isSymbolicLink(backup.toPath())) return
        detachAndDelete(toolsDir, finalDir)
        if (!finalDir.exists() && !java.nio.file.Files.isSymbolicLink(finalDir.toPath())) {
            if (!backup.renameTo(finalDir)) {
                Log.w(TAG, "could not restore previous Proton backup at ${backup.path} to ${finalDir.path}")
            } else if (backup.parentFile?.listFiles()?.isEmpty() == true) {
                backup.parentFile?.delete()
            }
        }
    }

    internal fun finalizeNativeInstall(toolsDir: File, placed: PlacedProton, runCompat: () -> Int): Int {
        val compatStatus = try {
            runCompat()
        } catch (e: Exception) {
            restorePlacedBackup(toolsDir, placed)
            throw e
        }
        val status = if (compatStatus == 126 || compatStatus == 127) compatStatus else 0
        if (status != 0) {
            restorePlacedBackup(toolsDir, placed)
        } else {
            discardPlacedBackup(toolsDir, placed)
        }
        return status
    }

    private fun linkOrCopy(link: java.nio.file.Path, target: java.nio.file.Path) {
        if (link == target) {
            if (java.nio.file.Files.exists(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
            throw java.nio.file.NoSuchFileException(target.toString())
        }
        runCatching { java.nio.file.Files.deleteIfExists(link) }
        try {
            java.nio.file.Files.createLink(link, target)
        } catch (e: Exception) {
            when {
                java.nio.file.Files.isSymbolicLink(target) ->
                    java.nio.file.Files.createSymbolicLink(link, java.nio.file.Files.readSymbolicLink(target))
                java.nio.file.Files.isRegularFile(target, java.nio.file.LinkOption.NOFOLLOW_LINKS) -> {
                    java.nio.file.Files.copy(target, link, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                    val src = target.toFile()
                    val dst = link.toFile()
                    val mtime = src.lastModified()
                    if (mtime >= 0L) dst.setLastModified(mtime)
                    runCatching {
                        java.nio.file.Files.setPosixFilePermissions(link, java.nio.file.Files.getPosixFilePermissions(target))
                    }.onFailure {
                        if (src.canExecute()) dst.setExecutable(true, false)
                    }
                }
                else -> throw e
            }
        }
    }

    internal fun extractProtonArchive(
        archive: File,
        toolsDir: File,
        cancelled: java.util.function.BooleanSupplier? = null,
        onProgress: (Int) -> Unit = {},
    ): PlacedProton {
        val staging = File(toolsDir, ".droiddeck-download")
        val unpacked = File(staging, "unpacked")
        val backupsDir = File(staging, "replaced")
        deleteTreeWritable(unpacked)
        if (!unpacked.mkdirs() && !unpacked.isDirectory) throw java.io.IOException("could not create $unpacked")
        val basePath = unpacked.canonicalFile.toPath()
        val archiveLen = archive.length().coerceAtLeast(1L)
        var lastPct = -1
        val links = LinkedHashMap<File, String>()
        val deferredHardLinks = LinkedHashMap<File, java.nio.file.Path>()
        val dirMtimes = LinkedHashMap<File, Long>()
        val dirModes = LinkedHashMap<File, Int>()
        fun ensureParents(dir: File?) {
            if (dir == null) return
            val chain = ArrayList<File>()
            var cur: File? = dir
            while (cur != null && !cur.exists()) {
                chain += cur
                cur = cur.parentFile
            }
            dir.mkdirs()
            for (created in chain) {
                val p = created.toPath().toAbsolutePath().normalize()
                if (p.startsWith(basePath) && p != basePath && created !in dirModes) {
                    dirModes[created] = 0x1ED
                }
            }
        }
        try {
            val counting = object : java.io.FilterInputStream(java.io.BufferedInputStream(java.io.FileInputStream(archive), 1 shl 18)) {
                var readBytes = 0L
                override fun read(): Int = super.read().also { if (it >= 0) advance(1) }
                override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) advance(it.toLong()) }
                private fun advance(n: Long) {
                    readBytes += n
                    val pct = ((readBytes * 95L) / archiveLen).toInt().coerceIn(0, 95)
                    if (pct > lastPct) {
                        lastPct = pct
                        onProgress(pct)
                    }
                }
            }
            counting.use { stream ->
                val decompressed: java.io.InputStream = when {
                    archive.name.endsWith(".tar.gz", ignoreCase = true) || archive.name.endsWith(".tgz", ignoreCase = true) ->
                        java.util.zip.GZIPInputStream(stream, 1 shl 18)
                    archive.name.endsWith(".tar.xz", ignoreCase = true) ->
                        org.apache.commons.compress.compressors.xz.XZCompressorInputStream(stream, true)
                    archive.name.endsWith(".tar.zst", ignoreCase = true) ->
                        org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream(stream)
                    else -> throw java.io.IOException("unsupported Proton archive format: ${archive.name}")
                }
                val buf = ByteArray(1 shl 16)
                org.apache.commons.compress.archivers.tar.TarArchiveInputStream(decompressed).use { tar ->
                    while (true) {
                        if (cancelled?.asBoolean == true) throw InterruptedException("cancelled")
                        val entry = tar.nextEntry ?: break
                        val resolved = safeTarPath(basePath, entry.name) ?: continue
                        val file = resolved.toFile()
                        if (entry.isDirectory) {
                            links.remove(file)
                            deferredHardLinks.remove(file)
                            ensureParents(file)
                            dirMtimes[file] = entry.modTime.time
                            dirModes[file] = if ((entry.mode and 0x1FF) != 0) entry.mode else 0x1ED
                            continue
                        }
                        ensureParents(file.parentFile)
                        when {
                            entry.isSymbolicLink -> {
                                links.remove(file)
                                deferredHardLinks.remove(file)
                                links[file] = entry.linkName
                            }
                            entry.isLink -> {
                                val targetPath = safeTarPath(basePath, entry.linkName) ?: continue
                                if (resolved == targetPath && (file in links || file in deferredHardLinks ||
                                        java.nio.file.Files.exists(targetPath, java.nio.file.LinkOption.NOFOLLOW_LINKS))) {
                                    continue
                                }
                                links.remove(file)
                                deferredHardLinks.remove(file)
                                val targetFile = targetPath.toFile()
                                if (targetFile in links || targetFile in deferredHardLinks ||
                                    !java.nio.file.Files.exists(targetPath, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                                    deferredHardLinks[file] = targetPath
                                } else {
                                    linkOrCopy(resolved, targetPath)
                                }
                            }
                            entry.isFile -> {
                                links.remove(file)
                                deferredHardLinks.remove(file)
                                java.nio.file.Files.deleteIfExists(resolved)
                                java.io.FileOutputStream(file).use { out ->
                                    while (true) {
                                        val n = tar.read(buf)
                                        if (n < 0) break
                                        out.write(buf, 0, n)
                                    }
                                }
                                val mtime = entry.modTime.time
                                if (mtime >= 0L) file.setLastModified(mtime)
                                ExperimentalProtons.applyMode(file, entry.mode)
                            }
                        }
                    }
                }
            }
            for ((file, target) in links) {
                if (cancelled?.asBoolean == true) throw InterruptedException("cancelled")
                val parent = file.parentFile ?: continue
                val canonicalParent = runCatching { parent.canonicalFile.toPath() }.getOrNull() ?: continue
                if (!canonicalParent.startsWith(basePath)) {
                    Log.w(TAG, "skipping symlink outside staging: $file")
                    continue
                }
                val p = file.toPath()
                runCatching { java.nio.file.Files.deleteIfExists(p) }
                java.nio.file.Files.createSymbolicLink(p, java.nio.file.Paths.get(target))
            }
            var pendingHardLinks: List<Map.Entry<File, java.nio.file.Path>> = deferredHardLinks.entries.toList()
            while (pendingHardLinks.isNotEmpty()) {
                val remaining = pendingHardLinks.mapTo(HashSet()) { it.key }
                val next = mutableListOf<Map.Entry<File, java.nio.file.Path>>()
                var progressed = false
                for (item in pendingHardLinks) {
                    if (cancelled?.asBoolean == true) throw InterruptedException("cancelled")
                    val (file, targetPath) = item
                    val targetFile = targetPath.toFile()
                    if (targetFile in remaining && targetFile != file) {
                        next += item
                        continue
                    }
                    val parent = file.parentFile
                    val canonicalParent = parent?.let { runCatching { it.canonicalFile.toPath() }.getOrNull() }
                    if (canonicalParent == null || !canonicalParent.startsWith(basePath)) {
                        Log.w(TAG, "skipping hardlink outside staging: $file")
                        progressed = true
                        continue
                    }
                    val targetParent = targetPath.parent?.toFile()
                    val canonicalTargetParent = targetParent?.let { runCatching { it.canonicalFile.toPath() }.getOrNull() }
                    if (canonicalTargetParent == null || !canonicalTargetParent.startsWith(basePath)) {
                        Log.w(TAG, "skipping hardlink target outside staging: $targetPath")
                        progressed = true
                        continue
                    }
                    if (!java.nio.file.Files.isSymbolicLink(targetPath)) {
                        val canonicalTarget = runCatching { targetPath.toFile().canonicalFile.toPath() }.getOrNull()
                        if (canonicalTarget == null || !canonicalTarget.startsWith(basePath)) {
                            Log.w(TAG, "skipping hardlink target outside staging: $targetPath")
                            progressed = true
                            continue
                        }
                    }
                    linkOrCopy(file.toPath(), targetPath)
                    progressed = true
                }
                if (!progressed && next.isNotEmpty()) {
                    throw java.io.IOException("cyclic hardlink in ${archive.name}: ${next.first().key}")
                }
                pendingHardLinks = next
            }
            val dirs = (dirMtimes.keys + dirModes.keys).sortedByDescending { it.path.length }
            for (dir in dirs) {
                if (!java.nio.file.Files.isSymbolicLink(dir.toPath()) && dir.isDirectory) {
                    val canonical = runCatching { dir.canonicalFile.toPath() }.getOrNull()
                    if (canonical != null && canonical.startsWith(basePath)) {
                        val mtime = dirMtimes[dir]
                        if (mtime != null && mtime >= 0L) dir.setLastModified(mtime)
                        val mode = dirModes[dir]
                        if (mode != null) ExperimentalProtons.applyMode(dir, mode)
                    }
                }
            }
            if (cancelled?.asBoolean == true) throw InterruptedException("cancelled")
            val entries = unpacked.listFiles().orEmpty().filter { !it.name.startsWith(".") }.sortedBy { it.name }
            val tree = entries.firstOrNull { !java.nio.file.Files.isSymbolicLink(it.toPath()) && it.isDirectory && File(it, "toolmanifest.vdf").isFile }
                ?: entries.singleOrNull()?.takeIf { !java.nio.file.Files.isSymbolicLink(it.toPath()) && it.isDirectory }
                ?: throw java.io.IOException("no Proton tree in ${archive.name}")
            val finalDir = File(toolsDir, tree.name)
            val backup = File(backupsDir, finalDir.name)
            var backedUp = false
            var pendingMarker: File? = null
            if (finalDir.exists() || java.nio.file.Files.isSymbolicLink(finalDir.toPath())) {
                backupsDir.mkdirs()
                deleteTreeWritable(backup)
                backedUp = finalDir.renameTo(backup)
                if (!backedUp) throw java.io.IOException("could not back up ${finalDir.name}")
            } else {
                val pendingDir = File(staging, "pending").apply { mkdirs() }
                pendingMarker = File(pendingDir, finalDir.name).apply { writeText("1") }
            }
            try {
                if (!tree.renameTo(finalDir)) {
                    java.nio.file.Files.move(tree.toPath(), finalDir.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                }
            } catch (e: Exception) {
                pendingMarker?.delete()
                if (backedUp && !finalDir.exists() && !backup.renameTo(finalDir)) {
                    Log.w(TAG, "could not restore previous Proton backup at ${backup.path} to ${finalDir.path}")
                }
                throw e
            }
            onProgress(100)
            return PlacedProton(finalDir.name, backup.takeIf { backedUp })
        } finally {
            deleteTreeWritable(unpacked)
        }
    }

    internal fun guestProcess(context: Context, guest: List<String>): ProcessBuilder {
        val root = LinuxRuntime.rootDir(context)
        val runtimeDir = File(context.filesDir, ".proton-install-rt").apply { mkdirs() }
        return if (com.droiddeck.launcher.runtime.NativeGuest.enabled(context)) {
            com.droiddeck.launcher.runtime.NativeGuest.processBuilder(context, root,
                LinuxRuntime.binds(context, null, runtimeDir, null, null), guest).redirectErrorStream(true)
        } else {
            ProcessBuilder(LinuxRuntime.command(context, null, runtimeDir, null, guest))
                .directory(root)
                .redirectErrorStream(true)
                .also { builder ->
                    val hostEnv = builder.environment()
                    hostEnv["PROOT_LOADER"] = LinuxRuntime.prootLoader(context).path
                    hostEnv["PROOT_TMP_DIR"] = LinuxRuntime.prootTempDir(context).path
                    LinuxRuntime.prootLibraryPath(context).takeIf { it.isNotEmpty() }?.let { hostEnv["LD_LIBRARY_PATH"] = it }
                }
        }
    }

    internal fun releases(tool: Tool, cancelled: java.util.function.BooleanSupplier? = null): JSONArray? = releases(tool) { page ->
        Downloader.downloadString(RELEASES.format(Locale.ROOT, tool.repo, page), cancelled)?.let { body ->
            try {
                JSONArray(body)
            } catch (e: Exception) {
                Log.w(TAG, "release metadata for ${tool.id}", e)
                null
            }
        }
    }

    internal fun releases(tool: Tool, fetch: (Int) -> JSONArray?): JSONArray? {
        return releasesResult(tool, fetch, stopAtStable = true)?.releases
    }

    internal fun releasesForRemoval(tool: Tool, fetch: (Int) -> JSONArray? = { page ->
        Downloader.downloadString(RELEASES.format(Locale.ROOT, tool.repo, page))?.let { body ->
            runCatching { JSONArray(body) }.getOrNull()
        }
    }): ReleaseFetch? = releasesResult(tool, fetch, stopAtStable = false)

    internal fun releaseGone(tool: Tool, tag: String): Boolean =
        Downloader.gone(RELEASE_TAG.format(Locale.ROOT, tool.repo, java.net.URLEncoder.encode(tag, "UTF-8").replace("+", "%20"))) == true

    private fun releasesResult(tool: Tool, fetch: (Int) -> JSONArray?, stopAtStable: Boolean): ReleaseFetch? {
        val all = fetch(1) ?: return null
        var page = 1
        var last = all.length()
        var complete = last < RELEASE_PAGE_SIZE
        while (!complete && page < RELEASE_PAGES && (!stopAtStable || pickAsset(tool, all) == null)) {
            val next = fetch(++page) ?: return null
            for (i in 0 until next.length()) all.put(next.opt(i))
            last = next.length()
            complete = last < RELEASE_PAGE_SIZE
        }
        return ReleaseFetch(all, complete)
    }

    internal fun assets(tool: Tool, array: JSONArray, prerelease: Boolean): List<Asset> {
        val releases = (0 until array.length()).mapNotNull { array.optJSONObject(it) }.filter { !it.optBoolean("draft", false) }
        val stableAt = releases.filter { !it.optBoolean("prerelease", false) }.maxOfOrNull { it.optString("published_at") }.orEmpty()
        return releases
            .filter { it.optBoolean("prerelease", false) == prerelease && (!prerelease || it.optString("published_at") > stableAt) }
            .mapNotNull { assetOf(tool, it, experimental = prerelease) }
    }

    internal fun pickAsset(tool: Tool, array: JSONArray): Asset? {
        val candidates = (0 until array.length()).asSequence()
            .mapNotNull { array.optJSONObject(it) }
            .filter { !it.optBoolean("draft", false) && (tool.prereleases || !it.optBoolean("prerelease", false)) }
        return candidates.firstNotNullOfOrNull { assetOf(tool, it) }
    }

    internal fun updateLatest(cache: JSONObject, tool: Tool, array: JSONArray?, now: Long) {
        if (array == null) return
        val tag = pickAsset(tool, array)?.tag
        if (tag == null) {
            return
        }
        cache.put(tool.id, JSONObject().put("tag", tag).put("at", now))
    }

    internal fun assetOf(tool: Tool, release: JSONObject, requireChecksum: Boolean = false, experimental: Boolean = false): Asset? = try {
        val assets = release.optJSONArray("assets")
        val entries = assets?.let { list -> (0 until list.length()).mapNotNull { list.optJSONObject(it) } }.orEmpty()
        entries.sortedBy { it.optString("name") }.filter {
            val name = it.optString("name")
            if (experimental && tool.id == OWN) name.startsWith(release.optString("tag_name")) && ExperimentalProtons.TARBALL.containsMatchIn(name) && !ExperimentalProtons.FOREIGN_ARCH.containsMatchIn(name) else tool.assetPattern.containsMatchIn(name)
        }.mapNotNull { archive ->
            val name = archive.optString("name")
            val stem = name.substringBefore(".tar")
            val checksum = entries.firstOrNull {
                it.optString("name").startsWith(stem) && it.optString("name").contains("sha512", ignoreCase = true)
            }?.optString("browser_download_url")?.takeIf { it.startsWith("http") }
            archive.optString("browser_download_url").takeIf { it.startsWith("http") }?.let { url ->
                Asset(release.optString("tag_name"), name, url, checksum, archive.optLong("size", 0L), Hashes.githubSha256(archive.optString("digest")), release.optString("name").ifEmpty { release.optString("tag_name") })
            }
        }.let { found -> if (requireChecksum) found.firstOrNull { it.sha256 != null || it.sha512 != null } else found.firstOrNull() }
    } catch (e: Exception) {
        Log.w(TAG, "release metadata for ${tool.id}", e)
        null
    }

    private fun requestLines(context: Context): List<String> =
        FileUtils.readString(requests(context))?.lines()?.filter { it.isNotBlank() } ?: emptyList()
}
