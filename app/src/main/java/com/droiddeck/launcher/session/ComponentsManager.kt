package com.droiddeck.launcher.session

import com.droiddeck.launcher.core.Hashes
import com.droiddeck.launcher.R
import android.content.Context
import android.util.Log
import com.droiddeck.launcher.core.Downloader
import com.droiddeck.launcher.core.FileUtils
import com.droiddeck.launcher.core.GameEnvironment
import com.droiddeck.launcher.gpu.AppVulkan
import com.droiddeck.launcher.gpu.GpuInfo
import com.droiddeck.launcher.gpu.SystemVulkanDriver
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.github.luben.zstd.ZstdInputStream
import com.github.luben.zstd.ZstdOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap

object ComponentsManager {
    private const val TAG = "Components"
    internal const val DD_COMPONENTS = "Droid-Deck/DroidDeck-Components"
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
    private val SOURCES = RELEASES.keys.map { DD_COMPONENTS to it } + (DD_COMPONENTS to DD_NIGHTLY) + (DD_COMPONENTS to DD_BIONIC) +
        (DD_COMPONENTS to DD_XBOX)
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
    private const val I386 = "i386-windows"
    private val ARM_ARCHES = setOf("aarch64-windows", I386)
    private val X86_ARCHES = setOf("x86_64-windows", I386)
    private val PE_ARCHES = ARM_ARCHES + X86_ARCHES
    private val COMP_DLLS = mapOf(
        "dxvk" to setOf("d3d8.dll", "d3d9.dll", "d3d10.dll", "d3d10_1.dll", "d3d10core.dll", "d3d11.dll", "dxgi.dll"),
        "vkd3d" to setOf("d3d12.dll", "d3d12core.dll"),
    )
    // Valve's steampipe_fixups.json lists Proton's d3d8.dll and `proton` fails to start without it; DXVK before 2.4 has none.
    private const val PROTON_D3D8 = "d3d8.dll"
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
    data class Package(val file: String, val comp: String, val version: String, val description: String, val size: Long)
    data class CatalogItem(val file: String, val comp: String, val release: String, val url: String, val size: Long, val digest: String)
    data class ProtonView(
        val proton: Proton, val components: Map<String, Component>, val originals: List<Original>, val inUseByGame: Boolean,
        val reappliedAt: Long = 0,
        val sync: EsyncPacks.ToolState? = null,
    )
    data class Snapshot(val protons: List<ProtonView>, val packages: List<Package>)
    data class Catalog(val items: List<CatalogItem>, val fetchedAt: Long)

    private val lock = Any()
    private val guestTools = mutableSetOf<Any>()

    // The wrapper can be staging x86 DLLs before Proton or Wine is visible in /proc.
    internal fun reserveGuestTools(): Closeable = synchronized(lock) {
      val owner = Any()
      guestTools.add(owner)
      Closeable { synchronized(lock) { guestTools.remove(owner) } }
    }

    private fun root(context: Context) = LinuxRuntime.rootDir(context)
    private fun steam(context: Context) = File(root(context), "root/.local/share/Steam")
    fun steamLogs(context: Context) = File(steam(context), "logs")
    private fun host(context: Context, guest: String) = File(root(context), guest.removePrefix("/"))
    private fun dataDir(context: Context) = File(context.filesDir, "components").apply { mkdirs() }
    private fun packagesDir(context: Context) = File(dataDir(context), "packages").apply { mkdirs() }
    private fun originalsDir(context: Context) = File(dataDir(context), "originals").apply { mkdirs() }
    private fun stateFile(context: Context) = File(dataDir(context), "state.json")
    private fun catalogFile(context: Context) = File(dataDir(context), "catalog.json")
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

    private fun writeStateFile(file: File, text: String, staged: File = File(file.parentFile, file.name + ".tmp")) {
        try {
            writeSynced(staged, text)
            check(staged.renameTo(file)) { "Could not save component selections: ${file.name}" }
        } finally {
            staged.delete()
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
        val twin = fexTwin(file) ?: return
        if (protons(context).all { fexFits(it.dir.name, file) }) return
        synchronized(lock) { if (isStored(context, twin) || !twinDownloads.add(twin)) return }
        val app = context.applicationContext
        Thread({
            try {
                runCatching {
                    val item = catalogItem(app, twin, if (bionicFex(twin)) DD_BIONIC else "FexCore-Linux")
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
        fun assign(install: () -> Unit): Assigned = synchronized(lock) {
          if (gameComponents(context, scope)[comp] != expected) return Assigned.CHANGED
          install()
          setGameComponent(context, scope, comp, file) { runtimeManaged(context, it) }
          onSet()
          Assigned.SET
        }
        if (usablePackage(context, File(packagesDir(context), safeName(file)))) return assign {}
        val item = catalogItem(context, file, release) ?: return Assigned.NOT_LISTED
        return withDownload(context, item, { fetch(item, it) }) { part ->
          assign { finishDownload(context, item, part) }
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

    fun protons(context: Context): List<Proton> {
        val found = LinkedHashMap<String, Proton>()
        val bases = listOf(File(steam(context), "compatibilitytools.d") to false) +
            libraryRoots(context).map { File(it, "steamapps/common") to true }
        val rootPath = root(context).absolutePath.trimEnd('/')
        for ((base, valve) in bases) {
            val entries = base.listFiles()?.sortedBy { it.name } ?: continue
            for (dir in entries) {
                if (!isProtonTree(dir)) continue
                val real = runCatching { dir.canonicalPath }.getOrDefault(dir.path)
                if (found.containsKey(real)) continue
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
            (synchronized(lock) { guestTools.isNotEmpty() } && ProtonExtras.x86_64Build(proton.dir)) ||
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

    private fun peArches(dir: File) = if (ProtonExtras.x86_64Build(dir)) X86_ARCHES else ARM_ARCHES

    private fun owned(comp: String, rel: String, arches: Collection<String> = PE_ARCHES): Boolean {
      if (comp == "fex") return rel in FEX_FILES
      val directory = rel.substringBeforeLast('/')
      return arches.any { directory == "${COMP_DIR.getValue(comp)}/$it" } &&
        rel.substringAfterLast('/') !in listOf("", ".", "..") && rel.none(Char::isISOControl)
    }

    private fun fingerprint(dir: File, comp: String): Map<String, String> =
        compFiles(dir, comp).filter { owned(comp, it) }.associateWith { Hashes.sha256(File(dir, it)) }


    private fun normalize(name: String) = name.removePrefix("./").trimStart('/')

    private inline fun <T> readWcp(f: File, block: (TarArchiveInputStream) -> T): T =
        TarArchiveInputStream(ZstdInputStream(BufferedInputStream(FileInputStream(f), 1 shl 16))).use(block)

    private fun readProfile(context: Context, f: File): JSONObject = readWcp(f) { tar ->
        while (true) {
            val e = tar.nextTarEntry ?: break
            if (!e.isDirectory && normalize(e.name) == "profile.json") return@readWcp JSONObject(tar.readBytes().decodeToString())
        }
        throw IllegalArgumentException(context.getString(R.string.cmgr_no_profile, f.name))
    }

    private fun packageInfo(context: Context, f: File): Package {
        val prof = readProfile(context, f)
        val comp = TYPES[prof.optString("type")]
            ?: throw IllegalArgumentException(context.getString(R.string.cmgr_not_component_package, f.name, prof.optString("type")))
        return Package(f.name, comp, prof.optString("versionName", f.nameWithoutExtension), prof.optString("description"), f.length())
    }

    fun packages(context: Context): List<Package> = packagesDir(context).listFiles()
        ?.filter { it.isFile && it.name.endsWith(".wcp") }
        ?.mapNotNull { f -> runCatching { packageInfo(context, f) }.onFailure { Log.w(TAG, "skipping ${f.name}", it) }.getOrNull() }
        ?.sortedWith(newestFirst { it.version.ifEmpty { it.file } })
        ?: emptyList()

    private fun installFiles(context: Context, p: Proton, comp: String, wcp: File, state: JSONObject,
                             original: Boolean = false): Map<String, String> {
        val dir = p.dir
        val payload = linkedMapOf<String, File>()
        val arches = peArches(dir)
        try {
            readWcp(wcp) { tar ->
                while (true) {
                    val e = tar.nextTarEntry ?: break
                    val rel = normalize(e.name)
                    if (e.isDirectory || !rel.startsWith("files/")) continue
                    require(rel.split('/').none { it == ".." }) { "unsafe path $rel" }
                    if (!owned(comp, rel, arches) && COMP_DIR[comp]?.let { "$it/version" } != rel) continue
                    val destination = File(dir, rel)
                    val parent = requireNotNull(destination.parentFile)
                    check((parent.isDirectory || parent.mkdirs()) && !destination.isDirectory) { "could not place $rel" }
                    // ProtonOnCard can put each component directory on a different volume.
                    val out = payload.getOrPut(rel) { File.createTempFile(".dcm-", ".new", parent) }
                    FileOutputStream(out).use { tar.copyTo(it) }
                }
            }
            require(payload.isNotEmpty()) { "${wcp.name} has no applicable files" }
            val hashes = payload.mapValues { (rel, src) ->
                if (rel.endsWith(".so")) src.setExecutable(true, false)
                src.setReadable(true, false)
                if (bionicTool(dir.name) && comp != "fex" && owned(comp, rel)) src.setWritable(false, false)
                Hashes.sha256(src)
            }
            val removals = if (comp == "fex") {
              FEX_FILES.filter { !bionicTool(dir.name) && it.endsWith(".so") && it !in payload && File(dir, it).exists() }
            } else arches.flatMap { arch ->
              val folder = "${COMP_DIR.getValue(comp)}/$arch"
              if (payload.keys.none { it.startsWith("$folder/") }) emptyList()
              else File(dir, folder).list().orEmpty().filter { name ->
                val dll = name.lowercase()
                (original || dll != PROTON_D3D8) && dll in COMP_DLLS.getValue(comp) && "$folder/$name" !in payload
              }.map { "$folder/$it" }
            }
            val targets = payload.keys.filterTo(removals.toMutableSet()) { owned(comp, it, arches) }
            val queued = targets.isNotEmpty() && ProtonExtras.x86_64Build(dir) &&
              state.optJSONObject("queued")?.optJSONObject(p.id)?.has(comp) == true
            val marker = File(dir, ".droiddeck-$comp.pending")
            val previous = if (queued && marker.exists()) marker.readLines() else emptyList()
            if (queued) {
              // A failed drain does not stop session startup. Publish the previous selection before the first rename.
              state.sub("restoredDefaults").sub(p.id).put(comp, p.version)
              if (comp in COMP_DIR) {
                val extras = state.sub("x86PackageTargets").sub(p.id).sub(comp).sub(p.version)
                for (rel in payload.keys) {
                  if (owned(comp, rel, arches) && rel.substringAfterLast('/') !in COMP_DLLS.getValue(comp)) extras.put(rel, true)
                }
              }
              saveState(context, state)
              // A probe or attachment has no selection rows with which to repair a partial batch.
              writeStateFile(marker, (targets + previous).joinToString("\n", postfix = "\n"),
                File.createTempFile(".dcm-", ".tmp", dir))
            }
            for ((rel, src) in payload) check(src.renameTo(File(dir, rel))) { "could not place $rel" }
            for (rel in removals) check(File(dir, rel).delete()) { "could not remove $rel" }
            if (queued && targets.containsAll(previous)) {
              check(marker.delete()) { "could not finish $comp installation" }
            }
            return hashes
        } finally {
            payload.values.forEach { if (it.exists() && !it.delete()) Log.w(TAG, "Cannot remove staged component $it") }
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
      guestTools.isNotEmpty() || (!beforeGuest && SessionState.running) || SessionState.guestPid > 1 || SessionState.phase == SessionPhase.STOPPING ||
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
                    while (true) {
                        val e = tar.nextTarEntry ?: break
                        val rel = normalize(e.name)
                        if (e.isDirectory || !rel.startsWith("files/") || rel.split('/').any { it == ".." }) continue
                        val out = File(unpacked, rel)
                        out.parentFile?.mkdirs()
                        FileOutputStream(out).use { output ->
                          tar.copyTo(output)
                          output.fd.sync()
                        }
                    }
                }
                writeSynced(marker, "1\n")
            }
            return (cached ?: LaunchBundle(unpacked, comp)).also { bundles[key] = it }
        }

        fun managed(comp: String, arches: Set<String>) = if (comp == "fex") FEX_FILES.toSet() else buildSet {
            for (arch in arches) for (dll in COMP_DLLS.getValue(comp)) add("${COMP_DIR.getValue(comp)}/$arch/$dll")
        }

        val auxiliaryRemovals = mutableListOf<() -> Unit>()
        fun append(scope: String, p: Proton, comp: String, key: String, wcp: File, targets: Set<String> = peArches(p.dir)): Boolean {
            val bundle = unpack(key, wcp, comp) ?: return false
            val files = bundle.files
            // The wrapper inherits whole architectures from Default. Default itself inherits from the saved build.
            val arches = if (comp == "fex" || wcp == originalFile(context, p, comp)) targets else {
              val supplied = targets.filterTo(mutableSetOf()) { arch -> files.keys.any { it.startsWith("${COMP_DIR.getValue(comp)}/$arch/") } }
              if (scope == "*" && supplied != targets) {
                val original = originalFile(context, p, comp)
                check(original.isFile && append(scope, p, comp, "original-${p.id}-${safeName(p.version)}-$comp", original, targets - supplied)) {
                  context.getString(R.string.cmgr_original_missing)
                }
              }
              supplied
            }
            // A bionic tool never loses a FEX file: its launch.sh would put the whole bundled FEX back.
            val standard = if (comp == "fex" && bionicTool(p.dir.name)) emptySet() else managed(comp, arches)
            fun remove(rel: String) {
                lines.append(scope).append('\t').append(p.dir.name).append('\t').append(p.version).append('\t').append(comp)
                    .append('\t').append(rel).append("\t-\t-\n")
            }
            val removed = standard - files.keys
            val d3d8 = removed.filter { it.substringAfterLast('/') == PROTON_D3D8 }
            val x86Graphics = comp in COMP_DIR && ProtonExtras.x86_64Build(p.dir)
            // Publishing Proton's saved copy also brings back one an earlier version deleted.
            val original = originalFile(context, p, comp).takeIf { (x86Graphics || d3d8.isNotEmpty()) && it.isFile }
                ?.let { saved ->
                    runCatching { unpack("original-${p.id}-${safeName(p.version)}-$comp", saved, comp) }
                        .onFailure { Log.w(TAG, "Cannot read Proton's saved $comp", it) }.getOrNull()
                }
            val kept = d3d8.filterTo(mutableSetOf()) { original == null || it in original.files }
            if (x86Graphics) {
              // A pending batch can include an auxiliary DLL supplied only by the saved build.
              original?.files?.keys?.filterTo(kept) { it !in standard && it !in files && owned(comp, it, arches) }
              val history = state.sub("x86PackageTargets").sub(p.id).sub(comp)
              val extras = history.sub(p.version)
              for (rel in history.keys().asSequence().toList()) {
                if (history.opt(rel) == p.version && owned(comp, rel)) {
                  extras.put(rel, true)
                  history.remove(rel)
                }
              }
              if (wcp != originalFile(context, p, comp)) {
                for (rel in files.keys) if (owned(comp, rel, arches) && rel !in standard) extras.put(rel, true)
              }
              // A later profile can introduce a package-only target that Default must also undo.
              auxiliaryRemovals += {
                for (rel in extras.keys()) {
                  if (owned(comp, rel, arches) && rel !in files && rel !in standard && rel !in kept) remove(rel)
                }
              }
            }
            (removed - kept).forEach(::remove)
            fun publish(from: LaunchBundle, rel: String, src: File) {
                val guestSrc = "/" + src.relativeTo(root(context)).invariantSeparatorsPath
                lines.append(scope).append('\t').append(p.dir.name).append('\t').append(p.version).append('\t').append(comp)
                    .append('\t').append(rel).append('\t').append(from.hashes.of(rel, src)).append('\t').append(guestSrc).append('\n')
            }
            for (rel in kept) original?.let { own -> own.files[rel]?.let { publish(own, rel, it) } }
            for ((rel, src) in files) if (owned(comp, rel, arches)) publish(bundle, rel, src)
            return true
        }

        fun choice(p: Proton, comp: String, entry: JSONObject): Pair<String, File>? {
            val file = entry.optString("file")
            return if (file.startsWith("original ")) {
                val version = safeName(file.removePrefix("original "))
                "original-${p.id}-$version-$comp" to File(originalsDir(context), "${p.id}/$version/$comp.wcp")
            } else {
                val fit = (if (comp == "fex") launchFex(p.dir.name, file) { File(packagesDir(context), it).isFile } else file) ?: return null
                safeName(fit.removeSuffix(".wcp")) to File(packagesDir(context), fit)
            }.takeIf { it.second.isFile }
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
        val restored = state.optJSONObject("restoredDefaults")
        for (p in all) for (comp in COMPONENTS) {
            val entry = active.optJSONObject(p.id)?.optJSONObject(comp)
            val selected = entry?.takeIf { it.optString("protonVersion") == p.version }?.let { choice(p, comp, it) }
            if (selected != null) {
              if (append("*", p, comp, selected.first, selected.second)) continue
              fallbacks += p.dir.name to comp
              Log.w(TAG, "Falling back to ${p.name}'s original $comp")
            } else if (comp !in profiledComponents && restored?.optJSONObject(p.id)?.optString(comp) != p.version) continue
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
                    val file = (if (comp == "fex") launchFex(p.dir.name, chosen) { File(packagesDir(context), it).isFile } else chosen) ?: continue
                    val wcp = File(packagesDir(context), file)
                    if (!wcp.isFile) continue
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
        auxiliaryRemovals.forEach { it() }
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
        state.optJSONObject("chosen")?.optJSONObject(p.id)?.remove(info.comp)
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
        check(info.comp != "fex" || fexFits(p.dir.name, info.file)) { "${info.file} is not a FEX build for ${p.name}" }

    private fun applyPackage(context: Context, p: Proton, info: Package, wcp: File, state: JSONObject, auto: Boolean = false) {
        requireFits(p, info)
        ensureOriginal(context, p, info.comp, state)
        val hashes = installFiles(context, p, info.comp, wcp, state)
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
        state.optJSONObject("chosen")?.optJSONObject(p.id)?.remove(comp)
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
        installFiles(context, p, comp, wcp, state, original = true)
        val active = state.sub("active").sub(p.id)
        if (current) {
          active.remove(comp)
          // A failed x86 wrapper can still require rows for a tool-wide selection.
          if (ProtonExtras.x86_64Build(p.dir)) state.sub("restoredDefaults").sub(p.id).put(comp, p.version)
        } else active.put(comp, JSONObject().put("file", "original $protonVersion").put("label", "Original from $protonVersion")
            .put("protonVersion", p.version).put("files", JSONObject(fingerprint(p.dir, comp) as Map<*, *>)).put("at", System.currentTimeMillis() / 1000))
    }

    /** Runs the swaps that waited for a game to close. Cheap when nothing is queued. */
    fun applyQueued(context: Context): List<String> = applyQueued(context) { runtimeManaged(context, it) }

    internal fun applyQueued(context: Context, managed: (String) -> Boolean): List<String> = synchronized(lock) {
        val state = loadState(context)
        val queued = state.sub("queued")
        if (queued.length() == 0) return emptyList()
        val done = mutableListOf<String>()
        val all = protons(context)
        for (pid in queued.keys().asSequence().toList()) {
            val p = all.firstOrNull { it.id == pid } ?: run { queued.remove(pid); null } ?: continue
            if (inUse(context, p)) continue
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
                    comps.remove(comp)
                    done += "${LABEL[comp]} ${q.optString("label")} → ${p.name}"
                }.onFailure { Log.w(TAG, "queued $comp for ${p.name}", it) }
            }
            if (comps.length() == 0) queued.remove(pid)
        }
        saveState(context, state)
        done
    }

    internal fun <T> exclusively(block: () -> T): T = synchronized(lock, block)

    fun chooseByHand(context: Context, protonId: String, comp: String, change: () -> String): String = synchronized(lock) {
        change().also { markChosen(context, protonId, comp, true) }
    }

    fun chosenByHand(context: Context, protonId: String, comp: String): Boolean = synchronized(lock) {
        loadState(context).optJSONObject("chosen")?.optJSONObject(protonId)?.optBoolean(comp) == true
    }

    fun unlessChosenByHand(context: Context, protonId: String, comp: String, change: () -> Boolean) = synchronized(lock) {
        if (!chosenByHand(context, protonId, comp) && change()) markChosen(context, protonId, comp, true)
    }

    fun forgetChosen(context: Context, protonId: String, comp: String) = synchronized(lock) {
        if (chosenByHand(context, protonId, comp)) markChosen(context, protonId, comp, false)
    }

    private fun markChosen(context: Context, protonId: String, comp: String, chosen: Boolean) {
        val state = loadState(context)
        val comps = state.sub("chosen").sub(protonId)
        if (chosen) comps.put(comp, true) else comps.remove(comp)
        if (comps.length() == 0) state.sub("chosen").remove(protonId)
        saveState(context, state)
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

    // An installed tool that launches with `name` as the stored twin of a game's FEX choice (a Linux choice on
    // DroidDeck-Bionic, a -bionic one on another Proton): deleting the twin would drop that choice for that tool.
    internal fun twinUser(state: JSONObject, installed: List<Proton>, name: String): Proton? {
        val profiles = state.optJSONObject("profiles") ?: return null
        for (scope in profiles.keys()) {
            val chosen = profiles.optJSONObject(scope)?.optString("fex")?.takeIf { it.isNotEmpty() } ?: continue
            if (fexTwin(chosen) != name) continue
            installed.firstOrNull { !fexFits(it.dir.name, chosen) }?.let { return it }
        }
        return null
    }

    internal fun packagesInUse(state: JSONObject, installed: List<Proton>): Set<String> {
        val byId = installed.groupBy { it.id }
        val names = HashSet<String>()
        for (key in listOf("active", "queued")) {
            val byProton = state.optJSONObject(key) ?: continue
            for (pid in byProton.keys()) {
                val comps = byProton.optJSONObject(pid) ?: continue
                for (comp in comps.keys()) {
                    val entry = comps.optJSONObject(comp) ?: continue
                    if (liveOnAny(key, entry, byId[pid])) entry.optString("file").takeIf { it.isNotEmpty() }?.let(names::add)
                }
            }
        }
        val profiles = state.optJSONObject("profiles")
        for (scope in profiles?.keys() ?: emptyList<String>().iterator()) {
            val profile = profiles?.optJSONObject(scope) ?: continue
            COMPONENTS.forEach { comp ->
                val file = profile.optString(comp).takeIf { it.isNotEmpty() } ?: return@forEach
                names.add(file)
                if (comp == "fex" && installed.any { !fexFits(it.dir.name, file) }) fexTwin(file)?.let(names::add)
            }
        }
        return names
    }

    private fun originalKept(state: JSONObject, installed: Map<String, Proton>, protonId: String, comp: String, version: String): Boolean {
        val current = installed[protonId]?.let { safeName(it.version) == version } == true
        val queued = state.optJSONObject("queued")?.optJSONObject(protonId)?.optJSONObject(comp)
            ?.takeIf { it.optString("kind") == "original" }?.let { safeName(it.optString("protonVersion")) == version } == true
        return current || queued
    }

    fun stored(context: Context): Stored = synchronized(lock) {
        val state = loadState(context)
        val installed = protons(context).distinctBy { it.id }.associateBy { it.id }
        val used = packagesInUse(state, protons(context))
        val originals = originalsDir(context).listFiles()?.filter { it.isDirectory }?.flatMap { proton ->
            proton.listFiles()?.filter { it.isDirectory }?.flatMap { version ->
                COMPONENTS.mapNotNull { comp ->
                    val f = File(version, "$comp.wcp")
                    if (!f.isFile) null else StoredOriginal(
                        proton.name, installed[proton.name]?.name, comp, version.name, f.length(),
                        originalKept(state, installed, proton.name, comp, version.name),
                    )
                }
            }.orEmpty()
        }.orEmpty()
        Stored(packages(context).map { StoredPackage(it, it.file in used) }, originals)
    }

    fun deleteUnusedOriginal(context: Context, protonId: String, comp: String, protonVersion: String): Boolean = synchronized(lock) {
        val state = loadState(context)
        if (originalKept(state, protons(context).associateBy { it.id }, protonId, comp, protonVersion)) return false
        if (comp !in COMPONENTS || listOf(protonId, protonVersion).any { it.isEmpty() || '/' in it || it == "." || it == ".." }) return false
        val f = File(originalsDir(context), "$protonId/$protonVersion/$comp.wcp")
        if (!f.isFile || !f.delete()) return false
        f.parentFile?.takeIf { it.listFiles().isNullOrEmpty() }?.delete()
        f.parentFile?.parentFile?.takeIf { it.listFiles().isNullOrEmpty() }?.delete()
        true
    }

    private fun checkPackageUnused(context: Context, state: JSONObject, name: String) {
        val tools = protons(context)
        checkCompanionUnused(context, state, tools, name)
        val installed = tools.groupBy { it.id }
        for (key in listOf("queued", "active")) {
            val byProton = state.sub(key)
            for (pid in byProton.keys()) {
                val comps = byProton.optJSONObject(pid) ?: continue
                for (comp in comps.keys()) {
                    val entry = comps.optJSONObject(comp) ?: continue
                    check(entry.optString("file") != name || !liveOnAny(key, entry, installed[pid])) {
                        context.getString(R.string.cmgr_package_in_use, name, installed[pid]?.firstOrNull()?.name ?: pid)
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

    private fun checkCompanionUnused(context: Context, state: JSONObject, tools: List<Proton>, name: String) {
      val user = twinUser(state, tools, name) ?: return
      error(context.getString(R.string.cmgr_package_in_use, name, user.name))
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
                if (comp == "fex" && !fexFits(target.dir.name, entry.optString("file"))) return@forEach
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

    internal fun replaceUnlessQueued(context: Context, dirName: String, place: () -> Boolean): Boolean = synchronized(lock) {
      // The old tree disappears briefly during replacement. A queue drain must not see that gap.
      val queued = loadState(context).optJSONObject("queued")?.optJSONObject(safeName(dirName))
      guestTools.isEmpty() && (queued?.length() ?: 0) == 0 && place()
    }

    fun forgetProton(context: Context, dirName: String): Boolean = synchronized(lock) {
        val id = safeName(dirName)
        if (protons(context).any { it.id == id }) return true
        val state = loadState(context)
        val selected = listOf("active", "queued", "chosen", "restoredDefaults", "x86PackageTargets").map { state.sub(it).remove(id) != null }.any { it }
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
        true
    }

    private fun matchesSelection(context: Context, state: JSONObject, item: CatalogItem, part: File): Boolean {
      val name = safeName(item.file)
      val selected = state.optJSONObject("selectedSha256")
      if (selected?.has(name) == true) return selected.getString(name).equals(Hashes.githubSha256(item.digest), true)

      // Older selections recorded the installed payload hashes but not the archive digest.
      val active = state.sub("active")
      val companion = if (item.comp == "fex" && twinUser(state, protons(context), name) != null) {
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
            val path = normalize(entry.name)
            if (!entry.isDirectory && path.startsWith("files/") && owned(item.comp, path)) put(path, Hashes.sha256(tar))
          }
        }
      }
      return payload.isNotEmpty() && expected.all { files ->
        files.length() == payload.size && payload.all { (path, hash) -> files.optString(path) == hash }
      }
    }

    private fun storePackage(context: Context, part: File, dest: File, download: CatalogItem? = null) {
        try {
            if (dest.isFile && runCatching { Hashes.sha256(dest) }.getOrNull()?.equals(Hashes.sha256(part), true) == true) {
              // A previous recovery may have replaced the archive before publication failed.
              if (download != null && dest.name in selectedPackages(context) && !hasLaunchReaders(context)) republish(context)
              return
            }
            val recovery = download?.takeIf { dest.isFile && runCatching { packageInfo(context, dest) }.isFailure }
            val state = loadState(context)
            if (dest.exists() && recovery == null) checkPackageUnused(context, state, dest.name)
            FileInputStream(part).use { it.fd.sync() }
            val store = File(launchDir(context), "store").canonicalFile
            val cacheKey = unpackedCacheKey(dest.name)
            val unpacked = File(store, cacheKey).canonicalFile
            check(unpacked.parentFile == store) { "Invalid unpacked component cache path for ${dest.name}" }
            if (recovery != null && dest.name in selectedPackages(context)) {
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
              return
            }
            check(!unpacked.exists() || !hasLaunchReaders(context)) { repairBlocked(context) }
            val complete = File(unpacked, ".complete")
            if (complete.exists()) check(complete.delete()) { "Could not invalidate unpacked component ${dest.name}" }
            if (!part.renameTo(dest)) {
                dest.delete()
                check(part.renameTo(dest)) { "Could not store ${dest.name}" }
            }
            if (!unpacked.deleteRecursively() && unpacked.exists()) {
                check(!complete.exists()) { "Could not invalidate unpacked component ${dest.name}" }
                Log.w(TAG, "Could not remove stale unpacked files for ${dest.name}; cache marker is invalidated")
            }
            // A subsequent implicit selection must adopt the replacement, not its predecessor.
            val previous = state.optJSONObject("selectedSha256")?.remove(dest.name)
            if (state.optJSONObject("legacyFexFiles")?.remove(dest.name) != null || previous != null) {
              writeStateFile(stateFile(context), state.toString(2))
            }
        } finally {
            part.delete()
        }
    }

    internal fun unpackedCacheKey(filename: String): String = safeName(filename.removeSuffix(".wcp")).also {
        require(it != "." && it != "..") { "Invalid component cache name" }
    }

    fun deletePackage(context: Context, file: String): String = synchronized(lock) {
        val name = safeName(file)
        val state = loadState(context)
        val tools = protons(context)
        checkCompanionUnused(context, state, tools, name)
        val installed = tools.groupBy { it.id }
        var changed = false
        for (key in listOf("queued", "active")) {
            val byProton = state.sub(key)
            for (pid in byProton.keys().asSequence().toList()) {
                val comps = byProton.optJSONObject(pid) ?: continue
                for (comp in comps.keys().asSequence().toList()) {
                    val entry = comps.optJSONObject(comp) ?: continue
                    if (entry.optString("file") != name) continue
                    check(!liveOnAny(key, entry, installed[pid])) { context.getString(R.string.cmgr_package_in_use, name, installed[pid]?.firstOrNull()?.name ?: pid) }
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
        val info = packageInfo(context, source)
        val dest = File(packagesDir(context), safeName(name).let { if (it.endsWith(".wcp")) it else "$it.wcp" })
        storePackage(context, source.copyTo(File(dest.parentFile, dest.name + ".import"), overwrite = true), dest)
        info.copy(file = dest.name)
    }


    fun catalog(context: Context, force: Boolean): Catalog {
        val cache = catalogFile(context)
        val cached = if (cache.isFile) runCatching { JSONObject(cache.readText()) }.getOrNull() else null
        if (!force && cached != null && !hasForeignItems(cached)) return parseCatalog(cached)
        if (!force && cached == null) return Catalog(emptyList(), 0)
        val items = JSONArray()
        val previous = cached?.optJSONArray("items")
        var fetched = 0
        for ((repo, tag) in SOURCES) {
            val body = releaseListing("https://api.github.com/repos/$repo/releases/tags/$tag")
            val assets = body?.let { runCatching { JSONObject(it).optJSONArray("assets") }.getOrNull() }
            if (assets == null) {
                keepSource(previous, tag, items)
                continue
            }
            fetched++
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val name = a.optString("name")
                if (!name.endsWith(".wcp")) continue
                if (!Hashes.isGithubSha256(a.optString("digest"))) continue
                val comp = assetComp(tag, name) ?: continue
                items.put(JSONObject().put("file", name).put("comp", comp).put("release", tag)
                    .put("url", a.optString("browser_download_url")).put("size", a.optLong("size")).put("digest", a.optString("digest")))
            }
        }
        val fetchedAt = if (fetched == 0 && cache.isFile) runCatching { JSONObject(cache.readText()).optLong("fetchedAt") }.getOrDefault(0L)
        else System.currentTimeMillis() / 1000
        runCatching { FexCatalog.refresh(context) }
        for (item in FexCatalog.windowsItems(FexCatalog.cachedBuilds(context))) {
            items.put(JSONObject().put("file", item.file).put("comp", item.comp).put("release", item.release)
                .put("url", item.url).put("size", item.size).put("digest", item.digest))
        }
        val out = JSONObject().put("items", items).put("fetchedAt", fetchedAt)
        val tmp = File(cache.parentFile, cache.name + ".tmp")
        tmp.writeText(out.toString()); tmp.renameTo(cache)
        return parseCatalog(out)
    }

    internal var releaseListing: (String) -> String? = { Downloader.downloadString(it) }

    internal fun keepSource(previous: JSONArray?, tag: String, into: JSONArray) {
        previous ?: return
        for (i in 0 until previous.length()) previous.optJSONObject(i)
            ?.takeIf { it.optString("release") == tag }?.let(into::put)
    }

    internal fun hasForeignItems(listing: JSONObject): Boolean {
        val arr = listing.optJSONArray("items") ?: return false
        return (0 until arr.length()).any { arr.optJSONObject(it)?.let { o -> !allowedDownload(o.optString("url")) } ?: false }
    }

    private fun parseCatalog(o: JSONObject): Catalog {
        val arr = o.optJSONArray("items") ?: JSONArray()
        val items = (0 until arr.length()).map { arr.getJSONObject(it) }.filter { allowedDownload(it.optString("url")) }.map {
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

    internal fun nightlyPairs(items: List<CatalogItem>): Map<CatalogItem, CatalogItem> {
        val stable = items.filter { it.release != DD_NIGHTLY }
        return items.filter { it.release == DD_NIGHTLY }.mapNotNull { n ->
            val base = n.file.removePrefix("DD-").removeSuffix("-nightly.wcp").substringBefore('+')
            val rev = Regex(Regex.escape(base) + "(-\\d+)?-linux\\.wcp")
            stable.filter { it.comp == n.comp && rev.matches(it.file) }
                .maxWithOrNull { a, b -> ProtonExtras.compareVersions(a.file, b.file) }?.let { it to n }
        }.groupBy({ it.first }, { it.second })
            .mapValues { (_, ns) -> ns.maxWith { a, b -> ProtonExtras.compareVersions(a.file, b.file) } }
    }

    internal fun allowedDownload(url: String) = url.startsWith("https://github.com/$DD_COMPONENTS/releases/download/")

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

    internal fun autoDxvk(gpu: GpuInfo): ForcedPackage? = forcedDxvk(gpu)?.autoRule()

    internal fun forcedDxvk(gpu: GpuInfo): ForcedPackage? = FORCED_PACKAGES.firstOrNull { it.comp == "dxvk" && it.matches(gpu) }

    private val ARM64EC_PROBE = mapOf("dxvk" to "d3d11.dll", "vkd3d" to "d3d12.dll")

    fun arm64ec(context: Context, p: Proton, comp: String): Boolean? = stockProbe(context, p, comp)?.let(ComponentUpdates::arm64ec)

    fun arm64x(context: Context, p: Proton, comp: String): Boolean? = stockProbe(context, p, comp)?.let(ComponentUpdates::arm64x)

    fun packageArm64x(context: Context, file: String, comp: String): Boolean =
      packageArm64x(File(packagesDir(context), safeName(file)), comp)

    private fun packageArm64x(f: File, comp: String): Boolean {
        val dir = "${COMP_DIR[comp] ?: return false}/aarch64-windows/"
        if (!f.isFile) return false
        val dlls = runCatching {
            readWcp(f) { tar ->
                val found = HashMap<String, ByteArray>()
                while (true) {
                    val e = tar.nextTarEntry ?: break
                    val rel = normalize(e.name)
                    if (!e.isDirectory && rel.startsWith(dir) && '/' !in rel.removePrefix(dir)) found[rel.removePrefix(dir)] = tar.readBytes()
                }
                found
            }
        }.getOrNull() ?: return false
        return ComponentUpdates.allArm64x(dlls, COMP_DLLS.getValue(comp))
    }

    private fun readWcpEntry(f: File, rel: String): ByteArray? = readWcp(f) { tar ->
        var found: ByteArray? = null
        while (found == null) {
            val e = tar.nextTarEntry ?: break
            if (!e.isDirectory && normalize(e.name) == rel) found = tar.readBytes()
        }
        found
    }

    private fun stockProbe(context: Context, p: Proton, comp: String): ByteArray? {
        val rel = "${COMP_DIR[comp] ?: return null}/aarch64-windows/${ARM64EC_PROBE.getValue(comp)}"
        val original = synchronized(lock) {
            val swapped = loadState(context).optJSONObject("active")?.optJSONObject(p.id)?.optJSONObject(comp)
                ?.let { liveSelection("active", it, p) } == true
            if (!swapped) return File(p.dir, rel).takeIf { it.isFile }?.let { runCatching { it.readBytes() }.getOrNull() }
            originalFile(context, p, comp).takeIf { it.isFile } ?: return null
        }
        return runCatching { readWcpEntry(original, rel) }.getOrNull()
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

    fun activeChoices(context: Context): Map<String, Map<String, Choice>> = choices(context, "active")

    fun queuedChoices(context: Context): Map<String, Map<String, Choice>> = choices(context, "queued")

    private fun choices(context: Context, key: String): Map<String, Map<String, Choice>> = synchronized(lock) {
        val active = loadState(context).optJSONObject(key) ?: return emptyMap()
        active.keys().asSequence().toList().associateWith { pid ->
            val comps = active.optJSONObject(pid) ?: JSONObject()
            comps.keys().asSequence().toList().mapNotNull { c ->
                comps.optJSONObject(c)?.let { c to Choice(it.optString("file").ifEmpty { "original ${it.optString("protonVersion")}" }, it.optBoolean("auto"), it.optString("protonVersion")) }
            }.toMap()
        }
    }

    fun selectedPackages(context: Context): Set<String> = synchronized(lock) {
        packagesInUse(loadState(context), protons(context))
    }

    fun deleteUnused(context: Context, file: String): Boolean = synchronized(lock) {
        val name = safeName(file)
        val f = File(packagesDir(context), name)
        if (!f.isFile || name in packagesInUse(loadState(context), protons(context))) return false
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

    internal const val DXVK_FOR_VULKAN_1_1 = "dxvk-1.10.3-1-linux.wcp"
    internal const val DXVK_FOR_VULKAN_1_3_NO_INT64 = "dxvk-2.6.2-linux.wcp"

    internal val FORCED_ASSETS = listOf(
        nightlyAsset(DXVK_FOR_VULKAN_1_1, "Dxvk-Linux", 3387186, "sha256:5fd63afa9cb842665f7649d60a682ee39fc67a90e933b16587530a0476f8bb88"),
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

    internal fun updaterChoiceStale(entry: JSONObject?, wantedFile: String, updaterFiles: Set<String>): Boolean =
        entry != null && !entry.optBoolean("auto") && entry.optString("file").let { it != wantedFile && it in updaterFiles }

    internal fun catalogMatch(items: List<CatalogItem>, file: String, release: String): CatalogItem? =
        items.firstOrNull { it.file == file && it.release == release }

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
        dxvkAuto = pinnedAutoDxvk(context) != null && SessionPrefs.autoTakenOver(context, "dxvk"),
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
      if (wcp.name !in selectedPackages(context)) check(wcp.delete()) { "Could not remove ${wcp.name}" }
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

    internal fun catalogItem(context: Context, file: String, release: String): CatalogItem? =
        resolveCatalogItem(file, release, { catalog(context, false).items }, { catalog(context, true).items })

    internal fun resolveCatalogItem(
        file: String,
        release: String,
        cached: () -> List<CatalogItem>,
        refresh: () -> List<CatalogItem>,
    ): CatalogItem? = catalogMatch(cached(), file, release) ?: catalogMatch(refresh(), file, release) ?: catalogMatch(FORCED_ASSETS, file, release)

    private val downloadLocks = ConcurrentHashMap<File, Any>()

    fun download(context: Context, item: CatalogItem, progress: (Int) -> Unit): Package =
      downloadPackage(context, item) { part -> transfer(item, part, progress) }

    private fun transfer(item: CatalogItem, part: File, progress: (Int) -> Unit) =
      Downloader.downloadFile(item.url, part, true, item.digest.substringAfter(':')) { fraction ->
        progress(if (fraction < 0) -1 else (fraction * 100).toInt().coerceIn(0, 100))
      }

    internal fun downloadPackage(context: Context, item: CatalogItem, transfer: (File) -> Boolean): Package =
      withDownload(context, item, transfer) { part -> finishDownload(context, item, part) }

    private fun <T> withDownload(context: Context, item: CatalogItem, transfer: (File) -> Boolean, finish: (File) -> T): T {
        require(allowedDownload(item.url)) { context.getString(R.string.cmgr_nightlies_only) }
        require(Hashes.isGithubSha256(item.digest)) { context.getString(R.string.cmgr_list_predates_checksums) }
        val dest = File(packagesDir(context), safeName(item.file))
        val part = File(dest.parentFile, dest.name + ".part")
        // Keep the resumable partial and its ETag exclusive through verification and rename.
        return synchronized(downloadLocks.computeIfAbsent(part) { Any() }) {
          check(transfer(part)) {
            context.getString(if (item.release == DD_NIGHTLY) R.string.cmgr_nightly_replaced else R.string.user_apps_download_failed)
          }
          try {
            finish(part)
          } finally {
            part.delete()
          }
        }
    }

    internal fun downloadCandidate(
      context: Context, item: CatalogItem, requireArm64x: Boolean,
      fetch: (File) -> Boolean = { part -> transfer(item, part) {} },
    ): Boolean = withDownload(context, item, fetch) { part ->
      installDownload(context, item, part, requireArm64x) != null
    }

    internal fun finishDownload(context: Context, item: CatalogItem, part: File): Package =
      checkNotNull(installDownload(context, item, part, requireArm64x = false))

    private fun installDownload(context: Context, item: CatalogItem, part: File, requireArm64x: Boolean): Package? = synchronized(lock) {
      val dest = File(packagesDir(context), safeName(item.file))
      val info = runCatching {
        check(Hashes.sha256(part).equals(Hashes.githubSha256(item.digest), true)) { context.getString(R.string.cmgr_checksum_mismatch) }
        packageInfo(context, part).also { check(it.comp == item.comp) { "Wrong component in ${item.file}" } }
      }.getOrElse { part.delete(); throw it }
      // Store can republish a damaged manual selection before Auto has switched to this candidate.
      if (requireArm64x && !packageArm64x(part, item.comp)) return null
      storePackage(context, part, dest, item)
      info.copy(file = dest.name)
    }
}
