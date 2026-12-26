package com.droiddeck.launcher.stores.gog

import android.content.Context
import com.droiddeck.launcher.gpu.GpuInfo
import com.droiddeck.launcher.session.MacGames
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.stores.StoreLanguage
import com.droiddeck.launcher.stores.ea.EaPaths
import com.droiddeck.launcher.stores.steam.SteamClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.TreeMap
import java.util.zip.Inflater

/** GOG's macOS builds. Machlator runs those whose own program has an arm64 slice. */
internal object GogMac {
    const val OS = "osx"

    data class Build(val id: String, val version: String, val languages: List<String>, val sizes: Map<String, Pair<Long, Long>>) {
        private fun entry(language: String) = sizes[StoreLanguage.pick(languages, language)] ?: sizes.values.firstOrNull() ?: (0L to 0L)
        fun installedBytes(language: String): Long = entry(language).first
        fun downloadBytes(language: String): Long = entry(language).second
    }

    private const val CACHE = "mac_build_"
    private const val FRESH_MS = 24L * 60 * 60 * 1000
    private const val HEAD_BYTES = 64 * 1024
    private const val MAX_LINK_HOPS = 40
    private const val MAX_FILES = 400_000

    fun runsHere(context: Context): Boolean =
        SessionPrefs.activeSteamClientArch(context) != SteamClient.X86_64 && MacGames.supported(GpuInfo.detect().family)

    /** The last answer for [id], without asking GOG. */
    fun known(context: Context, id: String): Build? = if (runsHere(context)) cached(context, id)?.let(::usable) else null

    private fun cached(context: Context, id: String): JSONObject? =
        GogPrefs.get(context).getString(CACHE + id, null)?.let { runCatching { JSONObject(it) }.getOrNull() }

    /** The sizes follow what the signed-in account owns. */
    fun forget(context: Context) {
        val prefs = GogPrefs.get(context)
        prefs.edit().apply { prefs.all.keys.filter { it.startsWith(CACHE) }.forEach { remove(it) } }.apply()
    }

    /** The game's macOS build when Machlator can run it, judged by its manifest and the first bytes of its program. */
    fun find(context: Context, id: String, fresh: Boolean = false): Build? {
        if (!runsHere(context)) return null
        val last = cached(context, id)
        if (!fresh && last != null && System.currentTimeMillis() - last.optLong("at") in 0 until FRESH_MS) return usable(last)
        val token = GogContent.token(context)
        val build = GogBuild.select(GogContent.builds(id, token, OS), os = OS)
        val answer = probe(id, build, token)
        GogPrefs.get(context).edit().putString(CACHE + id, answer.put("at", System.currentTimeMillis()).toString()).apply()
        return usable(answer)
    }

    internal fun usable(answer: JSONObject): Build? {
        if (!answer.optBoolean("usable")) return null
        val sizes = LinkedHashMap<String, Pair<Long, Long>>()
        val stored = answer.optJSONObject("sizes") ?: JSONObject()
        for (language in stored.keys()) stored.getJSONArray(language).let { sizes[language] = it.getLong(0) to it.getLong(1) }
        return Build(answer.getString("build"), answer.optString("version"), answer.optJSONArray("languages")?.strings().orEmpty(), sizes)
    }

    internal fun probe(id: String, build: GogBuild?, token: String,
        ownership: (String) -> Set<String>? = { GogContent.ownedProductIds(it) },
        metadata: (String, String?) -> JSONObject = GogContent::json,
        head: (GogInstallRecord, JSONObject) -> ByteArray = { record, file -> readHead(record, file, token) }): JSONObject {
        val answer = JSONObject().put("build", build?.id.orEmpty()).put("version", build?.version.orEmpty()).put("usable", false)
        if (build == null || build.generation != 2) return answer
        var manifest = JSONObject()
        val record = GogContent.snapshot(GogInstallRecord(id, "depot", os = OS), build, token, ownership, metadata, onManifest = { manifest = it })
        val files = record.files.objects().associateBy { it.getString("path") }
        val info = files.keys.filter { it.endsWith("Contents/Resources/goggame-$id.info") }.minByOrNull { it.length }
        val bundles = files.keys.mapNotNull(::topBundle).distinct()
        val tasks = if (bundles.size > 1 && info != null) runCatching { JSONObject(String(head(record, files.getValue(info)))) }.getOrNull() else null
        val bundle = mainBundle(bundles, tasks, manifest.optString("installDirectory")) ?: return answer
        val name = executableName(head(record, files.getValue("$bundle/Contents/Info.plist"))) ?: return answer
        val program = files["$bundle/Contents/MacOS/$name"] ?: return answer
        if (!hasArm64(head(record, program))) return answer
        val depots = manifest.getJSONArray("depots")
        val languages = StoreLanguage.codesFromDepots(depots)
        val sizes = JSONObject()
        for (language in languages.ifEmpty { listOf("en-US") }) {
            val chosen = depots.objects().filter { depot ->
                GogContent.depotProducts(depot, id).any { it in record.products } &&
                    GogContent.languageSelected(depot.optJSONArray("languages")?.strings().orEmpty(), language)
            }
            sizes.put(language, JSONArray().put(chosen.sumOf { it.optLong("size") }).put(chosen.sumOf { it.optLong("compressedSize") }))
        }
        return answer.put("usable", true).put("languages", JSONArray(languages)).put("sizes", sizes)
    }

    /** "X.app" for a bundle at the top of the installation, from the path of its Info.plist. */
    private fun topBundle(path: String): String? =
        path.removeSuffix("/Contents/Info.plist").takeIf { it.length < path.length && '/' !in it && it.endsWith(".app", true) }

    /** The bundle that is the game: the one GOG's play task names, else the one named like the game. */
    internal fun mainBundle(bundles: List<String>, info: JSONObject?, title: String): String? {
        if (bundles.size < 2) return bundles.firstOrNull()
        gameTask(info)?.optString("path").orEmpty().replace('\\', '/').split('/')
            .firstNotNullOfOrNull { part -> bundles.firstOrNull { it.equals(part, true) } }?.let { return it }
        fun key(text: String) = text.lowercase(Locale.ROOT).removeSuffix(".app").filter(Char::isLetterOrDigit)
        val tools = listOf("launcher", "editor", "support", "crash", "config", "uninstall")
        return bundles.minWith(compareBy({ key(it) != key(title) }, { bundle -> tools.any { it in key(bundle) } }, { it.length }, { it }))
    }

    /** Ranked like the Windows build's tasks: a launcher that is not primary is a configuration tool. */
    private fun gameTask(info: JSONObject?): JSONObject? = info?.optJSONArray("playTasks")?.let { list ->
        fun rank(task: JSONObject): Int = when (task.optString("category").lowercase(Locale.ROOT)) {
            "game" -> if (task.optBoolean("isPrimary")) 4 else 2
            "launcher" -> if (task.optBoolean("isPrimary")) 3 else 0
            else -> 0
        }
        (0 until list.length()).mapNotNull(list::optJSONObject).filter { rank(it) > 0 }.maxByOrNull(::rank)
    }

    /** How the installed macOS build starts, or null when its program is missing. */
    fun launch(folder: File, id: String, title: String,
        installDirectory: String = GogInstallRecord.read(folder)?.manifest?.optString("installDirectory").orEmpty()): GogDownloadManager.GameTask? {
        val bundles = folder.list().orEmpty().filter { it.endsWith(".app", true) && File(folder, "$it/Contents/Info.plist").isFile }.sorted()
        val info = (listOf("") + bundles.map { "$it/" }).firstNotNullOfOrNull { root ->
            File(folder, "${root}Contents/Resources/goggame-$id.info").takeIf { it.isFile }?.let { runCatching { JSONObject(it.readText()) }.getOrNull() }
        }
        val runnable = bundles.filter { runCatching { hasArm64(program(folder, it)!!) }.getOrDefault(false) }
        // The same name as when the build was probed, so that the same bundle is picked.
        val bundle = mainBundle(runnable.ifEmpty { bundles }, info, installDirectory.ifBlank { title }) ?: return null
        val name = executableName(File(folder, "$bundle/Contents/Info.plist").readBytes()) ?: return null
        val program = "$bundle/Contents/MacOS/$name"
        if (!File(folder, program).isFile) return null
        return GogDownloadManager.GameTask(program, "", 1, EaPaths.splitArgs(gameTask(info)?.optString("arguments").orEmpty()))
    }

    private fun program(folder: File, bundle: String): ByteArray? {
        val name = executableName(File(folder, "$bundle/Contents/Info.plist").readBytes()) ?: return null
        return File(folder, "$bundle/Contents/MacOS/$name").inputStream().use { input ->
            val head = ByteArray(HEAD_BYTES)
            var filled = 0
            while (filled < head.size) { val n = input.read(head, filled, head.size - filled); if (n < 0) break; filled += n }
            head.copyOf(filled)
        }
    }

    /** Where GOG's own files of the installed build lie: inside the bundle, or in the folder around it. */
    fun installRoot(folder: File, id: String): File =
        folder.list().orEmpty().filter { it.endsWith(".app", true) }.sorted().map { File(folder, it) }
            .firstOrNull { File(it, "Contents/Resources/goggame-$id.info").isFile } ?: folder

    /** Some builds hold only the inside of the bundle: GOG installs those into a folder named like the bundle. */
    internal fun bundleFolder(paths: Collection<String>, installDirectory: String): String {
        if ("Contents/Info.plist" !in paths) return ""
        val name = installDirectory.replace('\\', '/').trimEnd('/').substringAfterLast('/').filter { it !in ":*?\"<>|" && !it.isISOControl() }.trim()
        return (if (name.endsWith(".app", true)) name else "${name.ifEmpty { "Game" }}.app") + "/"
    }

    /**
     * Replaces each symbolic link with the files it leads to: a memory card's file system has no links, and the
     * loader takes the copies. Links that lead nowhere inside the installation are left out.
     */
    internal fun expandLinks(files: JSONArray, links: Map<String, String>) {
        if (links.isEmpty()) return
        val present = TreeMap<String, JSONObject>()
        files.objects().associateByTo(present) { it.getString("path") }
        val sortedLinks = TreeMap(links)
        val copies = LinkedHashMap<String, JSONObject>()
        fun resolve(path: String, hops: Int = 0): String? {
            if (hops > MAX_LINK_HOPS) return null
            val parts = path.split('/')
            for (n in 1..parts.size) {
                val at = parts.take(n).joinToString("/")
                val target = links[at] ?: continue
                val next = join(at.substringBeforeLast('/', ""), target) ?: return null
                return resolve((listOf(next).filter(String::isNotEmpty) + parts.drop(n)).joinToString("/"), hops + 1)
            }
            return path
        }
        var steps = 0
        fun copy(from: String, to: String, depth: Int) {
            check(++steps <= MAX_FILES) { "This GOG build contains unsupported file links" }
            val source = resolve(from)?.takeIf(String::isNotEmpty) ?: return
            if (depth > MAX_LINK_HOPS || "$to/".startsWith("$source/") || "$from/".startsWith("$source/")) return
            fun put(path: String, file: JSONObject) {
                if (path !in present) copies.putIfAbsent(path, JSONObject(file.toString()).put("path", path))
                check(copies.size + present.size <= MAX_FILES) { "This GOG build contains unsupported file links" }
            }
            present[source]?.let { file -> put(to, file); if (!file.optBoolean("directory")) return }
            // '0' follows '/' in the sort order, so this is everything below the folder.
            for ((path, file) in present.subMap("$source/", "${source}0")) put(to + path.removePrefix(source), file)
            for (path in sortedLinks.subMap("$source/", "${source}0").keys) copy(path, to + path.removePrefix(source), depth + 1)
        }
        for (link in sortedLinks.keys) copy(link, link, 0)
        copies.values.forEach { files.put(it) }
    }

    private fun join(base: String, target: String): String? {
        val path = target.replace('\\', '/')
        if (path.startsWith('/')) return null
        val out = ArrayList(base.split('/').filter(String::isNotEmpty))
        for (part in path.split('/')) when (part) {
            "", "." -> {}
            ".." -> if (out.isEmpty()) return null else out.removeAt(out.size - 1)
            else -> out.add(part)
        }
        return out.joinToString("/")
    }

    private fun readHead(record: GogInstallRecord, file: JSONObject, token: String): ByteArray {
        val chunk = file.getJSONArray("chunks").optJSONObject(0) ?: return ByteArray(0)
        val product = file.getString("product")
        val links = GogContent.links(record.copy(products = listOf(product)), token)
        val stored = chunk.optString("md5").equals(chunk.optString("compressedMd5"), true)
        var failure: Throwable? = null
        for (url in GogFallback.endpoints(links, product, GogContent.cdnPath(chunk.getString("compressedMd5")))) {
            val connection = URL(url).openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 20_000; connection.readTimeout = 30_000
                connection.setRequestProperty("Range", "bytes=0-${HEAD_BYTES - 1}")
                check(connection.responseCode in setOf(200, 206)) { "GOG download failed (HTTP ${connection.responseCode})" }
                val raw = connection.inputStream.use { input ->
                    val out = ByteArrayOutputStream(); val buffer = ByteArray(16 * 1024)
                    while (out.size() < HEAD_BYTES) { val n = input.read(buffer); if (n < 0) break; out.write(buffer, 0, n) }
                    out.toByteArray()
                }
                return if (stored) raw else inflateHead(raw)
            } catch (e: Exception) { failure = e }
            finally { connection.disconnect() }
        }
        throw failure ?: IllegalStateException("No GOG download URL")
    }

    /** What the first bytes of a zlib stream decompress to, up to about 1 MiB. */
    internal fun inflateHead(raw: ByteArray): ByteArray {
        if (raw.isEmpty() || raw[0] != 0x78.toByte()) return raw
        val inflater = Inflater()
        try {
            inflater.setInput(raw)
            val out = ByteArrayOutputStream(); val buffer = ByteArray(16 * 1024)
            while (out.size() < 1 shl 20) { val n = inflater.inflate(buffer); if (n <= 0) break; out.write(buffer, 0, n) }
            return out.toByteArray()
        } finally { inflater.end() }
    }

    /** Whether a program's first bytes are a Mach-O file, thin or universal, with an arm64 slice. */
    internal fun hasArm64(head: ByteArray): Boolean {
        if (head.size < 8) return false
        val bytes = ByteBuffer.wrap(head).order(ByteOrder.BIG_ENDIAN)
        val arm64 = 0x0100000C
        val magic = bytes.getInt(0)
        return when (magic) {
            0xCFFAEDFE.toInt() -> bytes.order(ByteOrder.LITTLE_ENDIAN).getInt(4) == arm64
            0xCAFEBABE.toInt(), 0xCAFEBABF.toInt() -> {
                val step = if (magic == 0xCAFEBABE.toInt()) 20 else 32
                (0 until bytes.getInt(4).coerceIn(0, 16)).any { 8 + it * step + 4 <= head.size && bytes.getInt(8 + it * step) == arm64 }
            }
            else -> false
        }
    }

    /** CFBundleExecutable of an Info.plist in either of its two formats. */
    internal fun executableName(plist: ByteArray): String? {
        val binary = String(plist, 0, minOf(8, plist.size), Charsets.ISO_8859_1).startsWith("bplist00")
        val name = if (binary) runCatching { binaryPlistString(plist, "CFBundleExecutable") }.getOrNull()
        else Regex("<key>\\s*CFBundleExecutable\\s*</key>\\s*<string>([^<]*)</string>").find(plist.toString(Charsets.UTF_8))?.groupValues?.get(1)?.trim()
            ?.replace("&lt;", "<")?.replace("&gt;", ">")?.replace("&quot;", "\"")?.replace("&apos;", "'")?.replace("&amp;", "&")
        return name?.takeIf { it.isNotEmpty() && '/' !in it && it != "." && it != ".." }
    }

    private fun binaryPlistString(raw: ByteArray, wanted: String): String? {
        fun number(at: Int, size: Int): Int {
            var value = 0L
            for (i in at until at + size) value = (value shl 8) or (raw[i].toLong() and 0xff)
            return Math.toIntExact(value)
        }
        val trailer = raw.size - 32
        val offsetSize = raw[trailer + 6].toInt(); val refSize = raw[trailer + 7].toInt()
        val table = number(trailer + 24, 8)
        fun offset(index: Int) = number(table + index * offsetSize, offsetSize)
        fun count(at: Int): Pair<Int, Int> {
            val low = raw[at].toInt() and 0x0f
            if (low != 0x0f) return low to at + 1
            val size = 1 shl (raw[at + 1].toInt() and 0x0f)
            return number(at + 2, size) to at + 2 + size
        }
        fun text(at: Int): String? {
            val (length, start) = count(at)
            return when (raw[at].toInt() and 0xf0) {
                0x50 -> String(raw, start, length, Charsets.US_ASCII)
                0x60 -> String(raw, start, length * 2, Charsets.UTF_16BE)
                else -> null
            }
        }
        val top = offset(number(trailer + 16, 8))
        check(raw[top].toInt() and 0xf0 == 0xd0)
        val (entries, keys) = count(top)
        for (i in 0 until entries) if (text(offset(number(keys + i * refSize, refSize))) == wanted)
            return text(offset(number(keys + (entries + i) * refSize, refSize)))
        return null
    }
}
