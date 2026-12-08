package com.droiddeck.launcher.ports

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

    // An APK published by one fork of a port.
    class Apk(
        val repo: String, val label: String?, val url: String, val fileName: String, val size: Long, val sha256: String?,
        val tag: String, val published: String, val pkg: String?, val signers: Set<String>, val zipEntry: Regex? = null,
        val beta: Boolean = false, val dualScreen: Boolean = false, val downloads: Long = 0, val rating: Double = 0.0,
    )

    enum class Delivery { SHARED_FOLDER, IN_APP_PICKER }

    // What the port needs from the PC game and where it reads it: a folder on shared storage ([path], relative to
    // the storage root), or anywhere the player points the port's own file picker at. [fileName] is the one file
    // it asks for, when it needs only that.
    class DataNeed(
        val id: String, val label: String, val instructions: String, val delivery: Delivery, val path: String?,
        val fileName: String?, val zipOk: Boolean,
    )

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

    fun cachedPorts(): List<Port>? = cached

    // [offline] reads only what an earlier load saved, however old, so a Library page never starts a download.
    fun load(context: Context, refresh: Boolean = false, offline: Boolean = false): List<Port> {
        if (!refresh) cached?.let { return it }
        val dir = File(context.filesDir, "ports").apply { mkdirs() }
        fun get(feed: Feed) = if (offline) File(dir, "${feed.id}.json").takeIf { it.isFile } else runCatching { fetch(feed, dir, refresh) }.onFailure { Log.w(TAG, "${feed.id}: $it") }.getOrNull()
        val recompa = get(RECOMPA)?.let { f -> runCatching { fromRecompa(JSONObject(f.readText())) }.onFailure { Log.w(TAG, "recompa: $it") }.getOrNull() }.orEmpty()
        val buddy = runCatching {
            val catalog = get(DECOMP_BUDDY) ?: return@runCatching emptyList()
            val plans = get(DECOMP_BUDDY_PLANS)?.let { f -> f.bufferedReader().use { androidPlans(it) } }.orEmpty()
            fromDecompBuddy(JSONObject(catalog.readText()), plans)
        }.onFailure { Log.w(TAG, "decomp-buddy: $it") }.getOrNull().orEmpty()
        val list = merge(recompa, buddy)
        if (list.isNotEmpty() && !offline) cached = list
        return list
    }

    private fun fetch(feed: Feed, dir: File, force: Boolean): File? {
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
                    if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
                    conn.getHeaderField("ETag")?.let { etag.writeText(it) } ?: etag.delete()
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

    private val PC_ORIGINS = setOf("pc", "dos")
    private val STEAM_APP = Regex("(?i)store\\.steampowered\\.com/app/(\\d{2,8})|\\bsteam\\b[^.\\n]{0,40}?\\bapp(?:id)?[ :#]*(\\d{2,8})")

    internal fun steamIdsIn(text: String): Set<String> =
        STEAM_APP.findAll(text).mapNotNull { m -> m.groupValues.drop(1).firstOrNull { it.isNotEmpty() } }.toSet()

    private fun JSONObject.str(key: String): String? = optString(key, "").takeIf { it.isNotBlank() && it != "null" }

    private fun JSONArray?.strings(): List<String> = this?.let { a -> (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotBlank() } } }.orEmpty()

    private fun JSONArray?.objects(): List<JSONObject> = this?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } }.orEmpty()

    internal fun fromRecompa(root: JSONObject): List<Port> = root.optJSONArray("ports").objects().mapNotNull { p ->
        val origin = p.optString("original_platform")
        if (origin !in PC_ORIGINS) return@mapNotNull null
        val apks = p.optJSONArray("forks").objects().mapNotNull { f ->
            val release = f.optJSONObject("release") ?: return@mapNotNull null
            val asset = release.optJSONObject("asset") ?: return@mapNotNull null
            val url = asset.str("url") ?: return@mapNotNull null
            val repo = f.str("repo") ?: return@mapNotNull null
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
            )
        }
        if (apks.isEmpty()) return@mapNotNull null
        val needs = p.optJSONArray("assets").objects().map { a ->
            val d = a.optJSONObject("delivery") ?: JSONObject()
            DataNeed(
                id = a.optString("id"), label = a.optString("label"), instructions = a.optString("instructions_md").trim(),
                delivery = if (d.optString("mode") == "shared_folder") Delivery.SHARED_FOLDER else Delivery.IN_APP_PICKER,
                path = d.str("path")?.trim('/'), fileName = d.str("filename"), zipOk = a.optBoolean("zip_ok"),
            )
        }
        val req = p.optJSONObject("requirements") ?: JSONObject()
        val art = p.optJSONObject("art")
        val text = needs.joinToString("\n") { it.label + "\n" + it.instructions }
        Port(
            id = p.optString("id"), name = p.optString("name"), game = p.optString("game"), aliases = p.optJSONArray("aliases").strings(),
            origin = origin, type = p.optString("type"), description = p.optString("description"), cover = art?.str("cover"),
            screenshots = art?.optJSONArray("screenshots").strings(), apks = apks, needs = needs, abis = req.optJSONArray("abi").strings(),
            minSdk = req.optInt("min_sdk"), vulkan = req.optBoolean("vulkan"), steamAppIds = steamIdsIn(text), sources = listOf(RECOMPA.id),
            downloads = p.optLong("downloads"), added = p.optString("added_at"),
            homepage = p.str("upstream") ?: "https://github.com/${apks.first().repo}",
        )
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

    private val DB_PC = setOf("PC (Windows)", "IBM PC (MS-DOS)")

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
            val path = f.pushTo?.trim('/')?.takeIf { it.isNotEmpty() && !it.startsWith("/") }
            DataNeed(
                id = "db$i", label = f.label, instructions = f.description,
                delivery = if (f.how == "folder" || (path != null && f.how != "in_app_picker")) Delivery.SHARED_FOLDER else Delivery.IN_APP_PICKER,
                path = path, fileName = f.fileName?.takeIf { '.' in it }, zipOk = false,
            )
        }
        val title = g.optString("title")
        val game = plan.title ?: title.substringBefore(" (").trim()
        Port(
            id = "db:" + g.optString("slug", id), name = title, game = game, aliases = g.optJSONArray("aka").strings(),
            origin = if (console.contains("DOS")) "dos" else "pc", type = "port", description = g.optString("description"),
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
                if (DECOMP_BUDDY.id !in have.sources) out[at] = have.copy(
                    sources = have.sources + DECOMP_BUDDY.id, downloads = maxOf(have.downloads, p.downloads),
                    aliases = (have.aliases + p.game + p.name.substringBefore(" (").trim()).filter { it.isNotBlank() }.distinct(),
                )
            }
        }
        return out
    }
}
