package com.droiddeck.launcher.session

import com.droiddeck.launcher.core.Hashes
import com.droiddeck.launcher.R
import android.content.Context
import android.os.StatFs
import android.util.Log
import com.droiddeck.launcher.core.Downloader
import com.droiddeck.launcher.core.FileUtils
import com.droiddeck.launcher.artifact.GitHubArtifacts
import com.droiddeck.launcher.artifact.RepositorySources
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.runtime.NativeGuest
import com.droiddeck.launcher.storage.SteamStorage
import com.droiddeck.launcher.stores.steam.SteamClient
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.util.Locale
import java.util.function.BooleanSupplier
import org.json.JSONArray
import org.json.JSONObject

object ProtonExtras {
    private const val TAG = "ProtonExtras"
    internal const val REMOVED = ".droiddeck-proton-gone"
    private const val NEED_BYTES = 4L * 1024 * 1024 * 1024
    const val SOURCE_SCOPE = "proton"
    private const val RELEASE_PAGE_SIZE = 15
    private const val RELEASES = "https://api.github.com/repos/%s/releases?per_page=$RELEASE_PAGE_SIZE&page=%d"
    private const val RELEASE_PAGES = 5
    private const val RELEASE_TAG = "https://api.github.com/repos/%s/releases/tags/%s"
    const val CHECK_EVERY_MS = 60L * 60 * 1000
    private const val SOURCE_CHECKS = "_sources"
    @Volatile
    var installInProgress = false
        private set
    private val installLock = java.util.concurrent.locks.ReentrantLock()
    private val removeLock = java.util.concurrent.locks.ReentrantLock()
    @Volatile var prefetching = false
        private set
    @Volatile private var checkedArchive: Triple<String, Long, Long>? = null
    @Volatile private var checkedDigest: String? = null

    private fun fingerprint(archive: File) = Triple(archive.path, archive.length(), archive.lastModified())
    @Volatile
    private var replacing = false

    data class Tool(
        val id: String, val name: String, val prefix: String, val repo: String, val assetPattern: Regex,
        val sourceId: String = "", val baseId: String = id,
        val prereleases: Boolean = false, val x86_64: Boolean = false, val label: Int = 0,
    ) {
        val arch: String get() = if (x86_64) "x86-64" else "ARM64"
    }

    internal data class Asset(val tag: String, val name: String, val url: String, val sha512: String?, val size: Long,
                             val sha256: String? = null, val sourceId: String = "", val repository: String = "",
                             val repositoryId: Long = 0, val releaseId: Long = 0, val assetId: Long = 0,
                             val toolName: String = "", val toolPrefix: String = "", val releaseName: String = tag)
    internal data class ReleaseFetch(val releases: JSONArray, val complete: Boolean)

    const val OWN = "droiddeck"
    const val BIONIC = "bionic"
    const val ANTICHEAT = "anticheat"

    val tools = listOf(
        Tool("ge", "GE-Proton", "GE-Proton", "gloriouseggroll/proton-ge-custom", Regex("aarch64\\.tar\\.(gz|xz)$")),
        Tool("cachyos", "proton-cachyos", "proton-cachyos", "cachyos/proton-cachyos", Regex("arm64\\.tar\\.(gz|xz)$")),
        Tool("droiddeck", "DroidDeck-Proton", "DroidDeck-Proton", "droid-deck/droiddeck-proton", Regex("^DroidDeck-Proton-.*aarch64\\.tar\\.(gz|xz)$")),
        Tool(ANTICHEAT, "DroidDeck-Proton x86-64", "DroidDeck-Proton", "droid-deck/droiddeck-proton", Regex("^DroidDeck-Proton-.*x86_64\\.tar\\.(gz|xz)$"), x86_64 = true, label = R.string.pextra_anticheat),
        // Bionic (Android libc) Proton started outside the Linux userland; test builds are prereleases. No-proot only.
        Tool(BIONIC, "DroidDeck-Bionic", "DroidDeck-Bionic", "droid-deck/droiddeck-proton", Regex("^DroidDeck-Bionic-.*aarch64\\.tar\\.(gz|xz)$"), prereleases = true),
    )

    @JvmStatic fun sourceBuiltIns(): List<String> = tools.map { it.repo }.distinct()

    @JvmStatic fun sources(context: Context): List<RepositorySources.Source> =
        RepositorySources.list(context, SOURCE_SCOPE, sourceBuiltIns())

    @JvmStatic fun saveSources(context: Context, rows: List<RepositorySources.Source>): List<RepositorySources.Source> =
        RepositorySources.save(context, SOURCE_SCOPE, sourceBuiltIns(), rows)

    internal fun hiddenGuestTools(context: Context): String {
        val hidden = sources(context).filter { it.hidden }.mapTo(HashSet()) { it.repository }
        return tools.filter { !it.x86_64 && it.repo in hidden }.joinToString(":") { it.id }
    }

    internal val ownSourceId get() = RepositorySources.source(tools.first { it.id == OWN }.repo).id

    fun ownSourceVisible(context: Context): Boolean = sources(context).any { it.id == ownSourceId && !it.hidden }

    internal fun sourceGeneration(context: Context): Long = RepositorySources.generation(context, SOURCE_SCOPE, sourceBuiltIns())

    internal fun ownSourceCurrent(context: Context, generation: Long): Boolean =
        RepositorySources.isCurrent(context, SOURCE_SCOPE, sourceBuiltIns(), ownSourceId, generation)

    @JvmStatic fun availableTools(context: Context): List<Tool> {
        val visible = RepositorySources.visible(context, SOURCE_SCOPE, sourceBuiltIns()).associateBy { it.id }
        val known = tools.filter { offered(context, it) }.mapNotNull { tool ->
            visible.values.firstOrNull { it.repository == tool.repo }?.let { source ->
                tool.copy(sourceId = source.id)
            }
        }
        val cache = readJson(latestFile(context))
        val custom = cache.keys().asSequence().mapNotNull { id ->
            if (id == SOURCE_CHECKS) return@mapNotNull null
            val row = cache.optJSONObject(id) ?: return@mapNotNull null
            val source = visible[row.optString("sourceId")] ?: return@mapNotNull null
            if (source.repository in sourceBuiltIns()) return@mapNotNull null
            val baseId = row.optString("baseId")
            val base = tools.firstOrNull { it.id == baseId }
            if (base == null && baseId != "manifest" || base != null && !offered(context, base)) return@mapNotNull null
            Tool(id, row.optString("name", "${source.repository} · ${base?.name ?: "Proton"}"),
                row.optString("prefix", base?.prefix ?: ""), source.repository,
                base?.assetPattern ?: Regex("a^"), source.id, baseId,
                prereleases = base?.prereleases == true, x86_64 = base?.x86_64 == true)
        }.toList()
        return (known + custom).distinctBy { it.id }
    }

    @JvmStatic fun displayTools(context: Context): List<Tool> {
        val available = availableTools(context)
        val installedBuiltIns = tools.map { tool ->
            val source = RepositorySources.source(tool.repo)
            tool.copy(sourceId = source.id)
        }.filter { installedAll(context, it).isNotEmpty() }
        val receipts = toolsDir(context).listFiles()?.mapNotNull { directory ->
            if (!directory.isDirectory) return@mapNotNull null
            val json = runCatching { JSONObject(FileUtils.readString(File(directory, ".droiddeck-source.json")) ?: return@runCatching null) }
                .getOrNull() ?: return@mapNotNull null
            val sourceId = json.optString("sourceId")
            val id = json.optString("toolId")
            val prefix = json.optString("toolPrefix")
            val repo = json.optString("repository")
            if (sourceId.isEmpty() || id.isEmpty() || prefix.isEmpty() || repo.isEmpty()) return@mapNotNull null
            val base = tools.firstOrNull { it.id == json.optString("baseId") }
            Tool(id, json.optString("toolName", repo), prefix, repo, base?.assetPattern ?: Regex("a^"),
                sourceId, json.optString("baseId", "manifest"), x86_64 = base?.x86_64 == true, label = base?.label ?: 0)
        }.orEmpty()
        return (available + installedBuiltIns + receipts).distinctBy { it.id }
    }

    private fun offered(context: Context, tool: Tool) = tool.baseId != BIONIC || NativeGuest.enabled(context)

    private fun home(context: Context) = File(LinuxRuntime.rootDir(context), "root")
    private fun requests(context: Context) = File(home(context), ".dd-proton-extra")
    private fun toolsDir(context: Context) = File(home(context), ".local/share/Steam/compatibilitytools.d")
    private fun releasesFile(context: Context) = File(context.filesDir, "proton-extras.json")
    private fun latestFile(context: Context) = File(context.filesDir, "proton-latest.json")

    private data class InstalledBuild(val directory: String, val release: String) {
        val version = release.takeIf { versionKey(it).isNotEmpty() } ?: directory
    }

    fun installed(context: Context, tool: Tool): String? = installedAll(context, tool).lastOrNull()

    fun installedAll(context: Context, tool: Tool): List<String> = installedBuilds(context, tool).map { it.directory }

    internal fun installedIn(dir: File, tool: Tool): List<String> = installedBuilds(dir, tool, JSONObject()).map { it.directory }

    private fun installedBuilds(context: Context, tool: Tool): List<InstalledBuild> =
        installedBuilds(toolsDir(context), tool, readJson(releasesFile(context)))

    private fun installedBuilds(dir: File, tool: Tool, releases: JSONObject): List<InstalledBuild> {
        val expectedSource = tool.sourceId.ifEmpty { RepositorySources.source(tool.repo).id }
        return dir.listFiles().orEmpty().mapNotNull { directory ->
            if (!directory.isDirectory || !usable(directory)) return@mapNotNull null
            val receipt = readJson(File(directory, ".droiddeck-source.json"))
            val source = receipt.optString("sourceId")
            val matches = if (source.isNotEmpty()) {
                source == expectedSource && receipt.optString("toolId") == tool.id
            } else {
                directory.name.startsWith(tool.prefix) && tool.repo in sourceBuiltIns() && x86_64Build(directory) == tool.x86_64
            }
            if (!matches) return@mapNotNull null
            val release = releases.optString(directory.name).ifEmpty { receipt.optString("tag") }.ifEmpty { directory.name }
            InstalledBuild(directory.name, release)
        }.sortedWith { a, b -> compareVersions(a.version, b.version).takeIf { it != 0 } ?: a.directory.compareTo(b.directory) }
    }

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
    private val SOURCE_SUFFIX = Regex("--dd-[0-9a-f]{64}-[0-9a-f]{64}(?:-[0-9a-f]{64})?$")
    private val NUMBER = Regex("\\d+")

    internal fun versionKey(name: String): List<Long> =
        NUMBER.findAll(ARCH.replace(SOURCE_SUFFIX.replace(name, ""), " ")).mapNotNull { it.value.toLongOrNull() }.toList()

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

    fun installedTags(context: Context, tool: Tool): List<String> = installedBuilds(context, tool).map { it.release }

    fun update(context: Context, tool: Tool): String? = updateFor(installedTags(context, tool), cachedLatest(context, tool))

    fun missing(context: Context, tool: Tool): String? = missing(context, tool) { antiCheatRuntimeInstalled(context) }

    internal fun missing(context: Context, tool: Tool, antiCheat: () -> Boolean): String? = when {
        declined(context, tool.id) || installedAll(context, tool).isNotEmpty() -> null
        tool.id == OWN || tool.id == ANTICHEAT && antiCheat() -> cachedLatest(context, tool)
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

    fun cachedLatest(context: Context, tool: Tool): String? =
        readJson(latestFile(context)).optJSONObject(tool.id)?.optString("tag")?.ifEmpty { null }

    private val checkLock = Any()
    private const val RETRY_MS = 15L * 60 * 1000
    private const val USER_SETTINGS = "user_settings.py"
    private var lastAttempt = 0L

    fun checkLatest(context: Context, force: Boolean = false, now: Long = System.currentTimeMillis()): Boolean {
        cleanRemoved(toolsDir(context))
        keepBionicCurrent(context)
        synchronized(checkLock) {
            val file = latestFile(context)
            val cache = readJson(file)
            val visible = RepositorySources.visible(context, SOURCE_SCOPE, sourceBuiltIns())
            val candidates = visible.flatMap { source ->
                tools.filter { it.repo == source.repository && offered(context, it) }.map {
                    it.copy(sourceId = source.id)
                }.ifEmpty {
                    tools.filter { offered(context, it) }.map { base ->
                        base.copy(id = "${source.id.take(12)}-${base.id}", name = "${source.repository} · ${base.name}",
                            repo = source.repository, sourceId = source.id, label = 0)
                    } + Tool("${source.id.take(12)}-manifest", source.repository, "", source.repository,
                        Regex("a^"), source.id, "manifest")
                }
            }
            val sourceChecks = cache.optJSONObject(SOURCE_CHECKS) ?: JSONObject()
            val due = candidates.groupBy { it.sourceId }.filterValues { sourceTools ->
                val sourceId = sourceTools.first().sourceId
                val checkedAt = sourceChecks.optLong(sourceId, 0L).takeIf { it > 0L }
                    ?: sourceTools.minOfOrNull { cache.optJSONObject(it.id)?.optLong("at", 0L) ?: 0L }
                    ?: 0L
                force || (now - checkedAt) !in 0 until CHECK_EVERY_MS
            }
            if (due.isEmpty() || !force && (now - lastAttempt) in 0 until RETRY_MS) return false
            lastAttempt = now
            var refreshError: Throwable? = null
            for ((sourceId, sourceTools) in due) {
                val source = visible.firstOrNull { it.id == sourceId } ?: continue
                val generation = RepositorySources.generation(context, SOURCE_SCOPE, sourceBuiltIns())
                val releases = runCatching {
                    GitHubArtifacts.refreshReleases(context, SOURCE_SCOPE, sourceBuiltIns(), source, maxPages = 5)
                }.onFailure {
                    Log.w(TAG, "release check for ${source.repository}", it)
                    if (refreshError == null || GitHubArtifacts.isRateLimited(it)) refreshError = it
                }.getOrNull() ?: continue
                val bound = RepositorySources.visible(context, SOURCE_SCOPE, sourceBuiltIns())
                    .firstOrNull { it.id == sourceId } ?: continue
                runCatching {
                    val selections = sourceTools.associateWith { tool ->
                        if (tool.baseId == "manifest") pickManifest(context, bound, releases)
                        else pickAsset(tool, bound, releases)
                    }
                    RepositorySources.whileCurrent(context, SOURCE_SCOPE, sourceBuiltIns(), sourceId, generation) {
                        for ((tool, asset) in selections) {
                            if (asset == null) {
                                if (bound.repository !in sourceBuiltIns()) cache.remove(tool.id)
                                continue
                            }
                            cache.put(tool.id, JSONObject().put("tag", asset.tag).put("at", now)
                                .put("sourceId", tool.sourceId).put("baseId", tool.baseId)
                                .put("name", asset.toolName.ifEmpty { tool.name })
                                .put("prefix", asset.toolPrefix.ifEmpty { tool.prefix }))
                        }
                        sourceChecks.put(sourceId, now)
                        cache.put(SOURCE_CHECKS, sourceChecks)
                        RepositorySources.atomicWrite(file, cache.toString().toByteArray(Charsets.UTF_8))
                    }
                }.onFailure {
                    Log.w(TAG, "release check for ${source.repository}", it)
                    if (refreshError == null || GitHubArtifacts.isRateLimited(it)) refreshError = it
                }
            }
            if (force) refreshError?.let { throw it }
            return true
        }
    }

    internal fun recordLatest(latest: JSONObject, tool: Tool, tag: String, now: Long): Boolean {
        val entry = latest.optJSONObject(tool.id)
        val known = entry?.optString("tag")
        if (!known.isNullOrEmpty() && compareVersions(tag, known) < 0) return false
        latest.put(tool.id, JSONObject().put("tag", tag).put("at", now))
        return true
    }

    private fun record(context: Context, tool: Tool, dir: String?, tag: String) {
        runCatching {
            val latest = readJson(latestFile(context))
            val known = latest.optJSONObject(tool.id)?.optString("tag")
            if (known.isNullOrEmpty() || compareVersions(tag, known) >= 0) {
                latest.put(tool.id, JSONObject().put("tag", tag).put("at", System.currentTimeMillis())
                    .put("sourceId", tool.sourceId).put("baseId", tool.baseId).put("name", tool.name)
                    .put("prefix", tool.prefix))
                latestFile(context).writeText(latest.toString())
            }
            if (dir != null) {
                val releases = readJson(releasesFile(context))
                val present = toolsDir(context).list()?.toSet() ?: emptySet()
                releases.keys().asSequence().toList().filter { it !in present }.forEach { releases.remove(it) }
                releasesFile(context).writeText(releases.put(dir, tag).toString())
            }
        }.onFailure { Log.w(TAG, "record ${tool.id} $tag", it) }
    }

    private fun readJson(file: File): JSONObject =
        runCatching { JSONObject(FileUtils.readString(file) ?: "{}") }.getOrDefault(JSONObject())

    fun queued(context: Context, tool: Tool): Boolean =
        requestLines(context).any { it.trim() == tool.id || it.trim().startsWith(tool.id + " ") }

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

    private fun replaceOlder(context: Context, tool: Tool) {
        if (heldBySave(context)) return
        val all = installedAll(context, tool)
        val newest = all.lastOrNull() ?: return
        val older = all.dropLast(1)
        if (older.isEmpty()) return
        replacing = true
        try {
            for (old in older.asReversed()) {
                if (SessionState.running || heldBySave(context)) break
                if (runCatching { ComponentsManager.carryOver(context, old, newest) }.onFailure { Log.w(TAG, "components of $old", it) }.isFailure) continue
                if (runCatching { keepUserSettings(context, old, newest) }.onFailure { Log.w(TAG, "user settings of $old", it) }.isFailure) continue
                if (runCatching { ProtonDefault.moveGames(context, setOf(old), newest) }.onFailure { Log.w(TAG, "per-game picks of $old", it) }.isFailure) continue
                // DroidDeck-Bionic and the x86-64 build: the guest finds no default for a deleted build and falls back to DroidDeck-Proton
                if ((tool.id == BIONIC || tool.id == ANTICHEAT) && runCatching { ProtonDefault.moveDefault(context, setOf(old), newest) }.onFailure { Log.w(TAG, "default pick of $old", it) }.isFailure) continue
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
        displayTools(context).filter { it.id in REPLACED }.flatMapTo(HashSet()) { installedAll(context, it).dropLast(1) }

    fun tidy(context: Context) {
        cleanRemoved(toolsDir(context))
        for (tool in displayTools(context).filter { it.id in REPLACED }) if (installedAll(context, tool).size > 1) replaceOlder(context, tool)
    }

    fun awaitReplacement(timeoutMs: Long) {
        val until = System.currentTimeMillis() + timeoutMs
        while (replacing && System.currentTimeMillis() < until) {
            try { Thread.sleep(50) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return }
        }
    }

    fun install(context: Context, tool: Tool, cancelled: BooleanSupplier? = null,
                startingSession: Boolean = false, onProgress: (String, Int) -> Unit): String? {
        if (!acquireProtonInstallLock(installLock, cancelled)) return context.getString(R.string.pextra_interrupted)
        return try {
            if (installInProgress || prefetching) return context.getString(R.string.pextra_busy)
            if (startingSession && installed(context, tool) != null) return null
            installInProgress = true
            try {
                installNow(context, tool, cancelled, startingSession, onProgress)
            } catch (error: Exception) {
                Log.w(TAG, "install ${tool.id}", error)
                GitHubArtifacts.failureMessage(context, error)
            } finally { installInProgress = false }
        } finally {
            installLock.unlock()
        }
    }

    private fun fetchArchive(context: Context, tool: Tool, asset: Asset, archive: File, onProgress: (String, Int) -> Unit,
                             cancelled: BooleanSupplier? = null): String? {
        val downloading = context.getString(R.string.pextra_downloading, tool.name, asset.tag)
        onProgress(downloading, 0)
        var downloaded = false
        for (attempt in 0 until 5) {
            downloaded = Downloader.downloadFile(asset.url, archive, true, asset.sha256, cancelled) { fraction ->
                onProgress(downloading, if (fraction < 0) -1 else (fraction * 100f).toInt().coerceIn(0, 100))
            }
            if (downloaded) break
            if (cancelled?.asBoolean == true) return context.getString(R.string.pextra_interrupted)
            if (attempt < 4) {
                onProgress(context.getString(R.string.pextra_retrying, attempt + 2, 5), -1)
                try { Thread.sleep(3_000) } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return context.getString(R.string.pextra_interrupted)
                }
            }
        }
        if (!downloaded) return context.getString(R.string.pextra_download_failed)
        return null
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

    private fun prefetchNow(context: Context, tool: Tool, onProgress: (String, Int) -> Unit): String? {
        val generation = RepositorySources.generation(context, SOURCE_SCOPE, sourceBuiltIns())
        val asset = findLatestAsset(context, tool) ?: return context.getString(R.string.pextra_no_release, tool.name, tool.arch)
        val downloads = File(context.filesDir, "proton-downloads").apply { mkdirs() }
        require(asset.size in 1..(2L * 1024 * 1024 * 1024)) { "Proton archive has an invalid size" }
        val archive = File(downloads, "${asset.sha256}-${asset.sourceId}.tar")
        if (asset.size > 0 && archive.length() > asset.size) archive.delete()
        val missing = (asset.size - archive.length()).coerceAtLeast(0L)
        if (StatFs(context.filesDir.path).availableBytes < NEED_BYTES + missing) return context.getString(R.string.pextra_no_space, tool.name)
        val problem = fetchArchive(context, tool, asset, archive, onProgress)
        if (!RepositorySources.isCurrent(context, SOURCE_SCOPE, sourceBuiltIns(), asset.sourceId, generation)) {
            FileUtils.delete(archive)
            return "Proton source changed while downloading"
        }
        checkedArchive = if (problem == null && asset.sha256 != null && asset.size > 0 && archive.length() == asset.size) fingerprint(archive) else null
        checkedDigest = if (checkedArchive != null) asset.sha256 else null
        return problem
    }

    private fun installNow(context: Context, tool: Tool, cancelled: BooleanSupplier?,
                           startingSession: Boolean, onProgress: (String, Int) -> Unit): String? {
        if (SessionState.running) return context.getString(R.string.pextra_stop_session)
        if (!offered(context, tool)) return context.getString(R.string.pextra_no_release, tool.name, tool.arch)
        if (!LinuxRuntime.isInstalled(context)) return context.getString(R.string.user_apps_runtime_required)
        cleanRemoved(toolsDir(context), cancelled)
        if (cancelled?.asBoolean == true) return context.getString(R.string.pextra_interrupted)

        val sourceGeneration = RepositorySources.generation(context, SOURCE_SCOPE, sourceBuiltIns())
        if (cancelled?.asBoolean == true) return context.getString(R.string.pextra_interrupted)
        val asset = findLatestAsset(context, tool, cancelled)
        if (cancelled?.asBoolean == true) return context.getString(R.string.pextra_interrupted)
        if (asset == null) return context.getString(R.string.pextra_no_release, tool.name, tool.arch)
        val downloads = File(context.filesDir, "proton-downloads").apply { mkdirs() }
        require(asset.size in 1..(2L * 1024 * 1024 * 1024)) { "Proton archive has an invalid size" }
        val archive = File(downloads, "${asset.sha256}-${asset.sourceId}.tar")
        if (asset.size > 0 && archive.length() > asset.size) archive.delete()
        val missing = (asset.size - archive.length()).coerceAtLeast(0L)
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
        if (!RepositorySources.isCurrent(context, SOURCE_SCOPE, sourceBuiltIns(), asset.sourceId, sourceGeneration)) {
            archive.delete()
            return "Proton source changed while downloading"
        }

        // Stop can arrive during archive verification; keep the archive for retry.
        if (cancelled?.asBoolean == true) return context.getString(R.string.pextra_interrupted)
        if (SessionState.running) return context.getString(R.string.pextra_session_started)
        val selected = selectedTool(tool, asset)
        val installing = context.getString(R.string.pextra_installing, selected.name)
        onProgress(installing, -1)
        return try {
            val root = LinuxRuntime.rootDir(context)
            LinuxRuntime.writeAccounts(context)
            com.droiddeck.launcher.session.SessionFiles.stage(context, root)
            val guest = listOf(
                "/usr/bin/env", "-i", "HOME=/root", "USER=root", "PATH=/usr/local/bin:/usr/bin:/bin",
                "LANG=C.UTF-8", "XDG_DATA_HOME=/root/.local/share",
                "/usr/local/bin/droiddeck-proton-extra", "/root/.local/share/Steam", archive.absolutePath,
                "--identity", placementIdentity(selected, asset), "--prefix", selected.prefix,
                "--receipt", provenance(selected, asset).toString(),
            )
            val process = guestProcess(context, guest)
            val child = process.start()
            var placed: String? = null
            var freshPlacement = false
            child.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    Log.i(TAG, line)
                    line.substringAfter("droiddeck-proton-extra: installed ", "").takeIf { it.isNotEmpty() }?.let {
                        placed = it
                        freshPlacement = true
                    }
                    line.substringAfter("droiddeck-proton-extra: adopted ", "").takeIf { it.isNotEmpty() }?.let {
                        placed = it
                        freshPlacement = false
                    }
                    if (line.contains("unpacking", ignoreCase = true) || line.contains("adopted", ignoreCase = true)) {
                        onProgress(installing, -1)
                    }
                }
            }
            val status = child.waitFor()
            if (status != 0) context.getString(R.string.pextra_install_failed, tool.name, status)
            else if (!RepositorySources.isCurrent(context, SOURCE_SCOPE, sourceBuiltIns(), asset.sourceId, sourceGeneration)) {
                if (freshPlacement) placed?.let { deleteTool(context, it) }
                "Proton source changed while installing"
            }
            else if (placed?.let { adoptedPlacementMatches(context, it, selected, asset) } != true) {
                if (freshPlacement) placed?.let { deleteTool(context, it) }
                "Installed Proton source receipt does not match this archive"
            }
            else {
                archive.delete()
                unqueue(context, tool)
                record(context, selected, placed, asset.tag)
                runCatching {
                    val register = guestProcess(context, listOf("/usr/local/bin/steam-compatibility", "/root/.local/share/Steam")).start()
                    register.inputStream.bufferedReader().useLines { lines -> lines.forEach { Log.i(TAG, it) } }
                    register.waitFor()
                }.onFailure { Log.w(TAG, "register ${selected.id}", it) }
                if (tool.id in REPLACED) replaceOlder(context, selected)
                // SessionService fetches these in the background once startup reaches the service.
                // The optional network fetch should not hold the startup worker or its install lock.
                if (!startingSession && EsyncPacks.enabled(context)) {
                    onProgress(context.getString(R.string.esync_fetching), -1)
                    try {
                        EsyncPacks.fetchWanted(context, root, onProgress)
                    } catch (t: Throwable) {
                        Log.w(TAG, "sync pack for ${tool.name}", t)
                    }
                }
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "install ${tool.id}", e)
            e.message ?: context.getString(R.string.pextra_could_not_install, tool.name)
        }
    }

    internal fun selectedTool(tool: Tool, asset: Asset): Tool = tool.copy(
        name = asset.toolName.ifEmpty { tool.name }, prefix = asset.toolPrefix.ifEmpty { tool.prefix },
    )

    internal fun placementIdentity(tool: Tool, asset: Asset): String =
        "${asset.sourceId}-${asset.sha256}-${RepositorySources.digest("${tool.id}:${tool.prefix}")}"

    internal fun adoptedPlacementMatches(context: Context, directory: String, tool: Tool, asset: Asset): Boolean {
        val installed = File(toolsDir(context), directory)
        if (!installed.isDirectory || Files.isSymbolicLink(installed.toPath())) return false
        fun regular(name: String): File {
            val file = File(installed, name)
            require(file.isFile && !Files.isSymbolicLink(file.toPath()) &&
                file.canonicalFile.parentFile == installed.canonicalFile)
            return file
        }
        return runCatching {
            regular("toolmanifest.vdf")
            val config = FileUtils.readString(regular("compatibilitytool.vdf")) ?: return@runCatching false
            val selected = selectedTool(tool, asset)
            val identity = placementIdentity(selected, asset).takeIf { directory.endsWith("--dd-$it") }
                ?: "${asset.sourceId}-${asset.sha256}"
            require(directory.endsWith("--dd-$identity"))
            require(Regex("\\\"[^\\\"]+--dd-${Regex.escape(identity)}\\\"").containsMatchIn(config))
            val receipt = JSONObject(FileUtils.readString(regular(".droiddeck-source.json")) ?: return@runCatching false)
            receipt.optInt("schema") == 1 && receipt.optString("sourceId") == asset.sourceId &&
                receipt.optString("sha256") == asset.sha256 && receipt.optString("toolId") == tool.id &&
                receipt.optString("baseId") == tool.baseId && receipt.optString("toolPrefix") == selected.prefix
        }.getOrDefault(false)
    }

    private fun findLatestAsset(context: Context, tool: Tool, cancelled: BooleanSupplier? = null): Asset? {
        if (!offered(context, tool)) return null
        val source = RepositorySources.visible(context, SOURCE_SCOPE, sourceBuiltIns()).firstOrNull {
            (tool.sourceId.isNotEmpty() && it.id == tool.sourceId) || (tool.sourceId.isEmpty() && it.repository == tool.repo)
        } ?: return null
        return try {
            val releases = GitHubArtifacts.refreshReleases(context, SOURCE_SCOPE, sourceBuiltIns(), source, maxPages = 5, cancelled = cancelled)
            val bound = RepositorySources.visible(context, SOURCE_SCOPE, sourceBuiltIns()).single { it.id == source.id }
            if (tool.baseId == "manifest") pickManifest(context, bound, releases, cancelled) else pickAsset(tool, bound, releases)
        } catch (e: Exception) {
            if (cancelled?.asBoolean == true) return null
            Log.w(TAG, "release metadata for ${tool.id}", e)
            if (GitHubArtifacts.isRateLimited(e)) throw e
            null
        }
    }

    private fun pickAsset(
        tool: Tool,
        source: RepositorySources.Source,
        releases: List<GitHubArtifacts.Release>,
    ): Asset? {
        for (release in releases) {
            if (release.prerelease && !tool.prereleases) continue
            if (source.repository !in sourceBuiltIns() && release.assets.any { it.name in MANIFEST_NAMES }) continue
            val archive = release.assets.sortedBy { it.name }.firstOrNull { matchesAsset(tool, it.name) } ?: continue
            return Asset(release.tag, archive.name, archive.url, null, archive.size, archive.sha256,
                source.id, source.repository, source.repositoryId ?: 0, release.id, archive.id)
        }
        return null
    }

    private val MANIFEST_NAMES = setOf("droiddeck-component-proton.json", "droiddeck-proton.json")

    private fun matchesAsset(tool: Tool, name: String): Boolean =
        tool.assetPattern.containsMatchIn(name) &&
            (tool.repo in sourceBuiltIns() || name.startsWith(tool.prefix))

    private fun pickManifest(
        context: Context,
        source: RepositorySources.Source,
        releases: List<GitHubArtifacts.Release>,
        cancelled: BooleanSupplier? = null,
    ): Asset? {
        for (release in releases) {
            if (release.prerelease) continue
            val sidecar = release.assets.singleOrNull { it.name in MANIFEST_NAMES } ?: continue
            val json = JSONObject(GitHubArtifacts.readReleaseAsset(
                context = context,
                key = SOURCE_SCOPE, builtIns = sourceBuiltIns(), source = source,
                tag = release.tag, asset = sidecar, maxBytes = 256 * 1024, cancelled = cancelled,
            )
                .toString(Charsets.UTF_8))
            require(json.getInt("schema") == 1) { "Unsupported Proton manifest" }
            if (sidecar.name == "droiddeck-component-proton.json") {
                require(json.getString("component") == "proton") { "Proton manifest component does not match" }
                require(json.getString("variant").matches(Regex("[a-z0-9][a-z0-9._-]{0,63}"))) { "Invalid Proton variant" }
            }
            val name = json.getString("name")
            val prefix = json.getString("prefix")
            require(name.isNotBlank() && name.length <= 100 && Regex("[A-Za-z0-9._+ -]{1,100}").matches(prefix)) {
                "Invalid Proton tool identity"
            }
            val artifact = json.getJSONObject("artifact")
            val artifactName = artifact.getString("name")
            require(Regex("(?i).+\\.tar\\.(gz|xz)").matches(artifactName)) { "Proton artifact must be a tar.gz or tar.xz" }
            val archive = release.assets.singleOrNull { it.name == artifactName }
                ?: throw IllegalArgumentException("Proton manifest artifact is missing or ambiguous")
            val declaredSha = artifact.getString("sha256")
            require(Regex("[0-9a-f]{64}").matches(declaredSha) && declaredSha == archive.sha256) {
                "Proton manifest digest does not match"
            }
            require(artifact.getLong("size") == archive.size) { "Proton manifest size does not match" }
            return Asset(release.tag, archive.name, archive.url, null, archive.size, archive.sha256,
                source.id, source.repository, source.repositoryId ?: 0, release.id, archive.id, name, prefix)
        }
        return null
    }

    private fun provenance(tool: Tool, asset: Asset): JSONObject =
        JSONObject().put("schema", 1).put("sourceId", asset.sourceId)
            .put("repository", asset.repository).put("repositoryId", asset.repositoryId)
            .put("releaseId", asset.releaseId).put("tag", asset.tag).put("assetId", asset.assetId)
            .put("name", asset.name).put("sha256", asset.sha256).put("toolId", tool.id)
            .put("baseId", tool.baseId).put("toolName", tool.name).put("toolPrefix", tool.prefix)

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

    internal fun releases(tool: Tool, cancelled: BooleanSupplier? = null): JSONArray? = releases(tool) { page ->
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
        val url = RELEASES.format(Locale.ROOT, tool.repo, page)
        val expected = URI(url)
        JSONArray(GitHubArtifacts.fetch(url, 2 * 1024 * 1024) { it == expected }.toString(Charsets.UTF_8))
    }): ReleaseFetch? = releasesResult(tool, fetch, stopAtStable = false)

    internal fun releaseGone(tool: Tool, tag: String): Boolean {
        val url = RELEASE_TAG.format(Locale.ROOT, tool.repo, java.net.URLEncoder.encode(tag, "UTF-8").replace("+", "%20"))
        val expected = URI(url)
        return try {
            GitHubArtifacts.fetch(url, 2 * 1024 * 1024) { it == expected }
            false
        } catch (error: GitHubArtifacts.HttpException) {
            error.status == 404 || error.status == 410
        }
    }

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
                Asset(release.optString("tag_name"), name, url, checksum, archive.optLong("size", 0L), Hashes.githubSha256(archive.optString("digest")), releaseName = release.optString("name").ifEmpty { release.optString("tag_name") })
            }
        }.let { found -> if (requireChecksum) found.firstOrNull { it.sha256 != null || it.sha512 != null } else found.firstOrNull() }
    } catch (e: Exception) {
        Log.w(TAG, "release metadata for ${tool.id}", e)
        null
    }

    private fun requestLines(context: Context): List<String> =
        FileUtils.readString(requests(context))?.lines()?.filter { it.isNotBlank() } ?: emptyList()
}
