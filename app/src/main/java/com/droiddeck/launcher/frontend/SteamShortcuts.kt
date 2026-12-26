package com.droiddeck.launcher.frontend

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.runtime.WindowsClient
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.stores.epic.EpicClient
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Reads the non-Steam shortcuts the user keeps in Steam. Steam owns them; nothing here writes `shortcuts.vdf`. */
object SteamShortcuts {
    private const val TAG = "SteamShortcuts"
    private const val APP_TAG = "droiddeck-app"
    private val IMAGES = listOf("png", "jpg", "jpeg", "webp")

    class Entry(
        val id: Long, val name: String, val exe: String, val startDir: String, val icon: String,
        val launchOptions: String, val lastPlayed: Long, val hidden: Boolean, val tags: Set<String>,
        val flatpak: String,
    ) {
        val windows: Boolean get() = windowsShaped(exe)
    }

    /** What the filter needs to know about everything DroidDeck already lists or owns. */
    class Known(
        val ids: Set<Long> = emptySet(),
        val addedExes: Set<Pair<String, String>> = emptySet(),
        val addedFolders: Set<String> = emptySet(),
    )

    /** A shortcut with its paths resolved on the host and in the guest. */
    class Resolved(
        val entry: Entry, val hostExe: File?, val hostDir: File?, val guestExe: String?, val guestDir: String?,
        val prefix: File? = null,
    ) {
        // droiddeck-proton-run treats an ID without the shortcut bit as a Steam app; Steam always sets it.
        val direct: Boolean get() = entry.windows && entry.id >= 0x80000000L && hostExe?.isFile == true &&
            hostDir?.isDirectory == true && guestExe != null && guestDir != null
    }

    fun gameId(id: Long): Long = ((id and 0xFFFFFFFFL) shl 32) or 0x02000000L

    fun unquote(value: String): String = value.trim().trim('"')

    fun windowsShaped(exe: String): Boolean {
        val e = unquote(exe).lowercase()
        return e.endsWith(".exe") || e.endsWith(".bat") || e.startsWith("c:\\") || e.startsWith("z:\\")
    }

    /** The listable entries, and the ID of every raw entry, which droiddeck-proton-run matches whether listable or not. */
    class Parsed(val entries: List<Entry>, val ids: List<Long>)

    fun parse(bytes: ByteArray): List<Entry> = parseAll(bytes).entries

    fun parseAll(bytes: ByteArray): Parsed = runCatching {
        val vdf = SteamAppInfo.readMap(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN), null, strict = true)
        val raw = (vdf.entries.firstOrNull { it.key.equals("shortcuts", true) }?.value as? Map<*, *>)
            ?.values?.filterIsInstance<Map<*, *>>().orEmpty()
        Parsed(raw.mapNotNull(::entryOf), raw.mapNotNull(::idOf))
    }.getOrElse { e -> Log.w(TAG, "shortcuts.vdf unreadable: ${e.message}"); Parsed(emptyList(), emptyList()) }

    private fun field(s: Map<*, *>, key: String) = s.entries.firstOrNull { (it.key as? String).equals(key, ignoreCase = true) }?.value

    private fun idOf(s: Map<*, *>): Long? = (field(s, "appid") as? String)?.toLongOrNull()?.and(0xFFFFFFFFL)

    private fun entryOf(s: Map<*, *>): Entry? {
        fun raw(key: String) = field(s, key)
        fun text(key: String) = (raw(key) as? String).orEmpty()
        val id = idOf(s) ?: return null
        val exe = unquote(text("Exe"))
        val name = text("AppName").trim().ifEmpty { exe.substringAfterLast('/').substringAfterLast('\\') }
        if (name.isEmpty()) return null
        return Entry(
            id = id, name = name, exe = exe, startDir = unquote(text("StartDir")), icon = text("icon").trim(),
            launchOptions = text("LaunchOptions"),
            lastPlayed = text("LastPlayTime").toLongOrNull()?.and(0xFFFFFFFFL) ?: 0L,
            hidden = text("IsHidden").let { it == "1" || it.equals("true", true) },
            tags = (raw("tags") as? Map<*, *>)?.values?.filterIsInstance<String>()?.toSet().orEmpty(),
            flatpak = text("FlatpakAppID"),
        )
    }

    fun filter(entries: List<Entry>, known: Known): List<Entry> {
        val seen = HashSet<Long>()
        return entries.filter { e ->
            eligible(e) &&
                e.id !in known.ids && e.exe != AndroidSteamApps.LAUNCHER &&
                ((guestOf(e.exe) ?: e.exe) to e.name) !in known.addedExes &&
                known.addedFolders.none { dir -> inside(guestStartDir(e) ?: e.startDir, dir) } &&
                seen.add(e.id)
        }
    }

    private fun eligible(e: Entry): Boolean = !e.hidden && APP_TAG !in e.tags

    /** The guest start folder; a shortcut without a StartDir starts in its exe's folder. */
    private fun guestStartDir(e: Entry): String? =
        if (e.startDir.isNotEmpty()) guestOf(e.startDir) else guestOf(e.exe)?.substringBeforeLast('/', "")?.takeIf { it.isNotEmpty() }

    private fun inside(path: String, folder: String): Boolean {
        if (path.isEmpty() || folder.isEmpty()) return false
        val p = path.trimEnd('/')
        val f = folder.trimEnd('/')
        return p == f || p.startsWith("$f/")
    }

    private fun routeIds(config: File): Set<Long> = runCatching {
        JSONObject(File(config, ".droiddeck-routes.json").readText()).keys().asSequence().mapNotNull { it.toLongOrNull() }.toSet()
    }.getOrDefault(emptySet())

    private fun read(context: Context, arch: String): Pair<File, Parsed>? {
        val config = AddedGames.accountConfig(SessionPrefs.steamRoot(context, arch)) ?: return null
        val file = File(config, "shortcuts.vdf").takeIf { it.isFile } ?: return null
        val bytes = runCatching { file.readBytes() }.getOrElse { e -> Log.w(TAG, "shortcuts.vdf unreadable: ${e.message}"); return null }
        return config to parseAll(bytes)
    }

    fun scan(
        context: Context, steam: List<Library.SteamGame>, added: List<AddedGames.Game>,
        arch: String = SessionPrefs.activeSteamClientArch(context),
    ): List<Library.SteamGame> {
        val (config, parsed) = read(context, arch) ?: return emptyList()
        val known = Known(
            ids = steam.map { it.appId.toLong() and 0xFFFFFFFFL }.toSet() + added.flatMap { listOfNotNull(it.appId and 0xFFFFFFFFL, it.steamAppId?.toLong()) } +
                routeIds(config) + EpicClient.shortcutAppId + WindowsClient.all.map { it.appId },
            addedExes = added.map { it.guestExe to it.name }.toSet(),
            addedFolders = added.mapNotNull { AddedGames.guestPath(context, it.folder) }.toSet(),
        )
        val shared = sharedIds(parsed.ids)
        return filter(parsed.entries, known).map { game(context, config, resolve(context, it, arch), it.id in shared) }
    }

    /** Rebuilds one shortcut's library entry, for example after its artwork changed. */
    fun reload(context: Context, game: Library.SteamGame, arch: String = SessionPrefs.activeSteamClientArch(context)): Library.SteamGame? {
        val id = game.appId.toLong() and 0xFFFFFFFFL
        val (config, parsed) = read(context, arch) ?: return null
        val found = parsed.entries.firstOrNull { it.id == id && eligible(it) } ?: return null
        return game(context, config, resolve(context, found, arch), id in sharedIds(parsed.ids))
    }

    /** Re-reads one shortcut so a launch never uses a cached exe or start folder. */
    fun entry(context: Context, game: Library.SteamGame, arch: String = SessionPrefs.activeSteamClientArch(context)): Resolved? {
        val id = game.appId.toLong() and 0xFFFFFFFFL
        val found = read(context, arch)?.second?.let { only(it, id) } ?: return null
        return resolve(context, found, arch)
    }

    // droiddeck-proton-run reads launch options from the first entry with the ID, so a shared ID is never started directly.
    private fun only(parsed: Parsed, id: Long): Entry? =
        parsed.entries.takeIf { parsed.ids.count { it == id } == 1 }?.singleOrNull { it.id == id }?.takeIf(::eligible)

    private fun sharedIds(ids: List<Long>): Set<Long> = ids.groupingBy { it }.eachCount().filterValues { it > 1 }.keys

    fun resolve(context: Context, e: Entry, arch: String = SessionPrefs.activeSteamClientArch(context)): Resolved {
        // droiddeck-proton-run, like Steam, keeps a shortcut's prefix under the client root only.
        val prefix = Library.protonPrefix(context, e.id, libraries = listOf(SessionPrefs.steamRoot(context, arch)))
        val exeGuest = guestOf(e.exe)
        val explicit = e.startDir.isNotEmpty()
        val dirGuest = guestStartDir(e)
        var hostExe = exeGuest?.let { AddedGames.hostPath(context, it) } ?: driveFile(prefix, e.exe)
        var hostDir = dirGuest?.let { AddedGames.hostPath(context, it) } ?: if (explicit) driveFile(prefix, e.startDir) else null
        if (hostDir == null && !explicit) hostDir = hostExe?.parentFile
        if (exeGuest == null && hostExe != null) hostExe = hostExe.takeIf { it.exists() }
        val guestExe = exeGuest ?: hostExe?.let { AddedGames.guestPath(context, it) }
        val guestDir = dirGuest ?: hostDir?.let { AddedGames.guestPath(context, it) }
        return Resolved(e, hostExe, hostDir, guestExe, guestDir, prefix)
    }

    /** A guest path for a Linux path or a `Z:\` path; null for other drives. */
    fun guestOf(path: String): String? {
        val p = unquote(path)
        return when {
            p.startsWith("/") -> p
            p.length > 2 && p[1] == ':' && p[0].equals('z', true) && (p[2] == '\\' || p[2] == '/') -> p.substring(2).replace('\\', '/')
            else -> null
        }
    }

    private fun driveFile(prefix: File?, path: String): File? {
        val p = unquote(path)
        if (prefix == null || p.length < 3 || p[1] != ':' || p[2] != '\\' && p[2] != '/') return null
        val rest = p.substring(3).replace('\\', '/')
        val drive = p[0].lowercaseChar()
        val root = if (drive == 'c') File(prefix, "drive_c") else File(prefix, "dosdevices/$drive:")
        return File(root, rest)
    }

    private fun game(context: Context, config: File, r: Resolved, shared: Boolean): Library.SteamGame {
        val e = r.entry
        val grid = File(config, "grid")
        fun art(suffix: String) = IMAGES.asSequence().map { File(grid, "${e.id}$suffix.$it") }.firstOrNull { it.isFile && it.length() > 0L }
        val iconFile = e.icon.takeIf { it.isNotEmpty() }?.let { icon ->
            guestOf(icon)?.let { AddedGames.hostPath(context, it) } ?: driveFile(r.prefix, icon)
        }?.takeIf { it.isFile && it.extension.lowercase() in IMAGES }
        val icon = art("_icon") ?: iconFile
        val portrait = art("p") ?: art("") ?: iconFile
        val id = e.id.toInt()
        return SteamGameArt.withOverrides(context, Library.SteamGame(
            id, e.name, portrait, Library.STEAM_SHORTCUT, gameId(e.id),
            hero = art("_hero"), lastPlayed = maxOf(e.lastPlayed, Library.recordedPlay(context, gameId(e.id))),
            gameFiles = r.hostDir?.takeIf { it.isDirectory }, protonPrefix = r.prefix,
            icon = icon, logo = art("_logo"), shortcutDirect = r.direct && !shared,
        ))
    }
}
