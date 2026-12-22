package com.droiddeck.launcher.session

import com.droiddeck.launcher.core.Hashes
import com.droiddeck.launcher.R
import android.content.Context
import android.util.Log
import android.util.AtomicFile
import com.droiddeck.launcher.core.Downloader
import com.droiddeck.launcher.core.ResumableDownloads
import com.droiddeck.launcher.core.FileUtils
import com.droiddeck.launcher.core.GameEnvironment
import com.droiddeck.launcher.artifact.GitHubArtifacts
import com.droiddeck.launcher.artifact.RepositorySources
import com.droiddeck.launcher.gpu.AppVulkan
import com.droiddeck.launcher.gpu.GpuInfo
import com.droiddeck.launcher.gpu.SystemVulkanDriver
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.github.luben.zstd.ZstdInputStream
import com.github.luben.zstd.ZstdOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.TreeMap

object ComponentsManager {
    private const val TAG = "Components"
    internal const val DD_COMPONENTS = "droid-deck/droiddeck-components"
    internal const val DD_NIGHTLY = "linux-nightly"
    internal const val DD_BIONIC = "bionic-stable"
    /** FEX for original Xbox games on DroidDeck-Bionic: kept apart from [DD_BIONIC] so automatic FEX updates never pick it. */
    internal const val DD_XBOX = "bionic-xbox"
    private val RELEASES = linkedMapOf(
        "FexCore-Linux" to "fex",
        "Dxvk-Linux" to "dxvk",
        "Dxvk-arm64ec-Linux" to "dxvk",
        "Dxvk-gplasync-Linux" to "dxvk",
        "Vkd3d-proton-Linux" to "vkd3d",
    )
    private val NIGHTLY_PREFIXES = linkedMapOf("DD-dxvk-" to "dxvk", "DD-vkd3d-proton-" to "vkd3d", "DD-FEXCore-" to "fex")
    private val DOWNLOAD_REPOS = listOf(DD_COMPONENTS)
    private val TYPES = mapOf("FEXCore-Linux" to "fex", "FEXCore-Bionic" to "fex", "DXVK-Linux" to "dxvk", "VKD3D-Linux" to "vkd3d")
    private val TYPE_OF = mapOf("fex" to "FEXCore-Linux", "dxvk" to "DXVK-Linux", "vkd3d" to "VKD3D-Linux")
    val COMPONENTS = listOf("fex", "dxvk", "vkd3d")
    val LABEL = mapOf("fex" to "FEX", "dxvk" to "DXVK", "vkd3d" to "VKD3D-Proton")

    private const val WINE = "files/lib/wine"
    private val FEX_FILES = listOf(
        "$WINE/aarch64-windows/libarm64ecfex.dll",
        "$WINE/aarch64-windows/libwow64fex.dll",
        "$WINE/aarch64-unix/libarm64ecfex.so",
        "$WINE/aarch64-unix/libwow64fex.so",
    )
    private val COMP_DIR = mapOf("dxvk" to "$WINE/dxvk", "vkd3d" to "$WINE/vkd3d-proton")
    private val PE_ARCHES = listOf("aarch64-windows", "i386-windows")
    private val COMP_DLLS = mapOf(
        "dxvk" to setOf("d3d8.dll", "d3d9.dll", "d3d10.dll", "d3d10_1.dll", "d3d10core.dll", "d3d11.dll", "dxgi.dll"),
        "vkd3d" to setOf("d3d12.dll", "d3d12core.dll"),
    )
    private const val PLUGIN_DATA = "root/homebrew/data/decky-components-manager"

    data class Proton(val id: String, val name: String, val dir: File, val guestPath: String, val version: String, val valve: Boolean)
    data class Component(
        val detected: String,
        val detail: String,
        val inUse: String,
        val selected: String,
        val activeFile: String?,
        val queued: String?,
    )
    data class Original(val comp: String, val protonVersion: String, val label: String, val size: Long)
    data class Package(
        val file: String, val comp: String, val version: String, val description: String, val size: Long,
        val source: String? = null, val releaseName: String = file,
    )
    data class DownloadProgress(val file: String, val percent: Int)
    data class CatalogItem(
        val file: String,
        val comp: String,
        val release: String,
        val url: String,
        val size: Long,
        val digest: String,
        val sourceId: String = "",
        val repository: String = DD_COMPONENTS,
        val repositoryId: Long = 0,
        val releaseId: Long = 0,
        val assetId: Long = 0,
        val localFile: String = file,
    ) {
        val id: String get() = when {
            sourceId.isEmpty() -> file
            assetId == 0L -> "$comp:$sourceId:$release:$file:${digest.substringAfter(':')}"
            else -> "$comp:$sourceId:$assetId:${digest.substringAfter(':')}"
        }
    }
    data class ProtonView(
        val proton: Proton, val components: Map<String, Component>, val originals: List<Original>, val inUseByGame: Boolean,
        val reappliedAt: Long = 0,
        val sync: EsyncPacks.ToolState? = null,
    )
    data class Snapshot(val protons: List<ProtonView>, val packages: List<Package>)
    data class Catalog(
        val items: List<CatalogItem>, val fetchedAt: Long, val failed: List<String> = emptyList(),
        val rateLimited: Boolean = false,
        val rateLimitedComponents: Set<String> = emptySet(),
    )

    private val lock = Any()
    // Component state can consult repository policy; operations needing both locks take this one first.
    internal fun <T> withLock(action: () -> T): T = synchronized(lock) { action() }
    private const val MAX_WCP_BYTES = 2L * 1024 * 1024 * 1024
    private const val MAX_WCP_ENTRIES = 8192
    private const val MAX_WCP_FILE_BYTES = 512L * 1024 * 1024
    private const val MAX_WCP_EXPANDED_BYTES = 4L * 1024 * 1024 * 1024
    private const val MAX_PROFILE_BYTES = 256 * 1024
    private const val MAX_MANIFEST_BYTES = 256 * 1024

    @JvmStatic fun sourceScope(comp: String): String {
        require(comp in COMPONENTS) { "Unknown component source scope" }
        return "wcp/$comp"
    }

    @JvmStatic fun sourceBuiltIns(comp: String): List<String> {
        require(comp in COMPONENTS) { "Unknown component source scope" }
        return DOWNLOAD_REPOS
    }

    @JvmStatic fun sources(context: Context, comp: String): List<RepositorySources.Source> =
        RepositorySources.list(context, sourceScope(comp), sourceBuiltIns(comp))

    @JvmStatic fun saveSources(
        context: Context,
        comp: String,
        rows: List<RepositorySources.Source>,
    ): List<RepositorySources.Source> = RepositorySources.save(context, sourceScope(comp), sourceBuiltIns(comp), rows)


    private fun root(context: Context) = LinuxRuntime.rootDir(context)
    private fun steam(context: Context) = File(root(context), "root/.local/share/Steam")
    fun steamLogs(context: Context) = File(steam(context), "logs")
    private fun host(context: Context, guest: String) = File(root(context), guest.removePrefix("/"))
    private fun dataDir(context: Context) = File(context.filesDir, "components").apply { mkdirs() }
    private fun packagesDir(context: Context) = File(dataDir(context), "packages").apply { mkdirs() }
    private fun provenanceFile(packageFile: File) = File(packageFile.parentFile, packageFile.name + ".source.json")
    private fun originalsDir(context: Context) = File(dataDir(context), "originals").apply { mkdirs() }
    private fun stateFile(context: Context) = File(dataDir(context), "state.json")
    private fun legacyCatalogFile(context: Context) = File(dataDir(context), "catalog.json")
    private const val LAUNCH_DIR = "root/.local/share/droiddeck-components"
    private const val LEGACY_LAUNCH_DIR = "root/.local/share/bannerlator-components"
    internal fun launchDir(context: Context): File {
        migrateLaunchDir(context)
        return File(root(context), LAUNCH_DIR)
    }

    fun migrateLaunchDir(context: Context) = synchronized(lock) {
        val legacy = File(root(context), LEGACY_LAUNCH_DIR)
        val dir = File(root(context), LAUNCH_DIR)
        if (!legacy.isDirectory || dir.exists() || !legacy.renameTo(dir)) return@synchronized
        val desired = File(dir, "desired.tsv")
        val text = FileUtils.readString(desired) ?: return@synchronized
        val staged = File(dir, "desired.tsv.staged")
        if (!FileUtils.writeString(staged, text.replace("/$LEGACY_LAUNCH_DIR/", "/$LAUNCH_DIR/")) || !staged.renameTo(desired)) staged.delete()
    }

    fun safeName(s: String): String = s.replace(Regex("[^A-Za-z0-9._+-]+"), "_").trim('_').ifEmpty { "unnamed" }


    private fun pendingStateFile(context: Context) = File(dataDir(context), "state.pending.json")

    private fun loadState(context: Context): JSONObject {
        recoverState(context)
        return runCatching { JSONObject(stateFile(context).readText()) }.getOrElse { JSONObject() }.apply {
            if (!has("active")) put("active", JSONObject())
            if (!has("queued")) put("queued", JSONObject())
            if (!has("profiles")) put("profiles", JSONObject())
        }
    }

    private fun writeStateFile(file: File, text: String) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        try {
            writeSynced(tmp, text)
            check(tmp.renameTo(file)) { "Could not save component selections: ${file.name}" }
        } finally {
            tmp.delete()
        }
    }

    private fun writeSynced(file: File, text: String) {
        FileOutputStream(file).use {
            it.write(text.toByteArray(Charsets.UTF_8))
            it.fd.sync()
        }
    }

    private fun recoverState(context: Context) {
        val pending = pendingStateFile(context)
        if (!pending.exists()) return
        val transaction = JSONObject(pending.readText())
        val state = transaction.getJSONObject("state")
        val expected = transaction.getString("launchSha256")
        val published = File(launchDir(context), "desired.tsv")
        val staged = File(launchDir(context), "desired.tsv.tmp")
        if (!staged.exists() && published.isFile && Hashes.sha256(published) == expected) {
            writeStateFile(stateFile(context), state.toString(2))
            Log.i(TAG, "recovered published component selections")
        } else {
            Log.i(TAG, "discarded unpublished component selections")
        }
        check(pending.delete()) { "Could not finish component selection recovery" }
        if (staged.exists()) check(staged.delete()) { "Could not remove unpublished component selections" }
    }

    private fun saveState(context: Context, state: JSONObject, prepared: PreparedLaunchState = prepareLaunchState(context, state)) {
        val dir = launchDir(context)
        val tmp = File(dir, "desired.tsv.tmp")
        try {
            writeSynced(tmp, prepared.text)
            writeStateFile(pendingStateFile(context), JSONObject()
                .put("state", state)
                .put("launchSha256", Hashes.sha256(tmp))
                .toString())
            check(tmp.renameTo(File(dir, "desired.tsv"))) { "Could not publish component selections" }
            writeStateFile(stateFile(context), state.toString(2))
            check(pendingStateFile(context).delete()) { "Could not finish saving component selections" }
        } finally {
            if (!pendingStateFile(context).exists()) tmp.delete()
        }
        prepared.prune(dir)
    }

    internal fun trialFallbacks(context: Context): JSONObject? = synchronized(lock) {
      loadState(context).optJSONObject("trialFallbacks")
    }

    fun republish(context: Context, beforeGuest: Boolean = false): Boolean = synchronized(lock) {
      publishSelections(context, beforeGuest)
    }

    private fun publishSelections(context: Context, beforeGuest: Boolean = false, recovery: ArchiveRecovery? = null): Boolean {
        recoverState(context)
        val saved = stateFile(context)
        if (saved.exists() && runCatching { JSONObject(saved.readText()) }.isFailure) return false
        val state = loadState(context)
        val previous = state.toString()
        val prepared = prepareLaunchState(context, state, beforeGuest, recovery)
        val dir = launchDir(context)
        if ((FileUtils.readString(File(dir, "desired.tsv")) ?: "") == prepared.text) {
          if (previous != state.toString()) writeStateFile(saved, state.toString(2))
          prepared.prune(dir)
          return false
        }
        saveState(context, state, prepared)
        return true
    }

    private fun JSONObject.sub(key: String): JSONObject = optJSONObject(key) ?: JSONObject().also { put(key, it) }

    private fun rememberProfiledComponent(state: JSONObject, comp: String) {
        val profiled = state.optJSONArray("profiledComponents")?.let { values ->
            (0 until values.length()).mapNotNull { values.optString(it).takeIf(COMPONENTS::contains) }
        }.orEmpty().toMutableSet()
        if (profiled.add(comp)) state.put("profiledComponents", JSONArray(profiled.sorted()))
    }

    fun gameComponents(context: Context, scope: String): Map<String, String> = synchronized(lock) {
        val profile = loadState(context).sub("profiles").optJSONObject(scope) ?: return emptyMap()
        COMPONENTS.mapNotNull { comp -> profile.optString(comp).takeIf(String::isNotEmpty)?.let { comp to it } }.toMap()
    }

    fun setGameComponent(context: Context, scope: String, comp: String, file: String?) {
        setGameComponent(context, scope, comp, file) { runtimeManaged(context, it) }
        if (comp == "fex" && file != null) fetchFexTwin(context, safeName(file))
    }

    private val twinDownloads = HashSet<String>()

    private fun fetchFexTwin(context: Context, file: String) {
        val release = storedReleaseName(context, file)
        val twin = fexTwin(release) ?: return
        if (protons(context).all { fexFits(it.dir.name, release) }) return
        synchronized(lock) { if (storedFexRelease(context, twin) != null || !twinDownloads.add(twin)) return }
        val app = context.applicationContext
        Thread({
            try {
                runCatching {
                    val item = catalogItem(app, twin, fexReleaseTag(twin))
                    if (item == null) Log.i(TAG, "$twin is not listed")
                    else {
                        download(app, item) {}
                        republish(app)
                    }
                }.onFailure { Log.w(TAG, "download $twin", it) }
            } finally {
                synchronized(lock) { twinDownloads.remove(twin) }
            }
        }, "fex-twin").start()
    }

    internal fun setGameComponent(context: Context, scope: String, comp: String, file: String?, managed: (String) -> Boolean) = synchronized(lock) {
        require(scope.matches(Regex("[1-9][0-9]{0,9}")) && scope.toLong() <= 4294967295L)
        require(comp in COMPONENTS)
        if (file != null) requireSelectable(context, comp, managed)
        val state = loadState(context)
        val profiles = state.sub("profiles")
        val profile = profiles.optJSONObject(scope) ?: JSONObject().also { profiles.put(scope, it) }
        if (file == null) {
            if (profile.optString(comp).isNotEmpty()) rememberProfiledComponent(state, comp)
            profile.remove(comp)
            if (profile.length() == 0) profiles.remove(scope)
        } else {
            val name = safeName(file)
            val wcp = File(packagesDir(context), name)
            require(packageInfo(context, wcp).comp == comp)
            for (proton in protons(context)) ensureOriginal(context, proton, comp, state)
            rememberProfiledComponent(state, comp)
            state.sub("selectedSha256").put(name, Hashes.sha256(wcp))
            profile.put(comp, name)
        }
        saveState(context, state)
    }

    internal enum class Assigned { SET, NOT_LISTED, CHANGED }

    /**
     * Sets a game's component to a listed package, fetching it first when it is not stored. [expected] is the component
     * the caller read when it decided: if the game's component is something else once the package is ready (the player
     * chose one during the download), nothing is written. [onSet] runs under the same lock as the write.
     */
    internal fun assignGameComponent(context: Context, scope: String, comp: String, file: String, release: String,
                                     expected: String?, fetch: (CatalogItem, File) -> Boolean = { item, part -> transfer(item, part) {} },
                                     onSet: () -> Unit = {}): Assigned {
        fun assign(selected: String, install: () -> Unit): Assigned = synchronized(lock) {
          if (gameComponents(context, scope)[comp] != expected) return Assigned.CHANGED
          install()
          setGameComponent(context, scope, comp, selected) { runtimeManaged(context, it) }
          onSet()
          Assigned.SET
        }
        if (usablePackage(context, File(packagesDir(context), safeName(file)))) return assign(file) {}
        val item = catalogItem(context, file, release) ?: return Assigned.NOT_LISTED
        return withDownload(context, item, { fetch(item, it) }) { part, generation ->
          assign(item.localFile) { finishDownload(context, item, part, generation) }
        }
    }

    fun clearGameComponents(context: Context, scope: String) = synchronized(lock) {
        require(GameEnvironment.validScope(scope))
        val state = loadState(context)
        val profiles = state.sub("profiles")
        profiles.optJSONObject(scope)?.let { profile ->
            COMPONENTS.filter { profile.optString(it).isNotEmpty() }
                .forEach { rememberProfiledComponent(state, it) }
        }
        profiles.remove(scope)
        saveState(context, state)
    }

    private val UNPINNED_FEX = Regex("""(?i)FEXCore-\d+(?:\.\d+)*-d2rfix\d+-linux\.wcp""")

    fun migrateBattleNetFex(context: Context) = synchronized(lock) {
        val marker = File(dataDir(context), ".battlenet-fex-unpinned")
        if (marker.isFile) return@synchronized
        migratePlugin(context)
        val scope = com.droiddeck.launcher.runtime.BattleNet.APP_ID.toString()
        if (gameComponents(context, scope)["fex"]?.let(UNPINNED_FEX::matches) == true) {
            setGameComponent(context, scope, "fex", null)
            Log.i(TAG, "Battle.net follows the selected FEX again")
        }
        marker.writeText("1\n")
    }

    private fun migratePlugin(context: Context) {
        val marker = File(dataDir(context), ".plugin-imported")
        if (marker.isFile) return
        val plugin = File(root(context), PLUGIN_DATA)
        if (plugin.isDirectory) {
            runCatching {
                File(plugin, "packages").listFiles()?.forEach { f ->
                    if (f.isFile && f.name.endsWith(".wcp")) {
                        val dst = File(packagesDir(context), f.name)
                        if (!dst.exists()) f.copyTo(dst)
                    }
                }
                val originals = File(plugin, "originals")
                if (originals.isDirectory) originals.copyRecursively(originalsDir(context), overwrite = false)
                val ps = File(plugin, "state.json")
                if (ps.isFile && !stateFile(context).isFile) ps.copyTo(stateFile(context))
                Log.i(TAG, "took over the Decky plugin's data from $plugin")
            }.onFailure { Log.w(TAG, "plugin data import", it) }
        }
        marker.writeText("1\n")
    }


    private fun libraryRoots(context: Context): List<File> {
        val roots = mutableListOf(steam(context))
        val vdf = File(steam(context), "steamapps/libraryfolders.vdf")
        runCatching {
            Regex("\"path\"\\s+\"([^\"]+)\"").findAll(vdf.readText()).forEach {
                val h = host(context, it.groupValues[1])
                if (roots.none { r -> r.canonicalPath == h.canonicalPath }) roots.add(h)
            }
        }
        return roots
    }

    private fun displayName(dir: File): String = runCatching {
        Regex("\"display_name\"\\s+\"([^\"]+)\"").find(File(dir, "compatibilitytool.vdf").readText())?.groupValues?.get(1)
    }.getOrNull() ?: dir.name

    private fun protonVersion(dir: File): String = runCatching {
        val parts = File(dir, "version").useLines { it.firstOrNull() ?: "" }.trim().split(Regex("\\s+"))
        if (parts.size > 1) parts[1] else parts.firstOrNull()?.ifEmpty { null } ?: "unknown"
    }.getOrDefault("unknown")

    internal fun isProtonTree(dir: File): Boolean = File(dir, WINE).isDirectory && File(dir, "proton").isFile

    fun protons(context: Context): List<Proton> = discoverProtons(context)

    internal fun discoverProtons(
        context: Context,
        pendingDirectories: MutableSet<String>? = null,
        listEntries: (File) -> Array<File>? = { it.listFiles() },
    ): List<Proton> {
        val found = LinkedHashMap<String, Proton>()
        val tools = File(steam(context), "compatibilitytools.d")
        val staging = File(tools, ProtonExtras.PENDING_DIR)
        // Follow the order of the atomic moves: legacy marker, private staging,
        // published tool. A move between listings leaves its owner in at least one.
        if (pendingDirectories != null) {
            for (legacy in listEntries(tools).orEmpty()) {
                if (legacy != staging && ProtonExtras.registrationPending(legacy)) pendingDirectories.add(legacy.name)
            }
            if (Files.isDirectory(staging.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                for (pending in listEntries(staging).orEmpty()) {
                    if (Files.isDirectory(pending.toPath(), LinkOption.NOFOLLOW_LINKS)) pendingDirectories.add(pending.name)
                }
            }
        }
        val stagingPath = File(runCatching { tools.canonicalFile }.getOrDefault(tools), ProtonExtras.PENDING_DIR).toPath()
        val bases = listOf(tools to false) + libraryRoots(context).map { File(it, "steamapps/common") to true }
        val rootPath = root(context).absolutePath.trimEnd('/')
        for ((base, valve) in bases) {
            val entries = listEntries(base)?.sortedBy { it.name } ?: continue
            for (dir in entries) {
                if (dir == staging) continue
                if (ProtonExtras.registrationPending(dir)) {
                    pendingDirectories?.add(dir.name)
                    continue
                }
                if (!isProtonTree(dir)) continue
                val real = runCatching { dir.canonicalPath }.getOrDefault(dir.path)
                if (found.containsKey(real) || File(real).toPath().startsWith(stagingPath)) continue
                val guest = if (dir.absolutePath.startsWith(rootPath)) dir.absolutePath.removePrefix(rootPath) else dir.absolutePath
                found[real] = Proton(safeName(dir.name), displayName(dir), dir, guest, protonVersion(dir), valve)
            }
        }
        return found.values.toList()
    }

    private fun proton(context: Context, id: String) = protons(context).firstOrNull { it.id == id }
        ?: throw IllegalStateException("No Proton with id $id")

    // A frozen session's programs have these files mapped by path and find them again when it is thawed:
    // while one is saved, every tool counts as in use. A save ends the session's programs before its slot is
    // in place.
    fun inUse(context: Context, proton: Proton): Boolean =
        SessionState.savingSnapshot || SessionSnapshots.any(context) ||
            anyProcess(context, proton) { paths, text -> processUsesProton(paths, text, gameOnly = false) }

    fun gameRunning(context: Context, proton: Proton): Boolean =
        anyProcess(context, proton) { paths, text -> processUsesProton(paths, text, gameOnly = true) }

    internal fun processUsesProton(paths: List<String>, text: String, gameOnly: Boolean): Boolean =
        paths.any { path ->
            val needle = path.trimEnd('/') + "/"
            if (gameOnly) text.contains(needle + "proton waitforexitandrun")
            else text.contains(needle + "proton ") || text.contains(needle + "files/bin")
        }

    private fun anyProcess(context: Context, proton: Proton, match: (List<String>, String) -> Boolean): Boolean {
        val guestPaths = listOf(proton.guestPath) + EsyncPacks.distPathsFor(root(context), proton.guestPath)
        val paths = (guestPaths + guestPaths.map { host(context, it).absolutePath } + proton.dir.absolutePath).distinct()
        val procs = File("/proc").listFiles() ?: return false
        for (p in procs) {
            if (!p.name.all(Char::isDigit)) continue
            val cmd = runCatching { File(p, "cmdline").readBytes() }.getOrNull() ?: continue
            if (cmd.isEmpty()) continue
            val text = String(cmd).replace('\u0000', ' ')
            if (match(paths, text)) return true
        }
        return false
    }


    private fun readVersionFile(f: File): String = runCatching {
        val text = f.readText().trim()
        Regex("\\(([^)]+)\\)").find(text)?.groupValues?.get(1) ?: text.split(Regex("\\s+")).last()
    }.getOrDefault("")

    private fun fexVersion(dir: File, unnamed: String = "FEX (build without a version name)"): String {
        val dll = File(dir, FEX_FILES[0])
        if (!dll.isFile) return ""
        val text = runCatching { String(dll.readBytes(), Charsets.ISO_8859_1) }.getOrDefault("")
        return Regex("FEX-\\d{4}(?:\\.\\d+)?(?:-\\d+-g[0-9a-f]{6,})?").findAll(text).map { it.value }.maxByOrNull { it.length }
            ?: unnamed
    }

    private fun compFiles(dir: File, comp: String): List<String> {
        if (comp == "fex") return FEX_FILES.filter { File(dir, it).isFile }
        val base = File(dir, COMP_DIR.getValue(comp))
        return base.walkTopDown().filter { it.isFile }.map { it.relativeTo(dir).invariantSeparatorsPath }.sorted().toList()
    }

    private fun owned(comp: String, rel: String) = comp == "fex" || PE_ARCHES.any { "/$it/" in rel }

    private fun fingerprint(dir: File, comp: String): Map<String, String> =
        compFiles(dir, comp).filter { owned(comp, it) }.associateWith { Hashes.sha256(File(dir, it)) }


    private inline fun <T> readWcp(f: File, block: (TarArchiveInputStream) -> T): T =
        f.let {
            require(it.isFile && it.length() in 1..MAX_WCP_BYTES) { "Component archive has an invalid size" }
            TarArchiveInputStream(ZstdInputStream(BufferedInputStream(FileInputStream(it), 1 shl 16))).use(block)
        }

    internal fun safeArchivePath(name: String, isDirectory: Boolean = false): String {
        require(name.isNotEmpty() && !name.startsWith('/') && '\\' !in name && name.none(Char::isISOControl)) {
            "unsafe archive path"
        }
        if (isDirectory && (name == "." || name == "./")) return ""
        val rel = name.removePrefix("./").let { if (isDirectory) it.removeSuffix("/") else it }
        require(rel.isNotEmpty() && rel.length <= 1024 && rel.split('/').all { it.isNotEmpty() && it != "." && it != ".." }) {
            "unsafe archive path $name"
        }
        return rel
    }

    private fun safeArchivePath(entry: TarArchiveEntry): String {
        require(entry.linkFlag == TarConstants.LF_NORMAL || entry.linkFlag == TarConstants.LF_OLDNORM ||
            entry.linkFlag == TarConstants.LF_DIR) { "unsupported archive entry ${entry.name}" }
        return safeArchivePath(entry.name, entry.isDirectory)
    }

    private fun readEntry(input: TarArchiveInputStream, size: Long, limit: Long): ByteArray {
        require(size in 0..limit && size <= Int.MAX_VALUE) { "archive entry is too large" }
        val bytes = ByteArray(size.toInt())
        var offset = 0
        while (offset < bytes.size) {
            val count = input.read(bytes, offset, bytes.size - offset)
            if (count < 0) throw IOException("archive entry is truncated")
            offset += count
        }
        return bytes
    }

    private fun readProfile(context: Context, f: File, validateArchive: Boolean = false): JSONObject = readWcp(f) { tar ->
        var profile: JSONObject? = null
        var payload = false
        var entries = 0
        var expanded = 0L
        val paths = TreeMap<String, Boolean>()
        while (true) {
            val e = tar.nextTarEntry ?: break
            require(++entries <= MAX_WCP_ENTRIES) { "Component archive has too many entries" }
            val rel = safeArchivePath(e)
            require(rel.isEmpty() || paths.put(rel, e.isFile) == null) { "duplicate archive path $rel" }
            if (e.isFile) {
                if (rel.startsWith("files/")) payload = true
                require(e.size in 0..MAX_WCP_FILE_BYTES) { "archive entry is too large" }
                expanded += e.size
                require(expanded <= MAX_WCP_EXPANDED_BYTES) { "Component archive expands beyond its limit" }
            }
            if (e.isFile && rel == "profile.json") {
                profile = JSONObject(readEntry(tar, e.size, MAX_PROFILE_BYTES.toLong()).decodeToString())
                if (!validateArchive) return@readWcp profile
            }
        }
        val info = profile ?: throw IllegalArgumentException(context.getString(R.string.cmgr_no_profile, f.name))
        require(!validateArchive || payload) { "${f.name} has no files/ payload" }
        if (validateArchive) for ((path, isFile) in paths) {
            if (isFile) {
                val prefix = "$path/"
                require(paths.ceilingKey(prefix)?.startsWith(prefix) != true) { "archive file has descendants: $path" }
            }
        }
        info
    }

    private fun packageInfo(context: Context, f: File, validateArchive: Boolean = false): Package {
        val prof = readProfile(context, f, validateArchive)
        val comp = TYPES[prof.optString("type")]
            ?: throw IllegalArgumentException(context.getString(R.string.cmgr_not_component_package, f.name, prof.optString("type")))
        val receipt = readProvenance(f)
        val origin = receipt?.optString("repository")?.takeIf(String::isNotEmpty)
        return Package(f.name, comp, prof.optString("versionName", f.nameWithoutExtension), prof.optString("description"), f.length(),
            origin, receipt?.optString("name")?.takeIf(String::isNotEmpty) ?: f.name)
    }

    fun packages(context: Context): List<Package> = packagesDir(context).listFiles()
        ?.filter { it.isFile && it.name.endsWith(".wcp") }
        ?.mapNotNull { f -> runCatching { packageInfo(context, f) }.onFailure { Log.w(TAG, "skipping ${f.name}", it) }.getOrNull() }
        ?.sortedWith(newestFirst { it.version.ifEmpty { it.file } })
        ?: emptyList()

    private fun installFiles(context: Context, dir: File, comp: String, wcp: File): Map<String, String> {
        val staged = File(dataDir(context), "staging-${System.nanoTime()}")
        try {
            readWcp(wcp) { tar ->
                var entries = 0
                var expanded = 0L
                val seen = HashSet<String>()
                while (true) {
                    val e = tar.nextTarEntry ?: break
                    require(++entries <= MAX_WCP_ENTRIES) { "Component archive has too many entries" }
                    val rel = safeArchivePath(e)
                    require(rel.isEmpty() || seen.add(rel)) { "duplicate archive path $rel" }
                    if (e.isDirectory || !rel.startsWith("files/")) continue
                    require(e.size in 0..MAX_WCP_FILE_BYTES) { "archive entry is too large" }
                    expanded += e.size
                    require(expanded <= MAX_WCP_EXPANDED_BYTES) { "Component archive expands beyond its limit" }
                    val out = File(staged, rel)
                    require(out.canonicalPath.startsWith(staged.canonicalPath + File.separator)) { "unsafe path $rel" }
                    out.parentFile?.mkdirs()
                    FileOutputStream(out).use { output ->
                        var remaining = e.size
                        val buffer = ByteArray(1 shl 16)
                        while (remaining > 0) {
                            val count = tar.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                            if (count < 0) throw IOException("archive entry is truncated")
                            output.write(buffer, 0, count)
                            remaining -= count
                        }
                    }
                }
            }
            require(File(staged, "files").isDirectory) { "${wcp.name} has no files/" }
            if (comp == "fex" && !bionicTool(dir.name)) FEX_FILES.filter { it.endsWith(".so") && !File(staged, it).isFile }.forEach { File(dir, it).delete() }
            COMP_DIR[comp]?.let { compDir ->
                for (arch in PE_ARCHES) {
                    val target = File(dir, "$compDir/$arch")
                    if (!File(staged, "$compDir/$arch").isDirectory || !target.isDirectory) continue
                    target.listFiles()?.filter { it.name.lowercase() in COMP_DLLS.getValue(comp) }?.forEach { it.delete() }
                }
            }
            val hashes = LinkedHashMap<String, String>()
            File(staged, "files").walkTopDown().filter { it.isFile }.forEach { src ->
                val rel = src.relativeTo(staged).path
                val dst = File(dir, rel)
                dst.parentFile?.mkdirs()
                val tmp = File(dst.parentFile, dst.name + ".dcm-new")
                src.copyTo(tmp, overwrite = true)
                if (rel.endsWith(".so")) tmp.setExecutable(true, false)
                tmp.setReadable(true, false)
                if (!tmp.renameTo(dst)) { dst.delete(); check(tmp.renameTo(dst)) { "could not place $rel" } }
                hashes[rel] = Hashes.sha256(dst)
            }
            return hashes
        } finally {
            staged.deleteRecursively()
        }
    }

    private fun writeWcp(dest: File, profile: JSONObject, dir: File, rels: List<String>) {
        val tmp = File(dest.parentFile, dest.name + ".part")
        TarArchiveOutputStream(ZstdOutputStream(BufferedOutputStream(FileOutputStream(tmp), 1 shl 16), 9)).use { tar ->
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            val bytes = profile.toString(2).toByteArray()
            tar.putArchiveEntry(TarArchiveEntry("./profile.json").apply { size = bytes.size.toLong() })
            tar.write(bytes); tar.closeArchiveEntry()
            for (rel in rels) {
                val f = File(dir, rel)
                tar.putArchiveEntry(TarArchiveEntry(f, "./$rel"))
                FileInputStream(f).use { it.copyTo(tar) }
                tar.closeArchiveEntry()
            }
        }
        check(tmp.renameTo(dest)) { "Could not save original bundle ${dest.name}" }
    }


    private fun originalFile(context: Context, p: Proton, comp: String) =
        File(originalsDir(context), "${p.id}/${safeName(p.version)}/$comp.wcp").apply { parentFile?.mkdirs() }

    fun originals(context: Context, protonId: String): List<Original> {
        val base = File(originalsDir(context), protonId)
        val versions = base.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.lastModified() } ?: return emptyList()
        return versions.flatMap { v ->
            COMPONENTS.mapNotNull { comp ->
                val f = File(v, "$comp.wcp")
                if (!f.isFile) null else Original(comp, v.name, runCatching { readProfile(context, f).optString("description") }.getOrDefault(""), f.length())
            }
        }
    }

    private fun ensureOriginal(context: Context, p: Proton, comp: String, state: JSONObject) {
        val dest = originalFile(context, p, comp)
        if (dest.isFile) return
        val active = state.sub("active").optJSONObject(p.id)?.optJSONObject(comp)
        if (active != null && active.optString("protonVersion") == p.version) return
        val published = File(launchDir(context), "desired.tsv")
        if (published.isFile) {
            val mayHaveOverride = published.useLines { rows ->
                rows.any { row ->
                    val fields = row.split('\t')
                    fields.size == 7 && fields[0] != "*" && fields[1] == p.dir.name &&
                        fields[2] == p.version && fields[3] == comp
                }
            }
            check(!mayHaveOverride) { context.getString(R.string.cmgr_original_missing) }
        }
        val rels = compFiles(p.dir, comp)
        val current = if (comp == "fex") fexVersion(p.dir) else readVersionFile(File(p.dir, "${COMP_DIR.getValue(comp)}/version"))
        val profile = JSONObject()
            .put("type", TYPE_OF.getValue(comp))
            .put("versionName", "original-${p.version}")
            .put("versionCode", 0)
            .put("description", "Original · ${p.name} · ${p.version} · ${LABEL.getValue(comp)} $current".trim())
            .put("files", JSONArray(rels.map { JSONObject().put("source", it).put("target", "\${proton}/$it") }))
        writeWcp(dest, profile, p.dir, rels)
        Log.i(TAG, "saved original $comp of ${p.name} ${p.version}")
    }

    fun snapshotAll(context: Context) = synchronized(lock) {
        migratePlugin(context)
        runCatching { migrateBattleNetFex(context) }.onFailure { Log.w(TAG, "Battle.net FEX selection", it) }
        val state = loadState(context)
        for (p in protons(context)) for (comp in COMPONENTS) {
            runCatching { ensureOriginal(context, p, comp, state) }.onFailure { Log.w(TAG, "original $comp of ${p.name}", it) }
        }
        runCatching { saveState(context, state) }.onFailure { Log.w(TAG, "launch state", it) }
    }


    fun snapshot(context: Context): Snapshot = synchronized(lock) {
        migratePlugin(context)
        runCatching { migrateBattleNetFex(context) }.onFailure { Log.w(TAG, "Battle.net FEX selection", it) }
        val state = loadState(context)
        val reapplied = HashMap<String, Long>()
        runCatching {
            File(launchDir(context), "reapplied.log").forEachLine { line ->
                val parts = line.split('\t')
                if (parts.size >= 2) parts[0].toLongOrNull()?.let { reapplied[parts[1]] = maxOf(reapplied[parts[1]] ?: 0, it) }
            }
        }
        val syncPacks = EsyncPacks.status(root(context))
        val views = protons(context).map { p ->
            val comps = COMPONENTS.associateWith { comp ->
                val detected = if (comp == "fex") fexVersion(p.dir, context.getString(R.string.cmgr_fex_unnamed)) else readVersionFile(File(p.dir, "${COMP_DIR.getValue(comp)}/version"))
                val detail = if (comp == "fex") context.getString(if (File(p.dir, FEX_FILES[2]).isFile) R.string.cmgr_fex_linux_helpers else R.string.cmgr_fex_dlls_only) else ""
                val active = state.sub("active").optJSONObject(p.id)?.optJSONObject(comp)
                val inUseLabel = when {
                    active == null -> context.getString(R.string.comp_tag_original)
                    active.optString("protonVersion") != p.version -> context.getString(R.string.cmgr_original_proton_updated)
                    else -> {
                        val want = active.optJSONObject("files") ?: JSONObject()
                        val fp = fingerprint(p.dir, comp)
                        if (want.keys().asSequence().all { fp[it] == want.optString(it) }) originalLabel(context, active) ?: active.optString("label", active.optString("file"))
                        else context.getString(R.string.cmgr_changed_outside)
                    }
                }
                val selectedLabel = when {
                    active == null || active.optString("protonVersion") != p.version ->
                        context.getString(R.string.comp_tag_original)
                    else -> originalLabel(context, active) ?: active.optString("label", active.optString("file"))
                }
                val q = state.sub("queued").optJSONObject(p.id)?.optJSONObject(comp)
                Component(
                    detected.ifEmpty { context.getString(R.string.cmgr_not_present) }, detail, inUseLabel, selectedLabel,
                    active?.optString("file")?.takeIf { active.optString("protonVersion") == p.version },
                    q?.let { originalLabel(context, it) ?: it.optString("label") },
                )
            }
            ProtonView(p, comps, originals(context, p.id), gameRunning(context, p), reapplied[p.dir.name] ?: 0, syncPacks.tool(p.guestPath))
        }
        Snapshot(views, packages(context))
    }

    private fun originalLabel(context: Context, entry: JSONObject): String? = when {
        entry.optString("kind") == "original" -> context.getString(R.string.cmgr_original_version, entry.optString("protonVersion"))
        entry.optString("file").startsWith("original ") -> context.getString(R.string.cmgr_original_from, entry.optString("file").removePrefix("original "))
        else -> null
    }


    private data class ArchiveRecovery(val destination: File, val verified: File)

    private fun hasLaunchReaders(context: Context, beforeGuest: Boolean = false): Boolean =
      (!beforeGuest && SessionState.running) || SessionState.guestPid > 1 || SessionState.phase == SessionPhase.STOPPING ||
        SessionState.savingSnapshot || SessionSnapshots.any(context)

    private fun repairBlocked(context: Context) = context.getString(
      if (SessionState.savingSnapshot || SessionSnapshots.any(context)) R.string.cmgr_saved_session else R.string.pextra_stop_session
    )

    private class PreparedLaunchState(val text: String, val keep: Set<String>, val readers: Boolean) {
      fun prune(dir: File) {
        // The guest can still be copying paths from the previous table.
        if (readers) return
        File(dir, "store").listFiles()?.filter { it.isDirectory && it.name !in keep }
          ?.forEach { it.deleteRecursively() }
      }
    }

    // A full-length file can still contain only zeros after storage loss.
    private fun File.zeroFilled(): Boolean = inputStream().use { input ->
      if (input.read() > 0) return false
      val block = ByteArray(DEFAULT_BUFFER_SIZE)
      var count = input.read(block)
      while (count > 0) {
        if ((0 until count).any { block[it] != 0.toByte() }) return false
        count = input.read(block)
      }
      true
    }

    /**
     * The sha256 of an unpacked bundle's files, kept beside them. A bundle is unpacked once and never edited, so a
     * session start reads these instead of every file of every bundle; a file whose size or time changed is read again.
     */
    internal class StoreHashes(base: File) {
        private val file = File(base, ".sha256")
        private val known = HashMap<String, Triple<Long, Long, String>>()
        private var changed = false

        init {
            FileUtils.readString(file)?.lineSequence()?.forEach { line ->
                val part = line.split('\t')
                val length = part.getOrNull(1)?.toLongOrNull()
                val modified = part.getOrNull(2)?.toLongOrNull()
                if (part.size == 4 && length != null && modified != null && part[3].length == 64) {
                    known[part[0]] = Triple(length, modified, part[3])
                }
            }
        }

        fun allPresentIn(paths: Set<String>) = paths.containsAll(known.keys)

        fun of(rel: String, src: File): String {
            val length = src.length()
            val modified = src.lastModified()
            known[rel]?.takeIf { it.first == length && it.second == modified && modified != 0L }?.let { return it.third }
            val hash = Hashes.sha256(src)
            known[rel] = Triple(length, modified, hash)
            changed = true
            return hash
        }

        fun save() {
            if (!changed) return
            val text = known.entries.sortedBy { it.key }
                .joinToString("") { (rel, mark) -> "$rel\t${mark.first}\t${mark.second}\t${mark.third}\n" }
            val staged = File(file.parentFile, file.name + ".staged")
            if (FileUtils.writeString(staged, text) && staged.renameTo(file)) changed = false else staged.delete()
        }
    }

    private class LaunchBundle(base: File, private val comp: String) {
      val hashes = StoreHashes(base)
      private val contents = File(base, "files").walkTopDown().filter { it.isFile }
        .associateBy { it.relativeTo(base).invariantSeparatorsPath }
      val files = contents.filterKeys { owned(comp, it) }

      // A missing published file is damage, not a request to remove an optional DLL from Proton.
      fun intact() = hashes.allPresentIn(files.keys) && contents.none { (path, file) ->
        val payload = if (comp == "fex") path in FEX_FILES else path.startsWith("${COMP_DIR.getValue(comp)}/")
        payload && file.zeroFilled()
      }
    }

    private fun publishedBundle(dir: File, key: String) =
      FileUtils.readString(File(dir, "desired.tsv"))?.contains("\t/$LAUNCH_DIR/store/$key/") == true

    // Capture a legacy companion's payload identity before a fallback replaces its launch rows.
    private fun publishedCompanion(dir: File, name: String): JSONObject? {
      val source = "/$LAUNCH_DIR/store/${unpackedCacheKey(name)}/"
      val hashes = JSONObject()
      FileUtils.readString(File(dir, "desired.tsv"))?.lineSequence()?.forEach { line ->
        val row = line.split('\t')
        if (row.size == 7 && row[0] != "*" && row[3] == "fex" && row[6] == source + row[4]) {
          hashes.put(row[4], row[5])
        }
      }
      return hashes.takeIf { it.length() > 0 }
    }

    private fun cachedBundle(dir: File, comp: String): LaunchBundle? =
      if (FileUtils.readString(File(dir, ".complete")) == "1\n") LaunchBundle(dir, comp).takeIf { it.intact() } else null

    private fun prepareLaunchState(
      context: Context, state: JSONObject, beforeGuest: Boolean = false, recovery: ArchiveRecovery? = null,
    ): PreparedLaunchState {
        val dir = launchDir(context)
        val store = File(dir, "store").apply { mkdirs() }
        val all = protons(context)
        val lines = StringBuilder()
        val bundles = HashMap<String, LaunchBundle>()
        val readers = hasLaunchReaders(context, beforeGuest)
        check(recovery == null || !readers) { repairBlocked(context) }
        val fallbacks = mutableSetOf<Pair<String, String>>()

        fun unpack(key: String, archive: File, comp: String): LaunchBundle? {
            val wcp = recovery?.takeIf { it.destination == archive }?.verified ?: archive
            check(wcp.isFile) { context.getString(R.string.cmgr_not_stored) }
            bundles[key]?.let { return it }
            val unpacked = File(store, key)
            val marker = File(unpacked, ".complete")
            val cached = cachedBundle(unpacked, comp)
            if (cached == null) {
                if (readers && (unpacked.exists() || publishedBundle(dir, key))) {
                  Log.w(TAG, "Deferring rebuild of ${archive.name} while its files may be in use")
                  return null
                }
                if (wcp.zeroFilled()) {
                  Log.w(TAG, "Cannot rebuild ${wcp.name}: zero-filled archive")
                  return null
                }
                check(packageInfo(context, wcp).comp == comp) { "Wrong component in ${wcp.name}" }
                unpacked.deleteRecursively()
                check(unpacked.mkdirs()) { "Could not stage component bundle ${wcp.name}" }
                readWcp(wcp) { tar ->
                    var entries = 0
                    var expanded = 0L
                    val seen = HashSet<String>()
                    while (true) {
                        val e = tar.nextTarEntry ?: break
                        require(++entries <= MAX_WCP_ENTRIES) { "Component archive has too many entries" }
                        val rel = safeArchivePath(e)
                        require(rel.isEmpty() || seen.add(rel)) { "duplicate archive path $rel" }
                        if (e.isDirectory || !rel.startsWith("files/")) continue
                        require(e.size in 0..MAX_WCP_FILE_BYTES) { "archive entry is too large" }
                        expanded += e.size
                        require(expanded <= MAX_WCP_EXPANDED_BYTES) { "Component archive expands beyond its limit" }
                        val out = File(unpacked, rel)
                        require(out.canonicalPath.startsWith(unpacked.canonicalPath + File.separator)) { "unsafe path $rel" }
                        out.parentFile?.mkdirs()
                        FileOutputStream(out).use { output ->
                            var remaining = e.size
                            val buffer = ByteArray(1 shl 16)
                            while (remaining > 0) {
                                val count = tar.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                                if (count < 0) throw IOException("archive entry is truncated")
                                output.write(buffer, 0, count)
                                remaining -= count
                            }
                            output.fd.sync()
                        }
                    }
                }
                writeSynced(marker, "1\n")
            }
            return (cached ?: LaunchBundle(unpacked, comp)).also { bundles[key] = it }
        }

        fun managed(comp: String): Set<String> = if (comp == "fex") FEX_FILES.toSet() else buildSet {
            for (arch in PE_ARCHES) for (dll in COMP_DLLS.getValue(comp)) add("${COMP_DIR.getValue(comp)}/$arch/$dll")
        }

        fun append(scope: String, p: Proton, comp: String, key: String, wcp: File): Boolean {
            val bundle = unpack(key, wcp, comp) ?: return false
            val files = bundle.files
            // A bionic tool never loses a FEX file: its launch.sh would put the whole bundled FEX back.
            val removed = if (comp == "fex" && bionicTool(p.dir.name)) emptySet() else managed(comp) - files.keys
            for (rel in removed) {
                lines.append(scope).append('\t').append(p.dir.name).append('\t').append(p.version).append('\t').append(comp)
                    .append('\t').append(rel).append("\t-\t-\n")
            }
            for ((rel, src) in files) {
                val guestSrc = "/" + src.relativeTo(root(context)).invariantSeparatorsPath
                lines.append(scope).append('\t').append(p.dir.name).append('\t').append(p.version).append('\t').append(comp)
                    .append('\t').append(rel).append('\t').append(bundle.hashes.of(rel, src)).append('\t').append(guestSrc).append('\n')
            }
            return true
        }

        fun choice(p: Proton, comp: String, entry: JSONObject): Pair<String, File>? {
            val file = entry.optString("file")
            return if (file.startsWith("original ")) {
                val version = safeName(file.removePrefix("original "))
                "original-${p.id}-$version-$comp" to File(originalsDir(context), "${p.id}/$version/$comp.wcp")
            } else {
                val fit = (if (comp == "fex") launchStoredFex(context, p.dir.name, file) else file) ?: return null
                safeName(fit.removeSuffix(".wcp")) to File(packagesDir(context), fit)
            }.takeIf { it.second.isFile || it.second == recovery?.destination }
        }

        val profiles = state.sub("profiles")
        val profiledComponents = buildSet {
            state.optJSONArray("profiledComponents")?.let { stored ->
                for (index in 0 until stored.length()) {
                    stored.optString(index).takeIf(COMPONENTS::contains)?.let(::add)
                }
            }
            for (scope in profiles.keys()) {
                val profile = profiles.optJSONObject(scope) ?: continue
                COMPONENTS.filterTo(this) { profile.optString(it).isNotEmpty() }
            }
        }
        val active = state.sub("active")
        for (p in all) for (comp in COMPONENTS) {
            val entry = active.optJSONObject(p.id)?.optJSONObject(comp)?.takeIf { it.optString("protonVersion") == p.version }
            if (entry != null) {
              val selected = choice(p, comp, entry)
              if (selected != null && append("*", p, comp, selected.first, selected.second)) continue
              fallbacks += p.dir.name to comp
              Log.w(TAG, "Falling back to ${p.name}'s original $comp")
            } else if (comp !in profiledComponents) continue
            ensureOriginal(context, p, comp, state)
            val original = originalFile(context, p, comp)
            check(original.isFile && append("*", p, comp, "original-${p.id}-${safeName(p.version)}-$comp", original)) {
              context.getString(R.string.cmgr_original_missing)
            }
        }
        for (scope in profiles.keys()) {
            val profile = profiles.optJSONObject(scope) ?: continue
            for (comp in COMPONENTS) {
                val chosen = profile.optString(comp)
                if (chosen.isEmpty()) continue
                for (p in all) {
                    val file = (if (comp == "fex") launchStoredFex(context, p.dir.name, chosen) else chosen) ?: continue
                    val wcp = File(packagesDir(context), file)
                    if (!wcp.isFile && wcp != recovery?.destination) continue
                    val available = append(scope, p, comp, safeName(file.removeSuffix(".wcp")), wcp)
                    if (!available) {
                      Log.w(TAG, "Cannot apply $file for $scope on ${p.name}; keeping the default $comp")
                    }
                    if (file != chosen && !state.sub("selectedSha256").has(file)) {
                      val archive = recovery?.takeIf { it.destination == wcp }?.verified ?: wcp
                      if (available && !archive.zeroFilled() && runCatching { packageInfo(context, archive) }.isSuccess) {
                        state.sub("selectedSha256").put(file, Hashes.sha256(archive))
                        state.optJSONObject("legacyFexFiles")?.remove(file)
                      } else if (state.optJSONObject("legacyFexFiles")?.has(file) != true) {
                        publishedCompanion(dir, file)?.let { state.sub("legacyFexFiles").put(file, it) }
                      }
                    }
                }
            }
        }
        bundles.values.forEach { it.hashes.save() }
        ComponentUpdater.recordFallbacks(context, state, fallbacks, lines.takeIf { readers })
        return PreparedLaunchState(lines.toString(), bundles.keys, readers)
    }

    internal fun runtimeManaged(comp: String, systemPowerVr: Boolean): Boolean = comp == "dxvk" && systemPowerVr

    private fun runtimeManaged(context: Context, comp: String): Boolean =
        runtimeManaged(comp, SystemVulkanDriver.usesDefault(SessionPrefs.linuxDriver(context)))

    private fun requireSelectable(context: Context, comp: String, managed: (String) -> Boolean = { runtimeManaged(context, it) }) {
        check(!managed(comp)) { context.getString(R.string.cmgr_powervr_dxvk_managed) }
    }


    fun swap(context: Context, protonId: String, file: String, auto: Boolean = false): String = synchronized(lock) {
        val p = proton(context, protonId)
        val wcp = File(packagesDir(context), safeName(file))
        val info = packageInfo(context, wcp)
        requireSelectable(context, info.comp)
        requireFits(p, info)
        val state = loadState(context)
        val waiting = state.optJSONObject("queued")?.optJSONObject(p.id)?.optJSONObject(info.comp)
        if (auto && manualQueued(waiting)) return "${LABEL[info.comp]}: ${p.name} keeps ${waiting?.optString("label")}"
        state.sub("selectedSha256").put(wcp.name, Hashes.sha256(wcp))
        if (inUse(context, p)) {
            state.sub("queued").sub(p.id).put(info.comp, JSONObject().put("kind", "package").put("file", wcp.name).put("label", info.version)
                .apply { if (auto) put("auto", true) })
            saveState(context, state)
            return context.getString(R.string.cmgr_swap_queued, LABEL[info.comp], info.version, p.name)
        }
        applyPackage(context, p, info, wcp, state, auto)
        state.sub("queued").optJSONObject(p.id)?.remove(info.comp)
        saveState(context, state)
        context.getString(R.string.cmgr_swap_done, LABEL[info.comp], info.version, p.name)
    }

    private fun requireFits(p: Proton, info: Package) =
        check(info.comp != "fex" || fexFits(p.dir.name, info.releaseName)) { "${info.file} is not a FEX build for ${p.name}" }

    private fun applyPackage(context: Context, p: Proton, info: Package, wcp: File, state: JSONObject, auto: Boolean = false) {
        requireFits(p, info)
        ensureOriginal(context, p, info.comp, state)
        val hashes = installFiles(context, p.dir, info.comp, wcp)
        state.sub("active").sub(p.id).put(info.comp, JSONObject()
            .put("file", wcp.name).put("label", info.version).put("protonVersion", p.version)
            .put("files", JSONObject(hashes.filterKeys { owned(info.comp, it) } as Map<*, *>))
            .put("at", System.currentTimeMillis() / 1000)
            .apply { if (auto) put("auto", true) })
        Log.i(TAG, "swapped ${info.comp} ${info.version} into ${p.name} ${p.version}")
    }

    fun restore(context: Context, protonId: String, comp: String, protonVersion: String): String = synchronized(lock) {
        requireSelectable(context, comp)
        val p = proton(context, protonId)
        val wcp = File(originalsDir(context), "$protonId/${safeName(protonVersion)}/$comp.wcp")
        check(wcp.isFile) { context.getString(R.string.cmgr_original_missing) }
        val state = loadState(context)
        if (inUse(context, p)) {
            state.sub("queued").sub(p.id).put(comp, JSONObject().put("kind", "original").put("protonVersion", protonVersion).put("label", "Original $protonVersion"))
            saveState(context, state)
            return context.getString(R.string.cmgr_restore_queued, LABEL[comp], p.name)
        }
        applyOriginal(context, p, comp, protonVersion, wcp, state)
        state.sub("queued").optJSONObject(p.id)?.remove(comp)
        saveState(context, state)
        context.getString(R.string.cmgr_restore_done, LABEL[comp], p.name, protonVersion)
    }

    fun restoreUnlessQueued(context: Context, protonId: String, comp: String, protonVersion: String): Boolean = synchronized(lock) {
        if (loadState(context).optJSONObject("queued")?.optJSONObject(protonId)?.has(comp) == true) return false
        restore(context, protonId, comp, protonVersion)
        true
    }

    private fun applyOriginal(context: Context, p: Proton, comp: String, protonVersion: String, wcp: File, state: JSONObject) {
        val current = protonVersion == safeName(p.version)
        if (!current) ensureOriginal(context, p, comp, state)
        installFiles(context, p.dir, comp, wcp)
        val active = state.sub("active").sub(p.id)
        if (current) active.remove(comp)
        else active.put(comp, JSONObject().put("file", "original $protonVersion").put("label", "Original from $protonVersion")
            .put("protonVersion", p.version).put("files", JSONObject(fingerprint(p.dir, comp) as Map<*, *>)).put("at", System.currentTimeMillis() / 1000))
    }

    /** Runs the swaps that waited for a game to close. Cheap when nothing is queued. */
    fun applyQueued(context: Context): List<String> = applyQueued(context) { runtimeManaged(context, it) }

    internal fun applyQueued(context: Context, managed: (String) -> Boolean): List<String> = synchronized(lock) {
        val state = loadState(context)
        val queued = state.sub("queued")
        if (queued.length() == 0) return emptyList()
        val done = mutableListOf<String>()
        val pending = mutableSetOf<String>()
        val all = discoverProtons(context, pending)
        val pendingIds = pending.mapTo(HashSet(), ::safeName)
        for (pid in queued.keys().asSequence().toList()) {
            if (pid in pendingIds) continue
            val p = all.firstOrNull { it.id == pid }
            if (p == null) {
                queued.remove(pid)
                continue
            }
            if (ProtonExtras.registrationPending(p.dir) || inUse(context, p)) continue
            val comps = queued.optJSONObject(pid) ?: continue
            for (comp in comps.keys().asSequence().toList()) {
                val q = comps.optJSONObject(comp) ?: continue
                if (managed(comp)) continue
                runCatching {
                    if (q.optString("kind") == "original") {
                        val v = q.optString("protonVersion")
                        applyOriginal(context, p, comp, v, File(originalsDir(context), "$pid/${safeName(v)}/$comp.wcp"), state)
                    } else {
                        val wcp = File(packagesDir(context), q.optString("file"))
                        applyPackage(context, p, packageInfo(context, wcp), wcp, state, q.optBoolean("auto"))
                    }
                    done += "${LABEL[comp]} ${q.optString("label")} → ${p.name}"
                }.onFailure { Log.w(TAG, "queued $comp for ${p.name}", it) }
                comps.remove(comp)
            }
            if (comps.length() == 0) queued.remove(pid)
        }
        saveState(context, state)
        done
    }

    fun cancelQueued(context: Context, protonId: String, comp: String) = synchronized(lock) {
        val state = loadState(context)
        state.sub("queued").optJSONObject(protonId)?.remove(comp)
        saveState(context, state)
    }

    fun dropQueuedPackages(context: Context, files: Set<String>, keep: (String) -> Boolean): Int = synchronized(lock) {
        val state = loadState(context)
        val queued = state.sub("queued")
        var dropped = 0
        for (pid in queued.keys().asSequence().toList()) {
            if (keep(pid)) continue
            val comps = queued.optJSONObject(pid) ?: continue
            for (comp in comps.keys().asSequence().toList()) {
                val entry = comps.optJSONObject(comp) ?: continue
                if (entry.optString("kind") != "package" || entry.optBoolean("auto") || entry.optString("file") !in files) continue
                comps.remove(comp)
                dropped++
            }
            if (comps.length() == 0) queued.remove(pid)
        }
        if (dropped > 0) saveState(context, state)
        dropped
    }

    class StoredPackage(val pkg: Package, val inUse: Boolean)
    class StoredOriginal(val protonId: String, val protonName: String?, val comp: String, val protonVersion: String, val size: Long, val kept: Boolean)
    class Stored(val packages: List<StoredPackage>, val originals: List<StoredOriginal>)

    internal fun liveSelection(key: String, entry: JSONObject, proton: Proton?): Boolean =
        proton != null && (key == "queued" || entry.optString("protonVersion") == proton.version)

    internal fun liveOnAny(key: String, entry: JSONObject, installs: List<Proton>?): Boolean =
        installs?.any { liveSelection(key, entry, it) } == true

    private class PackageOwners(val installed: List<Proton>, pending: Set<String> = emptySet()) {
        val toolDirectories = installed.map { it.dir.name } + pending
        private val byId = installed.groupBy { it.id }
        private val pendingIds = pending.mapTo(HashSet()) { safeName(it) }

        fun holds(key: String, entry: JSONObject, id: String): Boolean =
            id in pendingIds || liveOnAny(key, entry, byId[id])

        fun keepsOriginal(id: String, version: String): Boolean =
            id in pendingIds || byId[id].orEmpty().any { safeName(it.version) == version }

        fun nameForId(id: String): String = byId[id]?.firstOrNull()?.name ?: id
    }

    private fun packageOwners(context: Context): PackageOwners {
        val pending = mutableSetOf<String>()
        return PackageOwners(discoverProtons(context, pending), pending)
    }

    // A game's FEX choice needs its stored twin when a Proton uses the other ABI.
    internal fun twinUser(
        state: JSONObject, toolDirectories: List<String>, name: String, twin: (String) -> String? = ::fexTwin,
        releaseName: (String) -> String = { it },
    ): String? {
        val profiles = state.optJSONObject("profiles") ?: return null
        for (scope in profiles.keys()) {
            val chosen = profiles.optJSONObject(scope)?.optString("fex")?.takeIf { it.isNotEmpty() } ?: continue
            if (twin(chosen) != name) continue
            val release = releaseName(chosen)
            toolDirectories.firstOrNull { !fexFits(it, release) }?.let { return it }
        }
        return null
    }

    internal fun packagesInUse(
        state: JSONObject, installed: List<Proton>, twin: (String) -> String? = ::fexTwin,
        releaseName: (String) -> String = { it },
    ): Set<String> = packagesInUse(state, PackageOwners(installed), twin, releaseName)

    private fun packagesInUse(
        state: JSONObject, owners: PackageOwners, twin: (String) -> String?, releaseName: (String) -> String,
    ): Set<String> {
        val names = HashSet<String>()
        for (key in listOf("active", "queued")) {
            val byProton = state.optJSONObject(key) ?: continue
            for (pid in byProton.keys()) {
                val comps = byProton.optJSONObject(pid) ?: continue
                for (comp in comps.keys()) {
                    val entry = comps.optJSONObject(comp) ?: continue
                    if (owners.holds(key, entry, pid)) entry.optString("file").takeIf { it.isNotEmpty() }?.let(names::add)
                }
            }
        }
        val profiles = state.optJSONObject("profiles")
        for (scope in profiles?.keys() ?: emptyList<String>().iterator()) {
            val profile = profiles?.optJSONObject(scope) ?: continue
            COMPONENTS.forEach { comp ->
                val file = profile.optString(comp).takeIf { it.isNotEmpty() } ?: return@forEach
                names.add(file)
                if (comp == "fex") twin(file)?.let { other ->
                    val release = releaseName(file)
                    if (owners.toolDirectories.any { !fexFits(it, release) }) names.add(other)
                }
            }
        }
        return names
    }

    private fun originalKept(state: JSONObject, owners: PackageOwners, protonId: String, comp: String, version: String): Boolean {
        val current = owners.keepsOriginal(protonId, version)
        val queued = state.optJSONObject("queued")?.optJSONObject(protonId)?.optJSONObject(comp)
            ?.takeIf { it.optString("kind") == "original" }?.let { safeName(it.optString("protonVersion")) == version } == true
        return current || queued
    }

    fun stored(context: Context): Stored = synchronized(lock) {
        val state = loadState(context)
        val owners = packageOwners(context)
        val installed = owners.installed.distinctBy { it.id }.associateBy { it.id }
        val used = packagesInUse(state, owners, storedTwinLookup(context)) { storedReleaseName(context, it) }
        val originals = originalsDir(context).listFiles()?.filter { it.isDirectory }?.flatMap { proton ->
            proton.listFiles()?.filter { it.isDirectory }?.flatMap { version ->
                COMPONENTS.mapNotNull { comp ->
                    val f = File(version, "$comp.wcp")
                    if (!f.isFile) null else StoredOriginal(
                        proton.name, installed[proton.name]?.name, comp, version.name, f.length(),
                        originalKept(state, owners, proton.name, comp, version.name),
                    )
                }
            }.orEmpty()
        }.orEmpty()
        Stored(packages(context).map { StoredPackage(it, it.file in used) }, originals)
    }

    fun deleteUnusedOriginal(context: Context, protonId: String, comp: String, protonVersion: String): Boolean = synchronized(lock) {
        val state = loadState(context)
        if (originalKept(state, packageOwners(context), protonId, comp, protonVersion)) return false
        if (comp !in COMPONENTS || listOf(protonId, protonVersion).any { it.isEmpty() || '/' in it || it == "." || it == ".." }) return false
        val f = File(originalsDir(context), "$protonId/$protonVersion/$comp.wcp")
        if (!f.isFile || !f.delete()) return false
        f.parentFile?.takeIf { it.listFiles().isNullOrEmpty() }?.delete()
        f.parentFile?.parentFile?.takeIf { it.listFiles().isNullOrEmpty() }?.delete()
        true
    }

    private fun checkTwinUnused(context: Context, state: JSONObject, name: String, owners: PackageOwners) {
        val twinTool = twinUser(state, owners.toolDirectories, name, storedTwinLookup(context)) { storedReleaseName(context, it) }
            ?: return
        val toolName = owners.installed.firstOrNull { it.dir.name == twinTool }?.name ?: twinTool
        error(context.getString(R.string.cmgr_package_in_use, name, toolName))
    }

    private fun checkPackageUnused(context: Context, state: JSONObject, name: String) {
        val owners = packageOwners(context)
        checkTwinUnused(context, state, name, owners)
        for (key in listOf("queued", "active")) {
            val byProton = state.sub(key)
            for (pid in byProton.keys()) {
                val comps = byProton.optJSONObject(pid) ?: continue
                for (comp in comps.keys()) {
                    val entry = comps.optJSONObject(comp) ?: continue
                    check(entry.optString("file") != name || !owners.holds(key, entry, pid)) {
                        context.getString(R.string.cmgr_package_in_use, name, owners.nameForId(pid))
                    }
                }
            }
        }
        val profiles = state.sub("profiles")
        for (scope in profiles.keys()) {
            val profile = profiles.optJSONObject(scope) ?: continue
            check(COMPONENTS.none { profile.optString(it) == name }) { context.getString(R.string.cmgr_package_in_use, name, scope) }
        }
    }

    fun carryOver(context: Context, fromDir: String, toDir: String) {
        synchronized(lock) {
            val target = protons(context).firstOrNull { it.id == safeName(toDir) } ?: return
            val state = loadState(context)
            val wanted = carried(state, safeName(fromDir)) { File(packagesDir(context), it).isFile }
            val active = state.sub("active").optJSONObject(target.id)
            val queued = state.sub("queued").sub(target.id)
            var changed = false
            wanted.forEach { (comp, entry) ->
                if (comp == "fex" && !fexFits(target.dir.name, storedReleaseName(context, entry.optString("file")))) return@forEach
                if (active?.has(comp) != true && !queued.has(comp)) {
                    queued.put(comp, entry)
                    changed = true
                }
            }
            if (queued.length() == 0) state.sub("queued").remove(target.id)
            if (changed) saveState(context, state)
        }
    }

    internal fun carried(state: JSONObject, from: String, present: (String) -> Boolean): Map<String, JSONObject> = buildMap {
        state.optJSONObject("active")?.optJSONObject(from)?.let { active ->
            active.keys().forEach { comp ->
                val entry = active.optJSONObject(comp) ?: return@forEach
                val file = entry.optString("file")
                if (comp in COMPONENTS && file.endsWith(".wcp") && present(file)) {
                    put(comp, JSONObject().put("kind", "package").put("file", file).put("label", entry.optString("label")))
                }
            }
        }
        state.optJSONObject("queued")?.optJSONObject(from)?.let { queued ->
            queued.keys().forEach { comp ->
                val entry = queued.optJSONObject(comp) ?: return@forEach
                if (comp in COMPONENTS && entry.optString("kind") == "package" && present(entry.optString("file"))) put(comp, entry)
            }
        }
    }

    internal fun hasOlderProtonState(context: Context, dirName: String, before: Long): Boolean = synchronized(lock) {
        if (before <= 0) return@synchronized false
        val id = safeName(dirName)
        val state = loadState(context)
        val active = state.optJSONObject("active")?.optJSONObject(id)
        // Startup can republish state.json without changing the per-component timestamps.
        // A newer selection belongs to the live build, even if an old backup survived.
        val times = COMPONENTS.mapNotNull { comp ->
            active?.optJSONObject(comp)?.optLong("at")?.takeIf { it > 0 }
        }
        if (times.isNotEmpty()) return@synchronized times.all { it < before / 1000 }
        val savedAt = stateFile(context).lastModified()
        if (savedAt in 1 until before && (active != null || state.optJSONObject("queued")?.has(id) == true)) {
            return@synchronized true
        }
        File(originalsDir(context), id).listFiles().orEmpty().any { version ->
            COMPONENTS.any { comp ->
                val original = File(version, "$comp.wcp")
                original.isFile && original.lastModified() in 1 until before
            }
        }
    }

    fun forgetProton(context: Context, dirName: String): Boolean = synchronized(lock) {
        val id = safeName(dirName)
        if (protons(context).any { it.id == id }) true else forgetProtonState(context, dirName, id)
    }

    internal fun forgetReplacedProton(context: Context, dirName: String): Boolean = synchronized(lock) {
        forgetProtonState(context, dirName, safeName(dirName))
    }

    private fun forgetProtonState(context: Context, dirName: String, id: String): Boolean {
        val state = loadState(context)
        val selected = listOf("active", "queued").map { state.sub(it).remove(id) != null }.any { it }
        val published = File(launchDir(context), "desired.tsv")
        val listed = published.takeIf { it.isFile }
            ?.useLines { rows -> rows.any { it.split('\t').getOrNull(1) == dirName } } == true
        if ((selected || listed) && runCatching { saveState(context, state) }.onFailure { Log.w(TAG, "forget $id", it) }.isFailure) return false
        val originals = File(originalsDir(context), id)
        val store = File(launchDir(context), "store")
        val used = published.takeIf { it.isFile }?.useLines { rows ->
            rows.mapNotNull { it.substringAfterLast('\t').substringAfter("/store/", "").substringBefore('/').ifEmpty { null } }.toSet()
        }.orEmpty()
        val unpacked = originals.listFiles().orEmpty().flatMap { version ->
            version.listFiles().orEmpty().map { File(store, "original-$id-${version.name}-${it.name.removeSuffix(".wcp")}") }
        }.filter { it.name !in used }
        if (unpacked.any { File(it, ".complete").delete(); !it.deleteRecursively() && it.exists() }) return false
        originals.deleteRecursively()
        return true
    }

    private fun matchesSelection(context: Context, state: JSONObject, item: CatalogItem, part: File): Boolean {
      val name = safeName(item.localFile)
      val selected = state.optJSONObject("selectedSha256")
      if (selected?.has(name) == true) return selected.getString(name).equals(Hashes.githubSha256(item.digest), true)

      // Older selections recorded the installed payload hashes but not the archive digest.
      val active = state.sub("active")
      val companion = if (item.comp == "fex" && twinUser(state, packageOwners(context).toolDirectories, name, storedTwinLookup(context)) { storedReleaseName(context, it) } != null) {
        state.optJSONObject("legacyFexFiles")?.optJSONObject(name) ?: publishedCompanion(launchDir(context), name)
      } else null
      val expected = active.keys().asSequence().mapNotNull { tool ->
        active.optJSONObject(tool)?.optJSONObject(item.comp)?.takeIf { it.optString("file") == name }?.optJSONObject("files")
      }.toList() + listOfNotNull(companion)
      if (expected.isEmpty()) return false
      val payload = readWcp(part) { tar ->
        buildMap {
          while (true) {
            val entry = tar.nextTarEntry ?: break
            val path = safeArchivePath(entry)
            if (!entry.isDirectory && path.startsWith("files/") && owned(item.comp, path)) put(path, Hashes.sha256(tar))
          }
        }
      }
      return payload.isNotEmpty() && expected.all { files ->
        files.length() == payload.size && payload.all { (path, hash) -> files.optString(path) == hash }
      }
    }

    private fun storePackage(
        context: Context,
        part: File,
        dest: File,
        download: CatalogItem? = null,
        prechecked: Boolean = false,
        deferCacheCleanup: Boolean = false,
        onDestinationTouched: () -> Unit = {},
    ): File? {
        var staleCache: File? = null
        try {
            if (!prechecked && dest.isFile && runCatching { Hashes.sha256(dest) }.getOrNull()?.equals(Hashes.sha256(part), true) == true) {
              // A previous recovery may have replaced the archive before publication failed.
              if (download != null && dest.name in selectedPackages(context) && !hasLaunchReaders(context)) republish(context)
              return null
            }
            val state = loadState(context)
            val recovery = download?.takeIf {
                (!dest.exists() || dest.isFile && runCatching { packageInfo(context, dest) }.isFailure) &&
                    dest.name in selectedPackages(context)
            }
            if (dest.exists() && recovery == null) checkPackageUnused(context, state, dest.name)
            FileInputStream(part).use { it.fd.sync() }
            val store = File(launchDir(context), "store").canonicalFile
            val cacheKey = unpackedCacheKey(dest.name)
            val unpacked = File(store, cacheKey).canonicalFile
            check(unpacked.parentFile == store) { "Invalid unpacked component cache path for ${dest.name}" }
            if (recovery != null) {
              check(matchesSelection(context, state, recovery, part)) { context.getString(R.string.cmgr_recovery_mismatch) }
              if (hasLaunchReaders(context)) {
                // A live repair may restore the archive only if the guest already has usable sources.
                check(publishedBundle(launchDir(context), cacheKey) && cachedBundle(unpacked, recovery.comp) != null) {
                  repairBlocked(context)
                }
              } else {
                // A failed publish must leave both Auto and Downloads able to retry.
                publishSelections(context, recovery = ArchiveRecovery(dest, part))
              }
              check(part.renameTo(dest)) { "Could not restore ${dest.name}" }
              onDestinationTouched()
              return null
            }
            check(!unpacked.exists() || !hasLaunchReaders(context)) { repairBlocked(context) }
            val complete = File(unpacked, ".complete")
            if (complete.exists()) check(complete.delete()) { "Could not invalidate unpacked component ${dest.name}" }
            if (!part.renameTo(dest)) {
                onDestinationTouched()
                dest.delete()
                check(part.renameTo(dest)) { "Could not store ${dest.name}" }
            } else onDestinationTouched()
            if (deferCacheCleanup) staleCache = unpacked else cleanupUnpackedCache(unpacked, dest.name)
            // A subsequent implicit selection must adopt the replacement, not its predecessor.
            val previous = state.optJSONObject("selectedSha256")?.remove(dest.name)
            if (state.optJSONObject("legacyFexFiles")?.remove(dest.name) != null || previous != null) {
              writeStateFile(stateFile(context), state.toString(2))
            }
        } finally {
            part.delete()
        }
        return staleCache
    }

    private fun cleanupUnpackedCache(unpacked: File, name: String) {
        if (!unpackedCacheCleaner(unpacked) && unpacked.exists()) {
            check(!File(unpacked, ".complete").exists()) { "Could not invalidate unpacked component $name" }
            Log.w(TAG, "Could not remove stale unpacked files for $name; cache marker is invalidated")
        }
    }

    private fun detachUnpackedCache(unpacked: File, name: String): File? {
        if (!unpacked.exists()) return null
        val cleanup = File(unpacked.parentFile, ".${unpacked.name}.cleanup-${System.nanoTime()}")
        return if (unpacked.renameTo(cleanup)) cleanup else {
            Log.w(TAG, "Could not detach stale unpacked files for $name; cache marker is invalidated")
            null
        }
    }

    internal fun unpackedCacheKey(filename: String): String = safeName(filename.removeSuffix(".wcp")).also {
        require(it != "." && it != "..") { "Invalid component cache name" }
    }

    fun deletePackage(context: Context, file: String): String = synchronized(lock) {
        val name = safeName(file)
        val state = loadState(context)
        val owners = packageOwners(context)
        checkTwinUnused(context, state, name, owners)
        var changed = false
        for (key in listOf("queued", "active")) {
            val byProton = state.sub(key)
            for (pid in byProton.keys().asSequence().toList()) {
                val comps = byProton.optJSONObject(pid) ?: continue
                for (comp in comps.keys().asSequence().toList()) {
                    val entry = comps.optJSONObject(comp) ?: continue
                    if (entry.optString("file") != name) continue
                    check(!owners.holds(key, entry, pid)) {
                        context.getString(R.string.cmgr_package_in_use, name, owners.nameForId(pid))
                    }
                    comps.remove(comp)
                    changed = true
                }
                if (comps.length() == 0) byProton.remove(pid)
            }
        }
        val f = File(packagesDir(context), name)
        check(f.isFile) { context.getString(R.string.cmgr_package_not_stored, name) }
        val profiles = state.sub("profiles")
        for (scope in profiles.keys().asSequence().toList()) {
            val profile = profiles.optJSONObject(scope) ?: continue
            for (comp in COMPONENTS.filter { profile.optString(it) == name }) {
                rememberProfiledComponent(state, comp)
                profile.remove(comp)
                changed = true
            }
            if (profile.length() == 0) profiles.remove(scope)
        }
        check(f.delete()) { name }
        provenanceFile(f).delete()
        if (changed) saveState(context, state)
        context.getString(R.string.cmgr_deleted, name)
    }

    fun deleteOriginal(context: Context, protonId: String, comp: String, protonVersion: String): String = synchronized(lock) {
        val p = proton(context, protonId)
        check(safeName(p.version) != protonVersion) { context.getString(R.string.cmgr_original_kept) }
        val f = File(originalsDir(context), "$protonId/${safeName(protonVersion)}/$comp.wcp")
        check(f.isFile) { context.getString(R.string.cmgr_not_stored) }
        f.delete()
        f.parentFile?.takeIf { it.listFiles().isNullOrEmpty() }?.delete()
        context.getString(R.string.cmgr_deleted_original, protonVersion, LABEL[comp])
    }

    fun importPackage(context: Context, source: File, name: String): Package = synchronized(lock) {
        require(source.isFile && source.length() in 1..MAX_WCP_BYTES) { "Component archive has an invalid size" }
        val dest = File(packagesDir(context), safeName(name).let { if (it.endsWith(".wcp")) it else "$it.wcp" })
        val part = File(dest.parentFile, dest.name + ".import")
        try {
            source.copyTo(part, overwrite = true)
            packageInfo(context, part)
            storePackage(context, part, dest, onDestinationTouched = { provenanceFile(dest).delete() })
            packageInfo(context, dest)
        } finally {
            part.delete()
        }
    }

    internal fun officialSourceVisible(context: Context, comp: String): Boolean =
        RepositorySources.visible(context, sourceScope(comp), sourceBuiltIns(comp)).any { it.repository == DD_COMPONENTS }

    internal fun fexWindowsItem(context: Context, build: FexCatalog.Build): CatalogItem? {
        val windows = build.windows ?: return null
        if (windows.size !in 1..MAX_WCP_BYTES || !Hashes.isGithubSha256("sha256:${windows.sha256}") ||
            !releaseUrlMatches(DD_COMPONENTS, build.tag, windows.file, windows.url)) return null
        val source = sources(context, "fex").singleOrNull { it.repository == DD_COMPONENTS } ?: return null
        val item = CatalogItem(windows.file, "fex", build.tag, windows.url, windows.size, "sha256:${windows.sha256}",
            source.id, source.repository, source.repositoryId ?: 0)
        return resolveLegacyLocalFile(context, item)
    }

    internal fun storedFexWindows(context: Context, item: CatalogItem): Boolean =
        item.comp == "fex" && item.repository == DD_COMPONENTS &&
            matchesCatalogPackage(context, File(packagesDir(context), safeName(item.localFile)), item)

    internal data class ReleaseRefresh(val repositoryId: Long, val releases: List<GitHubArtifacts.Release>)

    internal class CatalogRefreshCache {
        internal val releases = HashMap<String, ReleaseRefresh>()
        internal val sidecars = HashMap<SidecarKey, ByteArray>()
    }

    internal data class SidecarKey(val repository: String, val releaseId: Long, val assetId: Long)

    internal var catalogReleaseRefresher: (
        Context, String, RepositorySources.Source,
    ) -> ReleaseRefresh = ::refreshCatalogReleases
    internal var catalogRefresher: (
        Context, String, RepositorySources.Source, CatalogRefreshCache,
    ) -> List<CatalogItem> =
        ::refreshCatalogSource
    internal var catalogSidecarReader: (
        Context, String, List<String>, RepositorySources.Source, String, GitHubArtifacts.Asset, Int,
    ) -> ByteArray = { context, key, builtIns, source, tag, asset, maxBytes ->
        GitHubArtifacts.readReleaseAsset(context, key, builtIns, source, tag, asset, maxBytes)
    }
    internal var packageReceiptWriter: (File, ByteArray) -> Unit = RepositorySources::atomicWrite
    internal var packageDownloader: (String, File, String, (Int) -> Unit) -> Boolean = { url, file, digest, progress ->
        Downloader.downloadFile(url, file, true, digest) { value ->
            progress(if (value < 0) -1 else (value * 100).toInt().coerceIn(0, 100))
        }
    }
    internal var packageHasher: (File) -> String = Hashes::sha256
    internal var packageBackupWriter: (File, File) -> Unit = { source, destination ->
        source.copyTo(destination, overwrite = true)
    }
    internal var unpackedCacheCleaner: (File) -> Boolean = File::deleteRecursively

    // Every forced check covers all visible sources for each requested component.
    // Register its ownership before any shared release list or sidecar is fetched.
    private val latestCatalogRequest = mutableMapOf<String, Any>()

    fun catalog(context: Context, force: Boolean): Catalog = catalog(context, force, COMPONENTS.toSet())

    internal fun catalog(context: Context, force: Boolean, components: Set<String>): Catalog {
        require(components.all { it in COMPONENTS }) { "Unknown component catalog scope" }
        val request = Any()
        if (force) synchronized(RepositorySources.lock) {
            components.forEach { latestCatalogRequest[it] = request }
        }
        val items = ArrayList<CatalogItem>()
        var fetchedAt = 0L
        val failed = ArrayList<String>()
        var rateLimited = false
        val rateLimitedComponents = HashSet<String>()
        val legacy by lazy { readLegacyCatalog(context) }
        val refreshCache = CatalogRefreshCache()
        for (comp in COMPONENTS.filter { it in components }) {
            val scope = sourceScope(comp)
            val builtIns = sourceBuiltIns(comp)
            for (configured in RepositorySources.visible(context, scope, builtIns)) {
                var cached: Catalog? = null
                if (force && synchronized(RepositorySources.lock) { latestCatalogRequest[comp] === request }) {
                    val generation = RepositorySources.generation(context, scope, builtIns)
                    runCatching {
                        val refreshed = catalogRefresher(context, comp, configured, refreshCache)
                        val bound = RepositorySources.visible(context, scope, builtIns)
                            .singleOrNull { it.id == configured.id }
                            ?: throw IOException("Component source changed while checking")
                        val checkedAt = System.currentTimeMillis() / 1000
                        if (writeSourceCatalog(context, comp, bound, refreshed, checkedAt, generation, request)) {
                            Catalog(refreshed.map { resolveLegacyLocalFile(context, it) }, checkedAt)
                        } else null
                    }.onSuccess {
                        cached = it
                    }.onFailure {
                        if (GitHubArtifacts.isRateLimited(it)) {
                            rateLimited = true
                            rateLimitedComponents.add(comp)
                        }
                        failed.add("$comp:${configured.repository}")
                        Log.w(TAG, "catalog ${configured.repository} for $comp", it)
                    }
                }
                if (cached == null) cached = readSourceCatalog(context, comp, configured)
                    ?: currentCatalogSource(context, comp, configured)?.let { legacyCatalogFor(context, comp, it, legacy) }
                cached?.let {
                    items.addAll(it.items)
                    fetchedAt = maxOf(fetchedAt, it.fetchedAt)
                }
            }
        }
        if ("fex" in components && officialSourceVisible(context, "fex")) {
            if (force && synchronized(RepositorySources.lock) { latestCatalogRequest["fex"] === request }) {
                runCatching { FexCatalog.refresh(context, force = components.size == 1) }
                    .onFailure { Log.w(TAG, "FEX release catalog", it) }
            }
            val builds = FexCatalog.cachedBuilds(context).mapNotNull { fexWindowsItem(context, it) }
            if (officialSourceVisible(context, "fex")) items.addAll(builds)
        }
        return Catalog(
            items.distinctBy { it.id }.sortedWith(CATALOG_ORDER),
            fetchedAt,
            failed,
            rateLimited,
            rateLimitedComponents,
        )
    }

    private fun refreshCatalogReleases(
        context: Context,
        comp: String,
        source: RepositorySources.Source,
    ): ReleaseRefresh {
        val pinned = if (source.repository == DD_COMPONENTS) RELEASES.keys + setOf(DD_NIGHTLY, DD_BIONIC, DD_XBOX) else emptySet()
        val releases = GitHubArtifacts.refreshReleases(
            context, sourceScope(comp), sourceBuiltIns(comp), source, requiredTags = pinned,
        )
        val bound = RepositorySources.visible(context, sourceScope(comp), sourceBuiltIns(comp))
            .singleOrNull { it.id == source.id } ?: throw IOException("Component source changed while checking")
        return ReleaseRefresh(bound.repositoryId ?: throw IOException("Repository identity is not bound"), releases)
    }

    internal fun refreshCatalogSource(
        context: Context,
        comp: String,
        source: RepositorySources.Source,
        refreshCache: CatalogRefreshCache,
    ): List<CatalogItem> {
        val scope = sourceScope(comp)
        val builtIns = sourceBuiltIns(comp)
        val generation = RepositorySources.generation(context, scope, builtIns)
        val repository = RepositorySources.canonicalRepository(source.repository)
        val refresh = refreshCache.releases[repository]
            ?: catalogReleaseRefresher(context, comp, source).also { refreshCache.releases[repository] = it }
        val bound = RepositorySources.bind(context, scope, builtIns, source, refresh.repositoryId, generation)
        return catalogItems(context, comp, bound, generation, refresh.releases, refreshCache)
    }

    private fun sourceCatalogFile(context: Context, comp: String, source: RepositorySources.Source) =
        File(RepositorySources.cacheDirectory(context, sourceScope(comp), source), "components.json")

    private fun writeSourceCatalog(
        context: Context,
        comp: String,
        source: RepositorySources.Source,
        items: List<CatalogItem>,
        checkedAt: Long,
        generation: Long,
        request: Any,
    ): Boolean {
        val repositoryId = source.repositoryId ?: throw IOException("Component source identity is not bound")
        require(items.size <= 2000 && items.all {
            it.comp == comp && it.sourceId == source.id && it.repository == source.repository &&
                it.repositoryId == repositoryId
        }) { "Component catalog provenance does not match its source" }
        val rows = JSONArray()
        items.forEach { rows.put(encodeCatalogItem(it)) }
        val json = JSONObject().put("schema", 1).put("scope", sourceScope(comp))
            .put("sourceId", source.id).put("repository", source.repository).put("repositoryId", repositoryId)
            .put("checkedAt", checkedAt).put("items", rows)
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= 8 * 1024 * 1024) { "Component catalog cache is too large" }
        return RepositorySources.whileCurrent(context, sourceScope(comp), sourceBuiltIns(comp), source.id, generation) {
            if (latestCatalogRequest[comp] !== request) return@whileCurrent false
            RepositorySources.atomicWrite(sourceCatalogFile(context, comp, source), bytes)
            true
        }
    }

    private fun currentCatalogSource(context: Context, comp: String, source: RepositorySources.Source) =
        RepositorySources.visible(context, sourceScope(comp), sourceBuiltIns(comp))
            .singleOrNull { it.id == source.id && it.repository == source.repository }

    private fun readSourceCatalog(
        context: Context,
        comp: String,
        source: RepositorySources.Source,
    ): Catalog? {
        return runCatching {
            val (repositoryId, bytes) = synchronized(RepositorySources.lock) {
                val current = currentCatalogSource(context, comp, source) ?: return null
                val id = current.repositoryId ?: return null
                id to AtomicFile(sourceCatalogFile(context, comp, current)).openRead().use {
                    RepositorySources.readBounded(it, 8 * 1024 * 1024)
                }
            }
            val json = JSONObject(bytes.toString(Charsets.UTF_8))
            require(json.getInt("schema") == 1 && json.getString("scope") == sourceScope(comp) &&
                json.getString("sourceId") == source.id && json.getString("repository") == source.repository &&
                json.getLong("repositoryId") == repositoryId)
            val rows = json.getJSONArray("items")
            require(rows.length() <= 2000)
            val items = (0 until rows.length()).map { decodeCatalogItem(rows.getJSONObject(it)) }
            require(items.all {
                it.comp == comp && it.sourceId == source.id && it.repository == source.repository &&
                    it.repositoryId == repositoryId
            })
            Catalog(items.map { resolveLegacyLocalFile(context, it) }, json.getLong("checkedAt"))
        }.getOrNull()
    }

    private fun encodeCatalogItem(item: CatalogItem): JSONObject = JSONObject()
        .put("file", item.file).put("comp", item.comp).put("release", item.release).put("url", item.url)
        .put("size", item.size).put("digest", item.digest).put("sourceId", item.sourceId)
        .put("repository", item.repository).put("repositoryId", item.repositoryId)
        .put("releaseId", item.releaseId).put("assetId", item.assetId).put("localFile", item.localFile)

    private fun decodeCatalogItem(row: JSONObject): CatalogItem {
        val item = CatalogItem(
            row.getString("file"), row.getString("comp"), row.getString("release"), row.getString("url"),
            row.getLong("size"), row.getString("digest"), row.getString("sourceId"),
            row.getString("repository"), row.getLong("repositoryId"), row.getLong("releaseId"),
            row.getLong("assetId"), row.getString("localFile"),
        )
        require(item.comp in COMPONENTS && Hashes.isGithubSha256(item.digest) && item.size > 0 &&
            item.repositoryId > 0 && item.releaseId > 0 && item.assetId > 0 &&
            item.localFile == safeName(item.localFile) && item.localFile.endsWith(".wcp") &&
            item.sourceId == RepositorySources.source(item.repository).id && releaseUrlMatches(
                item.repository, item.release, item.file, item.url,
            )) { "Invalid component catalog cache" }
        return item
    }

    private fun readLegacyCatalog(context: Context): Catalog? {
        val file = legacyCatalogFile(context)
        return runCatching {
            require(file.isFile && file.length() <= 12L * 1024 * 1024)
            parseLegacyCatalog(JSONObject(file.readText()))
        }.getOrNull()
    }

    private fun legacyCatalogFor(
        context: Context,
        comp: String,
        source: RepositorySources.Source,
        legacy: Catalog?,
    ): Catalog? {
        if (source.repository !in sourceBuiltIns(comp) || source.id != RepositorySources.source(source.repository).id) return null
        val rows = legacy?.items.orEmpty().filter {
            it.comp == comp && releaseUrlMatches(source.repository, it.release, it.file, it.url)
        }.map { old ->
            val local = storageFilename(comp, source.repository, old.file, old.release, old.digest.substringAfter(':'), source.id)
            old.copy(
                sourceId = source.id,
                repository = source.repository,
                repositoryId = source.repositoryId ?: 0,
                localFile = local,
            ).let { resolveLegacyLocalFile(context, it) }
        }
        return legacy?.let { Catalog(rows, it.fetchedAt) }
    }

    private fun catalogItems(
        context: Context,
        comp: String,
        source: RepositorySources.Source,
        generation: Long,
        releases: List<GitHubArtifacts.Release>,
        refreshCache: CatalogRefreshCache,
    ): List<CatalogItem> {
        val items = ArrayList<CatalogItem>()
        for (release in releases) {
            var declared = false
            val sidecars = release.assets.filter {
                it.name == "droiddeck-component.json" || it.name == "droiddeck-component-$comp.json"
            }
            for (sidecar in sidecars) {
                if (sidecar.size > MAX_MANIFEST_BYTES) continue
                val scope = sourceScope(comp)
                val builtIns = sourceBuiltIns(comp)
                RepositorySources.whileCurrent(context, scope, builtIns, source, generation) {}
                val key = SidecarKey(source.repository, release.id, sidecar.id)
                val bytes = refreshCache.sidecars[key] ?: catalogSidecarReader(
                    context, scope, builtIns, source, release.tag, sidecar, MAX_MANIFEST_BYTES,
                ).also { refreshCache.sidecars[key] = it }
                RepositorySources.whileCurrent(context, scope, builtIns, source, generation) {}
                val start = items.size
                try {
                    val manifest = JSONObject(bytes.toString(Charsets.UTF_8))
                    if (manifest.optString("component") != comp) continue
                    require(manifest.getInt("schema") == 1) { "Component manifest has an invalid schema" }
                    val rows = manifest.optJSONArray("artifacts") ?: JSONArray().apply {
                        manifest.optJSONObject("artifact")?.let { put(it) }
                    }
                    require(rows.length() in 1..64) { "Component manifest has an invalid artifact count" }
                    for (index in 0 until rows.length()) {
                        val row = rows.getJSONObject(index)
                        val name = row.getString("name")
                        require(name.endsWith(".wcp", ignoreCase = true)) { "Component artifact is not a WCP" }
                        val asset = release.assets.singleOrNull { it.name == name }
                            ?: throw IllegalArgumentException("Component artifact is missing or ambiguous")
                        val declaredSha = row.getString("sha256")
                        require(Regex("[0-9a-f]{64}").matches(declaredSha) && declaredSha == asset.sha256) {
                            "Component artifact digest does not match"
                        }
                        require(row.getLong("size") == asset.size) { "Component artifact size does not match" }
                        items.add(catalogItem(comp, source, release, asset))
                    }
                    declared = true
                } catch (error: Exception) {
                    items.subList(start, items.size).clear()
                    Log.w(TAG, "sidecar ${sidecar.name} in ${release.tag}", error)
                }
            }
            if (declared) continue
            if (release.tag in setOf(DD_BIONIC, DD_XBOX) && source.repository != DD_COMPONENTS) continue
            release.assets.filter { asset ->
                asset.name.endsWith(".wcp", ignoreCase = true) && assetComp(release.tag, asset.name) == comp
            }.forEach { asset -> items.add(catalogItem(comp, source, release, asset)) }
        }
        return items.distinctBy { it.id }
    }

    private fun catalogItem(
        comp: String,
        source: RepositorySources.Source,
        release: GitHubArtifacts.Release,
        asset: GitHubArtifacts.Asset,
    ): CatalogItem {
        val ref = GitHubArtifacts.artifactRef(sourceScope(comp), source, release, asset)
        val local = storageFilename(comp, source.repository, asset.name, release.tag, ref.sha256, source.id)
        return CatalogItem(asset.name, comp, release.tag, asset.url, asset.size, "sha256:${asset.sha256}",
            source.id, source.repository, ref.repositoryId, ref.releaseId, ref.assetId, local)
    }

    private fun parseLegacyCatalog(o: JSONObject): Catalog {
        val arr = o.optJSONArray("items") ?: JSONArray()
        require(arr.length() <= 2000) { "Component catalog has too many items" }
        val items = (0 until arr.length()).map { arr.getJSONObject(it) }.map {
            CatalogItem(it.optString("file"), it.optString("comp"), it.optString("release"), it.optString("url"), it.optLong("size"), it.optString("digest"))
        }.sortedWith(CATALOG_ORDER)
        return Catalog(items, o.optLong("fetchedAt"))
    }

    internal fun assetComp(release: String, name: String): String? = RELEASES[release] ?: when (release) {
        DD_NIGHTLY -> NIGHTLY_PREFIXES.entries.firstOrNull { name.startsWith(it.key) }?.value
        DD_BIONIC, DD_XBOX -> "fex"
        else -> null
    }

    internal val CATALOG_ORDER: Comparator<CatalogItem> =
        compareBy<CatalogItem> { it.comp }.thenBy { it.release == DD_NIGHTLY }.then(newestFirst { it.file })

    private fun pairingSourceMatches(stable: CatalogItem, nightly: CatalogItem): Boolean =
        stable.repository == nightly.repository && stable.sourceId == nightly.sourceId

    internal fun nightlyPairs(items: List<CatalogItem>): Map<CatalogItem, CatalogItem> {
        val stable = items.filter { it.release != DD_NIGHTLY }
        return items.filter { it.release == DD_NIGHTLY }.mapNotNull { n ->
            val base = n.file.removePrefix("DD-").removeSuffix("-nightly.wcp").substringBefore('+')
            val rev = Regex(Regex.escape(base) + "(-\\d+)?-linux\\.wcp")
            stable.filter { it.comp == n.comp && pairingSourceMatches(it, n) && rev.matches(it.file) }
                .maxWithOrNull { a, b -> ProtonExtras.compareVersions(a.file, b.file) }?.let { it to n }
        }.groupBy({ it.first }, { it.second })
            .mapValues { (_, ns) -> ns.maxWith { a, b -> ProtonExtras.compareVersions(a.file, b.file) } }
    }

    internal fun allowedDownload(url: String) = DOWNLOAD_REPOS.any {
        url.startsWith("https://github.com/$it/releases/download/", ignoreCase = true)
    }

    private fun storageFilename(comp: String, repo: String, name: String, tag: String, sha: String, sourceId: String): String =
        if (keepsBuiltInFilename(comp, repo, name, tag)) safeName(name)
        else "$sha-$sourceId${if (comp == "fex" && bionicFex(name)) "-bionic" else ""}.wcp"

    private fun resolveLegacyLocalFile(context: Context, item: CatalogItem): CatalogItem {
        val dir = packagesDir(context)
        val qualified = storageFilename(item.comp, item.repository, item.file, item.release, item.digest.substringAfter(':'), item.sourceId)
        val preferred = File(dir, safeName(qualified))
        val oldQualified = File(dir, "${item.digest.substringAfter(':')}-${item.sourceId}.wcp")
        val builtIn = item.repository in DOWNLOAD_REPOS && item.sourceId == RepositorySources.source(item.repository).id
        val abi = if (item.comp == "fex" && bionicFex(item.file)) "-bionic" else ""
        val remote = File(dir, "${item.digest.substringAfter(':')}-${item.sourceId}-remote$abi.wcp")
        val candidates = listOfNotNull(preferred, remote, oldQualified.takeIf { builtIn || item.comp == "fex" && bionicFex(item.file) },
            File(dir, safeName(item.file)).takeIf { builtIn }).distinct()
        for (file in candidates) {
            if (!file.isFile) continue
            if (synchronized(lock) { receiptMatches(file, item) }) return item.copy(localFile = file.name)
            // Do not strand a damaged selection under its previous local name. The
            // repair still has to match the selected digest or legacy payload.
            if (file.zeroFilled() && file.name in selectedPackages(context)) return item.copy(localFile = file.name)
            if (file.length() != item.size) continue
            if (file == oldQualified && preferred != oldQualified && readProvenance(file) != null) continue
            val identity = runCatching { fileIdentity(file) }.getOrNull() ?: continue
            if (!matchesCatalogPackage(context, file, item)) continue
            synchronized(lock) {
                if (unchangedFile(file, identity) && writeProvenance(file, item)) {
                    return item.copy(localFile = file.name)
                }
            }
        }
        return item.copy(localFile = if (preferred.isFile) remote.name else preferred.name)
    }

    // A legacy digest-only name cannot identify the ABI without a readable receipt.
    private fun writeProvenance(file: File, item: CatalogItem): Boolean =
        runCatching {
            packageReceiptWriter(provenanceFile(file), provenance(item).toString().toByteArray(Charsets.UTF_8))
            receiptMatches(file, item)
        }.onFailure { Log.w(TAG, "component provenance ${file.name}", it) }.getOrDefault(false)

    private fun matchesCatalogPackage(context: Context, file: File, item: CatalogItem): Boolean = runCatching {
        file.length() == item.size && packageHasher(file).equals(item.digest.substringAfter(':'), true) &&
            packageInfo(context, file, validateArchive = true).comp == item.comp
    }.getOrDefault(false)

    // AtomicFile.openRead() can discard an in-progress write's staging file.
    private fun readProvenance(file: File): JSONObject? = synchronized(lock) {
        runCatching {
            val receiptFile = provenanceFile(file)
            if (!receiptFile.isFile || receiptFile.length() !in 1..64L * 1024) return@synchronized null
            AtomicFile(receiptFile).openRead().use {
                JSONObject(RepositorySources.readBounded(it, 64 * 1024).toString(Charsets.UTF_8))
            }.takeIf { it.optInt("schema") == 1 && it.optLong("size") == file.length() }
        }.getOrNull()
    }

    internal fun storedReleaseName(context: Context, file: String): String =
        readProvenance(File(packagesDir(context), safeName(file)))?.optString("name")?.takeIf(String::isNotEmpty) ?: file

    internal fun storedReleaseRepository(context: Context, file: String): String? =
        readProvenance(File(packagesDir(context), safeName(file)))?.optString("repository")?.takeIf(String::isNotEmpty)

    private fun receiptMatches(file: File, item: CatalogItem): Boolean = runCatching {
        if (file.length() != item.size) return false
        val receipt = readProvenance(file) ?: return false
        receipt.getString("scope") == sourceScope(item.comp) && receipt.getString("sourceId") == item.sourceId &&
            receipt.getString("repository") == item.repository && receipt.getLong("repositoryId") == item.repositoryId &&
            receipt.getLong("releaseId") == item.releaseId && receipt.getString("tag") == item.release &&
            receipt.getLong("assetId") == item.assetId && receipt.getString("name") == item.file &&
            receipt.getString("sha256") == item.digest.substringAfter(':')
    }.getOrDefault(false)

    private fun provenance(item: CatalogItem): JSONObject = JSONObject().put("schema", 1)
        .put("scope", sourceScope(item.comp)).put("sourceId", item.sourceId)
        .put("repository", item.repository).put("repositoryId", item.repositoryId)
        .put("releaseId", item.releaseId).put("tag", item.release).put("assetId", item.assetId)
        .put("name", item.file).put("size", item.size).put("sha256", item.digest.substringAfter(':'))

    private fun <T> newestFirst(of: (T) -> String): Comparator<T> =
        Comparator { a, b -> ProtonExtras.compareVersions(of(b), of(a)) }

    internal data class ForcedPackage(
        val families: Set<GpuInfo.Family>,
        val comp: String,
        val file: String,
        val release: String,
        val models: Set<Int> = emptySet(),
        val autoFile: String? = null,
        val autoRelease: String? = null,
    ) {
        fun matches(gpu: GpuInfo) = gpu.family in families && (models.isEmpty() || gpu.model in models)

        fun autoRule(): ForcedPackage? =
            if (autoFile != null && autoRelease != null) copy(file = autoFile, release = autoRelease, autoFile = null, autoRelease = null) else null
    }

    internal val FORCED_PACKAGES = listOf(
        ForcedPackage(setOf(GpuInfo.Family.A6XX), "dxvk", "dxvk-gplasync-3.2.1-a6xx-1-linux.wcp", "Dxvk-gplasync-Linux",
            autoFile = "dxvk-gplasync-arm64ec-3.2.1-a6xx-1-linux.wcp", autoRelease = "Dxvk-gplasync-Linux"),
    )

    private fun keepsBuiltInFilename(comp: String, repository: String, file: String, release: String): Boolean =
        repository == DD_COMPONENTS && (release == DD_BIONIC || release == DD_XBOX ||
            fixedPackageName(comp, file, release) || XboxBackCompatComponents.fixedPackage(comp, file, release))

    internal fun fixedPackageName(comp: String, file: String, release: String): Boolean =
        FORCED_PACKAGES.any { it.comp == comp && (it.file == file && it.release == release || it.autoFile == file && it.autoRelease == release) } ||
            (comp == "dxvk" && release == "Dxvk-Linux" &&
                (file == DXVK_FOR_VULKAN_1_1 || file == DXVK_FOR_VULKAN_1_3_NO_INT64))

    internal fun autoDxvk(gpu: GpuInfo): ForcedPackage? = forcedDxvk(gpu)?.autoRule()

    internal fun forcedDxvk(gpu: GpuInfo): ForcedPackage? = FORCED_PACKAGES.firstOrNull { it.comp == "dxvk" && it.matches(gpu) }

    private val ARM64EC_PROBE = mapOf("dxvk" to "d3d11.dll", "vkd3d" to "d3d12.dll")

    fun arm64ec(context: Context, p: Proton, comp: String): Boolean? = stockProbe(context, p, comp, arm64Only = false)

    fun arm64x(context: Context, p: Proton, comp: String): Boolean? = stockProbe(context, p, comp, arm64Only = true)

    fun packageArm64x(context: Context, file: String, comp: String): Boolean =
      packageArm64x(File(packagesDir(context), safeName(file)), comp)

    private fun packageArm64x(f: File, comp: String): Boolean {
        val dir = "${COMP_DIR[comp] ?: return false}/aarch64-windows/"
        if (!f.isFile) return false
        return runCatching {
            readWcp(f) { tar ->
                val dlls = sequence {
                    var entries = 0
                    while (true) {
                        val entry = tar.nextTarEntry ?: break
                        require(++entries <= MAX_WCP_ENTRIES) { "Component archive has too many entries" }
                        val rel = safeArchivePath(entry)
                        if (!entry.isFile || !rel.startsWith(dir)) continue
                        require(entry.size in 0..MAX_WCP_FILE_BYTES) { "archive entry is too large" }
                        yield(rel.removePrefix(dir) to tar)
                    }
                }
                ComponentUpdates.allArm64x(dlls, COMP_DLLS.getValue(comp))
            }
        }.getOrDefault(false)
    }

    private fun stockProbe(context: Context, p: Proton, comp: String, arm64Only: Boolean): Boolean? {
        val rel = "${COMP_DIR[comp] ?: return null}/aarch64-windows/${ARM64EC_PROBE.getValue(comp)}"
        val original = synchronized(lock) {
            val swapped = loadState(context).optJSONObject("active")?.optJSONObject(p.id)?.optJSONObject(comp)
                ?.let { liveSelection("active", it, p) } == true
            if (!swapped) return runCatching {
                File(p.dir, rel).inputStream().use { ComponentUpdates.hybridImage(it, arm64Only) }
            }.getOrNull()
            originalFile(context, p, comp).takeIf { it.isFile } ?: return null
        }
        return runCatching {
            readWcp(original) { tar ->
                var entries = 0
                while (true) {
                    val entry = tar.nextTarEntry ?: break
                    require(++entries <= MAX_WCP_ENTRIES) { "Component archive has too many entries" }
                    if (safeArchivePath(entry) == rel && entry.isFile) {
                        require(entry.size in 0..MAX_WCP_FILE_BYTES) { "archive entry is too large" }
                        return@readWcp ComponentUpdates.hybridImage(tar, arm64Only)
                    }
                }
                null
            }
        }.getOrNull()
    }

    // DroidDeck-Bionic loads only Android builds of FEX's unix libraries; other Protons only glibc builds.
    internal fun bionicTool(dirName: String?): Boolean = dirName?.startsWith("DroidDeck-Bionic") == true

    internal fun bionicFex(file: String): Boolean = file.endsWith("-bionic.wcp", ignoreCase = true)

    internal fun fexFits(toolDir: String?, file: String): Boolean = bionicTool(toolDir) == bionicFex(file)

    internal fun fexTwin(file: String): String? = when {
        file.endsWith("-linux.wcp", ignoreCase = true) -> file.dropLast("-linux.wcp".length) + "-bionic.wcp"
        file.endsWith("-bionic.wcp", ignoreCase = true) -> file.dropLast("-bionic.wcp".length) + "-linux.wcp"
        else -> null
    }

    internal fun launchFex(toolDir: String, file: String, stored: (String) -> Boolean): String? =
        if (fexFits(toolDir, file)) file else fexTwin(file)?.takeIf(stored)

    internal fun <T> forTool(comp: String, toolDir: String?, items: List<T>, selected: String? = null, file: (T) -> String): List<T> =
        if (comp != "fex") items else items.filter { file(it) == selected || fexFits(toolDir, file(it)) }

    private fun fexReleaseTag(name: String) = if (bionicFex(name)) DD_BIONIC else "FexCore-Linux"

    private fun storedFexRelease(context: Context, name: String): String? {
        val dir = packagesDir(context)
        val release = fexReleaseTag(name)
        val legacy = File(dir, safeName(name))
        val candidates = dir.listFiles { file -> file.name.endsWith(".wcp") }
            .orEmpty().filter { Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
            .sortedBy { it.name }
        val sources = if (release == "FexCore-Linux") listOf(DD_COMPONENTS, "the412banner/nightlies") else listOf(DD_COMPONENTS)
        // Keep an installed Linux twin from before the mirror migration usable offline.
        // Only the official mirror is eligible for new built-in downloads.
        for (repo in sources) {
            val sourceId = RepositorySources.source(repo).id
            candidates.firstOrNull { file ->
                val receipt = readProvenance(file) ?: return@firstOrNull false
                receipt.optString("scope") == sourceScope("fex") &&
                    receipt.optString("repository") == repo && receipt.optString("sourceId") == sourceId &&
                    receipt.optString("tag") == release && receipt.optString("name") == name
            }?.let { return it.name }
        }
        return legacy.takeIf {
            Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) && readProvenance(it) == null
        }?.name
    }

    internal fun storedTwinLookup(context: Context): (String) -> String? {
        val found = HashMap<String, String?>()
        return { file ->
            fexTwin(storedReleaseName(context, file))?.let { name ->
                if (!found.containsKey(name)) found[name] = storedFexRelease(context, name)
                found[name]
            }
        }
    }

    internal fun launchStoredFex(context: Context, toolDir: String, file: String): String? {
        val release = storedReleaseName(context, file)
        return if (fexFits(toolDir, release)) file else fexTwin(release)?.let { storedFexRelease(context, it) }
    }

    internal fun forStoredTool(comp: String, toolDir: String?, items: List<Package>, selected: String? = null): List<Package> =
        if (comp != "fex") items else items.filter { it.file == selected || fexFits(toolDir, it.releaseName) }

    fun supports(p: Proton, comp: String): Boolean =
        if (comp == "fex") File(p.dir, FEX_FILES.first()).isFile else File(p.dir, "${COMP_DIR.getValue(comp)}/aarch64-windows").isDirectory

    fun hardwareDxvk(context: Context): Boolean =
        runtimeManaged(context, "dxvk") || FORCED_PACKAGES.any { it.comp == "dxvk" && it.matches(GpuInfo.detect()) } ||
            (com.droiddeck.launcher.core.DeviceSupport.vkBridge(context) && !SessionPrefs.bridgeProtonDxvk(context) &&
                bridgeDxvk(AppVulkan.detect(context)) != null)

    fun autoDxvkHeld(context: Context): Boolean =
        hardwareDxvk(context) && (runtimeManaged(context, "dxvk") || autoDxvk(GpuInfo.detect()) == null)

    fun pinnedAutoDxvk(context: Context): String? =
        if (SessionPrefs.componentMode(context, "dxvk") == ComponentUpdates.AUTO) autoDxvk(GpuInfo.detect())?.file else null

    data class Choice(val file: String, val auto: Boolean, val protonVersion: String)

    fun activeChoices(context: Context): Map<String, Map<String, Choice>> = synchronized(lock) {
        val active = loadState(context).optJSONObject("active") ?: return emptyMap()
        active.keys().asSequence().toList().associateWith { pid ->
            val comps = active.optJSONObject(pid) ?: JSONObject()
            comps.keys().asSequence().toList().mapNotNull { c ->
                comps.optJSONObject(c)?.let { c to Choice(it.optString("file"), it.optBoolean("auto"), it.optString("protonVersion")) }
            }.toMap()
        }
    }

    fun selectedPackages(context: Context): Set<String> = synchronized(lock) {
        packagesInUse(loadState(context), packageOwners(context), storedTwinLookup(context)) { storedReleaseName(context, it) }
    }

    fun deleteUnused(context: Context, file: String): Boolean = synchronized(lock) {
        val name = safeName(file)
        val f = File(packagesDir(context), name)
        if (!f.isFile || name in selectedPackages(context)) return false
        deletePackage(context, name)
        true
    }

    fun storedFiles(context: Context): List<String> =
        packagesDir(context).listFiles()?.filter { it.isFile && it.name.endsWith(".wcp") }?.map { it.name } ?: emptyList()

    fun isStored(context: Context, file: String): Boolean =
      File(packagesDir(context), safeName(file)).let { it.isFile && !it.zeroFilled() }

    internal fun forcedPackageWanted(activeFile: String?, protonVersionMatches: Boolean): Boolean =
        activeFile.isNullOrEmpty() || !protonVersionMatches

    internal fun bridgeDxvk(vk: AppVulkan?): ForcedPackage? = when {
        vk == null -> null
        !vk.atLeast(1, 1) -> null
        !vk.atLeast(1, 3) -> ForcedPackage(emptySet(), "dxvk", DXVK_FOR_VULKAN_1_1, "Dxvk-Linux")
        vk.shaderInt64 == false || (vk.maxPushConstants ?: 256) < 256 ->
            ForcedPackage(emptySet(), "dxvk", DXVK_FOR_VULKAN_1_3_NO_INT64, "Dxvk-Linux")
        else -> null
    }

    internal const val DXVK_FOR_VULKAN_1_1 = "dxvk-1.10.3-linux.wcp"
    internal const val DXVK_FOR_VULKAN_1_3_NO_INT64 = "dxvk-2.6.2-linux.wcp"

    internal val FORCED_ASSETS = listOf(
        nightlyAsset(DXVK_FOR_VULKAN_1_1, "Dxvk-Linux", 2820271, "sha256:215b8b9715f2d51b4c93c166d92e0b68afcdce41ec5c8cbac093f8cc86051a77"),
        nightlyAsset(DXVK_FOR_VULKAN_1_3_NO_INT64, "Dxvk-Linux", 3880066, "sha256:62f3dcafafd94d1e28776dadb5589a55fb08660a24736200e5f0638f59a84845"),
        nightlyAsset("dxvk-gplasync-3.2.1-a6xx-1-linux.wcp", "Dxvk-gplasync-Linux", 8724379, "sha256:5cf0f3ddd5d48e704cf43ce0ea8233884f945ae2a6bb8adef2af2aae4cabfaaf"),
        nightlyAsset("dxvk-gplasync-arm64ec-3.2.1-a6xx-1-linux.wcp", "Dxvk-gplasync-Linux", 6551296, "sha256:6bcdc07c803cc51fee0599db00e40105a8aa13dc418d56c711d959b63080045d"),
    )

    private fun nightlyAsset(file: String, release: String, size: Long, digest: String) =
        CatalogItem(file, RELEASES.getValue(release), release, "https://github.com/$DD_COMPONENTS/releases/download/$release/$file", size, digest)

    private data class ForcedRule(
        val pkg: ForcedPackage,
        val auto: Boolean,
        val covers: (Proton) -> Boolean,
        val replaces: Set<String> = emptySet(),
        val label: String? = null,
        val overridesUpdater: Boolean = false,
    )

    internal fun autoDxvkUndoWanted(bridgeSession: Boolean, keepProtonDxvk: Boolean, vulkan: AppVulkan?, bridgeRule: ForcedPackage?): Boolean =
        !bridgeSession || keepProtonDxvk || (vulkan != null && bridgeRule == null)

    private fun dropQueuedAuto(context: Context, installed: List<Proton>) = synchronized(lock) {
        val state = loadState(context)
        var changed = false
        for (p in installed) {
            val q = state.optJSONObject("queued")?.optJSONObject(p.id) ?: continue
            if (q.optJSONObject("dxvk")?.optBoolean("auto") == true) { q.remove("dxvk"); changed = true }
        }
        if (changed) saveState(context, state)
    }

    internal fun manualQueued(entry: JSONObject?): Boolean = entry != null && !entry.optBoolean("auto")

    internal fun autoChoiceStale(entry: JSONObject?, wantedFile: String?): Boolean =
        entry != null && entry.optBoolean("auto") && entry.optString("file") != wantedFile

    internal fun catalogRepository(@Suppress("UNUSED_PARAMETER") release: String): String = DD_COMPONENTS

    internal fun updaterChoiceStale(entry: JSONObject?, wantedFile: String, updaterFiles: Set<String>): Boolean =
        entry != null && !entry.optBoolean("auto") && entry.optString("file").let { it != wantedFile && it in updaterFiles }

    internal fun catalogMatch(items: List<CatalogItem>, file: String, release: String): CatalogItem? =
        items.firstOrNull { it.file == file && it.release == release && it.repository == catalogRepository(release) }

    private val forcedLock = Any()

    fun ensureForcedPackages(context: Context): String? = synchronized(forcedLock) { ensureForcedPackages(
        context, GpuInfo.detect(),
        { file, release -> catalogItem(context, file, release) },
        { download(context, it) {} },
        { id, file -> swap(context, id, file) },
        vulkan = AppVulkan.detect(context),
        bridgeSession = com.droiddeck.launcher.core.DeviceSupport.vkBridge(context),
        applyAuto = { id, file -> swap(context, id, file, auto = true) },
        undoAuto = { id, comp -> undoAutoChoice(context, id, comp) },
        keepProtonDxvk = SessionPrefs.bridgeProtonDxvk(context),
        autoPossible = !com.droiddeck.launcher.core.DeviceSupport.adreno(),
        dxvkAuto = pinnedAutoDxvk(context) != null,
        updaterApplied = ComponentUpdater.appliedChoices(context),
    ) }

    fun settleAutoDxvk(context: Context) {
        val app = context.applicationContext
        Thread({
            runCatching { ensureForcedPackages(app) }
                .onSuccess { if (it != null) Log.i(TAG, it) }
                .onFailure { Log.w(TAG, "automatic DXVK", it) }
        }, "auto-dxvk").start()
    }

    internal fun undoAutoChoice(context: Context, protonId: String, comp: String): String = synchronized(lock) {
        val p = proton(context, protonId)
        val state = loadState(context)
        val entry = state.sub("active").optJSONObject(p.id)?.optJSONObject(comp)
        val sameProton = entry?.optString("protonVersion") == p.version
        if (sameProton && originalFile(context, p, comp).isFile)
            return restore(context, protonId, comp, safeName(p.version))
        if (sameProton) {
            Log.w(TAG, "${p.name}: its own ${LABEL[comp]} copy is gone; keeping ${entry?.optString("label")}")
            return "${LABEL[comp]}: ${p.name} keeps ${entry?.optString("label")} (its own copy is gone)"
        }
        state.sub("active").optJSONObject(p.id)?.remove(comp)
        saveState(context, state)
        "${LABEL[comp]}: ${p.name} keeps its own copy"
    }

    internal fun ensureForcedPackages(
        context: Context,
        gpu: GpuInfo,
        lookup: (file: String, release: String) -> CatalogItem?,
        fetch: (CatalogItem) -> Unit,
        apply: (protonId: String, file: String) -> String,
        vulkan: AppVulkan? = null,
        bridgeSession: Boolean = false,
        applyAuto: (protonId: String, file: String) -> String = apply,
        undoAuto: (protonId: String, comp: String) -> String = { _, _ -> "" },
        keepProtonDxvk: Boolean = false,
        autoPossible: Boolean = true,
        dxvkAuto: Boolean = false,
        follows: (Proton) -> Boolean = ComponentUpdates::follows,
        updaterApplied: Map<String, Set<String>> = emptyMap(),
    ): String? {
        val chooseDxvk = bridgeSession && !keepProtonDxvk
        val bridgeRule = if (chooseDxvk) bridgeDxvk(vulkan) else null
        val family = FORCED_PACKAGES.filter { it.matches(gpu) }
        val pinned = if (dxvkAuto) family.mapNotNull { base -> base.autoRule()?.let { base to it } } else emptyList()
        val rules = family.map { base -> ForcedRule(base, false, if (pinned.any { it.first == base }) { p -> !follows(p) } else { _ -> true }) } +
            pinned.map { (base, rule) -> ForcedRule(rule, true, follows, replaces = setOf("dxvk-2.7.1-linux.wcp", base.file)) } +
            listOfNotNull(bridgeRule?.let { ForcedRule(it, true, { true }, label = "${vulkan?.label}: DXVK ${it.file}", overridesUpdater = true) })
        if (rules.isEmpty() && !autoPossible) return null
        val installed = protons(context)
        val lines = mutableListOf<String>()
        fun each(p: Proton, what: () -> String): String =
            runCatching(what).getOrElse { e -> Log.w(TAG, "${p.name}: ${e.message}", e); "${p.name}: ${e.message ?: e.javaClass.simpleName}" }
        if (autoPossible && autoDxvkUndoWanted(bridgeSession, keepProtonDxvk, vulkan, bridgeRule)) {
            dropQueuedAuto(context, installed)
            val state = loadState(context)
            for (p in installed) {
                val entry = state.optJSONObject("active")?.optJSONObject(p.id)?.optJSONObject("dxvk")
                if (autoChoiceStale(entry, null)) lines.add(each(p) { undoAuto(p.id, "dxvk") })
            }
        }
        for ((rule, auto, covers, replaces, label, overridesUpdater) in rules) {
            fun wanted(state: JSONObject, p: Proton): Boolean {
                val active = state.optJSONObject("active")?.optJSONObject(p.id)?.optJSONObject(rule.comp)
                val current = active?.optString("protonVersion") == p.version
                val queued = state.optJSONObject("queued")?.optJSONObject(p.id)?.optJSONObject(rule.comp)
                return covers(p) && !manualQueued(queued) && (forcedPackageWanted(active?.optString("file"), current) ||
                    (auto && autoChoiceStale(active, rule.file)) || (replaces.isNotEmpty() && current && active?.optString("file").orEmpty() in replaces) ||
                    (overridesUpdater && current && updaterChoiceStale(active, rule.file, updaterApplied[p.id].orEmpty())))
            }
            val selected = loadState(context)
            val targets = installed.filter { wanted(selected, it) }
            if (targets.isEmpty()) continue
            val missing = runCatching { missingPackage(context, rule, lookup, fetch) }.getOrElse { e ->
                Log.w(TAG, "${rule.file}: ${e.message}", e)
                "${rule.file} could not be downloaded: ${e.message ?: e.javaClass.simpleName}"
            }
            if (missing != null) {
                lines.add(missing)
                continue
            }
            if (label != null) lines.add(label)
            lines.add(targets.joinToString("; ") { p ->
                synchronized(lock) {
                    val state = loadState(context)
                    when {
                        !wanted(state, p) -> {
                            val kept = state.optJSONObject("queued")?.optJSONObject(p.id)?.optJSONObject(rule.comp)?.takeIf { manualQueued(it) }
                                ?: state.optJSONObject("active")?.optJSONObject(p.id)?.optJSONObject(rule.comp)
                            "${LABEL[rule.comp]}: ${p.name} keeps ${kept?.optString("label").orEmpty()}"
                        }
                        auto -> each(p) { applyAuto(p.id, rule.file) }
                        else -> apply(p.id, rule.file)
                    }
                }
            })
        }
        return lines.filter { it.isNotEmpty() }.joinToString("; ").ifEmpty { null }
    }

    private fun usablePackage(context: Context, wcp: File): Boolean = synchronized(lock) {
      if (!wcp.isFile) return false
      if (runCatching { packageInfo(context, wcp) }.isSuccess) return true
      // Removing a selected archive here would bypass identity checks on the next download.
      if (wcp.name !in selectedPackages(context)) {
        check(wcp.delete()) { "Could not remove ${wcp.name}" }
        provenanceFile(wcp).delete()
      }
      false
    }

    private fun missingPackage(
        context: Context,
        rule: ForcedPackage,
        lookup: (file: String, release: String) -> CatalogItem?,
        fetch: (CatalogItem) -> Unit,
    ): String? {
        val wcp = File(packagesDir(context), safeName(rule.file))
        if (usablePackage(context, wcp)) return null
        val item = lookup(rule.file, rule.release)
            ?: return "${rule.file} is not in the package listing; ${LABEL.getValue(rule.comp)} stays on the Proton's copy"
        fetch(item)
        return null
    }

    internal fun catalogItem(context: Context, file: String, release: String): CatalogItem? {
        val components = assetComp(release, file)?.let { setOf(it) } ?: COMPONENTS.toSet()
        val item = resolveCatalogItem(file, release, { catalog(context, false, components).items },
            { catalog(context, true, components).items }) ?: return null
        if (item.sourceId.isNotEmpty()) return item
        // Pinned fallback assets are subject to the same source policy as the listing.
        val source = RepositorySources.visible(context, sourceScope(item.comp), sourceBuiltIns(item.comp))
            .singleOrNull { it.repository == item.repository } ?: return null
        return item.copy(sourceId = source.id, repositoryId = source.repositoryId ?: 0)
    }

    internal fun resolveCatalogItem(
        file: String,
        release: String,
        cached: () -> List<CatalogItem>,
        refresh: () -> List<CatalogItem>,
    ): CatalogItem? = catalogMatch(cached(), file, release) ?: catalogMatch(refresh(), file, release) ?: catalogMatch(FORCED_ASSETS, file, release)

    internal fun commitDownloadedPackage(
        context: Context,
        item: CatalogItem,
        generation: Long?,
        commit: () -> Unit,
    ): Unit = synchronized(lock) {
        if (generation == null) {
            require(item.sourceId.isEmpty()) { "Qualified component download has no source generation" }
            commit()
        } else RepositorySources.whileCurrent(
            context, sourceScope(item.comp), sourceBuiltIns(item.comp), item.sourceId, generation,
        ) { commit() }
    }

    private data class DownloadPreparation(
        val existed: Boolean,
        val identical: Boolean,
        val fileKey: Any?,
        val backup: File?,
    )

    private data class FileIdentity(val fileKey: Any, val size: Long, val modified: FileTime)

    private fun fileIdentity(file: File): FileIdentity {
        val attributes = Files.readAttributes(
            file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS,
        )
        require(attributes.isRegularFile && !attributes.isSymbolicLink && attributes.fileKey() != null) {
            "Downloaded component identity is unavailable"
        }
        return FileIdentity(requireNotNull(attributes.fileKey()), attributes.size(), attributes.lastModifiedTime())
    }

    private fun unchangedFile(file: File, identity: FileIdentity): Boolean = runCatching {
        val attributes = Files.readAttributes(
            file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS,
        )
        attributes.isRegularFile && !attributes.isSymbolicLink &&
            attributes.fileKey() == identity.fileKey && attributes.size() == identity.size && attributes.lastModifiedTime() == identity.modified
    }.getOrDefault(false)

    private fun prepareDownloadedPackage(dest: File, item: CatalogItem): DownloadPreparation {
        val existed = dest.exists()
        check(!existed || dest.isFile) { "Invalid existing component package ${dest.name}" }
        val fileKey = if (existed) Files.readAttributes(
            dest.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS,
        ).fileKey() ?: throw IOException("Existing component identity is unavailable") else null
        val identical = existed && packageHasher(dest).equals(item.digest.substringAfter(':'), true)
        val backup = if (existed && !identical) {
            File.createTempFile(".component-", ".backup", dest.parentFile).also { previous ->
                try {
                    packageBackupWriter(dest, previous)
                } catch (error: Throwable) {
                    previous.delete()
                    throw error
                }
            }
        } else null
        return DownloadPreparation(existed, identical, fileKey, backup)
    }

    private fun unchangedDestination(dest: File, prepared: DownloadPreparation): Boolean {
        if (!prepared.existed) return !dest.exists()
        if (!dest.isFile) return false
        return runCatching {
            Files.readAttributes(dest.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()
        }.getOrNull() == prepared.fileKey
    }

    private fun storeDownloadedPackage(
        context: Context,
        part: File,
        dest: File,
        item: CatalogItem,
        generation: Long,
        partIdentity: FileIdentity,
    ) {
        val prepared = prepareDownloadedPackage(dest, item)
        val backup = prepared.backup
        var destinationTouched = false
        var keepBackup = false
        var staleCache: File? = null
        try {
            synchronized(lock) {
                check(unchangedFile(part, partIdentity)) { "Downloaded component changed before publication" }
                check(unchangedDestination(dest, prepared)) { "Component package changed while downloading" }
                try {
                    RepositorySources.whileCurrent(
                        context, sourceScope(item.comp), sourceBuiltIns(item.comp), item.sourceId, generation,
                    ) {
                        if (!prepared.identical) {
                            staleCache = storePackage(
                                context, part, dest, download = item, prechecked = true, deferCacheCleanup = true,
                                onDestinationTouched = { destinationTouched = true },
                            )
                        }
                        packageReceiptWriter(provenanceFile(dest), provenance(item).toString().toByteArray(Charsets.UTF_8))
                    }
                } catch (error: Throwable) {
                    if (destinationTouched && backup != null) {
                        val restored = backup.renameTo(dest) ||
                            ((!dest.exists() || dest.delete()) && backup.renameTo(dest))
                        if (!restored) {
                            // Keep the previous bytes for recovery if the filesystem refuses restoration.
                            keepBackup = true
                            if (dest.exists() && !dest.delete()) Log.e(TAG, "Could not remove uncommitted component ${dest.name}")
                            error.addSuppressed(IOException("Could not restore ${dest.name}; backup retained at ${backup.path}"))
                        }
                    } else if (destinationTouched && !prepared.existed && dest.exists() && !dest.delete()) {
                        error.addSuppressed(IOException("Could not remove uncommitted component ${dest.name}"))
                    }
                    throw error
                }
                if (prepared.identical && dest.name in selectedPackages(context) && !hasLaunchReaders(context)) {
                    republish(context)
                }
                staleCache = staleCache?.let { detachUnpackedCache(it, dest.name) }
            }
            staleCache?.let { cache ->
                runCatching { cleanupUnpackedCache(cache, dest.name) }
                    .onFailure { Log.w(TAG, "Could not clean stale unpacked files for ${dest.name}", it) }
            }
        } finally {
            part.delete()
            if (!keepBackup && backup?.exists() == true && !backup.delete()) {
                Log.w(TAG, "Could not remove component backup ${backup.name}")
            }
        }
    }

    fun download(context: Context, item: CatalogItem, progress: (Int) -> Unit): Package =
        downloadPackage(context, item) { part -> transfer(item, part, progress) }

    private fun transfer(item: CatalogItem, part: File, progress: (Int) -> Unit) =
        packageDownloader(item.url, part, item.digest.substringAfter(':'), progress)

    internal fun downloadPackage(context: Context, item: CatalogItem, transfer: (File) -> Boolean): Package =
        withDownload(context, item, transfer) { part, generation -> finishDownload(context, item, part, generation) }

    internal fun downloadCandidate(
        context: Context, item: CatalogItem, requireArm64x: Boolean,
        fetch: (File) -> Boolean = { part -> transfer(item, part) {} },
    ): Boolean = withDownload(context, item, fetch) { part, generation ->
        installDownload(context, item, part, generation, requireArm64x) != null
    }

    private fun <T> withDownload(
        context: Context, item: CatalogItem, transfer: (File) -> Boolean, finish: (File, Long?) -> T,
    ): T {
        val repository = RepositorySources.canonicalRepository(item.repository)
        val legacyUnbound = repository in DOWNLOAD_REPOS &&
            item.sourceId == RepositorySources.source(repository).id && item.repositoryId == 0L
        val generation = if (item.sourceId.isEmpty()) null else {
            val scope = sourceScope(item.comp)
            val builtIns = sourceBuiltIns(item.comp)
            val value = RepositorySources.generation(context, scope, builtIns)
            require(RepositorySources.visible(context, scope, builtIns).any {
                it.id == item.sourceId && it.repository == repository &&
                    (it.repositoryId == item.repositoryId || (legacyUnbound && it.repositoryId == null))
            } && RepositorySources.isCurrent(context, scope, builtIns, item.sourceId, value)) {
                "Component source is hidden, unavailable, or does not match its catalog"
            }
            value
        }
        require(releaseUrlMatches(repository, item.release, item.file, item.url)) {
            context.getString(R.string.cmgr_nightlies_only)
        }
        require((item.sourceId.isNotEmpty() && !legacyUnbound) || allowedDownload(item.url)) {
            context.getString(R.string.cmgr_nightlies_only)
        }
        require(Hashes.isGithubSha256(item.digest)) { context.getString(R.string.cmgr_list_predates_checksums) }
        require(item.size in 1..(2L * 1024 * 1024 * 1024)) { "Component archive has an invalid size" }
        val dest = File(packagesDir(context), safeName(item.localFile))
        val staging = File(dest.parentFile, ".downloads")
        val artifactKey = RepositorySources.digest("${item.comp}:${item.sourceId}:${item.url}:${item.digest}")
        val sha256 = item.digest.substringAfter(':')
        val current = {
            generation == null || RepositorySources.isCurrent(context, sourceScope(item.comp), sourceBuiltIns(item.comp), item.sourceId, generation)
        }
        return ResumableDownloads.withPartial(staging, artifactKey) { part ->
            var resume = false
            try {
                check(current()) { "Component source changed while downloading" }
                if (!transfer(part)) {
                    resume = current() && ResumableDownloads.retain(part, item.size, sha256)
                    error(context.getString(R.string.user_apps_download_failed))
                }
                check(current()) { "Component source changed while downloading" }
                finish(part, generation)
            } finally {
                if (!resume) Downloader.clearPartial(part)
            }
        }
    }

    internal fun finishDownload(context: Context, item: CatalogItem, part: File, generation: Long? = null): Package =
        checkNotNull(installDownload(context, item, part, generation, requireArm64x = false))

    private fun installDownload(
        context: Context, item: CatalogItem, part: File, generation: Long?, requireArm64x: Boolean,
    ): Package? {
        val dest = File(packagesDir(context), safeName(item.localFile))
        val partIdentity = fileIdentity(part)
        check(part.length() == item.size) { "Component archive size does not match" }
        check(Hashes.isGithubSha256(item.digest) && Hashes.sha256(part).equals(item.digest.substringAfter(':'), true)) {
            context.getString(R.string.cmgr_checksum_mismatch)
        }
        val info = packageInfo(context, part, validateArchive = true)
        require(info.comp == item.comp) { "Component archive type does not match its catalog" }
        // A repair can republish a manual selection, so admit the candidate before storing it.
        if (requireArm64x && !packageArm64x(part, item.comp)) return null
        if (generation == null) commitDownloadedPackage(context, item, null) {
            check(unchangedFile(part, partIdentity)) { "Downloaded component changed before publication" }
            storePackage(context, part, dest, download = item)
        } else storeDownloadedPackage(context, part, dest, item, generation, partIdentity)
        return info.copy(file = dest.name, source = item.repository, releaseName = item.file)
    }

    private fun releaseUrlMatches(repository: String, tag: String, name: String, url: String): Boolean =
        GitHubArtifacts.releaseAssetUrlMatches(repository, tag, name, url)
}
