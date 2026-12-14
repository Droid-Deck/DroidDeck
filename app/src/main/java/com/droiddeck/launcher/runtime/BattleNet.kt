package com.droiddeck.launcher.runtime

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import com.droiddeck.launcher.session.ComponentsManager
import com.droiddeck.launcher.session.GameEnvironmentStore
import java.io.File

object BattleNet {
    private const val TAG = "BattleNet"

    const val APP_ID = 2596113170L

    const val PROGRAM = "/usr/local/bin/droiddeck-battlenet"

    class Title(val uid: String, val name: String, val code: String, val steam: Int? = null, val shop: String? = null, val product: String? = null, val flavor: String? = null)

    internal val TITLES = listOf(
        Title("wow", "World of Warcraft", "WoW", shop = "world-of-warcraft-midnight", product = "wow", flavor = "_retail_"),
        Title("wow_classic", "World of Warcraft Classic", "WoWC", shop = "world-of-warcraft-burning-crusade-classic-anniversary-edition-upgrades", product = "wow_classic", flavor = "_classic_"),
        Title("wow_classic_era", "World of Warcraft Classic", "WoWC", product = "wow_classic_era", flavor = "_classic_era_"),
        Title("wow_classic_anniversary", "World of Warcraft Classic", "WoWC", product = "wow_anniversary", flavor = "_anniversary_"),
        Title("wow_forever", "World of Warcraft: Forever", "WoWF", shop = "world-of-warcraft-forever", product = "wowf", flavor = "_forever_"),
        Title("diablo3", "Diablo III", "D3", shop = "diablo-iii", product = "d3"),
        Title("s2", "StarCraft II", "S2", shop = "starcraft-ii", product = "s2"),
        Title("s1", "StarCraft", "S1", shop = "starcraft-remastered", product = "s1"),
        Title("hs_beta", "Hearthstone", "WTCG", shop = "hearthstone", product = "hsb"),
        Title("heroes", "Heroes of the Storm", "Hero", shop = "heroes-of-the-storm", product = "hero"),
        Title("prometheus", "Overwatch 2", "Pro", 2357570, shop = "overwatch", product = "pro"),
        Title("w3", "Warcraft III: Reforged", "W3", shop = "warcraft-3-reforged", product = "w3"),
        Title("viper", "Call of Duty: Black Ops 4", "VIPR", shop = "call-of-duty-black-ops-4", product = "viper"),
        Title("odin", "Call of Duty: Modern Warfare", "ODIN", 2000950, shop = "call-of-duty-modern-warfare", product = "odin"),
        Title("lazarus", "Call of Duty: Modern Warfare 2 Campaign Remastered", "LAZR", shop = "call-of-duty-modern-warfare-2-campaign-remastered", product = "lazr"),
        Title("zeus", "Call of Duty: Black Ops Cold War", "ZEUS", shop = "call-of-duty-black-ops-cold-war", product = "zeus"),
        Title("fore", "Call of Duty: Vanguard", "FORE", shop = "call-of-duty-vanguard", product = "fore"),
        Title("auks", "Call of Duty: Modern Warfare II", "AUKS", shop = "call-of-duty-modern-warfare-ii", product = "auks"),
        Title("pinta", "Call of Duty: Modern Warfare III", "PNTA", 2519060, shop = "call-of-duty-modern-warfare-iii", product = "pinta"),
        Title("wlby", "Crash Bandicoot 4: It's About Time", "WLBY", 1378990, shop = "crash-bandicoot-4", product = "wlby"),
        Title("osi", "Diablo II: Resurrected", "OSI", product = "osi"),
        Title("rtro", "Blizzard Arcade Collection", "RTRO", shop = "blizzard-arcade-collection", product = "rtro"),
        Title("anbs", "Diablo Immortal", "ANBS", shop = "diablo-immortal", product = "anbs"),
        Title("fenris", "Diablo IV", "Fen", 2344520, shop = "diablo-iv", product = "fenris"),
        Title("fen", "Diablo IV", "Fen", 2344520, shop = "diablo-iv", product = "fenris"),
        Title("d1", "Diablo", "D1", shop = "diablo", product = "drtl"),
        Title("w1", "Warcraft: Orcs & Humans", "W1", shop = "warcraft-orcs-and-humans", product = "war1"),
        Title("w2", "Warcraft II: Battle.net Edition", "W2", shop = "warcraft-2-battle-net-edition", product = "w2bn"),
        Title("w1r", "Warcraft: Remastered", "W1R", shop = "warcraft-1-remastered", product = "w1r"),
        Title("w2r", "Warcraft II: Remastered", "W2R", shop = "warcraft-2-remastered", product = "w2r"),
        Title("gryphon", "Warcraft Rumble", "GRY", shop = "warcraft-rumble", product = "gryphon"),
        Title("aris", "Doom: The Dark Ages", "ARIS", 3017860, shop = "doom-the-dark-ages", product = "aris"),
        Title("scorpio", "Sea of Thieves", "SCOR", 1172620, shop = "sea-of-thieves", product = "scor"),
        Title("arkansas", "The Outer Worlds 2", "ARK", 1449110, shop = "the-outer-worlds-2", product = "ark"),
        Title("libra", "Tony Hawk's Pro Skater 3 + 4", "LBRA", 2545710, product = "lbra"),
        Title("aqua", "Avowed", "AQUA", 2457220, shop = "avowed", product = "aqua"),
    )

    // d3cn is not a store card of its own any more; it resolves to the Diablo III title through CN_UIDS.
    val STORE: List<Title> get() = TITLES.distinctBy { it.code }.filter { it.code != "WoWC" }

    /**
     * Blizzard's China client installs some products under a CN uid; they are the same games and keep their store
     * identity. Only the launch code and the product served by the China repository can differ.
     */
    private class Cnv(val uid: String, val code: String? = null, val product: String? = null)

    private val CN_UIDS = mapOf(
        "s2_cn" to Cnv("s2", product = "s2c"),
        "osic" to Cnv("osi", product = "osic"),
        "anbs_cn" to Cnv("anbs"),
        "d3cn" to Cnv("diablo3", "D3CN", "d3cn"),
    )

    private fun cn(alias: Cnv): Title? = TITLES.firstOrNull { it.uid == alias.uid }?.let { title ->
        if (alias.code == null && alias.product == null) title
        else Title(title.uid, title.name, alias.code ?: title.code, title.steam, title.shop, alias.product ?: title.product, title.flavor)
    }

    fun notInstalled(title: Title, installedIds: Collection<String?>) =
        installedIds.mapNotNull { id -> id?.let(::title)?.code }.none { it == title.code }

    private const val COVER_RETRY_MS = 24 * 3600_000L

    internal fun artTitle(title: Title) = TITLES.firstOrNull { it.code == title.code } ?: title

    private fun coverDir(context: Context, title: Title) =
        File(context.filesDir, "battlenet-art/${artTitle(title).uid}")

    fun cover(context: Context, title: Title): File? = art(context, title).cover

    private val coverLock = Any()

    fun fetchCovers(context: Context, titles: List<Title> = TITLES.distinctBy { it.code }): Boolean = synchronized(coverLock) {
        val art = com.droiddeck.launcher.frontend.AddedGameArt
        val key = com.droiddeck.launcher.frontend.SteamGridDb.key(context)
        var got = false
        for (title in titles) {
            val dir = coverDir(context, title)
            val tried = File(dir, ".tried-2")
            val wide = File(dir, BLIZZARD)
            val done = File(dir, "p.jpg").isFile && (title.shop == null || wide.isFile)
            if (done || System.currentTimeMillis() - tried.lastModified() < COVER_RETRY_MS) continue
            dir.mkdirs()
            if (title.steam != null && runCatching { art.download(title.steam.toString(), dir) }.getOrDefault(false)) got = true
            if (title.shop != null && !wide.isFile) {
                val cover = File(dir, BLIZZARD_COVER).takeUnless { File(dir, "p.jpg").isFile }
                if (runCatching { com.droiddeck.launcher.stores.battlenet.BlizzardArt.fetch(title.code, title.shop, wide, cover) }
                        .onFailure { Log.w(TAG, "Blizzard art for ${title.uid}: ${it.javaClass.simpleName}") }.getOrDefault(false)) {
                    got = true
                    File(dir, OLD_BLIZZARD).delete()
                    File(dir, OLD_BLIZZARD_COVER).delete()
                }
            }
            if (!File(dir, "p.jpg").isFile && !File(dir, BLIZZARD_COVER).isFile && key.isNotEmpty()) {
                val id = runCatching { com.droiddeck.launcher.frontend.SteamGridDb.exactGameId(key, title.steam, title.name) }.getOrNull()
                if (id != null && runCatching { com.droiddeck.launcher.frontend.SteamGridDb.download(key, id, dir) }.getOrDefault(false)) got = true
            }
            runCatching { tried.writeText("") ; tried.setLastModified(System.currentTimeMillis()) }
        }
        got
    }

    private val LOCALES = setOf(
        "enus", "engb", "dede", "eses", "esmx", "frfr", "itit", "kokr", "plpl", "ptbr", "ptpt", "ruru", "zhcn", "zhtw", "jajp", "thth", "trtr", "arsa",
    )

    private val NOT_GAMES = setOf("agent", "bna", "battle.net")

    class Game(val uid: String, val name: String, val code: String, val folder: File, val installUid: String = uid) {
        val title: Title get() = title(uid) ?: Title(uid, name, code)
    }

    class Art(val cover: File?, val header: File?)

    private const val BLIZZARD = "blizzard-2.jpg"
    private const val BLIZZARD_COVER = "p-blizzard-2.jpg"
    private const val OLD_BLIZZARD = "blizzard.jpg"
    private const val OLD_BLIZZARD_COVER = "p-blizzard.jpg"

    fun art(context: Context, title: Title): Art {
        val dir = coverDir(context, title)
        fun first(vararg names: String) = names.map { File(dir, it) }.firstOrNull { it.isFile }
        return Art(first("p.jpg", BLIZZARD_COVER, OLD_BLIZZARD_COVER), first(BLIZZARD, OLD_BLIZZARD, "header.jpg"))
    }

    fun prefix(context: Context) = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/steamapps/compatdata/$APP_ID")

    fun client(context: Context) = File(prefix(context), "pfx/drive_c/Program Files (x86)/Battle.net/Battle.net.exe")

    fun installed(context: Context) = File(prefix(context), "pfx/drive_c/Program Files (x86)/Battle.net/Battle.net Launcher.exe").isFile

    fun profile(context: Context): Pair<String, String>? =
        (APP_ID.toString() to context.getString(com.droiddeck.launcher.R.string.bnet_name)).takeIf { installed(context) }

    fun icon(context: Context): File? {
        val out = File(context.filesDir, "battlenet-art/launcher/icon.png")
        if (out.isFile) return out
        val exe = client(context).takeIf { it.isFile } ?: return null
        val bitmap = runCatching { com.droiddeck.launcher.files.PeIconExtractor.extract(exe) }.getOrNull() ?: return null
        return runCatching {
            out.parentFile?.mkdirs()
            val tmp = File(out.path + ".tmp")
            tmp.outputStream().use { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
            check(tmp.renameTo(out))
            out
        }.getOrNull()
    }

    fun launcherEntry(installed: Boolean, art: File? = null): com.droiddeck.launcher.frontend.Library.SteamGame? =
        if (!installed) null
        else com.droiddeck.launcher.frontend.Library.SteamGame(
            appId = APP_ID.toInt(), name = com.droiddeck.launcher.stores.Store.BATTLENET.label, art = art,
            library = com.droiddeck.launcher.frontend.Library.BATTLENET_LAUNCHER, gameId = APP_ID,
            source = com.droiddeck.launcher.stores.Store.BATTLENET.id,
        )

    internal fun title(uid: String): Title? {
        val id = uid.lowercase()
        TITLES.firstOrNull { it.uid == id }?.let { return it }
        CN_UIDS[id]?.let { return cn(it) }
        val base = id.substringBeforeLast('_', "")
        if (base.isEmpty() || id.substringAfterLast('_') !in LOCALES) return null
        return TITLES.firstOrNull { it.uid == base } ?: CN_UIDS[base]?.let { cn(it) }
    }

    internal fun titleForProduct(product: String): Title? {
        val code = product.trim()
        if (code.isEmpty()) return null
        return TITLES.firstOrNull { it.product.equals(code, ignoreCase = true) } ?: TITLES.firstOrNull { it.code.equals(code, ignoreCase = true) }
    }

    fun games(context: Context): List<Game> {
        val pfx = File(prefix(context), "pfx")
        val agent = runCatching { productDbInstalls(File(pfx, "drive_c/ProgramData/Battle.net/Agent/product.db").readBytes()) }.getOrNull()
        val entries = installs(
            runCatching { File(pfx, "system.reg").useLines { uninstallEntries(it) } }.getOrDefault(emptyList()),
            agent?.map { it.uid to it.path },
        )
        val products = agent.orEmpty().filter { it.product.isNotEmpty() }.associate { it.uid.lowercase() to it.product }
        val listed = LinkedHashMap<String, Triple<Title, String, File>>()
        for ((uid, path) in entries) {
            val title = title(uid) ?: products[uid.lowercase()]?.let(::titleForProduct)
            if (title == null) {
                if (uid.lowercase() !in NOT_GAMES) Log.i(TAG, "not listed: $uid (no launch code known)")
                continue
            }
            if (title.code in listed) continue
            val folder = hostFolder(context, path)?.takeIf { it.isDirectory } ?: continue
            listed[title.code] = Triple(title, uid, folder)
        }
        val saved = listed.mapValues { (code, _) -> com.droiddeck.launcher.session.SessionPrefs.battleNetFolder(context, code) }
        val folders = ownFolders(listed.mapValues { it.value.first to it.value.third }, saved)
        return listed.map { (code, found) ->
            val folder = folders.getValue(code)
            if (saved[code] != folder.path) com.droiddeck.launcher.session.SessionPrefs.setBattleNetFolder(context, code, folder.path)
            Game(found.first.uid, found.first.name, code, folder, found.second)
        }
    }

    /**
     * The launch code of the copy installed in [folder]. The store card's code is not enough:
     * a China client installs Diablo III under `D3CN` while the store title is `D3`.
     */
    fun launchCode(context: Context, uid: String, folder: File?): String? {
        if (folder == null) return runCatching { games(context) }.getOrNull()?.let { launchCode(it, uid, null) }
        if (!folder.isDirectory) return null
        return runCatching { installedRegistrationAt(context, uid, folder) }.getOrNull()?.second?.code
    }

    /**
     * Two uids name the same store title: the China aliases fold into the store uid, and fen/fenris
     * share one product under uids of their own.
     */
    internal fun sameTitle(left: String, right: String): Boolean {
        val a = title(left)
        val b = title(right)
        if (a == null || b == null) return left.equals(right, ignoreCase = true)
        return a.uid == b.uid || (a.code == b.code && a.product != null && a.product == b.product)
    }

    /** False when a registration source exists but cannot be read: "no game here" is not a fact then. */
    internal fun registrationsReadable(context: Context): Boolean {
        val pfx = File(prefix(context), "pfx")
        val agent = File(pfx, "drive_c/ProgramData/Battle.net/Agent/product.db")
        val registry = File(pfx, "system.reg")
        if (agent.exists() && runCatching { productDbRegistrations(agent.readBytes()) }.getOrNull() == null) return false
        if (registry.isFile && runCatching { registry.useLines { uninstallEntries(it) } }.isFailure) return false
        return true
    }

    internal fun launchCode(games: List<Game>, uid: String, folder: File?): String? {
        val canonical = title(uid)?.uid ?: uid
        val same = games.filter { it.uid == canonical }
        if (folder != null) return same.firstOrNull { it.folder.absolutePath == folder.absolutePath }?.code
        return same.singleOrNull()?.code ?: title(uid)?.code
    }

    internal fun installedRegistrationAt(context: Context, id: String, folder: File): Pair<String, Title>? {
        if (!folder.isDirectory) return null
        val pfx = File(prefix(context), "pfx")
        val agentFile = File(pfx, "drive_c/ProgramData/Battle.net/Agent/product.db")
        val registryFile = File(pfx, "system.reg")
        val bytes = if (agentFile.exists()) agentFile.readBytes() else null
        val registrations = if (bytes != null) productDbRegistrations(bytes) ?: return null else emptyList()
        val agent = bytes?.let(::productDbInstalls).orEmpty()
        val registry = if (registryFile.exists()) registryFile.useLines { uninstallEntries(it) } else emptyList()
        // Agent rows take precedence for a UID, including unfinished installs.
        // Registry-only titles remain valid when Agent has no corresponding row.
        val registeredUids = registrations.map { it.uid.lowercase() }.toSet()
        val candidates = agent + registry.filter { (uid, _) ->
            uid.lowercase() !in registeredUids
        }.map { AgentInstall(it.first, it.second, "") }
        return candidates.firstNotNullOfOrNull { row ->
            val found = title(row.uid) ?: titleForProduct(row.product) ?: return@firstNotNullOfOrNull null
            if (!sameTitle(found.uid, id)) return@firstNotNullOfOrNull null
            val registered = hostFolder(context, row.path) ?: return@firstNotNullOfOrNull null
            if (registered.absolutePath != folder.absolutePath &&
                (found.flavor != folder.name || registered.absolutePath != folder.parentFile?.absolutePath)
            ) return@firstNotNullOfOrNull null
            row.uid to found
        }
    }

    /** A registration for any title in this tree makes recursive deletion unsafe. */
    internal fun folderHasRegistrations(context: Context, folder: File): Boolean? = runCatching {
        val pfx = File(prefix(context), "pfx")
        val agentFile = File(pfx, "drive_c/ProgramData/Battle.net/Agent/product.db")
        val registryFile = File(pfx, "system.reg")
        val agent = if (agentFile.exists()) productDbRegistrations(agentFile.readBytes()) ?: return null else emptyList()
        val registry = if (registryFile.exists()) registryFile.useLines { uninstallEntries(it) } else emptyList()
        val target = folder.canonicalFile.toPath()
        (agent.map { it.path } + registry.map { it.second }).any { path ->
            val registered = hostFolder(context, path)?.canonicalFile?.toPath() ?: return null
            registered.startsWith(target)
        }
    }.getOrNull()

    internal fun registrationsAt(context: Context, id: String, folder: File): List<String>? {
        val pfx = File(prefix(context), "pfx")
        val agentFile = File(pfx, "drive_c/ProgramData/Battle.net/Agent/product.db")
        val registryFile = File(pfx, "system.reg")
        val agent = if (!agentFile.exists()) emptyList()
        else runCatching { productDbRegistrations(agentFile.readBytes()) }.getOrNull() ?: return null
        val registry = if (!registryFile.exists()) emptyList()
        else runCatching { registryFile.useLines { uninstallEntries(it) } }.getOrNull() ?: return null
        val products = agent.filter { it.product.isNotEmpty() }.associate { it.uid.lowercase() to it.product }
        val requested = title(id)
        val flavor = requested?.flavor
        val folders = buildSet {
            add(folder.absolutePath)
            if (flavor != null && folder.name == flavor) folder.parentFile?.let { add(it.absolutePath) }
        }
        if (agent.any { it.uid.isEmpty() && hostFolder(context, it.path)?.absolutePath in folders }) return null
        val agentFolders = agent.filter { it.uid.isNotEmpty() }.groupBy { it.uid.lowercase() }.mapValues { (_, rows) ->
            rows.mapNotNull { hostFolder(context, it.path)?.absolutePath }.toSet()
        }
        val registryRows = registry.filter { (uid, _) ->
            val recorded = agentFolders[uid.lowercase()] ?: return@filter true
            recorded.any { it in folders }
        }
        return (registryRows + agent.map { it.uid to it.path }).mapNotNull { (uid, path) ->
            val title = title(uid) ?: products[uid.lowercase()]?.let(::titleForProduct)
            if (title == null || !sameTitle(title.uid, id)) return@mapNotNull null
            // A registration of this title whose path cannot be resolved yet may point here later: not "absent".
            val host = hostFolder(context, path) ?: return null
            if (host.absolutePath in folders) uid else null
        }.distinct()
    }

    internal fun ownFolders(games: Map<String, Pair<Title, File>>, saved: Map<String, String?>): Map<String, File> {
        val out = HashMap<String, File>()
        val taken = HashSet<File>()
        fun options(title: Title, folder: File) = listOfNotNull(folder, title.flavor?.let { File(folder, it) }?.takeIf { it.isDirectory })
        for ((code, game) in games) {
            val want = saved[code]?.let { runCatching { File(it).canonicalFile }.getOrNull() } ?: continue
            val keep = options(game.first, game.second).firstOrNull { runCatching { it.canonicalFile }.getOrNull() == want }?.takeIf { it !in taken } ?: continue
            out[code] = keep
            taken.add(keep)
        }
        for ((code, game) in games) {
            if (code in out) continue
            val pick = options(game.first, game.second).firstOrNull { it !in taken } ?: game.second
            out[code] = pick
            taken.add(pick)
        }
        return games.keys.associateWith { out.getValue(it) }
    }

    internal fun installs(registry: List<Pair<String, String>>, agent: List<Pair<String, String>>?): List<Pair<String, String>> {
        if (agent == null) return registry
        val tracked = agent.map { it.first.lowercase() }.toSet()
        return registry.filter { it.first.lowercase() in tracked } + agent
    }

    internal fun hostFolder(context: Context, path: String): File? {
        val drive = Regex("""^([A-Za-z]):[\\/](.*)$""").matchEntire(path.trim()) ?: return null
        val relative = drive.groupValues[2].replace('\\', '/').trim('/')
        if (relative.isEmpty() || relative.split('/').any { it == ".." }) return null
        val letter = drive.groupValues[1].lowercase()
        if (letter == "c") return File(prefix(context), "pfx/drive_c/$relative")
        val link = File(prefix(context), "pfx/dosdevices/$letter:").toPath()
        val mapped = runCatching { java.nio.file.Files.readSymbolicLink(link).toString() }.getOrNull()
        val target = when {
            mapped == null -> if (letter == "z") "/" else return null
            mapped.startsWith("/") -> mapped
            else -> {
                val rootfs = LinuxRuntime.rootDir(context).toPath().toAbsolutePath().normalize()
                val resolved = link.toAbsolutePath().parent.resolve(mapped).normalize()
                if (!resolved.startsWith(rootfs)) return null
                "/" + rootfs.relativize(resolved).joinToString("/")
            }
        }.trimEnd('/')
        if (mapped?.startsWith("/") == true) {
            val rootfs = LinuxRuntime.rootDir(context)
            runCatching {
                val home = rootfs.canonicalFile.toPath()
                val host = File("$target/$relative").canonicalFile.toPath()
                if (host.startsWith(home)) File(rootfs, home.relativize(host).toString()) else null
            }.getOrNull()?.let { return it }
        }
        return com.droiddeck.launcher.frontend.AddedGames.hostPath(context, "$target/$relative")
    }

    private val KEY = Regex("""^\[(.+)\](?:\s+\d+)?\s*$""")
    private val UNINSTALL = Regex("""(?i)\\CurrentVersion\\Uninstall\\[^\\]+$""")
    private val VALUE = Regex("""^"((?:[^"\\]|\\.)*)"=(?:str\(\d+\):)?"((?:[^"\\]|\\.)*)"\s*$""")
    private val UID = Regex("""--uid=([A-Za-z0-9_.-]+)""")

    internal fun uninstallEntries(lines: Sequence<String>): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        var inside = false
        var uid: String? = null
        var location: String? = null
        fun flush() {
            val u = uid
            val l = location
            if (u != null && l != null) out.add(u to l)
            uid = null
            location = null
        }
        for (line in lines) {
            if (line.startsWith("[")) {
                flush()
                inside = KEY.matchEntire(line)?.groupValues?.get(1)?.let { UNINSTALL.containsMatchIn(unescape(it)) } == true
                continue
            }
            if (!inside) continue
            val value = VALUE.matchEntire(line) ?: continue
            val text = unescape(value.groupValues[2])
            when (unescape(value.groupValues[1]).lowercase()) {
                "uninstallstring" -> if (text.contains("battle.net", ignoreCase = true)) uid = UID.find(text)?.groupValues?.get(1)
                "installlocation" -> location = text
            }
        }
        flush()
        return out
    }

    private fun unescape(s: String): String {
        val out = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i++]
            if (c != '\\' || i >= s.length) { out.append(c); continue }
            when (val e = s[i++]) {
                'n' -> out.append('\n')
                'r' -> out.append('\r')
                't' -> out.append('\t')
                '0' -> out.append('\u0000')
                'x' -> {
                    var end = i
                    while (end < s.length && end - i < 4 && s[end].lowercaseChar() in "0123456789abcdef") end++
                    if (end > i) { out.append(s.substring(i, end).toInt(16).toChar()); i = end } else out.append('x')
                }
                else -> out.append(e)
            }
        }
        return out.toString()
    }

    internal class AgentInstall(val uid: String, val path: String, val product: String)

    internal fun productDbEntries(bytes: ByteArray): List<Pair<String, String>>? = productDbInstalls(bytes)?.map { it.uid to it.path }

    /**
     * Every registration, including the one an unfinished install or update leaves behind:
     * `productDbInstalls()` drops entries whose installed flag is 0, which is the state a
     * cancelled download is in while its folder already holds data.
     */
    internal fun productDbRegistrations(bytes: ByteArray): List<AgentInstall>? {
        val installs = runCatching { fields(bytes, 0, bytes.size) }.getOrNull()?.filter { it.first == 1 } ?: return null
        return installs.mapNotNull { (_, start, end) ->
            runCatching {
                val install = fields(bytes, start, end)
                val uid = install.firstOrNull { it.first == 1 }?.let { String(bytes, it.second, it.third - it.second) }
                val product = install.firstOrNull { it.first == 2 }?.let { String(bytes, it.second, it.third - it.second) }.orEmpty()
                val path = install.firstOrNull { it.first == 3 }?.let { s -> fields(bytes, s.second, s.third).firstOrNull { it.first == 1 } }
                    ?.let { String(bytes, it.second, it.third - it.second) }
                if (path.isNullOrEmpty()) null else AgentInstall(uid.orEmpty(), path, product)
            }.getOrElse { return null }
        }
    }

    internal fun productDbInstalls(bytes: ByteArray): List<AgentInstall>? {
        val installs = runCatching { fields(bytes, 0, bytes.size) }.getOrNull()?.filter { it.first == 1 }?.takeIf { it.isNotEmpty() } ?: return null
        return installs.map { (_, start, end) ->
            runCatching {
                val install = fields(bytes, start, end)
                val uid = install.firstOrNull { it.first == 1 }?.let { String(bytes, it.second, it.third - it.second) }
                val product = install.firstOrNull { it.first == 2 }?.let { String(bytes, it.second, it.third - it.second) }.orEmpty()
                val path = install.firstOrNull { it.first == 3 }?.let { s -> fields(bytes, s.second, s.third).firstOrNull { it.first == 1 } }
                    ?.let { String(bytes, it.second, it.third - it.second) }
                val installed = install.firstOrNull { it.first == 4 }?.let { s -> fields(bytes, s.second, s.third).firstOrNull { it.first == 1 } }
                    ?.let { s -> varints(bytes, s.second, s.third)[1] }
                if (uid.isNullOrEmpty() || path.isNullOrEmpty() || installed == 0L) null else AgentInstall(uid, path, product)
            }.getOrElse { return null }
        }.filterNotNull()
    }

    private fun fields(bytes: ByteArray, from: Int, to: Int): List<Triple<Int, Int, Int>> = walk(bytes, from, to) { _, _ -> }

    private fun varints(bytes: ByteArray, from: Int, to: Int): Map<Int, Long> =
        HashMap<Int, Long>().also { found -> walk(bytes, from, to) { field, value -> found.putIfAbsent(field, value) } }

    private fun walk(bytes: ByteArray, from: Int, to: Int, varint: (Int, Long) -> Unit): List<Triple<Int, Int, Int>> {
        val out = ArrayList<Triple<Int, Int, Int>>()
        var i = from
        fun next(): Long {
            var value = 0L
            var shift = 0
            while (true) {
                require(i < to && shift < 64) { "truncated" }
                val b = bytes[i++].toInt() and 0xff
                value = value or ((b and 0x7f).toLong() shl shift)
                if (b < 0x80) return value
                shift += 7
            }
        }
        while (i < to) {
            val key = next()
            when ((key and 7).toInt()) {
                0 -> varint((key ushr 3).toInt(), next())
                1 -> { require(to - i >= 8) { "truncated" }; i += 8 }
                2 -> {
                    val n = next()
                    require(n in 0..(to - i).toLong()) { "truncated" }
                    out.add(Triple((key ushr 3).toInt(), i, i + n.toInt()))
                    i += n.toInt()
                }
                5 -> { require(to - i >= 4) { "truncated" }; i += 4 }
                else -> error("wire type ${key and 7}")
            }
        }
        return out
    }

    fun shortcut(context: Context, game: Game): com.droiddeck.launcher.frontend.AddedGames.Game? {
        val added = com.droiddeck.launcher.frontend.AddedGames
        val client = client(context)
        val guestExe = added.guestPath(context, client) ?: return null
        val guestDir = added.guestPath(context, client.parentFile ?: return null) ?: return null
        val guestPrefix = added.guestPath(context, prefix(context)) ?: return null
        val crc = java.util.zip.CRC32().apply { update("\"$guestExe\"${game.name}".toByteArray()) }.value
        val appId = com.droiddeck.launcher.session.SessionPrefs.addedGameAppId(context, game.folder.path, crc or 0x80000000L)
        val exe = added.candidates(game.folder, reuse = true).firstOrNull() ?: client
        return com.droiddeck.launcher.frontend.AddedGames.Game(
            game.folder, game.name, exe, guestExe, guestDir, appId, (appId shl 32) or 0x02000000L, listOf(exe),
            source = com.droiddeck.launcher.stores.Store.BATTLENET.id, storeId = game.uid,
            launchOptions = "STEAM_COMPAT_DATA_PATH=$guestPrefix %command% --exec=\"launch ${game.code}\"",
        )
    }

    fun remove(context: Context) {
        val root = LinuxRuntime.rootDir(context)
        com.droiddeck.launcher.core.FileUtils.delete(prefix(context))
        File(root, "usr/local/share/applications/droiddeck-battlenet.desktop").delete()
        com.droiddeck.launcher.core.FileUtils.delete(File(root, "root/.cache/droiddeck/battlenet"))
        ComponentsManager.clearGameComponents(context, APP_ID.toString())
        Log.i(TAG, "removed")
    }

    internal fun videoMemory(totalMb: Long): Int = (totalMb / 5 / 512 * 512).coerceIn(1536, 3584).toInt()

    internal fun videoMemoryOptions(megabytes: Int): String =
        "dxgi.maxDeviceMemory = $megabytes; dxgi.maxSharedMemory = $megabytes; d3d9.maxAvailableMemory = $megabytes"

    fun ensureVideoMemory(context: Context): Boolean {
        val memory = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(memory) ?: return false
        if (memory.totalMem <= 0) return false
        val options = videoMemoryOptions(videoMemory(memory.totalMem / (1024 * 1024)))
        val set = GameEnvironmentStore.setDefault(context, APP_ID.toString(), DXVK_CONFIG, options)
        if (set) Log.i(TAG, "DXVK_CONFIG for the Battle.net profile: $options")
        return set
    }

    private const val DXVK_CONFIG = "DXVK_CONFIG"

    fun ensureNoSteam(context: Context): Boolean {
        if (com.droiddeck.launcher.session.SessionPrefs.battleNetNoSteamSet(context)) return false
        GameEnvironmentStore.setGameNoSteam(context, APP_ID.toString(), true)
        com.droiddeck.launcher.session.SessionPrefs.setBattleNetNoSteamSet(context)
        Log.i(TAG, "Start without Steam for the Battle.net profile")
        return true
    }

    fun ensureDefaults(context: Context, program: String?) {
        if (program != PROGRAM && !installed(context)) return
        runCatching { ensureVideoMemory(context) }.onFailure { Log.w(TAG, "video memory cap for the Battle.net profile", it) }
        runCatching { ensureNoSteam(context) }.onFailure { Log.w(TAG, "Start without Steam for the Battle.net profile", it) }
    }
}
