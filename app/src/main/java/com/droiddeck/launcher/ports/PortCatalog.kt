package com.droiddeck.launcher.ports

import com.droiddeck.launcher.stores.Store
import android.content.Context
import android.util.JsonReader
import android.util.JsonToken
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.Reader
import java.net.HttpURLConnection
import java.net.URL

// Android ports of PC games, read from the catalogs Recompa and Decomp Buddy publish for their own apps.
// DroidDeck keeps no list of its own: each feed is cached and revalidated with its ETag, and entries are
// merged by GitHub repo with Recompa first, since it names the package, signer and data folder of each APK.
object PortCatalog {
    private const val TAG = "PortCatalog"
    private const val MAX_AGE_MS = 6L * 60 * 60 * 1000

    class Feed(val id: String, val name: String, val url: String, val site: String)

    val RECOMPA = Feed("recompa", "Recompa", "https://recompa.app/index.json", "https://recompa.app")
    val DECOMP_BUDDY = Feed("decomp-buddy", "Decomp Buddy", "https://tanookistudios.com/decomp-buddy/catalog.json", "https://decompbuddy.com")
    private val DECOMP_BUDDY_PLANS = Feed("decomp-buddy-plans", "Decomp Buddy", "https://tanookistudios.com/decomp-buddy/plans.json", "https://decompbuddy.com")

    val FEEDS = listOf(RECOMPA, DECOMP_BUDDY)

    // A package and signer a fork published under before its author changed keys.
    class FormerLine(val pkg: String?, val signer: String?)

    // An APK published by one fork of a port, picked for this device's CPU when the release has several.
    // [knownTags] maps the sha256 of every APK (or zip) the fork ever released to its tag, so an install DroidDeck
    // did not make can still be placed, as Recompa does.
    class Apk(
        val repo: String, val label: String?, val url: String, val fileName: String, val size: Long, val sha256: String?,
        val tag: String, val published: String, val pkg: String?, val signers: Set<String>, val zipEntry: Regex? = null,
        val beta: Boolean = false, val dualScreen: Boolean = false, val downloads: Long = 0, val rating: Double = 0.0,
        val entryPath: String? = null, val entrySha256: String? = null, val knownTags: Map<String, String> = emptyMap(),
        val tags: List<String> = emptyList(), val formerLines: List<FormerLine> = emptyList(),
    )

    enum class Delivery { SHARED_FOLDER, IN_APP_PICKER }

    // Where [DataNeed.path] came from: the catalog's own field, a path written in its instructions, or Decomp Buddy's
    // plan for the same repo. Only the first is certain; the page says which.
    enum class PathSource { CATALOG, INSTRUCTIONS, DECOMP_BUDDY }

    // What the port needs from the PC game and where it reads it: a folder on shared storage ([path], relative to
    // the storage root), or anywhere the player points the port's own file picker at. [fileName] is the one file
    // it asks for, when it needs only that; [names] are the files and folders its instructions mention.
    class DataNeed(
        val id: String, val label: String, val instructions: String, val delivery: Delivery, val path: String?,
        val fileName: String?, val zipOk: Boolean, val pathSource: PathSource = PathSource.CATALOG,
        val wantsZip: Boolean = false, val names: List<String> = emptyList(), val os: String? = null, val hint: String = "", val wholeFolder: Boolean = false,
    ) {
        // [hint]: another catalog's words for the same need ("macOS game folder (version 2.5)"), kept for the version and OS.
        // Another catalog's words can name the build when this one doesn't ("macOS version"); this one's own stays first.
        fun withPath(path: String, source: PathSource, hint: String = this.hint) =
            DataNeed(id, label, instructions, delivery, path, fileName, zipOk, source, wantsZip, names, osWith(hint), hint, wholeFolder)

        fun withHint(hint: String) = DataNeed(id, label, instructions, delivery, path, fileName, zipOk, pathSource, wantsZip, names, osWith(hint), hint, wholeFolder)

        // A build this catalog names, Windows included, outranks the other catalog's.
        private fun osWith(hint: String) = os ?: if (WINDOWS_NEEDED.containsMatchIn("$label\n$instructions")) null else osIn(hint)

        val text: String get() = listOf(label, instructions, hint).joinToString("\n")
    }

    data class Port(
        val id: String, val name: String, val game: String, val aliases: List<String>, val origin: String, val type: String,
        val description: String, val cover: String?, val screenshots: List<String>, val apks: List<Apk>, val needs: List<DataNeed>,
        val abis: List<String>, val minSdk: Int, val vulkan: Boolean, val steamAppIds: Set<String>, val sources: List<String>,
        val downloads: Long, val added: String, val homepage: String,
    ) {
        val repos: List<String> get() = apks.map { it.repo }.distinct()
        val packages: Set<String> get() = apks.mapNotNull { it.pkg }.toSet()
        val titles: List<String> get() = (listOf(game, name) + aliases).filter { it.isNotBlank() }.distinct()
        val updated: String get() = apks.maxOfOrNull { it.published }.orEmpty()
    }

    @Volatile private var cached: List<Port>? = null
    // When [cached] was read and whether every feed was in it; a stale or partial list is loaded again.
    @Volatile private var cachedAt = 0L
    @Volatile private var complete = false

    fun cachedPorts(): List<Port>? = cached

    // [offline] reads only what an earlier load saved, however old, so a Library page never starts a download.
    fun load(context: Context, refresh: Boolean = false, offline: Boolean = false): List<Port> {
        if (!refresh) cached?.let { list ->
            if (offline || (complete && System.currentTimeMillis() - cachedAt < MAX_AGE_MS)) return list
        }
        val dir = File(context.filesDir, "ports").apply { mkdirs() }
        fun get(feed: Feed, valid: (File) -> Boolean) = if (offline) File(dir, "${feed.id}.json").takeIf { it.isFile }
            else runCatching { fetch(feed, dir, refresh, valid) }.onFailure { Log.w(TAG, "${feed.id}: $it") }.getOrNull()
        fun has(key: String): (File) -> Boolean = { f -> JSONObject(f.readText()).optJSONArray(key) != null }
        val recompa = get(RECOMPA, has("ports"))?.let { f -> runCatching { fromRecompa(JSONObject(f.readText())) }.onFailure { Log.w(TAG, "recompa: $it") }.getOrNull() }.orEmpty()
        val buddy = runCatching {
            val catalog = get(DECOMP_BUDDY, has("games")) ?: return@runCatching emptyList()
            // A download is parsed in full before it may replace the cache; that parse is then the one used.
            var parsed: Map<String, AndroidPlan>? = null
            var published = false
            val plansFile = if (offline) File(dir, "${DECOMP_BUDDY_PLANS.id}.json").takeIf { it.isFile } else runCatching {
                fetch(DECOMP_BUDDY_PLANS, dir, refresh, { f ->
                    val result = f.bufferedReader().use { androidPlans(it) }
                    if (result.isNotEmpty()) parsed = result
                    result.isNotEmpty()
                }) { published = true }
            }.onFailure { Log.w(TAG, "${DECOMP_BUDDY_PLANS.id}: $it") }.getOrNull()
            // The parse is reused only once that download has replaced the cache; otherwise the cached file is read.
            val plans = parsed?.takeIf { published }
                ?: plansFile?.let { f -> f.bufferedReader().use { androidPlans(it) } }.orEmpty()
            fromDecompBuddy(JSONObject(catalog.readText()), plans)
        }.onFailure { Log.w(TAG, "decomp-buddy: $it") }.getOrNull().orEmpty()
        val list = withForkOverrides(merge(recompa, buddy))
        if (list.isNotEmpty() && !offline) {
            cached = list
            cachedAt = System.currentTimeMillis()
            complete = recompa.isNotEmpty() && buddy.isNotEmpty()
        }
        return list
    }

    // A download replaces the cached copy and its ETag only once [valid] accepts it, so a broken response keeps the last good one.
    private fun fetch(feed: Feed, dir: File, force: Boolean, valid: (File) -> Boolean, onPublished: () -> Unit = {}): File? {
        val file = File(dir, "${feed.id}.json")
        val etag = File(dir, "${feed.id}.etag")
        if (!force && file.isFile && System.currentTimeMillis() - file.lastModified() < MAX_AGE_MS) return file
        val conn = (URL(feed.url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000; readTimeout = 60_000
            setRequestProperty("User-Agent", "DroidDeck")
            if (file.isFile) etag.takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() }?.let { setRequestProperty("If-None-Match", it) }
        }
        return try {
            when (conn.responseCode) {
                HttpURLConnection.HTTP_NOT_MODIFIED -> { file.setLastModified(System.currentTimeMillis()); file }
                HttpURLConnection.HTTP_OK -> {
                    val tmp = File(dir, "${feed.id}.json.part")
                    conn.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
                    if (!runCatching { valid(tmp) }.getOrDefault(false)) {
                        Log.w(TAG, "${feed.id}: the download is not a catalog; keeping the cached one")
                        tmp.delete()
                        return file.takeIf { it.isFile }
                    }
                    // The old ETag goes first: whatever fails after, no ETag is left beside a body it doesn't describe, and
                    // the next request is a full one.
                    if (!etag.delete() && etag.exists()) {
                        tmp.delete()
                        return file.takeIf { it.isFile }
                    }
                    java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                    onPublished()
                    conn.getHeaderField("ETag")?.let { runCatching { etag.writeText(it) } }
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

    private val PC_ORIGINS = setOf("pc", "dos", "mac")
    private val STEAM_APP = Regex("(?i)store\\.steampowered\\.com/app/(\\d{2,8})|\\bsteam\\b[^.\\n]{0,40}?\\bapp(?:\\s*id)?[ :#]*(\\d{2,8})")

    internal fun steamIdsIn(text: String): Set<String> =
        STEAM_APP.findAll(text).mapNotNull { m -> m.groupValues.drop(1).firstOrNull { it.isNotEmpty() } }.toSet()

    private fun JSONObject.str(key: String): String? = optString(key, "").takeIf { it.isNotBlank() && it != "null" }

    private fun JSONArray?.strings(): List<String> = this?.let { a -> (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotBlank() } } }.orEmpty()

    private fun JSONArray?.objects(): List<JSONObject> = this?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } }.orEmpty()

    private fun releaseAssets(release: JSONObject): List<JSONObject> =
        listOfNotNull(release.optJSONObject("asset")) + release.optJSONArray("variants").objects()

    // The release's APK for this device: the one whose CPUs come first in [device], else one with no native code,
    // else the main asset (the install then explains why it cannot run).
    internal fun pickAsset(release: JSONObject, device: List<String>): JSONObject? {
        val all = releaseAssets(release)
        fun rank(a: JSONObject): Int {
            val abis = a.optJSONArray("abis")?.strings() ?: return device.size
            if (abis.isEmpty()) return device.size
            return abis.mapNotNull { abi -> device.indexOf(abi).takeIf { it >= 0 } }.minOrNull() ?: Int.MAX_VALUE
        }
        return all.minByOrNull(::rank)?.takeIf { rank(it) != Int.MAX_VALUE } ?: all.firstOrNull()
    }

    private val PATH_IN_TEXT = Regex("(?i)((?:/sdcard|/storage/emulated/0)/[^`\\s,;)*]+|\\bAndroid/(?:data|media|obb)/[a-z]\\w*(?:\\.\\w+)+(?:/[^`\\s,;)*]*)?)")
    private val WANTS_ZIP = Regex("(?i)make a `?\\.?zip|compress (?:it |them |the [\\w ]+ )?(?:in)?to an? [`\\s]*\\.?zip|zipped|as an? [`\\s]*\\.?zip|a `?\\.?zip`? with|zip (?:it|the folder)")
    private val NAMED = Regex("`([^`/\\\\]{2,48})`")
    private val CODE_SPAN = Regex("`([^`]+)`")
    private val FILE_LIKE = Regex("[\\w .'&+-]+")

    // A catalog folder as a plain relative path under the storage root: no "..", "." or empty parts, nothing absolute.
    internal fun safePath(path: String?): String? {
        if (path?.trim()?.startsWith("/") == true) return null
        val p = path?.trim()?.trim('/')?.takeIf { it.isNotEmpty() } ?: return null
        val parts = p.split('/')
        return p.takeIf { parts.none { it.isEmpty() || it == "." || it == ".." || it.contains('\\') } }
    }

    // A folder written in the instructions, as a path under the storage root, when there is exactly one.
    internal fun pathInText(text: String): String? = PATH_IN_TEXT.findAll(text)
        .map { it.value.replace(Regex("^(?:/sdcard|/storage/emulated/0)/"), "").trim('/', '.') }
        .mapNotNull { safePath(it) }.distinct().singleOrNull()

    internal fun wantsZip(text: String): Boolean = WANTS_ZIP.containsMatchIn(text)

    private val WINDOWS_NEEDED = Regex("(?i)\\b(?:for|the|your)\\s+(?:\\*\\*)?windows\\b|\\bwindows\\s+(?:version|build|copy)\\b")
    private val OS_NEEDED = Regex("(?i)\\b(?:for|the|your)\\s+(?:\\*\\*)?(macos|mac|linux)\\b|\\b(macos|linux)\\s+(?:version|build|copy)\\b")

    // The build of the PC game a port needs when it is not the Windows one ("your copy of Cyberpunk 2077 for macOS",
    // "the Linux version"): "macos" or "linux".
    // TEMPORARY: CyPort upstream (K1rAQu/CyPort-Android) runs only the GOG release of Cyberpunk 2077 for Mac. The fork
    // below adds the Steam release (upstream PR K1rAQu/CyPort-Android#29), so DroidDeck installs the fork's build for now.
    // Undo this override (and its test) once upstream merges that change and publishes a release with it: Recompa's
    // catalog then lists a build that takes both stores. The fork is signed with its own key, so a player who has
    // upstream's CyPort installed is asked to uninstall it first.
    private val CYPORT_STEAM_FORK = Apk(
        repo = "xXJSONDeruloXx/cyport-android", label = "CyPort-Android (GOG and Steam)",
        url = "https://github.com/xXJSONDeruloXx/cyport-android/releases/download/v0.1.299-steam/CyPort-Android-0.1.299.apk",
        fileName = "CyPort-Android-0.1.299.apk", size = 4641237L,
        sha256 = "9ed6317feb58c684ff33b417852186f0445e60ab574f446cae8e05031cfe23c0",
        tag = "v0.1.299-steam", published = "2026-12-09T16:14:42Z", pkg = "com.cyport.android",
        signers = setOf("70af0bac9fc325d88d3f7021b4c2722d08c520a0e5383b5994a481314f6b3ea9"),
        // Upstream's key (Recompa's signer_sha256 for K1rAQu/CyPort-Android): its installs read as an old key, so the page
        // says to uninstall before installing this one.
        formerLines = listOf(FormerLine("com.cyport.android", "e78570dbbb2ea64edaf784d258ea8ae52072dbe53e64f53d13229b7df271f3bd")),
    )

    internal fun withForkOverrides(ports: List<Port>): List<Port> =
        ports.map { if (it.id == "cyport") it.copy(apks = listOf(CYPORT_STEAM_FORK)) else it }

    // The one store whose build a port accepts, when its instructions say so ("the GOG release", "Steam version only")
    // or, for ports whose catalog text doesn't, from what their own app checks: CyPort runs only the GOG release of the
    // macOS game (its launcher compares the executable and GOG's libraries against that build). Null: any store.
    // "the Steam Mac version" names a store too.
    private val STORE_ONLY = Regex("(?i)\\b(gog|steam)\\s+(?:(?:mac|macos|linux|windows|pc)\\s+)?(?:release|version|build|copy)\\b|\\((gog|steam)\\)")
    // Ports whose catalog text doesn't say which store's build they need. Empty while CyPort uses the fork above, which
    // runs both the GOG and the Steam release (upstream alone needed "cyport" to Store.GOG here).
    private val KNOWN_STORE = emptyMap<String, Store>()
    // Ports whose fork override runs every store's build, whatever the catalog text says about upstream's.
    private val ANY_STORE = setOf("cyport")
    private val EITHER_STORE = Regex("(?i)\\b(?:steam(?:\\s+(?:version|release|build|copy))?\\s*(?:or|/|and)\\s*(?:the\\s+)?gog|" +
        "gog(?:\\s+(?:version|release|build|copy))?\\s*(?:or|/|and)\\s*(?:the\\s+)?steam)\\b")

    internal fun storeOnly(port: Port, need: DataNeed?): Store? = if (port.id in ANY_STORE) null else KNOWN_STORE[port.id] ?: need?.let { n ->
        val names = STORE_ONLY.findAll(n.text).map { m -> m.groupValues.drop(1).first { it.isNotEmpty() }.lowercase() }.toSet()
        // "the Steam or GOG version" offers either: no restriction ("the GOG version, not Steam" still means GOG).
        if (EITHER_STORE.containsMatchIn(n.text)) return@let null
        names.singleOrNull()?.let { if (it == "gog") Store.GOG else Store.STEAM }
    }

    internal fun osIn(text: String): String? = OS_NEEDED.find(text)?.let { m ->
        (m.groupValues[1].ifEmpty { m.groupValues[2] }).lowercase().let { if (it == "mac") "macos" else it }
    }

    // The files and folders the instructions name in code spans; the page keeps only the ones a copy really has.
    // [NAMED] loses its pairing after a span with a path in it. Game folders are recognised by exactly what it finds.
    internal fun namesIn(text: String): List<String> = fileNames(NAMED.findAll(text).map { it.groupValues[1] })

    // Every code span, paired as written: for the DLLs a port asks for, never for recognising folders.
    internal fun spanNamesIn(text: String): List<String> = fileNames(
        CODE_SPAN.findAll(text).map { it.groupValues[1] }.filter { it.length in 2..48 && '/' !in it && '\\' !in it },
    )

    private fun fileNames(spans: Sequence<String>): List<String> = spans.map { it.trim() }
        .filter { FILE_LIKE.matches(it) && !it.contains("  ") && it.split(' ').size <= 3 && !it.startsWith(".") }
        .distinct().toList()

    // Recompa still describes the disc importer. Zandatsu added a separate Steam importer in v1.5.
    private fun supportsZandatsuPc(tag: String): Boolean {
        val version = tag.removePrefix("v").substringBefore('+')
        val parts = version.substringBefore('-').split('.').map { it.toUIntOrNull() ?: return false }
        if (parts.size !in 2..3) return false
        if (parts[0] != 1u) return parts[0] > 1u
        if (parts[1] != 5u) return parts[1] > 5u
        return (parts.getOrNull(2) ?: 0u) > 0u || '-' !in version
    }

    private fun zandatsuPc(port: Port): Port {
        val need = DataNeed(
            id = "steam", label = "Metal Gear Rising: Revengeance (Steam)",
            instructions = """
                1. Pick PC Version in Zandatsu. Home is for Xbox 360 discs.
                2. Copy the full Steam game folder to shared storage. Keep GameData beside METAL GEAR RISING REVENGEANCE.exe.
                3. Grant All Files Access and choose Import folder. If detection fails, enter the full path to the EXE.
                4. Under PC Version → Vulkan driver, start with System. On supported Adreno devices, you can install Turnip in Manage drivers, then return here and select it.
                5. Check the driver name and Steam build verification, then tap Play PC Version. Relaunch after changing drivers.
            """.trimIndent(),
            delivery = Delivery.IN_APP_PICKER, path = null, fileName = null, zipOk = false,
            names = listOf("METAL GEAR RISING REVENGEANCE.exe", "GameData"), wholeFolder = true,
        )
        return port.copy(
            description = "Experimental PC support for the Steam build of Metal Gear Rising: Revengeance.",
            steamAppIds = setOf("235460"), needs = listOf(need),
        )
    }

    internal fun fromRecompa(root: JSONObject, device: List<String> = android.os.Build.SUPPORTED_ABIS.toList()): List<Port> =
        root.optJSONArray("ports").objects().mapNotNull { p ->
        val platform = p.optString("original_platform")
        val zandatsu = platform == "xbox360" && p.optString("id") == "zandatsu"
        val origin = if (zandatsu) "pc" else platform
        if (origin !in PC_ORIGINS) return@mapNotNull null
        val apks = p.optJSONArray("forks").objects().mapNotNull { f ->
            val release = f.optJSONObject("release") ?: return@mapNotNull null
            val asset = pickAsset(release, device) ?: return@mapNotNull null
            val url = asset.str("url") ?: return@mapNotNull null
            val repo = f.str("repo") ?: return@mapNotNull null
            if (zandatsu && (repo != "dfdx047/Zandatsu" || !supportsZandatsuPc(release.optString("tag")))) return@mapNotNull null
            val signers = (listOfNotNull(f.str("signer_sha256")) +
                f.optJSONArray("signers").objects().filter { it.optString("decision", "accept") == "accept" }.mapNotNull { it.str("sha256") })
                .map { it.lowercase() }.toSet()
            Apk(
                repo = repo, label = f.str("name"), url = url, fileName = asset.str("name") ?: url.substringAfterLast('/'),
                size = asset.optLong("size"), sha256 = asset.str("sha256")?.lowercase(), tag = release.optString("tag"),
                published = release.optString("published_at"), pkg = f.str("package"), signers = signers,
                zipEntry = f.str("zip_entry")?.let { runCatching { Regex(it) }.getOrNull() }
                    ?: if (url.endsWith(".zip", ignoreCase = true)) f.str("asset_pattern")?.let { runCatching { Regex(it) }.getOrNull() } else null,
                beta = f.optString("channel") == "beta" || release.optBoolean("prerelease"), dualScreen = f.optBoolean("dual_screen"),
                downloads = f.optLong("downloads"), rating = f.optJSONObject("rating")?.optDouble("avg", 0.0) ?: 0.0,
                entryPath = asset.optJSONObject("entry")?.str("path"), entrySha256 = asset.optJSONObject("entry")?.str("sha256")?.lowercase(),
                knownTags = knownTags(f), tags = allReleases(f).map { it.optString("tag") }.filter { it.isNotBlank() }.distinct(),
                formerLines = f.optJSONArray("former_lines").objects().map { FormerLine(it.str("package"), it.str("signer_sha256")?.lowercase()) },
            )
        }
        if (apks.isEmpty()) return@mapNotNull null
        val needs = p.optJSONArray("assets").objects().map { a ->
            val d = a.optJSONObject("delivery") ?: JSONObject()
            val instructions = a.optString("instructions_md").trim()
            val text = a.optString("label") + "\n" + instructions
            val catalogPath = safePath(d.str("path"))
            val textPath = if (catalogPath == null) pathInText(text) else null
            DataNeed(
                id = a.optString("id"), label = a.optString("label"), instructions = instructions,
                delivery = if (d.optString("mode") == "shared_folder") Delivery.SHARED_FOLDER else Delivery.IN_APP_PICKER,
                path = catalogPath ?: textPath, fileName = safePath(d.str("filename")),
                // Recompa reads a missing zip_ok as true.
                zipOk = a.optBoolean("zip_ok", true),
                pathSource = if (catalogPath == null && textPath != null) PathSource.INSTRUCTIONS else PathSource.CATALOG,
                wantsZip = wantsZip(text), names = namesIn(text), os = osIn(text),
            )
        }
        val req = p.optJSONObject("requirements") ?: JSONObject()
        val art = p.optJSONObject("art")
        val text = needs.joinToString("\n") { it.label + "\n" + it.instructions }
        val steamAppId = p.optJSONObject("steam")?.str("appid")?.toUIntOrNull()?.takeIf { it != 0u }
        val port = Port(
            id = p.optString("id"), name = p.optString("name"), game = p.optString("game"), aliases = p.optJSONArray("aliases").strings(),
            origin = origin, type = p.optString("type"), description = p.optString("description"), cover = art?.str("cover"),
            screenshots = art?.optJSONArray("screenshots").strings(), apks = apks, needs = needs, abis = req.optJSONArray("abi").strings(),
            minSdk = req.optInt("min_sdk"), vulkan = req.optBoolean("vulkan"),
            steamAppIds = steamAppId?.let { setOf(it.toString()) } ?: steamIdsIn(text), sources = listOf(RECOMPA.id),
            downloads = p.optLong("downloads"), added = p.optString("added_at"),
            homepage = p.str("upstream") ?: "https://github.com/${apks.first().repo}",
        )
        if (zandatsu) zandatsuPc(port) else port
    }

    private fun allReleases(fork: JSONObject): List<JSONObject> =
        listOfNotNull(fork.optJSONObject("release")) + fork.optJSONArray("history").objects() +
            fork.optJSONArray("former_lines").objects().flatMap { listOfNotNull(it.optJSONObject("release")) + it.optJSONArray("history").objects() }

    private fun knownTags(fork: JSONObject): Map<String, String> {
        val out = HashMap<String, String>()
        for (release in allReleases(fork)) {
            val tag = release.optString("tag").takeIf { it.isNotBlank() } ?: continue
            for (a in releaseAssets(release)) {
                a.str("sha256")?.let { out.putIfAbsent(it.lowercase(), tag) }
                a.optJSONObject("entry")?.str("sha256")?.let { out.putIfAbsent(it.lowercase(), tag) }
            }
        }
        return out
    }

    class PlanFile(val label: String, val description: String, val fileName: String?, val how: String?, val pushTo: String?)

    class AndroidPlan(val title: String?, val asset: String, val tag: String?, val sha256: String?, val pkg: String?, val files: List<PlanFile>)

    // Decomp Buddy's plans.json is over 30 MB; only each repo's ready-made Android release is kept.
    internal fun androidPlans(source: Reader): Map<String, AndroidPlan> {
        val out = HashMap<String, AndroidPlan>()
        JsonReader(source).use { r ->
            r.beginObject()
            while (r.hasNext()) {
                if (r.nextName() != "plans" || r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); continue }
                r.beginObject()
                while (r.hasNext()) {
                    val key = r.nextName()
                    plan(r)?.let { out[key.lowercase()] = it }
                }
                r.endObject()
            }
            r.endObject()
            // A complete document ends here; anything after it means a broken download.
            if (r.peek() != JsonToken.END_DOCUMENT) throw java.io.IOException("trailing data after plans")
        }
        return out
    }

    private fun JsonReader.str(): String? = if (peek() == JsonToken.STRING) nextString().takeIf { it.isNotBlank() } else { skipValue(); null }

    private inline fun JsonReader.obj(body: (String) -> Unit) {
        if (peek() != JsonToken.BEGIN_OBJECT) { skipValue(); return }
        beginObject()
        while (hasNext()) body(nextName())
        endObject()
    }

    private inline fun JsonReader.arr(body: () -> Unit) {
        if (peek() != JsonToken.BEGIN_ARRAY) { skipValue(); return }
        beginArray()
        while (hasNext()) body()
        endArray()
    }

    private fun plan(r: JsonReader): AndroidPlan? {
        var found: AndroidPlan? = null
        r.obj { name ->
            if (name != "targets") { r.skipValue(); return@obj }
            r.obj { target -> if (target == "android") r.obj { k -> if (k == "games") r.arr { val g = game(r); if (found == null) found = g } else r.skipValue() } else r.skipValue() }
        }
        return found
    }

    private fun game(r: JsonReader): AndroidPlan? {
        var title: String? = null; var method: String? = null; var asset: String? = null; var tag: String? = null
        var sha: String? = null; var pkg: String? = null
        val files = mutableListOf<PlanFile>()
        r.obj { name ->
            when (name) {
                "game_title" -> title = r.str()
                "build" -> r.obj { b ->
                    when (b) {
                        "method" -> method = r.str()
                        "release_asset" -> asset = r.str()
                        "release_tag" -> tag = r.str()
                        "package_id" -> pkg = r.str()
                        "scanned" -> r.obj { s -> if (s == "sha256") sha = r.str() else r.skipValue() }
                        else -> r.skipValue()
                    }
                }
                "game_files" -> r.arr {
                    var label = ""; var desc = ""; var file: String? = null; var how: String? = null; var push: String? = null
                    r.obj { f ->
                        when (f) {
                            "label" -> label = r.str().orEmpty()
                            "description" -> desc = r.str().orEmpty()
                            "expected_filename" -> file = r.str()
                            "how_provided" -> how = r.str()
                            "push_to" -> push = r.str()
                            else -> r.skipValue()
                        }
                    }
                    files += PlanFile(label, desc, file, how, push)
                }
                else -> r.skipValue()
            }
        }
        val a = asset ?: return null
        if (method != "release" || !a.endsWith(".apk", ignoreCase = true)) return null
        return AndroidPlan(title, a, tag, sha?.lowercase(), pkg, files)
    }

    // Mac is here for ports such as CyPort, which run a game's macOS build.
    private val DB_PC = setOf("PC (Windows)", "IBM PC (MS-DOS)", "Mac")

    internal fun fromDecompBuddy(root: JSONObject, plans: Map<String, AndroidPlan>): List<Port> = root.optJSONArray("games").objects().mapNotNull { g ->
        val console = g.optString("console")
        if (console !in DB_PC || g.optBoolean("removedByRequest")) return@mapNotNull null
        val id = g.optString("id")
        val plan = plans[id.lowercase()] ?: return@mapNotNull null
        val repo = g.str("repo") ?: return@mapNotNull null
        val tag = plan.tag ?: g.str("latestVersion")
        val release = if (tag != null) "download/${android.net.Uri.encode(tag)}" else "latest/download"
        val apk = Apk(
            repo = repo, label = null, url = "https://github.com/$repo/releases/$release/${android.net.Uri.encode(plan.asset)}",
            fileName = plan.asset, size = 0, sha256 = plan.sha256, tag = tag.orEmpty(), published = g.optString("updatedAt"), pkg = plan.pkg,
            signers = emptySet(), downloads = g.optLong("downloads"),
        )
        val needs = plan.files.mapIndexed { i, f ->
            val path = f.pushTo?.takeIf { !it.startsWith("/") }?.let { safePath(it) }?.takeIf { !it.equals("Download", ignoreCase = true) }
            DataNeed(
                id = "db$i", label = f.label, instructions = f.description,
                delivery = if (f.how == "folder" || (path != null && f.how != "in_app_picker")) Delivery.SHARED_FOLDER else Delivery.IN_APP_PICKER,
                path = path ?: pathInText(f.label + "\n" + f.description), fileName = safePath(f.fileName)?.takeIf { '.' in it }, zipOk = true,
                pathSource = if (path != null) PathSource.DECOMP_BUDDY else PathSource.INSTRUCTIONS,
                wantsZip = wantsZip(f.description), names = namesIn(f.description), os = osIn(f.label + "\n" + f.description),
            )
        }
        val title = g.optString("title")
        val game = plan.title ?: title.substringBefore(" (").trim()
        Port(
            id = "db:" + g.optString("slug", id), name = title, game = game, aliases = g.optJSONArray("aka").strings(),
            origin = when { console.contains("DOS") -> "dos"; console == "Mac" -> "mac"; else -> "pc" }, type = "port", description = g.optString("description"),
            cover = g.str("boxartUrl") ?: g.str("iconUrl"), screenshots = emptyList(), apks = listOf(apk), needs = needs,
            abis = emptyList(), minSdk = 0, vulkan = false, steamAppIds = steamIdsIn(needs.joinToString("\n") { it.label + "\n" + it.instructions }),
            sources = listOf(DECOMP_BUDDY.id), downloads = g.optLong("downloads"), added = g.optString("listedAt"),
            homepage = g.str("repoUrl") ?: "https://github.com/$repo",
        )
    }

    // Recompa wins every field it sets. A Decomp Buddy entry for a repo Recompa already lists only adds its titles and
    // its name as a source; one Recompa lacks is listed as it is.
    internal fun merge(recompa: List<Port>, buddy: List<Port>): List<Port> {
        val byRepo = HashMap<String, Int>()
        val out = ArrayList<Port>(recompa.size + buddy.size)
        for (p in recompa) {
            p.repos.forEach { byRepo.putIfAbsent(it.lowercase(), out.size) }
            out += p
        }
        for (p in buddy) {
            val at = p.repos.firstNotNullOfOrNull { byRepo[it.lowercase()] }
            if (at == null) {
                p.repos.forEach { byRepo[it.lowercase()] = out.size }
                out += p
            } else {
                val have = out[at]
                // Decomp Buddy's titles are English; Recompa's are sometimes not ("Diablo y Hellfire"), so both are matched.
                // Its plan's folder fills in a Recompa need that names none, when there is one of each to pair.
                val theirPaths = p.needs.mapNotNull { it.path?.takeIf { _ -> it.pathSource == PathSource.DECOMP_BUDDY } }.distinct()
                val open = have.needs.filter { it.path == null }
                val hint = p.needs.singleOrNull()?.let { it.label + "\n" + it.instructions }.orEmpty()
                val needs = have.needs.map { n ->
                    val pairPath = open.size == 1 && theirPaths.size == 1 && n === open[0]
                    val pairHint = hint.isNotEmpty() && have.needs.size == 1
                    when {
                        pairPath -> n.withPath(theirPaths[0], PathSource.DECOMP_BUDDY, if (pairHint) hint else n.hint)
                        pairHint -> n.withHint(hint)
                        else -> n
                    }
                }
                if (DECOMP_BUDDY.id !in have.sources) out[at] = have.copy(
                    sources = have.sources + DECOMP_BUDDY.id, downloads = maxOf(have.downloads, p.downloads),
                    aliases = (have.aliases + p.game + p.name.substringBefore(" (").trim()).filter { it.isNotBlank() }.distinct(),
                    needs = needs, steamAppIds = have.steamAppIds.ifEmpty { p.steamAppIds },
                )
            }
        }
        return out
    }
}
