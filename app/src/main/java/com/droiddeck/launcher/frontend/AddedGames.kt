package com.droiddeck.launcher.frontend

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.runtime.LinuxRuntime
import org.json.JSONObject
import com.droiddeck.launcher.session.GameStorage
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SteamLibraries
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import com.droiddeck.launcher.stores.StoreInstallRoot
import java.io.File
import java.util.zip.CRC32

object AddedGames {
    private const val TAG = "AddedGames"
    private const val LIBRARY = "/mnt/droiddeck-sd"
    private const val LEGACY_LIBRARY = "/mnt/bannerlator-sd"

    class Game(
        val folder: File, val name: String,
        val exe: File,
        val guestExe: String, val guestDir: String,
        val appId: Long,
        val gameId: Long,
        val candidates: List<File>,
        val steamAppId: Int? = null,
        val source: String = Library.ADDED,
        val storeId: String? = null,
        val exeUncertain: Boolean = false,
        val launchOptions: String = "",
        val single: Boolean = false,
        val linux: Boolean = false,
        val steamProgram: Boolean = true,
        val mac: Boolean = false,
    ) {
        fun folderName(): String = folder.name
    }

    class Root(val host: File, val guest: String)

    fun roots(context: Context): List<Root> {
        GamesFolderMigration.run(context)
        return SessionPrefs.gameFolderBinds(context).map { (host, guest) -> Root(File(host), guest) }
    }

    private val SKIP_PREFIX = Regex("(?i)^(unins|setup|vc_?redist|dxsetup|dxwebsetup|dotnet|directx|easyanticheat|battleye).*")
    private val SKIP_PART = Regex("(?i)redist|prereq|installer|uninstall|crashreport|crashhandler|crashpad|crashsender|launchhelper")
    private val SKIP_WORDS = setOf(
        "eac", "report", "reporter", "editor", "server", "benchmark", "helper",
        "update", "updater", "config", "configure", "configurator", "configuration", "settings",
    )
    private val WORD = Regex("[A-Z]?[a-z]+|[A-Z]+(?![a-z])|[0-9]+")

    internal fun skipExe(name: String): Boolean {
        if (!name.endsWith(".exe", ignoreCase = true)) return false
        val base = name.dropLast(4)
        if (SKIP_PREFIX.matches(base) || SKIP_PART.containsMatchIn(base)) return true
        return WORD.findAll(base).any { it.value.lowercase() in SKIP_WORDS }
    }

    const val GUEST_DIR = "/root/Games"

    fun guestPath(context: Context, host: File): String? {
        val path = host.absolutePath
        for (root in roots(context)) {
            val dir = root.host.absolutePath
            if (path == dir) return root.guest
            if (path.startsWith("$dir/")) return root.guest + "/" + path.removePrefix("$dir/")
        }
        SessionPrefs.romsDir(context).takeIf { it.isNotEmpty() }?.let { roms ->
            if (path.startsWith("$roms/")) return "/root/ROMs/" + path.removePrefix("$roms/")
        }
        StoreInstallRoot.externalGuestPath(context, host)?.let { return it }
        for (lib in SteamLibraries.list(context)) {
            if (path == lib.path) return lib.guest
            if (path.startsWith("${lib.path}/")) return lib.guest + "/" + path.removePrefix("${lib.path}/")
        }
        GameStorage.effective(context)?.let { lib ->
            if (path == lib.path) return LIBRARY
            if (path.startsWith("${lib.path}/")) return "$LIBRARY/" + path.removePrefix("${lib.path}/")
        }
        val runtime = LinuxRuntime.rootDir(context).absolutePath
        if (path.startsWith("$runtime/")) return "/" + path.removePrefix("$runtime/")
        val storage = android.os.Environment.getExternalStorageDirectory().absolutePath
        if (path.startsWith("$storage/")) return "/root/Storage/" + path.removePrefix("$storage/")
        return null
    }

    fun hostPath(context: Context, guest: String): File? {
        if (!guest.startsWith("/") || guest.split('/').any { it == ".." }) return null
        val mapped = roots(context).map { it.host to it.guest } + StoreInstallRoot.externalRoots(context) +
            listOfNotNull(GameStorage.effective(context)?.let { File(it.path) to LIBRARY }) +
            SteamLibraries.list(context).map { it.host to it.guest } +
            (android.os.Environment.getExternalStorageDirectory() to "/root/Storage")
        for ((host, root) in mapped.sortedByDescending { it.second.length }) {
            if (guest == root) return host
            if (guest.startsWith("$root/")) return File(host, guest.removePrefix("$root/"))
        }
        return File(LinuxRuntime.rootDir(context), guest.removePrefix("/"))
    }

    fun candidates(folder: File, reuse: Boolean = false): List<File> = rank(folder, reuse).exes

    fun rank(folder: File, reuse: Boolean = false): GameExePicker.Ranking {
        val declared = declaredExes(folder)
        val stamp = declared.fold(0L) { hash, exe -> hash * 31 + exe.path.hashCode() }
        val key = "${folder.path}|${folder.lastModified()}|$stamp"
        val now = System.currentTimeMillis()
        ranked[key]?.takeIf { now - it.first < RANK_FRESH_MS }?.let { return it.second }
        if (reuse) kept?.rank(folder, stamp)?.let { return it }
        val guessed = GameExePicker.rank(folder) { !skipExe(it.name) }
        val preferred = declared.map { it.path }.toSet()
        val result = if (declared.isEmpty()) guessed else GameExePicker.Ranking(
            declared + guessed.exes.filter { it.path !in preferred },
            List(declared.size) { Int.MAX_VALUE } + guessed.exes.zip(guessed.scores)
                .filter { it.first.path !in preferred }.map { it.second },
            uncertain = false,
        )
        if (ranked.size > 256) ranked.clear()
        ranked[key] = now to result
        kept?.keepRank(folder, result, stamp)
        return result
    }

    private val ranked = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, GameExePicker.Ranking>>()
    private const val RANK_FRESH_MS = 60_000L
    @Volatile private var kept: AddedGamesCache? = null

    private val identified = java.util.concurrent.ConcurrentHashMap<String, String>()

    internal fun identifiedName(folder: File, exe: File): String? {
        val key = "${exe.path}|${exe.length()}|${exe.lastModified()}|${folder.lastModified()}"
        identified[key]?.let { return it.ifEmpty { null } }
        kept?.name(key)?.let { identified[key] = it; return it.ifEmpty { null } }
        val id = runCatching { GameIdentifier.identify(exe) }.getOrNull()
        val found = id?.name?.takeIf {
            id.nameSource in setOf(GameIdentifier.Source.STEAM_MANIFEST_ACF, GameIdentifier.Source.GOG_INFO, GameIdentifier.Source.PE_VERSION)
        }
        val name = found?.let { if (id?.nameSource == GameIdentifier.Source.PE_VERSION) betterSpelling(underscoresToSpaces(it), folder.name) else it }
        identified[key] = name.orEmpty()
        kept?.keepName(key, name.orEmpty())
        return name
    }

    internal fun underscoresToSpaces(name: String): String =
        name.replace('_', ' ').replace(Regex("\\s+"), " ").trim().ifEmpty { name }

    internal fun betterSpelling(peName: String, folderName: String): String {
        fun key(s: String) = s.lowercase().filter { it.isLetterOrDigit() }
        if (key(peName) != key(folderName) || folderName.isBlank()) return peName
        fun breaks(s: String) = s.count { !it.isLetterOrDigit() }
        fun mixed(s: String) = s.any { it.isUpperCase() } && s.any { it.isLowerCase() }
        return when {
            breaks(folderName) > breaks(peName) -> folderName.trim()
            breaks(folderName) < breaks(peName) -> peName
            mixed(folderName) && !mixed(peName) -> folderName.trim()
            else -> peName
        }
    }
    internal fun declaredExes(folder: File): List<File> {
        val names = DECLARED.flatMap { (file, pattern) ->
            runCatching { pattern.findAll(File(folder, file).readText()).map { it.groupValues[1] }.toList() }.getOrDefault(emptyList())
        }
        val root = runCatching { folder.canonicalPath + File.separator }.getOrNull() ?: return emptyList()
        return names.asSequence()
            .map { File(folder, it.trim().replace('\\', '/').trimStart('/')) }
            .filter { it.name.endsWith(".exe", ignoreCase = true) && !skipExe(it.name) && it.isFile }
            .filter { runCatching { it.canonicalPath.startsWith(root) }.getOrDefault(false) }
            .distinctBy { it.path }
            .toList()
    }

    private val DECLARED = listOf(
        "MicrosoftGame.config" to Regex("<Executable\\b[^>]*?\\bName\\s*=\\s*\"([^\"]+)\"", RegexOption.IGNORE_CASE),
        "appxmanifest.xml" to Regex("<Application\\b[^>]*?\\bExecutable\\s*=\\s*\"([^\"]+)\"", RegexOption.IGNORE_CASE),
    )

    private val GAME_PARTS = setOf(
        "bin", "bin32", "bin64", "binaries", "x64", "x86", "win64", "win32", "windows",
        "launcher", "game", "engine", "system", "data", "app",
    )

    internal fun groupGames(folder: File, reuse: Boolean = false): List<File>? {
        val files = folder.listFiles() ?: return null
        if (files.any { it.isFile && it.name.endsWith(".exe", ignoreCase = true) && !skipExe(it.name) }) return null
        if (declaredExes(folder).isNotEmpty()) return null
        val dirs = files.filter { it.isDirectory && !it.name.startsWith(".") && !isSteamLibraryFolder(it.name) }.sortedBy { it.name.lowercase() }
        if (dirs.any { it.name.lowercase() in GAME_PARTS || GameExePicker.auxiliaryDir(it) }) return null
        return dirs.filter { rank(it, reuse).exes.isNotEmpty() }.takeIf { it.size >= 2 }
    }

    private fun expand(folder: File, entries: Set<String>, reuse: Boolean = false): List<File> =
        if (folder.path in entries) listOf(folder) else groupGames(folder, reuse) ?: listOf(folder)

    private fun entryFolders(context: Context): Set<String> = AddedExes.list(context).map { it.folder }.toSet()

    private fun libraryDepotInstalls(context: Context): List<File> =
        SteamLibraries.list(context).flatMap { SteamLibraries.depotInstalls(File(it.path, "steamapps/common")) }

    internal fun isSteamLibraryFolder(name: String): Boolean =
        name.equals("steamapps", ignoreCase = true) || name == com.droiddeck.launcher.session.GameStorage.X64_CARD_DIR

    private val scanning = Any()

    fun scan(context: Context): List<Game> = synchronized(scanning) {
        val cache = cache(context)
        try {
            scanAll(context)
        } finally {
            cache.save()
        }
    }

    private val keeping = Any()

    private fun cache(context: Context): AddedGamesCache = synchronized(keeping) {
        val file = File(context.filesDir, AddedGamesCache.FILE)
        kept?.takeIf { it.file == file } ?: AddedGamesCache(file).also { kept = it }
    }

    private fun scanAll(context: Context): List<Game> {
        val out = ArrayList<Game>()
        GamesFolderMigration.run(context)
        val folders = listOfNotNull(
            GameStorage.effective(context)?.let { File(it.path) },
            GameStorage.effective(context)?.let { File(it.path, "steamapps/common") },
        )
        val removed = SessionPrefs.removedAddedGames(context).toSet()
        val addedEntries = AddedExes.list(context)
        val entries = addedEntries.mapTo(HashSet()) { it.folder }
        val pickedEntries = addedEntries.filter { it.picked }.associateBy { canonical(File(it.folder)) }
        for (dir in folders.distinctBy { it.absolutePath }) {
            if (!dir.isDirectory) { Log.w(TAG, "$dir is not a folder; skipped"); continue }
            val steamInstalls = steamInstallDirs(dir)
            for (folder in dir.listFiles { f -> f.isDirectory }?.sortedBy { it.name.lowercase() } ?: emptyList()) {
                if (folder.name.lowercase() in steamInstalls || isSteamLibraryFolder(folder.name)) continue
                if (folder.path in removed) continue
                if (folder.name == "Games" && StoreInstallRoot.roots(context).any { it.absolutePath == folder.absolutePath }) continue
                timed(folder) {
                    for (game in expand(folder, entries, reuse = true)) {
                        if (game.path !in removed) scanGame(context, game, out, single = pickedEntries[canonical(game)], reuse = true)
                    }
                }
            }
        }
        for (entry in addedEntries) {
            val folder = File(entry.folder)
            if (folder.path in removed || !folder.isDirectory) continue
            if (StoreGameSidecar.read(folder)?.isInstalled == false) continue
            timed(folder) { scanGame(context, folder, out, single = entry, reuse = true) }
        }
        for (folder in libraryDepotInstalls(context)) if (folder.path !in removed) scanGame(context, folder, out, reuse = true)
        for (folder in StoreInstallRoot.gameFolders(context)) if (StoreInstallRoot.isFinished(folder)) scanGame(context, folder, out, reuse = true)
        for (game in com.droiddeck.launcher.runtime.BattleNet.games(context)) {
            if (game.folder.path in removed) continue
            val adopted = com.droiddeck.launcher.stores.battlenet.BattleNetBackend.adoptedFolder(game)
            // The store engine's finished record is the listing (the folder may sit outside the store
            // folders). A game being updated keeps the Agent's entry, so it stays in the library
            // without its half-replaced files becoming launchable directly.
            if (adopted != null && StoreInstallRoot.isFinished(adopted)) {
                if (adopted.path !in removed) scanGame(context, adopted, out, reuse = true)
                continue
            }
            com.droiddeck.launcher.runtime.BattleNet.shortcut(context, game)?.let(out::add)
        }
        return out.distinctBy { it.folder.canonicalPath }
    }

    private const val SLOW_FOLDER_MS = 1_000L

    private inline fun timed(folder: File, block: () -> Unit) {
        val began = android.os.SystemClock.elapsedRealtime()
        block()
        val took = android.os.SystemClock.elapsedRealtime() - began
        if (took >= SLOW_FOLDER_MS) Log.i(TAG, "games: scanning ${folder.path} took ${took}ms")
    }

    fun single(context: Context, folderPath: String, reuse: Boolean = false): Game? {
        val folder = File(folderPath)
        if (!folder.isDirectory || folderPath in SessionPrefs.removedAddedGames(context)) return null
        val out = ArrayList<Game>(1)
        val entry = AddedExes.list(context).firstOrNull { it.folder == folderPath }
        val cache = if (reuse) cache(context) else null
        try {
            scanGame(context, folder, out, single = entry, reuse = reuse)
        } finally {
            cache?.save()
        }
        return out.firstOrNull()
    }

    fun remove(context: Context, folder: File, appId: Long? = null, name: String = folder.name) {
        val app = context.applicationContext
        val started = android.os.SystemClock.elapsedRealtime()
        val id = appId ?: SessionPrefs.addedGameStoredAppId(app, folder.path)
        dropPendingLiveRestore(folder)
        SessionPrefs.setAddedGameRemoved(app, folder.path, true)
        LibraryCache.save(app, LibraryCache.load(app).filterNot { it.library == Library.ADDED && it.gameFiles?.path == folder.path })
        Log.i(TAG, "games: remove $name took ${android.os.SystemClock.elapsedRealtime() - started}ms")
        AddedGamesPublisher.later(app) { if (id != null) com.droiddeck.launcher.stores.SteamLiveShortcuts.remove(app, id) }
    }

    sealed class AddResult {
        class Added(val game: Game) : AddResult()
        class Existing(val game: Game) : AddResult()
        class Switched(val game: Game) : AddResult()
        object Unreachable : AddResult()
        object NotFound : AddResult()
    }

    private fun canonical(f: File): String = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)

    fun pickedExe(context: Context, folder: File): File? =
        SessionPrefs.addedGameExe(context, folder.path).takeIf { it.isNotEmpty() }?.let { File(it) }?.takeIf { it.isFile }
            ?: AddedExes.list(context).firstOrNull { it.folder == folder.path && it.picked }?.let { File(it.exe) }?.takeIf { it.isFile }

    private fun inside(path: String, folder: String) = path.startsWith(folder.trimEnd('/') + "/")

    private fun ownerFolder(context: Context, exe: File): File? {
        GamesFolderMigration.run(context)
        val path = canonical(exe)
        fun holds(f: File) = inside(path, canonical(f))
        val entries = AddedExes.list(context)
        fun owns(f: File) = holds(f) && sameGame(f, currentExe(context, entries, f), exe)
        entries.map { File(it.folder) }.filter(::owns).maxByOrNull { canonical(it).length }?.let { return it }
        SessionPrefs.removedAddedGames(context).map { File(it) }.filter { owns(it) && groupGames(it) == null }.maxByOrNull { canonical(it).length }?.let { return it }
        StoreInstallRoot.gameFolders(context).firstOrNull(::holds)?.let { return it }
        libraryDepotInstalls(context).firstOrNull(::holds)?.let { return it }
        val removed = SessionPrefs.removedAddedGames(context)
        val dirs = listOfNotNull(
            GameStorage.effective(context)?.let { File(it.path, "steamapps/common") },
            GameStorage.effective(context)?.let { File(it.path) },
        )
        for (dir in dirs) {
            val base = canonical(dir)
            if (!inside(path, base)) continue
            val first = path.removePrefix("$base/").substringBefore('/')
            val top = File(dir, first).takeIf { it.isDirectory && !isSteamLibraryFolder(first) && it.path !in removed } ?: continue
            val group = groupGames(top) ?: return top
            if (top.path in entries.map { it.folder }) return null
            return group.firstOrNull(::holds)
        }
        return null
    }

    private fun currentExe(context: Context, entries: List<AddedExes.Entry>, folder: File): File? =
        SessionPrefs.addedGameExe(context, folder.path).takeIf { it.isNotEmpty() }?.let(::File)
            ?: entries.firstOrNull { it.folder == folder.path }?.let { File(it.exe) }
            ?: rank(folder).exes.firstOrNull()

    private fun sameGame(folder: File, current: File?, pick: File): Boolean {
        val base = canonical(folder)
        if (current == null || pick.parentFile?.let(::canonical) == base) return true
        val known = canonical(current)
        if (!inside(known, base) || known.substringBeforeLast('/') == base) return true
        val picked = canonical(pick)
        fun top(p: String) = p.removePrefix("$base/").substringBefore('/')
        fun stem(p: String) = p.substringAfterLast('/').lowercase().removeSuffix(".exe").replace(EXE_BUILD, "").filter { it.isLetterOrDigit() }
        return top(known) == top(picked) || stem(known).let { it.isNotEmpty() && it == stem(picked) }
    }

    private val EXE_BUILD = Regex("([-_. ](x64|x86|win64|win32|64|32|shipping))+$")

    fun addExe(context: Context, exe: File): AddResult {
        val app = context.applicationContext
        if (!exe.isFile) return AddResult.NotFound
        val path = canonical(exe)
        val owner = ownerFolder(app, exe)
        if (owner != null && owner.path !in SessionPrefs.removedAddedGames(app)) {
            single(app, owner.path)?.takeIf { canonical(it.exe) == path }?.let {
                val keep = listOf(it.exe, exe).firstOrNull { f -> guestPath(app, f) != null }
                if (keep != null) {
                    SessionPrefs.setAddedGameExe(app, owner.path, keep.path)
                    AddedExes.put(app, AddedExes.Entry(owner.path, keep.path))
                }
                return AddResult.Existing(it)
            }
        }
        if (guestPath(app, exe) == null) {
            (owner ?: exe.parentFile)?.takeIf { guestPath(app, it) == null }?.let { bindFolder(app, it) }
            if (guestPath(app, exe) == null) return AddResult.Unreachable
        }
        val folder = owner ?: exe.parentFile ?: return AddResult.NotFound
        clearRemoved(app, folder)
        SessionPrefs.setAddedGameExe(app, folder.path, exe.path)
        AddedExes.put(app, AddedExes.Entry(folder.path, exe.path))
        val game = single(app, folder.path) ?: return AddResult.NotFound
        AddedGamesPublisher.later(app) { com.droiddeck.launcher.stores.SteamLiveShortcuts.sync(app, listOf(game)) { true } }
        Log.i(TAG, "added ${game.name} from its exe")
        return if (owner == null) AddResult.Added(game) else AddResult.Switched(game)
    }

    private val liveRestoreLock = Any()
    private val pendingLiveRestore = LinkedHashSet<String>()

    internal fun clearPendingLiveRestore() = synchronized(liveRestoreLock) { pendingLiveRestore.clear() }

    private fun dropPendingLiveRestore(folder: File) {
        val path = canonical(folder)
        synchronized(liveRestoreLock) {
            pendingLiveRestore.removeAll { it == folder.path || canonical(File(it)) == path }
        }
    }

    fun restoreStorage(
        context: Context,
        path: String,
        effective: String? = GameStorage.effective(context)?.path,
        removed: List<String> = SessionPrefs.removedAddedGames(context),
        onFailure: (Throwable) -> Unit = {},
    ): List<String> {
        if (path == SessionPrefs.GAME_STORAGE_OFF) return emptyList()
        val targets = listOfNotNull(path.takeIf { it.isNotEmpty() }, effective?.takeIf { it.isNotEmpty() }).distinct()
        return targets.flatMap { restoreFolder(context, File(it), removed, onFailure) }.distinct()
    }

    fun restoreFolder(
        context: Context,
        dir: File,
        removed: List<String> = SessionPrefs.removedAddedGames(context),
        onFailure: (Throwable) -> Unit = {},
    ): List<String> {
        val base = canonical(dir)
        val candidates = removed.filter { path ->
            val target = canonical(File(path))
            target == base || inside(target, base)
        }
        val entries = entryFolders(context).mapTo(HashSet()) { canonical(File(it)) }
        val restored = ArrayList<String>(candidates.size)
        for (path in candidates) {
            if (path !in SessionPrefs.removedAddedGames(context)) continue
            val folder = File(path)
            if (canonical(folder) == base && base !in entries) {
                if (!folder.isDirectory) continue
                if (guestPath(context, folder) == null) bindFolder(context, folder)
                val best = SessionPrefs.addedGameExe(context, folder.path).takeIf { it.isNotEmpty() }?.let(::File)?.takeIf { it.isFile }
                    ?: rank(folder).exes.firstOrNull()
                if (best == null || guestPath(context, best) == null) continue
                var caught = false
                val saved = try {
                    AddedExes.putIfAbsent(context, AddedExes.Entry(folder.path, best.path, picked = false))
                    AddedExes.list(context).any { it.folder == folder.path }
                } catch (e: Throwable) {
                    Log.w(TAG, "could not save restored game entry for ${folder.path}", e)
                    onFailure(e)
                    caught = true
                    false
                }
                if (!saved) {
                    if (!caught) onFailure(java.io.IOException("could not save restored game entry for ${folder.path}"))
                    continue
                }
                entries += base
            }
            SessionPrefs.setAddedGameRemoved(context, path, false)
            restored += path
        }
        return restored
    }

    private fun usesLibrary(path: String): Boolean = path == LIBRARY || path.startsWith("$LIBRARY/")

    private fun liveLibraryMatches(context: Context, game: Game, mountedLibrary: File?): Boolean {
        if (!usesLibrary(game.guestDir) && !usesLibrary(game.guestExe)) return true
        if (mountedLibrary == null) return false
        val expected = GameStorage.effective(context)?.let {
            com.droiddeck.launcher.session.SecondaryLibrary.contentPath(File(it.path))
        } ?: return false
        return canonical(mountedLibrary) == canonical(expected)
    }

    fun syncRestoredShortcuts(
        context: Context,
        restored: List<String>,
        running: Boolean = com.droiddeck.launcher.session.SessionState.running,
        mountedLibrary: File? = com.droiddeck.launcher.session.SessionState.steamLibraryMounts[LIBRARY],
        sync: (Context, List<Game>) -> Boolean = { ctx, games -> com.droiddeck.launcher.stores.SteamLiveShortcuts.sync(ctx, games) { true } },
    ): Boolean {
        val paths = synchronized(liveRestoreLock) {
            if (!running) {
                pendingLiveRestore.clear()
                return true
            }
            pendingLiveRestore.addAll(restored)
            pendingLiveRestore.toList()
        }
        if (paths.isEmpty()) return true
        val removed = SessionPrefs.removedAddedGames(context)
        val removedCanonical = removed.mapTo(HashSet()) { canonical(File(it)) }
        val dropped = paths.filterTo(HashSet()) { it in removed || canonical(File(it)) in removedCanonical }
        val active = paths.filterNot { it in dropped }
        val resolved = active.mapNotNull { p ->
            single(context, p)?.takeIf { liveLibraryMatches(context, it, mountedLibrary) }?.let { p to it }
        }
        val resolvedPaths = resolved.mapTo(HashSet()) { it.first }
        if (resolved.isEmpty()) {
            if (dropped.isNotEmpty()) synchronized(liveRestoreLock) { pendingLiveRestore.removeAll(dropped) }
            return active.isEmpty()
        }
        val ok = sync(context, resolved.map { it.second })
        synchronized(liveRestoreLock) {
            if (dropped.isNotEmpty()) pendingLiveRestore.removeAll(dropped)
            if (ok) pendingLiveRestore.removeAll(resolvedPaths)
        }
        return ok && resolvedPaths.size == active.size
    }

    private fun clearRemoved(context: Context, folder: File, removed: Collection<String> = SessionPrefs.removedAddedGames(context)) {
        val path = canonical(folder)
        removed.filter { it == folder.path || canonical(File(it)) == path }
            .forEach { SessionPrefs.setAddedGameRemoved(context, it, false) }
    }

    private class SingleTarget(val preferredExe: File? = null, val fallbackExe: File? = null)

    private fun unrealPreferredExe(dir: File): File? {
        val files = dir.listFiles() ?: return null
        if (files.any { it.isFile && it.name.endsWith(".exe", ignoreCase = true) && !skipExe(it.name) }) return null
        if (declaredExes(dir).isNotEmpty()) return null
        val dirs = files.filter { it.isDirectory && !it.name.startsWith(".") && !isSteamLibraryFolder(it.name) }
        if (dirs.none { it.name.equals("engine", ignoreCase = true) }) return null
        val nonEngine = dirs.filter {
            !it.name.equals("engine", ignoreCase = true) && !GameExePicker.auxiliaryDir(it) && rank(it).exes.isNotEmpty()
        }
        if (nonEngine.size != 1 || !isUnrealProjectSubdir(nonEngine.single())) return null
        return rank(nonEngine.single()).exes.firstOrNull()
    }

    private fun singleGameTarget(dir: File, entries: Set<String>, removed: Set<String>): SingleTarget? {
        val path = canonical(dir)
        val recorded = entries.any { canonical(File(it)) == path } || removed.any { canonical(File(it)) == path }
        if (groupGames(dir) != null) return null
        val files = dir.listFiles() ?: return null
        if (declaredExes(dir).isNotEmpty()) return SingleTarget()
        val hasDirectExe = files.any { it.isFile && it.name.endsWith(".exe", ignoreCase = true) && !skipExe(it.name) }
        val dirs = files.filter { it.isDirectory && !it.name.startsWith(".") && !isSteamLibraryFolder(it.name) }
        if (hasDirectExe) {
            val gameSubdirs = dirs.filter { it.name.lowercase() !in GAME_PARTS && !GameExePicker.auxiliaryDir(it) && rank(it).exes.isNotEmpty() }
            val unrealBootstrap = dirs.any { it.name.equals("engine", ignoreCase = true) } &&
                gameSubdirs.size == 1 && isUnrealProjectSubdir(gameSubdirs.single())
            if (gameSubdirs.isNotEmpty() && !unrealBootstrap) return null
        }
        if (recorded) return SingleTarget(preferredExe = unrealPreferredExe(dir))
        if (hasDirectExe) return if (rank(dir).exes.isNotEmpty()) SingleTarget() else null
        if (dirs.none { it.name.lowercase() in GAME_PARTS }) return null
        unrealPreferredExe(dir)?.let { return SingleTarget(preferredExe = it) }
        val only = dirs.filter { !GameExePicker.auxiliaryDir(it) && rank(it).exes.isNotEmpty() }.singleOrNull() ?: return null
        if (only.name.lowercase() !in GAME_PARTS) return null
        return SingleTarget(fallbackExe = rank(only).exes.firstOrNull())
    }

    private fun isUnrealProjectSubdir(sub: File): Boolean {
        val children = sub.listFiles() ?: return false
        if (children.any { it.isFile && it.name.endsWith(".exe", ignoreCase = true) && !skipExe(it.name) }) return false
        return children.any { it.isDirectory && it.name.equals("binaries", ignoreCase = true) }
    }

    class FolderResult(val added: List<Game>, val already: Int)

    fun addFolder(context: Context, dir: File, onGame: (Game) -> Unit = {}, onChecking: (String?) -> Unit = {}, showHidden: Boolean = false): FolderResult {
        val app = context.applicationContext
        if (guestPath(app, dir) == null) bindFolder(app, dir)
        val removed = SessionPrefs.removedAddedGames(app).toSet()
        val listed = listedFolders(app, removed)
        val entries = entryFolders(app)
        var already = 0
        val fresh = ArrayList<String>()
        val added = ArrayList<Game>()
        val singleTarget = singleGameTarget(dir, entries, removed)
        val targets = if (singleTarget != null) listOf(dir)
        else dir.listFiles { f -> f.isDirectory && (showHidden || !f.name.startsWith(".")) }
            ?.sortedBy { it.name.lowercase() }.orEmpty().flatMap { expand(it, entries) }
        for (sub in targets) {
            val path = canonical(sub)
            if (listed.any { it == path || inside(path, it) || inside(it, path) }) { already++; continue }
            onChecking(sub.name)
            val savedExe = SessionPrefs.addedGameExe(app, sub.path).takeIf { it.isNotEmpty() }?.let(::File)?.takeIf { it.isFile }
            val target = if (singleTarget != null && sub == dir) singleTarget else null
            val preferred = if (savedExe == null) target?.preferredExe else null
            val rootBest = if (savedExe == null && preferred == null) rank(sub).exes.firstOrNull() else null
            val fallback = if (savedExe == null && preferred == null && rootBest == null) target?.fallbackExe else null
            val best = savedExe ?: preferred ?: rootBest ?: fallback ?: continue
            if (guestPath(app, best) == null) continue
            AddedExes.put(app, AddedExes.Entry(sub.path, best.path, picked = savedExe != null || preferred != null || fallback != null))
            if (AddedExes.list(app).none { it.folder == sub.path }) continue
            clearRemoved(app, sub, removed)
            fresh.add(sub.path)
            single(app, sub.path)?.let { added.add(it); onGame(it) }
        }
        onChecking(null)
        if (fresh.isEmpty()) return FolderResult(emptyList(), already)
        AddedGamesPublisher.later(app) { com.droiddeck.launcher.stores.SteamLiveShortcuts.sync(app, added) { true } }
        Log.i(TAG, "added ${added.size} game(s) from ${dir.name}, $already already listed")
        return FolderResult(added, already)
    }

    @Synchronized
    internal fun bindFolder(context: Context, dir: File) {
        if (!dir.isDirectory || !dir.canRead()) return
        SessionPrefs.updateGameFolderBinds(context) { binds ->
            if (binds.any { it.first == dir.path }) return@updateGameFolderBinds binds
            val taken = binds.map { it.second }.toSet()
            val base = GamesFolderMigration.legacyRoots(binds.map { it.first } + dir.path).last().guest
            var guest = base
            var n = 2
            while (guest in taken) guest = "$base-${n++}"
            Log.i(TAG, "games: bound $dir at $guest")
            binds + (dir.path to guest)
        }
    }

    internal fun seededShortcutOrigins(context: Context): Map<String, String> {
        val removed = SessionPrefs.removedAddedGames(context).toSet()
        return buildMap {
            for (entry in AddedExes.list(context)) {
                if (entry.folder in removed) continue
                val appId = SessionPrefs.addedGameStoredAppId(context, entry.folder) ?: continue
                val guest = guestPath(context, File(entry.folder)) ?: continue
                val origin = com.droiddeck.launcher.stores.epic.EpicClient.gameId(appId)
                put(guest, origin)
                if (guest == LIBRARY || guest.startsWith("$LIBRARY/")) {
                    put(LEGACY_LIBRARY + guest.removePrefix(LIBRARY), origin)
                }
            }
        }
    }

    internal fun unmountedShortcuts(
        context: Context,
        listed: List<Library.SteamGame>,
        canList: (File) -> Boolean = { it.listFiles() != null },
    ): Set<String> {
        val gone = roots(context).map { it.host }.filterNot(canList).map { it.path }
        if (gone.isEmpty()) return emptySet()
        val removed = SessionPrefs.removedAddedGames(context).toSet()
        val present = listed.filter { it.library == Library.ADDED }.mapNotNull { it.gameFiles?.name?.lowercase() }.toSet()
        return AddedExes.list(context).map { File(it.folder) }
            .filter { f -> f.path !in removed && gone.any { f.path == it || inside(f.path, it) } && f.name.lowercase() !in present }
            .mapNotNull { SessionPrefs.addedGameStoredAppId(context, it.path) }
            .map(com.droiddeck.launcher.stores.epic.EpicClient::gameId)
            .toSet()
    }

    private fun listedFolders(context: Context, removed: Set<String>): List<String> {
        val out = ArrayList<String>()
        val entries = entryFolders(context)
        GamesFolderMigration.run(context)
        val dirs = listOfNotNull(
            GameStorage.effective(context)?.let { File(it.path) },
            GameStorage.effective(context)?.let { File(it.path, "steamapps/common") },
        )
        for (dir in dirs.distinctBy { it.absolutePath }) {
            for (folder in dir.listFiles { f -> f.isDirectory }.orEmpty()) {
                if (folder.path in removed || isSteamLibraryFolder(folder.name)) continue
                if (folder.name == "Games" && StoreInstallRoot.roots(context).any { it.absolutePath == folder.absolutePath }) continue
                expand(folder, entries).filter { it.path !in removed }.forEach { out.add(canonical(it)) }
            }
        }
        AddedExes.list(context).filter { it.folder !in removed }.forEach { out.add(canonical(File(it.folder))) }
        StoreInstallRoot.gameFolders(context).forEach { out.add(canonical(it)) }
        libraryDepotInstalls(context).filter { it.path !in removed }.forEach { out.add(canonical(it)) }
        return out
    }

    internal fun steamInstallDirs(dir: File): Set<String> {
        val steamapps = dir.parentFile?.takeIf { dir.name == "common" && it.name == "steamapps" } ?: return emptySet()
        return steamapps.listFiles { f -> f.isFile && f.name.startsWith("appmanifest_") && f.name.endsWith(".acf") }
            .orEmpty()
            .mapNotNull { manifest ->
                runCatching { INSTALL_DIR.find(manifest.readText())?.groupValues?.get(1)?.trim()?.lowercase() }.getOrNull()
            }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    private val INSTALL_DIR = Regex("\"installdir\"\\s*\"([^\"]*)\"", RegexOption.IGNORE_CASE)

    private fun scanGame(context: Context, folder: File, out: MutableList<Game>, single: AddedExes.Entry? = null, reuse: Boolean = false) {
        run {
            val sidecar = StoreGameSidecar.read(folder)?.let { com.droiddeck.launcher.stores.StoreLaunch.adopt(folder, it) }
            if (sidecar?.store == Store.ROCKSTAR && sidecar.launcher != com.droiddeck.launcher.stores.StoreLaunch.LAUNCHER) return
            sidecar?.takeIf { it.id.isNotEmpty() }?.let { SessionPrefs.followStoreGame(context, "${it.store.id}:${it.id}", folder.path) { old -> !File(old).exists() } }
            if (sidecar?.isMac == true) { macGame(context, folder, sidecar)?.takeUnless { filesChanging(folder, sidecar) }?.let(out::add); return }
            val ranking = rank(folder, reuse)
            val candidates = ranking.exes
            val picked = SessionPrefs.addedGameExe(context, folder.path)
            val chosen = picked.takeIf { it.isNotEmpty() }?.let { File(it) }?.takeIf { it.isFile }
                ?: single?.takeIf { it.picked }?.let { File(it.exe) }?.takeIf { it.isFile }
            val found = chosen ?: sidecar?.exeFile(folder)?.takeIf { it.isFile } ?: candidates.firstOrNull() ?: return
            val storeLauncher = sidecar?.takeIf { chosen == null || canonical(chosen) == canonical(it.exeFile(folder)) || com.droiddeck.launcher.stores.StoreLaunch.runsPicked(folder, it, chosen) }
                ?.launcherFile(folder)?.takeIf { it.isFile && com.droiddeck.launcher.stores.StoreLaunch.refreshLauncher(context, folder, sidecar) }
            val launch = storeLauncher ?: found
            val foundGuest = guestPath(context, launch)
            if (foundGuest == null) { Log.w(TAG, "${folder.name}: the session cannot see ${launch.path}"); return }
            val autoName = sidecar?.title ?: identifiedName(folder, found) ?: folder.name
            val crc = CRC32().apply { update(("\"${foundGuest.replaceFirst(Regex("^$LIBRARY/"), "$LEGACY_LIBRARY/")}\"" + autoName).toByteArray()) }.value
            val appId = SessionPrefs.addedGameAppId(context, folder.path, crc or 0x80000000L)
            if (sidecar?.store == Store.ROCKSTAR) com.droiddeck.launcher.stores.rockstar.RockstarLaunch.applyDefaults(context, sidecar.id, appId)
            val config = accountConfig(SessionPrefs.activeSteamRoot(context))
            val record = config?.let { shortcutRecord(it, appId) }
            val rev = record?.optInt("rev", 0) ?: 0
            if (sidecar == null && record != null) adoptSteamEdits(context, folder, record)
            val name = SessionPrefs.addedGameName(context, folder.path).takeIf { sidecar == null && it.isNotEmpty() } ?: autoName
            val adopted = guestPath(context, folder)
                ?.let { steamTarget(folder, it, record, foundGuest, SessionPrefs.addedGameExeSeen(context, folder.path)) }
                ?.takeIf { SessionPrefs.adoptAddedGameExe(context, folder.path, picked, it.path, rev) }
            val adoptedThroughLauncher = adopted != null && storeLauncher != null &&
                sidecar?.takeIf { com.droiddeck.launcher.stores.StoreLaunch.runsPicked(folder, it, adopted) &&
                    com.droiddeck.launcher.stores.StoreLaunch.refreshLauncher(context, folder, it) } != null
            val exe = adopted ?: found
            val guestExe = if (adopted != null && !adoptedThroughLauncher) guestPath(context, adopted) ?: return else foundGuest
            val storeExe = sidecar?.exeFile(folder)
            val launched = adopted ?: chosen ?: storeExe?.takeIf { it.isFile }
            val storeOwnExe = launched != null && storeExe != null && canonical(launched) == canonical(storeExe)
            val sidecarDir = sidecar?.workdir?.takeIf { storeOwnExe }?.let { dir ->
                guestPath(context, if (dir.isEmpty()) folder else File(folder, dir))
            }
            val guestDir = SessionPrefs.addedGameStartIn(context, folder.path).takeIf { sidecar == null && it.isNotEmpty() }
                ?: sidecarDir
                ?: guestPath(context, (if (adopted != null) adopted else launch).parentFile ?: folder) ?: return
            if (adopted == null && SessionPrefs.addedGameAdopted(context, folder.path, "Exe") == null &&
                guestPath(context, folder)?.let { steamEditedTo(it, record, guestExe) } == true) {
                SessionPrefs.setAddedGameAdopted(context, folder.path, "Exe", exe.path)
            }
            val steamProgram = candidates.firstOrNull()?.let { canonical(it) == canonical(exe) } ?: true ||
                SessionPrefs.addedGameAdopted(context, folder.path, "Exe")?.let { canonical(File(it)) == canonical(exe) } == true
            val steamId = config?.takeIf { steamProgram }?.let { steamRoute(it, appId) }
            if (sidecar != null && filesChanging(folder, sidecar)) return
            out.add(Game(folder, name, exe, guestExe, guestDir, appId,
                steamId?.toLong() ?: ((appId shl 32) or 0x02000000L), candidates, steamId,
                source = sidecar?.store?.id ?: Library.ADDED, storeId = sidecar?.id,
                exeUncertain = sidecar == null && chosen == null && adopted == null && ranking.uncertain,
                launchOptions = when {
                    sidecar == null -> SessionPrefs.addedGameLaunch(context, folder.path)
                    sidecar.store == Store.UBISOFT -> com.droiddeck.launcher.stores.ubisoft.UbisoftConnect.launchOptions(context)
                    sidecar.store == Store.EA -> SessionPrefs.addedGameLaunch(context, folder.path)
                    else -> ""
                },
                single = single != null, steamProgram = steamProgram,
                linux = sidecar?.extra?.get(com.droiddeck.launcher.stores.StoreGameSidecar.PLATFORM) == com.droiddeck.launcher.stores.StoreGameSidecar.LINUX))
        }
    }

    private fun filesChanging(folder: File, scanned: StoreGameSidecar): Boolean = when (StoreGameSidecar.read(folder)?.state) {
        StoreGameSidecar.STATE_UPDATING -> true
        StoreGameSidecar.STATE_INSTALLED -> false
        else -> scanned.isInstalled
    }

    /** A macOS build runs under Machlator only, so none of the searching and picking of Windows programs applies. */
    private fun macGame(context: Context, folder: File, sidecar: StoreGameSidecar): Game? {
        val exe = sidecar.exeFile(folder).takeIf { it.isFile } ?: return null
        val guestExe = guestPath(context, exe) ?: return null
        val guestDir = guestPath(context, sidecar.workdir?.takeIf { it.isNotEmpty() }?.let { File(folder, it) } ?: folder) ?: return null
        val crc = CRC32().apply { update(("\"$guestExe\"" + sidecar.title).toByteArray()) }.value
        val appId = SessionPrefs.addedGameAppId(context, folder.path, crc or 0x80000000L)
        return Game(folder, sidecar.title, exe, guestExe, guestDir, appId, (appId shl 32) or 0x02000000L, listOf(exe),
            source = sidecar.store.id, storeId = sidecar.id, launchOptions = sidecar.args.joinToString(" ", transform = ::shellQuote), mac = true)
    }

    private fun shellQuote(arg: String): String =
        if (arg.isNotEmpty() && arg.none { it.isWhitespace() || it in "\"'\\$`&|;<>()*?" }) arg else "'" + arg.replace("'", "'\\''") + "'"

    private class LoginUser(val id: String, val mostRecent: Boolean, val autoLogin: Boolean, val timestamp: Long)

    internal fun accountConfig(root: File): File? {
        val users = runCatching { File(root, "config/loginusers.vdf").readText() }.getOrDefault("")
        val recent = Regex(""""(\d{5,})"\s*\{([^}]*)\}""").findAll(users).map {
            val body = it.groupValues[2]
            LoginUser(it.groupValues[1], Regex(""""MostRecent"\s*"1"""").containsMatchIn(body), Regex(""""AutoLogin"\s*"1"""").containsMatchIn(body),
                Regex(""""timestamp"\s*"(\d+)"""").find(body)?.groupValues?.get(1)?.toLongOrNull() ?: 0L)
        }.filter { it.mostRecent || it.autoLogin || it.timestamp > 0 }.toList().asReversed()
            .maxWithOrNull(compareBy<LoginUser>({ it.mostRecent }, { it.autoLogin }, { it.timestamp }))
        val account = recent?.id?.toLongOrNull()?.let { (it - 76561197960265728L).toString() }
            ?: File(root, "userdata").list()?.filter { it.isNotEmpty() && it.all(Char::isDigit) && it != "0" }?.singleOrNull()
        return account?.let { File(root, "userdata/$it/config") }
    }

    private fun steamRoute(config: File, appId: Long): Int? = runCatching {
        JSONObject(File(config, ".droiddeck-routes.json").readText()).optInt(appId.toString()).takeIf { it > 0 }
    }.getOrNull()

    fun inSteam(context: Context, appId: Long): Boolean =
        accountConfig(SessionPrefs.activeSteamRoot(context))?.let { shortcutRecord(it, appId) } != null

    private fun shortcutRecord(config: File, appId: Long): JSONObject? = runCatching {
        JSONObject(File(config, ".droiddeck-shortcuts.json").readText()).optJSONObject("games")?.optJSONObject(appId.toString())
    }.getOrNull()

    internal fun steamTarget(folder: File, folderGuest: String, record: JSONObject?, guestExe: String, seen: Int): File? {
        if (record == null || record.optInt("rev", 0) == seen) return null
        val asked = unquote(record.optJSONObject("app")?.optString("Exe"))
        val steam = unquote(record.optJSONObject("steam")?.optString("Exe"))
        if (asked != guestExe || steam.isEmpty() || steam == asked || !steam.startsWith("$folderGuest/")) return null
        val file = File(folder, steam.removePrefix("$folderGuest/"))
        val inside = runCatching { file.canonicalPath.startsWith(folder.canonicalPath + File.separator) }.getOrDefault(false)
        return file.takeIf { inside && it.isFile }
    }

    internal fun steamEditedTo(folderGuest: String, record: JSONObject?, guestExe: String): Boolean {
        val steam = unquote(record?.optJSONObject("steam")?.optString("Exe"))
        return steam == guestExe && steam != unquote(record?.optJSONObject("app")?.optString("Exe")) && steam.startsWith("$folderGuest/")
    }

    private fun unquote(value: String?): String = value.orEmpty().trim().trim('"')

    internal fun adoptSteamEdits(context: Context, folder: File, record: JSONObject) {
        val app = record.optJSONObject("app") ?: return
        val steam = record.optJSONObject("steam") ?: return
        fun adopt(field: String, value: String, apply: (String) -> Unit) {
            if (SessionPrefs.addedGameAdopted(context, folder.path, field) == value) return
            SessionPrefs.setAddedGameAdopted(context, folder.path, field, value)
            apply(value)
        }
        if (steam.has("AppName") && app.has("AppName")) {
            val s = steam.optString("AppName"); val a = app.optString("AppName")
            if (s.isNotEmpty() && s != a) adopt("AppName", s) { SessionPrefs.setAddedGameName(context, folder.path, it) }
        }
        if (steam.has("LaunchOptions") && app.has("LaunchOptions")) {
            val s = steam.optString("LaunchOptions"); val a = app.optString("LaunchOptions")
            if (s != a) adopt("LaunchOptions", s) { SessionPrefs.setAddedGameLaunch(context, folder.path, it) }
        }
        if (steam.has("StartDir") && app.has("StartDir")) {
            val s = unquote(steam.optString("StartDir")); val a = unquote(app.optString("StartDir"))
            val exeDir = unquote(steam.optString("Exe")).substringBeforeLast('/', "")
            if (s.isNotEmpty() && s != a) adopt("StartDir", s) { SessionPrefs.setAddedGameStartIn(context, folder.path, if (it == exeDir) "" else it) }
        }
    }

    class Listed(val appId: Long, val name: String, val launchOptions: String)

    fun listingFile(context: Context): File = File(context.filesDir, "session/added-games.json")

    fun listed(context: Context): List<Listed>? = runCatching {
        val file = listingFile(context)
        if (!file.isFile) return null
        val entries = org.json.JSONArray(file.readText())
        (0 until entries.length()).mapNotNull { i ->
            entries.optJSONObject(i)?.takeIf { it.has("appid") }?.let { Listed(it.optLong("appid") and 0xFFFFFFFFL, it.optString("name"), it.optString("launch")) }
        }
    }.getOrNull()

    fun writeListing(context: Context, games: List<Game>,
        extra: List<JSONObject> = listOfNotNull(com.droiddeck.launcher.stores.epic.EpicClient.steamListing(context))): File {
        val file = listingFile(context).apply { parentFile?.mkdirs() }
        val json = StringBuilder("[")
        games.forEachIndexed { i, g ->
            if (i > 0) json.append(',')
            json.append("{\"name\":").append(quote(g.name)).append(",\"exe\":").append(quote(g.guestExe))
                .append(",\"folder\":").append(quote(guestPath(context, g.folder) ?: g.guestDir))
                .append(",\"dir\":").append(quote(g.guestDir)).append(",\"appid\":").append(g.appId)
                .append(",\"seen\":").append(SessionPrefs.addedGameExeSeen(context, g.folder.path))
            if (g.launchOptions.isNotEmpty()) json.append(",\"launch\":").append(quote(g.launchOptions))
            if (g.source != Library.ADDED) json.append(",\"store\":").append(quote(g.source))
            if (g.linux) json.append(",\"linux\":true")
            if (g.mac) json.append(",\"mac\":true")
            if (!g.steamProgram) json.append(",\"route\":false")
            val art = AddedGameArt.resolve(context, g)
            val pieces = listOf("p" to art.portrait, "header" to art.header, "hero" to art.hero, "logo" to art.logo, "icon" to art.icon)
                .mapNotNull { (k, f) -> f?.let { file -> artGuestPath(context, file)?.let { k to it } } }
            if (pieces.isNotEmpty()) json.append(",\"art\":{").append(pieces.joinToString(",") { (k, v) -> quote(k) + ":" + quote(v) }).append('}')
            json.append('}')
        }
        extra.forEachIndexed { i, entry ->
            if (games.isNotEmpty() || i > 0) json.append(',')
            json.append(entry.toString())
        }
        val text = json.append(']').toString()
        synchronized(listing) {
            val partial = File(file.parentFile, file.name + ".part")
            try {
                partial.writeText(text)
                java.nio.file.Files.move(partial.toPath(), file.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            } catch (e: java.io.IOException) {
                Log.w(TAG, "games: listing not replaced: ${e.message}")
                partial.delete()
                if (!file.isFile) file.writeText(text)
            }
        }
        return file
    }

    private val listing = Any()

    private fun artGuestPath(context: Context, file: File): String? {
        val files = context.filesDir.absolutePath
        if (file.absolutePath.startsWith("$files/")) return file.absolutePath
        return guestPath(context, file)
    }

    private fun quote(s: String): String = JSONObject.quote(s)
}
