package com.droiddeck.launcher.runtime

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.core.FileUtils
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

// The list is Decomp Buddy's, Recomp Launcher's and Recompa's own catalogs, read as their apps publish them.
// DroidDeck keeps no catalog of its own: it caches each feed, revalidates it with its ETag, and merges them by
// GitHub repo, in that order of precedence.
object RecompCatalog {
    private const val TAG = "RecompCatalog"
    private const val MAX_AGE_MS = 6L * 60 * 60 * 1000

    class Feed(val id: String, val name: String, val url: String)

    val DECOMP_BUDDY = Feed("decomp-buddy", "Decomp Buddy", "https://tanookistudios.com/decomp-buddy/catalog.json")
    val DECOMP_BUDDY_PLANS = Feed("decomp-buddy-plans", "Decomp Buddy", "https://tanookistudios.com/decomp-buddy/plans.json")
    val RECOMP_LAUNCHER = Feed("recomp-launcher", "Recomp Launcher", "https://recomplauncher.com/pc-catalog.json")
    val RECOMPA = Feed("recompa", "Recompa", "https://recompa.app/index.json")

    const val DECOMP_BUDDY_ENABLED = true

    // Decomp Buddy also keeps copies of projects taken down by a legal notice; using them is off until that is decided.
    const val DECOMP_BUDDY_MIRROR = false

    val FEEDS = listOfNotNull(DECOMP_BUDDY.takeIf { DECOMP_BUDDY_ENABLED }, RECOMP_LAUNCHER, RECOMPA)
    private val DOWNLOADS = listOfNotNull(
        DECOMP_BUDDY.takeIf { DECOMP_BUDDY_ENABLED }, DECOMP_BUDDY_PLANS.takeIf { DECOMP_BUDDY_ENABLED }, RECOMP_LAUNCHER, RECOMPA,
    )

    // Decomp Buddy keeps a malware-scanned copy of each release file it plans, named by sha256. It is
    // donation-funded, so the copy is used only when the project's own download is gone.
    fun mirrorUrl(sha256: String, name: String) = "https://files.decompbuddy.com/$sha256/${android.net.Uri.encode(name)}"

    val mirrorEnabled get() = DECOMP_BUDDY_ENABLED && DECOMP_BUDDY_MIRROR

    enum class Platform(val key: String) {
        LINUX_ARM64("linux-arm64"), LINUX_X64("linux-x64"), WINDOWS_X64("windows-x64"), ANDROID("android");

        companion object {
            fun of(key: String) = entries.firstOrNull { it.key == key }
        }
    }

    // Native arm64 Linux first, then an Android APK, then x86-64 Linux through FEX, then Windows through Proton.
    val PREFERENCE = listOf(Platform.LINUX_ARM64, Platform.ANDROID, Platform.LINUX_X64, Platform.WINDOWS_X64)

    class Build(
        val platform: Platform, val asset: Regex, val entry: String = "",
        val file: String? = null, val sha256: String? = null, val url: String? = null,
        val pkg: String? = null, val signer: String? = null, val tag: String? = null, val published: String = "",
        val mirrored: Boolean = false,
    )

    enum class DataKind { ROM, DUMP, NONE }

    class Hash(val algo: String, val value: String)

    // [file] is a file the port needs inside the game's folder (a relative path), which finds that folder in a
    // store install; [hashes] and [size], when a catalog gives them, tell the right version of it from another.
    class Data(
        val kind: DataKind, val label: String, val sha1: List<String> = emptyList(), val note: String = "", val file: String? = null,
        val hashes: List<Hash> = emptyList(), val size: Long = 0,
    )

    class Entry(
        val id: String, val name: String, val game: String, val origin: String, val type: String,
        val repo: String, val license: String, val homepage: String, val art: String?,
        val builds: List<Build>, val data: Data,
        val sources: List<String>, val popularity: Long = 0, val setup: String? = null, val igdb: String? = null,
        val cover: String? = null, val updated: String = "", val listed: String = "",
    ) {
        fun build(platform: Platform) = builds.firstOrNull { it.platform == platform }

        fun preferred(): Build? = PREFERENCE.firstNotNullOfOrNull { build(it) }

        // The preferred build, passing over an Android one whose package cannot install on this device.
        fun preferred(incompatible: Set<String>): Build? =
            PREFERENCE.firstNotNullOfOrNull { p -> build(p)?.takeIf { it.pkg == null || it.pkg !in incompatible } }

        val android get() = build(Platform.ANDROID)

        val pc get() = origin in PC_ORIGINS
    }

    @Volatile private var cached: List<Entry>? = null

    fun load(context: Context, refresh: Boolean = false): List<Entry> {
        if (!refresh) cached?.let { return it }
        val dir = File(context.filesDir, "recomps").apply { mkdirs() }
        val files = DOWNLOADS.associateWith { feed -> runCatching { fetch(feed, dir, refresh) }.onFailure { Log.w(TAG, "${feed.id}: $it") }.getOrNull() }
        fun <T> read(feed: Feed, parse: (File) -> List<T>): List<T> =
            files[feed]?.let { f -> runCatching { parse(f) }.onFailure { Log.w(TAG, "${feed.id}: $it") }.getOrNull() }.orEmpty()
        val plans = files[DECOMP_BUDDY_PLANS]?.let { f -> runCatching { DecompBuddyPlans.read(f) }.onFailure { Log.w(TAG, "plans: $it") }.getOrNull() }.orEmpty()
        val list = shareIgdb(merge(
            read(DECOMP_BUDDY) { fromDecompBuddy(JSONObject(it.readText()), plans) },
            read(RECOMP_LAUNCHER) { fromRecompLauncher(JSONObject(it.readText())) },
            read(RECOMPA) { fromRecompa(JSONObject(it.readText())) },
        ))
        if (list.isNotEmpty()) cached = list
        return list
    }

    private fun fetch(feed: Feed, dir: File, force: Boolean): File? {
        val file = File(dir, "${feed.id}.json")
        val etag = File(dir, "${feed.id}.etag")
        if (!force && file.isFile && System.currentTimeMillis() - file.lastModified() < MAX_AGE_MS) return file
        val conn = (URL(feed.url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000; readTimeout = 60_000
            setRequestProperty("User-Agent", "DroidDeck")
            if (file.isFile) FileUtils.readString(etag)?.trim()?.takeIf { it.isNotEmpty() }?.let { setRequestProperty("If-None-Match", it) }
        }
        return try {
            when (conn.responseCode) {
                HttpURLConnection.HTTP_NOT_MODIFIED -> { file.setLastModified(System.currentTimeMillis()); file }
                HttpURLConnection.HTTP_OK -> {
                    val tmp = File(dir, "${feed.id}.json.part")
                    conn.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
                    tmp.renameTo(file)
                    conn.getHeaderField("ETag")?.let { FileUtils.writeString(etag, it) }
                    file
                }
                else -> file.takeIf { it.isFile }
            }
        } catch (e: Exception) {
            Log.w(TAG, "${feed.id}: $e")
            file.takeIf { it.isFile }
        } finally {
            conn.disconnect()
        }
    }

    private val ORIGINS = mapOf(
        "pc" to "PC", "n64" to "N64", "x360" to "Xbox 360", "xbox360" to "Xbox 360", "xbox" to "Xbox", "ps1" to "PS1", "ps2" to "PS2",
        "ps3" to "PS3", "ps4" to "PS4", "switch" to "Switch", "switch2" to "Switch 2", "snes" to "SNES", "nes" to "NES", "gc" to "GameCube",
        "wii" to "Wii", "gba" to "GBA", "nds" to "DS", "ds" to "DS", "3ds" to "3DS", "arcade" to "Arcade", "dreamcast" to "Dreamcast",
        "saturn" to "Saturn", "genesis" to "Genesis", "psp" to "PSP", "vita" to "Vita", "gb" to "Game Boy", "gbc" to "Game Boy Color",
    )
    private val ARCHIVE = Regex("\\.(zip|7z|tar|tgz|tar\\.(gz|xz|bz2|zst)|appimage|exe)$", RegexOption.IGNORE_CASE)
    private val REPO = Regex("[\\w.-]+/[\\w.-]+")
    private val SHA256 = Regex("[0-9a-f]{64}")
    private val SHA1 = Regex("[0-9a-f]{40}")
    private val PACKAGE = Regex("[A-Za-z][\\w]*(\\.[A-Za-z][\\w]*)+")
    private val GITHUB = Regex("^https?://github\\.com/([\\w.-]+/[\\w.-]+?)(?:\\.git)?/?$")
    private val HUBS = setOf("io.github.kalasyan.recompa")

    private fun origin(code: String) = code.lowercase().let { ORIGINS[it] ?: if (it == "other") "" else it.uppercase() }

    private fun safeName(s: String?) = s?.takeIf { it.isNotEmpty() && '/' !in it && it != "." && it != ".." }

    // A file path inside the game's folder: relative, forward slashes, no parent steps.
    internal fun safePath(s: String?): String? = s?.replace('\\', '/')?.trim('/')
        ?.takeIf { p -> p.isNotEmpty() && p.split('/').none { it.isEmpty() || it == "." || it == ".." } && ':' !in p }

    private val HASH_ALGOS = mapOf("sha1" to 40, "sha256" to 64, "md5" to 32, "crc32" to 8)

    internal fun hash(algo: String?, value: String?): Hash? {
        val a = algo?.lowercase() ?: return null
        val v = value?.lowercase()?.takeIf { HASH_ALGOS[a] == it.length && it.all { c -> c in "0123456789abcdef" } } ?: return null
        return Hash(a, v)
    }

    private val IGDB_URL = Regex("^https?://(?:www\\.)?igdb\\.com/games/([a-z0-9-]+)/?$")

    private fun sha256(s: String?) = s?.lowercase()?.takeIf { SHA256.matches(it) }

    internal fun globRegex(glob: String) =
        Regex("^" + glob.split('*').joinToString(".*") { Regex.escape(it) } + "$", RegexOption.IGNORE_CASE)

    private fun JSONObject.str(key: String) = optString(key).takeIf { it.isNotEmpty() && it != "null" }

    private val PC_ORIGINS = setOf("PC", "DOS")

    private val CONSOLES = mapOf(
        "PC (Windows)" to "PC", "IBM PC (MS-DOS)" to "DOS", "PlayStation" to "PS1", "PlayStation 2" to "PS2", "PlayStation 3" to "PS3",
        "PlayStation 4" to "PS4", "PlayStation Portable" to "PSP", "PlayStation Vita" to "Vita", "Nintendo 64" to "N64",
        "Nintendo Switch" to "Switch", "Nintendo Switch 2" to "Switch 2", "Game Boy Advance" to "GBA", "Game Boy" to "Game Boy",
        "Game Boy Color" to "Game Boy Color", "Nintendo DS" to "DS", "Nintendo 3DS" to "3DS", "Others" to "",
    )

    // Decomp Buddy's games with a published plan: the plan names the exact release file, its program and the
    // game files it needs. Linux plans name the x86-64 file; its arm64 twin is looked for at install.
    internal fun fromDecompBuddy(json: JSONObject, plans: Map<String, DecompBuddyPlans.Plan>): List<Entry> {
        val games = json.optJSONArray("games") ?: return emptyList()
        return (0 until games.length()).mapNotNull { i -> runCatching { decompBuddyGame(games.getJSONObject(i), plans) }.getOrNull() }
    }

    private fun decompBuddyGame(g: JSONObject, plans: Map<String, DecompBuddyPlans.Plan>): Entry? {
        if (g.str("host") != "github") return null
        val repo = g.str("repo")?.takeIf { REPO.matches(it) } ?: return null
        val plan = plans[g.str("id")?.lowercase() ?: return null] ?: return null
        fun build(platform: Platform, t: DecompBuddyPlans.Target?): Build? {
            t ?: return null
            if (t.method != "release") return null
            val file = safeName(t.asset) ?: return null
            if (platform == Platform.ANDROID && !file.endsWith(".apk", ignoreCase = true)) return null
            if (platform == Platform.WINDOWS_X64 && Regex("arm64|aarch64|win32|x86(?![_-]64)|i[36]86", RegexOption.IGNORE_CASE).containsMatchIn(file)) return null
            val exe = t.executable?.substringAfterLast('/')?.substringAfterLast('\\')
            return Build(platform, Regex("^" + Regex.escape(file) + "$", RegexOption.IGNORE_CASE), safeName(exe).orEmpty(), file,
                sha256(t.sha256), pkg = t.pkg?.takeIf { platform == Platform.ANDROID && PACKAGE.matches(it) },
                tag = t.tag ?: plan.tag, published = g.str("updatedAt").orEmpty(), mirrored = sha256(t.sha256) != null)
        }
        val targets = plan.targets
        val builds = listOfNotNull(
            build(Platform.LINUX_ARM64, targets["linux-arm64"]),
            build(Platform.LINUX_X64, targets["linux"])?.takeIf { b -> !Regex("arm64|aarch64", RegexOption.IGNORE_CASE).containsMatchIn(b.file!!) },
            build(Platform.WINDOWS_X64, targets["windows"]),
            build(Platform.ANDROID, targets["android"])?.takeIf { it.pkg != null },
        )
        if (builds.isEmpty()) return null
        val first = targets["linux"] ?: targets["windows"] ?: targets.values.first()
        val needs = first.files.firstOrNull { it.kind == null || it.kind == "game" }
        val origin = g.str("console").orEmpty().let { CONSOLES[it] ?: it }
        val data = when {
            needs == null -> Data(DataKind.NONE, "")
            else -> Data(if (origin in PC_ORIGINS) DataKind.DUMP else DataKind.ROM, needs.label, note = g.str("description").orEmpty(),
                file = needs.filename?.takeIf { needs.how == "folder" || needs.how == "command_line" }?.let { safePath(it) },
                hashes = needs.hashes.mapNotNull { (a, v) -> hash(a, v) }, size = needs.size)
        }
        val id = g.str("slug") ?: return null
        return Entry(
            id, g.str("title") ?: id, first.gameTitle ?: g.str("title") ?: id, origin,
            if ("recomp" in repo.lowercase()) "recomp" else "port", repo, "", g.str("repoUrl") ?: "https://github.com/$repo",
            g.str("iconUrl") ?: g.str("boxartUrl"), builds, data, listOf(DECOMP_BUDDY.id), g.optLong("downloads"),
            cover = g.str("boxartUrl"), updated = g.str("updatedAt").orEmpty(), listed = g.str("listedAt").orEmpty(),
        )
    }

    internal fun fromRecompLauncher(json: JSONObject): List<Entry> {
        val apps = json.optJSONArray("apps") ?: return emptyList()
        return (0 until apps.length()).mapNotNull { i -> runCatching { recompLauncherApp(apps.getJSONObject(i)) }.getOrNull() }
    }

    private fun recompLauncherApp(a: JSONObject): Entry? {
        if (a.optBoolean("archived") || a.optBoolean("soon")) return null
        if ((a.str("host") ?: "github") != "github") return null
        val repo = a.str("repo")?.takeIf { REPO.matches(it) } ?: return null
        val boot = a.optJSONObject("boot") ?: JSONObject()
        if (boot.str("kind") in setOf("installer", "not-a-game", "source")) return null
        val assets = a.optJSONObject("assets") ?: return null
        val files = a.optJSONObject("files") ?: JSONObject()
        val tag = a.str("tag")
        val published = a.str("released_at").orEmpty()
        val builds = listOf("linux", "windows").mapNotNull { os ->
            val glob = assets.str(os) ?: return@mapNotNull null
            if (glob.contains("flatpak", ignoreCase = true) || !ARCHIVE.containsMatchIn(glob)) return@mapNotNull null
            val platform = when {
                os == "linux" && Regex("aarch64|arm64", RegexOption.IGNORE_CASE).containsMatchIn(glob) -> Platform.LINUX_ARM64
                os == "linux" -> Platform.LINUX_X64
                Regex("arm64|aarch64|win32|x86(?![_-]64)", RegexOption.IGNORE_CASE).containsMatchIn(glob) -> return@mapNotNull null
                else -> Platform.WINDOWS_X64
            }
            val start = if (os == "linux") boot.str("start_linux") else boot.str("start")?.takeIf { it.endsWith(".exe", ignoreCase = true) }
            val pin = files.optJSONObject(os)
            val file = safeName(pin?.str("name")) ?: safeName(glob.takeIf { '*' !in it && tag != null })
            Build(platform, globRegex(glob), safeName(start).orEmpty(), file, sha256(pin?.str("sha256")), tag = tag, published = published)
        }
        if (builds.isEmpty()) return null
        val what = boot.optJSONObject("files")?.str("what") ?: a.str("needs")
        val inputs = a.optJSONObject("launcher")?.optJSONArray("inputs")
        val game = (0 until (inputs?.length() ?: 0)).mapNotNull { inputs!!.optJSONObject(it) }
            .firstOrNull { (it.str("role") ?: "game") == "game" || it.str("id") == "game" }
        val check = game?.optJSONObject("check")?.str("file")?.let { safePath(it) }
        val igdb = a.optJSONObject("about")?.str("url")?.let { IGDB_URL.find(it)?.groupValues?.get(1) }
        val steps = a.optJSONArray("setup_steps")
        val id = a.str("id") ?: return null
        val setup = if (!a.optBoolean("setup_required")) null
            else (0 until (steps?.length() ?: 0)).take(2).joinToString(" ") { steps!!.getString(it) }.ifEmpty { "" }
        return Entry(
            id, a.str("name") ?: id, a.str("game") ?: a.str("name") ?: id, origin(a.str("origin").orEmpty()),
            if ("recomp" in (id + repo).lowercase()) "recomp" else "port", repo, a.str("license").orEmpty(),
            "https://github.com/$repo", a.str("icon") ?: a.str("cover"), builds,
            if (what != null) Data(DataKind.DUMP, what, note = a.str("blurb").orEmpty(), file = check) else Data(DataKind.NONE, ""),
            listOf(RECOMP_LAUNCHER.id), a.optLong("downloads"), setup, igdb,
            cover = a.str("cover"), updated = published, listed = a.str("added").orEmpty(),
        )
    }

    internal fun fromRecompa(json: JSONObject): List<Entry> {
        val ports = json.optJSONArray("ports") ?: return emptyList()
        return (0 until ports.length()).mapNotNull { i -> runCatching { recompaPort(ports.getJSONObject(i)) }.getOrNull() }
    }

    private fun recompaPort(p: JSONObject): Entry? {
        val req = p.optJSONObject("requirements") ?: JSONObject()
        val abi = req.optJSONArray("abi")
        if (abi != null && abi.length() > 0 && (0 until abi.length()).none { abi.getString(it) == "arm64-v8a" }) return null
        if (req.optInt("min_sdk", 0) > android.os.Build.VERSION.SDK_INT) return null
        val forks = p.optJSONArray("forks") ?: return null
        val fork = (0 until forks.length()).map { forks.getJSONObject(it) }.filter { f ->
            val asset = f.optJSONObject("release")?.optJSONObject("asset")
            sha256(asset?.str("sha256")) != null && sha256(f.str("signer_sha256")) != null &&
                f.str("package")?.let { PACKAGE.matches(it) } == true && asset?.str("url")?.startsWith("https://") == true
        }.maxByOrNull { it.optLong("downloads") } ?: return null
        if (fork.getString("package") in HUBS) return null
        val release = fork.getJSONObject("release")
        val asset = release.getJSONObject("asset")
        val android = Build(
            Platform.ANDROID, Regex("^" + Regex.escape(asset.getString("name")) + "$"), "", safeName(asset.str("name")),
            sha256(asset.str("sha256")), asset.getString("url"), fork.getString("package"), sha256(fork.str("signer_sha256")),
            release.str("tag"), release.str("published_at").orEmpty(),
        )
        val platform = p.str("original_platform").orEmpty()
        val needs = p.optJSONArray("assets")?.optJSONObject(0)
        val data = if (needs == null) Data(DataKind.NONE, "") else {
            val accepted = needs.optJSONArray("accepted")
            Data(
                if (platform == "pc" || platform == "other") DataKind.DUMP else DataKind.ROM, needs.str("label").orEmpty(),
                (0 until (accepted?.length() ?: 0)).mapNotNull { accepted!!.optJSONObject(it)?.str("sha1")?.lowercase()?.takeIf { s -> SHA1.matches(s) } },
                needs.str("instructions_md")?.replace(Regex("[`*_#>\\[\\]]"), "")?.trim()?.lineSequence()?.firstOrNull().orEmpty(),
            )
        }
        val repo = p.str("upstream")?.let { GITHUB.find(it)?.groupValues?.get(1) } ?: fork.str("repo")?.takeIf { REPO.matches(it) } ?: return null
        val id = p.str("id") ?: return null
        return Entry(
            id, fork.str("name") ?: p.str("name") ?: id, p.str("game") ?: p.str("name") ?: id, origin(platform), p.str("type") ?: "port",
            repo, "", "https://github.com/$repo", p.optJSONObject("art")?.str("icon") ?: p.optJSONObject("art")?.str("cover"), listOf(android), data,
            listOf(RECOMPA.id), fork.optLong("downloads"),
            cover = p.optJSONObject("art")?.str("cover"), updated = release.str("published_at").orEmpty(),
        )
    }

    // An IGDB slug names the game, not the port, so other ports of a PC game take it from the one that has it,
    // when the game's title leads to a single slug.
    internal fun shareIgdb(list: List<Entry>): List<Entry> {
        val slugs = list.filter { it.pc && it.igdb != null }.groupBy { RecompData.norm(it.game) }
            .mapValues { (_, v) -> v.mapNotNull { it.igdb }.distinct().singleOrNull() }
        return list.map { e ->
            if (!e.pc || e.igdb != null) e
            else slugs[RecompData.norm(e.game)]?.let { slug ->
                Entry(e.id, e.name, e.game, e.origin, e.type, e.repo, e.license, e.homepage, e.art, e.builds, e.data, e.sources,
                    e.popularity, e.setup, slug, e.cover, e.updated, e.listed)
            } ?: e
        }
    }

    // An earlier catalog wins every field it sets; a later one with the same repo (or id) adds builds it lacks.
    internal fun merge(vararg catalogs: List<Entry>): List<Entry> {
        val out = LinkedHashMap<String, Entry>()
        val byRepo = HashMap<String, String>()
        for (e in catalogs.flatMap { it }) {
            val base = (byRepo[e.repo.lowercase()] ?: e.id.takeIf { it in out })?.let { out[it] }
            if (base == null) {
                out[e.id] = e
                byRepo.putIfAbsent(e.repo.lowercase(), e.id)
                continue
            }
            val builds = base.builds.map { b ->
                e.build(b.platform)?.takeIf { b.platform == Platform.ANDROID && b.signer == null && it.signer != null && it.pkg == b.pkg } ?: b
            } + e.builds.filter { b -> base.builds.none { it.platform == b.platform } }
            val b = base.data
            val data = if (b.kind == DataKind.NONE) e.data else Data(
                b.kind, b.label, b.sha1.ifEmpty { e.data.sha1 }, b.note,
                b.file ?: e.data.file, if (b.file != null) b.hashes else e.data.hashes, if (b.file != null) b.size else e.data.size,
            )
            out[base.id] = Entry(
                base.id, base.name, base.game, base.origin.ifEmpty { e.origin }, base.type, base.repo, base.license.ifEmpty { e.license },
                base.homepage, base.art ?: e.art, builds, data,
                (base.sources + e.sources).distinct(), maxOf(base.popularity, e.popularity), base.setup ?: e.setup, base.igdb ?: e.igdb,
                base.cover ?: e.cover, maxOf(base.updated, e.updated), listOf(base.listed, e.listed).filter { it.isNotEmpty() }.minOrNull().orEmpty(),
            )
        }
        return out.values.toList()
    }
}
