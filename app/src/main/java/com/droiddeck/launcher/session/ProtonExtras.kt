package com.droiddeck.launcher.session

import com.droiddeck.launcher.core.Hashes
import com.droiddeck.launcher.R
import android.content.Context
import android.os.StatFs
import android.util.Log
import com.droiddeck.launcher.core.Downloader
import com.droiddeck.launcher.core.FileUtils
import com.droiddeck.launcher.input.KeyValues
import com.droiddeck.launcher.artifact.GitHubArtifacts
import com.droiddeck.launcher.artifact.RepositorySources
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.runtime.NativeGuest
import com.droiddeck.launcher.storage.SteamStorage
import com.droiddeck.launcher.stores.steam.SteamClient
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.function.BooleanSupplier
import org.json.JSONArray
import org.json.JSONObject

object ProtonExtras {
    private const val TAG = "ProtonExtras"
    internal const val REMOVED = ".droiddeck-proton-gone"
    internal const val PENDING_DIR = ".droiddeck-pending"
    internal const val PUBLICATION_PENDING = ".droiddeck-publication-pending"
    private const val REGISTRATION_PENDING = ".droiddeck-registration-pending"
    private const val PENDING_COMPAT = ".droiddeck-compatibilitytool-pending"
    private const val NEED_BYTES = 4L * 1024 * 1024 * 1024
    const val SOURCE_SCOPE = "proton"
    private const val RELEASE_PAGE_SIZE = 15
    private const val RELEASES = "https://api.github.com/repos/%s/releases?per_page=$RELEASE_PAGE_SIZE&page=%d"
    private const val RELEASE_PAGES = 5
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
                             val toolName: String = "", val toolPrefix: String = "", val releaseName: String = tag,
                             val checksumAsset: GitHubArtifacts.Asset? = null)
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
        return tools.filter { it.repo in hidden }.joinToString(":") { it.id }
    }

    internal val ownSourceId get() = RepositorySources.source(tools.first { it.id == OWN }.repo).id

    fun ownSourceVisible(context: Context): Boolean = sources(context).any { it.id == ownSourceId && !it.hidden }

    internal fun sourceGeneration(context: Context): Long = RepositorySources.generation(context, SOURCE_SCOPE, sourceBuiltIns())

    internal fun ownSourceCurrent(context: Context, generation: Long): Boolean =
        RepositorySources.isCurrent(context, SOURCE_SCOPE, sourceBuiltIns(), ownSourceId, generation)

    internal fun ownBoundSource(context: Context, generation: Long): RepositorySources.Source? {
        val source = RepositorySources.visible(context, SOURCE_SCOPE, sourceBuiltIns())
            .singleOrNull { it.id == ownSourceId } ?: return null
        if (!RepositorySources.isCurrent(context, SOURCE_SCOPE, sourceBuiltIns(), source, generation)) return null
        return if (source.repositoryId != null) source else runCatching {
            GitHubArtifacts.bindSource(context, SOURCE_SCOPE, sourceBuiltIns(), source, generation)
        }.getOrElse { error ->
            if (GitHubArtifacts.isRateLimited(error)) throw error
            null
        }
    }

    internal fun ownSourceCurrent(
        context: Context, source: RepositorySources.Source,
    ): Boolean = !source.hidden && source.id == ownSourceId &&
        RepositorySources.isVisibleCurrent(context, SOURCE_SCOPE, sourceBuiltIns(), source)

    internal fun <T> whileOwnSourceCurrent(
        context: Context, source: RepositorySources.Source, action: () -> T,
    ): T {
        require(source.id == ownSourceId)
        return RepositorySources.whileVisibleCurrent(context, SOURCE_SCOPE, sourceBuiltIns(), source, action)
    }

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
        val receipts = receiptDirectories(context).mapNotNull { directory ->
            val json = readJson(File(directory, ".droiddeck-source.json"))
            val sourceId = json.optString("sourceId")
            val id = json.optString("toolId")
            val prefix = json.optString("toolPrefix")
            val repo = json.optString("repository")
            if (sourceId.isEmpty() || id.isEmpty() || prefix.isEmpty() || repo.isEmpty()) return@mapNotNull null
            val base = tools.firstOrNull { it.id == json.optString("baseId") }
            Tool(id, json.optString("toolName", repo), prefix, repo, base?.assetPattern ?: Regex("a^"),
                sourceId, json.optString("baseId", "manifest"), x86_64 = base?.x86_64 == true, label = base?.label ?: 0)
        }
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

    internal fun installedByApp(context: Context, tool: Tool): List<String> =
        installedBuilds(toolsDir(context), tool, readJson(releasesFile(context)), managedOnly = true).map { it.directory }

    /** The newest ARM64 DroidDeck-Proton folder: steam-compatibility's pick for its own Proton. */
    fun newestOwn(context: Context): String? = installed(context, tools.first { it.id == OWN })

    /** Every installed ARM64 DroidDeck-Proton build folder. */
    fun ownBuildDirs(context: Context): List<File> =
        installedAll(context, tools.first { it.id == OWN }).map { File(toolsDir(context), it) }

    /** DroidDeck-Bionic counts only without proot: with proot its launches fall back to DroidDeck-Proton. */
    fun ownProtonInstalled(context: Context): Boolean =
        installedAll(context, tools.first { it.id == OWN }).isNotEmpty() ||
            NativeGuest.enabled(context) && installedAll(context, tools.first { it.id == BIONIC }).isNotEmpty()

    internal fun installedIn(dir: File, tool: Tool): List<String> = installedBuilds(dir, tool, JSONObject()).map { it.directory }

    private fun installedBuilds(context: Context, tool: Tool): List<InstalledBuild> =
        installedBuilds(toolsDir(context), tool, readJson(releasesFile(context)))

    private fun installedBuilds(
        dir: File, tool: Tool, releases: JSONObject, managedOnly: Boolean = false,
    ): List<InstalledBuild> {
        val expectedSource = tool.sourceId.ifEmpty { RepositorySources.source(tool.repo).id }
        return dir.listFiles().orEmpty().mapNotNull { directory ->
            if (directory.name == PENDING_DIR || !directory.isDirectory || registrationPending(directory) ||
                !usable(directory)) return@mapNotNull null
            val receiptFile = File(directory, ".droiddeck-source.json")
            val receipt = readJson(receiptFile)
            val source = receipt.optString("sourceId")
            val matches = if (source.isNotEmpty()) {
                source == expectedSource && receipt.optString("toolId") == tool.id
            } else {
                directory.name.startsWith(tool.prefix) && tool.repo in sourceBuiltIns() && x86_64Build(directory) == tool.x86_64
            }
            if (!matches) return@mapNotNull null
            if (managedOnly) {
                if (Files.isSymbolicLink(directory.toPath())) return@mapNotNull null
                if (present(receiptFile)) {
                    if (!Files.isRegularFile(receiptFile.toPath(), LinkOption.NOFOLLOW_LINKS) ||
                        receipt.optInt("schema") != 1 || source.isEmpty() || receipt.optString("repository") != tool.repo ||
                        receipt.optString("baseId") != tool.baseId || source != RepositorySources.digest(tool.repo)) return@mapNotNull null
                    val sha = receipt.optString("sha256")
                    val prefix = receipt.optString("toolPrefix")
                    val key = RepositorySources.digest("${tool.id}:$prefix")
                    if (!sha.matches(Regex("[0-9a-f]{64}")) || prefix.isEmpty() ||
                        !(directory.name.endsWith("--dd-$source-$sha") || directory.name.endsWith("--dd-$source-$sha-$key"))) return@mapNotNull null
                } else if (!releases.has(directory.name)) return@mapNotNull null
            }
            // Older registrations could update only the Android index when a release reused an archive.
            val saved = releases.optString(directory.name)
            val tag = receipt.optString("tag")
            val release = if (saved.isNotEmpty() && !receipt.optBoolean("tagRecorded")) saved else tag.ifEmpty { directory.name }
            InstalledBuild(directory.name, release)
        }.sortedWith { a, b -> compareVersions(a.version, b.version).takeIf { it != 0 } ?: a.directory.compareTo(b.directory) }
    }

    internal fun x86_64Build(dir: File): Boolean =
        File(dir, "files/lib/wine/x86_64-unix").isDirectory && !File(dir, "files/bin-arm64").isDirectory

    private fun requiresPreparation(dir: File): Boolean =
        dir.parentFile?.name == PENDING_DIR || present(File(dir, REGISTRATION_PENDING))

    internal fun registrationPending(dir: File): Boolean =
        requiresPreparation(dir) || present(File(dir, PUBLICATION_PENDING))

    private fun realDirectory(dir: File) = Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)

    private fun stagingPath(context: Context, name: String): File? {
        if (name.startsWith('.') || !name.matches(Regex("[A-Za-z0-9._+ -]{1,255}"))) return null
        val tools = toolsDir(context)
        val staging = File(tools, PENDING_DIR)
        if (!realDirectory(tools) || present(staging) && !realDirectory(staging)) return null
        return File(staging, name)
    }

    private fun existingPlacement(context: Context, name: String): File? {
        val staged = stagingPath(context, name) ?: return null
        val published = File(toolsDir(context), name)
        if (!present(staged)) return published.takeIf(::realDirectory)
        if (present(published)) return null
        return staged.takeIf(::realDirectory)
    }

    private fun receiptDirectories(context: Context): List<File> {
        val tools = toolsDir(context)
        if (!realDirectory(tools)) return emptyList()
        val staging = File(tools, PENDING_DIR)
        val pending = if (realDirectory(staging)) staging.listFiles().orEmpty().asList() else emptyList()
        return (pending + tools.listFiles().orEmpty()).filter { dir ->
            !dir.name.startsWith('.') && realDirectory(dir) &&
                Files.isRegularFile(File(dir, ".droiddeck-source.json").toPath(), LinkOption.NOFOLLOW_LINKS)
        }
    }

    internal fun discardFreshPlacement(context: Context, name: String) {
        val staged = stagingPath(context, name) ?: return
        if (realDirectory(staged)) deleteTree(staged, null)
    }

    internal fun discardRepairBackup(context: Context, name: String) {
        val published = existingPlacement(context, name) ?: return
        if (registrationPending(published)) return
        val repairs = File(toolsDir(context), ".droiddeck-repair")
        if (!realDirectory(repairs)) return
        val backup = File(repairs, name)
        if (!realDirectory(backup)) return
        val previous = File(backup, ".droiddeck-source.json")
        if (!Files.isRegularFile(previous.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        val old = readJson(previous)
        val current = readJson(File(published, ".droiddeck-source.json"))
        if (listOf("sourceId", "sha256", "toolId").all {
                old.optString(it).isNotEmpty() && old.optString(it) == current.optString(it)
            }) deleteTree(backup, null)
    }

    private fun entryPoint(manifest: File): String? = runCatching {
        val limit = 256 * 1024
        val buffer = ByteArray(limit + 1)
        val count = manifest.inputStream().use { input ->
            var used = 0
            while (used < buffer.size) {
                val read = input.read(buffer, used, buffer.size - used)
                if (read < 0) break
                used += read
            }
            used
        }
        if (count !in 1..limit) return@runCatching null
        val command = KeyValues.parse(String(buffer, 0, count, Charsets.UTF_8))
            .child("manifest")?.string("commandline") ?: return@runCatching null
        commandEntryPoint(command)
    }.getOrNull()

    private fun commandEntryPoint(command: String): String? {
        var index = command.indexOfFirst { !it.isWhitespace() }
        if (index < 0) return null
        val quote = command[index].takeIf { it == '"' || it == '\'' }
        if (quote != null) index++
        val entry = StringBuilder()
        var escaped = false
        while (index < command.length) {
            val char = command[index++]
            when {
                escaped -> { entry.append(char); escaped = false }
                char == '\\' -> escaped = true
                quote != null && char == quote -> {
                    if (index < command.length && !command[index].isWhitespace()) return null
                    return entry.toString().trimStart('/').takeIf { it.isNotEmpty() }
                }
                quote == null && char.isWhitespace() -> break
                else -> entry.append(char)
            }
        }
        if (escaped || quote != null) return null
        return entry.toString().trimStart('/').takeIf { it.isNotEmpty() }
    }

    private fun runnable(dir: File, entry: String): Boolean = runCatching {
        val root = dir.toPath().toRealPath()
        val executable = File(dir, entry).toPath().toRealPath()
        executable.startsWith(root) && Files.isRegularFile(executable, LinkOption.NOFOLLOW_LINKS) &&
            Files.isExecutable(executable)
    }.getOrDefault(false)

    private fun usable(dir: File): Boolean {
        val manifest = File(dir, "toolmanifest.vdf")
        if (!Files.isRegularFile(manifest.toPath(), LinkOption.NOFOLLOW_LINKS)) return false
        val command = entryPoint(manifest) ?: return false
        val config = File(dir, "compatibilitytool.vdf")
        if (!config.isFile || Files.isSymbolicLink(config.toPath())) return false
        val compat = runCatching { config.readText() }.getOrNull() ?: return false
        return Regex("\\\"from_oslist\\\"\\s+\\\"[^\\\"]*windows", RegexOption.IGNORE_CASE).containsMatchIn(compat) &&
            runnable(dir, command)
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

    internal fun automaticOffer(context: Context, tool: Tool): String? {
        val offer = update(context, tool) ?: missing(context, tool) ?: return null
        return offer.takeUnless { choices(context).getString("${tool.id}.cancelledTag", null) == it }
    }

    fun missing(context: Context, tool: Tool): String? = missing(context, tool) { antiCheatRuntimeInstalled(context) }

    internal fun missing(context: Context, tool: Tool, antiCheat: () -> Boolean): String? = when {
        declined(context, tool.id) || installedAll(context, tool).isNotEmpty() -> null
        tool.id == OWN || tool.id == ANTICHEAT && (queued(context, tool) || antiCheat()) -> cachedLatest(context, tool)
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
    private val cacheLock = Any()
    private val refreshLock = Any()
    private const val RETRY_MS = 15L * 60 * 1000
    private const val USER_SETTINGS = "user_settings.py"
    private var lastAttempt = 0L

    fun checkLatest(context: Context, force: Boolean = false, now: Long = System.currentTimeMillis()): Boolean =
        synchronized(refreshLock) {
        cleanRemoved(context)
        forgetDeleted(context)
        keepBionicCurrent(context)
        val file = latestFile(context)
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
        val seen: Map<String, String?>
        val due = synchronized(checkLock) {
            val cache = readJson(file)
            val sourceChecks = cache.optJSONObject(SOURCE_CHECKS) ?: JSONObject()
            val result = candidates.groupBy { it.sourceId }.filterValues { sourceTools ->
                val sourceId = sourceTools.first().sourceId
                val checkedAt = sourceChecks.optLong(sourceId, 0L).takeIf { it > 0L }
                    ?: sourceTools.minOfOrNull { cache.optJSONObject(it.id)?.optLong("at", 0L) ?: 0L }
                    ?: 0L
                force || (now - checkedAt) !in 0 until CHECK_EVERY_MS
            }
            if (result.isEmpty() || !force && (now - lastAttempt) in 0 until RETRY_MS) return false
            lastAttempt = now
            seen = result.values.flatten().associate { it.id to cache.optJSONObject(it.id)?.toString() }
            result
        }
        var refreshError: Throwable? = null
        for ((sourceId, sourceTools) in due) {
            val source = visible.firstOrNull { it.id == sourceId } ?: continue
            val generation = RepositorySources.generation(context, SOURCE_SCOPE, sourceBuiltIns())
            val releases = runCatching {
                GitHubArtifacts.refreshReleases(
                    context, SOURCE_SCOPE, sourceBuiltIns(), source, maxPages = 5,
                    includeUndigested = allowsUndigested(source),
                )
            }.onFailure {
                Log.w(TAG, "release check for ${source.repository}", it)
                if (refreshError == null || GitHubArtifacts.isRateLimited(it)) refreshError = it
            }.getOrNull() ?: continue
            val bound = RepositorySources.visible(context, SOURCE_SCOPE, sourceBuiltIns())
                .firstOrNull { it.id == sourceId } ?: continue
            runCatching {
                val selections = sourceTools.associateWith { tool ->
                    if (tool.baseId == "manifest") pickManifest(context, tool, bound, releases)
                    else pickAsset(tool, bound, releases)
                }
                RepositorySources.whileCurrent(context, SOURCE_SCOPE, sourceBuiltIns(), sourceId, generation) {
                    mutateLatest(file) { cache ->
                        for ((tool, asset) in selections) {
                            if (cache.optJSONObject(tool.id)?.toString() != seen[tool.id]) continue
                            if (asset == null) {
                                if (bound.repository !in sourceBuiltIns()) cache.remove(tool.id)
                                continue
                            }
                            cache.put(tool.id, JSONObject().put("tag", asset.tag).put("at", now)
                                .put("sourceId", tool.sourceId).put("baseId", tool.baseId)
                                .put("name", asset.toolName.ifEmpty { tool.name })
                                .put("prefix", asset.toolPrefix.ifEmpty { tool.prefix }))
                        }
                        val sourceChecks = cache.optJSONObject(SOURCE_CHECKS) ?: JSONObject()
                        sourceChecks.put(sourceId, now)
                        cache.put(SOURCE_CHECKS, sourceChecks)
                    }
                }
                val downloads = File(context.filesDir, "proton-downloads")
                expireSourceArchives(downloads, sourceId, reusableArchives(downloads, bound, releases))
            }.onFailure {
                Log.w(TAG, "release check for ${source.repository}", it)
                if (refreshError == null || GitHubArtifacts.isRateLimited(it)) refreshError = it
            }
        }
        if (force) refreshError?.let { throw it }
        return true
    }

    internal fun recordLatest(latest: JSONObject, tool: Tool, tag: String, now: Long): Boolean {
        val entry = latest.optJSONObject(tool.id)
        val known = entry?.optString("tag")
        if (!known.isNullOrEmpty() && compareVersions(tag, known) < 0) return false
        latest.put(tool.id, latestEntry(tool, tag, now))
        return true
    }

    private fun latestEntry(tool: Tool, tag: String, now: Long) =
        JSONObject().put("tag", tag).put("at", now)
            .put("sourceId", tool.sourceId.ifEmpty { RepositorySources.source(tool.repo).id })
            .put("baseId", tool.baseId).put("name", tool.name).put("prefix", tool.prefix)

    internal fun mutateLatest(file: File, mutation: (JSONObject) -> Unit) = synchronized(cacheLock) {
        val latest = readJson(file)
        mutation(latest)
        RepositorySources.atomicWrite(file, latest.toString().toByteArray(Charsets.UTF_8))
    }

    internal fun record(
        context: Context,
        tool: Tool,
        dir: String,
        asset: Asset,
        generation: Long? = null,
        source: RepositorySources.Source? = null,
        cancelled: BooleanSupplier? = null,
    ): Boolean {
        val tag = asset.tag
        removeLock.lock()
        try {
            val published = existingPlacement(context, dir) ?: return false
            if (requiresPreparation(published) || !adoptedPlacementMatches(context, dir, tool, asset)) return false
            val marker = File(published, PUBLICATION_PENDING)
            if (present(marker) && !Files.isRegularFile(marker.toPath(), LinkOption.NOFOLLOW_LINKS)) return false
            val recorded = whileRegistrationCurrent(context, tool, published, false, generation, source, cancelled) {
                val file = File(published, ".droiddeck-source.json")
                val receipt = JSONObject(file.readText())
                // One atomic record is authoritative for both Android and the guest, including
                // a directory adopted from a different release of the same archive.
                receipt.put("tag", tag).put("tagRecorded", true)
                    .put("name", asset.name).put("releaseId", asset.releaseId).put("assetId", asset.assetId)
                RepositorySources.atomicWrite(file, receipt.toString().toByteArray(Charsets.UTF_8))
                // A crash before this unlink leaves the exact same receipt available for retry.
                Files.deleteIfExists(marker.toPath())
                true
            }
            if (!recorded) return false
            record(context, tool, dir, tag)
        } catch (error: Exception) {
            Log.w(TAG, "record registered build $dir", error)
            return false
        } finally {
            removeLock.unlock()
        }
        return true
    }

    internal fun record(context: Context, tool: Tool, dir: String, tag: String) {
        runCatching {
            mutateLatest(latestFile(context)) { recordLatest(it, tool, tag, System.currentTimeMillis()) }
        }.onFailure { Log.w(TAG, "record ${tool.id} $tag", it) }
        runCatching {
            synchronized(releasesLock) {
                val file = releasesFile(context)
                val releases = if (file.exists()) JSONObject(file.readText()) else JSONObject()
                dropMissing(context, releases)
                if (present(File(toolsDir(context), dir))) releases.put(dir, tag)
                RepositorySources.atomicWrite(file, releases.toString().toByteArray(Charsets.UTF_8))
                publishBuilds(context)
            }
        }.onFailure { Log.w(TAG, "record installed build $dir", it) }
    }

    private val releasesLock = Any()

    private fun dropMissing(context: Context, releases: JSONObject): Boolean {
        val present = toolsDir(context).list()?.toSet() ?: return false
        val gone = releases.keys().asSequence().filter { it !in present }.toList()
        gone.forEach { releases.remove(it) }
        return gone.isNotEmpty()
    }

    private fun publishBuilds(context: Context) = synchronized(releasesLock) {
        if (toolsDir(context).list() != null) {
            val managed = tools.filter { it.id in REPLACED }.flatMap { installedByApp(context, it) }
            if (managed.isNotEmpty() || ProtonDefault.buildsPublished(context)) ProtonDefault.writeBuilds(context, managed)
        }
    }

    internal fun forgetDeleted(context: Context) {
        runCatching {
            synchronized(releasesLock) {
                val file = releasesFile(context)
                val releases = if (file.exists()) JSONObject(file.readText()) else JSONObject()
                if (dropMissing(context, releases)) RepositorySources.atomicWrite(file, releases.toString().toByteArray(Charsets.UTF_8))
                publishBuilds(context)
            }
        }.onFailure { Log.w(TAG, "forget deleted builds", it) }
    }

    private fun readJson(file: File): JSONObject =
        runCatching { JSONObject(FileUtils.readString(file) ?: "{}") }.getOrDefault(JSONObject())

    fun queued(context: Context, tool: Tool): Boolean =
        requestLines(context).any { requestFor(it, tool.id) }

    private fun requestFor(line: String, id: String): Boolean =
        line.trimStart().takeWhile { it != ' ' && it != '\t' } == id

    fun dropDeclinedRequests(context: Context) {
        tools.filter { declined(context, it.id) && queued(context, it) }.forEach { unqueue(context, it) }
    }

    fun unqueue(context: Context, tool: Tool) = removeQueuedRequest(requests(context), tool.id)

    @Synchronized
    internal fun removeQueuedRequest(file: File, id: String, write: (File, ByteArray) -> Unit = RepositorySources::atomicWrite): Boolean {
        if (Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return true
        if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return false
        return runCatching {
            val lines = file.readLines()
            val remaining = lines.filterNot { requestFor(it, id) }
            if (remaining.size == lines.size) return true
            if (remaining.isEmpty()) Files.deleteIfExists(file.toPath())
            else write(file, remaining.joinToString("\n", postfix = "\n").toByteArray(Charsets.UTF_8))
            Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS) || file.readLines().none { requestFor(it, id) }
        }.onFailure { Log.w(TAG, "remove queued request for $id", it) }.getOrDefault(false)
    }

    fun remove(context: Context, tool: Tool, dir: String? = null) {
        val name = if (dir != null) dir.takeIf { it in installedAll(context, tool) } ?: return else installed(context, tool) ?: return
        deleteTool(context, name)
    }

    // Cancel only this unfinished placement. Never turn a stale dialog into removal of a committed tool.
    internal fun cancelPending(context: Context, tool: Tool, directory: String): Boolean {
        if (!installLock.tryLock()) return false
        try {
            if (installInProgress || prefetching || !removeLock.tryLock()) return false
            try {
                val pending = pendingPlacement(context, tool)?.takeIf { it.directory == directory } ?: return false
                val placed = existingPlacement(context, directory) ?: return false
                val trash = File(toolsDir(context), REMOVED)
                if (!realDirectory(trash) && !trash.mkdir()) return false
                val detached = File(trash, directory)
                synchronized(SessionState.startLock) {
                    if (SessionState.running || SessionState.guestPid > 1 || heldBySave(context) ||
                        SessionState.phase !in setOf(SessionPhase.IDLE, SessionPhase.FAILED) ||
                        present(detached) || !registrationPending(placed) ||
                        !adoptedPlacementMatches(context, directory, pending.selected, pending.asset)) return false
                    // Keep Retry and Cancel available until both sources of automatic work are cleared.
                    if (!unqueue(context, tool)) return false
                    val cancellation = choices(context).edit().putString("${tool.id}.cancelledTag", pending.asset.tag)
                    if (tool.id in setOf(OWN, ANTICHEAT) && installedAll(context, tool).isEmpty()) {
                        cancellation.putBoolean("${tool.id}.declined", true)
                    }
                    if (!cancellation.commit()) return false
                    Files.move(placed.toPath(), detached.toPath(), StandardCopyOption.ATOMIC_MOVE)
                }
                // If cleanup is interrupted, cleanRemoved handles the detached tree on the next pass.
                deleteTree(detached, null)
                return true
            } finally {
                removeLock.unlock()
            }
        } finally {
            installLock.unlock()
        }
    }

    internal fun cleanRemoved(context: Context, cancelled: BooleanSupplier? = null) {
        cleanRemoved(context, cancelled, ::forgetDetached)
    }

    internal fun cleanRemovedForTest(context: Context, forget: (Context, String) -> Boolean) {
        cleanRemoved(context, null, forget)
    }

    private fun cleanRemoved(
        context: Context, cancelled: BooleanSupplier?, forget: (Context, String) -> Boolean,
    ) {
        if (SessionState.running || cancelled?.asBoolean == true) return
        if (!acquireProtonInstallLock(removeLock, cancelled)) return
        try {
            if (SessionState.running || cancelled?.asBoolean == true) return
            val tools = toolsDir(context)
            val trash = File(tools, REMOVED)
            if (Files.isSymbolicLink(trash.toPath())) return
            for (doomed in trash.listFiles().orEmpty()) {
                if (SessionState.running || cancelled?.asBoolean == true) return
                if (present(File(tools, doomed.name)) || forget(context, doomed.name)) {
                    deleteTree(doomed, cancelled)
                }
            }
            if (trash.list()?.isEmpty() == true) trash.delete()
        } finally {
            removeLock.unlock()
        }
    }

    private fun present(file: File): Boolean = file.exists() || Files.isSymbolicLink(file.toPath())

    private fun forgetDetached(context: Context, name: String): Boolean =
        runCatching { ComponentsManager.forgetProton(context, name) }
            .onFailure { Log.w(TAG, "clean up components of $name", it) }
            .getOrDefault(false)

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
            val trash = File(tools, REMOVED)
            if (Files.isSymbolicLink(trash.toPath())) return false
            val doomed = File(trash, name)
            if (present(dir)) {
                if (SessionState.running || !trash.isDirectory && !trash.mkdirs()) return false
                if (present(doomed)) {
                    delete(doomed)
                    if (present(doomed)) return false
                }
                val detached = synchronized(SessionState.startLock) { !SessionState.running && dir.renameTo(doomed) }
                if (!detached) return false
            } else if (!present(doomed)) {
                return true
            }
            forgetDeleted(context)
            if (SessionState.running || !forgetDetached(context, name)) return false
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
            mutateLatest(latestFile(context)) { latest ->
                latest.put(tool.id, latestEntry(tool, tag, System.currentTimeMillis()))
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
        val officialArm64 = tool.id == OWN && tool.baseId == OWN &&
            tool.sourceId.ifEmpty { RepositorySources.source(tool.repo).id } == ownSourceId
        replacing = true
        try {
            if (runCatching { publishBuilds(context) }
                    .onFailure { Log.w(TAG, "installed builds", it) }.isFailure) return
            for (old in older.asReversed()) {
                if (SessionState.running || heldBySave(context)) break
                if (runCatching { ComponentsManager.carryOver(context, old, newest) }.onFailure { Log.w(TAG, "components of $old", it) }.isFailure) continue
                if (runCatching { keepUserSettings(context, old, newest) }.onFailure { Log.w(TAG, "user settings of $old", it) }.isFailure) continue
                if (runCatching { ProtonDefault.moveGames(context, setOf(old), newest) }.onFailure { Log.w(TAG, "per-game picks of $old", it) }.isFailure) continue
                if (runCatching { ProtonDefault.moveDefault(context, setOf(old), newest, officialArm64) }
                        .onFailure { Log.w(TAG, "default pick of $old", it) }.isFailure) continue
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
        displayTools(context).filter { it.baseId in REPLACED }
            .flatMapTo(HashSet()) { installedByApp(context, it).dropLast(1) }

    fun tidy(context: Context) {
        cleanRemoved(context)
        for (tool in displayTools(context).filter { it.baseId in REPLACED }) {
            replaceOlder(context, tool)
        }
    }

    fun awaitReplacement(timeoutMs: Long) {
        val until = System.currentTimeMillis() + timeoutMs
        while (replacing && System.currentTimeMillis() < until) {
            try { Thread.sleep(50) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return }
        }
    }

    fun install(context: Context, tool: Tool, cancelled: BooleanSupplier? = null,
                startingSession: Boolean = false, retryDirectory: String? = null,
                onProgress: (String, Int) -> Unit): String? {
        if (!acquireProtonInstallLock(installLock, cancelled)) return context.getString(R.string.pextra_interrupted)
        var attempted = false
        var succeeded = false
        return try {
            if (installInProgress || prefetching) return context.getString(R.string.pextra_busy)
            if (startingSession && installed(context, tool) != null && pendingPlacement(context, tool) == null) return null
            attempted = true
            installInProgress = true
            try {
                installNow(context, tool, cancelled, startingSession, retryDirectory, onProgress).also { succeeded = it == null }
            } catch (error: Exception) {
                Log.w(TAG, "install ${tool.id}", error)
                GitHubArtifacts.failureMessage(context, error)
            } finally { installInProgress = false }
        } finally {
            installLock.unlock()
            if (attempted && !startingSession) runCatching {
                resumeUpscalerMoves(context, tool, retryDirectory, succeeded)
            }
        }
    }

    internal fun resumeUpscalerMoves(context: Context, tool: Tool, retryDirectory: String?, succeeded: Boolean) {
        // A local retry must not trigger a download. Only wake queued moves
        // once the official Bionic build they use has finished registration.
        if (retryDirectory != null && (!succeeded || tool.id != BIONIC ||
                installed(context, tools.first { it.id == BIONIC }) == null)) return
        UpscaleRunner.retryIfFree(context)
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

    internal fun archiveFile(downloads: File, asset: Asset): File {
        val identity = asset.sha256 ?: RepositorySources.digest(
            "${asset.repository}:${asset.releaseId}:${asset.assetId}:${asset.name}:${asset.size}",
        )
        return File(downloads, "$identity-${asset.sourceId}.tar")
    }

    internal fun reusableArchives(
        downloads: File, source: RepositorySources.Source, releases: List<GitHubArtifacts.Release>,
    ): Set<File> = releases.flatMap { release ->
        release.assets.filter { candidate ->
            if (source.repository in sourceBuiltIns()) {
                tools.filter { it.repo == source.repository }.any { matchesAsset(it, candidate.name) }
            } else Regex("(?i).+\\.tar\\.(gz|xz)$").matches(candidate.name)
        }.map { candidate ->
            archiveFile(downloads, Asset(
                release.tag, candidate.name, candidate.url, null, candidate.size,
                candidate.sha256.ifEmpty { null }, source.id, source.repository, source.repositoryId ?: 0,
                release.id, candidate.id,
            ))
        }
    }.toSet()

    internal fun expireSourceArchives(downloads: File, sourceId: String, keep: Set<File>) {
        if (!Regex("[0-9a-f]{64}").matches(sourceId) || !installLock.tryLock()) return
        try {
            val suffix = "-$sourceId.tar"
            val kept = keep.mapTo(HashSet()) { it.absoluteFile }
            downloads.listFiles().orEmpty().asSequence().filter(File::isFile)
                .map { File(it.path.removeSuffix(".resume.properties")) }.distinct()
                .filter { it.name.length == 64 + suffix.length && it.name.endsWith(suffix) &&
                    it.name.take(64).all { character -> character in '0'..'9' || character in 'a'..'f' } }
                .filterNot { it.absoluteFile in kept }
                .forEach(Downloader::clearPartial)
        } finally {
            installLock.unlock()
        }
    }

    internal fun sha512FromSidecar(text: String, archiveName: String): String? {
        val row = Regex("(?i)^([0-9a-f]{128})[ \\t]+[*]?(.+)$")
        val matches = text.lineSequence().map { it.trimEnd('\r') }.mapNotNull(row::matchEntire)
            .filter { it.groupValues[2] == archiveName }.map { it.groupValues[1] }.toList()
        return matches.singleOrNull()
    }

    internal fun verifyArchive(
        context: Context, tool: Tool, asset: Asset, archive: File, cancelled: BooleanSupplier?,
    ): Pair<Asset?, String?> {
        asset.sha256?.let { expected ->
            return if (expected.equals(Hashes.sha256(archive), ignoreCase = true)) asset to null
            else null to context.getString(R.string.pextra_checksum_mismatch)
        }
        val checksum = asset.checksumAsset
        if (checksum == null || asset.sha512 != checksum.url) {
            return null to context.getString(R.string.pextra_no_checksum, tool.name, asset.tag)
        }
        val source = RepositorySources.source(asset.repository).copy(repositoryId = asset.repositoryId)
        val sidecar = runCatching {
            GitHubArtifacts.readBuiltInChecksum(source, sourceBuiltIns(), asset.tag, checksum, cancelled)
        }
        if (cancelled?.asBoolean == true) return null to context.getString(R.string.pextra_interrupted)
        val bytes = sidecar.getOrElse { error ->
            if (GitHubArtifacts.isRateLimited(error)) return null to GitHubArtifacts.failureMessage(context, error)
            return null to context.getString(R.string.pextra_checksum_unreadable)
        }
        val expected = sha512FromSidecar(bytes.toString(Charsets.UTF_8), asset.name)
            ?: return null to context.getString(R.string.pextra_checksum_unreadable)
        if (!expected.equals(Hashes.sha512(archive), ignoreCase = true)) {
            return null to context.getString(R.string.pextra_checksum_mismatch)
        }
        return asset.copy(sha256 = Hashes.sha256(archive)) to null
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
        val archive = archiveFile(downloads, asset)
        if (asset.size > 0 && archive.length() > asset.size) archive.delete()
        val missing = (asset.size - Downloader.completedBytes(archive, asset.sha256)).coerceAtLeast(0L)
        if (StatFs(context.filesDir.path).availableBytes < NEED_BYTES + missing) return context.getString(R.string.pextra_no_space, tool.name)
        var problem = fetchArchive(context, tool, asset, archive, onProgress)
        if (!RepositorySources.isCurrent(context, SOURCE_SCOPE, sourceBuiltIns(), asset.sourceId, generation)) {
            FileUtils.delete(archive)
            return "Proton source changed while downloading"
        }
        if (problem == null && archive.length() == asset.size) {
            onProgress(context.getString(R.string.pextra_verifying), -1)
            val (verified, verificationProblem) = verifyArchive(context, tool, asset, archive, null)
            problem = verificationProblem
            checkedArchive = verified?.let { fingerprint(archive) }
            checkedDigest = verified?.sha256
        } else {
            checkedArchive = null
            checkedDigest = null
        }
        return problem
    }

    private fun installNow(context: Context, tool: Tool, cancelled: BooleanSupplier?,
                           startingSession: Boolean, retryDirectory: String?, onProgress: (String, Int) -> Unit): String? {
        if (SessionState.running) return context.getString(R.string.pextra_stop_session)
        if (!LinuxRuntime.isInstalled(context)) return context.getString(R.string.user_apps_runtime_required)
        cleanRemoved(context, cancelled)
        if (cancelled?.asBoolean == true) return context.getString(R.string.pextra_interrupted)

        // Revalidate the exact local placement under the install lock. A stale Retry must never start a download.
        val pending = pendingPlacement(context, tool)
        if (retryDirectory != null && pending?.directory != retryDirectory) {
            return context.getString(R.string.pextra_could_not_install, tool.name)
        }
        if (pending != null) {
            if (cancelled?.asBoolean == true) return context.getString(R.string.pextra_interrupted)
            prepareGuest(context)
            onProgress(context.getString(R.string.pextra_installing, pending.selected.name), -1)
            // Like startup, local retries defer optional sync-pack downloads.
            return finishPlacement(
                context, tool, pending.selected, pending.directory, pending.asset, startingSession || retryDirectory != null,
                pending.sourceGeneration, pending.source, allowCommittedAdoption = true, cancelled = cancelled,
            )
        }
        if (!offered(context, tool)) return context.getString(R.string.pextra_no_release, tool.name, tool.arch)
        val sourceGeneration = RepositorySources.generation(context, SOURCE_SCOPE, sourceBuiltIns())
        if (cancelled?.asBoolean == true) return context.getString(R.string.pextra_interrupted)
        val listedAsset = findLatestAsset(context, tool, cancelled)
        if (cancelled?.asBoolean == true) return context.getString(R.string.pextra_interrupted)
        if (listedAsset == null) return context.getString(R.string.pextra_no_release, tool.name, tool.arch)
        if (installedAlready(context, tool, listedAsset.tag)) {
            if (!RepositorySources.isCurrent(context, SOURCE_SCOPE, sourceBuiltIns(), listedAsset.sourceId, sourceGeneration)) {
                return "Proton source changed while checking"
            }
            settleLatest(context, selectedTool(tool, listedAsset), listedAsset.tag)
            unqueue(context, tool)
            return null
        }
        val downloads = File(context.filesDir, "proton-downloads").apply { mkdirs() }
        require(listedAsset.size in 1..(2L * 1024 * 1024 * 1024)) { "Proton archive has an invalid size" }
        val archive = archiveFile(downloads, listedAsset)
        if (archive.length() > listedAsset.size) archive.delete()
        val missing = (listedAsset.size - Downloader.completedBytes(archive, listedAsset.sha256)).coerceAtLeast(0L)
        if (StatFs(LinuxRuntime.rootDir(context).path).availableBytes < NEED_BYTES + missing) {
            return context.getString(R.string.pextra_no_space, tool.name)
        }

        val checked = checkedArchive == fingerprint(archive) && !checkedDigest.isNullOrEmpty() &&
            listedAsset.sha256 != null && checkedDigest.equals(listedAsset.sha256, ignoreCase = true)
        if (!checked) fetchArchive(context, tool, listedAsset, archive, onProgress, cancelled)?.let { return it }
        if (archive.length() != listedAsset.size) {
            if (archive.length() > listedAsset.size) {
                archive.delete()
                return context.getString(R.string.pextra_too_big)
            }
            return context.getString(R.string.pextra_incomplete)
        }

        onProgress(context.getString(R.string.pextra_verifying), -1)
        val asset = if (checked) listedAsset.copy(sha256 = checkedDigest) else {
            val (verified, problem) = verifyArchive(context, tool, listedAsset, archive, cancelled)
            if (verified == null) {
                if (problem != context.getString(R.string.pextra_interrupted) &&
                    problem != context.getString(R.string.sources_github_rate_limited)) archive.delete()
                return problem ?: context.getString(R.string.pextra_checksum_unreadable)
            }
            verified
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
            prepareGuest(context)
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
                if (freshPlacement) placed?.let { discardFreshPlacement(context, it) }
                "Proton source changed while installing"
            }
            else if (placed?.let { adoptedPlacementMatches(context, it, selected, asset) } != true) {
                if (freshPlacement) placed?.let { discardFreshPlacement(context, it) }
                "Installed Proton source receipt does not match this archive"
            }
            else {
                val directory = requireNotNull(placed)
                archive.delete()
                finishPlacement(
                    context, tool, selected, directory, asset, startingSession, sourceGeneration,
                    allowCommittedAdoption = !freshPlacement, cancelled = cancelled,
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "install ${tool.id}", e)
            e.message ?: context.getString(R.string.pextra_could_not_install, tool.name)
        }
    }

    internal data class PendingPlacement(
        val directory: String,
        val selected: Tool,
        val asset: Asset,
        val source: RepositorySources.Source,
        val sourceGeneration: Long,
    )

    private fun prepareGuest(context: Context) {
        LinuxRuntime.writeAccounts(context)
        SessionFiles.stage(context, LinuxRuntime.rootDir(context))
    }

    private fun finishPlacement(
        context: Context,
        tool: Tool,
        selected: Tool,
        directory: String,
        asset: Asset,
        startingSession: Boolean,
        expectedSourceGeneration: Long? = null,
        expectedSource: RepositorySources.Source? = null,
        allowCommittedAdoption: Boolean = false,
        cancelled: BooleanSupplier? = null,
    ): String? {
        val invalid = context.getString(R.string.pextra_could_not_install, selected.name)
        val initial = existingPlacement(context, directory) ?: return invalid
        val pending = requiresPreparation(initial)
        if (!pending && !allowCommittedAdoption) return invalid
        // The guest moves legacy marker-based placements here before asking for approval.
        val placed = if (pending) stagingPath(context, directory) ?: return invalid else initial
        if (!placementSourceCurrent(context, selected, expectedSourceGeneration, expectedSource)) {
            return "Proton source changed while installing"
        }
        if (cancelled?.asBoolean == true) return context.getString(R.string.pextra_interrupted)
        if (pending) {
            prepareRegistration(
                context, selected, placed, expectedSourceGeneration, expectedSource, cancelled,
            )?.let { return it }
        }
        val completed = commitRegistration(
            context, selected, placed, pending, expectedSourceGeneration, expectedSource, asset, cancelled,
        )
        if (!completed) {
            reconcilePendingRegistration(context)
            if (cancelled?.asBoolean == true) return context.getString(R.string.pextra_interrupted)
            return if (placementSourceCurrent(context, selected, expectedSourceGeneration, expectedSource)) {
                context.getString(R.string.pextra_could_not_install, selected.name)
            } else "Proton source changed while installing"
        }
        val published = publishAndRecord(
            context, selected, directory, asset, expectedSourceGeneration, expectedSource, cancelled,
        ) { publishCommittedTool(context, directory) }
        if (!published) {
            if (cancelled?.asBoolean == true) return context.getString(R.string.pextra_interrupted)
            return if (placementSourceCurrent(context, selected, expectedSourceGeneration, expectedSource)) invalid
                else "Proton source changed while installing"
        }
        unqueue(context, tool)
        choices(context).edit().remove("${tool.id}.cancelledTag").apply()
        if (tool.baseId in REPLACED) replaceOlder(context, selected)
        if (tool.id == OWN) ProtonOnCard.follow(context)
        if (!startingSession && EsyncPacks.enabled(context)) EsyncPacks.fetchInBackground(context, LinuxRuntime.rootDir(context))
        return null
    }

    private fun prepareRegistration(
        context: Context,
        selected: Tool,
        placed: File,
        expectedSourceGeneration: Long?,
        expectedSource: RepositorySources.Source?,
        cancelled: BooleanSupplier?,
    ): String? {
        val directory = placed.name
        val register = guestProcess(context, listOf(
            "/usr/local/bin/steam-compatibility", "/root/.local/share/Steam", "--require-extra", directory,
        )).start()
        var acknowledged = false
        var authorized = false
        register.outputStream.use { approval ->
            register.inputStream.bufferedReader().useLines { lines -> lines.forEach { line ->
                Log.i(TAG, line)
                if (line.startsWith("steam-compatibility: ready for ")) {
                    if (!authorized && line == "steam-compatibility: ready for $directory") {
                        authorized = whileRegistrationCurrent(
                            context, selected, placed, true, expectedSourceGeneration, expectedSource, cancelled,
                        ) {
                            approval.write("authorize $directory\n".toByteArray(Charsets.UTF_8))
                            approval.flush()
                            true
                        }
                    }
                    // A denied or mismatched prompt gets EOF. Never wait on the guest with a policy lock held.
                    approval.close()
                }
                if (line == "steam-compatibility: registration prepared for $directory") acknowledged = true
            } }
        }
        val status = register.waitFor()
        // Registration may finish while a startup stop request is in flight.  Do not
        // publish the tool from this attempt; leave the private tree for a retry.
        if (cancelled?.asBoolean == true) {
            reconcilePendingRegistration(context)
            return context.getString(R.string.pextra_interrupted)
        }
        if (!authorized && !placementSourceCurrent(context, selected, expectedSourceGeneration, expectedSource)) {
            reconcilePendingRegistration(context)
            return "Proton source changed while installing"
        }
        if (status != 0) {
            reconcilePendingRegistration(context)
            return context.getString(R.string.pextra_install_failed, selected.name, status)
        }
        if (!authorized || !acknowledged) {
            reconcilePendingRegistration(context)
            return context.getString(R.string.pextra_could_not_install, selected.name)
        }
        return null
    }

    internal fun publishAndRecord(
        context: Context,
        selected: Tool,
        directory: String,
        asset: Asset,
        generation: Long?,
        source: RepositorySources.Source?,
        cancelled: BooleanSupplier?,
        publish: () -> Boolean,
    ): Boolean {
        val confirmed = retryPublication {
            cancelled?.asBoolean != true && placementSourceCurrent(context, selected, generation, source) && publish()
        }
        if (!confirmed || !record(context, selected, directory, asset, generation, source, cancelled)) return false
        discardRepairBackup(context, directory)
        return true
    }

    private fun publishCommittedTool(context: Context, directory: String): Boolean {
        // The directory has passed the final Stop and policy checks. An interrupted
        // catalog write must not unqueue this install or retire its predecessor.
        val guest = guestProcess(context, listOf(
            "/usr/local/bin/steam-compatibility", "/root/.local/share/Steam", "--require-extra", directory,
        )).start()
        guest.outputStream.close()
        var confirmed = false
        guest.inputStream.bufferedReader().useLines { lines -> lines.forEach { line ->
            Log.i(TAG, line)
            if (line == "steam-compatibility: registration confirmed for $directory") confirmed = true
        } }
        return guest.waitFor() == 0 && confirmed
    }

    internal fun retryPublication(publish: () -> Boolean): Boolean {
        repeat(2) {
            try {
                if (publish()) return true
            } catch (e: java.io.IOException) {
                Log.w(TAG, "publish committed Proton tool", e)
            }
        }
        return false
    }

    internal fun commitRegistration(
        context: Context,
        selected: Tool,
        placed: File,
        pending: Boolean,
        expectedSourceGeneration: Long?,
        expectedSource: RepositorySources.Source?,
        asset: Asset,
        cancelled: BooleanSupplier?,
    ): Boolean = whileRegistrationCurrent(
        context, selected, placed, pending, expectedSourceGeneration, expectedSource, cancelled,
    ) {
        if (!usable(placed) || !adoptedPlacementMatches(context, placed.name, selected, asset)) {
            return@whileRegistrationCurrent false
        }
        if (!pending) return@whileRegistrationCurrent true
        val published = File(toolsDir(context), placed.name)
        // The tree becomes visible atomically with its unfinished status, even on process loss.
        val marker = File(placed, PUBLICATION_PENDING)
        if (!present(marker)) Files.createFile(marker.toPath())
        if (!Files.isRegularFile(marker.toPath(), LinkOption.NOFOLLOW_LINKS) ||
            present(published) || cancelled?.asBoolean == true) return@whileRegistrationCurrent false
        Files.move(placed.toPath(), published.toPath(), StandardCopyOption.ATOMIC_MOVE)
        true
    }

    internal fun whileRegistrationCurrent(
        context: Context,
        selected: Tool,
        placed: File,
        pending: Boolean,
        generation: Long?,
        source: RepositorySources.Source?,
        cancelled: BooleanSupplier?,
        action: () -> Boolean,
    ): Boolean = runCatching {
        fun guarded(): Boolean {
            if (existingPlacement(context, placed.name) != placed) return false
            if (pending != (placed.parentFile == File(toolsDir(context), PENDING_DIR))) return false
            if (present(File(placed, REGISTRATION_PENDING)) || present(File(placed, PENDING_COMPAT))) return false
            val descriptor = File(placed, "compatibilitytool.vdf")
            if (!Files.isRegularFile(descriptor.toPath(), LinkOption.NOFOLLOW_LINKS) || descriptor.length() == 0L) return false
            if (cancelled?.asBoolean == true) return false
            return action()
        }
        when {
            source != null && generation != null -> RepositorySources.whileListedCurrent(
                context, SOURCE_SCOPE, sourceBuiltIns(), source, generation,
            ) { guarded() }
            generation != null -> RepositorySources.whileCurrent(
                context, SOURCE_SCOPE, sourceBuiltIns(), selected.sourceId, generation,
            ) { guarded() }
            else -> guarded()
        }
    }.getOrDefault(false)

    private fun placementSourceCurrent(
        context: Context,
        selected: Tool,
        generation: Long?,
        source: RepositorySources.Source?,
    ): Boolean = when {
        generation == null -> true
        source != null -> RepositorySources.isListedCurrent(
            context, SOURCE_SCOPE, sourceBuiltIns(), source, generation,
        )
        else -> RepositorySources.isCurrent(
            context, SOURCE_SCOPE, sourceBuiltIns(), selected.sourceId, generation,
        )
    }

    private fun reconcilePendingRegistration(context: Context) {
        runCatching {
            val process = guestProcess(context, listOf(
                "/usr/local/bin/steam-compatibility", "/root/.local/share/Steam",
            )).start()
            process.inputStream.bufferedReader().useLines { lines -> lines.forEach { Log.i(TAG, it) } }
            require(process.waitFor() == 0)
        }.onFailure { Log.w(TAG, "hide pending Proton registration", it) }
    }

    internal fun pendingPlacement(context: Context, tool: Tool): PendingPlacement? {
        val (sourceGeneration, sourceRows) = RepositorySources.listedWithGeneration(
            context, SOURCE_SCOPE, sourceBuiltIns(),
        )
        val sources = sourceRows.associateBy { it.id }
        return receiptDirectories(context).asSequence().mapNotNull { directory ->
            if (!registrationPending(directory)) return@mapNotNull null
            val receipt = readJson(File(directory, ".droiddeck-source.json"))
            val source = sources[receipt.optString("sourceId")] ?: return@mapNotNull null
            if (source.repository != receipt.optString("repository") ||
                source.repositoryId != receipt.optLong("repositoryId").takeIf { it > 0L } ||
                receipt.optString("toolId") != tool.id ||
                receipt.optString("baseId") != tool.baseId) return@mapNotNull null
            val sha = receipt.optString("sha256").takeIf { it.matches(Regex("[0-9a-f]{64}")) }
                ?: return@mapNotNull null
            val tag = receipt.optString("tag").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val selected = tool.copy(
                name = receipt.optString("toolName", tool.name),
                prefix = receipt.optString("toolPrefix", tool.prefix),
                sourceId = source.id,
            )
            val asset = Asset(
                tag = tag,
                name = receipt.optString("name"),
                url = "",
                sha512 = null,
                size = 0,
                sha256 = sha,
                sourceId = source.id,
                repository = source.repository,
                repositoryId = source.repositoryId ?: return@mapNotNull null,
                releaseId = receipt.optLong("releaseId"),
                assetId = receipt.optLong("assetId"),
                toolName = selected.name,
                toolPrefix = selected.prefix,
            )
            if (!adoptedPlacementMatches(context, directory.name, selected, asset)) return@mapNotNull null
            PendingPlacement(directory.name, selected, asset, source, sourceGeneration)
        }.maxWithOrNull { a, b ->
            compareVersions(a.asset.tag, b.asset.tag).takeIf { it != 0 }
                ?: a.directory.compareTo(b.directory)
        }
    }

    internal fun selectedTool(tool: Tool, asset: Asset): Tool = tool.copy(
        name = asset.toolName.ifEmpty { tool.name }, prefix = asset.toolPrefix.ifEmpty { tool.prefix },
        sourceId = asset.sourceId,
    )

    internal fun placementIdentity(tool: Tool, asset: Asset): String =
        "${asset.sourceId}-${asset.sha256}-${RepositorySources.digest("${tool.id}:${tool.prefix}")}"

    internal fun adoptedPlacementMatches(context: Context, directory: String, tool: Tool, asset: Asset): Boolean {
        val installed = existingPlacement(context, directory) ?: return false
        fun regular(name: String): File {
            val file = File(installed, name)
            require(file.isFile && !Files.isSymbolicLink(file.toPath()) &&
                file.canonicalFile.parentFile == installed.canonicalFile)
            return file
        }
        return runCatching {
            val command = entryPoint(regular("toolmanifest.vdf")) ?: return@runCatching false
            require(runnable(installed, command))
            val wrappers = setOf("droiddeck-proton-wrap", "bannerlator-proton-wrap")
            val backup = listOf("toolmanifest.vdf.droiddeck-orig", "toolmanifest.vdf.bannerlator-orig")
                .firstOrNull { present(File(installed, it)) }
            if (backup != null) {
                val originalCommand = entryPoint(regular(backup)) ?: return@runCatching false
                require(originalCommand !in wrappers && runnable(installed, originalCommand))
            } else require(command !in wrappers)
            val configName = if (registrationPending(installed) && present(File(installed, PENDING_COMPAT))) {
                PENDING_COMPAT
            } else "compatibilitytool.vdf"
            val config = FileUtils.readString(regular(configName)) ?: return@runCatching false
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

    internal fun findLatestAsset(context: Context, tool: Tool, cancelled: BooleanSupplier? = null): Asset? {
        if (!offered(context, tool)) return null
        val source = RepositorySources.visible(context, SOURCE_SCOPE, sourceBuiltIns()).firstOrNull {
            (tool.sourceId.isNotEmpty() && it.id == tool.sourceId) || (tool.sourceId.isEmpty() && it.repository == tool.repo)
        } ?: return null
        return try {
            if (tool.baseId != "manifest" && allowsUndigested(source)) {
                return GitHubArtifacts.firstBuiltInMatch(
                    context, SOURCE_SCOPE, sourceBuiltIns(), source, RELEASE_PAGES, cancelled = cancelled,
                ) { bound, page -> pickAsset(tool, bound, page) }
            }
            val releases = GitHubArtifacts.refreshReleases(
                context, SOURCE_SCOPE, sourceBuiltIns(), source, maxPages = RELEASE_PAGES, cancelled = cancelled,
            )
            val bound = RepositorySources.visible(context, SOURCE_SCOPE, sourceBuiltIns()).single { it.id == source.id }
            val selected = if (tool.baseId == "manifest") pickManifest(context, tool, bound, releases, cancelled)
                else pickAsset(tool, bound, releases)
            if (selected != null) {
                val downloads = File(context.filesDir, "proton-downloads")
                expireSourceArchives(downloads, source.id, reusableArchives(downloads, bound, releases))
            }
            selected
        } catch (e: Exception) {
            if (cancelled?.asBoolean == true) return null
            Log.w(TAG, "release metadata for ${tool.id}", e)
            if (GitHubArtifacts.isRateLimited(e)) throw e
            null
        }
    }

    internal fun pickAsset(
        tool: Tool,
        source: RepositorySources.Source,
        releases: List<GitHubArtifacts.Release>,
    ): Asset? {
        for (release in releases) {
            if (release.prerelease && !tool.prereleases) continue
            if (source.repository !in sourceBuiltIns() &&
                (release.assets.any { it.name in MANIFEST_NAMES } || release.rejectedAssetNames.any { it in MANIFEST_NAMES })) {
                continue
            }
            val archives = release.assets.filter { matchesAsset(tool, it.name) }
            val archive = archives.filter { it.sha256.isNotEmpty() }.minByOrNull { it.name }
                ?: archives.takeIf { allowsUndigested(source) }
                    ?.filter { it.sha256.isEmpty() }?.sortedBy { it.name }?.firstOrNull { candidate ->
                    sha512Sidecar(release, candidate) != null
                }
                ?: continue
            val checksum = if (archive.sha256.isEmpty()) sha512Sidecar(release, archive) else null
            return Asset(release.tag, archive.name, archive.url, checksum?.url, archive.size,
                archive.sha256.ifEmpty { null },
                source.id, source.repository, source.repositoryId ?: 0, release.id, archive.id,
                checksumAsset = checksum)
        }
        return null
    }

    private fun allowsUndigested(source: RepositorySources.Source): Boolean =
        source.repository in sourceBuiltIns() && source.id == RepositorySources.source(source.repository).id

    private fun sha512Sidecar(
        release: GitHubArtifacts.Release, archive: GitHubArtifacts.Asset,
    ): GitHubArtifacts.Asset? {
        val name = archive.name.substringBefore(".tar") + ".sha512sum"
        return release.assets.singleOrNull { it.name.equals(name, ignoreCase = true) }
    }

    private val MANIFEST_NAMES = setOf("droiddeck-component-proton.json", "droiddeck-proton.json")

    private fun matchesAsset(tool: Tool, name: String): Boolean =
        tool.assetPattern.containsMatchIn(name) &&
            (tool.repo in sourceBuiltIns() || name.startsWith(tool.prefix))

    internal fun pickManifest(
        context: Context,
        tool: Tool,
        source: RepositorySources.Source,
        releases: List<GitHubArtifacts.Release>,
        cancelled: BooleanSupplier? = null,
    ): Asset? {
        for (release in releases) {
            if (release.prerelease) continue
            if (release.rejectedAssetNames.any { it in MANIFEST_NAMES }) {
                throw IllegalArgumentException("Proton manifest asset has no valid SHA-256 digest")
            }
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

    internal fun releasesForRemoval(
        tool: Tool,
        repositoryId: Long? = null,
        fetch: (Int) -> JSONArray? = { page ->
            val id = requireNotNull(repositoryId).also { require(it > 0) }
            val url = "https://api.github.com/repositories/$id/releases?per_page=$RELEASE_PAGE_SIZE&page=$page"
            val expected = URI(url)
            JSONArray(GitHubArtifacts.fetch(url, 2 * 1024 * 1024) { it == expected }.toString(Charsets.UTF_8))
        },
    ): ReleaseFetch? = releasesResult(tool, fetch, stopAtStable = false)

    internal fun releaseGone(
        repositoryId: Long,
        tag: String,
        probe: (URI) -> Unit = { expected ->
            GitHubArtifacts.fetch(expected.toString(), 2 * 1024 * 1024) { it == expected }
        },
    ): Boolean {
        require(repositoryId > 0)
        val encodedTag = java.net.URLEncoder.encode(tag, "UTF-8").replace("+", "%20")
        val url = "https://api.github.com/repositories/$repositoryId/releases/tags/$encodedTag"
        val expected = URI(url)
        return try {
            probe(expected)
            false
        } catch (error: GitHubArtifacts.HttpException) {
            error.status == 404 || error.status == 410
        } catch (error: Exception) {
            Log.w(TAG, "release tag probe for repository $repositoryId", error)
            false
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
                Asset(release.optString("tag_name"), name, url, checksum, archive.optLong("size", 0L),
                    Hashes.githubSha256(archive.optString("digest")),
                    releaseName = release.optString("name").ifEmpty { release.optString("tag_name") })
            }
        }.let { found -> if (requireChecksum) found.firstOrNull { it.sha256 != null || it.sha512 != null } else found.firstOrNull() }
    } catch (e: Exception) {
        Log.w(TAG, "release metadata for ${tool.id}", e)
        null
    }

    private fun requestLines(context: Context): List<String> =
        FileUtils.readString(requests(context))?.lines()?.filter { it.isNotBlank() } ?: emptyList()
}
