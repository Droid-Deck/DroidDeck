package com.droiddeck.launcher.storage

import android.content.Context
import android.os.StatFs
import android.system.Os
import android.system.OsConstants
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.runtime.LinuxRuntime
import android.util.Log
import com.droiddeck.launcher.runtime.FlatpakManager
import com.droiddeck.launcher.session.ComponentsManager
import com.droiddeck.launcher.session.ProtonDefault
import com.droiddeck.launcher.session.ProtonExtras
import com.droiddeck.launcher.session.SecondaryLibrary
import com.droiddeck.launcher.session.SessionPaths
import com.droiddeck.launcher.session.SessionPrefs
import java.io.File

enum class Bucket { GAMES, GAME_DATA, TOOLS, COMPONENTS, STORES, DESKTOP, SYSTEM, DROIDDECK }

class GameUsage(
    val appId: Int, val name: String, val art: File?, val library: String, val internal: Boolean, val lastPlayed: Long,
    val game: Long, val prefix: Long, val shaders: Long, val workshop: Long, val shaderDirs: List<File>,
    val x64: Boolean = false, val prefixDir: File? = null,
    val gameDir: File? = null, val workshopDir: File? = null, val sizeKey: String? = null,
) {
    /** False while the install folder on removable storage is still being measured: [game] and [workshop] are then -1. */
    val sized: Boolean get() = game >= 0
    val data: Long get() = prefix + shaders + workshop.coerceAtLeast(0)
    val total: Long get() = game.coerceAtLeast(0) + data
    val packed: Boolean = gameDir != null && GamePack.packed(gameDir)

    fun withSizes(game: Long, workshop: Long) = GameUsage(
        appId, name, art, library, internal, lastPlayed, game, prefix, shaders, workshop, shaderDirs, x64, prefixDir, gameDir, workshopDir, sizeKey,
    )
}

enum class ToolState { IN_USE, REQUIRED, UNUSED }
enum class ToolReason { DEFAULT_PROTON, PROTON, VALVE_PROTON_IDLE, FEX_RUNTIME, ARM_RUNTIME, REDISTRIBUTABLES, FEX, ANTICHEAT_RUNTIME, STEAM_TOOL, OLD_RUNTIME, X86_PROTON, CUSTOM, CUSTOM_UNKNOWN, X64_CLIENT, STEAMVR }

class ToolUsage(
    val key: String, val name: String, val bytes: Long, val state: ToolState, val reason: ToolReason,
    val games: Int, val isDefault: Boolean, val manifests: List<File>, val dirs: List<File>,
)

class Leftover(val appId: Long, val prefix: File?, val shaders: File?, val bytes: Long, val safe: Boolean, val shortcut: Boolean = false, val name: String? = null, val prefixBytes: Long = 0)

enum class PrefixOwner { SHARED, LAUNCHER, GAME, UNKNOWN }

class KeptPrefix(
    val dir: File, val owner: PrefixOwner, val name: String?, val bytes: Long, val library: String, val x64: Boolean, val users: List<String> = emptyList(),
    val shaders: File? = null, val shaderBytes: Long = 0,
)

class StoreGameUsage(val game: com.droiddeck.launcher.stores.InstalledStoreGame, val bytes: Long, val internal: Boolean)

class ComponentUsage(
    val comp: String, val version: String, val bytes: Long, val inUse: Boolean,
    val packageFile: String? = null, val protonId: String? = null, val protonName: String? = null,
)

class FlatpakUsage(val id: String, val name: String, val bytes: Long)

class StorageReport(
    val at: Long,
    val total: Long,
    val free: Long,
    val buckets: Map<Bucket, Long>,
    val prefixes: Long,
    val shaders: Long,
    val workshop: Long,
    val flatpak: Long,
    val games: List<GameUsage>,
    val tools: List<ToolUsage>,
    val leftovers: List<Leftover>,
    val logs: List<File>,
    val logBytes: Long,
    val components: List<ComponentUsage>,
    val flatpakApps: List<FlatpakUsage>,
    val flatpakRuntimes: Long,
    val kept: List<KeptPrefix>,
    val leftoversChecked: Boolean,
    val storeGames: List<StoreGameUsage> = emptyList(),
    val systemCaches: List<SystemCacheUsage> = emptyList(),
    val checkouts: List<CheckoutUsage> = emptyList(),
    val prefixCount: Int = -1,
) {
    fun withGames(games: List<GameUsage>) = StorageReport(
        at, total, free, buckets, prefixes, shaders, workshop, flatpak, games, tools, leftovers, logs, logBytes,
        components, flatpakApps, flatpakRuntimes, kept, leftoversChecked, storeGames, systemCaches, checkouts, prefixCount,
    )

    val dedupPrefixCount: Int get() = if (prefixCount >= 0) prefixCount else buildSet {
        games.mapNotNullTo(this) { it.prefixDir?.path }
        kept.mapTo(this) { it.dir.path }
        leftovers.mapNotNullTo(this) { it.prefix?.path }
    }.size

    val systemCacheBytes: Long get() = systemCaches.sumOf { it.bytes }
    val otherPrefixes: Long get() = kept.sumOf { it.bytes }
    val droiddeck: Long get() = buckets.values.sum()
    val installedShaders: Long get() = games.sumOf { it.shaders }
    val unusedTools: List<ToolUsage> get() = tools.filter { it.state == ToolState.UNUSED }
    val gamesOnSd: Int get() = games.count { !it.internal }
    val unusedComponents: List<ComponentUsage> get() = components.filter { !it.inUse }
    val flatpakCache: Long get() = (flatpak - flatpakApps.sumOf { it.bytes } - flatpakRuntimes).coerceAtLeast(0)
}

object StorageScan {
    /** Where droiddeck-steamvr installs SteamVR; its launch downloads it again when missing. */
    const val STEAMVR_DIR = "opt/steamvr"
    /** Bytes a file takes on disk. Tests swap it: Robolectric reports no blocks. */
    @androidx.annotation.VisibleForTesting
    internal var diskBytes: (android.system.StructStat) -> Long = { it.st_blocks * 512 }

    private data class Inode(val dev: Long, val ino: Long)

    private fun hardlinkInode(file: File, st: android.system.StructStat): Inode? {
        if (st.st_nlink > 1) return Inode(st.st_dev, st.st_ino)
        if (st.st_nlink == 0L && st.st_ino == 0L) {
            // Robolectric's ShadowOs leaves POSIX inode and link-count fields zeroed.
            val attrs = runCatching {
                java.nio.file.Files.readAttributes(file.toPath(), "unix:dev,ino,nlink", java.nio.file.LinkOption.NOFOLLOW_LINKS)
            }.getOrNull() ?: return null
            val nlink = (attrs["nlink"] as? Number)?.toLong() ?: 1L
            if (nlink > 1L) {
                return Inode((attrs["dev"] as? Number)?.toLong() ?: 0L, (attrs["ino"] as? Number)?.toLong() ?: 0L)
            }
        }
        return null
    }

    private class Walker(
        private val list: (File) -> Array<String>? = { it.list() },
        private val vanished: (File) -> Boolean = ::vanished,
    ) {
        private val seen = HashSet<Inode>()
        val known = HashMap<String, Long>()
        /** Something other than an entry vanishing mid-walk could not be read, so the total is short. */
        var failed = false
            private set

        fun size(file: File): Long {
            known[file.path]?.let { return it }
            val st = try {
                Os.lstat(file.path)
            } catch (e: Exception) {
                if ((e as? android.system.ErrnoException)?.errno != OsConstants.ENOENT) failed = true
                return 0
            }
            if (!OsConstants.S_ISDIR(st.st_mode)) {
                val inode = hardlinkInode(file, st)
                if (inode != null && !seen.add(inode)) return 0
            }
            var total = diskBytes(st)
            if (OsConstants.S_ISDIR(st.st_mode)) {
                val names = list(file)
                if (names == null && !vanished(file)) failed = true
                names?.forEach { total += size(File(file, it)) }
            }
            return total
        }

        fun measure(file: File): Long = size(file).also { known[file.path] = it }
    }

    fun steamRoot(context: Context) = SessionPrefs.steamRoot(context, "arm64")

    private fun hasSymlinkComponent(base: File, target: File): Boolean {
        val basePath = base.toPath().toAbsolutePath().normalize()
        val targetPath = target.toPath().toAbsolutePath().normalize()
        if (targetPath == basePath) return java.nio.file.Files.isSymbolicLink(targetPath)
        if (!targetPath.startsWith(basePath)) return java.nio.file.Files.isSymbolicLink(targetPath)
        var cur = basePath
        for (part in basePath.relativize(targetPath)) {
            cur = cur.resolve(part)
            if (java.nio.file.Files.isSymbolicLink(cur)) return true
        }
        return false
    }

    /** Every compatdata prefix directory across Steam clients, internal private library roots, and [report]. */
    internal fun prefixDirs(context: Context, report: StorageReport? = null): List<File> {
        val files = context.filesDir
        val sdRoot = SessionPrefs.gameStorage(context).takeIf { it.isNotEmpty() }?.let(::File)
        val filesPath = files.toPath().toAbsolutePath().normalize()
        val sdPath = sdRoot?.toPath()?.toAbsolutePath()?.normalize()
        fun hasSymlinkAncestor(dir: File): Boolean {
            val path = dir.toPath().toAbsolutePath().normalize()
            if (path.startsWith(filesPath)) return hasSymlinkComponent(files, dir)
            if (sdPath != null && path.startsWith(sdPath)) return hasSymlinkComponent(sdRoot, dir)
            return listOfNotNull(dir, dir.parentFile, dir.parentFile?.parentFile)
                .any { java.nio.file.Files.isSymbolicLink(it.toPath()) }
        }

        val roots = ArrayList<File>()
        fun addRoot(compat: File) {
            if (hasSymlinkAncestor(compat) || !compat.isDirectory) return
            roots += compat
        }
        addRoot(File(steamRoot(context), "steamapps/compatdata"))
        SessionPrefs.steamRoot(context, "x86_64").takeIf { SteamStorage.x64ClientPresent(it) }?.let {
            addRoot(File(it, "steamapps/compatdata"))
        }
        val privateLibraries = File(files, "steam-libraries")
        if (!hasSymlinkComponent(files, privateLibraries) && privateLibraries.isDirectory) {
            privateLibraries.listFiles().orEmpty()
                .filter { !java.nio.file.Files.isSymbolicLink(it.toPath()) && it.isDirectory }
                .forEach { addRoot(File(it, "steamapps/compatdata")) }
        }
        val dirs = LinkedHashMap<String, File>()
        fun addPrefix(dir: File) {
            if (hasSymlinkAncestor(dir) || !dir.isDirectory) return
            val key = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
            dirs.putIfAbsent(key, dir)
        }
        for (root in roots) {
            root.listFiles().orEmpty().sortedBy { it.name }.forEach(::addPrefix)
        }
        if (report != null) {
            report.games.mapNotNull { it.prefixDir }.forEach(::addPrefix)
            report.kept.map { it.dir }.forEach(::addPrefix)
            report.leftovers.mapNotNull { it.prefix }.forEach(::addPrefix)
        }
        return dirs.values.toList()
    }

    fun measure(file: File): Long = Walker().measure(file)

    /** Null when [dir] or anything in it could not be read, so an unreadable or ejected card is not taken for a smaller folder. */
    // File.exists() is also false when the check itself fails, so only ENOENT counts as gone.
    internal fun vanished(file: File, lstat: (String) -> Unit = { Os.lstat(it) }): Boolean = try {
        lstat(file.path)
        false
    } catch (e: android.system.ErrnoException) {
        e.errno == OsConstants.ENOENT
    }

    fun measureFolder(
        dir: File, list: (File) -> Array<String>? = { it.list() }, vanished: (File) -> Boolean = ::vanished,
    ): Long? {
        if (list(dir) == null) return null
        val walker = Walker(list, vanished)
        val total = walker.measure(dir)
        return if (walker.failed || list(dir) == null) null else total
    }

    /**
     * Whether nothing can run Valve's Proton Experimental (ARM64) in folder [dir]: no Steam mapping, launcher default or game
     * choice. Null [mappings] or [choices] could not be read.
     */
    internal fun experimentalIdle(
        appId: Int, dir: String?, mappings: Collection<String>?, choices: Collection<ProtonDefault.GameChoice?>?,
        ownProtonFirst: Boolean, x64Client: Boolean, heldBySave: Boolean,
    ): Boolean {
        // The Experimental wrapper falls back to Proton 11 when Experimental is missing, so Proton 11 is never judged idle;
        // the x64 client's unmapped games run on the ARM wrapper; a saved session maps its Proton's files by path.
        if (appId != SteamStorage.PROTON_ARM || dir != SteamStorage.EXPERIMENTAL_DIR || mappings == null || choices == null ||
            x64Client || heldBySave) return false
        if (mappings.any { it in SteamStorage.EXPERIMENTAL_NAMES }) return false
        if (choices.any { it?.valve == true && it.dir == dir }) return false
        // steam-compatibility fetches Experimental again at every start unless DroidDeck's own Proton comes first.
        return ownProtonFirst
    }

    /**
     * How many games and whether the default fall to the newest DroidDeck-Proton build [dir]: at the next start
     * steam-compatibility moves what names a removed ARM64 DroidDeck-Proton build to it, and makes it the default while
     * DroidDeck's own Proton comes first. [installed] holds the compat tool names and [folders] the folder names present.
     */
    internal fun ownProtonShare(
        dir: String, newestOwn: String?, use: SteamStorage.ToolUse?, choices: Collection<ProtonDefault.GameChoice?>?,
        installed: Set<String>, folders: Set<String>, ownProtonFirst: Boolean,
    ): Pair<Int, Boolean> {
        if (dir != newestOwn) return 0 to false
        fun removed(name: String, prefix: String, names: Set<String>) =
            name.startsWith(prefix) && !name.contains("x86") && name !in names
        val gone = use?.mappings?.values.orEmpty().filter { removed(it, "DroidDeck-Proton-", installed) }.toSet()
        val goneChoice = choices.orEmpty().any { it != null && !it.valve && removed(it.dir, "DroidDeck-Proton ", folders) }
        return gone.sumOf { use?.games(it) ?: 0 } to (ownProtonFirst || goneChoice || gone.any { use?.isDefault(it) == true })
    }

    fun sizeKey(manifest: SteamStorage.Manifest) = "${manifest.file.path}|${manifest.file.lastModified()}"

    /** [known] holds the game and workshop bytes of removable-storage games already measured, by [sizeKey]. */
    fun scan(context: Context, known: Map<String, LongArray> = emptyMap()): StorageReport {
        val phases = ArrayList<String>()
        var mark = android.os.SystemClock.elapsedRealtime()
        fun phase(name: String) {
            val now = android.os.SystemClock.elapsedRealtime()
            phases.add("$name ${now - mark}")
            mark = now
        }
        val walker = Walker()
        val files = context.filesDir
        val rootfs = LinuxRuntime.rootDir(context)
        val steamRoot = steamRoot(context)
        val x64Root = SessionPrefs.steamRoot(context, "x86_64").takeIf { SteamStorage.x64ClientPresent(it) }
        val clients = listOfNotNull("arm64", "x86_64".takeIf { x64Root != null })
        fun canonical(f: File) = runCatching { f.canonicalPath }.getOrDefault(f.path)
        phase("setup")
        val art = clients.associate { arch ->
            (arch == "x86_64") to runCatching { Library.steamGames(context, arch = arch) }.getOrDefault(emptyList()).associateBy { it.appId }
        }

        val appData = canonical(files.parentFile ?: files) + File.separator
        class Lib(val root: File, val label: String, val internal: Boolean, val data: File, val listing: SteamStorage.Listing?, val x64: Boolean) {
            val manifests: List<SteamStorage.Manifest>? get() = listing?.manifests
            // Shared and removable storage go through FUSE, where walking a game's folder takes tens of seconds.
            val slow = !canonical(root).startsWith(appData)
        }
        phase("steam games")
        val libs = clients.flatMap { arch ->
            val x64 = arch == "x86_64"
            val primary = canonical(SessionPrefs.steamRoot(context, arch))
            Library.steamLibraries(context, arch).map { (root, label) ->
                val internal = canonical(root) == primary
                val data = if (internal) root else SecondaryLibrary.privateRoot(files, root)
                val listing = SteamStorage.manifests(root)
                    ?: SteamStorage.Listing(emptyList(), emptySet(), true).takeIf {
                        x64 && (if (internal) !File(root, "steamapps").exists() else !root.exists() && root.parentFile?.isDirectory == true)
                    }
                Lib(root, label, internal, data, listing, x64)
            }
        }
        val everyLibraryRead = libs.all { it.listing?.complete == true }
        val clientIds = libs.groupBy { it.x64 }.mapValues { (_, own) -> own.flatMap { it.listing?.ids.orEmpty() }.toSet() }
        fun installedGames(x64: Boolean) = libs.filter { it.x64 == x64 }.flatMap { it.manifests.orEmpty() }
            .filter { !SteamStorage.isTool(it) && it.installed }.map { it.appId.toString() }.toSet()
        phase("libraries")
        val armUse = runCatching { SteamStorage.compatMappings(File(steamRoot, "config/config.vdf").readText()) }.getOrNull()
            ?.let { SteamStorage.ToolUse(it, installedGames(false)) }
        val x64Vdf = x64Root?.let { File(it, "config/config.vdf") }
        val x64Use = if (x64Vdf == null || !x64Vdf.exists()) SteamStorage.ToolUse(emptyMap(), emptySet(), x64 = true)
            else runCatching { SteamStorage.ToolUse(SteamStorage.compatMappings(x64Vdf.readText()), installedGames(true), x64 = true) }.getOrNull()
        val mappingsRead = armUse != null && x64Use != null
        val uses = listOfNotNull(armUse, x64Use)
        fun gamesOn(tool: String) = uses.sumOf { it.games(tool) }
        val protonChoices = ProtonDefault.choices(context)
        val protonHeld = ProtonExtras.heldBySave(context)
        val ownProtonFirst = SessionPrefs.ownProtonFirst(context) && ProtonExtras.ownProtonInstalled(context)

        val libraryDataRoots = File(files, "steam-libraries").listFiles().orEmpty().filter { it.isDirectory }
        val tools = LinkedHashMap<String, ToolUsage>()
        val games = ArrayList<GameUsage>()
        val countedShaders = HashSet<String>()
        for (lib in libs) {
            for (m in lib.manifests.orEmpty()) {
                val dir = m.installDir
                if (SteamStorage.isTool(m)) {
                    val dirs = listOfNotNull(
                        dir?.let { File(lib.root, "steamapps/common/$it") },
                        dir?.let { File(lib.data, "steamapps/common/$it") }.takeIf { !lib.internal },
                    ).filter { it.exists() }
                    val bytes = dirs.sumOf { walker.measure(it) }
                    val kind = SteamStorage.kind(m)
                    val (state, reason) = if (lib.x64) ToolState.REQUIRED to ToolReason.X64_CLIENT else when (kind) {
                        SteamStorage.Kind.OLD_RUNTIME -> ToolState.UNUSED to ToolReason.OLD_RUNTIME
                        SteamStorage.Kind.X86_PROTON -> ToolState.UNUSED to ToolReason.X86_PROTON
                        SteamStorage.Kind.ARM_PROTON -> when {
                            experimentalIdle(m.appId, dir, armUse?.mappings?.values, protonChoices, ownProtonFirst, x64Root != null, protonHeld) ->
                                ToolState.UNUSED to ToolReason.VALVE_PROTON_IDLE
                            m.appId == SteamStorage.PROTON_ARM -> ToolState.IN_USE to ToolReason.DEFAULT_PROTON
                            else -> ToolState.IN_USE to ToolReason.PROTON
                        }
                        SteamStorage.Kind.REQUIRED -> ToolState.REQUIRED to when (m.appId) {
                            SteamStorage.SNIPER -> ToolReason.FEX_RUNTIME
                            SteamStorage.ARM_RUNTIME -> ToolReason.ARM_RUNTIME
                            SteamStorage.REDISTRIBUTABLES -> ToolReason.REDISTRIBUTABLES
                            SteamStorage.FEX -> ToolReason.FEX
                            SteamStorage.EAC_RUNTIME, SteamStorage.BATTLEYE_RUNTIME -> ToolReason.ANTICHEAT_RUNTIME
                            else -> ToolReason.STEAM_TOOL
                        }
                    }
                    val count = when {
                        lib.x64 -> 0
                        m.appId == SteamStorage.PROTON_ARM -> gamesOn(SteamStorage.ARM_TOOL)
                        m.appId == SteamStorage.PROTON_11_ARM -> gamesOn(SteamStorage.ARM_11_TOOL)
                        else -> 0
                    }
                    val key = if (lib.x64) "x64:app:${m.appId}" else "app:${m.appId}"
                    val prior = tools[key]
                    tools[key] = ToolUsage(
                        key, m.name.ifEmpty { dir ?: m.appId.toString() }, bytes + (prior?.bytes ?: 0), state, reason, count,
                        false, (prior?.manifests.orEmpty()) + m.file, (prior?.dirs.orEmpty()) + dirs,
                    )
                    continue
                }
                if (!m.installed) continue
                val gameDir = dir?.let { File(lib.root, "steamapps/common/$it") }?.takeIf { it.isDirectory }
                val workshopDir = File(lib.root, "steamapps/workshop/content/${m.appId}").takeIf { it.isDirectory }
                // Compressing changes the folder but not the manifest.
                val packed = gameDir != null && GamePack.packed(gameDir)
                val sizeKey = if (lib.slow) sizeKey(m) + (if (packed) "|packed" else "") else null
                val measured = sizeKey?.let { known[it] }
                val gameBytes = if (sizeKey == null) gameDir?.let { walker.measure(it) } ?: 0 else measured?.get(0) ?: -1
                val workshop = if (sizeKey == null) workshopDir?.let { walker.measure(it) } ?: 0 else measured?.get(1) ?: -1
                val compatRoot = File(lib.data, "steamapps/compatdata").takeIf { it.isDirectory } ?: File(lib.root, "steamapps/compatdata")
                val prefixDir = File(compatRoot, m.appId.toString()).takeIf { it.isDirectory }
                val prefix = prefixDir?.let { walker.measure(it) } ?: 0
                val shaderDirs = ((listOf(lib) + libs.filter { it !== lib && it.x64 == lib.x64 }).map { it.data } + libraryDataRoots)
                    .map { File(it, "steamapps/shadercache/${m.appId}") }.filter { it.isDirectory }.distinctBy { canonical(it) }
                val shaders = shaderDirs.filter { countedShaders.add(canonical(it)) }.sumOf { walker.measure(it) }
                val listed = art[lib.x64]?.get(m.appId)
                games.add(GameUsage(
                    m.appId, listed?.name ?: m.name, listed?.art, lib.label, lib.internal, m.lastPlayed,
                    gameBytes, prefix, shaders, workshop, shaderDirs, lib.x64, prefixDir, gameDir, workshopDir, sizeKey,
                ))
            }
        }

        phase("manifests and games")
        val compatDirs = File(steamRoot, "compatibilitytools.d").listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }.orEmpty()
        val toolNames = compatDirs.associateWith { dir ->
            runCatching { SteamStorage.compatToolName(File(dir, "compatibilitytool.vdf").readText()) }.getOrNull() ?: dir.name
        }
        val newestOwn = runCatching { ProtonExtras.newestOwn(context) }.getOrNull()
        compatDirs.forEach { dir ->
            val bytes = walker.measure(dir)
            if (dir.name.startsWith(".") || dir.name.startsWith("droiddeck-") || dir.name.startsWith("bannerlator-") ||
                !File(dir, "toolmanifest.vdf").isFile) return@forEach
            val name = toolNames.getValue(dir)
            val (moved, ownDefault) = ownProtonShare(
                dir.name, newestOwn, armUse, protonChoices, toolNames.values.toSet(), compatDirs.map { it.name }.toSet(), ownProtonFirst,
            )
            val count = gamesOn(name) + moved
            val isDefault = uses.any { it.isDefault(name) } || ownDefault
            tools["dir:${dir.name}"] = ToolUsage(
                "dir:${dir.name}", dir.name, bytes,
                when {
                    !mappingsRead -> ToolState.REQUIRED
                    count > 0 || isDefault -> ToolState.IN_USE
                    else -> ToolState.UNUSED
                },
                if (!mappingsRead) ToolReason.CUSTOM_UNKNOWN else ToolReason.CUSTOM, count, isDefault, emptyList(), listOf(dir),
            )
        }
        val steamVr = File(rootfs, STEAMVR_DIR)
        val steamVrBytes = if (steamVr.isDirectory) walker.measure(steamVr) else 0
        if (steamVr.isDirectory) tools["steamvr"] = ToolUsage(
            "steamvr", "SteamVR", steamVrBytes, ToolState.UNUSED, ToolReason.STEAMVR, 0, false, emptyList(), listOf(steamVr),
        )

        phase("compat tools")
        val leftovers = ArrayList<Leftover>()
        for (lib in libs) {
            if (!everyLibraryRead) break
            val everyId = clientIds[lib.x64].orEmpty()
            val prefixes = File(lib.data, "steamapps/compatdata").listFiles().orEmpty()
                .mapNotNull { f -> SteamStorage.leftoverId(f.name)?.takeIf { it !in everyId && f.isDirectory }?.let { it to f } }.toMap()
            val caches = File(lib.data, "steamapps/shadercache").listFiles().orEmpty()
                .mapNotNull { f -> SteamStorage.leftoverId(f.name)?.takeIf { it !in everyId && f.isDirectory }?.let { it to f } }.toMap()
            val ids = (prefixes.keys + caches.keys).sorted()
            val safeById = HashMap<Int, Boolean>(ids.size)
            val unsafeIds = ArrayList<Int>()
            for (id in ids) {
                val prefix = prefixes[id]
                val safe = prefix == null || SteamStorage.isStubPrefix(prefix)
                safeById[id] = safe
                if (!safe) unsafeIds.add(id)
            }
            val infos = if (unsafeIds.isEmpty()) emptyMap() else runCatching {
                com.droiddeck.launcher.frontend.SteamAppInfo.infos(
                    context,
                    unsafeIds,
                    File(if (lib.x64) x64Root ?: steamRoot else steamRoot, "appcache/appinfo.vdf"),
                )
            }.getOrDefault(emptyMap())
            for (id in ids) {
                val prefix = prefixes[id]
                val cache = caches[id]
                val prefixBytes = prefix?.let { walker.measure(it) } ?: 0
                val bytes = prefixBytes + (cache?.let { walker.measure(it) } ?: 0)
                val safe = safeById.getValue(id)
                val name = if (safe) null else infos[id]?.name?.ifEmpty { null }
                leftovers.add(Leftover(id.toLong(), prefix, cache, bytes, safe, name = name, prefixBytes = prefixBytes))
            }
        }

        phase("leftovers")
        val logs = SessionPaths.sessionFolders(context).filter { it != SessionPaths.current() } +
            listOf(File(LinuxRuntime.logDir(context), SessionPaths.TOOLS_DIR)).filter { it.exists() }
        val logBytes = logs.sumOf { walker.measure(it) }

        phase("logs")
        val flatpakDir = File(rootfs, "root/.local/share/flatpak")
        val flatpakNames = runCatching { FlatpakManager.installedApps(context) }.getOrDefault(emptyList()).associate { it.id to it.name }
        val flatpakApps = File(flatpakDir, "app").listFiles().orEmpty().filter { it.isDirectory }.map { dir ->
            FlatpakUsage(dir.name, flatpakNames[dir.name] ?: dir.name.substringAfterLast('.'), walker.measure(dir))
        }.sortedByDescending { it.bytes }
        val flatpakRuntimes = File(flatpakDir, "runtime").takeIf { it.isDirectory }?.let { walker.measure(it) } ?: 0

        phase("flatpak")
        val componentsDir = File(files, "components")
        val stored = runCatching { ComponentsManager.stored(context) }.onFailure { Log.w("StorageScan", "components", it) }.getOrNull()
        val components = stored?.let { st ->
            st.packages.map { ComponentUsage(it.pkg.comp, it.pkg.version, it.pkg.size, it.inUse, packageFile = it.pkg.file) } +
                st.originals.map { ComponentUsage(it.comp, it.protonVersion, it.size, it.kept, protonId = it.protonId, protonName = it.protonName) }
        }.orEmpty()

        phase("components")
        val added = com.droiddeck.launcher.frontend.AddedGames.listed(context)
        val shortcuts = listOfNotNull(steamRoot, x64Root).map { SteamStorage.shortcuts(it) }
        val ownersRead = added != null && shortcuts.all { it != null }
        val live = HashMap<Long, String>()
        shortcuts.forEach { it?.forEach { (id, s) -> live[id] = s.name } }
        added?.forEach { live[it.appId] = it.name }
        val folders = SessionPrefs.addedGameFolders(context)
        val removedFolders = SessionPrefs.removedAddedGames(context).toSet()
        folders.forEach { (id, path) -> if (id !in live && path !in removedFolders && File(path).exists()) live[id] = File(path).name }
        val launchers = mapOf(
            com.droiddeck.launcher.runtime.BattleNet.APP_ID to com.droiddeck.launcher.stores.Store.BATTLENET.label,
            com.droiddeck.launcher.stores.ubisoft.UbisoftConnect.APP_ID to com.droiddeck.launcher.stores.Store.UBISOFT.label,
            com.droiddeck.launcher.stores.epic.EpicClient.shortcutAppId to Library.EPIC_LAUNCHER_NAME,
        )
        val users = HashMap<Long, MutableSet<String>>()
        fun shares(own: Long, name: String, launchOptions: String) {
            SteamStorage.sharedPrefixId(launchOptions)?.takeIf { it != own }?.let { users.getOrPut(it) { LinkedHashSet() }.add(name) }
        }
        added?.forEach { shares(it.appId, it.name, it.launchOptions) }
        shortcuts.forEach { it?.forEach { (id, s) -> s.launchOptions.forEach { shares(id, s.name, it) } } }
        phase("added games and shortcuts")
        val kept = ArrayList<KeptPrefix>()
        for (lib in libs) {
            val dirs = File(lib.data, "steamapps/compatdata").listFiles().orEmpty().filter { it.isDirectory && SteamStorage.leftoverId(it.name) == null }
            val caches = File(lib.data, "steamapps/shadercache").listFiles().orEmpty()
                .mapNotNull { f -> SteamStorage.shortcutId(f.name)?.takeIf { f.isDirectory }?.let { it to f } }.toMap()
            for (dir in dirs) {
                val bytes = walker.measure(dir)
                val id = SteamStorage.shortcutId(dir.name)
                val cache = id?.let { caches[it] }
                val cacheBytes = cache?.let { walker.measure(it) } ?: 0
                when {
                    dir.name == "0" -> kept.add(KeptPrefix(dir, PrefixOwner.SHARED, null, bytes, lib.label, lib.x64))
                    id != null && (id in launchers || id in users) -> kept.add(KeptPrefix(dir, PrefixOwner.LAUNCHER,
                        launchers[id] ?: live[id]?.ifEmpty { null }, bytes, lib.label, lib.x64, users[id].orEmpty().toList(), cache, cacheBytes))
                    id != null && id in live -> kept.add(KeptPrefix(dir, PrefixOwner.GAME, live[id]?.ifEmpty { null }, bytes, lib.label, lib.x64, shaders = cache, shaderBytes = cacheBytes))
                    id != null && ownersRead -> {
                        leftovers.add(Leftover(id, dir, cache, bytes + cacheBytes, SteamStorage.isStubPrefix(dir),
                            shortcut = true, name = folders[id]?.let { File(it).name } ?: SteamStorage.gameFolderHint(dir), prefixBytes = bytes))
                    }
                    else -> kept.add(KeptPrefix(dir, PrefixOwner.UNKNOWN, id?.toString() ?: dir.name, bytes, lib.label, lib.x64))
                }
            }
            if (!ownersRead) continue
            val prefixIds = dirs.mapNotNullTo(HashSet()) { SteamStorage.shortcutId(it.name) }
            for ((id, cache) in caches) {
                if (id in prefixIds || id in live || id in launchers || id in users) continue
                leftovers.add(Leftover(id, null, cache, walker.measure(cache), true, shortcut = true, name = folders[id]?.let { File(it).name }))
            }
        }

        phase("kept prefixes")
        val storeGames = (com.droiddeck.launcher.stores.StoreInstallRoot.gameFolders(context).mapNotNull { folder ->
            com.droiddeck.launcher.stores.StoreGameSidecar.read(folder)
                ?.takeIf { it.isInstalled || it.state == com.droiddeck.launcher.stores.StoreGameSidecar.STATE_UPDATING }
                ?.let { com.droiddeck.launcher.stores.InstalledStoreGame(it, folder) }
        } + runCatching { com.droiddeck.launcher.stores.battlenet.BattleNetBackend.installedGames(context) }.getOrDefault(emptyList()))
            .map { g ->
                val internal = g.folder.path.startsWith(files.path + "/")
                StoreGameUsage(g, if (internal) walker.measure(g.folder) else -1L, internal)
            }.sortedByDescending { it.bytes }

        phase("store games")
        val clientRoots = listOfNotNull(steamRoot, x64Root)
        val apps = clientRoots.map { File(it, "steamapps") }
        val privateRoots = File(files, "steam-libraries").listFiles().orEmpty().filter { it.isDirectory }
        fun m(file: File): Long = if (file.exists()) walker.measure(file) else 0
        fun inApps(name: String): Long = apps.sumOf { m(File(it, name)) }
        val toolDirs = tools.values.flatMap { it.dirs }.distinctBy { it.path }
        val toolsInApps = toolDirs.filter { d -> apps.any { d.path.startsWith(it.path + "/") } }.sumOf { walker.known[it.path] ?: 0 }
        val toolsPrivate = toolDirs.filter { d -> privateRoots.any { d.path.startsWith(it.path + "/") } }.sumOf { walker.known[it.path] ?: 0 }
        val compatTools = clientRoots.sumOf { m(File(it, "compatibilitytools.d")) }
        val installs = inApps("common") + inApps("downloading") + inApps("temp")
        val privatePrefixes = privateRoots.sumOf { m(File(it, "steamapps/compatdata")) }
        val privateShaders = privateRoots.sumOf { m(File(it, "steamapps/shadercache")) }
        val prefixes = inApps("compatdata") + privatePrefixes
        val shaders = inApps("shadercache") + privateShaders
        val workshop = inApps("workshop")
        val stores = m(File(rootfs, "root/Games"))
        val flatpak = m(File(rootfs, "root/.local/share/flatpak"))
        val rootfsBytes = m(rootfs)
        val systemCaches = SystemCaches.find(rootfs, clientRoots, System.currentTimeMillis())
            .map { (kind, found) -> SystemCacheUsage(kind, found, found.sumOf { walker.measure(it) }) }.filter { it.bytes > 0 }
        val checkouts = SystemCaches.checkouts(rootfs).map { CheckoutUsage(it, walker.measure(it)) }.sortedByDescending { it.bytes }
        val privateBytes = privateRoots.sumOf { m(it) }
        val system = rootfsBytes - installs - inApps("compatdata") - inApps("shadercache") - workshop -
            compatTools - stores - flatpak - steamVrBytes
        val componentBytes = m(componentsDir)
        val droiddeck = m(files) + m(context.cacheDir) - rootfsBytes - privateBytes - componentBytes +
            (privateBytes - toolsPrivate - privatePrefixes - privateShaders)
        phase("totals")
        Log.i("StorageScan", "scan ms: " + phases.joinToString(", "))
        val stat = StatFs(files.path)
        val sortedGames = games.sortedByDescending { it.total }
        val toolList = tools.values.toList()
        val report = StorageReport(
            System.currentTimeMillis(), stat.totalBytes, stat.availableBytes,
            mapOf(
                Bucket.GAMES to (installs - toolsInApps).coerceAtLeast(0),
                Bucket.GAME_DATA to (prefixes + shaders + workshop),
                Bucket.TOOLS to toolsInApps + toolsPrivate + compatTools + steamVrBytes,
                Bucket.COMPONENTS to componentBytes,
                Bucket.STORES to stores,
                Bucket.DESKTOP to flatpak,
                Bucket.SYSTEM to system.coerceAtLeast(0),
                Bucket.DROIDDECK to droiddeck.coerceAtLeast(0),
            ),
            prefixes, shaders, workshop, flatpak,
            sortedGames, toolList, leftovers, logs, logBytes,
            components, flatpakApps, flatpakRuntimes, kept, everyLibraryRead, storeGames, systemCaches, checkouts,
        )
        return StorageReport(
            report.at, report.total, report.free, report.buckets, report.prefixes, report.shaders, report.workshop,
            report.flatpak, report.games, report.tools, report.leftovers, report.logs, report.logBytes,
            report.components, report.flatpakApps, report.flatpakRuntimes, report.kept, report.leftoversChecked,
            report.storeGames, report.systemCaches, report.checkouts, prefixDirs(context, report).size,
        )
    }
}
